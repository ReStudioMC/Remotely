package redxax.oxy.remotely.config;

import redxax.oxy.remotely.DesktopRemotelyComposition;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyManager;
import redxax.oxy.remotely.discord.DiscordRpcBridge;
import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.host.DesktopServerHost;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.settings.controllers.CollaborationSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.DesktopPackContentSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.DesktopReProxySettingsCapability;
import redxax.oxy.remotely.ui.settings.controllers.DesktopServerClientSettingsProvider;
import restudio.rebase.Rebase;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.platform.jvm.JvmAppearanceSettingsProvider;
import restudio.rebase.platform.jvm.JvmBackupSettingsProvider;
import restudio.rebase.platform.jvm.JvmInstanceStorageSettingsProvider;
import restudio.rebase.platform.jvm.JvmJavaSettingsProvider;
import restudio.rebase.platform.jvm.JvmLogSettingsProvider;
import restudio.rebase.platform.jvm.JvmLspSettingsProvider;
import restudio.rebase.platform.jvm.JvmMinecraftAssetsSettingsProvider;
import restudio.rebase.platform.jvm.JvmPresetSettingsProvider;
import restudio.rebase.platform.jvm.JvmResourceSettingsProvider;
import restudio.rebase.platform.jvm.JvmReStudioAccountSettingsProvider;
import restudio.rebase.platform.jvm.JvmThemeSettingsProvider;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.util.Notification;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public final class DesktopSettingsScreenFactory {
    private DesktopSettingsScreenFactory() {
    }

    public static SettingsScreen createGlobalSettingsScreen(ReScreen parent, RemotelyConfigManager config) {
        return createGlobalSettingsScreen(parent, config, null);
    }

    public static SettingsScreen createGlobalSettingsScreen(ReScreen parent, RemotelyConfigManager config, String initialTab) {
        JvmInstanceStorageSettingsProvider storage = new JvmInstanceStorageSettingsProvider(config);
        RemotelyClient client = RemotelyClient.INSTANCE;
        ServerScreenHost serverHost = client == null || client.getHost() == null
                ? null : client.getHost().serverScreenHost(client);
        SettingsScreen[] settingsScreen = new SettingsScreen[1];
        AtomicBoolean listenerRegistered = new AtomicBoolean();
        Runnable authStateListener = () -> ScreenManager.getInstance().execute(() -> {
            if (settingsScreen[0] != null) settingsScreen[0].refreshTab("Servers");
        });
        SettingsScreenRuntime runtime = new SettingsScreenRuntime() {
            private CompletableFuture<Void> javaLoading;
            private boolean javaFailed;
            private Setting loading;
            private Setting unavailable;
            private long display;

            public void opened() {
                DiscordRpcBridge.setGlobalSettingsActive();
            }

            public void displayed(SettingsScreen screen) {
                if (listenerRegistered.compareAndSet(false, true)) {
                    settingsScreen[0] = screen;
                    if (serverHost != null) serverHost.addAuthStateListener(authStateListener);
                    if (javaSelected(screen)) categorySelected(screen, "Java");
                }
            }

            @Override
            public void categorySelected(SettingsScreen screen, String category) {
                if (!"Java".equals(category)) return;
                long selected = display;
                screen.execute(() -> {
                    var screens = ScreenManager.getInstance();
                    if (selected != display || !javaSelected(screen) || javaLoading != null) return;
                    var manager = Rebase.get();
                    var request = manager instanceof RemotelyManager remotely ? remotely.readyJavaRuntimes() : manager.getJavaManager().loadRuntimeInventory();
                    javaLoading = request;
                    if (javaFailed) {
                        javaFailed = false;
                        screen.refreshTab("Java");
                    }
                    request.whenComplete((ignored, failure) -> screen.execute(() -> {
                        if (javaLoading != request) return;
                        javaLoading = null;
                        javaFailed = failure != null;
                        screen.refreshTab("Java");
                        if (failure != null && javaSelected(screen) && screens.isScreenActive(screen)) {
                            Notification.error("Could Not Load Java Runtimes", failure);
                        }
                    }));
                });
            }

            @Override
            public List<Setting> javaSettings(Supplier<List<Setting>> settings) {
                if (Rebase.get() instanceof RemotelyManager manager && !manager.javaRuntimesReady()) {
                    if (!javaFailed) return loadingJavaSettings();
                    if (unavailable == null) unavailable = new Setting.Builder("Java Runtimes Unavailable")
                            .addRow("", new MountableButtonWidget.Builder("Retry").onClick(() -> {
                                SettingsScreen screen = settingsScreen[0];
                                if (screen != null) categorySelected(screen, "Java");
                            }).build()).build();
                    return List.of(unavailable);
                }
                try { return settings.get(); }
                catch (ControllerProjection.Unavailable changed) { return loadingJavaSettings(); }
            }

            private List<Setting> loadingJavaSettings() {
                if (loading == null) loading = new Setting.Builder("Java Runtimes").addRow("Loading Java Runtimes").build();
                return List.of(loading);
            }

            private boolean javaSelected(SettingsScreen screen) {
                if (settingsScreen[0] != screen) return false;
                var tab = screen.tabs().getActiveTab();
                return tab != null && "Java".equals(tab.getName());
            }

            public void afterApply() {
                DiscordRpcBridge.reloadSettings();
            }

            public void cleanup() {
                if (listenerRegistered.compareAndSet(true, false)) {
                    display++;
                    javaLoading = null;
                    javaFailed = false;
                    settingsScreen[0] = null;
                    if (serverHost != null) serverHost.removeAuthStateListener(authStateListener);
                }
            }
        };
        GlobalSettingsProviders providers = new GlobalSettingsProviders(
                new JvmAppearanceSettingsProvider(config),
                new JvmThemeSettingsProvider(),
                new DesktopServerClientSettingsProvider(config),
                storage,
                true,
                new DesktopReProxySettingsCapability(connection -> serverHost instanceof DesktopServerHost desktop ? desktop.managedProxyFor(connection) : null),
                null,
                SettingsActionCapability.supported("settings.discord-rpc"),
                new DesktopPackContentSettingsProvider(),
                new JvmJavaSettingsProvider(),
                new JvmLspSettingsProvider(config),
                new JvmMinecraftAssetsSettingsProvider(config),
                null,
                new JvmBackupSettingsProvider(parent, null),
                new JvmPresetSettingsProvider(),
                new JvmResourceSettingsProvider(),
                new JvmReStudioAccountSettingsProvider(DesktopRemotelyComposition.controllerUpdates()),
                new CollaborationSettingsProvider() {},
                new JvmLogSettingsProvider(),
                null,
                runtime);
        return SettingsScreenFactory.createGlobalSettingsScreen(parent, config, providers, initialTab, client != null && client.getComposition().assistantVisible());
    }
}
