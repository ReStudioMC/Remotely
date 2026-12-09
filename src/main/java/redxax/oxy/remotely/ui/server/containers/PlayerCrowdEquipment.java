package redxax.oxy.remotely.ui.server.containers;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.playerdata.PlayerDataManager;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rebase.backend.player.PlayerEquipment;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class PlayerCrowdEquipment {
    private static final int IN_FLIGHT_BATCHES = 3;
    private static final long RETRY_MILLIS = 15_000;
    private record Gear(UnifiedPlayer player, Map<String, MinecraftRenderItem> items, long retry) {}
    private record View(int x0, int z0, int x1, int z1, int focusX, int focusZ, int yaw, int pitch, int distance, int width, int height, UUID focused) {}

    private final PlayerManagerController controller;
    private final Runnable changed;
    private final LinkedHashMap<UUID, Gear> gear = new LinkedHashMap<>(128, .75f, true);
    private final Set<Async<PlayerManagerController.CrowdEquipment>> activeReads = new LinkedHashSet<>();
    private final Set<UUID> inFlightPlayers = new HashSet<>();
    private long requestGeneration;
    private PlayerCrowdLayout layout;
    private PlayerDataManager owner;
    private long revision;
    private View view;
    private List<int[]> chunks = List.of();
    private int chunk, member;
    private long retry;
    private boolean rosterChanged;

    PlayerCrowdEquipment(PlayerManagerController controller, Runnable changed) {
        this.controller = controller;
        this.changed = changed;
    }

    Map<String, MinecraftRenderItem> known(UnifiedPlayer player) {
        PlayerDataManager current = controller.getPlayerDataManager();
        if (current == null || current != owner || current.identityRevision() != revision) return null;
        Gear saved = gear.get(player.getUuid());
        return saved != null && samePlayer(saved.player(), player) ? saved.items() : null;
    }

    void hydrate(PlayerCrowdLayout current, PlayerGatheringStage stage, PlayerGatheringStage.FloorBounds floor,
                 PlayerGatheringStage.FloorPoint center, int width, int height, UUID focused, long deferUntil) {
        PlayerDataManager source = controller.getPlayerDataManager();
        if (source == null) return;
        long epoch = source.identityRevision();
        if (owner != source || revision != epoch) {
            suspend();
            current.clearEquipment();
            gear.clear();
            owner = source;
            revision = epoch;
        }
        MinecraftScene.Camera camera = stage.camera();
        if (center == null) center = new PlayerGatheringStage.FloorPoint(camera.x(), camera.z());
        View next = new View(cell(floor.minX(), 24), cell(floor.minZ(), 24), cell(floor.maxX(), 24), cell(floor.maxZ(), 24),
                cell(center.x(), 5), cell(center.z(), 5), cell(camera.yaw(), 8), cell(camera.pitch(), 8),
                (int) (Math.log(camera.distance()) * 6), width, height, focused);
        long now = System.currentTimeMillis();
        boolean geometryChanged = !current.sharesGeometry(layout);
        rosterChanged |= layout != current;
        layout = current;
        if (geometryChanged || !next.equals(view) || chunk == chunks.size() && (rosterChanged || retry != 0 && now >= retry)) {
            view = next;
            chunks = layout.skinChunks(floor, center.x(), center.z());
            chunk = member = 0;
            retry = 0;
            rosterChanged = false;
        }
        if (now < deferUntil) {
            FrameSchedule.deadline(deferUntil);
            return;
        }
        float focal = height / (2 * (float) Math.tan(Math.toRadians(camera.fov()) * .5));
        long deadline = System.nanoTime() + 2_000_000L;
        while (activeReads.size() < IN_FLIGHT_BATCHES && chunk < chunks.size() && System.nanoTime() < deadline) {
            List<UnifiedPlayer> batch = new ArrayList<>(PlayerEquipment.LIMIT);
            Set<UUID> selected = new HashSet<>();
            for (int inspected = 0; chunk < chunks.size() && batch.size() < PlayerEquipment.LIMIT && inspected < 512 && System.nanoTime() < deadline; inspected++) {
                int[] indices = chunks.get(chunk);
                int index = indices[member++];
                if (member == indices.length) {
                    chunk++;
                    member = 0;
                }
                if (!visible(index, stage, width, height, focal)) continue;
                UnifiedPlayer player = layout.player(index);
                UUID id = player.getUuid();
                if (id.equals(focused) || inFlightPlayers.contains(id)) continue;
                Gear saved = gear.get(id);
                if (saved != null && samePlayer(saved.player(), player)) {
                    if (saved.items() != null) {
                        layout.rememberEquipment(index, saved.items());
                        continue;
                    }
                    if (now < saved.retry()) {
                        nextRetry(saved.retry());
                        continue;
                    }
                } else if (saved != null) {
                    gear.remove(id);
                    layout.rememberEquipment(index, Map.of());
                }
                if (selected.add(id)) batch.add(player);
            }
            if (!batch.isEmpty()) request(List.copyOf(batch));
            else break;
        }
        if (activeReads.size() < IN_FLIGHT_BATCHES && (chunk < chunks.size() || rosterChanged)) FrameSchedule.animate();
        else if (retry != 0 && chunk == chunks.size()) FrameSchedule.deadline(retry);
    }

    private boolean visible(int index, PlayerGatheringStage stage, int width, int height, float focal) {
        MinecraftScene.Point point = stage.project(layout.x(index), .9f, layout.z(index));
        if (!point.visible()) return false;
        float perspective = stage.perspective();
        float pixels = 1.8f * focal / (stage.camera().distance() * (1 - perspective) + point.depth() * perspective);
        float horizontal = 24 + .4f * pixels, vertical = 24 + .7f * pixels;
        return point.x() >= -horizontal && point.x() <= width + horizontal && point.y() >= -vertical && point.y() <= height + vertical;
    }

    private void request(List<UnifiedPlayer> players) {
        long generation = requestGeneration;
        List<UUID> ids = players.stream().map(UnifiedPlayer::getUuid).toList();
        inFlightPlayers.addAll(ids);
        Async<PlayerManagerController.CrowdEquipment> request = controller.readCrowdEquipment(players, items ->
                ScreenManager.getInstance().execute(() -> {
                    if (generation == requestGeneration && current()) admit(players, items, Set.of(), false);
                }));
        activeReads.add(request);
        request.whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!activeReads.remove(request)) return;
            inFlightPlayers.removeAll(ids);
            if (generation != requestGeneration || !current()) return;
            Map<UUID, Map<String, MinecraftRenderItem>> items = failure != null || result == null ? Map.of() : result.items();
            Set<UUID> failed = failure != null || result == null ? Set.copyOf(ids) : result.failed();
            admit(players, items, failed, true);
        }));
    }

    private void nextRetry(long after) { retry = retry == 0 ? after : Math.min(retry, after); }

    private boolean current() {
        return layout != null && owner != null && owner == controller.getPlayerDataManager() && revision == owner.identityRevision();
    }

    private void admit(List<UnifiedPlayer> players, Map<UUID, Map<String, MinecraftRenderItem>> result, Set<UUID> failed, boolean complete) {
        long after = System.currentTimeMillis() + RETRY_MILLIS;
        for (UnifiedPlayer player : players) {
            UUID id = player.getUuid();
            int index = layout.index(id);
            if (index < 0 || !samePlayer(layout.player(index), player)) {
                rosterChanged = true;
                continue;
            }
            Map<String, MinecraftRenderItem> items = result.get(id);
            if (items == null) {
                if (!complete) continue;
                if (failed.contains(id)) {
                    Gear existing = gear.get(id);
                    if (existing == null || !samePlayer(existing.player(), player) || existing.items() == null) {
                        gear.put(id, new Gear(player, null, after));
                        if (gear.size() > Math.max(1024, layout.size() + 512)) gear.pollFirstEntry();
                        nextRetry(after);
                    }
                } else rosterChanged = true;
                continue;
            }
            gear.put(id, new Gear(player, items, 0));
            if (gear.size() > Math.max(1024, layout.size() + 512)) gear.pollFirstEntry();
            layout.rememberEquipment(index, items);
        }
        changed.run();
    }

    private static boolean samePlayer(UnifiedPlayer first, UnifiedPlayer second) {
        return first == second || first.presence() == second.presence() && Objects.equals(first.getName(), second.getName());
    }

    private static int cell(float coordinate, int size) { return (int) Math.floor(coordinate / size); }

    void suspend() {
        requestGeneration++;
        List<Async<PlayerManagerController.CrowdEquipment>> cancel = List.copyOf(activeReads);
        activeReads.clear();
        inFlightPlayers.clear();
        for (Async<PlayerManagerController.CrowdEquipment> read : cancel) read.cancel();
        chunks = List.of();
        view = null;
        retry = 0;
        rosterChanged = false;
    }

    void close() {
        suspend();
        gear.clear();
        layout = null;
        owner = null;
    }
}
