package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.sunscreen.api.PlayerBridge;
import restudio.rescreen.platform.ClipboardHandler;
import restudio.rescreen.platform.CursorHandler;
import restudio.rescreen.platform.GalleryMediaProvider;
import restudio.rescreen.platform.HostActionHandler;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.MarkdownMedia;
import restudio.rescreen.platform.ReScreenRuntime;
import restudio.rescreen.platform.assets.ImageAssetRegistry;
import restudio.rescreen.platform.input.GlfwInputMapper;
import restudio.rescreen.platform.input.NativeInputMapper;
import restudio.rescreen.platform.input.ReInputState;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReModifierState;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.ui.core.ScreenManager;

import java.util.HashSet;
import java.util.Set;

final class SunscreenRuntime implements ReScreenRuntime, ReInputState, CursorHandler, ClipboardHandler {
    private final GlfwInputMapper mapper = new GlfwInputMapper();
    private final HostActionHandler actions;
    private final SunscreenAssets assets;
    private final SunscreenText text;
    final Set<Integer> keys = new HashSet<>();
    final Set<Integer> buttons = new HashSet<>();
    int x;
    int y;
    int mods;
    private String clipboard = "";

    SunscreenRuntime(SunscreenAssets assets, SunscreenText text, PlayerBridge bridge, int width, int height) {
        this.assets = assets;
        this.text = text;
        actions = new HostActionHandler() {
            @Override public boolean openBrowser(String url) { return bridge.openBrowser(url); }
        };
        x = width / 2;
        y = height / 2;
    }

    @Override public ImageAssetRegistry imageAssets() { return assets.images(); }
    @Override public GalleryMediaProvider galleryMedia() { return assets.images(); }
    @Override public MarkdownMedia markdownMedia() { return assets.images(); }
    @Override public ClipboardHandler clipboardHandler() { return this; }
    @Override public HostActionHandler hostActions() { return actions; }
    @Override public CursorHandler cursorHandler() { return this; }
    @Override public ITextRenderer textRenderer() { return text; }
    @Override public NativeInputMapper nativeInputMapper() { return mapper; }
    @Override public ReInputState inputState() { return this; }
    @Override public boolean isKeyDown(ReKey key) { return keys.contains(mapper.nativeKey(key)); }
    @Override public boolean isNativeKeyDown(int key) { return keys.contains(key); }
    @Override public ReModifierState modifiers() { return mapper.modifiers(mods); }
    @Override public double mouseX() { return x; }
    @Override public double mouseY() { return y; }
    @Override public boolean isButtonDown(ReMouseButton button) { return buttons.contains(button.code()); }
    @Override public boolean windowFocused() { return true; }
    @Override public boolean supportsDesktopIntegrations() { return false; }
    @Override public boolean supportsWallpaper() { return false; }
    @Override public void execute(Runnable action) { ScreenManager.getInstance().execute(action); }
    @Override public void setClipboard(String value) { clipboard = value == null ? "" : value; }
    @Override public String getClipboard() { return clipboard; }
}
