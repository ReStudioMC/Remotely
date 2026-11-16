package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.RemotelyClient;
import restudio.rescreen.ui.core.Screen;

public final class AgentSetupScreen {
    private AgentSetupScreen() { }

    public static void open(Screen parent, RemotelyClient client) {
        client.getComposition().assistant(client).requestSetup();
    }
}
