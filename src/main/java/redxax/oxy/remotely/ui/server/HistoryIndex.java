package redxax.oxy.remotely.ui.server;

import restudio.rescreen.ui.widgets.TimelineWidget;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Moment;

import java.util.ArrayList;
import java.util.List;
import java.util.Comparator;

final class HistoryIndex implements TimelineWidget.EventSeries {
    static final int CAPACITY = 32768;
    private final List<Moment> points;

    HistoryIndex(HistoryIndex previous, List<Moment> page, boolean older) {
        var incoming = new ArrayList<>(page);
        incoming.sort(Comparator.comparingLong(Moment::time));
        var existing = previous == null ? List.<Moment>of() : previous.points;
        var merged = new ArrayList<Moment>(incoming.size() + existing.size());
        int left = 0, right = 0;
        while (left < existing.size() || right < incoming.size()) {
            Moment point = right >= incoming.size() || left < existing.size() && existing.get(left).time() < incoming.get(right).time()
                ? existing.get(left++) : incoming.get(right++);
            if (merged.isEmpty() || merged.getLast().time() != point.time()) merged.add(point);
            else {
                Moment other = merged.getLast();
                Moment last = point.sequence() > other.sequence() ? point : other;
                merged.set(merged.size() - 1, new Moment(last.sequence(), last.time(), last.cause(), point.count() + other.count()));
            }
        }
        int start = older ? 0 : Math.max(0, merged.size() - CAPACITY);
        points = merged.subList(start, Math.min(start + CAPACITY, merged.size()));
    }

    private int floor(long time) {
        int low = 0, high = size();
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (points.get(mid).time() <= time) low = mid + 1;
            else high = mid;
        }
        return low - 1;
    }

    Moment at(long time) {
        int index = floor(time);
        return index < 0 ? null : points.get(index);
    }

    Moment next(long time) {
        int index = floor(time) + 1;
        return index == size() ? null : points.get(index);
    }

    long context(Moment point) {
        int index = floor(point.time());
        int count = 0;
        while (index + 1 < size() && (count += points.get(index + 1).count()) <= 32) index++;
        return points.get(index).sequence();
    }

    String hint(int index) {
        Moment point = points.get(index);
        return HistoryTimeline.clock(point.time()) + " • " + (point.count() > 1 ? point.count() + " Changes" : Retrace.causeName(point.cause()));
    }

    @Override public int size() { return points.size(); }
    @Override public String id(int index) { return Long.toString(points.get(index).time()); }
    @Override public String label(int index) { return ""; }
    @Override public int indexOf(String id) {
        long time = Long.parseLong(id);
        int index = floor(time);
        return index >= 0 && points.get(index).time() == time ? index : -1;
    }
    @Override public String accent(int index) {
        return switch (points.get(index).cause()) {
            case 2, 4, Retrace.FIRE -> "danger";
            case 1, 10 -> "nice";
            default -> "calm";
        };
    }
    @Override public float intensity(int index) {
        return (float) Math.min(1, Math.log1p(points.get(index).count()) / Math.log(65));
    }
}
