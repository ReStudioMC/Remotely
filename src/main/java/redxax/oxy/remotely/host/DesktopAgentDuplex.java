package redxax.oxy.remotely.host;

import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import restudio.rebase.process.ContainedProcess;
import restudio.rescreen.platform.Async;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class DesktopAgentDuplex implements AgentTransport.Duplex {
    private final ContainedProcess process;
    private final ArrayBlockingQueue<Write> writes = new ArrayBlockingQueue<>(16);
    private boolean started;
    private volatile boolean closed;
    private Consumer<Throwable> onClosed;
    private Thread reader;
    private Thread writer;

    DesktopAgentDuplex(ContainedProcess process) {
        this.process = process;
        process.onExit(() -> stop(new IllegalStateException("ACP Agent Process Exited")));
    }

    @Override
    public synchronized void start(Consumer<String> receive, Consumer<Throwable> onClosed) {
        if (started || closed || !process.alive()) throw new IllegalStateException("Agent Process Is Unavailable");
        started = true;
        this.onClosed = onClosed;
        reader = Thread.startVirtualThread(() -> {
            try {
                InputStream input = process.input();
                String line;
                while (!closed && (line = DesktopAgentRelay.readLine(input)) != null) receive.accept(line);
            } catch (Throwable ignored) {
            } finally { stop(new IllegalStateException("ACP Reader Stopped")); }
        });
        writer = Thread.startVirtualThread(this::writeLoop);
    }

    @Override
    public Async<Void> send(String message) {
        return Async.failed(new IllegalStateException("Captured Agent Write Admission Is Required"));
    }

    @Override
    public Async<Void> send(String message, AgentTransport.Admission admission) {
        if (admission == null || !admission.current()) return Async.failed(new AgentTransport.Stale());
        if (!AgentMcpEndpoint.fitsLine(message, AgentMcpEndpoint.MAX_MESSAGE_BYTES)) {
            return Async.failed(new IllegalArgumentException("ACP Message Exceeds Framing Bounds"));
        }
        byte[] bytes = (message + "\n").getBytes(StandardCharsets.UTF_8);
        Async<Void> result = Async.pending();
        Write write = new Write(bytes, result, admission);
        result.onCancel(() -> write.cancelled = true);
        synchronized (this) {
            if (closed || !started) return Async.failed(new IllegalStateException("Agent Process Is Unavailable"));
            if (!admission.current()) return Async.failed(new AgentTransport.Stale());
            if (!writes.offer(write)) return Async.failed(new IllegalStateException("ACP Write Queue Is Full"));
        }
        return result;
    }

    private void writeLoop() {
        Write active = null;
        try {
            OutputStream output = process.output();
            while (!closed) {
                active = writes.poll(1, TimeUnit.SECONDS);
                if (active == null) continue;
                Write frame = active;
                AgentTransport.Admission dispatch = new AgentTransport.Admission(frame.admission.authority(),
                        () -> !closed && !frame.cancelled && frame.admission.identity().getAsBoolean());
                try { dispatch.admit(); }
                catch (AgentTransport.Stale stale) {
                    frame.result.fail(stale);
                    active = null;
                    continue;
                }
                output.write(frame.bytes);
                output.flush();
                active.result.complete(null);
                active = null;
            }
        } catch (Throwable ignored) {
        } finally {
            if (active != null) active.result.fail(new IllegalStateException("ACP Writer Stopped"));
            stop(new IllegalStateException("ACP Writer Stopped"));
        }
    }

    private void stop(Throwable failure) {
        List<Write> remaining = new ArrayList<>();
        Consumer<Throwable> listener;
        synchronized (this) {
            if (closed) return;
            closed = true;
            writes.drainTo(remaining);
            listener = failure == null ? null : onClosed;
        }
        try { process.close(); }
        finally {
            if (reader != null) reader.interrupt();
            if (writer != null) writer.interrupt();
            try { remaining.forEach(write -> write.result.fail(new IllegalStateException("Agent Process Closed"))); }
            finally { if (listener != null) listener.accept(failure); }
        }
    }

    @Override
    public void close() { stop(null); }

    private static final class Write {
        private final byte[] bytes;
        private final Async<Void> result;
        private final AgentTransport.Admission admission;
        private volatile boolean cancelled;

        private Write(byte[] bytes, Async<Void> result, AgentTransport.Admission admission) {
            this.bytes = bytes;
            this.result = result;
            this.admission = admission;
        }
    }
}
