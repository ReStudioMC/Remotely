package redxax.oxy.remotely.ui.server;

import restudio.rebase.resync.RetraceClient;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rebase.ui.worldmap.WorldMapPreview;
import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rebase.worldmap.WorldSurfaceChunk;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Request;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class HistoryOverlay {
    private static final int CAPACITY = 256;
    private final Map<UUID, Layer> layers = new LinkedHashMap<>();
    private final LinkedHashSet<ChunkCoord> dirty = new LinkedHashSet<>();
    private final RetraceClient client;
    private final BooleanSupplier admitted;
    private WorldMapRenderer renderer;
    private long revision;

    HistoryOverlay(RetraceClient client, BooleanSupplier admitted) {
        this.client = client;
        this.admitted = admitted;
    }

    private record Sample(WorldMapChunkSnapshot snapshot, WorldSurfaceChunk surface, boolean partial) {}

    private final class Layer {
        final Bounds bounds;
        final RecordedMap map;
        final int top;
        final Map<ChunkCoord, Sample> samples = new HashMap<>();
        final Map<ChunkCoord, Async<WorldMapChunkSnapshot>> pending = new HashMap<>();
        Cut target, loaded;
        long sampledRevision;
        Integer ceiling;
        Bounds window;
        boolean failed, limited;

        Layer(Bounds bounds, Cut cut, Bounds world) {
            this.bounds = bounds;
            top = world.maxY();
            map = new RecordedMap(client, cut, admitted, world);
            target = cut;
        }

        void cancelReads() {
            for (var read : pending.values()) read.cancel();
            pending.clear();
        }

        void close() {
            map.switchTo(null);
            dirty.addAll(samples.keySet());
            samples.clear();
            cancelReads();
        }

        Async<WorldMapChunkSnapshot> load(int x, int z, Integer height) {
            if (height != null) return map.loadedSlice(target.dimension(), x, z, height);
            var surface = map.loadedChunk(target.dimension(), x, z);
            if (bounds.maxY() == top || !map.supportsLiveSlices()) return surface;
            Cut requested = target;
            return surface.thenCompose(snapshot -> {
                if (requested.equals(map.cut) && snapshot != null) {
                    for (int dz = Math.max(0, bounds.minZ() - (z << 4)); dz <= Math.min(15, bounds.maxZ() - (z << 4)); dz++) {
                        for (int dx = Math.max(0, bounds.minX() - (x << 4)); dx <= Math.min(15, bounds.maxX() - (x << 4)); dx++) {
                            if (snapshot.height(dx, dz) > bounds.maxY()) return map.loadedSlice(requested.dimension(), x, z, bounds.maxY());
                        }
                    }
                }
                return Async.completed(snapshot);
            });
        }

        void update(Bounds visible, Integer height) {
            map.flush();
            if (map.comparing()) return;
            if (!target.equals(map.cut)) {
                failed = true;
                return;
            }
            Integer y = height;
            if (height != null && height > bounds.maxY() && map.supportsLiveSlices()) y = bounds.maxY();
            if (height != null && height < bounds.minY()) {
                dirty.addAll(samples.keySet());
                samples.clear();
                cancelReads();
                loaded = target;
                limited = false;
                window = null;
                return;
            }
            boolean fresh = !target.equals(loaded) || !Objects.equals(y, ceiling);
            if (fresh && !failed && y == null && ceiling == null && bounds.maxY() == top && visible.equals(window) && pending.isEmpty()) {
                var updates = map.changesSince(sampledRevision);
                if (updates != null) {
                    for (var snapshot : updates) {
                        var pos = new ChunkCoord(snapshot.chunkX(), snapshot.chunkZ());
                        if (samples.containsKey(pos)) pending.put(pos, Async.completed(snapshot));
                    }
                    loaded = target;
                    sampledRevision = map.revision();
                    fresh = false;
                }
            }
            if (fresh || !visible.equals(window)) {
                var wanted = visibleChunks(visible, bounds);
                int columns = (Math.min(visible.maxX(), bounds.maxX()) >> 4) - (Math.max(visible.minX(), bounds.minX()) >> 4) + 1;
                int rows = (Math.min(visible.maxZ(), bounds.maxZ()) >> 4) - (Math.max(visible.minZ(), bounds.minZ()) >> 4) + 1;
                limited = !wanted.isEmpty() && (long) columns * rows > CAPACITY;
                if (fresh) {
                    cancelReads();
                    failed = false;
                    if (!Objects.equals(y, ceiling)) {
                        dirty.addAll(samples.keySet());
                        samples.clear();
                    }
                }
                samples.keySet().removeIf(pos -> {
                    if (wanted.contains(pos)) return false;
                    dirty.add(pos);
                    return true;
                });
                pending.entrySet().removeIf(entry -> {
                    if (wanted.contains(entry.getKey())) return false;
                    entry.getValue().cancel();
                    return true;
                });
                loaded = target;
                sampledRevision = map.revision();
                ceiling = y;
                window = visible;
                for (var pos : wanted) {
                    if (!fresh && (samples.containsKey(pos) || pending.containsKey(pos))) continue;
                    pending.put(pos, load(pos.chunkX(), pos.chunkZ(), y));
                }
                map.flush();
            }
            if (pending.isEmpty()) return;
            var iterator = pending.entrySet().iterator();
            int budget = 32;
            while (iterator.hasNext() && budget > 0) {
                var entry = iterator.next();
                if (!entry.getValue().isDone()) continue;
                iterator.remove();
                var pos = entry.getKey();
                var snapshot = entry.getValue().getNow(null);
                var old = samples.get(pos);
                boolean partial = map.missingLayer(y == null ? bounds.maxY() : y, pos.chunkX(), pos.chunkZ());
                if (partial) failed = true;
                if (snapshot == null || partial && !snapshot.hasTerrain()
                    || y == null && !map.hint(pos.chunkX() << 4, pos.chunkZ() << 4).isBlank()) {
                    failed = true;
                    if (samples.remove(pos) != null) dirty.add(pos);
                    continue;
                }
                if (old != null && old.snapshot == snapshot) continue;
                budget--;
                WorldSurfaceChunk previous = old == null ? null : old.surface;
                var surface = snapshot.surface(target.authority().toString(), target.dimension(), ++revision, null, previous);
                samples.put(pos, new Sample(snapshot, surface, partial));
                if (previous != surface || old.partial != partial) dirty.add(pos);
            }
            if (budget == 0) FrameSchedule.request();
        }
    }

    static LinkedHashSet<ChunkCoord> visibleChunks(Bounds view, Bounds area) {
        int left = Math.max(view.minX(), area.minX()) >> 4, top = Math.max(view.minZ(), area.minZ()) >> 4;
        int right = Math.min(view.maxX(), area.maxX()) >> 4, bottom = Math.min(view.maxZ(), area.maxZ()) >> 4;
        var positions = new LinkedHashSet<ChunkCoord>();
        int cx = (left + right) >> 1, cz = (top + bottom) >> 1;
        if (left > right || top > bottom) return positions;
        for (int r = 0; positions.size() < CAPACITY; r++) {
            for (int z = Math.max(top, cz - r); z <= Math.min(bottom, cz + r); z++) {
                for (int x = Math.max(left, cx - r); x <= Math.min(right, cx + r); x++) {
                    if (Math.max(Math.abs(x - cx), Math.abs(z - cz)) != r) continue;
                    positions.add(new ChunkCoord(x, z));
                    if (positions.size() == CAPACITY) return positions;
                }
            }
            if (cx - r <= left && cx + r >= right && cz - r <= top && cz + r >= bottom) break;
        }
        return positions;
    }

    Request terrainRequest(UUID id, Request resolve) {
        Layer layer = layers.get(id);
        if (!client.retraceActions().contains(Action.SURFACE_SEEK)) return resolve;
        if (layer == null) return RecordedMap.seek(resolve, null, resolve.bounds());
        return RecordedMap.seek(resolve, layer.map, layer.bounds);
    }

    void put(UUID id, Bounds bounds, Cut target, Bounds world) {
        put(id, bounds, target, world, null);
    }

    void put(UUID id, Bounds bounds, Cut target, Bounds world, RecordedMap.Frame frame) {
        Layer layer = layers.get(id);
        if (layer != null && !layer.bounds.equals(bounds)) {
            remove(id);
            layer = null;
        }
        if (layer == null) {
            layer = new Layer(bounds, target, world);
            if (frame != null && frame.base() == null) layer.map.present(frame);
        } else if (!target.equals(layer.target)) {
            layer.target = target;
            if (frame == null) layer.map.compare(target);
            else layer.map.present(frame);
        }
        if (layers.size() > 1 && layers.containsKey(id)) {
            boolean found = false;
            for (var other : layers.values()) {
                if (other == layer) found = true;
                else if (found && HistoryRegions.overlaps(bounds, other.bounds)) {
                    dirty.addAll(layer.samples.keySet());
                    break;
                }
            }
        }
        layers.remove(id);
        layers.put(id, layer);
        FrameSchedule.request();
    }

    void remove(UUID id) {
        var old = layers.remove(id);
        if (old != null) old.close();
    }

    void clear() {
        for (var layer : layers.values()) layer.close();
        layers.clear();
        if (renderer != null) for (var pos : dirty) renderer.preview(pos.chunkX(), pos.chunkZ(), null);
        dirty.clear();
        renderer = null;
    }

    String state(UUID id) {
        var layer = layers.get(id);
        if (layer == null) return "";
        if (layer.failed) return "Some Terrain Unavailable";
        if (!layer.target.equals(layer.loaded) || !layer.pending.isEmpty()) return "Loading";
        return layer.limited ? "Zoom In For Full Preview" : "";
    }

    void update(WorldMapRenderer current, Bounds visible, Integer y) {
        if (current != renderer) {
            renderer = current;
            for (var layer : layers.values()) dirty.addAll(layer.samples.keySet());
        }
        for (var layer : layers.values()) layer.update(visible, y);
        if (dirty.isEmpty()) return;
        for (var pos : dirty) {
            WorldMapPreview patch = null;
            for (var layer : layers.values()) {
                Sample sample = layer.samples.get(pos);
                if (sample == null) continue;
                if (patch == null) patch = new WorldMapPreview();
                paint(patch, sample.surface, layer.bounds, sample.partial);
            }
            renderer.preview(pos.chunkX(), pos.chunkZ(), patch);
        }
        dirty.clear();
    }

    static void paint(WorldMapPreview patch, WorldSurfaceChunk surface, Bounds b) {
        paint(patch, surface, b, false);
    }

    private static void paint(WorldMapPreview patch, WorldSurfaceChunk surface, Bounds b, boolean partial) {
        int x = surface.chunkX() << 4, z = surface.chunkZ() << 4;
        for (int dz = Math.max(0, b.minZ() - z); dz <= Math.min(15, b.maxZ() - z); dz++) {
            for (int dx = Math.max(0, b.minX() - x); dx <= Math.min(15, b.maxX() - x); dx++) {
                int index = dz * 16 + dx;
                var column = surface.column(index);
                if (!partial || column.blockId() != null) patch.paint(index, column, b.minY(), b.maxY());
            }
        }
    }
}
