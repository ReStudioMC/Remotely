package redxax.oxy.remotely.android;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.MediaStore;
import redxax.oxy.remotely.ssh.SshHostCreation;
import redxax.oxy.remotely.ssh.SshHostBackups.ArchiveFile;
import redxax.oxy.remotely.ssh.SshHostFiles;
import redxax.oxy.remotely.ssh.SshHostRepairs;
import redxax.oxy.remotely.ssh.SshHostServers.Read;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.backup.BackupTransferModels;
import restudio.rebase.backup.ControllerBackupClient;
import restudio.rebase.backup.ControllerBackupModels.Export;
import restudio.rebase.backup.BackupTransferModels.Control;
import restudio.rebase.backup.BackupTransferModels.Descriptor;
import restudio.rebase.backup.BackupTransferModels.Kind;
import restudio.rebase.backup.BackupTransferModels.Purpose;
import restudio.rebase.backup.BackupTransferModels.ReadBatch;
import restudio.rebase.backup.BackupTransferModels.ReadBatchReply;
import restudio.rebase.backup.BackupTransferModels.Ready;
import restudio.rebase.backup.BackupTransferModels.Reply;
import restudio.rebase.content.ContentFileModels;
import restudio.rebase.content.ContentFileModels.Download;
import restudio.rebase.content.ContentFileModels.Query;
import restudio.rebase.content.ContentFileModels.QueryKind;
import restudio.rebase.content.ContentFileModels.Upload;
import restudio.rebase.content.ContentFileModels.View;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerRequest;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class AndroidSshTransfers implements SshHostFiles.Transfers {
    private static final String CONTENT = "controller." + ContentService.FEATURE + ".";
    private static final String BACKUPS = "/controller/features/backups/";
    private final Context context;
    private final Supplier<SshHostRepairs.Target> selected;
    private final BooleanSupplier batchRead;

    AndroidSshTransfers(Context context, Supplier<SshHostRepairs.Target> selected, BooleanSupplier batchRead) {
        this.context = context;
        this.selected = selected;
        this.batchRead = batchRead;
    }

    @Override public Async<Void> upload(List<TransferSource> sources, RemotePath destination, BiConsumer<Long, Long> progress, Runnable selectedFile) {
        var target = selected.get();
        return transfer(() -> {
            selectedFile.run();
            if (!target.current().getAsBoolean()) throw new Async.Cancellation();
        }, current -> Async.supplyAsync(() -> {
            current.run();
            return new UploadArchive(context.getCacheDir().toPath());
        }).thenCompose(archive -> {
            Async<Void> operation = archive.prepare(sources, current).thenCompose(payload -> {
                current.run();
                String folder = SshHostFiles.name(destination);
                return select(target, List.of(folder)).thenCompose(observed -> {
                    if (!observed.selected().exists() || !observed.selected().directory() || !folder.equals(observed.selected().path())) {
                        return Async.failed(new IllegalStateException("The Selected Controller Folder Changed"));
                    }
                    var input = new Upload(observed.selection(), folder, Long.toString(payload.bytes()), payload.sha256());
                    return begin(target, Purpose.CONTENT_FILE_UPLOAD, input, Upload.class, current)
                            .thenCompose(transfer -> upload(target, transfer, payload, progress, current));
                });
            });
            operation.whenComplete((ignored, failure) -> Async.supplyAsync(() -> { archive.close(); return null; }));
            return operation;
        }));
    }

    private Async<Void> upload(SshHostRepairs.Target target, Transfer transfer, Payload payload, BiConsumer<Long, Long> progress, Runnable current) {
        Descriptor descriptor = transfer.descriptor();
        long length = Long.parseLong(descriptor.bytes());
        long[] offset = {0};
        boolean[] sealed = {false};
        Async<Void> operation = Async.supply(() -> {
            current.run();
            if (length != payload.bytes() || !descriptor.sha256().equals(payload.sha256())) {
                throw new IllegalStateException("The Controller Upload Descriptor Changed");
            }
            return control(target, descriptor, Kind.OPEN, 0, false, "");
        }).thenCompose(result -> result).thenCompose(ignored -> Async.supplyAsync(() -> fileInput(payload.file())))
                .thenCompose(input -> {
                    Async<Void> writes = Async.repeat(() -> Async.supplyAsync(() -> bytes(input, transfer.writeSize())).thenCompose(chunk -> {
                        current.run();
                        long end = Math.addExact(offset[0], chunk.length);
                        if (chunk.length == 0 || end > length) return Async.failed(new IllegalStateException("The Upload Archive Length Changed"));
                        return control(target, descriptor, Kind.WRITE, offset[0], false, Base64.getEncoder().encodeToString(chunk)).thenApply(reply -> {
                            if (!Long.toString(offset[0]).equals(reply.offset()) || reply.last() != (end == length)) {
                                throw new IllegalStateException("The Controller Upload Acknowledgement Changed");
                            }
                            offset[0] = end;
                            if (progress != null) progress.accept(end, length);
                            return end == length;
                        });
                    }), () -> null);
                    writes.whenComplete((done, failure) -> close(input));
                    return writes;
                }).thenCompose(ignored -> {
                    current.run();
                    return control(target, descriptor, Kind.CLOSE, offset[0], true, "");
                }).thenCompose(reply -> {
                    if (!reply.complete()) return Async.failed(new IllegalStateException("The Controller Upload Did Not Seal"));
                    sealed[0] = true;
                    return finish(target, transfer, reply.operation());
                });
        operation.whenComplete((ignored, failure) -> { if (failure != null && !sealed[0]) abandon(target, descriptor, offset[0]); });
        return operation;
    }

    @Override public Async<Void> downloadToDevice(List<RemotePath> sources, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        var target = selected.get();
        return transfer(() -> {
            if (cancelled.getAsBoolean() || !target.current().getAsBoolean()) throw new Async.Cancellation();
        }, current -> Async.supply(() -> {
            List<String> paths = sources.stream().map(SshHostFiles::name).toList();
            return select(target, paths).thenCompose(selection ->
                    begin(target, Purpose.CONTENT_FILE_DOWNLOAD, new Download(selection.selection(), paths), Download.class, current));
        }).thenCompose(transfer -> transfer).thenCompose(transfer -> download(target, target.read(), transfer, batchRead.getAsBoolean(), progress, current))
                .thenApply(ignored -> null));
    }

    Async<ArchiveFile> downloadBackup(ControllerBackupClient backups, Read read, String id, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        var target = selected.get();
        return transfer(() -> {
            if (cancelled.getAsBoolean() || !target.current().getAsBoolean() || !target.binding().equals(backups.binding())) throw new Async.Cancellation();
        }, current -> {
            Purpose purpose = Purpose.BACKUP_EXPORT;
            var request = new ControllerRequest(target.binding().scope().requestNamespace(), UUID.randomUUID().toString());
            return backups.export(request.id(), id).thenApply(Export::operation)
                    .exceptionallyCompose(failure -> failure instanceof Async.Cancellation || failure instanceof ControllerRejected
                            || failure instanceof IllegalArgumentException || failure instanceof SecurityException ? Async.failed(failure)
                            : target.receipt().apply(purpose.feature(), request))
                    .thenCompose(operation -> {
                        SshHostCreation.checkReceipt(target.binding().scope(), request, purpose.feature(), purpose.kind(), operation);
                        return ready(target, read, purpose, request, operation, System.currentTimeMillis() + 300_000L, current);
                    }).thenCompose(transfer -> download(target, read, transfer, true, progress, current));
        });
    }

    private static <T> Async<T> transfer(Runnable selectedFile, Function<Runnable, Async<T>> work) {
        Async<T> result = Async.pending();
        Runnable current = () -> {
            if (result.isCancelled()) throw new Async.Cancellation();
            selectedFile.run();
        };
        Async.supply(() -> {
            current.run();
            return work.apply(current);
        }).thenCompose(operation -> operation).whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    private Async<ArchiveFile> download(SshHostRepairs.Target target, Read read, Transfer transfer, boolean batched,
                                       BiConsumer<Long, Long> progress, Runnable current) {
        Descriptor descriptor = transfer.descriptor();
        long length = Long.parseLong(descriptor.bytes());
        long[] offset = {0};
        boolean[] sealed = {false};
        Async<ArchiveFile> operation = Async.supplyAsync(() -> new DeviceDownload(context.getContentResolver(), descriptor.fileName(), current)).thenCompose(destination -> {
            Async<ArchiveFile> transferWork = control(read, descriptor, Kind.OPEN, 0, false, "").thenCompose(opened -> {
                if (length == 0) return Async.completed(null);
                return Async.repeat(() -> {
                    current.run();
                    return downloadChunks(read, descriptor, offset[0], batched).thenCompose(chunks -> Async.supplyAsync(() -> {
                        current.run();
                        for (Reply reply : chunks) {
                            byte[] bytes = Base64.getDecoder().decode(reply.content());
                            long size = Math.min(descriptor.chunkBytes(), length - offset[0]);
                            if (!Long.toString(offset[0]).equals(reply.offset()) || bytes.length == 0 || bytes.length != size
                                    || reply.last() != (offset[0] + bytes.length == length)) {
                                throw new IllegalStateException("The Controller Download Chunk Changed");
                            }
                            destination.write(bytes);
                            offset[0] += bytes.length;
                        }
                        if (progress != null) progress.accept(offset[0], length);
                        return offset[0] == length;
                    }));
                }, () -> null);
            }).thenCompose(ignored -> {
                current.run();
                destination.verify(descriptor.sha256());
                return control(read, descriptor, Kind.CLOSE, offset[0], true, "");
            }).thenCompose(reply -> {
                if (!reply.complete()) return Async.failed(new IllegalStateException("The Controller Download Did Not Close"));
                sealed[0] = true;
                return finish(target, transfer, reply.operation());
            }).thenCompose(ignored -> Async.supplyAsync(() -> {
                current.run();
                destination.publish();
                return new ArchiveFile(RemotePath.of(destination.name(descriptor.fileName())), () -> context.startActivity(
                        new Intent(Intent.ACTION_VIEW).setDataAndType(destination.file, "application/zip")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK)));
            }));
            transferWork.whenComplete((ignored, failure) -> Async.supplyAsync(() -> { destination.close(); return null; }));
            return transferWork;
        });
        operation.whenComplete((ignored, failure) -> {
            if (failure != null && !sealed[0] && target.current().getAsBoolean()) control(read, descriptor, Kind.CLOSE, offset[0], false, "");
        });
        return operation;
    }

    private Async<List<Reply>> downloadChunks(Read read, Descriptor descriptor, long offset, boolean batched) {
        if (!batched) return control(read, descriptor, Kind.READ, offset, false, "").thenApply(List::of);
        var input = new ReadBatch(BackupTransferModels.BATCH_READS.version(), descriptor.operation(), descriptor.transferId(),
                Long.toString(offset), BackupTransferModels.BATCH_CHUNKS);
        String path = descriptor.purpose() == Purpose.BACKUP_EXPORT ? BACKUPS + "export-read-batch" : CONTENT + "files-read-batch";
        return read.read(path, input, ReadBatch.class, ReadBatchReply.class).thenApply(result -> {
            if (input.version() != result.version() || !BackupTransferModels.same(input.operation(), result.operation())
                    || !input.transferId().equals(result.transferId()) || !input.offset().equals(result.offset())
                    || result.chunks().size() != input.chunks() && !result.chunks().getLast().last()) {
                throw new IllegalStateException("The Controller Download Batch Changed");
            }
            return result.chunks();
        });
    }

    private static Async<View> select(SshHostRepairs.Target target, List<String> paths) {
        return read(target, "files-query", new Query(QueryKind.STAT, paths, 0, false), Query.class, View.class);
    }

    private <Q> Async<Transfer> begin(SshHostRepairs.Target target, Purpose purpose, Q input, Class<Q> type, Runnable current) {
        current.run();
        var request = new ControllerRequest(target.binding().scope().requestNamespace(), UUID.randomUUID().toString());
        return target.submit().submit(CONTENT + purpose.kind(), request, input, type)
                .exceptionallyCompose(failure -> failure instanceof Async.Cancellation || failure instanceof ControllerRejected
                        || failure instanceof IllegalArgumentException || failure instanceof SecurityException ? Async.failed(failure)
                        : target.receipt().apply(purpose.feature(), request))
                .thenCompose(operation -> {
                    SshHostCreation.checkReceipt(target.binding().scope(), request, purpose.feature(), purpose.kind(), operation);
                    return ready(target, target.read(), purpose, request, operation, System.currentTimeMillis() + 300_000L, current);
                });
    }

    private Async<Transfer> ready(SshHostRepairs.Target target, Read read, Purpose purpose, ControllerRequest request, ControllerOperation operation,
                                  long deadline, Runnable current) {
        current.run();
        if (System.currentTimeMillis() >= deadline) return Async.failed(new IllegalStateException("The Controller Transfer Is Still Preparing"));
        String path = purpose == Purpose.BACKUP_EXPORT ? BACKUPS + "export-ready" : CONTENT + "files-ready";
        return read.read(path, operation, ControllerOperation.class, Ready.class).thenCompose(response -> {
            if (!BackupTransferModels.same(operation, response.operation())) throw new IllegalStateException("The Controller Transfer Receipt Changed");
            Descriptor descriptor = response.descriptor();
            if (descriptor != null) {
                if (descriptor.purpose() != purpose || Long.parseLong(descriptor.expiresAt()) <= System.currentTimeMillis()) {
                    throw new IllegalStateException("The Controller Transfer Is No Longer Available");
                }
                return Async.completed(new Transfer(request, descriptor, response.writes() == null ? descriptor.chunkBytes() : response.writes().chunkBytes()));
            }
            if (response.operation().terminal()) throw new IllegalStateException(response.operation().detail());
            Async<Void> wait = Async.pending();
            wait.onCancel(target.scheduler().schedule(() -> wait.complete(null), Duration.ofMillis(250))::cancel);
            return wait.thenCompose(ignored -> ready(target, read, purpose, request, operation, deadline, current));
        });
    }

    private static Async<Void> finish(SshHostRepairs.Target target, Transfer transfer, ControllerOperation accepted) {
        Purpose purpose = transfer.descriptor().purpose();
        return SshHostCreation.settle(target.binding().scope(), purpose.feature(), transfer.request(), purpose.kind(), Async.completed(accepted),
                () -> target.receipt().apply(purpose.feature(), transfer.request()), target.current(), target.scheduler(), null)
                .thenAccept(SshHostRepairs::requireSuccess);
    }

    private static void abandon(SshHostRepairs.Target target, Descriptor descriptor, long offset) {
        if (target.current().getAsBoolean()) control(target, descriptor, Kind.CLOSE, offset, false, "");
    }

    private static Async<Reply> control(SshHostRepairs.Target target, Descriptor descriptor, Kind kind, long offset, boolean complete, String text) {
        if (!target.current().getAsBoolean()) return Async.failed(new Async.Cancellation());
        return control(target.read(), descriptor, kind, offset, complete, text);
    }

    private static Async<Reply> control(Read read, Descriptor descriptor, Kind kind, long offset, boolean complete, String text) {
        var input = new Control(descriptor.operation(), descriptor.transferId(), kind, Long.toString(offset), complete, text);
        String path = descriptor.purpose() == Purpose.BACKUP_EXPORT ? BACKUPS + "export-control" : CONTENT + "files-transfer";
        return read.read(path, input, Control.class, Reply.class).thenApply(reply -> {
            if (!BackupTransferModels.same(input.operation(), reply.operation()) || !input.transferId().equals(reply.transferId()) || input.kind() != reply.kind()) {
                throw new IllegalStateException("The Controller Transfer Acknowledgement Changed");
            }
            return reply;
        });
    }

    private static <Q, T> Async<T> read(SshHostRepairs.Target target, String path, Q input, Class<Q> request, Class<T> result) {
        if (!target.current().getAsBoolean()) return Async.failed(new Async.Cancellation());
        return target.read().read(CONTENT + path, input, request, result);
    }

    private static InputStream fileInput(Path archive) {
        try { return Files.newInputStream(archive); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private static byte[] bytes(InputStream input, int limit) {
        try { return input.readNBytes(limit); }
        catch (IOException failure) { throw new UncheckedIOException(failure); }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    private static void close(AutoCloseable input) {
        try { input.close(); }
        catch (Exception ignored) { }
    }

    private record Transfer(ControllerRequest request, Descriptor descriptor, int writeSize) { }
    private record Payload(Path file, long bytes, String sha256) { }

    private static final class UploadArchive {
        private final Path file;
        private final MessageDigest digest = sha256();
        private ZipOutputStream output;
        private long bytes;
        private int index;
        private boolean open;

        private UploadArchive(Path dir) {
            try { file = Files.createTempFile(dir, "ssh-upload-", ".zip"); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
        }

        private Async<Payload> prepare(List<TransferSource> sources, Runnable current) {
            if (sources.isEmpty() || sources.size() > ContentFileModels.ENTRIES) return Async.failed(new IllegalArgumentException("Select Files To Upload"));
            return Async.repeat(() -> {
                current.run();
                TransferSource source = sources.get(index);
                return source.next().thenCompose(chunk -> Async.supplyAsync(() -> write(source, chunk, current, sources.size())));
            }, this::finish);
        }

        private synchronized boolean write(TransferSource source, TransferSource.Chunk chunk, Runnable current, int count) {
            current.run();
            try {
                if (output == null) output = new ZipOutputStream(new DigestOutputStream(Files.newOutputStream(file), digest));
                if (!open) {
                    String name = ContentFileModels.name(source.name());
                    if (name.isBlank() || name.contains("/")) throw new IOException("The Selected Upload File Name Is Invalid");
                    output.putNextEntry(new ZipEntry(name));
                    open = true;
                }
                bytes = Math.addExact(bytes, chunk.size());
                if (bytes > ContentFileModels.BYTES || chunk.size() == 0 && !chunk.last()) throw new IOException("The Selected Upload File Is Invalid");
                output.write(chunk.bytes());
                if (chunk.last()) {
                    output.closeEntry();
                    open = false;
                    index++;
                }
                return index == count;
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }

        private synchronized Payload finish() {
            try {
                output.close();
                output = null;
                return new Payload(file, Files.size(file), HexFormat.of().formatHex(digest.digest()));
            } catch (IOException failure) { throw new UncheckedIOException(failure); }
        }

        private synchronized void close() {
            if (output != null) AndroidSshTransfers.close(output);
            try { Files.deleteIfExists(file); }
            catch (IOException ignored) { }
        }
    }

    private static final class DeviceDownload {
        private final ContentResolver resolver;
        private final Uri file;
        private final MessageDigest digest = sha256();
        private OutputStream output;
        private boolean published;

        private DeviceDownload(ContentResolver resolver, String name, Runnable current) {
            current.run();
            this.resolver = resolver;
            var values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, "application/zip");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            file = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (file == null) throw new IllegalStateException("Could Not Create The Android Download");
            try {
                output = resolver.openOutputStream(file, "w");
                if (output == null) throw new IOException("Could Not Open The Android Download");
            } catch (IOException | RuntimeException failure) {
                resolver.delete(file, null, null);
                throw new IllegalStateException("Could Not Open The Android Download", failure);
            }
        }

        private synchronized void write(byte[] bytes) {
            try { output.write(bytes); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
            digest.update(bytes);
        }

        private synchronized void verify(String expected) {
            if (!expected.equals(HexFormat.of().formatHex(digest.digest()))) throw new IllegalStateException("The Controller Download Digest Changed");
        }

        private synchronized void publish() {
            try { output.close(); }
            catch (IOException failure) { throw new UncheckedIOException(failure); }
            output = null;
            var values = new ContentValues();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            if (resolver.update(file, values, null, null) != 1) throw new IllegalStateException("The Android Download Could Not Be Saved");
            published = true;
        }

        private String name(String fallback) {
            try (var row = resolver.query(file, new String[] { MediaStore.Downloads.DISPLAY_NAME }, null, null, null)) {
                return row != null && row.moveToFirst() ? row.getString(0) : fallback;
            }
        }

        private synchronized void close() {
            if (output != null) AndroidSshTransfers.close(output);
            if (!published) resolver.delete(file, null, null);
        }
    }
}
