package redxax.oxy.remotely.servercontroller.mojang;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

final class MojangDimension {
    private MojangDimension() {}

    static String id(ResourceKey<Level> key) {
        return key.identifier().toString();
    }

    static String path(ResourceKey<Level> key) {
        return key.identifier().getPath();
    }
}
