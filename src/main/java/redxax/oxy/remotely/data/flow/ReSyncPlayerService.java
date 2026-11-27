package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.player.PlayerEventRecord;
import redxax.oxy.remotely.data.flow.player.PlayerSessionRecord;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingUpdate;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingJson;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

public class ReSyncPlayerService {
    private final UnaryOperator<String> serverKey;
    private final Map<String, PlayerDossier> playerDossierCache = BrowserSafeState.map();
    private final Map<String, Long> snapshotRevisions = BrowserSafeState.map();
    private final Map<String, Long> rosterTimes = BrowserSafeState.map();
    private final Map<String, Long> playerRevisions = BrowserSafeState.map();
    private static final List<String> INVENTORIES = List.of("inventory", "armor", "offhand", "enderChest");
    private final Map<String, SourceStamp> sources = new LinkedHashMap<>();
    private final Map<String, InventoryStamp> inventoryBaselines = new LinkedHashMap<>();
    private record InventoryStamp(String streamId, String revision) {}
    private record SourceStamp(ReSyncFlowClient source, int generation, String physicalId, String streamId) {
        private String projectionId() { return physicalId + "/" + (streamId == null ? "" : streamId); }
    }
    private final Map<String, List<Listener>> listeners = new LinkedHashMap<>();
    private record Listener(BiConsumer<PlayerTrackingUpdate, Integer> admitted, Runnable unavailable) {}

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

    public boolean applyPlayerData(String serverId, ReSyncFlowClient source, int generation, BooleanSupplier current, UUID playerId, Map<String, Object> data) {
        if (playerId == null || data == null) return false;
        return admitPlayerTrackingUpdate(serverId, source, generation, current,
                new PlayerTrackingUpdate("playerData", "Player Control", playerId.toString(), null, List.of()), null, data);
    }

    private static long revision(Map<String, Object> data, String key) {
        return PlayerTrackingJson.revision(data, key, -1L);
    }

    public boolean applyPlayerTrackingUpdate(String serverId, ReSyncFlowClient source, int generation, BooleanSupplier current, PlayerTrackingUpdate update) {
        return admitPlayerTrackingUpdate(serverId, source, generation, current, update, null, null);
    }

    public synchronized boolean applyHistoryUpdate(String serverId, ReSyncFlowClient source, int generation, BooleanSupplier current,
                                                    PlayerTrackingUpdate update, boolean sessionsChanged) {
        serverId = serverKey.apply(serverId);
        PlayerDossier next = update == null ? null : update.getDossier();
        if (serverId == null || next == null || !current.getAsBoolean() || !next.getFacets().isEmpty()
                || !Objects.equals(update.getPlayerId(), next.getPlayerId())) return false;
        try { UUID.fromString(next.getPlayerId()); }
        catch (IllegalArgumentException failure) { return false; }
        source(serverId, source, generation, null);
        String key = serverId + ":" + next.getPlayerId();
        PlayerDossier previous = playerDossierCache.get(key);
        for (PlayerEventRecord event : next.getRecentEvents()) {
            if (event.getEventId() == null || event.getEventId().isBlank() || event.getEventId().length() > 256 || event.getTimestamp() <= 0) return false;
        }
        if (sessionsChanged) for (PlayerSessionRecord session : next.getSessions()) {
            if (session.getSessionId() == null || session.getSessionId().isBlank() || session.getStartedAt() <= 0 || session.getEndedAt() < session.getStartedAt()) return false;
        }
        PlayerSessionRecord incoming = sessionsChanged ? next.getActiveSession() : null;
        if (incoming != null && (incoming.getSessionId() == null || incoming.getSessionId().isBlank() || incoming.getStartedAt() <= 0 || incoming.getEndedAt() != 0)) return false;
        PlayerDossier projection = new PlayerDossier(next.getPlayerId(), previous == null ? next.getPlayerName() : previous.getPlayerName(),
                previous != null && previous.isOnline(), next.getFirstSeenAt(), next.getLastSeenAt(), next.getTotalPlayTimeMs(),
                incoming, next.getSessions(), next.getRecentEvents(), previous == null ? Map.of() : previous.getFacets());
        PlayerDossier merged = mergeHistory(previous, projection, sessionsChanged);
        if (!current.getAsBoolean()) return false;
        playerDossierCache.put(key, merged);
        playerRevisions.merge(serverId, 1L, Long::sum);
        return true;
    }

    private static PlayerDossier mergeHistory(PlayerDossier previous, PlayerDossier next, boolean sessionsChanged) {
        if (previous != null && previous.getRecentEvents() == next.getRecentEvents() && previous.getSessions() == next.getSessions()
                && previous.getActiveSession() == next.getActiveSession()) return next;
        Map<String, PlayerEventRecord> events = new LinkedHashMap<>();
        Map<String, PlayerSessionRecord> sessions = new LinkedHashMap<>();
        if (previous != null) {
            for (PlayerEventRecord event : previous.getRecentEvents()) events.put(event.getEventId(), event);
            for (PlayerSessionRecord session : previous.getSessions()) sessions.put(session.getSessionId(), session);
        }
        for (PlayerEventRecord event : next.getRecentEvents()) events.putIfAbsent(event.getEventId(), event);
        if (sessionsChanged) for (PlayerSessionRecord session : next.getSessions()) {
            sessions.merge(session.getSessionId(), session, (old, incoming) -> old.getEndedAt() > incoming.getEndedAt() ? old : incoming);
        }
        PlayerSessionRecord active = previous == null ? null : previous.getActiveSession();
        PlayerSessionRecord incoming = sessionsChanged ? next.getActiveSession() : null;
        if (incoming != null && (active == null || incoming.getStartedAt() >= active.getStartedAt())) active = incoming;
        if (active != null && sessions.containsKey(active.getSessionId()) && sessions.get(active.getSessionId()).getEndedAt() > 0) active = null;
        List<PlayerEventRecord> recent = events.values().stream().sorted(Comparator.comparingLong(PlayerEventRecord::getTimestamp).reversed())
                .limit(250).toList();
        List<PlayerSessionRecord> visits = sessions.values().stream().sorted(Comparator.comparingLong(PlayerSessionRecord::getStartedAt).reversed())
                .limit(100).toList();
        if (active != null && !visits.isEmpty() && visits.getFirst().getStartedAt() > active.getStartedAt()) active = null;
        long first = previous == null || previous.getFirstSeenAt() <= 0 ? next.getFirstSeenAt()
                : next.getFirstSeenAt() <= 0 ? previous.getFirstSeenAt() : Math.min(previous.getFirstSeenAt(), next.getFirstSeenAt());
        return new PlayerDossier(next.getPlayerId(), next.getPlayerName(), next.isOnline(), first, Math.max(next.getLastSeenAt(), previous == null ? 0 : previous.getLastSeenAt()),
                Math.max(next.getTotalPlayTimeMs(), previous == null ? 0 : previous.getTotalPlayTimeMs()), active, visits, recent,
                next.getFacets());
    }

    public boolean applyLivePlayerTrackingUpdate(String serverId, ReSyncFlowClient source, int generation, BooleanSupplier current, String streamId, PlayerTrackingUpdate update) {
        return admitPlayerTrackingUpdate(serverId, source, generation, current, update, Objects.requireNonNull(streamId), null);
    }

    private boolean admitPlayerTrackingUpdate(String serverId, ReSyncFlowClient source, int generation, BooleanSupplier currentSource,
                                              PlayerTrackingUpdate update, String streamId, Map<String, Object> controlData) {
        serverId = serverKey.apply(serverId);
        if (serverId == null || update == null) return false;
        List<Listener> current;
        String projectionId;
        synchronized (this) {
            if (!currentSource.getAsBoolean()) return false;
            SourceStamp owner = source(serverId, source, generation, streamId);
            projectionId = owner.projectionId();
            if (controlData != null) {
                PlayerDossier previous = playerDossierCache.get(serverId + ":" + update.getPlayerId());
                if (previous == null || controlData.isEmpty()) return true;
                PlayerFacetState old = previous.getFacets().get("playerData");
                Map<String, PlayerFacetState> facets = new LinkedHashMap<>(previous.getFacets());
                facets.put("playerData", new PlayerFacetState("playerData", old == null ? "player_tracking" : old.getModuleId(),
                        old != null && projectionId.equals(old.getInventoryStreamId()) ? old.getUpdatedAt() : 0L,
                        old == null ? null : old.getMetadata(), controlData, projectionId));
                PlayerDossier dossier = new PlayerDossier(previous.getPlayerId(), previous.getPlayerName(), previous.isOnline(), previous.getFirstSeenAt(), previous.getLastSeenAt(),
                        previous.getTotalPlayTimeMs(), previous.getActiveSession(), previous.getSessions(), previous.getRecentEvents(), facets);
                update = new PlayerTrackingUpdate(update.getType(), update.getReason(), update.getPlayerId(), dossier, List.of());
            }
            try {
                PlayerDossier dossier = streamId == null ? stampDossier(projectionId, update.getDossier()) : liveDossier(serverId, projectionId, update.getDossier());
                List<PlayerDossier> dossiers = new ArrayList<>(update.getDossiers().size());
                for (PlayerDossier value : update.getDossiers()) dossiers.add(streamId == null ? stampDossier(projectionId, value) : liveDossier(serverId, projectionId, value));
                update = new PlayerTrackingUpdate(update.getType(), update.getReason(), update.getPlayerId(), dossier, List.copyOf(dossiers));
            } catch (IllegalArgumentException failure) {
                invalidateBaselines(serverId, update);
                return false;
            }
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
                String prefix = serverId + ":";
                Set<String> retained = new HashSet<>();
                for (PlayerDossier dossier : update.getDossiers()) retained.add(prefix + dossier.getPlayerId());
                playerDossierCache.keySet().removeIf(key -> key.startsWith(prefix) && !retained.contains(key));
                inventoryBaselines.keySet().removeIf(key -> key.startsWith(prefix) && !retained.contains(key));
                for (PlayerDossier dossier : update.getDossiers()) {
                    cachePlayerDossier(serverId, dossier);
                }
                snapshotRevisions.merge(serverId, 1L, Long::sum);
                rosterTimes.put(serverId, System.currentTimeMillis());
            } else {
                cachePlayerDossier(serverId, update.getDossier());
            }
            if (!"heartbeat".equalsIgnoreCase(type)) playerRevisions.merge(serverId, 1L, Long::sum);
            if (streamId != null) {
                boolean admitted = update.getDossier() == null || admitBaseline(serverId, projectionId, update.getDossier());
                for (PlayerDossier value : update.getDossiers()) if (!admitBaseline(serverId, projectionId, value)) admitted = false;
                if (!admitted) {
                    invalidateBaselines(serverId, update);
                    return false;
                }
            }
            current = List.copyOf(listeners.getOrDefault(serverId, List.of()));
        }
        boolean applied = true;
        for (Listener listener : current) {
            if (!currentSource.getAsBoolean()) {
                applied = false;
                break;
            }
            try { listener.admitted().accept(update, generation); } catch (RuntimeException failure) { applied = false; }
        }
        applied &= currentSource.getAsBoolean();
        if (!applied) {
            synchronized (this) {
                SourceStamp owner = sources.get(serverId);
                if (owner != null && projectionId.equals(owner.projectionId())) invalidateBaselines(serverId, update);
            }
        }
        return applied;
    }

    private SourceStamp source(String serverId, ReSyncFlowClient source, int generation, String streamId) {
        Objects.requireNonNull(source);
        SourceStamp previous = sources.get(serverId);
        if (previous == null || previous.source() != source || previous.generation() != generation) {
            SourceStamp next = new SourceStamp(source, generation, UUID.randomUUID().toString(), streamId);
            sources.put(serverId, next);
            clearBaselines(serverId);
            rosterTimes.remove(serverId);
            clearLiveFacets(serverId);
            return next;
        }
        if (streamId == null || streamId.equals(previous.streamId())) return previous;
        SourceStamp next = new SourceStamp(source, generation, previous.physicalId(), streamId);
        sources.put(serverId, next);
        clearBaselines(serverId);
        if (previous.streamId() == null) {
            String prefix = serverId + ":";
            playerDossierCache.replaceAll((key, dossier) -> {
                PlayerFacetState facet = dossier.getFacets().get("playerData");
                return key.startsWith(prefix) && facet != null && previous.projectionId().equals(facet.getInventoryStreamId())
                        ? stampDossier(next.projectionId(), dossier) : dossier;
            });
        } else clearLiveFacets(serverId);
        return next;
    }

    private void clearLiveFacets(String serverId) {
        String prefix = serverId + ":";
        playerDossierCache.replaceAll((key, dossier) -> {
            if (!key.startsWith(prefix) || !dossier.getFacets().containsKey("playerData") && !dossier.getFacets().containsKey("worldLocation")) return dossier;
            Map<String, PlayerFacetState> facets = new LinkedHashMap<>(dossier.getFacets());
            facets.remove("playerData");
            facets.remove("worldLocation");
            return new PlayerDossier(dossier.getPlayerId(), dossier.getPlayerName(), dossier.isOnline(), dossier.getFirstSeenAt(), dossier.getLastSeenAt(),
                    dossier.getTotalPlayTimeMs(), dossier.getActiveSession(), dossier.getSessions(), dossier.getRecentEvents(), facets);
        });
    }

    private PlayerDossier stampDossier(String stamp, PlayerDossier dossier) {
        if (dossier == null) return null;
        PlayerFacetState facet = dossier.getFacets().get("playerData");
        if (facet == null) return dossier;
        revision(facet.getData(), "stateRevision");
        revision(facet.getData(), "inventoryRevision");
        Map<String, PlayerFacetState> facets = new LinkedHashMap<>(dossier.getFacets());
        facets.put("playerData", new PlayerFacetState(facet.getFacetId(), facet.getModuleId(), facet.getUpdatedAt(), facet.getMetadata(), facet.getData(), stamp));
        return new PlayerDossier(dossier.getPlayerId(), dossier.getPlayerName(), dossier.isOnline(), dossier.getFirstSeenAt(), dossier.getLastSeenAt(),
                dossier.getTotalPlayTimeMs(), dossier.getActiveSession(), dossier.getSessions(), dossier.getRecentEvents(), facets);
    }

    private PlayerDossier liveDossier(String serverId, String streamId, PlayerDossier dossier) {
        if (dossier == null) return null;
        PlayerFacetState facet = dossier.getFacets().get("playerData");
        if (facet == null) return dossier;
        Map<String, Object> data = facet.getData();
        revision(data, "stateRevision");
        String revision = exactRevision(data);
        Object base = data.get("inventoryBaseRevision");
        if (!(base instanceof String text) || !text.equals(revision)
                || !(data.get("inventoryBaseline") instanceof Boolean full)) throw new IllegalArgumentException("Invalid Inventory Baseline");
        Map<String, Object> restored = data;
        if (full) {
            for (String key : INVENTORIES) if (!(data.get(key) instanceof List<?>)) throw new IllegalArgumentException("Incomplete Inventory Baseline");
        } else {
            for (String key : INVENTORIES) if (data.containsKey(key)) throw new IllegalArgumentException("Unexpected Inventory Baseline");
            String key = serverId + ":" + dossier.getPlayerId();
            PlayerDossier previous = playerDossierCache.get(key);
            PlayerFacetState old = previous == null ? null : previous.getFacets().get("playerData");
            if (!new InventoryStamp(streamId, revision).equals(inventoryBaselines.get(key)) || old == null || !streamId.equals(old.getInventoryStreamId())
                    || !revision.equals(exactRevision(old.getData()))) throw new IllegalArgumentException("Missing Inventory Baseline");
            restored = new LinkedHashMap<>(data);
            for (String inventory : INVENTORIES) {
                Object value = old.getData().get(inventory);
                if (!(value instanceof List<?>)) throw new IllegalArgumentException("Missing Inventory Baseline");
                restored.put(inventory, value);
            }
        }
        PlayerDossier previous = playerDossierCache.get(serverId + ":" + dossier.getPlayerId());
        Map<String, PlayerFacetState> facets = new LinkedHashMap<>(previous == null ? Map.of() : previous.getFacets());
        facets.putAll(dossier.getFacets());
        facets.put("playerData", new PlayerFacetState(facet.getFacetId(), facet.getModuleId(), facet.getUpdatedAt(), facet.getMetadata(), restored, streamId));
        return new PlayerDossier(dossier.getPlayerId(), dossier.getPlayerName(), dossier.isOnline(),
                previous == null ? dossier.getFirstSeenAt() : previous.getFirstSeenAt(),
                Math.max(dossier.getLastSeenAt(), previous == null ? 0 : previous.getLastSeenAt()),
                previous == null ? dossier.getTotalPlayTimeMs() : previous.getTotalPlayTimeMs(),
                previous == null ? dossier.getActiveSession() : previous.getActiveSession(),
                previous == null ? dossier.getSessions() : previous.getSessions(),
                previous == null ? dossier.getRecentEvents() : previous.getRecentEvents(), facets);
    }

    private boolean admitBaseline(String serverId, String streamId, PlayerDossier dossier) {
        PlayerFacetState facet = dossier.getFacets().get("playerData");
        if (facet == null) return true;
        String key = serverId + ":" + dossier.getPlayerId();
        PlayerDossier admitted = playerDossierCache.get(key);
        PlayerFacetState current = admitted == null ? null : admitted.getFacets().get("playerData");
        String revision = exactRevision(facet.getData());
        if (current != facet || !streamId.equals(current.getInventoryStreamId())) {
            inventoryBaselines.remove(key);
            return false;
        }
        if (Boolean.TRUE.equals(facet.getData().get("inventoryBaseline"))) inventoryBaselines.put(key, new InventoryStamp(streamId, revision));
        return true;
    }

    private static String exactRevision(Map<String, Object> data) {
        try {
            long revision = revision(data, "inventoryRevision");
            return revision < 0 ? null : Long.toString(revision);
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }

    private void invalidateBaselines(String serverId, PlayerTrackingUpdate update) {
        if (update.getDossier() != null) inventoryBaselines.remove(serverId + ":" + update.getDossier().getPlayerId());
        for (PlayerDossier dossier : update.getDossiers()) inventoryBaselines.remove(serverId + ":" + dossier.getPlayerId());
    }

    private void clearBaselines(String serverId) {
        String prefix = serverId + ":";
        inventoryBaselines.keySet().removeIf(key -> key.startsWith(prefix));
    }

    public AutoCloseable addListener(String serverId, Consumer<PlayerTrackingUpdate> admitted, Runnable unavailable) {
        return addListener(serverId, (update, generation) -> admitted.accept(update), unavailable, true);
    }

    synchronized AutoCloseable addListener(String serverId, BiConsumer<PlayerTrackingUpdate, Integer> admitted, Runnable unavailable, boolean replay) {
        String target = serverKey.apply(serverId);
        Listener listener = new Listener(admitted, unavailable);
        listeners.computeIfAbsent(target, ignored -> new ArrayList<>()).add(listener);
        if (replay) {
            String prefix = target + ":";
            List<PlayerDossier> cached = playerDossierCache.entrySet().stream().filter(entry -> entry.getKey().startsWith(prefix)).map(Map.Entry::getValue).toList();
            if (rosterCurrent(target)) admitted.accept(new PlayerTrackingUpdate("roster", "Cached Player Tracking", null, null, cached), null);
            else if (!cached.isEmpty()) admitted.accept(new PlayerTrackingUpdate("cache", "Cached Player Tracking", null, null, cached), null);
        }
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
            sources.remove(serverId);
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
        clearBaselines(serverId);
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
        SourceStamp owner = sources.get(serverId);
        PlayerFacetState old = facets.get("playerData");
        if (old != null && (owner == null || !owner.projectionId().equals(old.getInventoryStreamId()))) facets.remove("playerData");
        if (location) {
            facets.putAll(next.getFacets());
        }
        if (next.getFacets().containsKey("playerData")) facets.put("playerData", next.getFacets().get("playerData"));
        cachePlayerDossier(serverId, new PlayerDossier(next.getPlayerId(), next.getPlayerName(), next.isOnline(),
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
                boolean sameStream = !"playerData".equals(id) || old != null && next != null && old.getInventoryStreamId() != null
                        && old.getInventoryStreamId().equals(next.getInventoryStreamId());
                if ("playerData".equals(id) && old != null && next == null) {
                    SourceStamp owner = sources.get(serverId);
                    if (owner != null && owner.projectionId().equals(old.getInventoryStreamId())) facets.put(id, old);
                    continue;
                }
                if (old != null && sameStream && (next == null || "playerData".equals(id) && revision(old.getData(), "stateRevision") > revision(next.getData(), "stateRevision")
                        || next.getUpdatedAt() < old.getUpdatedAt() && (!"playerData".equals(id) || revision(old.getData(), "stateRevision") >= revision(next.getData(), "stateRevision")))) facets.put(id, old);
            }
            dossier = new PlayerDossier(dossier.getPlayerId(), dossier.getPlayerName(), dossier.isOnline(), dossier.getFirstSeenAt(), dossier.getLastSeenAt(),
                    dossier.getTotalPlayTimeMs(), dossier.getActiveSession(), dossier.getSessions(), dossier.getRecentEvents(), Map.copyOf(facets));
            dossier = mergeHistory(previous, dossier, true);
        }
        playerDossierCache.put(key, dossier);
    }
}
