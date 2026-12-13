package redxax.oxy.remotely.ui.widgets.management;

import redxax.restudio.Remodel.minecraft.MinecraftFluid;
import redxax.restudio.Remodel.minecraft.MinecraftRenderPlatform;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Biome;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Camera;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Node;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Tile;
import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rebase.worldmap.WorldSurfaceChunk;
import restudio.rebase.worldmap.WorldSurfaceChunk.Column;
import restudio.rebase.worldmap.WorldSurfaceChunk.Layer;
import restudio.rescreen.platform.Async;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static restudio.resync.protocol.PlayerSceneView.FAR;

final class PlayerLandscape {
    private static final int RANGE = PlayerSceneView.LANDSCAPE_RANGE;
    private static final int BUDGET = 8;
    private static final long FRAME_NANOS = 800_000L;
    private static final int CACHE_SIZE = 512;
    private final MinecraftScene scene;
    private final PlayerBiomeBlend blend;
    private final Map<ChunkCoord, Patch> patches = new LinkedHashMap<>(256, .75f, true);
    private final List<ChunkCoord> scan = new ArrayList<>();
    private final List<Tile> tiles = new ArrayList<>();
    private final Map<ChunkCoord, Job> building = new LinkedHashMap<>();
    private WorldMapRenderer renderer;
    private String world, biome;
    private Camera last;
    private float lastAspect, far;
    private long revision = -1, tintRevision = -1;
    private List<ChunkCoord> visible = List.of();
    private boolean pending;
    private int ox, oy, oz;
    private int range = RANGE;
    private int capacity = CACHE_SIZE;

    PlayerLandscape(MinecraftScene scene, PlayerBiomeBlend blend) {
        this.scene = scene;
        this.blend = blend;
    }

    void session(WorldMapSession session) {
        WorldMapRenderer next = session == null ? null : session.renderer();
        if (next == renderer) return;
        clear();
        renderer = next;
    }

    private void cancel() {
        for (Job job : building.values()) job.result.cancel();
        building.clear();
    }

    void suspend() {
        if (last == null) return;
        suspend(range < RANGE);
    }

    private void suspend(boolean release) {
        if (last != null) {
            cancel();
            renderer.requestSurface(world, List.of());
            visible = List.of();
            scan.clear();
            last = null;
            pending = false;
        }
        if (release) releaseTiles();
    }

    void clear() {
        if (world == null) return;
        suspend(true);
        world = null;
        revision = -1;
    }

    private void releaseTiles() {
        tiles.clear();
        patches.clear();
        scene.clearLandscape();
        blend.releaseSurface();
        far = FAR;
    }

    private int scaled(int count) {
        return Math.max(1, count * range * range / (RANGE * RANGE));
    }

    float update(String name, int x, int y, int z, Camera camera, float aspect, PlayerPreviewSurface surface) {
        if (renderer == null) return FAR;
        if (!Objects.equals(name, world)) clear();
        boolean reset = world == null || x != ox || y != oy || z != oz;
        if (reset) {
            cancel();
            patches.clear();
            far = FAR;
            last = null;
            world = name;
            ox = x;
            oy = y;
            oz = z;
        }
        int limit = Math.clamp(MinecraftRenderPlatform.terrainRange(), (int) FAR, RANGE);
        boolean resized = limit != range;
        boolean reduced = limit < range;
        if (reduced) {
            cancel();
            far = Math.min(far, limit);
        }
        range = limit;
        long next = blend.surfaceRevision();
        boolean hadCamera = last != null;
        boolean moved = resized || !hadCamera || aspect != lastAspect || Math.abs(camera.yaw() - last.yaw()) >= 2
                || Math.abs(camera.pitch() - last.pitch()) >= 2 || Math.abs(camera.fov() - last.fov()) >= 1 || Math.abs(camera.distance() - last.distance()) >= .5
                || Math.abs(camera.x() - last.x()) >= 1 || Math.abs(camera.y() - last.y()) >= 1 || Math.abs(camera.z() - last.z()) >= 1;
        boolean stateChanged = revision != next || tintRevision != blend.revision() || !Objects.equals(biome, surface.biome());
        if (!moved && !pending && !stateChanged) return far;
        biome = surface.biome();
        tintRevision = blend.revision();
        boolean resumed = revision < 0 && next >= 0;
        revision = next;
        double yaw = Math.toRadians(camera.yaw()), pitch = Math.toRadians(camera.pitch());
        double sin = Math.sin(yaw), cos = Math.cos(yaw), run = Math.cos(pitch), rise = Math.sin(pitch);
        double cx = ox + (double) camera.x() - sin * run * camera.distance(), cz = oz + (double) camera.z() + cos * run * camera.distance();
        double cy = camera.y() + rise * camera.distance();
        boolean selectionChanged = false;
        if (moved || resumed) {
            last = camera;
            lastAspect = aspect;
            selectionChanged = select(cx, cz, sin, cos, run, Math.abs(rise), camera.fov(), aspect);
            if (selectionChanged || resumed || resized) {
                capacity = Math.max(scaled(CACHE_SIZE), visible.size() + scaled(64));
                blend.capacity(capacity + scaled(128));
                renderer.requestSurface(name, visible, capacity);
            }
        }
        if (next < 0) {
            cancel();
            if (reduced) releaseTiles();
            pending = false;
            return far = Math.max(far, FAR);
        }
        if (hadCamera && !reset && !selectionChanged && !resumed && !resized && !pending && !stateChanged && building.isEmpty() && far >= range) {
            return far;
        }
        long deadline = System.nanoTime() + FRAME_NANOS;
        finish();
        int built = building.size();
        pending = built != 0;
        tiles.clear();
        for (ChunkCoord pos : visible) {
            double dx = (pos.chunkX() << 4) + 8 - cx, dz = (pos.chunkZ() << 4) + 8 - cz;
            Patch patch = patches.get(pos);
            if (patch == null || patch.revision != revision || patch.tintRevision != tintRevision
                    || patch.fallback != null && !patch.fallback.equals(biome)) {
                if (built != 0 && (built >= BUDGET || System.nanoTime() >= deadline || building.containsKey(pos))) {
                    pending = true;
                    if (patch == null) continue;
                } else {
                    WorldSurfaceChunk source = blend.source(pos);
                    if (source == null) {
                        patches.remove(pos);
                        continue;
                    }
                    PlayerBiomeBlend.Tile colors = blend.chunk(pos.chunkX(), pos.chunkZ());
                    if (patch != null && patch.source == source && patch.colors == colors
                            && (patch.fallback == null || patch.fallback.equals(biome))) {
                        patch.revision = revision;
                        patch.tintRevision = tintRevision;
                    } else {
                        Builder builder = new Builder(source, colors.snapshot(), patch == null ? null : patch.base, biome, ox, oy, oz);
                        Job job = new Job(builder, colors, Async.supplyAsync(builder::build));
                        built++;
                        if (job.result.isDone()) {
                            colors.accept(builder.colors);
                            patch = publish(pos, job);
                        } else {
                            building.put(pos, job);
                            pending = true;
                            if (patch == null) continue;
                        }
                    }
                }
            }
            Tile tile = patch.base;
            if (tile.samples().isEmpty()) continue;
            tiles.add(tile);
            if (far >= range) continue;
            double width = Math.abs(dx) + 8, length = Math.abs(dz) + 8;
            double span = Math.max(cy - tile.bottom(), tile.top() - cy);
            far = Math.max(far, (float) Math.min(range, Math.max(Math.sqrt(width * width + length * length), span)));
        }
        if (patches.size() > capacity) {
            var oldest = patches.keySet().iterator();
            while (patches.size() > capacity) {
                oldest.next();
                oldest.remove();
            }
        }
        if (!tiles.equals(scene.landscape())) scene.landscape(tiles);
        return far;
    }

    private boolean select(double cx, double cz, double sin, double cos, double run, double rise, float fov, float aspect) {
        double slope = Math.tan(Math.toRadians(fov * .5 + 1)), width = slope * aspect;
        double spread = run - rise * slope;
        double min = spread < 0 ? range * spread / (rise + run * slope) : 0;
        double max = rise > run * slope ? range * (run + rise * slope) / (rise - run * slope) : range;
        double half = 8 * (Math.abs(sin) + Math.abs(cos));
        int x = (int) Math.floor(cx) >> 4, z = (int) Math.floor(cz) >> 4;
        int count = 0;
        boolean changed = false;
        int chunks = (range + 15) / 16;
        for (int i = x - chunks; i <= x + chunks; i++) {
            for (int j = z - chunks; j <= z + chunks; j++) {
                double dx = i * 16 + 8 - cx, dz = j * 16 + 8 - cz;
                double gapX = Math.max(0, Math.abs(dx) - 8), gapZ = Math.max(0, Math.abs(dz) - 8);
                if (gapX * gapX + gapZ * gapZ > (range + 2) * (range + 2)) continue;
                double forward = dx * sin - dz * cos, side = Math.abs(dx * cos + dz * sin);
                double pad = half + 2 + Math.sqrt(dx * dx + dz * dz) * .045;
                if (forward > max + pad || forward < min - pad) continue;
                if (spread > 0 && (side - pad) * spread > (forward + pad) * width) continue;
                if (side - pad > ((forward + pad) * run + rise * range) * width) continue;
                if (count == scan.size()) {
                    scan.add(blend.position(i, j));
                    changed = true;
                } else {
                    ChunkCoord previous = scan.get(count);
                    if (previous.chunkX() != i || previous.chunkZ() != j) {
                        scan.set(count, blend.position(i, j));
                        changed = true;
                    }
                }
                count++;
            }
        }
        if (!changed && count == scan.size()) return false;
        if (count < scan.size()) scan.subList(count, scan.size()).clear();
        List<ChunkCoord> result = new ArrayList<>(scan);
        result.sort(Comparator.comparingDouble(p -> {
            double dx = p.chunkX() * 16 + 8 - cx, dz = p.chunkZ() * 16 + 8 - cz;
            return dx * dx + dz * dz;
        }));
        visible = List.copyOf(result);
        return true;
    }

    private record Job(Builder builder, PlayerBiomeBlend.Tile colors, Async<Tile> result) {}

    private void finish() {
        if (building.isEmpty()) return;
        var jobs = building.entrySet().iterator();
        while (jobs.hasNext()) {
            var entry = jobs.next();
            Job job = entry.getValue();
            ChunkCoord pos = entry.getKey();
            if (job.builder.source != blend.source(pos)) {
                job.result.cancel();
                jobs.remove();
                continue;
            }
            if (!job.result.isDone()) continue;
            jobs.remove();
            Builder builder = job.builder;
            if (builder.fallback != null && !builder.fallback.equals(biome)) continue;
            if (!job.colors.accept(builder.colors) || job.colors != blend.chunk(pos.chunkX(), pos.chunkZ())) continue;
            publish(pos, job);
        }
    }

    private Patch publish(ChunkCoord pos, Job job) {
        if (job.result.failure() != null) throw new IllegalStateException("Could not prepare player terrain", job.result.failure());
        Patch patch = new Patch(job.builder, job.colors, job.result.value());
        patches.put(pos, patch);
        return patch;
    }

    private final class Patch {
        final WorldSurfaceChunk source;
        final PlayerBiomeBlend.Tile colors;
        final String fallback;
        final Tile base;
        long revision = PlayerLandscape.this.revision;
        long tintRevision = PlayerLandscape.this.tintRevision;

        Patch(Builder builder, PlayerBiomeBlend.Tile colors, Tile tile) {
            source = builder.source;
            this.colors = colors;
            base = tile;
            fallback = builder.fallback;
        }
    }

    private static final class Builder {
        List<Node> buffer;
        final WorldSurfaceChunk source;
        final PlayerBiomeBlend.Tile colors;
        final Tile previous;
        final int x, z, ox, oy, oz;
        final String biome;
        int bottom = Integer.MAX_VALUE, top = Integer.MIN_VALUE, cursor;
        int i, dx, dz;
        Biome tint;
        String fallback;
        boolean hasFluid;

        Builder(WorldSurfaceChunk source, PlayerBiomeBlend.Tile colors, Tile previous, String biome, int ox, int oy, int oz) {
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.biome = biome;
            this.source = source;
            this.colors = colors;
            this.previous = previous;
            x = source.chunkX() << 4;
            z = source.chunkZ() << 4;
        }

        Tile build() {
            buffer = new ArrayList<>(512);
            for (i = 0; i < 256; i++) {
                Column column = source.column(i);
                if (column.sceneBlock() == null) continue;
                if (empty(column.sceneBlock()) && column.layers().isEmpty() && column.floorHeight() >= column.height()) continue;
                if (column.biomeId() == null) fallback = biome;
                tint = colors.at(i, column.biomeId() == null ? biome : column.biomeId());
                dx = i & 15;
                dz = i >> 4;
                if (column.layers().isEmpty()) surface(column);
                else {
                    add(column, column.floorId(), column.floorHeight(), column.sceneLight(), true);
                    for (Layer layer : column.layers()) {
                        String state = layer.blockId();
                        if (layer.top() - layer.bottom() >= 3 && MinecraftFluid.id(state) != null && sealed(layer)) {
                            add(column, state, layer.bottom(), layer.light(), false);
                            add(column, state, layer.top(), layer.light(), false);
                            continue;
                        }
                        boolean pair = tall(state) && !state.contains("half=");
                        for (int y = layer.bottom(); y <= layer.top(); y++) {
                            add(column, pair ? half(state, y == layer.top()) : state, y, layer.light(), false);
                        }
                    }
                }
            }
            Tile tile = previous != null && buffer.equals(previous.samples()) ? previous
                    : new Tile(x - ox, z - oz, bottom, top, buffer, hasFluid);
            buffer = null;
            return tile;
        }

        private boolean sealed(Layer layer) {
            int low = layer.bottom() + 1, high = layer.top() - 1;
            String fluid = MinecraftFluid.id(layer.blockId());
            return !exposed(colors.column(dx, dz - 1), low, high, fluid) && !exposed(colors.column(dx, dz + 1), low, high, fluid)
                    && !exposed(colors.column(dx - 1, dz), low, high, fluid) && !exposed(colors.column(dx + 1, dz), low, high, fluid);
        }

        private void surface(Column column) {
            String state = column.sceneBlock();
            int y = column.height(), light = column.sceneLight();
            boolean pair = tall(state) && !state.contains("half=lower");
            boolean grass = grass(state);
            boolean bed = column.floorHeight() < y && !empty(column.floorId());
            if (bed) {
                int depth = y - column.floorHeight();
                int floorLight = light;
                if (light >= 0 && MinecraftFluid.medium(state) != null)
                    floorLight = Math.max(0, (light >> 4) - depth) << 4 | (light & 15);
                add(column, column.floorId(), column.floorHeight(), floorLight, true);
            } else if (grass) {
                add(column, "minecraft:grass_block", y - (pair ? 2 : 1), light, true);
            }
            if (pair && (!bed || column.floorHeight() < y - 1)) add(column, half(state, false), y - 1, light, false);
            add(column, pair ? half(state, true) : state, y, light, column.detailed() && !bed && !pair && !grass);
        }

        private void add(Column column, String state, int y, int light, boolean floor) {
            if (empty(state)) return;
            String fluid = MinecraftFluid.medium(state);
            boolean supported = floor && column.detailed();
            int faces = supported ? 62 : 63;
            if (fluid != null) {
                faces = 0;
                if (!supported && exposed(column, y - 1, fluid)) faces |= 1;
                if (exposed(column, y + 1, fluid)) faces |= 2;
                if (exposed(colors.column(dx, dz - 1), y, fluid)) faces |= 4;
                if (exposed(colors.column(dx, dz + 1), y, fluid)) faces |= 8;
                if (exposed(colors.column(dx - 1, dz), y, fluid)) faces |= 16;
                if (exposed(colors.column(dx + 1, dz), y, fluid)) faces |= 32;
                if (faces == 0 && MinecraftFluid.id(state) != null) return;
                hasFluid = true;
            }
            bottom = Math.min(bottom, y - oy);
            top = Math.max(top, y + 1 - oy);
            Node node = retained(state, y, faces, light);
            if (node == null) node = MinecraftScene.terrainBlock(state, tint, faces, x + dx, y, z + dz, ox, oy, oz, light);
            buffer.add(node);
        }

        private Node retained(String state, int y, int faces, int light) {
            if (previous == null) return null;
            List<Node> nodes = previous.samples();
            while (cursor < nodes.size()) {
                Node node = nodes.get(cursor);
                int index = ((int) node.z() - previous.z()) * 16 + (int) node.x() - previous.x();
                if (index > i || index == i && node.y() > y - oy) break;
                cursor++;
                if (index != i || node.y() != y - oy) continue;
                MinecraftScene.Block block = (MinecraftScene.Block) node.content();
                if (block.faces() == faces && block.light() == light && block.state().equals(state) && block.biome().equals(tint)) return node;
                break;
            }
            return null;
        }
    }

    private static boolean exposed(Column column, int y, String fluid) {
        return exposed(column, y, y, fluid);
    }

    private static boolean exposed(Column column, int low, int high, String fluid) {
        if (column == null) return true;
        if (high > column.height() || column.sceneBlock() == null) return true;
        if (high == column.height()) {
            if (open(column.sceneBlock(), fluid)) return true;
            if (low == high) return false;
            high--;
        }
        if (high < column.floorHeight()) return false;
        if (low <= column.floorHeight()) {
            if (open(column.floorId(), fluid)) return true;
            low = column.floorHeight() + 1;
            if (low > high) return false;
        }
        if (column.layers().isEmpty()) return !fluid.equals(MinecraftFluid.medium(column.sceneBlock()));
        for (Layer layer : column.layers()) {
            if (layer.top() < low) continue;
            if (layer.bottom() > low || open(layer.blockId(), fluid)) return true;
            if (layer.top() >= high) return false;
            low = layer.top() + 1;
        }
        return true;
    }

    private static boolean open(String state, String fluid) {
        if (empty(state)) return true;
        String other = MinecraftFluid.medium(state);
        if (other != null) return !other.equals(fluid);
        return grass(state) || state.endsWith("_leaves") || state.contains("_leaves[") || state.endsWith("glass")
                || state.endsWith("_pane") || state.contains("_pane[") || state.contains("_slab[") || state.contains("_stairs[")
                || state.contains("_trapdoor[") || state.contains("_fence[") || state.contains("_wall[") || state.contains("_door[")
                || state.startsWith("minecraft:ice") || state.startsWith("minecraft:iron_bars") || state.startsWith("minecraft:vine[");
    }

    private static boolean empty(String state) {
        return state == null || state.equals("minecraft:air") || state.equals("minecraft:void_air") || state.equals("minecraft:cave_air")
                || state.equals("minecraft:structure_void") || state.equals("minecraft:barrier") || state.equals("minecraft:light")
                || state.startsWith("minecraft:light[") || state.startsWith("minecraft:barrier[");
    }

    private static boolean grass(String state) {
        return state.equals("minecraft:short_grass") || state.equals("minecraft:grass") || state.equals("minecraft:fern")
                || state.startsWith("minecraft:tall_grass") || state.startsWith("minecraft:large_fern");
    }

    private static boolean tall(String state) {
        return state.startsWith("minecraft:tall_grass") || state.startsWith("minecraft:large_fern") || state.startsWith("minecraft:sunflower")
                || state.startsWith("minecraft:lilac") || state.startsWith("minecraft:peony") || state.startsWith("minecraft:rose_bush")
                || state.startsWith("minecraft:pitcher_plant") || state.startsWith("minecraft:tall_seagrass");
    }

    private static String half(String state, boolean upper) {
        if (state.contains("half=")) return upper ? state.replace("half=lower", "half=upper") : state.replace("half=upper", "half=lower");
        String part = upper ? "half=upper]" : "half=lower]";
        return state.endsWith("]") ? state.substring(0, state.length() - 1) + "," + part : state + "[" + part;
    }
}
