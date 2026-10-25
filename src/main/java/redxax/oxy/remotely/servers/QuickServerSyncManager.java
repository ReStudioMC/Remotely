package redxax.oxy.remotely.servers;

import redxax.oxy.remotely.util.BrowserSafeState;

import restudio.rebase.instance.Instance;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.localcontrol.LocalServerControllerModels;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class QuickServerSyncManager {
    private static final String QUICK_SERVER_ENABLED_KEY = "quickServer.enabled";
    private static final String SOURCE_WORLD_PATH_KEY = "quickServer.sourceWorldPath";
    private static final String LAST_WORLD_SYNC_KEY = "quickServer.lastWorldSync";
    private static final String LAST_SERVER_DIRTY_KEY = "quickServer.lastServerDirty";
    private static final String SYNC_GENERATION_KEY = "quickServer.syncGeneration";
    private static final String SYNC_STATE_KEY = "quickServer.syncState";
    private static final String SYNC_STATE_CLEAN = "clean";
    private static final String SYNC_STATE_SERVER_DIRTY = "serverDirty";
    private static final String SYNC_STATE_SYNCING_BACK = "syncingBack";
    private static final Set<String> WORLD_SYNC_EXCLUDES = Set.of("session.lock", "remotely-quick-server.properties");
    private static final Set<String> activeSyncs = BrowserSafeState.set();
    private static final long SMALL_HASH_LIMIT = 16L * 1024L * 1024L;
    private static final long DISK_SPACE_MARGIN = 128L * 1024L * 1024L;

    private QuickServerSyncManager() {
    }

    public static boolean isQuickServer(Instance instance) {
        return instance != null && "true".equalsIgnoreCase(instance.getSettings().getProperty(QUICK_SERVER_ENABLED_KEY));
    }

    public static void syncBackAfterStop(Instance instance) {
        if (!isQuickServer(instance) || instance.getInstanceId() == null || instance.getInstanceId().isBlank()) {
            return;
        }
        SyncStamp stamp = capture(instance);
        if (!activeSyncs.add(stamp.id())) {
            return;
        }
        Thread.ofVirtual().name("Remotely Quick Server Sync Back").start(() -> {
            try {
                syncBack(instance, stamp);
            } catch (Exception e) {
                ScreenManager.getInstance().execute(() -> new Notification("Quick Server Sync Failed", cleanMessage(e), Notification.Type.ERROR));
            } finally {
                activeSyncs.remove(stamp.id());
            }
        });
    }

    public static void stopAndSyncBack(Instance instance) throws IOException {
        SyncStamp stamp = reserve(instance);
        try {
            requireCurrent(instance, stamp);
            ReProxyManager.stopQuietly(JvmReProxyConnectorCapability.server(instance), null);
            LocalServerControllerClient.stop(instance);
            syncBack(instance, stamp);
        } finally {
            activeSyncs.remove(stamp.id());
        }
    }

    private static void waitUntilStopped(Instance instance, SyncStamp stamp) throws IOException {
        long deadline = System.nanoTime() + 45_000_000_000L;
        while (System.nanoTime() < deadline) {
            requireCurrent(instance, stamp);
            LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
            if (status != null && status.ok && status.knownSession && status.current(instance) && !status.stopFailed
                    && isStoppedState(status.state) && status.pids != null && status.pids.isEmpty()
                    && !"RUNNING".equalsIgnoreCase(status.desiredState)) {
                return;
            }
            sleep(500);
        }
        throw new IOException("Server Stop Was Not Confirmed");
    }

    private static boolean isStoppedState(String state) {
        String normalized = state == null ? "" : state.trim().toUpperCase(Locale.ROOT);
        return normalized.equals("STOPPED") || normalized.equals("CRASHED");
    }

    public static void syncBack(Instance instance) throws IOException {
        SyncStamp stamp = reserve(instance);
        try {
            syncBack(instance, stamp);
        } finally {
            activeSyncs.remove(stamp.id());
        }
    }

    private static void syncBack(Instance instance, SyncStamp stamp) throws IOException {
        requireCurrent(instance, stamp);
        if (SYNC_STATE_CLEAN.equalsIgnoreCase(stamp.state())) {
            return;
        }
        if (!SYNC_STATE_SERVER_DIRTY.equalsIgnoreCase(stamp.state()) && !SYNC_STATE_SYNCING_BACK.equalsIgnoreCase(stamp.state())) {
            throw new IOException("No Pending World Sync Was Recorded");
        }
        waitUntilStopped(instance, stamp);
        if (stamp.sourceWorldPath() == null || stamp.sourceWorldPath().isBlank()) {
            throw new IOException("Original World Path Is Unavailable");
        }
        Path source = Path.of(stamp.path()).resolve("world");
        Path target = Path.of(stamp.sourceWorldPath());
        if (!Files.isDirectory(source) || !Files.isDirectory(target)) {
            throw new IOException("Original World Directory Is Unavailable");
        }
        stamp = changeState(instance, stamp, SYNC_STATE_SYNCING_BACK, false);
        syncWorld(source, target);
        waitUntilStopped(instance, stamp);
        changeState(instance, stamp, SYNC_STATE_CLEAN, true);
    }

    public static void syncWorldToServer(Instance instance, Path source) throws IOException {
        SyncStamp stamp = reserve(instance);
        try {
            requireCurrent(instance, stamp);
            if (SYNC_STATE_SERVER_DIRTY.equalsIgnoreCase(stamp.state()) || SYNC_STATE_SYNCING_BACK.equalsIgnoreCase(stamp.state())) {
                throw new IOException("Original World Recovery Is Still Pending");
            }
            syncWorld(source, Path.of(stamp.path()).resolve("world"));
            changeState(instance, stamp, SYNC_STATE_CLEAN, true);
        } finally {
            activeSyncs.remove(stamp.id());
        }
    }

    public static void markServerDirty(Instance instance) {
        CompletableFuture<Void> saved;
        synchronized (instance) {
            instance.getSettings().setProperty(SYNC_GENERATION_KEY, UUID.randomUUID().toString());
            instance.getSettings().setProperty(SYNC_STATE_KEY, SYNC_STATE_SERVER_DIRTY);
            instance.getSettings().setProperty(LAST_SERVER_DIRTY_KEY, Instant.now().toString());
            saved = instance.save();
        }
        saved.join();
    }

    private static SyncStamp reserve(Instance instance) throws IOException {
        if (instance == null) throw new IOException("Original Quick Server Is Unavailable");
        synchronized (instance) {
            if (!isQuickServer(instance) || instance.getInstanceId() == null || instance.getInstanceId().isBlank()) {
                throw new IOException("Original Quick Server Is Unavailable");
            }
            SyncStamp stamp = capture(instance);
            if (!activeSyncs.add(stamp.id())) {
                throw new IOException("Quick Server Sync Is Already Running");
            }
            return stamp;
        }
    }

    private static SyncStamp capture(Instance instance) {
        synchronized (instance) {
            return new SyncStamp(instance.getInstanceId(), instance.getPath(), instance.getSettings().getProperty(SOURCE_WORLD_PATH_KEY),
                    instance.getSettings().getProperty(SYNC_GENERATION_KEY), instance.getSettings().getProperty(LAST_SERVER_DIRTY_KEY),
                    instance.getSettings().getProperty(SYNC_STATE_KEY), instance.getSettings().getProperty(LAST_WORLD_SYNC_KEY));
        }
    }

    private static void requireCurrent(Instance instance, SyncStamp stamp) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("Quick Server Sync Interrupted");
        }
        if (!isQuickServer(instance) || !stamp.equals(capture(instance))) {
            throw new IOException("Original Quick Server Sync Changed");
        }
    }

    private static SyncStamp changeState(Instance instance, SyncStamp stamp, String state, boolean complete) throws IOException {
        CompletableFuture<Void> saved;
        SyncStamp changed = null;
        try {
            synchronized (instance) {
                requireCurrent(instance, stamp);
                instance.getSettings().setProperty(SYNC_STATE_KEY, state);
                if (complete) instance.getSettings().setProperty(LAST_WORLD_SYNC_KEY, Instant.now().toString());
                changed = capture(instance);
                saved = instance.save();
            }
            saved.join();
        } catch (RuntimeException failure) {
            synchronized (instance) {
                if (changed != null && changed.equals(capture(instance))) {
                    restore(instance, SYNC_STATE_KEY, stamp.state());
                    restore(instance, LAST_WORLD_SYNC_KEY, stamp.lastSync());
                }
            }
            throw new IOException("Quick Server Sync State Could Not Be Saved", failure);
        }
        requireCurrent(instance, changed);
        return changed;
    }

    private static void restore(Instance instance, String key, String value) {
        if (value == null) instance.getSettings().remove(key);
        else instance.getSettings().setProperty(key, value);
    }

    private record SyncStamp(String id, String path, String sourceWorldPath, String generation, String dirtyAt, String state, String lastSync) {
    }

    public static void syncWorld(Path source, Path target) throws IOException {
        syncDirectoryIncremental(source, target, WORLD_SYNC_EXCLUDES);
    }

    private static void syncDirectoryIncremental(Path source, Path target, Set<String> excludes) throws IOException {
        Files.createDirectories(target);
        ensureDiskSpace(source, target, excludes);
        try (var stream = Files.walk(target)) {
            for (Path existing : stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                if (existing.equals(target)) {
                    continue;
                }
                Path relative = target.relativize(existing);
                if (isExcluded(relative, excludes)) {
                    continue;
                }
                Path sourcePath = source.resolve(relative);
                if (!Files.exists(sourcePath) || typeMismatch(sourcePath, existing)) {
                    deleteIfEmptyOrFile(existing);
                }
            }
        }
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path relative = source.relativize(dir);
                if (!relative.toString().isEmpty() && isExcluded(relative, excludes)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Files.createDirectories(target.resolve(relative));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path relative = source.relativize(file);
                if (!isExcluded(relative, excludes) && shouldCopy(file, target.resolve(relative))) {
                    Files.copy(file, target.resolve(relative), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void ensureDiskSpace(Path source, Path target, Set<String> excludes) throws IOException {
        long required = requiredCopyBytes(source, target, excludes);
        if (required <= 0) {
            return;
        }
        FileStore store = Files.getFileStore(target);
        long usable = store.getUsableSpace();
        if (usable < required + DISK_SPACE_MARGIN) {
            throw new IOException("Not Enough Disk Space. Need " + formatBytes(required + DISK_SPACE_MARGIN) + ", Available " + formatBytes(usable));
        }
    }

    private static long requiredCopyBytes(Path source, Path target, Set<String> excludes) throws IOException {
        final long[] total = {0L};
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                Path relative = source.relativize(dir);
                if (!relative.toString().isEmpty() && isExcluded(relative, excludes)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path relative = source.relativize(file);
                if (!isExcluded(relative, excludes) && shouldCopy(file, target.resolve(relative))) {
                    total[0] += attrs.size();
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return total[0];
    }

    private static boolean shouldCopy(Path source, Path target) throws IOException {
        if (!Files.isRegularFile(target)) {
            return true;
        }
        long sourceSize = Files.size(source);
        long targetSize = Files.size(target);
        if (sourceSize != targetSize) {
            return true;
        }
        long sourceTime = Files.getLastModifiedTime(source).toMillis();
        long targetTime = Files.getLastModifiedTime(target).toMillis();
        if (Math.abs(sourceTime - targetTime) > 1000L) {
            return true;
        }
        return sourceSize <= SMALL_HASH_LIMIT && !hash(source).equals(hash(target));
    }

    private static String hash(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            byte[] bytes = digest.digest();
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                builder.append(String.format("%02x", value & 0xff));
            }
            return builder.toString();
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static boolean isExcluded(Path relative, Set<String> excludes) {
        for (Path part : relative) {
            if (excludes.contains(part.toString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean typeMismatch(Path source, Path target) {
        return Files.isDirectory(source) != Files.isDirectory(target);
    }

    private static void deleteIfEmptyOrFile(Path path) throws IOException {
        if (!Files.isDirectory(path)) {
            Files.deleteIfExists(path);
            return;
        }
        try (var children = Files.list(path)) {
            if (children.findAny().isEmpty()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double value = bytes;
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int index = 0;
        while (value >= 1024D && index < units.length - 1) {
            value /= 1024D;
            index++;
        }
        return String.format(Locale.ROOT, "%.1f %s", value, units[index]);
    }

    private static String cleanMessage(Throwable throwable) {
        if (throwable == null) {
            return "Unknown Error";
        }
        Throwable cause = throwable;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
    }

    private static void sleep(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Quick Server Sync Interrupted", e);
        }
    }
}
