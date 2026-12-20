package redxax.oxy.remotely.ui.widgets.management;

import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.TimelineWidget;

import java.util.List;
import java.util.function.Supplier;

final class PlayerReplayControls {
    private static final double[] RATES = {.1, .25, .5, 1, 1.5, 2, 4, 8};
    private final Supplier<PlayerReplay> source;
    private final Runnable back;
    private final TimelineWidget timeline = new TimelineWidget(0, 0, 100, 18);
    private final IconButton list, previous, play, next, rate, clock;
    private ReScreen.HeaderBuilder header;
    private PlayerReplay.Recording recording;
    private int x, y, width, displayed = -1, previewTick = -1;
    private boolean fitsFraction, fitsTotal, showingFraction, resume;
    private long metrics;
    private String total;
    private double shownRate;
    private int mode = -1;
    private boolean uncertainTerrain;

    PlayerReplayControls(Supplier<PlayerReplay> source, Runnable back) {
        this.source = source;
        this.back = back;
        list = icon("history.png", "Recordings (Esc)", back);
        previous = icon("goback.png", "Back 5 Seconds (Left)\nShift + Left To Step One Tick", () -> jump(-100));
        next = icon("goforward.png", "Forward 5 Seconds (Right)\nShift + Right To Step One Tick", () -> jump(100));
        play = icon("stop.png", "Pause (Space)", this::toggle);
        rate = new IconButton.Builder().size(18, 18).transparent(true).centered(true).onClick(() -> changeRate(1))
                .hint("Playback Speed\nClick Or Scroll Up For Faster (Up)\nRight Click Or Scroll Down For Slower (Down)").build();
        rate.setOnRightClick(event -> changeRate(-1));
        clock = new IconButton.Builder().size(18, 18).transparent(true).centered(true).enableHoverColors(false).animateElevation(false)
                .hint("Jump To Start Or End (Home / End)").build();
        clock.setClickableSurface(false);
        clock.setCursorHoverReactive(false);
        timeline.entranceAnimationEnabled = false;
        timeline.setAnimateLayout(false);
        timeline.setTransparent(true);
        timeline.setRestartHintOnChange(false);
        timeline.setOnSeek(position -> seek(at(position)));
    }

    void mount(Screen owner, Runnable close) {
        if (header != null) return;
        header = ((ReScreen) owner).overlayHeader()
                .addLeft(list).addLeft(previous).addLeft(play).addLeft(next).addLeft(timeline)
                .addRight(icon("close.png", "Close Preview (Middle Click)", close)).addRight(rate).addRight(clock);
    }

    private static IconButton icon(String path, String hint, Runnable action) {
        return new IconButton.Builder().imagePath(path).size(18, 18).hint(hint).onClick(action).build();
    }

    void reset() {
        timeline.cancelSeek();
        resume = false;
        if (header != null) {
            header.leftButtons.forEach(Widget::clearFocus);
            header.rightButtons.forEach(Widget::clearFocus);
        }
        recording = null;
        width = 0;
        displayed = previewTick = -1;
    }

    static String duration(int ticks) {
        int seconds = ticks / 20;
        int minutes = seconds / 60;
        return (minutes < 60 ? Integer.toString(minutes) : minutes / 60 + ":" + two(minutes % 60)) + ":" + two(seconds % 60);
    }

    private static String two(int value) { return value < 10 ? "0" + value : Integer.toString(value); }

    int height(int width) { return header.headerSize; }

    private void layout(int x, int y, int width) {
        long revision = TextRenderer.metricsRevision();
        if (this.x == x && this.y == y && this.width == width && metrics == revision) return;
        this.x = x;
        this.y = y;
        this.width = width;
        metrics = revision;
        displayed = -1;
        int gap = 5, icon = play.getWidth() + gap;
        rate.setWidth(TextRenderer.cachedWidth("0.25x") + 4);
        int room = width - 2 * gap - 5 * icon - rate.getWidth() - gap;
        previous.setVisible(room >= 30);
        next.setVisible(previous.isVisible());
        if (!previous.isVisible()) room += 2 * icon;
        list.setVisible(room >= 24);
        if (!list.isVisible()) room += icon;
        rate.setVisible(room >= 16);
        if (!rate.isVisible()) room += rate.getWidth() + gap;
        play.setVisible(room >= 0);
        if (!play.isVisible()) room += icon;

        int elapsed = TextRenderer.cachedWidth(total) + 6;
        int both = elapsed + TextRenderer.cachedWidth(" / " + total);
        int precise = both + TextRenderer.cachedWidth(".00");
        int available = room - 30 - gap;
        fitsTotal = available >= both;
        fitsFraction = available >= precise;
        clock.setVisible(available >= elapsed);
        clock.setWidth(fitsFraction ? precise : fitsTotal ? both : elapsed);
        if (clock.isVisible()) room -= clock.getWidth() + gap;
        timeline.setVisible(room >= 7);
        timeline.setWidth(Math.max(1, room));
        header.layoutOverlay(x, y, width);
    }

    private void updateButtons(PlayerReplay replay, int last) {
        int state = !replay.paused() ? 0 : replay.tick() == last ? 2 : 1;
        if (mode != state) {
            mode = state;
            play.setIcon(state == 0 ? "stop.png" : state == 1 ? "start.png" : "reload.png");
            play.setHint((state == 0 ? "Pause" : state == 1 ? "Play" : "Replay") + " (Space)");
        }
        if (shownRate != replay.speed()) {
            shownRate = replay.speed();
            String label = (shownRate == (int) shownRate ? Integer.toString((int) shownRate) : Double.toString(shownRate)) + "x";
            rate.setMessage(label);
        }
    }

    void draw(IDrawContext context, int x, int y, int width, int mx, int my) {
        PlayerReplay replay = source.get();
        if (replay == null || replay.current() == null || width < 7) {
            reset();
            return;
        }
        if (recording != replay.current()) {
            reset();
            recording = replay.current();
            uncertainTerrain = !replay.uncertainTerrain();
            total = duration(recording.durationTicks());
        }
        if (uncertainTerrain != replay.uncertainTerrain()) {
            uncertainTerrain = replay.uncertainTerrain();
            list.setHint("Recordings (Esc)" + (recording.bytes() < 0 ? "" : " · " + recording.size())
                    + (recording.active() ? "\nPublished Frames Only · New Footage Appears After Saving" : "")
                    + (uncertainTerrain ? "\nLegacy Recording · Exact Terrain Visibility Unavailable" : ""));
        }
        layout(x, y, width);
        int last = recording.durationTicks() - 1;
        updateButtons(replay, last);

        double tick = replay.loading() ? replay.tick() : (replay.nanos() - PlayerReplay.time(0)) / (double) PlayerReplay.TICK;
        int pixels = Math.max(1, Math.round((timeline.getWidth() - 6) * ScreenManager.getInstance().getGuiScale()));
        timeline.setPlayhead(last == 0 ? 1 : Math.round(tick * pixels / last) / (double) pixels);

        int current = timeline.isSeeking() ? at(timeline.playhead()) : replay.tick();
        if (replay.loading() && !timeline.isSeeking()) {
            displayed = -1;
            clock.setMessage("Loading");
        } else {
            boolean precise = fitsFraction && replay.paused() && current != last && !timeline.isSeeking();
            int value = precise ? current : (current == last ? recording.durationTicks() : current) / 20;
            if (displayed != value || showingFraction != precise) {
                displayed = value;
                showingFraction = precise;
                String elapsed = precise ? preciseTime(current) : current == last ? total : duration(current);
                if (fitsTotal) clock.setLabelParts(List.of(new IconButton.LabelPart(elapsed, false), new IconButton.LabelPart(" / " + total, true)));
                else clock.setMessage(elapsed);
            }
        }
        header.renderOverlay(context, width, mx, my, 0);
        if (timeline.isSeeking() || timeline.isVisible() && timeline.isMouseOver(mx, my)) {
            int target = at(timeline.isSeeking() ? timeline.playhead() : timeline.positionAt(mx));
            if (target != previewTick) {
                previewTick = target;
                timeline.setHint(preciseTime(target));
            }
            timeline.drawPointerHint(context, Math.clamp(mx, timeline.getX(), timeline.getX() + timeline.getWidth()), y, 0, header.headerSize, null);
        } else {
            for (var widget : header.leftButtons) if (widget.isVisible() && widget != timeline) widget.renderHintOverlay(context);
            for (var widget : header.rightButtons) if (widget.isVisible()) widget.renderHintOverlay(context);
        }
    }

    private static String preciseTime(int tick) { return duration(tick) + "." + two(tick % 20 * 5); }

    private int at(double position) { return (int) Math.round(position * (recording.durationTicks() - 1)); }

    private void toggle() {
        PlayerReplay replay = source.get();
        if (replay.paused() && replay.tick() == replay.current().durationTicks() - 1) replay.seek(0);
        replay.pause(!replay.paused());
    }

    private void changeRate(int direction) {
        PlayerReplay replay = source.get();
        int index = 0;
        while (index < RATES.length && RATES[index] < replay.speed()) index++;
        if (direction < 0) index--;
        else if (index < RATES.length && RATES[index] == replay.speed()) index++;
        replay.speed(RATES[Math.floorMod(index, RATES.length)]);
    }

    private void seek(int tick) {
        PlayerReplay replay = source.get();
        int target = Math.clamp(tick, 0, replay.current().durationTicks() - 1);
        if (target != replay.tick()) replay.seek(target);
    }

    private void jump(int ticks) {
        PlayerReplay replay = source.get();
        if (Math.abs(ticks) == 1) replay.pause(true);
        seek(replay.tick() + ticks);
    }

    private boolean contains(double mx, double my) {
        return width > 0 && mx >= x && mx < x + width && my >= y && my < y + height(width);
    }

    boolean click(ReMouseEvent event) {
        if (!contains(event.x(), event.y())) return false;
        if (timeline.isSeeking()) return true;
        if (Widget.dispatchMouseClicked(timeline, event)) {
            PlayerReplay replay = source.get();
            resume = !replay.paused();
            if (resume) replay.pause(true);
        } else if (!click(header.leftButtons, event)) click(header.rightButtons, event);
        return true;
    }

    private static boolean click(List<AnimatedWidget> widgets, ReMouseEvent event) {
        for (var widget : widgets) if (widget instanceof IconButton && Widget.dispatchMouseClicked(widget, event)) return true;
        return false;
    }

    void drag(ReMouseEvent event) {
        if (timeline.isSeeking()) Widget.dispatchMouseDragged(timeline, event);
    }

    void release(ReMouseEvent event) {
        if (timeline.isSeeking() && Widget.dispatchMouseReleased(timeline, event)) resumePlayback();
    }

    private void resumePlayback() {
        if (!resume) return;
        resume = false;
        source.get().pause(false);
    }

    boolean scroll(ReScrollEvent event) {
        if (!contains(event.x(), event.y())) return false;
        if (!timeline.isSeeking() && !event.isDirect() && event.verticalAmount() != 0) {
            int direction = event.verticalAmount() > 0 ? 1 : -1;
            if (rate.isVisible() && rate.isMouseOver(event.x(), event.y())) changeRate(direction);
            else if (timeline.isVisible() && timeline.isMouseOver(event.x(), event.y())) jump(direction * (event.modifiers().shift() ? 1 : 100));
        }
        return true;
    }

    boolean key(ReKeyEvent event) {
        PlayerReplay replay = source.get();
        if (replay == null || replay.current() == null) return false;
        ReKey key = event.key();
        if (event.action() == ReKeyEvent.Action.PRESSED) {
            if (key == ReKey.ESCAPE) {
                if (event.repeat()) return true;
                if (timeline.isSeeking()) {
                    timeline.cancelSeek();
                    resumePlayback();
                } else back.run();
            } else if (!timeline.isSeeking()) {
                switch (key) {
                    case SPACE -> { if (!event.repeat()) toggle(); }
                    case HOME -> seek(0);
                    case END -> seek(replay.current().durationTicks() - 1);
                    case LEFT, RIGHT -> jump((key == ReKey.LEFT ? -1 : 1) * (event.modifiers().shift() ? 1 : 100));
                    case UP, DOWN -> { if (!event.repeat()) changeRate(key == ReKey.UP ? 1 : -1); }
                    default -> { return false; }
                }
            }
        }
        return true;
    }
}
