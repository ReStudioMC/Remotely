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
import restudio.rebase.backend.player.PlayerStatistics;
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
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

public final class PlayerAnalytics implements AutoCloseable {
    public static final int DEFAULT_DAYS = 30;
    private static final long REFRESH_INTERVAL = 30_000;
    private static final int READ_CONCURRENCY = 4;
    private static final int MAX_ADMISSION = 64;
    private static final long RETENTION_WINDOW = Duration.ofDays(7).toMillis();
    private static final long HOUR = 3_600_000L;
    private static final long UTC_DAY = 24 * HOUR;
    private static final Comparator<Session> SESSION_ORDER = Comparator.comparingLong(Session::start).reversed();
    private static final Comparator<Event> EVENT_ORDER = Comparator.comparingLong(Event::time).reversed();
    private static final List<String> STATISTIC_KEYS = List.of("play_time", "mob_kills", "player_kills", "deaths", "mined", "crafted", "distance", "jump");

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
    public record Snapshot(List<Person> players, List<Session> sessions, List<Event> events, int loaded, int failed, long revision, long capturedAt,
                           Statistics statistics, boolean partial, ActivityIndex activity) {
        public Snapshot(List<Person> players, List<Session> sessions, List<Event> events, int loaded, int failed, long revision, long capturedAt, Statistics statistics, boolean partial) {
            this(List.copyOf(players), List.copyOf(sessions), List.copyOf(events), loaded, failed, revision, capturedAt, statistics, partial, ActivityIndex.of(sessions, events));
        }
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
    private final Function<List<UUID>, Async<PlayerStatistics.Snapshot>> statisticBatch;
    private final int statisticBatchSize;
    private final Map<UUID, StatisticEntry> statisticEntries = new LinkedHashMap<>();
    private final Set<UUID> statisticFresh = new HashSet<>();
    private final Set<UUID> statisticFailures = new HashSet<>();
    private StatisticsProjection statisticsProjection = new StatisticsProjection(List.of(), Statistics.empty(0));
    private final Map<UUID, Long> remoteAttempts = new HashMap<>();
    private final Set<UUID> dossierQueue = new LinkedHashSet<>();
    private final Set<UUID> dossierPending = new HashSet<>();
    private Snapshot snapshot = new Snapshot(List.of(), List.of(), List.of(), 0, 0, 0, 0);
    private Snapshot overviewHistory;
    private Snapshot playerHistory;
    private boolean overviewChecked;
    private Set<UUID> historyChecked = Set.of();
    private Set<UUID> projectedPlayers = Set.of();
    private List<UnifiedPlayer> pendingOverview;
    private final Map<UUID, History> loaded = new LinkedHashMap<>();
    private final Map<UUID, HistoryStamp> historyStamps = new HashMap<>();
    private final Map<UUID, History> live = new LinkedHashMap<>();
    private final Map<UUID, Combined> combined = BrowserSafeState.map();
    private final Set<UUID> activityQueue = new HashSet<>();
    private final List<Consumer<Snapshot>> observers = BrowserSafeState.list();
    private boolean activityWorking;
    private boolean projectionRunning;
    private boolean projectionAgain;
    private final List<Consumer<Throwable>> projectionWaiters = new ArrayList<>();
    private boolean backfillPending;
    private List<UnifiedPlayer> backfillPlayers = List.of();
    private List<Person> roster = List.of();
    private Set<UUID> rosterIds = Set.of();
    private List<UnifiedPlayer> rosterSource;
    private final Set<UUID> failed = new HashSet<>();
    private volatile long generation;
    private long revision;
    private volatile long lastRefresh;
    private final Map<UUID, Long> playerRefreshes = new HashMap<>();
    private UUID focusPlayer;
    private boolean busy;
    private volatile boolean closed;
    private Async<Snapshot> refresh;
    private final Map<ReportKey, ReportWork> reports = new LinkedHashMap<>();
    private record ReportKey(UUID player, int days, ZoneId zone) {}
    private record ReportWork(Snapshot snapshot, Async<Report> work) {}
    private record History(Person person, List<Session> sessions, List<Event> events, boolean available) {}
    private record ActivityIndex(Map<UUID, History> players, boolean ordered, long[] lastEnd, long latestSession, long latestEvent, boolean partial) {
        private static ActivityIndex of(List<Session> sessions, List<Event> events) {
            Map<UUID, List<Session>> visits = new HashMap<>();
            Map<UUID, List<Event>> records = new HashMap<>();
            sessions.forEach(session -> visits.computeIfAbsent(session.player(), ignored -> new ArrayList<>()).add(session));
            events.forEach(event -> records.computeIfAbsent(event.player(), ignored -> new ArrayList<>()).add(event));
            Map<UUID, History> players = new HashMap<>();
            visits.forEach((id, values) -> {
                List<Event> history = records.remove(id);
                players.put(id, new History(null, List.copyOf(values), history == null ? List.of() : List.copyOf(history), true));
            });
            records.forEach((id, values) -> players.put(id, new History(null, List.of(), List.copyOf(values), true)));
            boolean ordered = true;
            for (int i = 1; i < sessions.size() && ordered; i++) ordered = sessions.get(i - 1).start() >= sessions.get(i).start();
            for (int i = 1; i < events.size() && ordered; i++) ordered = events.get(i - 1).time() >= events.get(i).time();
            return create(players, sessions, events, ordered);
        }

        private static ActivityIndex create(Map<UUID, History> players, List<Session> sessions, List<Event> events, boolean ordered) {
            long[] lastEnd = ordered ? new long[sessions.size()] : new long[0];
            long latestSession = 0;
            boolean partial = false;
            for (int i = sessions.size() - 1; i >= 0; i--) {
                Session session = sessions.get(i);
                long end = session.end() <= 0 ? Long.MAX_VALUE : session.end();
                latestSession = Math.max(latestSession, Math.max(session.start(), end));
                if (ordered) lastEnd[i] = latestSession;
                partial |= session.partial();
            }
            long latestEvent = events.isEmpty() ? 0 : ordered ? events.getFirst().time() : events.stream().mapToLong(Event::time).max().orElse(0);
            return new ActivityIndex(Map.copyOf(players), ordered, lastEnd, latestSession, latestEvent, partial);
        }
    }
    private record HistoryStamp(Object stamp, Person person, PlayerDossier dossier) {}
    private record HistoryRead(History history, HistoryStamp stamp, boolean fetchDossier) {}
    private record HistoryLoad(boolean force, UUID priority, IPlayerHistoryProvider.AnalyticsReader reader) {}
    private record Read<T>(Person person, T value, Throwable failure) {}
    private record Combined(History stored, History live, History history) {}
    private record StatisticEntry(UUID player, String name, Map<String, Object> source, List<PlayerStatistic> flattened,
                                  long updatedAt, Map<String, Long> values, String revision) {}
    private record StatisticRead(StatisticEntry entry, boolean failed) {}
    private record StatisticsProjection(List<StatisticEntry> entries, Statistics value) {}

    public PlayerAnalytics(IPlayerHistoryProvider history, Function<UUID, PlayerDossier> dossiers, Consumer<UUID> requestDossier, BooleanSupplier connected) {
        this(history, dossiers, requestDossier, connected, null);
    }

    public PlayerAnalytics(IPlayerHistoryProvider history, Function<UUID, PlayerDossier> dossiers, Consumer<UUID> requestDossier, BooleanSupplier connected,
                           BiFunction<Person, Boolean, Async<PlayerDataContribution>> statisticSource) {
        this(history, dossiers, requestDossier, connected, statisticSource, null);
    }

    public PlayerAnalytics(IPlayerHistoryProvider history, Function<UUID, PlayerDossier> dossiers, Consumer<UUID> requestDossier, BooleanSupplier connected,
                           BiFunction<Person, Boolean, Async<PlayerDataContribution>> statisticSource,
                           Function<List<UUID>, Async<PlayerStatistics.Snapshot>> statisticBatch) {
        this(history, dossiers, requestDossier, connected, statisticSource, statisticBatch, PlayerStatistics.LIMIT);
    }

    public PlayerAnalytics(IPlayerHistoryProvider history, Function<UUID, PlayerDossier> dossiers, Consumer<UUID> requestDossier, BooleanSupplier connected,
                           BiFunction<Person, Boolean, Async<PlayerDataContribution>> statisticSource,
                           Function<List<UUID>, Async<PlayerStatistics.Snapshot>> statisticBatch, int statisticBatchSize) {
        this.statisticBatchSize = Math.max(1, Math.min(statisticBatchSize, PlayerStatistics.LIMIT));
        this.history = history;
        this.dossiers = dossiers;
        this.requestDossier = requestDossier;
        this.connected = connected;
        this.statisticSource = statisticSource;
        this.statisticBatch = statisticBatch;
    }

    public Snapshot snapshot() { return snapshot; }
    public boolean busy() { return busy; }

    public Snapshot historySnapshot(UUID player) {
        return player == null ? overviewHistory : projectedPlayers.contains(player) ? playerHistory : null;
    }

    public void prewarmOverview(List<UnifiedPlayer> players) {
        if (closed || overviewHistory != null && players == rosterSource) return;
        if (busy) {
            if (focusPlayer != null || players != rosterSource) pendingOverview = players;
            return;
        }
        refresh(players, false);
    }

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
            if (history != null) history.refreshArchive();
            if (!busy) readBackfill();
        });
    }

    private void readBackfill() {
        if (closed || busy || !backfillPending) return;
        backfillPending = false;
        if (focusPlayer == null) lastRefresh = 0;
        else playerRefreshes.remove(focusPlayer);
        refresh(backfillPlayers, false, focusPlayer);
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
                values.put(player, retainLive(previous.get(player), capture(person, List.of(), dossier, System.currentTimeMillis())));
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
                changed |= failed.remove(entry.getKey());
                if (entry.getValue().equals(live.get(entry.getKey()))) continue;
                live.put(entry.getKey(), entry.getValue());
                changed = true;
            }
            if (!changed) {
                activityWorking = false;
                readActivity();
                return;
            }
            publishActivity(error -> {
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
        sessions.sort(SESSION_ORDER);
        events.sort(EVENT_ORDER);
        while (sessions.size() + events.size() > 10000) {
            if (!sessions.isEmpty() && (events.isEmpty() || sessions.getLast().start() <= events.getLast().time())) sessions.removeLast();
            else events.removeLast();
        }
        return new History(value.person(), List.copyOf(sessions), List.copyOf(events), value.available());
    }

    private void publishActivity(Consumer<Throwable> finished) {
        if (finished != null) projectionWaiters.add(finished);
        if (projectionRunning) { projectionAgain = true; return; }
        projectionRunning = true;
        projectActivity();
    }

    private void projectActivity() {
        List<Consumer<Throwable>> finished = List.copyOf(projectionWaiters);
        projectionWaiters.clear();
        long ticket = generation;
        long now = System.currentTimeMillis();
        Snapshot previous = snapshot;
        Map<UUID, History> stored = Map.copyOf(loaded);
        Map<UUID, History> changes = Map.copyOf(live);
        Map<UUID, Person> people = new LinkedHashMap<>();
        roster.forEach(person -> people.put(person.id(), person));
        changes.forEach((id, value) -> people.putIfAbsent(id, value.person()));
        int failures = failed.size();
        List<Person> population = List.copyOf(people.values());
        Set<UUID> checked = historyChecked;
        boolean overview = overviewChecked && checked.containsAll(rosterIds);
        AsyncTools.supply(TaskSchedulers.current(), () -> collect(population, stored, changes, now, failures, previous))
                .whenComplete((value, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                    if (!closed && ticket != generation) {
                        projectionWaiters.addAll(finished);
                        projectionAgain = false;
                        projectActivity();
                        return;
                    }
                    try {
                        if (!closed && failure == null) admit(value, checked, overview);
                    } finally {
                        projectionRunning = false;
                        finished.forEach(waiter -> waiter.accept(failure));
                        if (!closed && projectionAgain && !projectionRunning) {
                            projectionAgain = false;
                            projectionRunning = true;
                            projectActivity();
                        }
                    }
                }));
    }

    private void admit(Snapshot value, Set<UUID> checked, boolean overview) {
        boolean changed = value != null;
        if (changed) {
            snapshot = new Snapshot(value.players(), value.sessions(), value.events(), value.loaded(), value.failed(), ++revision,
                    value.capturedAt(), statisticsProjection.value(), value.partial(), value.activity());
        }
        boolean playerChanged = changed || !projectedPlayers.equals(checked);
        if (changed || playerHistory == null) playerHistory = snapshot;
        if (playerChanged) projectedPlayers = checked;
        boolean overviewChanged = overview && overviewHistory != playerHistory;
        if (overviewChanged) overviewHistory = playerHistory;
        if (playerChanged || overviewChanged) {
            reports.entrySet().removeIf(entry -> entry.getValue().snapshot() != historySnapshot(entry.getKey().player()));
            if (overviewChanged) report(overviewHistory, null, DEFAULT_DAYS);
            notifySnapshot();
        }
    }

    private void notifySnapshot() {
        for (Consumer<Snapshot> observer : List.copyOf(observers)) observer.accept(snapshot);
    }

    public Async<Snapshot> refresh(List<UnifiedPlayer> players, boolean force) {
        return refresh(players, force, null);
    }

    public Async<Snapshot> refresh(List<UnifiedPlayer> players, boolean force, UUID player) {
        if (closed) return Async.completed(snapshot);
        boolean scopeChanged = !Objects.equals(focusPlayer, player);
        if (busy && (!scopeChanged || focusPlayer == null && !force)) return refresh;
        focusPlayer = player;
        if (busy) {
            generation++;
            busy = false;
            refresh.complete(snapshot);
        }
        long now = System.currentTimeMillis();
        long checkedAt = player == null ? lastRefresh : Math.max(lastRefresh, playerRefreshes.getOrDefault(player, 0L));
        boolean recent = historySnapshot(player) != null && now - checkedAt < REFRESH_INTERVAL;
        if (!force && recent && players == rosterSource) {
            if (backfillPending) ScreenManager.getInstance().executeQuiet(this::readBackfill);
            return Async.completed(snapshot);
        }
        List<Person> people = players.stream().map(value -> new Person(value.getUuid(), value.getName() == null || value.getName().isBlank()
                ? value.getUuid().toString() : value.getName(), value.isOnline(), 0, value.getLastSeenValue())).toList();
        Set<UUID> retained = new HashSet<>();
        people.forEach(person -> retained.add(person.id()));
        rosterSource = players;
        roster = people;
        if (!force && recent && retained.equals(rosterIds)) {
            if (backfillPending) ScreenManager.getInstance().executeQuiet(this::readBackfill);
            return Async.completed(snapshot);
        }
        rosterIds = retained;
        if (!retained.containsAll(historyChecked)) {
            Set<UUID> checked = new HashSet<>(historyChecked);
            checked.retainAll(retained);
            historyChecked = Set.copyOf(checked);
        }
        if (force && history != null) history.refresh();
        busy = true;
        refresh = Async.pending();
        long ticket = ++generation;
        loaded.keySet().retainAll(retained);
        historyStamps.keySet().retainAll(retained);
        live.keySet().retainAll(retained);
        combined.keySet().retainAll(retained);
        failed.retainAll(retained);
        dossierQueue.retainAll(retained);
        remoteAttempts.keySet().retainAll(retained);
        statisticEntries.keySet().retainAll(retained);
        playerRefreshes.keySet().retainAll(retained);

        List<Person> requested = player == null ? people : people.stream().filter(person -> player.equals(person.id())).toList();
        IPlayerHistoryProvider.AnalyticsReader reader = history == null ? null : history.analyticsReader(requested.size());
        HistoryLoad historyLoad = new HistoryLoad(force, player, reader);
        Map<UUID, History> previous = Map.copyOf(loaded);
        Map<UUID, HistoryStamp> stamps = Map.copyOf(historyStamps);
        List<Read<HistoryRead>> historyReads = new ArrayList<>(requested.size());
        Async<Void> historyWork = Async.pending();
        readAll(requested, ticket, person -> readHistory(person, previous.get(person.id()), stamps.get(person.id()), historyLoad),
                historyReads::addAll).whenComplete((ignored, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (closed || ticket != generation) { historyWork.complete(null); return; }
            if (failure != null) { historyWork.fail(failure); return; }
            admitHistory(historyReads, historyLoad);
            Set<UUID> checked = new HashSet<>(historyChecked);
            requested.forEach(person -> checked.add(person.id()));
            historyChecked = Set.copyOf(checked);
            if (player == null) overviewChecked = true;
            publishActivity(error -> {
                if (error == null) historyWork.complete(null);
                else historyWork.fail(error);
            });
        }));
        Async<Void> statisticWork = player == null ? refreshStatistics(people, ticket, force) : Async.completed(null);
        Async.allOf(historyWork, statisticWork).whenComplete((ignored, failure) ->
                ScreenManager.getInstance().executeQuiet(() -> finishRefresh(ticket, player, failure)));
        return refresh;
    }

    private void finishRefresh(long ticket, UUID player, Throwable failure) {
        if (closed || ticket != generation) return;
        busy = false;
        long checkedAt = System.currentTimeMillis();
        if (player == null) lastRefresh = checkedAt;
        else playerRefreshes.put(player, checkedAt);
        List<UnifiedPlayer> overview = pendingOverview;
        pendingOverview = null;
        if (failure == null) refresh.complete(snapshot);
        else refresh.fail(failure);
        if (backfillPending) ScreenManager.getInstance().executeQuiet(this::readBackfill);
        if (overview != null) prewarmOverview(overview);
    }

    private <T> Async<Void> readAll(List<Person> people, long ticket, Function<Person, Async<T>> read, Consumer<List<Read<T>>> admission) {
        if (people.isEmpty()) return Async.completed(null);
        List<Person> queue = people.stream().sorted(Comparator.comparing(Person::online).reversed()).toList();
        int lanes = Math.min(READ_CONCURRENCY, queue.size());
        ReadPass<T> pass = new ReadPass<>(ticket, lanes, admission);
        for (int i = 0; i < lanes; i++) readNext(queue, i, lanes, read, pass);
        return pass.result;
    }

    private <T> void readNext(List<Person> people, int index, int stride, Function<Person, Async<T>> read, ReadPass<T> pass) {
        while (!closed && pass.ticket == generation && index < people.size()) {
            Person person = people.get(index);
            Async<T> work = AsyncTools.supply(TaskSchedulers.current(), () -> read.apply(person)).thenCompose(value -> value);
            index += stride;
            if (!work.isDone()) {
                int next = index;
                work.whenComplete((value, failure) -> {
                    pass.offer(new Read<>(person, value, failure));
                    readNext(people, next, stride, read, pass);
                });
                return;
            }
            Throwable failure = work.failure();
            pass.offer(new Read<>(person, failure == null ? work.join() : null, failure));
        }
        pass.offer(null);
    }

    private final class ReadPass<T> {
        final long ticket;
        final Async<Void> result = Async.pending();
        final Consumer<List<Read<T>>> admission;
        final ArrayDeque<Read<T>> ready = new ArrayDeque<>();
        int outstanding;
        boolean queued;

        ReadPass(long ticket, int outstanding, Consumer<List<Read<T>>> admission) {
            this.ticket = ticket;
            this.outstanding = outstanding;
            this.admission = admission;
        }

        void offer(Read<T> read) {
            boolean schedule;
            synchronized (this) {
                if (read == null) outstanding--;
                else ready.addLast(read);
                schedule = !queued && (outstanding == 0 || !ready.isEmpty());
                if (schedule) queued = true;
            }
            if (schedule) ScreenManager.getInstance().executeQuiet(this::drain);
        }

        private void drain() {
            List<Read<T>> batch = new ArrayList<>(MAX_ADMISSION);
            boolean more;
            boolean finished;
            synchronized (this) {
                while (!ready.isEmpty() && batch.size() < MAX_ADMISSION) batch.add(ready.removeFirst());
                more = !ready.isEmpty();
                finished = outstanding == 0 && !more;
                queued = more;
            }
            try {
                if (!closed && ticket == generation && !batch.isEmpty()) admission.accept(batch);
                if (finished) result.complete(null);
            } catch (RuntimeException failure) {
                result.fail(failure);
            }
            if (more) ScreenManager.getInstance().executeQuiet(this::drain);
        }
    }

    private void admitHistory(List<Read<HistoryRead>> reads, HistoryLoad load) {
        for (Read<HistoryRead> result : reads) {
            UUID id = result.person().id();
            HistoryRead admitted = result.value();
            if (admitted == null || admitted.history() == null) {
                if (!live.containsKey(id)) failed.add(id);
            } else {
                loaded.put(id, admitted.history());
                if (admitted.stamp() == null) historyStamps.remove(id);
                else historyStamps.put(id, admitted.stamp());
                failed.remove(id);
            }
            if (admitted == null || admitted.fetchDossier()) queueDossier(id, load.force());
        }
    }

    private Async<HistoryRead> readHistory(Person person, History previous, HistoryStamp previousStamp, HistoryLoad load) {
        PlayerDossier dossier = dossiers.apply(person.id());
        Object knownStamp = previousStamp != null && previousStamp.person().equals(person) && previousStamp.dossier() == dossier ? previousStamp.stamp() : null;
        IPlayerHistoryProvider.AnalyticsReader reader = history != null && person.id().equals(load.priority()) ? history::snapshot : load.reader();
        Async<IPlayerHistoryProvider.Snapshot> source = reader == null ? Async.completed(new IPlayerHistoryProvider.Snapshot(null, List.of()))
                : AsyncTools.withTimeout(reader.snapshot(person.id(), knownStamp), TaskSchedulers.current(), Duration.ofSeconds(6));
        return source.handle((value, failure) -> AsyncTools.supply(TaskSchedulers.current(), () -> {
            boolean complete = history instanceof ControllerPlayerHistory controller && controller.coverage(person.id()).complete();
            boolean liveArchive = history != null && history.hasLiveArchive(person.id());
            boolean fetchDossier = failure != null || (!liveArchive && (load.force() || !complete));
            if (failure != null) {
                History fallback = dossier == null ? null : previous == null ? capture(person, List.of(), dossier, System.currentTimeMillis()) : previous;
                return new HistoryRead(fallback, previousStamp, fetchDossier);
            }
            if (value.unchanged() && knownStamp != null) return new HistoryRead(previous, previousStamp, fetchDossier);
            History captured = capture(person, value.sessions(), dossier, System.currentTimeMillis());
            HistoryStamp stamp = value.stamp() == null ? null : new HistoryStamp(value.stamp(), person, dossier);
            return new HistoryRead(captured, stamp, fetchDossier);
        })).thenCompose(read -> read);
    }

    private Async<Void> refreshStatistics(List<Person> people, long ticket, boolean force) {
        statisticFresh.clear();
        statisticFailures.clear();
        Map<UUID, StatisticEntry> previous = Map.copyOf(statisticEntries);
        Async<Void> reads = statisticBatch == null ? readStatistics(people, ticket, force, previous)
                : readStatisticsBatch(people, 0, ticket, force, previous);
        return reads.thenCompose(ignored -> publishStatistics(people, ticket));
    }

    private Async<Void> readStatistics(List<Person> people, long ticket, boolean force, Map<UUID, StatisticEntry> previous) {
        if (statisticSource == null) return Async.completed(null);
        return readAll(people, ticket, person -> readStatistics(person, previous.get(person.id()), force), this::admitStatistics);
    }

    private Async<Void> readStatisticsBatch(List<Person> people, int start, long ticket, boolean force, Map<UUID, StatisticEntry> previous) {
        if (closed || ticket != generation || start >= people.size()) return Async.completed(null);
        int end = Math.min(people.size(), start + statisticBatchSize);
        List<Person> batch = people.subList(start, end);
        Async<List<Read<StatisticRead>>> work = AsyncTools.supply(TaskSchedulers.current(), () -> {
            Async<PlayerStatistics.Snapshot> request = statisticBatch.apply(batch.stream().map(Person::id).toList());
            return request == null ? Async.<PlayerStatistics.Snapshot>completed(null)
                    : AsyncTools.withTimeout(request, TaskSchedulers.current(), Duration.ofSeconds(15));
        }).thenCompose(request -> request).thenCompose(value -> AsyncTools.supply(TaskSchedulers.current(),
                () -> value == null ? null : statisticsBatch(batch, value, previous)));
        Async<Void> settled = Async.pending();
        work.whenComplete((values, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (closed || ticket != generation) { settled.complete(null); return; }
            Async<Void> remaining;
            if (values == null && failure == null) {
                remaining = readStatistics(people.subList(start, people.size()), ticket, force, previous);
            } else {
                if (failure == null) admitStatistics(values);
                else for (Person person : batch) statisticFailures.add(person.id());
                remaining = readStatisticsBatch(people, end, ticket, force, previous);
            }
            remaining.whenComplete((ignored, error) -> {
                if (error == null) settled.complete(null);
                else settled.fail(error);
            });
        }));
        return settled;
    }

    private static List<Read<StatisticRead>> statisticsBatch(List<Person> people, PlayerStatistics.Snapshot snapshot,
                                                              Map<UUID, StatisticEntry> previous) {
        Map<UUID, PlayerStatistics.Entry> entries = new HashMap<>();
        for (PlayerStatistics.Entry row : snapshot.entries()) entries.put(row.player(), row);
        List<Read<StatisticRead>> values = new ArrayList<>(people.size());
        for (Person person : people) {
            PlayerStatistics.Entry row = entries.get(person.id());
            StatisticEntry entry = null;
            boolean failure = row == null || row.status() == PlayerStatistics.Status.FAILED;
            if (!failure && row.status() == PlayerStatistics.Status.RECORDED) {
                StatisticEntry old = previous.get(person.id());
                if (old != null && !row.revision().isBlank() && row.revision().equals(old.revision()) && person.name().equals(old.name())) {
                    entry = old;
                } else {
                    Map<String, Long> metrics = new HashMap<>();
                    for (String key : STATISTIC_KEYS) metrics.put(key, row.totals().value(key));
                    entry = new StatisticEntry(person.id(), person.name(), null, null, snapshot.capturedAt(), Map.copyOf(metrics), row.revision());
                }
            }
            values.add(new Read<>(person, new StatisticRead(entry, failure), null));
        }
        return values;
    }

    private void admitStatistics(List<Read<StatisticRead>> reads) {
        for (Read<StatisticRead> result : reads) {
            UUID id = result.person().id();
            StatisticRead statistics = result.value();
            if (result.failure() != null || statistics.failed()) statisticFailures.add(id);
            else {
                statisticFresh.add(id);
                if (statistics.entry() == null) statisticEntries.remove(id);
                else statisticEntries.put(id, statistics.entry());
            }
        }
    }

    private Async<Void> publishStatistics(List<Person> people, long ticket) {
        if (closed || ticket != generation) return Async.completed(null);
        Map<UUID, StatisticEntry> entries = Map.copyOf(statisticEntries);
        Set<UUID> fresh = Set.copyOf(statisticFresh);
        int failures = statisticFailures.size();
        StatisticsProjection previous = statisticsProjection;
        long now = System.currentTimeMillis();
        Async<Void> result = Async.pending();
        AsyncTools.supply(TaskSchedulers.current(), () -> aggregateStatistics(people, entries, fresh, failures, now, previous))
                .whenComplete((projection, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                    if (closed || ticket != generation) { result.complete(null); return; }
                    if (failure != null) { result.fail(failure); return; }
                    statisticsProjection = projection;
                    if (!snapshot.statistics().equals(projection.value())) {
                        snapshot = new Snapshot(snapshot.players(), snapshot.sessions(), snapshot.events(), snapshot.loaded(), snapshot.failed(), ++revision,
                                snapshot.capturedAt(), projection.value(), snapshot.partial(), snapshot.activity());
                        notifySnapshot();
                    }
                    result.complete(null);
                }));
        return result;
    }

    private Async<StatisticRead> readStatistics(Person person, StatisticEntry previous, boolean force) {
        try {
            return AsyncTools.withTimeout(statisticSource.apply(person, force), TaskSchedulers.current(), Duration.ofSeconds(6))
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
        Map<String, Long> metrics = new HashMap<>();
        for (String key : STATISTIC_KEYS) metrics.put(key, statisticValue(values, key));
        return new StatisticEntry(person.id(), person.name(), data.statistics(), data.flattenedStatistics(), contribution.updatedAt(), Map.copyOf(metrics), "");
    }

    private void queueDossier(UUID player, boolean force) {
        if (!connected.getAsBoolean() || dossierPending.contains(player)) return;
        if (!force && System.currentTimeMillis() - remoteAttempts.getOrDefault(player, 0L) < REFRESH_INTERVAL) return;
        dossierQueue.add(player);
        loadDossiers();
    }

    private void loadDossiers() {
        while (!closed && dossierPending.size() < READ_CONCURRENCY && !dossierQueue.isEmpty()) {
            var waiting = dossierQueue.iterator();
            UUID player = waiting.next();
            waiting.remove();
            if (!connected.getAsBoolean() || !failed.contains(player) && history != null && history.hasLiveArchive(player)) continue;
            dossierPending.add(player);
            long now = System.currentTimeMillis();
            remoteAttempts.put(player, now);
            Async<PlayerDossier> result = Async.pending();
            AsyncTools.run(TaskSchedulers.current(), () -> {
                PlayerDossier previous = dossiers.apply(player);
                requestDossier.accept(player);
                awaitDossier(player, previous, now + 2000, result);
            }).whenComplete((ignored, failure) -> { if (failure != null) result.fail(failure); });
            result.whenComplete((dossier, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                dossierPending.remove(player);
                if (closed) return;
                if (dossier != null && rosterIds.contains(player)) activityChanged(player);
                loadDossiers();
            }));
        }
    }

    private void awaitDossier(UUID player, PlayerDossier previous, long deadline, Async<PlayerDossier> result) {
        if (closed || !connected.getAsBoolean()) { result.complete(null); return; }
        PlayerDossier value = dossiers.apply(player);
        if (value != null && value != previous) { result.complete(value); return; }
        if (System.currentTimeMillis() >= deadline) { result.complete(null); return; }
        AsyncTools.delay(TaskSchedulers.current(), Duration.ofMillis(50)).whenComplete((ignored, failure) -> {
            if (failure == null) awaitDossier(player, previous, deadline, result);
            else result.fail(failure);
        });
    }

    private boolean incomplete(List<Person> people) {
        return history instanceof ControllerPlayerHistory controller && people.stream().anyMatch(person -> !controller.coverage(person.id()).complete());
    }

    private Snapshot collect(List<Person> people, Map<UUID, History> stored, Map<UUID, History> changes, long now, int failures, Snapshot previous) {
        Map<UUID, History> histories = new LinkedHashMap<>();
        List<Person> admitted = new ArrayList<>();
        int local = 0;
        for (Person person : people) {
            History entry = combine(person.id(), stored.get(person.id()), changes.get(person.id()));
            if (entry == null) { admitted.add(person); continue; }
            histories.put(person.id(), entry);
            admitted.add(entry.person());
            if (entry.available()) local++;
        }

        boolean sameHistories = previous.activity().players().equals(histories);
        List<Session> sessions = previous.sessions();
        List<Event> events = previous.events();
        ActivityIndex activity = previous.activity();
        if (!sameHistories) {
            List<Session> visits = new ArrayList<>();
            List<Event> records = new ArrayList<>();
            for (History entry : histories.values()) {
                visits.addAll(entry.sessions());
                records.addAll(entry.events());
            }
            visits.sort(SESSION_ORDER);
            records.sort(EVENT_ORDER);
            sessions = List.copyOf(visits);
            events = List.copyOf(records);
            activity = ActivityIndex.create(histories, sessions, events, true);
        }
        boolean samePeople = previous.players().equals(admitted);
        boolean sameCapture = sameHistories && samePeople && stableCapture(previous, now);
        boolean partial = activity.partial() || incomplete(people);
        if (sameCapture && local == previous.loaded() && failures == previous.failed() && partial == previous.partial()) return null;
        return new Snapshot(samePeople ? previous.players() : List.copyOf(admitted), sessions, events, local, failures, previous.revision(),
                sameCapture ? previous.capturedAt() : now, previous.statistics(), partial, activity);
    }

    private static boolean stableCapture(Snapshot previous, long now) {
        long then = previous.capturedAt();
        if (then <= 0 || now < then) return false;
        ZoneId zone = ZoneId.systemDefault();
        if (!Instant.ofEpochMilli(now).atZone(zone).toLocalDate().equals(Instant.ofEpochMilli(then).atZone(zone).toLocalDate())) return false;
        return previous.players().stream().noneMatch(person -> person.firstSeen() > 0 && person.firstSeen() > then - RETENTION_WINDOW && person.firstSeen() <= now - RETENTION_WINDOW)
                && (previous.activity().latestSession() <= then || previous.sessions().stream().noneMatch(session -> session.start() <= now && (session.start() > then || session.end() <= 0 || session.end() > then)))
                && (previous.activity().latestEvent() <= then || previous.events().stream().noneMatch(event -> event.time() > then && event.time() <= now));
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
        List<Session> visits = reconcileSessions(sessions.values()).stream().sorted(SESSION_ORDER).toList();
        Person old = stored.person();
        Person current = change.person();
        long first = old.firstSeen() <= 0 ? current.firstSeen() : current.firstSeen() <= 0 ? old.firstSeen() : Math.min(old.firstSeen(), current.firstSeen());
        Person person = new Person(player, current.name(), current.online(), first, Math.max(old.lastSeen(), current.lastSeen()));
        History result = new History(person, visits, reconcileEvents(events.values(), visits).stream().sorted(EVENT_ORDER).toList(), stored.available() || change.available());
        combined.put(player, new Combined(stored, change, result));
        return result;
    }

    private static StatisticsProjection aggregateStatistics(List<Person> people, Map<UUID, StatisticEntry> byPlayer,
                                                             Set<UUID> fresh, int failures, long now, StatisticsProjection previous) {
        List<StatisticEntry> entries = new ArrayList<>();
        int stale = 0;
        for (Person person : people) {
            StatisticEntry entry = byPlayer.get(person.id());
            if (entry == null) continue;
            entries.add(entry);
            if (!fresh.contains(person.id())) stale++;
        }
        List<Metric> metrics;
        if (entries.equals(previous.entries())) metrics = previous.value().metrics();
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
        }
        long capturedAt = entries.isEmpty() ? 0 : entries.stream().mapToLong(StatisticEntry::updatedAt).filter(value -> value > 0).min().orElse(now);
        return new StatisticsProjection(List.copyOf(entries), new Statistics(people.size(), entries.size(), failures, stale, capturedAt, metrics));
    }

    private static Metric metric(List<StatisticEntry> entries, String key, String title, String description, Unit unit) {
        long total = 0;
        List<StatRank> leaders = new ArrayList<>();
        for (StatisticEntry entry : entries) {
            long value = entry.values().getOrDefault(key, 0L);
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

    private History capture(Person person, List<PlayerSession> local, PlayerDossier dossier, long now) {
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
        sessions.sort(SESSION_ORDER);
        return new History(admitted, List.copyOf(sessions), reconcileEvents(events.values(), sessions).stream().sorted(EVENT_ORDER).toList(), history != null || dossier != null);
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
        Snapshot settled = historySnapshot(player);
        return report(settled == null ? snapshot : settled, player, days);
    }

    public Async<Report> report(Snapshot captured, UUID player, int days) {
        ZoneId zone = ZoneId.systemDefault();
        ReportKey key = new ReportKey(player, days, zone);
        ReportWork resident = reports.get(key);
        if (resident != null && resident.snapshot() == captured && (!resident.work().isDone() || resident.work().failure() == null)) return resident.work();
        Async<Report> work = AsyncTools.supply(TaskSchedulers.current(), () -> analyze(captured, player, days, zone));
        if (captured == historySnapshot(player)) reports.put(key, new ReportWork(captured, work));
        return work;
    }

    private record DayWindow(long start, long end, List<Session> visits) {}

    private static final class PlayerTotals {
        long playTime;
        int sessions;
        long lastSeen;
        String name;
        final long[] periods;

        PlayerTotals(boolean rhythm) { periods = rhythm ? new long[31] : null; }

        Rank rank(UUID player, String name) { return new Rank(player, name, playTime, sessions, lastSeen); }
    }

    private record HourSlots(long[] ends, int[] buckets) {
        private static HourSlots of(long day, ZoneRules rules) {
            long cursor = day * UTC_DAY;
            long end = cursor + UTC_DAY;
            long[] ends = new long[26];
            int[] buckets = new int[26];
            int index = 0;
            Instant at = Instant.ofEpochMilli(cursor);
            ZoneOffsetTransition transition = rules.nextTransition(at);
            long transitionAt = transition == null ? Long.MAX_VALUE : transition.getInstant().toEpochMilli();
            long offset = rules.getOffset(at).getTotalSeconds() * 1000L;
            while (cursor < end) {
                if (cursor == transitionAt) {
                    at = transition.getInstant();
                    offset = transition.getOffsetAfter().getTotalSeconds() * 1000L;
                    transition = rules.nextTransition(at);
                    transitionAt = transition == null ? Long.MAX_VALUE : transition.getInstant().toEpochMilli();
                }
                long local = cursor + offset;
                int dayOfWeek = Math.floorMod(Math.floorDiv(local, UTC_DAY) + 3, 7);
                int hour = (int) (Math.floorMod(local, UTC_DAY) / HOUR);
                if (index == ends.length) {
                    ends = Arrays.copyOf(ends, index * 2);
                    buckets = Arrays.copyOf(buckets, index * 2);
                }
                cursor = Math.min(end, Math.min(transitionAt, cursor + HOUR - Math.floorMod(local, HOUR)));
                ends[index] = cursor;
                buckets[index++] = dayOfWeek * 24 + hour;
            }
            return new HourSlots(Arrays.copyOf(ends, index), Arrays.copyOf(buckets, index));
        }
    }

    public static Report analyze(Snapshot snapshot, UUID player, int days) {
        return analyze(snapshot, player, days, ZoneId.systemDefault());
    }

    private static Report analyze(Snapshot snapshot, UUID player, int days, ZoneId zone) {
        long now = snapshot.capturedAt() > 0 ? snapshot.capturedAt() : System.currentTimeMillis();
        ZonedDateTime today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone);
        long todayStart = today.toInstant().toEpochMilli();
        ActivityIndex index = snapshot.activity();
        History personal = player == null ? null : index.players().get(player);
        List<Session> sessions = player == null ? snapshot.sessions() : personal == null ? List.of() : personal.sessions();
        List<Event> events = player == null ? snapshot.events() : personal == null ? List.of() : personal.events();
        long since;
        if (days == 0) {
            long firstSession = sessions.isEmpty() ? todayStart : index.ordered() ? sessions.getLast().start()
                    : sessions.stream().mapToLong(Session::start).min().orElse(todayStart);
            long firstEvent = events.isEmpty() ? todayStart : index.ordered() ? events.getLast().time()
                    : events.stream().mapToLong(Event::time).min().orElse(todayStart);
            since = Math.min(todayStart, Math.min(firstSession, firstEvent));
        } else since = today.minusDays(days - 1L).toInstant().toEpochMilli();

        List<Session> selected = selectSessions(sessions, since, now, index.ordered(), player == null ? index.lastEnd() : null);
        long dailyStart = Math.max(since, today.minusDays(89).toInstant().toEpochMilli());
        ZonedDateTime date = Instant.ofEpochMilli(dailyStart).atZone(zone).toLocalDate().atStartOfDay(zone);
        List<DayWindow> windows = new ArrayList<>();
        while (!date.isAfter(today)) {
            long start = date.toInstant().toEpochMilli();
            date = date.plusDays(1);
            windows.add(new DayWindow(start, Math.min(now, date.toInstant().toEpochMilli()), new ArrayList<>()));
        }
        long[] dayStarts = windows.stream().mapToLong(DayWindow::start).toArray();
        long[] durations = new long[selected.size()];
        long[] hours = new long[168];
        Map<UUID, PlayerTotals> totals = new HashMap<>();
        Map<Long, HourSlots> calendar = new HashMap<>();
        ZoneRules zoneRules = zone.getRules();
        int measured = 0;
        long total = 0;
        for (Session session : selected) {
            long start = Math.max(since, session.start());
            long end = end(session, now);
            if (end > dailyStart && dayStarts.length > 0) {
                int position = Arrays.binarySearch(dayStarts, session.start());
                int first = Math.max(0, position < 0 ? -position - 2 : position);
                for (int day = first; day < windows.size(); day++) {
                    DayWindow window = windows.get(day);
                    if (window.start() >= end) break;
                    if (session.start() < window.end()) window.visits().add(session);
                }
            }
            if (end <= start) continue;
            long duration = end - start;
            PlayerTotals played = totals.computeIfAbsent(session.player(), ignored -> new PlayerTotals(true));
            played.playTime += duration;
            played.sessions++;
            played.name = session.name();
            played.lastSeen = Math.max(played.lastSeen, end);
            durations[measured++] = duration;
            total += duration;
            long cursor = start;
            while (cursor < end) {
                long day = Math.floorDiv(cursor, UTC_DAY);
                HourSlots slots = calendar.computeIfAbsent(day, key -> HourSlots.of(key, zoneRules));
                int position = Arrays.binarySearch(slots.ends(), cursor);
                position = position < 0 ? -position - 1 : position + 1;
                for (; position < slots.ends().length && cursor < end; position++) {
                    long next = Math.min(end, slots.ends()[position]);
                    int bucket = slots.buckets()[position];
                    long elapsed = next - cursor;
                    hours[bucket] += elapsed;
                    played.periods[bucket % 24] += elapsed;
                    played.periods[24 + bucket / 24] += elapsed;
                    cursor = next;
                }
            }
        }

        List<Day> daily = new ArrayList<>(windows.size());
        for (DayWindow window : windows) daily.add(summarizeDay(window, now));
        int newcomers = 0;
        int eligible = 0;
        int retained = 0;
        List<Rank> ranks = new ArrayList<>();
        for (Person person : snapshot.players()) {
            if (player != null && !player.equals(person.id())) continue;
            PlayerTotals played = totals.get(person.id());
            if (played != null) {
                if (person.firstSeen() >= since) newcomers++;
                ranks.add(played.rank(person.id(), person.name()));
            }
            if (person.firstSeen() >= since && person.firstSeen() > 0 && person.firstSeen() <= now - RETENTION_WINDOW) {
                eligible++;
                History history = index.players().get(person.id());
                if (history != null && hasReturn(history.sessions(), now, person.firstSeen() + RETENTION_WINDOW, index.ordered())) retained++;
            }
        }
        ranks.sort(Comparator.comparingLong(Rank::playTime).reversed());
        Arrays.sort(durations, 0, measured);
        long median = measured == 0 ? 0L : measured % 2 == 1 ? durations[measured / 2]
                : durations[measured / 2 - 1] + (durations[measured / 2] - durations[measured / 2 - 1]) / 2;
        List<List<TimeRank>> leaders = rhythmLeaders(totals);
        List<Event> records = index.ordered() ? events.subList(eventBound(events, now, true), eventBound(events, since, false))
                : events.stream().filter(event -> event.time() >= since && event.time() <= now).toList();
        return new Report(totals.size(), newcomers, totals.size() - newcomers, selected.size(), total, measured == 0 ? 0L : total / measured, median,
                measured == 0 ? 0L : durations[measured - 1], peak(selected, since, now), retained, eligible, List.copyOf(daily), List.copyOf(ranks), selected, records,
                Arrays.stream(hours).boxed().toList(), List.copyOf(leaders.subList(0, 24)), List.copyOf(leaders.subList(24, 31)), since, now);
    }

    private static List<Session> selectSessions(List<Session> sessions, long since, long now, boolean ordered, long[] lastEnd) {
        List<Session> selected = new ArrayList<>();
        for (int index = 0; index < sessions.size(); index++) {
            if (lastEnd != null && lastEnd.length > index && lastEnd[index] <= since) break;
            Session session = sessions.get(index);
            if (session.start() <= now && end(session, now) > since) selected.add(session);
        }
        return selected.size() == sessions.size() && ordered ? sessions : List.copyOf(selected);
    }

    private static int eventBound(List<Event> events, long time, boolean inclusive) {
        int first = 0;
        int end = events.size();
        while (first < end) {
            int middle = (first + end) >>> 1;
            long value = events.get(middle).time();
            if (value > time || !inclusive && value == time) first = middle + 1;
            else end = middle;
        }
        return first;
    }

    private static boolean hasReturn(List<Session> sessions, long now, long since, boolean ordered) {
        for (Session session : sessions) {
            long time = session.start();
            if (time >= since && time <= now) return true;
            if (ordered && time < since) break;
        }
        return false;
    }

    private static Day summarizeDay(DayWindow window, long now) {
        long start = window.start();
        long finish = window.end();
        List<Session> visits = window.visits();
        Map<UUID, PlayerTotals> leaders = new HashMap<>();
        long first = Long.MAX_VALUE;
        long last = 0;
        long time = 0;
        int joins = 0;
        for (Session visit : visits) {
            long began = Math.max(start, visit.start());
            long ended = Math.min(finish, end(visit, now));
            first = Math.min(first, began);
            last = Math.max(last, ended);
            if (visit.start() >= start) joins++;
            time += Math.max(0, ended - began);
            PlayerTotals played = leaders.computeIfAbsent(visit.player(), ignored -> new PlayerTotals(false));
            played.playTime += ended - began;
            played.sessions++;
            played.name = visit.name();
            played.lastSeen = Math.max(played.lastSeen, ended);
        }
        List<Rank> top = leaders.entrySet().stream().map(entry -> entry.getValue().rank(entry.getKey(), entry.getValue().name))
                .sorted(Comparator.comparingLong(Rank::playTime).reversed().thenComparing(Rank::name)).limit(3).toList();
        return new Day(start, leaders.size(), joins, time, peak(visits, start, finish), new DayDetails(first == Long.MAX_VALUE ? 0 : first, last, visits.size(), top));
    }

    private static List<List<TimeRank>> rhythmLeaders(Map<UUID, PlayerTotals> totals) {
        Comparator<TimeRank> order = Comparator.comparingLong(TimeRank::playTime).reversed().thenComparing(TimeRank::name).thenComparing(TimeRank::player);
        List<List<TimeRank>> leaders = new ArrayList<>(31);
        for (int period = 0; period < 31; period++) {
            List<TimeRank> ranks = new ArrayList<>(3);
            for (Map.Entry<UUID, PlayerTotals> entry : totals.entrySet()) {
                PlayerTotals played = entry.getValue();
                long time = played.periods[period];
                if (time == 0 || ranks.size() == 3 && time < ranks.getLast().playTime()) continue;
                TimeRank rank = new TimeRank(entry.getKey(), played.name, time);
                int position = 0;
                while (position < ranks.size() && order.compare(rank, ranks.get(position)) > 0) position++;
                if (position == 3) continue;
                ranks.add(position, rank);
                if (ranks.size() > 3) ranks.removeLast();
            }
            leaders.add(List.copyOf(ranks));
        }
        return leaders;
    }

    private static long end(Session session, long now) { return session.end() <= 0 ? now : Math.min(now, session.end()); }

    private static int peak(List<Session> sessions, long since, long until) {
        if (sessions.isEmpty() || until <= since) return 0;
        long[] starts = new long[sessions.size()];
        long[] ends = new long[sessions.size()];
        int count = 0;
        for (Session session : sessions) {
            long start = Math.max(since, session.start());
            long end = end(session, until);
            if (end > start) {
                starts[count] = start;
                ends[count++] = end;
            }
        }
        Arrays.sort(starts, 0, count);
        Arrays.sort(ends, 0, count);
        int leave = 0;
        int peak = 0;
        for (int join = 0; join < count; join++) {
            while (ends[leave] <= starts[join]) leave++;
            peak = Math.max(peak, join - leave + 1);
        }
        return peak;
    }

    public void invalidateStatistics() {
        ScreenManager.getInstance().execute(() -> {
            if (closed) return;
            generation++;
            statisticEntries.clear();
            statisticFresh.clear();
            statisticFailures.clear();
            Statistics empty = Statistics.empty(snapshot.players().size());
            statisticsProjection = new StatisticsProjection(List.of(), empty);
            snapshot = new Snapshot(snapshot.players(), snapshot.sessions(), snapshot.events(), snapshot.loaded(), snapshot.failed(), ++revision, snapshot.capturedAt(), empty, snapshot.partial(), snapshot.activity());
            lastRefresh = 0L;
            playerRefreshes.clear();
            pendingOverview = null;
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
        dossierQueue.clear();
        projectionWaiters.clear();
        reports.clear();
        live.clear();
        combined.clear();
    }
}
