package redxax.oxy.remotely.android;

import android.Manifest;
import android.app.Application;
import android.content.Intent;
import android.content.MutableContextWrapper;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import restudio.rebase.minecraft.assets.PanoramaPlatform.SelectedZip;
import restudio.rebase.platform.android.AndroidReStudioHost;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.android.AndroidDiagnostics;
import restudio.rescreen.platform.android.AndroidReScreenView;
import restudio.rescreen.platform.android.AndroidHttpTransport;
import restudio.rescreen.platform.android.AndroidScheduler;
import restudio.rescreen.platform.android.AndroidNetworks;
import restudio.rescreen.platform.android.AndroidWebSocketTransport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;

public final class RemotelyApplication extends Application {
    private static final int CLOSE_ATTEMPTS = 3;
    private static final long CLOSE_TIMEOUT = 15_000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable networkSample = this::sampleNetworkUsage;
    private AndroidUpdates updates;
    private AndroidNetworkUsage networkUsage;
    private long networkSampleInterval;
    private AndroidHttpTransport http;
    private AndroidHttpTransport drain;
    private AndroidWebSocketTransport sockets;
    private AndroidScheduler scheduler;
    private AndroidLogs logs;
    private AndroidNetworks networks;
    private Owner owner;
    private RemotelyActivity waiting;
    private RemotelyActivity resumed;
    private AndroidConnectionService service;
    private AndroidConnectionService.Notice notice;
    private boolean serviceStarting;
    private boolean serviceBlocked;
    private boolean notificationRequested;
    private boolean settingsRequested;

    private static final class Owner {
        private final MutableContextWrapper context;
        private RemotelyActivity activity;
        private AndroidReScreenView view;
        private AndroidComposition composition;
        private boolean retiring;
        private boolean exhausted;
        private boolean viewCloseFailed;
        private int attempts;
        private long generation;
        private long failedAttempt = -1;
        private Throwable failure;
        private String stage = "Composition";
        private Runnable deadline;
        private Runnable retry;

        private Owner(RemotelyActivity activity) {
            this.activity = activity;
            context = new MutableContextWrapper(activity);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        notificationRequested = getSharedPreferences("connections-native", MODE_PRIVATE).getBoolean("notification-requested", false);
        AndroidCrashes.install(this);
        System.setProperty("java.io.tmpdir", getCacheDir().getAbsolutePath());
        logs = AndroidLogs.start(this);
        networkUsage = new AndroidNetworkUsage(this, () -> (logs == null ? 0 : logs.uploadedBytes()) + AndroidCrashes.uploadedBytes());
        networks = new AndroidNetworks(this);
        networks.start();
        http = new AndroidHttpTransport();
        drain = new AndroidHttpTransport(false);
        sockets = new AndroidWebSocketTransport(this);
        scheduler = new AndroidScheduler();
        AndroidReStudioHost.install(this, http, drain, sockets);
        updates = new AndroidUpdates(this);
    }

    AndroidUpdates updates() { return updates; }

    RemotelyActivity updateActivity() {
        requireMainThread();
        return resumed != null && acceptsInput(resumed) ? resumed : null;
    }

    void attach(RemotelyActivity activity) {
        requireMainThread();
        waiting = activity;
        if (owner == null) openWaiting();
        else if (owner.retiring) showRetirement();
        else if (owner.activity != activity) {
            if (owner.activity != null && owner.activity.isFinishing()) {
                retire(owner);
                showRetirement();
                return;
            }
            detach(owner);
            owner.context.setBaseContext(activity);
            owner.activity = activity;
            activity.showScreen(owner.view);
            activityLog(activity, "Android Activity Owner Reattached");
        }
    }

    void resume(RemotelyActivity activity) {
        requireMainThread();
        resumed = activity;
        serviceBlocked = false;
        if (waiting != activity) attach(activity);
        if (acceptsInput(activity)) owner.view.resume();
        updateConnections();
        openConnectionSettings();
        updates.accessResult();
        connectionLog("Android Activity Resumed");
    }

    void pause(RemotelyActivity activity) {
        requireMainThread();
        if (resumed == activity) resumed = null;
        updateNetworkUsage();
        if (owner != null && owner.activity == activity) owner.view.pause();
        if (service != null) service.update(notice);
        connectionLog("Android Activity Paused");
    }

    void release(RemotelyActivity activity) {
        requireMainThread();
        if (resumed == activity) resumed = null;
        updateNetworkUsage();
        if (waiting == activity) waiting = null;
        if (owner == null || owner.activity != activity) return;
        updates.cancel();
        if (activity.isFinishing() || owner.retiring) retire(owner);
        else {
            detach(owner);
            updateConnections();
            activityLog(activity, "Android Activity Owner Retained");
        }
    }

    private void detach(Owner target) {
        target.view.pause();
        RemotelyActivity activity = target.activity;
        if (activity != null) {
            if (resumed == activity) resumed = null;
            activity.detachScreen(target.view);
        }
        target.activity = null;
        target.context.setBaseContext(this);
    }

    void connections(AndroidComposition source, AndroidConnectionService.Notice next) {
        requireMainThread();
        if (owner == null || owner.composition != source || owner.retiring) return;
        if (next == null ? notice == null : next.equals(notice)) return;
        notice = next;
        updateConnections();
    }

    void serviceStarted(AndroidConnectionService source) {
        requireMainThread();
        serviceStarting = false;
        service = source;
        source.update(notice);
    }

    void serviceDestroyed(AndroidConnectionService source) {
        requireMainThread();
        if (service != source) return;
        service = null;
        serviceStarting = false;
        updateConnections();
    }

    void serviceFailed(AndroidConnectionService source) {
        requireMainThread();
        if (service == source) serviceBlocked = true;
    }

    void connectionSettings(RemotelyActivity activity) {
        requireMainThread();
        if (waiting != activity) return;
        settingsRequested = true;
        openConnectionSettings();
    }

    private void openConnectionSettings() {
        if (!settingsRequested || resumed == null || !acceptsInput(resumed) || owner.composition == null) return;
        settingsRequested = false;
        owner.composition.connectionSettings();
    }

    private void updateConnections() {
        updateNetworkUsage();
        if (service != null) service.update(notice);
        if (notice == null) return;
        if (resumed == null || waiting != resumed || resumed.isFinishing() || resumed.isDestroyed()) return;
        if (service == null && !serviceStarting && !serviceBlocked) {
            serviceStarting = true;
            try {
                startForegroundService(new Intent(this, AndroidConnectionService.class));
                connectionLog("Android Connection Service Requested");
            } catch (RuntimeException failure) {
                serviceStarting = false;
                serviceBlocked = true;
                connectionLog("Android Connection Service Deferred", failure);
            }
        }
        if (!notificationRequested) {
            notificationRequested = true;
            getSharedPreferences("connections-native", MODE_PRIVATE).edit().putBoolean("notification-requested", true).apply();
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                resumed.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1419);
            }
        }
    }

    AndroidNetworkUsage networkUsage() { return networkUsage; }

    String frameCauses() { return owner == null || owner.view == null ? "" : owner.view.frameCauses(); }
    AndroidReScreenView.RenderUsage renderUsage() { return owner == null || owner.view == null ? null : owner.view.renderUsage(); }

    private void updateNetworkUsage() {
        networkUsage.state(resumed != null, notice != null);
        long interval = resumed != null ? 1_000L : notice != null && AndroidDiagnostics.enabled(this) ? 30_000L : 0L;
        if (networkSampleInterval == interval) return;
        networkSampleInterval = interval;
        main.removeCallbacks(networkSample);
        if (interval > 0) main.postDelayed(networkSample, interval);
    }

    private void sampleNetworkUsage() {
        if (networkSampleInterval <= 0) return;
        networkUsage.sample();
        main.postDelayed(networkSample, networkSampleInterval);
    }

    void connectionLog(String message) { connectionLog(message, null); }

    void activityLog(RemotelyActivity activity, String message) {
        if (!AndroidDiagnostics.enabled(this)) return;
        Intent intent = activity.getIntent();
        ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                .component(RemotelyActivity.class).with("activity", System.identityHashCode(activity))
                .with("process", AndroidCrashes.process())
                .with("task", activity.getTaskId()).with("finishing", activity.isFinishing())
                .with("destroyed", activity.isDestroyed()).with("changingConfigurations", activity.isChangingConfigurations())
                .with("configurationChanges", activity.getChangingConfigurations())
                .with("intentAction", intent == null ? "" : intent.getAction())
                .with("intentFlags", intent == null ? 0 : intent.getFlags()).debug(message);
    }

    void connectionLog(String message, Throwable failure) {
        if (!AndroidDiagnostics.enabled(this)) return;
        PowerManager power = getSystemService(PowerManager.class);
        var log = ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                .component(AndroidConnectionService.class).with("background", resumed == null)
                .with("process", AndroidCrashes.process())
                .with("sessions", notice != null).with("service", service != null)
                .with("interactive", power != null && power.isInteractive())
                .with("idle", power != null && power.isDeviceIdleMode())
                .with("powerSave", power != null && power.isPowerSaveMode())
                .with("batteryExempt", power != null && power.isIgnoringBatteryOptimizations(getPackageName()));
        if (failure == null) log.debug(message);
        else {
            log.warn(message, failure);
            AndroidCrashes.failure(message, failure);
        }
    }

    boolean acceptsInput(RemotelyActivity activity) {
        requireMainThread();
        return owner != null && owner.activity == activity && waiting == activity && !owner.retiring;
    }

    Async<SelectedZip> pickPanorama(AndroidReScreenView view) {
        RemotelyActivity activity = pickerActivity(view);
        return activity == null ? Async.failed(new IllegalStateException("Open Remotely To Choose A Panorama")) : activity.pickPanorama();
    }

    Async<byte[]> pickSshKey(AndroidReScreenView view) {
        RemotelyActivity activity = pickerActivity(view);
        if (activity == null) return Async.failed(new IllegalStateException("Open Remotely To Choose An SSH Key"));
        return activity.pickDocument("*/*").thenCompose(uri -> uri == null ? Async.completed(new byte[0]) : Async.supplyAsync(() -> {
            try (var input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("The SSH Key Could Not Be Opened");
                int limit = 128 * 1024;
                byte[] key = input.readNBytes(limit + 1);
                if (key.length <= limit) return key;
                Arrays.fill(key, (byte) 0);
                throw new IOException("The SSH Key Exceeds The Size Limit");
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }));
    }

    Async<List<Uri>> pickUpload(AndroidReScreenView view) {
        RemotelyActivity activity = pickerActivity(view);
        return activity == null ? Async.failed(new IllegalStateException("Open Remotely To Choose Files")) : activity.pickDocuments(true, "*/*");
    }

    Async<String> pickWallpaper(AndroidReScreenView view) {
        RemotelyActivity activity = pickerActivity(view);
        if (activity == null) return Async.failed(new IllegalStateException("Open Remotely To Choose An Image"));
        return activity.pickDocument("image/*").thenCompose(uri -> uri == null ? Async.completed(null) : view.prepareWallpaper(uri));
    }

    private RemotelyActivity pickerActivity(AndroidReScreenView view) {
        requireMainThread();
        return owner != null && owner.view == view && resumed != null && acceptsInput(resumed) ? resumed : null;
    }

    void retry(RemotelyActivity activity) {
        requireMainThread();
        if (waiting != activity || owner == null || !owner.retiring || !owner.exhausted) return;
        owner.attempts = 0;
        owner.exhausted = false;
        attempt(owner);
    }

    void execute(Runnable action) {
        if (!main.post(action)) throw new IllegalStateException("Android Main Thread Is Unavailable");
    }

    private void openWaiting() {
        RemotelyActivity activity = waiting;
        if (owner != null || activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Owner next = new Owner(activity);
        owner = next;
        next.view = new AndroidReScreenView(next.context, () -> {
            if (owner != next || next.retiring) throw new IllegalStateException("The Android Window Is Retiring");
            next.composition = new AndroidComposition(this, next.view);
            execute(this::openConnectionSettings);
            return next.composition.start();
        });
        activity.showScreen(next.view);
    }

    private void retire(Owner target) {
        if (target.retiring) return;
        target.retiring = true;
        target.view.pause();
        if (target.activity != null) target.activity.showRetirement(false);
        attempt(target);
    }

    private void attempt(Owner target) {
        if (owner != target || !target.retiring) return;
        clearTimers(target);
        long generation = ++target.generation;
        target.attempts++;
        showRetirement();
        if (target.viewCloseFailed) {
            failed(target, generation, target.failure);
            return;
        }
        target.deadline = () -> failed(target, generation, new IllegalStateException("Remotely Is Still Closing"));
        main.postDelayed(target.deadline, CLOSE_TIMEOUT);
        try {
            Async<Void> closed = target.composition == null ? Async.completed(null) : target.composition.close();
            retirementLog(target, "Android Retirement Started", null);
            closed.whenComplete((ignored, failure) -> execute(() -> {
                if (owner != target || generation != target.generation) return;
                if (failure != null) {
                    failed(target, generation, failure);
                    return;
                }
                clearTimers(target);
                target.stage = "Android View";
                try { target.view.close(); }
                catch (Throwable problem) {
                    target.viewCloseFailed = true;
                    target.failedAttempt = -1;
                    failed(target, generation, problem);
                    return;
                }
                target.stage = "Complete";
                retirementLog(target, "Android Retirement Finished", null);
                owner = null;
                notice = null;
                updateConnections();
                openWaiting();
            }));
        } catch (Throwable failure) { failed(target, generation, failure); }
    }

    private void failed(Owner target, long generation, Throwable failure) {
        if (owner != target || generation != target.generation || target.failedAttempt == generation) return;
        target.failedAttempt = generation;
        target.failure = failure;
        retirementLog(target, "Android Retirement Failed", failure);
        AndroidCrashes.failure("Android Retirement Failed: " + (target.composition == null ? target.stage : target.composition.closeStage()), failure);
        if (target.deadline != null) main.removeCallbacks(target.deadline);
        target.deadline = null;
        if (target.attempts >= CLOSE_ATTEMPTS) {
            target.exhausted = true;
            showRetirement();
            return;
        }
        target.retry = () -> {
            if (owner == target && generation == target.generation) attempt(target);
        };
        main.postDelayed(target.retry, target.attempts == 1 ? 250 : 1_000);
    }

    private void retirementLog(Owner target, String message, Throwable failure) {
        if (!AndroidDiagnostics.enabled(this)) return;
        String stage = target.stage.equals("Composition") && target.composition != null ? target.composition.closeStage() : target.stage;
        var log = ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely"))
                .component(RemotelyApplication.class).operation("Retire Android Window")
                .with("process", AndroidCrashes.process())
                .with("stage", stage).with("attempt", target.attempts).with("generation", target.generation)
                .with("background", resumed == null).with("activityFinishing", target.activity != null && target.activity.isFinishing())
                .with("activityDestroyed", target.activity != null && target.activity.isDestroyed());
        if (failure == null) log.debug(message);
        else log.warn(message, failure);
    }

    private void showRetirement() {
        if (waiting != null && owner != null && owner.retiring && !waiting.isFinishing() && !waiting.isDestroyed()) {
            waiting.showRetirement(owner.exhausted);
        }
    }

    private void clearTimers(Owner target) {
        if (target.deadline != null) main.removeCallbacks(target.deadline);
        if (target.retry != null) main.removeCallbacks(target.retry);
        target.deadline = null;
        target.retry = null;
    }

    private static void requireMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Android Ownership Requires The Main Thread");
    }

    public AndroidHttpTransport http() { return http; }
    public AndroidHttpTransport drain() { return drain; }
    public AndroidWebSocketTransport sockets() { return sockets; }
    public AndroidScheduler scheduler() { return scheduler; }
}
