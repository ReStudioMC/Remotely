package redxax.oxy.remotely.agent.ui;

import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.settings.SettingWidgetFactory;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.render.TextRenderer;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

final class AgentPane {
    private final Map<PopupRow, Fields> fields = new IdentityHashMap<>();
    private final Map<Widget, Boolean> admitted = new IdentityHashMap<>();
    private final IntSupplier width;
    private AgentForm form;
    private RowWidget formActions;
    private List<PopupRow> rows = List.of();
    private List<AnimatedWidget> shown = List.of();
    private List<TextAreaWidget> editors = List.of();
    private long formRevision = Long.MIN_VALUE;
    private long revision;
    private boolean reset;
    private String title = "";

    AgentPane(IntSupplier width) { this.width = width; }

    static IconButton icon(String path, String hint, Runnable action) {
        return new IconButton.Builder().imagePath(path).iconSize(16).hint(hint).onClick(action).size(18, 18)
                .animateLayout(false).animateElevation(false).roundedCorners(false).entranceAnimation(false).collaboration(false).build();
    }

    static MountableButtonWidget field(String name, String detail, AnimatedWidget control) {
        if (control instanceof DropDownWidget<?> dropdown) dropdown.setOverlayOnly(true);
        MountableButtonWidget row = new MountableButtonWidget(name, "", detail, List.of(control), null) {
            @Override
            protected void layoutMountedWidgets() {
                if (!(control instanceof IconButton || control instanceof SquareButtonWidget)) {
                    widthPaint(control, SettingWidgetFactory.controlWidth(this, control, 0));
                }
            }
        };
        row.entranceAnimationEnabled = false;
        row.setAnimateLayout(false);
        row.setEnableHoverColors(false);
        row.setCursorHoverReactive(false);
        return row;
    }

    List<AnimatedWidget> widgets() { return shown; }
    long revision() { return revision; }
    boolean takeReset() { boolean value = reset; reset = false; return value; }

    void bind(String title, List<PopupRow> values) {
        boolean changed = form != null || !this.title.equals(title);
        if (form != null) retireForm();
        form = null;
        formRevision = Long.MIN_VALUE;
        this.title = title;
        replaceRows(values);
        if (changed) reset = true;
        sync();
    }

    void bind(AgentForm value) {
        boolean changed = form != value;
        if (form != null && changed) retireForm();
        form = value;
        if (changed) {
            formActions = new RowWidget.Builder().padding(4).size(200, 18).animateLayout(false).entranceAnimation(false).build();
            for (AnimatedButton action : value.getTitleActions()) {
                formActions.addWidget(action);
                formActions.setFixedWidth(action, () -> Math.min(TextRenderer.cachedWidth(action.getMessage()) + 12,
                        Math.max(1, (width.getAsInt() - Math.max(0, value.getTitleActions().size() - 1) * 4) / Math.max(1, value.getTitleActions().size()))));
            }
        }
        form.setVisible(true);
        title = value.getTitle();
        replaceRows(value.getRows());
        formRevision = value.revision();
        if (changed) reset = true;
        sync();
    }

    boolean finished() { return form != null && !form.isVisible(); }
    boolean reviewing() { return form != null; }

    void retire() {
        if (form != null) retireForm();
        form = null;
        replaceRows(List.of());
        publish(List.of());
    }

    private void retireForm() {
        AgentForm previous = form;
        form = null;
        previous.getTitleActions().forEach(this::forget);
        formActions = null;
        previous.hide();
    }

    private void replaceRows(List<PopupRow> next) {
        if (rows.equals(next)) return;
        Set<PopupRow> retained = Set.copyOf(next);
        for (PopupRow row : rows) {
            if (retained.contains(row)) continue;
            fields.remove(row);
            row.getWidgets().forEach(this::forget);
        }
        rows = next;
    }

    private void forget(Widget widget) {
        admitted.remove(widget);
        if (widget instanceof WidgetComposite composite) composite.getChildWidgets().forEach(this::forget);
    }

    private void admit(Widget widget) {
        if (admitted.putIfAbsent(widget, true) != null) return;
        if (widget instanceof AnimatedWidget animated) {
            animated.setAnimateLayout(false);
            animated.entranceAnimationEnabled = false;
        }
        if (widget instanceof DropDownWidget<?> dropdown) dropdown.setOverlayOnly(true);
        if (widget instanceof WidgetComposite composite) composite.getChildWidgets().forEach(this::admit);
    }

    private void sync() {
        List<AnimatedWidget> next = new ArrayList<>();
        for (PopupRow row : rows) {
            if (!row.visible) continue;
            List<Widget> values = row.getWidgets();
            if (values.stream().noneMatch(Widget::isVisible)) continue;
            values.forEach(this::admit);
            boolean named = !row.getLabel().isBlank();
            if (values.size() == 1 && values.getFirst() instanceof AnimatedWidget animated && !named
                    && !(animated instanceof AnimatedButton || animated instanceof IconButton || animated instanceof ToggleWidget || animated instanceof SquareButtonWidget)) {
                next.add(animated);
                continue;
            }
            Fields previous = fields.get(row);
            if (previous == null || !previous.widgets().equals(values) || previous.named() != named) {
                AnimatedWidget wrapper;
                if (named && values.size() == 1 && values.getFirst() instanceof AnimatedWidget control) {
                    wrapper = field(row.getLabel(), row.getDescription(), control);
                } else {
                    RowWidget group = new RowWidget.Builder().padding(4).size(SettingWidgetFactory.UNIFORM_CONTROL_WIDTH, 18)
                            .animateLayout(false).entranceAnimation(false).build();
                    for (Widget widget : values) {
                        group.addWidget(widget);
                        if (widget instanceof IconButton) group.setFixedWidth(widget, () -> 18);
                        else if (widget instanceof AnimatedButton button) {
                            group.setFixedWidth(button, () -> Math.min(width.getAsInt(), TextRenderer.cachedWidth(button.getMessage()) + 12));
                        }
                    }
                    wrapper = named ? field(row.getLabel(), row.getDescription(), group) : group;
                }
                previous = new Fields(values, wrapper, named);
                fields.put(row, previous);
            }
            if (previous.row() instanceof MountableButtonWidget setting) {
                setting.setName(row.getLabel());
                String description = row.getDescription();
                if (description.isBlank() && values.getFirst() instanceof AnimatedWidget control && !(control instanceof IconButton)) description = control.getHint();
                setting.setDescription(description);
            }
            next.add(previous.row());
        }
        if (form != null) {
            for (AnimatedButton action : form.getTitleActions()) admit(action);
            if (formActions != null && !form.getTitleActions().isEmpty()) next.add(formActions);
        }
        publish(next);
    }

    private void publish(List<AnimatedWidget> next) {
        if (next.equals(shown)) return;
        shown = List.copyOf(next);
        List<TextAreaWidget> found = new ArrayList<>();
        for (AnimatedWidget widget : shown) if (widget instanceof TextAreaWidget editor) found.add(editor);
        editors = List.copyOf(found);
        revision++;
    }

    void tick() {
        if (form != null && formRevision != form.revision()) {
            formRevision = form.revision();
            replaceRows(form.getRows());
            title = form.getTitle();
        }
        sync();
    }

    void fit(int available, int gap) {
        if (editors.isEmpty()) return;
        int used = 0;
        for (AnimatedWidget widget : shown) if (widget.isVisible()) used += widget.getHeight() + gap;
        int slack = available - used;
        if (slack == 0) return;
        int share = slack / editors.size();
        for (TextAreaWidget editor : editors) {
            int next = Math.max(44, editor.getHeight() + share);
            if (next != editor.getHeight()) editor.setHeight(next);
        }
    }

    private record Fields(List<Widget> widgets, AnimatedWidget row, boolean named) {}
}
