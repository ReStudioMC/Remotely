package redxax.oxy.remotely.android;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyGroup;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.settings.SettingsCapabilityProvider;
import restudio.rescreen.config.ConfigManager;
import restudio.rescreen.ui.desktop.ConfigGroupStore;
import restudio.rescreen.ui.desktop.DesktopGroup;
import restudio.rescreen.ui.desktop.GroupStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

public final class AndroidConfig extends ConfigManager implements RemotelyConfigStore, SettingsCapabilityProvider {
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

    public AndroidConfig(Path applicationDirectory) {
        super(Objects.requireNonNull(applicationDirectory, "applicationDirectory"));
        groups = new ConfigGroupStore(this, "remotely.desktopGroups");
    }

    public synchronized NotificationOptions notificationOptions() {
        if (notifications == null) {
            Properties current = snapshotProperties();
            notifications = new NotificationOptions(notificationFlag(current, "keepAlive", true), notificationFlag(current, "liveUpdates", true),
                    notificationFlag(current, "playerEvents", true), notificationFlag(current, "playerCount", true), notificationFlag(current, "serverState", true),
                    notificationFlag(current, "resourceUsage", true), notificationFlag(current, "lockScreenDetails", false));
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

    private boolean notificationFlag(Properties current, String name, boolean fallback) {
        return Boolean.parseBoolean(current.getProperty("android.notifications." + name, String.valueOf(fallback)));
    }

    @Override
    public boolean getDesktopMode() {
        return Boolean.parseBoolean(get("ui.desktopMode", "true"));
    }

    @Override
    public float getGuiScale() {
        try {
            float value = Float.parseFloat(get("ui.guiScale", "4.0"));
            return Float.isFinite(value) ? Math.clamp(value, 1f, 4f) : 4f;
        } catch (NumberFormatException invalid) { return 4f; }
    }

    @Override
    public void setUseStagingApi(boolean enabled) {
        commit("useStagingApi", get("useStagingApi", null), String.valueOf(enabled));
        ReStudio.getInstance().setUseStagingApi(enabled);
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
