package redxax.oxy.remotely.android;

import android.app.Application;
import android.os.Debug;
import android.os.SystemClock;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import restudio.rescreen.logging.LogEvent;
import restudio.rescreen.logging.LogSettings;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.android.AndroidDiagnostics;
import restudio.rescreen.ui.core.ScreenManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

final class AndroidLogs implements AutoCloseable {
    private static final int LIMIT = 1024 * 1024;
    private static final int EVENT_LIMIT = 128;
    private static final int TRACE_BYTES = 4 * 1024 * 1024;
    private static final int TRACE_INTERVAL_MICROS = 1000;
    private static final long TRACE_MILLIS = 5_000;
    private static final long HIDDEN_TRACE_MILLIS = 45_000;
    private static final long TERMINAL_TRACE_MILLIS = 25_000;
    private static final long HIDDEN_HEAP_MILLIS = 75_000;
    private static final long HEAP_BYTES = 100L * 1024 * 1024;
    private static final long FOREGROUND_SEND_MILLIS = 2_000;
    private static final long BACKGROUND_SEND_MILLIS = 30_000;
    private static final int BACKGROUND_FLUSH_BYTES = 32 * 1024;
    private final Gson gson = new Gson();
    private final String stream = UUID.randomUUID().toString();
    private final ArrayDeque<Chunk> queue = new ArrayDeque<>();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "Remotely Logs");
        thread.setDaemon(true);
        return thread;
    });
    private AutoCloseable listener;
    private byte[] pending;
    private long batch = 1;
    private int queued;
    private long dropped;
    private volatile long uploadedBytes;
    private volatile boolean closed;
    private final AtomicInteger events = new AtomicInteger();
    private final AtomicLong droppedEvents = new AtomicLong();
    private Application application;
    private boolean captureEnabled;
    private boolean studioTraced;
    private boolean hiddenTraced;
    private boolean terminalTraced;
    private boolean heapDumped;
    private String screen = "";
    private long hiddenSince;
    private ScheduledFuture<?> sendTask;
    private ScheduledFuture<?> hiddenTask;
    private long sendDue = Long.MAX_VALUE;
    private final Runnable presentationChanged = this::presentationChanged;

    private static final class Chunk {
        private final byte[] data;
        private int offset;
        private Chunk(byte[] data) { this.data = data; }
    }

    static AndroidLogs start(Application application) {
        AndroidLogs logs = null;
        if (AndroidDiagnostics.enabled(application)) {
            logs = new AndroidLogs();
            logs.application = application;
            logs.captureEnabled = AndroidDiagnostics.captures(application);
            logs.listener = ReLog.listen(logs::record);
        }
        ReLog.initialize(new LogSettings("Remotely", application.getFilesDir().toPath().resolve("logs"), 7,
                16L * 1024 * 1024, LogSettings.ColorMode.NEVER, true));
        if (logs != null) {
            ScreenManager.getInstance().addPresentationListener(logs.presentationChanged);
            logs.presentationChanged();
            logs.scheduleSend(FOREGROUND_SEND_MILLIS);
        }
        return logs;
    }

    private void record(LogEvent event) {
        if (closed) return;
        if (events.incrementAndGet() > EVENT_LIMIT) {
            events.decrementAndGet();
            droppedEvents.incrementAndGet();
            return;
        }
        try {
            worker.execute(() -> {
                try { if (!closed) encode(event); }
                finally { events.decrementAndGet(); }
            });
        } catch (RuntimeException unavailable) {
            events.decrementAndGet();
            droppedEvents.incrementAndGet();
        }
    }

    private void observeScreen(LogEvent event) {
        if (!captureEnabled || !"Screen Changed".equals(event.message())) return;
        screen = String.valueOf(event.fields().get("to"));
        if (!studioTraced && screen.startsWith("ReSync Studio")) {
            studioTraced = true;
            worker.schedule(() -> trace("foreground"), 500, TimeUnit.MILLISECONDS);
        }
        if (!terminalTraced && screen.equals("Terminal")) {
            terminalTraced = true;
            worker.schedule(() -> {
                if (screen.equals("Terminal") && Presentation.active()) trace("terminal");
                else terminalTraced = false;
            }, TERMINAL_TRACE_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    private void encode(LogEvent event) {
        observeScreen(event);
        JsonObject json = new JsonObject();
        json.addProperty("sequence", event.sequence());
        json.addProperty("time", event.timestamp().toString());
        json.addProperty("level", event.level().name());
        json.addProperty("type", event.type().id());
        json.addProperty("source", event.source().displayName());
        json.addProperty("component", event.component());
        json.addProperty("operation", event.operation());
        json.addProperty("message", event.message());
        json.addProperty("correlation", event.correlationId().toString());
        json.add("fields", gson.toJsonTree(event.fields()));
        if (event.failure() != null) {
            JsonObject failure = new JsonObject();
            failure.addProperty("type", event.failure().type());
            failure.addProperty("message", event.failure().message());
            failure.addProperty("stack", event.failure().stackTrace());
            json.add("failure", failure);
        }
        byte[] data = (json + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (this) {
            if (closed) return;
            if (data.length > LIMIT) { dropped += data.length; return; }
            while (queued + data.length > LIMIT && !queue.isEmpty()) {
                Chunk removed = queue.removeFirst();
                int size = removed.data.length - removed.offset;
                queued -= size;
                dropped += size;
            }
            queue.addLast(new Chunk(data));
            queued += data.length;
            scheduleSend(Presentation.active() ? FOREGROUND_SEND_MILLIS : queued >= BACKGROUND_FLUSH_BYTES ? 250L : BACKGROUND_SEND_MILLIS);
        }
    }

    private synchronized void scheduleSend(long delayMillis) {
        if (closed || worker.isShutdown()) return;
        long clamped = Math.max(0L, delayMillis);
        long due = SystemClock.elapsedRealtime() + clamped;
        if (sendTask != null && !sendTask.isDone() && due >= sendDue) return;
        if (sendTask != null) sendTask.cancel(false);
        sendDue = due;
        try {
            sendTask = worker.schedule(this::send, clamped, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            sendTask = null;
            sendDue = Long.MAX_VALUE;
        }
    }

    private void presentationChanged() {
        synchronized (this) {
            if (closed || worker.isShutdown()) return;
            if (Presentation.active()) {
                hiddenSince = 0;
                if (hiddenTask != null) {
                    hiddenTask.cancel(false);
                    hiddenTask = null;
                }
                if (pending != null || !queue.isEmpty() || dropped != 0 || droppedEvents.get() != 0) {
                    scheduleSend(FOREGROUND_SEND_MILLIS);
                }
                return;
            }
            if (captureEnabled && (!hiddenTraced || !heapDumped)) {
                long now = SystemClock.elapsedRealtime();
                if (hiddenSince == 0) hiddenSince = now;
                if (hiddenTask == null || hiddenTask.isDone()) {
                    long nextDelay = hiddenTraced ? HIDDEN_HEAP_MILLIS : HIDDEN_TRACE_MILLIS;
                    try {
                        hiddenTask = worker.schedule(this::runHiddenCapture, nextDelay, TimeUnit.MILLISECONDS);
                    } catch (RuntimeException ignored) {
                        hiddenTask = null;
                    }
                }
            }
        }
    }

    private void runHiddenCapture() {
        traceHidden();
        synchronized (this) {
            hiddenTask = null;
            if (!closed && !Presentation.active() && captureEnabled && !heapDumped && hiddenSince != 0 && !worker.isShutdown()) {
                long remaining = Math.max(250L, HIDDEN_HEAP_MILLIS - (SystemClock.elapsedRealtime() - hiddenSince));
                try {
                    hiddenTask = worker.schedule(this::runHiddenCapture, remaining, TimeUnit.MILLISECONDS);
                } catch (RuntimeException ignored) {
                    hiddenTask = null;
                }
            }
        }
    }

    private synchronized byte[] batch() {
        if (closed) return null;
        if (pending != null) return pending;
        long lost = droppedEvents.getAndSet(0);
        if (queue.isEmpty() && dropped == 0 && lost == 0) return null;
        ByteArrayOutputStream output = new ByteArrayOutputStream(65536);
        if (lost != 0) output.writeBytes(("\n{\"streamGapEvents\":" + lost + "}\n").getBytes(StandardCharsets.UTF_8));
        if (dropped != 0) {
            output.writeBytes(("\n{\"streamGapBytes\":" + dropped + "}\n").getBytes(StandardCharsets.UTF_8));
            dropped = 0;
        }
        while (!queue.isEmpty() && output.size() < 65536) {
            Chunk chunk = queue.peekFirst();
            int size = Math.min(chunk.data.length - chunk.offset, 65536 - output.size());
            output.write(chunk.data, chunk.offset, size);
            chunk.offset += size;
            queued -= size;
            if (chunk.offset == chunk.data.length) queue.removeFirst();
        }
        pending = output.toByteArray();
        return pending;
    }

    private void trace(String state) {
        if (!captureEnabled || closed) return;
        File file = new File(application.getCacheDir(), "remotely-" + state + ".trace");
        boolean tracing = false;
        try {
            Debug.startMethodTracingSampling(file.getPath(), TRACE_BYTES, TRACE_INTERVAL_MICROS);
            tracing = true;
            Thread.sleep(TRACE_MILLIS);
            Debug.stopMethodTracing();
            tracing = false;
            post(state, Files.readAllBytes(file.toPath()));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
        } finally {
            if (tracing) try { Debug.stopMethodTracing(); }
            catch (RuntimeException ignored) { }
            file.delete();
        }
    }

    private void post(String state, byte[] bytes) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) URI.create("http://100.127.116.127:8881/profile").toURL().openConnection();
        try {
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(5000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/octet-stream");
            connection.setRequestProperty("X-Remotely-Process", stream);
            connection.setRequestProperty("X-Remotely-State", state);
            connection.setRequestProperty("X-Remotely-Time", Long.toString(SystemClock.elapsedRealtime()));
            connection.setFixedLengthStreamingMode(bytes.length);
            connection.setDoOutput(true);
            try (var output = connection.getOutputStream()) { output.write(bytes); }
            connection.getResponseCode();
        } finally {
            connection.disconnect();
        }
    }

    private void traceHidden() {
        if (!captureEnabled || closed) return;
        if (Presentation.active()) { hiddenSince = 0; return; }
        long now = SystemClock.elapsedRealtime();
        if (hiddenSince == 0) hiddenSince = now;
        if (!heapDumped && now - hiddenSince >= HIDDEN_HEAP_MILLIS) heap();
        if (hiddenTraced || now - hiddenSince < HIDDEN_TRACE_MILLIS) return;
        hiddenTraced = true;
        trace("background");
    }

    private void heap() {
        if (!captureEnabled || closed) return;
        Runtime runtime = Runtime.getRuntime();
        if (runtime.totalMemory() - runtime.freeMemory() < HEAP_BYTES) return;
        heapDumped = true;
        File marker = new File(application.getCacheDir(), "remotely-heap-" + new File(application.getApplicationInfo().sourceDir).lastModified());
        if (marker.exists()) return;
        File file = new File(application.getCacheDir(), "remotely-heap.hprof");
        HttpURLConnection connection = null;
        try {
            Files.write(marker.toPath(), new byte[0]);
            Debug.dumpHprofData(file.getPath());
            connection = (HttpURLConnection) URI.create("http://100.127.116.127:8881/heap").toURL().openConnection();
            connection.setConnectTimeout(2000);
            connection.setReadTimeout(30000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/gzip");
            connection.setRequestProperty("X-Remotely-Process", stream);
            connection.setChunkedStreamingMode(256 * 1024);
            connection.setDoOutput(true);
            try (GZIPOutputStream output = new GZIPOutputStream(connection.getOutputStream(), 256 * 1024)) { Files.copy(file.toPath(), output); }
            connection.getResponseCode();
        } catch (Exception ignored) {
        } finally {
            if (connection != null) connection.disconnect();
            file.delete();
        }
    }

    private void send() {
        synchronized (this) {
            sendTask = null;
            sendDue = Long.MAX_VALUE;
        }
        HttpURLConnection connection = null;
        try {
            byte[] bytes = batch();
            if (bytes == null) return;
            connection = (HttpURLConnection) URI.create("http://100.127.116.127:8881/logs").toURL().openConnection();
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/x-ndjson");
            connection.setRequestProperty("X-Remotely-Stream", stream);
            connection.setRequestProperty("X-Remotely-Batch", Long.toString(batch));
            connection.setFixedLengthStreamingMode(bytes.length);
            connection.setDoOutput(true);
            try (var output = connection.getOutputStream()) {
                output.write(bytes);
                uploadedBytes += bytes.length;
            }
            int status = connection.getResponseCode();
            if (status >= 200 && status < 300) synchronized (this) {
                if (pending == bytes) { pending = null; batch++; }
            }
        } catch (Exception ignored) {
        } finally {
            if (connection != null) connection.disconnect();
            synchronized (this) {
                if (!closed) {
                    if (pending != null) scheduleSend(Presentation.active() ? 5_000L : BACKGROUND_SEND_MILLIS);
                    else if (!queue.isEmpty() || dropped != 0 || droppedEvents.get() != 0) scheduleSend(250L);
                }
            }
        }
    }

    @Override
    public void close() {
        ScreenManager.getInstance().removePresentationListener(presentationChanged);
        synchronized (this) {
            if (closed) return;
            closed = true;
            if (sendTask != null) {
                sendTask.cancel(false);
                sendTask = null;
            }
            if (hiddenTask != null) {
                hiddenTask.cancel(false);
                hiddenTask = null;
            }
            sendDue = Long.MAX_VALUE;
            queue.clear();
            queued = 0;
            pending = null;
        }
        try { if (listener != null) listener.close(); }
        catch (Exception ignored) { }
        worker.shutdownNow();
    }

    long uploadedBytes() { return uploadedBytes; }
}
