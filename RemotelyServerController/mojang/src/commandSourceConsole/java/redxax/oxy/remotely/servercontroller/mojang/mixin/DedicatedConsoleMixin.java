package redxax.oxy.remotely.servercontroller.mojang.mixin;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.servercontroller.mojang.MojangHost;

@Mixin(DedicatedServer.class)
abstract class DedicatedConsoleMixin {
    @Inject(method = "handleConsoleInput(Ljava/lang/String;Lnet/minecraft/commands/CommandSourceStack;)V", at = @At("HEAD"), cancellable = true)
    private void remotely$handlePairingWithSource(String command, CommandSourceStack source, CallbackInfo callback) {
        DedicatedServer server = (DedicatedServer) (Object) this;
        if (source.withSource(server) == source && MojangHost.handleLocalInput(server, command)) {
            callback.cancel();
        }
    }
}
