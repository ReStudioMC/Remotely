package redxax.oxy.remotely.servercontroller.fabric;

import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.Version;
import net.fabricmc.loader.api.VersionParsingException;
import redxax.oxy.remotely.servercontroller.LinkMixinPlugin;
import redxax.oxy.remotely.servercontroller.LinkVariants;

import java.util.List;

public final class FabricMixinPlugin extends LinkMixinPlugin {
    @Override
    public List<String> getMixins() {
        FabricLoader loader = FabricLoader.getInstance();
        if (loader.getEnvironmentType() != EnvType.SERVER) return List.of();
        String minecraft = loader.getModContainer("minecraft").orElseThrow().getMetadata().getVersion().getFriendlyString();
        String minimum = LinkVariants.loaderVersion("fabric", minecraft);
        Version version = loader.getModContainer("fabricloader").orElseThrow().getMetadata().getVersion();
        try {
            if (version.compareTo(Version.parse(minimum)) < 0) {
                throw new IllegalStateException("RemotelyLink Requires Fabric Loader " + minimum + " Or Newer On Minecraft " + minecraft);
            }
        } catch (VersionParsingException error) {
            throw new IllegalStateException("Invalid Fabric Loader Version In The RemotelyLink Version Index", error);
        }
        return LinkVariants.mixins("fabric", minecraft);
    }
}
