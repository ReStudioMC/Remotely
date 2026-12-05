package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.collaboration.CollaborationReSyncHost;
import restudio.rebase.collaboration.CollaborationReSyncHost.RelayEndpoint;
import restudio.rebase.collaboration.CollaborationReSyncProfile;
import restudio.rebase.collaboration.CollaborationService.Identity;
import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rebase.resync.ReSyncFrameCodec;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.websocket.BinaryWebSocket;
import restudio.rescreen.platform.websocket.BinaryWebSocketListener;
import restudio.rescreen.platform.websocket.WebSocketTransport;
import restudio.resync.protocol.ReSyncHandshakeCodec;
import restudio.resync.protocol.ReSyncHandshakeRequest;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static restudio.resync.protocol.ReSyncProtocolContract.CHANNEL_CONTROL_ID;
import static restudio.resync.protocol.ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES;
import static restudio.resync.protocol.ReSyncProtocolContract.MESSAGE_HANDSHAKE_REQUEST;
import static restudio.resync.protocol.ReSyncProtocolContract.MESSAGE_HANDSHAKE_RESPONSE;
import static restudio.resync.protocol.ReSyncProtocolContract.PROTOCOL_VERSION;

final class PluginReSyncBridge implements AutoCloseable {
    static final Set<String> ACTIONS = Set.of("resync.open", "resync.send", "resync.poll", "resync.close");
    private static final String UNAVAILABLE = "Local ReSync Is Unavailable Or Its API Key Was Rejected";
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final Map<String, CapabilityDescriptor> SUPPORTED = describe(true);
    private static final Map<String, CapabilityDescriptor> MISSING = describe(false);
    private final CollaborationReSyncProfile profile;
    private final CollaborationReSyncHost relay;
    private final Loopback sockets = new Loopback();
    private final Clock clock;
    private final TaskScheduler scheduler;
    private final BooleanSupplier active;
    private final String probeId = UUID.randomUUID().toString();
    private RelayEndpoint admitted;
    private Async<Boolean> refreshing;
    private long nextProbe;
    private boolean closed;

    PluginReSyncBridge(RootedFileSystem files, Path root, Clock clock, TaskScheduler scheduler, BooleanSupplier active) {
        this.clock = clock;
        this.scheduler = scheduler;
        this.active = active;
        profile = new CollaborationReSyncProfile(files, RemotePath.of(root.toAbsolutePath().normalize().toString().replace('\\', '/')),
                this::current, System.getenv("RESYNC_API_KEY"));
        relay = new CollaborationReSyncHost(this::endpoint, sockets, scheduler, clock);
    }

    synchronized boolean available() { return admitted != null && !closed; }

    Map<String, CapabilityDescriptor> capabilities() { return available() ? SUPPORTED : MISSING; }

    private static Map<String, CapabilityDescriptor> describe(boolean available) {
        Map<String, CapabilityDescriptor> result = new LinkedHashMap<>();
        for (String action : ACTIONS) result.put(action, available ? CapabilityDescriptor.supported(action) : CapabilityDescriptor.unavailable(action, UNAVAILABLE));
        return Map.copyOf(result);
    }

    Async<Boolean> refresh() { return refresh(false); }

    private Async<Boolean> refresh(boolean force) {
        Async<Boolean> result;
        synchronized (this) {
            if (!current()) return Async.completed(false);
            if (refreshing != null) return view(refreshing);
            if (!force && clock.millis() < nextProbe) return Async.completed(admitted != null);
            result = Async.pending();
            refreshing = result;
        }
        Async.supply(profile::get).thenCompose(value -> value).thenCompose(this::checkEndpoint).whenComplete((target, failure) -> {
            boolean available;
            synchronized (this) {
                if (refreshing != result) return;
                refreshing = null;
                available = failure == null && current();
                RelayEndpoint next = available ? target : null;
                if (admitted != null && !admitted.equals(next)) sockets.reset();
                admitted = next;
                nextProbe = clock.millis() + (available ? 60_000 : 5_000);
            }
            result.complete(available);
        });
        return view(result);
    }

    private Async<RelayEndpoint> endpoint() {
        return Async.supply(profile::get).thenCompose(value -> value).thenCompose(target -> {
            synchronized (this) {
                if (!current()) return Async.failed(new SecurityException("RemotelyLink Hosting Has Ended"));
                if (target.equals(admitted)) return Async.completed(target);
            }
            return refresh(true).thenApply(ready -> {
                synchronized (this) {
                    if (!ready || !current() || !target.equals(admitted)) throw new IllegalStateException(UNAVAILABLE);
                    return admitted;
                }
            });
        }).exceptionally(failure -> { throw new IllegalStateException(UNAVAILABLE); });
    }

    private static <T> Async<T> view(Async<T> source) {
        Async<T> copy = Async.pending();
        source.whenComplete((value, failure) -> {
            if (failure == null) copy.complete(value);
            else copy.fail(failure);
        });
        return copy;
    }

    private Async<RelayEndpoint> checkEndpoint(RelayEndpoint target) {
        if (serving(target)) return Async.completed(target);
        return verify(target).exceptionally(failure -> {
            if (serving(target)) return target;
            throw new IllegalStateException(UNAVAILABLE);
        });
    }

    private synchronized boolean serving(RelayEndpoint target) {
        return current() && target.equals(admitted) && sockets.hasOpenRelay();
    }

    private Async<RelayEndpoint> verify(RelayEndpoint target) {
        Async<RelayEndpoint> result = Async.pending();
        ReSyncFrameCodec frames = new ReSyncFrameCodec();
        ReSyncHandshakeCodec handshakes = new ReSyncHandshakeCodec();
        var timeout = scheduler.schedule(() -> result.fail(new IllegalStateException(UNAVAILABLE)), TIMEOUT);
        var connection = sockets.connect(target.url(), Map.of(), new BinaryWebSocketListener() {
            @Override public void onOpen(BinaryWebSocket socket) {
                byte[] request = handshakes.encodeRequest(new ReSyncHandshakeRequest(target.credential(), probeId, PROTOCOL_VERSION, "RemotelyLink", "[]", ""));
                socket.sendBinary(frames.encode(MESSAGE_HANDSHAKE_REQUEST, request, CHANNEL_CONTROL_ID, 0)).whenComplete((ignored, failure) -> {
                    if (failure != null) result.fail(new IllegalStateException(UNAVAILABLE));
                });
            }

            @Override public void onBinary(byte[] data) {
                if (result.isDone()) return;
                try {
                    var frame = frames.decode(data, null);
                    if (frame.channel() != CHANNEL_CONTROL_ID || frame.messageType() != MESSAGE_HANDSHAKE_RESPONSE) throw new IllegalArgumentException();
                    var response = handshakes.decodeResponse(frame.payload());
                    if (!response.success() || response.serverProtocolVersion() != PROTOCOL_VERSION) throw new IllegalArgumentException();
                    var server = JsonParser.parseString(response.capabilitiesJson()).getAsJsonObject().get("serverId");
                    if (server == null || !target.serverId().equals(server.getAsString())) throw new IllegalArgumentException();
                    result.complete(target);
                } catch (RuntimeException invalid) { result.fail(new IllegalStateException(UNAVAILABLE)); }
            }

            @Override public void onText(String text) { result.fail(new IllegalStateException(UNAVAILABLE)); }
            @Override public void onClose(int code, String reason) { result.fail(new IllegalStateException(UNAVAILABLE)); }
            @Override public void onError(Throwable failure) { result.fail(new IllegalStateException(UNAVAILABLE)); }
        }, false);
        connection.whenComplete((socket, failure) -> {
            if (failure != null) result.fail(new IllegalStateException(UNAVAILABLE));
        });
        result.whenComplete((value, failure) -> {
            timeout.cancel();
            if (!connection.isDone()) connection.cancel();
            else if (connection.failure() == null) connection.value().close(1000, "ReSync Probe Finished");
        });
        return result;
    }

    Async<JsonObject> invoke(Authorization authorization, ExecutionAdmission admission, String action, JsonObject arguments) {
        if (!current()) return Async.failed(new SecurityException("RemotelyLink Hosting Has Ended"));
        if (!ACTIONS.contains(action)) return Async.failed(new IllegalArgumentException("Invalid ReSync Action"));
        return relay.invoke(authorization, admission, action, arguments);
    }

    void messageLimit(Authorization authorization, int bytes) { if (current()) relay.messageLimit(authorization, bytes); }
    void identity(Authorization authorization, Identity identity) { if (current()) relay.identity(authorization, identity); }
    Async<Void> revoke(Authorization authorization) { return relay.revoke(authorization); }

    private synchronized boolean current() { return !closed && active.getAsBoolean(); }

    @Override public void close() {
        Async<Boolean> pending;
        synchronized (this) {
            closed = true;
            admitted = null;
            pending = refreshing;
            refreshing = null;
        }
        if (pending != null) pending.complete(false);
        profile.close();
        sockets.close();
    }

    private static final class Loopback implements WebSocketTransport, AutoCloseable {
        private final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NEVER).build();
        private final JvmWebSocketTransport sockets = new JvmWebSocketTransport(client, TIMEOUT, MAX_ENCODED_FRAME_BYTES);
        private final Set<Async<BinaryWebSocket>> pending = ConcurrentHashMap.newKeySet();
        private final Map<BinaryWebSocket, Boolean> open = new ConcurrentHashMap<>();
        private boolean closed;

        @Override public Async<BinaryWebSocket> connectAsync(String url, Map<String, String> headers, BinaryWebSocketListener listener) {
            return connect(url, headers, listener, true);
        }

        private synchronized Async<BinaryWebSocket> connect(String url, Map<String, String> headers, BinaryWebSocketListener listener, boolean relay) {
            URI uri = URI.create(url);
            if (closed || !"ws".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1 || uri.getPort() > 65535
                    || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null || !uri.getRawPath().isEmpty()) {
                return Async.failed(new IllegalArgumentException("Invalid Local ReSync Endpoint"));
            }
            var connection = sockets.connectAsync(url, headers, listener);
            pending.add(connection);
            connection.whenComplete((socket, failure) -> {
                synchronized (this) {
                    pending.remove(connection);
                    if (failure != null) return;
                    if (closed) { socket.close(1000, "Local ReSync Ended"); return; }
                    open.put(socket, relay);
                    socket.termination().whenComplete((ignored, ended) -> open.remove(socket));
                }
            });
            return connection;
        }

        boolean hasOpenRelay() { return open.entrySet().stream().anyMatch(entry -> entry.getValue() && entry.getKey().isOpen()); }

        synchronized void reset() {
            pending.forEach(Async::cancel);
            open.keySet().forEach(socket -> socket.close(1000, "Local ReSync Endpoint Changed"));
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            reset();
            client.shutdownNow();
        }
    }
}
