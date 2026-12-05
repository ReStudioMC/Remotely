package redxax.oxy.remotely.ssh;

import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncFrameTransport;
import redxax.oxy.remotely.data.flow.SshReSyncFrameTransport;
import redxax.oxy.remotely.ui.settings.controllers.ReSyncServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.collaboration.CollaborationReSyncProfile;
import restudio.rebase.content.ContentFileModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.websocket.WebSocketTransport;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;

import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

public final class SshHostReSync implements AutoCloseable {
    public static final String WEB_UNAVAILABLE = "This Host Requires An SSH Connection For ReSync. Open It In Remotely Desktop Or Android";
    private final FlowManager flows;
    private final String label;
    private final BooleanSupplier current;
    private final CollaborationReSyncProfile profile;
    private final WebSocketTransport sockets;
    private final SshReSyncFrameTransport.Forwarder forwarder;
    private final Consumer<Runnable> release;
    private volatile Connection connection;
    private Async<Connection> opening;
    private boolean closed;

    public SshHostReSync(FlowManager flows, String label, Function<ContentFileModels.Query, Async<ContentFileModels.View>> files,
                         BooleanSupplier current, WebSocketTransport sockets,
                         SshReSyncFrameTransport.Forwarder forwarder, Consumer<Runnable> release) {
        this.flows = Objects.requireNonNull(flows);
        this.label = label;
        this.current = current;
        this.sockets = sockets;
        this.forwarder = forwarder;
        this.release = release;
        profile = new CollaborationReSyncProfile(profileFiles(files), current);
    }

    private static CollaborationReSyncProfile.Files profileFiles(Function<ContentFileModels.Query, Async<ContentFileModels.View>> files) {
        return new CollaborationReSyncProfile.Files() {
            @Override
            public Async<RootedFileSystem.Metadata> stat(RemotePath path) {
                return file(files, ContentFileModels.QueryKind.STAT, path, 0).thenApply(result -> {
                    var selected = result.selected();
                    var kind = !selected.exists() ? RootedFileSystem.Kind.MISSING : selected.regular() ? RootedFileSystem.Kind.FILE
                            : selected.directory() ? RootedFileSystem.Kind.DIRECTORY : RootedFileSystem.Kind.OTHER;
                    return new RootedFileSystem.Metadata(path, kind, Long.parseLong(selected.bytes()),
                            Long.parseLong(selected.modified()), selected.identity());
                });
            }

            @Override
            public Async<RootedFileSystem.TextSnapshot> read(RemotePath path, int maximum) {
                return file(files, ContentFileModels.QueryKind.BOUNDED_TEXT, path, maximum).thenApply(result -> {
                    if (result.truncated()) throw new IllegalStateException("ReSync Configuration Is Too Large");
                    return new RootedFileSystem.TextSnapshot(result.selected().exists(), result.text(), Integer.parseInt(result.selected().bytes()),
                            result.selected().identity());
                });
            }
        };
    }

    private static Async<ContentFileModels.View> file(Function<ContentFileModels.Query, Async<ContentFileModels.View>> files,
                                                      ContentFileModels.QueryKind kind, RemotePath path, int bytes) {
        String relative = RemotePath.root().relativize(path).asString();
        return files.apply(new ContentFileModels.Query(kind, List.of(relative), bytes, false)).thenApply(result -> {
            if (!relative.equals(result.selected().path())) throw new SecurityException("The ReSync Configuration File Changed");
            return result;
        });
    }

    private synchronized Async<Connection> ensure() {
        if (closed || !current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        Connection existing = connection;
        if (existing != null && existing.transport().isOpen() && token() != null) return Async.completed(existing);
        if (opening != null) return observe(opening);
        if (existing != null) existing.transport().close();
        connection = null;
        Async<Connection> pending = Async.pending();
        opening = pending;
        profile.get().thenCompose(endpoint -> {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            ReSyncFrameTransport transport = SshReSyncFrameTransport.create(endpoint.url(), sockets, forwarder, current, release);
            return flows.connectNetworkReSync(endpoint.serverId(), endpoint.credential(), transport, current)
                    .thenCompose(ignored -> flows.awaitFlowClientConnected(endpoint.serverId(), false)).thenApply(readiness -> {
                        if (readiness != ReSyncFlowClient.ReadinessState.READY || !current.getAsBoolean()
                                || flows.networkConnectionToken(endpoint.serverId(), transport) == null) {
                            throw new IllegalStateException("The SSH ReSync Connection Is Not Ready");
                        }
                        return new Connection(endpoint.serverId(), transport);
                    }).whenComplete((value, failure) -> { if (failure != null) transport.close(); });
        }).whenComplete((value, failure) -> finish(pending, value, failure));
        return observe(pending);
    }

    private synchronized void finish(Async<Connection> pending, Connection value, Throwable failure) {
        if (opening != pending || closed || !current.getAsBoolean()) {
            if (value != null) value.transport().close();
            pending.cancel();
            return;
        }
        opening = null;
        if (failure != null) pending.fail(failure);
        else {
            connection = value;
            pending.complete(value);
        }
    }

    private static Async<Connection> observe(Async<Connection> pending) {
        Async<Connection> result = Async.pending();
        pending.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    public Async<Void> studio(BooleanSupplier active) {
        return ensure().thenCompose(value -> flows.openNetworkReSyncStudio(value.serverId(), label, value.transport(),
                () -> current.getAsBoolean() && active.getAsBoolean()));
    }

    public ServerLiveSettingsProvider settings() {
        return new ReSyncServerLiveSettingsProvider(flows, this::serverId, owner -> owner != null && owner.equals(token())) {
            private volatile boolean connecting;
            private volatile String reason = "ReSync Is Not Connected";

            @Override public String status() { return connected() ? super.status() : reason; }

            @Override
            public Availability availability(Capability capability) {
                return connected() ? super.availability(capability) : new Availability(connecting ? Status.LOADING : Status.UNAVAILABLE, reason);
            }

            @Override
            public void connect() {
                if (connected()) { super.connect(); return; }
                if (connecting || !current.getAsBoolean()) return;
                connecting = true;
                reason = "Connecting To ReSync";
                ensure().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                    connecting = false;
                    if (failure == null) super.connect();
                    else if (!(failure instanceof Async.Cancellation)) {
                        reason = NotificationDetails.describe(failure);
                        new Notification.Builder().message("ReSync Connection Failed").description(reason).cause(failure)
                                .type(Notification.Type.ERROR).build();
                    }
                }));
            }
        };
    }

    private String serverId() {
        Connection selected = connection;
        return selected == null ? "" : selected.serverId();
    }

    private FlowManager.ServerConnectionToken token() {
        Connection selected = connection;
        return selected == null || !current.getAsBoolean() ? null : flows.networkConnectionToken(selected.serverId(), selected.transport());
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        profile.close();
        Connection former = connection;
        connection = null;
        if (former != null) former.transport().close();
        Async<Connection> pending = opening;
        opening = null;
        if (pending != null) pending.cancel();
    }

    private record Connection(String serverId, ReSyncFrameTransport transport) { }
}
