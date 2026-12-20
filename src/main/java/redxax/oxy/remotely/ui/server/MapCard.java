package redxax.oxy.remotely.ui.server;

import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.AnimatedWidget;

final class MapCard implements AutoCloseable {
    private final Screen owner;
    private final PopupWidget panel;
    private final int width;
    private int limit;
    private boolean leftSide, above;

    static PopupWidget.Builder panel(String title, int width, Runnable dismiss) {
        return new PopupWidget.Builder(title).pos(0, 0).width(width).setMinSize(1, 1)
            .padding(5).topPadding(2).rowGap(4).setResizable(false).setAntiOutOfBound(false)
            .scrolling(true).setExpandWithDropdowns(true).onClose(dismiss);
    }

    MapCard(Screen owner, PopupWidget panel) {
        this.owner = owner;
        this.panel = panel;
        width = panel.getWidth();
        panel.setOwnerScreen(owner);
        panel.setAnimateLayoutPosition(false);
        panel.setVisible(false);
        owner.addDrawableChild(panel);
        FrameSchedule.request();
    }

    void place(double[] point, int gap) {
        int left = 5, top = 5, right = owner.getWidth() - 5, bottom = owner.getHeight() - 5;
        if (owner instanceof ServerMap map) {
            left += map.getTotalLeftSidePanelWidth();
            top += map.cardTop();
            right -= map.getTotalRightSidePanelWidth();
            bottom -= map.getTotalBottomSidePanelHeight();
        }
        if (point == null || !Double.isFinite(point[0]) || !Double.isFinite(point[1])
            || point[0] < left - 5 || point[0] > right + 5 || point[1] < top - 5 || point[1] > bottom + 5
            || right - left < 48 || bottom - top < 32) {
            panel.setVisible(false);
            return;
        }
        int w = Math.min(width, right - left);
        int x = (int) Math.round(point[0]), y = (int) Math.round(point[1]);
        int before = x - left, after = right - x;
        if (leftSide ? before < gap + w && after > before : after < gap + w && before > after) leftSide = !leftSide;
        int available = bottom - top;
        boolean vertical = Math.max(before, after) < gap + w;
        if (vertical) {
            int higher = y - top - gap, lower = bottom - y - gap;
            if (limit == 0 || Math.abs(higher - lower) > 24) above = higher > lower;
            available = Math.min(available, Math.max(54, above ? higher : lower));
        }
        if (limit != available || w != panel.getWidth()) {
            panel.setWidth(w);
            panel.fitContentHeight(limit == 0, available);
            limit = available;
        }
        int h = Math.min(limit, panel.getHeight());
        int px = vertical ? x - w / 2 : leftSide ? x - gap - w : x + gap;
        int py = vertical ? above ? y - gap - h : y + gap : y - h / 2;
        position(panel, Math.clamp(px + point[0] - x, left, right - w), Math.clamp(py + point[1] - y, top, bottom - h));
        panel.setVisible(true);
    }

    static void position(AnimatedWidget widget, double x, double y) {
        int left = (int) Math.round(x), top = (int) Math.round(y);
        if (widget.getX() != left || widget.getY() != top) widget.setPosition(left, top);
        widget.setRenderPositionAdjustment((float) (x - left), (float) (y - top));
    }

    @Override public void close() {
        owner.remove(panel);
    }
}
