package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.network.NetworkMember;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.layout.FreeLayout;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingWidgetFactory;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

final class NetworkSharingEditor extends Container {
    private final Container owner;
    private final TitledRowWidget header;
    private final TextInputWidget name;
    private final Container targets = column("sharing-targets");
    private final Container options = column("sharing-options");
    private final Setting servers;
    private final Map<String, ToggleWidget> choices = new LinkedHashMap<>();
    private final SquareButtonWidget advanced;
    private final Runnable close;
    private AnimatedWidget content;
    private Runnable commit;
    private boolean expanded;
    private int lastX = Integer.MIN_VALUE;
    private int lastY;
    private int lastWidth;
    private int lastHeight;

    NetworkSharingEditor(Container owner, String value, List<NetworkMember> members, Function<NetworkMember, String> display,
                         Set<String> selected, AnimatedWidget source, Runnable close, Runnable delete) {
        super("network-sharing-editor", 0, 0, owner.getEffectiveWidth() - 8, Math.max(130, owner.getContentHeight() - 8));
        this.owner = owner;
        this.close = close;
        layout(new FreeLayout()).padding(0).backgroundDrawing(false).enableSelecting(false).setAnimateLayout(false);
        name = new TextInputWidget.Builder().text(value).placeholder("File Sync").maxLength(64).size(128, 18).build();
        advanced = button("settings.png", "Advanced Settings", this::toggleAdvanced);
        SquareButtonWidget apply = button("checkmark.png", "Apply To Network Draft", this::apply);
        SquareButtonWidget cancel = button("close.png", "Cancel Changes", close);
        AnimatedWidget[] controls;
        if (delete == null) {
            controls = new AnimatedWidget[]{source, advanced, cancel, apply};
        } else {
            SquareButtonWidget remove = button("delete.png", "Remove File Sync", () -> run(delete));
            remove.setAccent(ThemeManager.getAccent("danger"));
            controls = new AnimatedWidget[]{source, advanced, remove, cancel, apply};
        }
        header = new TitledRowWidget.Builder().gap(3).addField("File Sync", name)
                .addField("Browse Files On", "Select A Server To Browse Its Files",
                        new TitledRowWidget.FieldOptions().minWidth(170).weight(1.7f), controls).build();
        Setting.Builder participants = new Setting.Builder("Servers");
        for (NetworkMember member : members) {
            ToggleWidget included = new ToggleWidget.Builder().toggled(selected.contains(member.nodeId())).onChange(this::updateCount).build();
            choices.put(member.nodeId(), included);
            String description = member.routeName() + " · Port " + member.port();
            participants.addRow(toggleRow(display.apply(member), description, included));
        }
        servers = participants.build();
        servers.fitContentHeight();
        targets.addWidget(servers);
        updateCount();
        beginBatchAdd();
        addWidget(header);
        addWidget(targets);
        addWidget(options);
        options.setVisible(false);
        endBatchAdd();
    }

    static PopupWidget.PopupRow toggleRow(String title, String description, ToggleWidget toggle) {
        MountableButtonWidget row = new MountableButtonWidget.Builder(title).description(description).addWidget(toggle).onClick(toggle::toggle).build();
        row.setHint(description);
        return new PopupWidget.PopupRow.Builder("", row).build();
    }

    static PopupWidget.PopupRow fieldRow(String id, String title, String description, AnimatedWidget control) {
        int preferred = control.getWidth();
        MountableButtonWidget row = new MountableButtonWidget(title, "", description, List.of(control), null) {
            @Override
            protected void layoutMountedWidgets() {
                widthPaint(control, Math.min(preferred, SettingWidgetFactory.controlWidth(this, control, 0)));
            }
        };
        row.setHint(description);
        return new PopupWidget.PopupRow.Builder("", row).id(id).build();
    }

    private static SquareButtonWidget button(String icon, String hint, Runnable action) {
        return new SquareButtonWidget.Builder().identifier(Identifier.icon(icon)).hint(hint).size(18, 18).animateElevation(false).onClick(action).build();
    }

    private static Container column(String id) {
        return new Container(id, 0, 0, 220, 180).layout(new ManagedLayout()).columns(1).padding(2).verticalSpacing(3)
                .scrolling(true).scrollbarInside(true).backgroundDrawing(false).enableSelecting(false);
    }

    String name() {
        return name.getText().trim();
    }

    Set<String> selected() {
        Set<String> nodes = new LinkedHashSet<>();
        choices.forEach((node, toggle) -> {
            if (toggle.getValue()) nodes.add(node);
        });
        return nodes;
    }

    void onApply(Runnable action) {
        commit = action;
    }

    boolean apply() {
        return run(commit);
    }

    private boolean run(Runnable action) {
        try {
            action.run();
            close.run();
            return true;
        } catch (IllegalArgumentException | IllegalStateException error) {
            new Notification("Check Sharing Settings", error.getMessage(), Notification.Type.WARN);
            return false;
        }
    }

    void content(AnimatedWidget widget) {
        if (content != null) removeWidget(content);
        content = widget;
        widget.setVisible(!expanded);
        addWidget(widget);
        arrange();
    }

    void addOptions(Setting setting) {
        setting.fitContentHeight();
        options.addWidget(setting);
    }

    void addSummary(Setting setting) {
        setting.fitContentHeight();
        targets.addWidget(setting);
    }

    void filter(String query) {
        filterColumn(targets, query);
        filterColumn(options, query);
    }

    private static void filterColumn(Container container, String query) {
        for (AnimatedWidget widget : container.getWidgets()) {
            if (widget instanceof Setting setting) setting.filter(query);
        }
        container.updateWidgetPositions();
        container.resetScroll();
    }

    private void updateCount() {
        servers.setTitleBadge(selected().size() + " / " + choices.size());
    }

    void back() {
        if (expanded) toggleAdvanced();
        else close.run();
    }

    private void toggleAdvanced() {
        expanded = !expanded;
        advanced.setSelected(expanded);
        advanced.setHint(expanded ? "Back To Selection" : "Advanced Settings");
        if (content != null) content.setVisible(!expanded);
        options.setVisible(expanded);
        arrange();
    }

    @Override
    public void tick() {
        int height = Math.max(130, owner.getContentHeight() - 8);
        if (getHeight() != height) setHeight(height);
        if (getX() != lastX || getY() != lastY || getWidth() != lastWidth || getHeight() != lastHeight) arrange();
        super.tick();
    }

    private void arrange() {
        lastX = getX();
        lastY = getY();
        lastWidth = getWidth();
        lastHeight = getHeight();
        header.setPosition(lastX, lastY);
        header.setWidth(lastWidth);
        int right = Math.min(256, Math.max(110, lastWidth * 36 / 100));
        int left = Math.max(80, lastWidth - right - 4);
        int top = lastY + header.getHeight() + 4;
        int body = Math.max(1, lastY + lastHeight - top);
        place(targets, lastX + left + 4, top, right, body);
        place(options, lastX, top, left, body);
        if (content != null) place(content, lastX, top, left, body);
        updateWidgetPositions();
    }

    private static void place(AnimatedWidget widget, int x, int y, int width, int height) {
        widget.setPosition(x, y);
        widget.setSize(width, height);
        if (widget instanceof Container container) container.updateWidgetPositions();
    }
}
