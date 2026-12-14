package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.playerdata.PlayerDataManager;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController.PlayerListSnapshot;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapPlayerProvider;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

final class MapRoster implements AutoCloseable {
    private final Consumer<PlayerListSnapshot> listener = this::roster;
    private final Map<UUID, UnifiedPlayer> tracked = new LinkedHashMap<>();
    private final Map<UUID, MinecraftPlayerLocation> saved = new LinkedHashMap<>();
    private final ArrayDeque<UnifiedPlayer> queue = new ArrayDeque<>();
    private List<MinecraftPlayerLocation> previous;
    private List<MinecraftPlayerLocation> merged = List.of();
    private PlayerDataManager source;
    private long revision;
    private int loading;
    private boolean closed;
    private final boolean needsPositions;
    private PlayerManagerController controller;

    MapRoster(Object server, boolean needsPositions) {
        this.needsPositions = needsPositions;
        PlayerManagerController.getOrCreateAsync(server, null, null, () -> !closed).whenComplete((owner, failure) -> {
            if (closed || failure != null) return;
            attach(owner);
        });
    }

    MapRoster(PlayerManagerController controller, boolean needsPositions) {
        this.needsPositions = needsPositions;
        attach(controller);
    }

    private void attach(PlayerManagerController owner) {
        controller = owner;
        if (needsPositions) owner.addPlayerListener(listener);
        FrameSchedule.request();
    }

    Async<List<MinecraftPlayerLocation>> locations(WorldMapPlayerProvider provider) {
        if (closed) return Async.completed(List.of());
        var request = provider.locations();
        if (request.isDone()) return Async.completed(merge(request.getNow(List.of())));
        Async<List<MinecraftPlayerLocation>> result = Async.pending();
        request.whenComplete((locations, failure) -> ScreenManager.getInstance().execute(() ->
                result.complete(!closed ? merge(locations == null ? List.of() : locations) : List.of())));
        return result;
    }

    PlayerManagerController controller() { return controller; }

    private void roster(PlayerListSnapshot snapshot) {
        if (closed) return;
        PlayerDataManager next = controller.getPlayerDataManager();
        if (next == null || next != source || next.identityRevision() != revision) {
            saved.clear();
            tracked.clear();
            source = next;
            revision = next == null ? 0 : next.identityRevision();
        }
        Map<UUID, UnifiedPlayer> current = new LinkedHashMap<>();
        boolean live = controller.isReSyncPlayerManagementAvailable();
        for (UnifiedPlayer player : snapshot.players()) {
            UUID id = player.getUuid();
            if (id == null || next == null || player.isOnline() && live || snapshot.onlinePlayers().contains(id) && live) continue;
            UnifiedPlayer old = tracked.get(id);
            if (old != null && old.presence() == player.presence() && Objects.equals(old.getName(), player.getName())) {
                current.put(id, old);
            } else {
                saved.remove(id);
                current.put(id, player);
                queue.add(player);
            }
        }
        tracked.clear();
        tracked.putAll(current);
        saved.keySet().retainAll(tracked.keySet());
        previous = null;
        read();
    }

    private void read() {
        while (!closed && loading < 4 && !queue.isEmpty()) {
            UnifiedPlayer player = queue.removeFirst();
            UUID id = player.getUuid();
            if (tracked.get(id) != player) continue;
            PlayerDataManager owner = source;
            long token = revision;
            loading++;
            Async.supplyAsync(() -> owner.get(id, player.getName(), player.isOnline())).thenCompose(request -> request)
                    .whenComplete((data, failure) -> ScreenManager.getInstance().execute(() -> {
                        loading--;
                        if (closed) return;
                        if (controller.getPlayerDataManager() == owner && owner.identityRevision() == token && tracked.get(id) == player
                                && failure == null && data != null && data.location() != null) {
                            var at = data.location();
                            if (Double.isFinite(at.x()) && Double.isFinite(at.y()) && Double.isFinite(at.z())) {
                                saved.put(id, new MinecraftPlayerLocation(id, player.getName(), at.x(), at.y(), at.z(), at.dimension(),
                                        player.isOnline(), at.yaw(), at.pitch()));
                                previous = null;
                            }
                        }
                        read();
                    }));
        }
    }

    List<MinecraftPlayerLocation> merge(List<MinecraftPlayerLocation> locations) {
        if (source == null || source != controller.getPlayerDataManager() || revision != source.identityRevision() || saved.isEmpty()) return locations;
        if (previous != locations) {
            Map<UUID, MinecraftPlayerLocation> all = new LinkedHashMap<>();
            for (var player : locations) all.put(player.uuid(), player);
            saved.forEach(all::putIfAbsent);
            merged = List.copyOf(all.values());
            previous = locations;
        }
        return merged;
    }

    @Override public void close() {
        closed = true;
        queue.clear();
        if (needsPositions && controller != null) controller.removePlayerListener(listener);
    }
}
