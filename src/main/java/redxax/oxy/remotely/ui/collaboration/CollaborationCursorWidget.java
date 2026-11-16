package redxax.oxy.remotely.ui.collaboration;

import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.util.Identifier;

import java.util.List;
import java.util.Objects;

import static restudio.rescreen.config.Config.mouseSize;
import static restudio.rescreen.config.Config.shadow;
import static restudio.rescreen.config.Config.tailSize;
import static restudio.rescreen.render.TextRenderer.tr;

public final class CollaborationCursorWidget {
    private static final int CURSOR_SIZE = (int) mouseSize + 2;
    private static final int AVATAR_INSET = 2;
    private static final int TAIL_OFFSET = 4;
    private static final int TYPING_WIDTH = 24;
    private final IconButton main = new IconButton.Builder().size(CURSOR_SIZE, CURSOR_SIZE).iconSize(Math.max(1, CURSOR_SIZE - AVATAR_INSET * 2))
        .iconPadding(AVATAR_INSET + 1).centered(true).animateLayout(false)
        .entranceCorner(AnimatedWidget.EntranceCorner.CENTER).active(false).build();
    private final AnimatedButton tail = new AnimatedButton.Builder().size((int) tailSize, (int) tailSize)
        .animateLayout(false).enableHoverColors(false)
        .entranceCorner(AnimatedWidget.EntranceCorner.CENTER).active(true).build();
    private final AnimatedButton label = new AnimatedButton.Builder().size(80, 15).animateLayout(false).enableHoverColors(false)
        .entranceCorner(AnimatedWidget.EntranceCorner.CENTER).active(false).build();
    private final CollaborationActivityWidget activity;
    private Identifier avatarId;
    private String name = "";
    private int color;
    private boolean closed;

    public CollaborationCursorWidget(int maxMessageWidth) {
        activity = new CollaborationActivityWidget(maxMessageWidth);
        main.setCursorHoverReactive(false);
        tail.setCursorHoverReactive(false);
        label.setCursorHoverReactive(false);
    }

    public void update(String nextName, int nextColor, Identifier nextAvatar,
                       List<CollaborationActivityWidget.Message> messages, boolean typing) {
        Accent accent = CollaborationVisuals.accent(nextColor);
        tail.accentType = accent;
        if (!Objects.equals(name, nextName) || color != nextColor) {
            name = nextName != null ? nextName : "Collaborator";
            color = nextColor;
            main.accentType = accent;
            label.accentType = accent;
        }
        activity.update(messages, typing, accent);
        if (!Objects.equals(avatarId, nextAvatar)) {
            avatarId = nextAvatar;
            main.setIcon(nextAvatar);
        }
    }

    public void tick() {
        main.tick();
        tail.tick();
        label.tick();
        activity.tick();
    }

    public void close() {
        closed = true;
        WidgetCleanup.cleanup(main);
        WidgetCleanup.cleanup(tail);
        WidgetCleanup.cleanup(label);
        activity.close();
    }

    public void render(IDrawContext context, int x, int y, int screenWidth, int screenHeight) {
        context.drawCursorOverlay(overlay -> {
            if (closed) return;
            overlay.pushScissorState();
            try {
                boolean depth = overlay.disableDepthTest();
                try {
                    overlay.clearScissor();
                    draw(overlay, x, y, screenWidth, screenHeight);
                } finally { overlay.restoreDepthTest(depth); }
            } finally { overlay.popScissorState(); }
        });
    }

    private void draw(IDrawContext context, int x, int y, int screenWidth, int screenHeight) {
        boolean inlineTyping = activity.showsTyping();
        int typingWidth = inlineTyping ? TYPING_WIDTH : 0;
        int labelWidth = Math.max(18, tr.getWidth(name) + 8) + typingWidth;
        label.setWidth(labelWidth);
        int labelX = Math.clamp(x + CURSOR_SIZE + 4, 0, Math.max(0, screenWidth - labelWidth));
        int labelY = Math.clamp(y + CURSOR_SIZE + 1, 0, Math.max(0, screenHeight - label.getHeight()));
        main.setPosition(x, y);
        tail.setPosition(main.getX() + CURSOR_SIZE / 2 + TAIL_OFFSET,
            main.getY() + CURSOR_SIZE / 2 + TAIL_OFFSET);
        label.setPosition(labelX, labelY);
        tail.render(context, x, y, 0);
        main.render(context, x, y, 0);
        label.render(context, x, y, 0);
        context.drawText(name, labelX + 4, labelY + (label.getHeight() - ITextRenderer.fontHeight) / 2 + 1,
            ThemeManager.getColor(ThemeColor.text), shadow);
        if (inlineTyping) {
            activity.renderInline(context, labelX + label.getWidth() - typingWidth, labelY, typingWidth, label.getHeight());
        }
        if (activity.hasMessages()) {
            int desiredAnchorY = labelY + label.getHeight() - 1;
            int activityAnchorY = Math.clamp(desiredAnchorY, 0,
                Math.max(0, screenHeight - activity.getHeight()));
            activity.renderMessages(context, labelX + label.getWidth(), activityAnchorY, true, screenWidth);
        }
    }
}
