package redxax.oxy.remotely.mixin;

//#if MC >= 1.21.6
//#if MC < 26.2
//$$ import com.mojang.blaze3d.buffers.GpuBufferSlice;
//#endif
import net.minecraft.client.gui.render.GuiRenderer;
//#endif
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
//#if MC >= 1.21.6
import org.spongepowered.asm.mixin.injection.Redirect;
//#else
//$$ import org.spongepowered.asm.mixin.injection.Inject;
//$$ import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#endif
import redxax.oxy.remotely.rematrix.mc.MinecraftModels;

@Mixin(GameRenderer.class)
public abstract class ModelGuiFrameMixin {
    //#if MC >= 1.21.6
    //#if MC >= 26.2
    @Redirect(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
    private void remotely$renderModels(GuiRenderer renderer) {
        try { renderer.render(); }
        finally { MinecraftModels.endGuiFrame(); }
    }
    //#else
    //$$ @Redirect(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;)V"))
    //$$ private void remotely$renderModels(GuiRenderer renderer, GpuBufferSlice fog) {
    //$$     try { renderer.render(fog); }
    //$$     finally { MinecraftModels.endGuiFrame(); }
    //$$ }
    //#endif
    //#else
    //$$ @Inject(method = "render", at = @At("RETURN"))
    //$$ private void remotely$retireTextures(CallbackInfo callback) { MinecraftModels.endGuiFrame(); }
    //$$
    //$$ @Inject(method = "close", at = @At("HEAD"))
    //$$ private void remotely$closeModels(CallbackInfo callback) { MinecraftModels.close(); }
    //#endif
}
