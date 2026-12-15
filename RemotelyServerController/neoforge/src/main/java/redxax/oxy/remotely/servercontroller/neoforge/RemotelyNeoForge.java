package redxax.oxy.remotely.servercontroller.neoforge;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.common.Mod;
import redxax.oxy.remotely.servercontroller.LinkVariants;

@Mod(value = RemotelyNeoForge.MOD_ID, dist = Dist.DEDICATED_SERVER)
public final class RemotelyNeoForge {
    static final String MOD_ID = "remotely_server_controller";

    public RemotelyNeoForge() {
        String name = LinkVariants.implementation("neoforge", NeoForgeMixinPlugin.minecraftVersion(), "neoforge.NeoForgeServerController");
        try {
            Class.forName(name).getConstructor(String.class).newInstance(MOD_ID);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could Not Start RemotelyLink On NeoForge", error);
        }
    }
}
