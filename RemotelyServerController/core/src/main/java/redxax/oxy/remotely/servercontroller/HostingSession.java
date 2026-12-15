package redxax.oxy.remotely.servercontroller;

import redxax.oxy.remotely.servercontroller.PlayerControllerSession.Scope;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.backend.ServerExecutionRequests.Appearance;
import restudio.rebase.collaboration.CapabilityCollaborationExecution;
import restudio.rebase.collaboration.CollaborationGuestSessions;
import restudio.rebase.collaboration.ControllerCollaborationTransport;
import restudio.rebase.collaboration.ControllerCollaborationTransport.Device;
import restudio.rebase.collaboration.ServerCollaborationClient;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.collaboration.ServerCollaborationModels.Session;
import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rebase.collaboration.jvm.CollaborationNativeFiles;
import restudio.rebase.collaboration.jvm.ControllerCollaborationRecovery;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerPolicy;
import restudio.rebase.controller.ControllerProfile;
import restudio.rebase.controller.ControllerRegistration;
import restudio.rebase.content.ContentService;
import restudio.rebase.instance.InstanceEdit;
import restudio.rebase.instance.JvmInstancePaths;
import restudio.rebase.resource.provider.ResourceCompatibilityTokens;
import restudio.rebase.rewind.jvm.ManagedRewind;
import restudio.rebase.worldmap.jvm.ManagedWorldMapFeature;
import restudio.rebase.controller.ControllerWorkspaceKind;
import restudio.rebase.controller.jvm.ControllerDeviceAccess;
import restudio.rebase.controller.jvm.ControllerDeviceAccess.HostControl;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.websocket.BinaryWebSocket;
import restudio.rescreen.platform.websocket.BinaryWebSocketListener;
import restudio.rescreen.platform.websocket.WebSocketOptions;
import restudio.rescreen.platform.websocket.WebSocketTransport;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class HostingSession {
    private final MinecraftHost host;
    private final Device device;
    private final ControllerDeviceAccess devices;
    private final ServerCollaborationClient client;
    private final ServerCollaborationRuntime runtime;
    private final MinecraftExecution minecraft;
    private final Path root;
    private final Path state;
    private final Clock clock;
    private final TaskScheduler scheduler;
    private final Executor worker;
    private final BooleanSupplier controllerActive;
    private final Consumer<String> diagnostics;
    private final ServerFiles files;
    private final LocalHostFileSystem.ControllerOwner nativeFiles = LocalHostFileSystem.controller();
    private volatile ControllerAssociation association;
    private volatile PluginServices services;
    private OwnerControls controls;
    private CapabilityCollaborationExecution execution;
    private volatile PlayerAccess players;
    private HostControl ownerChannel;
    private volatile String boundServer;
    private volatile boolean retired;

    HostingSession(MinecraftHost host, Path root, Path state, Device device, ControllerDeviceAccess devices, Clock clock,
                   TaskScheduler scheduler, Executor worker, BooleanSupplier controllerActive, Consumer<String> diagnostics) throws IOException {
        this.host = host;
        this.device = device;
        this.devices = devices;
        this.root = root;
        this.state = state;
        this.clock = clock;
        this.scheduler = scheduler;
        this.worker = worker;
        this.controllerActive = controllerActive;
        this.diagnostics = diagnostics;
        files = new ServerFiles(nativeFiles.rooted(), root, state, clock, stamp -> {
            PlayerAccess access = players;
            return access != null && access.owns(stamp);
        });
        ControllerCollaborationTransport transport = new ControllerCollaborationTransport(devices.hosting(device));
        client = new ServerCollaborationClient(transport);
        runtime = new ServerCollaborationRuntime(client, relay(), clock, scheduler, transport::authority, transport::subject,
                CollaborationGuestSessions.headless(), transport::identity, new ControllerCollaborationRecovery(state.resolve("cleanup"), transport.recoveryScope()),
                server -> matches(server));
        minecraft = new MinecraftExecution(host, clock, scheduler, this::active, device.resourceId());
    }

    Device device() { return device; }

    String name() {
        PluginServices installed = services;
        return installed == null ? host.name() : installed.workspace().name();
    }

    CompletableFuture<Boolean> refresh() {
        Async<Boolean> operation = bind().thenCompose(server -> {
            if (!server.hostingAllowed()) return runtime.pauseHost(server.id()).thenApply(ignored -> false);
            PluginServices installed = services;
            if (installed == null) return Async.failed(new IllegalStateException("RemotelyLink Services Are Unavailable"));
            return installed.refreshReSync().thenCompose(ready -> JvmAsyncBridge.fromFuture(channel())).thenCompose(ignored -> {
                requireActive();
                Session current = server.session();
                if (current != null && runtime.hosting(current) && current.state().equals("ACTIVE") && Instant.parse(current.expiresAt()).isAfter(clock.instant())) {
                    return Async.completed(true);
                }
                return runtime.startHost(server.id()).thenApply(session -> session != null && runtime.hosting(session));
            });
        });
        return JvmAsyncBridge.toFuture(operation);
    }

    private Async<Server> bind() {
        synchronized (this) {
            if (retired) return Async.failed(new SecurityException("RemotelyLink Hosting Has Ended"));
            if (boundServer != null) return runtime.discover().thenApply(servers -> servers.stream().filter(this::matches).findFirst()
                    .orElseThrow(() -> new SecurityException("ReStudio Hosting Source Changed")));
        }
        return client.server(device.resourceId()).thenCompose(registered -> JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
            try { return install(registered); }
            catch (IOException failure) { throw new CompletionException(failure); }
        }, worker))).thenCompose(registered -> runtime.bind(registered, execution)).thenApply(server -> {
            synchronized (this) { requireActive(); boundServer = server.id(); }
            return server;
        });
    }

    private synchronized Server install(Server server) throws IOException {
        if (!matches(server) || retired || !controllerActive.getAsBoolean()) throw new IOException("ReStudio Hosting Source Changed");
        if (execution != null) return server;
        String instance = id("instance", server.id());
        String workspace = "remotely:plugin:" + instance;
        ControllerAssociation verified = new ControllerAssociation(ControllerAssociation.State.LINKED, ControllerAssociation.Source.PLUGIN,
                ControllerAssociation.ResourceKind.SERVER, server.id(), server.sourceId(), server.ownerId());
        devices.requireHosting(device, verified);
        association = verified;
        try {
            files.pin(root, device, this::active);
        } catch (IOException unavailable) {
            diagnostics.accept("RemotelyLink Files And Server Settings Are Unavailable For " + root + ". " + unavailable.getMessage());
        }
        Set<String> features = new LinkedHashSet<>(List.of("server-execution", "players", "settings", "schedules"));
        if (files.mountsAvailable()) features.add(ManagedWorldMapFeature.ID);
        if (files.supportsAdmission()) features.addAll(List.of(ManagedRewind.ID, ContentService.FEATURE, "backups"));
        InstanceEdit edit = InstanceEdit.create(server.name(), host.minecraftVersion(), root.toString(), instance, true, JvmInstancePaths.INSTANCE);
        edit.applyServerSoftware(host.loader(), List.of(), ResourceCompatibilityTokens.compatibleTokens(host.loader(), host.minecraftVersion()));
        var profile = new ControllerProfile(workspace, "", instance, "", Map.of("instanceId", instance, "isServer", "true",
                "name", server.name(), "version", host.minecraftVersion(), "serverSoftware", edit.getServerSoftwareType(),
                "serverSoftwareCompatibility", String.join(",", edit.getServerSoftwareCompatibility()), "modLoader", edit.getModLoader().name()));
        var registration = new ControllerRegistration(workspace, ControllerWorkspaceKind.INSTANCE, "remotely", server.name(), root.toString(),
                device.deviceId().toString(), profile, features, new ControllerPolicy(true, true), verified);
        try { minecraft.enableHistory(root, state, worker); }
        catch (RuntimeException unavailable) { diagnostics.accept("RemotelyLink Player History Is Unavailable. " + unavailable.getMessage()); }
        PluginServices newServices = new PluginServices(minecraft, registration, host, files, nativeFiles, root,
                state.resolve("hosted").resolve(device.deviceId().toString()), clock, scheduler, this::active, diagnostics);
        OwnerControls newControls;
        try {
            newControls = new OwnerControls(runtime, () -> newServices.workspace().binding(), devices::authorizeHostControl, this::active, clock, worker,
                    state.resolve("owner-receipts").resolve(device.deviceId().toString()));
        } catch (IOException | RuntimeException failure) {
            newServices.close();
            throw failure;
        }
        PlayerAccess playerAccess = new PlayerAccess(() -> newServices.workspace().binding(), clock, scheduler, worker, this::active);
        CapabilityCollaborationExecution newExecution = new CapabilityCollaborationExecution(minecraft, files,
                CollaborationNativeFiles.local(files, root), minecraft, minecraft.console(), (authorization, action, path) -> {
                    requireActive();
                    if (playerAccess.owns(authorization)) playerAccess.require(authorization);
                    else if (!runtime.isCurrent(authorization)) throw new SecurityException("Original Collaboration Authority Ended");
                }, clock, scheduler) {
            @Override public Async<Void> prepare() { return minecraft.prepare(); }
            @Override public Async<Appearance> appearance() {
                return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
                    try { return newServices.appearance(); }
                    catch (IOException failure) { throw new CompletionException(failure); }
                }, worker));
            }
        };
        newExecution.services(newServices.collaboration(runtime, playerAccess, clock, scheduler));
        playerAccess.install(newExecution, newServices);
        controls = newControls;
        services = newServices;
        execution = newExecution;
        players = playerAccess;
        return server;
    }

    PlayerControllerSession openPlayer(UUID player, BooleanSupplier connected, List<Scope> scopes) {
        requireActive();
        PlayerAccess access = players;
        if (boundServer == null || access == null) throw new SecurityException("RemotelyLink Player Access Is Unavailable");
        return access.open(player, connected, scopes);
    }

    private synchronized CompletableFuture<Void> channel() {
        requireActive();
        if (ownerChannel != null && ownerChannel.current()) return CompletableFuture.completedFuture(null);
        if (ownerChannel != null) { ownerChannel.close(); ownerChannel = null; }
        return JvmAsyncBridge.toFuture(devices.openHostControl(device, controls)).thenAccept(channel -> {
            synchronized (this) {
                if (!active()) { channel.close(); throw new SecurityException("RemotelyLink Hosting Has Ended"); }
                ownerChannel = channel;
            }
        });
    }

    private boolean matches(Server server) {
        ControllerAssociation current = association;
        return "PLUGIN".equals(server.kind()) && device.resourceId().equals(server.id()) && device.ownerId().toString().equals(server.ownerId())
                && ("plugin:" + device.deviceId()).equals(server.sourceId())
                && (current == null || current.sourceId().equals(server.sourceId()));
    }

    private boolean active() {
        ControllerAssociation current = association;
        if (retired || !controllerActive.getAsBoolean() || current == null) return false;
        try { devices.requireHosting(device, current); return true; }
        catch (IOException retiredGrant) { return false; }
    }

    private void requireActive() {
        if (!active()) throw new SecurityException("RemotelyLink Hosting Authority Changed");
    }

    CompletableFuture<Void> retire() {
        Async<Void> owners;
        PlayerAccess access;
        synchronized (this) {
            if (!retired) {
                retired = true;
                minecraft.close();
                if (ownerChannel != null) { ownerChannel.close(); ownerChannel = null; }
            }
            owners = controls == null ? Async.completed(null) : controls.retire();
            access = players;
        }
        Async<Void> playerDrain = access == null ? Async.completed(null) : access.retire();
        return JvmAsyncBridge.toFuture(Async.allOf(runtime.drainedClose(), owners, playerDrain)).thenRun(() -> {
            PluginServices released;
            synchronized (this) { released = services; services = null; }
            try { if (released != null) released.close(); }
            finally { minecraft.finishHistory(); }
        }).whenComplete((ignored, failure) -> {
            try { files.close(); }
            catch (IOException cleanup) { diagnostics.accept("RemotelyLink Could Not Close The Server Mount Check. " + cleanup.getMessage()); }
        });
    }

    private static String id(String kind, String identity) {
        return UUID.nameUUIDFromBytes((kind + ":" + identity).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static WebSocketTransport relay() {
        JvmWebSocketTransport sockets = new JvmWebSocketTransport();
        return new WebSocketTransport() {
            @Override public Async<BinaryWebSocket> connectAsync(String uri, Map<String, String> headers, BinaryWebSocketListener listener) {
                return sockets.connectAsync(uri, headers, listener);
            }
            @Override public Async<BinaryWebSocket> connectAsync(String uri, WebSocketOptions options, BinaryWebSocketListener listener) {
                return sockets.connectAsync(uri, options, listener);
            }
        };
    }
}
