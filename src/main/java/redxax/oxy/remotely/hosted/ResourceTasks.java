package redxax.oxy.remotely.hosted;

import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class ResourceTasks implements TaskScheduler {
    private final TaskScheduler scheduler;
    private final Set<Task> tasks = new HashSet<>();

    ResourceTasks(TaskScheduler scheduler) { this.scheduler = scheduler; }
    @Override public void execute(Runnable action) { schedule(action, Duration.ZERO); }
    @Override public ScheduledTask schedule(Runnable action, Duration delay) { return schedule(action, delay, null); }
    @Override public ScheduledTask scheduleAtFixedRate(Runnable action, Duration delay, Duration period) { return schedule(action, delay, period); }

    private Task schedule(Runnable action, Duration delay, Duration period) {
        Task task = new Task();
        synchronized (tasks) { tasks.add(task); }
        Runnable run = () -> {
            synchronized (tasks) { if (task.cancelled) return; if (period == null) tasks.remove(task); }
            action.run();
        };
        try {
            task.delegate = period == null ? scheduler.schedule(run, delay) : scheduler.scheduleAtFixedRate(run, delay, period);
            if (task.cancelled) task.delegate.cancel();
            return task;
        } catch (RuntimeException failure) {
            synchronized (tasks) { tasks.remove(task); }
            throw failure;
        }
    }

    void cancelAll() {
        List<Task> owned;
        synchronized (tasks) { owned = List.copyOf(tasks); tasks.clear(); }
        owned.forEach(Task::cancel);
    }

    private final class Task implements ScheduledTask {
        private volatile ScheduledTask delegate;
        private volatile boolean cancelled;
        @Override public boolean cancel() {
            cancelled = true;
            synchronized (tasks) { tasks.remove(this); }
            return delegate == null || delegate.cancel();
        }
        @Override public boolean isCancelled() { return cancelled || delegate != null && delegate.isCancelled(); }
    }
}
