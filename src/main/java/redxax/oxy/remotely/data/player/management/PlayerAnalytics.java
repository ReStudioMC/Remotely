package redxax.oxy.remotely.data.player.management;

import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerEventRecord;
import redxax.oxy.remotely.data.flow.player.PlayerSessionRecord;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.managed.SessionEvent;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import redxax.oxy.remotely.data.player.ControllerPlayerHistory;
import redxax.oxy.remotely.data.player.PlayerEvents;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerStatistic;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class PlayerAnalytics implements AutoCloseable {
    private static final long REFRESH_INTERVAL = 30_000;
    private static final long HISTORY_PUBLICATION_INTERVAL = 500;
    private static final long RETENTION_WINDOW = Duration.ofDays(7).toMillis();

    public record Person(UUID id, String name, boolean online, long firstSeen, long lastSeen) {}
    public record Session(UUID player, String name, long start, long end, String source, String id, boolean partial) {
        public Session(UUID player, String name, long start, long end, String source, String id) { this(player, name, start, end, source, id, false); }
        public Session(UUID player, String name, long start, long end, String source) { this(player, name, start, end, source, source + ":" + player + ":" + start, false); }
    }
    public record Event(String id, UUID player, String name, long time, String type, String detail, String source, String title, String category) {
        public Event(String id, UUID player, String name, long time, String type, String detail, String source, String title) {
            this(id, player, name, time, type, detail, source, title, "");
        }
        public Event(String id, UUID player, String name, long time, String type, String detail, String source) {
            this(id, player, name, time, type, detail, source, "", "");
        }
    }
    public record Snapshot(List<Person> players, List<Session> sessions, List<Event> events, int loaded, int failed, long revision, long capturedAt, Statistics statistics, boolean partial) {
        public Snapshot(List<Person> players, List<Session> sessions, List<Event> events, int loaded, int failed, long revision, long capturedAt, Statistics statistics) {
            this(players, sessions, events, loaded, failed, revision, capturedAt, statistics, false);
        }
        public Snapshot(List<Person> players, List<Session> sessions, List<Event> events, int loaded, int failed, long revision, long capturedAt) {
            this(players, sessions, events, loaded, failed, revision, capturedAt, Statistics.empty(players.size()));
        }
    }
    public enum Unit { COUNT, TICKS, CENTIMETERS }
    public record StatRank(UUID player, String name, long value) {}
    public record Metric(String key, String title, String description, Unit unit, long total, List<StatRank> leaders) {
        public Metric { leaders = List.copyOf(leaders); }
    }
    public record Statistics(int total, int loaded, int failed, int stale, long capturedAt, List<Metric> metrics) {
        public Statistics { metrics = List.copyOf(metrics); }
        public boolean available() { return loaded > 0; }
        public boolean partial() { return loaded < total || stale > 0; }
        public static Statistics empty(int total) { return new Statistics(total, 0, 0, 0, 0, List.of()); }
    }
    public record DayDetails(long first, long last, int sessions, List<Rank> leaders) {
        public DayDetails { leaders = List.copyOf(leaders); }
    }
    public record Day(long start, int players, int joins, long playTime, int peak, DayDetails details) {}
    public record Rank(UUID player, String name, long playTime, int sessions, long lastSeen) {}
    public record TimeRank(UUID player, String name, long playTime) {}
    public record Report(int active, int newcomers, int returning, int sessions, long playTime, long average, long median, long longest, int peak,
                         int retained, int eligible, List<Day> days, List<Rank> ranks, List<Session> visits, List<Event> events, List<Long> hours,
                         List<List<TimeRank>> hourLeaders, List<List<TimeRank>> weekdayLeaders, long since, long until) {}

    private final IPlayerHistoryProvider history;
    private final Function<UUID, PlayerDossier> dossiers;
    private final Consumer<UUID> requestDossier;
    private final BooleanSupplier connected;
    private final BiFunction<Person, Boolean, Async<PlayerDataContribution>> statisticSource;
    private final Map<UUID, StatisticEntry> statisticEntries = new LinkedHashMap<>();
    private final Set<UUID> statisticFresh = new HashSet<>();
    private final Set<UUID> statisticFailures = new HashSet<>();
    private List<StatisticEntry> statisticStamp = List.of();
    private Statistics residentStatistics = Statistics.empty(0);
    private final Map<UUID, Long> remoteAttempts = BrowserSafeState.map();
    private final Map<UUID, Long> historyAttempts = new HashMap<>();
    private final Map<UUID, Long> statisticAttempts = new HashMap<>();
    private Snapshot snapshot = new Snapshot(List.of(), List.of(), List.of(), 0, 0, 0, 0);
    private final Map<UUID, History> loaded = new LinkedHashMap<>();
    private final Map<UUID, History> live = new LinkedHashMap<>();
    private final Map<UUID, Combined> combined = BrowserSafeState.map();
    private final Set<UUID> activityQueue = new HashSet<>();
    private final List<Consumer<Snapshot>> observers = BrowserSafeState.list();
    private boolean activityWorking;
    private boolean projectionRunning;
    private boolean projectionAgain;
    private final List<Runnable> projectionWaiters = new ArrayList<>();
    private Statistics activityStatistics = Statistics.empty(0);
    private boolean backfillPending;
    private List<UnifiedPlayer> backfillPlayers = List.of();
    private List<Person> roster = List.of();
    private Set<UUID> rosterIds = Set.of();
    private List<UnifiedPlayer> rosterSource;
    private final Set<UUID> failed = new HashSet<>();
    private volatile long generation;
    private long revision;
    private long historyPublishedAt;
    private volatile long lastRefresh;
    private boolean busy;
    private volatile boolean closed;
    private volatile boolean forceRemote;
    private Async<Snapshot> refresh;
    private final Map<ReportKey, Async<Report>> reports = new LinkedHashMap<>();
    private record ReportKey(long revision, UUID player, int days) {}
    private record History(Person person, List<Session> sessions, List<Event> events, boolean available) {}
    private record Publication(Snapshot value, Snapshot unchangedFrom) {}
    private record Combined(History stored, History live, History history) {}
    private record StatisticEntry(UUID player, String name, Map<String, Object> source, List<PlayerStatistic> flattened, long updatedAt, Map<String, Long> values) {}
    private record StatisticRead(StatisticEntry entry, boolean failed) {}

    public PlayerAnalytics(IPlayerHistoryProvider history, Function<UUID, PlayerDossier> dossiers, Consumer<UUID> requestDossier, BooleanSupplier connected) {
        this(history, dossiers, requestDossier, connected, null);
    }

    public PlayerAnalytics(IPlayerHistoryProvider history, Function<UUID, PlayerDossier> dossiers, Consumer<UUID> requestDossier, BooleanSupplier connected,
                           BiFunction<Person, Boolean, Async<PlayerDataContribution>> statisticSource) {
        this.history = history;
        this.dossiers = dossiers;
        this.requestDossier = requestDossier;
        this.connected = connected;
        this.statisticSource = statisticSource;
    }

    public Snapshot snapshot() { return snapshot; }
    public boolean busy() { return busy; }

    public AutoCloseable observe(Consumer<Snapshot> observer) {
        observers.add(observer);
        return () -> observers.remove(observer);
    }

    public void activityChanged(UUID player) {
        ScreenManager.getInstance().executeQuiet(() -> {
            if (closed || player == null) return;
            activityQueue.add(player);
            readActivity();
        });
    }

    public void backfillChanged(List<UnifiedPlayer> players) {
        ScreenManager.getInstance().executeQuiet(() -> {
            if (closed) return;
            backfillPlayers = List.copyOf(players);
            if (backfillPending) return;
            backfillPending = true;
            if (history != null) history.refresh();
            if (busy) refresh.whenComplete((value, failure) -> ScreenManager.getInstance().executeQuiet(this::readBackfill));
            else readBackfill();
        });
    }

    private void readBackfill() {
        if (closed) return;
        backfillPending = false;
        lastRefresh = 0;
        refresh(backfillPlayers, false);
    }

    private void readActivity() {
        if (closed || activityWorking || activityQueue.isEmpty()) return;
        activityWorking = true;
        long ticket = generation;
        Set<UUID> batch = new HashSet<>(activityQueue.stream().limit(64).toList());
        activityQueue.removeAll(batch);
        Map<UUID, Person> people = new LinkedHashMap<>();
        Map<UUID, History> previous = new LinkedHashMap<>();
        for (Person person : roster) if (batch.contains(person.id())) people.put(person.id(), person);
        for (UUID player : batch) if (live.containsKey(player)) previous.put(player, live.get(player));
        AsyncTools.supply(TaskSchedulers.current(), () -> {
            Map<UUID, History> values = new LinkedHashMap<>();
            for (UUID player : batch) {
                PlayerDossier dossier = dossiers.apply(player);
                if (dossier == null) continue;
                Person person = people.getOrDefault(player, new Person(player, dossier.getPlayerName(), dossier.isOnline(), dossier.getFirstSeenAt(), dossier.getLastSeenAt()));
                values.put(player, retainLive(previous.get(player), capture(person, List.of(), System.currentTimeMillis())));
            }
            return values;
        }).whenComplete((values, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (closed) return;
            if (ticket != generation) {
                activityWorking = false;
                activityQueue.addAll(batch);
                readActivity();
                return;
            }
            if (failure != null) {
                activityWorking = false;
                readActivity();
                return;
            }
            boolean changed = false;
            for (Map.Entry<UUID, History> entry : values.entrySet()) {
                if (entry.getValue().equals(live.get(entry.getKey()))) continue;
                live.put(entry.getKey(), entry.getValue());
                changed = true;
            }
            if (!changed) {
                activityWorking = false;
                readActivity();
                return;
            }
            publishActivity(() -> {
                activityWorking = false;
                readActivity();
            });
        }));
    }

    private static History retainLive(History previous, History value) {
        if (previous == null) return value;
        Map<String, Session> visits = new LinkedHashMap<>();
        previous.sessions().forEach(session -> visits.put(session.id(), session));
        value.sessions().forEach(session -> visits.merge(session.id(), session, (first, next) ->
                !first.partial() && next.partial() || first.partial() == next.partial() && first.end() > next.end() ? first : next));
        Map<String, Event> records = new LinkedHashMap<>();
        previous.events().forEach(event -> records.put(event.id(), event));
        value.events().forEach(event -> records.merge(event.id(), event, (first, next) -> hidden(next.detail()) && !hidden(first.detail()) ? first : next));
        List<Session> sessions = new ArrayList<>(visits.values());
        List<Event> events = new ArrayList<>(records.values());
        sessions.sort(Comparator.comparingLong(Session::start).reversed());
        events.sort(Comparator.comparingLong(Event::time).reversed());
        while (sessions.size() + events.size() > 10000) {
            if (!sessions.isEmpty() && (events.isEmpty() || sessions.getLast().start() <= events.getLast().time())) sessions.removeLast();
            else events.removeLast();
        }
        return new History(value.person(), List.copyOf(sessions), List.copyOf(events), value.available());
    }

    private void publishActivity(Runnable finished) {
        if (finished != null) projectionWaiters.add(finished);
        if (projectionRunning) { projectionAgain = true; return; }
        projectionRunning = true;
        projectActivity();
    }

    private void projectActivity() {
        List<Runnable> finished = List.copyOf(projectionWaiters);
        projectionWaiters.clear();
        long ticket = generation;
        long stamp = ++revision;
        long now = System.currentTimeMillis();
        Snapshot previous = snapshot;
        Map<UUID, History> stored = Map.copyOf(loaded);
        Map<UUID, History> changes = Map.copyOf(live);
        Map<UUID, Person> people = new LinkedHashMap<>();
        roster.forEach(person -> people.put(person.id(), person));
        changes.forEach((id, value) -> people.putIfAbsent(id, value.person()));
        Statistics statistics = activityStatistics;
        int failures = failed.size();
        List<Person> population = List.copyOf(people.values());
        boolean partial = incomplete(population);
        AsyncTools.supply(TaskSchedulers.current(), () -> collect(population, stored, changes, now, stamp, statistics, failures, partial, previous))
                .whenComplete((value, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                    if (!closed && ticket != generation) {
                        projectionWaiters.addAll(finished);
                        projectionAgain = false;
                        projectActivity();
                        return;
                    }
                    try {
                        if (!closed && failure == null) admit(value);
                    } finally {
                        projectionRunning = false;
                        finished.forEach(Runnable::run);
                        if (!closed && projectionAgain && !projectionRunning) {
                            projectionAgain = false;
                            projectionRunning = true;
                            projectActivity();
                        }
                    }
                }));
    }

    private void admit(Publication publication) {
        Snapshot value = publication.value();
        if (value.revision() < snapshot.revision()) return;
        if (snapshot == publication.unchangedFrom()) return;
        snapshot = value;
        reports.clear();
        for (Consumer<Snapshot> observer : List.copyOf(observers)) observer.accept(value);
    }

    public Async<Snapshot> refresh(List<UnifiedPlayer> players, boolean force) {
        return refresh(players, force, null);
    }

    public Async<Snapshot> refresh(List<UnifiedPlayer> players, boolean force, UUID priority) {
        if (closed) return Async.completed(snapshot);
        if (busy) return refresh;
        long now = System.currentTimeMillis();
        boolean recent = now - lastRefresh < REFRESH_INTERVAL;
        boolean needsPriority = priority != null && !loaded.containsKey(priority) && !failed.contains(priority);
        if (!force && recent && players == rosterSource && (!needsPriority || !rosterIds.contains(priority))) return Async.completed(snapshot);
        List<Person> people = players.stream().map(player -> new Person(player.getUuid(), player.getName() == null || player.getName().isBlank() ? player.getUuid().toString() : player.getName(), player.isOnline(), 0, player.getLastSeenValue())).toList();
        Set<UUID> retained = new HashSet<>();
        people.forEach(person -> retained.add(person.id()));
        rosterSource = players;
        roster = people;
        if (!force && recent && (!needsPriority || !retained.contains(priority)) && retained.equals(rosterIds)) return Async.completed(snapshot);
        rosterIds = retained;
        lastRefresh = now;
        historyPublishedAt = 0;
        forceRemote = force;
        if (force && history != null) history.refresh();
        busy = true;
        refresh = Async.pending();
        long ticket = ++generation;
        loaded.keySet().retainAll(retained);
        live.keySet().retainAll(retained);
        combined.keySet().retainAll(retained);
        failed.retainAll(retained);
        historyAttempts.keySet().retainAll(retained);
        statisticAttempts.keySet().retainAll(retained);
        remoteAttempts.keySet().retainAll(retained);
        statisticEntries.keySet().retainAll(retained);
        statisticFresh.clear();
        statisticFailures.clear();
        List<Async<Void>> work = new ArrayList<>();
        for (List<Person> lane : lanes(people, priority, historyAttempts)) work.add(load(lane, 0, ticket));
        if (statisticSource != null) for (List<Person> lane : lanes(people, priority, statisticAttempts)) work.add(loadStatistics(lane, 0, ticket));
        Async.allOf(work.toArray(Async[]::new)).whenComplete((ignored, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (closed || ticket != generation) return;
            if (failure != null) { busy = false; refresh.fail(failure); return; }
            long stamp = ++revision;
            long captured = System.currentTimeMillis();
            Snapshot previous = snapshot;
            Map<UUID, History> stored = Map.copyOf(loaded);
            Map<UUID, History> changes = Map.copyOf(live);
            int failures = failed.size();
            boolean partial = incomplete(people);
            AsyncTools.supply(TaskSchedulers.current(), () -> collect(people, stored, changes, captured, stamp, aggregateStatistics(people, captured), failures, partial, previous)).whenComplete((admitted, error) -> ScreenManager.getInstance().executeQuiet(() -> {
                if (closed || ticket != generation) return;
                busy = false;
                if (error != null) { refresh.fail(error); return; }
                activityStatistics = admitted.value().statistics();
                if (admitted.value().revision() < snapshot.revision()) publishActivity(null);
                else admit(admitted);
                refresh.complete(snapshot);
            }));
        }));
        return refresh;
    }

    private static List<List<Person>> lanes(List<Person> people, UUID priority, Map<UUID, Long> attempts) {
        List<List<Person>> lanes = new ArrayList<>();
        for (int index = 0; index < Math.min(4, people.size()); index++) lanes.add(new ArrayList<>());
        List<Person> queue = people.stream().sorted(Comparator.comparingLong(person ->
                person.id().equals(priority) ? Long.MIN_VALUE : attempts.getOrDefault(person.id(), 0L))).toList();
        for (int index = 0; index < queue.size(); index++) lanes.get(index % lanes.size()).add(queue.get(index));
        return lanes;
    }

    private Async<Void> load(List<Person> people, int index, long ticket) {
        if (closed || ticket != generation || index >= people.size() || System.currentTimeMillis() - lastRefresh > 45000) return Async.completed(null);
        Person person = people.get(index);
        Async<List<PlayerSession>> source;
        try {
            source = history == null ? Async.completed(List.of()) : AsyncTools.withTimeout(history.getSessions(person.id()), TaskSchedulers.current(), Duration.ofSeconds(6));
        } catch (Exception failure) {
            source = Async.failed(failure);
        }
        Async<Void> result = Async.pending();
        Async<History> visitWork = source.handle((value, failure) -> {
            List<PlayerSession> local = value == null ? List.of() : value;
            boolean complete = history instanceof ControllerPlayerHistory controller && controller.coverage(person.id()).complete();
            if (!forceRemote && failure == null && (complete || !connected.getAsBoolean())) {
                return AsyncTools.supply(TaskSchedulers.current(), () -> capture(person, local, System.currentTimeMillis()));
            }
            return remote(person.id()).thenCompose(dossier -> {
                if (failure != null && dossier == null) return Async.failed(new IllegalStateException("Player History Is Unavailable", failure));
                return AsyncTools.supply(TaskSchedulers.current(), () -> capture(person, local, System.currentTimeMillis()));
            });
        }).thenCompose(work -> work);
        visitWork.whenComplete((admitted, error) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (closed || ticket != generation) { result.complete(null); return; }
            historyAttempts.put(person.id(), ticket);
            if (error != null) failed.add(person.id());
            else {
                if (admitted != null) {
                    boolean changed = !Objects.equals(loaded.get(person.id()), admitted);
                    if (changed) loaded.put(person.id(), admitted);
                    boolean recovered = failed.remove(person.id());
                    long now = System.currentTimeMillis();
                    if ((changed || recovered) && now - historyPublishedAt >= HISTORY_PUBLICATION_INTERVAL) {
                        historyPublishedAt = now;
                        publishActivity(null);
                    }
                }
            }
            continueRead(result, () -> load(people, index + 1, ticket));
        }));
        return result;
    }

    private Async<Void> loadStatistics(List<Person> people, int index, long ticket) {
        if (closed || ticket != generation || index >= people.size() || System.currentTimeMillis() - lastRefresh > 45000) return Async.completed(null);
        Person person = people.get(index);
        Async<Void> result = Async.pending();
        readStatistics(person, statisticEntries.get(person.id())).whenComplete((statistics, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (closed || ticket != generation) { result.complete(null); return; }
            statisticAttempts.put(person.id(), ticket);
            if (failure != null || statistics.failed()) statisticFailures.add(person.id());
            else {
                statisticFresh.add(person.id());
                if (statistics.entry() == null) statisticEntries.remove(person.id());
                else statisticEntries.put(person.id(), statistics.entry());
            }
            continueRead(result, () -> loadStatistics(people, index + 1, ticket));
        }));
        return result;
    }

    private void continueRead(Async<Void> result, Supplier<Async<Void>> read) {
        AsyncTools.delay(TaskSchedulers.current(), Duration.ofMillis(1)).thenCompose(ignored -> read.get()).whenComplete((value, failure) -> {
            if (failure == null) result.complete(null); else result.fail(failure);
        });
    }

    private Async<StatisticRead> readStatistics(Person person, StatisticEntry previous) {
        if (statisticSource == null) return Async.completed(new StatisticRead(null, false));
        try {
            return AsyncTools.withTimeout(statisticSource.apply(person, forceRemote), TaskSchedulers.current(), Duration.ofSeconds(6))
                    .thenCompose(contribution -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                        StatisticEntry entry = statistics(person, contribution, previous);
                        return new StatisticRead(entry, previous != null && entry == null);
                    }))
                    .handle((value, failure) -> failure == null ? value : new StatisticRead(null, true));
        } catch (Exception failure) {
            return Async.completed(new StatisticRead(null, true));
        }
    }

    private static StatisticEntry statistics(Person person, PlayerDataContribution contribution, StatisticEntry previous) {
        if (contribution == null || contribution.data() == null || contribution.sections() == null || !contribution.sections().contains(PlayerSection.STATS)) return null;
        PlayerData data = contribution.data();
        if (previous != null && previous.source() == data.statistics() && previous.flattened() == data.flattenedStatistics() && previous.name().equals(person.name())) return previous;
        List<PlayerStatistic> statistics = data.flattenedStatistics();
        boolean recorded = data.statistics() != null && (data.statistics().get("stats") instanceof Map<?, ?> || data.statistics().keySet().stream().anyMatch(key -> key.startsWith("minecraft:")));
        Map<String, Long> values = new HashMap<>();
        if (statistics != null) for (PlayerStatistic statistic : statistics) {
            if (statistic == null || statistic.key() == null || statistic.value() < 0) continue;
            String key = statistic.key();
            if (key.startsWith("stats.")) key = key.substring(6);
            if (!key.startsWith("minecraft:")) continue;
            recorded = true;
            values.put(key, statistic.value());
        }
        if (!recorded) return null;
        return new StatisticEntry(person.id(), person.name(), data.statistics(), data.flattenedStatistics(), contribution.updatedAt(), Map.copyOf(values));
    }

    private Async<PlayerDossier> remote(UUID player) {
        PlayerDossier cached = dossiers.apply(player);
        if (!connected.getAsBoolean()) return Async.completed(cached);
        long now = System.currentTimeMillis();
        if (!forceRemote && now - remoteAttempts.getOrDefault(player, 0L) < 30000) return Async.completed(cached);
        remoteAttempts.put(player, now);
        try { requestDossier.accept(player); } catch (Exception failure) { return Async.completed(cached); }
        if (cached != null) return Async.completed(cached);
        Async<PlayerDossier> result = Async.pending();
        awaitDossier(player, now + 2000, result);
        return result;
    }

    private void awaitDossier(UUID player, long deadline, Async<PlayerDossier> result) {
        PlayerDossier value = dossiers.apply(player);
        if (closed || value != null || !connected.getAsBoolean() || System.currentTimeMillis() >= deadline) { result.complete(value); return; }
        TaskSchedulers.current().schedule(() -> awaitDossier(player, deadline, result), Duration.ofMillis(50));
    }

    private boolean incomplete(List<Person> people) {
        return history instanceof ControllerPlayerHistory controller && people.stream().anyMatch(person -> !controller.coverage(person.id()).complete());
    }

    private Publication collect(List<Person> people, Map<UUID, History> stored, Map<UUID, History> changes, long now, long stamp,
                                Statistics statistics, int failures, boolean partial, Snapshot previous) {
        List<Session> sessions = new ArrayList<>();
        List<Event> events = new ArrayList<>();
        List<Person> admitted = new ArrayList<>();
        int local = 0;
        for (Person person : people) {
            History entry = combine(person.id(), stored.get(person.id()), changes.get(person.id()));
            if (entry == null) { admitted.add(person); continue; }
            sessions.addAll(entry.sessions());
            events.addAll(entry.events());
            admitted.add(entry.person());
            if (entry.available()) local++;
        }
        sessions.sort(Comparator.comparingLong(Session::start).reversed());
        events.sort(Comparator.comparingLong(Event::time).reversed());
        Snapshot value = new Snapshot(List.copyOf(admitted), List.copyOf(sessions), List.copyOf(events), local, failures, stamp, now, statistics,
                partial || sessions.stream().anyMatch(Session::partial));
        return new Publication(value, sameContents(value, previous) ? previous : null);
    }

    private static boolean sameContents(Snapshot value, Snapshot previous) {
        long now = value.capturedAt();
        long then = previous.capturedAt();
        if (then <= 0 || now < then || value.loaded() != previous.loaded() || value.failed() != previous.failed()
                || value.partial() != previous.partial() || !value.statistics().equals(previous.statistics())) return false;
        ZoneId zone = ZoneId.systemDefault();
        if (!Instant.ofEpochMilli(now).atZone(zone).toLocalDate().equals(Instant.ofEpochMilli(then).atZone(zone).toLocalDate())) return false;
        return value.players().equals(previous.players()) && value.sessions().equals(previous.sessions()) && value.events().equals(previous.events())
                && value.players().stream().noneMatch(person -> person.firstSeen() > 0 && person.firstSeen() > then - RETENTION_WINDOW && person.firstSeen() <= now - RETENTION_WINDOW)
                && value.sessions().stream().noneMatch(session -> session.start() <= now && (session.start() > then || session.end() <= 0 || session.end() > then))
                && value.events().stream().noneMatch(event -> event.time() > then && event.time() <= now);
    }

    private History combine(UUID player, History stored, History change) {
        if (stored == null) return change;
        if (change == null) return stored;
        Combined resident = combined.get(player);
        if (resident != null && resident.stored() == stored && resident.live() == change) return resident.history();
        Map<String, Session> sessions = new LinkedHashMap<>();
        stored.sessions().forEach(session -> sessions.put(session.id(), session));
        for (Session session : change.sessions()) sessions.merge(session.id(), session, (first, next) ->
                !first.partial() && next.partial() || first.partial() == next.partial() && first.end() > next.end() ? first : next);
        Map<String, Event> events = new LinkedHashMap<>();
        stored.events().forEach(event -> events.put(event.id(), event));
        for (Event event : change.events()) events.merge(event.id(), event, (first, next) -> hidden(next.detail()) && !hidden(first.detail()) ? first : next);
        List<Session> visits = reconcileSessions(sessions.values());
        Person old = stored.person();
        Person current = change.person();
        long first = old.firstSeen() <= 0 ? current.firstSeen() : current.firstSeen() <= 0 ? old.firstSeen() : Math.min(old.firstSeen(), current.firstSeen());
        Person person = new Person(player, current.name(), current.online(), first, Math.max(old.lastSeen(), current.lastSeen()));
        History result = new History(person, visits, reconcileEvents(events.values(), visits), stored.available() || change.available());
        combined.put(player, new Combined(stored, change, result));
        return result;
    }

    private Statistics aggregateStatistics(List<Person> people, long now) {
        List<StatisticEntry> entries = new ArrayList<>();
        int stale = 0;
        for (Person person : people) {
            StatisticEntry entry = statisticEntries.get(person.id());
            if (entry == null) continue;
            entries.add(entry);
            if (!statisticFresh.contains(person.id())) stale++;
        }
        List<Metric> metrics;
        if (entries.equals(statisticStamp)) metrics = residentStatistics.metrics();
        else {
            metrics = entries.isEmpty() ? List.of() : List.of(
                    metric(entries, "play_time", "Play Time", "Lifetime Time Played", Unit.TICKS),
                    metric(entries, "mob_kills", "Mob Kills", "Mobs Killed Across Recorded Players", Unit.COUNT),
                    metric(entries, "player_kills", "Player Kills", "Player Kills Across Recorded Players", Unit.COUNT),
                    metric(entries, "deaths", "Deaths", "Deaths Across Recorded Players", Unit.COUNT),
                    metric(entries, "mined", "Blocks Mined", "Blocks Broken Across Recorded Players", Unit.COUNT),
                    metric(entries, "crafted", "Items Crafted", "Items Crafted Across Recorded Players", Unit.COUNT),
                    metric(entries, "distance", "Distance Travelled", "Travel Across All Recorded Movement Types", Unit.CENTIMETERS),
                    metric(entries, "jump", "Jumps", "Jumps Across Recorded Players", Unit.COUNT));
            statisticStamp = List.copyOf(entries);
        }
        long capturedAt = entries.isEmpty() ? 0 : entries.stream().mapToLong(StatisticEntry::updatedAt).filter(value -> value > 0).min().orElse(now);
        residentStatistics = new Statistics(people.size(), entries.size(), statisticFailures.size(), stale, capturedAt, metrics);
        return residentStatistics;
    }

    private static Metric metric(List<StatisticEntry> entries, String key, String title, String description, Unit unit) {
        long total = 0;
        List<StatRank> leaders = new ArrayList<>();
        for (StatisticEntry entry : entries) {
            long value = statisticValue(entry.values(), key);
            total = add(total, value);
            if (value > 0) leaders.add(new StatRank(entry.player(), entry.name(), value));
        }
        leaders.sort(Comparator.comparingLong(StatRank::value).reversed().thenComparing(StatRank::name).thenComparing(leader -> leader.player().toString()));
        return new Metric(key, title, description, unit, total, leaders.stream().limit(10).toList());
    }

    private static long statisticValue(Map<String, Long> values, String key) {
        if ("play_time".equals(key)) {
            Long time = values.get("minecraft:custom.minecraft:play_time");
            if (time == null) time = values.get("minecraft:custom.minecraft:play_one_minute");
            return time == null ? 0 : time;
        }
        if ("mined".equals(key) || "crafted".equals(key)) {
            String prefix = "minecraft:" + key + ".";
            long total = 0;
            for (Map.Entry<String, Long> value : values.entrySet()) if (value.getKey().startsWith(prefix)) total = add(total, value.getValue());
            return total;
        }
        if ("distance".equals(key)) {
            long total = 0;
            for (Map.Entry<String, Long> value : values.entrySet()) {
                if (value.getKey().startsWith("minecraft:custom.minecraft:") && value.getKey().endsWith("_one_cm")) total = add(total, value.getValue());
            }
            return total;
        }
        return values.getOrDefault("minecraft:custom.minecraft:" + key, 0L);
    }

    private static long add(long first, long second) { return second > Long.MAX_VALUE - first ? Long.MAX_VALUE : first + second; }

    private History capture(Person person, List<PlayerSession> local, long now) {
        if (person.name().equals(person.id().toString())) {
            for (PlayerSession session : local) {
                if (session != null && session.name != null && !session.name.isBlank()) {
                    person = new Person(person.id(), session.name, person.online(), person.firstSeen(), person.lastSeen());
                    break;
                }
            }
        }
        List<Session> sessions = new ArrayList<>();
        Map<String, Event> events = new LinkedHashMap<>();
        Map<String, Session> visits = new LinkedHashMap<>();
        long first = 0;
        long last = person.lastSeen();
        for (PlayerSession session : local) {
            if (session == null) continue;
            String source = session.source == null || session.source.isBlank() ? "Legacy Import" : session.source;
            String id = session.id == null || session.id.isBlank() ? source + ":" + person.id() + ":" + session.startTime : session.id;
            long start = session.exactJoin && session.startTime > 0 ? session.startTime : session.firstObservedAt;
            long end = session.exactEnd && session.endTime > 0 ? session.endTime : session.lastObservedAt;
            boolean partial = !session.exactJoin || !session.exactEnd || !"LEFT".equals(session.endReason);
            if (start > 0 && end > start) visits.put(id, new Session(person.id(), person.name(), start, end, source, id, partial));
            if (session.events != null) for (SessionEvent event : new ArrayList<>(session.events)) {
                if (event == null || event.timestamp <= 0) continue;
                String type = event.type == null || event.type.isBlank() ? "EVENT" : event.type;
                String eventSource = event.source == null || event.source.isBlank() ? source : event.source;
                String detail = event.details == null ? "" : event.details;
                if (type.equalsIgnoreCase("COMMAND")) detail = PlayerHistory.commandDetail(detail, true);
                String key = event.id == null || event.id.isBlank() ? eventSource + ":" + person.id() + "|" + event.timestamp + "|" + type + "|" + detail : event.id;
                events.put(key, new Event(key, person.id(), person.name(), event.timestamp, type, detail, eventSource,
                        event.title == null ? "" : event.title, event.category == null ? "" : event.category));
                if (first == 0 || event.timestamp < first) first = event.timestamp;
                last = Math.max(last, event.timestamp);
            }
        }
        PlayerDossier dossier = dossiers.apply(person.id());
        if (dossier != null) {
            List<PlayerSessionRecord> remote = new ArrayList<>(dossier.getSessions());
            if (dossier.getActiveSession() != null) remote.add(dossier.getActiveSession());
            for (PlayerSessionRecord session : remote) {
                if (session == null || session.getStartedAt() <= 0 || session.getSessionId() == null || session.getSessionId().isBlank()) continue;
                long end = session.getEndedAt();
                boolean open = end <= 0;
                if (open) end = Math.min(now, dossier.getLastSeenAt());
                if (end <= session.getStartedAt()) continue;
                String id = "resync:" + person.id() + ":" + session.getSessionId();
                visits.put(id, new Session(person.id(), person.name(), session.getStartedAt(), end, "ReSync", id,
                        open || Set.of("startupRecovery", "shutdown").contains(session.getSource())));
            }
            for (PlayerEventRecord event : dossier.getRecentEvents()) {
                if (event == null || event.getTimestamp() <= 0) continue;
                String key = "resync:" + person.id() + "|" + event.getEventId();
                String type = PlayerEvents.type(event);
                events.put(key, new Event(key, person.id(), person.name(), event.getTimestamp(), type, PlayerEvents.detail(event), "ReSync", PlayerEvents.title(event), event.getCategory()));
            }
            if (dossier.getFirstSeenAt() > 0 && (first == 0 || dossier.getFirstSeenAt() < first)) first = dossier.getFirstSeenAt();
            last = Math.max(last, dossier.getLastSeenAt());
        }
        for (Session session : reconcileSessions(visits.values())) {
            sessions.add(session);
            if (first <= 0 || session.start() < first) first = session.start();
            last = Math.max(last, session.end() > 0 ? session.end() : now);
        }
        Person admitted = new Person(person.id(), person.name(), person.online(), first, last);
        return new History(admitted, List.copyOf(sessions), reconcileEvents(events.values(), sessions), history != null || dossier != null);
    }

    private static String family(String source) {
        String value = source == null ? "" : source.toLowerCase(Locale.ROOT);
        return value.contains("resync") ? "resync" : value.contains("legacy") ? "legacy" : "controller";
    }

    private static int sourceOrder(String source) {
        return switch (family(source)) { case "resync" -> 0; case "controller" -> 1; default -> 2; };
    }

    private static List<Session> reconcileSessions(Collection<Session> values) {
        List<Session> ordered = values.stream().sorted(Comparator.comparing(Session::partial)
                .thenComparingInt(value -> sourceOrder(value.source())).thenComparingLong(Session::start).thenComparing(Session::id)).toList();
        TreeMap<Long, List<Session>> accepted = new TreeMap<>();
        for (Session session : ordered) {
            List<Session> candidates = new ArrayList<>();
            Map.Entry<Long, List<Session>> before = accepted.lowerEntry(session.start() - 2000);
            if (before != null) candidates.addAll(before.getValue());
            accepted.subMap(session.start() - 2000, true, session.end() + 2000, true).values().forEach(candidates::addAll);
            Session matched = candidates.stream().filter(existing -> !family(existing.source()).equals(family(session.source()))
                            && Math.abs(existing.start() - session.start()) <= 2000 && existing.end() > session.start() && session.end() > existing.start())
                    .min(Comparator.comparingLong(existing -> Math.abs(existing.start() - session.start()))).orElse(null);
            if (matched != null) {
                String id = sourceOrder(session.source()) < sourceOrder(matched.source()) ? session.id() : matched.id();
                long end = matched.partial() && session.partial() ? Math.max(matched.end(), session.end()) : matched.end();
                Session combined = new Session(matched.player(), matched.name(), matched.start(), end, matched.source(), id, matched.partial());
                List<Session> bucket = accepted.get(matched.start());
                bucket.set(bucket.indexOf(matched), combined);
                continue;
            }
            List<long[]> parts = new ArrayList<>();
            parts.add(new long[]{session.start(), session.end()});
            boolean clipped = false;
            for (Session existing : candidates) {
                if (family(existing.source()).equals(family(session.source()))) continue;
                List<long[]> remaining = new ArrayList<>();
                for (long[] part : parts) {
                    boolean near = session.partial() && family(session.source()).equals("controller") && family(existing.source()).equals("resync") && part[1] - part[0] <= 2000
                            && (Math.abs(part[0] - existing.start()) <= 2000 || Math.abs(part[1] - existing.end()) <= 2000);
                    if (near) { clipped = true; continue; }
                    if (part[1] <= existing.start() || part[0] >= existing.end()) { remaining.add(part); continue; }
                    clipped = true;
                    if (existing.start() - part[0] > 2000) remaining.add(new long[]{part[0], existing.start()});
                    if (part[1] - existing.end() > 2000) remaining.add(new long[]{existing.end(), part[1]});
                }
                parts = remaining;
                if (parts.isEmpty()) break;
            }
            for (long[] part : parts) {
                Session retained = clipped ? new Session(session.player(), session.name(), part[0], part[1], session.source(),
                        session.id() + ":segment:" + part[0], true) : session;
                accepted.computeIfAbsent(retained.start(), ignored -> new ArrayList<>()).add(retained);
            }
        }
        return accepted.values().stream().flatMap(List::stream).toList();
    }

    private record EventKey(String type, String detail) {}
    private record EventMatch(int index, Set<String> sources) {}

    private static List<Event> reconcileEvents(Collection<Event> values, List<Session> sessions) {
        TreeMap<Long, Boolean> joins = new TreeMap<>();
        TreeMap<Long, Boolean> leaves = new TreeMap<>();
        for (Session session : sessions) {
            if (!session.partial() || family(session.source()).equals("resync")) joins.put(session.start(), true);
            if (!session.partial()) leaves.put(session.end(), true);
        }
        Map<EventKey, TreeMap<Long, List<EventMatch>>> groups = new HashMap<>();
        List<Event> result = new ArrayList<>();
        List<Event> ordered = values.stream().sorted(Comparator.comparingInt((Event value) -> sourceOrder(value.source()))
                .thenComparingLong(Event::time).thenComparing(Event::id)).toList();
        for (Event event : ordered) {
            String type = switch (event.type()) { case "JOIN_OBSERVED" -> "JOIN"; case "LEAVE_OBSERVED", "QUIT" -> "LEAVE"; default -> event.type(); };
            TreeMap<Long, Boolean> boundary = type.equals("JOIN") ? joins : type.equals("LEAVE") ? leaves : null;
            if (boundary != null && !boundary.subMap(event.time() - 2000, true, event.time() + 2000, true).isEmpty()) continue;
            String detail = type.equals("JOIN") || type.equals("LEAVE") ? "" : event.detail().strip();
            String matchDetail = type.equals("COMMAND") ? detail.split("\\s+", 2)[0] : type.equals("CHAT") ? "" : detail;
            EventKey key = new EventKey(type, matchDetail);
            TreeMap<Long, List<EventMatch>> matches = groups.computeIfAbsent(key, ignored -> new TreeMap<>());
            EventMatch matched = null;
            long distance = Long.MAX_VALUE;
            for (List<EventMatch> bucket : matches.subMap(event.time() - 2000, true, event.time() + 2000, true).values()) {
                for (EventMatch candidate : bucket) {
                    if (candidate.sources().contains(family(event.source()))) continue;
                    Event existing = result.get(candidate.index());
                    if (!sameDetail(type, detail, existing.detail().strip())) continue;
                    long delta = Math.abs(existing.time() - event.time());
                    if (delta < distance) { distance = delta; matched = candidate; }
                }
            }
            if (matched != null) {
                matched.sources().add(family(event.source()));
                Event winner = result.get(matched.index());
                if (hidden(winner.detail()) && !hidden(detail) || type.equals("CHAT") && detail.length() > winner.detail().length() && detail.startsWith(winner.detail())) {
                    result.set(matched.index(), new Event(winner.id(), winner.player(), winner.name(), winner.time(), winner.type(), detail,
                            winner.source() + " · " + event.source(), winner.title(), winner.category()));
                }
                continue;
            }
            Event normalized = type.equals(event.type()) ? event : new Event(event.id(), event.player(), event.name(), event.time(), type, event.detail(), event.source(), event.title(), event.category());
            result.add(normalized);
            matches.computeIfAbsent(event.time(), ignored -> new ArrayList<>()).add(new EventMatch(result.size() - 1, new HashSet<>(Set.of(family(event.source())))));
        }
        return List.copyOf(result);
    }

    private static boolean hidden(String detail) {
        return detail.contains("[Arguments Hidden]") || detail.contains("[redacted]") || detail.startsWith("Chat Text Was Not Captured");
    }

    private static boolean sameDetail(String type, String first, String second) {
        if (type.equals("JOIN") || type.equals("LEAVE") || first.equals(second)) return true;
        if (type.equals("COMMAND")) return hidden(first) || hidden(second);
        if (!type.equals("CHAT")) return false;
        if (first.length() == 512 && second.startsWith(first) || second.length() == 512 && first.startsWith(second)) return true;
        String missing = hidden(first) ? first : hidden(second) ? second : "";
        String text = hidden(first) ? second : first;
        String prefix = "Chat Text Was Not Captured · ";
        if (!missing.startsWith(prefix) || !missing.endsWith(" Characters")) return false;
        try { return Integer.parseInt(missing.substring(prefix.length(), missing.length() - " Characters".length())) == text.length(); }
        catch (NumberFormatException ignored) { return false; }
    }

    public Async<Report> report(UUID player, int days) {
        return report(snapshot, player, days);
    }

    public Async<Report> report(Snapshot captured, UUID player, int days) {
        ReportKey key = new ReportKey(captured.revision(), player, days);
        Async<Report> resident = reports.get(key);
        if (resident != null && (!resident.isDone() || resident.failure() == null)) return resident;
        Async<Report> work = AsyncTools.supply(TaskSchedulers.current(), () -> analyze(captured, player, days));
        if (captured == snapshot) reports.put(key, work);
        return work;
    }

    private record DayWindow(long start, long end, List<Session> visits) {}

    public static Report analyze(Snapshot snapshot, UUID player, int days) {
        long now = snapshot.capturedAt() > 0 ? snapshot.capturedAt() : System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        long today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli();
        long firstSession = Long.MAX_VALUE;
        Map<UUID, Long> latestStart = new HashMap<>();
        for (Session session : snapshot.sessions()) {
            if (player != null && !player.equals(session.player())) continue;
            firstSession = Math.min(firstSession, session.start());
            if (session.start() <= now) latestStart.merge(session.player(), session.start(), Math::max);
        }
        if (firstSession == Long.MAX_VALUE) firstSession = today;
        long firstEvent = snapshot.events().stream().filter(event -> player == null || player.equals(event.player())).mapToLong(Event::time).min().orElse(today);
        long firstRecord = Math.min(firstSession, firstEvent);
        long since = days == 0 ? Math.min(firstRecord, today) : Instant.ofEpochMilli(today).atZone(zone).minusDays(days - 1L).toInstant().toEpochMilli();
        List<Session> selected = snapshot.sessions().stream().filter(session -> player == null || player.equals(session.player()))
                .filter(session -> session.start() <= now && end(session, now) > since).toList();
        Set<UUID> active = new HashSet<>();
        Map<UUID, Long> times = new HashMap<>();
        Map<UUID, Integer> counts = new HashMap<>();
        Map<UUID, Long> lasts = new HashMap<>();
        List<Long> durations = new ArrayList<>();
        long[] hours = new long[168];
        Map<UUID, String> names = new HashMap<>();
        List<Map<UUID, Long>> periods = new ArrayList<>();
        for (int index = 0; index < 31; index++) periods.add(new HashMap<>());
        for (Session session : selected) {
            long start = Math.max(since, session.start());
            long end = end(session, now);
            if (end <= start) continue;
            long duration = end - start;
            names.put(session.player(), session.name());
            durations.add(duration);
            active.add(session.player());
            times.merge(session.player(), duration, Long::sum);
            counts.merge(session.player(), 1, Integer::sum);
            lasts.merge(session.player(), end, Math::max);
            long cursor = start;
            while (cursor < end) {
                ZonedDateTime hour = Instant.ofEpochMilli(cursor).atZone(zone);
                long next = Math.min(end, hour.withMinute(0).withSecond(0).withNano(0).plusHours(1).toInstant().toEpochMilli());
                if (next <= cursor) break;
                int weekday = hour.getDayOfWeek().getValue() - 1;
                hours[weekday * 24 + hour.getHour()] += next - cursor;
                periods.get(hour.getHour()).merge(session.player(), next - cursor, Long::sum);
                periods.get(24 + weekday).merge(session.player(), next - cursor, Long::sum);
                cursor = next;
            }
        }
        long dailyStart = Math.max(since, Instant.ofEpochMilli(today).atZone(zone).minusDays(89).toInstant().toEpochMilli());
        ZonedDateTime cursor = Instant.ofEpochMilli(dailyStart).atZone(zone).toLocalDate().atStartOfDay(zone);
        Map<Long, Integer> dayPositions = new HashMap<>();
        List<DayWindow> windows = new ArrayList<>();
        while (cursor.toInstant().toEpochMilli() <= today) {
            long start = cursor.toInstant().toEpochMilli();
            dayPositions.put(cursor.toLocalDate().toEpochDay(), windows.size());
            cursor = cursor.plusDays(1);
            windows.add(new DayWindow(start, Math.min(now, cursor.toInstant().toEpochMilli()), new ArrayList<>()));
        }
        for (Session session : selected) {
            long end = end(session, now);
            long day = Instant.ofEpochMilli(session.start()).atZone(zone).toLocalDate().toEpochDay();
            for (int index = dayPositions.getOrDefault(day, 0); index < windows.size(); index++) {
                DayWindow window = windows.get(index);
                if (window.start() >= end) break;
                if (session.start() < window.end()) window.visits().add(session);
            }
        }
        List<Day> daily = new ArrayList<>(windows.size());
        for (DayWindow window : windows) {
            long start = window.start();
            long finish = window.end();
            List<Session> visits = window.visits();
            int users = (int) visits.stream().map(Session::player).distinct().count();
            int joins = (int) visits.stream().filter(session -> session.start() >= start).count();
            long time = visits.stream().mapToLong(session -> Math.max(0L, Math.min(end(session, now), finish) - Math.max(start, session.start()))).sum();
            Map<UUID, Rank> leaders = new HashMap<>();
            long first = Long.MAX_VALUE;
            long last = 0;
            for (Session visit : visits) {
                long began = Math.max(start, visit.start());
                long ended = Math.min(finish, end(visit, now));
                first = Math.min(first, began);
                last = Math.max(last, ended);
                Rank previous = leaders.get(visit.player());
                leaders.put(visit.player(), new Rank(visit.player(), visit.name(), ended - began + (previous == null ? 0 : previous.playTime()),
                        1 + (previous == null ? 0 : previous.sessions()), Math.max(ended, previous == null ? 0 : previous.lastSeen())));
            }
            List<Rank> top = leaders.values().stream().sorted(Comparator.comparingLong(Rank::playTime).reversed().thenComparing(Rank::name)).limit(3).toList();
            daily.add(new Day(start, users, joins, time, peak(visits, start, finish), new DayDetails(first == Long.MAX_VALUE ? 0 : first, last, visits.size(), top)));
        }
        int newcomers = 0;
        int eligible = 0;
        int retained = 0;
        for (Person person : snapshot.players()) {
            if (player != null && !player.equals(person.id())) continue;
            if (active.contains(person.id()) && person.firstSeen() >= since) newcomers++;
            if (person.firstSeen() >= since && person.firstSeen() > 0 && person.firstSeen() <= now - RETENTION_WINDOW) {
                eligible++;
                if (latestStart.getOrDefault(person.id(), 0L) >= person.firstSeen() + RETENTION_WINDOW) retained++;
            }
        }
        durations.sort(Long::compare);
        long total = durations.stream().mapToLong(Long::longValue).sum();
        long median = durations.isEmpty() ? 0L : durations.size() % 2 == 1 ? durations.get(durations.size() / 2) : durations.get(durations.size() / 2 - 1) + (durations.get(durations.size() / 2) - durations.get(durations.size() / 2 - 1)) / 2;
        List<Rank> ranks = snapshot.players().stream().filter(person -> active.contains(person.id()))
                .map(person -> new Rank(person.id(), person.name(), times.getOrDefault(person.id(), 0L), counts.getOrDefault(person.id(), 0), lasts.getOrDefault(person.id(), 0L)))
                .sorted(Comparator.comparingLong(Rank::playTime).reversed()).toList();
        List<Event> events = snapshot.events().stream().filter(event -> (player == null || player.equals(event.player())) && event.time() >= since && event.time() <= now).toList();
        List<List<TimeRank>> leaders = periods.stream().map(period -> period.entrySet().stream()
                .map(entry -> new TimeRank(entry.getKey(), names.get(entry.getKey()), entry.getValue()))
                .sorted(Comparator.comparingLong(TimeRank::playTime).reversed().thenComparing(TimeRank::name).thenComparing(TimeRank::player))
                .limit(3).toList()).toList();
        return new Report(active.size(), newcomers, active.size() - newcomers, selected.size(), total, durations.isEmpty() ? 0L : total / durations.size(), median,
                durations.isEmpty() ? 0L : durations.getLast(), peak(selected, since, now), retained, eligible, List.copyOf(daily), ranks, selected, events,
                Arrays.stream(hours).boxed().toList(), List.copyOf(leaders.subList(0, 24)), List.copyOf(leaders.subList(24, 31)), since, now);
    }

    private static long end(Session session, long now) { return session.end() <= 0 ? now : Math.min(now, session.end()); }

    private static int peak(List<Session> sessions, long since, long until) {
        record Edge(long time, int delta) {}
        List<Edge> edges = new ArrayList<>();
        for (Session session : sessions) {
            long start = Math.max(since, session.start());
            long end = Math.min(until, end(session, until));
            if (end > start) { edges.add(new Edge(start, 1)); edges.add(new Edge(end, -1)); }
        }
        edges.sort(Comparator.comparingLong(Edge::time).thenComparingInt(Edge::delta));
        int current = 0;
        int peak = 0;
        for (Edge edge : edges) { current += edge.delta(); peak = Math.max(peak, current); }
        return peak;
    }

    public void invalidateStatistics() {
        ScreenManager.getInstance().execute(() -> {
            if (closed) return;
            generation++;
            statisticEntries.clear();
            statisticFresh.clear();
            statisticFailures.clear();
            statisticStamp = List.of();
            residentStatistics = Statistics.empty(snapshot.players().size());
            activityStatistics = residentStatistics;
            snapshot = new Snapshot(snapshot.players(), snapshot.sessions(), snapshot.events(), snapshot.loaded(), snapshot.failed(), ++revision, snapshot.capturedAt(), residentStatistics, snapshot.partial());
            reports.clear();
            lastRefresh = 0L;
            if (refresh != null && busy) refresh.complete(snapshot);
            busy = false;
        });
    }

    @Override public void close() {
        closed = true;
        generation++;
        if (refresh != null && busy) refresh.complete(snapshot);
        busy = false;
        observers.clear();
        activityQueue.clear();
        projectionWaiters.clear();
        live.clear();
        combined.clear();
    }
}
