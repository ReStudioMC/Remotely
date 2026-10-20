package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.agent.AgentService;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;

import java.util.List;
import java.util.function.Supplier;

public final class AgentSetupScreen {
    private AgentSetupScreen() { }

    public static void open(Screen parent, RemotelyClient client) {
        client.getComposition().assistant(client).requestSetup();
    }

    public static List<Setting> preferences(Screen parent, Supplier<AgentService> services) {
        Setting agents = new Setting.Builder("Regen").build();
        MountableButtonWidget hint = new MountableButtonWidget.Builder("Choose An Agent In The Regen Panel")
                .description("Open Regen In A File, Server Or ReSync Studio To Install An Agent And Choose Its Provider")
                .build();
        hint.setEnableHoverColors(false);
        hint.setCursorHoverReactive(false);
        agents.setRows(List.of(new PopupRow.Builder("", hint).id("assistant").build()));
        return List.of(agents);
    }
}
