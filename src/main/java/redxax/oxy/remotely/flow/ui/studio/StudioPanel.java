package redxax.oxy.remotely.flow.ui.studio;

import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.RowWidget;

import java.util.List;
import java.util.Objects;

public class StudioPanel {
    public enum Placement {
        LEFT,
        RIGHT
    }

    private final ReScreen screen;
    private final SidePanel sidePanel;
    private RowWidget toolbarRow;
    private IconButton identity;
    private String identityIcon = "";

    public StudioPanel(ReScreen screen, String id) {
        this(screen, id, true);
    }

    public StudioPanel(ReScreen screen, String id, boolean renderedByOwner) {
        this.screen = screen;
        this.sidePanel = screen.createSidePanel(id).collapsible("Studio Panel");
        if (renderedByOwner) sidePanel.renderedByOwner();
        sidePanel.right()
            .minWidth(ReSyncStudioPanelState.MIN_WIDTH)
            .widthAtMinimum();
        container()
            .layout(new ManagedLayout())
            .columns(1)
            .padding(ReSyncStudioPanelState.DEFAULT_PADDING)
            .reflowAnimation(false)
            .scrolling(true)
            .enableSelecting(false);
    }

    public SidePanel sidePanel() {
        return sidePanel;
    }

    private Container container() {
        return sidePanel.container();
    }

    public StudioPanel required() {
        sidePanel.required();
        return this;
    }

    public StudioPanel collapsible(String label) {
        sidePanel.collapsible(label);
        return this;
    }

    public StudioPanel dismissible(String label) {
        sidePanel.dismissible(label);
        return this;
    }

    public StudioPanel placement(Placement placement) {
        if (placement == Placement.LEFT) {
            sidePanel.left();
        } else {
            sidePanel.right();
        }
        return this;
    }

    public StudioPanel left() {
        return placement(Placement.LEFT);
    }

    public StudioPanel right() {
        return placement(Placement.RIGHT);
    }

    public StudioPanel padding(int padding) {
        sidePanel.padding(padding);
        return this;
    }

    public StudioPanel horizontalOffset(int offset) {
        sidePanel.horizontalOffset(offset);
        return this;
    }

    public StudioPanel layout() {
        int top = top();
        int bottomReserve = bottomReserve();
        int panelHeight = Math.max(120, screen.getHeight() - top - bottomReserve);
        sidePanel.y(top).height(panelHeight);
        return this;
    }

    public StudioPanel show() {
        sidePanel.show();
        return this;
    }

    public StudioPanel title(String title) {
        return title(title, identityIcon.isBlank() ? "resources.png" : identityIcon);
    }

    public StudioPanel title(String title, String iconPath) {
        toolbarRow();
        identity.setMessage(title == null ? "" : title);
        String icon = iconPath == null || iconPath.isBlank() ? "resources.png" : iconPath;
        if (!Objects.equals(identityIcon, icon)) {
            identityIcon = icon;
            identity.setIcon(icon);
        }
        return this;
    }

    public StudioPanel headerAction(AnimatedWidget action) {
        int width = action.getWidth();
        RowWidget row = toolbarRow();
        row.addWidget(action);
        row.setFixedWidth(action, () -> width);
        return this;
    }

    private RowWidget toolbarRow() {
        if (toolbarRow == null) {
            identity = new IconButton.Builder().size(1, 28).iconSize(24).centered(false).scissorText(true)
                .active(false).flat(true).transparent(true).enableHoverColors(false).entranceAnimation(false).build();
            identity.setCursorHoverReactive(false);
            toolbarRow = new RowWidget.Builder().size(1, 28).padding(4).addWidget(identity).entranceAnimation(false).build();
            sidePanel.toolbarRows(toolbarRow);
        }
        return toolbarRow;
    }

    public StudioPanel hide() {
        sidePanel.hide();
        return this;
    }

    public void prepareOwnerPaint(IDrawContext context, int mouseX, int mouseY, float delta) {
        layout();
        sidePanel.prepareOwnerPaint(context, mouseX, mouseY, delta, null);
    }

    public void paintPrepared(IDrawContext context, int mouseX, int mouseY, float delta) {
        sidePanel.paintPrepared(context, mouseX, mouseY, delta);
    }

    public void renderHintOverlay(IDrawContext context) {
        if (!sidePanel.isVisible()) {
            return;
        }
        container().renderHintOverlay(context);
    }

    public int rowWidth() {
        return Math.max(ReSyncStudioPanelState.MIN_ROW_WIDTH, sidePanel.getConfiguredWidth() - 2 * container().getPadding());
    }

    private int top() {
        if (screen instanceof StudioInfiniteScreen infiniteScreen) {
            return infiniteScreen.studioPanelTop();
        }
        return screen.header().headerSize + 5;
    }

    private int bottomReserve() {
        if (screen instanceof StudioInfiniteScreen infiniteScreen) {
            return Math.max(0, infiniteScreen.studioPanelBottomReserve());
        }
        return 8;
    }

    public void setContent(List<? extends PanelContent.Item> items) {
        setContent(items, true);
    }

    public void setContent(List<? extends PanelContent.Item> items, boolean preserveScroll) {
        sidePanel.content().setItems(items, preserveScroll);
    }

    public StudioPanel loading(String title) {
        setContent(List.of(new PanelContent.Entry(PanelContent.caption(title, rowWidth()))));
        return this;
    }

    public List<AnimatedWidget> widgets() {
        return container().getWidgets();
    }

    public long revision() {
        return sidePanel.content().revision();
    }

    public void clear() {
        sidePanel.content().clear();
    }

    public void reveal(Widget widget) {
        sidePanel.content().reveal(widget);
    }

    public void relayout() {
        container().updateWidgetPositions();
    }

    public float scrollOffset() {
        return container().getScrollOffset();
    }

    public void scrollTo(float offset) {
        container().setScrollOffset(offset);
    }

    public void resetScroll() {
        container().resetScroll();
    }
}
