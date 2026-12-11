package redxax.oxy.remotely.data.player.management;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerAnalyticsTest {
    @Test
    void clipsSessionsToTheRangeAndSettlesLeavesBeforeJoins() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        long now = time("2026-10-14T12:00:00");
        var snapshot = new PlayerAnalytics.Snapshot(List.of(
                new PlayerAnalytics.Person(first, "Alex", false, time("2026-10-01T12:00:00"), now),
                new PlayerAnalytics.Person(second, "Steve", false, time("2026-10-08T00:30:00"), now)), List.of(
                new PlayerAnalytics.Session(first, "Alex", time("2026-10-07T23:30:00"), time("2026-10-08T00:30:00"), "Local"),
                new PlayerAnalytics.Session(second, "Steve", time("2026-10-08T00:30:00"), time("2026-10-08T01:30:00"), "Local"),
                new PlayerAnalytics.Session(first, "Alex", time("2026-10-14T10:00:00"), time("2026-10-14T11:00:00"), "Local")), List.of(), 2, 0, 1, now);

        var report = PlayerAnalytics.analyze(snapshot, null, 7);
        assertEquals(Duration.ofMinutes(150).toMillis(), report.playTime());
        assertEquals(Duration.ofMinutes(50).toMillis(), report.average());
        assertEquals(Duration.ofMinutes(60).toMillis(), report.median());
        assertEquals(1, report.peak());
        assertEquals(2, report.active());
        assertEquals(1, report.newcomers());
        assertEquals(1, report.returning());
        assertEquals(report.playTime(), report.days().stream().mapToLong(PlayerAnalytics.Day::playTime).sum());
        assertEquals(report.playTime(), report.hours().stream().mapToLong(Long::longValue).sum());
        var cohort = PlayerAnalytics.analyze(snapshot, null, 30);
        assertEquals(1, cohort.eligible());
        assertEquals(1, cohort.retained());
    }

    @Test
    void publishesHistoryForTheWholeRosterWhileDossiersAndStatisticsArePending() {
        TaskScheduler previous = TaskSchedulers.current();
        TaskSchedulers.configure(new TaskScheduler() {
            @Override public void execute(Runnable task) { task.run(); }
            @Override public ScheduledTask schedule(Runnable task, Duration delay) {
                return new ScheduledTask() {
                    @Override public boolean cancel() { return true; }
                    @Override public boolean isCancelled() { return false; }
                };
            }
            @Override public ScheduledTask scheduleAtFixedRate(Runnable task, Duration delay, Duration period) { return schedule(task, delay); }
        });
        long start = System.currentTimeMillis() - 3_600_000;
        var players = IntStream.range(0, 300).mapToObj(index -> new UnifiedPlayer(new UUID(0, index), "Player " + index)).toList();
        UUID last = players.getLast().getUuid();
        Async<List<PlayerSession>> pendingHistory = Async.pending();
        IPlayerHistoryProvider history = new IPlayerHistoryProvider() {
            @Override public void initialize() {}
            @Override public void shutdown() {}
            @Override public Async<List<PlayerSession>> getSessions(UUID id) {
                if (id.equals(last)) return pendingHistory;
                PlayerSession session = new PlayerSession(id, "Player", null, start);
                session.endTime = start + 60_000;
                session.endReason = "LEFT";
                return Async.completed(List.of(session));
            }
        };
        AtomicInteger dossierRequests = new AtomicInteger();
        Async<PlayerDataContribution> statistics = Async.pending();
        try (var analytics = new PlayerAnalytics(history, id -> null, id -> dossierRequests.incrementAndGet(), () -> true, (person, force) -> statistics)) {
            analytics.prewarmOverview(players);
            var refresh = analytics.refresh(players, false, last);
            drainAnalyticsTasks();
            assertNull(analytics.historySnapshot(null));
            assertNull(analytics.historySnapshot(last));
            PlayerSession lastSession = new PlayerSession(last, "Player", null, start);
            lastSession.endTime = start + 60_000;
            lastSession.endReason = "LEFT";
            pendingHistory.complete(List.of(lastSession));
            drainAnalyticsTasks();
            assertEquals(4, dossierRequests.get());
            assertFalse(refresh.isDone());
            assertEquals(players.size(), analytics.snapshot().loaded());
            var report = analytics.report(null, PlayerAnalytics.DEFAULT_DAYS);
            assertEquals(players.size(), report.join().active());
            assertEquals(1, analytics.report(last, PlayerAnalytics.DEFAULT_DAYS).join().active());
            statistics.complete(null);
            drainAnalyticsTasks();
            assertTrue(refresh.isDone());
            assertEquals(players.size(), refresh.join().statistics().total());
            assertSame(report, analytics.report(null, PlayerAnalytics.DEFAULT_DAYS));
        } finally {
            TaskSchedulers.configure(previous);
        }
    }

    private static void drainAnalyticsTasks() {
        ScreenManager screen = ScreenManager.getInstance();
        for (int pass = 0; pass < 1000 && screen.hasPendingTasks(); pass++) screen.processTasks();
        assertFalse(screen.hasPendingTasks());
    }

    private static long time(String date) { return LocalDateTime.parse(date).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }
}
