package redxax.oxy.remotely;

import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.desktop.StartupTiming;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

public final class StartupLane implements AutoCloseable {
    private final List<Item> items = new ArrayList<>();
    private boolean started;
    private boolean closed;

    public synchronized Item defer(int priority, String label, Runnable action) {
        if (closed) throw new IllegalStateException("Startup Lane Is Closed");
        Item item = new Item(priority, Objects.requireNonNull(label), Objects.requireNonNull(action));
        items.add(item);
        return item;
    }

    public synchronized void start() {
        if (started || closed) return;
        started = true;
        List<Item> pending = items.stream().sorted(Comparator.comparingInt(item -> item.priority)).toList();
        Thread.ofPlatform().daemon().name("Remotely Startup Lane").priority(Thread.MIN_PRIORITY).start(() -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                return;
            }
            for (Item item : pending) {
                synchronized (StartupLane.this) { if (closed) return; }
                try { item.prepare(); }
                catch (RuntimeException | LinkageError failure) { ReLog.logger(LogTypes.APPLICATION).component(StartupLane.class).warn("Deferred Startup Failed: " + item.label, failure); }
            }
        });
    }

    @Override
    public synchronized void close() {
        closed = true;
        for (Item item : items) {
            if (item.runner != null || item.result.isDone()) continue;
            item.action = null;
            item.result.fail(new Async.Cancellation());
        }
    }

    public final class Item {
        private final int priority;
        private final String label;
        private final Async<Void> result = Async.pending();
        private Runnable action;
        private Thread runner;

        private Item(int priority, String label, Runnable action) {
            this.priority = priority;
            this.label = label;
            this.action = action;
        }

        boolean settled() { return result.isDone(); }

        public void prepare() {
            Runnable work = null;
            synchronized (StartupLane.this) {
                if (runner == Thread.currentThread()) return;
                if (!result.isDone() && runner == null) {
                    runner = Thread.currentThread();
                    work = action;
                    action = null;
                }
            }
            if (work != null) {
                StartupTiming.mark("remotely.lane." + label + ".begin");
                try {
                    work.run();
                    StartupTiming.mark("remotely.lane." + label + ".ready");
                    result.complete(null);
                } catch (Throwable failure) {
                    StartupTiming.mark("remotely.lane." + label + ".failed");
                    result.fail(failure);
                } finally {
                    synchronized (StartupLane.this) { runner = null; }
                }
            }
            result.join();
        }
    }
}
