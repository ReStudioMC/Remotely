package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.ui.server.RetraceBatch.Region;
import redxax.restudio.Remodel.math.Matrix4f;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rebase.ui.worldmap.WorldMapPalette;
import restudio.resync.protocol.RetraceSection;
import restudio.resync.protocol.RetraceSection.Provider;
import restudio.resync.protocol.RetraceSection.Tile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class RetraceSectionView {
    private static final String AIR = "minecraft:air";
    private static final Cell EMPTY = new Cell(AIR, null, null);
    private static final int MISSING = 0xffe6aa61;
    private static final Set<String> SOLID = Set.of("stone", "deepslate", "cobbled_deepslate", "tuff", "calcite", "granite", "diorite", "andesite",
        "grass_block", "dirt", "coarse_dirt", "rooted_dirt", "podzol", "mycelium", "mud", "clay", "gravel", "sand", "red_sand",
        "sandstone", "red_sandstone", "cobblestone", "mossy_cobblestone", "bedrock", "obsidian", "netherrack", "basalt", "blackstone",
        "end_stone", "soul_soil", "magma_block", "stone_bricks", "mossy_stone_bricks", "deepslate_bricks", "deepslate_tiles", "bricks",
        "nether_bricks", "smooth_stone", "snow_block", "moss_block", "packed_mud", "mud_bricks");

    record Cell(String state, Provider provider, Tile tile) {}
    record Slice(List<MinecraftScene.Node> nodes, Map<RetraceBatch.Cell, String> details, String status, boolean interactive) {}

    private final RetraceSection section;
    private final Provider[] providers;
    private final Tile[] tiles;
    private final boolean[] opaque;

    RetraceSectionView(RetraceSection section) {
        this.section = section;
        providers = new Provider[RetraceSection.CELLS];
        tiles = new Tile[RetraceSection.CELLS];
        opaque = section == null ? new boolean[0] : new boolean[section.blocks().size()];
        if (section != null) {
            for (Provider provider : section.providers()) providers[provider.index()] = provider;
            for (Tile tile : section.tiles()) tiles[tile.index()] = tile;
            for (int i = 0; i < opaque.length; i++) opaque[i] = solid(section.blocks().get(i));
        }
    }

    boolean occupied(int index) {
        return section != null && (!air(state(index)) || providers[index] != null || tiles[index] != null);
    }

    boolean opaque(int index, String override) {
        if (override != null) return solid(override);
        return section != null && providers[index] == null && tiles[index] == null && opaque[section.blockIndex(index)];
    }

    private static boolean solid(String state) {
        if (!state.startsWith("minecraft:") || state.indexOf(' ') >= 0) return false;
        int end = state.indexOf('[');
        String id = state.substring(10, end < 0 ? state.length() : end);
        return SOLID.contains(id) || id.endsWith("_ore") || id.endsWith("_planks") || id.endsWith("_log")
            || id.endsWith("_wool") || id.endsWith("_concrete") || id.endsWith("_terracotta");
    }

    boolean differs(RetraceSectionView other, int i) {
        String a = state(i), b = other.state(i);
        return !a.equals(b) && !(air(a) && air(b)) || !Objects.equals(providers[i], other.providers[i])
            || !Objects.equals(tiles[i], other.tiles[i]);
    }

    private String state(int i) {
        return section == null ? AIR : section.block(i);
    }

    private static boolean air(String state) {
        return state.equals(AIR) || state.equals("minecraft:cave_air") || state.equals("minecraft:void_air");
    }

    static Boolean recordedPresence(String value) {
        if (value.isBlank()) return null;
        if (air(value)) return false;
        return value.startsWith("minecraft:") ? true : null;
    }

    Boolean presence(String value, int i) {
        Cell recorded = evidence(value, i);
        if (recorded.provider() != null || recorded.tile() != null) return true;
        if (recorded.state() == null) return recordedPresence(value);
        return !air(recorded.state());
    }

    private Cell cell(int index) {
        return section == null ? EMPTY : new Cell(state(index), providers[index], tiles[index]);
    }

    Cell evidence(String value, int i) {
        Cell base = cell(i);
        Provider provider = base.provider();
        if (provider != null) {
            String prefix = provider.provider() + " " + provider.kind() + " " + provider.externalId() + " ";
            if (value.startsWith(prefix)) return providerEvidence(provider.provider(), provider.kind(), provider.externalId(), value.substring(prefix.length()), base, i);
        }
        String[] parts = value.split(" ", 4);
        if (parts.length == 4 && (parts[1].equals("furniture") || parts[1].equals("block"))) {
            return providerEvidence(parts[0], parts[1], parts[2], parts[3], base, i);
        }
        Tile tile = tile(value, base.state(), i);
        if (tile != null) return new Cell(base.state(), null, tile);
        if (value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+(?:\\[[a-z0-9_.,=:-]+])?")) {
            return value.equals(base.state()) && provider == null ? base : new Cell(value, null, null);
        }
        return new Cell(null, null, null);
    }

    private static Cell providerEvidence(String provider, String kind, String identity, String variant, Cell base, int index) {
        Tile tile = null;
        for (String type : List.of("sign", "banner", "skull")) {
            int suffix = variant.lastIndexOf(" " + type + " {");
            if (suffix < 0) continue;
            tile = tile(variant.substring(suffix + 1), base.state(), index);
            if (tile != null) {
                variant = variant.substring(0, suffix);
                break;
            }
        }
        try {
            return new Cell(base.state(), new Provider(index, provider, kind, identity, variant), tile);
        } catch (IllegalArgumentException invalid) {
            return new Cell(null, null, null);
        }
    }

    private static Tile tile(String value, String base, int index) {
        int start = value.indexOf(" {");
        if (start < 0) return null;
        String kind = value.substring(0, start);
        boolean matches = switch (kind) {
            case "sign" -> base.contains("_sign");
            case "banner" -> base.contains("_banner");
            case "skull" -> base.contains("_skull") || base.contains("_head");
            default -> false;
        };
        return matches ? new Tile(index, kind, value.substring(start + 1)) : null;
    }

    Slice slice(Region region, Region origin, Set<Integer> changes, Map<Integer, String> evidence, RetraceVolume volume, boolean browsing) {
        var biomes = section == null ? List.of(WorldMapPalette.sceneBiome("minecraft:plains"))
            : section.biomes().stream().map(WorldMapPalette::sceneBiome).toList();
        var blocks = new ArrayList<MinecraftScene.Node>();
        var details = new HashMap<RetraceBatch.Cell, String>();
        int offsetX = region.x() - origin.x(), offsetY = region.y() - origin.y(), offsetZ = region.z() - origin.z();
        boolean interactive = false;
        int missing = 0;
        for (int i = 0; i < RetraceSection.CELLS; i++) {
            String value = evidence.get(i);
            boolean marker = changes.contains(i);
            if (!marker && value == null && !occupied(i)) continue;
            int faces = volume.faces(region, i, marker);
            if (faces == 0) continue;
            Cell cell = value == null ? cell(i) : evidence(value, i);
            var position = new RetraceBatch.Cell(region, i);
            String state = cell.state();
            Provider custom = cell.provider();
            Tile tile = cell.tile();
            int dx = i & 15, dy = i >> 8, dz = i >> 4 & 15;
            int x = offsetX + dx, y = offsetY + dy, z = offsetZ + dz;
            String id = null;
            if (state == null) {
                details.put(position, "Recorded Block Model Unavailable");
                missing++;
                continue;
            }
            if (custom != null) {
                if ("hitbox".equalsIgnoreCase(custom.kind())) continue;
                if (id == null) id = browsing ? position.id() : "$recorded";
                details.put(position, custom.provider() + " • " + custom.kind() + " • " + custom.externalId());
                if ("furniture".equalsIgnoreCase(custom.kind())) {
                    try {
                        blocks.add(furniture(custom.variant(), id, x, y, z));
                    } catch (RuntimeException invalid) {
                        missing++;
                        blocks.add(missing(id, x, y, z));
                    }
                    interactive = true;
                    continue;
                }
                if ("block".equalsIgnoreCase(custom.kind()) && !custom.variant().isBlank()) {
                    state = custom.variant();
                } else {
                    missing++;
                    blocks.add(missing(id, x, y, z));
                    interactive = true;
                    continue;
                }
            }
            if (air(state)) {
                if (marker) details.put(position, "Air");
                continue;
            }
            if (tile != null) {
                if (id == null) id = browsing ? position.id() : "$tile";
                try {
                    var recorded = RecordedTile.prepare(tile, state, id, x, y, z);
                    details.merge(position, recorded.detail(), (provider, detail) -> provider + "\n" + detail);
                    blocks.addAll(recorded.nodes());
                    if (recorded.missing()) missing++;
                    if (!recorded.nodes().isEmpty()) interactive = true;
                    if (recorded.block() == null) continue;
                    state = recorded.block();
                } catch (RuntimeException invalid) {
                    details.put(position, "Block Details Unavailable");
                    missing++;
                }
            }
            if (marker) details.putIfAbsent(position, describe(state));
            int sky = section == null ? -1 : section.skyLight(i), block = section == null ? -1 : section.blockLight(i);
            int light = sky < 0 || block < 0 ? -1 : sky << 4 | block;
            var node = MinecraftScene.terrainBlock(state, biomes.get(section == null ? 0 : section.biomeIndex(i)), faces,
                position.x(), position.y(), position.z(), origin.x(), origin.y(), origin.z(), light);
            blocks.add(node);
        }
        String status = missing == 0 ? "" : missing == 1 ? "One Block Model Unavailable" : missing + " Block Models Unavailable";
        return new Slice(List.copyOf(blocks), Map.copyOf(details), status, interactive);
    }

    static String describe(String block) {
        if (block.isBlank()) return "Recorded State Unavailable";
        if (air(block)) return "Air";
        int start = block.indexOf('[');
        if (start >= 0 && block.endsWith("]") && !block.contains(" {")) {
            return RetraceScreen.blockName(block) + "\n" + block.substring(start + 1, block.length() - 1).replace("=", "  ").replace(",", "\n");
        }
        return RetraceScreen.blockName(block);
    }

    private static MinecraftScene.Node missing(String id, int x, int y, int z) {
        return new MinecraftScene.Node(id, new MinecraftScene.Box(1, 1, 1, MISSING), new Matrix4f().translate(.5f, 0, .5f),
            "fixed", false, 0, x, y, z);
    }

    private static MinecraftScene.Node furniture(String variant, String id, int x, int y, int z) {
        var item = FlowJson.parse(variant).getAsJsonObject();
        var values = item.getAsJsonArray("matrix");
        if (values.size() != 16) throw new IllegalArgumentException("Invalid Furniture Transform");
        float[] matrix = new float[16];
        for (int i = 0; i < matrix.length; i++) {
            matrix[i] = values.get(i).getAsFloat();
            if (!Float.isFinite(matrix[i]) || Math.abs(matrix[i]) > 4096) throw new IllegalArgumentException("Invalid Furniture Transform");
        }
        String material = item.get("item").getAsString();
        Integer model = item.has("modelData") && !item.get("modelData").isJsonNull() ? item.get("modelData").getAsInt() : null;
        Map<String, Object> tag = item.has("components") && item.get("components").isJsonObject()
            ? Map.of("components", FlowJson.value(item.get("components"))) : Map.of();
        var rendered = new MinecraftRenderItem(material, 1, null, List.of(), model, tag, Map.of());
        if (rendered.isEmpty()) throw new IllegalArgumentException("Missing Furniture Item");
        var content = new MinecraftScene.Item(rendered, FlowJson.string(item, "context", "fixed"), false);
        return new MinecraftScene.Node(id, content, new Matrix4f().set(matrix), "fixed", false, 0, x, y, z);
    }

}
