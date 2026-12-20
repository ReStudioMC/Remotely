package redxax.oxy.remotely.data.flow;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import redxax.oxy.remotely.flow.data.FlowDataType;
import redxax.oxy.remotely.flow.data.FlowDataTypeAdapter;
import redxax.oxy.remotely.flow.registry.NodeDefinition;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import restudio.rebase.platform.jvm.NativeFileAttributes;
import restudio.rebase.platform.jvm.StorageDiagnostics;
import restudio.rebase.util.DurableDocument;
import restudio.rebase.util.DurableFiles;
import restudio.rebase.util.SystemUtils;
import restudio.resync.flow.canonical.CanonicalLimits;

import java.io.IOException;
import java.io.StringReader;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.CoderResult;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.DirectoryStream;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public final class DesktopReSyncStorage implements ReSyncStorage {
    private static final Gson GSON = new GsonBuilder()
        .registerTypeAdapter(FlowDataType.class, new FlowDataTypeAdapter())
        .registerTypeAdapter(NodeDefinition.NodeCategory.class, new TypeAdapter<NodeDefinition.NodeCategory>() {
            @Override
            public void write(JsonWriter out, NodeDefinition.NodeCategory value) throws IOException {
                out.value(value != null ? value.getId() : null);
            }

            @Override
            public NodeDefinition.NodeCategory read(JsonReader in) throws IOException {
                return NodeDefinition.NodeCategory.fromString(in.nextString());
            }
        })
        .create();
    private static final Map<String, DesktopReSyncStorage> INTERN = new HashMap<>();
    private static final int JOURNAL_LIMIT = 16777216;
    private static final int BODY_LIMIT = 1048576;
    private final Path path;
    private final Map<Path, DurableDocument> documents = new LinkedHashMap<>(16, 0.75f, true);
    private boolean directoriesReady;
    private boolean legacyChecked;
    private ReadStamp legacyStamp;
    private boolean legacyJournal;
    private ReadStamp textStamp;
    private WeakReference<String> text = new WeakReference<>(null);

    private record Stamp(Object key, long bytes, FileTime modified, FileTime created, Object changed, Object owner) { }
    private record ReadStamp(Stamp file, ParentStamp parent, boolean trustworthy) { }
    private record Security(Object owner, Object group, Object permissions) { }
    private record ParentStamp(Object key, Object created, Object owner) { }
    private record BodyStamp(String key, Stamp stamp) { }
    private record MutationStamp(Path source, ParentStamp parent, Stamp journal, Stamp legacy, List<BodyStamp> bodies) { }

    private DesktopReSyncStorage(Path path) {
        this.path = path.toAbsolutePath().normalize();
    }

    public static ReSyncStorage fromKey(Object key) {
        if (key instanceof ReSyncStorage value) {
            return value;
        }
        Path path;
        if (key instanceof Path value) {
            path = value.toAbsolutePath().normalize();
        } else {
            String name = String.valueOf(key).replace(':', '_');
            path = DesktopRemotelyPaths.appDir().resolve("data").resolve("flow").resolve(name + ".json");
        }
        synchronized (INTERN) {
            return INTERN.computeIfAbsent(path.toString(), ignored -> new DesktopReSyncStorage(path));
        }
    }

    Path path() {
        return path;
    }

    @Override
    public Object transactionLock() {
        return this;
    }

    private Path file(String key) {
        if (MUTATION_RECOVERY_KEY.equals(key)) return path.resolveSibling(path.getFileName() + ".mutation-recovery-v1");
        if (key != null && key.startsWith(MUTATION_BODY_PREFIX)) {
            String id = key.substring(MUTATION_BODY_PREFIX.length());
            if (!UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException("Retained Mutation Identity Is Invalid");
            return path.resolveSibling(path.getFileName() + "." + MUTATION_BODY_PREFIX + id);
        }
        return path;
    }

    private int limit(String key) {
        if (MUTATION_RECOVERY_KEY.equals(key)) return JOURNAL_LIMIT;
        if (key != null && key.startsWith(MUTATION_BODY_PREFIX)) return BODY_LIMIT;
        return CanonicalLimits.catalog().inputBytes();
    }

    private DurableDocument document(String key) throws IOException {
        Path target = file(key);
        DurableDocument document = documents.get(target);
        if (document != null) return document;
        if (documents.size() >= 512) {
            var entries = documents.entrySet().iterator();
            while (entries.hasNext()) {
                if (entries.next().getValue().settled()) {
                    entries.remove();
                    break;
                }
            }
            if (documents.size() >= 512) throw new IOException("Resource Recovery Storage Is Busy");
        }
        document = MUTATION_RECOVERY_KEY.equals(key)
                ? new DurableDocument(target, DurableDocument.Mode.SNAPSHOT, Math.multiplyExact(limit(key), 3))
                : new DurableDocument(target, Math.multiplyExact(limit(key), 3));
        documents.put(target, document);
        return document;
    }

    private void invalidateReads() {
        legacyChecked = false;
        legacyStamp = null;
        textStamp = null;
        text.clear();
    }

    private void recover(DurableDocument document) throws IOException {
        try {
            if (!document.settled()) invalidateReads();
            document.recover();
            if (!document.settled()) invalidateReads();
        } catch (IOException | RuntimeException failure) {
            invalidateReads();
            throw failure;
        }
    }

    private void admitText(ReadStamp stamp, String value) {
        textStamp = stamp;
        text = new WeakReference<>(value);
    }

    private String readDocument(String key) throws IOException {
        return readDocument(key, Function.identity(), DesktopReSyncStorage::decodeText);
    }

    private interface Decoder<T> {
        T decode(byte[] bytes, int limit) throws IOException;
    }

    private <T> T readDocument(String key, Function<String, T> fromText, Decoder<T> decoder) throws IOException {
        try {
            requireAccess();
            Path target = file(key);
            DurableDocument document = document(key);
            recover(document);
            ReadStamp before = readStamp(target);
            boolean payload = target.equals(path);
            String resident = text.get();
            if (payload && document.settled() && trustworthy(before) && before.equals(textStamp) && resident != null) {
                requireAccess();
                if (!before.equals(readStamp(target))) throw new IOException("Resource Recovery Storage Changed During Admission");
                return fromText.apply(resident);
            }
            if (payload) invalidateReads();
            byte[] bytes = document.read();
            if (!Objects.equals(before, readStamp(target))) throw new IOException("Resource Recovery Storage Changed During Admission");
            if (bytes == null) return null;
            int limit = limit(key);
            if (bytes.length > Math.multiplyExact(limit, 3)) throw new IOException("Resource Recovery Storage Is Too Large");
            T value = decoder.decode(bytes, limit);
            requireAccess();
            if (!Objects.equals(before, readStamp(target))) throw new IOException("Resource Recovery Storage Changed During Admission");
            if (payload && document.settled() && trustworthy(before) && value instanceof String decoded) admitText(before, decoded);
            return value;
        } catch (IOException | RuntimeException failure) {
            invalidateReads();
            throw failure;
        }
    }

    private static String decodeText(byte[] bytes, int limit) throws IOException {
        int ascii = 0;
        while (ascii < bytes.length && bytes[ascii] >= 0) ascii++;
        if (ascii == bytes.length) {
            if (bytes.length > limit) throw new IOException("Resource Recovery Storage Is Too Large");
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
        CharBuffer characters = CharBuffer.allocate(Math.min(bytes.length, limit + 1));
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        CoderResult decoded = decoder.decode(ByteBuffer.wrap(bytes), characters, true);
        if (decoded.isError()) decoded.throwException();
        if (decoded.isOverflow() || characters.position() > limit) throw new IOException("Resource Recovery Storage Is Too Large");
        CoderResult flushed = decoder.flush(characters);
        if (flushed.isError()) flushed.throwException();
        if (flushed.isOverflow() || characters.position() > limit) throw new IOException("Resource Recovery Storage Is Too Large");
        return characters.flip().toString();
    }

    private static byte[] decodeBinary(byte[] bytes, int limit) throws IOException {
        int prefix = 0;
        while (prefix < bytes.length && bytes[prefix] >= 0) prefix++;
        int length = bytes.length;
        for (int index = prefix; index < bytes.length; index++) {
            int first = bytes[index] & 0xff;
            if (first < 0x80) continue;
            if ((first != 0xc2 && first != 0xc3) || ++index == bytes.length || (bytes[index] & 0xc0) != 0x80) {
                return decodeText(bytes, limit).getBytes(StandardCharsets.ISO_8859_1);
            }
            length--;
        }
        if (length > limit) throw new IOException("Resource Recovery Storage Is Too Large");
        if (prefix == bytes.length) return bytes;
        byte[] decoded = new byte[length];
        System.arraycopy(bytes, 0, decoded, 0, prefix);
        for (int source = prefix, target = prefix; target < length; source++, target++) {
            byte first = bytes[source];
            decoded[target] = first >= 0 ? first : (byte) (((first & 0x1f) << 6) | (bytes[++source] & 0x3f));
        }
        return decoded;
    }

    @Override
    public synchronized byte[] readBytes(String key) {
        if (!"payload".equals(key)) return ReSyncStorage.super.readBytes(key);
        try {
            return readDocument(key, value -> value.getBytes(StandardCharsets.ISO_8859_1), DesktopReSyncStorage::decodeBinary);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public synchronized String read(String key) {
        try {
            return readDocument(key);
        } catch (Exception ignored) {
            if (MUTATION_RECOVERY_KEY.equals(key) || key != null && key.startsWith(MUTATION_BODY_PREFIX)) throw new IllegalStateException("Resource Recovery Storage Could Not Be Read", ignored);
            return null;
        }
    }

    @Override
    public synchronized void write(String key, String value) {
        try {
            if ("payload".equals(key) && readLegacyMutationJournal() != null) throw new IOException("Original Resource Recovery Storage Must Be Migrated Before Catalog Replacement");
            writeDocument(key, value);
        } catch (Exception ignored) {
            invalidateReads();
            throw new IllegalStateException("ReSync Cache Could Not Be Stored", ignored);
        }
    }

    private void writeDocument(String key, String value) throws IOException {
        writeDocument(key, value, () -> { });
    }

    private void ensureDirectories() throws IOException {
        if (directoriesReady) return;
        DurableFiles.directories(path.getParent(), directory -> {
            if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            }
        });
        directoriesReady = true;
    }

    private void writeDocument(String key, String value, DurableDocument.Guard guard) throws IOException {
        try {
            requireAccess();
            String valueText = value == null ? "" : value;
            if (valueText.length() > limit(key)) throw new IOException("Resource Recovery Storage Is Too Large");
            ensureDirectories();
            Path target = file(key);
            DurableDocument document = document(key);
            recover(document);
            ReadStamp before = readStamp(target);
            boolean known = target.equals(path) && legacyChecked && before.equals(legacyStamp)
                && valueText.equals(text.get());
            boolean journal = known && legacyJournal;
            if (target.equals(path)) invalidateReads();
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(valueText));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            document.write(bytes, () -> {
                requireAccess();
                guard.require();
                ReadStamp current = readStamp(target);
                if (!sameParent(before, current) || !Objects.equals(before.file(), current.file())) {
                    throw new IOException("Resource Recovery Storage Changed Before Replacement");
                }
            });
            ReadStamp committed = readStamp(target);
            if (!sameParent(before, committed)) throw new IOException("Resource Recovery Storage Parent Changed");
            byte[] actual = document.read();
            if (!Arrays.equals(bytes, actual) || !committed.equals(readStamp(target))) {
                throw new IOException("Resource Recovery Storage Changed During Admission");
            }
            requireAccess();
            if (!document.settled()) invalidateReads();
            if (target.equals(path) && document.settled() && trustworthy(committed)) {
                boolean classified = known;
                if (!known) {
                    try {
                        journal = classify(valueText);
                        classified = true;
                    } catch (IOException | RuntimeException invalid) {
                        classified = false;
                    }
                }
                if (!committed.equals(readStamp(target))) throw new IOException("Resource Recovery Storage Changed During Admission");
                admitText(committed, valueText);
                if (classified) {
                    legacyStamp = committed;
                    legacyJournal = journal;
                    legacyChecked = true;
                }
            }
        } catch (IOException | RuntimeException failure) {
            invalidateReads();
            throw failure;
        }
    }

    @Override
    public synchronized String readLegacyMutationJournal() {
        try {
            requireAccess();
            DurableDocument document = document("payload");
            recover(document);
            ReadStamp observed = readStamp(path);
            if (legacyChecked && document.settled() && trustworthy(observed) && observed.equals(legacyStamp)) {
                if (!legacyJournal) {
                    if (!observed.equals(readStamp(path))) throw new IOException("Legacy Resource Recovery Storage Changed During Admission");
                    return null;
                }
                String value = readDocument("payload");
                if (!observed.equals(readStamp(path))) throw new IOException("Legacy Resource Recovery Storage Changed During Admission");
                return value;
            }
            invalidateReads();
            String text = readDocument("payload");
            boolean journal = classify(text);
            if (!Objects.equals(observed, readStamp(path))) throw new IOException("Legacy Resource Recovery Storage Changed During Admission");
            legacyStamp = observed;
            legacyJournal = journal;
            legacyChecked = document.settled() && trustworthy(observed);
            return journal ? text : null;
        } catch (IOException | RuntimeException failure) {
            invalidateReads();
            throw new IllegalStateException("Original Resource Recovery Storage Could Not Be Read", failure);
        }
    }

    private static boolean classify(String text) throws IOException {
        boolean journal = false;
        boolean catalog = false;
        if (text != null && !text.isBlank()) {
            try (JsonReader reader = new JsonReader(new StringReader(text))) {
                reader.beginObject();
                while (reader.hasNext()) {
                    String key = reader.nextName();
                    if (key.equals("version") || key.equals("mutations")) journal = true;
                    if (key.equals("schemaVersion") || key.equals("servers")) catalog = true;
                    reader.skipValue();
                }
                reader.endObject();
                if (reader.peek() != JsonToken.END_DOCUMENT || journal && catalog) throw new IOException("Legacy Resource Recovery Storage Is Ambiguous");
            } catch (IOException | RuntimeException failure) {
                if (journal || !catalog) throw new IOException("Legacy Resource Recovery Storage Is Invalid", failure);
            }
        }
        return journal;
    }

    @Override
    public synchronized void requireMutationStamp(Object expected, Set<String> bodies) {
        try {
            requireAccess();
            if (!Objects.equals(expected, mutationStamp(bodies))) throw new IllegalStateException("Resource Recovery Storage Changed");
        } catch (RuntimeException failure) {
            invalidateReads();
            throw failure;
        }
    }

    @Override
    public synchronized void retireLegacyMutationJournal(String original) {
        retireLegacyMutationJournal(original, mutationStamp(Set.of()), Set.of());
    }

    @Override
    public synchronized void retireLegacyMutationJournal(String original, Object expected, Set<String> bodies) {
        requireMutationStamp(expected, bodies);
        if (original == null || !original.equals(readLegacyMutationJournal())) {
            invalidateReads();
            throw new IllegalStateException("Original Resource Recovery Storage Changed");
        }
        try {
            writeDocument("payload", "", () -> requireMutationStamp(expected, bodies));
        } catch (IOException failure) {
            throw new IllegalStateException("Original Resource Recovery Storage Could Not Be Retired", failure);
        }
    }

    @Override
    public synchronized Object mutationStamp(Set<String> bodies) {
        if (bodies.size() > 256) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
        try {
            ensureDirectories();
            Path parent = path.getParent();
            ParentStamp anchor = parentStamp(parent);
            Stamp journal = mutationDocumentStamp(MUTATION_RECOVERY_KEY);
            Stamp legacy = mutationDocumentStamp("payload");
            List<BodyStamp> entries = new ArrayList<>(bodies.size());
            for (String body : bodies.stream().sorted().toList()) {
                if (!body.startsWith(MUTATION_BODY_PREFIX)) throw new IOException("Resource Recovery Storage Body Is Invalid");
                entries.add(new BodyStamp(body, mutationDocumentStamp(body)));
            }
            if (!anchor.equals(parentStamp(parent))) throw new IOException("Resource Recovery Storage Parent Changed");
            return new MutationStamp(path, anchor, journal, legacy, List.copyOf(entries));
        } catch (IOException | RuntimeException failure) {
            invalidateReads();
            throw new IllegalStateException("Resource Recovery Storage Could Not Be Observed", failure);
        }
    }

    private Stamp mutationDocumentStamp(String key) throws IOException {
        DurableDocument document = document(key);
        recover(document);
        if (!document.settled()) throw new IOException("Resource Recovery Storage Publication Is Unsettled");
        Stamp value = stamp(file(key));
        if (value != null && (value.changed() == null || value.bytes() > Math.multiplyExact(limit(key), 3))) {
            throw new IOException("Resource Recovery Storage Evidence Is Unavailable");
        }
        return value;
    }

    @Override
    public synchronized Object replaceMutationJournal(String value, Object expected, Set<String> observed, Set<String> retained) {
        if (!(expected instanceof MutationStamp before) || !observed.containsAll(retained)) {
            throw new IllegalStateException("Resource Recovery Storage Evidence Is Invalid");
        }
        try {
            writeDocument(MUTATION_RECOVERY_KEY, value, () -> requireMutationStamp(expected, observed));
            MutationStamp after = (MutationStamp) mutationStamp(observed);
            if (!before.source().equals(after.source()) || !before.parent().equals(after.parent())
                    || !Objects.equals(before.legacy(), after.legacy()) || !before.bodies().equals(after.bodies())) {
                throw new IOException("Resource Recovery Storage Changed During Replacement");
            }
            return new MutationStamp(after.source(), after.parent(), after.journal(), after.legacy(),
                after.bodies().stream().filter(body -> retained.contains(body.key())).toList());
        } catch (IOException | RuntimeException failure) {
            invalidateReads();
            throw new IllegalStateException("Resource Recovery Storage Could Not Be Replaced", failure);
        }
    }

    private static boolean trustworthy(ReadStamp value) {
        return value != null && value.trustworthy();
    }

    private static boolean sameParent(ReadStamp before, ReadStamp after) {
        return before.parent() != null && before.parent().equals(after.parent());
    }

    private static ReadStamp readStamp(Path target) throws IOException {
        Path parent = target.getParent();
        Stamp before = nativeStamp(parent, true);
        if (before != null && !parent.equals(parent.toRealPath())) throw new IOException("Resource Recovery Storage Parent Changed");
        Stamp file = stamp(target);
        Stamp after = nativeStamp(parent, true);
        if (!Objects.equals(before, after)) throw new IOException("Resource Recovery Storage Parent Changed");
        ParentStamp identity = after == null ? null : parentStamp(parent, after.key(), after.created(), after.modified(), after.owner());
        boolean trustworthy = after != null && after.changed() != null && (file == null || file.changed() != null);
        return new ReadStamp(file, identity, trustworthy);
    }

    private static ParentStamp parentStamp(Path parent) throws IOException {
        BasicFileAttributes attributes = NativeFileAttributes.read(parent);
        if (!attributes.isDirectory() || attributes.fileKey() == null || !parent.equals(parent.toRealPath())) {
            throw new IOException("Resource Recovery Storage Parent Changed");
        }
        return parentStamp(parent, attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(), owner(parent));
    }

    private static ParentStamp parentStamp(Path parent, Object key, FileTime created, FileTime modified, Object owner) {
        String identity = created.equals(modified) ? StorageDiagnostics.directoryIdentity(parent, key.toString(), created.toString(), null, null) : null;
        return new ParentStamp(key, identity == null ? created : identity, owner);
    }

    private static Object owner(Path target) throws IOException {
        if (SystemUtils.isWindows()) return NativeFileAttributes.windowsSecurity(target);
        if (target.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            Map<String, Object> attributes = Files.readAttributes(target, "unix:uid,gid,mode", LinkOption.NOFOLLOW_LINKS);
            return new Security(attributes.get("uid"), attributes.get("gid"), attributes.get("mode"));
        }
        if (target.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            PosixFileAttributes attributes = Files.readAttributes(target, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return new Security(attributes.owner(), attributes.group(), Set.copyOf(attributes.permissions()));
        }
        throw new IOException("Resource Recovery Storage Security Is Unavailable");
    }

    private static Stamp stamp(Path target) throws IOException {
        return nativeStamp(target, false);
    }

    private static Stamp nativeStamp(Path target, boolean directory) throws IOException {
        try {
            BasicFileAttributes value = NativeFileAttributes.read(target);
            if ((directory ? !value.isDirectory() : !value.isRegularFile()) || value.isSymbolicLink() || value.fileKey() == null) throw new IOException("Resource Recovery Storage Identity Is Invalid");
            if (!target.getParent().equals(target.getParent().toRealPath())) throw new IOException("Resource Recovery Storage Parent Changed");
            Object changed = NativeFileAttributes.changed(value);
            if (changed == null && target.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                changed = Files.getAttribute(target, "unix:ctime", LinkOption.NOFOLLOW_LINKS);
            }
            return new Stamp(value.fileKey(), value.size(), value.lastModifiedTime(), value.creationTime(), changed, owner(target));
        } catch (NoSuchFileException absent) {
            return null;
        }
    }

    @Override
    public synchronized void remove(String key) {
        try {
            DurableDocument document = document(key);
            if (file(key).equals(path) || !document.settled()) invalidateReads();
            document.remove();
            if (!document.settled()) invalidateReads();
        } catch (Exception ignored) {
            invalidateReads();
            if (MUTATION_RECOVERY_KEY.equals(key)) throw new IllegalStateException("Resource Recovery Storage Could Not Be Removed", ignored);
        }
    }

    @Override
    public synchronized void compactMutationBodies(Set<String> retained) {
        compactMutationBodies(retained, mutationStamp(retained), retained);
    }

    @Override
    public synchronized void compactMutationBodies(Set<String> retained, Object expected, Set<String> observed) {
        requireMutationStamp(expected, observed);
        Path parent = path.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            invalidateReads();
            return;
        }
        String prefix = path.getFileName() + ".";
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(parent, path.getFileName() + "." + MUTATION_BODY_PREFIX + "*")) {
            int scanned = 0;
            for (Path entry : entries) {
                if (++scanned > 512) break;
                String key = entry.getFileName().toString().substring(prefix.length());
                try {
                    if (key.endsWith(".tmp")) {
                        Path original = file(key.substring(0, key.length() - 4));
                        if (entry.equals(original.resolveSibling(original.getFileName() + ".tmp"))) {
                            DurableFiles.Intent removal = DurableFiles.remove(entry);
                            requireMutationStamp(expected, observed);
                            DurableFiles.publish(removal);
                            DurableFiles.cleanup(removal);
                        }
                    } else if (!retained.contains(key) && entry.equals(file(key))) {
                        DurableDocument document = document(key);
                        if (!document.settled()) invalidateReads();
                        document.remove(() -> requireMutationStamp(expected, observed));
                        if (!document.settled()) invalidateReads();
                    }
                } catch (Exception ignored) {
                    invalidateReads();
                }
            }
        } catch (Exception ignored) {
            invalidateReads();
        }
        requireMutationStamp(expected, observed);
    }

    @Override
    public <T> T readObject(String key, Class<T> type) {
        String json = read(key);
        if (json == null || json.isBlank() || type == null) return null;
        try {
            return GSON.fromJson(json, type);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @Override
    public void writeObject(String key, Object value) {
        write(key, value == null ? null : GSON.toJson(value));
    }
}
