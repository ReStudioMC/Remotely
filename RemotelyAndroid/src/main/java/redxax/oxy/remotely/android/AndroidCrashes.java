package redxax.oxy.remotely.android;

import android.app.ActivityManager;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;
import android.util.AtomicFile;
import restudio.rebase.collaboration.CollaborationChannel.Diagnostic;
import restudio.rebase.collaboration.CollaborationChannel.Reason;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.android.AndroidDiagnostics;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

final class AndroidCrashes {
    private static final int LIMIT = 64 * 1024;
    private static final int REPORTS = 16;
    private static volatile AndroidCrashes installed;
    private long lastDiagnostic;
    private volatile long uploadedBytes;
    private final Application application;
    private final File directory;
    private final AtomicFile legacy;
    private final LinkedHashMap<String, Report> pending = new LinkedHashMap<>();
    private final ArrayBlockingQueue<Note> notes = new ArrayBlockingQueue<>(8);
    private final Thread.UncaughtExceptionHandler previous;
    private final AtomicBoolean crashing = new AtomicBoolean();
    private final AtomicBoolean requested = new AtomicBoolean();
    private final AtomicReference<Failure> lastFailure = new AtomicReference<>();
    private volatile Thread sender;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "Crash Upload");
        thread.setDaemon(true);
        sender = thread;
        return thread;
    });
    private final String process = UUID.randomUUID().toString();
    private final long started = System.currentTimeMillis();
    private final String build;
    private final String summary;
    private boolean loaded;
    private boolean recovered;
    private boolean announced;
    private ScheduledFuture<?> retryTask;

    private record Report(AtomicFile file, byte[] bytes) {}
    private record Note(String key, byte[] bytes) {}
    private record Failure(String event, String type, long time) {}

    static synchronized void install(Application application) {
        if (installed != null || !AndroidDiagnostics.enabled(application)) return;
        try {
            AndroidCrashes reporter = new AndroidCrashes(application);
            installed = reporter;
            reporter.start();
        }
        catch (Throwable ignored) {}
    }

    private AndroidCrashes(Application application) throws Exception {
        this.application = application;
        directory = new File(application.getFilesDir(), "crash-reports-v1");
        legacy = new AtomicFile(new File(application.getFilesDir(), "pending-crash.txt"));
        previous = Thread.getDefaultUncaughtExceptionHandler();
        PackageInfo info = application.getPackageManager().getPackageInfo(application.getPackageName(), 0);
        build = application.getPackageName() + " " + info.versionName + " (" + info.getLongVersionCode() + ") Updated " + info.lastUpdateTime;
        summary = "Remotely/1 " + process + " Build: " + info.getLongVersionCode();
    }

    private void start() {
        Thread.setDefaultUncaughtExceptionHandler(this::crash);
        worker.execute(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    ActivityManager manager = application.getSystemService(ActivityManager.class);
                    if (manager != null) manager.setProcessStateSummary(summary.getBytes(StandardCharsets.US_ASCII));
                } catch (Throwable ignored) {}
            }
            flush();
        });
    }

    private synchronized void scheduleRetry(long delayMillis) {
        if (crashing.get() || worker.isShutdown()) return;
        if (retryTask != null && !retryTask.isDone()) return;
        try {
            retryTask = worker.schedule(this::flush, delayMillis, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            retryTask = null;
        }
    }

    static String process() {
        AndroidCrashes reporter = installed;
        return reporter == null ? "Unavailable" : reporter.process;
    }

    static long uploadedBytes() {
        AndroidCrashes reporter = installed;
        return reporter == null ? 0 : reporter.uploadedBytes;
    }

    private boolean recover() throws Exception {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true;
        ActivityManager manager = application.getSystemService(ActivityManager.class);
        if (manager == null) return false;
        SharedPreferences state = application.getSharedPreferences("crash-reports", Application.MODE_PRIVATE);
        Set<String> stored = state.getStringSet("stored-exits-v1", Set.of());
        Set<String> retained = new HashSet<>();
        List<ApplicationExitInfo> history = new ArrayList<>(manager.getHistoricalProcessExitReasons(application.getPackageName(), 0, REPORTS));
        history.sort(Comparator.comparingLong(ApplicationExitInfo::getTimestamp));
        boolean complete = true;
        for (ApplicationExitInfo exit : history) {
            if (!Application.getProcessName().equals(exit.getProcessName())) continue;
            String key = "exit-" + exit.getTimestamp() + "-" + exit.getPid() + "-" + exit.getReason();
            if (stored.contains(key)) {
                retained.add(key);
                continue;
            }
            StringBuilder text = header("Previous Android Process Exit")
                    .append("Previous PID: ").append(exit.getPid()).append("\nExit Time: ").append(exit.getTimestamp())
                    .append("\nReason: ").append(exit.getReason()).append(" (").append(reason(exit.getReason())).append(')')
                    .append("\nStatus: ").append(exit.getStatus()).append("\nImportance: ").append(exit.getImportance())
                    .append("\nPss KiB: ").append(exit.getPss()).append("\nRss KiB: ").append(exit.getRss()).append('\n');
            byte[] identity = exit.getProcessStateSummary();
            if (identity != null && identity.length <= 128) {
                String value = new String(identity, StandardCharsets.US_ASCII);
                if (value.matches("Remotely/1 [0-9a-f-]{36} Build: [0-9]+")) text.append("Previous Process: ").append(value).append('\n');
            }
            try (InputStream trace = exit.getTraceInputStream()) {
                if (trace == null) text.append("Trace: Unavailable\n");
                else text.append("Trace Base64: ").append(Base64.getEncoder().encodeToString(trace.readNBytes(32768))).append('\n');
            } catch (Exception unavailable) { text.append("Trace: Unavailable\n"); }
            if (save(key, bytes(text))) retained.add(key);
            else complete = false;
        }
        if (!retained.equals(stored) && !state.edit().putStringSet("stored-exits-v1", retained).commit()) return false;
        return complete;
    }

    private static String reason(int reason) {
        return switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF -> "Self Exit";
            case ApplicationExitInfo.REASON_SIGNALED -> "Signal";
            case ApplicationExitInfo.REASON_LOW_MEMORY -> "Low Memory";
            case ApplicationExitInfo.REASON_CRASH -> "Java Crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native Crash";
            case ApplicationExitInfo.REASON_ANR -> "ANR";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "Initialization Failure";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "Permission Change";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "Resource Usage";
            case ApplicationExitInfo.REASON_USER_REQUESTED -> "User Requested";
            case ApplicationExitInfo.REASON_USER_STOPPED -> "User Stopped";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "Dependency Died";
            case ApplicationExitInfo.REASON_FREEZER -> "Freezer";
            case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "Package State Change";
            case ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "Package Updated";
            case ApplicationExitInfo.REASON_OTHER -> "Other";
            default -> "Unknown";
        };
    }

    private void crash(Thread thread, Throwable failure) {
        try {
            if (crashing.compareAndSet(false, true)) {
                save("fatal-" + process, report("Uncaught Android Failure", thread, failure));
                if (thread != sender) {
                    Future<?> sending = worker.submit(this::send);
                    try { sending.get(1000, TimeUnit.MILLISECONDS); }
                    catch (Exception ignored) {}
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (previous != null) previous.uncaughtException(thread, failure);
            else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        }
    }

    static void failure(String event, Throwable failure) {
        AndroidCrashes reporter = installed;
        if (reporter == null || failure == null || reporter.crashing.get()) return;
        try {
            String label = event != null && event.matches("[A-Za-z :]{1,120}") ? event : "Caught Android Failure";
            long now = System.nanoTime();
            Failure last = reporter.lastFailure.get();
            String type = failure.getClass().getName();
            if (last != null && last.event().equals(label) && last.type().equals(type) && now - last.time() < 30_000_000_000L) return;
            if (!reporter.lastFailure.compareAndSet(last, new Failure(label, type, now))) return;
            reporter.enqueue("failure-" + UUID.randomUUID(), reporter.report(label, Thread.currentThread(), failure));
        } catch (Throwable ignored) {}
    }

    private StringBuilder header(String event) {
        Runtime runtime = Runtime.getRuntime();
        return new StringBuilder("Reporter Build: ").append(build).append("\nAndroid API: ").append(Build.VERSION.SDK_INT)
                .append("\nProcess: ").append(process).append("\nPID: ").append(Process.myPid())
                .append("\nReporter Started: ").append(started).append("\nProcess Started Elapsed ms: ").append(Process.getStartElapsedRealtime())
                .append("\nReport Time: ").append(System.currentTimeMillis())
                .append("\nJava Heap Used: ").append(runtime.totalMemory() - runtime.freeMemory())
                .append("\nJava Heap Committed: ").append(runtime.totalMemory())
                .append("\nJava Heap Limit: ").append(runtime.maxMemory())
                .append("\nEvent: ").append(event).append('\n');
    }

    private byte[] report(String event, Thread thread, Throwable failure) {
        StringBuilder text = header(event).append("Thread ID: ").append(thread.getId()).append('\n');
        for (int cause = 0; failure != null && cause < 8 && text.length() < 15000; cause++, failure = failure.getCause()) {
            text.append(cause == 0 ? "Exception: " : "Caused By: ").append(failure.getClass().getName());
            String message = failure.getMessage();
            if (message != null) text.append(": ").append(message, 0, Math.min(message.length(), 2048));
            text.append('\n');
            StackTraceElement[] frames = failure.getStackTrace();
            for (int index = 0; index < frames.length && index < 80 && text.length() < 15000; index++) {
                text.append("  at ").append(frames[index]).append('\n');
            }
        }
        return bytes(new StringBuilder(text.substring(0, Math.min(text.length(), 16000))));
    }

    private static byte[] bytes(StringBuilder text) {
        byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
        return bytes.length <= LIMIT ? bytes : Arrays.copyOf(bytes, LIMIT);
    }

    private synchronized void load() throws Exception {
        if (loaded) return;
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Crash Reports Could Not Be Opened");
        if (exists(legacy)) admit("legacy", legacy);
        File[] files = directory.listFiles();
        if (files == null) throw new IllegalStateException("Crash Reports Could Not Be Read");
        Arrays.sort(files, Comparator.comparing(File::getName));
        for (File file : files) {
            String name = file.getName().replaceFirst("\\.(bak|new)$", "");
            if (!name.matches("(fatal|exit|start|failure|collaboration)-[a-z0-9-]+\\.txt")) continue;
            String key = name.substring(0, name.length() - 4);
            if (!pending.containsKey(key)) admit(key, new AtomicFile(new File(directory, name)));
        }
        loaded = true;
    }

    private void admit(String key, AtomicFile file) {
        byte[] bytes = null;
        try (var input = file.openRead()) {
            byte[] read = input.readNBytes(LIMIT + 1);
            if (read.length > 0 && read.length <= LIMIT) bytes = read;
        } catch (Exception ignored) {}
        pending.put(key, new Report(file, bytes));
    }

    private static boolean exists(AtomicFile file) {
        File base = file.getBaseFile();
        return base.exists() || new File(base.getPath() + ".bak").exists();
    }

    private synchronized boolean save(String key, byte[] bytes) throws Exception {
        load();
        if (pending.containsKey(key)) return pending.get(key).bytes() != null;
        if (pending.size() >= (key.startsWith("fatal-") ? REPORTS : REPORTS - 4)) return false;
        AtomicFile file = new AtomicFile(new File(directory, key + ".txt"));
        if (exists(file)) return false;
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(bytes);
            file.finishWrite(stream);
            pending.put(key, new Report(file, bytes));
            return true;
        } catch (Throwable failure) {
            file.failWrite(stream);
            throw failure;
        }
    }

    static void collaboration(Diagnostic diagnostic) {
        AndroidCrashes reporter = installed;
        if (reporter == null || diagnostic == null || diagnostic.reason() == Reason.LOCAL_CLOSE || diagnostic.reason() == Reason.CANCELLED) return;
        synchronized (reporter) {
            long now = System.nanoTime();
            if (reporter.lastDiagnostic != 0 && now - reporter.lastDiagnostic < 30_000_000_000L) return;
            reporter.lastDiagnostic = now;
        }
        try {
            String detail = diagnostic.toString();
            if (detail.length() > 4096) return;
            reporter.enqueue("collaboration-" + UUID.randomUUID(), bytes(reporter.header("ReCollab Connection").append(detail).append('\n')));
        } catch (Throwable ignored) {}
    }

    private void enqueue(String key, byte[] bytes) {
        if (!notes.offer(new Note(key, bytes)) || !requested.compareAndSet(false, true)) return;
        try {
            worker.execute(() -> {
                try { flush(); }
                finally { requested.set(false); }
            });
        } catch (RuntimeException unavailable) { requested.set(false); }
    }

    private void flush() {
        try {
            synchronized (this) {
                retryTask = null;
            }
            load();
            if (!recovered) {
                try { recovered = recover(); }
                catch (Throwable ignored) {}
            }
            for (int count = 0; count < 8; count++) {
                Note note = notes.peek();
                if (note == null || !save(note.key(), note.bytes())) break;
                notes.remove();
            }
            if (!announced) announced = save("start-" + process, bytes(header("Android Process Started")));
            send();
        } catch (Throwable ignored) {
        } finally {
            boolean hasWork;
            synchronized (this) {
                hasWork = !recovered || !announced || !notes.isEmpty() || !pending.isEmpty();
            }
            if (hasWork) scheduleRetry(Presentation.active() ? 15_000L : 60_000L);
        }
    }

    private void send() {
        try {
            List<Report> reports;
            synchronized (this) { reports = new ArrayList<>(pending.values()); }
            for (Report report : reports) {
                if (report.bytes() == null) continue;
                if (!upload(report.bytes())) return;
                synchronized (this) {
                    if (!pending.containsValue(report)) continue;
                    report.file().delete();
                    if (!exists(report.file())) pending.values().remove(report);
                }
            }
        } catch (Throwable ignored) {}
    }

    private boolean upload(byte[] bytes) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) URI.create("http://100.127.116.127:8881/crash").toURL().openConnection();
            connection.setConnectTimeout(500);
            connection.setReadTimeout(500);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "text/plain; charset=utf-8");
            connection.setFixedLengthStreamingMode(bytes.length);
            connection.setDoOutput(true);
            try (var output = connection.getOutputStream()) {
                output.write(bytes);
                uploadedBytes += bytes.length;
            }
            int status = connection.getResponseCode();
            return status >= 200 && status < 300;
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }
}
