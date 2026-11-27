package redxax.oxy.remotely.host;

import redxax.oxy.remotely.ui.server.ServerScreenHost.ImportArchive;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemoteFileSystemProvider.TransferTask;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.content.jvm.TreeArchive;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmFileAccess;
import restudio.rebase.resource.ServerImportSource.ArchiveUnavailable;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class ReactorImportArchive implements ImportArchive {
    private final Function<RemoteFileSystemProvider, ReStudioBackend> resolveBackend;
    private final long sourceBytes;
    private final Supplier<Async<Void>> beforeUpload;
    private final Runnable extracting;
    private final UUID attempt = UUID.randomUUID();
    private Path stage;
    private Path file;
    private TreeArchive.Writer archive;
    private volatile RemoteFileSystemProvider destination;

    ReactorImportArchive(Function<RemoteFileSystemProvider, ReStudioBackend> resolveBackend, long sourceBytes, Supplier<Async<Void>> beforeUpload, Runnable extracting) {
        this.resolveBackend = resolveBackend;
        this.sourceBytes = sourceBytes;
        this.beforeUpload = beforeUpload;
        this.extracting = extracting;
    }

    @Override
    public void bind(RemoteFileSystemProvider destination) {
        this.destination = destination;
    }

    @Override
    public Async<TransferSink> entry(String relative, long bytes) {
        return JvmAsyncBridge.fromFuture(JvmFileAccess.work(() -> {
            if (archive == null) open();
            OutputStream output = archive.entry(relative, bytes);
            return new TransferSink() {
                @Override public String name() { return relative; }

                @Override
                public Async<Void> write(TransferSource.Chunk chunk) {
                    return JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
                        if (chunk.size() > 0) output.write(chunk.bytes());
                        return null;
                    }));
                }

                @Override
                public Async<Void> close() {
                    return JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
                        output.close();
                        return null;
                    }));
                }

                @Override public Async<Void> abort() { return Async.completed(null); }
            };
        }));
    }

    private void open() throws IOException {
        try {
            stage = JvmFileAccess.stage();
            long available = Files.getFileStore(stage).getUsableSpace();
            long overhead = sourceBytes / 100 + 64L * 1024 * 1024;
            if (sourceBytes > available || overhead > available - sourceBytes) {
                throw new ArchiveUnavailable("This Device Has Insufficient Room To Prepare An Import Archive");
            }
            file = stage.resolve("server.zip");
            archive = TreeArchive.open(file);
        } catch (IOException failure) {
            throw new ArchiveUnavailable("This Device Could Not Prepare An Import Archive", failure);
        }
    }

    @Override
    public TransferTask upload(BiConsumer<Long, Long> progress, Runnable current) {
        AtomicBoolean cancelled = new AtomicBoolean();
        Runnable check = () -> {
            if (cancelled.get()) throw new Async.Cancellation();
            current.run();
        };
        Async<Void> result = JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
            check.run();
            if (archive != null) archive.finish();
            return null;
        })).thenCompose(ignored -> {
            check.run();
            return beforeUpload.get();
        }).thenCompose(ignored -> {
            check.run();
            RemoteFileSystemProvider files = destination;
            ReStudioBackend backend = files == null ? null : resolveBackend.apply(files);
            if (backend == null) return Async.failed(new ArchiveUnavailable("Archive Upload Is Unavailable For This Destination"));
            return JvmAsyncBridge.fromFuture(backend.publishImportArchive(file, attempt, sourceBytes, check, progress, extracting));
        });
        return new TransferTask(result, () -> cancelled.set(true));
    }

    @Override
    public Async<Void> close() {
        return JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
            try {
                if (archive != null) archive.close();
            }
            finally { JvmFileAccess.removeStage(stage); }
            return null;
        }));
    }
}
