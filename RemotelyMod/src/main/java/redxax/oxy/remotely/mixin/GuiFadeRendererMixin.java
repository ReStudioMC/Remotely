package redxax.oxy.remotely.mixin;

//#if MC >= 1.21.6
import com.mojang.blaze3d.pipeline.RenderTarget;
//#if MC >= 26.3
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
//#else
//$$ import com.mojang.blaze3d.buffers.GpuBufferSlice;
//#endif
//#if MC >= 26.2
import net.minecraft.client.renderer.StagedVertexBuffer;
//#else
//$$ import com.mojang.blaze3d.buffers.GpuBuffer;
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import com.mojang.blaze3d.vertex.BufferBuilder;
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//$$ import net.minecraft.client.gui.navigation.ScreenRectangle;
//$$ import net.minecraft.client.gui.render.TextureSetup;
//#endif
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiRenderer;
//#if MC >= 26.2
import org.joml.Matrix4f;
//#endif
import org.joml.Matrix4fc;
//#if MC >= 26.1
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
//#else
//$$ import net.minecraft.client.gui.render.state.GuiElementRenderState;
//#endif
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import redxax.oxy.remotely.rematrix.mc.MinecraftGuiFade;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

@Mixin(value = GuiRenderer.class, priority = 900)
public abstract class GuiFadeRendererMixin {
    //#if MC >= 26.2
    @Shadow @Final private List<?> draws;
    @Shadow private StagedVertexBuffer.Draw previousDraw;
    //#else
    //$$ @Shadow @Final private List<?> meshesToDraw;
    //$$ @Shadow private BufferBuilder bufferBuilder;
    //$$ @Shadow private RenderPipeline previousPipeline;
    //$$ @Shadow private TextureSetup previousTextureSetup;
    //$$ @Shadow private ScreenRectangle previousScissorArea;
    //$$ @Shadow protected abstract void recordMesh(BufferBuilder builder, RenderPipeline pipeline, TextureSetup texture, ScreenRectangle scissor);
    //#endif
    @Shadow protected abstract void executeDrawRange(Supplier<String> label, RenderTarget target, GpuBufferSlice transforms,
        //#if MC < 26.2
        //$$ GpuBufferSlice fog, GpuBuffer indices, VertexFormat.IndexType indexType,
        //#endif
        int start, int end);

    @Unique private final List<MinecraftGuiFade.Snapshot> remotely$snapshots = new ArrayList<>();
    @Unique private final List<MinecraftGuiFade.Capture> remotely$captures = new ArrayList<>();
    @Unique private int remotely$fadeDepth;
    @Unique private boolean remotely$drawingFade;
    @Unique private Matrix4fc remotely$guiTransform;

    @ModifyArg(method = "draw", index = 0, order = 1100, at = @At(value = "INVOKE",
        //#if MC >= 26.3
        target = "Lnet/minecraft/client/renderer/DynamicGpuData;writeTransform(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
        //#elseif MC >= 26.2
        //$$ target = "Lnet/minecraft/client/renderer/DynamicUniforms;writeTransform(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"))
        //#elseif MC >= 1.21.11
        //$$ target = "Lnet/minecraft/client/renderer/DynamicUniforms;writeTransform(Lorg/joml/Matrix4fc;Lorg/joml/Vector4fc;Lorg/joml/Vector3fc;Lorg/joml/Matrix4fc;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"))
        //#else
        //$$ target = "Lnet/minecraft/client/renderer/DynamicUniforms;writeTransform(Lorg/joml/Matrix4fc;Lorg/joml/Vector4fc;Lorg/joml/Vector3fc;Lorg/joml/Matrix4fc;F)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"))
        //#endif
    //#if MC >= 26.2
    private Matrix4f remotely$observeGuiTransform(Matrix4f transform) {
    //#else
    //$$ private Matrix4fc remotely$observeGuiTransform(Matrix4fc transform) {
    //#endif
        remotely$guiTransform = transform;
        return transform;
    }

    @Inject(method = "prepare", at = @At("HEAD"))
    private void remotely$resetFades(CallbackInfo callback) {
        remotely$captures.clear();
        remotely$fadeDepth = 0;
    }

    @Inject(method = "addElementToMesh", at = @At("HEAD"), cancellable = true)
    private void remotely$prepareFade(GuiElementRenderState element,
        //#if MC < 1.21.9
        //$$ int layer,
        //#endif
        CallbackInfo callback) {
        if (!(element instanceof MinecraftGuiFade.Marker marker)) return;
        if (!marker.capture()) {
            remotely$fadeDepth--;
            return;
        }
        int depth = remotely$fadeDepth++;
        if (depth == remotely$snapshots.size()) remotely$snapshots.add(new MinecraftGuiFade.Snapshot());
        var minecraft = Minecraft.getInstance();
        var backdrop = remotely$snapshots.get(depth);
        //#if MC >= 26.2
        backdrop.prepare(minecraft.gameRenderer.mainRenderTarget());
        //#else
        //$$ backdrop.prepare(minecraft.getMainRenderTarget());
        //#endif
        marker.fade().prepare(backdrop, (float) minecraft.getWindow().getGuiScale());
        //#if MC >= 26.2
        previousDraw = null;
        int index = draws.size();
        //#else
        //$$ if (bufferBuilder != null) {
        //$$     recordMesh(bufferBuilder, previousPipeline, previousTextureSetup, previousScissorArea);
        //$$     bufferBuilder = null;
        //$$     previousPipeline = null;
        //$$ }
        //$$ int index = meshesToDraw.size();
        //#endif
        remotely$captures.add(new MinecraftGuiFade.Capture(index, marker.fade()));
        callback.cancel();
    }

    @Inject(method = "executeDrawRange", at = @At("HEAD"), cancellable = true)
    private void remotely$drawFades(Supplier<String> label, RenderTarget target, GpuBufferSlice transforms,
        //#if MC < 26.2
        //$$ GpuBufferSlice fog, GpuBuffer indices, VertexFormat.IndexType indexType,
        //#endif
        int start, int end, CallbackInfo callback) {
        if (remotely$drawingFade || remotely$captures.isEmpty()) return;
        remotely$drawingFade = true;
        try {
            int cursor = start;
            boolean found = false;
            for (MinecraftGuiFade.Capture capture : remotely$captures) {
                if (capture.index() < start) continue;
                if (capture.index() >= end) break;
                found = true;
                if (cursor < capture.index()) executeDrawRange(label, target, transforms,
                    //#if MC < 26.2
                    //$$ fog, indices, indexType,
                    //#endif
                    cursor, capture.index());
                capture.fade().capture(target, remotely$guiTransform.m30(), remotely$guiTransform.m31());
                cursor = capture.index();
            }
            if (found) {
                executeDrawRange(label, target, transforms,
                    //#if MC < 26.2
                    //$$ fog, indices, indexType,
                    //#endif
                    cursor, end);
                callback.cancel();
            }
        } finally {
            remotely$drawingFade = false;
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void remotely$closeFades(CallbackInfo callback) {
        for (MinecraftGuiFade.Snapshot snapshot : remotely$snapshots) snapshot.close();
        remotely$snapshots.clear();
        remotely$captures.clear();
    }

}
//#endif
