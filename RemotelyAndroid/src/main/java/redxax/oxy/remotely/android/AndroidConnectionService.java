package redxax.oxy.remotely.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

public final class AndroidConnectionService extends Service {
    private static final String CHANNEL = "live-connections";
    private static final int NOTIFICATION = 41;
    private static final String DISMISSED = "redxax.oxy.remotely.android.CONNECTION_DISMISSED";
    private RemotelyApplication application;
    private NotificationManager notifications;
    private PowerManager.WakeLock wake;
    private Notice shown;
    private boolean foreground;
    private boolean stopping;
    private String dismissed;
    private Bitmap logo;
    private Icon icon;

    public record Meter(int percent, boolean busy, int normal, int warning, int danger) { }

    public record Notice(String key, String title, String status, String detail, String chip, boolean promoted, boolean showOnLockScreen,
                         Bitmap artwork, Bitmap chipIcon, int accentColor, String group, Meter meter) {
        public Notice { Objects.requireNonNull(key); }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        application = (RemotelyApplication) getApplication();
        notifications = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Live Connections", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Server Connections Kept Active In The Background");
        channel.setShowBadge(false);
        notifications.createNotificationChannel(channel);
        PowerManager power = getSystemService(PowerManager.class);
        if (power != null) {
            wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Remotely:Connections");
            wake.setReferenceCounted(false);
        }
        application.connectionLog("Android Connection Service Created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && DISMISSED.equals(intent.getAction())) {
            if (foreground && shown != null && Objects.equals(shown.key(), intent.getStringExtra("key"))) {
                dismissed = shown.key();
                application.connectionLog("Android Connection Notification Dismissed");
            }
            if (!foreground) stopSelf(startId);
            return START_NOT_STICKY;
        }
        application.serviceStarted(this);
        return START_NOT_STICKY;
    }

    void update(Notice notice, boolean background) {
        if (stopping) return;
        if (notice == null) {
            stopping = true;
            releaseWake();
            shown = null;
            if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
            stopSelf();
            return;
        }
        try {
            if (!foreground) {
                startForeground(NOTIFICATION, notification(notice), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                foreground = true;
                shown = notice;
                application.connectionLog("Android Connection Service Active");
            } else if (!notice.equals(shown)) {
                if (!Objects.equals(notice.key(), dismissed)) {
                    dismissed = null;
                    notifications.notify(NOTIFICATION, notification(notice));
                }
                shown = notice;
            }
            if (background && wake != null && !wake.isHeld()) {
                wake.acquire();
                application.connectionLog("Android Background Connection Wake Acquired");
            } else if (!background) releaseWake();
        } catch (RuntimeException failure) {
            stopping = true;
            application.serviceFailed(this);
            application.connectionLog("Android Connection Service Could Not Stay Active", failure);
            releaseWake();
            shown = null;
            if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
            stopSelf();
        }
    }

    private Notification notification(Notice notice) {
        PendingIntent open = activity(false);
        Icon smallIcon = icon();
        if (notice.chipIcon() != null) smallIcon = Icon.createWithBitmap(notice.chipIcon());
        boolean metered = notice.meter() != null && Build.VERSION.SDK_INT >= 36;
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(smallIcon)
                .setColor(notice.accentColor())
                .setLargeIcon(notice.artwork() == null ? logo : notice.artwork())
                .setContentTitle(notice.title())
                .setContentText(metered ? notice.detail() : notice.status())
                .setSubText(notice.group())
                .setStyle(metered ? progress(notice.meter()) : new Notification.BigTextStyle().bigText(notice.detail()))
                .setContentIntent(open)
                .setDeleteIntent(dismiss(notice.key()))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(notice.showOnLockScreen() ? Notification.VISIBILITY_PUBLIC : Notification.VISIBILITY_PRIVATE)
                .addAction(new Notification.Action.Builder(null, "Open Remotely", open).build())
                .addAction(new Notification.Action.Builder(null, "Customize", activity(true)).build());
        if (!notice.showOnLockScreen()) {
            builder.setPublicVersion(new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(icon())
                    .setLargeIcon(logo)
                    .setContentTitle("Remotely")
                    .setContentText("Server Connections Active")
                    .setContentIntent(open)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .build());
        }
        if (Build.VERSION.SDK_INT >= 36) {
            Bundle extras = new Bundle();
            extras.putBoolean("android.requestPromotedOngoing", notice.promoted());
            builder.addExtras(extras);
            if (notice.chip() != null && !notice.chip().isBlank()) builder.setShortCriticalText(notice.chip());
        }
        return builder.build();
    }

    private static Notification.Style progress(Meter meter) {
        Notification.ProgressStyle style = new Notification.ProgressStyle().setProgressIndeterminate(meter.busy()).setProgress(meter.percent());
        for (int index = 0; index < 10; index++) {
            int color = index < 8 ? meter.normal() : index == 8 ? meter.warning() : meter.danger();
            style.addProgressSegment(new Notification.ProgressStyle.Segment(10).setColor(color));
        }
        return style;
    }

    private PendingIntent activity(boolean settings) {
        Intent intent = new Intent(this, RemotelyActivity.class)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (settings) intent.putExtra("connections-settings", true);
        return PendingIntent.getActivity(this, settings ? 42 : 41, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Icon icon() {
        if (icon != null) return icon;
        try (InputStream input = getAssets().open("assets/restudio/icons/remotely.png")) {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inScaled = false;
            Bitmap source = BitmapFactory.decodeStream(input, null, options);
            if (source == null) throw new IOException("Remotely Icon Could Not Be Loaded");
            int size = Math.max(source.getWidth(), source.getHeight());
            int scale = Math.max(1, (256 + size - 1) / size);
            logo = Bitmap.createScaledBitmap(source, source.getWidth() * scale, source.getHeight() * scale, false);
            logo.setDensity(Bitmap.DENSITY_NONE);
            icon = Icon.createWithBitmap(logo);
        } catch (IOException failure) {
            application.connectionLog("Remotely Notification Icon Could Not Be Loaded", failure);
            icon = Icon.createWithResource(this, getApplicationInfo().icon);
        }
        return icon;
    }

    private PendingIntent dismiss(String key) {
        Uri identity = new Uri.Builder().scheme("remotely").authority("connections").appendPath(key).build();
        Intent intent = new Intent(this, AndroidConnectionService.class).setAction(DISMISSED).setData(identity).putExtra("key", key);
        return PendingIntent.getService(this, 43, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void releaseWake() {
        if (wake == null || !wake.isHeld()) return;
        wake.release();
        application.connectionLog("Android Background Connection Wake Released");
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        releaseWake();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
        shown = null;
        application.serviceDestroyed(this);
        application.connectionLog("Android Connection Service Destroyed");
        super.onDestroy();
    }
}
