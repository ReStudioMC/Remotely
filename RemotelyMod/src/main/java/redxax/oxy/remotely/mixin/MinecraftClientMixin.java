package redxax.oxy.remotely.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.host.MinecraftNativeGameAssets;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.quickserver.QuickServerManager;
import redxax.oxy.remotely.rematrix.mc.RematrixScreen;
import redxax.oxy.remotely.resync.bridge.ReSyncVanillaBridgeManager;
import redxax.oxy.remotely.util.InitializationManager;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.Notification;

@Mixin(Minecraft.class)
public class MinecraftClientMixin {
    @Unique
    private Async<Void> remotely$exitDrain;
    @Unique
    private RemotelyClient remotely$exitClient;
    @Unique
    private boolean remotely$exitApproved;
    @Unique
    private boolean remotely$exitQueued;

    @Inject(method = "stop", at = @At("HEAD"), cancellable = true)
    private void onStop(CallbackInfo ci) {
        Minecraft minecraft = (Minecraft) (Object) this;
        if (minecraft.isSameThread() && remotely$exitApproved) {
            RemotelyClient current = RemotelyClient.INSTANCE;
            if (current == null || current == remotely$exitClient) {
                remotely$exitDrain.complete(null);
                return;
            }
            remotely$exitApproved = false;
            ci.cancel();
            minecraft.execute(() -> remotely$drainExit(current, remotely$exitDrain));
            return;
        }
        ci.cancel();
        if (minecraft.isSameThread()) remotely$requestExit();
        else {
            synchronized (this) {
                if (remotely$exitQueued) return;
                remotely$exitQueued = true;
            }
            minecraft.execute(() -> {
                synchronized (this) { remotely$exitQueued = false; }
                remotely$requestExit();
            });
        }
    }

    @Unique
    private void remotely$requestExit() {
        if (remotely$exitDrain != null && (!remotely$exitDrain.isDone() || remotely$exitDrain.failure() == null)) return;
        remotely$exitDrain = Async.pending();
        remotely$drainExit(RemotelyClient.INSTANCE, remotely$exitDrain);
    }

    @Unique
    private void remotely$drainExit(RemotelyClient client, Async<Void> attempt) {
        Minecraft minecraft = (Minecraft) (Object) this;
        remotely$exitClient = client;
        Async<Void> drain;
        try { drain = InitializationManager.stop().thenCompose(ignored -> client == null ? Async.completed(null) : client.drainedClose()); }
        catch (Throwable failure) {
            remotely$exitFailed(attempt, failure);
            return;
        }
        drain.whenComplete((ignored, failure) -> minecraft.execute(() -> {
            if (remotely$exitDrain != attempt || attempt.isDone()) return;
            if (failure != null) {
                remotely$exitFailed(attempt, failure);
                return;
            }
            RemotelyClient current = RemotelyClient.INSTANCE;
            if (current != null && current != client) {
                remotely$drainExit(current, attempt);
                return;
            }
            remotely$exitApproved = true;
            minecraft.stop();
        }));
    }

    @Unique
    private void remotely$exitFailed(Async<Void> attempt, Throwable failure) {
        attempt.fail(failure);
        RemotelyClient failedClient = remotely$exitClient;
        new Notification.Builder().message("Collaboration Recovery Pending")
                .description("Server Actions Are Still Settling. Keep Minecraft Open And Retry Close")
                .type(Notification.Type.WARN).cause(failure).action("Retry Close", () -> ((Minecraft) (Object) this).execute(() -> {
                    if (remotely$exitDrain != attempt || !attempt.isDone() || attempt.failure() == null) return;
                    remotely$exitDrain = Async.pending();
                    remotely$drainExit(failedClient, remotely$exitDrain);
                })).build();
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void onClose(CallbackInfo ci) {
        RemotelyClient current = RemotelyClient.INSTANCE;
        if (!remotely$exitApproved || remotely$exitDrain == null || !remotely$exitDrain.isDone()
                || remotely$exitDrain.failure() != null || current != null && current != remotely$exitClient) {
            if (current != null) current.closeCollaboration();
            return;
        }
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void onTick(CallbackInfo ci) {
        if (!InitializationManager.tick()) return;
        ReSyncVanillaBridgeManager.getInstance().tick();
        QuickServerManager.clientTick();
    }

    //#if MC >= 1.21.1
    @Inject(method = "onResourceLoadFinished", at = @At("RETURN"))
    private void onResourcePacksReloaded(CallbackInfo ci) {
        MinecraftNativeGameAssets.resourcesReloaded();
    }

    @Inject(method = "updateFontOptions", at = @At("RETURN"))
    private void onFontOptionsChanged(CallbackInfo ci) {
        MinecraftNativeGameAssets.fontsChanged();
    }
    //#elseif MC == 1.20.1
    //$$ @Inject(method = "method_29339(Ljava/util/concurrent/CompletableFuture;)V", at = @At("RETURN"))
    //$$ private void onResourcePacksReloaded(CallbackInfo ci) {
    //$$     MinecraftNativeGameAssets.resourcesReloaded();
    //$$ }
    //$$
    //$$ @Inject(method = "selectMainFont(Z)V", at = @At("RETURN"))
    //$$ private void onFontOptionsChanged(CallbackInfo ci) {
    //$$     MinecraftNativeGameAssets.fontsChanged();
    //$$ }
    //#endif

    //#if MC < 26.2
    //$$ @Inject(method = "setScreen", at = @At("HEAD"), cancellable = true)
    //$$ private void onSetScreen(Screen screen, CallbackInfo ci) {
    //$$     Minecraft client = (Minecraft) (Object) this;
    //$$     if (client.screen instanceof RematrixScreen && !(screen instanceof RematrixScreen)) {
    //$$         if (RematrixScreen.shouldBlockMinecraftClose()) {
    //$$             RematrixScreen.rememberMinecraftScreen(screen);
    //$$             ci.cancel();
    //$$         }
    //$$     }
    //$$ }
    //#endif
}
