package redxax.oxy.remotely.data.playerdata;

import restudio.rebase.minecraft.player.PlayerData;

import redxax.oxy.remotely.util.BrowserSafeState;

import redxax.oxy.remotely.data.player.model.PlayerAttribute;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import restudio.rescreen.platform.Async;
import restudio.rebase.backend.player.PlayerSnapshot;


public class PlayerDataManager {
    private final Object lock = new Object();
    private final Map<UUID, Long> playerTokens = BrowserSafeState.map();
    private Identity identity;
    private long identityToken;
    private long nextToken;
    private record Identity(String owner, String epoch, String generation) {}
    private record Token(long identity, long player) {}

    public boolean admit(PlayerSnapshot snapshot) {
        Identity next = new Identity(snapshot.owner(), snapshot.epoch(), snapshot.generation());
        synchronized (lock) {
            if (next.equals(identity)) return false;
            identity = next;
            identityToken++;
            dataByPlayer.clear();
            lastRefreshByPlayer.clear();
            inFlight.clear();
            playerTokens.clear();
            return true;
        }
    }

    private Token token(UUID player) { return new Token(identityToken, playerTokens.getOrDefault(player, 0L)); }
    private boolean current(UUID player, Token token) {
        synchronized (lock) { return token.identity() == identityToken && token.player() == playerTokens.getOrDefault(player, 0L); }
    }
    private Async<PlayerData> invalidated() { return Async.failed(new IllegalStateException("Player Data Identity Changed")); }

    private final Map<UUID, PlayerAttribute<PlayerData>> dataByPlayer = BrowserSafeState.map();
    private final List<PlayerDataSource> sources = new ArrayList<>();
    private final Map<UUID, Long> lastRefreshByPlayer = BrowserSafeState.map();
    private final Map<UUID, Async<PlayerData>> inFlight = BrowserSafeState.map();

    public void registerSource(PlayerDataSource source) {
        if (source == null) return;
        synchronized (lock) {
            sources.add(source);
            sources.sort(Comparator.comparingInt(PlayerDataSource::getPriority).reversed());
        }
    }

    public Async<PlayerData> get(UUID uuid, String name, boolean online) {
        if (uuid == null) return Async.completed(PlayerData.empty());
        synchronized (lock) {
            PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
            if (cached != null && cached.getValue() != null) return Async.completed(cached.getValue());
            return refresh(uuid, name, online);
        }
    }

    public Async<PlayerData> refresh(UUID uuid, String name, boolean online) {
        if (uuid == null) return Async.completed(PlayerData.empty());
        synchronized (lock) {
            Comparator<PlayerDataSource> comparator = Comparator.comparingInt(PlayerDataSource::getPriority).reversed();
            if (online) comparator = Comparator.comparingInt((PlayerDataSource source) -> source.isOnlineOnly() ? 1 : 0).reversed().thenComparing(comparator);
            List<PlayerDataSource> chain = sources.stream().filter(source -> online || !source.isOnlineOnly()).sorted(comparator).toList();
            return tryChain(chain, 0, uuid, name, online, token(uuid));
        }
    }

    public Async<PlayerData> refreshIfDue(UUID uuid, String name, boolean online, long minIntervalMs) {
        if (uuid == null) return Async.completed(PlayerData.empty());
        synchronized (lock) {
            long now = System.currentTimeMillis();
            Async<PlayerData> current = inFlight.get(uuid);
            if (current != null && !current.isDone()) return current;
            PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
            Long last = lastRefreshByPlayer.get(uuid);
            if (cached != null && cached.getValue() != null && last != null && minIntervalMs > 0 && now - last < minIntervalMs) return Async.completed(cached.getValue());
            Async<PlayerData> next = refresh(uuid, name, online).thenApply(data -> {
                if (data == null || isEffectivelyEmpty(data)) throw new IllegalStateException("Player Data Unavailable");
                return data;
            });
            inFlight.put(uuid, next);
            next.whenComplete((data, error) -> {
                synchronized (lock) { inFlight.remove(uuid, next); }
            });
            return next;
        }
    }

    private boolean isEffectivelyEmpty(PlayerData data) {
        if (data == null) return true;
        if (data.health() >= 0) return false;
        if (data.food() >= 0) return false;
        if (data.saturation() >= 0) return false;
        if (data.experienceLevel() >= 0) return false;
        if (data.experienceProgress() >= 0) return false;
        if (data.totalExperience() >= 0) return false;
        if (data.location() != null) return false;
        if (data.gameMode() != null && !data.gameMode().isBlank()) return false;
        if (data.selectedSlot() >= 0) return false;
        if (data.inventory() != null && !data.inventory().isEmpty()) return false;
        if (data.armor() != null && !data.armor().isEmpty()) return false;
        if (data.offhand() != null && !data.offhand().isEmpty()) return false;
        if (data.enderChest() != null && data.enderChest().items() != null && !data.enderChest().items().isEmpty()) return false;
        if (data.effects() != null && !data.effects().isEmpty()) return false;
        if (data.attributes() != null && !data.attributes().isEmpty()) return false;
        if (data.statistics() != null && !data.statistics().isEmpty()) return false;
        if (data.flattenedStatistics() != null && !data.flattenedStatistics().isEmpty()) return false;
        return true;
    }

    private Async<PlayerData> tryChain(List<PlayerDataSource> chain, int index, UUID uuid, String name, boolean online, Token token) {
        synchronized (lock) {
            if (!current(uuid, token)) return invalidated();
            if (index >= chain.size()) return Async.completed(PlayerData.empty());
            PlayerDataSource source = chain.get(index);
            return source.fetch(uuid, name, () -> current(uuid, token)).thenCompose(snapshot -> {
                synchronized (lock) {
                    if (!current(uuid, token)) return invalidated();
                    if (snapshot == null || snapshot.data() == null) return tryChain(chain, index + 1, uuid, name, online, token);
                    PlayerData next = snapshot.data();
                    PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
                    if ("world".equalsIgnoreCase(snapshot.source()) && online || "rcon".equalsIgnoreCase(snapshot.source())) next = preserveStatsIfMissing(next, cached);
                    if (("rcon".equalsIgnoreCase(snapshot.source()) || "rcon-core".equalsIgnoreCase(snapshot.source())) && index + 1 < chain.size()) {
                        PlayerData live = next;
                        return tryChain(chain, index + 1, uuid, name, online, token).thenApply(saved -> {
                            synchronized (lock) {
                                if (!current(uuid, token)) throw new IllegalStateException("Player Data Identity Changed");
                                PlayerData merged = mergeRcon(live, saved, "rcon-core".equalsIgnoreCase(snapshot.source()));
                                String savedSource = getSource(uuid);
                                String mergedSource = !isEffectivelyEmpty(saved) && "world".equalsIgnoreCase(savedSource) ? snapshot.source() + "+world" : snapshot.source();
                                dataByPlayer.put(uuid, new PlayerAttribute<>(merged, mergedSource, snapshot.priority()));
                                lastRefreshByPlayer.put(uuid, System.currentTimeMillis());
                                return merged;
                            }
                        });
                    }
                    dataByPlayer.put(uuid, new PlayerAttribute<>(next, snapshot.source(), snapshot.priority()));
                    lastRefreshByPlayer.put(uuid, System.currentTimeMillis());
                    return Async.completed(next);
                }
            }).exceptionallyCompose(error -> {
                synchronized (lock) {
                    if (!current(uuid, token)) return invalidated();
                    ReLog.logger(LogTypes.MINECRAFT).source(LogSource.resource(source.getId(), source.getId())).component(PlayerDataManager.class).operation("Load Player Data").error("Player data source failed", error);
                    return tryChain(chain, index + 1, uuid, name, online, token);
                }
            });
        }
    }

    private PlayerData preserveStatsIfMissing(PlayerData next, PlayerAttribute<PlayerData> cached) {
        if (next == null || cached == null || cached.getValue() == null) {
            return next;
        }
        Map<String, Object> currentStats = cached.getValue().statistics();
        if (currentStats == null || currentStats.isEmpty()) {
            return next;
        }
        Map<String, Object> nextStats = next.statistics();
        if (nextStats != null && !nextStats.isEmpty()) {
            return next;
        }
        return new PlayerData(next.health(), next.food(), next.saturation(), next.experienceLevel(),
                next.experienceProgress(), next.totalExperience(), next.location(), next.gameMode(),
                next.flying(), next.fallFlying(), next.inventory(), next.armor(), next.offhand(),
                next.enderChest(), next.effects(), next.attributes(),
                currentStats, cached.getValue().flattenedStatistics(),
                next.lastModified(), next.onlineOnly(), next.selectedSlot(), next.absorption());
    }

    public void clear(UUID uuid) {
        if (uuid != null) {
            synchronized (lock) {
                playerTokens.put(uuid, ++nextToken);
                dataByPlayer.remove(uuid);
                lastRefreshByPlayer.remove(uuid);
                inFlight.remove(uuid);
            }
        }
    }

    public String getSource(UUID uuid) {
        if (uuid == null) return null;
        synchronized (lock) {
            PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
            return cached == null ? null : cached.getSource();
        }
    }

    private PlayerData mergeRcon(PlayerData live, PlayerData saved, boolean coreOnly) {
        if (saved == null || isEffectivelyEmpty(saved)) return live;
        PlayerData base = coreOnly ? saved : live;
        return new PlayerData(live.health() >= 0 ? live.health() : saved.health(), live.food() >= 0 ? live.food() : saved.food(), live.saturation() >= 0 ? live.saturation() : saved.saturation(),
                live.experienceLevel() >= 0 ? live.experienceLevel() : saved.experienceLevel(), live.experienceProgress() >= 0 ? live.experienceProgress() : saved.experienceProgress(),
                live.totalExperience() >= 0 ? live.totalExperience() : saved.totalExperience(), live.location() != null ? live.location() : saved.location(),
                live.gameMode() != null ? live.gameMode() : saved.gameMode(), live.flying(), live.fallFlying(), base.inventory(), base.armor(), base.offhand(), base.enderChest(),
                base.effects(), base.attributes(), saved.statistics(), saved.flattenedStatistics(), Math.max(live.lastModified(), saved.lastModified()), true, live.selectedSlot(), live.absorption());
    }

    public long getLastRefreshAt(UUID uuid) {
        synchronized (lock) { return uuid == null ? 0L : lastRefreshByPlayer.getOrDefault(uuid, 0L); }
    }
}
