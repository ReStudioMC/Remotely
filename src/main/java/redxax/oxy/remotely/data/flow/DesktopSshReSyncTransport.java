package redxax.oxy.remotely.data.flow;

import restudio.rebase.backend.feature.PortForwardFeature;
import restudio.rebase.backend.feature.PortForwardFeature.Forward;
import restudio.rebase.backend.impl.SshBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rebase.util.Executors;
import restudio.rebase.util.ssh.SSHManager.ConnectionBinding;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.websocket.BinaryWebSocket;
import restudio.rescreen.platform.websocket.BinaryWebSocketListener;
import restudio.rescreen.platform.websocket.WebSocketOptions;
import restudio.rescreen.platform.websocket.WebSocketTransport;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

record DesktopSshReSyncTransport(Instance instance, SshBackend backend, String stamp, String path,
                                ConnectionBinding connection) implements ReSyncFrameTransportFactory {
    DesktopSshReSyncTransport(Instance instance, SshBackend backend, String stamp, String path) {
        this(instance, backend, stamp, path, backend.captureConnection());
    }

    @Override public ReSyncFrameTransport create(String endpoint) {
        JvmWebSocketTransport socket = new JvmWebSocketTransport(ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES);
        return new ReSyncWebSocketFrameTransport(endpoint, new WebSocketTransport() {
            @Override public Async<BinaryWebSocket> connectAsync(String uri, Map<String, String> headers, BinaryWebSocketListener listener) {
                return connectAsync(uri, WebSocketOptions.headers(headers), listener);
            }

            @Override public Async<BinaryWebSocket> connectAsync(String uri, WebSocketOptions options, BinaryWebSocketListener listener) {
                return connect(socket, uri, options, listener);
            }
        });
    }

    private Async<BinaryWebSocket> connect(WebSocketTransport transport, String uri, WebSocketOptions options, BinaryWebSocketListener listener) {
        Async<BinaryWebSocket> result = Async.pending();
        AtomicReference<Async<BinaryWebSocket>> connecting = new AtomicReference<>();
        AtomicReference<Forward> forward = new AtomicReference<>();
        Runnable release = () -> {
            Forward closing = forward.getAndSet(null);
            if (closing != null) Executors.STREAMS.execute(() -> {
                try { closing.close(); } catch (IOException ignored) { }
            });
        };
        result.onCancel(() -> {
            Async<BinaryWebSocket> pending = connecting.get();
            if (pending != null) pending.cancel();
            release.run();
        });
        try {
            Executors.IO.execute(() -> {
                try {
                    if (result.isCancelled()) return;
                    URI selected = URI.create(uri);
                    String host = selected.getHost();
                    int port = selected.getPort();
                    if (!"ws".equalsIgnoreCase(selected.getScheme()) || port < 1 || port > 65535 || !loopback(host)) {
                        throw new IOException("The ReSync SSH Listener Is Invalid");
                    }
                    check();
                    PortForwardFeature access = backend.getFeature(PortForwardFeature.class)
                        .orElseThrow(() -> new IOException("The ReSync SSH Tunnel Is Unavailable"));
                    Forward opened = access.open("[::1]".equals(host) ? "::1" : host, port);
                    forward.set(opened);
                    if (result.isCancelled()) { release.run(); return; }
                    check();
                    String address = "ws://127.0.0.1:" + opened.localPort() + selected.getRawPath()
                        + (selected.getRawQuery() == null ? "" : "?" + selected.getRawQuery());
                    Async<BinaryWebSocket> pending = transport.connectAsync(address, options, new BinaryWebSocketListener() {
                        @Override public void onOpen(BinaryWebSocket value) {
                            try {
                                check();
                                if (result.isCancelled()) throw new Async.Cancellation();
                                listener.onOpen(value);
                            } catch (Exception failure) {
                                try { value.close(1000, "ReSync SSH Connection Changed"); }
                                finally { release.run(); result.fail(failure); }
                            }
                        }

                        @Override public void onText(String text) { listener.onText(text); }
                        @Override public Async<Void> onBinaryAsync(byte[] bytes) { return listener.onBinaryAsync(bytes); }
                        @Override public void onClose(int code, String reason) { release.run(); listener.onClose(code, reason); }
                        @Override public void onError(Throwable error) { release.run(); listener.onError(error); }
                        @Override public void onTerminated() { release.run(); listener.onTerminated(); }
                    });
                    connecting.set(pending);
                    if (result.isCancelled()) pending.cancel();
                    pending.whenComplete((value, failure) -> {
                        if (failure != null) { release.run(); result.fail(failure); }
                        else if (!result.complete(value) && result.isCancelled()) value.close(1000, "ReSync SSH Connection Cancelled");
                    });
                } catch (Exception failure) { release.run(); result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @Override public boolean current() {
        return connection.current() && instance.currentBackend() == backend && path.equals(instance.getPath()) && stamp.equals(instance.backendStamp());
    }

    private void check() throws IOException {
        if (!current()) throw new IOException("Reconnect This SSH Host Before Opening ReSync");
    }

    @Override public boolean equals(Object other) {
        return other instanceof DesktopSshReSyncTransport route && instance == route.instance && backend == route.backend
            && stamp.equals(route.stamp) && path.equals(route.path) && connection.sameSession(route.connection);
    }

    @Override public int hashCode() {
        return Objects.hash(System.identityHashCode(instance), System.identityHashCode(backend), stamp, path);
    }

    private static boolean loopback(String host) {
        return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host) || "::1".equals(host);
    }
}
