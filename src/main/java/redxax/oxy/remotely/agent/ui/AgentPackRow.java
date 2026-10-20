package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.AgentToggles.Mode;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;

import java.util.List;
import java.util.function.Consumer;

final class AgentPackRow {
    private final DropDownWidget<Mode> choice;
    private final MountableButtonWidget widget;
    private boolean updating = true;

    AgentPackRow(String title, Consumer<Mode> changed) {
        choice = new DropDownWidget.Builder<>(List.of(Mode.DISABLED, Mode.ASK, Mode.ENABLED))
                .displayFunction(AgentPackRow::label)
                .emptyText("Choose")
                .selectedItem(Mode.ENABLED)
                .onSelectionChanged(mode -> {
                    if (!updating && mode != null) changed.accept(mode);
                })
                .size(70, 18)
                .build();
        choice.entranceAnimationEnabled = false;
        choice.setOverlayOnly(true);
        widget = new MountableButtonWidget.Builder(title).build();
        widget.entranceAnimationEnabled = false;
        widget.setEnableHoverColors(false);
        widget.setCursorHoverReactive(false);
        widget.addMountedWidget(choice);
        updating = false;
    }

    MountableButtonWidget widget() {
        return widget;
    }

    void update(String title, String description, Mode selected, Mode effective, boolean editable, String reason) {
        updating = true;
        try {
            if (choice.getSelectedItem() != selected) choice.setSelectedItem(selected);
            choice.setActive(editable);
            widget.setActive(true);
            choice.setHint(reason);
            widget.setName(title);
            widget.setMessage(title);
            widget.setDescription(description);
            widget.setHiddenText(effective == selected ? "" : "Works As " + label(effective));
            widget.setHint(reason.isBlank() ? description : reason);
        } finally {
            updating = false;
        }
    }

    static String label(Mode mode) {
        return switch (mode) {
            case DISABLED -> "Off";
            case ASK -> "Ask";
            case ENABLED -> "On";
        };
    }
}
