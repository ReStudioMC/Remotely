package redxax.oxy.remotely.ui.server;

import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.DirectScroll;
import restudio.rescreen.ui.widgets.TimelineWidget;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Interval;
import restudio.resync.protocol.Retrace.Moment;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Ticks;

import java.util.ArrayDeque;
import java.util.List;
import java.util.TreeMap;
import java.util.function.LongConsumer;

final class HistoryScale extends TimelineWidget {
    private static final int COLUMNS = 360;
    private HistoryTrack track;
    private HistoryIndex index;
    private long continuation;
    private final ArrayDeque<Long> forward = new ArrayDeque<>();
    private Indexed deferred;
    private record Indexed(Request query, Reply reply, HistoryIndex series, boolean older, boolean delta) {}
    private List<Change> events = List.of();
    private final TreeMap<Long, Interval> buckets = new TreeMap<>();
    private final TreeMap<Long, Interval> page = new TreeMap<>();
    private InvestigationSession.Read read;
    private Request range;
    private long first, last, latestEvent;
    private int hovered = -1;
    private long anchor = Long.MAX_VALUE;
    private boolean loading, older, newer, missing;
    private int direction;

    HistoryScale(LongConsumer seek) {
        setHeight(18);
        setActive(false);
        setOnSelect(id -> seek.accept(Long.parseLong(id)));
    }

    boolean loading() { return loading; }
    boolean browsing() { return direction != 0 || scrollController().target() < scrollController().maximum() - 1 || newer; }
    boolean dragging() { return selecting(); }
    Change change(long time) { return track == null ? null : track.change(time); }

    boolean atBeginning() { return index != null && index.size() > 0 && !loading && continuation == 0; }
    HistoryIndex index() { return index; }
    Moment point(long time) { return index == null ? null : index.at(time); }
    Moment next(long time) { return index == null ? null : index.next(time); }
    long context(Moment point) { return index.context(point); }

    void reset() {
        cancelSeek();
        if (read != null) read.cancel();
        range = null;
        loading = older = newer = missing = false;
        direction = 0;
        first = last = latestEvent = 0;
        anchor = Long.MAX_VALUE;
        buckets.clear();
        page.clear();
        track = null;
        index = null;
        deferred = null;
        continuation = 0;
        forward.clear();
        events = List.of();
        setEvents(List.of());
        setActive(false);
        invalidatePaint();
    }

    void load(InvestigationSession session, Request query, long newest, List<Change> changes) {
        Action action = query.action() == Action.PLAYER_ACTIVITY ? Action.PLAYER_TIMELINE : Action.TIMELINE;
        Action ticks = query.action() == Action.PLAYER_ACTIVITY ? Action.PLAYER_TICKS : Action.TICKS;
        if (!session.flow.retraceActions().contains(ticks) && !session.flow.retraceActions().contains(action)) return;
        if (read != null) read.cancel();
        read = session.new Read();
        long through = range == null ? -1 : range.cut().sequence();
        range = query;
        if (session.flow.retraceActions().contains(ticks)) {
            if (newer && anchor == Long.MAX_VALUE) index = null;
            boolean delta = index != null && through >= 0 && through < query.cut().sequence();
            Filter match = filter();
            if (delta) {
                continuation = continuation == 0 ? 0 : continuation + query.cut().sequence() - through;
                match = new Filter(through + 1, match.from(), match.until(), match.actor(), match.action(), match.cause(), match.transfer(), match.actorId());
            } else if (index != null && through == query.cut().sequence()) return;
            fetchIndex(new Request(ticks, query.cut(), query.bounds(), 0, 1, match), false, delta);
            return;
        }
        events = changes;
        missing = false;
        if (newest <= 0) {
            setHint("No Matching Changes");
            return;
        }
        long end = Math.min(newest, filter().until());
        latestEvent = end;
        if (anchor >= from() && anchor < end - HistoryTrack.WINDOW) end = anchor + HistoryTrack.WINDOW / 2;
        loadWindow(Math.max(from(), end - HistoryTrack.WINDOW + 1), end, 0);
    }

    private void fetchIndex(Request query, boolean back, boolean delta) {
        loading = true;
        HistoryIndex prior = back || delta ? index : null;
        boolean shift = back && !delta && prior != null && prior.size() == HistoryIndex.CAPACITY;
        read.start(query, "", reply -> {
            var points = reply.entries().isEmpty() ? List.<Moment>of() : ((Ticks) reply.entries().getFirst()).moments();
            return new Indexed(query, reply, new HistoryIndex(prior, points, shift), back, delta);
        }, (result, failure) -> {
            if (failed(result == null ? null : result.reply(), failure)) {
                if (delta && !newer) index = null;
                return;
            }
            if (dragging()) deferred = result;
            else publishIndex(result);
        });
    }

    private void publishIndex(Indexed result) {
        Request query = result.query();
        Reply reply = result.reply();
        boolean atEnd = !browsing() && anchor == Long.MAX_VALUE;
        boolean extending = result.older() || result.delta();
        missing = extending && missing || reply.coverage() == Retrace.Coverage.GAP;
        if (result.delta() && query.after() != 0 && !forward.isEmpty() && query.cut().sequence() - query.after() == forward.getLast()) forward.removeLast();
        if (!extending) forward.clear();
        else if (result.older() && !result.delta() && index.size() == HistoryIndex.CAPACITY && !reply.entries().isEmpty()) forward.addLast(index.at(last).sequence());
        index = result.series();
        applyEvents(prepareSeries(eventSeries(), index, false));
        hovered = -1;
        setActive(index.size() > 0);
        setHint(index.size() == 0 ? "No Matching Changes" : "Scroll To Browse • Click Or Drag To Select");
        if (!result.delta()) continuation = reply.next();
        if (!extending) newer = false;
        if (index.size() > 0) {
            first = index.next(-1).time();
            last = index.at(Long.MAX_VALUE).time();
            if (!extending || !result.older() && last > latestEvent) latestEvent = last;
            newer = !forward.isEmpty();
            if (index.size() == HistoryIndex.CAPACITY && (result.delta() || !newer && reply.next() != 0))
                continuation = range.cut().sequence() - index.at(first).sequence() + 1;
        }
        if (!extending || atEnd) {
            follow(anchor);
            if (anchor == Long.MAX_VALUE) scrollController().snap(scrollController().maximum());
        }
        loading = false;
        if (reply.next() != 0 && (result.delta() || index.size() < HistoryIndex.CAPACITY)) {
            fetchIndex(new Request(query.action(), query.cut(), query.bounds(), reply.next(), 1, query.params()), true, result.delta());
        }
        FrameSchedule.request();
    }

    private void more(boolean back) {
        Action action = range.action() == Action.PLAYER_ACTIVITY ? Action.PLAYER_TICKS : Action.TICKS;
        if (back) {
            if (continuation != 0 && first > from()) fetchIndex(new Request(action, range.cut(), range.bounds(), continuation, 1,
                between(from(), first - 1)), true, false);
        } else if (newer) {
            long resume = range.cut().sequence() - forward.getLast();
            fetchIndex(new Request(action, range.cut(), range.bounds(), resume, 1,
                between(last + 1, latestEvent)), false, true);
        }
    }

    private Filter filter() { return (Filter) range.params(); }
    private long from() { return Math.max(0, filter().from()); }
    private Filter between(long left, long right) {
        var match = filter();
        return new Filter(match.first(), left, right, match.actor(), match.action(), match.cause(), match.transfer(), match.actorId());
    }

    private void loadWindow(long left, long right, int step) {
        if (left > right) return;
        loading = true;
        direction = step;
        page.clear();
        Action action = range.action() == Action.PLAYER_ACTIVITY ? Action.PLAYER_TIMELINE : Action.TIMELINE;
        fetch(new Request(action, range.cut(), range.bounds(), 0, COLUMNS, between(left, right)));
    }

    private boolean failed(Retrace.Reply reply, Throwable failure) {
        if (failure == null && reply != null && reply.status() == Retrace.Status.OK) return false;
        loading = false;
        direction = 0;
        setHint(InvestigationSession.failure(reply));
        if (reply != null && reply.status() == Retrace.Status.DENIED) reset();
        return true;
    }

    private void fetch(Request request) {
        read.start(request, "", (reply, failure) -> {
            if (failed(reply, failure)) return;
            if (reply.coverage() == Retrace.Coverage.GAP) missing = true;
            for (var entry : reply.entries()) {
                var value = (Interval) entry;
                page.merge(value.from(), value, (a, b) -> new Interval(a.tick(), a.from(), a.until(), a.blocks() + b.blocks(),
                    a.transfers() + b.transfers(), a.repairs() + b.repairs(), a.gap() || b.gap()));
            }
            if (reply.next() != 0) fetch(new Request(request.action(), request.cut(), request.bounds(), reply.next(), request.limit(), request.params()));
            else publish((Filter) request.params());
        });
    }

    private void publish(Filter window) {
        boolean replacing = direction == 0;
        if (direction == 0) buckets.clear();
        if (direction <= 0) {
            first = window.from();
            older = first > from() && range.action() != Action.INSPECT;
        }
        if (direction >= 0) {
            last = window.until();
            newer = last < latestEvent;
        }
        buckets.putAll(page);
        while (buckets.size() > COLUMNS * 12) {
            if (direction < 0) {
                buckets.pollLastEntry();
                last = buckets.lastEntry().getValue().until();
                newer = true;
            } else {
                buckets.pollFirstEntry();
                first = buckets.firstKey();
                older = true;
            }
        }
        track = new HistoryTrack(buckets, events);
        applyEvents(prepareSeries(eventSeries(), track, false));
        loading = false;
        direction = 0;
        hovered = -1;
        setActive(track.size() > 0);
        setHint(track.size() == 0 ? "No Matching Changes" : "Scroll To Browse • Click Or Drag To Select");
        if (replacing) {
            follow(anchor);
            if (anchor == Long.MAX_VALUE) scrollController().snap(scrollController().maximum());
        }
        FrameSchedule.request();
    }

    private void extend(int step, long after) {
        boolean back = step < 0;
        if (back ? !older : !newer) return;
        loading = true;
        direction = step;
        var match = back ? between(from(), first - 1) : between(last + 1, latestEvent);
        var request = new Request(back ? range.action() : Action.INSPECT, range.cut(), range.bounds(), after,
            !back && range.action() == Action.PLAYER_ACTIVITY ? 64 : 1, match);
        read.start(request, "", (reply, failure) -> {
            if (failed(reply, failure)) return;
            for (var entry : reply.entries()) {
                Change event = (Change) entry;
                if (range.action() == Action.PLAYER_ACTIVITY && (event.actorId() == null || range.cut().authority().equals(event.actorId()))) continue;
                long time = event.time();
                if (back) loadWindow(Math.max(from(), time - HistoryTrack.WINDOW + 1), time, step);
                else loadWindow(time, Math.min(latestEvent, time + HistoryTrack.WINDOW - 1), step);
                return;
            }
            if (reply.next() > after) extend(step, reply.next());
            else {
                if (back) older = false;
                else newer = false;
                loading = false;
                direction = 0;
                setHint(back ? "Start Of Recorded Changes" : "Latest Recorded Change");
            }
        });
    }

    void stop() {
        cancelSeek();
    }

    void follow(long time) {
        anchor = time;
        if (index != null) {
            Moment point = index.at(time);
            setSelectedId(time == Long.MAX_VALUE || point == null ? null : Long.toString(point.time()));
        } else if (track != null) setSelectedId(time == Long.MAX_VALUE ? null : track.selection(time));
    }

    void reveal(long time) {
        if (index != null) {
            follow(time);
            if (!loading && time < first && continuation != 0) more(true);
            else if (!loading && time > last && newer) more(false);
            return;
        }
        if (range != null && !loading && time >= from() && (time < first || time > last && time <= latestEvent)) {
            long right = Math.min(latestEvent, time + HistoryTrack.WINDOW / 2);
            if (right >= from()) loadWindow(Math.max(from(), right - HistoryTrack.WINDOW + 1), right, 0);
        }
        follow(time);
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (!isMouseOver(event.x(), event.y()) || !isVisible() || selecting()) return false;
        double amount = event.horizontalAmount() == 0 ? -event.verticalAmount()
            : event.isDirect() ? -event.horizontalAmount() : event.horizontalAmount();
        if (amount == 0 || !Double.isFinite(amount)) return false;
        var scroll = scrollController();
        boolean handled = super.mouseScrolled(event);
        if (!handled && event.isDirect() && scroll.canScroll()) {
            DirectScroll.apply(scroll, event, -amount, scroll.maximum());
            invalidateComposition();
        }
        if (!loading && range != null) {
            if (index != null) {
                if (amount < 0 && scroll.target() < getWidth() * 2f) more(true);
                if (amount > 0 && scroll.maximum() - scroll.target() < getWidth() * 2f) more(false);
            } else if (amount < 0 && older && scroll.target() < getWidth() / 2f) extend(-1, 0);
            else if (amount > 0 && newer && scroll.maximum() - scroll.target() < getWidth() / 2f) extend(1, 0);
        }
        return handled || event.finish(true);
    }

    @Override protected void advanceContent(int mouseX, int mouseY) {
        super.advanceContent(mouseX, mouseY);
        if (!dragging() && deferred != null) {
            var result = deferred;
            deferred = null;
            publishIndex(result);
        }
        if (track == null && index == null) return;
        int index = isMouseOver(mouseX, mouseY) ? eventAt(mouseX) : -1;
        if (index == hovered) return;
        hovered = index;
        if (index >= 0) setHint((this.index == null ? track.hint(index) : this.index.hint(index)) + (missing ? "\nSome Changes Were Not Recorded" : ""));
    }
}
