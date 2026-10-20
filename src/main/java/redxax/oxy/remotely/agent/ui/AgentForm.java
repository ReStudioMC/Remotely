package redxax.oxy.remotely.agent.ui;

import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

final class AgentForm {
    enum Role { PRIMARY, SECONDARY }

    private String title;
    private List<PopupRow> rows = List.of();
    private List<AnimatedButton> actions = List.of();
    private Runnable onClose;
    private long revision;
    private boolean visible = true;

    private AgentForm(String title) { this.title = Objects.requireNonNull(title, "title"); }

    String getTitle() { return title; }
    List<PopupRow> getRows() { return rows; }
    List<AnimatedButton> getTitleActions() { return actions; }
    long revision() { return revision; }
    boolean isVisible() { return visible; }

    void setTitle(String value) {
        if (title.equals(value)) return;
        title = Objects.requireNonNull(value, "title");
        revision++;
    }

    void setRows(Collection<PopupRow> values) {
        List<PopupRow> next = List.copyOf(values);
        if (rows.equals(next)) return;
        rows = next;
        revision++;
    }

    AgentForm addRow(String id, Widget... widgets) { return addRow(id, "", widgets); }

    AgentForm addRow(String id, String label, Widget... widgets) {
        List<PopupRow> next = new ArrayList<>(rows);
        next.add(new PopupRow.Builder(label, widgets).id(id).build());
        setRows(next);
        return this;
    }

    void setVisible(boolean value) {
        if (visible == value) return;
        visible = value;
        revision++;
    }

    void hide() {
        if (!visible) return;
        setVisible(false);
        if (onClose != null) onClose.run();
    }

    void hideImmediately() { hide(); }

    static final class Builder {
        private final AgentForm form;
        private final List<AnimatedButton> actions = new ArrayList<>();

        Builder(String title) { form = new AgentForm(title); }

        Builder addRow(String id, Widget... widgets) { return addRow(id, "", widgets); }

        Builder addRow(String id, String label, Widget... widgets) {
            form.addRow(id, label, widgets);
            return this;
        }

        Builder addTitleAction(String label, Runnable action, Role role) {
            actions.add(new AnimatedButton.Builder().label(label).onClick(action)
                    .accentType(ThemeManager.getAccent(role == Role.PRIMARY ? "nice" : "calm"))
                    .animateElevation(false).animateLayout(false).size(100, 18).build());
            return this;
        }

        Builder onClose(Runnable action) { form.onClose = action; return this; }

        AgentForm build() {
            form.actions = List.copyOf(actions);
            return form;
        }
    }
}
