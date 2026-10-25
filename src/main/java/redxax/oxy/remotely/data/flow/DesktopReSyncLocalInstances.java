package redxax.oxy.remotely.data.flow;

import restudio.rebase.Rebase;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.resync.ReSyncActiveRoot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class DesktopReSyncLocalInstances {
    private DesktopReSyncLocalInstances() {
    }

    public static void install() {
        ReSyncLocalInstances.access = new ReSyncLocalInstances.Access() {
            @Override
            public Object manager() {
                try {
                    return Rebase.get().getInstanceManager();
                } catch (RuntimeException ignored) {
                    return null;
                }
            }

            @Override
            public void addListener(Runnable listener) {
                Object manager = manager();
                if (manager instanceof InstanceManager instanceManager && listener != null) {
                    instanceManager.addChangeListener(listener);
                }
            }

            @Override
            public void removeListener(Runnable listener) {
                Object manager = manager();
                if (manager instanceof InstanceManager instanceManager && listener != null) {
                    instanceManager.removeChangeListener(listener);
                }
            }

            @Override
            public Object find(String serverId, ClientServerView server) {
                if (serverId == null || serverId.isBlank()) {
                    return null;
                }
                try {
                    InstanceManager instanceManager = Rebase.get().getInstanceManager();
                    List<Instance> instances = new ArrayList<>(instanceManager.getLocalInstances());
                    for (var host : instanceManager.getRemoteHosts()) {
                        instances.addAll(instanceManager.getRemoteInstances(host));
                    }
                    for (Instance instance : instances) {
                        if (instance == null) {
                            continue;
                        }
                        if (serverId.equalsIgnoreCase(instance.getInstanceId())) {
                            return instance;
                        }
                        BackendConfig backendConfig = instance.getBackendConfig();
                        if (backendConfig != null && backendConfig.credentials != null) {
                            String identifier = backendConfig.credentials.get("identifier");
                            if (identifier != null && identifier.equals(serverId)) {
                                return instance;
                            }
                        }
                    }
                    if (server != null && server.name != null) {
                        for (Instance instance : instances) {
                            if (instance != null && server.name.equalsIgnoreCase(instance.getName())) {
                                return instance;
                            }
                        }
                    }
                } catch (RuntimeException ignored) {
                }
                return null;
            }

            @Override
            public String instanceId(Object instance) {
                return instance instanceof Instance value && value.getInstanceId() != null ? value.getInstanceId() : "";
            }

            @Override
            public String instanceName(Object instance) {
                return instance instanceof Instance value && value.getName() != null ? value.getName() : "";
            }

            @Override
            public Object backendConfig(Object instance) {
                return instance instanceof Instance value ? value.getBackendConfig() : null;
            }

            @Override
            public Map<String, String> credentials(Object backendConfig) {
                if (backendConfig instanceof BackendConfig config && config.credentials != null) {
                    return config.credentials;
                }
                return Map.of();
            }

            @Override
            public String backendType(Object backendConfig) {
                return backendConfig instanceof BackendConfig config && config.type != null ? config.type : "";
            }

            @Override
            public String backendHost(Object instance) {
                if (!(instance instanceof Instance value)) {
                    return "";
                }
                BackendConfig config = value.getBackendConfig();
                if (config == null || config.credentials == null) {
                    return "";
                }
                String host = config.credentials.get("host");
                return host == null ? "" : host;
            }

            @Override
            public String instancePath(Object instance) {
                return instance instanceof Instance value && value.getPath() != null ? value.getPath().toString() : "";
            }

            @Override
            public Object backend(Object instance) {
                return instance instanceof Instance value ? value.getBackend() : null;
            }

            @Override
            public boolean backendConnected(Object backend) {
                return backend instanceof ServerBackend value && value.isConnected();
            }

            @Override
            public void connectBackend(Object backend) {
                if (backend instanceof ServerBackend value) {
                    value.connect();
                }
            }

            @Override
            public Object fileSystem(Object backend) {
                return backend instanceof ServerBackend value ? value.getFileSystem() : null;
            }

            @Override
            public ReSyncLocalInstances.LocalProfile readLocalProfile(Object instance) {
                return readLocalReSyncProfile(instance);
            }

            @Override
            public ReSyncLocalInstances.LocalProfile readBackendProfile(Object instance, String instancePath, String backendHost) {
                return readBackendReSyncProfile(instance, instancePath, backendHost);
            }
        };
    }

    public static Boolean fileExists(Object fileSystem, Path path) throws Exception {
        if (!(fileSystem instanceof FileSystemProvider provider)) {
            return false;
        }
        return provider.exists(path).get(5, TimeUnit.SECONDS);
    }

    public static String readFile(Object fileSystem, Path path) throws Exception {
        if (!(fileSystem instanceof FileSystemProvider provider)) {
            return null;
        }
        return provider.read(path).get(10, TimeUnit.SECONDS);
    }

    static ReSyncLocalInstances.LocalProfile readLocalReSyncProfile(Object instance) {
        try {
            Path pluginsPath = Path.of(ReSyncLocalInstances.access.instancePath(instance)).resolve("plugins");
            Path configPath = resolveReSyncConfigPath(pluginsPath, path -> Files.isRegularFile(path), Files::readString);
            if (configPath == null || !Files.isRegularFile(configPath)) {
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncNotConfigured", false);
            }
            Path serverIdPath = configPath.resolveSibling("server-id").normalize();
            if (!serverIdPath.getParent().equals(configPath.getParent()) || !Files.isRegularFile(serverIdPath)) {
                return ReSyncLocalInstances.LocalProfile.missing(legacy(pluginsPath, configPath) ? "ReSyncLegacyInstallation" : "ReSyncServerIdMissing", true);
            }
            return ReSyncLocalInstances.LocalProfile.found(Files.readString(configPath), "127.0.0.1",
                Files.readString(serverIdPath));
        } catch (Exception error) {
            return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncConfigurationUnavailable", true);
        }
    }

    static ReSyncLocalInstances.LocalProfile readBackendReSyncProfile(Object instance, String instancePath, String backendHost) {
        try {
            Object backend = ReSyncLocalInstances.access.backend(instance);
            if (backend == null) {
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncConfigurationUnavailable", false);
            }
            if (!ReSyncLocalInstances.access.backendConnected(backend)) {
                ReSyncLocalInstances.access.connectBackend(backend);
            }
            Object fs = ReSyncLocalInstances.access.fileSystem(backend);
            if (fs == null) {
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncConfigurationUnavailable", false);
            }
            Path pluginsPath = Path.of(instancePath == null ? "" : instancePath).resolve("plugins");
            Path configPath = resolveReSyncConfigPath(pluginsPath,
                path -> Boolean.TRUE.equals(fileExists(fs, path)),
                path -> readFile(fs, path));
            if (configPath == null) {
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncNotConfigured", false);
            }
            if (!Boolean.TRUE.equals(fileExists(fs, configPath))) {
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncNotConfigured", false);
            }
            String content = readFile(fs, configPath);
            Path serverIdPath = configPath.resolveSibling("server-id").normalize();
            if (!serverIdPath.getParent().equals(configPath.getParent())
                || !Boolean.TRUE.equals(fileExists(fs, serverIdPath))) {
                return ReSyncLocalInstances.LocalProfile.missing(legacy(pluginsPath, configPath) ? "ReSyncLegacyInstallation" : "ReSyncServerIdMissing", true);
            }
            return ReSyncLocalInstances.LocalProfile.found(content, backendHost, readFile(fs, serverIdPath));
        } catch (IllegalStateException error) {
            return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncProfileResolutionTimedOut", false);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncProfileResolutionTimedOut", false);
        } catch (Exception error) {
            return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncConfigurationUnavailable", false);
        }
    }

    private static boolean legacy(Path pluginsPath, Path configPath) {
        return configPath.toAbsolutePath().normalize().equals(pluginsPath.toAbsolutePath().normalize().resolve("ReSync").resolve("config.properties").normalize());
    }

    public static Path resolveReSyncConfigPath(Path pluginsPath, FileSystemProvider files) throws Exception {
        return resolveReSyncConfigPath(pluginsPath, path -> Boolean.TRUE.equals(files.exists(path).get(10, TimeUnit.SECONDS)),
            path -> files.read(path).get(10, TimeUnit.SECONDS));
    }

    private static Path resolveReSyncConfigPath(Path pluginsPath, CheckedPathPredicate exists,
                                                CheckedPathReader reader) throws Exception {
        Path plugins = pluginsPath.toAbsolutePath().normalize();
        Path coordination = plugins.resolve(".resync-coordination").normalize();
        Path pointer = coordination.resolve("restore-control").resolve("active-root").normalize();
        if (exists.test(pointer)) {
            Path activeRoot = resolveActiveRoot(coordination, reader.read(pointer));
            Path activeConfig = activeRoot.resolve("config.properties").normalize();
            if (!activeConfig.startsWith(activeRoot) || !exists.test(activeConfig)) {
                throw new IllegalArgumentException("ReSync active configuration is unavailable");
            }
            return activeConfig;
        }
        Path legacyConfig = plugins.resolve("ReSync").resolve("config.properties").normalize();
        return exists.test(legacyConfig) ? legacyConfig : null;
    }

    private static Path resolveActiveRoot(Path coordinationRoot, String pointer) {
        String relative = ReSyncActiveRoot.relative(pointer);
        Path relativePath = Path.of(relative);
        Path scope = coordinationRoot.toAbsolutePath().normalize();
        Path activeRoot = scope.resolve(relativePath).normalize();
        Path controlRoot = scope.resolve("restore-control").normalize();
        if (relativePath.isAbsolute() || !activeRoot.startsWith(scope) || activeRoot.startsWith(controlRoot)) {
            throw new IllegalArgumentException("ReSync active root pointer escapes its scope");
        }
        return activeRoot;
    }

    @FunctionalInterface
    private interface CheckedPathPredicate {
        boolean test(Path path) throws Exception;
    }

    @FunctionalInterface
    private interface CheckedPathReader {
        String read(Path path) throws Exception;
    }
}
