package redxax.oxy.remotely.android;

import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.TaskScheduler;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

final class AndroidCpuUsage {
    private record Task(int tid, long start, long ticks, long time, String role) { }
    private record Hot(int tid, String role, long cpuMs, double percentOneCore) { }
    private record Request(String reason, boolean foreground, boolean nextForeground, boolean active, long resourceTime, long generation, long sequence) { }

    private static final int MAX_THREADS = 256;
    private static final int TOP_THREADS = 6;
    private static final long SCAN_BUDGET_NANOS = 50_000_000;
    private final Supplier<TaskScheduler> scheduler;
    private final AtomicBoolean pending = new AtomicBoolean();
    private final Map<Integer, Task> previous = new HashMap<>();
    private final long ticksPerSecond = clockTicks();
    private volatile long generation;
    private boolean active;
    private boolean foreground;
    private long sequence;
    private long previousSequence;
    private long previousTime;

    AndroidCpuUsage(Supplier<TaskScheduler> scheduler) {
        this.scheduler = scheduler;
    }

    void sample(String reason, boolean windowForeground, boolean nextForeground, boolean nextActive, long resourceTime) {
        if (active != nextActive || foreground != nextForeground) generation++;
        active = nextActive;
        foreground = nextForeground;
        Request request = new Request(reason, windowForeground, nextForeground, nextActive, resourceTime, generation, ++sequence);
        if (!pending.compareAndSet(false, true)) {
            unavailable(request, "Previous Capture Pending");
            return;
        }
        try {
            scheduler.get().execute(() -> {
                try {
                    if (request.generation() == generation) collect(request);
                } catch (RuntimeException | LinkageError unavailable) {
                    previous.clear();
                    previousTime = 0;
                    unavailable(request, "Unavailable");
                } finally {
                    pending.set(false);
                }
            });
        } catch (RuntimeException | LinkageError unavailable) {
            pending.set(false);
            unavailable(request, "Scheduler Unavailable");
        }
    }

    private void collect(Request request) {
        long wallStart = System.nanoTime();
        long cpuStart = Debug.threadCpuTimeNanos();
        long time = SystemClock.elapsedRealtime();
        if (request.sequence() != previousSequence + 1 || request.reason().equals("Start")) {
            previous.clear();
            previousTime = 0;
        }
        if (ticksPerSecond <= 0) {
            unavailable(request, "Clock Ticks Unavailable");
            return;
        }
        Map<Integer, Task> next = new HashMap<>();
        List<Hot> hot = new ArrayList<>();
        int visited = 0;
        int unreadable = 0;
        int compared = 0;
        boolean partial = false;
        byte[] buffer = new byte[2048];
        try (DirectoryStream<Path> tasks = Files.newDirectoryStream(Path.of("/proc/self/task"))) {
            for (Path path : tasks) {
                if (visited == MAX_THREADS || System.nanoTime() - wallStart >= SCAN_BUDGET_NANOS) {
                    partial = true;
                    break;
                }
                visited++;
                Task task = task(path, buffer);
                if (task == null) {
                    unreadable++;
                    continue;
                }
                next.put(task.tid(), task);
                Task before = previous.get(task.tid());
                if (before == null || before.start() != task.start() || before.ticks() > task.ticks() || before.time() >= task.time()) continue;
                compared++;
                long ticks = task.ticks() - before.ticks();
                if (ticks == 0) continue;
                double cpuMs = ticks * (1000.0 / ticksPerSecond);
                hot.add(new Hot(task.tid(), task.role(), Math.round(cpuMs), cpuMs * 100.0 / (task.time() - before.time())));
            }
        } catch (IOException | RuntimeException unavailable) {
            previous.clear();
            previousTime = 0;
            unavailable(request, "Own Tasks Unavailable");
            return;
        }
        if (request.generation() != generation) {
            previous.clear();
            previousTime = 0;
            return;
        }
        hot.sort(Comparator.comparingDouble(Hot::percentOneCore).reversed());
        List<Hot> top = List.copyOf(hot.subList(0, Math.min(TOP_THREADS, hot.size())));
        long elapsed = previousTime == 0 ? 0 : time - previousTime;
        boolean baseline = previousTime == 0;
        int missing = Math.max(0, previous.size() - compared);
        previous.clear();
        if (request.active()) previous.putAll(next);
        previousTime = request.active() && !next.isEmpty() ? time : 0;
        previousSequence = request.sequence();
        long cpuNanos = Math.max(0, Debug.threadCpuTimeNanos() - cpuStart);
        long wallNanos = Math.max(0, System.nanoTime() - wallStart);
        ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                .component(AndroidCpuUsage.class).with("process", AndroidCrashes.process()).with("reason", request.reason())
                .with("resourceTimeMs", request.resourceTime()).with("sampleTimeMs", time).with("elapsedMs", elapsed)
                .with("windowState", request.foreground() ? "Foreground" : "Background")
                .with("threadCpuStatus", next.isEmpty() ? "Own Tasks Unavailable" : baseline ? "Baseline" : "Available")
                .with("clockTicksPerSecond", ticksPerSecond).with("threadsRead", next.size()).with("threadsUnreadable", unreadable)
                .with("threadsCompared", compared).with("threadsMissing", missing)
                .with("partial", partial || unreadable > 0 || !baseline && (missing > 0 || compared < next.size())).with("topThreads", top)
                .with("cpuBasis", "Own Task User + System Tick Delta / Monotonic Elapsed, 100% = One Core")
                .with("captureCpuNanos", cpuNanos).with("captureWallNanos", wallNanos)
                .with("overheadScope", "Sampler CPU And Capture Wall, Excludes Log Emission").debug("Android CPU Usage");
    }

    private static Task task(Path path, byte[] buffer) {
        try (InputStream input = Files.newInputStream(path.resolve("stat"))) {
            int length = input.readNBytes(buffer, 0, buffer.length);
            if (length == 0 || length == buffer.length) return null;
            String stat = new String(buffer, 0, length, StandardCharsets.UTF_8);
            int open = stat.indexOf('(');
            int close = stat.lastIndexOf(')');
            if (open < 1 || close <= open || close + 2 >= stat.length()) return null;
            int tid = Integer.parseInt(stat.substring(0, open).trim());
            if (tid <= 0 || !path.getFileName().toString().equals(Integer.toString(tid))) return null;
            String[] fields = stat.substring(close + 2).trim().split("\\s+", 23);
            if (fields.length < 20) return null;
            long user = Long.parseLong(fields[11]);
            long system = Long.parseLong(fields[12]);
            long start = Long.parseLong(fields[19]);
            if (user < 0 || system < 0 || start < 0 || system > Long.MAX_VALUE - user) return null;
            return new Task(tid, start, user + system, SystemClock.elapsedRealtime(), role(tid, stat.substring(open + 1, close)));
        } catch (IOException | RuntimeException unavailable) { return null; }
    }

    private static String role(int tid, String name) {
        if (tid == Process.myPid()) return "Main";
        return switch (name) {
            case "RenderThread", "HeapTaskDaemon", "Profile Saver", "Jit thread pool", "FinalizerDaemon", "ReferenceQueueD", "ReScreen Assets", "ReScreen Models", "Remotely Logs", "Crash Upload" -> name;
            default -> {
                if (name.startsWith("ReScreen Tasks")) yield "ReScreen Tasks";
                if (name.startsWith("ReScreen WebSoc")) yield "ReScreen WebSocket";
                if (name.startsWith("ReScreen Http")) yield "ReScreen Http";
                if (name.startsWith("ForkJoinPool")) yield "Async Worker";
                if (name.startsWith("Rebase-Platform")) yield "Rebase Scheduler";
                if (name.startsWith("Remotely SSH")) yield "Remotely SSH";
                if (name.equals("keep-alive")) yield "SSH KeepAlive";
                yield "Other";
            }
        };
    }

    private static long clockTicks() {
        try { return Os.sysconf(OsConstants._SC_CLK_TCK); }
        catch (RuntimeException | LinkageError unavailable) { return -1; }
    }

    private static void unavailable(Request request, String status) {
        ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                .component(AndroidCpuUsage.class).with("process", AndroidCrashes.process()).with("reason", request.reason())
                .with("windowState", request.foreground() ? "Foreground" : "Background")
                .with("resourceTimeMs", request.resourceTime()).with("threadCpuStatus", status).debug("Android CPU Usage");
    }
}
