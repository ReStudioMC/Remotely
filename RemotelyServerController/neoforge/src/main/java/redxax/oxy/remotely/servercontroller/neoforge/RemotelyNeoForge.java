package redxax.oxy.remotely.servercontroller.neoforge;

import net.minecraft.server.dedicated.DedicatedServer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redxax.oxy.remotely.servercontroller.mojang.MojangHost;

@Mod(value = "remotely_server_controller", dist = Dist.DEDICATED_SERVER)
public final class RemotelyNeoForge {
    private static final Logger LOGGER = LoggerFactory.getLogger("RemotelyLink");
    private MojangHost host;

    public RemotelyNeoForge() {
        NeoForge.EVENT_BUS.addListener(ServerAboutToStartEvent.class, this::start);
        NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, event -> close());
        NeoForge.EVENT_BUS.addListener(ServerStoppedEvent.class, event -> close());
    }

    private void start(ServerAboutToStartEvent event) {
        if (event.getServer() instanceof DedicatedServer server) {
            host = MojangHost.start(server, "neoforge", LOGGER);
        }
    }

    private void close() {
        MojangHost current = host;
        host = null;
        if (current != null) {
            current.close();
        }
    }
}
