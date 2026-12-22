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

    public record Category(String group, String tab, String terms) {
    }

    public static final List<Category> GLOBAL_CATEGORIES = List.of(
            new Category("Personalization", "Appearance", "ui scale animations font desktop wallpaper windows taskbar cursor borders shadows"),
            new Category("Personalization", "Theme", "colors accents background text dark light theme presets"),
            new Category("Personalization", "Sounds", "audio volume mute notification sound"),
            new Category("Servers", "Servers", "server defaults automatic refresh terminal console polling scan for servers use custom reverse proxy host user terminal code suggestions precreate quick server keep running auto restart mirror mods hidden servers"),
            new Category("Servers", "Presets", "server presets templates defaults"),
            new Category("Servers", "Java", "jvm java executable runtime installations arguments memory ram"),
            new Category("Servers", "Storage", "paths folders storage location disk cache"),
            new Category("Servers", "Backups", "backup restore retention archive compression"),
            new Category("Workspace", "File Explorer", "files hidden files sorting quick access clipboard transfers editor"),
            new Category("Workspace", "LSP", "language servers completion diagnostics editor"),
            new Category("Content", "Resources", "resources marketplace providers downloads plugins mods modpacks catalogs"),
            new Category("Content", "Pack Content", "resource packs plugins mods server content"),
            new Category("Content", "Minecraft Assets", "minecraft assets textures metadata download cache"),
            new Category("Connectivity", "Connections", "connections hosts panel ssh sftp credentials"),
            new Category("Connectivity", "ReProxy", "domain address ports tunnel forwarding network"),
            new Category("Connectivity", "Discord", "rich presence activity privacy rpc"),
            new Category("Account", "Account", "account sign in login sharing collaboration tokens privacy membership billing"),
            new Category("Advanced", "Logs", "logs logging debug diagnostics"),
            new Category("Advanced", "Development", "developer testing debugging"),
            new Category("Advanced", "About", "version updates license information"));

    private static final Map<String, String> GLOBAL_GROUPS = createGlobalGroups();

    private static Map<String, String> createGlobalGroups() {
        Map<String, String> groups = new LinkedHashMap<>();
        for (Category category : GLOBAL_CATEGORIES) {
            groups.put(category.tab(), category.group());
        }
        return Map.copyOf(groups);
    }

    public static String globalLabel(String tab) {
        return switch (tab) {
            case "Servers" -> "Server Defaults";
            case "LSP" -> "Language Servers";
            case "Account" -> "Account & Collaboration";
            default -> tab;
        };
    }

    public static String globalGroup(String tab) {
        return GLOBAL_GROUPS.getOrDefault("Membership".equals(tab) ? "Account" : tab, "Advanced");
    }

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
        Map<String, Supplier<List<Setting>>> availableTabs = new LinkedHashMap<>();
        availableTabs.put("Appearance", appearance::getSettings);
        availableTabs.put("Theme", () -> {
            List<Setting> settings = new ArrayList<>(theme.getThemeSettings());
            settings.addAll(theme.getAccentSettings());
            return settings;
        });
        availableTabs.put("Sounds", sounds::getSettings);
        availableTabs.put("Servers", servers::getSettings);
        availableTabs.put("Presets", presets::getSettings);
        availableTabs.put("Java", () -> runtime.javaSettings(java::getSettings));
        availableTabs.put("Storage", storage::getSettings);
        availableTabs.put("Backups", backups::getSettings);
        availableTabs.put("File Explorer", explorer::getSettings);
        availableTabs.put("LSP", lsp::getSettings);
        availableTabs.put("Resources", resources::getSettings);
        availableTabs.put("Pack Content", packContent::getSettings);
        availableTabs.put("Minecraft Assets", minecraftAssets::getSettings);
        if (providers.connections() != null) availableTabs.put("Connections", providers.connections());
        availableTabs.put("ReProxy", reProxy::getSettings);
        availableTabs.put("Discord", discord::getSettings);
        availableTabs.put("Account", () -> {
            List<Setting> settings = new ArrayList<>(account.getAccountSettings());
            settings.addAll(collaboration.getSettings());
            return settings;
        });
        availableTabs.put("Logs", logs::getSettings);
        availableTabs.put("Development", development::getSettings);
        availableTabs.put("About", account::getAboutSettings);
        Map<String, Supplier<List<Setting>>> settingsByTab = new LinkedHashMap<>();
        for (Category category : GLOBAL_CATEGORIES) {
            Supplier<List<Setting>> supplier = availableTabs.remove(category.tab());
            if (supplier != null) settingsByTab.put(category.tab(), supplier);
        }
        settingsByTab.putAll(availableTabs);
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
        }.groupCategories(SettingsScreenFactory::globalGroup).categoryLabels(SettingsScreenFactory::globalLabel);
    }
}
