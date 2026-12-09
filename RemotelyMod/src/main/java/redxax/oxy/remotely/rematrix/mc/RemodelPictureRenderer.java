package redxax.oxy.remotely.rematrix.mc;

//#if MC >= 1.21.6
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
//#if MC >= 26.3
import com.mojang.renderpearl.api.textures.FilterMode;
//#else
//$$ import com.mojang.blaze3d.textures.FilterMode;
//#endif
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
//#if MC26_4 >= 6
//$$ import net.minecraft.client.gui.GuiPipeline;
//#elseif MC26_4 == 5
//$$ import net.minecraft.client.renderer.pipeline.RenderPipelines;
//#else
import net.minecraft.client.renderer.RenderPipelines;
//#endif
//#if MC >= 26.1
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
//#else
//$$ import net.minecraft.client.gui.render.state.BlitRenderState;
//$$ import net.minecraft.client.gui.render.state.GuiRenderState;
//#endif
//#if MC >= 26.2
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
//#else
//$$ import net.minecraft.client.renderer.MultiBufferSource;
//#endif
import redxax.restudio.Remodel.graphics.RenderPending;

public final class RemodelPictureRenderer extends PictureInPictureRenderer<RemodelRenderState> {
    //#if MC < 26.2
    //$$ public RemodelPictureRenderer(MultiBufferSource.BufferSource buffers) { super(buffers); }
    //#endif
    @Override public Class<RemodelRenderState> getRenderStateClass() { return RemodelRenderState.class; }
    //#if MC >= 26.2
    @Override public void prepare(RemodelRenderState state, GuiRenderState gui, FeatureRenderDispatcher features, int scale) {
    //#else
    //$$ @Override public void prepare(RemodelRenderState state, GuiRenderState gui, int scale) {
    //#endif
        if (state.submission.isClosed()) return;
        MinecraftModelBackend.Lease lease = null;
        try {
            lease = state.backend.draw(state.submission);
            //#if MC26_4 >= 6
            //$$ BlitRenderState blit = new BlitRenderState(GuiPipeline.TEXTURED_PREMULTIPLIED_ALPHA,
            //#else
            BlitRenderState blit = new BlitRenderState(RenderPipelines.GUI_TEXTURED_PREMULTIPLIED_ALPHA,
            //#endif
                //#if MC >= 1.21.11
                TextureSetup.singleTexture(lease.target.colorView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)),
                //#else
                //$$ TextureSetup.singleTexture(lease.target.colorView),
                //#endif
                state.pose(), state.x0(), state.y0(), state.x1(), state.y1(), lease.u0(), lease.u1(), lease.v0(), lease.v1(), -1, state.scissorArea(), state.bounds());
            //#if MC >= 26.1
            gui.addBlitToCurrentLayer(blit);
            //#else
            //$$ gui.submitBlitToCurrentLayer(blit);
            //#endif
        } catch (RenderPending pending) {
            Throwable cleanup = null;
            if (lease != null) cleanup = MinecraftModels.release(cleanup, lease::close);
            cleanup = MinecraftModels.release(cleanup, state::close);
            if (cleanup != null) {
                cleanup.addSuppressed(pending);
                MinecraftModels.throwFailure(cleanup);
            }
        } catch (RuntimeException failure) {
            boolean handled = false;
            try { handled = MinecraftModels.failed(state.submission, failure); }
            catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            finally {
                if (lease != null) MinecraftModels.release(failure, lease::close);
                MinecraftModels.release(failure, state::close);
            }
            if (!handled || failure.getSuppressed().length != 0) throw failure;
        } catch (Error failure) {
            if (lease != null) MinecraftModels.release(failure, lease::close);
            MinecraftModels.release(failure, state::close);
            throw failure;
        }
    }
    //#if MC >= 26.2
    @Override protected void renderToTexture(RemodelRenderState state, PoseStack pose, SubmitNodeCollector collector) {
    //#else
    //$$ @Override protected void renderToTexture(RemodelRenderState state, PoseStack pose) {
    //#endif
        throw new IllegalStateException("Remodel Frames Require Their Captured Projection");
    }
    @Override protected String getTextureLabel() { return "Remodel"; }
}
//#endif
