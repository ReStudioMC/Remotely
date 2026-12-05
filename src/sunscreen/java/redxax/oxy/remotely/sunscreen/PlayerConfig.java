package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyGroup;
import restudio.rescreen.config.ConfigManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class PlayerConfig extends ConfigManager implements RemotelyConfigStore {
    private final Map<String, List<RemotelyGroup>> groups = new HashMap<>();

    PlayerConfig() {
        set("ui.customMouse", "true");
        set("ui.desktopMode", "false");
    }

    @Override public synchronized List<RemotelyGroup> getInstanceGroups(String context) { return groups.getOrDefault(context, List.of()); }
    @Override public synchronized void setInstanceGroups(String context, List<RemotelyGroup> value) { groups.put(context, List.copyOf(value)); }
    @Override public synchronized void commit(String key, String expected, String replacement) {
        if (!Objects.equals(get(key, null), expected)) throw new IllegalStateException("Configuration Changed Before Saving");
        set(key, replacement);
    }

    @Override public String document(String key) { return get(key, null); }
    @Override public void commitDocument(String key, String expected, String replacement) { commit(key, expected, replacement); }
    @Override public List<String> documents(String prefix) { return keys(prefix); }
}
