package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.sunscreen.api.PlayerBridge;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.game.SourceMinecraftGameAssets;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.lwjgl.MinecraftAssetSource;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

final class SunscreenHost implements ApplicationHost {
    private final ScreenManager screens = ScreenManager.getInstance();
    private final PlayerBridge bridge;
    private final ServerScreenHost server;
    private final SunscreenText text;
    private final MinecraftGameAssets game;
    private final LinkedBlockingQueue<Runnable> cleanup = new LinkedBlockingQueue<>();
    private boolean closing;
    private boolean released;

    SunscreenHost(PlayerBridge bridge, PlayerTarget target, SunscreenText text) {
        this.bridge = bridge;
        this.text = text;
        server = target.serverHost(this);
        game = new SourceMinecraftGameAssets(new MinecraftAssetSource() {
            @Override public byte[] readAsset(String path) { return bridge.asset("assets/" + path); }
            @Override public List<String> listAssets(String prefix, String suffix) { return bridge.assets(prefix, suffix); }
            @Override public long getRevision() { return bridge.assetRevision(); }
            @Override public boolean supportsWorkerReads() { return true; }
            @Override public String getMinecraftVersion() { return bridge.gameVersion(); }
        });
    }

    @Override public ServerScreenHost serverScreenHost(RemotelyClient client) { return server; }
    @Override public boolean supportsDesktopIntegrations() { return false; }
    @Override public boolean managesPrimaryScreen() { return false; }
    @Override public boolean shouldCloseRootScreen() { return true; }
    @Override public synchronized void setScreen(Screen screen) { if (!closing) screens.setScreen(screen); }
    @Override public Screen getCurrentScreen() { return screens.getCurrentScreen(); }
    @Override public void openParentScreen(Screen screen, Object parent) { screens.goBack(screen, parent instanceof Screen previous ? previous : null); }
    @Override public void ensureTextRenderer() { RemotelyClient.tr = text; }
    @Override public Object getFontIdentifier(String namespace, String name) { return text.resolveFont(namespace + ":" + name); }
    @Override public MinecraftGameAssets getGameAssets() { return game; }
    @Override public String getGameVersion() { return bridge.gameVersion(); }
    @Override public String getGameUUID() { return bridge.access().player(); }
    @Override public String getGameUserName() { return bridge.access().player(); }
    @Override public void setClipboard(String value) { screens.clipboardHandler().setClipboard(value); }

    @Override public synchronized void execute(Runnable action) {
        if (released) return;
        if (closing) cleanup.add(action);
        else screens.execute(action);
    }

    @Override public void notify(String title, String message, ReSyncNotificationLevel level, Throwable failure) {
        execute(() -> new Notification.Builder().message(title).description(message).cause(failure).type(switch (level) {
            case ERROR -> Notification.Type.ERROR;
            case WARN -> Notification.Type.WARN;
            case SUCCESS -> Notification.Type.SUCCESS;
            default -> Notification.Type.INFO;
        }).build());
    }

    @Override public void notify(String title, String message, ReSyncNotificationLevel level) { notify(title, message, level, null); }

    synchronized void closing() { closing = true; }

    void release(RemotelyClient client) {
        Async<Void> drain = client.drainedClose();
        drain.whenComplete((unused, failure) -> cleanup.offer(() -> {}));
        boolean interrupted = false;
        try {
            while (!drain.isDone()) {
                try { cleanup.take().run(); }
                catch (InterruptedException stopped) { interrupted = true; }
            }
            if (drain.failure() != null) throw new IllegalStateException("Could Not Release Player Presentation", drain.failure());
        } finally {
            synchronized (this) {
                released = true;
                cleanup.clear();
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
