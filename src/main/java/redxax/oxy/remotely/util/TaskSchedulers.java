package redxax.oxy.remotely.util;

import restudio.rescreen.platform.TaskScheduler;

import java.util.Objects;

public final class TaskSchedulers {
    private static volatile TaskScheduler current = TaskScheduler.unavailable();
    private static long epoch;

    private TaskSchedulers() {
    }

    public static TaskScheduler current() {
        return current;
    }

    public static synchronized void configure(TaskScheduler scheduler) {
        current = Objects.requireNonNullElseGet(scheduler, TaskScheduler::unavailable);
        epoch++;
    }

    public static synchronized Cleared clearIfCurrent(TaskScheduler owner) {
        if (owner == null || current != owner) return null;
        configure(null);
        return new Cleared(epoch, current);
    }

    public static final class Cleared {
        private final long epoch;
        private final TaskScheduler scheduler;
        private boolean consumed;

        private Cleared(long epoch, TaskScheduler scheduler) {
            this.epoch = epoch;
            this.scheduler = scheduler;
        }

        public boolean restore(TaskScheduler previous) {
            synchronized (TaskSchedulers.class) {
                if (consumed) return false;
                consumed = true;
                if (TaskSchedulers.epoch != epoch || current != scheduler) return false;
                configure(previous);
                return true;
            }
        }
    }
}
