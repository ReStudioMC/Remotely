package redxax.oxy.remotely.host.agents;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.rebase.agent.AgentCommandFailure;
import restudio.rebase.agent.runtime.AgentHost;
import restudio.rebase.agent.runtime.AgentSocketSecurity;
import restudio.rebase.content.jvm.VerifiedTransfer;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Comparator;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

final class DesktopAgentFiles {
    static final long MAX_FILE = 512L * 1024 * 1024;
    private static final int MAX_DIGESTS = 32768;
    private record Proof(String hash, Integer mode) { }
    private static final Map<VerifiedTransfer.Stamp, Proof> DIGESTS = new LinkedHashMap<>(128, 0.75f, true);
    private static final Map<VerifiedTransfer.Stamp, Object> READING = new HashMap<>();
    static final String INVENTORY_FILE = "payload.inventory";
    private static final long MAX_PAYLOAD = 2L * 1024 * 1024 * 1024;
    private static final int MAX_INVENTORY = 16 * 1024 * 1024;
    private static final Set<String> CONTROL_FILES = Set.of("agent.json", "agent.pending", INVENTORY_FILE);
    record PackageEntry(Path executable, String version) { }
    private record Payload(String path, String kind, long size, String hash, String link, String resolved, int mode) { }
    record Inventory(List<Payload> entries, String digest) {
        Inventory { entries = List.copyOf(entries); }
    }

    private DesktopAgentFiles() { }

    static String platform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String system = os.startsWith("windows") ? "windows" : os.contains("mac") || os.equals("darwin") ? "darwin" : os.contains("linux") ? "linux" : "unsupported";
        String cpu = switch (arch) { case "amd64", "x86_64" -> "x86_64"; case "aarch64", "arm64" -> "aarch64"; default -> "unsupported"; };
        return system + "-" + cpu;
    }

    static boolean windows() { return platform().startsWith("windows-"); }

    static List<Path> searchDirectories() {
        LinkedHashSet<Path> result = new LinkedHashSet<>();
        String path = System.getenv("PATH");
        if (path != null && path.length() <= 32768) {
            for (String value : path.split(File.pathSeparator, -1)) {
                if (result.size() >= 128) break;
                if (!value.isBlank()) addAbsolute(result, value);
            }
        }
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        for (String value : List.of(".local/bin", ".cargo/bin", ".npm-global/bin", ".bun/bin", ".opencode/bin", ".claude/local", "bin")) result.add(home.resolve(value));
        if (windows()) {
            for (String name : List.of("APPDATA", "LOCALAPPDATA", "ProgramFiles", "ProgramFiles(x86)")) {
                String value = System.getenv(name);
                if (value == null || value.length() > 4096) continue;
                LinkedHashSet<Path> roots = new LinkedHashSet<>();
                addAbsolute(roots, value);
                for (Path root : roots) {
                    if (name.equals("APPDATA")) result.add(root.resolve("npm"));
                    else if (name.equals("LOCALAPPDATA")) {
                        result.add(root.resolve("Programs/nodejs"));
                        result.add(root.resolve("Microsoft/WinGet/Links"));
                        result.add(root.resolve("uv"));
                    } else result.add(root.resolve("nodejs"));
                }
            }
            result.add(home.resolve("scoop/shims"));
        } else {
            result.add(Path.of("/usr/local/bin"));
            result.add(Path.of("/usr/bin"));
            result.add(Path.of("/opt/homebrew/bin"));
            result.add(Path.of("/opt/local/bin"));
        }
        return List.copyOf(result);
    }

    private static void addAbsolute(LinkedHashSet<Path> result, String value) {
        try {
            String unquoted = value.length() > 1 && value.startsWith("\"") && value.endsWith("\"") ? value.substring(1, value.length() - 1) : value;
            Path path = Path.of(unquoted);
            if (path.isAbsolute()) result.add(path.normalize());
        } catch (RuntimeException ignored) { }
    }

    static Path find(List<Path> directories, String name) {
        if (!name.matches("[A-Za-z0-9_.-]{1,96}")) return null;
        List<String> names = windows() ? List.of(name + ".exe", name + ".cmd", name) : List.of(name);
        for (Path directory : directories) {
            for (String file : names) {
                Path path = directory.resolve(file);
                if (Files.isRegularFile(path) && (windows() || Files.isExecutable(path))) return path.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    static Path nativeRuntime(List<Path> directories, String name) {
        if (!name.matches("[A-Za-z0-9_.-]{1,96}")) return null;
        for (Path directory : directories) {
            Path path = directory.resolve(windows() ? name + ".exe" : name);
            if (Files.isRegularFile(path) && (windows() || Files.isExecutable(path))) return path.toAbsolutePath().normalize();
        }
        return null;
    }

    static Path npmScript(List<Path> directories) {
        LinkedHashSet<Path> roots = new LinkedHashSet<>(directories);
        Path node = nativeRuntime(directories, "node");
        if (node != null) {
            try { roots.add(node.toRealPath().getParent()); }
            catch (IOException ignored) { }
        }
        for (Path directory : roots) {
            for (Path path : List.of(directory.resolve("node_modules/npm/bin/npm-cli.js"), directory.resolve("../lib/node_modules/npm/bin/npm-cli.js").normalize())) {
                if (Files.isRegularFile(path)) return path.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    static String digest(String value) { return HexFormat.of().formatHex(sha().digest(value.getBytes(StandardCharsets.UTF_8))); }

    static String fileDigest(Path path) throws IOException { return fileDigest(path, () -> false); }

    static String fileDigest(Path path, BooleanSupplier cancelled) throws IOException {
        return payloadHash(path, MAX_FILE, new AtomicLong(), cancelled, System.nanoTime() + Duration.ofMinutes(3).toNanos(), new byte[65536]);
    }

    static String stamp(Path path) throws IOException {
        Path target = path.toRealPath();
        BasicFileAttributes before = Files.readAttributes(target, BasicFileAttributes.class);
        String identity = target + "\n" + before.size() + "\n" + before.lastModifiedTime() + "\n" + before.fileKey();
        String hash = fileDigest(target);
        sameFile(before, Files.readAttributes(target, BasicFileAttributes.class));
        return digest(identity + "\n" + hash);
    }

    private static MessageDigest sha() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException(failure); }
    }

    static Path confined(Path root, String relative) throws IOException {
        if (relative == null || relative.isBlank() || relative.length() > 4096 || relative.indexOf('\0') >= 0 || relative.contains("\\") || relative.contains(":")) {
            throw new IOException("Agent Package Path Is Invalid");
        }
        Path value = Path.of(relative);
        Path target = root.resolve(value).normalize();
        if (value.isAbsolute() || target.equals(root) || !target.startsWith(root)) throw new IOException("Agent Package Path Escapes Its Directory");
        for (Path path = target; path != null && path.startsWith(root); path = path.getParent()) {
            if (Files.isSymbolicLink(path)) throw new IOException("Agent Package Path Contains A Symbolic Link");
        }
        return target;
    }

    static void privateDirectory(Path path) throws IOException {
        AgentSocketSecurity.privateDirectory(path.toAbsolutePath().normalize());
    }

    static JsonObject json(Path file) throws IOException {
        String captured = text(file, 262144);
        try {
            JsonElement value = JsonParser.parseString(captured);
            if (!value.isJsonObject()) throw new IOException("Agent Manifest Is Invalid");
            return value.getAsJsonObject();
        } catch (RuntimeException failure) { throw new IOException("Agent Manifest Is Invalid", failure); }
    }

    static String text(Path file, int limit) throws IOException {
        BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile()) throw new IOException("Agent Manifest Must Be A Regular File");
        byte[] bytes;
        try (var channel = Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             InputStream input = Channels.newInputStream(channel)) {
            bytes = input.readNBytes(limit + 1);
        }
        if (bytes.length > limit) throw new IOException("Agent Manifest Exceeds Its Byte Limit");
        BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile() || before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !String.valueOf(before.fileKey()).equals(String.valueOf(after.fileKey()))) throw new IOException("Agent Manifest Changed While It Was Read");
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }

    static Path packageBin(Path packageRoot, String packageName, String version) throws IOException {
        return packageEntry(packageRoot, packageName, version).executable();
    }

    static PackageEntry packageEntry(Path packageRoot, String packageName, String version) throws IOException {
        JsonObject manifest = json(packageRoot.resolve("package.json"));
        if (!manifest.has("name") || !manifest.get("name").getAsString().equals(packageName)
                || version != null && (!manifest.has("version") || !manifest.get("version").getAsString().equals(version))) {
            throw new IOException("Installed Package Does Not Match The Selected Agent");
        }
        JsonElement bin = manifest.get("bin");
        if (bin == null) throw new IOException("Agent Package Does Not Publish A Launch Command");
        String relative;
        if (bin.isJsonPrimitive()) relative = bin.getAsString();
        else {
            JsonObject entries = bin.getAsJsonObject();
            if (entries.size() != 1) throw new IOException("Agent Package Publishes Multiple Commands. Select An Exact Executable");
            relative = entries.entrySet().iterator().next().getValue().getAsString();
        }
        Path result = confined(packageRoot, relative);
        if (!Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Agent Package Launch File Is Missing");
        String installedVersion = manifest.has("version") ? manifest.get("version").getAsString() : "Unknown";
        if (installedVersion.isBlank() || installedVersion.length() > 128 || installedVersion.chars().anyMatch(Character::isISOControl)) throw new IOException("Agent Package Version Is Invalid");
        return new PackageEntry(result, installedVersion);
    }

    static List<String> strings(JsonElement value) throws IOException {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() > 64) throw new IOException("Agent Command Receipt Is Invalid");
        List<String> result = new ArrayList<>();
        for (JsonElement element : value.getAsJsonArray()) {
            String text = element.getAsString();
            if (text.length() > 4096 || text.indexOf('\0') >= 0) throw new IOException("Agent Command Receipt Is Invalid");
            result.add(text);
        }
        return List.copyOf(result);
    }

    static boolean launcherAvailable(List<String> argv) {
        if (argv.isEmpty()) return false;
        Path executable = Path.of(argv.getFirst());
        if (!executable.isAbsolute() || !Files.isRegularFile(executable) || !Files.isExecutable(executable)) return false;
        try {
            AgentHost.Command.requireEntryPoint(argv);
            return true;
        } catch (AgentCommandFailure missing) { return false; }
    }

    static String commandStamp(List<String> argv) throws IOException {
        List<String> facts = new ArrayList<>(argv);
        facts.add(stamp(Path.of(argv.getFirst())));
        if (argv.size() > 1) {
            try {
                Path script = Path.of(argv.get(1));
                if (script.isAbsolute() && Files.isRegularFile(script)) facts.add(stamp(script));
            } catch (RuntimeException ignored) { }
        }
        return digest(sequence(facts));
    }

    static String sequence(List<String> values) {
        StringBuilder result = new StringBuilder();
        for (String value : values) result.append(value.length()).append(':').append(value);
        return result.toString();
    }

    static Map<String, String> environment(JsonObject value) throws IOException {
        if (value.size() > 32) throw new IOException("Agent Environment Exceeds Its Limit");
        var result = new LinkedHashMap<String, String>();
        for (var entry : value.entrySet()) result.put(entry.getKey(), entry.getValue().getAsString());
        return Map.copyOf(result);
    }

    static Inventory inventory(Path root, List<Path> runtimes, BooleanSupplier cancelled) throws IOException {
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        checkInventory(cancelled, deadline);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(root)) throw new IOException("Managed Agent Installation Directory Is Missing");
        privateDirectory(root);
        if (runtimes.size() > 8) throw new IOException("Managed Agent Runtime Count Exceeds Its Limit");
        AtomicLong total = new AtomicLong();
        long[] names = {0};
        long[] metadata = {8};
        byte[] buffer = new byte[65536];
        List<Payload> entries = new ArrayList<>();
        Set<Path> runtimeTargets = new LinkedHashSet<>();
        for (Path runtime : runtimes) {
            checkInventory(cancelled, deadline);
            if (!runtime.isAbsolute()) throw new IOException("Managed Runtime Path Must Be Absolute");
            runtimeTargets.add(runtime.toRealPath());
        }
        class Scan extends SimpleFileVisitor<Path> implements AutoCloseable {
            private final ExecutorService workers = windows() ? Executors.newFixedThreadPool(8, Thread.ofPlatform().daemon().name("agent-files-", 0).factory()) : null;
            private final ThreadLocal<byte[]> buffers = ThreadLocal.withInitial(() -> new byte[65536]);
            private final ArrayDeque<Future<Payload>> pending = new ArrayDeque<>();

            private Payload read(Path file, String name, BasicFileAttributes attributes, byte[] bytes) throws IOException {
                Proof proof = payload(file, MAX_FILE, total, cancelled, deadline, bytes, true);
                sameFile(attributes, Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
                return new Payload(name, "file", attributes.size(), proof.hash(), "", "", proof.mode());
            }

            private void file(Path file, String name, BasicFileAttributes attributes) throws IOException {
                if (workers == null) add(read(file, name, attributes, buffer));
                else {
                    if (pending.size() >= 32) awaitFile();
                    pending.addLast(workers.submit(() -> read(file, name, attributes, buffers.get())));
                }
            }

            private void awaitFile() throws IOException {
                try { add(pending.removeFirst().get()); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Managed Agent Verification Was Cancelled", interrupted);
                } catch (ExecutionException failed) {
                    if (failed.getCause() instanceof IOException failure) throw failure;
                    throw new IOException("Managed Agent Verification Failed", failed.getCause());
                }
            }

            @Override public void close() {
                if (workers == null) return;
                workers.shutdownNow();
                workers.close();
            }

            private String name(Path path) throws IOException {
                String name = root.relativize(path).toString().replace(File.separatorChar, '/');
                if (name.isEmpty()) return name;
                if (name.contains(":") || name.contains("\\") || !root.resolve(name).normalize().equals(path)) throw new IOException("Managed Agent Payload Path Is Invalid");
                int size = name.getBytes(StandardCharsets.UTF_8).length;
                if (size > 4096 || (names[0] += size) > 8L * 1024 * 1024) throw new IOException("Managed Agent Payload Names Exceed Their Limit");
                return name;
            }

            private void add(Payload value) throws IOException {
                checkInventory(cancelled, deadline);
                if (entries.size() >= 30000) throw new IOException("Managed Agent Payload Entry Count Exceeds Its Limit");
                if ((metadata[0] += inventoryEntrySize(value)) > MAX_INVENTORY) throw new IOException("Managed Agent Inventory Exceeds Its Byte Limit");
                entries.add(value);
            }

            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                checkInventory(cancelled, deadline);
                String name = name(directory);
                if (!name.isEmpty()) {
                    if (CONTROL_FILES.contains(name)) throw new IOException("Managed Agent Control Path Is A Directory");
                    add(new Payload(name, "directory", 0, "", "", "", mode(directory)));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                checkInventory(cancelled, deadline);
                String name = root.relativize(file).toString().replace(File.separatorChar, '/');
                if (CONTROL_FILES.contains(name)) {
                    if (!attributes.isRegularFile()) throw new IOException("Managed Agent Control File Is Not Regular");
                    return FileVisitResult.CONTINUE;
                }
                name = name(file);
                if (attributes.isRegularFile()) {
                    file(file, name, attributes);
                } else if (attributes.isSymbolicLink()) {
                    Path link = Files.readSymbolicLink(file);
                    Path target = file.toRealPath();
                    boolean internal = target.startsWith(root);
                    if (!internal && (!file.getParent().equals(root.resolve("python/bin")) || !file.getFileName().toString().matches("python(?:3(?:\\.[0-9]+)?)?")
                            || !runtimeTargets.contains(target))) throw new IOException("Managed Agent Link Escapes Its Reviewed Runtime");
                    String text = link.toString();
                    String resolved = internal ? root.relativize(target).toString().replace(File.separatorChar, '/') : target.toString();
                    if (text.length() > 4096 || resolved.length() > 4096 || !link.equals(Files.readSymbolicLink(file))) throw new IOException("Managed Agent Link Changed Or Exceeds Its Limit");
                    sameFile(attributes, Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
                    add(new Payload(name, internal ? "link" : "runtime-link", 0, "", text, resolved, 0));
                } else throw new IOException("Managed Agent Payload Contains Unsupported Files Or Exceeds Its Depth Limit");
                return FileVisitResult.CONTINUE;
            }
        }
        try (Scan scan = new Scan()) {
            Files.walkFileTree(root, Set.of(), 32, scan);
            while (!scan.pending.isEmpty()) scan.awaitFile();
        }
        int index = 0;
        for (Path runtime : runtimes) {
            if (entries.size() >= 30000) throw new IOException("Managed Agent Payload Entry Count Exceeds Its Limit");
            checkInventory(cancelled, deadline);
            Path target = runtime.toRealPath();
            String hash = payloadHash(target, MAX_FILE, total, cancelled, deadline, buffer);
            Payload entry = new Payload(Integer.toString(index++), "runtime", Files.size(target), hash, runtime.toString(), target.toString(), mode(target));
            if ((metadata[0] += inventoryEntrySize(entry)) > MAX_INVENTORY) throw new IOException("Managed Agent Inventory Exceeds Its Byte Limit");
            entries.add(entry);
        }
        entries.sort(Comparator.comparing(Payload::kind).thenComparing(Payload::path));
        byte[] encoded = encodeInventory(entries);
        return new Inventory(entries, HexFormat.of().formatHex(sha().digest(encoded)));
    }

    static void writeInventory(Path root, Inventory inventory, BooleanSupplier cancelled) throws IOException {
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        byte[] bytes = encodeInventory(inventory.entries());
        checkInventory(cancelled, deadline);
        try (OutputStream output = Files.newOutputStream(root.resolve(INVENTORY_FILE), StandardOpenOption.CREATE_NEW)) {
            for (int offset = 0; offset < bytes.length; offset += 32768) {
                checkInventory(cancelled, deadline);
                output.write(bytes, offset, Math.min(32768, bytes.length - offset));
            }
        }
    }

    static List<Path> runtimePaths(JsonObject receipt) throws IOException {
        List<String> paths = strings(receipt.get("runtimes"));
        if (paths.size() > 8) throw new IOException("Managed Agent Runtime Count Exceeds Its Limit");
        List<Path> result = new ArrayList<>();
        for (String path : paths) {
            Path value = Path.of(path);
            if (!value.isAbsolute()) throw new IOException("Managed Runtime Path Must Be Absolute");
            result.add(value);
        }
        return List.copyOf(result);
    }

    static void verifyRecord(Path root, JsonObject receipt, String expected, BooleanSupplier cancelled) throws IOException {
        if (!receipt.has("schema") || receipt.get("schema").getAsInt() != 2 || !expected.matches("[0-9a-f]{64}")) {
            throw new IOException("This Managed Agent Needs A New Reviewed Installation With A Payload Inventory");
        }
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        String stored = payloadHash(root.resolve(INVENTORY_FILE), MAX_INVENTORY, new AtomicLong(), cancelled, deadline, new byte[65536]);
        if (!expected.equals(stored) || !expected.equals(receipt.get("payloadHash").getAsString())) {
            throw new IOException("Managed Agent Inventory Changed. Refresh And Review Its Distribution Again");
        }
    }

    static void verifyInventory(Path root, JsonObject receipt, String expected, BooleanSupplier cancelled) throws IOException {
        verifyRecord(root, receipt, expected, cancelled);
        if (!expected.equals(inventory(root, runtimePaths(receipt), cancelled).digest())) {
            throw new IOException("Managed Agent Payload Changed. Refresh And Review Its Distribution Again");
        }
    }

    private static VerifiedTransfer.Stamp witness(Path path) throws IOException {
        try { return VerifiedTransfer.witness(path); }
        catch (IOException | UnsupportedOperationException unavailable) {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.isSymbolicLink()) throw new IOException("Managed Agent File Is Unavailable", unavailable);
            return new VerifiedTransfer.Stamp(String.valueOf(attrs.fileKey()), attrs.size(), attrs.lastModifiedTime(), attrs.creationTime(), null);
        }
    }

    private static String payloadHash(Path path, long maximum, AtomicLong total, BooleanSupplier cancelled, long deadline, byte[] buffer) throws IOException {
        return payload(path, maximum, total, cancelled, deadline, buffer, false).hash();
    }

    private static Proof payload(Path path, long maximum, AtomicLong total, BooleanSupplier cancelled, long deadline, byte[] buffer, boolean includeMode) throws IOException {
        checkInventory(cancelled, deadline);
        VerifiedTransfer.Stamp before = witness(path);
        if (before.length() < 0 || before.length() > maximum || total.addAndGet(before.length()) > MAX_PAYLOAD) {
            throw new IOException("Managed Agent Payload Exceeds Its Byte Limit");
        }
        if (before.changed() == null || before.identity().isBlank()) return readProof(path, before, cancelled, deadline, buffer, includeMode, null);
        Object gate;
        synchronized (DIGESTS) {
            Proof cached = DIGESTS.get(before);
            if (cached != null && (!includeMode || cached.mode() != null)) return cached;
            gate = READING.computeIfAbsent(before, ignored -> new Object());
        }
        synchronized (gate) {
            try {
                checkInventory(cancelled, deadline);
                Proof cached;
                synchronized (DIGESTS) { cached = DIGESTS.get(before); }
                Proof proof = readProof(path, before, cancelled, deadline, buffer, includeMode, cached);
                synchronized (DIGESTS) {
                    if (proof.mode() != null || !DIGESTS.containsKey(before)) DIGESTS.put(before, proof);
                    if (DIGESTS.size() > MAX_DIGESTS) DIGESTS.remove(DIGESTS.keySet().iterator().next());
                }
                return proof;
            } finally {
                synchronized (DIGESTS) { READING.remove(before, gate); }
            }
        }
    }

    private static Proof readProof(Path path, VerifiedTransfer.Stamp before, BooleanSupplier cancelled, long deadline,
                                   byte[] buffer, boolean includeMode, Proof cached) throws IOException {
        String hash = cached != null ? cached.hash() : readHash(path, before.length(), cancelled, deadline, buffer);
        Integer mode = cached == null ? null : cached.mode();
        if (includeMode && mode == null) mode = mode(path);
        if (!before.equals(witness(path))) throw new IOException("Managed Agent File Changed While It Was Read");
        return new Proof(hash, mode);
    }

    private static String readHash(Path path, long expected, BooleanSupplier cancelled, long deadline, byte[] buffer) throws IOException {
        MessageDigest digest = sha();
        long size = 0;
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            while (true) {
                checkInventory(cancelled, deadline);
                int count = input.read(buffer);
                if (count == -1) break;
                if (count == 0 || (size += count) > expected) throw new IOException("Managed Agent File Changed While It Was Read");
                digest.update(buffer, 0, count);
            }
        }
        if (size != expected) throw new IOException("Managed Agent File Changed While It Was Read");
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void sameFile(BasicFileAttributes before, BasicFileAttributes after) throws IOException {
        if (before.isRegularFile() != after.isRegularFile() || before.isDirectory() != after.isDirectory() || before.isSymbolicLink() != after.isSymbolicLink()
                || before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime()) || !String.valueOf(before.fileKey()).equals(String.valueOf(after.fileKey()))) {
            throw new IOException("Managed Agent Payload Changed During Verification");
        }
    }

    private static int mode(Path path) throws IOException {
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            try {
                int value = 0;
                for (PosixFilePermission permission : Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)) value |= 1 << permission.ordinal();
                return value;
            } catch (UnsupportedOperationException ignored) { }
        }
        return Files.isExecutable(path) ? 1 : 0;
    }

    private static byte[] encodeInventory(List<Payload> entries) throws IOException {
        InventoryBytes bytes = new InventoryBytes();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(2);
            output.writeInt(entries.size());
            for (Payload entry : entries) {
                for (String value : List.of(entry.path(), entry.kind(), entry.hash(), entry.link(), entry.resolved())) {
                    byte[] text = value.getBytes(StandardCharsets.UTF_8);
                    output.writeInt(text.length);
                    output.write(text);
                }
                output.writeLong(entry.size());
                output.writeInt(entry.mode());
            }
        }
        return bytes.output.toByteArray();
    }

    private static long inventoryEntrySize(Payload entry) {
        long size = 32;
        for (String value : List.of(entry.path(), entry.kind(), entry.hash(), entry.link(), entry.resolved())) size += value.getBytes(StandardCharsets.UTF_8).length;
        return size;
    }

    private static final class InventoryBytes extends OutputStream {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        @Override public void write(int value) throws IOException {
            if (output.size() == MAX_INVENTORY) throw new IOException("Managed Agent Inventory Exceeds Its Byte Limit");
            output.write(value);
        }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            if (length > MAX_INVENTORY - output.size()) throw new IOException("Managed Agent Inventory Exceeds Its Byte Limit");
            output.write(bytes, offset, length);
        }
    }

    private static void checkInventory(BooleanSupplier cancelled, long deadline) throws IOException {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new IOException("Managed Agent Verification Was Cancelled");
        if (System.nanoTime() > deadline) throw new IOException("Managed Agent Verification Timed Out");
    }
}
