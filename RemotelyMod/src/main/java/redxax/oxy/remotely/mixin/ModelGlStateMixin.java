package redxax.oxy.remotely.mixin;

//#if MC < 1.21.5
//$$ import com.mojang.blaze3d.platform.GlStateManager;
//$$ import org.spongepowered.asm.mixin.Mixin;
//$$ import org.spongepowered.asm.mixin.injection.At;
//$$ import org.spongepowered.asm.mixin.injection.Inject;
//$$ import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//$$ import redxax.oxy.remotely.rematrix.mc.MinecraftLegacyState;
//$$
//$$ @Mixin(GlStateManager.class)
//$$ public abstract class ModelGlStateMixin {
//$$     @Inject(method = "_scissorBox", at = @At("RETURN"))
//$$     private static void remodelScissor(int x, int y, int width, int height, CallbackInfo callback) {
//$$         MinecraftLegacyState.scissor(x, y, width, height);
//$$     }
//$$     @Inject(method = "_clearColor", at = @At("RETURN"))
//$$     private static void remodelColor(float red, float green, float blue, float alpha, CallbackInfo callback) {
//$$         MinecraftLegacyState.color(red, green, blue, alpha);
//$$     }
//$$     @Inject(method = "_clearDepth", at = @At("RETURN"))
//$$     private static void remodelDepth(double depth, CallbackInfo callback) {
//$$         MinecraftLegacyState.depth(depth);
//$$     }
//$$     @Inject(method = "_colorMask", at = @At("RETURN"))
//$$     private static void remodelMask(boolean red, boolean green, boolean blue, boolean alpha, CallbackInfo callback) {
//$$         MinecraftLegacyState.mask(red, green, blue, alpha);
//$$     }
//$$ }
//#endif
