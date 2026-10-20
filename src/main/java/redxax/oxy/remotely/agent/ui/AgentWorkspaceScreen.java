package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.agent.AgentService;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.settings.Setting;

import java.util.List;
import java.util.function.Supplier;

public final class AgentWorkspaceScreen {
    private AgentWorkspaceScreen() {}

    public static void open(Screen parent, RemotelyClient client) { AgentSetupScreen.open(parent, client); }


    public static List<Setting> preferences(Screen parent, Supplier<AgentService> services, RemotelyConfigStore config) {
        return AgentSetupScreen.preferences(parent, services);
    }
}
