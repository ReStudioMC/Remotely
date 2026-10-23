package redxax.oxy.remotely.servers;

import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.feature.ServerScheduleFeature;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.platform.jvm.JvmPersistedServerScheduleFeature;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DesktopServerSchedules implements AutoCloseable {
    private final InstanceManager instances;
    private final Runnable changed = this::refresh;
    private final Object lock = new Object();
    private final Map<String, Owner> active = new HashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "Remotely Schedule Startup");
        thread.setDaemon(true);
        return thread;
    });
    private List<Instance> pending = List.of();
    private long revision;
    private boolean queued;
    private boolean started;
    private volatile boolean closed;
    private volatile boolean draining;
    private CompletableFuture<Void> drain;
    private CompletableFuture<Void> closing;

    public DesktopServerSchedules(InstanceManager instances) {
        this.instances = instances;
    }

    public void start() {
        synchronized (lock) {
            if (started || closed || draining) return;
            started = true;
            instances.addChangeListener(changed);
        }
        refresh();
    }

    private void refresh() {
        List<Instance> snapshot = instances.getAllInstances().stream().filter(DesktopServerSchedules::supported).toList();
        synchronized (lock) {
            if (closed || draining) return;
            pending = snapshot;
            revision++;
            if (queued) return;
            queued = true;
            worker.execute(this::update);
        }
    }

    private void update() {
        while (!closed && !draining) {
            List<Instance> snapshot;
            long stamp;
            synchronized (lock) {
                snapshot = pending;
                stamp = revision;
            }
            active.entrySet().removeIf(entry -> {
                if (snapshot.stream().anyMatch(instance -> instance == entry.getValue().instance())) return false;
                stop(entry.getValue().instance());
                return true;
            });
            for (Instance instance : snapshot) {
                if (closed || draining) break;
                try {
                    Owner previous = active.get(instance.getInstanceId());
                    if (previous == null && !JvmPersistedServerScheduleFeature.hasSavedSchedules(instance)) continue;
                    ServerBackend backend = instance.getBackend();
                    if (previous != null && previous.backend() == backend) continue;
                    if (backend != null && backend.getFeature(ServerScheduleFeature.class).isPresent()) {
                        active.put(instance.getInstanceId(), new Owner(instance, backend));
                    } else {
                        active.remove(instance.getInstanceId());
                    }
                } catch (RuntimeException failure) {
                    ReLog.logger(LogTypes.INSTANCE_LIFECYCLE).source(LogSource.instance(instance.getInstanceId(), instance.getName()))
                            .component(DesktopServerSchedules.class).operation("Restore Schedules").error("Could not restore server schedules", failure);
                }
            }
            synchronized (lock) {
                if (stamp != revision) continue;
                queued = false;
                return;
            }
        }
    }

    private record Owner(Instance instance, ServerBackend backend) {}

    private void stop(Instance instance) {
        try {
            instance.closeBackend();
        } catch (RuntimeException failure) {
            ReLog.logger(LogTypes.INSTANCE_LIFECYCLE).source(LogSource.instance(instance.getInstanceId(), instance.getName()))
                    .component(DesktopServerSchedules.class).operation("Stop Schedules").error("Could not stop server schedules", failure);
        }
    }

    private static boolean supported(Instance instance) {
        if (instance == null || instance.isTemporary() || !instance.isServer()) return false;
        BackendConfig backend = instance.getBackendConfig();
        return backend != null && ("LOCAL".equalsIgnoreCase(backend.type) || "SSH".equalsIgnoreCase(backend.type));
    }

    public CompletableFuture<Void> drain(Instant deadline) {
        synchronized (lock) {
            draining = true;
            instances.removeChangeListener(changed);
            if (drain == null || drain.isCompletedExceptionally()) {
                drain = new CompletableFuture<>();
                CompletableFuture<Void> result = drain;
                try { worker.execute(() -> result.complete(null)); }
                catch (RuntimeException failure) { result.completeExceptionally(failure); }
            }
            long remaining = Math.max(1, Duration.between(Instant.now(), deadline).toMillis());
            return drain.copy().orTimeout(remaining, TimeUnit.MILLISECONDS);
        }
    }

    public CompletableFuture<Void> closeAsync() {
        CompletableFuture<Void> attempt;
        synchronized (lock) {
            draining = true;
            instances.removeChangeListener(changed);
            if (closed) return CompletableFuture.completedFuture(null);
            if (closing != null && !closing.isCompletedExceptionally()) return closing.copy();
            attempt = new CompletableFuture<>();
            closing = attempt;
            try {
                worker.execute(() -> {
                    Throwable failure = null;
                    for (var entry : List.copyOf(active.entrySet())) {
                        try {
                            entry.getValue().backend().close();
                            active.remove(entry.getKey(), entry.getValue());
                        } catch (Throwable error) {
                            if (failure == null) failure = error;
                            else if (failure != error) failure.addSuppressed(error);
                        }
                    }
                    if (failure != null) { attempt.completeExceptionally(failure); return; }
                    synchronized (lock) {
                        pending = List.of();
                        worker.shutdown();
                        closed = true;
                    }
                    attempt.complete(null);
                });
            } catch (Throwable failure) { attempt.completeExceptionally(failure); }
        }
        return attempt.copy();
    }

    @Override public void close() { closeAsync().join(); }
}
