package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.util.BrowserSafeState.ReferenceValue;
import restudio.rebase.backend.feature.PortForwardFeature.Forward;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.websocket.BinaryWebSocket;
import restudio.rescreen.platform.websocket.BinaryWebSocketListener;
import restudio.rescreen.platform.websocket.WebSocketOptions;
import restudio.rescreen.platform.websocket.WebSocketTransport;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class SshReSyncFrameTransport {
    private SshReSyncFrameTransport() { }

    @FunctionalInterface
    public interface Forwarder {
        Async<Forward> open(String host, int port);
    }

    public static ReSyncFrameTransport create(String endpoint, WebSocketTransport sockets, Forwarder forwarder,
                                               BooleanSupplier current, Consumer<Runnable> release) {
        return new ReSyncWebSocketFrameTransport(endpoint, new WebSocketTransport() {
            @Override
            public Async<BinaryWebSocket> connectAsync(String uri, Map<String, String> headers, BinaryWebSocketListener listener) {
                return connectAsync(uri, WebSocketOptions.headers(headers), listener);
            }

            @Override
            public Async<BinaryWebSocket> connectAsync(String uri, WebSocketOptions options, BinaryWebSocketListener listener) {
                URI selected = URI.create(uri);
                String host = selected.getHost();
                int port = selected.getPort();
                if (!"ws".equalsIgnoreCase(selected.getScheme()) || port < 1 || port > 65535
                        || !("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host) || "::1".equals(host))) {
                    return Async.failed(new IOException("The ReSync SSH Listener Is Invalid"));
                }
                if (!current.getAsBoolean()) return Async.failed(new IOException("Reconnect This SSH Host Before Opening ReSync"));
                Async<BinaryWebSocket> result = Async.pending();
                ReferenceValue<Forward> forward = new ReferenceValue<>();
                ReferenceValue<Async<BinaryWebSocket>> connecting = new ReferenceValue<>();
                Runnable close = () -> {
                    Forward closing = forward.getAndSet(null);
                    if (closing != null) release.accept(() -> {
                        try { closing.close(); }
                        catch (IOException ignored) { }
                    });
                };
                result.onCancel(() -> {
                    Async<BinaryWebSocket> pending = connecting.get();
                    if (pending != null) pending.cancel();
                    close.run();
                });
                forwarder.open("[::1]".equals(host) ? "::1" : host, port).whenComplete((opened, failure) -> {
                    if (failure != null) { result.fail(failure); return; }
                    forward.set(opened);
                    if (result.isCancelled() || !current.getAsBoolean()) { close.run(); result.cancel(); return; }
                    try {
                        String address = "ws://127.0.0.1:" + opened.localPort() + selected.getRawPath()
                                + (selected.getRawQuery() == null ? "" : "?" + selected.getRawQuery());
                        Async<BinaryWebSocket> pending = sockets.connectAsync(address, options, new BinaryWebSocketListener() {
                            @Override public void onOpen(BinaryWebSocket value) {
                                if (result.isCancelled() || !current.getAsBoolean()) {
                                    value.close(1000, "ReSync SSH Connection Changed");
                                    close.run();
                                    result.cancel();
                                    return;
                                }
                                listener.onOpen(value);
                            }

                            @Override public void onText(String text) { listener.onText(text); }
                            @Override public Async<Void> onBinaryAsync(byte[] bytes) { return listener.onBinaryAsync(bytes); }
                            @Override public void onClose(int code, String reason) { close.run(); listener.onClose(code, reason); }
                            @Override public void onError(Throwable error) { close.run(); listener.onError(error); }
                            @Override public void onTerminated() { close.run(); listener.onTerminated(); }
                        });
                        connecting.set(pending);
                        if (result.isCancelled()) pending.cancel();
                        pending.whenComplete((value, error) -> {
                            if (error != null) { close.run(); result.fail(error); }
                            else if (!result.complete(value)) value.close(1000, "ReSync SSH Connection Cancelled");
                        });
                    } catch (RuntimeException error) { close.run(); result.fail(error); }
                });
                return result;
            }
        });
    }
}
