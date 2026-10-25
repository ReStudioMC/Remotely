package redxax.oxy.remotely.web.platform;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.TerminalCapability;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;
import restudio.rebase.restudio.live.LiveSession;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

final class BrowserConsoleTransport implements TerminalTransport {
    private final LiveSession session;
    private final Runnable removeAction;
    private final StringBuilder input = new StringBuilder();
    private Consumer<String> output;
    private Consumer<String> disconnect;
    private AutoCloseable outputSubscription;
    private AutoCloseable stateSubscription;
    private boolean started;
    private boolean closed;

    BrowserConsoleTransport(LiveSession session, Runnable removeAction) {
        this.session = Objects.requireNonNull(session);
        this.removeAction = Objects.requireNonNull(removeAction);
    }

    @Override
    public synchronized int read(char[] buffer, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        return closed ? -1 : 0;
    }

    @Override
    public synchronized void write(byte[] bytes) throws IOException {
        if (!isConnected()) throw new IOException("Server Console Is Disconnected");
        if (bytes == null || bytes.length == 0) return;
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (value.length() > 65_536 || value.chars().anyMatch(character -> character == 0x7f
                || character < 0x20 && character != '\r' && character != '\n')) throw new IOException("Server Command Is Invalid");
        int length = input.length();
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            length = character == '\r' || character == '\n' ? 0 : length + 1;
            if (length > 4096) throw new IOException("Server Command Is Invalid");
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character != '\r' && character != '\n') {
                input.append(character);
                continue;
            }
            String command = input.toString();
            input.setLength(0);
            if (command.isBlank()) continue;
            session.sendLegacy("send command", List.of(command)).whenComplete((ignored, failure) -> {
                if (failure != null) terminate("Server Command Failed");
            });
            if (closed) return;
        }
    }

    @Override
    public synchronized boolean isConnected() {
        return started && !closed && session.connected();
    }

    @Override
    public synchronized TerminalCapability capability() {
        return isConnected() ? TerminalCapability.lineCommand() : TerminalCapability.outputOnly();
    }

    @Override
    public boolean pushBased() {
        return true;
    }

    @Override
    public synchronized void start(Consumer<String> output, Consumer<String> disconnect) {
        this.output = Objects.requireNonNull(output);
        this.disconnect = Objects.requireNonNull(disconnect);
        if (closed || started) return;
        started = true;
        try {
            AutoCloseable nextOutput = session.legacy("console output", this::onOutputMessage);
            if (closed) {
                release(nextOutput);
                return;
            }
            outputSubscription = nextOutput;
            AutoCloseable nextState = session.onState(connected -> {
                synchronized (this) {
                    if (closed) return;
                    if (!connected) {
                        input.setLength(0);
                    }
                }
            });
            if (closed) {
                release(nextState);
                return;
            }
            stateSubscription = nextState;
            session.start();
        } catch (RuntimeException failure) {
            terminate("Server Console Connection Failed");
        }
    }

    private synchronized void onOutputMessage(JsonObject message) {
        if (closed || !started) return;
        try {
            JsonElement args = message.get("args");
            if (args == null || !args.isJsonArray()) throw new IllegalArgumentException("Console Output Is Invalid");
            for (JsonElement line : args.getAsJsonArray()) {
                if (!line.isJsonPrimitive()) throw new IllegalArgumentException("Console Output Is Invalid");
                if (output != null) output.accept(line.getAsString() + "\r\n");
                if (closed) return;
            }
        } catch (RuntimeException failure) {
            terminate("Server Console Frame Is Invalid");
        }
    }

    @Override
    public synchronized void onOutput(Consumer<String> listener) {
        output = listener;
    }

    @Override
    public synchronized void onDisconnect(Consumer<String> listener) {
        disconnect = listener;
    }

    @Override
    public void resize(TerminalSize size) {
    }

    @Override
    public int waitFor() {
        return 0;
    }

    @Override
    public synchronized boolean ready() {
        return isConnected();
    }

    @Override
    public String name() {
        return "Server Console";
    }

    @Override
    public void close() {
        terminate("Server Console Closed");
    }

    private synchronized void terminate(String reason) {
        if (closed) return;
        closed = true;
        input.setLength(0);
        release(outputSubscription);
        release(stateSubscription);
        outputSubscription = null;
        stateSubscription = null;
        removeAction.run();
        if (disconnect != null) disconnect.accept(reason);
    }

    private static void release(AutoCloseable subscription) {
        if (subscription == null) return;
        try {
            subscription.close();
        } catch (Exception ignored) {
        }
    }
}
