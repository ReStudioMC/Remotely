package redxax.oxy.remotely.hosted;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.TerminalCapability;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;
import restudio.rebase.restudio.live.LiveSession;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class ReactorTerminal implements TerminalTransport {
    private static final int MAX_BUFFER = 1024 * 1024;
    private final LiveSession session;
    private final BooleanSupplier authority;
    private final String name;
    private final Consumer<ReactorTerminal> removed;
    private final ArrayDeque<String> pending = new ArrayDeque<>();
    private AutoCloseable outputSubscription;
    private AutoCloseable stateSubscription;
    private Consumer<String> output;
    private Consumer<String> disconnected;
    private int buffered;
    private boolean closed;
    private String reason = "Disconnected";

    public ReactorTerminal(LiveSession session, BooleanSupplier authority, String serverId) {
        this(session, authority, serverId, ignored -> { });
    }

    public ReactorTerminal(LiveSession session, BooleanSupplier authority, String serverId, Consumer<ReactorTerminal> removed) {
        this.session = Objects.requireNonNull(session);
        this.authority = Objects.requireNonNull(authority);
        this.removed = Objects.requireNonNull(removed);
        name = "Reactor " + serverId;
    }

    public TerminalSession open(TerminalSize size) {
        synchronized (this) {
            if (closed || outputSubscription != null) throw new IllegalStateException("Reactor Terminal Is Already Open");
            if (session.closed() || !authority.getAsBoolean()) throw new IllegalStateException("The Server Connection Has Ended");
            try {
                outputSubscription = session.legacy("console output", this::receive);
                AutoCloseable subscription = session.onState(this::state);
                if (closed) {
                    close(subscription);
                    throw new IllegalStateException("The Server Connection Has Ended");
                }
                stateSubscription = subscription;
                session.start();
            } catch (RuntimeException failure) {
                close();
                throw failure;
            }
        }
        return TerminalSession.of(this, size);
    }

    private void receive(JsonObject message) {
        if (!authority.getAsBoolean()) { terminate("The Server Account Changed"); return; }
        JsonArray args = message.has("args") && message.get("args").isJsonArray() ? message.getAsJsonArray("args") : null;
        if (args == null) return;
        for (JsonElement value : args) {
            if (value == null || !value.isJsonPrimitive()) continue;
            publish(value.getAsString() + "\r\n");
        }
    }

    private void publish(String text) {
        Consumer<String> listener;
        synchronized (this) {
            if (closed) return;
            listener = output;
            if (listener == null) {
                if (text.length() > MAX_BUFFER - buffered) { terminate("Reactor Console Buffer Is Full"); return; }
                pending.addLast(text);
                buffered += text.length();
                return;
            }
        }
        listener.accept(text);
    }

    private void state(boolean ready) {
        synchronized (this) {
            if (closed) return;
        }
        if (!authority.getAsBoolean() || session.closed()) terminate("The Server Connection Has Ended");
    }

    @Override public int read(char[] buffer, int offset, int length) throws IOException { throw new IOException("Reactor Console Uses Push Output"); }
    @Override public TerminalCapability capability() { return TerminalCapability.outputOnly(); }
    @Override public boolean pushBased() { return true; }
    @Override public synchronized boolean isConnected() { return !closed && authority.getAsBoolean(); }
    @Override public synchronized boolean ready() { return !closed && authority.getAsBoolean() && session.connected() && (output != null || !pending.isEmpty()); }
    @Override public String name() { return name; }

    @Override
    public void write(byte[] bytes) throws IOException {
        throw new IOException("Use The Server Command Input");
    }

    @Override
    public void resize(TerminalSize size) {
        Objects.requireNonNull(size);
    }

    @Override
    public synchronized int waitFor() throws InterruptedException {
        while (!closed) wait();
        return 0;
    }

    @Override
    public void start(Consumer<String> output, Consumer<String> disconnect) {
        List<String> bufferedOutput;
        boolean ended;
        synchronized (this) {
            this.output = output;
            disconnected = disconnect;
            bufferedOutput = List.copyOf(pending);
            pending.clear();
            buffered = 0;
            ended = closed;
        }
        if (output != null) bufferedOutput.forEach(output);
        if (ended && disconnect != null) disconnect.accept(reason);
    }

    @Override public synchronized void onOutput(Consumer<String> listener) { output = listener; }
    @Override public synchronized void onDisconnect(Consumer<String> listener) { disconnected = listener; }

    private void terminate(String reason) {
        Consumer<String> listener;
        AutoCloseable outputs;
        AutoCloseable states;
        synchronized (this) {
            if (closed) return;
            closed = true;
            this.reason = reason == null ? "Disconnected" : reason;
            outputs = outputSubscription;
            states = stateSubscription;
            outputSubscription = null;
            stateSubscription = null;
            pending.clear();
            buffered = 0;
            listener = disconnected;
            notifyAll();
        }
        try { close(outputs); }
        finally {
            try { close(states); }
            finally {
                try { removed.accept(this); }
                finally { if (listener != null) listener.accept(this.reason); }
            }
        }
    }

    @Override public void close() { terminate("Disconnected"); }

    private static void close(AutoCloseable value) {
        if (value == null) return;
        try { value.close(); }
        catch (RuntimeException failure) { throw failure; }
        catch (Exception failure) { throw new IllegalStateException("Could Not Close The Reactor Console", failure); }
    }
}
