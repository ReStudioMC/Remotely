package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.backend.UncertainFileEffect;
import restudio.rebase.content.ContentFileModels;
import restudio.rebase.content.ContentFileModels.Change;
import restudio.rebase.content.ContentFileModels.Kind;
import restudio.rebase.content.ContentFileModels.Query;
import restudio.rebase.content.ContentFileModels.QueryKind;
import restudio.rebase.content.ContentFileModels.Result;
import restudio.rebase.content.ContentFileModels.ResultRequest;
import restudio.rebase.content.ContentFileModels.View;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rescreen.platform.Async;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

final class BrowserDirectFiles implements RemoteFileSystemProvider {
    private static final int TEXT_LIMIT = ContentFileModels.INLINE_TEXT_BYTES;
    private final BrowserRemoteHosts.Workspace workspace;
    private final ClientServerView server;
    private final BrowserDirectTransfers transfers;

    BrowserDirectFiles(BrowserRemoteHosts.Workspace workspace, ClientServerView server, BrowserDirectTransfers transfers) {
        this.workspace = workspace;
        this.server = server;
        this.transfers = transfers;
    }

    @Override public Map<String, CapabilityDescriptor> capabilities() {
        return Map.of(CapabilityIds.FILES, operationCapability(CapabilityIds.FILES, List.of(), null),
                CapabilityIds.TRANSFER, operationCapability(CapabilityIds.TRANSFER, List.of(), null),
                CapabilityIds.UPLOAD, operationCapability(CapabilityIds.UPLOAD, List.of(), null),
                CapabilityIds.DOWNLOAD, operationCapability(CapabilityIds.DOWNLOAD, List.of(), null));
    }

    @Override public CapabilityDescriptor operationCapability(String operation, List<RemotePath> sources, RemotePath destination) {
        String id = operation == null || operation.isBlank() ? CapabilityIds.FILES : operation;
        boolean supported = switch (id) {
            case CapabilityIds.FILES -> workspace.allows("files.list");
            case CapabilityIds.COPY, CapabilityIds.MOVE, CapabilityIds.WRITE, CapabilityIds.CREATE_FILE,
                 CapabilityIds.DELETE, CapabilityIds.RENAME, CapabilityIds.CREATE_DIRECTORY -> workspace.allows("files.write");
            case CapabilityIds.TRANSFER -> workspace.allows("files.download") || workspace.allows("files.upload");
            case CapabilityIds.UPLOAD -> workspace.allows("files.upload");
            case CapabilityIds.DOWNLOAD -> workspace.allows("files.download");
            default -> false;
        };
        return supported ? CapabilityDescriptor.supported(id) : CapabilityDescriptor.unavailable(id, "Controller File Operation Is Unavailable");
    }

    @Override public boolean canTransferNative(List<RemotePath> sources, RemoteFileSystemProvider destination, RemotePath directory, boolean move) {
        return destination == this && operationCapability(move ? CapabilityIds.MOVE : CapabilityIds.COPY, sources, directory).available();
    }

    @Override public String getMetadata(String key) {
        return switch (key) {
            case "serverId" -> server.identifier;
            case "serverName" -> server.name;
            case "host" -> server.nodeName;
            case "homeDir" -> "/";
            default -> null;
        };
    }

    @Override public Async<List<FileEntry>> ls(RemotePath directory) {
        return Async.supply(() -> name(directory)).thenCompose(path -> {
            List<String> selected = List.of(path);
            return query(new Query(QueryKind.LIST, selected, 0, false)).thenCompose(first -> listPage(selected, first, new ArrayList<>()));
        });
    }

    private Async<List<FileEntry>> listPage(List<String> selected, View page, List<FileEntry> entries) {
        RemotePath directory = path(selected.getFirst());
        if (!page.selected().path().equals(selected.getFirst()) || !page.selected().directory()) return Async.failed(new IllegalStateException("The Selected Folder Changed"));
        for (ContentFileModels.Entry entry : page.entries()) {
            RemotePath child = path(entry.path());
            if (!entry.exists() || child.equals(directory) || !child.parent().equals(directory)) return Async.failed(new IllegalStateException("Controller Returned An Unexpected File"));
            entries.add(new FileEntry(child, entry.directory(), entry.bytes(), Instant.ofEpochMilli(Long.parseLong(entry.modified())).toString(), child.fileName()));
        }
        if (entries.size() > ContentFileModels.ENTRIES) return Async.failed(new IllegalStateException("Controller Folder Exceeded Its Limit"));
        if (page.next().isEmpty()) return Async.completed(List.copyOf(entries));
        if (Integer.parseInt(page.next()) != entries.size()) return Async.failed(new IllegalStateException("Controller Folder Page Changed"));
        return query(new Query(QueryKind.LIST, selected, 0, false, page.selection(), page.next())).thenCompose(next -> {
            if (!page.selection().equals(next.selection()) || next.entries().isEmpty()) return Async.failed(new IllegalStateException("The Controller File Selection Changed"));
            return listPage(selected, next, entries);
        });
    }

    @Override public Async<Boolean> exists(RemotePath path) {
        return query(QueryKind.STAT, path, 0).thenApply(result -> result.selected().exists());
    }

    @Override public Async<String> read(RemotePath path) {
        return query(QueryKind.TEXT, path, TEXT_LIMIT).thenApply(View::text);
    }

    @Override public boolean supportsBoundedRead() { return true; }

    @Override public Async<BoundedText> readBounded(RemotePath path, int maxBytes) {
        RemoteFileSystemProvider.requireReadLimit(maxBytes);
        return query(QueryKind.BOUNDED_TEXT, path, Math.min(maxBytes, TEXT_LIMIT)).thenApply(result -> new BoundedText(result.text(), result.truncated()));
    }

    ServerSettingsDocumentStore documents() {
        return new ServerSettingsDocumentStore() {
            private final Map<String, Document> observed = new LinkedHashMap<>();

            public Async<Document> read(String file) {
                RemotePath target = path(file);
                return exists(target).thenCompose(exists -> exists ? BrowserDirectFiles.this.read(target).thenApply(text -> new Document(true, text))
                        : Async.completed(new Document(false, ""))).thenApply(document -> {
                    observed.put(file, document);
                    return document;
                });
            }

            public Async<Void> write(String file, String content) {
                Document expected = observed.get(file);
                if (expected == null) return Async.failed(new IllegalStateException("Reload The Configuration Before Saving"));
                List<String> selected = List.of(name(path(file)));
                return query(new Query(QueryKind.STAT, selected, 0, false)).thenCompose(selection ->
                        submit(new Change(Kind.CONDITIONAL, selection.selection(), selected, null, content, expected.exists(), expected.content())))
                        .thenRun(() -> observed.put(file, new Document(true, content)));
            }

            public Async<List<Entry>> list(String directory) {
                return ls(path(directory)).thenApply(files -> files.stream().map(file -> new Entry(file.path.fileName(), file.isDirectory)).toList());
            }
        };
    }

    @Override public Async<Void> write(RemotePath path, String content) { return change(Kind.WRITE, List.of(path), null, content); }
    @Override public Async<Void> writeAtomic(RemotePath path, String content) { return write(path, content); }
    @Override public Async<Void> copy(List<RemotePath> paths, RemotePath destination) { return change(Kind.COPY, paths, destination, null); }
    @Override public Async<Void> move(List<RemotePath> paths, RemotePath destination) { return change(Kind.MOVE, paths, destination, null); }
    @Override public Async<Void> delete(List<RemotePath> paths) { return change(Kind.DELETE, paths, null, null); }
    @Override public Async<Void> rename(RemotePath oldPath, RemotePath newPath) { return change(Kind.RENAME, List.of(oldPath), newPath, null); }
    @Override public Async<Void> createFile(RemotePath path) { return change(Kind.CREATE_FILE, List.of(path), null, null); }
    @Override public Async<Void> createDirectory(RemotePath path) { return change(Kind.CREATE_DIRECTORY, List.of(path), null, null); }

    @Override public Async<Void> upload(List<TransferSource> sources, RemotePath destination) {
        return uploadTask(sources, destination).observe();
    }

    @Override public Async<Void> upload(List<TransferSource> sources, RemotePath destination, BiConsumer<Long, Long> progress) {
        return uploadTask(sources, destination, progress, () -> {}).observe();
    }

    @Override public TransferTask uploadTask(List<TransferSource> sources, RemotePath destination) {
        return uploadTask(sources, destination, null, () -> {});
    }

    @Override public TransferTask uploadTask(List<TransferSource> sources, RemotePath destination, BiConsumer<Long, Long> progress, Runnable current) {
        if (sources == null || sources.isEmpty()) {
            return new TransferTask(Async.failed(new IllegalArgumentException("Select Files To Upload")), () -> {});
        }
        Async<Void> operation = transfers.upload(sources, destination, progress, () -> {
            if (!workspace.currentTarget()) throw new Async.Cancellation();
            current.run();
        });
        operation.whenComplete((ignored, failure) -> sources.forEach(TransferSource::close));
        return new TransferTask(operation, operation::cancel);
    }

    @Override public Async<Void> download(List<RemotePath> sources, TransferSink destination) {
        return Async.failed(new UnsupportedOperationException("Use Download To Device To Receive The Controller Archive"));
    }

    @Override public DeviceDownloadCapability deviceDownloadCapability(List<RemotePath> sources) {
        CapabilityDescriptor availability = sources == null || sources.isEmpty() || sources.stream().anyMatch(path -> path == null || path.isRoot())
                ? CapabilityDescriptor.unavailable(CapabilityIds.DOWNLOAD, "Select Controller Files To Download")
                : operationCapability(CapabilityIds.DOWNLOAD, sources, null);
        return new DeviceDownloadCapability(availability, DeviceDownloadFeedback.NATIVE);
    }

    @Override public Async<DeviceDownloadResult> downloadToDevice(List<RemotePath> sources, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        return transfers.downloadToDevice(sources, progress, cancelled == null ? () -> false : cancelled)
                .thenApply(ignored -> DeviceDownloadResult.started());
    }

    private Async<View> query(QueryKind kind, RemotePath path, int bytes) {
        return Async.supply(() -> name(path)).thenCompose(selected -> query(new Query(kind, List.of(selected), bytes, false)).thenApply(result -> {
            if (!selected.equals(result.selected().path())) throw new IllegalStateException("The Selected Controller File Changed");
            return result;
        }));
    }

    private Async<View> query(Query query) { return workspace.content("files-query", query, Query.class, View.class); }

    private Async<Void> change(Kind kind, List<RemotePath> source, RemotePath destination, String text) {
        return Async.supply(() -> {
            List<String> paths = source.stream().map(BrowserDirectFiles::name).toList();
            String target = destination == null ? null : name(destination);
            LinkedHashSet<String> observed = new LinkedHashSet<>(paths);
            if (target != null) observed.add(target);
            return query(new Query(QueryKind.STAT, List.copyOf(observed), 0, false))
                    .thenCompose(selection -> submit(new Change(kind, selection.selection(), paths, target, text, false, null)));
        }).thenCompose(result -> result);
    }

    private Async<Void> submit(Change change) {
        ControllerRequest request = workspace.newRequest();
        String kind = "files-" + change.kind().name().toLowerCase(Locale.ROOT);
        Async<ControllerOperation> submit = workspace.contentTask("files-change", request, change, Change.class, ControllerOperation.class);
        return workspace.settle(request, ContentService.FEATURE, kind, submit, () ->
                workspace.content("files-result", new ResultRequest(request), ResultRequest.class, Result.class).thenApply(Result::operation))
                .exceptionallyCompose(failure -> Async.failed(failure instanceof ControllerOperations.Uncertain
                        ? new UncertainFileEffect(server.identifier, "File Change", "Direct Controller", failure) : failure))
                .thenApply(receipt -> {
                    if (receipt.state() != ControllerOperation.State.SUCCEEDED) throw new IllegalStateException("Controller File Change " + receipt.state().name());
                    return null;
                });
    }

    static String name(RemotePath path) {
        if (path == null) throw new IllegalArgumentException("Select A Controller File");
        if (path.equals(RemotePath.root()) || path.asString().equals(".")) return "";
        String value = path.asString();
        return ContentFileModels.name(value.startsWith("/") ? value.substring(1) : value);
    }

    private static RemotePath path(String name) { return RemotePath.of("/" + name); }
}
