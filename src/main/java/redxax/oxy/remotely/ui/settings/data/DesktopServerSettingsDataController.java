package redxax.oxy.remotely.ui.settings.data;

import redxax.oxy.remotely.network.config.DesktopStructuredDocumentParser;
import redxax.oxy.remotely.metadata.catalog.ServerSettingsCatalogService;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import restudio.rebase.api.RebaseAPI;
import restudio.rebase.api.RebaseApiFactory;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;

import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

public class DesktopServerSettingsDataController extends ServerSettingsDocumentDataController {
    private final Path sourcePath;
    private final ServerSettingsDocumentStore sourceStore;
    private final boolean installation;

    public DesktopServerSettingsDataController(Instance instance, ServerSettingsSnapshot snapshot) {
        this(instance, snapshot, RebaseApiFactory.get(Objects.requireNonNull(instance, "instance")));
    }

    public DesktopServerSettingsDataController(Instance instance, ServerSettingsSnapshot snapshot, RebaseAPI api) {
        this(instance, snapshot, api, null);
    }

    public DesktopServerSettingsDataController(Instance instance, ServerSettingsSnapshot snapshot, RebaseAPI api,
                                               ServerSettingsCatalogService.View catalogs) {
        this(instance, snapshot, api, catalogs, false, false);
    }

    public static DesktopServerSettingsDataController forNewServer(Instance instance, ServerSettingsSnapshot snapshot,
                                                                    ServerSettingsCatalogService.View catalogs) {
        return forNewServer(instance, snapshot, catalogs, null);
    }

    public static DesktopServerSettingsDataController forNewServer(Instance instance, ServerSettingsSnapshot snapshot,
                                                                    ServerSettingsCatalogService.View catalogs,
                                                                    ServerSettingsDocumentStore documents) {
        return new DesktopServerSettingsDataController(instance, snapshot, null, catalogs, true, false, documents);
    }

    public static DesktopServerSettingsDataController forInstallation(Instance instance, ServerSettingsSnapshot snapshot,
                                                                       ServerSettingsCatalogService.View catalogs) {
        return new DesktopServerSettingsDataController(instance, snapshot, null, catalogs, true, false, null, true);
    }

    public static DesktopServerSettingsDataController forProvider(Instance instance, ServerSettingsSnapshot snapshot,
                                                                  RebaseAPI api, ServerSettingsCatalogService.View catalogs) {
        return new DesktopServerSettingsDataController(instance, snapshot, api, catalogs, false, true);
    }

    public static DesktopServerSettingsDataController forEdit(Instance source, Instance draft, ServerSettingsSnapshot snapshot,
                                                               ServerSettingsCatalogService.View catalogs, boolean writeProperties) {
        return new DesktopServerSettingsDataController(draft, snapshot, catalogs, false, writeProperties, source,
                store(source, Async.supplyAsync(() -> RebaseApiFactory.get(source))), false);
    }

    private DesktopServerSettingsDataController(Instance instance, ServerSettingsSnapshot snapshot, RebaseAPI api,
                                                ServerSettingsCatalogService.View catalogs, boolean newServer, boolean writeProperties) {
        this(instance, snapshot, api, catalogs, newServer, writeProperties, null);
    }

    private DesktopServerSettingsDataController(Instance instance, ServerSettingsSnapshot snapshot, RebaseAPI api,
                                                ServerSettingsCatalogService.View catalogs, boolean newServer, boolean writeProperties,
                                                ServerSettingsDocumentStore documents) {
        this(instance, snapshot, api, catalogs, newServer, writeProperties, documents, false);
    }

    private DesktopServerSettingsDataController(Instance instance, ServerSettingsSnapshot snapshot, RebaseAPI api,
                                                ServerSettingsCatalogService.View catalogs, boolean newServer, boolean writeProperties,
                                                ServerSettingsDocumentStore documents, boolean installation) {
        this(instance, snapshot, catalogs, newServer, writeProperties, instance,
                documents != null ? documents : newServer ? emptyStore() : store(instance, Async.completed(api)), installation);
    }

    private DesktopServerSettingsDataController(Instance draft, ServerSettingsSnapshot snapshot, ServerSettingsCatalogService.View catalogs,
                                                boolean newServer, boolean writeProperties, Instance source,
                                                ServerSettingsDocumentStore documents, boolean installation) {
        super(target(draft), snapshot, documents, writeProperties,
                new DesktopStructuredDocumentParser(), catalogs, newServer ? ScreenManager.getInstance()::execute : null);
        sourcePath = normalizedPath(source);
        sourceStore = newServer ? null : documents;
        this.installation = installation;
    }

    @Override
    public Async<Void> save(Object target) {
        if (!(target instanceof Instance instance)) return Async.failed(new IllegalArgumentException("A desktop server instance is required"));
        if (sourceStore == null && !installation) return Async.failed(new IllegalStateException("New Server Settings Must Be Included In Creation"));
        boolean sameTarget = sourceStore != null && Objects.equals(sourcePath, normalizedPath(instance));
        return ready().thenCompose(ignored -> saveTo(sameTarget ? sourceStore
                : store(instance, Async.supplyAsync(() -> RebaseApiFactory.get(instance))), sameTarget));
    }

    private static ServerSettingsDocumentTarget target(Instance instance) {
        Objects.requireNonNull(instance, "instance");
        return new ServerSettingsDocumentTarget() {
            @Override
            public String catalogServerId() {
                String instanceId = instance.getInstanceId();
                return instanceId == null ? "" : instanceId.trim();
            }

            @Override
            public String minecraftVersion() {
                String version = instance.getVersionId();
                return version == null ? "" : version.trim();
            }

            @Override
            public Collection<String> softwareTokens() {
                return DesktopServerSettingsPackMatcher.softwareTokens(instance);
            }

            @Override
            public String property(String key) {
                return instance.getServerProperties().getProperty(key);
            }

            @Override
            public void property(String key, String value) {
                instance.getServerProperties().setProperty(key, value);
            }

            @Override
            public void removeProperty(String key) {
                instance.getServerProperties().remove(key);
            }

            @Override
            public void replaceProperties(Map<String, String> values) {
                Properties properties = instance.getServerProperties();
                properties.clear();
                properties.putAll(values);
            }

        };
    }

    private static ServerSettingsDocumentStore store(Instance instance, Async<RebaseAPI> api) {
        Objects.requireNonNull(api, "api");
        String selectedPath = instance.getPath();
        Path root = normalizedPath(instance);
        Async<ServerBackend> backend = api.thenApply(ignored -> instance.currentBackend());
        return new ServerSettingsDocumentStore() {
            private Async<RebaseAPI> current() {
                return backend.thenCompose(expected -> {
                    if (expected != instance.currentBackend() || !Objects.equals(selectedPath, instance.getPath())) {
                        return Async.failed(new IllegalStateException("Server Configuration Changed. Reopen Settings And Try Again"));
                    }
                    return api;
                });
            }

            @Override
            public Async<Document> read(String relativePath) {
                Path path = resolve(root, relativePath);
                if (path == null) {
                    return Async.completed(Document.missing());
                }
                return current().thenCompose(selected -> JvmAsyncBridge.fromFuture(selected.fileExists(path)).thenCompose(exists -> Boolean.TRUE.equals(exists)
                        ? JvmAsyncBridge.fromFuture(selected.readFile(path)).thenApply(content -> new Document(true, content))
                        : Async.completed(Document.missing())));
            }

            @Override
            public Async<Void> write(String relativePath, String content) {
                Path path = resolve(root, relativePath);
                if (path == null) {
                    return Async.failed(new IllegalArgumentException("Configuration path is required"));
                }
                return current().thenCompose(selected -> JvmAsyncBridge.fromFuture(selected.writeFile(path, content)));
            }

            @Override
            public Async<List<Entry>> list(String relativePath) {
                Path path = resolve(root, relativePath == null || relativePath.isBlank() ? "." : relativePath);
                if (path == null) return Async.completed(List.of());
                return current().thenCompose(selected -> JvmAsyncBridge.fromFuture(selected.listDirectory(path))).thenApply(entries -> entries == null ? List.of()
                        : entries.stream().filter(Objects::nonNull)
                        .map(entry -> new Entry(entry.displayName != null ? entry.displayName
                                : entry.path != null && entry.path.getFileName() != null ? entry.path.getFileName().toString() : "", entry.isDirectory))
                        .filter(entry -> !entry.name().isBlank()).toList());
            }
        };
    }

    private static ServerSettingsDocumentStore emptyStore() {
        return new ServerSettingsDocumentStore() {
            @Override
            public Async<Document> read(String relativePath) {
                return Async.completed(Document.missing());
            }

            @Override
            public Async<Void> write(String relativePath, String content) {
                return Async.failed(new IllegalStateException("New Server Settings Must Be Included In Creation"));
            }

            @Override
            public Async<List<Entry>> list(String relativePath) {
                return Async.completed(List.of());
            }
        };
    }

    private static Path resolve(Path base, String relativePath) {
        if (base == null || relativePath == null || relativePath.isBlank()) return null;
        Path target = base.resolve(relativePath).normalize();
        if (!target.startsWith(base)) throw new IllegalArgumentException("Configuration path escapes the instance: " + relativePath);
        return target;
    }

    private static Path normalizedPath(Instance instance) {
        String value = instance.getPath();
        if (value == null || value.isBlank()) return null;
        BackendConfig config = instance.getBackendConfig();
        if (config != null && "SSH".equalsIgnoreCase(config.type)) return Path.of(RemotePath.of(value).asString()).normalize();
        return Path.of(value).toAbsolutePath().normalize();
    }
}
