package redxax.oxy.remotely.data.player.management;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    private static long time(String date) { return LocalDateTime.parse(date).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }
}
