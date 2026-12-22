package redxax.oxy.remotely.android;

import redxax.oxy.remotely.config.MobileUiSettings;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyGroup;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.config.PanoramaConfigManager;
import restudio.rebase.minecraft.assets.PanoramaPlatform;
import restudio.rebase.restudio.AuthStateListener;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.SessionState;
import restudio.rebase.settings.SettingsCapabilityProvider;
import restudio.rescreen.config.BackgroundSource;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.desktop.ConfigGroupStore;
import restudio.rescreen.ui.desktop.DesktopGroup;
import restudio.rescreen.ui.desktop.GroupStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

public final class AndroidConfig extends PanoramaConfigManager implements RemotelyConfigStore, SettingsCapabilityProvider {
    private static final RemotelyConfigStore DEFAULTS = new RemotelyDefaults() {
        @Override public boolean isSfxEnabled() { return true; }
        @Override public float getDefaultGuiScale() { return MobileUiSettings.DEFAULT_SCALE; }
        @Override public BackgroundSource getBackgroundSource() { return BackgroundSource.MINECRAFT_PANORAMA; }
    };

    enum NotificationSetting {
        KEEP_ALIVE("keepAlive", true),
        LIVE_UPDATES("liveUpdates", true),
        PLAYER_EVENTS("playerEvents", true),
        PLAYER_COUNT("playerCount", true),
        SERVER_STATE("serverState", true),
        RESOURCE_USAGE("resourceUsage", true),
        LOCK_SCREEN_DETAILS("lockScreenDetails", false);

        private final String key;
        private final boolean defaultValue;

        NotificationSetting(String name, boolean defaultValue) {
            this.key = "android.notifications." + name;
            this.defaultValue = defaultValue;
        }

        boolean defaultValue() { return defaultValue; }
    }

    public record NotificationOptions(boolean keepAlive, boolean liveUpdates, boolean playerEvents, boolean playerCount,
                                      boolean serverState, boolean resourceUsage, boolean lockScreenDetails) { }

    private static final Map<String, CapabilityDescriptor> CAPABILITIES = Map.of(
            APPEARANCE, CapabilityDescriptor.supported(APPEARANCE),
            THEME, CapabilityDescriptor.supported(THEME),
            SOUNDS, CapabilityDescriptor.supported(SOUNDS),
            SERVERS, CapabilityDescriptor.supported(SERVERS),
            MINECRAFT_ASSETS, CapabilityDescriptor.supported(MINECRAFT_ASSETS),
            ABOUT, CapabilityDescriptor.supported(ABOUT),
            DEVELOPMENT, CapabilityDescriptor.supported(DEVELOPMENT));
    private final GroupStore groups;
    private MobileUiSettings<ReStudio.ApiSession> ui;
    private AuthStateListener accountListener;
    private final Runnable presentation = () -> {
        if (ui != null && ScreenManager.getInstance().presentationActive()) ui.refresh();
    };
    private NotificationOptions notifications;
    private Runnable notificationListener;

    public AndroidConfig(Path applicationDirectory, PanoramaPlatform panoramas) {
        super(Objects.requireNonNull(applicationDirectory, "applicationDirectory"), panoramas);
        groups = new ConfigGroupStore(this, "remotely.desktopGroups");
    }

    public synchronized NotificationOptions notificationOptions() {
        if (notifications == null) {
            Properties current = snapshotProperties();
            notifications = new NotificationOptions(notificationValue(current, NotificationSetting.KEEP_ALIVE), notificationValue(current, NotificationSetting.LIVE_UPDATES),
                    notificationValue(current, NotificationSetting.PLAYER_EVENTS), notificationValue(current, NotificationSetting.PLAYER_COUNT), notificationValue(current, NotificationSetting.SERVER_STATE),
                    notificationValue(current, NotificationSetting.RESOURCE_USAGE), notificationValue(current, NotificationSetting.LOCK_SCREEN_DETAILS));
        }
        return notifications;
    }

    public synchronized void notificationListener(Runnable listener) {
        notificationListener = listener;
    }

    public void notificationsChanged() {
        Runnable listener;
        synchronized (this) {
            notifications = null;
            listener = notificationListener;
        }
        if (listener != null) listener.run();
    }

    boolean notificationValue(NotificationSetting setting) {
        return bool(setting.key, setting.defaultValue());
    }

    void setNotificationValue(NotificationSetting setting, boolean value) {
        set(setting.key, String.valueOf(value));
    }

    private static boolean notificationValue(Properties snapshot, NotificationSetting setting) {
        return Boolean.parseBoolean(snapshot.getProperty(setting.key, String.valueOf(setting.defaultValue())));
    }

    @Override
    public RemotelyConfigStore defaults() {
        return DEFAULTS;
    }

    @Override
    public BackgroundSource getBackgroundSource() {
        return wallpaperSource(super.getBackgroundSource());
    }

    @Override
    public void setBackgroundSource(BackgroundSource source) {
        super.setBackgroundSource(wallpaperSource(source));
    }

    private static BackgroundSource wallpaperSource(BackgroundSource source) {
        return source == null || source == BackgroundSource.WINDOWS_WALLPAPER ? DEFAULTS.getBackgroundSource() : source;
    }

    @Override
    public float getDefaultGuiScale() {
        return DEFAULTS.getDefaultGuiScale();
    }

    @Override public boolean needsMinecraftSoundIndex() { return true; }
    @Override public boolean isSfxEnabled() { return bool("sound.sfxEnabled", DEFAULTS.isSfxEnabled()); }
    @Override public float getGuiScale() { return MobileUiSettings.scale(this); }
    @Override public String getCurrentTheme() { return get("ui.theme", "default"); }

    @Override
    public String get(String key, String fallback) {
        String synced = ui == null ? null : ui.get(key);
        return synced == null ? super.get(key, fallback) : synced;
    }

    @Override
    public void set(String key, String value) {
        if (ui == null || !ui.set(key, value)) super.set(key, value);
    }

    void connectUi(ReStudio studio, HttpTransport http) {
        ui = new MobileUiSettings<>(this, () -> studio.isImpersonating() ? null : studio.apiSession(),
                session -> session.endpoint() + "." + session.userId(), (session, body) -> {
            String auth = studio.apiAuthorization(session).firstValue("Authorization").orElseThrow();
            return http.sendAsync(MobileUiSettings.request(session.endpoint(), body).header("Authorization", auth).build(), HttpResponse.BodyHandlers.ofString());
        });
        accountListener = new AuthStateListener() {
            @Override public void onLogin(String email) { changed(); }
            @Override public void onLogout() { changed(); }
            @Override public void onSessionExpired() { changed(); }
            @Override public void onSessionStateChanged(SessionState state) { changed(); }
            private void changed() { if (ui != null) ui.accountChanged(); }
        };
        studio.addListener(accountListener);
        ScreenManager.getInstance().addPresentationListener(presentation);
        ui.accountChanged();
    }

    void disconnectUi() {
        if (ui == null) return;
        ReStudio.getInstance().removeListener(accountListener);
        ScreenManager.getInstance().removePresentationListener(presentation);
        ui.close();
        ui = null;
    }

    @Override
    public boolean supportsStagingApi() {
        return true;
    }

    @Override
    public void setUseStagingApi(boolean enabled) {
        commit("useStagingApi", get("useStagingApi", null), String.valueOf(enabled));
        ReStudio.getInstance().setUseStagingApi(isStagingApiActive());
    }

    @Override
    public void apply() {
        super.apply();
        ReStudio.getInstance().setUseStagingApi(isStagingApiActive());
    }

    @Override
    public Map<String, CapabilityDescriptor> settingsCapabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<RemotelyGroup> getInstanceGroups(String context) {
        return groups.load(context).stream()
                .map(group -> new RemotelyGroup(group.id(), group.name(), group.members()))
                .toList();
    }

    @Override
    public void setInstanceGroups(String context, List<RemotelyGroup> groups) {
        List<DesktopGroup> values = groups == null ? List.of() : groups.stream()
                .filter(Objects::nonNull)
                .map(group -> new DesktopGroup(group.id(), group.name(), group.members()))
                .toList();
        this.groups.save(context, values);
        save();
    }

    @Override
    public String readPendingNetwork(String key) {
        return get(pendingKey(key), "");
    }

    @Override
    public void writePendingNetwork(String key, String body) {
        String identity = pendingKey(key);
        commit(identity, get(identity, null), Objects.requireNonNull(body, "body"));
    }

    @Override
    public void removePendingNetwork(String key) {
        String identity = pendingKey(key);
        commit(identity, get(identity, null), null);
    }

    private static String pendingKey(String key) {
        if (key == null || !key.matches("remotely\\.network\\.pending\\.[A-Za-z0-9_-]+(?:\\.attach\\.[A-Za-z0-9_-]+)?")) {
            throw new IllegalArgumentException("Pending Network Identity Is Invalid");
        }
        return key;
    }
}
