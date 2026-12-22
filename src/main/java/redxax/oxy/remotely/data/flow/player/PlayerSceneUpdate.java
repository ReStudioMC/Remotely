package redxax.oxy.remotely.data.flow.player;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.restudio.Remodel.minecraft.MinecraftFluid;
import redxax.restudio.Remodel.minecraft.MinecraftGameItems;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.resync.protocol.PlayerSceneView;
import restudio.resync.protocol.PlayerSections;
import restudio.resync.protocol.PlayerSceneTrait;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static restudio.resync.protocol.PlayerSceneView.MAX_ACTORS;
import static restudio.resync.protocol.PlayerSceneView.MAX_BLOCKS;
import static restudio.resync.protocol.PlayerSceneView.MAX_PALETTE;
import static restudio.resync.protocol.PlayerSceneView.SCALE;

public record PlayerSceneUpdate(String viewId, String world, long tick, long cloudTime, float skyTime, int moonPhase, boolean advancing, double x, double y, double z,
                                float clearance, float eyeHeight, int eyeFluid, boolean enclosed, Target target, List<Block> blocks, List<Actor> actors,
                                List<Damage> damage, List<Particle> particles, List<Sound> sounds, PlayerSections sections) {
    public record Layers(boolean mapView, boolean entities, boolean particles, boolean sounds, int entityTicks) {
        public Layers(boolean mapView, boolean entities, boolean particles, boolean sounds) {
            this(mapView, entities, particles, sounds, 2);
        }

        public Layers { entityTicks = Math.clamp(entityTicks, 1, 1200); }

        public static final Layers PREVIEW = new Layers(false, true, true, false);
        public static final Layers AUDIBLE = new Layers(false, true, true, true);
    }

    public record Sound(String event, double x, double y, double z, float volume, float pitch) {}
    public boolean firstPerson() { return eyeHeight > 0; }

    public record Target(double x, double y, double z, float width, float height, float depth) {}

    public record Damage(UUID id, boolean lethal) {}
    public record Particle(String type, double x, double y, double z, int count, float dx, float dy, float dz, float speed, int color, String material, float scale) {}

    public record Block(int x, int y, int z, String state, String biome, int faces, int light, long sides) {
        public Block(int x, int y, int z, String state, String biome, int faces, int light) {
            this(x, y, z, state, biome, faces, light, 0);
        }

        public Block(int x, int y, int z, String state, String biome, int faces) {
            this(x, y, z, state, biome, faces, -1);
        }
    }
    public record Actor(UUID id, String type, String name, double x, double y, double z, float yaw, float headYaw, float pitch, boolean baby, Map<String, Object> tag) {}

    public static Map<String, Object> objectTraits(UUID id, JsonArray encoded) {
        return Stream.traits(id, null, encoded);
    }

    public static final class Stream {
        private record Cell(int x, int y, int z) {}
        private record State(String model, String biome, int faces, int light, long sides) {}
        private final UUID playerId;
        private final String viewId;
        private final int generation;
        private final List<String> biomes = new ArrayList<>();
        private final List<State> palette = new ArrayList<>();
        private final Map<Cell, Block> terrain = new LinkedHashMap<>();
        private final Actor[] slots = new Actor[MAX_ACTORS];
        private long x, y, z;
        private long epoch = -1;
        private long gameOffset;
        private String world;
        private float clearance, eyeHeight;
        private int eyeFluid;
        private boolean enclosed;
        private Target target;
        private float skyTime;
        private int moonPhase;
        private boolean advancing;
        private boolean sampleLight;
        private PlayerSections sections;

        public Stream(UUID playerId, String viewId, int generation) {
            this.playerId = playerId;
            this.viewId = viewId;
            this.generation = generation;
        }

        public boolean current(UUID player, int connection) {
            return generation == connection && playerId.equals(player);
        }

        public PlayerVisualEvent motion(JsonObject json, int connection, long received) {
            if (generation != connection || epoch < 0 || FlowJson.longValue(json, "epoch", -1) != epoch) return null;
            double px = FlowJson.decimal(json, "x", Double.NaN), py = FlowJson.decimal(json, "y", Double.NaN), pz = FlowJson.decimal(json, "z", Double.NaN);
            if (!Double.isFinite(px) || !Double.isFinite(py) || !Double.isFinite(pz)) return null;
            var motion = new PlayerVisualEvent.Motion(viewId, FlowJson.longValue(json, "control", 0), FlowJson.longValue(json, "input", -1),
                    px, py, pz, FlowJson.bool(json, "blocked", false));
            return new PlayerVisualEvent(playerId, 0, 0, "motion", false, false, false, 0, null, "", "", null, null,
                    FlowJson.longValue(json, "t", -1), received, epoch, "", generation, null, false, false, FlowJson.bool(json, "grounded", false), motion);
        }

        public PlayerVisualEvent read(JsonObject json, int connection, long tick, long received) {
            if (generation != connection) return null;
            boolean reset = json.has("e");
            if (reset) {
                epoch = FlowJson.longValue(json, "e", -1);
                if (!json.has("p")) throw new IllegalArgumentException("Missing Scene Position");
                world = FlowJson.string(json, "w", "");
                gameOffset = FlowJson.longValue(json, "g", 0);
                sampleLight = FlowJson.bool(json, "l", false);
                if (world.isBlank()) throw new IllegalArgumentException("Missing Scene World");
                biomes.clear();
                palette.clear();
                terrain.clear();
                sections = null;
                for (int i = 0; i < slots.length; i++) slots[i] = null;
                x = y = z = 0;
            }
            if (epoch < 0) throw new IllegalArgumentException("Missing Scene Baseline");
            tick = FlowJson.longValue(json, "t", tick);
            if (reset || json.has("d")) {
                skyTime = json.get("d").getAsInt() / 24000f;
                moonPhase = FlowJson.integer(json, "m", reset ? 0 : moonPhase);
                if (moonPhase < 0 || moonPhase > 7) throw new IllegalArgumentException("Invalid Scene Moon Phase");
                advancing = FlowJson.bool(json, "cycle", false);
            }
            if (reset || json.has("k")) enclosed = FlowJson.bool(json, "k", false);
            if (reset || json.has("u")) {
                eyeFluid = FlowJson.integer(json, "u", PlayerSceneView.AIR);
                if (eyeFluid < PlayerSceneView.AIR || eyeFluid > PlayerSceneView.LAVA) throw new IllegalArgumentException("Invalid Camera Fluid");
            }
            if (reset || json.has("h")) {
                eyeHeight = FlowJson.integer(json, "h", 0) / (float) SCALE;
                if (eyeHeight < 0 || eyeHeight > 64) throw new IllegalArgumentException("Invalid Scene Eye Height");
            }
            if (reset || json.has("c")) {
                clearance = json.get("c").getAsInt() / (float) SCALE;
                if (clearance <= 0 || clearance > PlayerSceneView.MAX_DISTANCE) throw new IllegalArgumentException("Invalid Scene Clearance");
            }
            long oldX = x, oldY = y, oldZ = z;
            if (json.has("p")) {
                JsonArray position = json.getAsJsonArray("p");
                x += position.get(0).getAsLong();
                y += position.get(1).getAsLong();
                z += position.get(2).getAsLong();
            }
            if (reset || json.has("j")) target = target(json.getAsJsonArray("j"));
            if (json.has("i")) {
                for (JsonElement entry : json.getAsJsonArray("i")) {
                    String biome = entry.getAsString();
                    if (biome.isBlank() || biome.length() > 256 || biomes.size() >= MAX_PALETTE) throw new IllegalArgumentException("Invalid Scene Biome");
                    biomes.add(biome);
                }
            }
            if (json.has("s")) {
                JsonArray models = json.getAsJsonArray("s");
                long[] sides = null;
                if (sampleLight && json.has("faceLight")) {
                    JsonArray packed = json.getAsJsonArray("faceLight");
                    if (models.size() > MAX_PALETTE || (packed.size() & 1) != 0 || packed.size() > models.size() * 2)
                        throw new IllegalArgumentException("Invalid Scene Face Lights");
                    sides = new long[models.size()];
                    for (int i = 0; i < packed.size(); i += 2) {
                        int index = packed.get(i).getAsInt();
                        long value = packed.get(i + 1).getAsLong();
                        if (index < 0 || index >= sides.length || value >>> 48 != 0 || sides[index] != 0)
                            throw new IllegalArgumentException("Invalid Scene Face Light");
                        sides[index] = value;
                    }
                }
                int start = palette.size();
                for (JsonElement entry : models) {
                    JsonArray row = entry.isJsonArray() ? entry.getAsJsonArray() : null;
                    if (row != null && row.size() != (sampleLight ? 2 : 3)) throw new IllegalArgumentException("Invalid Scene Palette Entry");
                    JsonElement model = row == null ? entry : row.get(0);
                    String state = model.getAsJsonPrimitive().isNumber() ? palette.get(model.getAsInt() - 1).model : model.getAsString();
                    int surface = row == null ? 0 : row.get(1).getAsInt();
                    String biome = biomes.get(sampleLight ? PlayerSceneView.biome(surface) : surface);
                    int faces = sampleLight ? PlayerSceneView.faces(surface) : row == null ? 63 : row.get(2).getAsInt();
                    int light = sampleLight ? PlayerSceneView.light(surface) : -1;
                    if (state.isBlank() || state.length() > 1024 || palette.size() >= MAX_PALETTE || faces < 0 || faces > 63
                            || faces == 0 && !MinecraftFluid.waterlogged(state) && !state.startsWith("minecraft:bubble_column")) {
                        throw new IllegalArgumentException("Invalid Scene Palette");
                    }
                    palette.add(new State(state, biome, faces, light, sides == null ? 0 : sides[palette.size() - start]));
                }
            }
            boolean compact = json.has("q"), changed = compact || json.has("b");
            if (changed) {
                if (compact && json.has("b")) throw new IllegalArgumentException("Conflicting Scene Cells");
                int ox = origin(oldX), oy = origin(oldY), oz = origin(oldZ);
                int nx = origin(x), ny = origin(y), nz = origin(z);
                PlayerSceneView.CellConsumer apply = (dx, dy, dz, state) -> {
                    if (state == 0) terrain.remove(new Cell(ox + dx, oy + dy, oz + dz));
                    else {
                        Cell cell = new Cell(nx + dx, ny + dy, nz + dz);
                        State data = palette.get(state - 1);
                        terrain.put(cell, new Block(cell.x, cell.y, cell.z, data.model, data.biome, data.faces, data.light, data.sides));
                    }
                };
                if (compact) PlayerSceneView.readCompact(json.get("q").getAsString(), apply);
                else PlayerSceneView.readCells(json.get("b").getAsString(), apply);
                if (terrain.size() > MAX_BLOCKS) throw new IllegalArgumentException("Too Many Scene Blocks");
            }
            if (json.has("sections")) sections = PlayerSections.read(sections, json.get("sections").getAsString());
            if (sections != null && changed) throw new IllegalArgumentException("Conflicting Scene Terrain");
            List<Block> blocks = reset || changed ? List.copyOf(terrain.values()) : null;
            List<Damage> damage = damage(json);
            List<Actor> actors = reset || json.has("a") || json.has("r") ? actors(json) : null;
            PlayerSceneUpdate update = new PlayerSceneUpdate(viewId, world, tick, tick + gameOffset, skyTime, moonPhase, advancing, units(x), units(y), units(z),
                    clearance, eyeHeight, eyeFluid, enclosed, target, blocks, actors, damage, particles(json), sounds(json), sections);
            return new PlayerVisualEvent(playerId, 0, 0, "scene", false, false, false, 0, null, "", "", null, null,
                    tick, received, epoch, "", generation, update, false, false, true, null);
        }

        private List<Damage> damage(JsonObject json) {
            int lethal = FlowJson.integer(json, "die", 0);
            int changed = lethal | FlowJson.integer(json, "hit", 0);
            if (changed == 0) return List.of();
            List<Damage> result = new ArrayList<>(Integer.bitCount(changed));
            while (changed != 0) {
                int index = Integer.numberOfTrailingZeros(changed);
                Actor actor = slots[index];
                if (actor != null) result.add(new Damage(actor.id(), (lethal & 1 << index) != 0));
                changed &= changed - 1;
            }
            return List.copyOf(result);
        }

        private List<Sound> sounds(JsonObject json) {
            if (!json.has("sounds")) return List.of();
            JsonArray rows = json.getAsJsonArray("sounds");
            if (rows.size() > 32) throw new IllegalArgumentException("Too Many Scene Sounds");
            List<Sound> result = new ArrayList<>(rows.size());
            for (JsonElement entry : rows) {
                JsonArray row = entry.getAsJsonArray();
                if (row.size() != 6) throw new IllegalArgumentException("Invalid Scene Sound");
                String event = row.get(0).getAsString();
                float volume = row.get(4).getAsFloat(), pitch = row.get(5).getAsFloat();
                if (event.isBlank() || event.length() > 256 || !(volume >= 0 && volume <= 16) || !(pitch >= .5f && pitch <= 2))
                    throw new IllegalArgumentException("Invalid Scene Sound");
                result.add(new Sound(event, units(x + offset(row, 1)), units(y + offset(row, 2)), units(z + offset(row, 3)), volume, pitch));
            }
            return List.copyOf(result);
        }

        private List<Particle> particles(JsonObject json) {
            if (!json.has("fx")) return List.of();
            JsonArray rows = json.getAsJsonArray("fx");
            if (rows.size() > PlayerSceneView.MAX_EMITTERS) throw new IllegalArgumentException("Too Many Scene Particles");
            List<Particle> result = new ArrayList<>(rows.size());
            for (JsonElement entry : rows) {
                JsonArray row = entry.getAsJsonArray();
                if (row.size() < 9 || row.size() > 11) throw new IllegalArgumentException("Invalid Scene Particle");
                String type = row.get(0).getAsString();
                int count = row.get(4).getAsInt();
                float dx = row.get(5).getAsFloat(), dy = row.get(6).getAsFloat(), dz = row.get(7).getAsFloat(), speed = row.get(8).getAsFloat();
                JsonElement data = row.size() >= 10 ? row.get(9) : null;
                float scale = row.size() == 11 ? row.get(10).getAsFloat() : 1;
                int color = -1;
                String material = null;
                if (data != null && !data.isJsonNull()) {
                    if (data.getAsJsonPrimitive().isNumber()) color = data.getAsInt() & 0xFFFFFF;
                    else material = data.getAsString();
                }
                if (type.isEmpty() || type.length() > 128 || count < 0 || count > PlayerSceneView.MAX_PARTICLES
                        || !(scale >= .01f && scale <= 4) || material != null && material.length() > 1024 || !Float.isFinite(dx) || !Float.isFinite(dy) || !Float.isFinite(dz) || !Float.isFinite(speed))
                    throw new IllegalArgumentException("Invalid Scene Particle");
                result.add(new Particle(type, units(x + offset(row, 1)), units(y + offset(row, 2)), units(z + offset(row, 3)),
                        count, dx, dy, dz, speed, color, material, scale));
            }
            return List.copyOf(result);
        }

        private static int offset(JsonArray row, int i) {
            int value = row.get(i).getAsInt();
            if (Math.abs((long) value) > PlayerSceneView.PARTICLE_RANGE * SCALE) throw new IllegalArgumentException("Invalid Scene Particle Position");
            return value;
        }

        private Target target(JsonArray row) {
            if (row == null || row.isEmpty()) return null;
            if (row.size() != 3 && row.size() != 6) throw new IllegalArgumentException("Invalid Scene Target");
            for (int i = 0; i < row.size(); i++) {
                int n = row.get(i).getAsInt();
                if (i < 3 ? n < -32 * SCALE || n > 32 * SCALE : n < 1 || n > 4 * SCALE) throw new IllegalArgumentException("Invalid Scene Target Bounds");
            }
            double tx = units(x + row.get(0).getAsInt()), ty = units(y + row.get(1).getAsInt()), tz = units(z + row.get(2).getAsInt());
            if (row.size() == 3) return new Target(tx, ty, tz, 1, 1, 1);
            return new Target(tx, ty, tz, (float) units(row.get(3).getAsInt()), (float) units(row.get(4).getAsInt()), (float) units(row.get(5).getAsInt()));
        }

        private List<Actor> actors(JsonObject json) {
            int removed = FlowJson.integer(json, "r", 0);
            for (int i = 0; i < slots.length; i++) if ((removed & (1 << i)) != 0) slots[i] = null;
            JsonArray changes = FlowJson.array(json, "a");
            if (changes.size() > MAX_ACTORS) throw new IllegalArgumentException("Too Many Scene Actors");
            for (JsonElement entry : changes) {
                JsonArray row = entry.getAsJsonArray();
                int index = row.get(0).getAsInt();
                if (index < 0 || index >= slots.length) throw new IllegalArgumentException("Invalid Scene Actor Slot");
                boolean spawn = row.size() == 9 || row.size() == 10;
                Actor old = slots[index];
                if (!spawn && (old == null || row.size() != 5 && row.size() != 6)) throw new IllegalArgumentException("Missing Scene Actor");
                UUID id = spawn ? UUID.fromString(row.get(5).getAsString()) : old.id();
                String type = spawn ? row.get(6).getAsString() : old.type();
                String name = spawn ? row.get(7).getAsString() : old.name();
                if (type.isBlank() || type.length() > 256 || name.length() > 64) throw new IllegalArgumentException("Invalid Scene Actor");
                int rotation = row.get(4).getAsInt();
                Map<String, Object> tag = spawn ? Map.of() : old.tag();
                if (row.size() == 6 || row.size() == 10) tag = traits(id, type, row.get(row.size() - 1).getAsJsonArray());
                slots[index] = new Actor(id, type, name, units(x + row.get(1).getAsInt()), units(y + row.get(2).getAsInt()),
                        units(z + row.get(3).getAsInt()), (rotation & 255) * (360f / 256), (byte) (rotation >>> 8) * (360f / 256),
                        (byte) (rotation >>> 16) * (360f / 256), spawn ? row.get(8).getAsBoolean() : old.baby(), tag);
            }
            List<Actor> actors = new ArrayList<>();
            for (Actor actor : slots) if (actor != null) actors.add(actor);
            return List.copyOf(actors);
        }

        private static Map<String, Object> traits(UUID id, String type, JsonArray row) {
            if (row.size() > 32) throw new IllegalArgumentException("Too Many Scene Traits");
            Map<String, Object> tag = new LinkedHashMap<>();
            for (int i = 0; i < row.size(); i++) {
                int code = row.get(i).getAsInt();
                PlayerSceneTrait trait = PlayerSceneTrait.fromCode(code);
                Object value = switch (trait.kind()) {
                    case FLAG -> code > 0;
                    case NUMBER -> row.get(++i).getAsInt();
                    case MATRIX -> {
                        JsonArray matrix = row.get(++i).getAsJsonArray();
                        if (matrix.size() != 16) throw new IllegalArgumentException("Invalid Display Matrix");
                        List<Float> parts = new ArrayList<>(16);
                        for (JsonElement part : matrix) {
                            float number = part.getAsFloat();
                            if (!Float.isFinite(number)) throw new IllegalArgumentException("Invalid Display Matrix");
                            parts.add(number);
                        }
                        yield List.copyOf(parts);
                    }
                    case VISUAL -> {
                        JsonElement visual = row.get(++i);
                        if (!visual.isJsonObject() || visual.getAsJsonObject().size() > 8 || visual.toString().length() > 8192)
                            throw new IllegalArgumentException("Invalid Scene Item");
                        yield visual.getAsJsonObject();
                    }
                    case KEY, TEXT -> {
                        String text = row.get(++i).getAsString();
                        if (text.isBlank() || text.length() > 256) throw new IllegalArgumentException("Invalid Scene Trait Value");
                        yield trait.kind() == PlayerSceneTrait.Kind.KEY && text.indexOf(':') < 0 ? "minecraft:" + text : text;
                    }
                };
                tag.put(trait.tag(), value);
            }
            Object visual = tag.remove("visual");
            if (tag.get("age") instanceof Number age) {
                tag.put("seed", id.hashCode());
                if ("minecraft:tnt".equals(type)) tag.put("fuse", PlayerSceneView.DEFAULT_TNT_FUSE - age.intValue());
                if (tag.get("item") instanceof String material) {
                    int count = tag.remove("count") instanceof Number number ? Math.clamp(number.intValue(), 1, 999) : 1;
                    if (visual instanceof JsonObject data) {
                        Map<String, Object> item = PlayerTrackingJson.readData(data);
                        item.put("id", material);
                        item.put("count", count);
                        tag.put("item", MinecraftGameItems.fromMap(item));
                    } else tag.put("item", MinecraftRenderItem.of(material, count));
                }
            }
            return Map.copyOf(tag);
        }

        private static int origin(long value) { return (int) Math.floorDiv(value, SCALE); }
        private static double units(long value) { return (double) value / SCALE; }
    }
}
