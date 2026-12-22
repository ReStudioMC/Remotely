package redxax.oxy.remotely.android;

import android.os.Build;
import redxax.oxy.remotely.android.AndroidConfig.NotificationSetting;
import redxax.oxy.remotely.config.GlobalSettingsProviders;
import redxax.oxy.remotely.config.SettingsScreenFactory;
import redxax.oxy.remotely.config.SettingsScreenRuntime;
import redxax.oxy.remotely.ui.settings.controllers.CollaborationSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.PackContentSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ReProxySettingsCapability;
import redxax.oxy.remotely.ui.settings.controllers.ServerClientSettingsProvider;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.DeveloperCapabilityProviders;
import restudio.rebase.minecraft.assets.MinecraftPanoramaManager;
import restudio.rebase.preset.OptionsPreset;
import restudio.rebase.preset.ResourceCollectionEntry;
import restudio.rebase.preset.ResourceList;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.community.ReStudioAccountManagementProvider;
import restudio.rebase.restudio.community.ReStudioCommunityProvider;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rebase.settings.controllers.AppearanceSettingsProvider;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.settings.controllers.InstanceStorageSettingsProvider;
import restudio.rebase.settings.controllers.JavaSettingsProvider;
import restudio.rebase.settings.controllers.LogSettingsProvider;
import restudio.rebase.settings.controllers.LspSettingsProvider;
import restudio.rebase.settings.controllers.MinecraftAssetsSettingsProvider;
import restudio.rebase.settings.controllers.PanoramaLibrary;
import restudio.rebase.minecraft.assets.MinecraftAssetsManager;
import restudio.rescreen.platform.android.AndroidReScreenView;
import restudio.rebase.settings.controllers.PresetSettingsProvider;
import restudio.rebase.settings.controllers.ReStudioAccountSettingsProvider;
import restudio.rebase.settings.controllers.ResourceSettingsProvider;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rebase.settings.controllers.ThemeSettingsProvider;
import restudio.rescreen.logging.ConsolePolicy;
import restudio.rescreen.logging.LogType;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ControlStyle;
import restudio.rescreen.theme.Theme;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.settings.options.ConfigOption;
import restudio.rescreen.ui.settings.options.OptionEditor;
import restudio.rescreen.ui.widgets.LineGraphWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Identifier;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class AndroidSettings {
    private static final String LOCAL = "This Action Requires A Local Desktop Runtime";
    private static final String PICKER = "File Selection Is Unavailable On Android";

    private AndroidSettings() { }

    static SettingsScreen create(ReScreen parent, AndroidConfig config, AndroidReScreenView view, String initialTab) {
        SettingsScreen[] active = new SettingsScreen[1];
        Runnable refreshServers = () -> {
            if (active[0] != null) active[0].refreshTab("Servers");
        };
        GlobalSettingsProviders providers = new GlobalSettingsProviders(appearance(config, view), theme(config), servers(config, refreshServers),
                InstanceStorageSettingsProvider.unavailable("Android App Storage", "Android App Storage", LOCAL), false,
                ReProxySettingsCapability.unavailable(ReStudio.getInstance().isAuthenticated(), "Manage ReProxy From Its Server"), null,
                SettingsActionCapability.unavailable("settings.discord-rpc", "Discord Activity Is Unavailable On Android"),
                PackContentSettingsProvider.unavailable("Pack Content Refresh Is Unavailable On Android"), java(), lsp(config), assets(config),
                "Android Uses The Integrated File Explorer", BackupSettingsProvider.unavailable(true, LOCAL), presets(), resources(), account(((RemotelyApplication) view.getContext().getApplicationContext()).updates()),
                new CollaborationSettingsProvider() {}, logs(config), () -> connections(config), new SettingsScreenRuntime() {
                    @Override public void afterApply() { config.notificationsChanged(); }
                });
        active[0] = SettingsScreenFactory.createGlobalSettingsScreen(parent, config, providers, initialTab);
        return active[0];
    }

    private static List<Setting> connections(AndroidConfig config) {
        Setting.Builder background = new Setting.Builder("Background Connections");
        notificationOption(background, config, NotificationSetting.KEEP_ALIVE, "Keep Connections Active",
                "Help Keep Server Connections Active In The Background With An Ongoing Notification.");
        notificationOption(background, config, NotificationSetting.LIVE_UPDATES, "Live Updates",
                "Request Live Updates On Android 16 Or Later. Your Device Controls Whether A Status Capsule Appears.");
        Setting.Builder details = new Setting.Builder("Notification Details");
        notificationOption(details, config, NotificationSetting.PLAYER_EVENTS, "Player Events",
                "Show Player Joins And Leaves In Notifications While Remotely Is In The Background.");
        notificationOption(details, config, NotificationSetting.PLAYER_COUNT, "Player Count", "Show The Current Player Count.");
        notificationOption(details, config, NotificationSetting.SERVER_STATE, "Server State", "Show Whether Your Servers Are Running Or Stopped.");
        notificationOption(details, config, NotificationSetting.RESOURCE_USAGE, "Resource Usage", "Show Available CPU And Memory Usage.");
        notificationOption(details, config, NotificationSetting.LOCK_SCREEN_DETAILS, "Lock Screen Details",
                "Allow Server Names, Player Activity, And Usage Details On Your Lock Screen.");
        AndroidReScreenView view = (AndroidReScreenView) manager().runtime();
        AndroidNetworkUsage usage = ((RemotelyApplication) view.getContext().getApplicationContext()).networkUsage();
        return List.of(background.build(), details.build(), networkUsage(usage));
    }

    private static Setting networkUsage(AndroidNetworkUsage usage) {
        Setting.Builder section = new Setting.Builder("Network Usage");
        section.addRow("", usageNote("All Remotely Traffic", "Servers, HTTP, WebSockets, Assets And DEV Diagnostic Uploads.",
                "Android App Traffic Only. No Per-Server, Per-Link Or Whole-Phone Breakdown."));
        section.addRow("Current Download", new UsageValue(usage, value -> currentRate(value, value.download())));
        section.addRow("Current Upload", new UsageValue(usage, value -> currentRate(value, value.upload())));
        section.addRow("60s Average Download / Upload", new UsageValue(usage, value -> windowRate(value, value.averageDownload(), value.averageUpload())));
        section.addRow("60s Peak Download / Upload", new UsageValue(usage, value -> windowRate(value, value.peakDownload(), value.peakUpload())));
        section.addRow("Session Download / Upload", new UsageValue(usage, value -> (value.partial() ? "At Least " : "")
                + AndroidNetworkUsage.bytes(value.totalDownload()) + " / " + AndroidNetworkUsage.bytes(value.totalUpload())));
        UsageValue diagnostics = new UsageValue(usage, value -> AndroidNetworkUsage.rate(value.diagnosticsRate())
                + " · Session " + AndroidNetworkUsage.bytes(value.diagnosticsTotal()));
        diagnostics.setHint("Outbound Diagnostic Body Bytes Written. Includes Retries. Excludes Protocol Bytes. Payload Bytes Differ From Total App Traffic.");
        section.addRow("Diagnostics Payload TX", diagnostics);
        UsageValue memory = new UsageValue(usage, value -> AndroidNetworkUsage.bytes(value.heapUsed()) + " / " + AndroidNetworkUsage.bytes(value.heapLimit()));
        memory.setHint("App Java Heap Usage And Limit. Excludes Native And Graphics Memory.");
        section.addRow("App Memory", memory);
        section.addRow("Sample Interval", new UsageValue(usage, value -> !value.supported() ? "App Counters Unavailable"
                : value.intervalMillis() == 0 ? "Waiting For First Sample" : AndroidNetworkUsage.seconds(value.intervalMillis()) + "s"));
        LineGraphWidget graph = new LineGraphWidget();
        graph.setTitle("App Download + Upload");
        graph.setHelp("Last 60s · Interval Rates");
        graph.setMinimumSpacing(8);
        graph.setVerticalScrolling(false);
        graph.setValueFormatter(AndroidNetworkUsage::rate);
        graph.entranceAnimationEnabled = false;
        UsageValue coverage = new UsageValue(usage, value -> {
            graph.setPoints(value.points());
            graph.setSummary(!value.supported() ? "App Counters Unavailable" : !value.running() ? "Paused"
                    : value.coverageMillis() == 0 ? "Collecting First Interval" : "Observed " + AndroidNetworkUsage.seconds(value.coverageMillis()) + "s Of 60s");
            return AndroidNetworkUsage.seconds(value.coverageMillis()) + "s / 60s";
        });
        coverage.setWidth(110);
        graph.setHeaderWidget(coverage);
        section.addRow("", graph);
        section.addRow("", usageNote("Observed Rates", "Average Uses Actual Coverage. Peak Uses Sample Interval Rates, Usually 1s.",
                "Rates Restart After Pauses Or Sampling Gaps Over 5s. Session Totals Start With This App Process And Include Traffic During Pauses. Counter Resets Make Totals A Lower Bound."));
        return section.build();
    }

    private static String currentRate(AndroidNetworkUsage.Snapshot value, double rate) {
        return !value.supported() ? "Unavailable" : !value.running() ? "Paused" : value.intervalMillis() == 0 ? "Collecting" : AndroidNetworkUsage.rate(rate);
    }

    private static String windowRate(AndroidNetworkUsage.Snapshot value, double download, double upload) {
        return !value.supported() ? "Unavailable" : value.coverageMillis() == 0 ? "Collecting"
                : AndroidNetworkUsage.rate(download) + " / " + AndroidNetworkUsage.rate(upload);
    }

    private static MountableButtonWidget usageNote(String title, String description, String detail) {
        MountableButtonWidget note = new MountableButtonWidget.Builder(title).description(description).hiddenText(detail).build();
        note.setHint(description + " " + detail);
        note.setEnableHoverColors(false);
        note.setCursorHoverReactive(false);
        note.entranceAnimationEnabled = false;
        return note;
    }

    private static final class UsageValue extends TextInputWidget {
        private final AndroidNetworkUsage usage;
        private final Function<AndroidNetworkUsage.Snapshot, String> text;
        private long revision = -1;

        private UsageValue(AndroidNetworkUsage usage, Function<AndroidNetworkUsage.Snapshot, String> text) {
            super(0, 0, 220, 20);
            this.usage = usage;
            this.text = text;
            setActive(false);
            setCollaborationEnabled(false);
            setCursorHoverReactive(false);
            entranceAnimationEnabled = false;
            refresh();
        }

        @Override public boolean canBeFocused() { return false; }

        @Override public void tick() {
            refresh();
            super.tick();
        }

        private void refresh() {
            AndroidNetworkUsage.Snapshot value = usage.snapshot();
            if (revision == value.revision()) return;
            revision = value.revision();
            setText(text.apply(value));
        }
    }

    private static void notificationOption(Setting.Builder section, AndroidConfig config, NotificationSetting setting, String label, String description) {
        section.addOption(ConfigOption.<Boolean>builder(label).description(description)
                .bind(() -> config.notificationValue(setting), value -> config.setNotificationValue(setting, value))
                .defaultValue(setting.defaultValue()).build());
    }

    private static AppearanceSettingsProvider appearance(AndroidConfig config, AndroidReScreenView view) {
        MinecraftPanoramaManager panoramas = config.panoramaManager();
        RemotelyApplication application = (RemotelyApplication) view.getContext().getApplicationContext();
        return new AppearanceSettingsProvider() {
            public boolean windowsWallpaper() { return false; }
            public Supplier<Async<String>> customImagePicker() { return () -> application.pickWallpaper(view); }
            public void discardCustomImage(String reference) { view.discardWallpaper(reference); }
            public boolean minecraftPanorama() { return true; }
            public List<String> panoramaVersions() { return panoramas.getVersions(); }
            public String displayPanoramaVersion(String value) { return panoramas.displayTarget(value); }
            public PanoramaLibrary panoramas() { return panoramas.library(); }
            public OptionEditor.Catalog<String> panoramaCatalog() { return panoramas.getCatalog(); }
            public boolean showUnavailableControls() { return true; }
            public boolean guiScaleAvailable() { return true; }
            public boolean available(String control) {
                return switch (control) {
                    case DESKTOP_MODE -> view.desktopModeAvailable();
                    case WALLPAPER, WALLPAPER_SOURCE, CUSTOM_IMAGE, RANDOM_PANORAMAS, PANORAMA_VERSION, PANORAMA_SPEED, PANORAMA_BLUR -> view.supportsWallpaper();
                    default -> false;
                };
            }
        };
    }

    private static ThemeSettingsProvider theme(AndroidConfig config) {
        return new ThemeSettingsProvider() {
            public Screen currentScreen() { return manager().getCurrentScreen(); }
            public Theme currentTheme() { return ThemeManager.getCurrentTheme(); }
            public Theme theme(String name) { return ThemeManager.getTheme(name); }
            public List<String> themeNames() { return new ArrayList<>(ThemeManager.getRegisteredThemes().keySet()); }
            public Accent accent(String name) { return ThemeManager.getAccent(name); }
            public int registeredAccentCount() { return ThemeManager.getRegisteredAccents().size(); }
            public boolean textShadow() { return config.getShadow(); }
            public ControlStyle controlStyle() { return ThemeManager.getControlStyle(); }
            public void setControlStyle(ControlStyle style) { config.setControlStyle(style); }
            public void registerTheme(Theme theme) { ThemeManager.registerTheme(theme); }
            public void removeTheme(String name) { ThemeManager.removeTheme(name); }
            public void selectTheme(String name) { config.setCurrentTheme(name); ThemeManager.setCurrentTheme(name); }
            public void save() { ThemeManager.saveConfiguration(); }
            public Identifier colorPreview(int color) { return manager().imageAssets().registerSolidColor(color); }
            public CapabilityDescriptor capability(String id) { return CapabilityDescriptor.unavailable(id, PICKER); }
            public void importTheme(SettingsScreen screen, Consumer<String> imported) { throw unavailable(PICKER); }
            public void exportTheme(Theme theme) { throw unavailable(PICKER); }
        };
    }

    private static ServerClientSettingsProvider servers(AndroidConfig config, Runnable refresh) {
        return new ServerClientSettingsProvider() {
            public boolean available(String control) { return TERMINAL_SUGGESTIONS.equals(control); }
            public boolean desktopInventory() { return false; }
            public List<HiddenServer> hiddenServers() {
                return config.getHiddenRestudioServers().stream().map(id -> new HiddenServer(id, "ReStudio", "", () -> {
                    config.unhideRestudioServer(id);
                    refresh.run();
                })).toList();
            }
        };
    }

    private static JavaSettingsProvider java() {
        return new JavaSettingsProvider() {
            public String applicationName() { return "Remotely"; }
            public List<Runtime> runtimes() { return List.of(); }
            public List<Host> remoteHosts() { return List.of(); }
            public List<Runtime> remoteRuntimes(Host host) { return List.of(); }
            public SettingsActionCapability localInstallCapability() { return SettingsActionCapability.unavailable("settings.java.install", LOCAL); }
            public SettingsActionCapability remoteRefreshCapability(Host host) { return SettingsActionCapability.unavailable("settings.java.remote-refresh", LOCAL); }
            public SettingsActionCapability remoteInstallCapability(Host host) { return SettingsActionCapability.unavailable("settings.java.remote-install", LOCAL); }
            public Async<Void> installLocal(int version) { return Async.failed(unavailable(LOCAL)); }
            public Async<Void> refreshRemote(Host host) { return Async.failed(unavailable(LOCAL)); }
            public Async<Void> installRemote(Host host, int version) { return Async.failed(unavailable(LOCAL)); }
        };
    }

    private static LspSettingsProvider lsp(AndroidConfig config) {
        DeveloperCapabilityProvider.Settings settings = DeveloperCapabilityProviders.resolveSettings(config);
        return new LspSettingsProvider() {
            public DeveloperCapabilityProvider.Settings settings() { return settings; }
            public boolean supportInstalled() { return false; }
            public boolean runtimeInstalled() { return false; }
            public String provisionState() { return "UNAVAILABLE"; }
            public String provisionDetail() { return LOCAL; }
            public SettingsActionCapability installCapability() { return SettingsActionCapability.unavailable("settings.lsp.install", LOCAL); }
            public SettingsActionCapability openCapability() { return SettingsActionCapability.unavailable("settings.lsp.open", LOCAL); }
            public SettingsActionCapability removeCapability() { return SettingsActionCapability.unavailable("settings.lsp.remove", LOCAL); }
            public void install(ReScreen screen, Runnable ready) { throw unavailable(LOCAL); }
            public void openSupportDirectory() throws IOException { throw new IOException(LOCAL); }
            public void remove(Runnable removed) { throw unavailable(LOCAL); }
        };
    }

    private static MinecraftAssetsSettingsProvider assets(AndroidConfig config) {
        MinecraftAssetsSettingsProvider.Settings settings = new MinecraftAssetsSettingsProvider.Settings() {
            public MinecraftAssetsSettingsProvider.Settings defaultAssetSettings() { return MinecraftAssetsSettingsProvider.Settings.fromConfig(config.defaults()); }
            public boolean enabled() { return config.isMinecraftAssetsEnabled(); }
            public void enabled(boolean value) { config.setMinecraftAssetsEnabled(value); MinecraftAssetsManager.notifyConfigurationChanged(); }
            public boolean managed() { return config.isMinecraftAssetsManagedEnabled(); }
            public void managed(boolean value) { config.setMinecraftAssetsManagedEnabled(value); MinecraftAssetsManager.notifyConfigurationChanged(); }
            public boolean autoDownload() { return config.isMinecraftAssetsAutoDownloadEnabled(); }
            public void autoDownload(boolean value) { config.setMinecraftAssetsAutoDownloadEnabled(value); MinecraftAssetsManager.notifyConfigurationChanged(); }
            public boolean askBeforeDownload() { return config.isMinecraftAssetsAskBeforeDownload(); }
            public void askBeforeDownload(boolean value) { config.setMinecraftAssetsAskBeforeDownload(value); MinecraftAssetsManager.notifyConfigurationChanged(); }
            public String versionTarget() { return config.getMinecraftAssetsVersionTarget(); }
            public void versionTarget(String value) { config.setMinecraftAssetsVersionTarget(value); MinecraftAssetsManager.notifyConfigurationChanged(); }
        };
        return new MinecraftAssetsSettingsProvider() {
            public Settings settings() { return settings; }
            private MinecraftAssetsManager assets() {
                MinecraftAssetsManager current = MinecraftAssetsManager.getInstance();
                if (current == null) throw unavailable("Minecraft Assets Are Preparing");
                return current;
            }
            public boolean installed() { MinecraftAssetsManager current = MinecraftAssetsManager.getInstance(); return current != null && current.getActiveAssetsDir() != null; }
            public String statusBadge() { MinecraftAssetsManager current = MinecraftAssetsManager.getInstance(); return current == null ? "Preparing" : current.getStatusBadge(); }
            public String statusDescription() { MinecraftAssetsManager current = MinecraftAssetsManager.getInstance(); return current == null ? "Preparing Minecraft Assets" : current.getStatusDescription(); }
            public SettingsActionCapability installCapability() { return SettingsActionCapability.supported("settings.minecraft-assets.install"); }
            public SettingsActionCapability openCapability() { return SettingsActionCapability.unavailable("settings.minecraft-assets.open", "Minecraft Assets Are Stored In Private App Storage"); }
            public SettingsActionCapability removeCapability() { return SettingsActionCapability.supported("settings.minecraft-assets.remove"); }
            public void install(ReScreen screen) { assets().requestProvision(screen, true, false); }
            public void open() { throw unavailable("Minecraft Assets Are Stored In Private App Storage"); }
            public void remove() { assets().removeManagedAssets(); }
        };
    }

    private static PresetSettingsProvider presets() {
        return new PresetSettingsProvider() {
            public Screen currentScreen() { return manager().getCurrentScreen(); }
            public void execute(Runnable action) { manager().execute(action); }
            public List<ResourceList> resourceLists() { return List.of(); }
            public void addResourceList(ResourceList list) { throw unavailable(LOCAL); }
            public void removeResourceList(ResourceList list) { throw unavailable(LOCAL); }
            public void saveResourceLists() { throw unavailable(LOCAL); }
            public List<OptionsPreset> optionsPresets() { return List.of(); }
            public void addOptionsPreset(OptionsPreset preset) { throw unavailable(LOCAL); }
            public void removeOptionsPreset(OptionsPreset preset) { throw unavailable(LOCAL); }
            public void saveOptionsPresets() { throw unavailable(LOCAL); }
            public List<PresetInstance> instances() { return List.of(); }
            public Async<ResourceList> importResources(PresetInstance instance, String name) { return Async.failed(unavailable(LOCAL)); }
            public Async<String> importOptions(PresetInstance instance) { return Async.failed(unavailable(LOCAL)); }
            public void browseResources(Screen parent, Consumer<List<ResourceCollectionEntry>> selected) { throw unavailable(LOCAL); }
            public void editResourceList(Screen parent, ResourceList list, Runnable closed) { throw unavailable(LOCAL); }
            public Accent accent(String name) { return ThemeManager.getAccent(name); }
            public CapabilityDescriptor capability(String id) { return CapabilityDescriptor.unavailable(id, LOCAL); }
        };
    }

    private static ResourceSettingsProvider resources() {
        return new ResourceSettingsProvider() {
            public List<String> providers() { return List.of(); }
            public Async<List<Scope>> instances() { return Async.completed(List.of()); }
            public Async<Void> refresh(String id) { return Async.failed(unavailable(LOCAL)); }
            public Async<Void> purge(String id) { return Async.failed(unavailable(LOCAL)); }
            public CapabilityDescriptor capability(String id) { return CapabilityDescriptor.unavailable(id, LOCAL); }
        };
    }

    private static ReStudioAccountSettingsProvider account(AndroidUpdates updates) {
        return new ReStudioAccountSettingsProvider() {
            public ReStudioCommunityProvider community() { return ReStudioCommunityProviders.current(); }
            public ReStudioAccountManagementProvider accountManagement() { return community() instanceof ReStudioAccountManagementProvider value ? value : null; }
            public String applicationName() { return "Remotely"; }
            public String applicationVersion() { return updates.version(); }
            public String updateChannel() { return updates.direct() ? AndroidReleases.CHANNEL.label() : "Installer"; }
            public boolean updateChannelEditable() { return false; }
            public void setUpdateChannel(String value) { throw unavailable("The Installer Selects The Update Channel"); }
            public String updateMode() { return updates.status(); }
            public String runtimeName() { return "Android " + Build.VERSION.RELEASE; }
            public String runtimeVendor() { return "Android"; }
            public String systemName() { return "Android"; }
            public String systemArchitecture() { return Build.SUPPORTED_ABIS.length == 0 ? "Unknown" : Build.SUPPORTED_ABIS[0]; }
            public String sessionStatus() { return community().sessionState().name().replace('_', ' '); }
            public boolean updatesAvailable() { return updates.direct(); }
            public void checkForUpdates() { updates.check(); }
            public boolean avatarAvailable() { return false; }
        };
    }

    private static LogSettingsProvider logs(AndroidConfig config) {
        return new LogSettingsProvider() {
            public List<LogType> types() { return ReLog.registeredTypes(); }
            public long recentRevision() { return ReLog.recentRevision(); }
            public ReLog.RecentSnapshot recentSnapshot(int limit) { return ReLog.recentSnapshot(limit); }
            public ConsolePolicy consolePolicy(LogType type) { return ReLog.consolePolicy(type); }
            public void consolePolicy(LogType type, ConsolePolicy policy) { ReLog.setConsolePolicy(type, policy); }
            public void copy(String text) { manager().clipboardHandler().setClipboard(text); }
            public void openFolder() { throw unavailable("Opening Private App Folders Is Unavailable On Android"); }
            public int textColor() { return ThemeManager.getColor(ThemeColor.text); }
            public CapabilityDescriptor capability(String id) { return OPEN_FOLDER.equals(id) ? CapabilityDescriptor.unavailable(id, "Opening Private App Folders Is Unavailable On Android") : CapabilityDescriptor.supported(id); }
        };
    }

    private static ScreenManager manager() { return ScreenManager.getInstance(); }
    private static UnsupportedOperationException unavailable(String reason) { return new UnsupportedOperationException(reason); }
}
