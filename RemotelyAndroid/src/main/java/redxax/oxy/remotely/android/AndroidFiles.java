package redxax.oxy.remotely.android;

import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;

import java.util.function.BooleanSupplier;

final class AndroidFiles implements FileExplorerProviders.EditorResolver, AutoCloseable {
    private final FileExplorerProviders.EditorResolver previous;
    private final Object previousOwner;
    private volatile boolean closed;

    AndroidFiles() {
        FileExplorerProviders.Snapshot snapshot = FileExplorerProviders.snapshot();
        previous = snapshot.editorResolver();
        previousOwner = snapshot.owners().editorResolver();
        FileExplorerProviders.installEditorResolver(this, this);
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
    }
}
