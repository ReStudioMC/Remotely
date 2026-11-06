package redxax.oxy.remotely.android;

import android.net.TrafficStats;
import android.os.BatteryManager;
import android.os.Debug;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.android.AndroidDiagnostics;
import restudio.rescreen.platform.android.AndroidReScreenView.RenderUsage;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.LineGraphWidget;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

final class AndroidNetworkUsage {
    record Snapshot(long revision, boolean supported, boolean running, boolean partial, long coverageMillis,
                    long intervalMillis, double download, double upload, double averageDownload, double averageUpload,
                    double peakDownload, double peakUpload, long totalDownload, long totalUpload,
                    double diagnosticsRate, long diagnosticsTotal, long heapUsed, long heapLimit, List<LineGraphWidget.Point> points) {
        Snapshot { points = List.copyOf(points); }
    }

    private record Interval(long start, long end, double download, double upload) { }

    private record Reading(long time, long awake, long cpu, long download, long upload, long diagnostics,
                           Long charge, Long current, Long level, Long status, Long allocated, Long collections,
                           Long collectionMillis, Long blockingMillis, Long uiCpuNanos, RenderUsage render) { }

    private static final long WINDOW = 60_000;
    private static final long MAX_INTERVAL = 5_000;
    private static final long LOG_INTERVAL = 30_000;
    private final Interval[] ring = new Interval[61];
    private final LongSupplier diagnostics;
    private final boolean debug;
    private final BatteryManager battery;
    private final RemotelyApplication application;
    private final AndroidCpuUsage cpuUsage;
    private int head;
    private int size;
    private long revision;
    private long previousTime = -1;
    private long previousDownload;
    private long previousUpload;
    private long previousDiagnostics;
    private long totalDownload;
    private long totalUpload;
    private boolean baseline;
    private boolean running;
    private boolean foreground;
    private boolean connections;
    private boolean partial;
    private long lastMemoryWarning;
    private long graphRevision = -1;
    private Snapshot snapshot;
    private Reading reading;

    AndroidNetworkUsage(RemotelyApplication application, LongSupplier diagnostics) {
        this.application = application;
        this.diagnostics = diagnostics;
        debug = AndroidDiagnostics.enabled(application);
        battery = debug ? application.getSystemService(BatteryManager.class) : null;
        cpuUsage = debug ? new AndroidCpuUsage(application::scheduler) : null;
        read(false);
    }

    synchronized Snapshot snapshot() {
        if (graphRevision == snapshot.revision()) return snapshot;
        List<LineGraphWidget.Point> points = new ArrayList<>(size);
        for (int index = 0; index < size; index++) {
            Interval interval = ring[(head + index) % ring.length];
            long ageSeconds = Math.round((previousTime - interval.end()) / 1000.0);
            String age = ageSeconds == 0 ? "Now" : ageSeconds + "s Ago";
            String label = ageSeconds % 10 == 0 ? age : "";
            String hint = age + " · Download " + rate(interval.download()) + " · Upload " + rate(interval.upload())
                    + " · " + seconds(interval.end() - interval.start()) + "s Interval";
            points.add(new LineGraphWidget.Point(Long.toString(interval.end()), label, interval.download() + interval.upload(), hint));
        }
        snapshot = new Snapshot(snapshot.revision(), snapshot.supported(), snapshot.running(), snapshot.partial(), snapshot.coverageMillis(),
                snapshot.intervalMillis(), snapshot.download(), snapshot.upload(), snapshot.averageDownload(), snapshot.averageUpload(),
                snapshot.peakDownload(), snapshot.peakUpload(), snapshot.totalDownload(), snapshot.totalUpload(), snapshot.diagnosticsRate(),
                snapshot.diagnosticsTotal(), snapshot.heapUsed(), snapshot.heapLimit(), points);
        graphRevision = snapshot.revision();
        return snapshot;
    }

    void state(boolean nextForeground, boolean nextConnections) {
        if (foreground == nextForeground && connections == nextConnections) return;
        boolean active = nextForeground || nextConnections;
        if (debug) logUsage(!running ? "Start" : !active ? "Stop" : "Transition", nextForeground, nextConnections);
        foreground = nextForeground;
        connections = nextConnections;
        if (running == active) return;
        running = active;
        if (active) clear();
        read(false);
    }

    void sample() {
        if (!running) return;
        read(true);
        if (debug && reading != null && previousTime - reading.time() >= LOG_INTERVAL) logUsage("Window", foreground, connections);
    }

    private void logUsage(String reason, boolean nextForeground, boolean nextConnections) {
        long time = SystemClock.elapsedRealtime();
        long awake = SystemClock.uptimeMillis();
        long cpuTime = Process.getElapsedCpuTime();
        long download = TrafficStats.getUidRxBytes(Process.myUid());
        long upload = TrafficStats.getUidTxBytes(Process.myUid());
        long diagnosticBytes = Math.max(0, diagnostics.getAsLong());
        Reading next = new Reading(time, awake, cpuTime, download, upload, diagnosticBytes,
                property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
                property(BatteryManager.BATTERY_PROPERTY_CAPACITY), property(BatteryManager.BATTERY_PROPERTY_STATUS),
                runtimeCounter("art.gc.bytes-allocated"), runtimeCounter("art.gc.gc-count"),
                runtimeCounter("art.gc.gc-time"), runtimeCounter("art.gc.blocking-gc-time"),
                Looper.myLooper() == Looper.getMainLooper() ? Debug.threadCpuTimeNanos() : null, application.renderUsage());
        Reading before = reading;
        long elapsed = before == null ? 0 : time - before.time();
        Long cpu = before == null ? null : delta(before.cpu(), next.cpu());
        Long received = before == null ? null : delta(before.download(), next.download());
        Long sent = before == null ? null : delta(before.upload(), next.upload());
        Long payload = before == null ? null : delta(before.diagnostics(), next.diagnostics());
        Long chargeDelta = before == null || before.charge() == null || next.charge() == null ? null : next.charge() - before.charge();
        Long uiCpuNanos = before == null ? null : change(before.uiCpuNanos(), next.uiCpuNanos());
        RenderUsage renderBefore = before == null ? null : before.render();
        RenderUsage renderNext = next.render();
        boolean sameRenderOwner = renderBefore != null && renderNext != null && renderBefore.owner() == renderNext.owner();
        Long renderFrames = sameRenderOwner ? delta(renderBefore.frames(), renderNext.frames()) : null;
        Long renderCpuNanos = sameRenderOwner ? delta(renderBefore.cpuNanos(), renderNext.cpuNanos()) : null;
        Long callbackCpuNanos = uiCpuNanos == null || renderCpuNanos == null || uiCpuNanos < renderCpuNanos ? null : uiCpuNanos - renderCpuNanos;
        Runtime runtime = Runtime.getRuntime();
        ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                .component(AndroidNetworkUsage.class).with("process", AndroidCrashes.process()).with("reason", reason)
                .with("windowState", before == null ? "None" : foreground ? "Foreground" : "Background")
                .with("windowConnections", before != null && connections)
                .with("nextState", nextForeground ? "Foreground" : nextConnections ? "Background" : "Stopped")
                .with("nextConnections", nextConnections).with("elapsedMs", elapsed)
                .with("resourceTimeMs", time)
                .with("deviceAwakeMs", before == null ? 0 : Math.max(0, awake - before.awake()))
                .with("processCpuMs", available(cpu))
                .with("processCpuPercentOneCore", cpu == null || elapsed <= 0 ? "Unavailable" : cpu * 100.0 / elapsed)
                .with("uiCpuPercentOneCore", uiCpuNanos == null || elapsed <= 0 ? "Unavailable" : uiCpuNanos / (elapsed * 10_000.0))
                .with("frameCauses", application.frameCauses()).with("renderFrames", available(renderFrames)).with("renderCpuNanos", available(renderCpuNanos))
                .with("renderOwner", renderNext == null ? "Unavailable" : renderNext.owner())
                .with("renderCpuPercentOneCore", renderCpuNanos == null || elapsed <= 0 ? "Unavailable" : renderCpuNanos / (elapsed * 10_000.0))
                .with("uiCallbackCpuPercentOneCore", callbackCpuNanos == null || elapsed <= 0 ? "Unavailable" : callbackCpuNanos / (elapsed * 10_000.0))
                .with("renderWindow", sameRenderOwner ? "Same Owner" : "Owner Changed Or Unavailable")
                .with("cpuBasis", "Process CPU / Monotonic Elapsed Including Sleep, 100% = One Core")
                .with("uidDownloadBytes", available(received)).with("uidUploadBytes", available(sent))
                .with("uidDownloadBytesPerSecond", perSecond(received, elapsed)).with("uidUploadBytesPerSecond", perSecond(sent, elapsed))
                .with("diagnosticPayloadBytesPerSecond", perSecond(payload, elapsed))
                .with("javaHeapUsedBytes", runtime.totalMemory() - runtime.freeMemory()).with("javaHeapLimitBytes", runtime.maxMemory())
                .with("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
                .with("javaAllocatedBytesPerSecond", perSecond(before == null ? null : change(before.allocated(), next.allocated()), elapsed))
                .with("collections", available(before == null ? null : change(before.collections(), next.collections())))
                .with("collectionMs", available(before == null ? null : change(before.collectionMillis(), next.collectionMillis())))
                .with("blockingCollectionMs", available(before == null ? null : change(before.blockingMillis(), next.blockingMillis())))
                .with("batteryScope", "Whole Device, Not App Energy")
                .with("deviceChargeStartUah", available(before == null ? null : before.charge()))
                .with("deviceChargeEndUah", available(next.charge())).with("deviceChargeDeltaUah", available(chargeDelta))
                .with("deviceCurrentNowUa", available(next.current())).with("deviceCurrentSign", "Positive Charging, Negative Discharging")
                .with("deviceLevelStartPercent", available(before == null ? null : before.level()))
                .with("deviceLevelEndPercent", available(next.level()))
                .with("deviceBatteryStatusStart", batteryStatus(before == null ? null : before.status()))
                .with("deviceBatteryStatusEnd", batteryStatus(next.status())).debug("Android Resource Usage");
        reading = nextForeground || nextConnections ? next : null;
        cpuUsage.sample(reason, foreground, nextForeground, nextForeground || nextConnections, time);
    }

    private Long property(int id) {
        if (battery == null) return null;
        try {
            long value = battery.getLongProperty(id);
            if (value == Long.MIN_VALUE || value == Integer.MIN_VALUE) return null;
            if (id == BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER && value < 0) return null;
            if (id == BatteryManager.BATTERY_PROPERTY_CAPACITY && (value < 0 || value > 100)) return null;
            return value;
        } catch (RuntimeException unavailable) { return null; }
    }

    private static String batteryStatus(Long status) {
        if (status == null) return "Unavailable";
        return switch (status.intValue()) {
            case BatteryManager.BATTERY_STATUS_CHARGING -> "Charging";
            case BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging";
            case BatteryManager.BATTERY_STATUS_FULL -> "Full";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not Charging";
            default -> "Unknown";
        };
    }

    private static Long delta(long before, long after) { return before < 0 || after < before ? null : after - before; }
    private static Long change(Long before, Long after) { return before == null || after == null ? null : delta(before, after); }
    private static Long runtimeCounter(String key) {
        try {
            String value = Debug.getRuntimeStat(key);
            return value == null ? null : Long.parseLong(value);
        } catch (RuntimeException unavailable) { return null; }
    }
    private static Object available(Object value) { return value == null ? "Unavailable" : value; }
    private static Object perSecond(Long bytes, long elapsed) { return bytes == null || elapsed <= 0 ? "Unavailable" : bytes * 1000.0 / elapsed; }

    private synchronized void read(boolean measure) {
        long now = SystemClock.elapsedRealtime();
        long download = TrafficStats.getUidRxBytes(Process.myUid());
        long upload = TrafficStats.getUidTxBytes(Process.myUid());
        long diagnosticBytes = Math.max(0, diagnostics.getAsLong());
        boolean supported = download >= 0 && upload >= 0;
        long elapsed = previousTime < 0 ? 0 : now - previousTime;
        boolean valid = supported && baseline && download >= previousDownload && upload >= previousUpload;
        boolean interval = measure && elapsed > 0 && elapsed <= MAX_INTERVAL;
        double down = 0;
        double up = 0;
        double diagnosticRate = interval && diagnosticBytes >= previousDiagnostics ? (diagnosticBytes - previousDiagnostics) * 1000.0 / elapsed : 0;
        if (measure && elapsed > MAX_INTERVAL) clear();
        if (valid) {
            long received = download - previousDownload;
            long sent = upload - previousUpload;
            totalDownload = add(totalDownload, received);
            totalUpload = add(totalUpload, sent);
            if (interval) {
                down = received * 1000.0 / elapsed;
                up = sent * 1000.0 / elapsed;
                append(new Interval(previousTime, now, down, up));
            }
        } else if (!supported || baseline && (download < previousDownload || upload < previousUpload)) {
            partial = true;
            clear();
        }
        baseline = supported;
        previousTime = now;
        previousDownload = download;
        previousUpload = upload;
        previousDiagnostics = diagnosticBytes;
        trim(now);
        publish(supported, interval && valid ? elapsed : 0, down, up, diagnosticRate, diagnosticBytes);
    }

    private static long add(long total, long bytes) { return bytes > Long.MAX_VALUE - total ? Long.MAX_VALUE : total + bytes; }

    private void append(Interval interval) {
        if (size == ring.length) {
            ring[head] = null;
            head = (head + 1) % ring.length;
            size--;
        }
        ring[(head + size) % ring.length] = interval;
        size++;
    }

    private void clear() {
        while (size > 0) {
            ring[head] = null;
            head = (head + 1) % ring.length;
            size--;
        }
    }

    private void trim(long now) {
        while (size > 0 && ring[head].end() <= now - WINDOW) {
            ring[head] = null;
            head = (head + 1) % ring.length;
            size--;
        }
    }

    private void publish(boolean supported, long elapsed, double down, double up, double diagnosticRate, long diagnosticBytes) {
        long now = previousTime;
        long coverage = 0;
        double received = 0;
        double sent = 0;
        double peakDown = 0;
        double peakUp = 0;
        for (int index = 0; index < size; index++) {
            Interval interval = ring[(head + index) % ring.length];
            long duration = interval.end() - Math.max(interval.start(), now - WINDOW);
            if (duration <= 0) continue;
            coverage += duration;
            received += interval.download() * duration;
            sent += interval.upload() * duration;
            peakDown = Math.max(peakDown, interval.download());
            peakUp = Math.max(peakUp, interval.upload());
        }
        Runtime runtime = Runtime.getRuntime();
        long heapUsed = runtime.totalMemory() - runtime.freeMemory();
        long heapLimit = runtime.maxMemory();
        if (running && heapUsed >= heapLimit * 0.85 && (lastMemoryWarning == 0 || now - lastMemoryWarning >= 30_000)) {
            lastMemoryWarning = now;
            var screen = ScreenManager.getInstance().getCurrentScreen();
            ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                    .component(AndroidNetworkUsage.class).with("used", heapUsed).with("limit", heapLimit)
                    .with("screen", screen == null ? "None" : screen.getClass().getSimpleName()).warn("Android Heap Pressure");
        }
        snapshot = new Snapshot(++revision, supported, running, partial, coverage, elapsed, down, up,
                coverage == 0 ? 0 : received / coverage, coverage == 0 ? 0 : sent / coverage,
                peakDown, peakUp, totalDownload, totalUpload, diagnosticRate, diagnosticBytes, heapUsed, heapLimit, List.of());
    }

    static String seconds(long millis) { return String.format(Locale.ROOT, "%.1f", millis / 1000.0); }
    static String rate(double value) { return bytes(value) + "/s"; }
    static String bytes(double value) {
        if (value < 1024) return String.format(Locale.ROOT, "%.0f B", value);
        if (value < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KiB", value / 1024);
        if (value < 1024 * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MiB", value / (1024 * 1024));
        return String.format(Locale.ROOT, "%.2f GiB", value / (1024 * 1024 * 1024));
    }
}
