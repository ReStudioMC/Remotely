package redxax.oxy.remotely.adapters;

import redxax.restudio.Remodel.minecraft.MinecraftScene;

import org.jetbrains.annotations.NotNull;
import net.minecraft.util.FormattedCharSequence;
import org.joml.Matrix4f;
import redxax.oxy.remotely.rematrix.ReContext;
import redxax.oxy.remotely.rematrix.ReScissorStack;
import redxax.oxy.remotely.rematrix.mc.RematrixContext;
import restudio.rescreen.game.tooltip.MinecraftTooltip;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.FadeMask;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.assets.DrawImageOptions;
import restudio.rescreen.platform.assets.ImageAsset;
import restudio.rescreen.platform.desktop.DesktopImageAsset;
import restudio.rescreen.platform.desktop.DesktopImageAssetRegistry.ImageReference;
import restudio.rescreen.platform.ImageOpacity;
import restudio.rescreen.platform.IMatrixStack;
import restudio.rescreen.platform.TextDraw;
import restudio.rescreen.render.PaintFragment;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.ResourceManager;

import java.awt.image.BufferedImage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static redxax.oxy.remotely.rematrix.mc.RematrixContext.restoreAfter;

public class MinecraftDrawContextAdapter implements IDrawContext {
    private final ImageOpacity imageOpacity = new ImageOpacity();

    @Override public boolean imageReady(Identifier id) {
        return ResourceManager.getInstance().imageReady(id);
    }

    @Override public boolean imageReady(ImageAsset image) {
        return image instanceof ImageReference reference ? reference.ready() : image != null && image.width() > 0 && image.height() > 0;
    }

    @Override public float imageOpacity() { return imageOpacity.value(); }
    @Override public int imageOpacityDepth() { return imageOpacity.depth(); }
    @Override public void pushImageOpacity(float alpha) { imageOpacity.push(alpha); }
    @Override public void popImageOpacity() { imageOpacity.pop(); }

    private final ReContext ctx;
    private final IMatrixStack matrices;
    private final Deque<TransformState> transforms = new ArrayDeque<>();
    private Matrix4f transform = new Matrix4f();
    private boolean planarTransform = true;
    private final List<TextDraw> textBatch = new ArrayList<>(64);
    private int textBatchDepth;

    private record TransformState(Matrix4f matrix, boolean planar) {
    }

    public MinecraftDrawContextAdapter(@NotNull ReContext ctx) {
        RematrixContext.prepareFrame();
        this.ctx = ctx;
        this.matrices = new IMatrixStack() {
            @Override
            public void push() {
                flushText();
                ctx.matrices().push();
                transforms.push(new TransformState(new Matrix4f(transform), planarTransform));
            }

            @Override
            public void pop() {
                restoreAfter(() -> flushText(), () -> {
                    try {
                        ctx.matrices().pop();
                    } finally {
                        if (!transforms.isEmpty()) {
                            TransformState state = transforms.pop();
                            transform = state.matrix();
                            planarTransform = state.planar();
                        }
                    }
                });
            }

            @Override
            public void translate(float x, float y, float z) {
                flushText();
                ctx.matrices().translate(x, y, z);
                transform.translate(x, y, z);
            }

            @Override
            public void scale(float x, float y, float z) {
                flushText();
                ctx.matrices().scale(x, y, z);
                transform.scale(x, y, z);
            }

            @Override
            public void rotate(float angle, float x, float y, float z) {
                flushText();
                ctx.matrices().rotate(angle, x, y, z);
                if (x != 0 || y != 0 || z != 1) {
                    planarTransform = false;
                } else {
                    transform.rotateZ((float) Math.toRadians(angle));
                }
            }

            @Override
            public void multiply(float angle) {
                flushText();
                ctx.matrices().multiply(angle);
                transform.rotateZ((float) Math.toRadians(angle));
            }
        };
    }

    @Override
    public IMatrixStack getMatrices() {
        return matrices;
    }

    @Override
    public void drawCursorOverlay(Runnable draw) {
        flushText();
        Matrix4f saved = new Matrix4f(transform);
        boolean savedPlanar = planarTransform;
        ctx.drawCursorOverlay(() -> {
            flushText();
            Matrix4f previous = transform;
            boolean previousPlanar = planarTransform;
            Deque<TransformState> previousTransforms = new ArrayDeque<>(transforms);
            transform = new Matrix4f(saved);
            planarTransform = savedPlanar;
            transforms.clear();
            restoreAfter(draw, () -> restoreAfter(this::flushText, () -> {
                transform = previous;
                planarTransform = previousPlanar;
                transforms.clear();
                transforms.addAll(previousTransforms);
            }));
        });
    }

    @Override public void pushScissorState() { flushText(); ctx.scissors().pushState(); }
    @Override public void popScissorState() { restoreAfter(this::flushText, ctx.scissors()::popState); }
    @Override public void clearScissor() { restoreAfter(this::flushText, ctx.scissors()::clear); }

    @Override
    public boolean scissorFollowsMatrices() {
        return true;
    }

    @Override
    public void enableScissor(float x1, float y1, float x2, float y2) {
        flushText();
        float ax = transform.m00() * x1 + transform.m10() * y1 + transform.m30();
        float ay = transform.m01() * x1 + transform.m11() * y1 + transform.m31();
        float bx = transform.m00() * x2 + transform.m10() * y1 + transform.m30();
        float by = transform.m01() * x2 + transform.m11() * y1 + transform.m31();
        float cx = transform.m00() * x2 + transform.m10() * y2 + transform.m30();
        float cy = transform.m01() * x2 + transform.m11() * y2 + transform.m31();
        float dx = transform.m00() * x1 + transform.m10() * y2 + transform.m30();
        float dy = transform.m01() * x1 + transform.m11() * y2 + transform.m31();
        ctx.scissors().enable(Math.min(Math.min(ax, bx), Math.min(cx, dx)), Math.min(Math.min(ay, by), Math.min(cy, dy)),
            Math.max(Math.max(ax, bx), Math.max(cx, dx)), Math.max(Math.max(ay, by), Math.max(cy, dy)));
    }

    @Override
    public void renderFaded(FadeMask mask, Runnable content) {
        if (mask.width() == 0 || mask.height() == 0) return;
        pushScissorState();
        restoreAfter(() -> {
            enableScissor(mask.x(), mask.y(), mask.x() + mask.width(), mask.y() + mask.height());
            content.run();
            if (mask.leftStrength() > 0f || mask.rightStrength() > 0f) {
                new FadeMask(mask.x(), mask.y(), mask.width(), mask.height(), mask.left(), mask.right(), 0, 0,
                    mask.leftStrength(), mask.rightStrength(), 0f, 0f, mask.background()).drawFallback(this);
            }
            if (mask.top() > 0 && mask.topStrength() > 0f || mask.bottom() > 0 && mask.bottomStrength() > 0f) {
                new FadeMask(mask.x(), mask.y() - 1, mask.width(), mask.height() + 2, 0, 0, mask.top() + 1, mask.bottom() + 1,
                    0f, 0f, mask.topStrength(), mask.bottomStrength(), mask.background()).drawFallback(this);
            }
        }, this::popScissorState);
    }

    @Override
    public boolean scissorsContains(int i, int i1) {
        return ctx.scissors().contains(i, i1);
    }

    @Override
    public ClipRect visibleBounds() {
        if (!planarTransform || !(ctx instanceof RematrixContext mc)) {
            return null;
        }
        ClipRect bounds = mc.viewportBounds();
        if (bounds == null) {
            return null;
        }
        ReScissorStack.ScissorBox scissor = ctx.scissors().getCurrent();
        if (scissor != null) {
            bounds = bounds.intersect(new ClipRect(scissor.getX(), scissor.getY(), scissor.getX() + scissor.getWidth(), scissor.getY() + scissor.getHeight()));
        }
        return bounds.inverseTransform(transform.m00(), transform.m01(), transform.m10(), transform.m11(), transform.m30(), transform.m31());
    }

    @Override
    public void disableScissor() {
        restoreAfter(this::flushText, ctx.scissors()::disable);
    }

    @Override
    public boolean advanceRenderLayer() {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.advanceRenderLayer();
            return true;
        }
        return false;
    }

    @Override
    public boolean beginLayer() {
        flushText();
        return ctx instanceof RematrixContext mc && mc.beginLayer();
    }

    @Override
    public void fill(int x1, int y1, int x2, int y2, int argb) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.fill(x1, y1, x2, y2, argb);
        }
    }

    @Override
    public void fillGradient(int i, int i1, int i2, int i3, int i4, int i5) {
        flushText();
        fillGradient(i, i1, i2, i3, i4, i5, false);
    }

    @Override
    public void fillGradient(int x1, int y1, int x2, int y2, int color1, int color2, boolean horizontal) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.fillGradient(x1, y1, x2, y2, color1, color2, horizontal);
        }
    }

    @Override
    public void fillRoundedRectWithBorders(int x, int y, int width, int height, float roundness, int bgColor, int borderColor, int outerBorderColor) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.fillRoundedRectWithBorders(x, y, width, height, roundness, bgColor, borderColor, outerBorderColor);
        }
    }
    @Override public void drawAnimatedCornerGradient(float v, float v1, float v2, float v3, int i) {}

    @Override
    public void drawFragment(PaintFragment fragment, int x, int y) {
        beginTextBatch();
        restoreAfter(() -> IDrawContext.super.drawFragment(fragment, x, y), this::endTextBatch);
    }

    @Override
    public void beginTextBatch() {
        textBatchDepth++;
    }

    @Override
    public void endTextBatch() {
        if (textBatchDepth == 0) return;
        if (--textBatchDepth == 0) flushText();
    }

    @Override
    public void flushResources() {
        flushText();
    }

    @Override
    public void close() {
        try {
            flushText();
        } finally {
            textBatchDepth = 0;
        }
    }

    private void submitText(FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        if (!(ctx instanceof RematrixContext mc)) return;
        if (textBatchDepth == 0) {
            mc.drawTextSequence(text, x, y, color, shadow);
            return;
        }
        textBatch.add(new TextDraw(text, x, y, color, shadow));
        if (textBatch.size() == 256) flushText();
    }

    private void flushText() {
        if (textBatch.isEmpty()) return;
        try {
            if (ctx instanceof RematrixContext mc) {
                for (TextDraw draw : textBatch) {
                    mc.drawTextSequence((FormattedCharSequence) draw.text(), draw.x(), draw.y(), draw.color(), draw.shadow());
                }
            }
        } finally {
            textBatch.clear();
        }
    }

    @Override
    public void drawText(String text, int x, int y, int color, boolean shadow) {
        if (text == null || text.isEmpty()) return;
        submitText(RematrixContext.prepareText(text, null), x, y, color, ThemeManager.textShadow(shadow));
    }

    @Override
    public void drawRichText(String text, int x, int y, int color, boolean shadow) {
        if (TextRenderer.getTr() instanceof MinecraftTextRendererAdapter adapter) {
            adapter.drawRichText(this, text, x, y, color, shadow);
            return;
        }
        drawText(text, x, y, color, shadow);
    }

    @Override
    public void drawItem(Object item, int x, int y, int z) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawItem(item, x, y, z);
        }
    }

    @Override
    public void drawEntity(Object entity, int x, int y, int z, int size) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawEntity(entity, x, y, z, size);
        }
    }

    @Override
    public void drawPlayer(Object player, int x, int y, int z, int size) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawPlayer(player, x, y, z, size);
        }
    }

    @Override
    public void drawMinecraftTooltip(MinecraftTooltip tooltip, int mouseX, int mouseY, int screenWidth, int screenHeight) {
        flushText();
        ctx.drawMinecraftTooltip(tooltip, mouseX, mouseY, screenWidth, screenHeight);
    }

    @Override
    public void drawMinecraftItemTooltip(Object item, MinecraftTooltip fallback, int mouseX, int mouseY, int screenWidth, int screenHeight) {
        flushText();
        ctx.drawMinecraftItemTooltip(item, fallback, mouseX, mouseY, screenWidth, screenHeight);
    }

    @Override
    public void drawMinecraftScene(MinecraftScene scene, int x, int y, int width, int height) {
        flushText();
        if (ctx instanceof RematrixContext mc) mc.drawMinecraftScene(scene, x, y, width, height);
    }

    @Override
    public void drawItemPreview(Object item, int x, int y, int z, float scale, float rotationX, float rotationY, boolean paused) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawItemPreview(item, x, y, z, scale, rotationX, rotationY, paused);
        }
    }

    @Override
    public void drawEntityPreview(Object entity, int x, int y, int z, int size, float yaw, float pitch, boolean paused) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawEntityPreview(entity, x, y, z, size, yaw, pitch, paused);
        }
    }

    @Override
    public void drawPlayerPreview(Object player, int x, int y, int z, int size, float yaw, float pitch, boolean paused) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawPlayerPreview(player, x, y, z, size, yaw, pitch, paused);
        }
    }

    @Override
    public void drawEntityMousePreview(Object entity, int x, int y, int z, int size, int mouseX, int mouseY, boolean paused) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawEntityMousePreview(entity, x, y, z, size, mouseX, mouseY, paused);
        }
    }

    @Override
    public void drawPlayerMousePreview(Object player, int x, int y, int z, int size, int mouseX, int mouseY, boolean paused) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawPlayerMousePreview(player, x, y, z, size, mouseX, mouseY, paused);
        }
    }

    @Override
    public void drawEntityRelativeMousePreview(Object entity, int x, int y, int z, int size, float relativeMouseX, float relativeMouseY, boolean paused) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawEntityRelativeMousePreview(entity, x, y, z, size, relativeMouseX, relativeMouseY, paused);
        }
    }

    @Override
    public void drawPlayerRelativeMousePreview(Object player, int x, int y, int z, int size, float relativeMouseX, float relativeMouseY, boolean paused) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawPlayerRelativeMousePreview(player, x, y, z, size, relativeMouseX, relativeMouseY, paused);
        }
    }

    @Override
    public void drawStyledText(Object text, int x, int y, int color, boolean shadow) {
        if (!(ctx instanceof RematrixContext mc)) return;
        if (text instanceof FormattedCharSequence sequence) {
            submitText(sequence, x, y, color, ThemeManager.textShadow(shadow));
            return;
        }
        flushText();
        mc.drawStyledText(text, x, y, color, ThemeManager.textShadow(shadow));
    }

    @Override
    public void drawTextBatch(List<TextDraw> draws) {
        if (draws == null || draws.isEmpty()) return;
        beginTextBatch();
        restoreAfter(() -> {
            for (TextDraw draw : draws) {
                if (draw == null) continue;
                if (draw.text() instanceof String text) drawText(text, draw.x(), draw.y(), draw.color(), draw.shadow());
                else drawStyledText(draw.text(), draw.x(), draw.y(), draw.color(), draw.shadow());
            }
        }, this::endTextBatch);
    }

    private void drawBufferedImage(BufferedImage image, float x, float y, float width, float height) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawBufferedImage(image, x, y, width, height);
        }
    }

    private void drawPixelArt(BufferedImage bufferedImage, float x, float y, float width, float height) {
        drawBufferedImage(bufferedImage, x, y, width, height);
    }

    @Override
    public void drawBufferedImage(Identifier identifier, float x, float y, float width, float height) {
        if (!imageReady(identifier)) return;
        flushText();
        if (imageOpacity.value() < 1f) drawImage(identifier, new DrawImageOptions(x, y, width, height, false, 1f));
        else drawBufferedImage(ResourceManager.getInstance().acquireImage(identifier), x, y, width, height);
    }

    @Override
    public void drawPixelArt(Identifier identifier, float x, float y, float width, float height) {
        drawBufferedImage(identifier, x, y, width, height);
    }

    @Override
    public boolean drawImageAsset(ImageAsset image, float x, float y, float width, float height, boolean pixelated) {
        if (image instanceof ImageReference reference) {
            drawImage(reference.id(), new DrawImageOptions(x, y, width, height, pixelated, 1f));
            return true;
        }
        if (!(image instanceof DesktopImageAsset desktop) || desktop.image() == null) return false;
        Identifier id = ResourceManager.getInstance().registerTransientImage(desktop.image());
        drawImage(id, new DrawImageOptions(x, y, width, height, pixelated, 1f));
        return true;
    }

    @Override
    public void drawImage(Identifier identifier, DrawImageOptions options) {
        if (!imageReady(identifier)) return;
        BufferedImage image = ResourceManager.getInstance().acquireImage(identifier);
        if (image == null) return;
        drawImageRegion(identifier, options.x(), options.y(), options.width(), options.height(), 0, 0,
                image.getWidth(), image.getHeight(), options.pixelated(), options.alpha());
    }

    @Override
    public void drawImageRegion(Identifier identifier, float x, float y, float width, float height, float sourceX, float sourceY, float sourceWidth, float sourceHeight, boolean pixelated, float alpha) {
        drawImageRegion(identifier, x, y, width, height, sourceX, sourceY, sourceWidth, sourceHeight, pixelated, alpha, 0xFFFFFFFF);
    }

    @Override
    public void drawImageRegion(Identifier identifier, float x, float y, float width, float height, float sourceX, float sourceY, float sourceWidth, float sourceHeight, boolean pixelated, float alpha, int tint) {
        if (!imageReady(identifier)) return;
        flushText();
        BufferedImage image = ResourceManager.getInstance().acquireImage(identifier);
        if (image == null) return;
        int color = Math.round(imageOpacity.apply(alpha) * 255f) << 24 | tint & 0xFFFFFF;
        int sx = Math.max(0, Math.min(image.getWidth() - 1, Math.round(sourceX)));
        int sy = Math.max(0, Math.min(image.getHeight() - 1, Math.round(sourceY)));
        int sw = Math.max(1, Math.min(image.getWidth() - sx, Math.round(sourceWidth)));
        int sh = Math.max(1, Math.min(image.getHeight() - sy, Math.round(sourceHeight)));
        if (ctx instanceof RematrixContext mc) {
            var handle = ctx.textures().getTexture(image);
            if (mc.drawNativeTexture(handle.getId(), x, y, width, height, sx, sy, sw, sh, handle.getWidth(), handle.getHeight(), color)) {
                return;
            }
        }
        drawBufferedImage(image.getSubimage(sx, sy, sw, sh), x, y, width, height);
    }

    @Override
    public boolean drawNativeTexture(Object texture, float x, float y, float width, float height, float u, float v, float regionWidth, float regionHeight, float textureWidth, float textureHeight, int color) {
        flushText();
        return ctx instanceof RematrixContext mc && mc.drawNativeTexture(texture, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight, imageOpacity.apply(color));
    }

    @Override
    public boolean drawNativeTexture(Object texture, float x, float y, float width, float height, float u, float v, float regionWidth, float regionHeight, float textureWidth, float textureHeight) {
        if (imageOpacity.value() < 1f) return drawNativeTexture(texture, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight, 0xFFFFFFFF);
        flushText();
        if (ctx instanceof RematrixContext mc) {
            return mc.drawNativeTexture(texture, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight);
        }
        return false;
    }

    @Override
    public void drawInvertedRect(float x1, float y1, float x2, float y2) {
        flushText();
        if (ctx instanceof RematrixContext mc) {
            mc.drawInvertedRect(x1, y1, x2, y2);
        }
    }
}
