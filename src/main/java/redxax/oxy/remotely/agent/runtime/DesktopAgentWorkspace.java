package redxax.oxy.remotely.agent.runtime;

import restudio.rebase.util.FileIdentity;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.AgentThreadStore;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import redxax.oxy.remotely.host.DesktopAgentSocketSecurity;
import restudio.rebase.agent.files.AgentFileRegistry;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Sha256;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class DesktopAgentWorkspace {
    private static final int MAX_BYTES = 16384;
    private static final Set<String> FIELDS = Set.of("version", "owner", "thread", "directory", "targetId", "legacy");
    private final Path root;
    private final DesktopAgentRegistry registry;
    private final AgentThreadStore threads;
    private final Consumer<Runnable> worker;
    private final Map<Key, String> initialTargets = new LinkedHashMap<>();
    private final Map<Key, Resident> resident = new LinkedHashMap<>();
    private final Map<String, Bound> active = new LinkedHashMap<>();

    public record View(String directory, String scratch, String targetId, boolean legacy) { }
    private record Key(AgentThreadStore.Owner owner, String thread) { }
    private record Stamp(Object identity, FileTime modified, long bytes) { }
    private record Resident(Stamp stamp, View view) { }
    private record Bound(Key key, AgentSession session, View view) { }

    public DesktopAgentWorkspace(Path root, DesktopAgentRegistry registry, AgentThreadStore threads, Consumer<Runnable> worker) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        this.registry = Objects.requireNonNull(registry, "registry");
        this.threads = Objects.requireNonNull(threads, "threads");
        this.worker = Objects.requireNonNull(worker, "worker");
    }

    public synchronized boolean initialTarget(AgentSession session, String serverId) {
        AgentThreadStore.Owner owner = session.journalOwner();
        if (owner == null) throw new IllegalStateException("An Authenticated Thread Owner Is Required");
        String target = serverId == null ? "" : serverId;
        if (!target.isEmpty() && !session.settings().targets().contains(target)) throw new IllegalArgumentException("The Initial Server Is Outside This Thread's Access");
        Key key = new Key(owner, session.snapshot().id());
        Resident admitted = resident.get(key);
        if (admitted != null) return admitted.view().targetId().equals(target);
        String initial = initialTargets.get(key);
        if (initial != null) return initial.equals(target);
        if (initialTargets.size() >= 256) initialTargets.remove(initialTargets.keySet().iterator().next());
        initialTargets.put(key, target);
        return true;
    }

    public Async<View> prepare(AgentSession session, AgentProfile profile, BooleanSupplier current) {
        AgentThreadStore.Owner owner = session.journalOwner();
        if (owner == null) return Async.failed(new IllegalStateException("An Authenticated Thread Owner Is Required"));
        Key key = new Key(owner, session.snapshot().id());
        Set<String> targets = session.settings().targets();
        Async<View> result = Async.pending();
        BooleanSupplier admitted = () -> !result.isCancelled() && current.getAsBoolean();
        try {
            worker.accept(() -> {
                try {
                    View view = prepare(key, session, profile, targets, admitted);
                    Bound bound = new Bound(key, session, view);
                    synchronized (this) {
                        requireCurrent(key, session, admitted);
                        if (active.size() >= 256 && !active.containsKey(key.thread())) active.remove(active.keySet().iterator().next());
                        active.put(key.thread(), bound);
                    }
                    if (!admitted.getAsBoolean() || !result.complete(view)) {
                        synchronized (this) { active.remove(key.thread(), bound); }
                        result.fail(new AgentTransport.Stale());
                    }
                } catch (Exception failure) {
                    result.fail(failure instanceof AgentTransport.Stale ? failure : new IllegalStateException("The Private Agent Workspace Could Not Be Prepared"));
                }
            });
        } catch (RuntimeException failure) { result.fail(new IllegalStateException("The Agent Workspace Could Not Be Scheduled")); }
        return result;
    }

    public synchronized View view(String sessionId) {
        Bound bound = active.get(sessionId);
        return bound != null && bound.key().owner().equals(bound.session().journalOwner()) ? bound.view() : null;
    }

    private synchronized View prepare(Key key, AgentSession session, AgentProfile profile, Set<String> targets, BooleanSupplier current) throws IOException {
        requireCurrent(key, session, current);
        String owner = hash(key.owner().userId() + "\n" + key.owner().realm());
        String thread = hash(key.thread());
        Path directory = DesktopAgentSocketSecurity.privateDirectory(root.resolve(owner).resolve(thread));
        Path scratch = DesktopAgentSocketSecurity.privateDirectory(directory.resolve("scratch"));
        Path metadata = directory.resolve("workspace.json");
        Resident admitted = resident.get(key);
        if (!Files.exists(metadata, LinkOption.NOFOLLOW_LINKS)) {
            if (admitted != null) throw new IOException("The Bound Agent Workspace Metadata Was Removed");
            if (!targets.equals(session.settings().targets())) throw new AgentTransport.Stale();
            boolean legacy = threads.initiallyStored(key.owner(), key.thread()) || session.conversation() != null;
            String target = legacy ? "" : initialTargets.getOrDefault(key, "");
            if (!target.isEmpty() && !targets.contains(target)) throw new AgentTransport.Stale();
            String local = target.isEmpty() ? "" : registry.localDirectory(target);
            AgentFileRegistry.Root selectedRoot = local.isEmpty() ? null : registry.resolve(target, "server");
            if (!local.isEmpty() && selectedRoot == null) throw new AgentTransport.Stale();
            String cwd = legacy ? profile.launch().directory() : local.isEmpty() ? scratch.toString() : local;
            Path selected = nativeDirectory(cwd);
            requireCurrent(key, session, current);
            if (!targets.equals(session.settings().targets()) || selectedRoot != null && (!selectedRoot.equals(registry.resolve(target, "server")) || !local.equals(registry.localDirectory(target)))) throw new AgentTransport.Stale();
            JsonObject value = new JsonObject();
            value.addProperty("version", 1);
            value.addProperty("owner", owner);
            value.addProperty("thread", thread);
            value.addProperty("directory", legacy ? cwd : selected.toString());
            value.addProperty("targetId", target);
            value.addProperty("legacy", legacy);
            publish(metadata, value, () -> {
                requireCurrent(key, session, current);
                if (!targets.equals(session.settings().targets()) || selectedRoot != null && (!selectedRoot.equals(registry.resolve(target, "server")) || !local.equals(registry.localDirectory(target)))) throw new AgentTransport.Stale();
            });
        }
        Stamp before = stamp(metadata);
        if (admitted != null && admitted.stamp().equals(before)) {
            nativeDirectory(admitted.view().directory());
            return admitted.view();
        }
        String encoded;
        try (var input = Files.newInputStream(metadata, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_BYTES + 1);
            if (bytes.length > MAX_BYTES) throw new IOException("Agent Workspace Metadata Is Too Large");
            encoded = new String(bytes, StandardCharsets.UTF_8);
        }
        JsonObject value = AgentMcpEndpoint.parseFrame(encoded);
        if (!value.keySet().equals(FIELDS) || !value.get("version").isJsonPrimitive() || !value.getAsJsonPrimitive("version").isNumber()
                || !value.get("version").getAsString().equals("1") || !owner.equals(text(value, "owner")) || !thread.equals(text(value, "thread"))
                || !value.get("legacy").isJsonPrimitive() || !value.getAsJsonPrimitive("legacy").isBoolean()) throw new IOException("Agent Workspace Metadata Is Invalid");
        String selected = text(value, "directory");
        nativeDirectory(selected);
        View view = new View(selected, scratch.toString(), text(value, "targetId"), value.get("legacy").getAsBoolean());
        if (admitted != null && !admitted.view().equals(view)) throw new IOException("The Bound Agent Workspace Metadata Changed");
        requireCurrent(key, session, current);
        if (!before.equals(stamp(metadata))) throw new IOException("Agent Workspace Metadata Changed During Admission");
        if (resident.size() >= 256 && !resident.containsKey(key)) resident.remove(resident.keySet().iterator().next());
        resident.put(key, new Resident(before, view));
        return view;
    }

    private static void requireCurrent(Key key, AgentSession session, BooleanSupplier current) {
        if (!current.getAsBoolean() || !key.owner().equals(session.journalOwner()) || !key.thread().equals(session.snapshot().id())) throw new AgentTransport.Stale();
    }

    private static Path nativeDirectory(String value) throws IOException {
        Path path = Path.of(value);
        if (!path.isAbsolute() || !path.equals(path.normalize()) || Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The Bound Agent Folder Is Unavailable");
        }
        return path;
    }

    private static String text(JsonObject value, String key) throws IOException {
        if (!value.has(key) || !value.get(key).isJsonPrimitive() || !value.getAsJsonPrimitive(key).isString()) throw new IOException("Agent Workspace Text Is Invalid");
        String result = value.get(key).getAsString();
        if (result.length() > 4096 || result.chars().anyMatch(Character::isISOControl)) throw new IOException("Agent Workspace Text Is Invalid");
        return result;
    }

    private static Stamp stamp(Path metadata) throws IOException {
        BasicFileAttributes value = Files.readAttributes(metadata, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!value.isRegularFile() || value.isSymbolicLink() || value.size() > MAX_BYTES) throw new IOException("Agent Workspace Metadata Is Invalid");
        return new Stamp(FileIdentity.of(value), value.lastModifiedTime(), value.size());
    }

    private static void publish(Path metadata, JsonObject value, Runnable admission) throws IOException {
        Path temporary = metadata.resolveSibling("workspace-" + UUID.randomUUID() + ".tmp");
        try {
            byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BYTES) throw new IOException("Agent Workspace Metadata Is Too Large");
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) output.write(buffer);
                output.force(true);
            }
            admission.run();
            try { Files.createLink(metadata, temporary); }
            catch (FileAlreadyExistsException raced) { }
        } finally { Files.deleteIfExists(temporary); }
    }

    private static String hash(String value) {
        return Sha256.hex(Sha256.digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
