package redxax.oxy.remotely.data.player;

import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.managed.SessionEvent;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rescreen.platform.Async;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

public final class ControllerPlayerHistory implements IPlayerHistoryProvider {
    private static final int PAGE_SIZE = 500;
    private static final int MAX_PAGES = 20;
    private static final int BATCH_MIN_PLAYERS = 16;
    private static final Duration BATCH_TIMEOUT = Duration.ofSeconds(4);

    private final Function<PlayerHistory.Query, Async<PlayerHistory>> read;
    private final Supplier<PlayerSnapshot> snapshot;
    private final IPlayerHistoryProvider legacy;
    private final IPlayerHistoryProvider archive;
    private final AnalyticsReader archivedHistory;
    private final Map<UUID, Entry> resident = BrowserSafeState.map();
    private final Map<UUID, Async<Entry>> pending = BrowserSafeState.map();
    private final Set<UUID> archiveFailures = BrowserSafeState.set();
    private final Map<UUID, Merged> merged = BrowserSafeState.map();
    private NativeHistory residentBatch;
    private Batch pendingBatch;
    private volatile long generation;
    private volatile boolean closed;
    private record Entry(PlayerSnapshot.Stamp stamp, List<PlayerSession> sessions, PlayerHistory.Coverage coverage) {}
    private record Stamp(UUID player, long generation, PlayerSnapshot.Stamp captured, Object archived) {}
    private record Merged(Stamp stamp, List<PlayerSession> archive, List<PlayerSession> sessions) {}
    private record NativeHistory(PlayerSnapshot.Stamp stamp, PlayerHistory.Coverage coverage, Map<UUID, List<PlayerSession>> players) {}
    private record Batch(PlayerSnapshot.Stamp stamp, Async<NativeHistory> result) {}
    private record Reads(long generation, Async<NativeHistory> batch, AnalyticsReader legacy) {}
    private record Records(Map<String, PlayerHistory.Session> sessions, Map<String, PlayerHistory.Event> events) {
        private Records() { this(new LinkedHashMap<>(), new LinkedHashMap<>()); }
    }

    public ControllerPlayerHistory(Function<PlayerHistory.Query, Async<PlayerHistory>> read, Supplier<PlayerSnapshot> snapshot, IPlayerHistoryProvider legacy) {
        this(read, snapshot, legacy, null);
    }

    public ControllerPlayerHistory(Function<PlayerHistory.Query, Async<PlayerHistory>> read, Supplier<PlayerSnapshot> snapshot,
                                   IPlayerHistoryProvider legacy, IPlayerHistoryProvider archive) {
        this.read = read;
        this.snapshot = snapshot;
        this.legacy = legacy;
        this.archive = archive;
        this.archivedHistory = archive instanceof ReSyncPlayerHistory resync ? resync::residentSnapshot : archive == null ? null : archive::snapshot;
    }

    @Override public void initialize() {}
    @Override public void shutdown() {
        closed = true;
        invalidate();
        if (legacy != null) legacy.shutdown();
        if (archive != null) archive.shutdown();
    }

    @Override public void refresh() {
        invalidate();
        if (archive != null) archive.refresh();
    }

    @Override public void refreshArchive() {
        if (archive != null) archive.refreshArchive();
    }

    private synchronized void invalidate() {
        generation++;
        resident.clear();
        pending.clear();
        archiveFailures.clear();
        merged.clear();
        residentBatch = null;
        pendingBatch = null;
    }

    @Override public Async<Storage> storage() { return archive == null ? IPlayerHistoryProvider.super.storage() : archive.storage(); }
    @Override public void streaming(boolean value) { if (archive != null) archive.streaming(value); }
    @Override public boolean hasLiveArchive(UUID player) { return archive != null && archive.hasLiveArchive(player); }

    public boolean fresh() { PlayerSnapshot current = snapshot.get(); return current != null && current.fresh(System.currentTimeMillis()); }

    public boolean authoritative(UUID playerId) {
        Entry entry = resident.get(playerId);
        return entry != null && sameGeneration(entry.stamp());
    }

    public PlayerHistory.Coverage coverage(UUID playerId) {
        if (archiveFailures.contains(playerId)) return PlayerHistory.Coverage.unknown();
        Entry entry = resident.get(playerId);
        return entry == null || !sameGeneration(entry.stamp()) ? PlayerHistory.Coverage.unknown() : entry.coverage();
    }

    @Override public Async<List<PlayerSession>> getSessions(UUID playerId) {
        return snapshot(playerId).thenApply(Snapshot::sessions);
    }

    @Override public Async<Snapshot> snapshot(UUID playerId) {
        return snapshot(playerId, null);
    }

    @Override public Async<Snapshot> snapshot(UUID playerId, Object knownStamp) {
        return snapshot(playerId, knownStamp, new Reads(generation, null, legacy == null ? null : legacy::snapshot));
    }

    @Override public AnalyticsReader analyticsReader(int playerCount) {
        if (closed) return this::snapshot;
        long ticket = generation;
        PlayerSnapshot current = snapshot.get();
        Async<NativeHistory> batch = playerCount < BATCH_MIN_PLAYERS || current == null || current.epoch().isBlank() ? null : batch(current, ticket);
        Reads reads = new Reads(ticket, batch, legacy == null ? null : legacy.analyticsReader(playerCount));
        return (player, known) -> snapshot(player, known, reads);
    }

    private Async<Snapshot> snapshot(UUID playerId, Object knownStamp, Reads reads) {
        return AsyncTools.supply(TaskSchedulers.current(), () -> readSnapshot(playerId, knownStamp, reads)).thenCompose(request -> request);
    }

    private Async<Snapshot> readSnapshot(UUID playerId, Object knownStamp, Reads reads) {
        long ticket = reads.generation();
        if (closed || ticket != generation) return Async.failed(new IllegalStateException("Player History Source Changed"));
        Async<Entry> captured;
        try { captured = capturedSessions(playerId, reads); }
        catch (RuntimeException failure) { captured = Async.failed(failure); }
        if (archivedHistory == null) return captured.thenApply(entry -> {
            if (ticket != generation || entry.stamp() != null && !sameGeneration(entry.stamp())) throw new IllegalStateException("Player History Source Changed");
            Stamp stamp = entry.stamp() == null ? null : new Stamp(playerId, ticket, entry.stamp(), null);
            return projection(stamp, entry.sessions(), knownStamp);
        });
        Async<Entry> source = captured;
        Merged previous = merged.get(playerId);
        Async<Snapshot> archivedRead;
        try { archivedRead = archivedHistory.snapshot(playerId, previous == null ? null : previous.stamp().archived()); }
        catch (RuntimeException failure) { archivedRead = Async.failed(failure); }
        Async<Snapshot> archiveSource = archivedRead;
        return Async.allOf(source.handle((sessions, failure) -> null), archiveSource.handle((sessions, failure) -> null)).thenApply(ignored -> {
            if (ticket != generation) throw new IllegalStateException("Player History Source Changed");
            Entry capturedEntry = source.failure() == null ? source.join() : null;
            Entry entry = capturedEntry == null || capturedEntry.stamp() != null && !sameGeneration(capturedEntry.stamp()) ? null : capturedEntry;
            Throwable failure = archiveSource.failure();
            if (failure != null) {
                archiveFailures.add(playerId);
                if (entry != null) return projection(null, entry.sessions(), knownStamp);
                throw new IllegalStateException("Player History Is Unavailable", failure);
            }
            archiveFailures.remove(playerId);
            Snapshot archivedView = archiveSource.join();
            List<PlayerSession> archived = archivedView.unchanged() ? previous.archive() : archivedView.sessions();
            if (entry == null && archived.isEmpty()) {
                throw new IllegalStateException("Player History Is Unavailable", source.failure());
            }
            Object archiveStamp = archivedView.stamp();
            Stamp stamp = entry != null && entry.stamp() != null && archiveStamp != null ? new Stamp(playerId, ticket, entry.stamp(), archiveStamp) : null;
            if (stamp != null && previous != null && stamp.equals(previous.stamp())) {
                return projection(stamp, previous.sessions(), knownStamp);
            }
            List<PlayerSession> result = new ArrayList<>(entry == null ? List.of() : entry.sessions());
            result.addAll(archived);
            Snapshot projected = projection(stamp, result, knownStamp);
            if (stamp != null) {
                Merged next = new Merged(stamp, archived, List.copyOf(result));
                synchronized (this) {
                    if (ticket == generation) merged.put(playerId, next);
                }
            }
            return projected;
        });
    }

    private static Snapshot projection(Stamp stamp, List<PlayerSession> sessions, Object knownStamp) {
        return stamp != null && stamp.equals(knownStamp) ? new Snapshot(stamp, List.of(), true) : new Snapshot(stamp, isolate(sessions, 50000));
    }

    private Async<NativeHistory> batch(PlayerSnapshot current, long ticket) {
        PlayerSnapshot.Stamp stamp = current.stamp();
        Batch request;
        synchronized (this) {
            if (closed || ticket != generation) return Async.completed(null);
            if (residentBatch != null && stamp.equals(residentBatch.stamp())) return Async.completed(residentBatch);
            if (pendingBatch != null && stamp.equals(pendingBatch.stamp())) return pendingBatch.result();
            request = new Batch(stamp, Async.pending());
            pendingBatch = request;
        }
        long until = Math.max(current.capturedAt(), current.coverage().until());
        Async<NativeHistory> work = AsyncTools.supply(TaskSchedulers.current(), () -> readNative(null, until, ticket)).thenCompose(next -> next);
        AsyncTools.withTimeout(work, TaskSchedulers.current(), BATCH_TIMEOUT).whenComplete((history, failure) -> {
            synchronized (this) {
                if (pendingBatch == request) {
                    pendingBatch = null;
                    if (ticket == generation && history != null) residentBatch = history;
                }
            }
            if (failure != null) work.cancel();
            request.result().complete(failure == null ? history : null);
        });
        return request.result();
    }

    private Async<Entry> capturedSessions(UUID playerId, Reads reads) {
        long ticket = reads.generation();
        PlayerSnapshot current = snapshot.get();
        Async<Entry> result;
        synchronized (this) {
            if (closed || ticket != generation) return Async.failed(new IllegalStateException("Player History Source Changed"));
            Entry entry = resident.get(playerId);
            if (entry != null && current != null && entry.stamp().equals(current.stamp())) return Async.completed(entry);
            Async<Entry> active = pending.get(playerId);
            if (active != null) return active;
            result = Async.pending();
            pending.put(playerId, result);
        }
        long until = current == null ? System.currentTimeMillis() : Math.max(current.capturedAt(), current.coverage().until());
        Async<NativeHistory> historyRead = readCaptured(playerId, until, reads);
        Async<List<PlayerSession>> legacyRead = reads.legacy() == null ? Async.completed(List.of()) : legacy(playerId, reads.legacy());
        historyRead.thenCompose(history -> {
            if (history != null) {
                Entry entry = resident.get(playerId);
                if (entry != null && atLeast(entry.stamp(), history.stamp())) return Async.completed(entry);
                return mergeLegacy(playerId, history, ticket, legacyRead);
            }
            if (reads.legacy() == null) return Async.failed(new UnsupportedOperationException("Player History Is Unavailable"));
            return legacyRead.thenApply(sessions -> {
                requireLimit(sessions, 20000);
                return new Entry(null, sessions, PlayerHistory.Coverage.unknown());
            });
        }).whenComplete((loaded, failure) -> {
            pending.remove(playerId, result);
            if (ticket != generation) result.fail(new IllegalStateException("Player History Session Changed"));
            else if (failure != null) result.fail(failure);
            else result.complete(loaded);
        });
        return result;
    }

    private Async<NativeHistory> readCaptured(UUID playerId, long until, Reads reads) {
        long ticket = reads.generation();
        if (reads.batch() == null) return readNative(playerId, until, ticket);
        Async<NativeHistory> observed = Async.pending();
        reads.batch().whenComplete((history, failure) -> observed.complete(history));
        return observed.thenCompose(history -> {
            if (ticket != generation) return Async.failed(new IllegalStateException("Player History Session Changed"));
            if (history != null && sameGeneration(history.stamp())) return Async.completed(history);
            return readNative(playerId, until, ticket);
        });
    }

    static List<PlayerSession> isolate(List<PlayerSession> sessions) {
        return isolate(sessions, 20000);
    }

    private static List<PlayerSession> isolate(List<PlayerSession> sessions, int limit) {
        requireLimit(sessions, limit);
        List<PlayerSession> result = new ArrayList<>(sessions.size());
        for (PlayerSession session : sessions) {
            PlayerSession copy = new PlayerSession(session.uuid, session.name, session.ip, session.startTime);
            copy.id = session.id;
            copy.source = session.source;
            copy.endTime = session.endTime;
            copy.firstObservedAt = session.firstObservedAt;
            copy.lastObservedAt = session.lastObservedAt;
            copy.exactJoin = session.exactJoin;
            copy.exactEnd = session.exactEnd;
            copy.open = session.open;
            copy.endReason = session.endReason;
            if (session.events != null) for (SessionEvent event : session.events) {
                SessionEvent eventCopy = new SessionEvent(event.timestamp, event.type, event.details);
                eventCopy.id = event.id;
                eventCopy.source = event.source;
                eventCopy.title = event.title;
                eventCopy.category = event.category;
                copy.events.add(eventCopy);
            }
            result.add(copy);
        }
        return List.copyOf(result);
    }

    private static void requireLimit(List<PlayerSession> sessions, int limit) {
        int items = sessions.size();
        if (items > limit) throw new IllegalStateException("Player History Exceeds The Current View Limit");
        for (PlayerSession session : sessions) {
            int events = session.events == null ? 0 : session.events.size();
            if (events > limit - items) throw new IllegalStateException("Player History Exceeds The Current View Limit");
            items += events;
        }
    }

    private boolean sameGeneration(PlayerSnapshot.Stamp stamp) {
        PlayerSnapshot current = snapshot.get();
        return current == null || current.owner().equals(stamp.owner()) && current.epoch().equals(stamp.epoch())
                && current.generation().equals(stamp.generation());
    }

    private static boolean atLeast(PlayerSnapshot.Stamp first, PlayerSnapshot.Stamp second) {
        if (!first.owner().equals(second.owner()) || !first.epoch().equals(second.epoch()) || !first.generation().equals(second.generation())) return false;
        String current = first.revision();
        String requested = second.revision();
        return current.length() == requested.length() ? current.compareTo(requested) >= 0 : current.length() > requested.length();
    }

    private Async<List<PlayerSession>> legacy(UUID playerId, AnalyticsReader reader) {
        Async<Snapshot> request;
        try { request = reader.snapshot(playerId, null); }
        catch (RuntimeException failure) { return Async.failed(failure); }
        return request.thenApply(snapshot -> {
            List<PlayerSession> result = new ArrayList<>();
            for (PlayerSession value : snapshot.sessions()) {
                PlayerSession copy = new PlayerSession(value.uuid, value.name, null, value.startTime);
                copy.endTime = value.endTime;
                copy.id = "legacy:" + value.uuid + ":" + value.startTime;
                copy.source = "Legacy Import";
                copy.firstObservedAt = value.startTime;
                copy.lastObservedAt = value.endTime > 0 ? value.endTime : value.startTime;
                copy.endReason = value.endTime > 0 ? "LEFT" : "INTERRUPTED";
                copy.events = value.events == null ? List.of() : List.copyOf(value.events);
                result.add(copy);
            }
            return List.copyOf(result);
        });
    }

    private Async<NativeHistory> readNative(UUID playerId, long until, long ticket) {
        Async<PlayerHistory> request;
        try { request = read.apply(new PlayerHistory.Query(playerId, 0, until, PAGE_SIZE, "")); }
        catch (RuntimeException failure) { return Async.failed(failure); }
        if (request == null) return Async.failed(new IllegalStateException("Player History Is Unavailable"));
        return request.thenCompose(page -> page.availability().available()
                ? pages(playerId, page, new LinkedHashMap<>(), 1, until, ticket) : Async.completed(null));
    }

    private Async<NativeHistory> pages(UUID playerId, PlayerHistory page, Map<UUID, Records> players, int count, long until, long ticket) {
        if (ticket != generation || !sameGeneration(page.stamp())) return Async.failed(new IllegalStateException("Player History Session Changed"));
        for (PlayerHistory.Session session : page.sessions()) {
            players.computeIfAbsent(session.playerId(), ignored -> new Records()).sessions().put(session.id(), session);
        }
        for (PlayerHistory.Event event : page.events()) {
            players.computeIfAbsent(event.playerId(), ignored -> new Records()).events().put(event.id(), event);
        }
        if (!page.nextCursor().isBlank()) {
            if (count >= MAX_PAGES) return Async.failed(new IllegalStateException("Player History Exceeds The Current View Limit"));
            return read.apply(new PlayerHistory.Query(playerId, 0, until, PAGE_SIZE, page.nextCursor())).thenCompose(next -> {
                if (!next.stamp().equals(page.stamp()) || !next.availability().available()) return Async.failed(new IllegalStateException("Player History Changed. Refresh To Load It Again"));
                return pages(playerId, next, players, count + 1, until, ticket);
            });
        }
        Map<UUID, List<PlayerSession>> captured = new LinkedHashMap<>();
        players.forEach((id, records) -> captured.put(id, project(page.stamp().owner(), records)));
        return Async.completed(new NativeHistory(page.stamp(), page.coverage(), Map.copyOf(captured)));
    }

    private static List<PlayerSession> project(String owner, Records records) {
        Map<String, PlayerSession> sessions = new LinkedHashMap<>();
        for (PlayerHistory.Session session : records.sessions().values()) {
            PlayerSession value = new PlayerSession(session.playerId(), session.name(), null, session.joinedAt() == null ? 0 : session.joinedAt());
            value.endTime = session.endedAt() == null ? 0 : session.endedAt();
            value.id = owner + ":" + session.id();
            value.source = session.source().isBlank() ? "Controller" : session.source();
            value.firstObservedAt = session.firstObservedAt();
            value.lastObservedAt = session.lastObservedAt();
            value.endReason = session.endReason().name();
            value.exactJoin = session.joinedAt() != null;
            value.exactEnd = session.endedAt() != null;
            value.open = session.open();
            sessions.put(value.id, value);
        }
        List<PlayerSession> visits = List.copyOf(sessions.values());
        Map<Long, PlayerSession> evidence = new HashMap<>();
        for (PlayerHistory.Event event : records.events().values()) {
            String id = owner + ":" + event.id();
            PlayerSession target = visits.stream().filter(session -> session.firstObservedAt <= event.time()
                    && (session.open || session.lastObservedAt >= event.time())).findFirst().orElse(null);
            if (target == null) target = evidence.get(event.time());
            if (target == null) {
                target = new PlayerSession(event.playerId(), "", null, 0);
                target.id = "event:" + id;
                target.source = "Controller";
                target.firstObservedAt = event.time();
                target.lastObservedAt = event.time();
                target.exactJoin = false;
                target.exactEnd = false;
                target.endReason = "GAP";
                sessions.put(target.id, target);
                evidence.put(event.time(), target);
            }
            SessionEvent projected = new SessionEvent(event.time(), event.type(), event.detail());
            projected.id = id;
            projected.source = target.source;
            target.events.add(projected);
        }
        return List.copyOf(sessions.values());
    }

    private Async<Entry> mergeLegacy(UUID playerId, NativeHistory history, long ticket, Async<List<PlayerSession>> legacyRead) {
        List<PlayerSession> captured = history.players().getOrDefault(playerId, List.of());
        return legacyRead.exceptionally(failure -> List.of()).thenApply(older -> {
            if (ticket != generation || !sameGeneration(history.stamp())) throw new IllegalStateException("Player History Session Changed");
            List<PlayerSession> result = older.isEmpty() ? captured : mergeSessions(captured, older, history.coverage());
            requireLimit(result, 20000);
            Entry entry = new Entry(history.stamp(), result, history.coverage());
            synchronized (this) {
                if (ticket != generation) throw new IllegalStateException("Player History Session Changed");
                resident.put(playerId, entry);
            }
            return entry;
        });
    }

    private static List<PlayerSession> mergeSessions(List<PlayerSession> captured, List<PlayerSession> older, PlayerHistory.Coverage coverage) {
        List<PlayerSession> merged = new ArrayList<>(captured);
        List<long[]> covered = new ArrayList<>();
        for (PlayerSession session : captured) {
            long start = session.exactJoin && session.startTime > 0 ? session.startTime : session.firstObservedAt;
            long end = session.exactEnd && session.endTime > 0 ? session.endTime : session.lastObservedAt;
            if (end > start) covered.add(new long[]{start, end});
        }
        if (coverage.complete() && coverage.until() > coverage.since()) covered.add(new long[]{coverage.since(), coverage.until()});
        for (PlayerSession importedSession : older) {
            List<PlayerSession> retained = uncovered(importedSession, covered);
            merged.addAll(retained);
            for (PlayerSession session : retained) if (session.lastObservedAt > session.firstObservedAt) covered.add(new long[]{session.firstObservedAt, session.lastObservedAt});
        }
        return List.copyOf(merged);
    }

    private static List<PlayerSession> uncovered(PlayerSession original, List<long[]> covered) {
        long start = original.startTime > 0 ? original.startTime : original.firstObservedAt;
        long end = original.endTime > 0 ? original.endTime : original.lastObservedAt;
        if (end <= start) return List.of(original);
        List<long[]> parts = new ArrayList<>();
        parts.add(new long[]{start, end});
        for (long[] interval : covered) {
            List<long[]> remaining = new ArrayList<>();
            for (long[] part : parts) {
                if (interval[1] <= part[0] || interval[0] >= part[1]) remaining.add(part);
                else {
                    if (part[0] < interval[0]) remaining.add(new long[]{part[0], interval[0]});
                    if (part[1] > interval[1]) remaining.add(new long[]{interval[1], part[1]});
                }
            }
            parts = remaining;
            if (parts.isEmpty()) break;
        }
        List<PlayerSession> retained = new ArrayList<>();
        for (long[] part : parts) {
            PlayerSession value = new PlayerSession(original.uuid, original.name, null, part[0]);
            value.endTime = part[1];
            value.firstObservedAt = part[0];
            value.lastObservedAt = part[1];
            value.exactJoin = part[0] == start && original.exactJoin;
            value.exactEnd = part[1] == end && original.exactEnd;
            value.endReason = value.exactEnd ? original.endReason : "GAP";
            value.source = original.source;
            value.id = parts.size() == 1 && part[0] == start && part[1] == end ? original.id : original.id + ":segment:" + part[0];
            value.events = List.of();
            retained.add(value);
        }
        if (original.events != null && !original.events.isEmpty()) {
            PlayerSession evidence = new PlayerSession(original.uuid, original.name, null, 0);
            evidence.id = original.id + ":events";
            evidence.source = original.source;
            evidence.exactJoin = false;
            evidence.exactEnd = false;
            evidence.firstObservedAt = start;
            evidence.lastObservedAt = start;
            evidence.endReason = "GAP";
            evidence.events = List.copyOf(original.events);
            retained.add(evidence);
        }
        return retained;
    }

}
