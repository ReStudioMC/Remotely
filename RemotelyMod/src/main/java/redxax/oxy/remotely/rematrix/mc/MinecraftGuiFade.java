package redxax.oxy.remotely.rematrix.mc;

//#if MC >= 1.21.6
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
//#if MC >= 26.3
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
//#else
//$$ import com.mojang.blaze3d.textures.FilterMode;
//$$ import com.mojang.blaze3d.textures.GpuTexture;
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//#endif
//#if MC26_4 >= 6
//$$ import net.minecraft.client.gui.GuiPipeline;
//#elseif MC26_4 == 5
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import net.minecraft.client.renderer.pipeline.RenderPipelines;
//#elseif MC >= 26.3 && MC26_4 == 0
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.RenderPipelines;
//#else
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import net.minecraft.client.renderer.RenderPipelines;
//#endif
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
//#if MC >= 26.1
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
//#else
//$$ import net.minecraft.client.gui.render.state.GuiElementRenderState;
//$$ import net.minecraft.client.gui.render.state.GuiRenderState;
//#endif
import org.joml.Matrix3x2fc;
import restudio.rescreen.platform.FadeMask;

public final class MinecraftGuiFade {
    private final FadeMask mask;
    private final Matrix3x2fc pose;
    private final ScreenRectangle clip;
    private Snapshot snapshot;
    private float scale;

    MinecraftGuiFade(FadeMask mask, Matrix3x2fc pose, ScreenRectangle clip) {
        this.mask = mask;
        this.pose = pose;
        this.clip = clip;
    }

    void submit(GuiRenderState state, boolean capture) {
        //#if MC >= 26.1
        state.addGuiElement(new Marker(this, capture));
        //#else
        //$$ state.submitGuiElement(new Marker(this, capture));
        //#endif
    }

    public void prepare(Snapshot snapshot, float scale) {
        this.snapshot = snapshot;
        this.scale = scale;
    }

    public void capture(RenderTarget target, float guiX, float guiY) {
        int offsetX = Math.round(guiX * scale);
        int offsetY = Math.round(guiY * scale);
        int left = Math.max((int) (clip.left() * scale), Math.max(0, -offsetX));
        int right = Math.min((int) (clip.right() * scale), Math.min(target.width, target.width - offsetX));
        int top = Math.max((int) (clip.top() * scale), Math.max(0, -offsetY));
        int bottom = Math.min((int) (clip.bottom() * scale), Math.min(target.height, target.height - offsetY));
        if (right <= left || bottom <= top) return;
        int y = target.height - bottom;
        RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(
            target.getColorTexture(), snapshot.texture, 0, left, y, left + offsetX, y - offsetY, right - left, bottom - top);
    }

    private void draw(VertexConsumer vertices, float z) {
        int left = mask.x(), right = left + mask.width();
        int top = mask.y(), bottom = top + mask.height();
        if (mask.left() > 0 && mask.leftStrength() > 0) {
            edge(vertices, z, left, top, left + mask.left(), bottom, mask.leftStrength(), mask.leftStrength(), 0, 0);
        }
        if (mask.right() > 0 && mask.rightStrength() > 0) {
            edge(vertices, z, right - mask.right(), top, right, bottom, 0, 0, mask.rightStrength(), mask.rightStrength());
        }
        if (mask.top() > 0 && mask.topStrength() > 0) {
            edge(vertices, z, left, top, right, top + mask.top(), mask.topStrength(), 0, 0, mask.topStrength());
        }
        if (mask.bottom() > 0 && mask.bottomStrength() > 0) {
            edge(vertices, z, left, bottom - mask.bottom(), right, bottom, 0, mask.bottomStrength(), mask.bottomStrength(), 0);
        }
    }

    private void edge(VertexConsumer vertices, float z, int left, int top, int right, int bottom, float tl, float bl, float br, float tr) {
        vertex(vertices, left, top, z, tl);
        vertex(vertices, left, bottom, z, bl);
        vertex(vertices, right, bottom, z, br);
        vertex(vertices, right, top, z, tr);
    }

    private void vertex(VertexConsumer vertices, int x, int y, float z, float opacity) {
        float guiX = pose.m00() * x + pose.m10() * y + pose.m20();
        float guiY = pose.m01() * x + pose.m11() * y + pose.m21();
        vertices.addVertex(guiX, guiY, z).setUv(guiX * scale / snapshot.width, 1f - guiY * scale / snapshot.height)
            .setColor(255, 255, 255, Math.round(opacity * 255));
    }

    public record Marker(MinecraftGuiFade fade, boolean capture) implements GuiElementRenderState {
        @Override public ScreenRectangle bounds() { return fade.clip; }
        @Override public ScreenRectangle scissorArea() { return fade.clip; }
        @Override
        //#if MC26_4 >= 6
        //$$ public GuiPipeline pipeline() { return GuiPipeline.TEXTURED; }
        //#else
        public RenderPipeline pipeline() { return RenderPipelines.GUI_TEXTURED; }
        //#endif

        @Override public TextureSetup textureSetup() {
            return capture || fade.snapshot == null ? TextureSetup.noTexture() : fade.snapshot.setup;
        }

        @Override
        //#if MC >= 1.21.9
        public void buildVertices(VertexConsumer vertices) { fade.draw(vertices, 0); }
        //#else
        //$$ public void buildVertices(VertexConsumer vertices, float z) { fade.draw(vertices, z); }
        //#endif
    }

    public record Capture(int index, MinecraftGuiFade fade) {}

    public static final class Snapshot implements AutoCloseable {
        private GpuTexture texture;
        private GpuTextureView view;
        private TextureSetup setup;
        private int width, height;

        public void prepare(RenderTarget target) {
            var color = target.getColorTexture();
            if (texture != null && target.width == width && target.height == height && texture.getFormat() == color.getFormat()) return;
            close();
            width = target.width;
            height = target.height;
            var device = RenderSystem.getDevice();
            texture = device.createTexture(() -> "Remotely Fade Backdrop",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, color.getFormat(), width, height, 1, 1);
            try {
                view = device.createTextureView(texture);
                //#if MC >= 1.21.11
                setup = TextureSetup.singleTexture(view, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                //#else
                //$$ texture.setTextureFilter(FilterMode.NEAREST, false);
                //$$ setup = TextureSetup.singleTexture(view);
                //#endif
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        @Override public void close() {
            if (view != null) view.close();
            if (texture != null) texture.close();
            setup = null;
            view = null;
            texture = null;
        }
    }
}
//#endif
