package redxax.oxy.remotely.android;

import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.AtomicFile;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import redxax.oxy.remotely.data.flow.ReSyncStorage;
import redxax.oxy.remotely.flow.data.FlowDataType;
import redxax.oxy.remotely.flow.data.FlowDataTypeAdapter;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.flow.registry.NodeDefinition;
import restudio.rescreen.platform.Async;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

public final class AndroidStorage implements ReSyncStorage, AutoCloseable {
    private static final int SNAPSHOT_LIMIT = 16 * 1024 * 1024;
    private static final int BODY_LIMIT = 1024 * 1024;
    private static final int KEY_LIMIT = 4096;
    private static final AtomicLong GENERATIONS = new AtomicLong();
    private static final Map<Path, Registry> PROVIDERS = new HashMap<>();
    private static final Gson GSON = new GsonBuilder()
            .registerTypeAdapter(FlowDataType.class, new FlowDataTypeAdapter())
            .registerTypeAdapter(NodeDefinition.NodeCategory.class, new TypeAdapter<NodeDefinition.NodeCategory>() {
                @Override
                public void write(JsonWriter out, NodeDefinition.NodeCategory value) throws IOException {
                    if (value == null) out.nullValue();
                    else out.value(value.getId());
                }

                @Override
                public NodeDefinition.NodeCategory read(JsonReader in) throws IOException {
                    if (in.peek() == JsonToken.NULL) { in.nextNull(); return null; }
                    return NodeDefinition.NodeCategory.fromString(in.nextString());
                }
            }).create();
    private final Path path;
    private final Path lockPath;
    private final String identity;
    private final AtomicFile file;
    private final FileChannel channel;
    private final FileLock lock;
    private final Owner parent;
    private final Owner lockOwner;
    private Snapshot snapshot;
    private Marker marker;
    private Map<String, Entry> staged;
    private List<Runnable> commits;
    private long stagedBytes;
    private long viewRevision;
    private long generation = GENERATIONS.incrementAndGet();
    private long stampRevision = -1;
    private Set<String> stampBodies = Set.of();
    private MutationStamp stamp;
    private Legacy legacy;
    private final Map<String, Parsed> parsed = new HashMap<>();
    private boolean closed;
    private RuntimeException failure;

    private static final class Entry {
        private String value;
        private byte[] binary;
        private final int bytes;

        private Entry(String value, int bytes) {
            this.value = value;
            this.bytes = bytes;
        }

        private Entry(byte[] value, int limit) {
            if (value.length > limit) throw new IllegalArgumentException("Resource Storage Value Is Too Large");
            int size = value.length;
            for (byte element : value) if (element < 0) size++;
            if (size > limit) throw new IllegalArgumentException("Resource Storage Value Is Too Large");
            bytes = size;
            binary = value.clone();
        }

        private int bytes() { return bytes; }

        private String value() {
            if (value == null) value = serializedValue();
            return value;
        }

        private String serializedValue() {
            return value != null ? value : new String(binary, StandardCharsets.ISO_8859_1);
        }

        private byte[] binary() {
            if (binary == null) {
                byte[] encoded = value.getBytes(StandardCharsets.ISO_8859_1);
                for (int index = 0; index < value.length(); index++) if (value.charAt(index) > 255) return encoded;
                binary = encoded;
                value = null;
            }
            return binary;
        }

        private Reader reader() {
            return value != null ? new StringReader(value) : new InputStreamReader(new ByteArrayInputStream(binary), StandardCharsets.ISO_8859_1);
        }

        private boolean blank() {
            if (value != null) return value.isBlank();
            for (byte element : binary) if (!Character.isWhitespace((char) (element & 255))) return false;
            return true;
        }

        private boolean matches(String text) {
            if (value != null) return value.equals(text);
            if (text == null || binary.length != text.length()) return false;
            for (int index = 0; index < binary.length; index++) if ((binary[index] & 255) != text.charAt(index)) return false;
            return true;
        }

        private boolean matches(byte[] data) {
            if (binary != null) return Arrays.equals(binary, data);
            if (data == null || value.length() != data.length) return false;
            for (int index = 0; index < data.length; index++) if (value.charAt(index) != (data[index] & 255)) return false;
            return true;
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) return true;
            if (!(object instanceof Entry other) || bytes != other.bytes) return false;
            return other.value != null ? matches(other.value) : matches(other.binary);
        }

        @Override
        public int hashCode() {
            if (value != null) return value.hashCode();
            int hash = 0;
            for (byte element : binary) hash = 31 * hash + (element & 255);
            return hash;
        }
    }
    private record Snapshot(long revision, Map<String, Entry> values, long bytes) { }
    private record Owner(long device, long inode, int uid, int mode) { }
    private record Marker(Owner owner, long bytes, long modified, long modifiedNanos, long changed, long changedNanos) { }
    private record Body(String key, String value) { }
    private record MutationStamp(String identity, long generation, String source, String legacy, List<Body> bodies) { }
    private record Legacy(Entry source, boolean journal) { }
    private record Parsed(String source, JsonElement value) { }

    public AndroidStorage(Path file) {
        this(file, "file:" + Objects.requireNonNull(file).toAbsolutePath().normalize());
    }

    private AndroidStorage(Path requested, String identity) {
        FileChannel opened = null;
        FileLock acquired = null;
        try {
            Path absolute = Objects.requireNonNull(requested).toAbsolutePath().normalize();
            if (absolute.getParent() == null || absolute.getFileName() == null) throw new IOException("Resource Storage Path Is Invalid");
            Files.createDirectories(absolute.getParent());
            path = absolute.getParent().toRealPath().resolve(absolute.getFileName());
            lockPath = path.resolveSibling(path.getFileName() + ".lock");
            this.identity = semantic(identity);
            parent = owner(path.getParent(), true);
            privateFile(lockPath);
            opened = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            acquired = opened.tryLock();
            if (acquired == null) throw new IOException("Resource Storage Is Owned By Another Process");
            lockOwner = owner(lockPath, false);
            channel = opened;
            lock = acquired;
            file = new AtomicFile(path.toFile());
            privateFile(path);
            privateFile(path.resolveSibling(path.getFileName() + ".bak"));
            privateFile(path.resolveSibling(path.getFileName() + ".new"));
            byte[] source = readFile();
            marker = marker(path);
            snapshot = source == null ? new Snapshot(0, Map.of(), 0) : decode(source);
            if (!Objects.equals(marker, marker(path))) throw new IOException("Resource Storage Changed During Admission");
            requireAccess();
        } catch (IOException | RuntimeException error) {
            if (acquired != null) try { acquired.release(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            if (opened != null) try { opened.close(); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw new IllegalStateException("Resource Storage Could Not Be Opened", error);
        }
    }

    public static Registry provider(Path directory) {
        Path normalized = Objects.requireNonNull(directory).toAbsolutePath().normalize();
        synchronized (PROVIDERS) {
            return PROVIDERS.computeIfAbsent(normalized, Registry::new);
        }
    }

    public static final class Registry implements ReSyncStorage.Provider, AutoCloseable {
        private final Path directory;
        private final Map<String, AndroidStorage> stores = new HashMap<>();
        private boolean closed;

        private Registry(Path directory) { this.directory = directory; }

        @Override
        public synchronized ReSyncStorage create(Object key) {
            if (closed) throw new IllegalStateException("Resource Storage Provider Is Closed");
            if (key instanceof ReSyncStorage storage) return storage;
            String identity = semantic(key instanceof Path value ? "path:" + value.toAbsolutePath().normalize() : FlowJson.text(key));
            AndroidStorage existing = stores.get(identity);
            if (existing != null) { existing.requireAccess(); return existing; }
            if (stores.size() >= 256) throw new IllegalStateException("Resource Storage Provider Is Busy");
            AndroidStorage created = new AndroidStorage(directory.resolve(hash(identity) + ".json"), identity);
            stores.put(identity, created);
            return created;
        }

        @Override
        public void close() {
            synchronized (PROVIDERS) {
                synchronized (this) {
                    if (closed && stores.isEmpty()) return;
                    closed = true;
                    RuntimeException failure = null;
                    for (AndroidStorage store : stores.values()) {
                        try { store.close(); }
                        catch (RuntimeException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
                    }
                    if (failure != null) throw failure;
                    stores.clear();
                    PROVIDERS.remove(directory, this);
                }
            }
        }
    }

    @Override public Object transactionLock() { return this; }
    @Override public synchronized long generation() { return generation; }

    @Override
    public synchronized void requireAccess() {
        if (closed) throw new IllegalStateException("Resource Storage Is Closed");
        if (failure != null) throw failure;
        try {
            if (!lock.isValid() || !channel.isOpen() || !parent.equals(owner(path.getParent(), true))
                    || !lockOwner.equals(owner(lockPath, false)) || !Objects.equals(marker, marker(path))) {
                throw new IOException("Resource Storage Ownership Changed");
            }
        } catch (IOException error) {
            fail(error);
            throw failure;
        }
    }

    @Override
    public synchronized Async<Void> ready() {
        try { requireAccess(); return Async.completed(null); }
        catch (RuntimeException error) { return Async.failed(error); }
    }

    @Override public synchronized void retainReadResidency() { requireAccess(); }
    @Override public synchronized void releaseReadResidency() { }

    @Override
    public synchronized String read(String key) {
        requireAccess();
        if (key == null) return null;
        Entry value = values().get(key);
        if (value == null) validKey(key);
        return value == null ? null : value.value();
    }

    @Override
    public synchronized byte[] readBytes(String key) {
        requireAccess();
        if (key == null) return null;
        Entry value = values().get(key);
        if (value == null) validKey(key);
        return value == null ? null : value.binary().clone();
    }

    @Override
    public synchronized void writeBytes(String key, byte[] value) {
        requireAccess();
        String valid = validKey(key);
        Entry previous = values().get(valid);
        boolean same = previous == null ? value == null : previous.matches(value);
        if ("payload".equals(valid) && readLegacyMutationJournal() != null && !same) {
            throw new IllegalStateException("Original Resource Recovery Storage Must Be Retired Before Replacement");
        }
        if (same) return;
        change(valid, value == null ? null : new Entry(value, valid.startsWith(MUTATION_BODY_PREFIX) ? BODY_LIMIT : SNAPSHOT_LIMIT));
    }

    @Override
    public synchronized void write(String key, String value) {
        requireAccess();
        String valid = validKey(key);
        if ("payload".equals(valid) && readLegacyMutationJournal() != null && !Objects.equals(read(valid), value)) {
            throw new IllegalStateException("Original Resource Recovery Storage Must Be Retired Before Replacement");
        }
        change(valid, value);
    }

    @Override public void remove(String key) { write(key, null); }

    private Map<String, Entry> values() { return staged == null ? snapshot.values() : staged; }

    private void change(String key, String value) {
        Entry previous = values().get(key);
        if (previous == null ? value == null : previous.matches(value)) return;
        change(key, value == null ? null : new Entry(value, textSize(value, key.startsWith(MUTATION_BODY_PREFIX) ? BODY_LIMIT : SNAPSHOT_LIMIT)));
    }

    private void change(String key, Entry value) {
        Entry previous = values().get(key);
        if (Objects.equals(previous, value)) return;
        long total = (staged == null ? snapshot.bytes() : stagedBytes) - (previous == null ? 0 : previous.bytes()) + (value == null ? 0 : value.bytes());
        if (total > SNAPSHOT_LIMIT) throw new IllegalStateException("Resource Storage Snapshot Is Too Large");
        if (value != null && previous == null && values().size() >= KEY_LIMIT) throw new IllegalStateException("Resource Storage Has Too Many Keys");
        Map<String, Entry> changed = staged == null ? new LinkedHashMap<>(snapshot.values()) : staged;
        if (value == null) changed.remove(key);
        else changed.put(key, value);
        if (staged == null) publish(new Snapshot(Math.incrementExact(snapshot.revision()), Map.copyOf(changed), total));
        else { stagedBytes = total; invalidate(); }
    }

    @Override
    public <T> Async<T> transactionAsync(Supplier<T> work) {
        Objects.requireNonNull(work);
        synchronized (this) {
            if (staged != null) return Async.failed(new IllegalStateException("Nested Resource Storage Transactions Are Unavailable"));
        }
        return Async.supplyAsync(() -> {
            synchronized (this) {
                requireAccess();
                if (staged != null) throw new IllegalStateException("Nested Resource Storage Transactions Are Unavailable");
                staged = new LinkedHashMap<>(snapshot.values());
                stagedBytes = snapshot.bytes();
                commits = new ArrayList<>();
                T result;
                List<Runnable> actions;
                try {
                    result = work.get();
                    requireAccess();
                    if (!staged.equals(snapshot.values())) {
                        publish(new Snapshot(Math.incrementExact(snapshot.revision()), Map.copyOf(staged), stagedBytes));
                    }
                    actions = List.copyOf(commits);
                } finally {
                    staged = null;
                    commits = null;
                    stagedBytes = 0;
                    trimParsed();
                    invalidate();
                }
                for (Runnable action : actions) action.run();
                return result;
            }
        });
    }

    @Override
    public void afterCommit(Runnable action) {
        Objects.requireNonNull(action);
        synchronized (this) {
            requireAccess();
            if (commits != null) { commits.add(action); return; }
        }
        action.run();
    }

    @Override
    public synchronized <T> T readObject(String key, Class<T> type) {
        String value = read(key);
        if (value == null || value.isBlank() || type == null) return null;
        try {
            Parsed prepared = parsed.get(key);
            if (prepared == null || !prepared.source().equals(value)) {
                prepared = new Parsed(value, GSON.fromJson(value, JsonElement.class));
                parsed.put(key, prepared);
            }
            return GSON.fromJson(prepared.value(), type);
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    @Override public void writeObject(String key, Object value) { write(key, value == null ? null : GSON.toJson(value)); }

    @Override
    public synchronized Object mutationStamp(Set<String> bodies) {
        requireAccess();
        if (stamp != null && stampRevision == viewRevision && stampBodies.equals(bodies)) return stamp;
        Set<String> keys = bodyKeys(bodies);
        List<Body> values = new ArrayList<>(keys.size());
        for (String key : keys.stream().sorted().toList()) values.add(new Body(key, read(key)));
        MutationStamp observed = new MutationStamp(identity, generation, read(MUTATION_RECOVERY_KEY), readLegacyMutationJournal(), List.copyOf(values));
        if (!observed.equals(stamp)) stamp = observed;
        stampRevision = viewRevision;
        stampBodies = keys;
        return stamp;
    }

    @Override
    public synchronized void requireMutationStamp(Object expected, Set<String> bodies) {
        if (!Objects.equals(expected, mutationStamp(bodies))) throw new IllegalStateException("Resource Recovery Storage Changed");
    }

    @Override
    public synchronized Object replaceMutationJournal(String value, Object expected, Set<String> observed, Set<String> retained) {
        Set<String> seen = bodyKeys(observed);
        Set<String> kept = bodyKeys(retained);
        if (!seen.containsAll(kept)) throw new IllegalStateException("Resource Recovery Storage Evidence Is Invalid");
        requireMutationStamp(expected, seen);
        write(MUTATION_RECOVERY_KEY, value);
        return mutationStamp(kept);
    }

    @Override
    public synchronized void compactMutationBodies(Set<String> retained) {
        requireAccess();
        Set<String> kept = bodyKeys(retained);
        List<String> removed = values().keySet().stream().filter(key -> key.startsWith(MUTATION_BODY_PREFIX) && !kept.contains(key)).toList();
        if (removed.isEmpty()) return;
        if (staged != null) removed.forEach(key -> change(key, (String) null));
        else {
            Map<String, Entry> compacted = new LinkedHashMap<>(snapshot.values());
            long total = snapshot.bytes();
            for (String key : removed) total -= compacted.remove(key).bytes();
            publish(new Snapshot(Math.incrementExact(snapshot.revision()), Map.copyOf(compacted), total));
        }
    }

    @Override
    public synchronized void compactMutationBodies(Set<String> retained, Object expected, Set<String> observed) {
        requireMutationStamp(expected, observed);
        compactMutationBodies(retained);
    }

    @Override
    public synchronized String readLegacyMutationJournal() {
        requireAccess();
        Entry payload = values().get("payload");
        if (legacy != null && legacy.source() == payload) return legacy.journal() ? payload.value() : null;
        boolean journal = false;
        boolean catalog = false;
        if (payload != null && !payload.blank()) {
            try (JsonReader reader = new JsonReader(payload.reader())) {
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (name.equals("version") || name.equals("mutations")) journal = true;
                    if (name.equals("schemaVersion") || name.equals("servers")) catalog = true;
                    reader.skipValue();
                }
                reader.endObject();
                if (reader.peek() != JsonToken.END_DOCUMENT || journal && catalog) throw new IOException("Legacy Resource Recovery Storage Is Ambiguous");
            } catch (IOException | RuntimeException error) {
                throw new IllegalStateException("Original Resource Recovery Storage Is Invalid", error);
            }
        }
        legacy = new Legacy(payload, journal);
        return journal ? payload.value() : null;
    }

    @Override
    public synchronized void retireLegacyMutationJournal(String original) {
        retireLegacyMutationJournal(original, mutationStamp(Set.of()), Set.of());
    }

    @Override
    public synchronized void retireLegacyMutationJournal(String original, Object expected, Set<String> bodies) {
        requireMutationStamp(expected, bodies);
        if (original == null || !original.equals(readLegacyMutationJournal())) throw new IllegalStateException("Original Resource Recovery Storage Changed");
        change("payload", (String) null);
    }

    private void publish(Snapshot next) {
        requireAccess();
        FileOutputStream output = null;
        try {
            byte[] content = encode(next);
            privateFile(path.resolveSibling(path.getFileName() + ".new"));
            output = file.startWrite();
            output.write(content);
            output.getFD().sync();
            file.finishWrite(output);
            output = null;
            syncDirectory();
            Marker published = marker(path);
            byte[] actual = readFile();
            if (!Arrays.equals(content, actual) || !Objects.equals(published, marker(path))
                    || !parent.equals(owner(path.getParent(), true)) || !lockOwner.equals(owner(lockPath, false)) || !lock.isValid()) {
                throw new IOException("Resource Storage Commit Could Not Be Confirmed");
            }
            marker = published;
            snapshot = next;
            trimParsed();
            invalidate();
        } catch (IOException | RuntimeException error) {
            if (output != null) file.failWrite(output);
            fail(error);
            throw failure;
        }
    }

    private void invalidate() {
        viewRevision++;
        stampRevision = -1;
        Entry payload = values().get("payload");
        if (legacy != null && legacy.source() != payload) legacy = null;
    }

    private void trimParsed() {
        parsed.entrySet().removeIf(entry -> {
            Entry replacement = snapshot.values().get(entry.getKey());
            return replacement == null || !replacement.matches(entry.getValue().source());
        });
    }

    private void fail(Throwable error) {
        if (failure == null) {
            generation = GENERATIONS.incrementAndGet();
            failure = new IllegalStateException("Resource Storage Ownership Or Commit Is Uncertain", error);
        }
    }

    private byte[] encode(Snapshot value) throws IOException {
        LimitedOutput output = new LimitedOutput(value.bytes() + 1024);
        try (JsonWriter writer = new JsonWriter(new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8)))) {
            writer.beginObject();
            writer.name("version").value(1);
            writer.name("identity").value(identity);
            writer.name("revision").value(value.revision());
            writer.name("values").beginObject();
            for (Map.Entry<String, Entry> entry : value.values().entrySet()) writer.name(entry.getKey()).value(entry.getValue().serializedValue());
            writer.endObject().endObject();
        }
        return output.bytes.toByteArray();
    }

    private Snapshot decode(byte[] content) throws IOException {
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
        Set<String> fields = new HashSet<>();
        Map<String, Entry> values = new LinkedHashMap<>();
        String storedIdentity = null;
        int version = -1;
        long revision = -1;
        long size = 0;
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.beginObject();
            while (reader.hasNext()) {
                String field = reader.nextName();
                if (!fields.add(field)) throw new IOException("Resource Storage Has Duplicate Fields");
                switch (field) {
                    case "version" -> version = reader.nextInt();
                    case "identity" -> storedIdentity = reader.nextString();
                    case "revision" -> revision = reader.nextLong();
                    case "values" -> {
                        reader.beginObject();
                        while (reader.hasNext()) {
                            String key = validKey(reader.nextName());
                            if (values.size() >= KEY_LIMIT || values.containsKey(key) || reader.peek() != JsonToken.STRING) throw new IOException("Resource Storage Entries Are Invalid");
                            String value = reader.nextString();
                            int length = textSize(value, key.startsWith(MUTATION_BODY_PREFIX) ? BODY_LIMIT : SNAPSHOT_LIMIT);
                            size += length;
                            if (size > SNAPSHOT_LIMIT) throw new IOException("Resource Storage Snapshot Is Too Large");
                            values.put(key, new Entry(value, length));
                        }
                        reader.endObject();
                    }
                    default -> throw new IOException("Resource Storage Format Is Unsupported");
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT || version != 1 || revision < 0 || !identity.equals(storedIdentity)
                    || !fields.equals(Set.of("version", "identity", "revision", "values"))) throw new IOException("Resource Storage Identity Or Format Is Invalid");
        }
        return new Snapshot(revision, Map.copyOf(values), size);
    }

    private byte[] readFile() throws IOException {
        try (FileInputStream input = file.openRead()) {
            Marker admitted = marker(path);
            if (admitted == null || !admitted.equals(openMarker(input.getFD()))) throw new IOException("Resource Storage File Changed During Admission");
            LimitedOutput output = new LimitedOutput(admitted.bytes());
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            if (!admitted.equals(marker(path)) || !admitted.equals(openMarker(input.getFD()))) throw new IOException("Resource Storage File Changed During Admission");
            return output.bytes.toByteArray();
        } catch (FileNotFoundException error) {
            if (marker(path) == null && marker(path.resolveSibling(path.getFileName() + ".bak")) == null) return null;
            throw error;
        }
    }

    private void syncDirectory() throws IOException {
        FileDescriptor descriptor = null;
        try {
            descriptor = Os.open(path.getParent().toString(), OsConstants.O_RDONLY | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW, 0);
            if (!parent.equals(owner(Os.fstat(descriptor), true))) throw new IOException("Resource Storage Directory Changed During Commit");
            Os.fsync(descriptor);
            if (!parent.equals(owner(path.getParent(), true))) throw new IOException("Resource Storage Directory Changed During Commit");
        } catch (ErrnoException error) {
            throw new IOException("Resource Storage Directory Could Not Be Committed", error);
        } finally {
            if (descriptor != null) try { Os.close(descriptor); } catch (ErrnoException error) { throw new IOException("Resource Storage Directory Could Not Be Closed", error); }
        }
    }

    private static String semantic(String key) {
        if (key == null || key.isBlank() || key.length() > KEY_LIMIT) throw new IllegalArgumentException("Resource Storage Identity Is Invalid");
        textSize(key, KEY_LIMIT * 4);
        return key;
    }

    private static String validKey(String key) {
        semantic(key);
        if (key.startsWith(MUTATION_BODY_PREFIX)) {
            String id = key.substring(MUTATION_BODY_PREFIX.length());
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("Retained Mutation Identity Is Invalid");
        }
        return key;
    }

    private static Set<String> bodyKeys(Set<String> bodies) {
        Objects.requireNonNull(bodies);
        if (bodies.size() > 256) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
        for (String key : bodies) if (!validKey(key).startsWith(MUTATION_BODY_PREFIX)) throw new IllegalArgumentException("Resource Recovery Storage Body Is Invalid");
        return Set.copyOf(bodies);
    }

    private static int textSize(String value, int limit) {
        if (value.length() > limit) throw new IllegalArgumentException("Resource Storage Value Is Too Large");
        int size = 0;
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current < 0x80) size++;
            else if (current < 0x800) size += 2;
            else if (Character.isHighSurrogate(current)) {
                if (++index >= value.length() || !Character.isLowSurrogate(value.charAt(index))) {
                    throw new IllegalArgumentException("Resource Storage Text Is Invalid");
                }
                size += 4;
            } else if (Character.isLowSurrogate(current)) {
                throw new IllegalArgumentException("Resource Storage Text Is Invalid");
            } else size += 3;
            if (size > limit) throw new IllegalArgumentException("Resource Storage Value Is Too Large");
        }
        return size;
    }

    private static byte[] bytes(String value, int limit) {
        if (value.length() > limit) throw new IllegalArgumentException("Resource Storage Value Is Too Large");
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            if (encoded.remaining() > limit) throw new IllegalArgumentException("Resource Storage Value Is Too Large");
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (IOException error) {
            throw new IllegalArgumentException("Resource Storage Text Is Invalid", error);
        }
    }

    private static String hash(String identity) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes(identity, KEY_LIMIT * 4));
            StringBuilder result = new StringBuilder(digest.length * 2);
            for (byte value : digest) result.append(Character.forDigit(value >>> 4 & 15, 16)).append(Character.forDigit(value & 15, 16));
            return result.toString();
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }

    private static Owner owner(Path path, boolean directory) throws IOException {
        return owner(stat(path), directory);
    }

    private static Owner owner(StructStat value, boolean directory) throws IOException {
        if (value == null || !(directory ? OsConstants.S_ISDIR(value.st_mode) : OsConstants.S_ISREG(value.st_mode))
                || value.st_uid != Process.myUid() || (value.st_mode & 077) != 0) throw new IOException("Resource Storage Location Is Not Private");
        return new Owner(value.st_dev, value.st_ino, value.st_uid, value.st_mode);
    }

    private static Marker marker(Path path) throws IOException {
        StructStat value = stat(path);
        if (value == null) return null;
        return marker(value);
    }

    private static Marker openMarker(FileDescriptor file) throws IOException {
        try { return marker(Os.fstat(file)); }
        catch (ErrnoException error) { throw new IOException("Resource Storage File Identity Is Unavailable", error); }
    }

    private static Marker marker(StructStat value) throws IOException {
        if (!OsConstants.S_ISREG(value.st_mode) || value.st_uid != Process.myUid() || (value.st_mode & 077) != 0) throw new IOException("Resource Storage File Is Not Private");
        return new Marker(new Owner(value.st_dev, value.st_ino, value.st_uid, value.st_mode), value.st_size,
                value.st_mtim.tv_sec, value.st_mtim.tv_nsec, value.st_ctim.tv_sec, value.st_ctim.tv_nsec);
    }

    private static StructStat stat(Path path) throws IOException {
        try { return Os.lstat(path.toString()); }
        catch (ErrnoException error) { if (error.errno == OsConstants.ENOENT) return null; throw new IOException("Resource Storage Identity Is Unavailable", error); }
    }

    private static void privateFile(Path path) throws IOException { if (stat(path) != null) owner(path, false); }

    private static final class LimitedOutput extends OutputStream {
        private final ByteArrayOutputStream bytes;
        private LimitedOutput(long expected) { bytes = new ByteArrayOutputStream((int) Math.clamp(expected, 32, SNAPSHOT_LIMIT)); }
        @Override public void write(int value) throws IOException { if (bytes.size() >= SNAPSHOT_LIMIT) throw new IOException("Resource Storage Snapshot Is Too Large"); bytes.write(value); }
        @Override public void write(byte[] value, int offset, int length) throws IOException {
            if ((long) bytes.size() + length > SNAPSHOT_LIMIT) throw new IOException("Resource Storage Snapshot Is Too Large");
            bytes.write(value, offset, length);
        }
    }

    @Override
    public synchronized void close() {
        if (closed && !channel.isOpen() && !lock.isValid()) return;
        if (staged != null) throw new IllegalStateException("Resource Storage Has An Active Transaction");
        closed = true;
        generation = GENERATIONS.incrementAndGet();
        snapshot = new Snapshot(0, Map.of(), 0);
        parsed.clear();
        stamp = null;
        legacy = null;
        IOException failure = null;
        try { if (lock.isValid()) lock.release(); } catch (IOException error) { failure = error; }
        try { if (channel.isOpen()) channel.close(); } catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        if (failure != null) throw new IllegalStateException("Resource Storage Lock Could Not Be Released", failure);
    }
}
