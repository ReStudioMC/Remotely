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
import restudio.resync.protocol.ReSyncMessagePayloadCodec;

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
import static restudio.resync.protocol.ReSyncProtocolContract.MESSAGE_ERROR;
import static restudio.resync.protocol.ReSyncProtocolContract.MESSAGE_HANDSHAKE_REQUEST;
import static restudio.resync.protocol.ReSyncProtocolContract.MESSAGE_HANDSHAKE_RESPONSE;
import static restudio.resync.protocol.ReSyncProtocolContract.PROTOCOL_VERSION;

final class PluginReSyncBridge implements AutoCloseable {
    static final Set<String> ACTIONS = Set.of("resync.open", "resync.send", "resync.poll", "resync.close");
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final String INVALID_KEY = "Invalid API key";

    private enum Status {
        READY(""),
        UNAVAILABLE("Local ReSync Is Unavailable"),
        PROFILE("Local ReSync Configuration Or Server ID Is Unavailable. Check ReSync Startup In The Server Log"),
        OFFLINE("Local ReSync Is Offline Or Timed Out. Check ReSync Startup In The Server Log"),
        HANDSHAKE("Local ReSync Handshake Failed. Check The ReSync Version And Port"),
        IDENTITY("Local ReSync Server ID Does Not Match. Check The ReSync Configuration"),
        REJECTED("Local ReSync Rejected Its API Key");

        final String stamp;
        final String detail;
        final Map<String, CapabilityDescriptor> capabilities;

        Status(String detail) {
            stamp = "resync-" + name();
            this.detail = detail;
            Map<String, CapabilityDescriptor> result = new LinkedHashMap<>();
            for (String action : ACTIONS) result.put(action, detail.isEmpty() ? CapabilityDescriptor.supported(action) : CapabilityDescriptor.unavailable(action, detail));
            capabilities = Map.copyOf(result);
        }
    }

    private record Probe(RelayEndpoint endpoint, Status status) { }

    private final CollaborationReSyncProfile profile;
    private final CollaborationReSyncHost relay;
    private final Loopback sockets = new Loopback();
    private final Clock clock;
    private final TaskScheduler scheduler;
    private final BooleanSupplier active;
    private final String probeId = UUID.randomUUID().toString();
    private RelayEndpoint admitted;
    private Status status = Status.UNAVAILABLE;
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

    synchronized String capabilityStamp() { return status.stamp; }

    synchronized Map<String, CapabilityDescriptor> capabilities() { return status.capabilities; }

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
        loadProfile().thenCompose(this::checkEndpoint).whenComplete((probe, failure) -> {
            boolean available;
            synchronized (this) {
                if (refreshing != result) return;
                refreshing = null;
                status = !current() ? Status.UNAVAILABLE : failure != null ? Status.OFFLINE : probe.status();
                available = status == Status.READY;
                RelayEndpoint next = available ? probe.endpoint() : null;
                if (admitted != null && !admitted.equals(next)) sockets.reset();
                admitted = next;
                nextProbe = clock.millis() + (available ? 60_000 : 5_000);
            }
            result.complete(available);
        });
        return view(result);
    }

    private Async<RelayEndpoint> loadProfile() {
        return Async.supply(profile::get).thenCompose(value -> value).exceptionally(failure -> null);
    }

    private Async<RelayEndpoint> endpoint() {
        return loadProfile().thenCompose(target -> {
            if (target == null) return Async.failed(new IllegalStateException(Status.PROFILE.detail));
            synchronized (this) {
                if (!current()) return Async.failed(new SecurityException("RemotelyLink Hosting Has Ended"));
                if (target.equals(admitted)) return Async.completed(target);
            }
            return refresh(true).thenApply(ready -> {
                synchronized (this) {
                    if (!ready || !current() || !target.equals(admitted)) {
                        throw new IllegalStateException(status == Status.READY ? Status.UNAVAILABLE.detail : status.detail);
                    }
                    return admitted;
                }
            });
        });
    }

    private static <T> Async<T> view(Async<T> source) {
        Async<T> copy = Async.pending();
        source.whenComplete((value, failure) -> {
            if (failure == null) copy.complete(value);
            else copy.fail(failure);
        });
        return copy;
    }

    private Async<Probe> checkEndpoint(RelayEndpoint target) {
        if (target == null) return Async.completed(new Probe(null, Status.PROFILE));
        if (serving(target)) return Async.completed(new Probe(target, Status.READY));
        return verify(target).thenApply(outcome -> new Probe(target, outcome == Status.READY || serving(target) ? Status.READY : outcome));
    }

    private synchronized boolean serving(RelayEndpoint target) {
        return current() && target.equals(admitted) && sockets.hasOpenRelay();
    }

    private Async<Status> verify(RelayEndpoint target) {
        Async<Status> result = Async.pending();
        ReSyncFrameCodec frames = new ReSyncFrameCodec();
        ReSyncHandshakeCodec handshakes = new ReSyncHandshakeCodec();
        var timeout = scheduler.schedule(() -> result.complete(Status.OFFLINE), TIMEOUT);
        var connection = sockets.connect(target.url(), Map.of(), new BinaryWebSocketListener() {
            @Override public void onOpen(BinaryWebSocket socket) {
                byte[] request = handshakes.encodeRequest(new ReSyncHandshakeRequest(target.credential(), probeId, PROTOCOL_VERSION, "RemotelyLink", "[]", ""));
                socket.sendBinary(frames.encode(MESSAGE_HANDSHAKE_REQUEST, request, CHANNEL_CONTROL_ID, 0)).whenComplete((ignored, failure) -> {
                    if (failure != null) result.complete(Status.OFFLINE);
                });
            }

            @Override public void onBinary(byte[] data) {
                if (result.isDone()) return;
                try {
                    var frame = frames.decode(data, null);
                    if (frame.channel() != CHANNEL_CONTROL_ID) throw new IllegalArgumentException();
                    if (frame.messageType() == MESSAGE_ERROR) {
                        var error = ReSyncMessagePayloadCodec.decodeError(frame.payload());
                        result.complete(error.code() == 401 && INVALID_KEY.equals(error.message()) ? Status.REJECTED : Status.HANDSHAKE);
                        return;
                    }
                    if (frame.messageType() != MESSAGE_HANDSHAKE_RESPONSE) throw new IllegalArgumentException();
                    var response = handshakes.decodeResponse(frame.payload());
                    if (!response.success() || response.serverProtocolVersion() != PROTOCOL_VERSION) throw new IllegalArgumentException();
                    var server = JsonParser.parseString(response.capabilitiesJson()).getAsJsonObject().get("serverId");
                    result.complete(server != null && target.serverId().equals(server.getAsString()) ? Status.READY : Status.IDENTITY);
                } catch (RuntimeException invalid) { result.complete(Status.HANDSHAKE); }
            }

            @Override public void onText(String text) { result.complete(Status.HANDSHAKE); }
            @Override public void onClose(int code, String reason) {
                if (code == 1006) result.complete(Status.OFFLINE);
                else result.complete(code == 1008 && INVALID_KEY.equals(reason) ? Status.REJECTED : Status.HANDSHAKE);
            }
            @Override public void onError(Throwable failure) { result.complete(Status.OFFLINE); }
        }, false);
        connection.whenComplete((socket, failure) -> {
            if (failure != null) result.complete(Status.OFFLINE);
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
            status = Status.UNAVAILABLE;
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
