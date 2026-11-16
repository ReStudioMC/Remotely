package redxax.oxy.remotely.host;

import redxax.oxy.remotely.ui.server.ServerScreenHost.ImportArchive;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemoteFileSystemProvider.TransferTask;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmFileAccess;
import restudio.rebase.resource.ServerImportSource.ArchiveUnavailable;
import restudio.rescreen.platform.Async;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class ReactorImportArchive implements ImportArchive {
    private static final Set<String> COMPRESSED = Set.of("jar", "zip", "gz", "bz2", "xz", "zst", "7z", "rar", "lz4", "png", "jpg", "jpeg", "webp", "ogg", "mp3", "mp4");
    private static final int BUFFER_BYTES = 64 * 1024;
    private final Function<RemoteFileSystemProvider, ReStudioBackend> resolveBackend;
    private final long sourceBytes;
    private final Supplier<Async<Void>> beforeUpload;
    private final Runnable extracting;
    private final UUID attempt = UUID.randomUUID();
    private Path stage;
    private Path file;
    private ZipOutputStream zip;
    private volatile RemoteFileSystemProvider destination;

    private static final class ArchiveOutput extends ZipOutputStream {
        private ArchiveOutput(OutputStream output) {
            super(new BufferedOutputStream(output, BUFFER_BYTES));
            buf = new byte[BUFFER_BYTES];
        }
    }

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
            if (zip == null) open();
            int dot = relative.lastIndexOf('.');
            boolean compressed = dot >= 0 && COMPRESSED.contains(relative.substring(dot + 1).toLowerCase(Locale.ROOT));
            zip.setLevel(compressed ? Deflater.NO_COMPRESSION : Deflater.BEST_SPEED);
            ZipEntry entry = new ZipEntry(relative);
            entry.setSize(bytes);
            zip.putNextEntry(entry);
            return new TransferSink() {
                @Override public String name() { return relative; }

                @Override
                public Async<Void> write(TransferSource.Chunk chunk) {
                    return JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
                        if (chunk.size() > 0) zip.write(chunk.bytes());
                        return null;
                    }));
                }

                @Override
                public Async<Void> close() {
                    return JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
                        zip.closeEntry();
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
            zip = new ArchiveOutput(Files.newOutputStream(file, StandardOpenOption.CREATE_NEW));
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
            finishZip();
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

    private void finishZip() throws IOException {
        if (zip == null) return;
        ZipOutputStream opened = zip;
        zip = null;
        opened.close();
    }

    @Override
    public Async<Void> close() {
        return JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
            try { finishZip(); }
            finally { JvmFileAccess.removeStage(stage); }
            return null;
        }));
    }
}
