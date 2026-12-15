package redxax.oxy.remotely.servercontroller.fabric;

import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModOrigin;
import net.minecraft.server.dedicated.DedicatedServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redxax.oxy.remotely.servercontroller.mojang.MojangHost;

import java.nio.file.Files;

public final class FabricServerController {
    private static final Logger LOGGER = LoggerFactory.getLogger("RemotelyLink");

    private FabricServerController() {
    }

    public static void start(DedicatedServer server) {
        String filename = FabricLoader.getInstance().getModContainer("remotely_server_controller")
                .map(FabricServerController::installedFilename).orElse("");
        MojangHost.start(server, "fabric", filename, LOGGER);
    }

    private static String installedFilename(ModContainer mod) {
        ModOrigin origin = mod.getOrigin();
        if (origin.getKind() != ModOrigin.Kind.PATH) return "";
        var paths = origin.getPaths();
        if (paths.size() != 1 || !Files.isRegularFile(paths.getFirst())) return "";
        return paths.getFirst().getFileName().toString();
    }
}
