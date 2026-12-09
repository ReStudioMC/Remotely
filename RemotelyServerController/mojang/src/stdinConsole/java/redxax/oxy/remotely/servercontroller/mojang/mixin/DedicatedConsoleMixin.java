package redxax.oxy.remotely.servercontroller.mojang.mixin;

import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.servercontroller.mojang.MojangHost;

@Mixin(DedicatedServer.class)
abstract class DedicatedConsoleMixin {
    @Inject(method = "handleConsoleInput(Ljava/lang/String;)V", at = @At("HEAD"), cancellable = true)
    private void remotely$handlePairing(String command, CallbackInfo callback) {
        if (MojangHost.handleLocalInput((DedicatedServer) (Object) this, command)) {
            callback.cancel();
        }
    }
}
