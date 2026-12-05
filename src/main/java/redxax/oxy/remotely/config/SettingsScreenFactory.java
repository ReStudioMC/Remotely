package redxax.oxy.remotely.config;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.CollaborationSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.PackContentSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ReProxySettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerClientSettingsController;
import restudio.rebase.settings.controllers.AppearanceSettingsController;
import restudio.rebase.settings.controllers.BackupSettingsController;
import restudio.rebase.settings.controllers.ExplorerSettingsController;
import restudio.rebase.settings.controllers.InstanceStorageSettingsController;
import restudio.rebase.settings.controllers.JavaManagerController;
import restudio.rebase.settings.controllers.LogSettingsController;
import restudio.rebase.settings.controllers.LspSettingsController;
import restudio.rebase.settings.controllers.MinecraftAssetsSettingsController;
import restudio.rebase.settings.controllers.PresetSettingsController;
import restudio.rebase.settings.controllers.RebaseDevelopmentSettingsController;
import restudio.rebase.settings.controllers.ResourceSettingsController;
import restudio.rebase.settings.controllers.ReStudioAccountSettingsController;
import restudio.rebase.settings.controllers.SoundSettingsController;
import restudio.rebase.settings.controllers.ThemeController;
import restudio.rescreen.ui.desktop.DesktopWindowBehaviorProvider;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.settings.options.ConfigOption;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

public final class SettingsScreenFactory {
    public static final String SHOW_REGEN_BUTTONS = "Show Regen Buttons";

    private SettingsScreenFactory() {
    }

    public static SettingsScreen createGlobalSettingsScreen(ReScreen parent, RemotelyConfigStore config, GlobalSettingsProviders providers) {
        return createGlobalSettingsScreen(parent, config, providers, null);
    }

    public static SettingsScreen createGlobalSettingsScreen(ReScreen parent, RemotelyConfigStore config, GlobalSettingsProviders providers, String initialTab) {
        return createGlobalSettingsScreen(parent, config, providers, initialTab, false);
    }

    static SettingsScreen createGlobalSettingsScreen(ReScreen parent, RemotelyConfigStore config, GlobalSettingsProviders providers, String initialTab, boolean regenAvailable) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(providers, "providers");
        SettingsScreenRuntime runtime = Objects.requireNonNull(providers.runtime(), "providers.runtime");
        List<ConfigOption<?>> miscellaneousOptions = regenAvailable ? List.of(ConfigOption.<Boolean>builder(SHOW_REGEN_BUTTONS)
                .description("Show The Regen Button In Server Details, ReSync Studio, And The File Editor")
                .bind(config::getShowRegenButtons, config::setShowRegenButtons)
                .defaultValue(config.defaults().getShowRegenButtons())
                .build()) : List.of();
        AppearanceSettingsController appearance = new AppearanceSettingsController(config, providers.appearance(), miscellaneousOptions);
        ThemeController theme = new ThemeController(providers.theme());
        SoundSettingsController sounds = new SoundSettingsController(config);
        ServerClientSettingsController servers = new ServerClientSettingsController(config, providers.servers());
        InstanceStorageSettingsController storage = new InstanceStorageSettingsController(providers.storage());
        ReProxySettingsController reProxy = new ReProxySettingsController(providers.reProxy());
        DiscordRpcSettingsController discord = new DiscordRpcSettingsController(providers.discordInstance(), config, providers.discord());
        PackContentSettingsController packContent = new PackContentSettingsController(config, providers.packContent());
        JavaManagerController java = new JavaManagerController(providers.java());
        LspSettingsController lsp = new LspSettingsController(providers.lsp());
        MinecraftAssetsSettingsController minecraftAssets = new MinecraftAssetsSettingsController(providers.minecraftAssets());
        ExplorerSettingsController explorer = providers.explorerUnavailableReason() == null
                ? new ExplorerSettingsController(config)
                : new ExplorerSettingsController(config, providers.explorerUnavailableReason());
        BackupSettingsController backups = new BackupSettingsController(parent, providers.backups());
        PresetSettingsController presets = new PresetSettingsController(parent, providers.presets());
        ResourceSettingsController resources = new ResourceSettingsController(config, providers.resources());
        ReStudioAccountSettingsController account = new ReStudioAccountSettingsController(providers.account());
        CollaborationSettingsController collaboration = new CollaborationSettingsController(config, providers.collaboration());
        LogSettingsController logs = new LogSettingsController(providers.logs());
        RebaseDevelopmentSettingsController development = new RebaseDevelopmentSettingsController(config);
        Map<String, Supplier<List<Setting>>> settingsByTab = new LinkedHashMap<>();
        settingsByTab.put("Appearance", appearance::getSettings);
        settingsByTab.put("Theme", () -> {
            List<Setting> settings = new ArrayList<>(theme.getThemeSettings());
            settings.addAll(theme.getAccentSettings());
            return settings;
        });
        settingsByTab.put("Sounds", sounds::getSettings);
        settingsByTab.put("Servers", servers::getSettings);
        settingsByTab.put("Storage", storage::getSettings);
        settingsByTab.put("ReProxy", reProxy::getSettings);
        settingsByTab.put("Discord", discord::getSettings);
        settingsByTab.put("Pack Content", packContent::getSettings);
        settingsByTab.put("Java", () -> runtime.javaSettings(java::getSettings));
        settingsByTab.put("LSP", lsp::getSettings);
        settingsByTab.put("Minecraft Assets", minecraftAssets::getSettings);
        settingsByTab.put("File Explorer", explorer::getSettings);
        settingsByTab.put("Backups", backups::getSettings);
        settingsByTab.put("Presets", presets::getSettings);
        settingsByTab.put("Resources", resources::getSettings);
        settingsByTab.put("Account", () -> {
            List<Setting> settings = new ArrayList<>(account.getAccountSettings());
            settings.addAll(collaboration.getSettings());
            return settings;
        });
        settingsByTab.put("About", account::getAboutSettings);
        if (providers.connections() != null) settingsByTab.put("Connections", providers.connections());
        settingsByTab.put("Logs", logs::getSettings);
        settingsByTab.put("Development", development::getSettings);
        boolean[] active = {false};
        Runnable cleanup = () -> {
            if (active[0]) {
                active[0] = false;
                backups.cleanup();
                resources.cleanup();
                account.cleanup();
                reProxy.cleanup();
                runtime.cleanup();
            }
        };
        return new SettingsScreen(parent, "Remotely Settings", settingsByTab, () -> {
            if (providers.applyStorageBeforeSave()) storage.apply();
            runtime.beforeSave();
            config.save();
            RemotelyClient client = RemotelyClient.INSTANCE;
            if (client != null && client.getComposition().configManager() == config) {
                var activeCollaboration = client.collaboration();
                if (activeCollaboration != null) activeCollaboration.setDirectConnections(config.getCollaborationDirectConnections());
            }
            config.apply();
            runtime.afterApply();
        }, cleanup, "Membership".equals(initialTab) ? "Account" : initialTab) {
            {
                enableLegacyPaintCaching();
                backups.settingsOwner(() -> this);
                java.settingsOwner(this);
            }

            public String getDesktopAppId() { return "global-settings"; }
            public String getDesktopAppTitle() { return "Settings"; }
            public String getDesktopAppIconPath() { return "remotely.png"; }

            @Override
            public void onDisplayed() {
                super.onDisplayed();
                if (!active[0]) {
                    active[0] = true;
                    resources.activate();
                    reProxy.owner(() -> this);
                    reProxy.activate();
                    runtime.opened();
                    runtime.displayed(this);
                }
            }

            @Override
            public void setActiveContainer(Container container) {
                super.setActiveContainer(container);
                if (!active[0]) return;
                var tab = tabs().getActiveTab();
                if (tab != null && tab.getContainer() == container) runtime.categorySelected(this, tab.getName());
            }

            @Override
            public void removed() {
                cleanup.run();
                super.removed();
            }

            @Override
            public DesktopWindowBehavior getDesktopWindowBehavior() {
                return DesktopWindowBehaviorProvider.DesktopWindowBehavior.SINGLETON;
            }
        };
    }
}
