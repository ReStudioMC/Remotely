package redxax.oxy.remotely.servers;

import redxax.oxy.remotely.util.BrowserSafeState;

import restudio.rebase.instance.Instance;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.localcontrol.LocalServerControllerModels;
import restudio.rebase.platform.jvm.NativeFileAttributes;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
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
                ScreenManager.getInstance().execute(() -> Notification.error("Quick Server Sync Failed", cleanMessage(e), e));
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
        SyncPlan plan = planSync(source, target, excludes);
        ensureDiskSpace(target, plan.bytes());
        Set<Path> changedParents = new HashSet<>();
        for (var deletion : plan.deletes().entrySet()) {
            Path relative = deletion.getKey();
            if (deletePlanned(source, target, relative, deletion.getValue(), changedParents.contains(relative))) {
                changedParents.add(relative.getParent());
            }
        }
        for (SyncEntry entry : plan.entries()) {
            Path destination = target.resolve(entry.relative());
            if (entry.directory()) {
                Files.createDirectories(destination);
            } else if (plan.deletes().containsKey(entry.relative())) {
                Files.copy(source.resolve(entry.relative()), destination, StandardCopyOption.COPY_ATTRIBUTES);
            } else {
                Files.copy(source.resolve(entry.relative()), destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    private static SyncPlan planSync(Path source, Path target, Set<String> excludes) throws IOException {
        Map<Path, Deletion> deletes = new LinkedHashMap<>();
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
                if (Files.exists(sourcePath, LinkOption.NOFOLLOW_LINKS) && !typeMismatch(sourcePath, existing)) continue;
                FileIdentity original = deletionSource(source, relative);
                FileIdentity destination = fileIdentity(existing);
                if (destination != null && (original == null || original.directory() != destination.directory())) {
                    deletes.put(relative, new Deletion(original, destination));
                }
            }
        }
        List<SyncEntry> entries = new ArrayList<>();
        var selection = new SimpleFileVisitor<Path>() {
            private long bytes;

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                Path relative = source.relativize(dir);
                if (!relative.toString().isEmpty() && isExcluded(relative, excludes)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                entries.add(new SyncEntry(relative, true));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path relative = source.relativize(file);
                if (!isExcluded(relative, excludes)) {
                    Path destination = target.resolve(relative);
                    BasicFileAttributes content = attrs.isSymbolicLink() ? Files.readAttributes(file, BasicFileAttributes.class) : attrs;
                    if (deletes.containsKey(relative) || shouldCopy(file, destination, content)) {
                        entries.add(new SyncEntry(relative, false));
                        if (!content.isDirectory()) bytes += content.size();
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        };
        Files.walkFileTree(source, selection);
        return new SyncPlan(deletes, List.copyOf(entries), selection.bytes);
    }

    private static void ensureDiskSpace(Path target, long required) throws IOException {
        if (required <= 0) {
            return;
        }
        FileStore store = Files.getFileStore(target);
        long usable = store.getUsableSpace();
        if (usable < required + DISK_SPACE_MARGIN) {
            throw new IOException("Not Enough Disk Space. Need " + formatBytes(required + DISK_SPACE_MARGIN) + ", Available " + formatBytes(usable));
        }
    }

    private record SyncPlan(Map<Path, Deletion> deletes, List<SyncEntry> entries, long bytes) {
    }

    private record SyncEntry(Path relative, boolean directory) {
    }

    private static boolean shouldCopy(Path source, Path target, BasicFileAttributes attrs) throws IOException {
        if (!Files.isRegularFile(target)) {
            return true;
        }
        long sourceSize = attrs.size();
        long targetSize = Files.size(target);
        if (sourceSize != targetSize) {
            return true;
        }
        long sourceTime = attrs.lastModifiedTime().toMillis();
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

    private static boolean deletePlanned(Path source, Path target, Path relative, Deletion expected, boolean removedChild) throws IOException {
        Path path = target.resolve(relative);
        if (!Objects.equals(expected.source(), deletionSource(source, relative))) {
            throw new IOException("World Sync Source Changed Before Deletion: " + relative);
        }
        FileIdentity current = fileIdentity(path);
        if (current == null) return false;
        if (!expected.target().matches(current, removedChild)) {
            throw new IOException("World Sync Destination Changed Before Deletion: " + relative);
        }
        try {
            return Files.deleteIfExists(path);
        } catch (DirectoryNotEmptyException retained) {
            return false;
        }
    }

    private static FileIdentity deletionSource(Path root, Path relative) throws IOException {
        Path path = root.resolve(relative);
        try {
            return fileIdentity(path);
        } catch (FileSystemException unavailable) {
            for (Path parent = path.getParent(); parent != null && !parent.equals(root); parent = parent.getParent()) {
                if (Files.isRegularFile(parent)) return null;
            }
            throw unavailable;
        }
    }

    private static FileIdentity fileIdentity(Path path) throws IOException {
        try {
            if (path.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                Map<String, Object> attributes = Files.readAttributes(path,
                        "unix:dev,ino,creationTime,lastModifiedTime,ctime,size,isDirectory,isSymbolicLink", LinkOption.NOFOLLOW_LINKS);
                return new FileIdentity(attributes.get("dev") + ":" + attributes.get("ino"),
                        (FileTime) attributes.get("creationTime"), (FileTime) attributes.get("lastModifiedTime"),
                        (FileTime) attributes.get("ctime"), (Long) attributes.get("size"),
                        (Boolean) attributes.get("isDirectory"), (Boolean) attributes.get("isSymbolicLink"));
            }
            BasicFileAttributes basic = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            BasicFileAttributes attributes = basic.isSymbolicLink() ? basic : NativeFileAttributes.read(path);
            return new FileIdentity(attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(),
                    NativeFileAttributes.changed(attributes), attributes.size(), attributes.isDirectory(), attributes.isSymbolicLink());
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    private record Deletion(FileIdentity source, FileIdentity target) { }

    private record FileIdentity(Object key, FileTime created, FileTime modified, FileTime changed, long size,
                                boolean directory, boolean symlink) {
        private boolean matches(FileIdentity current, boolean removedChild) {
            if (directory && removedChild) {
                return key != null && current.directory() && key.equals(current.key()) && created.equals(current.created());
            }
            return equals(current);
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
