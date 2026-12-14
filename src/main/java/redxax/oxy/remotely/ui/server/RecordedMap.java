package redxax.oxy.remotely.ui.server;

import restudio.rebase.resync.RetraceClient;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rebase.ui.worldmap.WorldMapDataProvider;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Projection;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;
import restudio.resync.protocol.Retrace.SurfaceCell;
import restudio.resync.protocol.Retrace.Surfaces;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

final class RecordedMap implements WorldMapDataProvider {
    private static final int CAPACITY = 512;
    private record Surface(long sequence, WorldMapChunkSnapshot snapshot, Coverage coverage) {}
    private record Read(ChunkCoord pos, Surface known, Async<WorldMapChunkSnapshot> result) {}
    private final RetraceClient client;
    final BooleanSupplier admitted;
    Cut cut;
    String coverage;
    private Cut target, previous;
    private Map<ChunkCoord, Surface> active = cache(), alternate = cache();
    private final Map<ChunkCoord, Read> pending = new LinkedHashMap<>();
    private final ArrayDeque<Read> queue = new ArrayDeque<>();
    private List<WorldMapChunkSnapshot> changes;
    private long revision;
    private volatile long epoch;
    private boolean evicted;
    private boolean comparingFailed;
    private int running;

    RecordedMap(RetraceClient client, Cut cut, BooleanSupplier admitted) {
        this.client = client;
        this.cut = cut;
        this.admitted = admitted;
    }

    private static Map<ChunkCoord, Surface> cache() { return new LinkedHashMap<>(128, .75f, true); }

    void switchTo(Cut value) {
        cancelRequests();
        cut = value;
        previous = null;
        coverage = null;
        active.clear();
        alternate.clear();
        evicted = false;
        changes = null;
        revision++;
    }

    boolean comparing() { return target != null; }

    void compare(Cut value) {
        if (target != null || value.equals(cut)) return;
        if (!cut.sameWorld(value) || evicted || active.isEmpty() || !client.retraceActions().contains(Action.SURFACES)) {
            switchTo(value);
            return;
        }
        cancelRequests();
        target = value;
        comparingFailed = false;
        if (!target.equals(previous)) alternate.clear();
        previous = target;
        for (var entry : active.entrySet()) {
            if (!alternate.containsKey(entry.getKey())) enqueue(entry.getKey(), entry.getValue());
        }
        flush();
    }

    private void commit() {
        if (comparingFailed) {
            target = null;
            coverage = "Could Not Load The Other Time";
            FrameSchedule.request();
            return;
        }
        List<WorldMapChunkSnapshot> updated = new ArrayList<>();
        coverage = null;
        for (var entry : active.entrySet()) {
            Surface next = alternate.get(entry.getKey());
            if (next == null) {
                switchTo(target);
                return;
            }
            if (entry.getValue().snapshot != next.snapshot) updated.add(next.snapshot);
        }
        previous = cut;
        cut = target;
        target = null;
        var old = active;
        active = alternate;
        alternate = old;
        for (var surface : active.values()) note(surface.coverage);
        changes = List.copyOf(updated);
        revision++;
        FrameSchedule.request();
    }

    void cancelRequests() {
        epoch++;
        running = 0;
        target = null;
        queue.clear();
        var reads = List.copyOf(pending.values());
        pending.clear();
        for (Read read : reads) read.result.cancel();
    }

    @Override public long revision() { return revision; }
    @Override public List<WorldMapChunkSnapshot> changesSince(long from) { return from == revision - 1 ? changes : null; }
    @Override public boolean supportsLoadedChunks() { return true; }
    @Override public boolean supportsSurfaceLighting() { return true; }
    @Override public Async<WorldMapChunkSnapshot> loadedChunk(String world, int x, int z) { return chunk(world, x, z, 0); }

    @Override public Async<WorldMapChunkSnapshot> chunk(String world, int x, int z, int priority) {
        if (cut == null || !cut.dimension().equals(world) || !admitted.getAsBoolean()) return Async.completed(null);
        var pos = new ChunkCoord(x, z);
        var current = active.get(pos);
        if (current != null) return Async.completed(current.snapshot);
        if (target != null) return Async.completed(null);
        var read = pending.get(pos);
        if (read == null) read = enqueue(pos, alternate.get(pos));
        Async<WorldMapChunkSnapshot> reply = Async.pending();
        read.result.whenComplete((snapshot, failure) -> {
            if (failure != null) reply.fail(failure);
            else reply.complete(snapshot);
        });
        return reply;
    }

    private Read enqueue(ChunkCoord pos, Surface known) {
        Read read = new Read(pos, known, Async.pending());
        pending.put(pos, read);
        queue.add(read);
        return read;
    }

    void flush() {
        if (cut == null || !admitted.getAsBoolean()) return;
        Cut selected = target == null ? cut : target;
        boolean batch = client.retraceActions().contains(Action.SURFACES);
        while (!queue.isEmpty() && running < (batch ? 3 : 12)) {
            if (!batch) single(selected, queue.removeFirst(), epoch);
            else {
                List<Read> reads = new ArrayList<>();
                while (!queue.isEmpty() && reads.size() < Retrace.MAX_SURFACES) reads.add(queue.removeFirst());
                fetch(selected, reads, epoch);
            }
        }
        if (target != null && pending.isEmpty()) commit();
    }

    private void single(Cut selected, Read read, long token) {
        running++;
        var pos = read.pos;
        new RetraceProjection(client, selected, Action.SURFACE, pos.chunkX(), 0, pos.chunkZ(), () -> token == epoch && admitted.getAsBoolean())
            .surface().whenComplete((snapshot, failure) -> {
                if (token != epoch) return;
                running--;
                finish(read, snapshot == null ? null : new Surface(0, snapshot, Coverage.COMPLETE), failure);
                FrameSchedule.request();
            });
    }

    private void fetch(Cut selected, List<Read> reads, long token) {
        int left = Integer.MAX_VALUE, top = left, right = Integer.MIN_VALUE, bottom = right;
        List<SurfaceCell> cells = new ArrayList<>(reads.size());
        for (Read read : reads) {
            int x = read.pos.chunkX(), z = read.pos.chunkZ();
            left = Math.min(left, x);
            right = Math.max(right, x);
            top = Math.min(top, z);
            bottom = Math.max(bottom, z);
            long known = read.known == null ? 0 : read.known.sequence;
            cells.add(new SurfaceCell(x, z, known <= selected.sequence() ? known : 0));
        }
        var bounds = new Bounds(left << 4, 0, top << 4, (right << 4) + 15, 0, (bottom << 4) + 15);
        var request = new Request(Action.SURFACES, selected, bounds, 0, cells.size(), new Surfaces(cells));
        running++;
        client.retrace(request).thenApplyAsync(reply -> {
            if (reply.status() != Status.OK || reply.entries().isEmpty()) throw new IllegalStateException("Recorded Terrain Unavailable");
            List<Surface> result = new ArrayList<>();
            for (var entry : reply.entries()) {
                Projection p = (Projection) entry;
                Read read = reads.get(result.size());
                if (p.coverage() != Coverage.COMPLETE) result.add(new Surface(0, WorldMapChunkSnapshot.empty(p.x(), p.z()), p.coverage()));
                else if (p.size() != 0) result.add(new Surface(p.sequence(), RetraceProjection.decode(p.bytes(), p.x(), p.z()), p.coverage()));
                else if (!p.last()) result.add(null);
                else if (read.known != null && read.known.sequence == p.sequence()) result.add(read.known);
                else throw new IllegalStateException("Unknown Recorded Surface");
            }
            return result;
        }).whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            if (token != epoch || !admitted.getAsBoolean()) return;
            running--;
            if (failure != null) {
                for (Read read : reads) finish(read, null, failure);
            } else {
                for (int i = reads.size() - 1; i >= result.size(); i--) queue.addFirst(reads.get(i));
                for (int i = 0; i < result.size(); i++) {
                    if (result.get(i) == null) single(selected, reads.get(i), token);
                    else finish(reads.get(i), result.get(i), null);
                }
            }
            FrameSchedule.request();
        }));
    }

    private void finish(Read read, Surface surface, Throwable failure) {
        if (!pending.remove(read.pos, read)) return;
        if (failure != null || surface == null) {
            if (target != null) comparingFailed = true;
            coverage = "Incomplete Map • Chunk Unavailable";
            read.result.fail(failure == null ? new IllegalStateException(coverage) : failure);
            return;
        }
        var store = target == null ? active : alternate;
        store.put(read.pos, surface);
        if (store.size() > CAPACITY) {
            store.remove(store.keySet().iterator().next());
            if (target == null) evicted = true;
        }
        if (target == null) note(surface.coverage);
        read.result.complete(surface.snapshot);
    }

    private void note(Coverage value) {
        if (value != Coverage.COMPLETE) coverage = "Some Terrain Was Not Recorded At This Time";
    }
}
