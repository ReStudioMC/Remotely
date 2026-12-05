package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.restudio.Remodel.graphics.CapturedGraphics;
import redxax.restudio.Remodel.graphics.GL11;
import redxax.restudio.Remodel.graphics.ModelFrame;
import redxax.restudio.Remodel.graphics.ModelViewport;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.graphics.RenderPlatform;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import redxax.restudio.Remodel.minecraft.MinecraftAssets;
import redxax.restudio.Remodel.minecraft.MinecraftFont;
import redxax.restudio.Remodel.minecraft.MinecraftRenderer;
import redxax.restudio.Remodel.minecraft.MinecraftRenderPlatform;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.game.MinecraftRenderScope;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.lwjgl.DesktopMinecraftRenderAccess;
import restudio.rescreen.ui.core.ScreenManager;

import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public final class SunscreenModels implements AutoCloseable {
    private final CapturedGraphics graphics = new CapturedGraphics();
    private final DesktopMinecraftRenderAccess access = new DesktopMinecraftRenderAccess();
    private final SunscreenModelAssets resources = new SunscreenModelAssets(access);
    private final Map<MinecraftRenderScope, MinecraftRenderer> renderers = new IdentityHashMap<>();
    private final SunscreenGeometry geometry;
    private long frame = -1;

    SunscreenModels(SunscreenAssets assets) {
        geometry = new SunscreenGeometry(assets);
        graphics.invalidate(1);
        RenderPlatform.install(graphics, resources);
        MinecraftRenderPlatform.install(access);
    }

    public void draw(SunscreenDrawContext context, int width, int height, Consumer<MinecraftRenderer> action) {
        draw(context, width, height, null, action);
    }

    static final class Orbit {
        final float anchorX;
        final float anchorY;
        private float distance;

        Orbit(float anchorX, float anchorY) { this.anchorX = anchorX; this.anchorY = anchorY; }
        void distance(double value) { distance = (float) value; }
        boolean available() { return Float.isFinite(distance) && distance > 0; }
        float distance() { return distance; }
    }

    void draw(SunscreenDrawContext context, int width, int height, Orbit orbit, Consumer<MinecraftRenderer> action) {
        if (width <= 0 || height <= 0) return;
        ClipRect visible = context.visibleBounds();
        if (visible == null || visible.isEmpty() || context.imageOpacity() <= 0) return;
        float left = (float) Math.floor(visible.left()), top = (float) Math.floor(visible.top());
        float extentX = (float) Math.ceil(visible.right()) - left, extentY = (float) Math.ceil(visible.bottom()) - top;
        if (!(extentX > 0) || !(extentY > 0)) return;
        int pixelsWide = (int) Math.min(32768, extentX), pixelsHigh = (int) Math.min(32768, extentY);
        var screens = ScreenManager.getInstance();
        var screen = screens.getRenderingScreen();
        MinecraftRenderScope scope = screen == null ? null : screen.minecraftRenderScope();
        if (scope != null && !scope.active()) scope = null;
        try (RenderPlatform.Binding ignored = RenderPlatform.bind(graphics, resources)) {
            long revision = screens.frameRevision();
            if (frame != revision) {
                frame = revision;
                renderers.entrySet().removeIf(entry -> {
                    if (entry.getKey() == null || entry.getKey().active()) return false;
                    entry.getValue().close();
                    return true;
                });
            }
            graphics.begin(new ModelViewport(pixelsWide, pixelsHigh, 1, scope == null ? 0 : scope.contentRevision(), 1));
            try {
                graphics.glMatrixMode(GL11.GL_PROJECTION);
                graphics.glMultMatrixf(FloatBuffer.wrap(new float[]{2f / extentX, 0, 0, 0, 0, -2f / extentY, 0, 0, 0, 0, -0.001f, 0, -1 - 2 * left / extentX, 1 + 2 * top / extentY, 0, 1}));
                graphics.glMatrixMode(GL11.GL_MODELVIEW);
                action.accept(renderers.computeIfAbsent(scope, this::renderer));
                try (ModelFrame captured = graphics.finish()) {
                    geometry.submit(captured, left, top, extentX, extentY, orbit, context::mesh);
                }
            } catch (RenderPending pending) {
                graphics.abort();
            } catch (RuntimeException | Error failure) {
                graphics.abort();
                throw failure;
            }
        }
    }

    private MinecraftRenderer renderer(MinecraftRenderScope scope) {
        MinecraftAssets source = new MinecraftAssets() {
            private volatile MinecraftGameAssets assets = current();
            private MinecraftGameAssets current() { return scope == null ? ApplicationHostRegistry.gameAssets() : scope.assets(); }
            @Override public String getMinecraftVersion() { return assets.getMinecraftVersion(); }
            @Override public MinecraftFont font() { return scope == null ? null : scope.font(); }
            @Override public long getRevision() {
                assets = current();
                return scope == null ? assets.contentRevision() : scope.contentRevision();
            }
            @Override public long getReadinessRevision() { return assets.revision(); }
            @Override public boolean supportsWorkerReads() { return assets.supportsWorkerReads(); }
            @Override public byte[] readAsset(String path) throws IOException {
                MinecraftAssetReference name = reference(path);
                MinecraftGameAssets selected = assets;
                return selected.supportsWorkerReads() ? selected.readWorkerBytes(name) : selected.readBytes(name);
            }
            @Override public List<String> listAssets(String prefix, String suffix) {
                MinecraftAssetReference name = reference(prefix);
                return assets.listAssets(name.namespace(), name.path(), suffix).stream().map(MinecraftAssetReference::assetPath).toList();
            }
        };
        return new MinecraftRenderer(source, scope == null ? item -> item : scope::resolve, access);
    }

    private static MinecraftAssetReference reference(String path) {
        if (path.startsWith("assets/")) path = path.substring(7);
        int slash = path.indexOf('/');
        return slash < 0 ? MinecraftAssetReference.of(path) : MinecraftAssetReference.of(path.substring(0, slash), path.substring(slash + 1));
    }

    @Override public void close() {
        try (RenderPlatform.Binding ignored = RenderPlatform.bind(graphics, resources)) {
            try { renderers.values().forEach(MinecraftRenderer::close); }
            finally {
                renderers.clear();
                try { graphics.close(); } finally { resources.close(); }
            }
        }
    }
}
