package redxax.oxy.remotely.flow.ui;

import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.widgets.DoubleSliderWidget;
import restudio.resync.hologram.HologramDefinition.Animation;

import java.math.BigDecimal;
import java.util.Objects;

public final class HologramTimeline extends DoubleSliderWidget {
    public interface Listener {
        void seek(int tick);
        void togglePlayback();
    }

    private final Listener listener;
    private String owner = "";
    private Animation animation = Animation.NONE;
    private int duration = 80;
    private int cycle;
    private double clock;
    private boolean syncing;

    public HologramTimeline(Listener listener) {
        super(0, 0, 100, 18, "", 0);
        this.listener = Objects.requireNonNull(listener);
        entranceAnimationEnabled = false;
        setCollaborationEnabled(false);
        setHint("Drag To Scrub. Space Plays Or Pauses. Arrow Keys Adjust The Time.");
    }

    public void setState(String owner, Animation animation, double clock, boolean playing) {
        setState(owner, animation, clock, playing, 0);
    }

    public void setState(String owner, Animation animation, double clock, boolean playing, int cycle) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(animation);
        boolean changed = !this.owner.equals(owner) || !this.animation.equals(animation) || this.cycle != cycle;
        if (changed) {
            super.onRelease(0, 0);
            setCyclic(false);
            if (!this.owner.equals(owner)) setFocused(false);
        }
        this.owner = owner;
        this.animation = animation;
        this.cycle = cycle;
        duration = cycle > 0 ? cycle : animation.frames().isEmpty() ? 80 : Math.max(1, animation.durationTicks());
        this.clock = Double.isFinite(clock) ? Math.max(0, clock) : 0;
        double shown = Math.clamp(this.clock, 0, duration);
        if ((cycle > 0 || animation.mode().equals("loop")) && (playing || this.clock > duration)) shown = this.clock % duration;
        else if (cycle == 0 && animation.mode().equals("ping_pong")) {
            double phase = this.clock % (duration * 2.0);
            shown = phase <= duration ? phase : duration * 2.0 - phase;
        }
        boolean loop = playing && (cycle > 0 || animation.mode().equals("loop")) && !isDraggingValue();
        if (changed) setValue(shown / duration);
        setCyclic(loop);
        setFineStep(1.0 / duration);
        syncing = true;
        try {
            if (loop) setValueLooped(shown / duration);
            else setValue(shown / duration);
        } finally { syncing = false; }
        this.clock = shown;
        setTimeLabel(shown);
    }

    public int durationTicks() {
        return duration;
    }

    public void setBounds(int x, int y, int width, int height) {
        setPosition(x, y);
        setSize(Math.max(1, width), Math.max(1, height));
    }

    private void setTimeLabel(double tick) {
        String next = seconds(tick) + " / " + seconds(duration) + " s";
        if (next.equals(label)) return;
        label = next;
        invalidatePaint();
    }

    private static String seconds(double tick) {
        return BigDecimal.valueOf(Math.round(tick * 5) / 100.0).stripTrailingZeros().toPlainString();
    }

    @Override
    protected boolean canEditValue() {
        return false;
    }

    @Override
    protected void valueChanged() {
        if (syncing) return;
        int tick = Math.clamp((int) Math.round(getValue() * duration), 0, duration);
        setValue(tick / (double) duration);
        clock = tick;
        setTimeLabel(tick);
        listener.seek(tick);
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (!isMouseOver(event.x(), event.y())) {
            setFocused(false);
            return false;
        }
        return super.mouseClicked(event);
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (!active || !visible || !isFocused()) return false;
        ReKey key = event.key();
        if (key == ReKey.SPACE) {
            if (!event.repeat()) listener.togglePlayback();
            return event.finish(true);
        }
        if (key == ReKey.LEFT || key == ReKey.RIGHT || key == ReKey.HOME || key == ReKey.END) {
            int tick = Math.clamp((int) Math.round(clock), 0, duration);
            if (key == ReKey.HOME) tick = 0;
            else if (key == ReKey.END) tick = duration;
            else tick = Math.clamp(tick + (key == ReKey.LEFT ? -1 : 1) * (event.modifiers().shift() ? 10 : 1), 0, duration);
            listener.seek(tick);
            return event.finish(true);
        }
        if (key == ReKey.ESCAPE) {
            super.onRelease(0, 0);
            setFocused(false);
            return event.finish(true);
        }
        return super.keyPressed(event);
    }
}
