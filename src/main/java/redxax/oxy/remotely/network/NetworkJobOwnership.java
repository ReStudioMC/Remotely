package redxax.oxy.remotely.network;

import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.util.WatchServiceManager;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardWatchEventKinds;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class NetworkJobOwnership {
    private static final Set<Path> CLAIMS = ConcurrentHashMap.newKeySet();
    private final Set<String> held = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> pending = new ConcurrentHashMap<>();
    private final Path directory;
    private volatile Observer observer;

    NetworkJobOwnership(Path applicationDirectory) {
        directory = applicationDirectory.resolve("networks").resolve("operations").toAbsolutePath().normalize();
    }

    boolean owns(String networkId) {
        return held.contains(networkId);
    }

    Lease tryAcquire(String networkId) {
        Lease lease = claim(networkId);
        if (lease == null && !owns(networkId)) follow(networkId);
        return lease;
    }

    private Lease claim(String networkId) {
        String key = UUID.fromString(networkId).toString();
        try {
            Path path = Files.createDirectories(directory).toRealPath().resolve(key + ".lock");
            if (!CLAIMS.add(path)) return null;
            FileChannel channel = null;
            boolean acquired = false;
            try {
                channel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                if (channel.tryLock() == null) return null;
                held.add(networkId);
                acquired = true;
                return new Lease(networkId, path, channel);
            } catch (OverlappingFileLockException busy) {
                return null;
            } finally {
                if (!acquired) {
                    try {
                        if (channel != null) channel.close();
                    } finally {
                        CLAIMS.remove(path);
                    }
                }
            }
        } catch (IOException failure) {
            throw new NetworkPersistenceException("Could Not Lock Network Operations", failure);
        }
    }

    final class Lease implements AutoCloseable {
        private final String networkId;
        private final Path path;
        private final FileChannel channel;
        private boolean released;

        private Lease(String networkId, Path path, FileChannel channel) {
            this.networkId = networkId;
            this.path = path;
            this.channel = channel;
        }

        @Override
        public synchronized void close() {
            if (released) return;
            released = true;
            held.remove(networkId);
            try {
                channel.close();
            } catch (IOException failure) {
                throw new NetworkPersistenceException("Could Not Release Network Operations", failure);
            } finally {
                CLAIMS.remove(path);
            }
        }
    }

    <T> Async<T> run(String networkId, boolean recovery, Supplier<Async<T>> operation) {
        Lease lease;
        try {
            lease = tryAcquire(networkId);
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
        if (lease == null) {
            return recovery ? Async.completed(null) : Async.failed(new IllegalStateException("Another Remotely Session Is Managing This Network"));
        }
        Async<T> work;
        try {
            work = Objects.requireNonNull(operation.get());
        } catch (Throwable failure) {
            work = Async.failed(failure);
        }
        Async<T> result = Async.pending();
        work.whenComplete((value, failure) -> {
            try {
                lease.close();
            } catch (RuntimeException release) {
                if (failure == null) failure = release;
                else failure.addSuppressed(release);
            }
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    boolean following(String networkId) {
        return pending.containsKey(networkId);
    }

    void follow(String networkId) {
        Observer current = observer;
        if (current == null) return;
        pending.put(networkId, new Object());
        current.scheduleCheck();
    }

    Runnable watch(TaskScheduler scheduler, NetworkJobManager jobs, NetworkLifecycleJobManager lifecycle, Runnable changed, Consumer<String> released) {
        Observer active = new Observer(scheduler, jobs, lifecycle, changed, released);
        observer = active;
        return () -> {
            observer = null;
            active.stop();
        };
    }

    private final class Observer {
        private final TaskScheduler scheduler;
        private final NetworkJobManager jobs;
        private final NetworkLifecycleJobManager lifecycle;
        private final Runnable changed;
        private final Consumer<String> released;
        private final Runnable stopJobs;
        private final Runnable stopLifecycle;
        private final Set<Path> changes = new LinkedHashSet<>();
        private boolean queued;
        private boolean checking;
        private TaskScheduler.ScheduledTask check;
        private volatile boolean stopped;

        Observer(TaskScheduler scheduler, NetworkJobManager jobs, NetworkLifecycleJobManager lifecycle, Runnable changed, Consumer<String> released) {
            this.scheduler = scheduler;
            this.jobs = jobs;
            this.lifecycle = lifecycle;
            this.changed = changed;
            this.released = released;
            stopJobs = listen(jobs.getDirectory());
            stopLifecycle = listen(lifecycle.getDirectory());
        }

        private Runnable listen(Path folder) {
            try {
                Files.createDirectories(folder);
                return WatchServiceManager.getInstance().observeExisting(folder, event -> {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) enqueue(folder);
                    else if (event.path().getFileName().toString().endsWith(".json")) enqueue(event.path());
                });
            } catch (IOException | RuntimeException failure) {
                warn(failure);
                return () -> {};
            }
        }

        private void enqueue(Path file) {
            synchronized (this) {
                if (stopped) return;
                changes.add(file);
                if (queued) return;
                queued = true;
            }
            try {
                scheduler.schedule(this::publish, Duration.ofMillis(120));
            } catch (RuntimeException failure) {
                synchronized (this) { queued = false; }
                warn(failure);
            }
        }

        private void publish() {
            Set<Path> files;
            synchronized (this) {
                if (stopped) return;
                queued = false;
                files = Set.copyOf(changes);
                changes.clear();
            }
            boolean updated = false;
            for (Path file : files) {
                if (stopped) return;
                try {
                    updated |= file.startsWith(jobs.getDirectory()) ? jobs.observe(file) : lifecycle.observe(file);
                } catch (RuntimeException failure) {
                    warn(failure);
                }
            }
            if (!stopped && updated) changed.run();
        }

        private void scheduleCheck() {
            synchronized (this) {
                if (stopped || checking || pending.isEmpty()) return;
                checking = true;
            }
            try {
                TaskScheduler.ScheduledTask task = scheduler.scheduleAtFixedRate(this::checkOwners, Duration.ofSeconds(1), Duration.ofSeconds(1));
                synchronized (this) {
                    if (stopped || pending.isEmpty()) {
                        task.cancel();
                        checking = false;
                    } else {
                        check = task;
                    }
                }
            } catch (RuntimeException failure) {
                synchronized (this) { checking = false; }
                warn(failure);
            }
        }

        private void checkOwners() {
            boolean updated = false;
            for (var entry : Map.copyOf(pending).entrySet()) {
                String id = entry.getKey();
                if (stopped) return;
                try (Lease lease = claim(id)) {
                    if (lease == null) continue;
                    updated |= jobs.refreshOwned(id);
                    updated |= lifecycle.refreshOwned(id);
                } catch (RuntimeException failure) {
                    warn(failure);
                    continue;
                }
                try {
                    if (!stopped) released.accept(id);
                } catch (RuntimeException failure) {
                    warn(failure);
                } finally {
                    pending.remove(id, entry.getValue());
                }
            }
            synchronized (this) {
                if (pending.isEmpty() && check != null) {
                    check.cancel();
                    check = null;
                    checking = false;
                }
            }
            if (!stopped && updated) changed.run();
        }

        private void warn(Exception failure) {
            if (!stopped) ReLog.logger(LogTypes.NETWORK).component(NetworkJobOwnership.class).warn("Could Not Refresh Network Jobs", failure);
        }

        private void stop() {
            stopped = true;
            stopJobs.run();
            stopLifecycle.run();
            synchronized (this) {
                if (check != null) check.cancel();
                changes.clear();
            }
        }
    }
}
