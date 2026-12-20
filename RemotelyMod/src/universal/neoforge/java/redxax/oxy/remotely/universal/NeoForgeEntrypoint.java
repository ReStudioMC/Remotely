package redxax.oxy.remotely.universal;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;

@Mod("remotely")
public final class NeoForgeEntrypoint {
    public NeoForgeEntrypoint(IEventBus events, Dist dist) {
        if (dist == Dist.CLIENT) NeoForgeMixins.current().observeStartup();
        NeoForgeMixins.current().create("Entrypoint", Object.class, new Class<?>[]{IEventBus.class, Dist.class}, events, dist);
    }
}
