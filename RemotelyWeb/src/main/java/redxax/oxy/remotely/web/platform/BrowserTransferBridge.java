package redxax.oxy.remotely.web.platform;

import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.content.ContentFileModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.HostActionHandler;
import restudio.rescreen.platform.HostActionHandler.Download;
import restudio.rescreen.platform.HostActionHandler.DownloadDelivery;
import java.util.Arrays;
import restudio.rescreen.platform.browser.BrowserFile;
import restudio.rescreen.platform.browser.BrowserHostActionHandler;
import restudio.resync.contract.canonical.CanonicalDigests;
import restudio.resync.contract.canonical.CanonicalDigests.Sha256Accumulator;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class BrowserTransferBridge {
    private static final int ONE_PASS_BYTES = 8 * 1024 * 1024;
    private BrowserTransferBridge() {
    }

    public static TransferSource source(BrowserFile file) {
        Objects.requireNonNull(file, "file");
        return TransferSource.fromDataUrl(file.name(), file.dataUrl());
    }

    public static TransferSource source(BrowserHostActionHandler host, BrowserFile file) {
        Objects.requireNonNull(file, "file");
        if (host == null || file.selectionId() <= 0 || file.fileIndex() < 0) return source(file);
        return new BrowserFileSource(host, file, new SelectionLease(host, file.selectionId(), 1));
    }

    public static List<TransferSource> sources(List<BrowserFile> files) {
        return files == null ? List.of() : files.stream().filter(Objects::nonNull).map(BrowserTransferBridge::source).toList();
    }

    public static List<TransferSource> sources(List<BrowserFile> files, BrowserHostActionHandler host) {
        if (files == null || files.isEmpty()) return List.of();
        Map<Integer, Integer> handleCounts = new HashMap<>();
        files.stream().filter(Objects::nonNull)
                .filter(file -> host != null && file.selectionId() > 0 && file.fileIndex() >= 0)
                .forEach(file -> handleCounts.merge(file.selectionId(), 1, Integer::sum));
        Map<Integer, SelectionLease> leases = new HashMap<>();
        List<TransferSource> result = new ArrayList<>();
        for (BrowserFile file : files) {
            if (file == null) continue;
            if (host != null && file.selectionId() > 0 && file.fileIndex() >= 0) {
                SelectionLease lease = leases.computeIfAbsent(file.selectionId(), ignored -> new SelectionLease(host, file.selectionId(), handleCounts.getOrDefault(file.selectionId(), 1)));
                result.add(new BrowserFileSource(host, file, lease));
            } else {
                result.add(source(file));
            }
        }
        return List.copyOf(result);
    }

    public static TransferSink downloadSink(HostActionHandler host, String name, String contentType) {
        Objects.requireNonNull(host, "host");
        return new ChunkedDownloadSink(host.beginDownload(name, contentType), name);
    }

    public static Async<Void> reserve(TransferSink sink, long bytes) {
        return sink instanceof ChunkedDownloadSink download ? download.reserve(bytes) : Async.completed(null);
    }

    public static Async<Void> abort(TransferSink sink) {
        if (sink instanceof ChunkedDownloadSink download) return download.abort();
        return sink == null ? Async.completed(null) : sink.close();
    }

    static void release(TransferSource source) {
        if (source instanceof BrowserFileSource browserFile) browserFile.release();
    }

    record PreparedUpload(TransferSource source, long bytes, String sha256) { }

    static Async<PreparedUpload> prepareUpload(TransferSource source) {
        long size = source.size();
        if (size < -1 || size > ContentFileModels.BYTES) return Async.failed(new IllegalArgumentException("Upload Exceeds The Controller File Limit"));
        Sha256Accumulator digest = new Sha256Accumulator();
        TransferSource replay = source.replay();
        if (replay != null) {
            return hashUpload(replay, digest, null, size).thenApply(bytes ->
                    new PreparedUpload(source, bytes, CanonicalDigests.hex(digest.finish())))
                    .whenComplete((ignored, failure) -> replay.close());
        }
        if (size > ONE_PASS_BYTES) return Async.failed(new IllegalArgumentException("Choose The Original File To Upload This File To The Controller"));
        ByteArrayOutputStream saved = new ByteArrayOutputStream(size > 0 ? (int) size : 1024);
        return hashUpload(source, digest, saved, size).thenApply(bytes ->
                new PreparedUpload(TransferSource.fromBytes(source.name(), saved.toByteArray()), bytes, CanonicalDigests.hex(digest.finish())));
    }

    private static Async<Long> hashUpload(TransferSource reader, Sha256Accumulator digest, ByteArrayOutputStream saved, long size) {
        long[] offset = {0};
        return Async.repeat(() -> reader.next().thenApply(chunk -> {
            long next = Math.addExact(offset[0], chunk.size());
            if (next > ContentFileModels.BYTES || saved != null && next > ONE_PASS_BYTES
                    || size >= 0 && (next > size || chunk.last() && next != size) || chunk.size() == 0 && !chunk.last()) {
                throw new IllegalStateException("The File Changed While Preparing The Upload");
            }
            byte[] bytes = chunk.bytes();
            digest.update(bytes);
            if (saved != null) saved.write(bytes, 0, bytes.length);
            offset[0] = next;
            return chunk.last();
        }), () -> offset[0]);
    }

    static final class BrowserFileSource implements TransferSource {
        private final BrowserHostActionHandler host;
        private final BrowserFile file;
        private final SelectionLease lease;
        private long offset;
        private boolean ended;
        private boolean released;

        private BrowserFileSource(BrowserHostActionHandler host, BrowserFile file, SelectionLease lease) {
            this.host = host;
            this.file = file;
            this.lease = lease;
        }

        BrowserFile file() {
            return file;
        }

        synchronized void release() {
            if (released) return;
            released = true;
            lease.release();
        }

        @Override
        public Async<Void> close() {
            ended = true;
            release();
            return Async.completed(null);
        }

        @Override
        public synchronized TransferSource replay() {
            if (released || ended || offset != 0 || !lease.retain()) return null;
            return new BrowserFileSource(host, file, lease);
        }

        @Override
        public String name() {
            return file.name();
        }

        @Override
        public long size() {
            return Math.max(0L, file.size());
        }

        @Override
        public Async<Chunk> next() {
            if (ended) return Async.completed(Chunk.end());
            Async<Chunk> result = Async.pending();
            int readId = host.readFileChunk(file, offset, MAX_CHUNK_BYTES, chunk -> {
                if (result.isDone()) return;
                if (chunk == null) {
                    ended = true;
                    release();
                    result.fail(new IllegalStateException("Browser File Read Failed"));
                    return;
                }
                byte[] bytes = chunk.bytes();
                offset += bytes.length;
                ended = chunk.last();
                if (ended) release();
                try {
                    result.complete(new Chunk(bytes, ended));
                } catch (Throwable failure) {
                    ended = true;
                    release();
                    result.fail(failure);
                }
            });
            if (readId < 0) {
                ended = true;
                release();
                result.fail(new IllegalStateException("Browser File Read Is Unavailable"));
                return result;
            }
            result.onCancel(() -> {
                host.cancelFileChunk(readId);
                ended = true;
                release();
            });
            return result;
        }

    }

    private static final class SelectionLease {
        private final BrowserHostActionHandler host;
        private final int selectionId;
        private int remaining;

        private SelectionLease(BrowserHostActionHandler host, int selectionId, int remaining) {
            this.host = host;
            this.selectionId = selectionId;
            this.remaining = Math.max(1, remaining);
        }

        private synchronized boolean retain() {
            if (remaining == 0) return false;
            remaining++;
            return true;
        }

        private synchronized void release() {
            if (remaining <= 0) return;
            remaining--;
            if (remaining == 0) host.releaseFileSelection(selectionId);
        }
    }

    private static final class ChunkedDownloadSink implements TransferSink {
        private final Async<Download> preparing;
        private final String name;
        private Async<Void> writes = Async.completed(null);
        private Async<Void> closing;
        private boolean reserved;
        private boolean terminated;

        private ChunkedDownloadSink(Async<Download> preparing, String name) {
            this.preparing = Objects.requireNonNull(preparing);
            this.name = name == null || name.isBlank() ? "download" : name.strip();
        }
        @Override public String name() { return name; }

        private synchronized Async<Void> reserve(long bytes) {
            if (reserved || terminated) return Async.failed(new IllegalStateException("Browser Download Reservation Changed"));
            reserved = true;
            writes = preparing.thenCompose(download -> download.reserve(bytes));
            return writes;
        }
        @Override public synchronized Async<Void> write(TransferSource.Chunk chunk) {
            if (!reserved || terminated) return Async.failed(new IllegalStateException("Browser Download Is Not Reserved Or Has Closed"));
            byte[] bytes = Objects.requireNonNull(chunk).bytes();
            for (int offset = 0; offset < bytes.length; offset += 65536) {
                byte[] part = Arrays.copyOfRange(bytes, offset, Math.min(bytes.length, offset + 65536));
                writes = writes.thenCompose(ignored -> preparing.thenCompose(download -> download.append(part)));
            }
            return writes;
        }
        @Override public synchronized Async<Void> close() {
            if (closing != null) return closing;
            if (terminated) return Async.failed(new IllegalStateException("Browser Download Was Cancelled"));
            terminated = true;
            closing = writes.thenCompose(ignored -> preparing.thenCompose(download -> download.finish().thenRun(() -> {
                if (download.delivery() == DownloadDelivery.AVAILABLE && !download.showPrepared()) {
                    throw new IllegalStateException("The Prepared Download Could Not Be Shown");
                }
            })));
            return closing;
        }
        @Override public synchronized Async<Void> abort() {
            terminated = true;
            return preparing.thenCompose(download -> {
                if (closing != null && closing.isDone() && closing.failure() == null) return download.discard();
                return download.cancel();
            });
        }
    }
}
