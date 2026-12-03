package redxax.oxy.remotely.mixin;

//#if MC >= 1.21.6
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
//#if MC >= 26.1
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
//#else
//$$ import net.minecraft.client.gui.render.state.GuiRenderState;
//$$ import net.minecraft.client.gui.render.state.pip.PictureInPictureRenderState;
//#endif
//#if MC < 26.2
//$$ import net.minecraft.client.renderer.MultiBufferSource;
//#if MC >= 1.21.10
//$$ import net.minecraft.client.renderer.SubmitNodeCollector;
//#endif
//#endif
//#if MC >= 1.21.10
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
//#endif
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.rematrix.mc.MinecraftModels;
import redxax.oxy.remotely.rematrix.mc.RemodelPictureRenderer;
import redxax.oxy.remotely.rematrix.mc.RemodelRenderState;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

@Mixin(GuiRenderer.class)
public abstract class ModelGuiRendererMixin {
    //#if FABRIC || FORGE
    @Shadow @Final @Mutable private Map<Class<? extends PictureInPictureRenderState>, PictureInPictureRenderer<?>> pictureInPictureRenderers;
    @Inject(method = "<init>", at = @At("RETURN"))
    //#if MC >= 26.2
    private void remotely$models(GuiRenderState state, FeatureRenderDispatcher features, List<PictureInPictureRenderer<?>> renderers, CallbackInfo callback) {
        remotely$registerModels(new RemodelPictureRenderer());
    //#elseif MC >= 1.21.10
    //$$ private void remotely$models(GuiRenderState state, MultiBufferSource.BufferSource buffers, SubmitNodeCollector collector,
    //$$         FeatureRenderDispatcher features, List<PictureInPictureRenderer<?>> renderers, CallbackInfo callback) {
    //$$     remotely$registerModels(new RemodelPictureRenderer(buffers));
    //#else
    //$$ private void remotely$models(GuiRenderState state, MultiBufferSource.BufferSource buffers, List<PictureInPictureRenderer<?>> renderers, CallbackInfo callback) {
    //$$     remotely$registerModels(new RemodelPictureRenderer(buffers));
    //#endif
    }
    @Unique
    private void remotely$registerModels(PictureInPictureRenderer<?> renderer) {
        Map<Class<? extends PictureInPictureRenderState>, PictureInPictureRenderer<?>> renderers = new IdentityHashMap<>(pictureInPictureRenderers);
        renderers.put(RemodelRenderState.class, renderer);
        pictureInPictureRenderers = renderers;
    }
    //#endif
    @Inject(method = "close", at = @At("HEAD"))
    private void remotely$closeModels(CallbackInfo callback) { MinecraftModels.close(); }
}
//#endif
