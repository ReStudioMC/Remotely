package redxax.oxy.remotely.mixin;

//#if MC >= 1.21.6
//#if MC >= 26.1
import net.minecraft.client.renderer.state.gui.GuiRenderState;
//#else
//$$ import net.minecraft.client.gui.render.state.GuiRenderState;
//#endif
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.rematrix.mc.MinecraftModels;

@Mixin(GuiRenderState.class)
public abstract class ModelGuiStateMixin {
    @Inject(method = "reset", at = @At("HEAD"))
    private void remotely$discardModels(CallbackInfo callback) { MinecraftModels.endFrame(); }
}
//#endif
