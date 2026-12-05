package redxax.oxy.remotely.servers;

import redxax.oxy.remotely.util.BrowserSafeState;

import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.impl.ControllerTrashFileSystem;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.localcontrol.LocalServerControllerModels;
import restudio.rebase.platform.jvm.JvmFileAccess;
import restudio.rebase.platform.jvm.NativeFileAccess;
import restudio.rebase.platform.jvm.NativeFileAttributes;
import restudio.rebase.util.StagingLease;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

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
    private static final LinkedHashMap<Path, FileDigest> fileDigests = new LinkedHashMap<>(64, 0.75f, true);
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
            stop(instance, stamp);
            syncBack(instance, stamp);
        } finally {
            activeSyncs.remove(stamp.id());
        }
    }

    public static boolean deleteToTrash(Instance instance, InstanceManager manager) throws IOException {
        SyncStamp stamp = reserve(instance);
        try {
            stop(instance, stamp);
            boolean syncSkipped = false;
            try {
                syncBack(instance, stamp);
            } catch (WorldDirectoryUnavailable unavailable) {
                requireCurrent(instance, stamp);
                syncSkipped = true;
            }
            manager.removeInstance(instance);
            return syncSkipped;
        } finally {
            activeSyncs.remove(stamp.id());
        }
    }

    private static void stop(Instance instance, SyncStamp stamp) throws IOException {
        requireCurrent(instance, stamp);
        ReProxyManager.stopQuietly(JvmReProxyConnectorCapability.server(instance), null);
        LocalServerControllerClient.stop(instance);
    }

    private static void waitUntilStopped(Instance instance, SyncStamp stamp) throws IOException {
        long deadline = System.nanoTime() + 45_000_000_000L;
        while (System.nanoTime() < deadline) {
            requireCurrent(instance, stamp);
            LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
            if (status != null && status.ok && status.current(instance) && !status.stopFailed
                    && isStoppedState(status.state) && status.pids != null && status.pids.isEmpty()
                    && status.pid == 0 && status.wrapperPid == 0 && status.serverPid == 0
                    && !"RUNNING".equalsIgnoreCase(status.desiredState)
                    && (status.knownSession || "STOPPED".equalsIgnoreCase(status.desiredState))) {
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
            throw new WorldDirectoryUnavailable("Original World Path Is Unavailable");
        }
        Path source = Path.of(stamp.path()).resolve("world");
        FileSystemProvider serverFiles = files(instance);
        if (!directory(serverFiles, source)) {
            throw new WorldDirectoryUnavailable("Quick Server World Directory Is Unavailable");
        }
        Path target;
        try {
            target = Path.of(stamp.sourceWorldPath());
        } catch (InvalidPathException invalidPath) {
            throw new WorldDirectoryUnavailable("Original World Path Is Unavailable");
        }
        FileSystemProvider worldFiles = files(target);
        if (!directory(worldFiles, target)) {
            throw new WorldDirectoryUnavailable("Original World Directory Is Unavailable");
        }
        try (NativeFileAccess.NativeLease original = retain(worldFiles, target, () -> { });
             StagingLease world = lockWorld(target)) {
            requireCurrent(instance, stamp);
            if (changedSince(target, stamp.dirtyAt())) {
                String name = Instant.now().toString().replace(':', '-').replace('.', '-');
                Path backup = Path.of(stamp.path()).resolve("source-backups").resolve(name);
                syncDirectoryIncremental(worldFiles, target, serverFiles, backup, null, WORLD_SYNC_EXCLUDES, () -> {
                    original.check();
                    requireCurrent(instance, stamp);
                });
            }
            SyncStamp admitted = SYNC_STATE_SYNCING_BACK.equalsIgnoreCase(stamp.state()) ? stamp
                    : changeState(instance, stamp, SYNC_STATE_SYNCING_BACK, false);
            syncDirectoryIncremental(serverFiles, source, worldFiles, target, null, WORLD_SYNC_EXCLUDES, () -> {
                original.check();
                requireCurrent(instance, admitted);
            });
            waitUntilStopped(instance, admitted);
            changeState(instance, admitted, SYNC_STATE_CLEAN, true);
        }
    }

    private static boolean changedSince(Path world, String timestamp) throws IOException {
        if (timestamp == null || timestamp.isBlank()) return true;
        Instant since;
        try { since = Instant.parse(timestamp); }
        catch (DateTimeParseException invalid) { return true; }
        try (var files = Files.find(world, Integer.MAX_VALUE, (file, attrs) -> attrs.isRegularFile()
                && !isExcluded(world.relativize(file), WORLD_SYNC_EXCLUDES) && attrs.lastModifiedTime().toInstant().isAfter(since))) {
            return files.findAny().isPresent();
        }
    }

    public static void syncWorldToServer(Instance instance, Path source) throws IOException {
        SyncStamp stamp = reserve(instance);
        try {
            requireCurrent(instance, stamp);
            if (SYNC_STATE_SERVER_DIRTY.equalsIgnoreCase(stamp.state()) || SYNC_STATE_SYNCING_BACK.equalsIgnoreCase(stamp.state())) {
                throw new IOException("Original World Recovery Is Still Pending");
            }
            syncDirectoryIncremental(files(source), source, files(instance), Path.of(stamp.path()).resolve("world"), source, WORLD_SYNC_EXCLUDES,
                    () -> requireCurrent(instance, stamp));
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

    private static final class WorldDirectoryUnavailable extends IOException {
        WorldDirectoryUnavailable(String message) {
            super(message);
        }
    }

    public static void syncWorld(Path source, Path target) throws IOException {
        FileSystemProvider device = LocalHostFileSystem.device();
        syncDirectoryIncremental(device, source, device, target, null, WORLD_SYNC_EXCLUDES, () -> { });
    }

    public static void syncToServer(Path source, Instance instance, Path directory) throws IOException {
        SyncStamp stamp = reserve(instance);
        try {
            if (directory.isAbsolute()) throw new IOException("Select A Folder Inside The Quick Server");
            Path target = Path.of(stamp.path());
            for (Path name : directory) target = JvmFileAccess.downloadChild(target, name.toString());
            syncDirectoryIncremental(files(source), source, files(instance), target, null, WORLD_SYNC_EXCLUDES, () -> requireCurrent(instance, stamp));
        } finally {
            activeSyncs.remove(stamp.id());
        }
    }

    private static void syncDirectoryIncremental(FileSystemProvider sourceFiles, Path source, FileSystemProvider targetFiles, Path target,
                                                 Path originalWorld, Set<String> excludes, JvmFileAccess.Check current) throws IOException {
        current.run();
        Path fromRoot = source.toAbsolutePath().normalize();
        Path toRoot = target.toAbsolutePath().normalize();
        if (fromRoot.startsWith(toRoot) || toRoot.startsWith(fromRoot)) throw new IOException("World Sync Folders Overlap");
        if (!directory(targetFiles, target)) await(targetFiles.createDirectory(target));
        try (NativeFileAccess.NativeLease from = retain(sourceFiles, source, current);
             NativeFileAccess.NativeLease to = retain(targetFiles, target, current);
             StagingLease world = originalWorld == null ? null : lockWorld(originalWorld)) {
            JvmFileAccess.Check admitted = () -> { from.check(); to.check(); };
            SyncPlan plan = planSync(source, target, excludes, targetFiles instanceof ControllerTrashFileSystem files && files.serviceOwnsFiles());
            ensureDiskSpace(target, plan.bytes());
            Set<Path> changedParents = new HashSet<>();
            for (var deletion : plan.deletes().entrySet()) {
                Path relative = deletion.getKey();
                if (deletePlanned(source, target, relative, deletion.getValue(), changedParents.contains(relative), targetFiles, admitted)) {
                    changedParents.add(relative.getParent());
                } else if (deletion.getValue().source() != null && fileIdentity(target.resolve(relative)) != null) {
                    throw new IOException("World Sync Cannot Replace A Folder That Still Contains Files: " + relative);
                }
            }
            Map<Path, List<Path>> copies = new LinkedHashMap<>();
            Map<Path, CopyStamp> stamps = new LinkedHashMap<>();
            for (SyncEntry entry : plan.entries()) {
                admitted.run();
                Path destination = target.resolve(entry.relative());
                if (entry.directory()) {
                    FileIdentity existing = fileIdentity(destination);
                    if (existing == null) await(targetFiles.createDirectory(destination));
                    else if (!existing.directory() || existing.symlink()) throw new IOException("World Sync Destination Folder Changed: " + entry.relative());
                } else {
                    Path input = source.resolve(entry.relative());
                    stamps.put(input, entry.copy());
                    copies.computeIfAbsent(destination.getParent(), ignored -> new ArrayList<>()).add(input);
                }
            }
            for (var copy : copies.entrySet()) {
                Path directory = copy.getKey();
                publishBatch(sourceFiles, copy.getValue(), targetFiles, directory, admitted, batch -> checkCopies(batch, source, directory, stamps));
            }
        }
    }

    private static StagingLease lockWorld(Path world) throws IOException {
        try {
            return StagingLease.acquire(world.resolve("session.lock"));
        } catch (IOException failure) {
            throw new IOException("Could Not Lock The Original World. Close It And Try Again.", failure);
        }
    }

    private static SyncPlan planSync(Path source, Path target, Set<String> excludes, boolean checkChangedTimestamps) throws IOException {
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
                FileIdentity original = deletionSource(source, relative);
                FileIdentity destination = fileIdentity(existing);
                if (original != null && original.symlink() || destination != null && destination.symlink()) {
                    throw new IOException("World Sync Cannot Use A Symbolic Link: " + relative);
                }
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
                entries.add(new SyncEntry(relative, true, null));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path relative = source.relativize(file);
                if (!isExcluded(relative, excludes)) {
                    if (!attrs.isRegularFile()) throw new IOException("World Sync Requires An Ordinary File: " + relative);
                    Path destination = target.resolve(relative);
                    FileIdentity from = fileIdentity(file);
                    FileIdentity to = deletionSource(target, relative);
                    Deletion deletion = deletes.get(relative);
                    if (from == null || !from.regular() || to != null && !to.regular() && !to.directory()
                            || deletion != null && (!from.equals(deletion.source()) || !deletion.target().equals(to))) {
                        throw new IOException("World Sync File Changed During Planning: " + relative);
                    }
                    if (deletion != null || shouldCopy(file, destination, from, to, checkChangedTimestamps)) {
                        entries.add(new SyncEntry(relative, false, new CopyStamp(from, deletion != null ? null : to)));
                        bytes += from.size();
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

    private record SyncEntry(Path relative, boolean directory, CopyStamp copy) { }

    private record CopyStamp(FileIdentity source, FileIdentity destination) { }

    private static boolean shouldCopy(Path source, Path target, FileIdentity from, FileIdentity to, boolean checkChangedTimestamps) throws IOException {
        if (to == null || to.directory() || from.size() != to.size()) {
            return true;
        }
        long sourceTime = from.modified().toMillis();
        long targetTime = to.modified().toMillis();
        if (Math.abs(sourceTime - targetTime) > 1000L) return !checkChangedTimestamps || !hash(source, from).equals(hash(target, to));
        return !hash(source, from).equals(hash(target, to));
    }

    private record FileDigest(FileIdentity stamp, String digest) { }

    private static String hash(Path path, FileIdentity stamp) throws IOException {
        Path key = path.toAbsolutePath().normalize();
        synchronized (fileDigests) {
            FileDigest cached = fileDigests.get(key);
            if (cached != null && cached.stamp().equals(stamp)) return cached.digest();
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            if (!stamp.equals(fileIdentity(path))) throw new IOException("World Sync File Changed While Reading: " + path.getFileName());
            String result = HexFormat.of().formatHex(digest.digest());
            if (stamp.key() != null && stamp.changed() != null) synchronized (fileDigests) {
                fileDigests.put(key, new FileDigest(stamp, result));
                while (fileDigests.size() > 8192) fileDigests.pollFirstEntry();
            }
            return result;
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

    private static boolean deletePlanned(Path source, Path target, Path relative, Deletion expected, boolean removedChild,
                                         FileSystemProvider files, JvmFileAccess.Check current) throws IOException {
        Path path = target.resolve(relative);
        if (fileIdentity(path) == null) return false;
        JvmFileAccess.Check admitted = () -> {
            current.run();
            if (!Objects.equals(expected.source(), deletionSource(source, relative))) throw new IOException("World Sync Source Changed Before Deletion: " + relative);
            FileIdentity actual = fileIdentity(path);
            if (actual == null || !expected.target().matches(actual, removedChild)) throw new IOException("World Sync Destination Changed Before Deletion: " + relative);
        };
        admitted.run();
        if (expected.target().directory()) try (var children = Files.newDirectoryStream(path)) {
            if (children.iterator().hasNext()) return false;
        }
        try {
            deleteEntry(files, path, admitted);
            return true;
        } catch (DirectoryNotEmptyException retained) {
            return false;
        }
    }

    public static FileSystemProvider files(Instance instance) throws IOException {
        ServerBackend backend = instance.getBackend();
        FileSystemProvider files = backend == null ? null : backend.getFileSystem();
        if (files instanceof ControllerTrashFileSystem controller && controller.localAccess() || files instanceof LocalHostFileSystem) return files;
        throw new IOException("Quick Server File Owner Is Unavailable");
    }

    public static FileSystemProvider files(Path path) throws IOException {
        Instance.Binding binding = InstanceManager.getInstance().localFileTarget(path);
        return binding == null ? LocalHostFileSystem.device() : files(binding.owner());
    }

    private static boolean directory(FileSystemProvider provider, Path path) throws IOException {
        if (provider instanceof LocalHostFileSystem local) return local.inspect(path).directory();
        FileIdentity identity = await(provider.exists(path)) ? fileIdentity(path) : null;
        return identity != null && identity.directory();
    }

    public static void deleteEntry(FileSystemProvider files, Path path, JvmFileAccess.Check current) throws IOException {
        if (files instanceof ControllerTrashFileSystem controller) await(controller.deleteEntry(path, current));
        else if (files instanceof LocalHostFileSystem local) await(local.deleteEntry(path, current));
        else throw new IOException("Exact File Deletion Is Unavailable");
    }

    private static NativeFileAccess.NativeLease retain(FileSystemProvider provider, Path root, JvmFileAccess.Check current) throws IOException {
        return provider instanceof ControllerTrashFileSystem controller ? controller.externalDirectory(root, current)
                : ((LocalHostFileSystem) provider).nativeLease(List.of(root), current);
    }

    public static void publishBatch(Path source, Map<Path, LocalHostFileSystem.Observation> inputs, FileSystemProvider target,
                                    Path directory, JvmFileAccess.Check current) throws IOException {
        if (inputs.isEmpty()) return;
        LocalHostFileSystem device = LocalHostFileSystem.device();
        publishBatch(files(source), List.copyOf(inputs.keySet()), target, directory, current, batch -> {
            for (Path path : batch) {
                if (!inputs.get(path).equals(device.inspect(path))) throw new IOException("The Selected Mod Changed Before Copy: " + path.getFileName());
            }
        });
    }

    @FunctionalInterface
    private interface BatchCheck { void run(List<Path> paths) throws IOException; }

    private static void publishBatch(FileSystemProvider source, List<Path> inputs, FileSystemProvider target, Path directory,
                                     JvmFileAccess.Check current, BatchCheck preflight) throws IOException {
        Runnable sourceView = source.captureFileView();
        Runnable targetView = target.captureFileView();
        JvmFileAccess.Check admitted = () -> { current.run(); sourceView.run(); targetView.run(); };
        if (target instanceof ControllerTrashFileSystem controller && controller.serviceOwnsFiles()) {
            for (int offset = 0; offset < inputs.size(); offset += 128) {
                List<Path> batch = inputs.subList(offset, Math.min(offset + 128, inputs.size()));
                List<Path> destinations = batch.stream().map(input -> directory.resolve(input.getFileName())).toList();
                preflight.run(batch);
                try (JvmFileAccess.Selection selected = select(source, batch, admitted)) {
                    var destination = controller.fileBatchDestination(directory, destinations, admitted);
                    preflight.run(batch);
                    await(JvmFileAccess.publish(selected, destination, null, () -> false));
                }
            }
        } else for (Path input : inputs) {
            Path path = directory.resolve(input.getFileName());
            preflight.run(List.of(input));
            try (JvmFileAccess.Selection selected = select(source, List.of(input), admitted)) {
                var destination = target instanceof ControllerTrashFileSystem controller ? controller.fileDestination(path, JvmFileAccess.Shape.FILE, admitted)
                        : JvmFileAccess.directDestination(target, path, JvmFileAccess.Shape.FILE, target.fileSpace(), admitted);
                preflight.run(List.of(input));
                await(JvmFileAccess.publish(selected, destination, null, () -> false));
            }
        }
    }

    private static void checkCopies(List<Path> inputs, Path source, Path directory, Map<Path, CopyStamp> stamps) throws IOException {
        for (Path input : inputs) {
            CopyStamp stamp = stamps.get(input);
            if (!stamp.source().equals(fileIdentity(input))) {
                throw new IOException("World Sync Source Changed Before Copy: " + source.relativize(input));
            }
            if (!Objects.equals(stamp.destination(), fileIdentity(directory.resolve(input.getFileName())))) {
                throw new IOException("World Sync Destination Changed Before Copy: " + source.relativize(input));
            }
        }
    }

    private static JvmFileAccess.Selection select(FileSystemProvider source, List<Path> paths, JvmFileAccess.Check current) throws IOException {
        return source instanceof ControllerTrashFileSystem controller ? controller.selectFiles(paths, current)
                : JvmFileAccess.directSelection(source, paths, source.fileSpace(), current);
    }

    public static <T> T await(CompletableFuture<T> future) throws IOException {
        try { return future.join(); }
        catch (CompletionException failure) {
            if (failure.getCause() instanceof IOException io) throw io;
            throw new IOException(cleanMessage(failure), failure);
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
                        "unix:dev,ino,creationTime,lastModifiedTime,ctime,size,isDirectory,isRegularFile,isSymbolicLink", LinkOption.NOFOLLOW_LINKS);
                return new FileIdentity(attributes.get("dev") + ":" + attributes.get("ino"),
                        (FileTime) attributes.get("creationTime"), (FileTime) attributes.get("lastModifiedTime"),
                        (FileTime) attributes.get("ctime"), (Long) attributes.get("size"),
                        (Boolean) attributes.get("isDirectory"), (Boolean) attributes.get("isRegularFile"), (Boolean) attributes.get("isSymbolicLink"));
            }
            BasicFileAttributes basic = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            BasicFileAttributes attributes = basic.isSymbolicLink() ? basic : NativeFileAttributes.read(path);
            return new FileIdentity(attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(),
                    NativeFileAttributes.changed(attributes), attributes.size(), attributes.isDirectory(), attributes.isRegularFile(), attributes.isSymbolicLink());
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    private record Deletion(FileIdentity source, FileIdentity target) { }

    private record FileIdentity(Object key, FileTime created, FileTime modified, FileTime changed, long size,
                                boolean directory, boolean regular, boolean symlink) {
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
        while (cause instanceof CompletionException && cause.getCause() != null) {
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
