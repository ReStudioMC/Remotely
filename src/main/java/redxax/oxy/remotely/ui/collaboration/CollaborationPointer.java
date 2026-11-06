package redxax.oxy.remotely.ui.collaboration;

import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.collaboration.CollaborationPresentation;
import restudio.rescreen.ui.collaboration.CollaborationPresentation.Pointer;
import restudio.rescreen.ui.collaboration.CollaborationPresentation.PointerState;
import restudio.rescreen.ui.core.Screen;

import java.util.Objects;

public class CollaborationPointer extends CollaborationPoint {
    public interface Surface {
        Screen collaborationPointerScreen();
        String collaborationPointerChannel();
    }

    private PointerState projectedPointer;
    private Pointer projectedPosition;
    private boolean presented;
    private Screen screen;
    private String channel;
    private String participant;

    public boolean presented() { return presented; }

    public void reset() {
        presented = false;
        projectedPointer = null;
        projectedPosition = null;
        screen = null;
        channel = null;
        participant = null;
    }

    public boolean resolve(Screen screen, PointerState input, String channel, String participant, long sampledAt, float delta) {
        if (this.screen != screen || !Objects.equals(this.channel, channel) || !Objects.equals(this.participant, participant)) reset();
        this.screen = screen;
        this.channel = channel;
        this.participant = participant;
        try {
            PointerState shown = input;
            Pointer pointer = CollaborationPresentation.resolvePointer(screen, shown, channel, participant);
            if (pointer == null && presented && projectedPointer != null) {
                shown = projectedPointer;
                pointer = CollaborationPresentation.resolvePointer(screen, shown, channel, participant);
            }
            if (pointer == null) { reset(); return false; }
            Pointer previous = null;
            if (presented && projectedPointer != null) {
                try { previous = shown == projectedPointer ? pointer : CollaborationPresentation.resolvePointer(screen, projectedPointer, channel, participant); }
                catch (RuntimeException invalid) { }
            }
            if (!project(screen, pointer, previous, projectedPointer != null && shown.sameInputPosition(projectedPointer), sampledAt, delta)) return false;
            projectedPointer = shown;
            return true;
        } catch (RuntimeException invalid) { reset(); return false; }
    }

    public boolean project(Screen screen, Pointer pointer, Pointer previous, boolean stationary, long sampledAt, float delta) {
        if (pointer == null || !CollaborationPresentation.isPointerPublic(screen, pointer.x(), pointer.y())) { reset(); return false; }
        if (presented && projectedPosition != null && previous != null) {
            Pointer translated = stationary ? pointer : previous;
            double dx = (double) translated.x() - projectedPosition.x();
            double dy = (double) translated.y() - projectedPosition.y();
            if (CollaborationPresentation.isPointerPublic(screen, (int) Math.round(x + dx), (int) Math.round(y + dy))) translate(dx, dy);
            else start(pointer.x(), pointer.y());
            target(pointer.x(), pointer.y(), sampledAt);
        } else start(pointer.x(), pointer.y());
        presented = true;
        projectedPosition = pointer;
        update(delta);
        if (!CollaborationPresentation.isPointerPublic(screen, (int) Math.round(x), (int) Math.round(y))) start(pointer.x(), pointer.y());
        if (!settled()) FrameSchedule.animate();
        return true;
    }
}
