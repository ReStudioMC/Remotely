package redxax.oxy.remotely.ui.server;

import restudio.rebase.resync.RetraceClient;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rebase.ui.worldmap.WorldMapDataProvider;
import restudio.rebase.worldmap.DimensionDescriptor.HeightBounds;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Compare;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Projection;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Seek;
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
    private static final int STAMPS = 8192;
    private record Surface(long sequence, WorldMapChunkSnapshot snapshot, Coverage coverage) {}
    private record Read(ChunkCoord pos, Surface known, Async<WorldMapChunkSnapshot> result) {}
    private final RetraceClient client;
    private final RecordedLayers layers;
    final BooleanSupplier admitted;
    Cut cut;
    private static final String UNSEEN = "Unrecorded Chunks";
    private static final String GAP = "Terrain Gaps";
    private static final String FAILED = "Terrain Load Failed";
    private final LinkedHashMap<ChunkCoord, String> missing = new LinkedHashMap<>();
    private int minX, minZ, maxX, maxZ;
    private boolean coverageDirty;
    private String visibleWarning;
    private Cut target, previous;
    private Bounds extent;
    private Map<ChunkCoord, Surface> active = cache(), alternate = cache();
    private final Map<ChunkCoord, Surface> retired = cache();
    private final Map<ChunkCoord, Surface> staged = cache();
    private final List<Async<?>> requests = new ArrayList<>();
    private final Map<ChunkCoord, Read> pending = new LinkedHashMap<>();
    private final Map<ChunkCoord, Read> deferred = new LinkedHashMap<>();
    private final ArrayDeque<Read> queue = new ArrayDeque<>();
    private final ArrayDeque<List<WorldMapChunkSnapshot>> changes = new ArrayDeque<>();
    private final ArrayDeque<Frame> reverse = new ArrayDeque<>();
    private int retainedUpdates, retainedReverse;
    private long revision;
    private volatile long epoch;
    private boolean evicted;
    private boolean comparingFailed, patching;
    private int running;

    RecordedMap(RetraceClient client, Cut cut, BooleanSupplier admitted) {
        this(client, cut, admitted, null);
    }

    RecordedMap(RetraceClient client, Cut cut, BooleanSupplier admitted, Bounds scope) {
        layers = scope != null && client.retraceActions().contains(Action.SECTIONS) ? new RecordedLayers(client, cut, scope, admitted) : null;
        this.client = client;
        this.cut = cut;
        this.admitted = admitted;
    }

    private static Map<ChunkCoord, Surface> cache() { return new LinkedHashMap<>(128, .75f, true); }

    void switchTo(Cut value) {
        discardRequests(false);
        cut = value;
        if (layers != null) layers.reset(value);
        previous = null;
        missing.clear();
        comparingFailed = false;
        extent = null;
        active.clear();
        retired.clear();
        alternate.clear();
        evicted = false;
        clearReverse();
        publish(null);
    }

    boolean comparing() { return target != null; }

    void compare(Cut value) {
        if (value.equals(target)) return;
        if (value.equals(cut)) {
            if (target != null) cancelRequests();
            comparingFailed = false;
            return;
        }
        if (active.isEmpty() && retired.isEmpty() && cut.sameWorld(value)) {
            discardRequests(true);
            cut = value;
            if (layers != null) layers.reset(value);
            comparingFailed = false;
            refreshRequests();
            return;
        }
        if (!cut.sameWorld(value) || active.isEmpty() || !client.retraceActions().contains(Action.SURFACES)) {
            switchTo(value);
            return;
        }
        if (target == null && !evicted && !reverse.isEmpty()) {
            var frame = rewind(value);
            if (frame != null) {
                present(frame);
                return;
            }
        }
        discardRequests(true);
        target = value;
        comparingFailed = false;
        boolean back = target.equals(previous);
        if (!back) alternate.clear();
        previous = target;
        alternate.keySet().retainAll(active.keySet());
        if (!back && !evicted && client.retraceActions().contains(Action.SURFACE_PATCH)) patch(value, epoch);
        else batches();
    }

    private Frame rewind(Cut value) {
        Cut source = cut;
        Bounds area = extent();
        var updates = new LinkedHashMap<ChunkCoord, Surface>();
        for (var frame : reverse) {
            if (!source.equals(frame.base) || !frame.covers(area)) break;
            updates.putAll(frame.updates);
            source = frame.target;
            if (source.equals(value)) return new Frame(value, cut, area, updates);
        }
        return null;
    }

    private void batches() {
        if (alternate.isEmpty() && (evicted || active.size() + retired.size() > batchSize())) {
            previous = null;
            alternate = active;
            active = cache();
            retired.clear();
            extent = null;
            missing.clear();
            clearReverse();
            advance(null);
            return;
        }
        for (var entry : active.entrySet()) {
            if (!alternate.containsKey(entry.getKey())) enqueue(entry.getKey(), entry.getValue());
        }
        if (!evicted) retired.forEach(this::enqueue);
        flush();
    }

    private int batchSize() {
        return client.retraceActions().contains(Action.SURFACE_SEEK) ? Retrace.MAX_SURFACES : Retrace.LEGACY_SURFACES;
    }

    private Bounds extent() {
        if (extent != null) return extent;
        int left = Integer.MAX_VALUE, top = left, right = Integer.MIN_VALUE, bottom = right;
        for (var positions : List.of(active.keySet(), retired.keySet(), pending.keySet())) {
            for (var pos : positions) {
                left = Math.min(left, pos.chunkX());
                right = Math.max(right, pos.chunkX());
                top = Math.min(top, pos.chunkZ());
                bottom = Math.max(bottom, pos.chunkZ());
            }
        }
        return extent = new Bounds(left << 4, 0, top << 4, (right << 4) + 15, 0, (bottom << 4) + 15);
    }

    record Frame(Cut target, Cut base, Bounds bounds, Map<ChunkCoord, Surface> updates) {
        boolean covers(Bounds area) {
            return updates != null && bounds.contains(area.minX(), 0, area.minZ()) && bounds.contains(area.maxX(), 0, area.maxZ());
        }

        static Frame decode(Request request, Reply reply) {
            if (reply.status() != Status.OK || reply.entries().isEmpty()) return null;
            var target = ((Dimension) reply.entries().getFirst()).cut();
            if (!(request.params() instanceof Seek seek)) return new Frame(target, null, null, null);
            return new Frame(target, seek.base(), request.bounds(), decodeUpdates(reply));
        }
    }

    static Request seek(Request resolve, RecordedMap map, Bounds visible) {
        var filter = (Retrace.Filter) resolve.params();
        boolean patch = map != null && !map.active.isEmpty() && !map.evicted && map.cut.sameWorld(resolve.cut());
        if (!patch && map != null) return resolve;
        var area = patch ? map.extent() : visible;
        var bounds = new Bounds(Math.min(area.minX(), visible.minX()) & ~15, 0, Math.min(area.minZ(), visible.minZ()) & ~15,
            Math.max(area.maxX(), visible.maxX()) | 15, 0, Math.max(area.maxZ(), visible.maxZ()) | 15);
        return new Request(Action.SURFACE_SEEK, resolve.cut(), bounds, 0, patch ? Retrace.MAX_SURFACES + 1 : 26,
            new Seek(patch ? map.cut : null, filter.first(), filter.until()));
    }

    private static Map<ChunkCoord, Surface> decodeUpdates(Reply reply) {
        if (reply.status() != Status.OK || reply.coverage() != Coverage.COMPLETE) return null;
        var updates = new LinkedHashMap<ChunkCoord, Surface>();
        for (var entry : reply.entries()) {
            if (!(entry instanceof Projection p)) continue;
            var snapshot = p.coverage() == Coverage.COMPLETE ? RetraceProjection.decode(p.bytes(), p.x(), p.z())
                : WorldMapChunkSnapshot.empty(p.x(), p.z());
            updates.put(new ChunkCoord(p.x(), p.z()), new Surface(p.sequence(), snapshot, p.coverage()));
        }
        return updates;
    }

    void present(Frame frame) {
        if (frame.base == null) {
            if (active.isEmpty() && cut.equals(frame.target) && frame.updates != null) {
                active.putAll(frame.updates);
                active.forEach((pos, surface) -> note(pos, surface.coverage));
            } else compare(frame.target);
            return;
        }
        if (!cut.equals(frame.base) || cut.equals(frame.target) || evicted || active.isEmpty()) {
            compare(frame.target);
            return;
        }
        var area = extent();
        boolean covered = frame.covers(area);
        if (!covered || target != null) discardRequests(true);
        target = previous = frame.target;
        comparingFailed = false;
        alternate.clear();
        if (frame.updates == null) batches();
        else if (!covered) {
            active.forEach((pos, surface) -> stage(frame, pos, surface, alternate));
            retired.forEach((pos, surface) -> stage(frame, pos, surface, staged));
            flush();
        } else {
            apply(frame.updates, frame.bounds);
            if (!pending.isEmpty()) {
                for (var entry : frame.updates.entrySet()) {
                    Read read = pending.get(entry.getKey());
                    if (read == null) continue;
                    queue.remove(read);
                    finish(read, entry.getValue(), null);
                }
            }
        }
    }

    private void stage(Frame frame, ChunkCoord pos, Surface surface, Map<ChunkCoord, Surface> destination) {
        if (frame.bounds.contains(pos.chunkX() << 4, 0, pos.chunkZ() << 4)) destination.put(pos, frame.updates.getOrDefault(pos, surface));
        else enqueue(pos, surface);
    }

    private void patch(Cut value, long token) {
        var request = new Request(Action.SURFACE_PATCH, value, extent(), 0, batchSize(), new Compare(cut));
        patching = true;
        var operation = client.retrace(request).thenApplyAsync(RecordedMap::decodeUpdates);
        requests.add(operation);
        operation.whenComplete((updates, failure) -> ScreenManager.getInstance().execute(() -> {
            if (epoch != token || !admitted.getAsBoolean()) return;
            requests.remove(operation);
            patching = false;
            if (failure != null || updates == null) {
                batches();
                return;
            }
            apply(updates, request.bounds());
        }));
    }

    private void apply(Map<ChunkCoord, Surface> updates, Bounds bounds) {
        var before = new LinkedHashMap<ChunkCoord, Surface>();
        var updated = new ArrayList<WorldMapChunkSnapshot>();
        boolean reversible = true;
        for (var entry : updates.entrySet()) {
            var pos = entry.getKey();
            Surface next = entry.getValue();
            Surface old = active.replace(pos, next);
            if (old == null) {
                reversible = false;
                if (retired.replace(pos, new Surface(next.sequence, null, next.coverage)) == null && !pending.containsKey(pos)) {
                    if (active.size() >= CAPACITY) continue;
                    active.put(pos, next);
                    extent = null;
                }
            } else before.put(pos, old);
            note(pos, next.coverage);
            if (old == null || old.sequence != next.sequence || old.coverage != next.coverage) updated.add(next.snapshot);
        }
        if (!reversible) clearReverse();
        else {
            reverse.addFirst(new Frame(cut, target, bounds, before));
            retainedReverse += before.size();
            while (retainedReverse > 256 || reverse.size() > 64) retainedReverse -= reverse.removeLast().updates.size();
        }
        previous = null;
        advance(updated);
    }

    private void clearReverse() {
        reverse.clear();
        retainedReverse = 0;
    }

    private void commit() {
        if (comparingFailed) {
            target = null;
            staged.clear();
            refreshRequests();
            return;
        }
        List<WorldMapChunkSnapshot> updated = new ArrayList<>();
        missing.clear();
        for (var entry : active.entrySet()) {
            Surface next = alternate.get(entry.getKey());
            if (next == null) {
                switchTo(target);
                return;
            }
            if (entry.getValue().snapshot != next.snapshot) updated.add(next.snapshot);
        }
        retired.clear();
        for (var entry : staged.entrySet()) {
            var next = entry.getValue();
            if (next.snapshot != null) updated.add(next.snapshot);
            retired.put(entry.getKey(), new Surface(next.sequence, null, next.coverage));
            note(entry.getKey(), next.coverage);
        }
        staged.clear();
        clearReverse();
        previous = cut;
        var old = active;
        active = alternate;
        alternate = old;
        active.forEach((pos, surface) -> note(pos, surface.coverage));
        advance(updated);
    }

    private void advance(List<WorldMapChunkSnapshot> updated) {
        cut = target;
        if (layers != null) layers.reset(target);
        target = null;
        publish(evicted || updated == null ? null : List.copyOf(updated));
        evicted = false;
        resumeReads();
    }

    private void publish(List<WorldMapChunkSnapshot> updated) {
        if (updated == null) {
            changes.clear();
            retainedUpdates = 0;
        } else {
            changes.addLast(updated);
            retainedUpdates += updated.size();
            while (changes.size() > 1 && (retainedUpdates > CAPACITY || changes.size() > 16))
                retainedUpdates -= changes.removeFirst().size();
        }
        revision++;
        FrameSchedule.request();
    }

    void cancelRequests() {
        boolean interrupted = !pending.isEmpty() || !deferred.isEmpty();
        discardRequests(false);
        if (interrupted) refreshRequests();
    }

    private void refreshRequests() {
        publish(List.of());
        resumeReads();
    }

    private void resumeReads() {
        if (deferred.isEmpty()) return;
        var reads = List.copyOf(deferred.values());
        deferred.clear();
        for (Read read : reads) {
            var surface = active.get(read.pos);
            if (surface != null) read.result.complete(surface.snapshot);
            else {
                extent = null;
                pending.put(read.pos, read);
                queue.add(read);
            }
        }
        FrameSchedule.request();
    }

    private void discardRequests(boolean moving) {
        if (moving && target == null) {
            deferred.putAll(pending);
            pending.clear();
        } else if (!moving && !deferred.isEmpty()) {
            var waiting = List.copyOf(deferred.values());
            deferred.clear();
            for (Read read : waiting) read.result.cancel();
        }
        epoch++;
        running = 0;
        patching = false;
        staged.clear();
        for (var request : List.copyOf(requests)) request.cancel();
        requests.clear();
        target = null;
        queue.clear();
        var reads = List.copyOf(pending.values());
        if (!reads.isEmpty()) extent = null;
        pending.clear();
        for (Read read : reads) read.result.cancel();
    }

    @Override public long revision() { return revision; }
    @Override public boolean preservesPendingChunks() { return true; }
    @Override public List<WorldMapChunkSnapshot> changesSince(long from) {
        long first = revision - changes.size();
        if (from < first || from > revision) return null;
        if (from == revision) return List.of();
        if (from == revision - 1) return changes.getLast();
        var merged = new LinkedHashMap<ChunkCoord, WorldMapChunkSnapshot>();
        for (var update : changes) {
            if (first++ < from) continue;
            for (var chunk : update) merged.put(new ChunkCoord(chunk.chunkX(), chunk.chunkZ()), chunk);
        }
        return List.copyOf(merged.values());
    }
    @Override public HeightBounds sliceBounds() { return layers == null ? null : layers.bounds; }
    @Override public boolean supportsLiveSlices() { return layers != null; }
    @Override public Async<WorldMapChunkSnapshot> loadedSlice(String world, int x, int z, int y) {
        if (layers == null || cut == null || !cut.dimension().equals(world) || !admitted.getAsBoolean()) return Async.completed(null);
        var pos = new ChunkCoord(x, z);
        var surface = active.get(pos);
        if (surface != null) return slice(pos, y, surface);
        return loadedChunk(world, x, z).thenCompose(snapshot -> {
            if (cut == null || !admitted.getAsBoolean()) return Async.completed(null);
            return slice(pos, y, active.get(pos));
        });
    }

    private Async<WorldMapChunkSnapshot> slice(ChunkCoord pos, int y, Surface surface) {
        boolean recorded = surface != null && surface.coverage == Coverage.COMPLETE;
        return layers.load(pos.chunkX(), pos.chunkZ(), y, recorded ? surface.snapshot : null, recorded ? surface.sequence : 0);
    }

    boolean missingLayer(int y, int chunkX, int chunkZ) { return layers != null && layers.missing(y, chunkX, chunkZ); }

    String layerWarning(int y, Bounds visible) { return layers != null && layers.missing(y, visible) ? "Some Chunks Unrecorded At Y " + y : null; }

    @Override public boolean supportsLoadedChunks() { return true; }
    @Override public boolean supportsSurfaceLighting() { return true; }
    @Override public Async<WorldMapChunkSnapshot> loadedChunk(String world, int x, int z) { return chunk(world, x, z, 0); }

    @Override public Async<WorldMapChunkSnapshot> chunk(String world, int x, int z, int priority) {
        if (cut == null || !cut.dimension().equals(world) || !admitted.getAsBoolean()) return Async.completed(null);
        var pos = new ChunkCoord(x, z);
        var current = active.get(pos);
        if (current != null) return Async.completed(current.snapshot);
        Read read;
        if (target != null) read = deferred.computeIfAbsent(pos, key -> new Read(key, null, Async.pending()));
        else {
            read = pending.get(pos);
            if (read == null) read = enqueue(pos, alternate.get(pos));
        }
        Async<WorldMapChunkSnapshot> reply = Async.pending();
        read.result.whenComplete((snapshot, failure) -> {
            if (failure != null) reply.fail(failure);
            else reply.complete(snapshot);
        });
        return reply;
    }

    void focus(int x, int z) {
        if (target != null || cut == null) return;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx != 0 || dz != 0) prioritize(x + dx, z + dz);
            }
        }
        prioritize(x, z);
    }

    private void prioritize(int x, int z) {
        var pos = new ChunkCoord(x, z);
        if (active.containsKey(pos)) return;
        var read = pending.get(pos);
        if (read == null) read = enqueue(pos, alternate.get(pos));
        if (queue.remove(read)) queue.addFirst(read);
    }

    private Read enqueue(ChunkCoord pos, Surface known) {
        if (extent != null && !extent.contains(pos.chunkX() << 4, 0, pos.chunkZ() << 4)) extent = null;
        Read read = new Read(pos, known, Async.pending());
        pending.put(pos, read);
        queue.add(read);
        return read;
    }

    void flush() {
        if (cut == null || !admitted.getAsBoolean()) return;
        if (layers != null) layers.flush();
        if (patching) return;
        Cut selected = target == null ? cut : target;
        boolean batch = client.retraceActions().contains(Action.SURFACES);
        int size = batchSize();
        while (!queue.isEmpty() && running < (batch ? 3 : 12)) {
            if (!batch) single(selected, queue.removeFirst(), epoch);
            else {
                List<Read> reads = new ArrayList<>();
                while (!queue.isEmpty() && reads.size() < size) reads.add(queue.removeFirst());
                fetch(selected, reads, epoch);
            }
        }
        if (target != null && pending.isEmpty()) commit();
    }

    private void single(Cut selected, Read read, long token) {
        running++;
        var pos = read.pos;
        var projection = new RetraceProjection(client, selected, Action.SURFACE, pos.chunkX(), 0, pos.chunkZ(), () -> token == epoch && admitted.getAsBoolean());
        var operation = projection.surface();
        requests.add(operation);
        operation.whenComplete((snapshot, failure) -> {
                if (token != epoch) return;
                requests.remove(operation);
                running--;
                finish(read, snapshot == null ? null : new Surface(projection.revision(), snapshot, projection.coverage()), failure);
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
        var operation = client.retrace(request).thenApplyAsync(reply -> {
            if (reply.status() != Status.OK || reply.entries().isEmpty()) throw new IllegalStateException("Recorded Terrain Unavailable");
            List<Surface> result = new ArrayList<>();
            for (var entry : reply.entries()) {
                Projection p = (Projection) entry;
                Read read = reads.get(result.size());
                if (p.coverage() != Coverage.COMPLETE) result.add(read.known != null && read.known.coverage == p.coverage() ? read.known
                    : new Surface(0, WorldMapChunkSnapshot.empty(p.x(), p.z()), p.coverage()));
                else if (p.size() != 0) result.add(new Surface(p.sequence(), RetraceProjection.decode(p.bytes(), p.x(), p.z()), p.coverage()));
                else if (!p.last()) result.add(null);
                else if (read.known != null && read.known.sequence == p.sequence()) result.add(read.known);
                else throw new IllegalStateException("Unknown Recorded Surface");
            }
            return result;
        });
        requests.add(operation);
        operation.whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            if (token != epoch || !admitted.getAsBoolean()) return;
            requests.remove(operation);
            running--;
            if (failure != null) {
                for (Read read : reads) finish(read, null, failure);
            } else {
                for (int i = reads.size() - 1; i >= result.size(); i--) if (pending.get(reads.get(i).pos) == reads.get(i)) queue.addFirst(reads.get(i));
                for (int i = 0; i < result.size(); i++) {
                    if (pending.get(reads.get(i).pos) != reads.get(i)) continue;
                    if (result.get(i) == null) single(selected, reads.get(i), token);
                    else finish(reads.get(i), result.get(i), null);
                }
            }
            if (failure == null && token == epoch) flush();
            FrameSchedule.request();
        }));
    }

    private void finish(Read read, Surface surface, Throwable failure) {
        if (!pending.remove(read.pos, read)) return;
        if (failure != null || surface == null) {
            if (target != null) comparingFailed = true;
            else {
                extent = null;
                note(read.pos, null);
            }
            read.result.fail(failure == null ? new IllegalStateException(FAILED) : failure);
            return;
        }
        if (target != null && !active.containsKey(read.pos)) {
            staged.put(read.pos, surface);
            read.result.complete(surface.snapshot);
            return;
        }
        var store = target == null ? active : alternate;
        store.put(read.pos, surface);
        if (target == null) retired.remove(read.pos);
        if (store.size() > CAPACITY) {
            var pos = store.keySet().iterator().next();
            var old = store.remove(pos);
            if (target == null && !evicted) {
                if (retired.size() < STAMPS) retired.put(pos, new Surface(old.sequence, null, old.coverage));
                else {
                    extent = null;
                    retired.clear();
                    evicted = true;
                }
            }
        }
        if (target == null) note(read.pos, surface.coverage);
        read.result.complete(surface.snapshot);
    }

    private void note(ChunkCoord pos, Coverage value) {
        if (value == Coverage.COMPLETE) {
            if (!missing.isEmpty() && missing.remove(pos) != null) coverageDirty = true;
            return;
        }
        missing.put(pos, value == null ? FAILED : value == Coverage.UNSEEN ? UNSEEN : GAP);
        if (missing.size() > STAMPS + CAPACITY) missing.remove(missing.keySet().iterator().next());
        coverageDirty = true;
    }

    String warning(int left, int top, int right, int bottom) {
        if (target == null && comparingFailed) return "Time Change Failed";
        if (missing.isEmpty()) return null;
        if (!coverageDirty && left == minX && right == maxX && top == minZ && bottom == maxZ) return visibleWarning;
        minX = left;
        maxX = right;
        minZ = top;
        maxZ = bottom;
        coverageDirty = false;
        visibleWarning = null;
        for (var entry : missing.entrySet()) {
            ChunkCoord pos = entry.getKey();
            if (pos.chunkX() < left || pos.chunkX() > right || pos.chunkZ() < top || pos.chunkZ() > bottom) continue;
            if (visibleWarning == null || !UNSEEN.equals(entry.getValue())) visibleWarning = entry.getValue();
            if (FAILED.equals(visibleWarning)) break;
        }
        return visibleWarning;
    }

    String hint(int x, int z) {
        if (missing.isEmpty()) return "";
        String issue = missing.get(new ChunkCoord(x >> 4, z >> 4));
        if (issue == null) return "";
        if (UNSEEN.equals(issue)) return "No Terrain Recorded Here Yet";
        if (GAP.equals(issue)) return "Terrain History Has A Gap Here";
        return FAILED;
    }
}
