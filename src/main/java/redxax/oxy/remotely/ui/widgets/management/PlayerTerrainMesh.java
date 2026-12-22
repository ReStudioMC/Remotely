package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Block;
import redxax.restudio.Remodel.minecraft.MinecraftFluid;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Biome;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Highlight;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Node;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Tile;
import restudio.rebase.ui.worldmap.WorldMapPalette;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.resync.protocol.PlayerSections;
import restudio.resync.protocol.PlayerSections.Section;
import restudio.resync.protocol.PlayerSections.State;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class PlayerTerrainMesh {
    private static final int[] DX = {0, 0, 0, 0, -1, 1};
    private static final int[] DY = {-1, 1, 0, 0, 0, 0};
    private static final int[] DZ = {0, 0, -1, 1, 0, 0};
    final PlayerSections source;
    final List<Highlight> highlights;
    private final int ox, oy, oz;
    private final Map<Section, Part> parts = new HashMap<>();
    private final Map<ChunkCoord, Column> columns = new LinkedHashMap<>();

    PlayerTerrainMesh(PlayerSections source, PlayerTerrainMesh previous, int ox, int oy, int oz) {
        this.source = source;
        this.ox = ox;
        this.oy = oy;
        this.oz = oz;
        var grouped = new LinkedHashMap<ChunkCoord, List<Part>>();
        var targets = new ArrayList<Highlight>();
        for (Section section : source.sections()) {
            Part part = previous == null ? null : previous.parts.get(section);
            if (part == null || !part.matches(source, previous.source)) part = build(section);
            parts.put(section, part);
            targets.addAll(part.highlights);
            var pos = new ChunkCoord(section.x(), section.z());
            grouped.computeIfAbsent(pos, key -> new ArrayList<>()).add(part);
        }
        for (var entry : grouped.entrySet()) {
            var pos = entry.getKey();
            var layers = entry.getValue();
            layers.sort(Comparator.comparingInt(p -> p.section.y()));
            Column before = previous == null ? null : previous.columns.get(pos);
            columns.put(pos, before != null && before.layers.equals(layers) ? before : new Column(pos, layers, ox, oy, oz));
        }
        highlights = List.copyOf(targets);
    }

    private static final class Part {
        final Section section;
        final List<Block> blocks = new ArrayList<>();
        final List<Node> nodes = new ArrayList<>();
        final List<Highlight> highlights = new ArrayList<>();
        boolean fluid, chests;

        Part(Section section) { this.section = section; }

        boolean matches(PlayerSections next, PlayerSections previous) {
            if (chests && !next.open().equals(previous.open())) return false;
            for (int face = 0; face < 6; face++) {
                int x = section.x() + DX[face], y = section.y() + DY[face], z = section.z() + DZ[face];
                Section a = next.section(x, y, z), b = previous.section(x, y, z);
                if (a == b) continue;
                if (a == null || b == null) return false;
                int edge = (face & 1) == 0 ? 15 : 0;
                for (int i = 0; i < 256; i++) {
                    int at = switch (face >> 1) {
                        case 0 -> edge << 8 | i;
                        case 1 -> (i & 240) << 4 | edge << 4 | (i & 15);
                        default -> i << 4 | edge;
                    };
                    if (!a.state(at).equals(b.state(at)) || a.light(at) != b.light(at)) return false;
                }
            }
            return true;
        }
    }

    private Part build(Section section) {
        var part = new Part(section);
        int cx = section.x(), cy = section.y(), cz = section.z();
        int sx = cx << 4, sy = cy << 4, sz = cz << 4;
        Section n0 = source.section(cx, cy - 1, cz);
        Section n1 = source.section(cx, cy + 1, cz);
        Section n2 = source.section(cx, cy, cz - 1);
        Section n3 = source.section(cx, cy, cz + 1);
        Section n4 = source.section(cx - 1, cy, cz);
        Section n5 = source.section(cx + 1, cy, cz);
        boolean hasOpen = !source.open().isEmpty();
        State last = null;
        boolean skip = false, solid = false, chest = false, keepHidden = false;
        int color = 0;
        String medium = null;
        State lastAdj = null;
        String lastAdjMedium = null;
        String lastBiome = null;
        Biome lastSceneBiome = null;
        for (int i = 0; i < 4096; i++) {
            State state = section.state(i);
            if (state.air()) continue;
            String name = state.name();
            if (state != last) {
                last = state;
                skip = name.equals("minecraft:barrier") || name.equals("minecraft:structure_void") || name.startsWith("minecraft:light[") || name.equals("minecraft:light");
                if (skip) continue;
                color = Highlight.color(name);
                medium = MinecraftFluid.medium(name);
                solid = state.solid() && state.collision();
                chest = name.contains("chest");
                keepHidden = state.waterlogged() || MinecraftFluid.plant(name) || name.startsWith("minecraft:bubble_column");
            } else if (skip) continue;
            int lx = i & 15, ly = i >> 8, lz = i >> 4 & 15;
            int x = sx + lx, y = sy + ly, z = sz + lz;
            if (color != 0) part.highlights.add(new Highlight(x - ox, y - oy, z - oz, 1, color, name));
            int faces = 0, light = -1;
            long sides = 0;
            if (solid || medium != null) {
                for (int face = 0; face < 6; face++) {
                    Section other;
                    int at;
                    switch (face) {
                        case 0 -> {
                            if (ly > 0) { other = section; at = i - 256; }
                            else { other = n0; at = 3840 | (lz << 4) | lx; }
                        }
                        case 1 -> {
                            if (ly < 15) { other = section; at = i + 256; }
                            else { other = n1; at = (lz << 4) | lx; }
                        }
                        case 2 -> {
                            if (lz > 0) { other = section; at = i - 16; }
                            else { other = n2; at = (ly << 8) | 240 | lx; }
                        }
                        case 3 -> {
                            if (lz < 15) { other = section; at = i + 16; }
                            else { other = n3; at = (ly << 8) | lx; }
                        }
                        case 4 -> {
                            if (lx > 0) { other = section; at = i - 1; }
                            else { other = n4; at = (ly << 8) | (lz << 4) | 15; }
                        }
                        default -> {
                            if (lx < 15) { other = section; at = i + 1; }
                            else { other = n5; at = (ly << 8) | (lz << 4); }
                        }
                    }
                    if (other == null) {
                        if (face == 1) faces |= 2;
                        continue;
                    }
                    State adjacent = other.state(at);
                    if (adjacent.collision() && adjacent.solid()) continue;
                    if (medium != null) {
                        String adjMedium;
                        if (adjacent == lastAdj) adjMedium = lastAdjMedium;
                        else {
                            lastAdj = adjacent;
                            adjMedium = lastAdjMedium = MinecraftFluid.medium(adjacent.name());
                        }
                        if (medium.equals(adjMedium)) {
                            int level = adjacent.level();
                            if (face < 2 || (faces & 2) == 0 || level <= 0 || level >= 8 || state.level() < 8 && state.level() >= level) continue;
                        }
                    }
                    faces |= 1 << face;
                    if (solid) {
                        int sample = emission(other.light(at), state.emission());
                        if (light < 0) light = sample;
                        else sides |= (long) (light ^ sample) << (face * 8);
                    }
                }
                if (faces == 0 && !keepHidden) continue;
            } else faces = 63;
            if (light < 0) light = emission(section.light(i), state.emission());
            if (chest) {
                part.chests = true;
                if (hasOpen) {
                    for (var open : source.open()) {
                        if (open.x() == x && open.y() == y && open.z() == z) {
                            name = name.endsWith("]") ? name.substring(0, name.length() - 1) + ",open=true]" : name + "[open=true]";
                            break;
                        }
                    }
                }
            }
            String biome = section.biome(i);
            Biome sceneBiome;
            if (biome == lastBiome) sceneBiome = lastSceneBiome;
            else {
                lastBiome = biome;
                sceneBiome = lastSceneBiome = WorldMapPalette.sceneBiome(biome);
            }
            part.fluid |= medium != null;
            part.blocks.add(new Block(x, y, z, name, biome, faces, light, sides));
            part.nodes.add(MinecraftScene.terrainBlock(name, sceneBiome, faces, x, y, z, ox, oy, oz, light, sides));
        }
        return part;
    }

    static int index(int x, int y, int z) {
        return (y & 15) << 8 | (z & 15) << 4 | (x & 15);
    }

    private static int emission(int packed, int power) {
        return (packed & 240) | Math.max(packed & 15, power);
    }

    boolean sameNearby(PlayerTerrainMesh other, int x, int y, int z) {
        int radius = Math.max(8, (int) Math.ceil(source.reach()) + 2);
        if (radius != Math.max(8, (int) Math.ceil(other.source.reach()) + 2)) return false;
        for (int sx = x - radius >> 4; sx <= x + radius >> 4; sx++) {
            for (int sz = z - radius >> 4; sz <= z + radius >> 4; sz++) {
                for (int sy = y - radius >> 4; sy <= y + radius >> 4; sy++) {
                    Section a = source.section(sx, sy, sz);
                    Section b = other.source.section(sx, sy, sz);
                    if (a != b) return false;
                    if (a != null && parts.get(a) != other.parts.get(a)) return false;
                }
            }
        }
        return true;
    }

    List<Block> nearby(int x, int y, int z) {
        var blocks = new ArrayList<Block>();
        int radius = Math.max(8, (int) Math.ceil(source.reach()) + 2);
        for (int sx = x - radius >> 4; sx <= x + radius >> 4; sx++) {
            for (int sz = z - radius >> 4; sz <= z + radius >> 4; sz++) {
                for (int sy = y - radius >> 4; sy <= y + radius >> 4; sy++) {
                    Part part = parts.get(source.section(sx, sy, sz));
                    if (part == null) continue;
                    for (Block block : part.blocks) {
                        if (Math.abs(block.x() - x) <= radius && Math.abs(block.y() - y) <= radius && Math.abs(block.z() - z) <= radius)
                            blocks.add(block);
                    }
                }
            }
        }
        return List.copyOf(blocks);
    }

    void addDistant(ChunkCoord pos, List<Highlight> saved, List<Highlight> targets) {
        Column live = columns.get(pos);
        if (live == null) {
            targets.addAll(saved);
            return;
        }
        for (Highlight target : saved) {
            int start = (int) target.y(), end = start + (int) target.height();
            int first = start;
            for (int y = start; y < end; y++) {
                if (live.at(y) == null) continue;
                if (first < y) targets.add(new Highlight(target.x(), first, target.z(), y - first, target.color(), target.state()));
                first = y + 1;
            }
            if (first < end) targets.add(first == start ? target
                    : new Highlight(target.x(), first, target.z(), end - first, target.color(), target.state()));
        }
    }

    void overlay(List<Tile> tiles) {
        Map<ChunkCoord, Tile> under = new HashMap<>();
        tiles.removeIf(tile -> {
            var pos = new ChunkCoord((tile.x() + ox) >> 4, (tile.z() + oz) >> 4);
            if (!columns.containsKey(pos)) return false;
            under.put(pos, tile);
            return true;
        });
        var nearby = new ArrayList<Tile>(columns.size());
        for (var entry : columns.entrySet()) {
            Tile tile = entry.getValue().merge(under.get(entry.getKey()));
            if (!tile.nodes().isEmpty()) nearby.add(tile);
        }
        tiles.addAll(0, nearby);
    }

    private static final class Column implements Tile.Lighting {
        final List<Part> layers;
        final int oy, min;
        final Section[] grid;
        final Tile tile;
        private Tile base, merged;

        Column(ChunkCoord pos, List<Part> layers, int ox, int oy, int oz) {
            this.layers = layers;
            this.oy = oy;
            min = layers.getFirst().section.y();
            int max = layers.getLast().section.y();
            grid = new Section[max - min + 1];
            var nodes = new ArrayList<Node>();
            boolean fluid = false;
            for (Part part : layers) {
                nodes.addAll(part.nodes);
                grid[part.section.y() - min] = part.section;
                fluid |= part.fluid;
            }
            tile = new Tile((pos.chunkX() << 4) - ox, (pos.chunkZ() << 4) - oz, min * 16 - oy, (max + 1) * 16 - oy, nodes, fluid, this);
        }

        private Section at(int y) {
            int row = ((y + oy) >> 4) - min;
            return row >= 0 && row < grid.length ? grid[row] : null;
        }

        @Override public int sample(int localX, int y, int localZ) {
            Section section = at(y);
            if (section == null) return UNKNOWN;
            int i = index(localX, y + oy, localZ);
            return section.state(i).opaque() ? BLOCKED : section.light(i);
        }

        Tile merge(Tile surface) {
            if (surface == null) return tile;
            if (surface == base) return merged;
            base = surface;
            List<Node> combined = null;
            for (var node : surface.nodes()) {
                if (at((int) node.y()) != null) continue;
                if (combined == null) combined = new ArrayList<>(tile.nodes());
                combined.add(node);
            }
            merged = combined == null ? tile : new Tile(tile.x(), tile.z(), Math.min(tile.bottom(), surface.bottom()),
                    Math.max(tile.top(), surface.top()), combined, true, this);
            return merged;
        }
    }
}
