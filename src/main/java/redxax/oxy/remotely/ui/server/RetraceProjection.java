package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import restudio.rebase.resync.RetraceClient;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Projection;
import restudio.resync.protocol.Retrace.Read;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;
import restudio.resync.protocol.RetraceSection;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.function.BooleanSupplier;

final class RetraceProjection {
    private final RetraceClient client;
    private final Cut cut;
    private final Action action;
    private final Bounds bounds;
    private final BooleanSupplier active;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private int part;
    private long tick, revision;
    private Coverage coverage = Coverage.COMPLETE;

    RetraceProjection(RetraceClient client, Cut cut, Action action, int x, int y, int z, BooleanSupplier active) {
        this.client = client;
        this.cut = cut;
        this.action = action;
        this.active = active;
        int bx = Math.multiplyExact(x, 16), by = Math.multiplyExact(y, 16), bz = Math.multiplyExact(z, 16);
        bounds = new Bounds(bx, by, bz, bx + 15, action == Action.SURFACE ? 0 : by + 15, bz + 15);
    }

    private Async<byte[]> fetch(long after) {
        if (!active.getAsBoolean() || part >= 64) return Async.failed(new IllegalStateException("Historical Projection Unavailable"));
        Request request = new Request(action, cut, bounds, after, 1, new Read());
        return client.retrace(request).thenCompose(reply -> {
            if (!active.getAsBoolean()) throw new IllegalStateException("History Access Changed");
            if (reply.status() != Status.OK) throw new IllegalStateException(projectionFailure(reply.coverage(), reply.message()));
            if (reply.entries().isEmpty()) {
                if (part == 0 && reply.next() == 0 && absent(reply.coverage())) return Async.completed(null);
                throw new IllegalStateException(projectionFailure(reply.coverage(), reply.message()));
            }
            if (reply.entries().size() != 1 || !(reply.entries().getFirst() instanceof Projection data)) {
                throw new IllegalArgumentException("Invalid Historical Projection");
            }
            if (data.part() != part || data.last() != (reply.next() == 0) || part > 0 && (data.tick() != tick || data.sequence() != revision)) {
                throw new IllegalArgumentException("Invalid Historical Projection");
            }
            if (part == 0 && data.last() && absent(data.coverage())) return Async.completed(null);
            if (data.coverage() != Coverage.COMPLETE || reply.coverage() != Coverage.COMPLETE) {
                throw new IllegalStateException(projectionFailure(data.coverage() != Coverage.COMPLETE ? data.coverage() : reply.coverage(), reply.message()));
            }
            tick = data.tick();
            revision = data.sequence();
            byte[] bytes = data.bytes();
            if (bytes.length == 0 || bytes.length > RetraceSection.MAX_BYTES - buffer.size()) throw new IllegalArgumentException("Invalid Projection Length");
            if (part++ == 0 && data.last()) return Async.completed(bytes);
            buffer.write(bytes, 0, bytes.length);
            return data.last() ? Async.completed(buffer.toByteArray()) : fetch(reply.next());
        });
    }

    private boolean absent(Coverage value) {
        if (value != Coverage.EMPTY && !(action == Action.SURFACE && (value == Coverage.UNSEEN || value == Coverage.GAP))) return false;
        coverage = value == Coverage.EMPTY ? Coverage.UNSEEN : value;
        return true;
    }

    Coverage coverage() { return coverage; }

    private static String projectionFailure(Coverage coverage, String detail) {
        if (!detail.isBlank()) return detail;
        return switch (coverage) {
            case GAP -> "The Recorded Area Has Gaps";
            case UNSEEN -> "This Area Was Not Recorded";
            case HIDDEN -> "This Area Requires More Access";
            case STALE -> "This History Selection Has Expired";
            default -> "Historical Projection Unavailable";
        };
    }

    long revision() { return revision; }

    Async<RetraceSection> section() {
        return fetch(0).thenApplyAsync(bytes -> bytes == null ? null : RetraceSection.decode(bytes));
    }

    Async<WorldMapChunkSnapshot> surface() {
        int x = bounds.minX() >> 4, z = bounds.minZ() >> 4;
        Async<WorldMapChunkSnapshot> decoded = fetch(0).thenApplyAsync(bytes -> decode(bytes, x, z));
        Async<WorldMapChunkSnapshot> result = Async.pending();
        result.onCancel(decoded::cancel);
        decoded.whenComplete((snapshot, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!active.getAsBoolean()) result.cancel();
            else if (failure != null) result.fail(failure);
            else result.complete(snapshot);
        }));
        return result;
    }

    static WorldMapChunkSnapshot decode(byte[] bytes, int x, int z) {
        if (bytes == null) return WorldMapChunkSnapshot.empty(x, z);
        ByteBuffer input = ByteBuffer.wrap(bytes);
        WorldMapChunkSnapshot snapshot = ReSyncWorldMapDataProvider.decodeChunk(input);
        if (snapshot.chunkX() != x || snapshot.chunkZ() != z || input.hasRemaining()) throw new IllegalArgumentException("Invalid Historical Chunk");
        return snapshot;
    }
}
