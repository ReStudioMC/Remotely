package redxax.oxy.remotely.ui.server;

import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Moment;
import restudio.resync.protocol.Retrace.Request;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

final class HistoryTimeline {
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("MMM d HH:mm:ss", Locale.ENGLISH).withZone(ZoneId.systemDefault());
    private final HistoryMap owner;
    private final SidePanel panel;
    private final HistoryScale scale = new HistoryScale(this::scrub);
    private final LinkedHashMap<Long, Cut> times = new LinkedHashMap<>();
    private final RowWidget row = new RowWidget.Builder().size(300, 18).padding(4).build();
    private final SquareButtonWidget previous, next, play;
    private final AnimatedButton live;
    private HistoryFrames frames;
    private InvestigationSession.Read read, lookup;
    private Request range;
    private List<Change> events = List.of();
    private Cut requested, shown;
    private Change selected, pending, desiredChange;
    private long moment, requestedTime, desired = -1, resolving = -1;
    private long due, refreshed, throttle, advance;
    private int width;
    private long newest, describeAt;
    private boolean playing, busy, indexedSeek;
    private String warning;
    private boolean comparing, dragging;

    HistoryTimeline(HistoryMap owner) {
        this.owner = owner;
        panel = owner.createSidePanel("history-timeline").bottom().width(owner.getWidth()).required().animation(false).responsive(false).inputPriority(true)
            .minHeight(30).maxHeight(30).height(30).padding(4).gap(4).columns(1).scrolling(false);
        previous = icon("goback.png", "Previous Change", () -> step(false));
        next = icon("goforward.png", "Next Change", () -> step(true));
        play = icon("start.png", "Play Changes", this::toggle);
        live = action("Live", "Return To The Live Map", this::live);
        panel.addWidget(row);
    }

    private static SquareButtonWidget icon(String icon, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().imagePath(icon).hint(hint).size(18, 18).entranceAnimation(false).onClick(run).build();
    }

    private static AnimatedButton action(String label, String hint, Runnable run) {
        return new AnimatedButton.Builder().label(label).hint(hint).size(72, 18).entranceAnimation(false).onClick(run).build();
    }

    static String clock(long time) { return CLOCK.format(Instant.ofEpochMilli(time)); }

    private void layout() {
        if (width == owner.getWidth()) return;
        width = owner.getWidth();
        panel.width(width);
        row.setWidgets(List.of(previous, play, next, scale, live));
        row.setFixedWidth(live, () -> 42);
    }

    boolean scroll(ReScrollEvent event) {
        if (range == null || !panel.isVisible() || !scale.mouseScrolled(event)) return false;
        live.setActive(true);
        return true;
    }

    void reset() {
        pause();
        if (lookup != null) lookup.cancel();
        warning = null;
        scale.reset();
        range = null;
        events = List.of();
        shown = null;
        selected = null;
        newest = moment = due = describeAt = 0;
        times.clear();
        panel.hide();
    }

    void set(HistoryFeed feed, Cut source) {
        Request query = feed.query();
        if (query == null) return;
        query = owner.globalRange(query);
        boolean fresh = range == null || range.action() != query.action() || !range.cut().sameWorld(source)
            || !range.bounds().equals(query.bounds()) || !range.params().equals(query.params());
        if (fresh) {
            newest = 0;
            times.clear();
            pause();
            if (lookup != null) lookup.cancel();
            scale.reset();
            var session = owner.session();
            frames = new HistoryFrames(session);
            read = session.new Read();
            lookup = session.new Read();
            selected = null;
            boolean enabled = session.flow.retraceActions().containsAll(List.of(Action.SURFACE, Action.RESOLVE));
            if (!enabled) {
                panel.hide();
                return;
            }
            layout();
            previous.setActive(query.action() != Action.INSPECT);
            panel.show();
            if (shown != null) {
                scale.follow(moment);
                if (shown.sequence() <= source.sequence()) describeAt = System.currentTimeMillis();
            }
            schedule();
            label();
        } else if (seeking() && newest > 0) return;
        else if (!source.equals(range.cut()) && due == 0) due = Math.max(System.currentTimeMillis(), refreshed + 2000);
        if (!feed.events().isEmpty()) {
            long last = (query.action() == Action.INSPECT ? feed.events().getLast() : feed.events().getFirst()).time();
            if (last > newest) {
                newest = last;
                if (due == 0) schedule();
            }
        }
        range = query;
        events = List.copyOf(feed.events());
    }

    private void toggle() {
        boolean start = !playing;
        pause();
        if (start) {
            if (owner.localFocus()) owner.focusSelection(null);
            playing = true;
            play.setIcon("stop.png");
            play.setHint("Pause Playback");
            advance = System.currentTimeMillis();
            FrameSchedule.request();
        }
    }

    void pause() {
        if (read != null) read.cancel();
        if (frames != null) frames.cancel();
        if (lookup != null) lookup.cancel();
        if (requested != null && requested.equals(owner.recordedCut()) && !owner.loadingMoment()) {
            shown = requested;
            moment = requestedTime;
            selected = pending;
            scale.follow(moment);
        }
        scale.stop();
        desired = resolving = -1;
        desiredChange = null;
        describeAt = 0;
        busy = false;
        requested = null;
        pending = null;
        if (playing) {
            play.setIcon("start.png");
            play.setHint("Play Changes");
            playing = false;
        }
        owner.cancelMoment();
        if (range != null) label();
    }

    void live() {
        pause();
        if (lookup != null) lookup.cancel();
        shown = null;
        selected = null;
        moment = 0;
        schedule();
        scale.follow(Long.MAX_VALUE);
        owner.liveMap();
        if (!owner.localFocus() && !owner.results().atStart() && range != null) owner.results().search(range, "");
        label();
    }

    boolean seeking() { return shown != null || busy || requested != null || desired >= 0 || playing || scale.dragging() || scale.browsing(); }
    boolean playing() { return playing; }
    boolean ready() { return !busy && requested == null && desired < 0 && !scale.dragging(); }
    Change selected() { return selected; }
    Cut shown() { return shown; }
    long time() { return moment; }

    private void schedule() {
        due = System.currentTimeMillis() + 60;
        FrameSchedule.deadline(due);
    }

    void update(long now) {
        if (range == null) return;
        layout();
        if (comparing != owner.loadingMoment() || dragging != scale.dragging()) {
            comparing = owner.loadingMoment();
            dragging = scale.dragging();
            owner.momentChanged();
        }
        if (requested != null && !owner.loadingMoment()) {
            if (requested.equals(owner.recordedCut())) {
                boolean first = shown == null;
                shown = requested;
                moment = requestedTime;
                selected = pending;
                if (selected != null) owner.session().select(new InvestigationSession.Evidence(range.cut(), selected));
                owner.session().moment = shown;
                if (desired < 0 && !scale.dragging()) scale.reveal(moment);
                if (selected == null && shown.sequence() <= range.cut().sequence()) describeAt = scale.dragging() ? now + 100 : now;
                if (selected != null && owner.results().change(selected.sequence()) == null) describeAt = now;
                if (playing) {
                    advance = first ? now + 240 : Math.max(now + 100, Math.min(now + 240, advance + 240));
                    prepare();
                }
            } else fail("Could Not Load Recorded Terrain");
            requested = null;
            pending = null;
            label();
        }
        if (desired >= 0 && !busy && requested == null) {
            if (now >= throttle) {
                resolving = desired;
                desired = -1;
                throttle = now + 45;
                Cut cached = times.get(resolving);
                Change change = desiredChange;
                Moment point = scale.point(resolving);
                desiredChange = null;
                if (change != null) {
                    resolve(new InvestigationSession.Evidence(range.cut(), change).resolve(), resolving, change);
                } else if (point != null && point.time() == resolving && indexedSeek) {
                    resolve(point);
                } else if (cached != null) {
                    show(cached, resolving, null);
                    resolving = -1;
                } else {
                    var match = new Filter(0, Long.MIN_VALUE, resolving, 0, null, null, null);
                    resolve(new Request(Action.RESOLVE, range.cut(), range.bounds(), 0, 1, match), resolving, null);
                }
            } else FrameSchedule.deadline(throttle);
        }
        if (playing && ready()) {
            if (now >= advance) step(true);
            else FrameSchedule.deadline(advance);
        }
        String current = owner.terrainWarning();
        if (!Objects.equals(warning, current)) {
            warning = current;
            label();
        }
        if (scale.dragging()) return;
        if (describeAt != 0 && shown != null && ready()) {
            if (now < describeAt) FrameSchedule.deadline(describeAt);
            else {
                describeAt = 0;
                describe();
            }
        }
        if (due != 0 && !scale.loading()) {
            if (now < due) FrameSchedule.deadline(due);
            else {
                due = 0;
                refreshed = now;
                scale.load(owner.session(), range, newest, events);
            }
        }
    }

    private void scrub(long time) {
        scrub(time, scale.change(time), true);
    }

    private void scrub(long time, Change change, boolean indexed) {
        scale.follow(time);
        if (time == desired || time == resolving || requested != null && time == requestedTime) {
            if (time != desired) desired = -1;
            return;
        }
        if (playing) {
            playing = false;
            play.setIcon("start.png");
            play.setHint("Play Changes");
            frames.cancel();
            if (busy) {
                read.cancel();
                busy = false;
                resolving = -1;
            }
        }
        if (requested != null && owner.loadingMoment()) {
            owner.cancelMoment();
            requested = null;
            pending = null;
        }
        if (time == moment && shown != null && shown.equals(owner.recordedCut()) && !busy && requested == null) {
            if (desired >= 0) {
                desired = -1;
                label();
            }
            return;
        }
        describeAt = 0;
        desired = time;
        desiredChange = change;
        indexedSeek = indexed;
        live.setActive(true);
        FrameSchedule.request();
    }

    void before(Change change) {
        if (range == null) return;
        pause();
        scrub(Math.max(0, change.time() - 1), null, false);
    }

    void choose(Change change, Cut source) {
        if (range == null || !range.cut().sameWorld(source)) return;
        pause();
        resolve(new InvestigationSession.Evidence(source, change).resolve(), change.time(), change);
    }

    private void step(boolean forward) {
        if (!ready()) return;
        if (playing && forward && shown == null && scale.atBeginning()) {
            resolve(scale.next(-1));
            return;
        }
        if (playing && forward && shown != null && scale.point(moment) != null) {
            Moment point = scale.next(moment);
            if (point != null && point.sequence() > shown.sequence()) {
                resolve(point);
                return;
            }
        }
        if (!owner.localFocus() && !playing && selected != null && range.action() != Action.INSPECT) {
            Change adjacent = owner.results().adjacent(selected.sequence(), forward);
            if (adjacent != null) {
                resolve(new InvestigationSession.Evidence(range.cut(), adjacent).resolve(), adjacent.time(), adjacent);
                return;
            }
        }
        long cursor = shown == null ? 0 : selected == null ? shown.sequence() : selected.sequence();
        long after = forward || shown == null ? cursor : Math.max(0, range.cut().sequence() - cursor + 1);
        find(forward, after);
    }

    private Request resolveAt(Moment point) {
        return new Request(Action.RESOLVE, range.cut(), range.bounds(), 0, 1,
            new Filter(point.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null));
    }

    private void prepare() {
        Moment next = scale.next(moment);
        if (next != null && scale.point(moment) != null) frames.prepare(owner.terrainRequest(resolveAt(next)), scale.index(), next.time());
    }

    private void resolve(Moment point) {
        resolve(resolveAt(point), point.time(), owner.results().change(point.sequence()));
    }

    private void describe() {
        if (range.action() == Action.INSPECT || owner.localFocus()) return;
        Moment point = scale.point(moment);
        long sequence = selected != null ? selected.sequence() : point != null && point.time() == moment && point.sequence() <= shown.sequence()
            ? point.sequence() : shown.sequence();
        long context = point != null && point.sequence() == sequence ? scale.context(point) : sequence;
        describe(sequence, Math.max(sequence, context));
    }

    private void describe(long sequence, long context) {
        Cut anchor = shown;
        long cursor = Math.max(0, range.cut().sequence() - context);
        var query = new Request(range.action(), range.cut(), range.bounds(), cursor, range.limit(), range.params());
        lookup.start(query, "", (reply, failure) -> {
            if (!Objects.equals(shown, anchor) || failure != null || reply == null || reply.status() != Retrace.Status.OK) return;
            for (var entry : reply.entries()) {
                Change change = (Change) entry;
                if (change.sequence() > sequence) continue;
                if (owner.results().change(change.sequence()) == null) owner.results().focus(reply, cursor);
                selected = change;
                owner.session().select(new InvestigationSession.Evidence(range.cut(), selected));
                owner.session().moment = shown;
                label();
                return;
            }
            if (context > sequence) describe(sequence, sequence);
        });
    }

    private void find(boolean forward, long after) {
        busy = true;
        Action action = forward ? Action.INSPECT : range.action();
        if (!forward && action == Action.INSPECT) {
            fail("Previous Changes Are Unavailable");
            return;
        }
        var query = new Request(action, range.cut(), range.bounds(), after, forward && range.action() == Action.PLAYER_ACTIVITY ? 64 : 1, range.params());
        read.start(query, "", (reply, failure) -> {
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK) {
                fail(InvestigationSession.failure(reply));
                return;
            }
            for (var entry : reply.entries()) {
                var change = (Change) entry;
                if (change.action() == Retrace.COVERAGE_GAP) continue;
                if (range.action() == Action.PLAYER_ACTIVITY && (change.actorId() == null || range.cut().authority().equals(change.actorId()))) continue;
                resolve(new InvestigationSession.Evidence(range.cut(), change).resolve(), change.time(), change);
                return;
            }
            if (reply.next() != 0 && reply.next() > after) find(forward, reply.next());
            else fail(forward ? "No Later Matching Changes" : "No Earlier Matching Changes");
        });
    }

    private void resolve(Request request, long time, Change change) {
        busy = true;
        describeAt = 0;
        lookup.cancel();
        Request terrain = owner.terrainRequest(request);
        frames.load(terrain, frame -> {
            busy = false;
            resolving = -1;
            if (frame == null) {
                if (desired < 0) fail("No Recorded Terrain At This Time");
                else FrameSchedule.request();
                return;
            }
            Cut cut = frame.target();
            if (change == null) {
                times.put(time, cut);
                if (times.size() > 256) times.pollFirstEntry();
            }
            if (desired < 0 || scale.dragging()) show(cut, time, change, frame);
            FrameSchedule.request();
        });
    }

    void show(Cut cut, long time, Change change) {
        show(cut, time, change, null);
    }

    private void show(Cut cut, long time, Change change, RecordedMap.Frame frame) {
        requested = cut;
        requestedTime = time;
        pending = change;
        owner.showMoment(cut, frame);
        live.setActive(true);
        FrameSchedule.request();
    }

    private void fail(String reason) {
        pause();
        scale.follow(shown == null ? Long.MAX_VALUE : moment);
        label();
        new Notification(reason, Notification.Type.WARN);
    }

    private void label() {
        boolean history = shown != null;
        live.setActive(history || desired >= 0 || resolving >= 0 || requested != null || scale.browsing());
        owner.momentChanged();
    }

    void visible(boolean value) {
        if (value && range != null) panel.show();
        else panel.hide();
    }

    void close() {
        reset();
        owner.removeSidePanel(panel);
    }
}
