package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;

public class BanPlayerPopup extends PopupWidget {

    public BanPlayerPopup(Screen parent, UnifiedPlayer player, PlayerManagerController controller) {
        super(0, 0, 350, 200, "Ban " + player.getName());
        setLayer(500);

        resizable = true;

        var ref = new Object() {
            TextInputWidget reasonInput = new TextInputWidget.Builder().placeholder("Reason for ban").build();
            boolean busy;
        };
        ToggleWidget ipBanToggle = new ToggleWidget.Builder().toggled(false).build();
        Runnable banAction = () -> {
            if (ref.busy) return;
            ref.busy = true;
            String reason = ref.reasonInput.getText();
            boolean ipBan = ipBanToggle.getValue();
            controller.banPlayer(player, reason, ipBan).whenComplete((result, failure) -> parent.execute(() -> {
                if (failure != null) { ref.busy = false; return; }
                if (result != null && result.success()) {
                    hide();
                    new Notification.Builder().message(player.getName() + " Has Been Banned").type(Notification.Type.SUCCESS).action("Unban", () -> controller.unbanPlayer(player)).build();
                } else if (result != null && (result.outcome() == PlayerActionResult.Outcome.SUBMITTED || result.outcome() == PlayerActionResult.Outcome.UNKNOWN)) {
                    hide();
                } else {
                    ref.busy = false;
                    String title = result == null ? "Outcome Unknown" : switch (result.outcome()) {
                        case DENIED -> "Ban Denied";
                        case UNAVAILABLE -> "Ban Unavailable";
                        case CONFLICT -> "Player State Changed";
                        default -> "Ban Failed";
                    };
                    String detail = result == null ? "Refresh Before Trying Again" : result.reason().isBlank() ? "The Server Did Not Confirm The Ban" : result.reason();
                    Notification.error(title, detail, failure);
                }
            }));
        };
        ref.reasonInput = new TextInputWidget.Builder().placeholder("Reason for ban").onEnter(banAction).build();

        addRow("Reason", ref.reasonInput);
        if (player.getIp().getValue() != null && !player.getIp().getValue().isEmpty()) {
            addRow(new PopupWidget.PopupRow.Builder("IP Ban", ipBanToggle).contentWidth().build());
        }

        addTitleAction("Confirm Ban", banAction, PopupWidget.TitleActionRole.DESTRUCTIVE);

        parent.addDrawableChild(this);
        this.show();
    }
}
