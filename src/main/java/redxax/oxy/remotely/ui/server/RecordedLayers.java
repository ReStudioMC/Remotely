package redxax.oxy.remotely.ui.server;

import restudio.rebase.resync.RetraceClient;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rebase.worldmap.DimensionDescriptor.HeightBounds;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rebase.worldmap.WorldSurfaceChunk.Layer;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Projection;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;
import restudio.resync.protocol.Retrace.SurfaceCell;
import restudio.resync.protocol.Retrace.Surfaces;
import restudio.resync.protocol.RetraceSection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

final class RecordedLayers {
    private record Cell(int x, int y, int z, boolean projected) {
        Cell(int x, int y, int z) { this(x, y, z, false); }
    }
    private record Sample(Cut cut, long sequence, RetraceSection section, Coverage coverage, WorldMapChunkSnapshot projection) {
        Sample(Cut cut, long sequence, RetraceSection section, Coverage coverage) { this(cut, sequence, section, coverage, null); }
    }
    private record SliceKey(Cell column, Cut cut) {}
    private record Image(long sequence, WorldMapChunkSnapshot surface, WorldMapChunkSnapshot snapshot) {}
    private static final class Read {
        final Cell cell;
        final Sample known;
        final Async<Sample> result = Async.pending();
        int users;

        Read(Cell cell, Sample known) {
            this.cell = cell;
            this.known = known;
        }
    }
    private final RetraceClient client;
    private final BooleanSupplier admitted;
    private final boolean projected;
    private final LinkedHashMap<Cell, Sample> samples = new LinkedHashMap<>(128, .75f, true);
    private final LinkedHashMap<SliceKey, Image> images = new LinkedHashMap<>(128, .75f, true);
    private final LinkedHashMap<Cell, Read> queue = new LinkedHashMap<>();
    private final LinkedHashMap<ChunkCoord, Cell> ceilings = new LinkedHashMap<>();
    private final Map<ChunkCoord, Read> projecting = new HashMap<>();
    private final Map<Cell, Read> pending = new HashMap<>();
    private final List<Async<?>> running = new ArrayList<>();
    final HeightBounds bounds;
    private Cut cut;
    private final LinkedHashSet<Cell> missing = new LinkedHashSet<>();

    RecordedLayers(RetraceClient client, Cut cut, Bounds scope, BooleanSupplier admitted) {
        this.client = client;
        this.cut = cut;
        this.admitted = admitted;
        projected = client.retraceActions().contains(Action.SLICES);
        bounds = new HeightBounds(scope.minY(), scope.maxY() + 1);
    }

    static boolean buried(WorldMapChunkSnapshot surface, int x, int y, int z) {
        if (surface == null) return false;
        int localX = x & 15, localZ = z & 15;
        if (surface.blockId(localX, localZ) == null || y >= surface.height(localX, localZ)) return false;
        return surface.floorId(localX, localZ) == null || y < surface.floorHeight(localX, localZ);
    }

    void reset(Cut next) {
        var previous = cut;
        cut = next;
        missing.clear();
        queue.clear();
        projecting.clear();
        var tasks = List.copyOf(running);
        running.clear();
        for (var task : tasks) task.cancel();
        var reads = List.copyOf(pending.values());
        pending.clear();
        for (var read : reads) read.result.cancel();
        if (next == null || !next.sameWorld(previous)) {
            samples.clear();
            ceilings.clear();
            images.clear();
        }
    }

    boolean missing(int y, int chunkX, int chunkZ) {
        return missing.contains(new Cell(chunkX, y, chunkZ));
    }

    boolean missing(int y, Bounds visible) {
        for (Cell cell : missing) {
            if (cell.y == y && cell.x >= visible.minX() >> 4 && cell.z >= visible.minZ() >> 4 && cell.x <= visible.maxX() >> 4 && cell.z <= visible.maxZ() >> 4) return true;
        }
        return false;
    }

    Async<WorldMapChunkSnapshot> load(int x, int z, int y, WorldMapChunkSnapshot surface, long sequence) {
        var key = new SliceKey(new Cell(x, y, z), cut);
        var known = images.get(key);
        if (known != null) return Async.completed(known.snapshot);
        if (surface != null && below(surface, y)) return Async.completed(surface);
        var result = Async.<WorldMapChunkSnapshot>pending();
        if (projected && surface != null) {
            var pos = new ChunkCoord(x, z);
            var cell = new Cell(x, y, z, true);
            var exact = samples.get(cell);
            if (matches(exact, sequence, y)) return Async.completed(exact.projection);
            var prior = ceilings.get(pos);
            if (prior != null && prior.y > y) {
                var sample = samples.get(prior);
                if (matches(sample, sequence, y)) return Async.completed(sample.projection);
            }
            var loading = projecting.get(pos);
            if (loading != null && loading.cell.y > y && loading.cell.y - y < 16) {
                subscribe(loading, result);
                loading.result.whenComplete((sample, failure) -> {
                    if (result.isDone()) return;
                    if (failure != null) result.fail(failure);
                    else if (matches(sample, sequence, y)) result.complete(sample.projection);
                    else scan(cell, new Slice(key, surface), result);
                });
                return result;
            }
            scan(cell, new Slice(key, surface), result);
        } else scan(new Cell(x, y >> 4, z), new Slice(key, surface), result);
        return result;
    }

    private static boolean matches(Sample sample, long sequence, int y) {
        return sample != null && sample.sequence == sequence && sample.projection != null && below(sample.projection, y);
    }

    private static boolean below(WorldMapChunkSnapshot surface, int y) {
        for (int i = 0; i < 256; i++) if (surface.blockIds()[i] == null || surface.heights()[i] > y) return false;
        return true;
    }

    private void subscribe(Read read, Async<WorldMapChunkSnapshot> result) {
        read.users++;
        result.onCancel(() -> {
            if (--read.users == 0 && queue.remove(read.cell, read)) pending.remove(read.cell, read);
        });
    }

    private void scan(Cell cell, Slice slice, Async<WorldMapChunkSnapshot> result) {
        if (result.isDone()) return;
        var known = samples.get(cell);
        if (known != null && known.cut.equals(cut)) {
            accept(cell, known, slice, result);
            return;
        }
        var read = pending.computeIfAbsent(cell, key -> {
            var next = new Read(key, known != null && known.sequence <= cut.sequence() ? known : null);
            queue.put(key, next);
            return next;
        });
        subscribe(read, result);
        read.result.whenComplete((sample, failure) -> {
            if (failure != null) result.fail(failure);
            else if (!result.isDone()) {
                Image prior = !cell.projected && known != null && known.sequence == sample.sequence && sample.coverage == Coverage.COMPLETE && cell.y == slice.key.column.y >> 4
                    ? images.get(new SliceKey(slice.key.column, known.cut)) : null;
                if (prior != null && prior.surface == slice.surface && prior.sequence == sample.sequence) remember(slice.key, prior, result);
                else accept(cell, sample, slice, result);
            }
        });
    }

    private void accept(Cell cell, Sample sample, Slice slice, Async<WorldMapChunkSnapshot> result) {
        if (cell.projected) {
            if (sample.projection != null) {
                missing.remove(slice.key.column);
                result.complete(sample.projection);
            } else scan(new Cell(cell.x, cell.y >> 4, cell.z), slice, result);
            return;
        }
        if (sample.coverage != Coverage.COMPLETE) {
            missing.add(slice.key.column);
            if (missing.size() > 1024) missing.removeFirst();
            result.complete(slice.snapshot());
            return;
        }
        if (slice.add(sample.section, cell.y, slice.key.column.y, bounds.minY()) && cell.y > bounds.minY() >> 4) {
            scan(new Cell(cell.x, cell.y - 1, cell.z), slice, result);
            return;
        }
        remember(slice.key, new Image(cell.y == slice.key.column.y >> 4 ? sample.sequence : 0, slice.surface, slice.snapshot()), result);
    }

    private void remember(SliceKey key, Image image, Async<WorldMapChunkSnapshot> result) {
        missing.remove(key.column);
        images.put(key, image);
        if (images.size() > 192) images.pollFirstEntry();
        result.complete(image.snapshot);
    }

    void flush() {
        while (!queue.isEmpty() && running.size() < 3 && admitted.getAsBoolean()) {
            Cell first = queue.firstEntry().getKey();
            List<Read> reads = new ArrayList<>();
            var it = queue.values().iterator();
            while (it.hasNext() && reads.size() < 16) {
                var read = it.next();
                if (read.cell.y != first.y || read.cell.projected != first.projected) continue;
                it.remove();
                reads.add(read);
            }
            fetch(reads, first.y, first.projected);
        }
    }

    private void fetch(List<Read> reads, int y, boolean slice) {
        int left = Integer.MAX_VALUE, top = left, right = Integer.MIN_VALUE, bottom = right;
        List<SurfaceCell> cells = new ArrayList<>();
        for (var read : reads) {
            Cell c = read.cell;
            if (slice) projecting.put(new ChunkCoord(c.x, c.z), read);
            cells.add(new SurfaceCell(c.x, c.z, read.known == null || read.known.coverage != Coverage.COMPLETE ? 0 : read.known.sequence));
            left = Math.min(left, c.x);
            right = Math.max(right, c.x);
            top = Math.min(top, c.z);
            bottom = Math.max(bottom, c.z);
        }
        var area = new Bounds(left << 4, slice ? y : y << 4, top << 4, (right << 4) + 15, slice ? y : (y << 4) + 15, (bottom << 4) + 15);
        var request = new Request(slice ? Action.SLICES : Action.SECTIONS, cut, area, 0, cells.size(), new Surfaces(cells));
        var task = client.retrace(request).thenApplyAsync(reply -> {
            if (reply.status() != Status.OK || reply.entries().isEmpty()) throw new IllegalStateException("Recorded Layer Unavailable");
            List<Sample> values = new ArrayList<>();
            for (var entry : reply.entries()) {
                var data = (Projection) entry;
                Sample known = reads.get(values.size()).known;
                if (slice) {
                    var coverage = data.last() ? data.coverage() : Coverage.UNSEEN;
                    var image = coverage != Coverage.COMPLETE ? null : data.size() == 0 ? known.projection : RetraceProjection.decode(data.bytes(), data.x(), data.z());
                    values.add(new Sample(request.cut(), data.sequence(), null, coverage, image));
                } else if (!data.last()) values.add(null);
                else {
                    var section = data.coverage() != Coverage.COMPLETE ? null : data.size() == 0 ? known.section : RetraceSection.decode(data.bytes());
                    values.add(new Sample(request.cut(), data.sequence(), section, data.coverage()));
                }
            }
            return values;
        });
        running.add(task);
        task.whenComplete((values, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!running.remove(task) || !admitted.getAsBoolean()) return;
            for (int i = 0; i < reads.size(); i++) {
                Read read = reads.get(i);
                if (failure != null) finish(read, null, failure);
                else if (i >= values.size()) {
                    if (slice) projecting.remove(new ChunkCoord(read.cell.x, read.cell.z), read);
                    if (read.users > 0) queue.put(read.cell, read);
                    else pending.remove(read.cell, read);
                } else if (values.get(i) == null) multipart(read);
                else finish(read, values.get(i), null);
            }
            flush();
            FrameSchedule.request();
        }));
    }

    private void multipart(Read read) {
        Cell c = read.cell;
        var projection = new RetraceProjection(client, cut, Action.SECTION, c.x, c.y, c.z, admitted);
        var task = projection.section();
        running.add(task);
        task.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!running.remove(task) || !admitted.getAsBoolean()) return;
            finish(read, new Sample(cut, projection.revision(), value, projection.coverage()), failure);
            flush();
            FrameSchedule.request();
        }));
    }

    private void finish(Read read, Sample value, Throwable error) {
        if (!pending.remove(read.cell, read)) return;
        if (read.cell.projected) {
            var pos = new ChunkCoord(read.cell.x, read.cell.z);
            projecting.remove(pos, read);
            if (value != null && value.projection != null) {
                ceilings.put(pos, read.cell);
                if (ceilings.size() > 384) ceilings.pollFirstEntry();
            }
        }
        if (error != null) read.result.fail(error);
        else {
            samples.put(read.cell, value);
            if (samples.size() > 384) samples.pollFirstEntry();
            read.result.complete(value);
        }
    }

    private static final class Slice {
        final SliceKey key;
        final String[] blocks = new String[256], biomes = new String[256], states = new String[256];
        final int[] heights = new int[256], lights = new int[256];
        final Map<Integer, List<Layer>> layers = new HashMap<>();
        int remaining = 256;

        final WorldMapChunkSnapshot surface;
        final String[] floors = new String[256];
        final int[] floorHeights = new int[256], sceneLights = new int[256];

        Slice(SliceKey key, WorldMapChunkSnapshot surface) {
            this.key = key;
            this.surface = surface;
            if (surface == null) return;
            for (int i = 0; i < 256; i++) {
                if (surface.blockIds()[i] == null || surface.heights()[i] > key.column.y) continue;
                blocks[i] = surface.blockIds()[i];
                heights[i] = surface.heights()[i];
                floors[i] = surface.floorIds()[i];
                floorHeights[i] = surface.floorHeights()[i];
                biomes[i] = surface.biomes()[i];
                lights[i] = surface.lights()[i];
                states[i] = surface.sceneBlocks() == null ? null : surface.sceneBlocks()[i];
                sceneLights[i] = surface.sceneLights() == null ? -1 : surface.sceneLights()[i];
                if (surface.layers() != null && surface.layers().containsKey(i)) layers.put(i, surface.layers().get(i));
                remaining--;
            }
        }

        boolean add(RetraceSection section, int level, int ceiling, int minY) {
            int base = level << 4;
            int top = Math.min(ceiling, base + 15);
            for (int i = 0; i < 256; i++) {
                if (blocks[i] != null) continue;
                for (int y = top; y >= Math.max(minY, base); y--) {
                    int cell = (y - base) * 256 + i;
                    String state = section.block(cell);
                    if (state.equals("minecraft:air") || state.equals("minecraft:cave_air") || state.equals("minecraft:void_air")) continue;
                    int properties = state.indexOf('[');
                    blocks[i] = properties < 0 ? state : state.substring(0, properties);
                    floors[i] = blocks[i];
                    floorHeights[i] = heights[i] = y;
                    states[i] = state;
                    biomes[i] = section.biome(cell);
                    lights[i] = Math.max(0, section.blockLight(cell));
                    int light = lights[i] | Math.max(0, section.skyLight(cell)) << 4;
                    sceneLights[i] = light;
                    layers.put(i, List.of(new Layer(state, y, y, light)));
                    remaining--;
                    break;
                }
            }
            return remaining > 0;
        }

        WorldMapChunkSnapshot snapshot() {
            return new WorldMapChunkSnapshot(key.column.x, key.column.z, blocks, heights, biomes, floors, floorHeights, lights, layers, states, sceneLights);
        }
    }
}
