package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingUpdate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

public class ReSyncPlayerService {
    private final UnaryOperator<String> serverKey;
    private final Map<String, PlayerDossier> playerDossierCache = BrowserSafeState.map();
    private final Map<String, Long> snapshotRevisions = BrowserSafeState.map();
    private final Map<String, Long> rosterTimes = BrowserSafeState.map();
    private final Map<String, Long> playerRevisions = BrowserSafeState.map();
    private final Map<String, List<Listener>> listeners = new LinkedHashMap<>();
    private record Listener(Consumer<PlayerTrackingUpdate> admitted, Runnable unavailable) {}

    public ReSyncPlayerService() {
        this(UnaryOperator.identity());
    }

    public ReSyncPlayerService(UnaryOperator<String> serverKey) {
        this.serverKey = Objects.requireNonNull(serverKey);
    }

    public synchronized List<String> getOnlinePlayerNamesForServer(String serverId) {
        serverId = serverKey.apply(serverId);
        if (serverId == null || serverId.isBlank()) {
            return List.of();
        }
        String prefix = serverId + ":";
        Map<String, String> playerNames = new LinkedHashMap<>();
        for (Map.Entry<String, PlayerDossier> entry : playerDossierCache.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            PlayerDossier dossier = entry.getValue();
            if (dossier == null || !dossier.isOnline()) {
                continue;
            }
            String playerName = dossier.getPlayerName();
            if (playerName == null || playerName.isBlank()) {
                continue;
            }
            playerNames.putIfAbsent(playerName.toLowerCase(Locale.ROOT), playerName);
        }
        List<String> values = new ArrayList<>(playerNames.values());
        values.sort(String.CASE_INSENSITIVE_ORDER);
        return values;
    }

    public synchronized List<PlayerDossier> getOnlinePlayersForServer(String serverId) {
        serverId = serverKey.apply(serverId);
        if (serverId == null || serverId.isBlank()) {
            return List.of();
        }
        String prefix = serverId + ":";
        Map<String, PlayerDossier> players = new LinkedHashMap<>();
        for (Map.Entry<String, PlayerDossier> entry : playerDossierCache.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) {
                continue;
            }
            PlayerDossier dossier = entry.getValue();
            if (dossier == null || !dossier.isOnline() || dossier.getPlayerName() == null || dossier.getPlayerName().isBlank()) {
                continue;
            }
            players.putIfAbsent(dossier.getPlayerName().toLowerCase(Locale.ROOT), dossier);
        }
        List<PlayerDossier> values = new ArrayList<>(players.values());
        values.sort((a, b) -> a.getPlayerName().compareToIgnoreCase(b.getPlayerName()));
        return values;
    }

    public synchronized PlayerDossier getPlayerDossier(String serverId, UUID playerId) {
        serverId = serverKey.apply(serverId);
        if (serverId == null || playerId == null) {
            return null;
        }
        return playerDossierCache.get(serverId + ":" + playerId);
    }

    public void applyPlayerData(String serverId, UUID playerId, Map<String, Object> data) {
        PlayerDossier next;
        synchronized (this) {
            PlayerDossier previous = getPlayerDossier(serverId, playerId);
            if (previous == null || data == null || data.isEmpty()) return;
            PlayerFacetState old = previous.getFacets().get("playerData");
            if (old != null && revision(old.getData(), "stateRevision") > revision(data, "stateRevision")) return;
            Map<String, PlayerFacetState> facets = new LinkedHashMap<>(previous.getFacets());
            facets.put("playerData", new PlayerFacetState("playerData", old == null ? "player_tracking" : old.getModuleId(),
                    old == null ? 0L : old.getUpdatedAt(), old == null ? null : old.getMetadata(), Map.copyOf(data)));
            next = new PlayerDossier(previous.getPlayerId(), previous.getPlayerName(), previous.isOnline(), previous.getFirstSeenAt(), previous.getLastSeenAt(),
                    previous.getTotalPlayTimeMs(), previous.getActiveSession(), previous.getSessions(), previous.getRecentEvents(), Map.copyOf(facets));
        }
        applyPlayerTrackingUpdate(serverId, new PlayerTrackingUpdate("playerData", "Inventory Edit", playerId.toString(), next, List.of()));
    }

    private static long revision(Map<String, Object> data, String key) {
        return data.get(key) instanceof Number value ? value.longValue() : -1L;
    }

    public void applyPlayerTrackingUpdate(String serverId, PlayerTrackingUpdate update) {
        serverId = serverKey.apply(serverId);
        if (serverId == null || update == null) {
            return;
        }
        List<Listener> current;
        synchronized (this) {
            String type = update.getType();
            if ("heartbeat".equalsIgnoreCase(type)) {
                if (rosterTimes.containsKey(serverId)) rosterTimes.put(serverId, System.currentTimeMillis());
            } else if ("roster".equalsIgnoreCase(type)) {
                for (PlayerDossier dossier : update.getDossiers()) mergePlayerDossier(serverId, dossier, false);
                rosterTimes.put(serverId, System.currentTimeMillis());
                snapshotRevisions.merge(serverId, 1L, Long::sum);
            } else if ("presence".equalsIgnoreCase(type) || "location".equalsIgnoreCase(type)) {
                mergePlayerDossier(serverId, update.getDossier(), "location".equalsIgnoreCase(type));
            } else if ("locations".equalsIgnoreCase(type)) {
                for (PlayerDossier dossier : update.getDossiers()) mergePlayerDossier(serverId, dossier, true);
            } else if ("snapshot".equalsIgnoreCase(type)) {
                clearEntries(serverId);
                for (PlayerDossier dossier : update.getDossiers()) {
                    cachePlayerDossier(serverId, dossier);
                }
                snapshotRevisions.merge(serverId, 1L, Long::sum);
                rosterTimes.put(serverId, System.currentTimeMillis());
            } else {
                cachePlayerDossier(serverId, update.getDossier());
            }
            if (!"heartbeat".equalsIgnoreCase(type)) playerRevisions.merge(serverId, 1L, Long::sum);
            current = List.copyOf(listeners.getOrDefault(serverId, List.of()));
        }
        for (Listener listener : current) {
            try { listener.admitted().accept(update); } catch (RuntimeException failure) { }
        }
    }

    public synchronized AutoCloseable addListener(String serverId, Consumer<PlayerTrackingUpdate> admitted, Runnable unavailable) {
        String target = serverKey.apply(serverId);
        Listener listener = new Listener(admitted, unavailable);
        listeners.computeIfAbsent(target, ignored -> new ArrayList<>()).add(listener);
        String prefix = target + ":";
        List<PlayerDossier> cached = playerDossierCache.entrySet().stream().filter(entry -> entry.getKey().startsWith(prefix)).map(Map.Entry::getValue).toList();
        if (rosterCurrent(target)) admitted.accept(new PlayerTrackingUpdate("roster", "Cached Player Tracking", null, null, cached));
        else if (!cached.isEmpty()) admitted.accept(new PlayerTrackingUpdate("cache", "Cached Player Tracking", null, null, cached));
        return () -> removeListener(target, listener);
    }

    private synchronized void removeListener(String serverId, Listener listener) {
        List<Listener> current = listeners.get(serverId);
        if (current == null) return;
        current.remove(listener);
        if (current.isEmpty()) listeners.remove(serverId);
    }

    public void clearCache(String serverId) {
        serverId = serverKey.apply(serverId);
        if (serverId == null) return;
        List<Listener> current;
        synchronized (this) {
            clearEntries(serverId);
            rosterTimes.remove(serverId);
            playerRevisions.merge(serverId, 1L, Long::sum);
            current = List.copyOf(listeners.getOrDefault(serverId, List.of()));
        }
        for (Listener listener : current) {
            try { listener.unavailable().run(); } catch (RuntimeException failure) { }
        }
    }

    private void clearEntries(String serverId) {
        String prefix = serverId + ":";
        playerDossierCache.keySet().removeIf(key -> key.startsWith(prefix));
    }

    public synchronized long snapshotRevision(String serverId) {
        serverId = serverKey.apply(serverId);
        return serverId == null ? 0L : snapshotRevisions.getOrDefault(serverId, 0L);
    }

    public synchronized boolean rosterCurrent(String serverId) {
        serverId = serverKey.apply(serverId);
        Long time = rosterTimes.get(serverId);
        return time != null && System.currentTimeMillis() - time < 15000;
    }

    public synchronized PlayerTrackingUpdate roster(String serverId) {
        serverId = serverKey.apply(serverId);
        if (!rosterCurrent(serverId)) return null;
        String prefix = serverId + ":";
        List<PlayerDossier> values = playerDossierCache.entrySet().stream().filter(entry -> entry.getKey().startsWith(prefix)).map(Map.Entry::getValue).toList();
        return new PlayerTrackingUpdate("roster", "Cached Player Tracking", null, null, values);
    }

    public synchronized long playerRevision(String serverId) {
        serverId = serverKey.apply(serverId);
        return playerRevisions.getOrDefault(serverId, 0L);
    }

    private void mergePlayerDossier(String serverId, PlayerDossier next, boolean location) {
        if (next == null || next.getPlayerId() == null || next.getPlayerId().isBlank()) return;
        String key = serverId + ":" + next.getPlayerId();
        PlayerDossier previous = playerDossierCache.get(key);
        if (previous == null) {
            cachePlayerDossier(serverId, next);
            return;
        }
        Map<String, PlayerFacetState> facets = new LinkedHashMap<>(previous.getFacets());
        if (location) facets.putAll(next.getFacets());
        playerDossierCache.put(key, new PlayerDossier(next.getPlayerId(), next.getPlayerName(), next.isOnline(),
                previous.getFirstSeenAt(), Math.max(previous.getLastSeenAt(), next.getLastSeenAt()), previous.getTotalPlayTimeMs(),
                previous.getActiveSession(), previous.getSessions(), previous.getRecentEvents(), Map.copyOf(facets)));
    }

    private void cachePlayerDossier(String serverId, PlayerDossier dossier) {
        if (serverId == null || dossier == null || dossier.getPlayerId() == null || dossier.getPlayerId().isBlank()) {
            return;
        }
        String key = serverId + ":" + dossier.getPlayerId();
        PlayerDossier previous = playerDossierCache.get(key);
        if (previous != null) {
            Map<String, PlayerFacetState> facets = new LinkedHashMap<>(dossier.getFacets());
            for (String id : List.of("playerData", "worldLocation")) {
                PlayerFacetState old = previous.getFacets().get(id);
                PlayerFacetState next = facets.get(id);
                if (old != null && (next == null || "playerData".equals(id) && revision(old.getData(), "stateRevision") > revision(next.getData(), "stateRevision")
                        || next.getUpdatedAt() < old.getUpdatedAt() && (!"playerData".equals(id) || revision(old.getData(), "stateRevision") >= revision(next.getData(), "stateRevision")))) facets.put(id, old);
            }
            dossier = new PlayerDossier(dossier.getPlayerId(), dossier.getPlayerName(), dossier.isOnline(), dossier.getFirstSeenAt(), dossier.getLastSeenAt(),
                    dossier.getTotalPlayTimeMs(), dossier.getActiveSession(), dossier.getSessions(), dossier.getRecentEvents(), Map.copyOf(facets));
        }
        playerDossierCache.put(key, dossier);
    }
}
