package redxax.oxy.remotely.hosted;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.restudio.api.AsyncReStudioApiClient;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.HostActionHandler;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class ApiFiles implements RemoteFileSystemProvider {
    private final RemotelyServerApi api;
    private final AsyncReStudioApiClient studio;
    private final ServerUiCapabilityProvider capabilities;
    private final ServerModels.ClientServerView server;
    private final String serverId;
    private final BooleanSupplier current;
    private final HostActionHandler host;

    public ApiFiles(RemotelyServerApi api, AsyncReStudioApiClient studio, ServerUiCapabilityProvider capabilities,
                    ServerModels.ClientServerView server, BooleanSupplier current, HostActionHandler host) {
        this.api = Objects.requireNonNull(api);
        this.studio = Objects.requireNonNull(studio);
        this.capabilities = Objects.requireNonNull(capabilities);
        this.server = Objects.requireNonNull(server);
        serverId = capabilities.serverId(server);
        this.current = Objects.requireNonNull(current);
        this.host = Objects.requireNonNull(host);
    }

    private CapabilityDescriptor available(String id, String action) {
        if (!current.getAsBoolean()) return CapabilityDescriptor.unavailable(id, "The Server Account Changed");
        ServerUiCapabilityProvider.Availability value = capabilities.availability(server, action);
        return value.available() ? CapabilityDescriptor.supported(id) : CapabilityDescriptor.unavailable(id, value.reason());
    }

    @Override
    public Map<String, CapabilityDescriptor> capabilities() {
        return Map.ofEntries(
                Map.entry(CapabilityIds.FILES, available(CapabilityIds.FILES, "files.list")),
                Map.entry(CapabilityIds.WRITE, available(CapabilityIds.WRITE, "files.write")),
                Map.entry(CapabilityIds.COPY, available(CapabilityIds.COPY, "files.copy")),
                Map.entry(CapabilityIds.MOVE, available(CapabilityIds.MOVE, "files.rename")),
                Map.entry(CapabilityIds.DELETE, available(CapabilityIds.DELETE, "files.delete")),
                Map.entry(CapabilityIds.RENAME, available(CapabilityIds.RENAME, "files.rename")),
                Map.entry(CapabilityIds.CREATE_FILE, available(CapabilityIds.CREATE_FILE, "files.write")),
                Map.entry(CapabilityIds.CREATE_DIRECTORY, available(CapabilityIds.CREATE_DIRECTORY, "files.create-folder")),
                Map.entry(CapabilityIds.COMPRESS, available(CapabilityIds.COMPRESS, "files.compress")),
                Map.entry(CapabilityIds.DECOMPRESS, available(CapabilityIds.DECOMPRESS, "files.decompress")),
                Map.entry(CapabilityIds.DOWNLOAD, available(CapabilityIds.DOWNLOAD, "files.download")),
                Map.entry(CapabilityIds.UPLOAD, CapabilityDescriptor.unavailable(CapabilityIds.UPLOAD, "Native File Upload Is Unavailable")),
                Map.entry(CapabilityIds.TRANSFER, available(CapabilityIds.TRANSFER, "files.download")),
                Map.entry(CapabilityIds.EXTERNAL_OPEN, available(CapabilityIds.EXTERNAL_OPEN, "files.download")));
    }

    @Override
    public CapabilityDescriptor operationCapability(String operation, List<RemotePath> sources, RemotePath destination) {
        String id = operation == null || operation.isBlank() ? CapabilityIds.FILES : operation;
        CapabilityDescriptor result = capability(id);
        if (result != null && !result.available()) return result;
        if (CapabilityIds.COPY.equals(id) && destination != null && sources != null
                && sources.stream().anyMatch(source -> source != null && !source.parent().equals(destination))) {
            return CapabilityDescriptor.unavailable(id, "Copying A Remote File To Another Folder Is Unavailable");
        }
        return result == null ? available(id, id) : result;
    }

    private <T> Async<T> operation(String action, Supplier<Async<T>> request) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        ServerUiCapabilityProvider.Availability value = capabilities.availability(server, action);
        if (!value.available()) return Async.failed(new IllegalStateException(value.reason()));
        try {
            return request.get().thenApply(result -> {
                if (!current.getAsBoolean()) throw new Async.Cancellation();
                return result;
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private static String path(RemotePath path) {
        String value = path == null || path.isRoot() ? "/" : path.asString();
        if (!value.startsWith("/")) value = "/" + value;
        if (value.indexOf('\0') >= 0 || value.contains("\\") || value.startsWith("/../") || value.equals("/..")) {
            throw new IllegalArgumentException("Server File Path Is Invalid");
        }
        return value;
    }

    private static String relative(RemotePath path) {
        String value = path(path);
        if (value.equals("/")) throw new IllegalArgumentException("Select A Server File Or Folder");
        return value.substring(1);
    }

    @Override
    public Async<List<FileEntry>> ls(RemotePath directory) {
        return operation("files.list", () -> api.listFiles(serverId, path(directory)).thenApply(values -> values.stream().map(value ->
                new FileEntry(RemotePath.of(path(directory)).resolve(value.name), !value.isFile,
                        value.isFile ? String.valueOf(value.size) : "-", value.modifiedAt, value.name,
                        Map.of("mimetype", value.mimetype == null ? "" : value.mimetype))).toList()));
    }

    @Override
    public boolean canTransferNative(List<RemotePath> sources, RemoteFileSystemProvider destination, RemotePath directory, boolean move) {
        return destination == this && operationCapability(move ? CapabilityIds.MOVE : CapabilityIds.COPY, sources, directory).available();
    }

    @Override
    public Async<Void> copy(List<RemotePath> sources, RemotePath destination) {
        if (sources == null || sources.isEmpty()) return Async.completed(null);
        if (destination == null || sources.stream().anyMatch(source -> source == null || source.isRoot() || !source.parent().equals(destination))) {
            return Async.failed(new UnsupportedOperationException("Copying A Remote File To Another Folder Is Unavailable"));
        }
        Async<Void> result = Async.completed(null);
        for (RemotePath source : sources) result = result.thenCompose(ignored -> operation("files.copy", () -> api.copyFile(serverId, path(source))));
        return result;
    }

    @Override
    public Async<Void> move(List<RemotePath> sources, RemotePath destination) {
        if (sources == null || sources.isEmpty()) return Async.completed(null);
        return operation("files.rename", () -> api.renameFiles(serverId, "/", sources.stream().map(source -> {
            ServerModels.PteroFileRenameItem item = new ServerModels.PteroFileRenameItem();
            item.from = relative(source);
            item.to = relative(destination.resolve(source.fileName()));
            return item;
        }).toList()));
    }

    @Override public Async<Void> delete(List<RemotePath> paths) { return operation("files.delete", () -> api.deleteFiles(serverId, "/", paths.stream().map(ApiFiles::relative).toList())); }
    @Override public Async<String> read(RemotePath path) { return operation("files.read", () -> api.getFileContent(serverId, path(path))); }
    @Override public Async<Void> write(RemotePath path, String content) { return operation("files.write", () -> api.writeFile(serverId, path(path), content)); }
    @Override public Async<Void> createFile(RemotePath path) { return write(path, ""); }
    @Override public Async<Void> createDirectory(RemotePath path) { return operation("files.create-folder", () -> api.createFolder(serverId, path(path.parent()), path.fileName())); }

    @Override
    public Async<Void> upload(List<TransferSource> sources, RemotePath destination) {
        return Async.failed(new UnsupportedOperationException("Native File Upload Is Unavailable"));
    }

    @Override
    public Async<Void> download(List<RemotePath> sources, TransferSink destination) {
        if (sources == null || sources.size() != 1 || sources.getFirst() == null || sources.getFirst().isRoot()) {
            return Async.failed(new IllegalArgumentException("Select One Server File To Download"));
        }
        return operation("files.download", () -> studio.getFileDownloadUrl(serverId, path(sources.getFirst()))
                .thenCompose(url -> studio.downloadTo(url, destination)));
    }

    @Override
    public Async<Void> rename(RemotePath oldPath, RemotePath newPath) {
        return operation("files.rename", () -> {
            ServerModels.PteroFileRenameItem item = new ServerModels.PteroFileRenameItem();
            item.from = relative(oldPath);
            item.to = relative(newPath);
            return api.renameFiles(serverId, "/", List.of(item));
        });
    }

    @Override
    public Async<Boolean> exists(RemotePath path) {
        if (path.isRoot()) return Async.completed(current.getAsBoolean());
        return ls(path.parent()).thenApply(values -> values.stream().anyMatch(value -> value.path().fileName().equals(path.fileName())));
    }

    @Override
    public Async<RemotePath> createArchive(List<RemotePath> paths) {
        RemotePath directory;
        try { directory = RemoteFileSystemProvider.archiveDirectory(paths); }
        catch (RuntimeException failure) { return Async.failed(failure); }
        return operation("files.compress", () -> api.createFileArchive(serverId, path(directory), paths.stream().map(RemotePath::fileName).toList())
                .thenApply(name -> RemoteFileSystemProvider.archivePath(directory, name)));
    }

    @Override public Async<Void> compress(List<RemotePath> paths) { return createArchive(paths).thenApply(ignored -> null); }
    @Override public Async<Void> decompress(RemotePath path) { return operation("files.decompress", () -> api.decompressFile(serverId, path(path.parent()), path.fileName())); }

    @Override
    public Async<Void> openExternally(RemotePath path, boolean directory) {
        if (directory) return Async.failed(new UnsupportedOperationException("Remote Folders Open Inside Remotely"));
        return operation("files.download", () -> studio.getFileDownloadUrl(serverId, path(path)).thenCompose(url -> host.openBrowserAsync(url))
                .thenApply(opened -> {
                    if (!opened) throw new IllegalStateException("The File Could Not Be Opened");
                    return null;
                }));
    }

    @Override
    public String getMetadata(String key) {
        return switch (key) {
            case "type" -> "RESTUDIO";
            case "serverName" -> server.name;
            case "virtualRoot" -> "/";
            case "serverId" -> serverId;
            default -> null;
        };
    }
}
