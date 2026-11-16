package redxax.oxy.remotely.ui.collaboration;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;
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
        boolean rendersWorkspaceCursor(String sessionId);
        boolean graphCursorArea(int x, int y);
    }

    private PointerState projectedPointer;
    private Pointer projectedPosition;
    private boolean presented;
    private Screen screen;
    private String channel;
    private String participant;

    static boolean graphAnchor(JsonObject pointer) {
        if (pointer == null || pointer.has("overlay") || pointer.has("coordinatePath")) return false;
        JsonObject anchor = FlowJson.object(pointer, "anchor");
        return "graph".equals(FlowJson.string(anchor, "space", ""))
            && Math.abs(FlowJson.decimal(anchor, "x", Double.NaN)) <= 1_000_000_000
            && Math.abs(FlowJson.decimal(anchor, "y", Double.NaN)) <= 1_000_000_000;
    }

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
            Pointer pointer = CollaborationPresentation.resolvePointer(screen, input, channel, participant);
            if (pointer == null) { reset(); return false; }
            Pointer previous = null;
            if (presented && projectedPointer != null) {
                try { previous = input == projectedPointer ? pointer : CollaborationPresentation.resolvePointer(screen, projectedPointer, channel, participant); }
                catch (RuntimeException invalid) { }
            }
            if (!project(screen, pointer, previous, false, sampledAt, delta)) return false;
            projectedPointer = input;
            return true;
        } catch (RuntimeException invalid) { reset(); return false; }
    }

    public boolean project(Screen screen, Pointer pointer, Pointer previous, boolean stationary, long sampledAt, float delta) {
        if (pointer == null || !CollaborationPresentation.isPointerPublic(screen, pointer.x(), pointer.y())) { reset(); return false; }
        if (presented) {
            if (previous != null && projectedPosition != null) {
                Pointer translated = stationary ? pointer : previous;
                double dx = (double) translated.x() - projectedPosition.x();
                double dy = (double) translated.y() - projectedPosition.y();
                if (CollaborationPresentation.isPointerPublic(screen, (int) Math.round(x + dx), (int) Math.round(y + dy))) translate(dx, dy);
            }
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
