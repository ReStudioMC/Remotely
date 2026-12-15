package redxax.oxy.remotely.servercontroller.neoforge;

import net.neoforged.fml.loading.LoadingModList;
import org.spongepowered.asm.mixin.MixinEnvironment;
import redxax.oxy.remotely.servercontroller.LinkMixinPlugin;
import redxax.oxy.remotely.servercontroller.LinkVariants;

import java.util.List;

public final class NeoForgeMixinPlugin extends LinkMixinPlugin {
    @Override
    public List<String> getMixins() {
        if (MixinEnvironment.getCurrentEnvironment().getSide() != MixinEnvironment.Side.SERVER) return List.of();
        return LinkVariants.mixins("neoforge", minecraftVersion());
    }

    @SuppressWarnings("removal")
    static String minecraftVersion() {
        return LoadingModList.get().getMods().stream()
                .filter(mod -> mod.getModId().equals("minecraft"))
                .findFirst().orElseThrow().getVersion().toString();
    }
}
