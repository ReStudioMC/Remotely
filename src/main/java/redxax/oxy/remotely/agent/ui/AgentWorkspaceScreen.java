package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.RemotelyClient;
import restudio.rescreen.ui.core.Screen;

public final class AgentWorkspaceScreen {
    private AgentWorkspaceScreen() {}

    public static void open(Screen parent, RemotelyClient client) { AgentSetupScreen.open(parent, client); }
}
