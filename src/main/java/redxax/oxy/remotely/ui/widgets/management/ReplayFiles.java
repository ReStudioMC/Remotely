package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.rebase.resync.RetraceClient;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.HostActionHandler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.ReplayBundle;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bundle;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Part;
import restudio.resync.protocol.Retrace.Pin;
import restudio.resync.protocol.Retrace.Read;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;

final class ReplayFiles {
    private final RetraceClient client;
    private final UUID recording;
    private int index;
    private long size;

    ReplayFiles(RetraceClient client, UUID recording) {
        this.client = client;
        this.recording = recording;
    }

    private static HostActionHandler host() { return ScreenManager.getInstance().getHostActionHandler(); }
    static boolean canOpen() { return host().supportsFileRanges(); }

    static Async<ReplayBundle.Reader> select(UUID player) {
        Async<ReplayBundle.Reader> result = Async.pending();
        var selection = host().openFile(ReplayBundle.MAX_BYTES);
        result.onCancel(selection::cancel);
        selection.whenComplete((file, failure) -> {
            if (failure != null) result.fail(failure);
            else if (file == null) result.complete(null);
            else {
                result.onCancel(file::close);
                Async.supplyAsync(() -> {
                    try {
                        var reader = new ReplayBundle.Reader(file.size(), new ReplayBundle.Source() {
                            @Override public byte[] read(long offset, int count) throws IOException { return file.read(offset, count); }
                            @Override public void close() { file.close(); }
                        });
                        if (player != null && !reader.header().player().equals(player)) throw new IllegalArgumentException("Choose Server Overview For This Recording");
                        reader.validate();
                        return reader;
                    } catch (IOException problem) {
                        throw new UncheckedIOException(problem);
                    }
                }).whenComplete((reader, problem) -> {
                    if (problem != null) {
                        file.close();
                        result.fail(problem);
                    } else if (!result.complete(reader)) reader.close();
                });
            }
        });
        return result;
    }

    private Async<Reply> request(Request request) {
        return client.retrace(request).thenApply(reply -> {
            if (reply.status() != Status.OK || reply.entries().size() != 1) {
                throw new IllegalStateException(reply.message().isBlank() ? "Recording Unavailable" : reply.message());
            }
            return reply;
        });
    }

    private Async<Dimension> discover() {
        return request(new Request(Action.DISCOVER, null, null, 0, 1, new Read())).thenApply(reply -> (Dimension) reply.entries().getFirst());
    }

    Async<Void> pin(int duration, boolean pinned) {
        return discover().thenCompose(world -> request(new Request(Action.PIN, world.cut(), world.scope(), 0, 1,
            new Pin(recording, 0, duration - 1L, pinned)))).thenApply(reply -> null);
    }

    private void requireExport() {
        if (!(client instanceof ReSyncFlowClient source) || !PlayerReplay.playback(source) || !client.retraceActions().contains(Action.EXPORT)) {
            throw new IllegalStateException("Recording Access Changed");
        }
    }

    Async<Void> export() {
        return host().prepareDownload(recording + ".replay", "application/octet-stream").thenCompose(sink -> sink == null ? Async.failed(new IllegalStateException("Export Cancelled")) :
            discover().thenCompose(world -> Async.<Void>repeat(() -> {
                requireExport();
                Bundle part = new Bundle(recording, index, false, new byte[0]);
                return request(new Request(Action.EXPORT, world.cut(), world.scope(), index, 1, part)).thenCompose(reply -> {
                    requireExport();
                    Bundle data = ((Part) reply.entries().getFirst()).bundle();
                    byte[] bytes = data.bytes();
                    size += bytes.length;
                    if (bytes.length == 0 || size > ReplayBundle.MAX_BYTES || ++index > 8192) throw new IllegalStateException("Invalid Recording Size");
                    return sink.append(bytes).thenApply(ignored -> data.last());
                });
            }, () -> null)).thenCompose(ignored -> {
                requireExport();
                return sink.finish();
            }).whenComplete((ignored, failure) -> {
                if (failure != null) sink.cancel();
            }).onCancel(sink::cancel));
    }

    Async<Void> restore(ReplayBundle.Reader reader) {
        return discover().thenCompose(world -> Async.repeat(() -> {
            byte[] bytes;
            try {
                bytes = reader.part(index);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            size += bytes.length;
            Bundle part = new Bundle(recording, index, size == reader.size(), bytes);
            return request(new Request(Action.RESTORE, world.cut(), world.scope(), index, 1, part)).thenApply(reply -> {
                Bundle result = ((Part) reply.entries().getFirst()).bundle();
                if (result.last() != part.last()) throw new IllegalArgumentException("Recording Transfer Changed");
                index++;
                return result.last();
            });
        }, () -> null));
    }
}
