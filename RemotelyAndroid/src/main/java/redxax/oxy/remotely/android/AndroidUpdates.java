package redxax.oxy.remotely.android;

import android.Manifest;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import redxax.oxy.remotely.android.AndroidReleases.Patch;
import redxax.oxy.remotely.android.AndroidReleases.Release;
import restudio.rebase.update.ReVersionUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class AndroidUpdates {
    static final int INSTALL_ACCESS = 103;
    private static final PackageManager.PackageInfoFlags FLAGS = PackageManager.PackageInfoFlags.of(
            PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_PERMISSIONS);
    private final RemotelyApplication app;
    private final PackageManager packages;
    private AndroidReleases releases;
    private long installedCode;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile String version = "Android";
    private volatile String status = "Checking Installation";
    private volatile boolean direct;
    private boolean checking;
    private boolean manual;
    private Release permission;
    private Patch pendingPatch;
    private volatile Thread transfer;
    private AlertDialog progress;
    private int installing = -1;

    AndroidUpdates(RemotelyApplication app) {
        this.app = app;
        packages = app.getPackageManager();
        worker.execute(() -> {
            try {
                PackageInfo installed = packages.getPackageInfo(app.getPackageName(), FLAGS);
                version = installed.versionName;
                String owner = owner(installed);
                if (owner != null) {
                    status = owner;
                    return;
                }
                String certificate = null;
                if (AndroidReleases.STAGING) {
                    Signature[] signers = installed.signingInfo.getApkContentsSigners();
                    if (signers.length != 1) throw new IOException("Expected One Staging Signer");
                    certificate = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray()));
                }
                installedCode = installed.getLongVersionCode();
                releases = new AndroidReleases(Path.of(app.getApplicationInfo().sourceDir), certificate);
                clean();
                main.post(() -> {
                    direct = true;
                    check(false);
                });
            } catch (Exception failure) {
                status = "Could Not Verify Installation";
            }
        });
    }

    private String owner(PackageInfo installed) throws PackageManager.NameNotFoundException {
        var source = packages.getInstallSourceInfo(app.getPackageName());
        String installer = source.getInstallingPackageName();
        if ("com.android.vending".equals(installer)) return "Update In Google Play";
        if (source.getPackageSource() == PackageInstaller.PACKAGE_SOURCE_STORE
                || source.getUpdateOwnerPackageName() != null && !app.getPackageName().equals(source.getUpdateOwnerPackageName())
                || installed.splitNames != null && installed.splitNames.length > 0) return "Update Through Your Installer";
        if (installed.requestedPermissions == null || !Arrays.asList(installed.requestedPermissions).contains(Manifest.permission.REQUEST_INSTALL_PACKAGES)) {
            return "Managed By Installer";
        }
        return null;
    }

    String version() { return version; }
    String status() { return status; }
    boolean direct() { return direct; }
    void check() { main.post(() -> check(true)); }

    private void check(boolean requested) {
        if (!direct) return;
        if (transfer != null || installing >= 0 || permission != null) {
            if (requested) message(status);
            return;
        }
        manual |= requested;
        if (checking) return;
        checking = true;
        status = "Checking For Updates";
        worker.execute(() -> {
            try {
                Release release = releases.latest();
                if (release == null) complete("No Direct APK Published", null, null);
                else if (AndroidReleases.STAGING ? release.code() > installedCode : ReVersionUtils.isNewer(release.version(), version, "remotely")) {
                    complete("Update Available · " + release.version(), release, releases.patch(release));
                } else if (version.equals(release.version()) && releases.matchesInstalled(release)) {
                    complete("Up To Date", null, null);
                } else complete("Installed APK Is Not The Published Build", null, null);
            } catch (Exception failure) {
                complete("Could Not Verify Updates. Try Again", null, null);
            }
        });
    }

    private void complete(String result, Release release, Patch patch) {
        main.post(() -> {
            checking = false;
            status = result;
            boolean requested = manual;
            manual = false;
            if (!requested) return;
            if (release == null) message(result);
            else offer(release, patch, false);
        });
    }

    private void offer(Release release, Patch patch, boolean fallback) {
        RemotelyActivity activity = app.updateActivity();
        if (activity == null) return;
        String size = AndroidNetworkUsage.bytes(release.target().bytes());
        String transfer = patch == null ? "Full Download · " + size
                : "Patch · " + AndroidNetworkUsage.bytes(patch.patch().bytes()) + "\nFull Download If Needed · " + size;
        String changes = release.changes();
        if (changes == null) changes = "";
        if (changes.length() > 2000) changes = changes.substring(0, 2000) + "…";
        String description = (fallback ? "The Patch Could Not Be Applied.\n" : "") + transfer
                + "\n\nSave Your Work First. Installing Closes Remotely And Disconnects Active Sessions.\n\n" + changes;
        new AlertDialog.Builder(activity).setTitle("Remotely " + release.version()).setMessage(description.trim())
                .setNegativeButton("Cancel", null).setPositiveButton("Download", (dialog, button) -> {
                    if (packages.canRequestPackageInstalls()) download(release, patch);
                    else {
                        permission = release;
                        pendingPatch = patch;
                        status = "Allow Installation To Continue";
                        try {
                            activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + app.getPackageName())), INSTALL_ACCESS);
                        } catch (RuntimeException unavailable) {
                            permission = null;
                            pendingPatch = null;
                            message(status = "Install Permission Unavailable");
                        }
                    }
                }).show();
    }

    void accessResult() {
        Release release = permission;
        Patch patch = pendingPatch;
        permission = null;
        pendingPatch = null;
        if (release == null) return;
        if (packages.canRequestPackageInstalls()) download(release, patch);
        else message(status = "Installation Cancelled");
    }

    private void download(Release release, Patch patch) {
        RemotelyActivity activity = app.updateActivity();
        if (activity == null || transfer != null || installing >= 0) return;
        status = "Preparing Update";
        progress = new AlertDialog.Builder(activity).setTitle(status).setMessage("Downloading And Verifying Remotely " + release.version())
                .setNegativeButton("Cancel", (dialog, button) -> cancel()).setOnCancelListener(dialog -> cancel()).show();
        transfer = new Thread(() -> stage(release, patch), "Android APK Update");
        transfer.start();
    }

    void cancel() {
        Thread thread = transfer;
        if (thread != null) thread.interrupt();
        dismiss();
    }

    private void dismiss() {
        if (progress != null) progress.dismiss();
        progress = null;
    }

    private Path directory() { return app.getCacheDir().toPath().resolve("apk-updates"); }

    private void clean() throws IOException {
        if (Files.isDirectory(directory())) {
            try (var files = Files.newDirectoryStream(directory(), "update-*")) {
                for (Path file : files) Files.deleteIfExists(file);
            }
        }
        PackageInstaller installer = packages.getPackageInstaller();
        for (var session : installer.getMySessions()) {
            if (app.getPackageName().equals(session.getAppPackageName())) installer.abandonSession(session.getSessionId());
        }
    }

    private void stage(Release release, Patch patch) {
        boolean fallback = false;
        int session = -1;
        String failure = "Update Could Not Be Verified. Try Again";
        try {
            Path apk = Files.createTempFile(Files.createDirectories(directory()), "update-", ".apk");
            try {
                if (patch == null) releases.full(release, apk);
                else {
                    try {
                        releases.reconstruct(release, patch, apk);
                    } catch (IOException | RuntimeException error) {
                        AndroidReleases.running();
                        fallback = true;
                        throw error;
                    }
                }
                AndroidReleases.running();
                if (!valid(apk, release)) {
                    failure = "Package, Version Or Signing Certificate Does Not Match";
                } else if (!release.equals(releases.latest())) {
                    failure = "Release Changed. Check Again";
                } else {
                    session = prepare(apk, release);
                }
            } finally {
                Files.deleteIfExists(apk);
            }
        } catch (Exception error) {
            if (Thread.currentThread().isInterrupted()) failure = "Update Cancelled";
        }
        int id = session;
        boolean retry = fallback;
        String result = failure;
        main.post(() -> {
            boolean cancelled = transfer.isInterrupted() || progress == null;
            transfer = null;
            dismiss();
            if (cancelled || app.updateActivity() == null) {
                if (id >= 0) abandon(id);
                status = "Update Cancelled";
            } else if (retry) {
                status = "Full Download Required";
                offer(release, null, true);
            } else if (id < 0) message(status = result);
            else commit(id);
        });
    }

    private boolean valid(Path path, Release release) throws PackageManager.NameNotFoundException {
        PackageInfo installed = packages.getPackageInfo(app.getPackageName(), FLAGS);
        PackageInfo next = packages.getPackageArchiveInfo(path.toString(), FLAGS);
        if (next == null || !app.getPackageName().equals(next.packageName) || owner(installed) != null
                || !release.version().equals(next.versionName) || next.getLongVersionCode() <= installed.getLongVersionCode()
                || AndroidReleases.STAGING && next.getLongVersionCode() != release.code()
                || next.applicationInfo == null || next.applicationInfo.minSdkVersion > Build.VERSION.SDK_INT
                || installed.signingInfo == null || next.signingInfo == null || next.requestedPermissions == null
                || !Arrays.asList(next.requestedPermissions).contains(Manifest.permission.REQUEST_INSTALL_PACKAGES)) return false;
        Signature[] current = installed.signingInfo.getApkContentsSigners();
        return current != null && current.length > 0 && Arrays.equals(current, next.signingInfo.getApkContentsSigners());
    }

    private int prepare(Path apk, Release release) throws Exception {
        PackageInstaller installer = packages.getPackageInstaller();
        var params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
        params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE);
        params.setSize(release.target().bytes());
        int id = installer.createSession(params);
        try (var session = installer.openSession(id); InputStream input = Files.newInputStream(apk);
             OutputStream output = session.openWrite("base.apk", 0, release.target().bytes())) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int count; (count = input.read(buffer)) != -1;) {
                AndroidReleases.running();
                digest.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
            if (!HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(release.target().sha256())) throw new IOException("APK Changed");
            session.fsync(output);
            return id;
        } catch (Exception error) {
            abandon(id);
            throw error;
        }
    }

    private void commit(int id) {
        installing = id;
        status = "Waiting For Android";
        worker.execute(() -> {
            try (var session = packages.getPackageInstaller().openSession(id)) {
                Intent callback = new Intent(app, AndroidInstallResult.class);
                PendingIntent result = PendingIntent.getBroadcast(app, id, callback, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                session.commit(result.getIntentSender());
            } catch (Exception failure) {
                main.post(() -> failed(id, "Could Not Start Installation"));
            }
        });
    }

    void result(Intent intent) {
        int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        if (id < 0 || id != installing) return;
        int result = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (result == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            RemotelyActivity activity = app.updateActivity();
            Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
            if (activity != null && confirm != null) {
                try {
                    activity.startActivity(confirm);
                    return;
                } catch (RuntimeException ignored) {
                }
            }
            failed(id, "Installation Cancelled");
        } else if (result == PackageInstaller.STATUS_SUCCESS) {
            installing = -1;
            status = "Update Installed";
        } else failed(id, result == PackageInstaller.STATUS_FAILURE_ABORTED ? "Installation Cancelled" : "Android Could Not Install This Update");
    }

    private void failed(int id, String reason) {
        if (installing != id) return;
        installing = -1;
        abandon(id);
        message(status = reason);
    }

    private void abandon(int id) {
        worker.execute(() -> {
            try { packages.getPackageInstaller().abandonSession(id); }
            catch (RuntimeException ignored) { }
        });
    }

    private void message(String text) {
        RemotelyActivity activity = app.updateActivity();
        if (activity != null) new AlertDialog.Builder(activity).setTitle("Remotely " + version).setMessage(text).setPositiveButton("OK", null).show();
    }
}
