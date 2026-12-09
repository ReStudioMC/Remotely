package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CapabilityCollaborationExecution;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerClient;
import restudio.rebase.controller.ControllerClients;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.content.ContentFileModels;
import restudio.rebase.content.ContentFilePager;
import restudio.rebase.content.ContentService;
import restudio.rebase.trash.ControllerTrashView;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.FileIndex;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemoteFileTransfer;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rescreen.platform.Async;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

public final class CollaborationFileSystem implements RemoteFileSystemProvider, AutoCloseable {
    private static final int MAX_ENTRIES = 8192;
    private static final int MAX_PAGES = 128;
    private static final int MAX_TEXT_BYTES = 8 * 1024 * 1024;
    private static final long MAX_TRANSFER_BYTES = 1024L * 1024 * 1024;
    private final CollaborationGuestTarget target;
    private final FileSpace space;
    private final List<RemotePath> roots;
    private final RemoteFileSystemProvider scopeView;
    private final DeviceDownloads deviceDownloads;
    private final int chunkBytes;
    private Map<String, CapabilityDescriptor> capabilities;
    private Map<String, CapabilityDescriptor> capabilitySource;
    private final Set<Async<?>> transfers = new LinkedHashSet<>();
    private volatile boolean closed;
    private ControllerTrashView trash;
    private final FileIndex index = new FileIndex() {
        @Override public boolean searchAvailable() { return true; }

        @Override public Async<Snapshot> snapshot(RemotePath root, int entries, int directories, boolean refresh) {
            return Async.supply(() -> admittedIndexRoot(root)).thenCompose(selected -> {
                ControllerBinding binding = target.controller().binding();
                String revision = target.controller().revision(ContentService.FEATURE);
                return ContentFilePager.snapshot(new ContentFileModels.IndexQuery(selected, entries, directories, refresh),
                        request -> readIndex(root, binding, revision, request), () -> currentIndex(root, binding, revision));
            });
        }

        @Override public Async<Snapshot> search(RemotePath root, String query, int limit) {
            return Async.supply(() -> admittedIndexRoot(root)).thenCompose(selected -> {
                ControllerBinding binding = target.controller().binding();
                String revision = target.controller().revision(ContentService.FEATURE);
                ContentFileModels.IndexQuery request = new ContentFileModels.IndexQuery(selected, limit, 2_048, false, "", "", query.strip());
                return readIndex(root, binding, revision, request).thenApply(value -> {
                    if (!request.query().equals(value.query()) || value.entries().size() > limit || !value.next().isEmpty() || !value.pages().isEmpty()) {
                        throw new IllegalStateException("Shared File Search Result Is Invalid");
                    }
                    return new Snapshot(value.entries().stream().map(entry -> new Entry(entry.path(), entry.directory())).toList(),
                            value.partial(), value.detail(), value.revision());
                });
            });
        }
    };

    @FunctionalInterface
    public interface DeviceDownloads {
        Async<DeviceDownloadResult> download(CollaborationFileSystem files, List<RemotePath> sources,
                                             BiConsumer<Long, Long> progress, BooleanSupplier cancelled);
    }

    public CollaborationFileSystem(CollaborationGuestTarget target) {
        this(target, null);
    }

    CollaborationFileSystem(CollaborationGuestTarget target, DeviceDownloads deviceDownloads) {
        this.target = Objects.requireNonNull(target);
        this.deviceDownloads = deviceDownloads;
        roots = target.authorization().scopes().stream().filter(scope -> scope.actions().contains("file.list")).map(scope -> RemotePath.of(scope.root())).distinct().toList();
        space = new FileSpace("COLLABORATION", target.accountId(), target.id(), target.authorization().participantId(), target.sessionId() + "/" + target.authorization().generation() + "/" + target.authorization().revision());
        chunkBytes = Math.max(1, Math.min(24 * 1024, (target.maxMessageBytes() - 768) / 4 * 3));
        scopeView = new Scopes();
    }

    @Override public synchronized Map<String, CapabilityDescriptor> capabilities() {
        var source = target.capabilities().actions();
        if (capabilitySource == source) return capabilities;
        Map<String, CapabilityDescriptor> result = new LinkedHashMap<>();
        result.put(CapabilityIds.FILES, descriptor(CapabilityIds.FILES, "file.list"));
        result.put(CapabilityIds.WRITE, descriptor(CapabilityIds.WRITE, "file.write"));
        result.put(CapabilityIds.CREATE_FILE, descriptor(CapabilityIds.CREATE_FILE, "file.create"));
        result.put(CapabilityIds.CREATE_DIRECTORY, descriptor(CapabilityIds.CREATE_DIRECTORY, "file.create"));
        result.put(CapabilityIds.DELETE, descriptor(CapabilityIds.DELETE, "file.delete"));
        result.put(CapabilityIds.MOVE, descriptor(CapabilityIds.MOVE, "file.move"));
        result.put(CapabilityIds.RENAME, descriptor(CapabilityIds.RENAME, "file.move"));
        result.put(CapabilityIds.COPY, descriptor(CapabilityIds.COPY, "file.list", "file.read", "file.create"));
        result.put(CapabilityIds.UPLOAD, descriptor(CapabilityIds.UPLOAD, "file.create"));
        result.put(CapabilityIds.DOWNLOAD, descriptor(CapabilityIds.DOWNLOAD, "file.read"));
        result.put(CapabilityIds.TRANSFER, descriptor(CapabilityIds.TRANSFER, "file.read"));
        result.put(CapabilityIds.TRASH, descriptor(CapabilityIds.TRASH, "content.trashList"));
        for (String id : List.of(CapabilityIds.COMPRESS, CapabilityIds.DECOMPRESS, CapabilityIds.TRASH_OPEN, CapabilityIds.CLIPBOARD, CapabilityIds.EXTERNAL_OPEN)) {
            result.put(id, CapabilityDescriptor.unavailable(id, "This File Action Is Unavailable In Collaboration"));
        }
        capabilities = Map.copyOf(result);
        capabilitySource = source;
        return capabilities;
    }

    private CapabilityDescriptor descriptor(String id, String... actions) {
        for (String action : actions) {
            CapabilityDescriptor value = target.capabilities().actions().get(action);
            if (!value.available()) return CapabilityDescriptor.unavailable(id, value.detail());
        }
        return CapabilityDescriptor.supported(id);
    }

    private synchronized ControllerTrashView trashView() {
        if (closed) throw new IllegalStateException("Shared Files Have Closed");
        if (trash == null) trash = new ControllerTrashView(new ControllerUiAccess() {
            @Override public ControllerTransport transport() { return target.contentTransport(); }
            @Override public ControllerClient client() { return ControllerClients.create(target.contentTransport()); }
            @Override public ControllerOperations operations() { return target.operations(); }
            @Override public ControllerBinding binding() { return target.controller().binding(); }
            @Override public ControllerOwner owner(String feature) { target.controller().revision(feature); return ControllerOwner.SERVICE; }
            @Override public String revision(String feature) { return target.controller().revision(feature); }
            @Override public AutoCloseable observe(Runnable changed) { return target.observeController(changed); }
            @Override public Async<Void> refresh() { target.controller().invalidate(); return target.controller().ready().thenApply(ignored -> null); }
        }, ContentService.FEATURE, RemotePath.root(), null);
        return trash;
    }
    @Override public Async<List<TrashEntry>> trash() { return trash("content.trashList", ControllerTrashView::trash); }
    @Override public Async<Void> deleteToTrash(List<RemotePath> paths) { return trash("content.trashRemove", view -> view.remove(paths)); }
    @Override public Async<Void> restoreTrash(List<String> ids) { return trash("content.trashRestore", view -> view.restoreTrash(ids)); }
    @Override public Async<Void> purgeTrash(List<String> ids) { return trash("content.trashPurge", view -> view.purgeTrash(ids)); }

    private <T> Async<T> trash(String action, Function<ControllerTrashView, Async<T>> task) {
        var capability = target.capabilities().action(action);
        if (!capability.available()) return Async.failed(new SecurityException(capability.detail()));
        return target.controller().ready().thenCompose(ignored -> task.apply(trashView()));
    }

    @Override public CapabilityDescriptor capability(String id) {
        if (id == null || id.isBlank()) return CapabilityDescriptor.unavailable("unknown", "File Action Is Missing");
        if (!target.active()) return CapabilityDescriptor.unavailable(id, "Collaboration Session Has Ended");
        CapabilityDescriptor value = capabilities().get(id);
        return value == null ? CapabilityDescriptor.unavailable(id, "This File Action Is Unavailable In Collaboration") : value;
    }
    @Override public DeviceDownloadCapability deviceDownloadCapability(List<RemotePath> sources) {
        CapabilityDescriptor availability = deviceDownloads == null
                ? CapabilityDescriptor.unavailable(CapabilityIds.DOWNLOAD, "This Connection Has No Device Download Destination")
                : sources == null || sources.isEmpty() || sources.stream().anyMatch(path -> path == null || path.isRoot())
                        ? CapabilityDescriptor.unavailable(CapabilityIds.DOWNLOAD, "Select Files To Download")
                        : operationCapability(CapabilityIds.DOWNLOAD, sources, null);
        return new DeviceDownloadCapability(availability, DeviceDownloadFeedback.APPLICATION);
    }

    @Override public Async<DeviceDownloadResult> downloadToDevice(List<RemotePath> sources, BiConsumer<Long, Long> progress,
                                                                  BooleanSupplier cancelled) {
        try {
            List<RemotePath> selected = bounded(sources);
            CapabilityDescriptor capability = deviceDownloadCapability(selected).availability();
            if (!capability.available()) return Async.failed(new UnsupportedOperationException(capability.detail()));
            return deviceDownloads.download(this, selected, progress, cancelled);
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }
    @Override public FileSpace fileSpace() { return space; }
    public List<RemotePath> roots() { return roots; }
    public RemoteFileSystemProvider scopeView() { return scopeView; }
    public RemotePath initialPath() { return roots.isEmpty() ? RemotePath.root() : roots.getFirst(); }
    @Override public FileIndex fileIndex() {
        String root = path(initialPath());
        if (closed || !target.active() || !within("file.list", root) || !within("file.read", root)
                || !target.controller().supports(ContentService.FEATURE)) return null;
        return target.controllerTransport().supportsRoute(ContentService.FEATURE, "files-index") ? index : null;
    }

    private String admittedIndexRoot(RemotePath root) {
        String selected = path(root);
        if (closed || !target.active() || !within("file.list", selected) || !within("file.read", selected)) {
            throw new SecurityException("File Is Outside Your Shared Scope");
        }
        return selected.substring(1);
    }

    private boolean currentIndex(RemotePath root, ControllerBinding binding, String revision) {
        admittedIndexRoot(root);
        return binding.equals(target.controller().binding()) && revision.equals(target.controller().revision(ContentService.FEATURE));
    }

    private Async<ContentFileModels.Index> readIndex(RemotePath root, ControllerBinding binding, String revision, ContentFileModels.IndexQuery request) {
        if (!currentIndex(root, binding, revision)) return Async.failed(new SecurityException("Shared File Index Changed"));
        ControllerRequest id = new ControllerRequest(binding.scope().requestNamespace(), UUID.randomUUID().toString());
        return target.content().fileIndex(new ControllerCall<>(id, binding, revision, request)).thenApply(value -> {
            if (!currentIndex(root, binding, revision) || value.entries().stream().anyMatch(entry -> !within("file.list", path(root.resolve(entry.path()))))) {
                throw new SecurityException("Shared File Index Changed");
            }
            return value;
        });
    }

    @Override public String getMetadata(String key) {
        return switch (key) {
            case "type" -> "COLLABORATION";
            case "serverName" -> target.name();
            case "serverId" -> target.id();
            case "virtualRoot" -> initialPath().asString();
            default -> null;
        };
    }
    @Override public String canonicalPath(String path) { return CollaborationWire.normalizePath(path); }
    @Override public DirectoryTarget resolveDirectory(FileEntry entry) { return entry != null && entry.isDirectory() ? new DirectoryTarget(this, entry.path()) : null; }
    @Override public CapabilityDescriptor operationCapability(String operation, List<RemotePath> sources, RemotePath destination) {
        operation = operation == null || operation.isBlank() ? CapabilityIds.FILES : operation;
        CapabilityDescriptor value = capability(operation);
        if (!value.available()) return value;
        if (CapabilityIds.TRASH.equals(operation)) return descriptor(operation, "content.trashRemove");
        String action = switch (operation) {
            case CapabilityIds.DELETE -> "file.delete";
            case CapabilityIds.MOVE, CapabilityIds.RENAME -> "file.move";
            case CapabilityIds.WRITE -> "file.write";
            case CapabilityIds.CREATE_FILE, CapabilityIds.CREATE_DIRECTORY, CapabilityIds.UPLOAD -> "file.create";
            case CapabilityIds.DOWNLOAD, CapabilityIds.COPY -> "file.read";
            default -> "file.list";
        };
        if (sources != null) for (RemotePath source : sources) if (!within(action, path(source))) return CapabilityDescriptor.unavailable(operation, "File Is Outside Your Shared Scope");
        if (destination != null && !within(List.of(CapabilityIds.FILES, CapabilityIds.MOVE, CapabilityIds.RENAME, CapabilityIds.WRITE).contains(operation) ? action : "file.create", path(destination))) return CapabilityDescriptor.unavailable(operation, "Destination Is Outside Your Shared Scope");
        return value;
    }

    private boolean within(String action, String path) {
        return target.authorization().scopes().stream().anyMatch(scope -> CollaborationWire.contains(scope, action, path));
    }

    @Override public Async<List<FileEntry>> ls(RemotePath path) {
        try { return page(path(path), "", new ArrayList<>(), new LinkedHashSet<>(), 0); }
        catch (Throwable failure) { return Async.failed(failure); }
    }

    private Async<List<FileEntry>> page(String directory, String cursor, List<FileEntry> entries, Set<String> cursors, int pages) {
        if (pages >= MAX_PAGES || !cursors.add(cursor)) return Async.failed(new IllegalStateException("Shared Folder Listing Exceeded Its Limit"));
        JsonObject arguments = new JsonObject();
        arguments.addProperty("cursor", cursor);
        return target.request("file.list", directory, arguments).thenCompose(value -> {
            JsonArray values = value.getAsJsonArray("entries");
            if (values == null || values.size() > CapabilityCollaborationExecution.MAX_FILE_PAGE_SIZE || entries.size() + values.size() > MAX_ENTRIES) throw new IllegalArgumentException("Shared Folder Listing Is Too Large");
            for (JsonElement element : values) {
                JsonObject entry = element.getAsJsonObject();
                String entryPath = CollaborationWire.normalizePath(text(entry, "path"));
                if (!RemotePath.of(entryPath).parent().equals(RemotePath.of(directory))) throw new IllegalArgumentException("Shared Folder Entry Is Invalid");
                entries.add(new FileEntry(RemotePath.of(entryPath), entry.get("directory").getAsBoolean(), text(entry, "size"), text(entry, "created"), text(entry, "name")));
            }
            String next = text(value, "cursor");
            if (next.length() > 1024) throw new IllegalArgumentException("Shared Folder Cursor Is Invalid");
            return next.isEmpty() ? Async.completed(List.copyOf(entries)) : page(directory, next, entries, cursors, pages + 1);
        });
    }

    @Override public boolean supportsBoundedRead() { return true; }
    @Override public Async<String> read(RemotePath path) {
        return readBounded(path, MAX_TEXT_BYTES).thenApply(value -> {
            if (value.truncated()) throw new IllegalStateException("Shared File Exceeds The Editor Size Limit");
            return value.text();
        });
    }
    @Override public Async<BoundedText> readBounded(RemotePath path, int maxBytes) {
        try {
            RemoteFileSystemProvider.requireReadLimit(maxBytes);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(maxBytes, chunkBytes));
            return track(() -> readText(path(path), 0, maxBytes, bytes));
        } catch (Throwable failure) { return Async.failed(failure); }
    }

    private Async<BoundedText> readText(String path, long start, int maxBytes, ByteArrayOutputStream bytes) {
        long[] offset = { start };
        return Async.repeat(() -> {
            int limit = Math.min(readLimit(path), maxBytes + 1 - bytes.size());
            return readChunk(path, offset[0], limit).thenApply(chunk -> {
                bytes.write(chunk.bytes(), 0, chunk.size());
                offset[0] += chunk.size();
                return chunk.last() || bytes.size() > maxBytes;
            });
        }, () -> BoundedText.prefix(bytes.toByteArray(), maxBytes));
    }

    private Async<TransferSource.Chunk> readChunk(String path, long offset, int maxBytes) {
        JsonObject arguments = new JsonObject();
        arguments.addProperty("offset", Long.toString(offset));
        arguments.addProperty("maxBytes", maxBytes);
        return target.request("file.read", path, arguments).thenApply(value -> {
            if (!Long.toString(offset).equals(text(value, "offset"))) throw new IllegalArgumentException("Shared File Offset Does Not Match");
            String content = text(value, "content");
            if (content.length() > (maxBytes + 2) / 3 * 4) throw new IllegalArgumentException("Shared File Chunk Is Too Large");
            byte[] bytes = Base64.getDecoder().decode(content);
            boolean last = value.get("finalChunk").getAsBoolean();
            if (bytes.length > maxBytes || bytes.length == 0 && !last) throw new IllegalArgumentException("Shared File Chunk Is Invalid");
            return new TransferSource.Chunk(bytes, last);
        });
    }

    public record Document(boolean exists, String text, String identity) { }

    public Async<Document> readDocument(RemotePath source) {
        return exists(source).thenCompose(exists -> exists ? readVersioned(path(source)) : Async.completed(new Document(false, "", "")));
    }

    private Async<Document> readVersioned(String semantic) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        String[] identity = { "" };
        long[] offset = { 0 };
        return track(() -> Async.repeat(() -> {
            JsonObject arguments = new JsonObject();
            arguments.addProperty("offset", Long.toString(offset[0]));
            arguments.addProperty("maxBytes", Math.min(chunkBytes, MAX_TEXT_BYTES + 1 - bytes.size()));
            arguments.addProperty("versioned", true);
            arguments.addProperty("expectedIdentity", identity[0]);
            return target.request("file.read", semantic, arguments).thenApply(value -> {
                String current = text(value, "identity");
                if (current.isEmpty() || !identity[0].isEmpty() && !identity[0].equals(current) || !Long.toString(offset[0]).equals(text(value, "offset"))) {
                    throw new IllegalStateException("Configuration File Changed While Reading");
                }
                identity[0] = current;
                byte[] part = Base64.getDecoder().decode(text(value, "content"));
                if (part.length > chunkBytes || (long) bytes.size() + part.length > MAX_TEXT_BYTES) throw new IllegalArgumentException("Configuration File Is Too Large");
                bytes.write(part, 0, part.length);
                offset[0] += part.length;
                boolean last = value.get("finalChunk").getAsBoolean();
                if (part.length == 0 && !last) throw new IllegalArgumentException("Configuration Read Did Not Advance");
                return last;
            });
        }, () -> {
            byte[] content = bytes.toByteArray();
            String text = new String(content, StandardCharsets.UTF_8);
            if (!Arrays.equals(content, text.getBytes(StandardCharsets.UTF_8))) throw new IllegalArgumentException("Configuration Is Not Valid UTF8");
            return new Document(true, text, identity[0]);
        }));
    }

    public Async<Void> writeDocument(RemotePath path, Document expected, String content) {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (!content.equals(new String(bytes, StandardCharsets.UTF_8))) return Async.failed(new IllegalArgumentException("Configuration Is Not Valid UTF8"));
        if (bytes.length > MAX_TEXT_BYTES) return Async.failed(new IllegalArgumentException("Configuration File Is Too Large"));
        return track(() -> writeBytes(expected.exists() ? "file.write" : "file.create", path(path), bytes, 0, 0, true, expected.identity()));
    }

    Async<Void> replaceBinary(RemotePath file, byte[] bytes) {
        String path = path(file);
        return exists(file).thenCompose(exists -> {
            if (!exists) return track(() -> writeBytes("file.create", path, bytes, 0, 0, true));
            JsonObject arguments = new JsonObject();
            arguments.addProperty("maxBytes", 1);
            arguments.addProperty("versioned", true);
            return target.request("file.read", path, arguments).thenCompose(value -> {
                String identity = text(value, "identity");
                if (identity.isEmpty()) return Async.failed(new IllegalStateException("File Identity Is Unavailable"));
                return track(() -> writeBytes("file.write", path, bytes, 0, 0, true, identity));
            });
        });
    }

    @Override public Async<TextFile> readEditorFile(RemotePath path) {
        if (!target.requiresVersionedSaves()) return RemoteFileSystemProvider.super.readEditorFile(path);
        return readVersioned(path(path)).thenApply(file -> new TextFile(file.text(), file.identity()));
    }

    @Override public Async<String> writeEditorFile(RemotePath path, String version, String content) {
        if (!target.requiresVersionedSaves()) return RemoteFileSystemProvider.super.writeEditorFile(path, version, content);
        try {
            String semantic = path(path);
            String action = version.isEmpty() ? "file.create" : "file.write";
            if (content.length() > chunkBytes) throw new IllegalArgumentException("File Exceeds The Atomic Save Limit");
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > chunkBytes || !content.equals(new String(bytes, StandardCharsets.UTF_8))) throw new IllegalArgumentException("File Exceeds The UTF8 Save Limit");
            JsonObject arguments = new JsonObject();
            arguments.addProperty("expectedIdentity", version);
            arguments.addProperty("versioned", true);
            arguments.addProperty("finalChunk", true);
            arguments.addProperty("content", Base64.getEncoder().encodeToString(bytes));
            return target.request(action, semantic, arguments).thenApply(value -> {
                String identity = text(value, "identity");
                if (identity.isEmpty() || !Integer.toString(bytes.length).equals(text(value, "offset"))) throw new IllegalStateException("File Save Could Not Be Confirmed");
                return identity;
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    @Override public Async<Void> write(RemotePath path, String content) {
        try {
            if (content.length() > MAX_TEXT_BYTES) throw new IllegalArgumentException("Shared File Exceeds The Editor Size Limit");
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_TEXT_BYTES) throw new IllegalArgumentException("Shared File Exceeds The Editor Size Limit");
            return track(() -> writeBytes("file.write", path(path), bytes, 0, 0, true));
        } catch (Throwable failure) { return Async.failed(failure); }
    }

    private Async<Void> writeBytes(String action, String path, byte[] bytes, int start, long initialOffset, boolean last) {
        return writeBytes(action, path, bytes, start, initialOffset, last, "");
    }

    private Async<Void> writeBytes(String action, String path, byte[] bytes, int start, long initialOffset, boolean last, String expectedIdentity) {
        return writeBytes(action, path, bytes, start, initialOffset, last, expectedIdentity, () -> { });
    }

    private Async<Void> writeBytes(String action, String path, byte[] bytes, int start, long initialOffset, boolean last,
                                   String expectedIdentity, Runnable current) {
        int[] index = { start };
        long[] offset = { initialOffset };
        return Async.repeat(() -> {
            current.run();
            JsonObject arguments = new JsonObject();
            arguments.addProperty("offset", Long.toString(offset[0]));
            if (offset[0] == 0 && !expectedIdentity.isEmpty()) arguments.addProperty("expectedIdentity", expectedIdentity);
            arguments.addProperty("content", "");
            arguments.addProperty("finalChunk", false);
            int budget = target.argumentBytes(action, path, arguments);
            int limit = Math.min(chunkBytes, budget / 4 * 3);
            if (limit < 1) return Async.failed(new IllegalArgumentException("Shared File Path Exceeds The Message Limit"));
            int end = Math.min(bytes.length, index[0] + limit);
            byte[] part = Arrays.copyOfRange(bytes, index[0], end);
            arguments.addProperty("content", Base64.getEncoder().encodeToString(part));
            arguments.addProperty("finalChunk", last && end == bytes.length);
            long next = Math.addExact(offset[0], part.length);
            return target.request(action, path, arguments).thenApply(value -> {
                if (!Long.toString(next).equals(text(value, "offset"))) throw new IllegalArgumentException("Shared File Write Offset Does Not Match");
                index[0] = end;
                offset[0] = next;
                return end == bytes.length;
            });
        }, () -> null);
    }

    @Override public Async<Void> upload(List<TransferSource> sources, RemotePath destination) {
        return upload(sources, destination, (done, total) -> { });
    }
    @Override public Async<Void> upload(List<TransferSource> sources, RemotePath destination, BiConsumer<Long, Long> progress) {
        return uploadTask(sources, destination, progress, () -> { }).observe();
    }

    @Override public TransferTask uploadTask(List<TransferSource> sources, RemotePath destination) {
        return uploadTask(sources, destination, null, () -> { });
    }

    @Override public TransferTask uploadTask(List<TransferSource> sources, RemotePath destination, BiConsumer<Long, Long> progress, Runnable current) {
        Async<Void> operation;
        try {
            List<TransferSource> selected = bounded(sources);
            operation = track(() -> sequence(selected, source -> {
                current.run();
                if (source.size() < -1 || source.size() > MAX_TRANSFER_BYTES) throw new IllegalArgumentException("Shared File Transfer Exceeds Its Size Limit");
                String name = source.name();
                if (name.isBlank() || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")) throw new IllegalArgumentException("Shared File Name Is Invalid");
                String path = path(destination.resolve(RemotePath.of(name)));
                return uploadChunk(source, path, progress, current);
            }));
            operation.whenComplete((ignored, failure) -> selected.forEach(source -> {
                if (failure == null) source.close();
                else source.abort();
            }));
        } catch (RuntimeException failure) { operation = Async.failed(failure); }
        return new TransferTask(operation, operation::cancel);
    }

    private Async<Void> uploadChunk(TransferSource source, String path, BiConsumer<Long, Long> progress, Runnable current) {
        long[] offset = { 0 };
        return Async.repeat(() -> source.next().thenCompose(chunk -> {
            long next = Math.addExact(offset[0], chunk.size());
            if (next > MAX_TRANSFER_BYTES || source.size() >= 0 && (next > source.size() || chunk.last() && next != source.size()) || chunk.size() == 0 && !chunk.last()) throw new IllegalArgumentException("Shared Transfer Source Is Invalid");
            if (!target.active()) return Async.failed(new IllegalStateException("Collaboration Session Has Ended"));
            return writeBytes("file.create", path, chunk.bytes(), 0, offset[0], chunk.last(), "", current).thenApply(ignored -> {
                offset[0] = next;
                if (progress != null) progress.accept(next, source.size());
                return chunk.last();
            });
        }), () -> null);
    }

    @Override public Async<Void> download(List<RemotePath> sources, TransferSink destination) {
        return download(sources, destination, (done, total) -> { }, () -> false);
    }
    @Override public Async<Void> download(List<RemotePath> sources, TransferSink destination, BiConsumer<Long, Long> progress) {
        return download(sources, destination, progress, () -> false);
    }
    @Override public Async<Void> download(List<RemotePath> sources, TransferSink destination, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        try {
            if (sources.size() != 1) throw new IllegalArgumentException("Download One Shared File At A Time");
            RemotePath source = sources.getFirst();
            CapabilityDescriptor capability = operationCapability(CapabilityIds.DOWNLOAD, sources, null);
            if (!capability.available()) return Async.failed(new SecurityException(capability.detail()));
            return track(() -> RemoteFileTransfer.stream(fileSource(source, progress), destination, () -> {
                if (!target.active() || cancelled != null && cancelled.getAsBoolean()) throw new Async.Cancellation();
            }).observe());
        } catch (Throwable failure) { return Async.failed(failure); }
    }

    @Override public TransferTask downloadTask(List<RemotePath> sources, TransferSink destination) {
        Async<Void> operation = download(sources, destination);
        return new TransferTask(operation, operation::cancel);
    }

    private TransferSource fileSource(RemotePath source, BiConsumer<Long, Long> progress) {
        String path = path(source);
        int limit = readLimit(path);
        return new TransferSource() {
            private long offset;
            private volatile Async<Chunk> pending;
            @Override public String name() { return source.fileName(); }
            @Override public long size() { return -1; }
            @Override public Async<Chunk> next() {
                Async<Chunk> request = readChunk(path, offset, limit).thenApply(chunk -> {
                    offset = Math.addExact(offset, chunk.size());
                    if (offset > MAX_TRANSFER_BYTES) throw new IllegalArgumentException("Shared File Transfer Exceeds Its Size Limit");
                    if (progress != null) progress.accept(offset, -1L);
                    return chunk;
                });
                pending = request;
                return request;
            }
            @Override public Async<Void> abort() {
                Async<Chunk> request = pending;
                if (request != null) request.cancel();
                return Async.completed(null);
            }
        };
    }

    private int readLimit(String path) {
        JsonObject result = new JsonObject();
        result.addProperty("offset", Long.toString(MAX_TRANSFER_BYTES));
        result.addProperty("content", "");
        result.addProperty("finalChunk", false);
        int limit = Math.min(chunkBytes, target.argumentBytes("file.read", path, result) / 4 * 3);
        if (limit < 1) throw new IllegalArgumentException("Shared File Path Exceeds The Message Limit");
        return limit;
    }

    @Override
    public boolean canTransferNative(List<RemotePath> sources, RemoteFileSystemProvider destination, RemotePath directory, boolean move) {
        return destination == this && operationCapability(move ? CapabilityIds.MOVE : CapabilityIds.COPY, sources, directory).available();
    }

    @Override public Async<Void> copy(List<RemotePath> sources, RemotePath destination) {
        try {
            int[] remaining = { MAX_ENTRIES };
            return track(() -> sequence(bounded(sources), source -> copyEntry(source, destination.resolve(RemotePath.of(source.fileName())), 0, remaining)));
        } catch (Throwable failure) { return Async.failed(failure); }
    }

    private Async<Void> copyEntry(RemotePath source, RemotePath destination, int depth, int[] remaining) {
        if (depth > 64 || --remaining[0] < 0 || path(destination).equals(path(source)) || path(destination).startsWith(path(source) + "/")) return Async.failed(new IllegalArgumentException("Shared File Copy Exceeds Its Limit"));
        return ls(source.parent()).thenCompose(entries -> {
            FileEntry entry = entries.stream().filter(value -> value.path().equals(source)).findFirst().orElseThrow(() -> new IllegalStateException("Shared File Is Unavailable"));
            if (entry.isDirectory()) return createDirectory(destination).thenCompose(ignored -> ls(source)).thenCompose(children -> sequence(children, child -> copyEntry(child.path(), destination.resolve(RemotePath.of(child.path().fileName())), depth + 1, remaining)));
            return uploadChunk(fileSource(source, null), path(destination), null, () -> { });
        });
    }

    @Override public Async<Void> move(List<RemotePath> sources, RemotePath destination) {
        try { return sequence(bounded(sources), source -> rename(source, destination.resolve(RemotePath.of(source.fileName())))); }
        catch (Throwable failure) { return Async.failed(failure); }
    }
    @Override public Async<Void> delete(List<RemotePath> paths) {
        try { return sequence(bounded(paths), path -> target.request("file.delete", path(path), new JsonObject()).thenApply(ignored -> null)); }
        catch (Throwable failure) { return Async.failed(failure); }
    }
    @Override public Async<Void> rename(RemotePath oldPath, RemotePath newPath) {
        try {
            JsonObject arguments = new JsonObject();
            arguments.addProperty("to", path(newPath));
            return target.request("file.move", path(oldPath), arguments).thenApply(ignored -> null);
        } catch (Throwable failure) { return Async.failed(failure); }
    }
    @Override public Async<Void> createFile(RemotePath path) { return create(path, false); }
    @Override public Async<Void> createDirectory(RemotePath path) { return create(path, true); }
    private Async<Void> create(RemotePath path, boolean directory) {
        try {
            JsonObject arguments = new JsonObject();
            arguments.addProperty("directory", directory);
            arguments.addProperty("offset", "0");
            arguments.addProperty("content", "");
            arguments.addProperty("finalChunk", true);
            return target.request("file.create", path(path), arguments).thenApply(ignored -> null);
        } catch (Throwable failure) { return Async.failed(failure); }
    }
    @Override public Async<Boolean> exists(RemotePath path) {
        try {
            if (path.isRoot()) return ls(path).thenApply(ignored -> true);
            RemotePath parent = path.parent();
            return ls(parent).thenApply(entries -> entries.stream().anyMatch(entry -> entry.path().equals(path)))
                    .exceptionallyCompose(failure -> parent.isRoot() || !within("file.list", parent.asString()) ? Async.failed(failure)
                            : exists(parent).thenCompose(present -> present ? Async.failed(failure) : Async.completed(false)));
        } catch (Throwable failure) { return Async.failed(failure); }
    }
    @Override public Async<Void> setExecutable(RemotePath path) { return Async.failed(new UnsupportedOperationException("Changing File Execution Is Unavailable In Collaboration")); }
    private final class Scopes implements RemoteFileSystemProvider {
        private final Map<RemotePath, RemotePath> targets;
        private final List<FileEntry> entries;
        private final FileSpace identity;
        private Map<String, CapabilityDescriptor> available;
        private final Map<String, CapabilityDescriptor> ended;

        private Scopes() {
            Map<RemotePath, RemotePath> accepted = new LinkedHashMap<>();
            List<FileEntry> rows = new ArrayList<>();
            for (RemotePath root : roots) {
                String key = Base64.getUrlEncoder().withoutPadding().encodeToString(root.asString().getBytes(StandardCharsets.UTF_8));
                RemotePath entry = RemotePath.root().resolve("scope-" + key);
                accepted.put(entry, root);
                rows.add(new FileEntry(entry, true, "", "", root.isRoot() ? "Server Files" : root.asString()));
            }
            targets = Map.copyOf(accepted);
            entries = List.copyOf(rows);
            identity = new FileSpace("COLLABORATION_SCOPES", space.authority(), space.resource(), space.principal(), space.root());
            var source = CollaborationFileSystem.this.capabilities();
            Map<String, CapabilityDescriptor> actions = new LinkedHashMap<>();
            for (String id : source.keySet()) actions.put(id, CapabilityDescriptor.unavailable(id, "Open A Shared Folder First"));
            CapabilityDescriptor files = source.get(CapabilityIds.FILES);
            actions.put(CapabilityIds.FILES, entries.isEmpty() ? CapabilityDescriptor.unavailable(CapabilityIds.FILES, "No Shared Folders Are Available") : files);
            available = Map.copyOf(actions);
            Map<String, CapabilityDescriptor> expired = new LinkedHashMap<>();
            actions.keySet().forEach(id -> expired.put(id, CapabilityDescriptor.unavailable(id, "Collaboration Session Has Ended")));
            ended = Map.copyOf(expired);
        }

        @Override public synchronized Map<String, CapabilityDescriptor> capabilities() {
            if (closed || !target.active()) return ended;
            if (!entries.isEmpty()) {
                CapabilityDescriptor files = CollaborationFileSystem.this.capability(CapabilityIds.FILES);
                if (!files.equals(available.get(CapabilityIds.FILES))) {
                    Map<String, CapabilityDescriptor> current = new LinkedHashMap<>(available);
                    current.put(CapabilityIds.FILES, files);
                    available = Map.copyOf(current);
                }
            }
            return available;
        }
        @Override public FileSpace fileSpace() { return identity; }
        @Override public String getMetadata(String key) {
            return switch (key) {
                case "type" -> "COLLABORATION_SCOPES";
                case "serverName" -> target.name();
                case "serverId" -> target.id();
                case "virtualRoot" -> "/";
                default -> null;
            };
        }
        @Override public Async<List<FileEntry>> ls(RemotePath path) {
            CapabilityDescriptor files = capability(CapabilityIds.FILES);
            if (!files.available()) return Async.failed(new UnsupportedOperationException(files.detail()));
            if (path != null && !RemotePath.root().equals(path)) return unavailable();
            return Async.completed(entries.stream().map(entry -> new FileEntry(entry.path(), true, "", "", entry.displayName())).toList());
        }
        @Override public DirectoryTarget resolveDirectory(FileEntry entry) {
            if (entry == null || !entry.isDirectory() || !capability(CapabilityIds.FILES).available()) return null;
            RemotePath root = targets.get(entry.path());
            return root == null ? null : new DirectoryTarget(CollaborationFileSystem.this, root);
        }
        @Override public CapabilityDescriptor operationCapability(String operation, List<RemotePath> sources, RemotePath destination) {
            String id = operation == null || operation.isBlank() ? CapabilityIds.FILES : operation;
            return CapabilityIds.FILES.equals(id) || "files.list".equals(id) ? capability(CapabilityIds.FILES)
                    : CapabilityDescriptor.unavailable(id, closed || !target.active() ? "Collaboration Session Has Ended" : "Open A Shared Folder First");
        }
        @Override public Async<Boolean> exists(RemotePath path) {
            if (closed || !target.active()) return Async.failed(new IllegalStateException("Collaboration Session Has Ended"));
            return Async.completed(path != null && (RemotePath.root().equals(path) || targets.containsKey(path)));
        }
        @Override public Async<Void> copy(List<RemotePath> sources, RemotePath destination) { return unavailable(); }
        @Override public Async<Void> move(List<RemotePath> sources, RemotePath destination) { return unavailable(); }
        @Override public Async<Void> delete(List<RemotePath> paths) { return unavailable(); }
        @Override public Async<String> read(RemotePath path) { return unavailable(); }
        @Override public Async<Void> write(RemotePath path, String content) { return unavailable(); }
        @Override public Async<Void> upload(List<TransferSource> sources, RemotePath destination) { return unavailable(); }
        @Override public Async<Void> download(List<RemotePath> sources, TransferSink destination) { return unavailable(); }
        @Override public Async<Void> rename(RemotePath oldPath, RemotePath newPath) { return unavailable(); }
        @Override public Async<Void> createFile(RemotePath path) { return unavailable(); }
        @Override public Async<Void> createDirectory(RemotePath path) { return unavailable(); }
        @Override public Async<Void> setExecutable(RemotePath path) { return unavailable(); }
        private <T> Async<T> unavailable() {
            return Async.failed(new UnsupportedOperationException(closed || !target.active() ? "Collaboration Session Has Ended" : "Open A Shared Folder First"));
        }
    }

    private <T> Async<T> track(Supplier<Async<T>> start) {
        Async<T> result = Async.pending();
        if (!target.active()) return Async.failed(new IllegalStateException("Collaboration Session Has Ended"));
        synchronized (transfers) {
            if (closed || transfers.size() >= 16) return Async.failed(new IllegalStateException("Shared File Transfers Are Full Or Closed"));
            transfers.add(result);
        }
        result.whenComplete((ignored, failure) -> { synchronized (transfers) { transfers.remove(result); } });
        try {
            if (result.isDone()) return result;
            Async<T> operation = start.get();
            result.onCancel(operation::cancel);
            operation.whenComplete((value, failure) -> {
                if (failure != null) result.fail(failure);
                else if (!target.active()) result.fail(new IllegalStateException("Collaboration Session Has Ended"));
                else result.complete(value);
            });
        } catch (Throwable failure) { result.fail(failure); }
        return result;
    }

    @Override public void close() {
        synchronized (this) { if (trash != null) { trash.close(); trash = null; } }
        List<Async<?>> operations;
        synchronized (transfers) { closed = true; operations = List.copyOf(transfers); transfers.clear(); }
        operations.forEach(Async::cancel);
    }

    private static String path(RemotePath path) { return CollaborationWire.normalizePath(Objects.requireNonNull(path).asString()); }
    private static String text(JsonObject value, String key) { return value.has(key) && !value.get(key).isJsonNull() ? value.get(key).getAsString() : ""; }
    private static <T> List<T> bounded(List<T> values) {
        if (values == null || values.isEmpty() || values.size() > 256) throw new IllegalArgumentException("Select Between 1 And 256 Shared Files");
        return List.copyOf(values);
    }
    private static <T> Async<Void> sequence(List<T> values, Function<T, Async<Void>> operation) {
        Async<Void> result = Async.completed(null);
        for (T value : values) result = result.thenCompose(ignored -> operation.apply(value));
        return result;
    }
}
