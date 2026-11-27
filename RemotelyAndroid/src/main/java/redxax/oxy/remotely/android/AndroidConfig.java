package redxax.oxy.remotely.android;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyGroup;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.config.PanoramaConfigManager;
import restudio.rebase.minecraft.assets.PanoramaPlatform;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.settings.SettingsCapabilityProvider;
import restudio.rescreen.config.BackgroundSource;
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
        @Override public float getDefaultGuiScale() { return 4f; }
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
            SERVERS, CapabilityDescriptor.supported(SERVERS),
            MINECRAFT_ASSETS, CapabilityDescriptor.supported(MINECRAFT_ASSETS),
            ABOUT, CapabilityDescriptor.supported(ABOUT),
            DEVELOPMENT, CapabilityDescriptor.supported(DEVELOPMENT));
    private final GroupStore groups;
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

    @Override
    public float getGuiScale() {
        float fallback = getDefaultGuiScale();
        float value = decimal("ui.guiScale", fallback);
        return Float.isFinite(value) ? Math.clamp(value, 1f, 4f) : fallback;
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
