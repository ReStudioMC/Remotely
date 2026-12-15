package redxax.oxy.remotely.servercontroller.mojang.mixin;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.servercontroller.fabric.FabricServerController;
import redxax.oxy.remotely.servercontroller.mojang.MojangHost;

@Mixin(MinecraftServer.class)
abstract class FabricLifecycleMixin {
    @Inject(method = "runServer()V", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;initServer()Z"))
    private void remotely$start(CallbackInfo callback) {
        if ((Object) this instanceof DedicatedServer server) FabricServerController.start(server);
    }

    @Inject(method = "stopServer()V", at = @At("HEAD"))
    private void remotely$stop(CallbackInfo callback) {
        MojangHost.stop((MinecraftServer) (Object) this);
    }
}
