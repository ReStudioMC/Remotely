package redxax.oxy.remotely.ui.server.containers;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.restudio.Remodel.minecraft.MinecraftFigures;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftScene;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

final class PlayerCrowdLayout {
    record Outfit(int index, Map<String, MinecraftRenderItem> items) {}

    private static final int CHUNK = 24;
    private record Chunk(int[] indices, MinecraftFigures mesh) {}
    private record Region(int left, int back, int right, int front) {}
    private record Geometry(boolean clusters, float[] x, float[] z, float[] yaw, Map<Long, Chunk> chunks,
                            float minX, float minZ, float maxX, float maxZ, int entrance, Map<UUID, Integer> members, int[] slots) {}

    private final List<UnifiedPlayer> players;
    private final Geometry geometry;
    private final Map<Long, Map<Integer, MinecraftFigures.Skin>> skins;
    private final BitSet resolved;
    private final Map<Long, MinecraftFigures> skinnedChunks;
    private Map<Long, Map<Integer, Map<String, MinecraftRenderItem>>> crowdEquipment = new HashMap<>();
    private Map<Long, MinecraftFigures> equippedChunks = new HashMap<>();
    private boolean showEquipment;
    private Outfit focusedGear;
    private Outfit outgoingGear;
    private Region lastRegion;
    private List<MinecraftFigures> meshes = List.of();

    static PlayerCrowdLayout build(List<UnifiedPlayer> players, boolean clusters, PlayerCrowdLayout previous, Function<UUID, MinecraftFigures.Skin> known) {
        if (previous != null && previous.geometry.clusters() == clusters && previous.size() == players.size()) {
            boolean same = true;
            for (int i = 0; i < players.size() && same; i++) same = players.get(i).getUuid().equals(previous.player(i).getUuid());
            if (same) return new PlayerCrowdLayout(players, previous.geometry, previous.skins, previous.skinnedChunks, previous.resolved);
            UnifiedPlayer[] positioned = new UnifiedPlayer[players.size()];
            int count = 0;
            for (UnifiedPlayer player : players) {
                Integer index = previous.geometry.members().get(player.getUuid());
                if (index == null || positioned[index] != null) break;
                positioned[index] = player;
                count++;
            }
            if (count == positioned.length) return new PlayerCrowdLayout(List.of(positioned), previous.geometry, previous.skins, previous.skinnedChunks, previous.resolved);
        }
        int n = players.size();
        float[] x = new float[n], z = new float[n], yaw = new float[n];
        int columns = Math.max(1, (int) Math.ceil(Math.sqrt(n * 1.45)));
        int rows = (n + columns - 1) / columns;
        int[] slots = clusters && n > 16 ? scatter(players, previous, x, z, yaw) : null;
        Map<Long, List<Integer>> buckets = new HashMap<>();
        Map<UUID, Integer> members = HashMap.newHashMap(n);
        float minX = 0, maxX = 0, minZ = 0, maxZ = 0;
        for (int i = 0; i < n; i++) {
            UUID id = players.get(i).getUuid();
            members.put(id, i);
            int seed = id.hashCode();
            if (slots == null) {
                int row = i / columns;
                int inRow = Math.min(columns, n - row * columns);
                x[i] = (i % columns - (inRow - 1) * 0.5f) * 1.38f + (row % 2) * 0.28f;
                z[i] = ((rows - 1) * 0.5f - row) * 1.60f;
                if (clusters) {
                    x[i] *= 1.27f;
                    x[i] += ((seed >>> 12 & 15) - 7) * 0.021f;
                    z[i] += ((seed >>> 16 & 15) - 7) * 0.041f;
                }
                yaw[i] = clusters ? ((i % columns) % 2 == 0 ? 19 : -19) + (seed & 15) - 7 : ((seed & 31) - 15) * 0.35f;
            }
            minX = Math.min(minX, x[i]);
            minZ = Math.min(minZ, z[i]);
            maxX = Math.max(maxX, x[i]);
            maxZ = Math.max(maxZ, z[i]);
            buckets.computeIfAbsent(key(cell(x[i]), cell(z[i])), ignored -> new ArrayList<>()).add(i);
        }
        int entrance = 0;
        float best = Float.POSITIVE_INFINITY;
        for (int i = 0; i < n; i++) {
            float dx = x[i] - (minX + maxX) * .5f;
            float dz = z[i] - maxZ + (clusters ? Math.min(5, (maxZ - minZ) * .1f) : 1);
            float score = dx * dx + dz * dz;
            if (score < best) {
                entrance = i;
                best = score;
            }
        }
        Map<Long, Chunk> chunks = new HashMap<>(buckets.size());
        Map<Long, Map<Integer, MinecraftFigures.Skin>> admitted = new HashMap<>();
        Map<Long, MinecraftFigures> dressed = new HashMap<>();
        BitSet resolved = new BitSet(n);
        for (var entry : buckets.entrySet()) {
            int[] indices = entry.getValue().stream().mapToInt(Integer::intValue).toArray();
            Map<Integer, MinecraftFigures.Skin> chunkSkins = new HashMap<>();
            for (int ordinal = 0; ordinal < indices.length; ordinal++) {
                int i = indices[ordinal];
                MinecraftFigures.Skin skin = known.apply(players.get(i).getUuid());
                if (skin != null) { chunkSkins.put(ordinal, skin); resolved.set(i); }
            }
            if (!chunkSkins.isEmpty()) admitted.put(entry.getKey(), chunkSkins);
            Chunk resident = previous == null ? null : previous.geometry.chunks().get(entry.getKey());
            if (resident != null && Arrays.equals(indices, resident.indices()) && previous.geometry.clusters() == clusters) {
                boolean same = true;
                for (int i : indices) {
                    if (i >= previous.size() || !players.get(i).getUuid().equals(previous.player(i).getUuid()) ||
                            x[i] != previous.x(i) || z[i] != previous.z(i)) {
                        same = false;
                        break;
                    }
                }
                if (same) {
                    chunks.put(entry.getKey(), resident);
                    if (!chunkSkins.isEmpty()) dressed.put(entry.getKey(), resident.mesh().withSkins(chunkSkins));
                    continue;
                }
            }
            List<MinecraftFigures.Player> figures = new ArrayList<>(indices.length);
            for (int i : indices) {
                UUID id = players.get(i).getUuid();
                figures.add(new MinecraftFigures.Player(x[i], 0, z[i], yaw[i] - bodyTurn(id), 1, MinecraftFigures.Skin.pending(),
                        headYaw(id), headPitch(id), id.hashCode() & 127));
            }
            MinecraftFigures mesh = new MinecraftFigures(figures);
            chunks.put(entry.getKey(), new Chunk(indices, mesh));
            if (!chunkSkins.isEmpty()) dressed.put(entry.getKey(), mesh.withSkins(chunkSkins));
        }
        Geometry geometry = new Geometry(clusters, x, z, yaw, Map.copyOf(chunks), minX, minZ, maxX, maxZ, entrance, Map.copyOf(members), slots);
        return new PlayerCrowdLayout(players, geometry, admitted, dressed, resolved);
    }

    private static int[] scatter(List<UnifiedPlayer> players, PlayerCrowdLayout previous, float[] x, float[] z, float[] yaw) {
        int count = players.size();
        int[] slots = new int[count];
        int[] order = new int[count];
        Arrays.fill(order, -1);
        Arrays.fill(slots, -1);
        if (previous != null && previous.geometry.slots() != null) {
            for (int i = 0; i < count; i++) {
                Integer member = previous.geometry.members().get(players.get(i).getUuid());
                if (member == null) continue;
                int slot = previous.geometry.slots()[member];
                if (slot >= count) continue;
                slots[i] = slot;
                order[slot] = i;
            }
        }
        int free = 0;
        for (int i = 0; i < count; i++) {
            if (slots[i] >= 0) continue;
            while (order[free] >= 0) free++;
            slots[i] = free;
            order[free++] = i;
        }
        GatheringFormation formation = new GatheringFormation(x, z, yaw);
        for (int slot = 0; slot < count; slot++) formation.place(slot, order[slot]);
        return slots;
    }

    private PlayerCrowdLayout(List<UnifiedPlayer> players, Geometry geometry, Map<Long, Map<Integer, MinecraftFigures.Skin>> skins,
                              Map<Long, MinecraftFigures> skinnedChunks, BitSet resolved) {
        this.skins = skins;
        this.resolved = resolved;
        this.skinnedChunks = skinnedChunks;
        this.players = players;
        this.geometry = geometry;
    }

    static float bodyTurn(UUID id) { return ((id.hashCode() >>> 16 & 31) / 31f - .5f) * 32; }
    private static float headYaw(UUID id) { return ((id.hashCode() >>> 6 & 31) / 31f - .5f) * 18; }
    private static float headPitch(UUID id) { return ((id.hashCode() >>> 14 & 31) / 31f - .5f) * 10; }

    int entrance() { return geometry.entrance(); }
    int size() { return players.size(); }
    UnifiedPlayer player(int index) { return players.get(index); }
    float x(int index) { return geometry.x()[index]; }
    float z(int index) { return geometry.z()[index]; }
    float yaw(int index) { return geometry.yaw()[index]; }
    float minX() { return geometry.minX(); }
    float minZ() { return geometry.minZ(); }
    float maxX() { return geometry.maxX(); }
    float maxZ() { return geometry.maxZ(); }

    List<PlayerGatheringStage.FloorPoint> nearby(int player, float radius) {
        float x = x(player), z = z(player), squared = radius * radius;
        Region area = region(x - radius, z - radius, x + radius, z + radius);
        List<PlayerGatheringStage.FloorPoint> points = new ArrayList<>();
        for (int cz = area.back(); cz <= area.front(); cz++) for (int cx = area.left(); cx <= area.right(); cx++) {
            Chunk chunk = geometry.chunks().get(key(cx, cz));
            if (chunk == null) continue;
            for (int index : chunk.indices()) {
                if (index == player) continue;
                float dx = x(index) - x, dz = z(index) - z;
                if (dx * dx + dz * dz <= squared) points.add(new PlayerGatheringStage.FloorPoint(x(index), z(index)));
            }
        }
        return points;
    }

    private static int cell(float position) { return (int) Math.floor(position / CHUNK); }
    private static long key(int x, int z) { return ((long) x << 32) | (z & 0xFFFFFFFFL); }

    private Region region(float x0, float z0, float x1, float z1) {
        return new Region(cell(Math.max(minX(), x0 - 1)), cell(Math.max(minZ(), z0 - 1)),
                cell(Math.min(maxX(), x1 + 1)), cell(Math.min(maxZ(), z1 + 1)));
    }

    void remember(int index, MinecraftFigures.Skin skin) {
        if (skin == null || skin == MinecraftFigures.Skin.pending() || index < 0 || index >= size()) return;
        long key = key(cell(x(index)), cell(z(index)));
        Chunk chunk = geometry.chunks().get(key);
        int ordinal = Arrays.binarySearch(chunk.indices(), index);
        Map<Integer, MinecraftFigures.Skin> overrides = skins.computeIfAbsent(key, ignored -> new HashMap<>());
        if (skin == overrides.get(ordinal)) return;
        overrides.put(ordinal, skin);
        resolved.set(index);
        skinnedChunks.remove(key);
        equippedChunks.remove(key);
        lastRegion = null;
    }

    void rememberEquipment(int index, Map<String, MinecraftRenderItem> items) {
        long key = chunkKey(index);
        Map<Integer, Map<String, MinecraftRenderItem>> gear = crowdEquipment.get(key);
        int ordinal = Arrays.binarySearch(geometry.chunks().get(key).indices(), index);
        if (items.isEmpty()) {
            if (gear == null || gear.remove(ordinal) == null) return;
            if (gear.isEmpty()) crowdEquipment.remove(key);
        } else {
            if (gear == null) {
                gear = new HashMap<>();
                crowdEquipment.put(key, gear);
            }
            if (Objects.equals(gear.get(ordinal), items)) return;
            gear.put(ordinal, items);
        }
        if (showEquipment) {
            equippedChunks.remove(key);
            lastRegion = null;
        }
    }

    void clearEquipment() {
        if (crowdEquipment.isEmpty()) return;
        crowdEquipment.clear();
        if (showEquipment) {
            equippedChunks.clear();
            lastRegion = null;
        }
    }

    boolean sharesGeometry(PlayerCrowdLayout other) { return other != null && geometry == other.geometry; }

    void retainEquipment(PlayerCrowdLayout previous) {
        if (!sharesGeometry(previous)) return;
        crowdEquipment = previous.crowdEquipment;
        equippedChunks = previous.equippedChunks;
        showEquipment = previous.showEquipment;
        focusedGear = previous.focusedGear;
        outgoingGear = previous.outgoingGear;
        for (var chunks = crowdEquipment.entrySet().iterator(); chunks.hasNext();) {
            var entry = chunks.next();
            int[] indices = geometry.chunks().get(entry.getKey()).indices();
            if (entry.getValue().keySet().removeIf(ordinal -> {
                UnifiedPlayer old = previous.player(indices[ordinal]), next = player(indices[ordinal]);
                return old != next && (old.presence() != next.presence() || !Objects.equals(old.getName(), next.getName()));
            })) equippedChunks.remove(entry.getKey());
            if (entry.getValue().isEmpty()) chunks.remove();
        }
    }

    void equipment(boolean show, Outfit focused, Outfit outgoing) {
        if (showEquipment != show) {
            showEquipment = show;
            equippedChunks.clear();
            lastRegion = null;
        }
        if (Objects.equals(focusedGear, focused) && Objects.equals(outgoingGear, outgoing)) return;
        if (!Objects.equals(focusedGear, focused)) invalidateEquipment(focusedGear, focused);
        if (!Objects.equals(outgoingGear, outgoing)) invalidateEquipment(outgoingGear, outgoing);
        focusedGear = focused;
        outgoingGear = outgoing;
    }

    private void invalidateEquipment(Outfit before, Outfit after) {
        if (before != null) equippedChunks.remove(chunkKey(before.index()));
        if (after != null) equippedChunks.remove(chunkKey(after.index()));
        lastRegion = null;
    }

    private long chunkKey(int index) {
        return key(cell(x(index)), cell(z(index)));
    }

    MinecraftFigures.Style figureStyle(int index, int outlineRgb, float outlineOpacity, float equipmentOpacity) {
        if (index < 0 || !resolved(index) || outlineOpacity <= 0 && equipmentOpacity <= 0) return null;
        Chunk chunk = geometry.chunks().get(key(cell(x(index)), cell(z(index))));
        int ordinal = Arrays.binarySearch(chunk.indices(), index);
        return new MinecraftFigures.Style(chunk.mesh(), ordinal, outlineRgb, outlineOpacity, equipmentOpacity);
    }

    int index(UUID id) { return geometry.members().getOrDefault(id, -1); }
    boolean resolved(int index) { return resolved.get(index); }
    boolean hasSkins() { return !resolved.isEmpty(); }

    List<int[]> skinChunks(PlayerGatheringStage.FloorBounds floor, float x, float z) {
        Region region = region(floor.minX(), floor.minZ(), floor.maxX(), floor.maxZ());
        record Candidate(int[] indices, double distance) {}
        List<Candidate> candidates = new ArrayList<>();
        for (int bz = region.back(); bz <= region.front(); bz++) for (int bx = region.left(); bx <= region.right(); bx++) {
            Chunk chunk = geometry.chunks().get(key(bx, bz));
            if (chunk == null) continue;
            double dx = (bx + .5) * CHUNK - x, dz = (bz + .5) * CHUNK - z;
            candidates.add(new Candidate(chunk.indices(), dx * dx + dz * dz));
        }
        candidates.sort(Comparator.comparingDouble(Candidate::distance));
        return candidates.stream().map(Candidate::indices).toList();
    }

    List<MinecraftFigures> crowd(float x0, float z0, float x1, float z1) {
        Region region = region(x0, z0, x1, z1);
        if (region.equals(lastRegion)) return meshes;
        List<MinecraftFigures> visible = new ArrayList<>();
        for (int cz = region.back(); cz <= region.front(); cz++) for (int cx = region.left(); cx <= region.right(); cx++) {
            long key = key(cx, cz);
            Chunk chunk = geometry.chunks().get(key);
            if (chunk != null) visible.add(figureMesh(key, chunk));
        }
        meshes = List.copyOf(visible);
        lastRegion = region;
        return meshes;
    }

    private MinecraftFigures figureMesh(long key, Chunk chunk) {
        Map<Integer, MinecraftFigures.Skin> overrides = skins.get(key);
        if (overrides == null) return chunk.mesh();
        MinecraftFigures skinned = skinnedChunks.computeIfAbsent(key, ignored -> chunk.mesh().withSkins(overrides));
        Map<Integer, Map<String, MinecraftRenderItem>> crowd = showEquipment ? crowdEquipment.get(key) : null;
        int focused = outfitOrdinal(chunk, focusedGear);
        int outgoing = outfitOrdinal(chunk, outgoingGear);
        if (crowd == null && focused < 0 && outgoing < 0) return skinned;
        return equippedChunks.computeIfAbsent(key, ignored -> {
            Map<Integer, Map<String, MinecraftRenderItem>> items = crowd == null ? new HashMap<>(2) : new HashMap<>(crowd);
            if (outgoing >= 0) items.put(outgoing, outgoingGear.items());
            if (focused >= 0) {
                if (focusedGear.items().isEmpty()) items.remove(focused);
                else items.put(focused, focusedGear.items());
            }
            if (items.isEmpty()) return skinned;
            return skinned.withEquipment(items);
        });
    }

    private static int outfitOrdinal(Chunk chunk, Outfit outfit) {
        return outfit == null ? -1 : Arrays.binarySearch(chunk.indices(), outfit.index());
    }

    int pick(MinecraftScene.Ray ray) {
        if (ray == null || size() == 0) return -1;
        RaySpan world = new RaySpan();
        world.reset(0, Double.POSITIVE_INFINITY);
        if (!world.clip(ray.x(), ray.dx(), minX() - .4f, maxX() + .4f)
                || !world.clip(ray.y(), ray.dy(), 0, 1.85f)
                || !world.clip(ray.z(), ray.dz(), minZ() - .3f, maxZ() + .3f)
                || !Double.isFinite(world.far)) return -1;
        float az = (float) (ray.z() + ray.dz() * world.near), bz = (float) (ray.z() + ray.dz() * world.far);
        int back = cell(Math.max(minZ(), Math.min(az, bz) - .3f));
        int front = cell(Math.min(maxZ(), Math.max(az, bz) + .3f));
        RaySpan row = new RaySpan();
        RaySpan body = new RaySpan();
        int result = -1;
        double best = Double.POSITIVE_INFINITY;
        for (int cz = back; cz <= front; cz++) {
            row.reset(world.near, Math.min(world.far, best));
            if (!row.clip(ray.z(), ray.dz(), cz * CHUNK - .3f, (cz + 1) * CHUNK + .3f)) continue;
            float ax = (float) (ray.x() + ray.dx() * row.near), bx = (float) (ray.x() + ray.dx() * row.far);
            int left = cell(Math.max(minX(), Math.min(ax, bx) - .4f));
            int right = cell(Math.min(maxX(), Math.max(ax, bx) + .4f));
            for (int cx = left; cx <= right; cx++) {
                Chunk chunk = geometry.chunks().get(key(cx, cz));
                if (chunk == null) continue;
                for (int i : chunk.indices()) {
                    if (!resolved(i)) continue;
                    body.reset(row.near, Math.min(row.far, best));
                    if (body.clip(ray.x(), ray.dx(), x(i) - .4f, x(i) + .4f)
                            && body.clip(ray.y(), ray.dy(), 0, 1.85f)
                            && body.clip(ray.z(), ray.dz(), z(i) - .3f, z(i) + .3f)
                            && body.near < best) {
                        result = i;
                        best = body.near;
                    }
                }
            }
        }
        return result;
    }

    private static final class RaySpan {
        private double near;
        private double far;

        private void reset(double near, double far) {
            this.near = near;
            this.far = far;
        }

        private boolean clip(float origin, float direction, float low, float high) {
            if (near > far) return false;
            if (Math.abs(direction) < 1e-7f) return origin >= low && origin <= high;
            double first = (low - origin) / (double) direction, last = (high - origin) / (double) direction;
            near = Math.max(near, Math.min(first, last));
            far = Math.min(far, Math.max(first, last));
            return near <= far;
        }
    }
}
