package redxax.oxy.remotely.ui.widgets.management;

import redxax.restudio.Remodel.minecraft.MinecraftRenderPlatform;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Camera;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Highlight;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Tile;
import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rebase.ui.worldmap.WorldMapTerrainMesh;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rebase.worldmap.WorldSurfaceChunk;
import restudio.rescreen.platform.Async;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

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
    private PlayerTerrainMesh local;
    private final Map<WorldSurfaceChunk, List<Highlight>> resources = new WeakHashMap<>();
    private boolean deep;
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

    void resources(boolean enabled) {
        enabled = enabled && renderer != null && renderer.sliceBounds() != null;
        if (deep == enabled) return;
        deep = enabled;
        renderer.fullDepth(enabled);
        blend.depth(enabled);
        last = null;
        pending = true;
        if (!enabled) {
            resources.clear();
            if (local != null) scene.highlights(local.highlights);
        }
    }

    private void targets() {
        var found = new ArrayList<>(local.highlights);
        for (ChunkCoord pos : visible) {
            var chunk = renderer.residentChunk(pos.chunkX(), pos.chunkZ());
            if (chunk == null || !chunk.state().hasTerrain()) continue;
            List<Highlight> saved = resources.computeIfAbsent(chunk, value -> WorldMapTerrainMesh.highlights(value, ox, oy, oz));
            local.addDistant(pos, saved, found);
        }
        scene.highlights(found);
    }

    private void cancel() {
        for (Job job : building.values()) job.result.cancel();
        building.clear();
    }

    void suspend() {
        if (last == null) return;
        pause(capacity);
    }

    private void pause(int limit) {
        cancel();
        renderer.requestSurface(world, List.of(), limit);
        visible = List.of();
        scan.clear();
        last = null;
        pending = false;
    }

    void clear() {
        if (local != null) scene.highlights(null);
        local = null;
        resources(false);
        if (world == null) return;
        pause(0);
        releaseTiles();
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

    float update(String name, int x, int y, int z, Camera camera, float aspect, PlayerPreviewSurface surface, PlayerTerrainMesh volume) {
        boolean changed = local != volume;
        if (changed && !deep) scene.highlights(volume == null ? null : volume.highlights);
        if (renderer == null) {
            if (changed) {
                local = volume;
                tiles.clear();
                publish();
            }
            return local == null ? FAR : 32;
        }
        if (world != null && !Objects.equals(name, world)) clear();
        local = volume;
        boolean reset = world == null || x != ox || y != oy || z != oz;
        if (reset) {
            cancel();
            patches.clear();
            resources.clear();
            far = FAR;
            last = null;
            world = name;
            ox = x;
            oy = y;
            oz = z;
        }
        int limit = Math.clamp(MinecraftRenderPlatform.terrainRange(), (int) FAR, deep ? MinecraftScene.XRAY_RANGE : RANGE);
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
        boolean updateTargets = deep && (changed || !hadCamera || revision != next);
        boolean stateChanged = changed || revision != next || tintRevision != blend.revision() || !Objects.equals(biome, surface.biome());
        if (!moved && !pending && !stateChanged) return local == null ? far : Math.max(far, 32);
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
                if (deep) renderer.projection((int) Math.floor(cx) >> 4, (int) Math.floor(cz) >> 4, 0, Double.POSITIVE_INFINITY, false);
                renderer.requestSurface(name, visible, capacity);
            }
        }
        if (next < 0) {
            if (deep) scene.highlights(local.highlights);
            cancel();
            if (reduced) releaseTiles();
            pending = false;
            if (changed || reset || reduced) {
                tiles.clear();
                publish();
            }
            return far = local == null ? Math.max(far, FAR) : Math.max(far, 32);
        }
        if (deep && (updateTargets || selectionChanged)) targets();
        if (hadCamera && !reset && !selectionChanged && !resumed && !resized && !pending && !stateChanged && building.isEmpty() && far >= range) {
            return far;
        }
        long deadline = System.nanoTime() + FRAME_NANOS;
        finish();
        int built = building.size();
        boolean foreground = renderer instanceof PlayerReplaySurface && camera.distance() == 0;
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
                        var snapshot = colors.snapshot();
                        var mesh = new WorldMapTerrainMesh(source, snapshot, patch == null ? null : patch.base, biome, ox, oy, oz);
                        boolean immediate = foreground && patch != null && patch.source != source
                                && Math.abs(dx) <= 14 && Math.abs(dz) <= 14 && System.nanoTime() < deadline;
                        if (immediate) foreground = false;
                        var job = new Job(source, mesh, colors, snapshot, immediate ? Async.completed(mesh.build()) : Async.supplyAsync(mesh::build));
                        built++;
                        if (job.result.isDone()) {
                            colors.accept(snapshot);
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
        publish();
        return local == null ? far : Math.max(far, 32);
    }

    private void publish() {
        if (local != null) local.overlay(tiles);
        if (!tiles.equals(scene.landscape())) scene.landscape(tiles);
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
                if (!deep && gapX * gapX + gapZ * gapZ > 32 * 32) {
                    if (forward > max + pad || forward < min - pad) continue;
                    if (spread > 0 && (side - pad) * spread > (forward + pad) * width) continue;
                    if (side - pad > ((forward + pad) * run + rise * range) * width) continue;
                }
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

    private record Job(WorldSurfaceChunk source, WorldMapTerrainMesh mesh, PlayerBiomeBlend.Tile colors, PlayerBiomeBlend.Tile snapshot, Async<Tile> result) {}

    private void finish() {
        if (building.isEmpty()) return;
        var jobs = building.entrySet().iterator();
        while (jobs.hasNext()) {
            var entry = jobs.next();
            Job job = entry.getValue();
            ChunkCoord pos = entry.getKey();
            if (job.source != blend.source(pos)) {
                job.result.cancel();
                jobs.remove();
                continue;
            }
            if (!job.result.isDone()) continue;
            jobs.remove();
            String fallback = job.mesh.fallback();
            if (fallback != null && !fallback.equals(biome)) continue;
            if (!job.colors.accept(job.snapshot) || job.colors != blend.chunk(pos.chunkX(), pos.chunkZ())) continue;
            publish(pos, job);
        }
    }

    private Patch publish(ChunkCoord pos, Job job) {
        if (job.result.failure() != null) throw new IllegalStateException("Could not prepare player terrain", job.result.failure());
        Patch patch = new Patch(job.source, job.mesh.fallback(), job.colors, job.result.value());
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

        Patch(WorldSurfaceChunk source, String fallback, PlayerBiomeBlend.Tile colors, Tile tile) {
            this.source = source;
            this.fallback = fallback;
            this.colors = colors;
            base = tile;
        }
    }

}
