package redxax.oxy.remotely.ssh;

import redxax.oxy.remotely.ssh.SshHostServers.Source;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerState;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backup.BackupInfo;
import restudio.rebase.backup.ControllerBackupClient;
import restudio.rebase.backup.ControllerBackupModels;
import restudio.rebase.backup.ControllerBackupModels.Snapshot;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.collaboration.CollaborationControllerRoutes;
import restudio.rebase.collaboration.CollaborationControllerRoutes.Route;
import restudio.rebase.collaboration.CollaborationControllerWire;
import restudio.rebase.content.ContentFileModels;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.restudio.api.models.ServerModels.ServerStatus;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class SshHostBackups extends BackupSettingsProvider.Unavailable {
    private static final String FEATURE = "backups";
    private static final String OPERATION = "controller.backups.";
    private static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();
    private static final CollaborationControllerWire WIRE = new CollaborationControllerWire(CODECS);
    private final Supplier<Source> selected;
    private final ControllerOperations.Reader receipts;
    private final TaskScheduler scheduler;
    private final RemoteServerConfigurationTarget draft;
    private final Supplier<Async<ServerStatus>> state;
    private final Archive archive;
    private final ControllerBackupClient client;
    private final Set<Runnable> listeners = new LinkedHashSet<>();
    private final Map<RemotePath, Runnable> opening = new LinkedHashMap<>();
    private volatile Inventory inventory;
    private Async<Void> loading;
    private volatile boolean closed;

    @FunctionalInterface
    public interface Archive {
        Async<ArchiveFile> download(String backupId, BiConsumer<Long, Long> progress, BooleanSupplier cancelled);
    }

    public record ArchiveFile(RemotePath path, Runnable open) { }

    private record Inventory(Snapshot snapshot, List<BackupInfo> backups, ServerState state) { }

    public SshHostBackups(Source initial, Supplier<Source> selected, ControllerOperations.Reader receipts, TaskScheduler scheduler,
                          RemoteServerConfigurationTarget draft, Supplier<Async<ServerStatus>> state, Archive archive) {
        super(false, true, "Controller Backups Are Unavailable");
        this.selected = selected;
        this.receipts = receipts;
        this.scheduler = scheduler;
        this.draft = draft;
        this.state = state;
        this.archive = archive;
        client = new ControllerBackupClient(new Transport(), () -> source().binding(), () -> {
            Source source = source();
            ControllerCatalogue catalogue = source.known().get();
            var entry = catalogue == null ? null : SshHostServers.operation(catalogue, OPERATION + "snapshot");
            if (entry == null) throw new IllegalStateException("Controller Backup Capability Is Unavailable");
            return entry.revision();
        });
        if (!initial.binding().equals(source().binding())) throw new SecurityException("The Selected Controller Server Changed");
    }

    public static BackupSettingsProvider create(Supplier<Source> selected, ControllerOperations.Reader receipts, TaskScheduler scheduler,
                                               RemoteServerConfigurationTarget draft, Supplier<Async<ServerStatus>> state, Archive archive) {
        Source initial = selected.get();
        return initial == null ? BackupSettingsProvider.unavailable(false, true, "The Selected Controller Server Changed")
                : new SshHostBackups(initial, selected, receipts, scheduler, draft, state, archive);
    }

    private Source source() {
        Source current = selected.get();
        if (closed || current == null) throw new Async.Cancellation();
        return current;
    }

    @Override public boolean available() {
        return !closed && inventory != null && selected.get() != null;
    }

    @Override public SettingsActionCapability capability(String action) {
        Source source = closed ? null : selected.get();
        ControllerCatalogue catalogue = source == null ? null : source.known().get();
        String route = action.equals("backup.list") ? "snapshot" : action.substring(action.indexOf('.') + 1);
        boolean supported = catalogue != null && switch (action) {
            case "backup.download" -> archive != null && offered(catalogue, "export");
            case "backup.policy" -> draft != null && offered(catalogue, route)
                    && SshHostServers.operation(catalogue, "controller.settings.save") != null;
            case "backup.list" -> offered(catalogue, route);
            default -> offered(catalogue, route) && SshHostServers.operation(catalogue, "controller.jobs.read") != null;
        };
        if (supported && ("backup.create".equals(action) || "backup.restore".equals(action))) {
            Inventory value = inventory;
            ServerState status = value == null ? ServerState.UNKNOWN : value.state();
            if (status != ServerState.STOPPED && status != ServerState.CRASHED) {
                if ("backup.restore".equals(action)) {
                    return SettingsActionCapability.unavailable(action, "Stop The Server Before Restoring A Backup");
                }
                if (value == null || !value.snapshot().policy().whileRunning()) {
                    String reason = status == ServerState.UNKNOWN ? "Server State Is Unknown. Refresh Backups"
                            : "Stop The Server Or Save Allow Running Backups";
                    return SettingsActionCapability.unavailable(action, reason);
                }
            }
        }
        return supported ? SettingsActionCapability.supported(action) : SettingsActionCapability.unavailable(action,
                action.equals("backup.download") && archive == null ? "Backup Downloads Require An SSH Connection" : unavailableReason());
    }

    private static boolean offered(ControllerCatalogue catalogue, String route) {
        return SshHostServers.operation(catalogue, OPERATION + route) != null;
    }

    @Override public synchronized Async<Void> load() {
        if (closed) return Async.failed(new Async.Cancellation());
        if (loading != null) return loading;
        Async<Void> pending = Async.pending();
        loading = pending;
        Async.supply(this::source).thenCompose(source -> source.catalogue().get()).thenCompose(ignored -> {
            Async<ServerState> status = state.get().handle((value, failure) ->
                    failure == null && value != null ? ServerState.parse(value.currentState) : ServerState.UNKNOWN);
            return client.snapshot().thenCompose(snapshot -> status.thenApply(observed -> {
                var previous = inventory;
                List<BackupInfo> rows = previous != null && previous.snapshot().revision().equals(snapshot.revision())
                        ? previous.backups() : snapshot.backups().stream().map(SshHostBackups::backup).toList();
                return new Inventory(snapshot, rows, observed);
            }));
        }).whenComplete((loaded, failure) -> {
            List<Runnable> changed;
            synchronized (this) {
                if (loading == pending) loading = null;
                if (closed) { pending.cancel(); return; }
                if (failure == null) inventory = loaded;
                changed = List.copyOf(listeners);
            }
            if (failure == null) pending.complete(null);
            else pending.fail(failure);
            if (failure == null) changed.forEach(Runnable::run);
        });
        return pending;
    }

    @Override public List<BackupInfo> backups() { var value = inventory; return value == null ? List.of() : value.backups(); }
    @Override public List<String> options() { var value = inventory; return value == null ? List.of() : value.snapshot().options(); }
    @Override public String instanceState() {
        var value = inventory;
        return value == null ? ServerState.UNKNOWN.name() : value.state().name();
    }
    @Override public List<RemotePath> paths(List<String> selected) { return selected.stream().map(value -> RemotePath.of("option:" + value)).toList(); }
    @Override public List<RemotePath> customPaths(String paths) {
        return Arrays.stream(paths.split(",")).map(String::strip).filter(value -> !value.isBlank())
                .map(RemotePath::of).map(SshHostFiles::name).map(value -> RemotePath.of("custom:" + value)).toList();
    }
    @Override public boolean customLocation() { return false; }
    @Override public boolean downloadRequired(BackupInfo backup) { return true; }
    @Override public boolean autoBackupActive() { var value = inventory; return value != null && value.snapshot().active(); }
    @Override public long autoBackupStartedAt() { var value = inventory; return value == null ? 0 : Long.parseLong(value.snapshot().startedAt()); }
    @Override public long nextAutoBackupRunAt() { var value = inventory; return value == null ? 0 : Long.parseLong(value.snapshot().nextRunAt()); }

    private ControllerBackupModels.Policy policy() {
        var value = inventory;
        return value == null ? new ControllerBackupModels.Policy(true, false, 1440, 3) : value.snapshot().policy();
    }
    private String setting(String name, String fallback) { return draft == null ? fallback : draft.setting("backup.auto." + name, fallback); }
    private void save(String name, String value) {
        require("backup.policy");
        draft.setSetting("backup.auto." + name, value);
    }
    @Override public boolean autoBackups() { return Boolean.parseBoolean(setting("enabled", Boolean.toString(policy().enabled()))); }
    @Override public void autoBackups(boolean enabled) { save("enabled", Boolean.toString(enabled)); }
    @Override public boolean runningBackups() { return Boolean.parseBoolean(setting("allowRunning", Boolean.toString(policy().whileRunning()))); }
    @Override public void runningBackups(boolean enabled) { save("allowRunning", Boolean.toString(enabled)); }
    @Override public int intervalMinutes() { return Integer.parseInt(setting("intervalMinutes", Integer.toString(policy().intervalMinutes()))); }
    @Override public void intervalMinutes(int minutes) { save("intervalMinutes", Integer.toString(minutes)); }
    @Override public int retentionDays() { return Integer.parseInt(setting("retentionDays", Integer.toString(policy().retentionDays()))); }
    @Override public void retentionDays(int days) { save("retentionDays", Integer.toString(days)); }

    @Override public Async<BackupInfo> create(String description, List<RemotePath> paths, Duration retention, String destination,
                                             Consumer<String> status, BiConsumer<Long, Long> progress) {
        String id = UUID.randomUUID().toString();
        return load().thenCompose(ignored -> Async.supply(() -> {
            require("backup.create");
            List<String> options = paths.stream().map(RemotePath::value).filter(value -> value.startsWith("option:")).map(value -> value.substring(7)).toList();
            List<String> custom = paths.stream().map(RemotePath::value).filter(value -> !value.startsWith("option:"))
                    .map(value -> value.startsWith("custom:") ? value.substring(7) : value).toList();
            return new ControllerBackupModels.Create(description, options, custom, Long.toString(retention.toMillis()), "");
        })).thenCompose(input -> {
            ControllerScope scope = source().binding().scope();
            Async<ControllerBackupModels.Receipt> submission = client.create(id, input);
            return settle(scope, id, "backup.create", submission.thenApply(ControllerBackupModels.Receipt::operation), value -> {
                if (status != null) status.accept(value.detail());
                if (progress != null) progress.accept((long) value.progress(), 1000L);
            }).thenCompose(ignored -> {
                ControllerBackupModels.Receipt accepted = submission.getNow(null);
                return accepted == null ? client.create(id, input) : Async.completed(accepted);
            }).thenCompose(receipt -> load().thenApply(ignored -> backups().stream().filter(value -> value.getBackupId().equals(receipt.backupId()))
                    .findFirst().orElseThrow(() -> new IllegalStateException("Could Not Confirm The Created Backup"))));
        });
    }

    @Override public Async<Void> restore(BackupInfo backup) { return restore(backup, null); }
    @Override public Async<Void> restore(BackupInfo backup, Consumer<Progress> progress) {
        String id = UUID.randomUUID().toString();
        return mutate(id, "backup.restore", progress, request -> client.restore(request, backup.getBackupId()));
    }
    @Override public Async<Void> deleteAsync(BackupInfo backup) { return deleteAsync(UUID.randomUUID().toString(), backup, null); }
    @Override public Async<Void> deleteAsync(String id, BackupInfo backup, Consumer<Progress> progress) {
        return mutate(id, "backup.delete", progress, request -> client.delete(request, backup.getBackupId()));
    }
    @Override public Async<Void> extendAsync(BackupInfo backup, Duration extension) { return extendAsync(UUID.randomUUID().toString(), backup, extension, null); }
    @Override public Async<Void> extendAsync(String id, BackupInfo backup, Duration extension, Consumer<Progress> progress) {
        var input = new ControllerBackupModels.Extend(backup.getBackupId(), Long.toString(backup.getExpiryTimestamp()), Long.toString(extension.toMillis()));
        return mutate(id, "backup.extend", progress, request -> client.extend(request, input));
    }
    @Override public Async<Void> cleanupExpiredAsync() { return cleanupExpiredAsync(UUID.randomUUID().toString(), null); }
    @Override public Async<Void> cleanupExpiredAsync(String id, Consumer<Progress> progress) {
        return mutate(id, "backup.cleanup", progress, client::cleanup);
    }
    @Override public void delete(BackupInfo backup) { report(deleteAsync(backup)); }
    @Override public void extend(BackupInfo backup, Duration extension) { report(extendAsync(backup, extension)); }
    @Override public void cleanupExpired() { report(cleanupExpiredAsync()); }

    private void require(String action) {
        SettingsActionCapability capability = capability(action);
        if (!capability.available()) throw new UnsupportedOperationException(capability.reason());
    }

    private Async<Void> mutate(String id, String kind, Consumer<Progress> progress, Function<String, Async<ControllerOperation>> submit) {
        Async<Void> ready = "backup.restore".equals(kind) ? load() : Async.completed(null);
        return ready.thenCompose(ignored -> Async.supply(() -> {
            require(kind);
            return source().binding().scope();
        })).thenCompose(scope -> settle(scope, id, kind, submit.apply(id), value -> {
            if (progress != null) progress.accept(new Progress(id, value.progress(), value.detail()));
        })).thenCompose(ignored -> load());
    }

    private Async<Void> settle(ControllerScope scope, String id, String kind, Async<ControllerOperation> submit, Consumer<ControllerOperation> progress) {
        ControllerRequest request = new ControllerRequest(scope.requestNamespace(), id);
        return SshHostCreation.settle(scope, FEATURE, request, kind, submit, () -> receipts.operation(scope, FEATURE, request), () -> {
            Source current = selected.get();
            return !closed && current != null && scope.equals(current.binding().scope());
        }, scheduler, progress).thenAccept(SshHostRepairs::requireSuccess);
    }

    @Override public Async<RemotePath> download(BackupInfo backup, RemotePath destination, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        return Async.supply(() -> {
            require("backup.download");
            return backup.getBackupId();
        }).thenCompose(id -> archive.download(id, progress, () -> closed || selected.get() == null || cancelled != null && cancelled.getAsBoolean()))
                .thenApply(file -> {
                    synchronized (this) {
                        if (opening.size() >= 32) opening.remove(opening.keySet().iterator().next());
                        opening.put(file.path(), file.open());
                    }
                    return file.path();
                });
    }

    @Override public RemotePath downloadDestination(String name) { return RemotePath.of(name); }
    @Override public synchronized void open(RemotePath path) {
        Runnable action = opening.get(path);
        if (action == null) throw new IllegalStateException("Open The Archive In Downloads");
        action.run();
    }
    @Override public synchronized void addListener(Runnable listener) { listeners.add(listener); }
    @Override public synchronized void removeListener(Runnable listener) { listeners.remove(listener); }
    @Override public synchronized void cleanup() { closed = true; listeners.clear(); }

    private static BackupInfo backup(ControllerBackupModels.Backup value) {
        return new BackupInfo(value.id(), value.instanceId(), value.instanceName(), value.description(), Long.parseLong(value.createdAt()),
                Long.parseLong(value.expiresAt()), value.fileName(), value.paths(), value.storage());
    }

    private static void report(Async<Void> work) {
        work.exceptionally(failure -> {
            ScreenManager.getInstance().execute(() -> Notification.error("Backup Failed", NotificationDetails.describe(failure), failure));
            return null;
        });
    }

    private final class Transport implements ControllerTransport {
        @Override public <T> Async<T> get(String path, Class<T> result) {
            return Async.failed(new UnsupportedOperationException("Controller Backup Request Is Unavailable"));
        }

        @Override public <Q, T> Async<T> post(String path, Q request, Class<T> result) {
            return Async.supply(() -> CollaborationControllerRoutes.endpoint(path)).thenCompose(route -> {
                if (!FEATURE.equals(route.feature()) || route.output() != result || !(request instanceof ControllerCall<?> call)) {
                    return Async.failed(new IllegalArgumentException("Controller Backup Request Is Invalid"));
                }
                return invoke(route, call, result);
            });
        }

        private <T> Async<T> invoke(Route<?, ?> route, ControllerCall<?> call, Class<T> result) {
            Source source = source();
            if (!source.binding().equals(call.binding())) return Async.failed(new Async.Cancellation());
            return source.catalogue().get().thenCompose(catalogue -> {
                String operation = OPERATION + route.path();
                var entry = SshHostServers.operation(catalogue, operation);
                if (entry == null) return Async.failed(new UnsupportedOperationException("Controller Backup Operation Is Unavailable"));
                if (!call.binding().equals(catalogue.binding()) || !call.binding().equals(source().binding()) || !call.revision().equals(entry.revision())) {
                    return Async.failed(new SecurityException("The Controller Backup Capability Changed"));
                }
                return source.invoke().apply(SshHostServers.call(catalogue, entry, operation, call.request(), WIRE.publicInput(route, call.input())))
                        .thenApply(reply -> {
                            if (!call.binding().equals(source().binding())) throw new Async.Cancellation();
                            return CODECS.require(result).decode(reply.value());
                        });
            });
        }
    }
}
