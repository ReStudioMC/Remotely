package redxax.oxy.remotely.rematrix.mc;

//#if MC < 1.21.5
//$$ import com.mojang.blaze3d.platform.GlStateManager;
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import redxax.restudio.Remodel.graphics.CaptureException;
//$$
//$$ final class MinecraftModelState implements AutoCloseable {
//$$     private final MinecraftLegacyState.Snapshot state = MinecraftLegacyState.snapshot();
//$$     private final int framebuffer = GlStateManager._getInteger(36006);
//$$     private final int readFramebuffer = GlStateManager._getInteger(36010);
//$$     private final int x = GlStateManager.Viewport.x(), y = GlStateManager.Viewport.y();
//$$     private final int width = GlStateManager.Viewport.width(), height = GlStateManager.Viewport.height();
//$$     private final int program = GlStateManager._getInteger(35725);
//$$     private final int array = GlStateManager._getInteger(34229);
//$$     private final int buffer = GlStateManager._getInteger(34964);
//$$     private final int elements = GlStateManager._getInteger(34965);
//$$     private final int source = GlStateManager._getInteger(32969), destination = GlStateManager._getInteger(32968);
//$$     private final int sourceAlpha = GlStateManager._getInteger(32971), destinationAlpha = GlStateManager._getInteger(32970);
//$$     private final int equation = GlStateManager._getInteger(32777);
//$$     private final int alphaEquation = GlStateManager._getInteger(34877);
//$$     private final int unpackAlignment = GlStateManager._getInteger(3317);
//$$     private final int unpackRows = GlStateManager._getInteger(3314);
//$$     private final int unpackPixels = GlStateManager._getInteger(3316);
//$$     private final int unpackSkipRows = GlStateManager._getInteger(3315);
//$$     private final int depth = GlStateManager._getInteger(2932);
//$$     private final boolean depthWrite = GlStateManager._getInteger(2930) != 0;
//$$     private final boolean blend = GlStateManager._getInteger(3042) != 0;
//$$     private final boolean depthTest = GlStateManager._getInteger(2929) != 0;
//$$     private final boolean cull = GlStateManager._getInteger(2884) != 0;
//$$     private final boolean scissor = GlStateManager._getInteger(3089) != 0;
//$$     private final int active = GlStateManager._getActiveTexture();
//$$     private final int texture;
//$$     MinecraftModelState() {
//$$         if (equation != alphaEquation) throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Separate Native Blend Equations Cannot Be Restored");
//$$         RenderSystem.activeTexture(33984);
//$$         Throwable failure = null;
//$$         try { texture = GlStateManager._getInteger(32873); }
//$$         catch (RuntimeException | Error thrown) {
//$$             failure = thrown;
//$$             throw thrown;
//$$         } finally { MinecraftModelBackend.cleanup(failure, () -> RenderSystem.activeTexture(active)); }
//$$     }
//$$     @Override public void close() {
//$$         GlStateManager._glBindFramebuffer(36009, framebuffer);
//$$         GlStateManager._glBindFramebuffer(36008, readFramebuffer);
//$$         RenderSystem.viewport(x, y, width, height);
//$$         RenderSystem.blendFuncSeparate(source, destination, sourceAlpha, destinationAlpha);
//$$         RenderSystem.blendEquation(equation);
//$$         if (blend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
//$$         RenderSystem.depthFunc(depth);
//$$         RenderSystem.depthMask(depthWrite);
//$$         if (depthTest) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
//$$         if (cull) RenderSystem.enableCull(); else RenderSystem.disableCull();
//$$         RenderSystem.enableScissor(state.x(), state.y(), state.width(), state.height());
//$$         if (!scissor) RenderSystem.disableScissor();
//$$         MinecraftLegacyState.applyColor(state.red(), state.green(), state.blue(), state.alpha());
//$$         MinecraftLegacyState.applyDepth(state.depth());
//$$         MinecraftLegacyState.applyMask(state.maskRed(), state.maskGreen(), state.maskBlue(), state.maskAlpha());
//$$         RenderSystem.activeTexture(33984);
//$$         RenderSystem.bindTexture(texture);
//$$         RenderSystem.activeTexture(active);
//$$         GlStateManager._pixelStore(3317, unpackAlignment);
//$$         GlStateManager._pixelStore(3314, unpackRows);
//$$         GlStateManager._pixelStore(3316, unpackPixels);
//$$         GlStateManager._pixelStore(3315, unpackSkipRows);
//$$         GlStateManager._glBindVertexArray(array);
//$$         GlStateManager._glBindBuffer(34962, buffer);
//$$         if (array != 0 || elements != 0) GlStateManager._glBindBuffer(34963, elements);
//$$         GlStateManager._glUseProgram(program);
//$$     }
//$$ }
//#endif
