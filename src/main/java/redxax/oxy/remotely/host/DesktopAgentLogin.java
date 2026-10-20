package redxax.oxy.remotely.host;

import redxax.oxy.remotely.agent.transport.AgentTransport;
import restudio.rebase.process.ManagedProcessConnection;
import restudio.rebase.process.ManagedProcessController;
import restudio.rebase.process.ManagedProcessKey;
import restudio.rebase.process.ManagedProcessSpec;
import restudio.rebase.process.ManagedProcessStatus;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.ArrayDeque;
import java.util.Objects;
import java.util.function.Consumer;

final class DesktopAgentLogin implements AgentTransport.Login {
    private final String id = new ManagedProcessKey("agent-login", UUID.randomUUID().toString()).externalForm();
    private final ManagedProcessConnection connection;
    private final String epoch;
    private final long generation;
    private final AgentTransport.Admission admission;
    private final Async<Integer> completion = Async.pending();
    private final List<Observer> listeners = new ArrayList<>();
    private final StringBuilder output = new StringBuilder();
    private final ArrayBlockingQueue<Write> writes = new ArrayBlockingQueue<>(8);
    private boolean resizing;
    private static final class Write {
        private final String text;
        private final Async<Void> result;
        private volatile boolean cancelled;

        private Write(String text, Async<Void> result) { this.text = text; this.result = result; }
    }
    private volatile boolean closed;

    DesktopAgentLogin(DesktopAgentHost.Command command, AgentTransport.Admission captured) throws IOException {
        admission = new AgentTransport.Admission(captured.authority(), () -> !closed && captured.identity().getAsBoolean());
        ManagedProcessSpec spec = ManagedProcessSpec.builder(id, command.directory(), command.argv())
                .displayName("Agent Sign In").environment(command.environment()).pseudoTerminal(true).terminalSize(100, 28)
                .persistent(false).outputHistoryLimit(1).gracefulStopTimeout(Duration.ofSeconds(1)).forceStopTimeout(Duration.ofSeconds(2)).build();
        admission.admit();
        ManagedProcessConnection opened = ManagedProcessController.startAndAttach(spec);
        ManagedProcessStatus status;
        try {
            status = ManagedProcessController.status(id);
            if (!status.known() || !status.containmentGuaranteed() || !admission.current()) throw new IOException("Agent Login Containment Or Authority Is Unavailable");
        } catch (Throwable failure) {
            opened.close();
            try { ManagedProcessController.kill(id); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw new IOException("Agent Login Could Not Retain Its Contained Process", failure);
        }
        connection = opened;
        epoch = status.epoch();
        generation = status.generation();
        Thread.startVirtualThread(this::read);
        Thread.startVirtualThread(this::writeLoop);
        Thread.startVirtualThread(this::watch);
    }

    @Override public String id() { return id; }
    @Override public Async<Integer> completion() { return completion; }

    @Override
    public AutoCloseable listen(Consumer<String> listener) {
        Observer observer = new Observer(Objects.requireNonNull(listener, "listener"));
        boolean deliver = false;
        synchronized (this) {
            if (closed || !admission.current()) return () -> { };
            listeners.removeIf(value -> !value.active);
            if (listeners.size() >= 8) throw new IllegalStateException("Too Many Agent Login Observers");
            if (!output.isEmpty()) deliver = observer.offer(output.toString());
            listeners.add(observer);
        }
        if (deliver) observer.deliver();
        return observer;
    }

    private void read() {
        try {
            char[] buffer = new char[4096];
            int count;
            while (!closed && admission.current() && (count = connection.read(buffer, 0, buffer.length)) >= 0) {
                if (count == 0) continue;
                String text = new String(buffer, 0, count);
                List<Observer> deliver = new ArrayList<>();
                synchronized (this) {
                    if (closed || !admission.current()) return;
                    output.append(text);
                    if (output.length() > 32768) output.delete(0, output.length() - 32768);
                    for (Observer observer : listeners) if (observer.offer(text)) deliver.add(observer);
                }
                for (Observer observer : deliver) observer.deliver();
            }
        } catch (IOException unavailable) {
        }
    }

    private final class Observer implements AutoCloseable {
        private final Consumer<String> listener;
        private final ArrayDeque<String> queued = new ArrayDeque<>();
        private volatile boolean active = true;
        private boolean delivering;

        private Observer(Consumer<String> listener) { this.listener = listener; }

        private synchronized boolean offer(String text) {
            if (!active) return false;
            if (queued.size() >= 16) {
                active = false;
                queued.clear();
                return false;
            }
            queued.addLast(text);
            if (delivering) return false;
            delivering = true;
            return true;
        }

        private synchronized String next() {
            if (!active) queued.clear();
            String text = queued.pollFirst();
            if (text == null) delivering = false;
            return text;
        }

        private void deliver() {
            String text;
            while ((text = next()) != null) {
                AgentTransport.Admission disclosure = new AgentTransport.Admission(admission.authority(),
                        () -> active && admission.identity().getAsBoolean());
                try {
                    disclosure.admit();
                    listener.accept(text);
                } catch (RuntimeException unavailable) { close(); return; }
            }
        }

        @Override
        public void close() {
            active = false;
            synchronized (this) { queued.clear(); }
            synchronized (DesktopAgentLogin.this) { listeners.remove(this); }
        }
    }

    private void watch() {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        try {
            while (!closed) {
                if (!admission.current() || System.nanoTime() - deadline >= 0) { close(); return; }
                ManagedProcessStatus status = ManagedProcessController.status(id);
                if (!status.known() || !epoch.equals(status.epoch()) || generation != status.generation()) { close(); return; }
                if (status.lastExitCode() != null && !status.hasProcess()) {
                    int code = status.lastExitCode();
                    finish(code);
                    return;
                }
                Thread.sleep(100);
            }
        } catch (InterruptedException unavailable) { Thread.currentThread().interrupt(); close(); }
        catch (RuntimeException unavailable) { close(); }
    }

    @Override
    public Async<Void> write(String text) {
        if (text == null || text.length() > 8192) return Async.failed(new IllegalStateException("Agent Login Input Is Unavailable"));
        synchronized (this) {
            if (closed || !admission.current()) return Async.failed(new IllegalStateException("Agent Login Input Is Unavailable"));
            Async<Void> result = Async.pending();
            Write write = new Write(text, result);
            result.onCancel(() -> write.cancelled = true);
            if (!writes.offer(write)) result.fail(new IllegalStateException("Agent Login Input Queue Is Full"));
            return result;
        }
    }

    private void writeLoop() {
        Write active = null;
        try {
            while (!closed && admission.current()) {
                active = writes.poll(1, TimeUnit.SECONDS);
                if (active == null) continue;
                Write frame = active;
                AgentTransport.Admission dispatch = new AgentTransport.Admission(admission.authority(),
                        () -> !frame.cancelled && admission.identity().getAsBoolean());
                try { dispatch.admit(); }
                catch (AgentTransport.Stale stale) {
                    frame.result.fail(stale);
                    active = null;
                    continue;
                }
                connection.write(frame.text);
                frame.result.complete(null);
                active = null;
            }
        } catch (IOException | InterruptedException unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            IllegalStateException failure = new IllegalStateException("Agent Login Input Closed");
            if (active != null) active.result.fail(failure);
            Write pending;
            while ((pending = writes.poll()) != null) pending.result.fail(failure);
        }
    }

    @Override
    public Async<Void> resize(int columns, int rows) {
        if (columns < 1 || columns > 500 || rows < 1 || rows > 200 || closed || !admission.current()) return Async.failed(new IllegalStateException("Agent Login Terminal Is Unavailable"));
        synchronized (this) {
            if (resizing) return Async.failed(new IllegalStateException("An Agent Login Resize Is Pending"));
            resizing = true;
        }
        Async<Void> result = Async.pending();
        Thread.startVirtualThread(() -> {
            try {
                admission.admit();
                ManagedProcessController.resize(id, columns, rows);
                result.complete(null);
            } catch (IOException | RuntimeException unavailable) { result.fail(new IllegalStateException("Agent Login Resize Failed")); }
            finally { synchronized (this) { resizing = false; } }
        });
        return result;
    }

    private void finish(int code) {
        synchronized (this) {
            if (closed) return;
            closed = true;
            output.setLength(0);
            for (Observer observer : listeners) observer.active = false;
            listeners.clear();
        }
        connection.close();
        completion.complete(code);
        try { ManagedProcessController.forget(id); }
        catch (IOException | RuntimeException ignored) { }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            output.setLength(0);
            for (Observer observer : listeners) observer.active = false;
            listeners.clear();
        }
        connection.close();
        completion.fail(new IllegalStateException("Agent Sign In Cancelled"));
        Thread.startVirtualThread(() -> {
            try {
                ManagedProcessStatus status = ManagedProcessController.status(id);
                if (status.known() && epoch.equals(status.epoch()) && generation == status.generation()) {
                    ManagedProcessController.kill(id);
                    ManagedProcessController.forget(id);
                }
            } catch (IOException ignored) { }
        });
    }
}
