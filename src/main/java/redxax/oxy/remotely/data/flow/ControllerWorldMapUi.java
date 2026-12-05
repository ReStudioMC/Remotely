package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.ui.server.PlayerManagementScreen;
import restudio.rebase.ui.worldmap.CapabilityTerrain;
import restudio.rebase.ui.worldmap.WorldMapDataProvider;
import restudio.rebase.ui.worldmap.WorldMapSource;
import restudio.rebase.worldmap.ControllerWorldMapSource;
import restudio.rescreen.ui.core.Screen;

public final class ControllerWorldMapUi {
    private ControllerWorldMapUi() { }

    public static WorldMapSource source(Object server, String worldName, WorldMapDataProvider live, ControllerWorldMapSource.Transport terrain) {
        return terrain == null ? new WorldMapSource(server, live)
                : new WorldMapSource(server, live, () -> 0, new CapabilityTerrain(terrain, worldName));
    }

    public static void open(FlowManager manager, ApplicationHost host, String serverId, Object server, String worldName,
                            Screen parent, ControllerWorldMapSource.Transport terrain) {
        if (terrain == null && !manager.isFlowClientReady(serverId)) {
            host.notify("World Map Unavailable", "World Terrain Is Unavailable", ReSyncNotificationLevel.WARN);
            return;
        }
        Object target = server == null ? manager.findInstanceByServerId(serverId, null) : server;
        host.setScreen(PlayerManagementScreen.worldMap(parent, target == null ? serverId : target, worldName, manager, serverId,
                (selected, world, live) -> source(selected, world, live, terrain)));
    }
}
