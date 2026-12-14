package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.model.PlayerHead;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.util.Identifier;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

public class PlayerHeadButton extends MountableButtonWidget {
    private static final Identifier DEFAULT_FACE = Identifier.icon("steve.png");
    private final PlayerHead head;
    private final Supplier<Identifier> face;
    private boolean hasPlayer;
    private boolean inViewport;

    public PlayerHeadButton(String name, List<AnimatedWidget> mounted, Runnable action) {
        this(name, mounted, action, null);
    }

    PlayerHeadButton(String name, List<AnimatedWidget> mounted, Runnable action, Supplier<Identifier> face) {
        super(name, "", "", mounted, action);
        this.face = face;
        head = face == null ? new PlayerHead() : null;
        if (face != null) setIcon(DEFAULT_FACE);
    }

    public void setHead(String name, UUID id) {
        if (head == null) return;
        boolean next = id != null || name != null && !name.isBlank();
        if (head.update(name, id) || next != hasPlayer) setIcon(next ? DEFAULT_FACE : null);
        hasPlayer = next;
    }

    public boolean inViewport() {
        return inViewport;
    }

    @Override
    protected void preparePaint(IDrawContext context, int mouseX, int mouseY, float delta) {
        if (!ScreenManager.getInstance().isWidgetCaptureRendering()) {
            ClipRect clip = context.visibleBounds();
            if (clip == null || clip.intersects(getVisualLeft(), getVisualTop(), getVisualRight(), getVisualBottom())) {
                inViewport = true;
                if (face != null) setIcon(face.get());
                else if (hasPlayer) setIcon(head.image());
            } else if (inViewport) onViewportExit();
        }
        super.preparePaint(context, mouseX, mouseY, delta);
    }

    @Override
    public void onViewportExit() {
        inViewport = false;
        if (head != null) head.release();
        if (hasPlayer || face != null) setIcon(DEFAULT_FACE);
    }

    @Override
    public void releasePaint() {
        onViewportExit();
        super.releasePaint();
    }

    @Override
    public void cleanup() {
        if (head != null) head.release();
        super.cleanup();
    }
}
