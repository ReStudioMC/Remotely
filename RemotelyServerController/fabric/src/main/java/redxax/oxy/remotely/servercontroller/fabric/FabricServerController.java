package redxax.oxy.remotely.servercontroller.fabric;

import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.dedicated.DedicatedServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redxax.oxy.remotely.servercontroller.mojang.MojangHost;

public final class FabricServerController implements DedicatedServerModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("RemotelyLink");
    private MojangHost host;

    @Override
    public void onInitializeServer() {
        ServerLifecycleEvents.SERVER_STARTING.register(server -> {
            if (server instanceof DedicatedServer dedicated) {
                host = MojangHost.start(dedicated, "fabric", LOGGER);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> stop());
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> stop());
    }

    private void stop() {
        MojangHost current = host;
        host = null;
        if (current != null) {
            current.close();
        }
    }
}
