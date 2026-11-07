package redxax.oxy.remotely;

import redxax.oxy.remotely.servers.ReProxyManager;
import restudio.rescreen.platform.Async;

import java.util.Objects;

public final class RemotelySession implements AutoCloseable {
    private final RemotelyComposition composition;
    private final RemotelyClient client;
    private boolean closed;
    private boolean closing;
    private boolean closeRunning;
    private Async<Void> closeAttempt;

    public RemotelySession(RemotelyComposition composition) {
        this.composition = Objects.requireNonNull(composition, "composition");
        client = new RemotelyClient(composition);
    }

    public RemotelyClient initialize() {
        try {
            prepare();
            return install();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    public RemotelyClient prepare() {
        ensureOpen();
        client.prepare();
        return client;
    }

    public RemotelyClient install() {
        ensureOpen();
        client.install();
        return client;
    }

    private synchronized void ensureOpen() {
        if (closed || closing) throw new IllegalStateException("Session Is Closing Or Closed");
    }

    public RemotelyComposition composition() {
        return composition;
    }

    public RemotelyClient client() {
        return client;
    }

    public boolean isInitialized() {
        return client.isInitialized();
    }

    @Override
    public void close() {
        drainedClose().whenComplete((ignored, failure) -> {
            if (failure != null) client.notifyCloseFailure(failure, this::close);
        });
    }

    public Async<Void> drainedClose() {
        return drainedClose(Async.completed(null));
    }

    public Async<Void> drainedClose(Async<Void> services) {
        Objects.requireNonNull(services);
        Async<Void> attempt;
        synchronized (this) {
            if (closed) return Async.completed(null);
            if (closeRunning) return RemotelyClient.observeClose(closeAttempt);
            closing = true;
            closeRunning = true;
            attempt = Async.pending();
            closeAttempt = attempt;
        }
        Async<Void> drain;
        try { drain = client.drainedClose(services); }
        catch (Throwable failure) {
            synchronized (this) { closeRunning = false; }
            attempt.fail(failure);
            return RemotelyClient.observeClose(attempt);
        }
        drain.whenComplete((ignored, failure) -> {
            if (failure != null) {
                synchronized (this) { closeRunning = false; }
                attempt.fail(failure);
                return;
            }
            try {
                if (client.wasInstalled()) ReProxyManager.cancelAll();
                composition.closeScheduler();
                synchronized (this) {
                    closed = true;
                    closing = false;
                    closeRunning = false;
                }
                attempt.complete(null);
            } catch (Throwable error) {
                synchronized (this) { closeRunning = false; }
                attempt.fail(error);
            }
        });
        return RemotelyClient.observeClose(attempt);
    }
}
