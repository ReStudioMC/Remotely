package redxax.oxy.remotely.web.platform;

import org.junit.jupiter.api.Test;
import restudio.rebase.restudio.live.LiveSession;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.websocket.BinaryWebSocket;
import restudio.rescreen.platform.websocket.BinaryWebSocketListener;
import restudio.rescreen.platform.websocket.WebSocketOptions;
import restudio.rescreen.platform.websocket.WebSocketTransport;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowserConsoleTransportTest {
    @Test
    void authenticatesBeforeLineInputAndUsesTheConsoleProtocol() throws IOException {
        Socket socket = new Socket();
        List<String> output = new ArrayList<>();
        LiveSession session = session(socket);
        BrowserConsoleTransport transport = new BrowserConsoleTransport(session, () -> {});
        transport.start(output::add, ignored -> {});

        assertFalse(transport.capability().supportsLineInput());
        assertThrows(IOException.class, () -> transport.write("list\r"));
        socket.listener.onText("{\"event\":\"auth success\",\"args\":[]}");
        assertTrue(transport.isConnected());
        assertTrue(transport.capability().supportsLineInput());
        assertFalse(transport.capability().supportsControlInput());
        assertFalse(transport.capability().supportsResize());
        socket.messages.clear();
        transport.write("li");
        transport.write("st\r\nversion\n");
        assertEquals(List.of("list", "version"), socket.messages.stream()
                .map(BrowserJson::object).map(value -> value.getAsJsonArray("args").get(0).getAsString()).toList());
        assertTrue(socket.messages.stream().allMatch(value -> "send command".equals(BrowserJson.string(BrowserJson.object(value), "event"))));
        socket.listener.onText("{\"event\":\"console output\",\"args\":[\"Paper Ready\"]}");
        assertEquals(List.of("Paper Ready\r\n"), output);
        transport.close();
        session.close();
    }

    @Test
    void rejectsControlInputAndBoundsUnterminatedCommandsWithoutDispatch() throws IOException {
        Socket socket = new Socket();
        LiveSession session = session(socket);
        BrowserConsoleTransport transport = connected(session, socket);

        assertThrows(IOException.class, () -> transport.write("list\n\u0003"));
        assertTrue(socket.messages.isEmpty());
        transport.write("x".repeat(4096));
        assertThrows(IOException.class, () -> transport.write("y"));
        assertTrue(socket.messages.isEmpty());
        transport.write("\n");
        assertEquals(4096, BrowserJson.object(socket.messages.getFirst()).getAsJsonArray("args").get(0).getAsString().length());
        transport.close();
        assertThrows(IOException.class, () -> transport.write("list\n"));
        session.close();
    }

    @Test
    void closeFencesLateOutputAndPreservesSharedAdmission() {
        Async<BinaryWebSocket> pending = Async.pending();
        AtomicReference<BinaryWebSocketListener> listener = new AtomicReference<>();
        List<String> output = new ArrayList<>();
        LiveSession session = session((uri, headers, value) -> {
            listener.set(value);
            return pending;
        });
        BrowserConsoleTransport transport = new BrowserConsoleTransport(session, () -> {});
        transport.start(output::add, ignored -> {});
        transport.close();
        Socket late = new Socket();
        listener.get().onOpen(late);
        pending.complete(late);
        listener.get().onText("{\"event\":\"auth success\",\"args\":[]}");
        listener.get().onText("{\"event\":\"console output\",\"args\":[\"Old Lease Output\"]}");

        assertFalse(pending.isCancelled());
        assertTrue(late.isOpen());
        assertTrue(session.connected());
        assertFalse(transport.isConnected());
        assertTrue(output.isEmpty());
        session.close();
    }

    @Test
    void failedSendAndMalformedOutputCloseTheConsole() throws IOException {
        Socket socket = new Socket();
        LiveSession session = session(socket);
        BrowserConsoleTransport transport = connected(session, socket);
        socket.failSend = true;
        transport.write("list\n");
        assertFalse(transport.isConnected());
        assertFalse(socket.isOpen());
        session.close();

        Socket other = new Socket();
        LiveSession shared = session(other);
        BrowserConsoleTransport malformed = connected(shared, other);
        other.listener.onText("{\"event\":\"console output\",\"args\":[{}]}");
        assertFalse(malformed.isConnected());
        assertTrue(other.isOpen());
        assertTrue(shared.connected());
        shared.close();
    }

    private BrowserConsoleTransport connected(LiveSession session, Socket socket) {
        BrowserConsoleTransport transport = new BrowserConsoleTransport(session, () -> {});
        transport.start(ignored -> {}, ignored -> {});
        socket.listener.onText("{\"event\":\"auth success\",\"args\":[]}");
        socket.messages.clear();
        return transport;
    }

    private LiveSession session(Socket socket) {
        return session((uri, headers, listener) -> {
            socket.listener = listener;
            listener.onOpen(socket);
            return Async.completed(socket);
        });
    }

    private LiveSession session(WebSocketTransport transport) {
        return new LiveSession(() -> Async.completed(new LiveSession.Endpoint("wss://example.test/live", WebSocketOptions.empty(), "")),
                transport, TaskScheduler.direct(), () -> "account-a");
    }

    private static final class Socket implements BinaryWebSocket {
        private final List<String> messages = new ArrayList<>();
        private BinaryWebSocketListener listener;
        private boolean open = true;
        private boolean failSend;

        @Override
        public Async<Void> sendText(String text) {
            if (failSend) return Async.failed(new IOException("Disconnected"));
            messages.add(text);
            return Async.completed(null);
        }

        @Override
        public Async<Void> sendBinary(byte[] bytes) {
            return Async.failed(new IOException("Text Protocol Required"));
        }

        @Override
        public Async<Void> close(int statusCode, String reason) {
            open = false;
            return Async.completed(null);
        }

        @Override
        public boolean isOpen() {
            return open;
        }
    }
}
