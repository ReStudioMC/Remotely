package redxax.oxy.remotely.settings.server;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

public final class BundledServerSettingsRegistry implements ServerSettingsRegistryStorage {
    private static final List<String> RESOURCES = List.of(
            "/server-settings/purpur.yml",
            "/server-settings/bukkit.yml",
            "/server-settings/spigot.yml",
            "/server-settings/paper-global.yml",
            "/server-settings/paper-world.yml",
            "/server-settings/server-properties.yml",
            "/server-settings/velocity.yml"
    );

    private final ServerSettingsRegistry registry;
    private final ServerSettingsMetadataReader parser;
    private boolean prepared;

    public BundledServerSettingsRegistry(ServerSettingsRegistry registry, ServerSettingsMetadataReader parser) {
        this.registry = registry;
        this.parser = parser;
    }

    @Override
    public synchronized void prepare() {
        if (prepared) return;
        prepared = true;
        try {
            loadInto(registry, parser);
        } catch (RuntimeException failure) {
            prepared = false;
            throw failure;
        }
    }

    @Override public void loadExternalFile(String file) { ServerSettingsRegistryStorage.unavailable().loadExternalFile(file); }
    @Override public void watchExternalDirectory(String directory) { ServerSettingsRegistryStorage.unavailable().watchExternalDirectory(directory); }
    @Override public void watchExternalDirectory(String directory, long debounceMillis) { ServerSettingsRegistryStorage.unavailable().watchExternalDirectory(directory, debounceMillis); }
    @Override public void reloadExternalDirectory() {}
    @Override public void close() {}

    public static void loadInto(ServerSettingsRegistry registry, ServerSettingsMetadataReader parser) {
        var sources = new LinkedHashMap<String, ServerSettingsMetadata>();
        for (String resource : RESOURCES) {
            try (InputStream input = BundledServerSettingsRegistry.class.getResourceAsStream(resource)) {
                if (input != null) sources.put("builtin:" + resource.toLowerCase(Locale.ROOT), parser.parse(input, resource));
            } catch (IOException | RuntimeException exception) {
                throw new IllegalStateException("Could not load built-in server settings metadata: " + resource, exception);
            }
        }
        if (!sources.isEmpty()) registry.registerBuiltins(sources);
    }
}
