package redxax.oxy.remotely.ui.server.containers;

import redxax.oxy.remotely.ui.widgets.management.PlayerGatheringSkin;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.restudio.Remodel.minecraft.MinecraftFigures;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.util.Identifier;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.HashSet;

final class PlayerCrowdSkins {
    private static final int FULL = 2048;
    private static final int IN_FLIGHT = 32;
    private record Read(PlayerGatheringSkin lease, boolean full) {}
    private record Decoded(long generation, UUID id, Identifier image, long revision, MinecraftFigures.Skin skin, boolean full) {}
    private record View(int x0, int z0, int x1, int z1, int focusX, int focusZ, int yaw, int pitch, int distance, int width, int height) {}

    private final Map<UUID, MinecraftFigures.Skin> materials = Collections.synchronizedMap(new LinkedHashMap<>());
    private Set<UUID> changes;
    private Iterator<UUID> pruning;
    private final LinkedHashMap<UUID, MinecraftFigures.Skin> full = new LinkedHashMap<>(FULL, .75f, true);
    private final LinkedHashMap<UUID, Long> failed = new LinkedHashMap<>();
    private final Map<Integer, Read> reads = new LinkedHashMap<>();
    private final Set<UUID> decoding = new HashSet<>();
    private final ArrayDeque<Decoded> decoded = new ArrayDeque<>();
    private long generation;
    private PlayerCrowdLayout layout;
    private View view;
    private List<int[]> chunks = List.of();
    private int chunk, member, trimRemaining;
    private long retry;

    boolean hasLoaded() { return layout != null && layout.hasSkins(); }
    boolean loading() { return !reads.isEmpty() || !decoding.isEmpty() || hasDecoded() || chunk < chunks.size(); }
    MinecraftFigures.Skin material(UUID id) { return materials.get(id); }
    void building() { changes = new HashSet<>(); }

    private boolean hasDecoded() {
        synchronized (decoded) { return !decoded.isEmpty(); }
    }

    void admitted(PlayerCrowdLayout current) {
        select(current);
        if (changes != null) for (UUID id : changes) {
            int i = current.index(id);
            if (i >= 0) current.remember(i, materials.get(id));
        }
        changes = null;
    }

    private void store(UUID id, MinecraftFigures.Skin skin) {
        MinecraftFigures.Skin previous = materials.put(id, skin);
        if (previous == null) pruning = null;
        if (previous != skin && changes != null) changes.add(id);
    }

    private void admit(int index, MinecraftFigures.Skin skin, boolean detail) {
        UUID id = layout.player(index).getUuid();

        if (detail) {
            store(id, skin);
            if (full.put(id, skin) == null && full.size() > FULL) trimRemaining += 2;
        } else if (!full.containsKey(id)) store(id, skin.thumbnail());
        layout.remember(index, materials.get(id));
    }

    private void select(PlayerCrowdLayout current) {
        if (current == layout) return;
        if (layout != null && !reads.isEmpty()) {
            Map<Integer, Read> kept = new LinkedHashMap<>();
            for (var entry : reads.entrySet()) {
                int index = current.index(layout.player(entry.getKey()).getUuid());
                Read read = entry.getValue();
                if (index < 0) read.lease().close();
                else { read.lease().update(current.player(index)); kept.put(index, read); }
            }
            reads.clear();
            reads.putAll(kept);
        }
        view = null;
        chunks = List.of();
        retry = 0;
        layout = current;
    }

    void hydrate(PlayerCrowdLayout current, PlayerGatheringStage stage, PlayerGatheringStage.FloorBounds floor,
                 PlayerGatheringStage.FloorPoint center, int width, int height) {
        select(current);
        pruneDeparted();
        if (center == null) center = new PlayerGatheringStage.FloorPoint(stage.camera().x(), stage.camera().z());
        long now = System.currentTimeMillis();
        drainDecoded(now);
        long deadline = System.nanoTime() + 4_000_000L;
        MinecraftScene.Camera camera = stage.camera();
        float scale = Math.max(1, stage.pixelScale());
        float focal = height / (2 * (float) Math.tan(Math.toRadians(camera.fov()) * .5));
        View next = new View(cell(floor.minX(), 24), cell(floor.minZ(), 24), cell(floor.maxX(), 24), cell(floor.maxZ(), 24),
                cell(center.x(), 5), cell(center.z(), 5), cell(camera.yaw(), 8), cell(camera.pitch(), 8),
                (int) (Math.log(camera.distance()) * 6), width, height);
        if (!next.equals(view) || retry != 0 && now >= retry) {
            view = next;
            retry = 0;
            for (Iterator<Map.Entry<Integer, Read>> it = reads.entrySet().iterator(); it.hasNext();) {
                var existing = it.next();
                if (projectedSize(existing.getKey(), stage, width, height, focal) > 0) continue;
                existing.getValue().lease().close();
                it.remove();
            }
            chunk = member = 0;
            trimRemaining = full.size();
            chunks = layout.skinChunks(floor, center.x(), center.z());
        }
        trim(stage, width, height, focal, scale);
        for (Iterator<Map.Entry<Integer, Read>> it = reads.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (finish(entry.getKey(), entry.getValue(), now)) it.remove();
            if (System.nanoTime() >= deadline) break;
        }
        int inspected = 0;
        while (chunk < chunks.size() && reads.size() + decoding.size() < IN_FLIGHT && inspected++ < 1024 && System.nanoTime() < deadline) {
            int[] members = chunks.get(chunk);
            int index = members[member++];
            if (member == members.length) { chunk++; member = 0; }
            if (reads.containsKey(index)) continue;
            float pixels = projectedSize(index, stage, width, height, focal);
            if (pixels <= 0) continue;
            UUID id = layout.player(index).getUuid();
            if (decoding.contains(id)) continue;
            boolean detailed = layout.size() <= FULL || pixels * scale >= 12;
            MinecraftFigures.Skin image = full.get(id), material = materials.get(id);
            if (material != null) {
                layout.remember(index, material);
                if (image != null || !detailed) continue;
            }
            long after = failed.getOrDefault(id, 0L);
            if (now < after) { retry = retry == 0 ? after : Math.min(retry, after); continue; }
            Read read = new Read(new PlayerGatheringSkin(layout.player(index)), detailed);
            if (!finish(index, read, now)) reads.put(index, read);
        }
        if (reads.size() + decoding.size() < IN_FLIGHT && chunk < chunks.size() || hasDecoded()) FrameSchedule.animate();
        else if (!reads.isEmpty() || !decoding.isEmpty()) FrameSchedule.deadline(now + 16);
        else if (retry != 0) FrameSchedule.deadline(retry);
    }

    private void drainDecoded(long now) {
        List<Decoded> batch;
        synchronized (decoded) {
            if (decoded.isEmpty()) return;
            batch = List.copyOf(decoded);
            decoded.clear();
        }
        for (Decoded item : batch) {
            if (item.generation() != generation) continue;
            decoding.remove(item.id());
            if (item.skin() != null) {
                PlayerGatheringSkin.remember(item.image(), item.revision(), item.skin());
                failed.remove(item.id());
                int index = layout.index(item.id());
                if (index >= 0) admit(index, item.skin(), item.full());
                else if (item.full()) {
                    store(item.id(), item.skin());
                    if (full.put(item.id(), item.skin()) == null && full.size() > FULL) trimRemaining += 2;
                } else if (!full.containsKey(item.id())) store(item.id(), item.skin().thumbnail());
            } else {
                recordFailure(item.id(), now);
            }
        }
    }

    private boolean finish(int index, Read read, long now) {
        MinecraftFigures.Skin cached = read.lease().cachedSkin();
        UUID id = layout.player(index).getUuid();
        if (cached != null) {
            read.lease().close();
            failed.remove(id);
            admit(index, cached, read.full());
            return true;
        }
        PlayerGatheringSkin.Sample sample = read.lease().sample();
        if (sample != null) {
            read.lease().close();
            long token = generation;
            boolean detailed = read.full();
            decoding.add(id);
            try {
                TaskSchedulers.current().execute(() -> {
                    MinecraftFigures.Skin built = null;
                    try { built = PlayerGatheringSkin.decode(sample, detailed); }
                    catch (RuntimeException ignored) { }
                    synchronized (decoded) {
                        decoded.addLast(new Decoded(token, id, sample.image(), sample.revision(), built, detailed));
                    }
                    FrameSchedule.request();
                });
            } catch (RuntimeException failure) {
                decoding.remove(id);
                recordFailure(id, now);
            }
            return true;
        }
        if (!read.lease().settled()) return false;
        read.lease().close();
        recordFailure(id, now);
        return true;
    }

    private void recordFailure(UUID id, long now) {
        long after = now + 300_000;
        failed.put(id, after);
        if (failed.size() > layout.size() + 2048) failed.pollFirstEntry();
        retry = retry == 0 ? after : Math.min(retry, after);
    }

    private void pruneDeparted() {
        synchronized (materials) {
            pruning = prune(materials, pruning);
        }
    }

    private Iterator<UUID> prune(Map<UUID, ?> cache, Iterator<UUID> cursor) {
        if (cache.size() <= layout.size() + 2048) return null;
        if (cursor == null) cursor = cache.keySet().iterator();
        for (int i = 0; i < 128 && cursor.hasNext(); i++) {
            UUID id = cursor.next();
            if (layout.index(id) < 0) cursor.remove();
        }
        return cursor.hasNext() ? cursor : null;
    }

    private void trim(PlayerGatheringStage stage, int width, int height, float focal, float scale) {
        for (int i = 0; i < 24 && full.size() > FULL && trimRemaining > 0; i++, trimRemaining--) {
            var oldest = full.pollFirstEntry();
            UUID id = oldest.getKey();
            int index = layout.index(id);
            if (index >= 0 && projectedSize(index, stage, width, height, focal) * scale >= 8) {
                full.put(id, oldest.getValue());
                continue;
            }
            MinecraftFigures.Skin thumbnail = oldest.getValue().thumbnail();
            store(id, thumbnail);
            if (index >= 0) layout.remember(index, thumbnail);
        }
    }

    private float projectedSize(int index, PlayerGatheringStage stage, int width, int height, float focal) {
        MinecraftScene.Point point = stage.project(layout.x(index), .9f, layout.z(index));
        if (!point.visible()) return 0;
        float perspective = stage.perspective();
        float pixels = 1.8f * focal / (stage.camera().distance() * (1 - perspective) + point.depth() * perspective);
        float mx = 12 + .4f * pixels, my = 12 + .7f * pixels;
        return point.x() >= -mx && point.x() <= width + mx && point.y() >= -my && point.y() <= height + my ? pixels : 0;
    }

    private static int cell(float coordinate, int size) { return (int) Math.floor(coordinate / size); }

    void suspend() {
        generation++;
        for (Read read : reads.values()) read.lease().close();
        reads.clear();
        decoding.clear();
        synchronized (decoded) { decoded.clear(); }
        chunks = List.of();
        view = null;
        retry = 0;
    }

    void close() {
        suspend();
        layout = null;
        materials.clear(); full.clear(); failed.clear(); changes = null; pruning = null;
    }
}
