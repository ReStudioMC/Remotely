package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonObject;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.TerminalCapability;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

public final class CollaborationTerminalProvider implements TerminalSessionProvider, AutoCloseable {
    private final CollaborationGuestTarget target;
    private final Set<Output> sessions = new LinkedHashSet<>();
    private volatile boolean closed;

    public CollaborationTerminalProvider(CollaborationGuestTarget target) {
        this.target = Objects.requireNonNull(target);
    }

    @Override public TerminalSession open(TerminalSize size) {
        Objects.requireNonNull(size);
        if (closed) throw new IllegalStateException("Collaboration Terminal Closed");
        CapabilityDescriptor capability = target.capabilities().action("terminal.view");
        if (!capability.available()) throw new UnsupportedOperationException(capability.detail());
        Output output = new Output();
        synchronized (sessions) {
            if (closed || sessions.size() >= 16) throw new IllegalStateException("Shared Terminal Limit Reached");
            sessions.add(output);
        }
        TerminalSession session = new TerminalSession(target.sessionId() + ":" + target.authorization().generation(), output, size);
        output.admit();
        return session;
    }

    public Async<Void> sendCommand(String command) {
        try {
            if (closed || !target.active()) return Async.failed(new IllegalStateException("Collaboration Session Has Ended"));
            if (command == null || command.isBlank() || command.length() > 8192 || command.getBytes(StandardCharsets.UTF_8).length > 8192) throw new IllegalArgumentException("Enter A Command Of At Most 8192 Bytes");
            for (int index = 0; index < command.length(); index++) if (Character.isISOControl(command.charAt(index))) throw new IllegalArgumentException("Shared Commands Must Be A Single Line");
            JsonObject arguments = new JsonObject();
            arguments.addProperty("surface", "terminal");
            arguments.addProperty("command", command);
            return target.request("terminal.sendCommand", "/", arguments).thenApply(ignored -> null);
        } catch (Throwable failure) { return Async.failed(failure); }
    }

    public void output(String text) {
        if (closed || !target.active() || !target.capabilities().action("terminal.view").available()) return;
        if (text == null || text.length() > target.maxMessageBytes()) throw new IllegalArgumentException("Shared Terminal Output Is Too Large");
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > target.maxMessageBytes()) throw new IllegalArgumentException("Shared Terminal Output Is Too Large");
        List<Output> listeners;
        synchronized (sessions) { listeners = List.copyOf(sessions); }
        for (Output output : listeners) output.deliver(text, bytes);
    }

    void failed(String reason) {
        if (closed || !target.active()) return;
        if (reason.isBlank() || reason.length() > 200) throw new IllegalArgumentException("Console Failure Is Invalid");
        List<Output> listeners;
        synchronized (sessions) { listeners = List.copyOf(sessions); }
        for (Output output : listeners) output.stop(new IllegalStateException(reason), reason);
    }

    @Override public void close() {
        List<Output> previous;
        synchronized (sessions) {
            if (closed) return;
            closed = true;
            previous = List.copyOf(sessions);
            sessions.clear();
        }
        previous.forEach(Output::close);
    }

    private record Chunk(String text, int bytes) { }

    private final class Output implements TerminalTransport {
        private final ArrayDeque<Chunk> queue = new ArrayDeque<>();
        private Consumer<String> output;
        private Consumer<String> disconnect;
        private Async<JsonObject> admission;
        private Throwable failure;
        private String reason = "Collaboration Terminal Closed";
        private int queuedBytes;
        private boolean admitted;
        private boolean disposed;
        private boolean draining;
        private boolean reported;
        private boolean disconnected;

        private void admit() {
            synchronized (this) { if (disposed) return; }
            JsonObject arguments = new JsonObject();
            arguments.addProperty("surface", "terminal");
            Async<JsonObject> operation = target.request("terminal.view", "/", arguments);
            boolean cancel;
            synchronized (this) { admission = operation; cancel = disposed; }
            if (cancel) operation.cancel();
            operation.whenComplete((value, error) -> {
                if (error != null) { stop(error, "Terminal Access Failed"); return; }
                if (!target.active()) { stop(new IllegalStateException("Collaboration Session Has Ended"), "Collaboration Session Has Ended"); return; }
                synchronized (this) { if (disposed) return; admitted = true; }
                drain();
            });
        }

        @Override public int read(char[] buffer, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            synchronized (this) {
                if (failure != null) throw new IOException(reason, failure);
                return disposed ? -1 : 0;
            }
        }
        @Override public void write(byte[] bytes) throws IOException { throw new IOException("Use Send Command For Shared Server Commands"); }
        @Override public boolean isConnected() {
            synchronized (this) { if (disposed || !admitted) return false; }
            return !closed && target.active();
        }
        @Override public TerminalCapability capability() { return TerminalCapability.outputOnly(); }
        @Override public void resize(TerminalSize size) { }
        @Override public int waitFor() { throw new UnsupportedOperationException("Shared Terminal Exit Waiting Is Unavailable"); }
        @Override public boolean ready() { return false; }
        @Override public boolean pushBased() { return true; }
        @Override public boolean backpressuredOutput() { return true; }
        @Override public String name() { return target.name(); }
        @Override public void start(Consumer<String> output, Consumer<String> disconnect) { onOutput(output); onDisconnect(disconnect); }
        @Override public void onOutput(Consumer<String> listener) {
            Objects.requireNonNull(listener);
            synchronized (this) { if (!disposed || !reported) output = listener; }
            notice();
            drain();
        }
        @Override public void onDisconnect(Consumer<String> listener) {
            Objects.requireNonNull(listener);
            synchronized (this) { if (!disconnected) disconnect = listener; }
            notice();
        }
        private void deliver(String text, int bytes) {
            boolean overflow;
            synchronized (this) {
                if (disposed) return;
                overflow = queue.size() >= 64 || queuedBytes + bytes > 64 * 1024;
                if (!overflow) { queue.addLast(new Chunk(text, bytes)); queuedBytes += bytes; }
            }
            if (overflow) stop(new IllegalStateException("Shared Terminal Output Queue Is Full"), "Shared Terminal Output Queue Is Full");
            else drain();
        }
        private void drain() {
            synchronized (this) {
                if (draining || disposed || !admitted || output == null) return;
                draining = true;
            }
            for (;;) {
                if (closed || !target.active()) { stop(new IllegalStateException("Collaboration Session Has Ended"), "Collaboration Session Has Ended"); return; }
                Chunk chunk;
                Consumer<String> listener;
                synchronized (this) {
                    if (disposed || output == null || queue.isEmpty()) { draining = false; return; }
                    chunk = queue.removeFirst();
                    queuedBytes -= chunk.bytes();
                    listener = output;
                }
                try { listener.accept(chunk.text()); }
                catch (RuntimeException error) { stop(error, "Shared Terminal Output Failed"); return; }
            }
        }
        private void notice() {
            Consumer<String> message = null;
            Consumer<String> ended = null;
            String text;
            synchronized (this) {
                if (!disposed) return;
                text = reason;
                if (failure != null && output != null && !reported) { reported = true; message = output; output = null; }
                if (disconnect != null && !disconnected) { disconnected = true; ended = disconnect; disconnect = null; }
            }
            if (message != null) try { message.accept("Terminal Unavailable: " + text + "\n"); } catch (RuntimeException ignored) { }
            if (ended != null) try { ended.accept(text); } catch (RuntimeException ignored) { }
        }
        private void stop(Throwable error, String fallback) {
            Async<JsonObject> operation;
            synchronized (this) {
                if (disposed) return;
                disposed = true;
                admitted = false;
                draining = false;
                failure = error;
                String message = error == null ? null : error.getMessage();
                reason = message == null || message.isBlank() ? fallback : message.substring(0, Math.min(1024, message.length()));
                queue.clear();
                queuedBytes = 0;
                operation = admission;
                admission = null;
            }
            synchronized (sessions) { sessions.remove(this); }
            if (operation != null) operation.cancel();
            notice();
        }
        @Override public void close() { stop(null, "Collaboration Terminal Closed"); }
    }
}
