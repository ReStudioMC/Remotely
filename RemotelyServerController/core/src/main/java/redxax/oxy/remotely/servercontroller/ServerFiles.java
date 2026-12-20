package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.FileCapabilities;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.backend.impl.RootedBinaryFiles;
import restudio.rebase.backend.impl.RootedPlayerFiles;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.ControllerCollaborationTransport.Device;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.NativeFileAttributes;
import restudio.rebase.process.ControllerBinaryFiles;
import restudio.rebase.process.ControllerBinaryFiles.Execution;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.resource.WorldArchiveInstaller;
import restudio.rebase.settings.MinecraftPropertySettings;
import restudio.rebase.util.UserDataPaths;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Properties;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

final class ServerFiles implements RootedFileSystem, FileCapabilities, AutoCloseable {
    private static final Map<String, CapabilityDescriptor> PINNED = Map.of(CapabilityIds.FILES, CapabilityDescriptor.supported(CapabilityIds.FILES));
    private static final Map<String, CapabilityDescriptor> UNAVAILABLE = Map.of(CapabilityIds.FILES, CapabilityDescriptor.unavailable(CapabilityIds.FILES, "RemotelyLink Cannot Access The Server Directory"));
    private static final Set<String> PRIVATE = Set.of(".env", ".sys_internal_cache", ".ssh", "credentials.store", "server.properties", "banned-ips.json", "ops.json");
    private static final Set<String> SECRET_EXTENSIONS = Set.of("key", "pem", "p12", "jks", "pfx", "keystore", "kdbx");
    private static final Set<String> DATA_EXTENSIONS = Set.of("json", "yaml", "yml", "toml", "properties", "conf", "txt", "md");
    private static final Set<String> ICON_PATHS = Set.of("/icon.png", "/server-icon.png");
    private static final int ICON_LIMIT = 256 * 1024;
    private static final Set<String> TRASH_CHANGES = Set.of("content.trashRemove", "content.trashRestore", "content.trashPurge");
    private static final Set<String> CODE_DIRECTORIES = Set.of("mods", "libraries", "versions", "scripts", "kubejs", "datapacks", "plugins");
    private final RootedFileSystem nativeFiles;
    private final Path root;
    private final List<String> hidden;
    private final Clock clock;
    private final Predicate<ExecutionAdmission.Stamp> player;
    private volatile ExecutionAdmission.Anchor rootAnchor;
    private volatile Object resourceRoot;
    private RootedBinaryFiles.MountBoundary mounts;
    private volatile boolean mountsAdmitted;

    ServerFiles(RootedFileSystem nativeFiles, Path root, Path state, Clock clock, Predicate<ExecutionAdmission.Stamp> player) throws IOException {
        this.nativeFiles = nativeFiles;
        this.root = root;
        this.clock = clock;
        this.player = player;
        List<String> paths = new ArrayList<>(List.of("/plugins/resync/config.properties", "/plugins/remotelyservercontroller", "/plugins/remotelylink"));
        Path data = UserDataPaths.root();
        for (Path protectedRoot : List.of(state, data, Files.exists(data) ? data.toRealPath() : data)) {
            if (protectedRoot.startsWith(root)) paths.add("/" + root.relativize(protectedRoot).toString().replace('\\', '/').toLowerCase(Locale.ROOT));
            else if (root.startsWith(protectedRoot) && !protectedRoot.equals(state)) {
                for (String part : Set.of("shared", "apps", "controller")) {
                    Path child = protectedRoot.resolve(part);
                    if (child.startsWith(root)) paths.add("/" + root.relativize(child).toString().replace('\\', '/').toLowerCase(Locale.ROOT));
                    else if (root.startsWith(child)) throw new IllegalArgumentException("Minecraft Root Overlaps Private ReStudio Storage");
                }
            }
        }
        hidden = List.copyOf(paths);
    }

    private static String normalized(String path) { return CollaborationWire.normalizePath(path).toLowerCase(Locale.ROOT); }

    private boolean readable(String path) {
        return readable(path, false);
    }

    private boolean readable(String path, boolean worldInstall) {
        if (hidden.contains("/")) return false;
        if (path.equals("/")) return true;
        if (hidden.stream().anyMatch(privatePath -> path.equals(privatePath) || path.startsWith(privatePath + "/"))) return false;
        for (String name : path.substring(1).split("/")) {
            if (name.startsWith(".") && !(worldInstall && WorldArchiveInstaller.internalDirectory(name))
                    || name.indexOf('~') >= 0 || name.indexOf(':') >= 0 || name.endsWith(" ") || name.endsWith(".")
                    || PRIVATE.contains(name) || name.startsWith("credentials.") || SECRET_EXTENSIONS.contains(extension(name))) return false;
        }
        return true;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }

    private void authorize(String kind, String path, boolean inGame) {
        if (!readable(path)) throw new SecurityException("This Server Path Is Private");
        if (Set.of("resolve", "list", "read").contains(kind)) return;
        if (protectedFolder(path)) throw new SecurityException("This Server Folder Is Protected");
        if (!inGame) return;
        for (String name : path.substring(1).split("/")) if (CODE_DIRECTORIES.contains(name)) throw new SecurityException("Executable Server Content Is Protected");
        if (kind.equals("write") && ICON_PATHS.contains(path)) return;
        if (!kind.equals("directory") && !DATA_EXTENSIONS.contains(extension(path))) throw new SecurityException("Only Configuration And Text Files Can Be Changed");
    }

    private boolean protectedFolder(String path) {
        return path.equals("/") || hidden.stream().anyMatch(privatePath -> privatePath.startsWith(path + "/"));
    }

    synchronized void pin(Path path, Device device, BooleanSupplier current) throws IOException {
        if (!root.equals(path)) throw new IOException("Minecraft Server Directory Changed");
        if (mounts == null) mounts = RootedBinaryFiles.embeddedMountBoundary(path);
        var boundary = mountProof();
        Object key = NativeFileAttributes.read(path).fileKey();
        if (key == null || resourceRoot != null && !key.equals(resourceRoot)) throw new IOException("Minecraft Server Directory Identity Changed");
        boundary.requireCurrent();
        resourceRoot = key;
        mountsAdmitted = true;
        if (nativeFiles == null || !nativeFiles.supportsAdmission()) throw new IOException("Guarded Native File Access Is Unavailable On This Host");
        RemotePath root = RemotePath.of(path.toString());
        ExecutionAdmission.Stamp stamp = new ExecutionAdmission.Stamp(UUID.randomUUID().toString(), device.ownerId().toString(), device.resourceId(),
                "minecraft-controller-root", "1", "1", UUID.randomUUID().toString(), "0".repeat(64), "file.list", clock.instant().plusSeconds(5).toString());
        ExecutionAdmission proof = new ExecutionAdmission(stamp, clock, () -> {
            if (!current.getAsBoolean()) throw new SecurityException("RemotelyLink Hosting Authority Changed");
        });
        JsonObject query = new JsonObject();
        query.addProperty("path", "/");
        query.addProperty("allowMissing", false);
        Async<JsonObject> resolving = nativeFiles.admission(root, "resolve", query, proof);
        try {
            JsonObject resolved = JvmAsyncBridge.toFuture(resolving).get(5, TimeUnit.SECONDS);
            if (!resolved.get("directory").getAsBoolean() || !root.value().equals(resolved.get("root").getAsString())) throw new IOException("Server Directory Identity Changed");
            if (!key.equals(NativeFileAttributes.read(path).fileKey())) throw new IOException("Server Directory Identity Changed");
            boundary.requireCurrent();
            rootAnchor = new ExecutionAdmission.Anchor("/", root.value(), resolved.get("identity").getAsString());
        } catch (InterruptedException stopped) {
            resolving.cancel();
            Thread.currentThread().interrupt();
            throw new IOException("Server Directory Check Was Interrupted", stopped);
        } catch (TimeoutException timeout) {
            resolving.cancel();
            throw new IOException("Server Directory Check Timed Out", timeout);
        } catch (ExecutionException unavailable) {
            Throwable failure = unavailable.getCause();
            throw new IOException(failure.getMessage(), failure);
        }
    }

    @Override public Map<String, CapabilityDescriptor> capabilities() { return supportsAdmission() ? PINNED : UNAVAILABLE; }

    @Override public boolean supportsAdmission() { return rootAnchor != null; }

    boolean mountsAvailable() { return mountsAdmitted; }

    private synchronized RootedBinaryFiles.MountBoundary mountProof() throws IOException {
        if (mounts == null) throw new IOException("RemotelyLink Cannot Verify The Server Mounts");
        try { mounts.requireCurrent(); }
        catch (RootedBinaryFiles.MountTopologyChanged | RootedBinaryFiles.MountObservationFailed changed) {
            var previous = mounts;
            var replacement = RootedBinaryFiles.embeddedMountBoundary(root);
            try {
                if (resourceRoot != null && !resourceRoot.equals(NativeFileAttributes.read(root).fileKey())) {
                    throw new IOException("Minecraft Server Directory Identity Changed");
                }
                mounts = replacement;
            } finally {
                if (mounts != replacement) replacement.close();
                else previous.close();
            }
            mounts.requireCurrent();
        }
        return mounts;
    }

    void requireMounts() throws IOException { mountProof(); }

    ManagedControllerAuthority.Isolation.Lease mountLease() throws IOException {
        var boundary = mountProof();
        return new ManagedControllerAuthority.Isolation.Lease() {
            @Override public void requireCurrent() throws IOException { boundary.requireCurrent(); }
            @Override public void close() { }
        };
    }

    @Override public synchronized void close() throws IOException {
        var current = mounts;
        mounts = null;
        mountsAdmitted = false;
        if (current != null) current.close();
    }

    @Override public Async<JsonObject> admission(RemotePath root, String kind, JsonObject arguments, ExecutionAdmission admission) {
        try {
            ExecutionAdmission anchored = anchored(root, admission);
            String actualPath = arguments.get("path").getAsString();
            String destination = kind.equals("move") ? arguments.get("destination").getAsString() : null;
            String path = normalized(actualPath);
            boolean inGame = player.test(admission.stamp());
            try {
                authorize(kind, path, inGame);
                if (destination != null) authorize(kind, normalized(destination), inGame);
            } catch (SecurityException refused) {
                if (Set.of("write", "directory", "delete", "move").contains(kind)) return Async.failed(new RootedFileSystem.Unchanged(refused.getMessage(), refused));
                throw refused;
            }
            Async<Void> verified = kind.equals("delete") || kind.equals("move") ? requireFile(root, arguments, anchored, actualPath) : Async.completed(null);
            return verified.thenCompose(ignored -> admitted(root, kind, arguments, anchored, actualPath, destination)).thenApply(result -> {
                if (!kind.equals("list")) return result;
                JsonArray filtered = new JsonArray();
                for (JsonElement entry : result.getAsJsonArray("entries")) {
                    String name = entry.getAsJsonObject().get("name").getAsString();
                    if (readable(normalized((path.equals("/") ? "" : path) + "/" + name))) filtered.add(entry);
                }
                result.add("entries", filtered);
                return result;
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private ExecutionAdmission anchored(RemotePath root, ExecutionAdmission admission) {
        ExecutionAdmission.Anchor pinned = rootAnchor;
        if (pinned == null || !pinned.canonical().equals(root.value())) throw new SecurityException("RemotelyLink Cannot Access The Server Directory");
        List<ExecutionAdmission.Anchor> anchors = new ArrayList<>(admission.anchors());
        if (!anchors.contains(pinned)) anchors.add(pinned);
        try {
            var boundary = mountProof();
            return admission.anchored(anchors).fenced(() -> {
                try { boundary.requireCurrent(); }
                catch (IOException failure) { throw new SecurityException(failure.getMessage(), failure); }
            });
        } catch (IOException failure) { throw new SecurityException(failure.getMessage(), failure); }
    }

    Async<JsonObject> properties(RemotePath root, String kind, JsonObject arguments, ExecutionAdmission proof, byte[] replacement) {
        String action = proof.stamp().action();
        boolean save = action.equals(MinecraftPropertySettings.SAVE);
        if ((!save && !action.equals(MinecraftPropertySettings.READ)) || !arguments.get("path").getAsString().equals("/server.properties")) {
            throw new SecurityException("Server Properties Access Is Unavailable");
        }
        String fileAction = switch (kind) {
            case "resolve", "read" -> "file.read";
            case "replace" -> {
                if (!save || replacement == null) throw new SecurityException("Server Properties Editing Is Unavailable");
                yield "file.write";
            }
            default -> throw new IllegalArgumentException("Invalid Server Properties Operation");
        };
        long bytes = kind.equals("read") ? arguments.get("maxBytes").getAsLong() : replacement == null ? 0 : replacement.length;
        var effect = new ExecutionAdmission.FileEffect(fileAction, "/server.properties", null, kind, bytes);
        return fileOperation(root, kind, arguments, anchored(root, proof), effect, replacement);
    }

    void requireResourceRoot(Path path) throws IOException {
        requireMounts();
        ExecutionAdmission.Anchor pinned = rootAnchor;
        Object key = resourceRoot;
        if (pinned == null || key == null || !pinned.canonical().equals(RemotePath.of(path.toString()).value()) || !path.equals(path.toRealPath())
                || !key.equals(NativeFileAttributes.read(path).fileKey())) {
            throw new IOException("RemotelyLink Cannot Access The Server Directory");
        }
    }

    boolean resourcePathVisible(Path root, Path path) {
        return path.startsWith(root) && readable(normalized("/" + root.relativize(path).toString().replace('\\', '/')));
    }

    RootedPlayerFiles.Reader playerFiles(RemotePath root) {
        return new RootedPlayerFiles.Reader() {
            @Override public ControllerBinaryFiles.Metadata stat(String relative, ManagedControllerAuthority authority) throws Exception {
                String path = "/" + relative;
                var effect = new ExecutionAdmission.FileEffect("file.read", path, null, "metadata", 0);
                ExecutionAdmission read = anchored(root, authority.files(effect, List.of()));
                JsonObject result = awaitPlayerFile(RootedBinaryFiles.metadata(nativeFiles, root, path, read), read);
                String identity = result.get("identity").getAsString();
                return new ControllerBinaryFiles.Metadata(!identity.startsWith("m1:"), result.get("directory").getAsBoolean(),
                        result.get("regular").getAsBoolean(), result.get("bytes").getAsLong(), result.get("modified").getAsLong(),
                        Execution.NOT_APPLICABLE, identity);
            }

            @Override public byte[] read(String relative, ControllerBinaryFiles.Metadata expected, int limit, ManagedControllerAuthority authority) throws Exception {
                if (!expected.regular() || expected.bytes() < 0 || expected.bytes() > limit) throw new IOException("Player File Is Too Large Or Unavailable");
                String path = "/" + relative;
                var effect = new ExecutionAdmission.FileEffect("file.read", path, null, "read", expected.bytes());
                var observed = new ExecutionAdmission.Anchor(path, root.resolve(relative).value(), expected.revision());
                ExecutionAdmission read = anchored(root, authority.files(effect, List.of(observed)));
                ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) expected.bytes());
                awaitPlayerFile(RootedBinaryFiles.transfer(nativeFiles, root, path, expected.bytes(), bytes, read), read);
                return bytes.toByteArray();
            }
        };
    }

    private static JsonObject awaitPlayerFile(Async<JsonObject> request, ExecutionAdmission admission) throws Exception {
        try {
            return JvmAsyncBridge.toFuture(request).get(5, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw stopped;
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof Exception cause) throw cause;
            throw failed;
        } finally {
            if (!request.isDone()) request.cancel();
            admission.revoke();
        }
    }

    void requireFeatureEffect(String action, ExecutionAdmission.FileEffect effect, ExecutionAdmission.Stamp stamp) throws IOException {
        String path = normalized(effect.path());
        String destination = effect.destination() == null ? null : normalized(effect.destination());
        boolean read = effect.action().equals("file.read") || effect.action().equals("file.list");
        boolean worldInstall = action.equals("content.installWorld");
        if (read && (action.equals("players.policies") || action.equals("players.details-saved") || action.equals("players.custom-action"))
                && Set.of("/server.properties", "/ops.json").contains(path)) return;
        if (!readable(path, worldInstall) || destination != null && !readable(destination, worldInstall)
                || !read && (protectedFolder(path) || destination != null && protectedFolder(destination))) {
            throw new IOException("This Server Path Is Private");
        }
        if (!read && TRASH_CHANGES.contains(action) && player.test(stamp)) {
            authorize("delete", path, true);
            if (destination != null) authorize("delete", destination, true);
        }
    }

    Properties contentProperties(Path root) throws IOException {
        requireResourceRoot(root);
        Properties result = new Properties();
        Path configuration = root.resolve("server.properties");
        if (!Files.isRegularFile(configuration, LinkOption.NOFOLLOW_LINKS)) return result;
        try (var input = Files.newInputStream(configuration, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(1024 * 1024 + 1);
            if (data.length > 1024 * 1024) throw new IOException("Server Properties Is Too Large");
            String name = MinecraftPropertyDocument.parse(data).levelName();
            if (name != null && !name.isBlank()) {
                Path world = root.resolve(name).normalize();
                if (!world.equals(root) && resourcePathVisible(root, world)) result.setProperty("level-name", root.relativize(world).toString());
            }
        }
        requireResourceRoot(root);
        return result;
    }

    private Async<Void> requireFile(RemotePath root, JsonObject arguments, ExecutionAdmission admission, String path) {
        JsonObject probe = new JsonObject();
        probe.addProperty("path", path);
        probe.addProperty("allowMissing", false);
        return admitted(root, "resolve", probe, admission, path, null).thenApply(result -> {
            if (!arguments.get("identity").equals(result.get("identity")) || !result.has("directory") || result.get("directory").getAsBoolean()) {
                throw new SecurityException("Changing Entire Server Folders Is Unavailable");
            }
            return null;
        });
    }

    private Async<JsonObject> admitted(RemotePath root, String kind, JsonObject arguments, ExecutionAdmission parent, String path, String destination) {
        String action = parent.stamp().action();
        if (kind.equals("list") || (kind.equals("resolve") && action.equals("file.move"))) return nativeFiles.admission(root, kind, arguments, parent);
        boolean replace = kind.equals("write") && action.equals("file.write") && player.test(parent.stamp());
        byte[] replacement = kind.equals("write") ? Base64.getDecoder().decode(arguments.get("content").getAsString()) : null;
        if (replacement != null && ICON_PATHS.contains(normalized(path))
                && arguments.get("offset").getAsLong() > ICON_LIMIT - replacement.length) throw new IllegalArgumentException("Server Icon Is Too Large");
        long bytes = switch (kind) {
            case "read" -> arguments.get("maxBytes").getAsLong();
            case "write" -> replacement.length;
            default -> 0;
        };
        var effect = new ExecutionAdmission.FileEffect(action, path, destination, replace ? "replace" : kind, bytes);
        return fileOperation(root, kind, arguments, parent, effect, replacement);
    }

    private Async<JsonObject> fileOperation(RemotePath root, String kind, JsonObject arguments, ExecutionAdmission parent,
                                             ExecutionAdmission.FileEffect effect, byte[] replacement) {
        ExecutionAdmission child = fileAdmission(parent, effect);
        ExecutionAdmission.Accepted permit = parent.admit();
        Async<JsonObject> running;
        try {
            running = effect.method().equals("replace")
                    ? RootedBinaryFiles.replacePreservingAccess(nativeFiles, root, effect.path(), arguments.get("identity").getAsString(),
                            new ByteArrayInputStream(replacement), effect.bytes(), child.totalDeadlineMillis(), child, () -> fileAdmission(child, effect))
                    : nativeFiles.admission(root, kind, arguments, child);
        }
        catch (RuntimeException failure) { permit.close(); throw failure; }
        Async<JsonObject> result = Async.pending();
        result.onCancel(running::cancel);
        running.whenComplete((data, failure) -> child.revoke().whenComplete((ignored, settlement) -> {
            permit.close();
            if (settlement != null) result.fail(settlement);
            else if (failure != null) result.fail(failure);
            else result.complete(data);
        }));
        return result;
    }

    private ExecutionAdmission fileAdmission(ExecutionAdmission parent, ExecutionAdmission.FileEffect effect) {
        ExecutionAdmission.Stamp stamp = parent.stamp();
        if (!stamp.action().equals(effect.action())) {
            stamp = new ExecutionAdmission.Stamp(stamp.authorityId(), stamp.principalId(), stamp.serverId(), stamp.sessionId(), stamp.generation(),
                    stamp.revision(), stamp.requestId(), stamp.requestIdentity(), effect.action(), stamp.expiresAt());
        }
        return new ExecutionAdmission(stamp, clock, parent::check).anchored(parent.anchors()).bindFile(effect);
    }

    @Override public Async<List<Metadata>> list(RemotePath root, RemotePath path, int maxItems, int maxBytes) { return unsupported(); }
    @Override public Async<Metadata> stat(RemotePath root, RemotePath path) { return unsupported(); }
    @Override public Async<TextSnapshot> read(RemotePath root, RemotePath path, int maxBytes) { return unsupported(); }
    @Override public Async<Void> writeConditional(RemotePath root, RemotePath path, TextSnapshot expected, String replacement) { return unsupported(); }

    private static <T> Async<T> unsupported() { return Async.failed(new SecurityException("A Scoped File Admission Is Required")); }
}
