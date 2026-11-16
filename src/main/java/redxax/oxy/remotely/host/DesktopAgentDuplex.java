package redxax.oxy.remotely.host;

import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.process.ContainedProcess;
import restudio.rescreen.platform.Async;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

final class DesktopAgentDuplex implements AgentTransport.Duplex {
    private final ContainedProcess process;
    private final ArrayBlockingQueue<Write> writes = new ArrayBlockingQueue<>(16);
    private static final int MAX_WRITE_BYTES = 64 * 1024 * 1024;
    private long writeBytes;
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
        try { return send(AgentMcpEndpoint.clientFrame(AgentMcpEndpoint.parseClientFrame(message)), admission); }
        catch (RuntimeException failure) { return Async.failed(failure); }
    }

    @Override
    public Async<Void> send(AgentMcpEndpoint.ClientFrame message, AgentTransport.Admission admission) {
        if (admission == null || !admission.current()) return Async.failed(new AgentTransport.Stale());
        Async<Void> result = Async.pending();
        Write write = new Write(message, result, admission);
        result.onCancel(() -> write.cancelled = true);
        AuthorityFence.Stamp selected;
        try { selected = admission.authority(); }
        catch (RuntimeException unavailable) { return Async.failed(unavailable); }
        synchronized (this) {
            if (closed || !started) return Async.failed(new IllegalStateException("Agent Process Is Unavailable"));
            if (!selected.current()) return Async.failed(new AgentTransport.Stale());
            if (writeBytes + message.size() > MAX_WRITE_BYTES || !writes.offer(write)) return Async.failed(new IllegalStateException("ACP Write Queue Is Full"));
            writeBytes += message.size();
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
                try {
                    AgentTransport.Admission dispatch = new AgentTransport.Admission(frame.admission.authority(),
                            () -> !closed && !frame.cancelled && frame.admission.identity().getAsBoolean(), frame.admission::authority);
                    dispatch.admit();
                }
                catch (AgentTransport.Stale stale) {
                    release(frame);
                    active = null;
                    frame.result.fail(stale);
                    continue;
                }
                frame.message.writeTo(output);
                output.flush();
                release(frame);
                active = null;
                frame.result.complete(null);
            }
        } catch (Throwable ignored) {
        } finally {
            if (active != null) {
                release(active);
                active.result.fail(new IllegalStateException("ACP Writer Stopped"));
            }
            stop(new IllegalStateException("ACP Writer Stopped"));
        }
    }

    private synchronized void release(Write write) { writeBytes -= write.message.size(); }

    private void stop(Throwable failure) {
        List<Write> remaining = new ArrayList<>();
        Consumer<Throwable> listener;
        synchronized (this) {
            if (closed) return;
            closed = true;
            writes.drainTo(remaining);
            for (Write write : remaining) writeBytes -= write.message.size();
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
        private final AgentMcpEndpoint.ClientFrame message;
        private final Async<Void> result;
        private final AgentTransport.Admission admission;
        private volatile boolean cancelled;

        private Write(AgentMcpEndpoint.ClientFrame message, Async<Void> result, AgentTransport.Admission admission) {
            this.message = message;
            this.result = result;
            this.admission = admission;
        }
    }
}
