package redxax.oxy.remotely.data.player.management;

import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerEventRecord;
import redxax.oxy.remotely.data.flow.player.PlayerSessionRecord;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.managed.SessionEvent;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import redxax.oxy.remotely.data.player.ControllerPlayerHistory;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

public final class PlayerAnalytics implements AutoCloseable {
    public record Person(UUID id, String name, boolean online, long firstSeen, long lastSeen) {}
    public record Session(UUID player, String name, long start, long end, String source, String id, boolean partial) {
        public Session(UUID player, String name, long start, long end, String source, String id) { this(player, name, start, end, source, id, false); }
        public Session(UUID player, String name, long start, long end, String source) { this(player, name, start, end, source, source + ":" + player + ":" + start, false); }
    }
    public record Event(String id, UUID player, String name, long time, String type, String detail, String source) {}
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
    public record Report(int active, int newcomers, int returning, int sessions, long playTime, long average, long median, long longest, int peak,
                         int retained, int eligible, List<Day> days, List<Rank> ranks, List<Session> visits, List<Event> events, List<Long> hours, long since, long until) {}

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
    private Snapshot snapshot = new Snapshot(List.of(), List.of(), List.of(), 0, 0, 0, 0);
    private final Map<UUID, History> loaded = new LinkedHashMap<>();
    private List<Person> roster = List.of();
    private final Set<UUID> failed = new HashSet<>();
    private volatile long generation;
    private long revision;
    private volatile long lastRefresh;
    private boolean busy;
    private volatile boolean closed;
    private volatile boolean forceRemote;
    private Async<Snapshot> refresh;
    private final Map<ReportKey, Async<Report>> reports = new LinkedHashMap<>();
    private record ReportKey(long revision, UUID player, int days) {}
    private record History(Person person, List<Session> sessions, List<Event> events, boolean available) {}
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

    public Async<Snapshot> refresh(List<UnifiedPlayer> players, boolean force) {
        if (closed) return Async.completed(snapshot);
        if (busy) return refresh;
        List<Person> people = players.stream().map(player -> new Person(player.getUuid(), player.getName() == null || player.getName().isBlank() ? player.getUuid().toString() : player.getName(), player.isOnline(), 0, player.getLastSeenValue())).toList();
        long now = System.currentTimeMillis();
        if (!force && now - lastRefresh < 10000 && people.equals(roster)) return Async.completed(snapshot);
        lastRefresh = now;
        roster = people;
        forceRemote = force;
        busy = true;
        refresh = Async.pending();
        long ticket = ++generation;
        Set<UUID> retained = new HashSet<>();
        people.forEach(person -> retained.add(person.id()));
        loaded.keySet().retainAll(retained);
        failed.retainAll(retained);
        statisticEntries.keySet().retainAll(retained);
        statisticFresh.clear();
        statisticFailures.clear();
        List<List<Person>> lanes = new ArrayList<>();
        for (int index = 0; index < Math.min(4, people.size()); index++) lanes.add(new ArrayList<>());
        List<Person> queue = people.stream().sorted(Comparator.comparing(person -> failed.contains(person.id()))).toList();
        for (int index = 0; index < queue.size(); index++) lanes.get(index % lanes.size()).add(queue.get(index));
        List<Async<Void>> work = lanes.stream().map(lane -> load(lane, 0, ticket)).toList();
        Async.allOf(work.toArray(Async[]::new)).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || ticket != generation) return;
            if (failure != null) { busy = false; refresh.fail(failure); return; }
            long stamp = ++revision;
            AsyncTools.supply(TaskSchedulers.current(), () -> collect(people, now, stamp)).whenComplete((admitted, error) -> ScreenManager.getInstance().execute(() -> {
                if (closed || ticket != generation) return;
                busy = false;
                if (error != null) { refresh.fail(error); return; }
                snapshot = admitted;
                reports.clear();
                refresh.complete(snapshot);
            }));
        }));
        return refresh;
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
        Async<History> visitWork = source.thenCompose(sessions -> remote(person.id()).thenCompose(ignored ->
                AsyncTools.supply(TaskSchedulers.current(), () -> capture(person, sessions == null ? List.of() : sessions, System.currentTimeMillis()))));
        StatisticEntry previous = statisticEntries.get(person.id());
        Async<StatisticRead> statisticWork = readStatistics(person, previous);
        Async.allOf(visitWork.handle((value, error) -> null), statisticWork).whenComplete((ignored, error) -> ScreenManager.getInstance().execute(() -> {
            if (closed || ticket != generation) { result.complete(null); return; }
            if (visitWork.failure() != null) failed.add(person.id());
            else {
                History admitted = visitWork.join();
                if (admitted != null) {
                    loaded.put(person.id(), admitted);
                    failed.remove(person.id());
                }
            }
            StatisticRead statistics = statisticWork.join();
            if (statistics.failed()) statisticFailures.add(person.id());
            else {
                statisticFresh.add(person.id());
                if (statistics.entry() == null) statisticEntries.remove(person.id());
                else statisticEntries.put(person.id(), statistics.entry());
            }
            TaskSchedulers.current().schedule(() -> load(people, index + 1, ticket).whenComplete((value, failure) -> {
                if (failure == null) result.complete(null); else result.fail(failure);
            }), Duration.ofMillis(1));
        }));
        return result;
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

    private Snapshot collect(List<Person> people, long now, long stamp) {
        List<Session> sessions = new ArrayList<>();
        List<Event> events = new ArrayList<>();
        List<Person> admitted = new ArrayList<>();
        int local = 0;
        for (Person person : people) {
            History entry = loaded.get(person.id());
            if (entry == null) { admitted.add(person); continue; }
            sessions.addAll(entry.sessions());
            events.addAll(entry.events());
            admitted.add(entry.person());
            if (entry.available()) local++;
        }
        sessions.sort(Comparator.comparingLong(Session::start).reversed());
        events.sort(Comparator.comparingLong(Event::time).reversed());
        Statistics statistics = aggregateStatistics(people, now);
        boolean partial = sessions.stream().anyMatch(Session::partial) || history instanceof ControllerPlayerHistory controller
                && people.stream().anyMatch(person -> !controller.coverage(person.id()).complete());
        return new Snapshot(List.copyOf(admitted), List.copyOf(sessions), List.copyOf(events), local, failed.size(), stamp, now, statistics, partial);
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
        List<Session> sessions = new ArrayList<>();
        Map<String, Event> events = new LinkedHashMap<>();
        Map<String, Session> visits = new LinkedHashMap<>();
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
                String type = event.type == null ? "Event" : event.type.name();
                String eventSource = event.source == null || event.source.isBlank() ? source : event.source;
                String key = event.id == null || event.id.isBlank() ? eventSource + ":" + person.id() + "|" + event.timestamp + "|" + type + "|" + event.details : event.id;
                events.put(key, new Event(key, person.id(), person.name(), event.timestamp, type, event.details == null ? "" : event.details, eventSource));
            }
        }
        PlayerDossier dossier = dossiers.apply(person.id());
        long first = 0;
        long last = person.lastSeen();
        if (dossier != null) {
            List<PlayerSessionRecord> remote = new ArrayList<>(dossier.getSessions());
            if (dossier.getActiveSession() != null) remote.add(dossier.getActiveSession());
            boolean canonical = history instanceof ControllerPlayerHistory controller && controller.authoritative(person.id());
            if (!canonical && !remote.isEmpty()) visits.clear();
            if (!canonical) for (PlayerSessionRecord session : remote) {
                if (session == null || session.getStartedAt() <= 0 || session.getSessionId() == null || session.getSessionId().isBlank()) continue;
                long end = session.getEndedAt();
                boolean open = end <= 0;
                if (open) end = Math.min(now, dossier.getLastSeenAt());
                if (end <= session.getStartedAt()) continue;
                String id = "resync:" + person.id() + ":" + session.getSessionId();
                visits.put(id, new Session(person.id(), person.name(), session.getStartedAt(), end, "ReSync", id, open));
            }
            for (PlayerEventRecord event : dossier.getRecentEvents()) {
                if (event == null || event.getTimestamp() <= 0) continue;
                String key = "resync:" + person.id() + "|" + event.getEventId();
                events.put(key, new Event(key, person.id(), person.name(), event.getTimestamp(), event.getType() == null ? "Event" : event.getType(), detail(event.getData()), "ReSync"));
            }
            first = dossier.getFirstSeenAt();
            last = Math.max(last, dossier.getLastSeenAt());
        }
        for (Session session : visits.values()) {
            sessions.add(session);
            if (first <= 0 || session.start() < first) first = session.start();
            last = Math.max(last, session.end() > 0 ? session.end() : now);
        }
        Person admitted = new Person(person.id(), person.name(), person.online(), first, last);
        return new History(admitted, List.copyOf(sessions), List.copyOf(events.values()), history != null || dossier != null);
    }

    private static String detail(Map<String, Object> data) {
        for (String key : List.of("message", "details", "command", "reason")) {
            Object value = data.get(key);
            if (value != null) return String.valueOf(value);
        }
        return data.entrySet().stream().filter(entry -> entry.getValue() != null).limit(4)
                .map(entry -> entry.getKey().replace('_', ' ') + ": " + entry.getValue()).reduce((left, right) -> left + " · " + right).orElse("Tracked Player Event");
    }

    public Async<Report> report(UUID player, int days) {
        Snapshot captured = snapshot;
        ReportKey key = new ReportKey(captured.revision(), player, days);
        return reports.computeIfAbsent(key, ignored -> AsyncTools.supply(TaskSchedulers.current(), () -> analyze(captured, player, days)));
    }

    public static Report analyze(Snapshot snapshot, UUID player, int days) {
        long now = snapshot.capturedAt() > 0 ? snapshot.capturedAt() : System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        long today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli();
        long firstRecord = snapshot.sessions().stream().filter(session -> player == null || player.equals(session.player())).mapToLong(Session::start).min().orElse(today);
        long since = days == 0 ? Math.min(firstRecord, today) : Instant.ofEpochMilli(today).atZone(zone).minusDays(days - 1L).toInstant().toEpochMilli();
        List<Session> selected = snapshot.sessions().stream().filter(session -> player == null || player.equals(session.player()))
                .filter(session -> session.start() <= now && end(session, now) > since).toList();
        Set<UUID> active = new HashSet<>();
        Map<UUID, Long> times = new HashMap<>();
        Map<UUID, Integer> counts = new HashMap<>();
        Map<UUID, Long> lasts = new HashMap<>();
        List<Long> durations = new ArrayList<>();
        long[] hours = new long[168];
        for (Session session : selected) {
            long start = Math.max(since, session.start());
            long end = end(session, now);
            if (end <= start) continue;
            long duration = end - start;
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
                hours[(hour.getDayOfWeek().getValue() - 1) * 24 + hour.getHour()] += next - cursor;
                cursor = next;
            }
        }
        List<Day> daily = new ArrayList<>();
        long dailyStart = Math.max(since, Instant.ofEpochMilli(today).atZone(zone).minusDays(89).toInstant().toEpochMilli());
        ZonedDateTime cursor = Instant.ofEpochMilli(dailyStart).atZone(zone).toLocalDate().atStartOfDay(zone);
        while (cursor.toInstant().toEpochMilli() <= today) {
            long start = cursor.toInstant().toEpochMilli();
            long finish = Math.min(now, cursor.plusDays(1).toInstant().toEpochMilli());
            List<Session> visits = selected.stream().filter(session -> session.start() < finish && end(session, now) > start).toList();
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
            cursor = cursor.plusDays(1);
        }
        int newcomers = 0;
        int eligible = 0;
        int retained = 0;
        for (Person person : snapshot.players()) {
            if (player != null && !player.equals(person.id())) continue;
            if (active.contains(person.id()) && person.firstSeen() >= since) newcomers++;
            if (person.firstSeen() >= since && person.firstSeen() > 0 && person.firstSeen() <= now - Duration.ofDays(7).toMillis()) {
                eligible++;
                if (snapshot.sessions().stream().anyMatch(session -> session.player().equals(person.id()) && session.start() >= person.firstSeen() + Duration.ofDays(7).toMillis() && session.start() <= now)) retained++;
            }
        }
        durations.sort(Long::compare);
        long total = durations.stream().mapToLong(Long::longValue).sum();
        long median = durations.isEmpty() ? 0L : durations.size() % 2 == 1 ? durations.get(durations.size() / 2) : durations.get(durations.size() / 2 - 1) + (durations.get(durations.size() / 2) - durations.get(durations.size() / 2 - 1)) / 2;
        List<Rank> ranks = snapshot.players().stream().filter(person -> active.contains(person.id()))
                .map(person -> new Rank(person.id(), person.name(), times.getOrDefault(person.id(), 0L), counts.getOrDefault(person.id(), 0), lasts.getOrDefault(person.id(), 0L)))
                .sorted(Comparator.comparingLong(Rank::playTime).reversed()).toList();
        List<Event> events = snapshot.events().stream().filter(event -> (player == null || player.equals(event.player())) && event.time() >= since && event.time() <= now).toList();
        return new Report(active.size(), newcomers, active.size() - newcomers, selected.size(), total, durations.isEmpty() ? 0L : total / durations.size(), median,
                durations.isEmpty() ? 0L : durations.getLast(), peak(selected, since, now), retained, eligible, List.copyOf(daily), ranks, selected, events, Arrays.stream(hours).boxed().toList(), since, now);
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
    }
}
