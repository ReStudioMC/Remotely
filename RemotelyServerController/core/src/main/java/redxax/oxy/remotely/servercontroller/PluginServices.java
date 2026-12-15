package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.ServerExecutionRequests.Appearance;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.backend.impl.RootedPlayerFiles;
import restudio.rebase.backup.ControllerBackupTransfers;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.collaboration.CollaborationService.Identity;
import restudio.rebase.collaboration.ServerCollaborationHost;
import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rebase.collaboration.jvm.ControllerCollaborationServices;
import restudio.rebase.content.ContentService;
import restudio.rebase.localcontrol.ServerExecutionFeature;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerInvocationResult;
import restudio.rebase.controller.ControllerInvoke;
import restudio.rebase.controller.ControllerRegistration;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerWireCodecs;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.process.ControllerAccountPlatform;
import restudio.rebase.process.EmbeddedServerController;
import restudio.rebase.process.ManagedControllerAssembly;
import restudio.rebase.process.ManagedControllerFeature;
import restudio.rebase.process.ManagedControllerJournal;
import restudio.rebase.process.ManagedControllerWorkspaces;
import restudio.rebase.process.ManagedControllerPlayersAdapter;
import restudio.rebase.process.ManagedPlayerFeature;
import restudio.rebase.rewind.jvm.ManagedRewind;
import restudio.rebase.settings.MinecraftPropertySettings;
import restudio.rebase.util.DurableFiles;
import restudio.rebase.worldmap.jvm.ManagedWorldMapFeature;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class PluginServices implements AutoCloseable {
    private static final String NO_BACKUPS = "Private Backup Storage Is Unavailable";
    private static final Set<String> BACKUP_ACTIONS = Set.of("backup.list", "backup.create", "backup.delete", "backup.extend", "backup.policy", "backup.cleanup", "backup.download");
    private static final Set<String> PLAYER_ROUTES = Set.of("snapshot", "history", "coverage", "read", "details", "policies", "action", "action-status",
            "custom-actions", "custom-action");
    static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();
    private final EmbeddedServerController controller;
    private final ExecutorService worker = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("RemotelyLink-Features-", 0).factory());
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("RemotelyLink-Features").factory());
    private final ControllerBackupTransfers transfers;
    private final MinecraftProperties properties;
    private final PluginReSyncBridge resync;
    private final ServerFiles files;
    private final Path root;
    private final Consumer<String> diagnostics;
    private final Path backupStorage;
    private volatile PluginBackups backups;
    private volatile PluginMetrics metrics;

    PluginServices(MinecraftExecution minecraft, ControllerRegistration registration, MinecraftHost host, ServerFiles files,
                   LocalHostFileSystem.ControllerOwner nativeFiles, Path root, Path state, Clock clock, TaskScheduler scheduler,
                   BooleanSupplier active, Consumer<String> diagnostics) throws IOException {
        this.files = files;
        this.root = root;
        this.diagnostics = diagnostics;
        DurableFiles.directories(state, directory -> ManagedControllerJournal.privatePath(directory, true));
        ManagedControllerJournal.privatePath(state, true);
        properties = new MinecraftProperties(files, root);
        resync = new PluginReSyncBridge(nativeFiles.rooted(), root, clock, scheduler, active);
        backupStorage = files.supportsAdmission() ? backupStorage(root, state) : null;
        ControllerBackupTransfers openedTransfers = null;
        try {
            if (files.supportsAdmission()) openedTransfers = new ControllerBackupTransfers(state.resolve("transfers"), timers);
        } catch (IOException failure) {
            diagnostics.accept("RemotelyLink Archive Transfers Are Unavailable. " + failure.getMessage());
        }
        transfers = openedTransfers;
        try {
            minecraft.enablePlayerActions();
            controller = new EmbeddedServerController(state, registration, () -> {
                if (!active.getAsBoolean() || !root.equals(root.toRealPath())) throw new IOException("Minecraft Server Directory Changed");
                if (files.supportsAdmission()) files.requireResourceRoot(root);
                else if (files.mountsAvailable()) files.requireMounts();
            }, files.supportsAdmission() ? nativeFiles.rooted() : null, files.mountsAvailable() ? files::mountLease : null, worker, (workspaces, storage) -> {
                List<ManagedControllerFeature.Factory> features = new ArrayList<>();
                features.add(feature(ServerExecutionFeature.ID, context -> {
                    PluginMetrics owner = new PluginMetrics(context, host, minecraft, files, nativeFiles, timers, worker);
                    return new PluginFeature(owner) {
                        @Override public List<Route<?, ?>> routes() { return owner.routes(); }
                        @Override public void start() throws Exception { super.start(); metrics = owner; }
                        @Override public void close() { if (metrics == owner) metrics = null; super.close(); }
                    };
                }));
                features.add(feature("players", context -> players(context, minecraft)));
                if (files.mountsAvailable()) features.add(feature(ManagedWorldMapFeature.ID, ManagedWorldMapFeature::new));
                if (files.supportsAdmission()) {
                    features.add(new ManagedRewind.Factory(new ManagedRewind.Lifecycle() {
                        @Override public ExecutionControl.Scope scope(String process) { return minecraft.scope(); }
                        @Override public String restoreUnavailable() { return "Rewind Restore Requires A Controller That Can Access The Server While Minecraft Is Stopped"; }
                        @Override public void requireStopped(String process) throws IOException {
                            throw new IOException(restoreUnavailable());
                        }
                    }, nativeFiles.rooted(), timers, worker, path -> files.resourcePathVisible(root, path)));
                    if (backupStorage != null && transfers != null) {
                        features.add(feature("backups", context -> startBackups(context, workspaces, host, nativeFiles)));
                    }
                    var owner = new ManagedControllerAssembly.Host(null, workspaces, state, worker, timers, null, null, storage);
                    var content = PluginManagedContent.host(nativeFiles, files, root, state, owner, transfers, () -> backups, clock, scheduler, worker);
                    features.add(feature(ContentService.FEATURE, context -> new PluginManagedContent(context, files, content, owner, nativeFiles, diagnostics)));
                }
                features.add(feature("schedules", context -> new PluginSchedules(context, host, () -> backups, timers, worker)));
                features.add(feature("settings", context -> new PluginSettings(context, workspaces,
                        () -> backups == null ? List.of() : PluginBackups.options(context))));
                return features;
            });
        } catch (IOException | RuntimeException | Error failure) {
            try { closePorts(); }
            catch (Exception closing) { failure.addSuppressed(closing); }
            throw failure;
        }
    }

    private ManagedControllerFeature players(ManagedControllerFeature.Context context, MinecraftExecution minecraft) {
        var rooted = new RootedPlayerFiles(files.playerFiles(RemotePath.of(root.toString())), context);
        var standard = new ManagedPlayerFeature(context, new ManagedControllerPlayersAdapter(context, new PluginPlayerAccess(minecraft), rooted), rooted);
        return new PluginFeature(standard) {
            @Override public List<Route<?, ?>> routes() {
                return feature.routes().stream().filter(route -> PLAYER_ROUTES.contains(route.path()))
                        .filter(route -> files.supportsAdmission() || !Set.of("policies", "custom-actions", "custom-action").contains(route.path()))
                        .<Route<?, ?>>map(route -> PluginPlayerAccess.limit(route, files.supportsAdmission())).toList();
            }
        };
    }

    private ManagedControllerFeature startBackups(ManagedControllerFeature.Context context, ManagedControllerWorkspaces workspaces,
                                                  MinecraftHost host, LocalHostFileSystem.ControllerOwner nativeFiles) throws Exception {
        try {
            PluginBackups owner = new PluginBackups(context, backupStorage, workspaces, host, files, nativeFiles.rooted(), transfers, timers, worker, diagnostics);
            return new PluginFeature(owner) {
                @Override public List<Route<?, ?>> routes() { return owner.routes(); }
                @Override public void start() throws Exception { super.start(); backups = owner; }
                @Override public void close() { if (backups == owner) backups = null; super.close(); }
            };
        } catch (IOException unavailable) {
            diagnostics.accept("RemotelyLink Backups Are Unavailable. " + unavailable.getMessage());
            throw unavailable;
        }
    }

    private Path backupStorage(Path root, Path state) {
        Path local = state.resolve("backups");
        boolean embedded = state.startsWith(root);
        try {
            if (!embedded) return prepareBackupStorage(local);
            if (root.getParent() != null && Files.notExists(local, LinkOption.NOFOLLOW_LINKS)) {
                Path outside = root.resolveSibling("." + root.getFileName() + "-remotely-backups-" + state.getFileName());
                try { return prepareBackupStorage(outside); }
                catch (IOException | RuntimeException unavailable) {
                    if (Files.exists(outside, LinkOption.NOFOLLOW_LINKS)) throw unavailable;
                }
            }
            files.requireResourceRoot(root);
            if (files.resourcePathVisible(root, local)) throw new IOException(NO_BACKUPS);
            ControllerAccountPlatform.createPrivateStateDirectory(state, local);
            return prepareBackupStorage(local);
        } catch (IOException | RuntimeException unavailable) {
            diagnostics.accept("RemotelyLink Backups Are Unavailable. " + unavailable.getMessage());
            return null;
        }
    }

    private static Path prepareBackupStorage(Path candidate) throws IOException {
        DurableFiles.directories(candidate, directory -> ManagedControllerJournal.privatePath(directory, true));
        if (!candidate.equals(candidate.toRealPath())) throw new IOException(NO_BACKUPS);
        ManagedControllerJournal.privatePath(candidate, true);
        Files.delete(Files.createTempFile(candidate, ".write-", ".tmp"));
        return candidate;
    }

    ControllerWorkspace workspace() { return controller.workspace(); }

    Appearance appearance() throws IOException {
        PluginMetrics owner = metrics;
        if (owner == null) throw new IOException("Server Appearance Is Unavailable");
        return owner.sharedAppearance();
    }

    ControllerCollaborationServices collaboration(ServerCollaborationRuntime runtime, PlayerAccess players, Clock clock, TaskScheduler scheduler) {
        return new ControllerCollaborationServices(runtime, this::workspace, List.of(), CODECS, controller.jobs(), controller, scheduler, worker,
                (operation, authority) -> {
                    PluginBackups owner = backups;
                    if (owner == null) throw new IOException(NO_BACKUPS);
                    return owner.export(operation, authority);
                }, new Legacy(players), players, files::requireFeatureEffect, clock);
    }

    Async<Boolean> refreshReSync() { return resync.refresh(); }

    JsonObject playerInvocation(ControllerBinding binding, String action, JsonElement input) {
        try {
            ControllerCatalogue catalogue = controller.describe(binding);
            var entry = catalogue.operations().stream().filter(value -> value.feature().equals(ManagedWorldMapFeature.ID)
                    && value.descriptor().hostedActions().contains(action)).findFirst()
                    .orElseThrow(() -> new UnsupportedOperationException("World Map Operation Is Unavailable"));
            var request = new ControllerRequest(binding.scope().requestNamespace(), UUID.randomUUID().toString());
            var call = new ControllerCall<>(request, binding, entry.revision(), new ControllerInvoke(catalogue.stamp(), entry.descriptor().capability().id(), input));
            JsonObject result = new JsonObject();
            result.add("controllerInvoke", ControllerWireCodecs.call(CODECS.require(ControllerInvoke.class)).encode(call));
            return result;
        } catch (IOException failure) { throw new IllegalStateException(failure.getMessage(), failure); }
    }

    static JsonElement playerResult(JsonObject result) {
        return CODECS.require(ControllerInvocationResult.class).decode(result.get("controllerInvoke")).value();
    }

    private final class Legacy implements ServerCollaborationHost.Services {
        private final PlayerAccess players;

        private Legacy(PlayerAccess players) { this.players = players; }

        @Override public Map<String, CapabilityDescriptor> capabilities() {
            Map<String, CapabilityDescriptor> available = new LinkedHashMap<>(resync.capabilities());
            for (String action : List.of(MinecraftPropertySettings.READ, MinecraftPropertySettings.SAVE)) {
                available.put(action, files.supportsAdmission() ? CapabilityDescriptor.supported(action)
                        : CapabilityDescriptor.unavailable(action, "Server Configuration Storage Is Unavailable"));
            }
            if (backups == null) for (String action : BACKUP_ACTIONS) available.put(action, CapabilityDescriptor.unavailable(action, NO_BACKUPS));
            available.put("backup.restore", CapabilityDescriptor.unavailable("backup.restore", PluginBackups.RESTORE_UNAVAILABLE));
            return Map.copyOf(available);
        }

        @Override public String capabilityStamp() { return resync.capabilityStamp() + (backups == null ? ":backups-unavailable" : ":backups-ready"); }

        @Override public Async<JsonObject> invoke(Authorization authorization, ExecutionAdmission admission, String action, JsonObject arguments) {
            return switch (action) {
                case MinecraftPropertySettings.READ -> properties.read(admission);
                case MinecraftPropertySettings.SAVE -> properties.save(arguments, admission);
                default -> PluginReSyncBridge.ACTIONS.contains(action) ? resync.invoke(authorization, admission, action, arguments)
                        : Async.failed(new UnsupportedOperationException("Action Is Unavailable"));
            };
        }
        @Override public void messageLimit(Authorization authorization, int bytes) { if (!players.owns(authorization)) resync.messageLimit(authorization, bytes); }
        @Override public void identity(Authorization authorization, Identity identity) { if (!players.owns(authorization)) resync.identity(authorization, identity); }
        @Override public Async<Void> revoke(Authorization authorization) { return players.owns(authorization) ? Async.completed(null) : resync.revoke(authorization); }
    }

    private static ManagedControllerFeature.Factory feature(String id, Feature build) {
        return new ManagedControllerFeature.Factory() {
            @Override public String id() { return id; }
            @Override public ManagedControllerFeature create(ManagedControllerFeature.Context context) throws Exception { return build.create(context); }
        };
    }

    @FunctionalInterface
    private interface Feature { ManagedControllerFeature create(ManagedControllerFeature.Context context) throws Exception; }

    @Override public void close() {
        try { controller.close(); }
        finally { closePorts(); }
    }

    private void closePorts() {
        resync.close();
        try { if (transfers != null) transfers.close(); }
        catch (IOException failure) { diagnostics.accept("RemotelyLink Archive Transfers Could Not Close. " + failure.getMessage()); }
        finally { timers.shutdownNow(); worker.shutdownNow(); }
    }
}
