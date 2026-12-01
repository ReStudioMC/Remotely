package redxax.oxy.remotely.web.platform;

import restudio.rebase.backend.TransferSource;
import restudio.rebase.content.ContentFileModels;
import restudio.rescreen.platform.Async;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class BrowserUploadArchive implements TransferSource {
    private static final int ZIP_ENTRIES = 65_534;
    private static final long ZIP_BYTES = Integer.MAX_VALUE - 1_048_576L;
    private static final long ZIP_DATE = 946_684_800_000L;
    private final List<TransferSource> sources;
    private final ByteArrayOutputStream produced = new ByteArrayOutputStream();
    private final ZipOutputStream archive;
    private byte[] pending = new byte[0];
    private int pendingOffset;
    private int index;
    private long sourceBytes;
    private long delivered;
    private boolean entry;
    private boolean finished;
    private boolean closed;

    BrowserUploadArchive(List<TransferSource> sources) {
        if (sources.isEmpty() || sources.size() > ZIP_ENTRIES) throw new IllegalArgumentException("Select Files To Upload");
        this.sources = List.copyOf(sources);
        LinkedHashSet<String> names = new LinkedHashSet<>();
        long bytes = 0;
        for (TransferSource source : sources) {
            String name = ContentFileModels.name(source.name());
            if (name.isEmpty() || name.contains("/") || !names.add(name)) throw new IllegalArgumentException("The Upload File Names Conflict");
            if (source.size() >= 0) bytes = Math.addExact(bytes, source.size());
            if (bytes > ZIP_BYTES) throw new IllegalArgumentException("Browser Upload Archive Exceeds 2 GiB");
        }
        archive = new ZipOutputStream(produced);
        archive.setLevel(Deflater.NO_COMPRESSION);
    }

    @Override public String name() { return "files.zip"; }
    @Override public long size() { return -1; }

    @Override public TransferSource replay() {
        List<TransferSource> copies = new ArrayList<>();
        for (TransferSource source : sources) {
            TransferSource copy = source.replay();
            if (copy == null) {
                copies.forEach(TransferSource::close);
                return null;
            }
            copies.add(copy);
        }
        return new BrowserUploadArchive(copies);
    }

    @Override public Async<Chunk> next() {
        if (closed) return Async.failed(new Async.Cancellation());
        if (pendingOffset < pending.length || finished) return Async.supply(this::drain);
        TransferSource source = sources.get(index);
        if (!entry) {
            try {
                ZipEntry value = new ZipEntry(source.name());
                value.setTime(ZIP_DATE);
                archive.putNextEntry(value);
                sourceBytes = 0;
                entry = true;
            } catch (IOException failure) { return Async.failed(failure); }
        }
        return source.next().thenCompose(chunk -> {
            try {
                byte[] bytes = chunk.bytes();
                sourceBytes = Math.addExact(sourceBytes, bytes.length);
                long expected = source.size();
                if (sourceBytes > ZIP_BYTES || expected >= 0 && (sourceBytes > expected || chunk.last() && sourceBytes != expected)
                        || bytes.length == 0 && !chunk.last()) throw new IOException("An Upload File Changed");
                archive.write(bytes);
                if (chunk.last()) {
                    archive.closeEntry();
                    source.close();
                    entry = false;
                    if (++index == sources.size()) {
                        archive.close();
                        finished = true;
                    }
                }
                pending = produced.toByteArray();
                pendingOffset = 0;
                produced.reset();
                if (Math.addExact(delivered, pending.length) > ZIP_BYTES) throw new IOException("Browser Upload Archive Exceeds 2 GiB");
                return pending.length == 0 && !finished ? next() : Async.completed(drain());
            } catch (IOException failure) { return Async.failed(failure); }
        });
    }

    private Chunk drain() {
        int next = Math.min(pending.length, pendingOffset + MAX_CHUNK_BYTES);
        byte[] bytes = Arrays.copyOfRange(pending, pendingOffset, next);
        delivered += bytes.length;
        pendingOffset = next;
        return new Chunk(bytes, finished && pendingOffset == pending.length);
    }

    @Override public Async<Void> close() {
        if (closed) return Async.completed(null);
        closed = true;
        if (!finished) {
            try { archive.close(); } catch (IOException ignored) { }
        }
        return Async.allOf(sources.stream().map(TransferSource::close).toArray(Async<?>[]::new));
    }
}
