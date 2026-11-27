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

public class PlayerHeadButton extends MountableButtonWidget {
    private static final Identifier DEFAULT_FACE = Identifier.icon("steve.png");
    private final PlayerHead head = new PlayerHead();
    private boolean hasPlayer;
    private boolean inViewport;

    public PlayerHeadButton(String name, List<AnimatedWidget> mounted, Runnable action) {
        super(name, "", "", mounted, action);
    }

    public void setHead(String name, UUID id) {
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
                if (hasPlayer) setIcon(head.image());
            } else if (inViewport) onViewportExit();
        }
        super.preparePaint(context, mouseX, mouseY, delta);
    }

    @Override
    public void onViewportExit() {
        inViewport = false;
        head.release();
        if (hasPlayer) setIcon(DEFAULT_FACE);
    }

    @Override
    public void releasePaint() {
        onViewportExit();
        super.releasePaint();
    }

    @Override
    public void cleanup() {
        head.release();
        super.cleanup();
    }
}
