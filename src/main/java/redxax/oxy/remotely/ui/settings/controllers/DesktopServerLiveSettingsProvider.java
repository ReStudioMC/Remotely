package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.server.DesktopServerUiCapabilities;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rescreen.platform.websocket.WebSocketTransport;

public final class DesktopServerLiveSettingsProvider extends ServerLiveSettingsAuthority {
    public DesktopServerLiveSettingsProvider(Instance instance) {
        super(new ReSyncServerLiveSettingsProvider(RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager(),
                        DesktopServerUiCapabilities.desktop().serverId(instance)),
                new DesktopMsmpLiveSettingsProvider(instance, Transport.INSTANCE, TaskSchedulers.current()));
    }

    private static final class Transport {
        private static final WebSocketTransport INSTANCE = new JvmWebSocketTransport(2 * 1024 * 1024);
    }
}
