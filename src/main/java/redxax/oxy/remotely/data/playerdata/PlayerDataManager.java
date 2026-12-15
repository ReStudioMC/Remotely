package redxax.oxy.remotely.data.playerdata;

import restudio.rebase.minecraft.player.PlayerData;

import redxax.oxy.remotely.util.BrowserSafeState;

import redxax.oxy.remotely.data.player.model.PlayerAttribute;
import redxax.oxy.remotely.data.playerdata.sources.PlayerDataFailure;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.util.LinkedHashMap;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import restudio.rescreen.platform.Async;
import restudio.rebase.backend.player.PlayerSnapshot;


public class PlayerDataManager {
    private final Object lock = new Object();
    private final Map<UUID, Long> playerTokens = BrowserSafeState.map();
    private final Map<UUID, Query> queries = BrowserSafeState.map();
    private final Map<UUID, Failed> failures = BrowserSafeState.map();
    private Identity identity;
    private PlayerSnapshot roster;
    private volatile long identityToken;
    private long nextToken;
    private record Identity(String owner, String epoch, String generation) {}
    private record Token(long identity, long player) {}
    private record Query(String name, boolean online) {}
    private record Failed(Async<PlayerData> result, long completedAt) {}
    public record Resident(PlayerData data, boolean queried, boolean inventory) {}
    public record SavedStatistics(PlayerData data, String source, long readAt) {}
    private static final Resident UNQUERIED = new Resident(null, false, false);

    private static final class StatisticsRead {
        private PlayerDataSnapshot resident;
        private Async<SavedStatistics> pending;
        private Async<SavedStatistics> result;
        private long checkedAt;
    }

    public long identityRevision() { return identityToken; }

    public boolean admit(PlayerSnapshot snapshot) {
        Identity next = new Identity(snapshot.owner(), snapshot.epoch(), snapshot.generation());
        synchronized (lock) {
            roster = snapshot;
            if (next.equals(identity)) return false;
            identity = next;
            identityToken++;
            dataByPlayer.clear();
            lastRefreshByPlayer.clear();
            inFlight.clear();
            playerTokens.clear();
            queries.clear();
            failures.clear();
            statistics.clear();
            savedSources.forEach(source -> source.invalidate(null));
            problems.clear();
            reasons.clear();
            return true;
        }
    }

    private Token token(UUID player) { return new Token(identityToken, playerTokens.getOrDefault(player, 0L)); }
    private boolean current(UUID player, Token token) {
        synchronized (lock) { return token.identity() == identityToken && token.player() == playerTokens.getOrDefault(player, 0L); }
    }

    private final Map<UUID, PlayerAttribute<PlayerData>> dataByPlayer = BrowserSafeState.map();
    private final List<PlayerDataSource> sources = new ArrayList<>();
    private final Map<UUID, StatisticsRead> statistics = new LinkedHashMap<>();
    private List<PlayerDataSource> savedSources = List.of();
    private final Map<UUID, Long> lastRefreshByPlayer = BrowserSafeState.map();
    private final Map<UUID, Load> inFlight = BrowserSafeState.map();
    private final Map<UUID, Map<String, PlayerDataFailure>> problems = BrowserSafeState.map();
    private final Map<UUID, String> reasons = BrowserSafeState.map();

    private static final class Load {
        private final UUID uuid;
        private final String name;
        private final boolean online;
        private final Token token;
        private final List<PlayerDataSource> chain;
        private final Async<PlayerData> result = Async.pending();
        private final Map<Integer, PlayerDataSnapshot> results = new LinkedHashMap<>();
        private int pending;
        private boolean finished;

        private Load(UUID uuid, String name, boolean online, Token token, List<PlayerDataSource> chain) {
            this.uuid = uuid;
            this.name = name;
            this.online = online;
            this.token = token;
            this.chain = chain;
        }
    }

    public void registerSource(PlayerDataSource source) {
        if (source == null) return;
        synchronized (lock) {
            sources.add(source);
            sources.sort(Comparator.comparingInt(PlayerDataSource::getPriority).reversed());
            savedSources = sources.stream().filter(value -> !value.isOnlineOnly()).toList();
        }
    }

    public Async<PlayerData> get(UUID uuid, String name, boolean online) {
        if (uuid == null) return Async.completed(PlayerData.empty());
        synchronized (lock) {
            PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
            if (new Query(name, online).equals(queries.get(uuid)) && cached != null && cached.getValue() != null) return Async.completed(cached.getValue());
            return refreshIfDue(uuid, name, online, 2000L);
        }
    }

    public Async<PlayerData> refresh(UUID uuid, String name, boolean online) {
        return refreshIfDue(uuid, name, online, 0L);
    }

    public Async<SavedStatistics> statistics(UUID uuid, String name, long minIntervalMs) {
        StatisticsRead read;
        Async<SavedStatistics> result;
        List<PlayerDataSource> chain;
        synchronized (lock) {
            if (uuid == null || savedSources.isEmpty()) return Async.completed(null);
            read = statistics.computeIfAbsent(uuid, ignored -> new StatisticsRead());
            if (read.pending != null) return read.pending;
            if (read.result != null && System.currentTimeMillis() - read.checkedAt < minIntervalMs) return read.result;
            read.pending = result = Async.pending();
            chain = savedSources.stream().filter(source -> source.available(roster)).toList();
        }
        BooleanSupplier valid = () -> {
            synchronized (lock) { return statistics.get(uuid) == read; }
        };
        readStatistics(chain, 0, uuid, name, valid, null).whenComplete((snapshot, failure) -> {
            Async.Delivery delivery;
            synchronized (lock) {
                if (!valid.getAsBoolean()) delivery = result.failLater(PlayerDataFailure.from("Player Data Identity Changed"));
                else {
                    read.pending = null;
                    read.checkedAt = System.currentTimeMillis();
                    read.result = result;
                    if (failure != null) delivery = result.failLater(failure);
                    else if (snapshot == null) {
                        read.resident = null;
                        delivery = result.completeLater(null);
                    } else delivery = result.completeLater(admitStatistics(read, snapshot, read.checkedAt));
                }
            }
            delivery.run();
        });
        return result;
    }

    private Async<PlayerDataSnapshot> readStatistics(List<PlayerDataSource> chain, int index, UUID uuid, String name,
                                                      BooleanSupplier valid, Throwable earlierFailure) {
        if (!valid.getAsBoolean()) return Async.failed(PlayerDataFailure.from("Player Data Identity Changed"));
        if (index >= chain.size()) return earlierFailure == null ? Async.completed(null) : Async.failed(earlierFailure);
        PlayerDataSource source = chain.get(index);
        Async<PlayerDataSnapshot> work;
        try { work = source.fetchStatistics(uuid, name, valid); }
        catch (RuntimeException failure) { work = Async.failed(failure); }
        if (work == null) work = Async.completed(null);
        return Async.withTimeout(work, TaskSchedulers.current(), Duration.ofSeconds(5)).handle((snapshot, failure) -> {
            if (failure == null && snapshot != null && uuid.equals(snapshot.uuid()) && hasStatistics(snapshot.data())) {
                return Async.completed(snapshot);
            }
            return readStatistics(chain, index + 1, uuid, name, valid, failure == null ? earlierFailure : failure);
        }).thenCompose(next -> next);
    }

    private static boolean hasStatistics(PlayerData data) {
        return data != null && (!data.flattenedStatistics().isEmpty() || data.statistics().get("stats") instanceof Map<?, ?>
                || data.statistics().keySet().stream().anyMatch(key -> key.startsWith("minecraft:")));
    }

    private static SavedStatistics admitStatistics(StatisticsRead read, PlayerDataSnapshot snapshot, long now) {
        PlayerDataSnapshot previous = read.resident;
        PlayerData data = snapshot.data();
        if (previous != null && Objects.equals(previous.source(), snapshot.source()) && previous.priority() == snapshot.priority()
                && (previous.data().statistics() == data.statistics() && previous.data().flattenedStatistics() == data.flattenedStatistics()
                || !snapshot.statisticsRevision().isEmpty()
                && snapshot.statisticsRevision().equals(previous.statisticsRevision()))) {
            data = previous.data();
        } else {
            data = new PlayerData(-1, -1, -1, -1, -1, -1, null, null, false, false, null, null, null, null, null, null,
                    data.statistics(), data.flattenedStatistics(), data.lastModified(), false);
        }
        read.resident = new PlayerDataSnapshot(snapshot.uuid(), data, snapshot.source(), snapshot.priority(), snapshot.statisticsRevision());
        return new SavedStatistics(data, snapshot.source(), now);
    }

    private void rememberStatistics(PlayerDataSnapshot snapshot) {
        if (!hasStatistics(snapshot.data())) return;
        StatisticsRead read = statistics.computeIfAbsent(snapshot.uuid(), ignored -> new StatisticsRead());
        if (read.pending != null || read.resident != null && read.resident.priority() > snapshot.priority()) return;
        read.checkedAt = System.currentTimeMillis();
        read.result = Async.completed(admitStatistics(read, snapshot, read.checkedAt));
    }

    public Async<PlayerData> refreshIfDue(UUID uuid, String name, boolean online, long minIntervalMs) {
        if (uuid == null) return Async.completed(PlayerData.empty());
        synchronized (lock) {
            Query query = new Query(name, online);
            if (!query.equals(queries.get(uuid))) {
                clearProfile(uuid);
                queries.put(uuid, query);
            }
            long now = System.currentTimeMillis();
            Load current = inFlight.get(uuid);
            if (current != null) {
                PlayerData resident = getCached(uuid);
                return current.result.isDone() && resident != null ? Async.completed(resident) : current.result;
            }
            Failed failed = failures.get(uuid);
            if (failed != null && minIntervalMs > 0 && now - failed.completedAt() < minIntervalMs) return failed.result();
            PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
            Long last = lastRefreshByPlayer.get(uuid);
            if (cached != null && cached.getValue() != null && last != null && minIntervalMs > 0 && now - last < minIntervalMs) return Async.completed(cached.getValue());
            Comparator<PlayerDataSource> comparator = Comparator.comparingInt(PlayerDataSource::getPriority).reversed();
            if (online) comparator = Comparator.comparingInt((PlayerDataSource source) -> source.isOnlineOnly() ? 1 : 0).reversed().thenComparing(comparator);
            List<PlayerDataSource> chain = sources.stream().filter(source -> (online || !source.isOnlineOnly()) && source.available(roster)).sorted(comparator).toList();
            playerTokens.put(uuid, ++nextToken);
            Load load = new Load(uuid, name, online, token(uuid), chain);
            problems.put(uuid, new LinkedHashMap<>());
            reasons.remove(uuid);
            inFlight.put(uuid, load);
            start(load, 0);
            return load.result;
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

    private void start(Load load, int index) {
        if (!current(load.uuid, load.token)) {
            load.result.fail(PlayerDataFailure.from("Player Data Identity Changed"));
            return;
        }
        if (index >= load.chain.size()) {
            finish(load);
            return;
        }
        PlayerDataSource source = load.chain.get(index);
        Async<PlayerDataSnapshot> fetched;
        try { fetched = source.fetch(load.uuid, load.name, () -> current(load.uuid, load.token)); }
        catch (RuntimeException error) { fetched = Async.failed(error); }
        if (fetched == null) fetched = Async.failed(PlayerDataFailure.from("Source Unavailable"));
        load.pending++;
        boolean[] advanced = {false};
        TaskScheduler.ScheduledTask[] timer = {null};
        Async.withTimeout(fetched, TaskSchedulers.current(), Duration.ofSeconds(5)).whenComplete((snapshot, error) -> {
            synchronized (lock) {
                load.pending--;
                if (!current(load.uuid, load.token)) {
                    load.result.fail(PlayerDataFailure.from("Player Data Identity Changed"));
                    return;
                }
                boolean success = error == null && snapshot != null && snapshot.data() != null && !isEffectivelyEmpty(snapshot.data());
                if (success && !load.uuid.equals(snapshot.uuid())) {
                    success = false;
                    error = PlayerDataFailure.from("Player Data Identity Changed");
                }
                if (success) {
                    if (snapshot.source() == null) snapshot = new PlayerDataSnapshot(snapshot.uuid(), snapshot.data(), source.getId(), snapshot.priority(), snapshot.statisticsRevision());
                    load.results.put(index, snapshot);
                    problems.get(load.uuid).remove(source.getId());
                    if (!source.isOnlineOnly()) rememberStatistics(snapshot);
                    publish(load);
                } else problem(load, source, error == null ? unavailable(source) : PlayerDataFailure.from(error));
                if (!advanced[0]) {
                    advanced[0] = true;
                    if (timer[0] != null) timer[0].cancel();
                    if (success && !snapshot.source().startsWith("rcon")) finish(load);
                    else start(load, index + 1);
                }
                retire(load);
            }
        });
        if (!advanced[0]) {
            try {
                timer[0] = TaskSchedulers.current().schedule(() -> {
                    synchronized (lock) {
                        if (!current(load.uuid, load.token) || advanced[0]) return;
                        if (index + 1 == load.chain.size() && load.results.isEmpty()) return;
                        advanced[0] = true;
                        problem(load, source, PlayerDataFailure.from("Request Timed Out"));
                        start(load, index + 1);
                    }
                }, Duration.ofSeconds(1));
            } catch (UnsupportedOperationException ignored) {
            } catch (RuntimeException error) {
                advanced[0] = true;
                problem(load, source, PlayerDataFailure.from(error));
                start(load, index + 1);
            }
        }
    }

    private void publish(Load load) {
        PlayerDataSnapshot live = null;
        PlayerDataSnapshot saved = null;
        for (int index = 0; index < load.chain.size(); index++) {
            PlayerDataSnapshot snapshot = load.results.get(index);
            if (snapshot == null) continue;
            if (snapshot.source().startsWith("rcon")) {
                if (live == null) live = snapshot;
            } else if (saved == null) saved = snapshot;
        }
        PlayerDataSnapshot primary = live == null ? saved : live;
        if (primary == null) return;
        PlayerData data = primary.data();
        boolean merged = false;
        if (live != null && saved != null) {
            try {
                data = mergeRcon(data, saved.data(), "rcon-core".equals(live.source()));
                merged = true;
            } catch (RuntimeException error) {
                problems.get(load.uuid).put("saved", PlayerDataFailure.from("Saved Data Is Unavailable"));
            }
        } else if (load.online) data = preserveStatsIfMissing(data, dataByPlayer.get(load.uuid));
        String source = primary.source() + (merged ? "+" + saved.source() : "");
        dataByPlayer.put(load.uuid, new PlayerAttribute<>(data, source, primary.priority()));
        lastRefreshByPlayer.put(load.uuid, System.currentTimeMillis());
        failures.remove(load.uuid);
        updateReason(load.uuid);
    }

    private PlayerDataFailure unavailable(PlayerDataSource source) {
        if (source.isOnlineOnly() && roster != null) {
            if (!roster.availability().available()) return PlayerDataFailure.from(roster.availability().reason());
            if (!roster.fresh(System.currentTimeMillis())) return PlayerDataFailure.from("Player List Stamp Is Out Of Date");
        }
        return PlayerDataFailure.from("Source Unavailable");
    }

    private void problem(Load load, PlayerDataSource source, PlayerDataFailure failure) {
        problems.get(load.uuid).put(source.getId(), failure);
        updateReason(load.uuid);
    }

    private void updateReason(UUID uuid) {
        Map<String, PlayerDataFailure> values = problems.get(uuid);
        if (values == null || values.isEmpty()) { reasons.remove(uuid); return; }
        reasons.put(uuid, values.entrySet().stream().map(entry -> (entry.getKey().equals("rcon") ? "Live Data: " : "Saved Data: ")
                + entry.getValue().getMessage()).distinct().reduce((first, next) -> first + "\n" + next).orElse(null));
    }

    private void finish(Load load) {
        load.finished = true;
        PlayerData data = getCached(load.uuid);
        Async.Delivery delivery;
        if (data != null) delivery = load.result.completeLater(data);
        else {
            String reason = reasons.getOrDefault(load.uuid, "Player Data Is Unavailable");
            delivery = load.result.failLater(new IllegalStateException(reason));
            failures.put(load.uuid, new Failed(load.result, System.currentTimeMillis()));
        }
        retire(load);
        try { TaskSchedulers.current().execute(delivery); }
        catch (RuntimeException error) { delivery.run(); }
    }

    private void retire(Load load) {
        if (load.finished && load.pending == 0) inFlight.remove(load.uuid, load);
    }

    public PlayerData getCached(UUID uuid) {
        synchronized (lock) {
            PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
            return cached == null ? null : cached.getValue();
        }
    }

    public Resident resident(UUID uuid, String name, boolean online) {
        synchronized (lock) {
            Query query = queries.get(uuid);
            if (query == null || query.online() != online || !Objects.equals(name, query.name())) return UNQUERIED;
            PlayerAttribute<PlayerData> cached = dataByPlayer.get(uuid);
            return cached == null ? new Resident(null, true, false) : new Resident(cached.getValue(), true, hasInventory(cached.getSource()));
        }
    }

    public static boolean hasInventory(String source) {
        return source != null && (source.contains("world") || source.equals("rcon") || source.startsWith("rcon+"));
    }

    public String getFailure(UUID uuid) {
        synchronized (lock) { return reasons.get(uuid); }
    }

    public Map<String, PlayerDataFailure> getFailures(UUID uuid) {
        synchronized (lock) { return Map.copyOf(problems.getOrDefault(uuid, Map.of())); }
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
                clearProfile(uuid);
                statistics.remove(uuid);
                savedSources.forEach(source -> source.invalidate(uuid));
            }
        }
    }

    private void clearProfile(UUID uuid) {
        playerTokens.put(uuid, ++nextToken);
        dataByPlayer.remove(uuid);
        lastRefreshByPlayer.remove(uuid);
        inFlight.remove(uuid);
        queries.remove(uuid);
        failures.remove(uuid);
        problems.remove(uuid);
        reasons.remove(uuid);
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
                base.effects(), base.attributes(), saved.statistics(), saved.flattenedStatistics(), Math.max(live.lastModified(), saved.lastModified()), true,
                live.selectedSlot() >= 0 ? live.selectedSlot() : base.selectedSlot(), live.absorption());
    }

    public long getLastRefreshAt(UUID uuid) {
        synchronized (lock) { return uuid == null ? 0L : lastRefreshByPlayer.getOrDefault(uuid, 0L); }
    }
}
