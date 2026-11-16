package redxax.oxy.remotely.data.flow;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import restudio.rebase.backend.impl.ReStudioWebSocketTlsPolicy;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import java.net.URI;
import java.nio.ByteBuffer;

public final class DesktopReSyncDirectSockets {
    private DesktopReSyncDirectSockets() {
    }

    public static void install() {
        ReSyncDirectSockets.connector = new ReSyncDirectSockets.Connector() {
            @Override
            public Object open(URI uri, ReSyncDirectSockets.Handler handler) {
                return socket(uri, null, handler);
            }

            @Override
            public Object openPinned(URI uri, String spkiFingerprint, ReSyncDirectSockets.Handler handler) {
                if (!"wss".equals(uri.getScheme()) || spkiFingerprint == null) {
                    throw new ReSyncDirectSockets.TlsFailure(null);
                }
                try {
                    WebSocketClient client = socket(uri, spkiFingerprint, handler);
                    client.setSocketFactory(ReStudioWebSocketTlsPolicy.pinnedSslContext(spkiFingerprint).getSocketFactory());
                    return client;
                } catch (RuntimeException failure) {
                    throw new ReSyncDirectSockets.TlsFailure(failure);
                }
            }

            private WebSocketClient socket(URI uri, String spkiFingerprint, ReSyncDirectSockets.Handler handler) {
                return new WebSocketClient(uri) {
                    @Override
                    protected void onSetSSLParameters(SSLParameters parameters) {
                        super.onSetSSLParameters(parameters);
                        if (spkiFingerprint != null) {
                            ReStudioWebSocketTlsPolicy.enforceHostnameVerification(parameters);
                        }
                    }

                    @Override
                    public void onOpen(ServerHandshake handshake) {
                        handler.onOpen(this);
                    }

                    @Override
                    public void onMessage(String message) {
                    }

                    @Override
                    public void onMessage(ByteBuffer bytes) {
                        handler.onMessage(this, bytes);
                    }

                    @Override
                    public void onClose(int code, String reason, boolean remote) {
                        handler.onClose(this, code, reason, remote);
                    }

                    @Override
                    public void onError(Exception exception) {
                        handler.onError(this, spkiFingerprint != null && exception instanceof SSLException
                            ? new ReSyncDirectSockets.TlsFailure(exception) : exception);
                    }
                };
            }

            @Override
            public void connect(Object socket) {
                if (socket instanceof WebSocketClient client) {
                    client.connect();
                }
            }

            @Override
            public void close(Object socket) {
                if (socket instanceof WebSocketClient client) {
                    client.close();
                }
            }

            @Override
            public boolean isOpen(Object socket) {
                return socket instanceof WebSocketClient client && client.isOpen();
            }

            @Override
            public void send(Object socket, byte[] frame) {
                if (socket instanceof WebSocketClient client) {
                    client.send(frame);
                }
            }
        };
    }
}
