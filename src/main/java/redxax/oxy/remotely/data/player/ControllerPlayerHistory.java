package redxax.oxy.remotely.data.player;

import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.managed.SessionEvent;
import redxax.oxy.remotely.data.managed.SessionEventType;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rescreen.platform.Async;
import redxax.oxy.remotely.util.BrowserSafeState;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

public final class ControllerPlayerHistory implements IPlayerHistoryProvider {
    private final Function<PlayerHistory.Query, Async<PlayerHistory>> read;
    private final Supplier<PlayerSnapshot> snapshot;
    private final IPlayerHistoryProvider legacy;
    private final Map<UUID, Entry> resident = BrowserSafeState.map();
    private final Map<UUID, Async<List<PlayerSession>>> pending = BrowserSafeState.map();
    private long generation;
    private record Entry(PlayerSnapshot.Stamp stamp, List<PlayerSession> sessions, PlayerHistory.Coverage coverage) {}

    public ControllerPlayerHistory(Function<PlayerHistory.Query, Async<PlayerHistory>> read, Supplier<PlayerSnapshot> snapshot, IPlayerHistoryProvider legacy) {
        this.read = read;
        this.snapshot = snapshot;
        this.legacy = legacy;
    }

    @Override public void initialize() {}
    @Override public void shutdown() {
        generation++;
        resident.clear();
        pending.clear();
        if (legacy != null) legacy.shutdown();
    }

    public boolean fresh() { PlayerSnapshot current = snapshot.get(); return current != null && current.fresh(System.currentTimeMillis()); }

    public boolean authoritative(UUID playerId) { return resident.containsKey(playerId); }

    public PlayerHistory.Coverage coverage(UUID playerId) {
        Entry entry = resident.get(playerId);
        return entry == null ? PlayerHistory.Coverage.unknown() : entry.coverage();
    }

    @Override public Async<List<PlayerSession>> getSessions(UUID playerId) {
        PlayerSnapshot current = snapshot.get();
        Entry entry = resident.get(playerId);
        if (current != null && entry != null && entry.stamp().equals(current.stamp())) return Async.completed(entry.sessions()).thenApply(ControllerPlayerHistory::isolate);
        Async<List<PlayerSession>> active = pending.get(playerId);
        if (active != null) return active.thenApply(ControllerPlayerHistory::isolate);
        long ticket = generation;
        long until = current == null ? System.currentTimeMillis() : Math.max(current.capturedAt(), current.coverage().until());
        Async<List<PlayerSession>> result = Async.pending();
        pending.put(playerId, result);
        read.apply(new PlayerHistory.Query(playerId, 0, until, 500, "")).thenCompose(page -> {
            if (!page.availability().available()) return legacy(playerId);
            return pages(playerId, page, new LinkedHashMap<>(), new LinkedHashMap<>(), 0, until, ticket);
        }).whenComplete((sessions, failure) -> {
            if (pending.get(playerId) == result) pending.remove(playerId);
            if (ticket != generation) result.fail(new IllegalStateException("Player History Session Changed"));
            else if (failure != null) result.fail(failure);
            else result.complete(sessions);
        });
        return result.thenApply(ControllerPlayerHistory::isolate);
    }

    private static List<PlayerSession> isolate(List<PlayerSession> sessions) {
        int items = sessions.size();
        if (items > 20000) throw new IllegalStateException("Player History Exceeds The Current View Limit");
        for (PlayerSession session : sessions) {
            int events = session.events == null ? 0 : session.events.size();
            if (events > 20000 - items) throw new IllegalStateException("Player History Exceeds The Current View Limit");
            items += events;
        }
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
                copy.events.add(eventCopy);
            }
            result.add(copy);
        }
        return List.copyOf(result);
    }

    private boolean sameGeneration(PlayerSnapshot.Stamp stamp) {
        PlayerSnapshot current = snapshot.get();
        return current == null || current.stamp().owner().equals(stamp.owner()) && current.stamp().epoch().equals(stamp.epoch())
                && current.stamp().generation().equals(stamp.generation());
    }

    private Async<List<PlayerSession>> legacy(UUID playerId) {
        if (legacy == null) return Async.failed(new UnsupportedOperationException("Player History Is Unavailable"));
        return legacy.getSessions(playerId).thenApply(sessions -> {
            List<PlayerSession> result = new ArrayList<>();
            for (PlayerSession value : sessions) {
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

    private Async<List<PlayerSession>> pages(UUID playerId, PlayerHistory page, Map<String, PlayerSession> sessions,
                                             Map<String, PlayerHistory.Event> events, int count, long until, long ticket) {
        if (ticket != generation || !sameGeneration(page.stamp())) return Async.failed(new IllegalStateException("Player History Session Changed"));
        for (PlayerHistory.Session session : page.sessions()) {
            PlayerSession value = new PlayerSession(session.playerId(), session.name(), null, session.joinedAt() == null ? 0 : session.joinedAt());
            value.endTime = session.endedAt() == null ? 0 : session.endedAt();
            value.id = page.stamp().owner() + ":" + session.id();
            value.source = session.source().isBlank() ? "Controller" : session.source();
            value.firstObservedAt = session.firstObservedAt();
            value.lastObservedAt = session.lastObservedAt();
            value.endReason = session.endReason().name();
            value.exactJoin = session.joinedAt() != null;
            value.exactEnd = session.endedAt() != null;
            value.open = session.open();
            sessions.put(value.id, value);
        }
        for (PlayerHistory.Event event : page.events()) events.put(page.stamp().owner() + ":" + event.id(), event);
        if (!page.nextCursor().isBlank()) {
            if (count >= 19) return Async.failed(new IllegalStateException("Player History Exceeds The Current View Limit"));
            return read.apply(new PlayerHistory.Query(playerId, 0, until, 500, page.nextCursor())).thenCompose(next -> {
                if (!next.stamp().equals(page.stamp()) || !next.availability().available()) return Async.failed(new IllegalStateException("Player History Changed. Refresh To Load It Again"));
                return pages(playerId, next, sessions, events, count + 1, until, ticket);
            });
        }
        for (Map.Entry<String, PlayerHistory.Event> item : events.entrySet()) {
            PlayerHistory.Event event = item.getValue();
            PlayerSession target = sessions.values().stream().filter(session -> session.uuid.equals(event.playerId()) && session.firstObservedAt <= event.time()
                    && (session.open || session.lastObservedAt >= event.time())).findFirst().orElse(null);
            if (target == null) {
                target = new PlayerSession(event.playerId(), "", null, 0);
                target.id = "event:" + item.getKey();
                target.source = "Controller";
                target.firstObservedAt = event.time();
                target.lastObservedAt = event.time();
                target.exactJoin = false;
                target.exactEnd = false;
                target.endReason = "GAP";
                sessions.put(target.id, target);
            }
            SessionEventType type;
            try { type = SessionEventType.valueOf(event.type()); } catch (IllegalArgumentException failure) { type = SessionEventType.OTHER; }
            SessionEvent projected = new SessionEvent(event.time(), type, event.detail());
            projected.id = item.getKey();
            projected.source = target.source;
            target.events.add(projected);
        }
        List<PlayerSession> captured = List.copyOf(sessions.values());
        Async<List<PlayerSession>> imported = legacy == null ? Async.completed(List.of()) : legacy(playerId).exceptionally(failure -> List.of());
        return imported.thenApply(older -> {
            if (ticket != generation || !sameGeneration(page.stamp())) throw new IllegalStateException("Player History Session Changed");
            List<PlayerSession> merged = new ArrayList<>(captured);
            List<long[]> covered = new ArrayList<>();
            for (PlayerSession session : captured) {
                long start = session.exactJoin && session.startTime > 0 ? session.startTime : session.firstObservedAt;
                long end = session.exactEnd && session.endTime > 0 ? session.endTime : session.lastObservedAt;
                if (end > start) covered.add(new long[]{start, end});
            }
            if (page.coverage().complete() && page.coverage().until() > page.coverage().since()) covered.add(new long[]{page.coverage().since(), page.coverage().until()});
            for (PlayerSession importedSession : older) {
                List<PlayerSession> retained = uncovered(importedSession, covered);
                merged.addAll(retained);
                for (PlayerSession session : retained) if (session.lastObservedAt > session.firstObservedAt) covered.add(new long[]{session.firstObservedAt, session.lastObservedAt});
            }
            List<PlayerSession> result = List.copyOf(merged);
            resident.put(playerId, new Entry(page.stamp(), result, page.coverage()));
            return result;
        });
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
