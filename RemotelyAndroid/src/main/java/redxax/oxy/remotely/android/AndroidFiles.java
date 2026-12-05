package redxax.oxy.remotely.android;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.content.ContentFileModels;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class AndroidFiles implements FileExplorerProviders.EditorResolver, AutoCloseable {
    private final FileExplorerProviders.EditorResolver previous;
    private final Object previousOwner;
    private final FileExplorerProviders.TransferSourceResolver previousTransfers;
    private final Object previousTransfersOwner;
    private volatile boolean closed;

    AndroidFiles(ContentResolver resolver, Supplier<Async<List<Uri>>> picker, Consumer<Runnable> dispatch) {
        FileExplorerProviders.Snapshot snapshot = FileExplorerProviders.snapshot();
        previous = snapshot.editorResolver();
        previousOwner = snapshot.owners().editorResolver();
        previousTransfers = snapshot.transferSourceResolver();
        previousTransfersOwner = snapshot.owners().transferSourceResolver();
        FileExplorerProviders.installEditorResolver(this, this);
        FileExplorerProviders.installTransferSourceResolver(this, new FileExplorerProviders.TransferSourceResolver() {
            public TransferSource resolve(Object value) { return previousTransfers.resolve(value); }
            public boolean pickerAvailable() { return !closed; }
            public void pick(Consumer<List<TransferSource>> callback) {
                if (closed) { callback.accept(List.of()); return; }
                picker.get().thenCompose(uris -> Async.supplyAsync(() -> uris.stream().<TransferSource>map(uri -> new Document(resolver, uri)).toList()))
                        .whenComplete((sources, failure) -> dispatch.accept(() -> {
                            if (closed) return;
                            if (failure != null) Notification.error("Could Not Open Selected Files", failure);
                            callback.accept(failure == null ? sources : List.of());
                        }));
            }
        });
    }

    @Override
    public Async<Boolean> canOpen(RemoteFileSystemProvider provider, RemotePath path) {
        return closed ? Async.completed(false) : FileEditorScreen.canOpen(provider, path);
    }

    @Override
    public boolean open(Screen parent, Object context, RemoteFileSystemProvider provider, RemotePath workspaceRoot,
                        RemotePath initialFile, RemotePath configDir) {
        return open(parent, context, provider, workspaceRoot, initialFile, configDir, 0, () -> true, false).opened();
    }

    @Override
    public boolean open(Screen parent, Object context, RemoteFileSystemProvider provider, RemotePath workspaceRoot,
                        RemotePath initialFile, RemotePath configDir, BooleanSupplier current) {
        return open(parent, context, provider, workspaceRoot, initialFile, configDir, 0, current, false).opened();
    }

    @Override
    public boolean open(Screen parent, Object context, RemoteFileSystemProvider provider, RemotePath workspaceRoot,
                        RemotePath initialFile, RemotePath configDir, int line) {
        return initialFile != null && open(parent, context, provider, workspaceRoot, initialFile, configDir, line, () -> true, false).opened();
    }

    @Override
    public boolean openWorkspace(Screen parent, Object context, RemoteFileSystemProvider provider, RemotePath workspaceRoot,
                                 RemotePath configDir) {
        return workspaceRoot != null && open(parent, context, provider, workspaceRoot, null, configDir, 0, () -> true, false).opened();
    }

    @Override
    public FileExplorerProviders.EditorOpen openTracked(Screen parent, Object context, RemoteFileSystemProvider provider, RemotePath workspaceRoot,
                                                       RemotePath initialFile, RemotePath configDir, BooleanSupplier current) {
        return open(parent, context, provider, workspaceRoot, initialFile, configDir, 0, current, true);
    }

    private FileExplorerProviders.EditorOpen open(Screen parent, Object context, RemoteFileSystemProvider provider, RemotePath workspaceRoot,
                                                 RemotePath initialFile, RemotePath configDir, int line, BooleanSupplier current, boolean quiet) {
        BooleanSupplier admitted = () -> !closed && FileExplorerProviders.editorResolverOwner() == this
                && current != null && current.getAsBoolean();
        if (!admitted.getAsBoolean()) return FileExplorerProviders.EditorOpen.REJECTED;
        FileEditorScreen editor = new FileEditorScreen(parent, context, provider, workspaceRoot, initialFile, configDir);
        Async<Void> completion = editor.collaborationInitialFile(admitted, quiet);
        if (line > 0) editor.requestOpenFileAtLine(initialFile, provider, line);
        ScreenManager.getInstance().navigate(parent, editor);
        return new FileExplorerProviders.EditorOpen(true, null, completion);
    }

    @Override
    public boolean openExternallyWhenRejected(RemoteFileSystemProvider provider, RemotePath path) {
        return false;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (FileExplorerProviders.editorResolverOwner() == this) FileExplorerProviders.installEditorResolver(previousOwner, previous);
        if (FileExplorerProviders.snapshot().owners().transferSourceResolver() == this) {
            FileExplorerProviders.installTransferSourceResolver(previousTransfersOwner, previousTransfers);
        }
    }

    private static final class Document implements TransferSource {
        private final ContentResolver resolver;
        private final Uri uri;
        private final String name;
        private final long size;
        private InputStream input;
        private boolean ended;

        private Document(ContentResolver resolver, Uri uri) {
            if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) throw new IllegalArgumentException("Select Files From Android Documents");
            this.resolver = resolver;
            this.uri = uri;
            try (Cursor metadata = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (metadata == null || !metadata.moveToFirst()) throw new IllegalStateException("The Selected File Is Unavailable");
                name = ContentFileModels.name(metadata.getString(0));
                if (name.isBlank() || name.contains("/")) throw new IllegalArgumentException("The Selected File Name Is Invalid");
                size = metadata.isNull(1) ? -1 : metadata.getLong(1);
            }
        }

        @Override public String name() { return name; }
        @Override public long size() { return size; }

        @Override public Async<Chunk> next() { return Async.supplyAsync(this::readChunk); }

        private synchronized Chunk readChunk() {
            if (ended) return Chunk.end();
            try {
                if (input == null) input = resolver.openInputStream(uri);
                if (input == null) throw new IOException("The Selected File Could Not Be Opened");
                byte[] bytes = input.readNBytes(MAX_CHUNK_BYTES);
                boolean last = bytes.length < MAX_CHUNK_BYTES;
                if (last) closeInput();
                return new Chunk(bytes, last);
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }

        @Override public Async<Void> close() { return Async.supplyAsync(() -> { closeInput(); return null; }); }

        private synchronized void closeInput() {
            ended = true;
            if (input == null) return;
            try { input.close(); }
            catch (IOException ignored) { }
            finally { input = null; }
        }
    }
}
