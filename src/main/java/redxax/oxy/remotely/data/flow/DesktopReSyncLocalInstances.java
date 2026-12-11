package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.host.DesktopServerHost;
import restudio.rebase.Rebase;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.impl.SshBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class DesktopReSyncLocalInstances {
    private DesktopReSyncLocalInstances() {
    }

    static Instance findWorldMap(String id, String backendType) {
        try {
            return findWorldMap(instances(), id, backendType);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    static Instance findWorldMap(List<Instance> instances, String id, String backendType) {
        if (id.isBlank()) return null;
        Instance match = null;
        for (Instance instance : instances) {
            if (instance == null) continue;
            var config = instance.getBackendConfig();
            String type = config == null ? "" : config.type;
            String hostedId = hostedId(instance);
            boolean hosted = hostedType(type);
            if (!backendType.isBlank() && !(hosted && hostedType(backendType)) && !backendType.equalsIgnoreCase(type)) continue;
            if (!(hosted ? id.equals(hostedId) : id.equals(instance.getInstanceId()))) continue;
            if (match != null && match != instance) return null;
            match = instance;
        }
        return match;
    }

    static String hostedId(Instance instance) {
        var config = instance.getBackendConfig();
        if (config == null || !hostedType(config.type) || config.credentials == null) return "";
        String id = config.credentials.get("identifier");
        return id == null ? "" : id;
    }

    static boolean hostedType(String type) {
        return "RESTUDIO".equalsIgnoreCase(type) || "REACTOR".equalsIgnoreCase(type);
    }

    private static List<Instance> instances() {
        InstanceManager manager = Rebase.get().getInstanceManager();
        List<Instance> result = new ArrayList<>(manager.getLocalInstances());
        for (var host : manager.getRemoteHosts()) result.addAll(manager.getRemoteInstances(host));
        return result;
    }

    static String bridgeTarget(List<Instance> instances, String serverId) {
        String match = "";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        List<CompletableFuture<String>> reads = new ArrayList<>();
        for (Instance instance : instances.stream().distinct().toList()) {
            if (instance == null || !instance.isServer() || instance.isTemporary()) continue;
            try {
                BackendConfig config = instance.getBackendConfig();
                String path = instance.getPath();
                if (config == null || config.type == null || config.type.isBlank() || "LOCAL".equalsIgnoreCase(config.type)) {
                    if (path == null || path.isBlank()) continue;
                    Path identity = Path.of(path).resolve("plugins/ReSync/server-id");
                    if (!Files.isRegularFile(identity) || Files.size(identity) > 256 || !serverId.equalsIgnoreCase(Files.readString(identity).trim())) continue;
                    if (!match.isEmpty() && !match.equals(instance.getInstanceId())) return "";
                    match = instance.getInstanceId();
                    if (match == null || match.isBlank()) return "";
                } else {
                    ServerBackend backend = instance.currentBackend();
                    if (backend == null || !(backend instanceof ReStudioBackend) && !backend.isConnected()) continue;
                    FileSystemProvider files = backend.getFileSystem();
                    if (files == null || !(backend instanceof ReStudioBackend) && !files.supportsBoundedRead()) continue;
                    String target = backend instanceof ReStudioBackend hosted ? hosted.getServerId() : instance.getInstanceId();
                    Path root = backend instanceof ReStudioBackend ? Path.of("") : Path.of(path);
                    Runnable current = files.captureFileView();
                    Path identity = root.resolve("plugins/ReSync/server-id");
                    CompletableFuture<String> read = backend instanceof ReStudioBackend ? files.read(identity)
                        : files.readBounded(identity, 256).thenApply(value -> value.truncated() ? "" : value.text());
                    reads.add(read.thenApply(value -> {
                        current.run();
                        return instance.currentBackend() == backend && value.length() <= 256 && serverId.equalsIgnoreCase(value.trim()) ? target : "";
                    }).exceptionally(ignored -> ""));
                }
            } catch (IOException | RuntimeException unavailable) {
                continue;
            }
        }
        try {
            CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new)).get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception unavailable) {
            reads.forEach(read -> read.cancel(false));
            return "";
        }
        for (var read : reads) {
            String target = read.getNow("");
            if (target == null || target.isBlank()) continue;
            if (!match.isEmpty() && !match.equals(target)) return "";
            match = target;
        }
        return match;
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
                    Instance local = Rebase.get().getInstanceManager().getInstanceById(serverId);
                    if (local != null) return local;
                    List<Instance> instances = instances();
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
            public String bridgeTarget(String serverId) {
                if (!(manager() instanceof InstanceManager)) return "";
                List<Instance> candidates = instances();
                RemotelyClient client = RemotelyClient.INSTANCE;
                if (client != null && client.getHost().serverScreenHost(client) instanceof DesktopServerHost host) {
                    if (host.restudioInventory() == null) host.restudioServers();
                    candidates.addAll(host.restudioInstances());
                }
                return DesktopReSyncLocalInstances.bridgeTarget(candidates, serverId);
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
            Path configPath = resolveReSyncConfigPath(pluginsPath, path -> Files.isRegularFile(path));
            if (configPath == null || !Files.isRegularFile(configPath)) {
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncNotConfigured", false);
            }
            Path serverIdPath = configPath.resolveSibling("server-id").normalize();
            if (!serverIdPath.getParent().equals(configPath.getParent()) || !Files.isRegularFile(serverIdPath)) {
                return ReSyncLocalInstances.LocalProfile.missing("ReSyncServerIdMissing", true);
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
            if (!(ReSyncLocalInstances.access.fileSystem(backend) instanceof FileSystemProvider fs)) {
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncConfigurationUnavailable", false);
            }
            Runnable current = fs.captureFileView();
            Path pluginsPath = Path.of(instancePath == null ? "" : instancePath).resolve("plugins");
            Path configPath = resolveReSyncConfigPath(pluginsPath,
                path -> Boolean.TRUE.equals(fileExists(fs, path)));
            if (configPath == null) {
                current.run();
                return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncNotConfigured", false);
            }
            String content = readProfileFile(fs, configPath, 64 * 1024);
            Path serverIdPath = configPath.resolveSibling("server-id").normalize();
            if (!serverIdPath.getParent().equals(configPath.getParent())
                || !Boolean.TRUE.equals(fileExists(fs, serverIdPath))) {
                current.run();
                return ReSyncLocalInstances.LocalProfile.missing("ReSyncServerIdMissing", true);
            }
            String serverId = readProfileFile(fs, serverIdPath, 256);
            current.run();
            if (instance instanceof Instance owner && backend instanceof SshBackend ssh
                    && "SSH".equalsIgnoreCase(ReSyncLocalInstances.access.backendType(owner.getBackendConfig()))) {
                if (owner.currentBackend() != ssh || !instancePath.equals(owner.getPath())) throw new IOException("The SSH Server Changed During ReSync Discovery");
                return new ReSyncLocalInstances.LocalProfile(content, backendHost, serverId, null, false,
                        new DesktopSshReSyncTransport(owner, ssh, owner.backendStamp(), instancePath));
            }
            return ReSyncLocalInstances.LocalProfile.found(content, backendHost, serverId);
        } catch (IllegalStateException error) {
            return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncProfileResolutionTimedOut", false);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncProfileResolutionTimedOut", false);
        } catch (Exception error) {
            return ReSyncLocalInstances.LocalProfile.unavailable("ReSyncConfigurationUnavailable", false);
        }
    }

    private static String readProfileFile(FileSystemProvider files, Path path, int limit) throws Exception {
        if (!files.supportsBoundedRead()) return readFile(files, path);
        RemoteFileSystemProvider.BoundedText text = files.readBounded(path, limit).get(10, TimeUnit.SECONDS);
        if (text.truncated()) throw new IOException("The ReSync Connection File Is Too Large");
        return text.text();
    }

    public static Path resolveReSyncConfigPath(Path pluginsPath, FileSystemProvider files) throws Exception {
        return resolveReSyncConfigPath(pluginsPath, path -> Boolean.TRUE.equals(files.exists(path).get(10, TimeUnit.SECONDS)));
    }

    private static Path resolveReSyncConfigPath(Path pluginsPath, CheckedPathPredicate exists) throws Exception {
        Path config = pluginsPath.normalize().resolve("ReSync").resolve("config.properties");
        return exists.test(config) ? config : null;
    }


    @FunctionalInterface
    private interface CheckedPathPredicate {
        boolean test(Path path) throws Exception;
    }

}
