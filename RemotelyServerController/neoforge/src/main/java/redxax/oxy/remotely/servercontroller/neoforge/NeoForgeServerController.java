package redxax.oxy.remotely.servercontroller.neoforge;

import net.minecraft.server.dedicated.DedicatedServer;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redxax.oxy.remotely.servercontroller.mojang.MojangHost;

import java.nio.file.Files;

public final class NeoForgeServerController {
    private static final Logger LOGGER = LoggerFactory.getLogger("RemotelyLink");

    public NeoForgeServerController(String modId) {
        NeoForge.EVENT_BUS.addListener(ServerAboutToStartEvent.class, event -> start(event, modId));
        NeoForge.EVENT_BUS.addListener(ServerStoppingEvent.class, event -> MojangHost.stop(event.getServer()));
        NeoForge.EVENT_BUS.addListener(ServerStoppedEvent.class, event -> MojangHost.stop(event.getServer()));
    }

    private static void start(ServerAboutToStartEvent event, String modId) {
        if (event.getServer() instanceof DedicatedServer server) {
            var file = ModList.get().getModFileById(modId).getFile();
            String filename = Files.isRegularFile(file.getFilePath()) ? file.getFileName() : "";
            MojangHost.start(server, "neoforge", filename, LOGGER);
        }
    }
}
