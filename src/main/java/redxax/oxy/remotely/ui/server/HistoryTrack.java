package redxax.oxy.remotely.ui.server;

import restudio.rescreen.ui.widgets.TimelineWidget;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Interval;

import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

final class HistoryTrack implements TimelineWidget.EventSeries {
    static final long WINDOW = 3 * 60 * 60 * 1000L;
    private record Tick(String id, long time, String accent, float strength, String summary) {}
    private final List<Tick> ticks = new ArrayList<>();
    private final TreeMap<Long, Change> exact = new TreeMap<>();
    private final NavigableMap<Long, Integer> indices = new TreeMap<>();

    HistoryTrack(NavigableMap<Long, Interval> buckets, List<Change> events) {
        for (Change change : events) {
            if (change.action() != Retrace.COVERAGE_GAP) exact.merge(change.time(), change, (a, b) -> a.sequence() > b.sequence() ? a : b);
        }
        for (var bucket : buckets.values()) {
            var changes = exact.subMap(bucket.from(), true, bucket.until(), true);
            long count = bucket.blocks() + bucket.transfers();
            float strength = (float) Math.min(1, Math.log1p(count) / Math.log(65));
            for (var change : changes.values()) {
                String accent = switch (change.cause()) {
                    case 2, 4, Retrace.FIRE -> "danger";
                    case 1, 10 -> "nice";
                    default -> "calm";
                };
                if (change.time() != bucket.until() || !bucket.gap()) add(change.time(), accent, strength, RetraceScreen.headline(change));
            }
            if (bucket.gap() || changes.isEmpty() || changes.size() < count && changes.lastKey() != bucket.until()) {
                String accent = bucket.gap() ? "danger" : bucket.transfers() > 0 || bucket.repairs() > 0 ? "nice" : "calm";
                add(bucket.until(), accent, bucket.gap() ? 1 : strength, bucket.blocks() + " Blocks • " + bucket.transfers() + " Transfers"
                    + (bucket.gap() ? " • Recording Gap" : ""));
            }
        }
    }

    private void add(long time, String accent, float strength, String summary) {
        indices.put(time, ticks.size());
        ticks.add(new Tick(Long.toString(time), time, accent, strength, summary));
    }

    Change change(long time) { return exact.get(time); }

    String selection(long time) {
        var entry = indices.floorEntry(time);
        return entry == null ? null : id(entry.getValue());
    }

    String hint(int index) {
        Tick tick = ticks.get(index);
        return HistoryTimeline.clock(tick.time) + " • " + tick.summary;
    }

    @Override public int size() { return ticks.size(); }
    @Override public String id(int index) { return ticks.get(index).id; }
    @Override public String label(int index) { return ""; }
    @Override public String accent(int index) { return ticks.get(index).accent; }
    @Override public float intensity(int index) { return ticks.get(index).strength; }
    @Override public int indexOf(String id) { return indices.getOrDefault(Long.parseLong(id), -1); }
}
