package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CollaborationWire;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.backup.BackupInfo;
import restudio.rebase.backup.BackupTransferModels;
import restudio.rebase.backup.ControllerBackupModels;
import restudio.rebase.collaboration.CollaborationBackupExport;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.HostActionHandler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class CollaborationBackups extends BackupSettingsProvider.Unavailable {
    private final CollaborationGuestTarget guest;
    private final RemoteServerConfigurationTarget target;
    private volatile List<String> options;
    private final Set<Runnable> listeners = new LinkedHashSet<>();
    private volatile List<BackupInfo> backups = List.of();
    private volatile boolean closed;
    private boolean loading;
    private boolean active;
    private long started;
    private long nextRun;

    CollaborationBackups(CollaborationGuestTarget guest, RemoteServerConfigurationTarget target, JsonObject snapshot) {
        super(false, true, "Shared Backups Are Unavailable");
        this.guest = guest;
        this.target = target;
        options = CollaborationSettingsData.strings(snapshot.getAsJsonArray("backupOptions"));
        refresh();
    }

    @Override public boolean available() { return guest.capabilities().action("backup.list").available(); }
    @Override public String unavailableReason() { return guest.capabilities().action("backup.list").detail(); }
    @Override public SettingsActionCapability capability(String action) {
        var capability = guest.capabilities().action(action);
        if ("backup.policy".equals(action) && capability.available()) capability = guest.capabilities().action("settings.save");
        return capability.available() ? SettingsActionCapability.supported(action) : SettingsActionCapability.unavailable(action, capability.detail());
    }
    @Override public String instanceState() { return guest.state().name(); }
    @Override public List<BackupInfo> backups() { return backups; }
    @Override public List<String> options() { return options; }
    @Override public List<RemotePath> paths(List<String> selected) { return selected.stream().map(value -> RemotePath.of(guest.controllerAvailable() ? "option:" + value : value)).toList(); }
    @Override public boolean customLocation() { return false; }
    @Override public boolean downloadRequired(BackupInfo backup) { return true; }
    @Override public List<RemotePath> customPaths(String value) {
        if (value == null || value.isBlank()) return List.of();
        return List.of(value.split(",")).stream().map(String::trim).filter(path -> !path.isEmpty())
                .map(path -> RemotePath.of("custom:" + CollaborationWire.normalizePath(path.startsWith("/") ? path : "/" + path))).toList();
    }
    @Override public boolean autoBackups() { return Boolean.parseBoolean(target.setting("backup.auto.enabled", "true")); }
    @Override public void autoBackups(boolean value) { policy("backup.auto.enabled", Boolean.toString(value)); }
    @Override public boolean runningBackups() { return Boolean.parseBoolean(target.setting("backup.auto.allowRunning", "false")); }
    @Override public void runningBackups(boolean value) { policy("backup.auto.allowRunning", Boolean.toString(value)); }
    @Override public int intervalMinutes() { return Integer.parseInt(target.setting("backup.auto.intervalMinutes", "1440")); }
    @Override public void intervalMinutes(int value) { policy("backup.auto.intervalMinutes", Integer.toString(value)); }
    @Override public int retentionDays() { return Integer.parseInt(target.setting("backup.auto.retentionDays", "3")); }
    @Override public void retentionDays(int value) { policy("backup.auto.retentionDays", Integer.toString(value)); }

    private void policy(String key, String value) {
        SettingsActionCapability capability = capability("backup.policy");
        if (!capability.available()) throw new SecurityException(capability.reason());
        target.setSetting(key, value);
    }
    @Override public boolean autoBackupActive() { return active; }
    @Override public long autoBackupStartedAt() { return started; }
    @Override public long nextAutoBackupRunAt() { return nextRun; }

    private void refresh() {
        if (!available()) return;
        synchronized (this) { if (closed || loading) return; loading = true; }
        load(0, new ArrayList<>()).whenComplete((values, failure) -> ScreenManager.getInstance().execute(() -> {
            List<Runnable> changed;
            synchronized (this) {
                loading = false;
                if (closed) return;
                if (failure == null) backups = List.copyOf(values);
                changed = List.copyOf(listeners);
            }
            if (failure != null) notifyFailure(failure);
            changed.forEach(Runnable::run);
        }));
    }

    private Async<List<BackupInfo>> load(int offset, List<BackupInfo> entries) {
        if (guest.controllerAvailable()) return guest.controller().ready().thenCompose(ignored -> guest.backups().snapshot()).thenApply(snapshot -> {
            options = snapshot.options();
            active = snapshot.active();
            started = Long.parseLong(snapshot.startedAt());
            nextRun = Long.parseLong(snapshot.nextRunAt());
            return snapshot.backups().stream().map(CollaborationBackups::backup).toList();
        });
        JsonObject arguments = new JsonObject();
        arguments.addProperty("offset", offset);
        return guest.request("backup.list", "/", arguments).thenCompose(result -> {
            for (var value : result.getAsJsonArray("backups")) entries.add(CollaborationSettingsData.backup(guest.id(), value.getAsJsonObject()));
            active = result.get("active").getAsBoolean();
            started = Long.parseLong(CollaborationWire.string(result, "started"));
            nextRun = Long.parseLong(CollaborationWire.string(result, "nextRun"));
            int next = result.get("next").getAsInt();
            if (next < 0) return Async.completed(List.copyOf(entries));
            if (next <= offset || entries.size() > 4096) return Async.failed(new IllegalStateException("Shared Backup List Is Too Large"));
            return load(next, entries);
        });
    }

    @Override public Async<BackupInfo> create(String description, List<RemotePath> paths, Duration retention, String destination,
                                             Consumer<String> status, BiConsumer<Long, Long> progress) {
        if (guest.controllerAvailable()) {
            String id = UUID.randomUUID().toString();
            List<String> selected = paths.stream().map(RemotePath::value).filter(value -> value.startsWith("option:")).map(value -> value.substring(7)).toList();
            List<String> custom = paths.stream().map(RemotePath::value).filter(value -> !value.startsWith("option:"))
                    .map(value -> value.startsWith("custom:") ? value.substring(7) : value).toList();
            ControllerBackupModels.Create input = new ControllerBackupModels.Create(description, selected, custom, Long.toString(retention.toMillis()), "");
            return guest.controller().ready().thenCompose(ignored -> guest.backups().create(id, input)).thenCompose(receipt ->
                    committed(receipt.operation(), id, status, progress).thenCompose(ignored -> guest.backups().snapshot()).thenApply(snapshot ->
                            snapshot.backups().stream().filter(value -> value.id().equals(receipt.backupId())).findFirst().map(CollaborationBackups::backup)
                                    .orElseThrow(() -> new IllegalStateException("Created Backup Is Missing From The Host"))))
                    .whenComplete((value, failure) -> refresh());
        }
        JsonObject arguments = new JsonObject();
        arguments.addProperty("description", description == null ? "" : description);
        arguments.addProperty("days", Math.max(1, retention.toDays()));
        JsonArray values = new JsonArray();
        paths.forEach(path -> values.add(path.value()));
        arguments.add("paths", values);
        if (status != null) status.accept("Creating Backup On The Host");
        return guest.request("backup.create", "/", arguments).thenApply(result -> CollaborationSettingsData.backup(guest.id(), result))
                .whenComplete((result, failure) -> refresh());
    }

    private static JsonObject arguments(BackupInfo backup) {
        JsonObject result = new JsonObject();
        result.addProperty("backup", backup.getBackupId());
        return result;
    }

    @Override public Async<Void> restore(BackupInfo backup) {
        return restore(backup, ignored -> { });
    }

    @Override public Async<Void> restore(BackupInfo backup, Consumer<Progress> progress) {
        if (guest.controllerAvailable()) {
            String id = UUID.randomUUID().toString();
            return guest.controller().ready().thenCompose(ignored -> guest.backups().restore(id, backup.getBackupId()))
                    .thenCompose(operation -> committed(operation, id, null, null, current -> progress.accept(new Progress(current.id(), current.progress(), current.detail()))))
                    .whenComplete((ignored, failure) -> refresh());
        }
        progress.accept(new Progress("", 0, "Restoring Backup On The Host"));
        return guest.request("backup.restore", "/", arguments(backup)).thenAccept(ignored -> {}).whenComplete((ignored, failure) -> refresh());
    }

    @Override public void delete(BackupInfo backup) {
        if (guest.controllerAvailable()) { deleteAsync(backup).exceptionally(failure -> { notifyFailure(failure); return null; }); return; }
        guest.request("backup.delete", "/", arguments(backup)).whenComplete((ignored, failure) -> { if (failure != null) notifyFailure(failure); refresh(); });
    }

    @Override public void extend(BackupInfo backup, Duration extension) {
        if (guest.controllerAvailable()) { extendAsync(backup, extension).exceptionally(failure -> { notifyFailure(failure); return null; }); return; }
        JsonObject arguments = arguments(backup);
        arguments.addProperty("days", Math.max(1, extension.toDays()));
        guest.request("backup.extend", "/", arguments).whenComplete((ignored, failure) -> { if (failure != null) notifyFailure(failure); refresh(); });
    }

    @Override public Async<Void> deleteAsync(BackupInfo backup) {
        if (!guest.controllerAvailable()) return super.deleteAsync(backup);
        String id = UUID.randomUUID().toString();
        return guest.controller().ready().thenCompose(ignored -> guest.backups().delete(id, backup.getBackupId()))
                .thenCompose(operation -> committed(operation, id, null, null)).whenComplete((ignored, failure) -> refresh());
    }
    @Override public Async<Void> extendAsync(BackupInfo backup, Duration extension) {
        if (!guest.controllerAvailable()) return super.extendAsync(backup, extension);
        String id = UUID.randomUUID().toString();
        ControllerBackupModels.Extend input = new ControllerBackupModels.Extend(backup.getBackupId(), Long.toString(backup.getExpiryTimestamp()), Long.toString(extension.toMillis()));
        return guest.controller().ready().thenCompose(ignored -> guest.backups().extend(id, input))
                .thenCompose(operation -> committed(operation, id, null, null)).whenComplete((ignored, failure) -> refresh());
    }
    @Override public Async<Void> cleanupExpiredAsync() {
        if (!guest.controllerAvailable()) return Async.completed(null);
        String id = UUID.randomUUID().toString();
        return guest.controller().ready().thenCompose(ignored -> guest.backups().cleanup(id))
                .thenCompose(operation -> committed(operation, id, null, null)).whenComplete((ignored, failure) -> refresh());
    }
    @Override public void cleanupExpired() { cleanupExpiredAsync().exceptionally(failure -> { notifyFailure(failure); return null; }); }
    @Override public void addListener(Runnable listener) { synchronized (this) { listeners.add(listener); } }
    @Override public void removeListener(Runnable listener) { synchronized (this) { listeners.remove(listener); } }
    @Override public void cleanup() { synchronized (this) { closed = true; listeners.clear(); } }
    @Override public RemotePath downloadDestination(String name) { return RemotePath.of(name); }
    @Override public void open(RemotePath path) { throw new UnsupportedOperationException("Download The Backup To Open It"); }

    @Override public Async<RemotePath> download(BackupInfo backup, RemotePath destination, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        if (guest.controllerAvailable()) return guest.controller().ready().thenCompose(ignored -> {
            var binding = guest.controller().binding();
            ControllerCall<ControllerBackupModels.Reference> call = new ControllerCall<>(new ControllerRequest(binding.scope().requestNamespace(), UUID.randomUUID().toString()),
                    binding, guest.controller().revision("backups"), new ControllerBackupModels.Reference(backup.getBackupId()));
            return guest.controllerTransport().backupExport(call).thenCompose(export -> export.ready().thenCompose(descriptor ->
                    ScreenManager.getInstance().getHostActionHandler().beginDownload(destination.fileName(), "application/zip").thenCompose(sink -> {
                        if (sink == null) return export.cancel().thenApply(nothing -> destination);
                        return export.control(new BackupTransferModels.Control(descriptor.operation(), descriptor.transferId(), BackupTransferModels.Kind.OPEN, "0", false))
                                .thenCompose(opened -> {
                                    if (!BackupTransferModels.same(descriptor.operation(), opened.operation()) || !descriptor.transferId().equals(opened.transferId())
                                            || opened.kind() != BackupTransferModels.Kind.OPEN) throw new IllegalStateException("Backup Download Could Not Open");
                                    return download(export, descriptor, 0, sink, progress, cancelled, false);
                                }).thenCompose(nothing -> export.settled())
                                .thenCompose(nothing -> sink.finish()).thenApply(nothing -> destination)
                                .whenComplete((value, failure) -> { if (failure != null) { sink.cancel(); export.cancel(); } });
                    })).whenComplete((value, failure) -> { if (failure != null) export.cancel(); }));
        });
        JsonObject arguments = arguments(backup);
        arguments.addProperty("operation", "open");
        return guest.request("backup.download", "/", arguments).thenCompose(result -> {
            String download = CollaborationWire.string(result, "download");
            long size = Long.parseLong(CollaborationWire.string(result, "size"));
            return ScreenManager.getInstance().getHostActionHandler().beginDownload(destination.fileName(), "application/zip").thenCompose(sink -> {
                if (sink == null) return Async.completed(destination);
                return download(download, 0, size, sink, progress, cancelled).thenCompose(ignored -> sink.finish()).thenApply(ignored -> destination)
                        .whenComplete((ignored, failure) -> { if (failure != null) sink.cancel(); });
            }).whenComplete((ignored, failure) -> {
                JsonObject close = new JsonObject();
                close.addProperty("download", download);
                close.addProperty("operation", "close");
                guest.request("backup.download", "/", close);
            });
        });
    }

    private Async<Void> committed(ControllerOperation operation, String id, Consumer<String> status, BiConsumer<Long, Long> progress) {
        return committed(operation, id, status, progress, null);
    }

    private Async<Void> committed(ControllerOperation operation, String id, Consumer<String> status, BiConsumer<Long, Long> progress,
                                  Consumer<ControllerOperation> observer) {
        ControllerRequest request = new ControllerRequest(operation.scope().requestNamespace(), id);
        if (observer != null) observer.accept(operation);
        return guest.operations().await(operation, request, value -> {
            if (status != null) status.accept(value.detail());
            if (progress != null) progress.accept((long) value.progress(), 1000L);
            if (observer != null) observer.accept(value);
        }).thenCompose(value -> value.state() == ControllerOperation.State.SUCCEEDED ? Async.completed(null)
                : Async.failed(new IllegalStateException(value.detail().isBlank() ? "Backup Operation " + value.state() : value.detail())));
    }

    private static BackupInfo backup(ControllerBackupModels.Backup value) {
        return new BackupInfo(value.id(), value.instanceId(), value.instanceName(), value.description(), Long.parseLong(value.createdAt()),
                Long.parseLong(value.expiresAt()), value.fileName(), value.paths(), value.storage());
    }

    private Async<Void> download(CollaborationBackupExport export, BackupTransferModels.Descriptor descriptor, long offset,
                                 HostActionHandler.Download sink, BiConsumer<Long, Long> progress, BooleanSupplier cancelled, boolean complete) {
        if (!guest.active() || closed || cancelled != null && cancelled.getAsBoolean()) return Async.failed(new Async.Cancellation());
        long size = Long.parseLong(descriptor.bytes());
        BackupTransferModels.Kind kind = complete ? BackupTransferModels.Kind.CLOSE : BackupTransferModels.Kind.READ;
        return export.control(new BackupTransferModels.Control(descriptor.operation(), descriptor.transferId(), kind, Long.toString(offset), complete)).thenCompose(reply -> {
            if (!BackupTransferModels.same(descriptor.operation(), reply.operation()) || !descriptor.transferId().equals(reply.transferId())
                    || reply.kind() != kind || !Long.toString(offset).equals(reply.offset())) throw new IllegalStateException("Backup Download Identity Changed");
            if (complete) {
                if (!reply.closed() || !reply.complete()) throw new IllegalStateException("Backup Download Did Not Complete");
                return Async.completed(null);
            }
            byte[] bytes = Base64.getDecoder().decode(reply.content());
            long next = offset + bytes.length;
            if (bytes.length == 0 && offset < size || bytes.length > descriptor.chunkBytes() || next > size || reply.last() != (next == size)) throw new IllegalStateException("Backup Download Chunk Is Invalid");
            return sink.append(bytes).thenCompose(ignored -> {
                if (progress != null) progress.accept(next, size);
                return download(export, descriptor, next, sink, progress, cancelled, reply.last());
            });
        });
    }

    private Async<Void> download(String id, long offset, long size, HostActionHandler.Download sink, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        if (!guest.active() || closed || cancelled != null && cancelled.getAsBoolean()) return Async.failed(new Async.Cancellation());
        JsonObject arguments = new JsonObject();
        arguments.addProperty("download", id);
        arguments.addProperty("operation", "read");
        arguments.addProperty("offset", Long.toString(offset));
        return guest.request("backup.download", "/", arguments).thenCompose(result -> {
            if (!Long.toString(offset).equals(CollaborationWire.string(result, "offset"))) throw new IllegalStateException("Backup Download Offset Changed");
            byte[] content = Base64.getDecoder().decode(CollaborationWire.string(result, "content"));
            if (content.length > 8192 || offset + content.length > size || content.length == 0 && offset < size) throw new IllegalArgumentException("Backup Download Chunk Is Invalid");
            long next = offset + content.length;
            boolean last = result.get("last").getAsBoolean();
            if (last != (next == size)) throw new IllegalArgumentException("Backup Download Length Changed");
            return sink.append(content).thenCompose(ignored -> {
                if (progress != null) progress.accept(next, size);
                return last ? Async.completed(null) : download(id, next, size, sink, progress, cancelled);
            });
        });
    }

    private static void notifyFailure(Throwable failure) {
        ScreenManager.getInstance().execute(() -> new Notification.Builder().message("Shared Backup Failed")
                .description(NotificationDetails.describe(failure)).cause(failure).type(Notification.Type.ERROR).build());
    }
}
