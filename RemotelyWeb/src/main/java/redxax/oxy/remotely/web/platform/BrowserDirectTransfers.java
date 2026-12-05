package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.ssh.SshHostFiles;

import redxax.oxy.remotely.web.platform.BrowserTransferBridge.PreparedUpload;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.backup.BackupTransferModels;
import restudio.rebase.backup.BackupTransferModels.Control;
import restudio.rebase.backup.BackupTransferModels.Descriptor;
import restudio.rebase.backup.BackupTransferModels.Purpose;
import restudio.rebase.backup.BackupTransferModels.ReadBatch;
import restudio.rebase.backup.BackupTransferModels.Ready;
import restudio.rebase.collaboration.DirectControllerLink;
import restudio.rebase.content.ContentFileModels.Download;
import restudio.rebase.content.ContentFileModels.Query;
import restudio.rebase.content.ContentFileModels.QueryKind;
import restudio.rebase.content.ContentFileModels.Upload;
import restudio.rebase.content.ContentFileModels.View;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerRequest;
import restudio.rescreen.link.LinkFrame;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.HostActionHandler;
import restudio.rescreen.platform.TaskScheduler;
import restudio.resync.contract.canonical.CanonicalDigests;
import restudio.resync.contract.canonical.CanonicalDigests.Sha256Accumulator;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

final class BrowserDirectTransfers implements SshHostFiles.Transfers {
    private final BrowserRemoteHosts.Workspace workspace;
    private final HostActionHandler actions;
    private final TaskScheduler scheduler;

    BrowserDirectTransfers(BrowserRemoteHosts.Workspace workspace, HostActionHandler actions, TaskScheduler scheduler) {
        this.workspace = workspace;
        this.actions = actions;
        this.scheduler = scheduler;
    }

    @Override public Async<Void> upload(List<TransferSource> sources, RemotePath directory, BiConsumer<Long, Long> progress, Runnable current) {
        if (!workspace.allows("files.upload")) return Async.failed(new IllegalStateException("Controller File Upload Is Unavailable"));
        return Async.supply(() -> new BrowserUploadArchive(sources)).thenCompose(archive -> {
            Async<Void> operation = BrowserTransferBridge.prepareUpload(archive).thenCompose(input -> {
                current.run();
                String destination = SshHostFiles.name(directory);
                return select(List.of(destination)).thenCompose(selection -> {
                    if (!selection.selected().directory() || !selection.selected().exists()) {
                        return Async.failed(new IllegalArgumentException("Choose A Controller Folder For The Upload"));
                    }
                    Upload upload = new Upload(selection.selection(), destination, Long.toString(input.bytes()), input.sha256());
                    return begin(Purpose.CONTENT_FILE_UPLOAD, upload, Upload.class, () -> false)
                            .thenCompose(transfer -> upload(transfer, input, current, progress));
                }).whenComplete((ignored, failure) -> input.source().close());
            });
            operation.whenComplete((ignored, failure) -> archive.close());
            return operation;
        });
    }

    private Async<Void> upload(Transfer transfer, PreparedUpload source, Runnable current, BiConsumer<Long, Long> progress) {
        Descriptor descriptor = transfer.descriptor();
        if (source.bytes() != Long.parseLong(descriptor.bytes()) || !source.sha256().equals(descriptor.sha256())) {
            abandon(descriptor, 0);
            return Async.failed(new IllegalStateException("The Controller Upload Descriptor Changed"));
        }
        Control open = new Control(descriptor.operation(), descriptor.transferId(), BackupTransferModels.Kind.OPEN, "0", false);
        return workspace.openUpload(open).exceptionallyCompose(failure -> {
            abandon(descriptor, 0);
            return Async.failed(failure);
        }).thenCompose(stream -> {
            Async<Void> writes = uploadBytes(stream, source, 0, current, progress).thenCompose(ignored -> stream.finish());
            writes.whenComplete((ignored, failure) -> stream.close());
            return writes.thenCompose(ignored -> workspace.settle(transfer.request(), ContentService.FEATURE, Purpose.CONTENT_FILE_UPLOAD.kind(),
                    Async.completed(descriptor.operation()), () -> workspace.receipt(ContentService.FEATURE, transfer.request()))).thenApply(receipt -> {
                if (receipt.state() != ControllerOperation.State.SUCCEEDED) throw new IllegalStateException("The Controller Could Not Publish The Uploaded Files");
                return null;
            });
        });
    }

    private Async<Void> uploadBytes(DirectControllerLink.WriteStream stream, PreparedUpload source, long sent, Runnable current,
                                    BiConsumer<Long, Long> progress) {
        long[] written = {sent};
        return Async.repeat(() -> source.source().next().thenCompose(chunk -> {
            current.run();
            long next = Math.addExact(written[0], chunk.size());
            if (next > source.bytes() || chunk.last() != (next == source.bytes()) || chunk.size() == 0 && !chunk.last()) {
                return Async.failed(new IllegalStateException("The Browser Upload Length Changed"));
            }
            return uploadChunk(stream, chunk.bytes(), 0).thenApply(ignored -> {
                written[0] = next;
                if (progress != null) progress.accept(next, source.bytes());
                return chunk.last();
            });
        }), () -> null);
    }

    private Async<Void> uploadChunk(DirectControllerLink.WriteStream stream, byte[] bytes, int offset) {
        if (offset == bytes.length) return Async.completed(null);
        int next = Math.min(bytes.length, offset + LinkFrame.MAX_BULK_CHUNK);
        return stream.write(Arrays.copyOfRange(bytes, offset, next)).thenCompose(ignored -> uploadChunk(stream, bytes, next));
    }

    @Override public Async<Void> downloadToDevice(List<RemotePath> sources, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        if (!workspace.allows("files.download")) return Async.failed(new IllegalStateException("Controller File Download Is Unavailable"));
        return Async.supply(() -> sources.stream().map(SshHostFiles::name).toList()).thenCompose(paths -> {
            if (paths.isEmpty() || paths.contains("")) return Async.failed(new IllegalArgumentException("Select Controller Files To Download"));
            return select(paths).thenCompose(selection -> begin(Purpose.CONTENT_FILE_DOWNLOAD, new Download(selection.selection(), paths),
                    Download.class, cancelled)).thenCompose(transfer -> download(transfer, progress, cancelled));
        });
    }

    private Async<Void> download(Transfer transfer, BiConsumer<Long, Long> progress, BooleanSupplier cancelled) {
        Descriptor descriptor = transfer.descriptor();
        long total = Long.parseLong(descriptor.bytes());
        Sha256Accumulator digest = new Sha256Accumulator();
        long[] received = {0};
        TransferSink sink = BrowserTransferBridge.downloadSink(actions, descriptor.fileName(), "application/zip");
        ReadBatch request = new ReadBatch(BackupTransferModels.BATCH_READS.version(), descriptor.operation(), descriptor.transferId(), "0", 1);
        Async<Void> result = BrowserTransferBridge.reserve(sink, total).thenCompose(ignored ->
                workspace.openDownload(request, bytes -> {
                    if (cancelled.getAsBoolean() || !workspace.currentTarget()) return Async.failed(new Async.Cancellation());
                    if (bytes.length == 0) {
                        if (received[0] != total || !descriptor.sha256().equals(CanonicalDigests.hex(digest.finish()))) {
                            return Async.failed(new IllegalStateException("The Controller Download Digest Changed"));
                        }
                        return Async.completed(null);
                    }
                    long next = Math.addExact(received[0], bytes.length);
                    if (next > total) return Async.failed(new IllegalStateException("The Controller Download Length Changed"));
                    return sink.write(bytes).thenRun(() -> {
                        digest.update(bytes);
                        received[0] = next;
                        if (progress != null) progress.accept(next, total);
                    });
                }).thenCompose(stream -> {
                    Async<Void> completion = stream.completion();
                    completion.whenComplete((done, failure) -> stream.close());
                    return completion;
                })).thenCompose(ignored -> {
                    if (cancelled.getAsBoolean() || !workspace.currentTarget()) return Async.failed(new Async.Cancellation());
                    return sink.close();
                });
        result.whenComplete((ignored, failure) -> {
            if (failure == null) return;
            BrowserTransferBridge.abort(sink);
            if (received[0] == 0) abandon(descriptor, 0);
        });
        return result;
    }

    private Async<View> select(List<String> paths) {
        return workspace.content("files-query", new Query(QueryKind.STAT, paths, 0, false), Query.class, View.class);
    }

    private <Q> Async<Transfer> begin(Purpose purpose, Q input, Class<Q> type, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) return Async.failed(new Async.Cancellation());
        ControllerRequest request = workspace.newRequest();
        return workspace.contentTask(purpose.kind(), request, input, type, ControllerOperation.class)
                .exceptionallyCompose(failure -> failure instanceof Async.Cancellation || failure instanceof ControllerRejected
                        || failure instanceof IllegalArgumentException ? Async.failed(failure) : workspace.receipt(purpose.feature(), request))
                .thenCompose(operation -> {
                    workspace.checkReceipt(request, purpose.feature(), purpose.kind(), operation);
                    return ready(request, operation, purpose, System.currentTimeMillis() + 300_000L, cancelled);
                });
    }

    private Async<Transfer> ready(ControllerRequest request, ControllerOperation operation, Purpose purpose, long deadline,
                                  BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) return Async.failed(new Async.Cancellation());
        if (System.currentTimeMillis() >= deadline) return Async.failed(new IllegalStateException("The Original Controller Transfer Is Still Preparing"));
        return workspace.content("files-ready", operation, ControllerOperation.class, Ready.class).thenCompose(ready -> {
            if (!BackupTransferModels.same(operation, ready.operation())) throw new IllegalStateException("The Controller Transfer Receipt Changed");
            Descriptor descriptor = ready.descriptor();
            if (descriptor != null) {
                if (descriptor.purpose() != purpose || Long.parseLong(descriptor.expiresAt()) <= System.currentTimeMillis()) {
                    throw new IllegalStateException("The Controller Transfer Is No Longer Available");
                }
                return Async.completed(new Transfer(request, descriptor));
            }
            if (ready.operation().terminal()) return Async.failed(new IllegalStateException("The Controller Could Not Prepare The Transfer"));
            Async<Void> interval = Async.pending();
            interval.onCancel(scheduler.schedule(() -> interval.complete(null), Duration.ofMillis(250))::cancel);
            return interval.thenCompose(ignored -> ready(request, operation, purpose, deadline, cancelled));
        });
    }

    private void abandon(Descriptor descriptor, long offset) {
        if (!workspace.currentTarget()) return;
        Control close = new Control(descriptor.operation(), descriptor.transferId(), BackupTransferModels.Kind.CLOSE, Long.toString(offset), false);
        workspace.content("files-transfer", close, Control.class, BackupTransferModels.Reply.class);
    }

    private record Transfer(ControllerRequest request, Descriptor descriptor) { }
}
