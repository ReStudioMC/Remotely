package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Block;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Biome;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Node;
import restudio.rebase.ui.worldmap.WorldMapPalette;
import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rebase.ui.worldmap.WorldMapTerrainMesh;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rebase.worldmap.WorldSurfaceChunk;
import restudio.rebase.worldmap.WorldSurfaceChunk.Column;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

final class PlayerBiomeBlend {
    private static final int RADIUS = 2;
    private static final int SIDE = 16 + 2 * RADIUS;
    private int capacity = 640;
    private final Map<ChunkCoord, Tile> tiles = new LinkedHashMap<>(128, .75f, true);
    private final Mixer mixer = new Mixer();
    private Map<ChunkCoord, Samples> live = Map.of();
    private final ArrayDeque<Samples> spare = new ArrayDeque<>();
    private final ChunkCoord[] positions = new ChunkCoord[32 * 32];
    private final WorldSurfaceChunk[] resident = new WorldSurfaceChunk[positions.length];
    private final boolean[] resolved = new boolean[positions.length];
    private Tile last;
    private WorldMapRenderer renderer;
    private boolean deep;
    private long surface = Long.MIN_VALUE;
    private long revision, observation;

    void session(WorldMapSession session) {
        WorldMapRenderer next = session == null ? null : session.renderer();
        if (next == renderer) return;
        renderer = next;
        releaseSurface();
        revision++;
    }

    void depth(boolean enabled) {
        deep = enabled;
        resetSurface(Long.MIN_VALUE);
    }

    void clear() {
        releaseSurface();
        mixer.mixes.clear();
        mixer.weights.clear();
        live = Map.of();
        spare.clear();
        revision++;
    }

    void releaseSurface() {
        tiles.clear();
        last = null;
        resetSurface(Long.MIN_VALUE);
    }

    void capacity(int limit) {
        int previous = capacity;
        capacity = limit;
        if (limit >= previous) return;
        last = null;
        resetSurface(surface);
        var oldest = tiles.keySet().iterator();
        while (tiles.size() > capacity) {
            oldest.next();
            oldest.remove();
        }
    }

    long revision() { return revision; }
    long surfaceRevision() { return surface; }

    ChunkCoord position(int x, int z) { return positions[slot(x, z)]; }
    WorldSurfaceChunk source(ChunkCoord pos) { return source(slot(pos.chunkX(), pos.chunkZ())); }

    boolean refresh(String world) {
        long next = renderer == null ? -1 : renderer.surfaceRevision(world);
        if (surface == next) return false;
        resetSurface(next);
        boolean changed = false;
        for (ChunkCoord pos : live.keySet()) {
            Tile previous = tiles.get(pos);
            changed |= previous != chunk(pos.chunkX(), pos.chunkZ());
        }
        return changed;
    }

    void terrain(MinecraftScene scene, Collection<Block> blocks, boolean changed, int ox, int oy, int oz) {
        if (changed) observe(blocks);
        var next = new ArrayList<Node>(blocks.size());
        boolean dirty = changed;
        for (Block block : blocks) {
            Biome biome = at(block.x(), block.z(), block.biome());
            Node node = scene.terrainAt(block.x() - ox, block.y() - oy, block.z() - oz);
            if (node == null || !(node.content() instanceof MinecraftScene.Block previous) || previous.light() != block.light() || previous.sides() != block.sides()
                    || previous.faces() != block.faces() || !previous.state().equals(block.state()) || !previous.biome().equals(biome)) {
                node = MinecraftScene.terrainBlock(block.state(), biome, block.faces(), block.x(), block.y(), block.z(), ox, oy, oz, block.light(), block.sides());
                dirty = true;
            }
            next.add(node);
        }
        if (dirty) scene.terrain(next);
    }

    private void observe(Collection<Block> blocks) {
        Map<ChunkCoord, Samples> next = new HashMap<>();
        ChunkCoord current = null;
        Samples samples = null;
        String id = null;
        Biome biome = null;
        for (Block block : blocks) {
            int x = block.x() >> 4, z = block.z() >> 4;
            if (current == null || current.chunkX() != x || current.chunkZ() != z) {
                current = position(x, z);
                samples = next.get(current);
                if (samples == null) {
                    samples = spare.pollFirst();
                    if (samples == null) samples = new Samples();
                    else Arrays.fill(samples.colors, null);
                    next.put(current, samples);
                }
            }
            if (block.biome() == null) continue;
            int i = index(block.x(), block.z());
            if (samples.colors[i] != null && samples.heights[i] >= block.y()) continue;
            samples.heights[i] = block.y();
            if (id != block.biome()) {
                id = block.biome();
                biome = WorldMapPalette.sceneBiome(id);
            }
            samples.colors[i] = biome;
        }
        boolean changed = false;
        for (var entry : next.entrySet()) {
            ChunkCoord key = entry.getKey();
            Samples old = live.get(key);
            if (old != null && Arrays.equals(old.colors, entry.getValue().colors)) {
                spare.addLast(entry.setValue(old));
            } else if (!changed) changed = affectsColors(key, old, entry.getValue());
        }
        if (!changed) {
            for (var entry : live.entrySet()) {
                if (!next.containsKey(entry.getKey()) && affectsColors(entry.getKey(), entry.getValue(), null)) {
                    changed = true;
                    break;
                }
            }
        }
        live = next;
        observation++;
        if (changed) revision++;
    }

    private void resetSurface(long next) {
        surface = next;
        Arrays.fill(resident, null);
        Arrays.fill(resolved, false);
    }

    private int slot(int x, int z) {
        int i = (z & 31) * 32 + (x & 31);
        ChunkCoord pos = positions[i];
        if (pos == null || pos.chunkX() != x || pos.chunkZ() != z) {
            positions[i] = new ChunkCoord(x, z);
            resolved[i] = false;
        }
        return i;
    }

    private WorldSurfaceChunk source(int i) {
        if (surface < 0) return null;
        if (!resolved[i]) {
            ChunkCoord pos = positions[i];
            WorldSurfaceChunk chunk = deep ? renderer.uncutChunk(pos.chunkX(), pos.chunkZ()) : renderer.residentChunk(pos.chunkX(), pos.chunkZ());
            resident[i] = chunk != null && chunk.state().hasTerrain() ? chunk : null;
            resolved[i] = true;
        }
        return resident[i];
    }

    private boolean affectsColors(ChunkCoord key, Samples old, Samples next) {
        return differs(source(slot(key.chunkX(), key.chunkZ())), old, next);
    }

    private static boolean differs(WorldSurfaceChunk source, Samples old, Samples next) {
        if (source == null || !source.state().hasTerrain()) return true;
        String lastId = null;
        Biome lastBiome = null;
        for (int i = 0; i < 256; i++) {
            Biome before = old == null ? null : old.colors[i];
            Biome after = next == null ? null : next.colors[i];
            if (before == after) continue;
            String id = source.column(i).biomeId();
            if (id == null || before != null && after != null) return true;
            if (id != lastId) {
                lastId = id;
                lastBiome = WorldMapPalette.sceneBiome(id);
            }
            if (lastBiome != (before == null ? after : before)) return true;
        }
        return false;
    }

    private static int index(int x, int z) { return (z & 15) * 16 + (x & 15); }

    Biome at(int x, int z, String fallback) {
        return chunk(x >> 4, z >> 4).at(index(x, z), fallback);
    }

    Tile chunk(int x, int z) {
        if (last != null && last.pos.chunkX() == x && last.pos.chunkZ() == z && last.revision == revision && last.surface == surface) return last;
        ChunkCoord pos = position(x, z);
        Tile tile = tiles.get(pos);
        if (tile != null && tile.revision == revision && tile.surface == surface) return last = tile;
        boolean dirty = tile == null;
        if (dirty) tile = new Tile(pos, mixer);
        for (int i = 0; i < 9; i++) {
            int cx = x + i % 3 - 1, cz = z + i / 3 - 1;
            int index = slot(cx, cz);
            Samples samples = tile.observation == observation ? tile.samples[i] : live.isEmpty() ? null : live.get(positions[index]);
            WorldSurfaceChunk source = tile.surface == surface ? tile.sources[i] : source(index);
            if (tile.sources[i] == source && tile.samples[i] == samples) continue;
            if (!dirty && tile.changed(i, source, samples)) {
                tile = new Tile(tile);
                dirty = true;
            }
            tile.sources[i] = source;
            tile.samples[i] = samples;
        }
        tile.revision = revision;
        tile.observation = observation;
        tile.surface = surface;
        if (dirty) {
            tiles.put(pos, tile);
            if (tiles.size() > capacity) tiles.remove(tiles.keySet().iterator().next());
        }
        return last = tile;
    }

    private static final class Samples {
        final Biome[] colors = new Biome[256];
        final int[] heights = new int[256];
    }

    static final class Tile implements WorldMapTerrainMesh.Colors {
        private final ChunkCoord pos;
        private Mixer mixer;
        private final WorldSurfaceChunk[] sources;
        private final Samples[] samples;
        private long revision, surface = Long.MIN_VALUE, observation = -1;
        private Biome[] field;
        private Biome[] colors;
        private Biome uniform;
        private int boundaries;

        Tile(ChunkCoord pos, Mixer mixer) {
            this.pos = pos;
            this.mixer = mixer;
            sources = new WorldSurfaceChunk[9];
            samples = new Samples[9];
        }

        Tile(Tile old) {
            pos = old.pos;
            mixer = old.mixer;
            surface = old.surface;
            observation = old.observation;
            sources = old.sources.clone();
            samples = old.samples.clone();
        }

        Tile snapshot() {
            Tile copy = new Tile(this);
            copy.mixer = null;
            copy.uniform = uniform;
            copy.field = field;
            if (colors != null) copy.colors = colors.clone();
            return copy;
        }

        boolean accept(Tile copy) {
            for (int i = 0; i < sources.length; i++) {
                if ((copy.boundaries & 1 << i) != 0 && sources[i] != copy.sources[i]) return false;
            }
            boundaries |= copy.boundaries;
            if (uniform == null && field == null) {
                uniform = copy.uniform;
                field = copy.field;
                colors = copy.colors;
            }
            return true;
        }

        private boolean changed(int slot, WorldSurfaceChunk source, Samples next) {
            WorldSurfaceChunk old = sources[slot];
            if (old == source) return differs(source, samples[slot], next);
            if ((boundaries & 1 << slot) != 0) return true;
            int dx = slot % 3 - 1, dz = slot / 3 - 1;
            int left = dx < 0 ? 16 - RADIUS : 0, right = dx > 0 ? RADIUS : 16;
            int top = dz < 0 ? 16 - RADIUS : 0, bottom = dz > 0 ? RADIUS : 16;
            Samples prior = samples[slot];
            String lastId = null;
            Biome lastBiome = null;
            for (int z = top; z < bottom; z++) {
                for (int x = left; x < right; x++) {
                    int i = z * 16 + x;
                    Biome before;
                    if (prior != null && prior.colors[i] != null) before = prior.colors[i];
                    else {
                        String id = old == null ? null : old.column(i).biomeId();
                        if (id == null) before = null;
                        else {
                            if (id != lastId) { lastId = id; lastBiome = WorldMapPalette.sceneBiome(id); }
                            before = lastBiome;
                        }
                    }
                    Biome after;
                    if (next != null && next.colors[i] != null) after = next.colors[i];
                    else {
                        String id = source == null ? null : source.column(i).biomeId();
                        if (id == null) after = null;
                        else {
                            if (id != lastId) { lastId = id; lastBiome = WorldMapPalette.sceneBiome(id); }
                            after = lastBiome;
                        }
                    }
                    if (before != after && !(before == null && after == uniform)) return true;
                }
            }
            return false;
        }

        private Biome color(WorldSurfaceChunk source, Samples samples, int i) {
            if (samples != null && samples.colors[i] != null) return samples.colors[i];
            String id = source == null ? null : source.column(i).biomeId();
            return id == null ? null : WorldMapPalette.sceneBiome(id);
        }

        @Override public Column column(int x, int z) {
            int slot = 4 + (z >> 4) * 3 + (x >> 4);
            boundaries |= 1 << slot;
            WorldSurfaceChunk source = sources[slot];
            return source == null ? null : source.column(index(x, z));
        }

        @Override public Biome at(int i, String fallback) {
            if (field == null && uniform == null) prepare();
            if (uniform != null) return uniform;
            if (colors[i] == null) {
                if (mixer == null) mixer = new Mixer();
                colors[i] = mixer.average(field, i & 15, i >> 4);
            }
            return colors[i] != null ? colors[i] : WorldMapPalette.sceneBiome(fallback);
        }

        private void prepare() {
            Biome[] scratch = new Biome[SIDE * SIDE];
            Biome first = null;
            boolean mixed = false;
            String lastId = null;
            Biome lastBiome = null;
            for (int z = -RADIUS; z < 16 + RADIUS; z++) {
                for (int x = -RADIUS; x < 16 + RADIUS; x++) {
                    int slot = 4 + (z >> 4) * 3 + (x >> 4);
                    int i = index(x, z);
                    Samples sample = samples[slot];
                    Biome value;
                    if (sample != null && sample.colors[i] != null) {
                        value = sample.colors[i];
                    } else {
                        WorldSurfaceChunk source = sources[slot];
                        String id = source == null ? null : source.column(i).biomeId();
                        if (id == null) value = null;
                        else {
                            if (id != lastId) { lastId = id; lastBiome = WorldMapPalette.sceneBiome(id); }
                            value = lastBiome;
                        }
                    }
                    if (value == null) continue;
                    scratch[(z + RADIUS) * SIDE + x + RADIUS] = value;
                    if (first == null) first = value;
                    else if (first != value) mixed = true;
                }
            }
            if (!mixed && first != null) {
                uniform = first;
            } else {
                field = scratch;
                colors = new Biome[256];
            }
        }
    }

    private static final class Mixer {
        private final Map<Map<Biome, Integer>, Biome> mixes = new LinkedHashMap<>(64, .75f, true);
        private final Map<Biome, Integer> weights = new HashMap<>(4);

        private Biome average(Biome[] field, int x, int z) {
            Biome first = null;
            int count = 0;
            weights.clear();
            for (int dz = 0; dz <= RADIUS * 2; dz++) {
                int row = (z + dz) * SIDE + x;
                for (int dx = 0; dx <= RADIUS * 2; dx++) {
                    Biome sample = field[row + dx];
                    if (sample == null) continue;
                    if (first == null) first = sample;
                    if (weights.isEmpty() && first != sample) weights.put(first, count);
                    if (!weights.isEmpty()) weights.merge(sample, 1, Integer::sum);
                    count++;
                }
            }
            if (weights.isEmpty()) return first;
            Biome cached = mixes.get(weights);
            if (cached != null) return cached;
            Biome blended = Biome.blend(weights);
            if (mixes.size() >= 512) mixes.remove(mixes.keySet().iterator().next());
            mixes.put(blended.samples(), blended);
            return blended;
        }
    }
}
