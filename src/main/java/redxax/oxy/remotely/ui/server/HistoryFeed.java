package redxax.oxy.remotely.ui.server;

import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.VirtualizedListWidget;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

final class HistoryFeed {
    private static final int WINDOW = 6;
    private static final int ROW = 28, GAP = 3;
    private final Container container;
    private final Function<Change, AnimatedWidget> row;
    private final Consumer<HistoryFeed> changed;
    private final InvestigationSession.Read read;
    private final List<Long> cursors = new ArrayList<>();
    private final List<Reply> pages = new ArrayList<>();
    private final List<Change> events = new ArrayList<>();
    private final VirtualizedListWidget list;
    private final Map<Change, AnimatedWidget> visible = new IdentityHashMap<>();
    private Request query;
    private String text;
    private int start;
    private long through;
    private String problem = "";
    private Coverage coverage = Coverage.EMPTY;
    private boolean loading;
    private long selected;
    private boolean detached;
    private int reveal = -1;

    HistoryFeed(InvestigationSession session, Container container, Function<Change, AnimatedWidget> row, Consumer<HistoryFeed> changed) {
        this.container = container;
        this.row = row;
        this.changed = changed;
        read = session.new Read();
        list = new VirtualizedListWidget(0, ROW, GAP, 2, this::item);
        list.setActive(true);
    }

    private AnimatedWidget item(int index) {
        Change event = events.get(index);
        var existing = visible.get(event);
        if (existing != null && list.getVisibleItems().contains(existing)) return existing;
        var widget = row.apply(event);
        if (selected == event.sequence()) highlight(widget, true);
        visible.put(event, widget);
        return widget;
    }

    private static void highlight(AnimatedWidget widget, boolean selected) {
        widget.setSelected(selected);
        widget.setAccent(selected ? ThemeManager.getDefaultAccent() : null);
    }

    Change change(long sequence) {
        for (Change event : events) if (event.sequence() == sequence) return event;
        return null;
    }

    Change adjacent(long sequence, boolean forward) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i).sequence() != sequence) continue;
            int next = forward ? i - 1 : i + 1;
            return next < 0 || next >= events.size() ? null : events.get(next);
        }
        return null;
    }

    void select(Change event) {
        long sequence = event == null ? 0 : event.sequence();
        if (sequence == selected) return;
        selected = sequence;
        visible.forEach((value, widget) -> highlight(widget, selected == value.sequence()));
        reveal = -1;
        if (selected == 0) return;
        for (int i = 0; i < events.size(); i++) if (events.get(i).sequence() == selected) {
            reveal = i;
            break;
        }
    }

    void focus(Reply reply, long cursor) {
        if (reply.entries().isEmpty() || !reply.cut().equals(query.cut()) || reply.action() != query.action()) return;
        cancel();
        problem = "";
        start = 0;
        detached = cursor != 0;
        cursors.clear();
        cursors.add(cursor);
        pages.clear();
        pages.add(reply);
        coverage = reply.coverage();
        selected = 0;
        reveal = -1;
        publish(0);
    }

    VirtualizedListWidget widget() { return list; }
    List<Change> events() { return events; }
    Request query() { return query; }
    boolean loading() { return loading; }
    boolean failed() { return !problem.isEmpty(); }
    boolean atStart() { return !detached && start == 0 && container.scrollController().offset() <= 0; }

    String status() {
        if (failed()) return problem;
        String coverageText = InvestigationSession.coverage(coverage);
        if (loading && events.isEmpty()) return coverageText.isBlank() ? "Searching" : "Searching • " + coverageText;
        if (events.isEmpty()) return coverageText.isBlank() ? "No Matching Changes" : coverageText;
        String end = pages.getLast().next() == 0 ? "End Of Results" : "";
        return coverageText.isBlank() ? end : end.isBlank() ? coverageText : coverageText + " • " + end;
    }

    void cancel() {
        read.cancel();
        loading = false;
    }

    void clear() {
        cancel();
        list.setItems(0, this::item);
        visible.clear();
        pages.clear();
        events.clear();
        cursors.clear();
    }

    void search(Request request, String text) {
        clear();
        selected = 0;
        reveal = -1;
        detached = false;
        query = request;
        through = request.cut().sequence();
        this.text = text;
        start = 0;
        cursors.add(request.after());
        coverage = Coverage.EMPTY;
        container.resetScroll();
        fetch(false);
    }

    void refresh(Request next, String search) {
        if (loading || failed() || !atStart() || pages.isEmpty() || query.action() != next.action()
                || next.action() != Action.ACTIVITY && next.action() != Action.PLAYER_ACTIVITY
                || !text.equals(search) || !query.params().equals(next.params()) || !query.bounds().equals(next.bounds())
                || !query.cut().sameWorld(next.cut()) || next.cut().sequence() < through) {
            search(next, search);
            return;
        }
        if (through == next.cut().sequence()) return;
        var filter = (Filter) next.params();
        var delta = new Filter(through + 1, filter.from(), filter.until(), filter.actor(), filter.action(), filter.cause(), filter.transfer(), filter.actorId());
        loading = true;
        read.start(new Request(next.action(), next.cut(), next.bounds(), 0, next.limit(), delta), text, (reply, failure) -> {
            loading = false;
            if (failure != null || reply == null || reply.status() != Status.OK) {
                problem = InvestigationSession.failure(reply);
                changed.accept(this);
                return;
            }
            if (!atStart()) return;
            through = next.cut().sequence();
            if (reply.entries().isEmpty() && (reply.coverage() != Coverage.GAP || coverage == Coverage.GAP)) return;
            query = next;
            var merged = new ArrayList<>(reply.entries());
            long cursor = reply.next();
            if (cursor == 0) {
                int keep = Math.min(next.limit() - merged.size(), events.size());
                merged.addAll(events.subList(0, keep));
                if (keep < events.size() || pages.getLast().next() != 0) {
                    cursor = through - ((Change) merged.getLast()).sequence() + 1;
                }
            }
            if (coverage != Coverage.GAP && coverage != Coverage.HIDDEN) coverage = reply.coverage();
            pages.clear();
            cursors.clear();
            cursors.add(0L);
            pages.add(new Reply(next.action(), next.cut(), Status.OK, coverage, cursor, "", merged));
            publish(0);
        });
    }

    void update() {
        if (loading || failed() || pages.isEmpty()) return;
        var scroll = container.scrollController();
        if (reveal >= 0) {
            container.scrollToWidget(list, reveal * (ROW + GAP), ROW);
            reveal = -1;
            return;
        }
        if (scroll.target() < 3 * ROW && start > 0) fetch(true);
        else if (scroll.target() < 3 * ROW && detached && !events.isEmpty()) newer(events.getFirst().sequence());
        else if (pages.getLast().next() != 0 && scroll.maximum() - scroll.target() < 5 * ROW) fetch(false);
    }

    private void newer(long after) {
        loading = true;
        read.start(new Request(Action.INSPECT, query.cut(), query.bounds(), after, query.limit(), query.params()), text, (reply, failure) -> {
            loading = false;
            if (failure != null || reply == null || reply.status() != Status.OK) {
                problem = InvestigationSession.failure(reply);
                return;
            }
            var entries = reply.entries().reversed().stream().filter(entry -> query.action() != Action.PLAYER_ACTIVITY
                || ((Change) entry).actorId() != null && !query.cut().authority().equals(((Change) entry).actorId())).toList();
            detached = reply.next() != 0;
            if (entries.isEmpty()) {
                if (detached) newer(reply.next());
                return;
            }
            long cursor = detached ? query.cut().sequence() - ((Change) entries.getFirst()).sequence() : 0;
            cursors.addFirst(cursor);
            long next = query.cut().sequence() - ((Change) entries.getLast()).sequence() + 1;
            pages.addFirst(new Reply(query.action(), query.cut(), Status.OK, reply.coverage(), next, "", entries));
            if (pages.size() > WINDOW) pages.removeLast();
            publish(entries.size());
        });
    }

    private void fetch(boolean previous) {
        long cursor = previous ? cursors.get(start - 1) : pages.isEmpty() ? query.after() : pages.getLast().next();
        var request = new Request(query.action(), query.cut(), query.bounds(), cursor, query.limit(), query.params());
        loading = true;
        problem = "";
        changed.accept(this);
        read.start(request, text, (reply, failure) -> {
            loading = false;
            if (failure != null || reply == null || reply.status() != Status.OK) {
                problem = InvestigationSession.failure(reply);
                changed.accept(this);
                return;
            }
            if (reply.coverage() == Coverage.GAP || coverage == Coverage.EMPTY || coverage == Coverage.COMPLETE) coverage = reply.coverage();
            int shift = 0;
            if (previous) {
                start--;
                pages.addFirst(reply);
                shift = reply.entries().size();
            } else {
                if (start + pages.size() == cursors.size()) cursors.add(cursor);
                pages.add(reply);
            }
            int retained = events.size() + reply.entries().size();
            int minimum = Math.max(64, container.getHeight() / (ROW + GAP) + 16);
            while (pages.size() > WINDOW) {
                int count = (previous ? pages.getLast() : pages.getFirst()).entries().size();
                if (retained - count < minimum) break;
                retained -= count;
                if (previous) pages.removeLast();
                else {
                    shift -= count;
                    pages.removeFirst();
                    if (detached) cursors.removeFirst();
                    else start++;
                }
            }
            publish(shift);
        });
    }

    private void publish(int shift) {
        float offset = container.getCurrentScrollOffset();
        events.clear();
        for (Reply page : pages) for (var entry : page.entries()) events.add((Change) entry);
        list.setItems(events.size(), this::item);
        visible.values().retainAll(list.getVisibleItems());
        changed.accept(this);
        if (shift != 0) container.setScrollOffset(offset + shift * (ROW + GAP));
    }
}
