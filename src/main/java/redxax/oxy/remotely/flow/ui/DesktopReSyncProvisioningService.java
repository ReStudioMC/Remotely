package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.network.NetworkHostScope;
import restudio.rebase.Rebase;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.UncertainFileEffect;
import restudio.rebase.backend.feature.NetworkTransferFeature;
import restudio.rebase.backend.impl.PteroBackend;
import restudio.rebase.content.jvm.DesktopContentNetwork;
import restudio.rebase.content.jvm.VerifiedTransfer;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.resource.InstanceResource;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.update.ReVersionUtils;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.data.flow.DesktopReSyncLocalInstances;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.resync.contract.install.ReSyncInstallationStatus;
import restudio.rescreen.platform.Async;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmHttpClients;
import restudio.rebase.util.Executors;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.zip.ZipException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

public final class DesktopReSyncProvisioningService {
    public static final int RESYNC_PORT = 12441;
    private static final String INSTALL_AUTHORITY = "plugins/ReSync/authority/install.json";
    private static final String RESYNC_RELEASE_METADATA_URL = "https://restudiomc.net/api/releases/resync/latest?platform=universal";
    private static final long MAX_JAR_BYTES = 256L * 1024 * 1024;
    private static final Map<String, Installation> installations = new ConcurrentHashMap<>();
    private final Duration publicationTimeout;
    private final DesktopContentNetwork content = new DesktopContentNetwork();
    private final SecureRandom secureRandom = new SecureRandom();
    private final Object releaseLock = new Object();
    private final Map<String, CompletableFuture<ReSyncRelease>> releases = new HashMap<>();

    public DesktopReSyncProvisioningService() { this(Duration.ofSeconds(30)); }

    DesktopReSyncProvisioningService(Duration publicationTimeout) { this.publicationTimeout = publicationTimeout; }

    private static final class Installation {
        private CompletableFuture<Void> pending;
    }

    private static final class InvalidJar extends IOException {
        private InvalidJar(String message) { super(message); }
        private InvalidJar(String message, Throwable cause) { super(message, cause); }
    }

    enum StartupStatus {
        LOADING,
        NOT_SUPPORTED,
        SETUP,
        SECURE_CONNECTION_REPAIR,
        SERVER_STOPPED,
        READY
    }

    record StartupProbeResult(StartupStatus status, boolean updateAvailable, boolean updateChecked,
                              RemotelyServerApi.ReSyncReadinessReason readinessReason, String readinessMessage) {
        StartupProbeResult(StartupStatus status, boolean updateAvailable, boolean updateChecked) {
            this(status, updateAvailable, updateChecked, RemotelyServerApi.ReSyncReadinessReason.UNKNOWN, "");
        }
        StartupProbeResult(StartupStatus status, boolean updateAvailable) {
            this(status, updateAvailable, true);
        }
    }

    public record OperationResult(boolean success, String failureMessage) {
        static OperationResult successful() {
            return new OperationResult(true, "");
        }

        static OperationResult failed() {
            return new OperationResult(false, "");
        }

        static OperationResult failed(String message) {
            return new OperationResult(false, message == null ? "" : message);
        }
    }

    record ReSyncRelease(String id, String version, String fileName, String checksum, String changelog) {
    }

    private record StartupConnection(boolean installed, String issue) { }

    Async<StartupProbeResult> computeStartupState(String serverId, ClientServerView startupServer, String loaderHint,
                                                 Instance instance, BooleanSupplier current) {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null) return Async.completed(new StartupProbeResult(StartupStatus.LOADING, false, false));
        if (manager.isFlowClientReady(serverId)) return Async.completed(new StartupProbeResult(StartupStatus.READY, false, false));
        Boolean pluginCompatible = isPluginCompatible(instance, startupServer, loaderHint);
        if (Boolean.FALSE.equals(pluginCompatible)) return Async.completed(new StartupProbeResult(StartupStatus.NOT_SUPPORTED, false, false));
        try {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            boolean hosted = instance != null ? "RESTUDIO".equalsIgnoreCase(resolveBackendType(instance))
                : startupServer != null && "RESTUDIO".equalsIgnoreCase(startupServer.backendType);
            if (!hosted && instance == null) throw new IllegalStateException("Server Could Not Be Found");
            Async<StartupConnection> connection = hosted
                ? manager.getReSyncVersionForReStudioServer(serverId).thenApply(version -> new StartupConnection(!safeText(version).isBlank(),
                    manager.getFlowAvailabilityIssue(serverId, startupServer)))
                : manager.getFlowAvailabilityIssueAsync(serverId, startupServer).thenCompose(issue -> {
                    if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                    if (!"ReSyncNotConfigured".equals(issue)) return Async.completed(new StartupConnection(true, issue));
                    return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> Rebase.get().getResourceManager().getResources(instance), Executors.IO)
                        .thenCompose(resources -> resources)).thenApply(resources -> new StartupConnection(findReSyncResource(resources) != null, issue));
                });
            return connection.thenApply(value -> {
                if (!current.getAsBoolean()) throw new Async.Cancellation();
                if (!value.installed()) return new StartupProbeResult(StartupStatus.SETUP, false);
                if (!hosted && instance != null) {
                    if (instance.getState() == InstanceState.STARTING || instance.getState() == InstanceState.INSTALLING) {
                        return new StartupProbeResult(StartupStatus.LOADING, false, false);
                    }
                    if (!running(instance.getState())) {
                        return new StartupProbeResult(StartupStatus.SERVER_STOPPED, false, false);
                    }
                }
                ReSyncFlowClient flowClient = manager.existingFlowClient(serverId);
                if (flowClient != null) {
                    ReSyncFlowClient.ConnectionFailure failure = flowClient.connectionFailure();
                    if (failure == ReSyncFlowClient.ConnectionFailure.PROTOCOL_MISMATCH
                        || failure == ReSyncFlowClient.ConnectionFailure.RUNTIME_VERSION_MISMATCH
                        || flowClient.readiness() == ReSyncFlowClient.ReadinessState.INCOMPATIBLE) {
                        return new StartupProbeResult(StartupStatus.SECURE_CONNECTION_REPAIR, false, false,
                            RemotelyServerApi.ReSyncReadinessReason.PROTOCOL_INCOMPATIBLE, flowClient.readinessFailureMessage());
                    }
                    if (failure == ReSyncFlowClient.ConnectionFailure.ACCESS_DENIED) {
                        return new StartupProbeResult(StartupStatus.SECURE_CONNECTION_REPAIR, false, false,
                            RemotelyServerApi.ReSyncReadinessReason.CREDENTIAL_UNAVAILABLE, "ReSync Access Denied. Review The Server Credentials");
                    }
                    if (failure == ReSyncFlowClient.ConnectionFailure.TLS_VALIDATION_FAILED) {
                        return new StartupProbeResult(StartupStatus.SECURE_CONNECTION_REPAIR, false, false,
                            RemotelyServerApi.ReSyncReadinessReason.INVALID_ENDPOINT, "ReSync TLS Validation Failed. Check The Server's Secure Endpoint");
                    }
                    if (failure == ReSyncFlowClient.ConnectionFailure.ENDPOINT_UNREACHABLE
                        || failure == ReSyncFlowClient.ConnectionFailure.HANDSHAKE_REJECTED) {
                        return new StartupProbeResult(StartupStatus.LOADING, false, false,
                            RemotelyServerApi.ReSyncReadinessReason.UPSTREAM_UNREACHABLE,
                            failure == ReSyncFlowClient.ConnectionFailure.HANDSHAKE_REJECTED ? "ReSync Connection Rejected"
                                : "ReSync Endpoint Unreachable. Check That ReSync Is Running");
                    }
                }
                String issue = value.issue();
                if (issue == null || "ReSyncProfileLoading".equals(issue) || "ReSyncProfileChanged".equals(issue)) {
                    return new StartupProbeResult(StartupStatus.LOADING, false, false,
                        RemotelyServerApi.ReSyncReadinessReason.UNKNOWN, "Checking ReSync Connection");
                }
                boolean credentials = issue.contains("ApiKey") || issue.contains("Credential");
                boolean repair = credentials || issue.contains("Tls") || issue.contains("TLS") || issue.contains("Endpoint")
                    || issue.contains("PortMissing") || issue.contains("NotConfigured") || issue.contains("Legacy")
                    || issue.contains("Protocol") || issue.contains("ServerId");
                return new StartupProbeResult(repair ? StartupStatus.SECURE_CONNECTION_REPAIR : StartupStatus.LOADING, false, false,
                    credentials ? RemotelyServerApi.ReSyncReadinessReason.CREDENTIAL_UNAVAILABLE
                        : RemotelyServerApi.ReSyncReadinessReason.UPSTREAM_UNREACHABLE,
                    manager.normalizeReSyncNotificationMessage(issue));
            }).exceptionally(this::startupFailure);
        } catch (RuntimeException failure) {
            return Async.completed(startupFailure(failure));
        }
    }

    static boolean running(InstanceState state) {
        return state == InstanceState.RUNNING || state == InstanceState.SAVING || state == InstanceState.SAVED;
    }

    private StartupProbeResult startupFailure(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) cause = cause.getCause();
        return new StartupProbeResult(StartupStatus.LOADING, false, false,
            RemotelyServerApi.ReSyncReadinessReason.UPSTREAM_UNREACHABLE,
            "ReSync Could Not Be Checked\n" + safeText(cause.getMessage()));
    }

    boolean isReSyncUpdateAvailable(String serverId, ClientServerView startupServer) {
        if (isReStudioTarget(serverId, startupServer)) {
            return isReSyncUpdateAvailableForReStudio(serverId);
        }
        FlowManager manager = FlowManager.getInstance();
        Instance instance = manager != null ? (Instance) manager.getInstanceByServerId(serverId) : null;
        return instance != null && isReSyncResourcePresent(instance) && isReSyncUpdateAvailable(instance);
    }

    public OperationResult setup(String serverId, ClientServerView startupServer) {
        try {
            if (isReStudioTarget(serverId, startupServer)) {
                return setupForReStudio(serverId) ? OperationResult.successful() : OperationResult.failed();
            }
            return setupForNonReStudio(serverId);
        } catch (Exception error) {
            return OperationResult.failed(error.getMessage() == null || error.getMessage().isBlank() ? "Setup Failed" : error.getMessage());
        }
    }

    public OperationResult update(String serverId, ClientServerView startupServer) {
        try {
            if (isReStudioTarget(serverId, startupServer)) {
                return updateForReStudio(serverId) ? OperationResult.successful() : OperationResult.failed();
            }
            return updateForNonReStudio(serverId);
        } catch (Exception error) {
            return OperationResult.failed(error.getMessage() == null || error.getMessage().isBlank() ? "Update Failed" : error.getMessage());
        }
    }

    void clearReleaseCache() {
        synchronized (releaseLock) {
            releases.clear();
        }
    }

    Async<Optional<ReSyncInstallationStatus>> installationStatus(Instance instance, BooleanSupplier current) {
        if (instance == null || instance.getPath() == null || instance.getPath().isBlank()) return Async.completed(Optional.empty());
        try {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            ServerBackend backend = instance.getBackend();
            FileSystemProvider fileSystem = backend == null ? null : backend.getFileSystem();
            if (fileSystem == null) return Async.completed(Optional.empty());
            Path root = Path.of(instance.getPath());
            Path path = root.resolve(ReSyncInstallationStatus.FILE_PATH);
            return JvmAsyncBridge.fromFuture(fileSystem.exists(path)).thenCompose(exists -> {
                if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                if (!Boolean.TRUE.equals(exists)) return Async.<Optional<ReSyncInstallationStatus>>completed(Optional.empty());
                return JvmAsyncBridge.fromFuture(readInstallationStatus(fileSystem, root, current));
            }).exceptionally(ignored -> Optional.empty());
        } catch (RuntimeException ignored) {
            return Async.completed(Optional.empty());
        }
    }

    private static CompletableFuture<Optional<ReSyncInstallationStatus>> readInstallationStatus(FileSystemProvider files, Path root,
                                                                                              BooleanSupplier current) {
        return files.read(root.resolve(ReSyncInstallationStatus.FILE_PATH)).thenCompose(content -> {
            if (!current.getAsBoolean()) throw new Async.Cancellation();
            ReSyncInstallationStatus status = ReSyncInstallationStatus.decode(content);
            if (!status.blocksStartup()) return CompletableFuture.completedFuture(Optional.of(status));
            Path authority = root.resolve(INSTALL_AUTHORITY);
            return files.exists(authority.getParent()).thenCompose(present -> {
                if (!current.getAsBoolean()) throw new Async.Cancellation();
                return present ? files.exists(authority) : CompletableFuture.completedFuture(false);
            }).thenApply(installed -> {
                if (!current.getAsBoolean()) throw new Async.Cancellation();
                return Boolean.FALSE.equals(installed) ? Optional.of(status) : Optional.empty();
            });
        });
    }

    OperationResult archiveLegacyData(String serverId, ClientServerView startupServer,
                                      ReSyncInstallationStatus status) throws Exception {
        if (status == null || !status.blocksStartup()
            || !ReSyncInstallationStatus.ARCHIVE_MARKER_PATH.equals(status.markerPath())) {
            return OperationResult.failed("ReSync Is Not Waiting For Legacy Data Archiving");
        }
        Instance instance = findInstance(serverId, startupServer);
        if (instance == null || instance.getPath() == null || instance.getPath().isBlank()) {
            return OperationResult.failed("Server Not Found");
        }
        ServerBackend backend = instance.getBackend();
        FileSystemProvider fileSystem = backend == null ? null : backend.getFileSystem();
        if (fileSystem == null) {
            return OperationResult.failed("Server Files Are Unavailable");
        }
        Path root = Path.of(instance.getPath());
        Runnable current = fileSystem.captureFileView();
        BooleanSupplier active = () -> {
            current.run();
            FlowManager manager = FlowManager.getInstance();
            return instance.currentBackend() == backend && root.equals(Path.of(instance.getPath()))
                && manager != null && !manager.isFlowClientConnected(serverId);
        };
        return requestArchive(fileSystem, root, status, active);
    }

    static OperationResult requestArchive(FileSystemProvider files, Path root, ReSyncInstallationStatus status, BooleanSupplier current) throws Exception {
        Path marker = root.resolve(ReSyncInstallationStatus.ARCHIVE_MARKER_PATH);
        boolean pending = files.exists(marker).get(10, TimeUnit.SECONDS);
        Optional<ReSyncInstallationStatus> latest = readInstallationStatus(files, root, current).get(10, TimeUnit.SECONDS);
        if (latest.isEmpty() || !latest.get().equals(status) || !status.blocksStartup() || !current.getAsBoolean()) {
            return OperationResult.failed("ReSync Installation Changed. Reopen Studio");
        }
        if (pending) {
            String token = readMarker(files, marker).strip();
            if (!current.getAsBoolean()) return OperationResult.failed("ReSync Installation Changed. Reopen Studio");
            try {
                if (token.isEmpty() || UUID.fromString(token).toString().equalsIgnoreCase(token)) return OperationResult.successful();
            } catch (IllegalArgumentException ignored) {
            }
            return OperationResult.failed("Check The Existing Archive Request In " + ReSyncInstallationStatus.ARCHIVE_MARKER_PATH);
        }
        String request = UUID.randomUUID() + "\n";
        try {
            files.write(marker, request).get(30, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException failure) {
            if (failure instanceof ExecutionException && !(failure.getCause() instanceof UncertainFileEffect)) throw failure;
            try {
                if (request.equals(readMarker(files, marker)) && current.getAsBoolean()) return OperationResult.successful();
            } catch (ExecutionException | TimeoutException | IOException readFailure) {
                failure.addSuppressed(readFailure);
            }
            throw new IOException("Could Not Confirm The Archive Request. Check " + ReSyncInstallationStatus.ARCHIVE_MARKER_PATH, failure);
        }
        return OperationResult.successful();
    }

    private static String readMarker(FileSystemProvider files, Path marker) throws Exception {
        if (!files.supportsBoundedRead()) {
            String token = files.read(marker).get(10, TimeUnit.SECONDS);
            if (token.length() > 128) throw new IOException("ReSync Archive Request Is Too Large");
            return token;
        }
        var value = files.readBounded(marker, 128).get(10, TimeUnit.SECONDS);
        if (value.truncated()) throw new IOException("ReSync Archive Request Is Too Large");
        return value.text();
    }

    public boolean isInstalled(Instance instance) {
        if (instance == null) return false;
        if ("RESTUDIO".equalsIgnoreCase(resolveBackendType(instance))) {
            FlowManager manager = FlowManager.getInstance();
            if (manager == null) throw new IllegalStateException("ReSync Is Unavailable");
            try {
                return !safeText(JvmAsyncBridge.toFuture(manager.getReSyncVersionForReStudioServer(instance.getInstanceId())).get(5, TimeUnit.SECONDS)).isBlank();
            } catch (Exception failure) {
                throw new IllegalStateException("ReSync Installation Could Not Be Checked", failure);
            }
        }
        InstanceResource resource = findReSyncResource(instance);
        if (resource == null) return false;
        if (!resource.isEnabled()) throw new IllegalStateException("Enable ReSync In Resources And Retry");
        return true;
    }

    public OperationResult ensureNetworkPlugin(Instance instance, NetworkReSync mode) {
        if (instance == null) return OperationResult.failed("Server Not Found");
        try {
            if (mode == null) return OperationResult.failed("Choose How To Set Up ReSync");
            if (mode == NetworkReSync.OFF || isInstalled(instance)) return OperationResult.successful();
            if (mode == NetworkReSync.INSTALLED) return OperationResult.failed("ReSync Is Missing. Choose An Install Channel");
            if ("RESTUDIO".equalsIgnoreCase(resolveBackendType(instance))) return setup(instance.getInstanceId(), null);
            return setupForNonReStudio(instance, mode);
        } catch (Exception failure) {
            String message = safeText(failure.getMessage());
            return OperationResult.failed(message.isBlank() ? "ReSync Installation Could Not Be Checked" : message);
        }
    }

    private Boolean isPluginCompatible(Instance instance, ClientServerView startupServer, String loaderHint) {
        if (instance != null) {
            String backendType = resolveBackendType(instance);
            if (!instance.isServer()) {
                if ("SSH".equalsIgnoreCase(backendType) || "RESTUDIO".equalsIgnoreCase(backendType)) {
                    return null;
                }
                return false;
            }
            if (instance.getModLoader() != null) {
                String loaderName = instance.getModLoader().name();
                if (!"VANILLA".equalsIgnoreCase(loaderName)) {
                    return isPluginCompatibleFromLoader(loaderName);
                }
            }
            if (!safeText(loaderHint).isBlank()) {
                if (PteroBackend.isPanelType(backendType) && "VANILLA".equalsIgnoreCase(loaderHint.trim())
                        && instance.getConfiguredServerSoftwareType() == null) return null;
                return isPluginCompatibleFromLoader(loaderHint);
            }
            if ("SSH".equalsIgnoreCase(backendType)) {
                return null;
            }
            return null;
        }
        if (startupServer != null) {
            if (startupServer.loader == null || startupServer.loader.isBlank()) {
                if (!safeText(loaderHint).isBlank()) {
                    return isPluginCompatibleFromLoader(loaderHint);
                }
                return null;
            }
            return isPluginCompatibleFromLoader(startupServer.loader);
        }
        if (!safeText(loaderHint).isBlank()) {
            return isPluginCompatibleFromLoader(loaderHint);
        }
        return null;
    }

    private String resolveBackendType(Instance instance) {
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().type == null) {
            return "";
        }
        return instance.getBackendConfig().type.trim();
    }

    private boolean isPluginCompatibleFromLoader(String loader) {
        String normalized = safeText(loader).trim().toUpperCase(Locale.ROOT);
        return normalized.equals("PAPER")
            || normalized.equals("FOLIA")
            || normalized.equals("SPIGOT")
            || normalized.equals("BUKKIT")
            || normalized.equals("PURPUR")
            || normalized.equals("LEAF")
            || normalized.equals("VELOCITY");
    }

    private boolean isReSyncResourcePresent(Instance instance) {
        return findReSyncResource(instance) != null;
    }

    private InstanceResource findReSyncResource(Instance instance) {
        try {
            var resources = Rebase.get().getResourceManager();
            return findReSyncResource(resources.watchResources(instance).thenCompose(ignored -> resources.getResources(instance)).get(15, TimeUnit.SECONDS));
        } catch (Exception failure) {
            throw new IllegalStateException(failure.getMessage() == null ? "ReSync Installation Could Not Be Checked" : failure.getMessage(), failure);
        }
    }

    private InstanceResource findReSyncResource(List<InstanceResource> resources) {
        InstanceResource found = null;
        for (InstanceResource resource : resources) {
            if (resource == null) continue;
            InstanceResource match = resource.isModpack() ? findReSyncResource(resource.getChildren())
                : NetworkReSync.matches(resource.getType(), resource.getName(), resource.getRequirements(), resource.getVelocityPluginId(), resource.getFileName()) ? resource : null;
            if (match == null) continue;
            if (found != null) throw new IllegalStateException("Multiple ReSync Plugins Are Installed");
            found = match;
        }
        return found;
    }

    private boolean isReSyncUpdateAvailable(Instance instance) {
        ReSyncRelease latest = fetchLatestReSyncRelease();
        if (latest == null || latest.version().isBlank()) {
            return false;
        }
        InstanceResource resource = findReSyncResource(instance);
        if (resource == null) {
            return false;
        }
        String installedVersion = safeText(resource.getVersion()).trim();
        if (installedVersion.isBlank() || "N/A".equalsIgnoreCase(installedVersion)) {
            return false;
        }
        return ReVersionUtils.isNewer(latest.version(), installedVersion);
    }

    private boolean isReSyncUpdateAvailableForReStudio(String serverId) {
        ReSyncRelease latest = fetchLatestReSyncRelease();
        if (latest == null || latest.version().isBlank()) {
            return false;
        }
        FlowManager manager = FlowManager.getInstance();
        if (manager == null) {
            return false;
        }
        try {
            String installedVersion = safeText(JvmAsyncBridge.toFuture(manager.getReSyncVersionForReStudioServer(serverId)).get(5, TimeUnit.SECONDS)).trim();
            if (installedVersion.isBlank()) {
                return false;
            }
            return ReVersionUtils.isNewer(latest.version(), installedVersion);
        } catch (Exception ignored) {
            return false;
        }
    }

    private ReSyncRelease fetchLatestReSyncRelease() {
        String channel = ReSyncProvisioningService.releaseChannel();
        ReSyncRelease release = fetchLatestReSyncRelease(channel);
        return channel.equals(ReSyncProvisioningService.releaseChannel()) ? release : null;
    }

    private ReSyncRelease fetchLatestReSyncRelease(String channel) {
        CompletableFuture<ReSyncRelease> pending;
        boolean fetch;
        synchronized (releaseLock) {
            pending = releases.get(channel);
            fetch = pending == null;
            if (fetch) {
                pending = new CompletableFuture<>();
                releases.put(channel, pending);
            }
        }
        if (!fetch) return pending.join();
        ReSyncRelease result = null;
        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(RESYNC_RELEASE_METADATA_URL + "&channel=" + channel))
                .timeout(Duration.ofSeconds(8))
                .GET()
                .build();
            HttpResponse<String> response = JvmHttpClients.shared().send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300 || response.body() == null || response.body().isBlank()) {
                return null;
            }
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            result = new ReSyncRelease(
                jsonString(json, "id"),
                jsonString(json, "version"),
                jsonString(json, "fileName"),
                jsonString(json, "checksum"),
                jsonString(json, "changelog")
            );
        } catch (Exception ignored) {
        } finally {
            synchronized (releaseLock) {
                if (releases.get(channel) != pending) result = null;
                else if (result == null) releases.remove(channel);
            }
            pending.complete(result);
        }
        return result;
    }

    private String jsonString(JsonObject json, String key) {
        if (json == null || key == null || !json.has(key) || json.get(key).isJsonNull()) {
            return "";
        }
        return json.get(key).getAsString();
    }

    private boolean setupForReStudio(String serverId) throws Exception {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null || serverId == null || serverId.isBlank()) {
            return false;
        }
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        manager.provisionReSyncForReStudioServer(serverId, future::complete);
        Boolean result = future.get(90, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(result);
    }

    private boolean updateForReStudio(String serverId) throws Exception {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null || serverId == null || serverId.isBlank()) {
            return false;
        }
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        manager.updateReSyncForReStudioServer(serverId, future::complete);
        Boolean result = future.get(90, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(result);
    }

    private OperationResult updateForNonReStudio(String serverId) throws Exception {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null) {
            return OperationResult.failed();
        }
        Instance instance = (Instance) manager.getInstanceByServerId(serverId);
        if (instance == null) {
            return OperationResult.failed("Server Not Found");
        }
        ServerBackend backend = instance.getBackend();
        if (backend == null) {
            return OperationResult.failed();
        }
        NetworkTransferFeature transfer = backend.getFeature(NetworkTransferFeature.class).orElse(null);
        if (transfer == null) {
            return OperationResult.failed("Network Transfer Missing");
        }
        FileSystemProvider fileSystem = backend.getFileSystem();
        if (fileSystem == null) {
            return OperationResult.failed();
        }
        ReSyncRelease release = fetchLatestReSyncRelease();
        if (release == null || release.version().isBlank()) {
            return OperationResult.failed("Release Not Found");
        }

        Path serverPath = Path.of(instance.getPath());
        Path pluginsPath = serverPath.resolve(resolvePluginsDirectory(instance));
        Path reSyncJarPath = pluginsPath.resolve("ReSync.jar");
        ensureDirectory(fileSystem, pluginsPath);
        installVerified(instance, fileSystem, transfer, pluginsPath, release);
        registerReSyncResource(instance, reSyncJarPath);
        return OperationResult.successful();
    }

    private OperationResult setupForNonReStudio(String serverId) throws Exception {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null) {
            return OperationResult.failed();
        }
        Instance instance = (Instance) manager.getInstanceByServerId(serverId);
        if (instance == null) return OperationResult.failed("Server Not Found");
        return setupForNonReStudio(instance, null);
    }

    private OperationResult setupForNonReStudio(Instance instance, NetworkReSync mode) throws Exception {
        ServerBackend backend = instance.getBackend();
        if (backend == null) return OperationResult.failed("Server Access Is Unavailable");
        NetworkTransferFeature transfer = backend.getFeature(NetworkTransferFeature.class).orElse(null);
        if (transfer == null) return OperationResult.failed("Network Transfer Missing");
        FileSystemProvider fileSystem = backend.getFileSystem();
        if (fileSystem == null) return OperationResult.failed("Server Files Are Unavailable");

        Path serverPath = Path.of(instance.getPath());
        Path pluginsPath = serverPath.resolve(resolvePluginsDirectory(instance));
        Path reSyncJarPath = pluginsPath.resolve("ReSync.jar");
        ensureDirectory(fileSystem, pluginsPath);
        ReSyncRelease release = mode == null ? fetchLatestReSyncRelease() : fetchLatestReSyncRelease(mode == NetworkReSync.DEV ? "dev" : "stable");
        if (release == null) return OperationResult.failed("Release Not Found");
        installVerified(instance, fileSystem, transfer, pluginsPath, release, mode == null);
        registerReSyncResource(instance, reSyncJarPath);

        Path configuration = DesktopReSyncLocalInstances.resolveReSyncConfigPath(pluginsPath, fileSystem);
        Path configDir = pluginsPath.resolve("ReSync");
        String apiKey = generateApiKey();
        boolean localBackend = instance.getBackendConfig() != null && "LOCAL".equalsIgnoreCase(instance.getBackendConfig().type);
        String bindHost = localBackend ? "127.0.0.1" : "0.0.0.0";
        String publicBindEnabled = Boolean.toString(!localBackend);
        String configText = "port=" + RESYNC_PORT + "\n"
            + "api-key=" + apiKey + "\n"
            + "bind-host=" + bindHost + "\n"
            + "public-bind-enabled=" + publicBindEnabled + "\n";
        if (configuration == null) {
            ensureDirectory(fileSystem, configDir);
            fileSystem.write(configDir.resolve("config.properties"), configText).get(30, TimeUnit.SECONDS);
        }

        BackendConfig backendConfig = instance.getBackendConfig();
        if (backendConfig != null) {
            if (backendConfig.credentials == null) {
                backendConfig.credentials = new HashMap<>();
            }
            backendConfig.credentials.put("resyncEnabled", "true");
            instance.save();
        }
        return OperationResult.successful();
    }

    private void invalidateReSyncResource(Instance instance) {
        if (Rebase.get() != null) Rebase.get().getResourceManager().invalidateCache(instance);
    }

    private void registerReSyncResource(Instance instance, Path reSyncJarPath) {
        if (instance == null || reSyncJarPath == null) {
            return;
        }
        try {
            boolean remoteBackend = instance.getBackendConfig() != null && !"LOCAL".equalsIgnoreCase(instance.getBackendConfig().type);
            if (remoteBackend) {
                Rebase.get().getResourceManager().invalidateCache(instance);
                Rebase.get().getResourceManager().getResources(instance).get(30, TimeUnit.SECONDS);
                return;
            }
            Rebase.get().getResourceManager().invalidateCache(instance);
            Rebase.get().getResourceManager().loadResource(instance, reSyncJarPath).get(30, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            Rebase.get().getResourceManager().invalidateCache(instance);
        }
    }

    private String generateApiKey() {
        byte[] key = new byte[32];
        secureRandom.nextBytes(key);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key);
    }

    private String resolvePluginsDirectory(Instance instance) {
        if (instance == null) {
            return "plugins";
        }
        if (instance.supportsPlugins() || instance.shouldInstallModsAsPlugins()) {
            return "plugins";
        }
        return "plugins";
    }

    private void checkExistingData(Instance instance, FileSystemProvider files, Path plugins) throws Exception {
        if (instance.getModLoader() == ModLoader.VELOCITY) {
            Path database = plugins.resolve("resyncvelocity/network/network.db");
            if (files.supportsBoundedRead() && files.exists(database).get(10, TimeUnit.SECONDS)
                && "SQLite format 3\0".equals(files.readBounded(database, 16).get(10, TimeUnit.SECONDS).text())) {
                throw new IOException("Keep The Current Plugin Until You Export The Velocity SQLite Database To ReSync Network JSON");
            }
            return;
        }
        Path data = plugins.resolve("ReSync");
        if (!files.exists(data).get(10, TimeUnit.SECONDS)
            || files.exists(plugins.resolve(".resync-coordination/restore-control/active-root")).get(10, TimeUnit.SECONDS)) return;
        String issue = ReSyncInstallationStatus.upgradeIssue(names(files, data), child -> names(files, data.resolve(child)));
        if (!issue.isEmpty()) throw new IOException(issue);
    }

    private List<String> names(FileSystemProvider files, Path directory) {
        return files.ls(directory).orTimeout(10, TimeUnit.SECONDS).join().stream().map(entry -> entry.path.getFileName().toString()).toList();
    }

    void installVerified(Instance instance, FileSystemProvider files, NetworkTransferFeature transfer, Path plugins, ReSyncRelease release) throws Exception {
        installVerified(instance, files, transfer, plugins, release, true);
    }

    private void installVerified(Instance instance, FileSystemProvider files, NetworkTransferFeature transfer, Path plugins, ReSyncRelease release, boolean replace) throws Exception {
        String key = NetworkHostScope.resolve(instance) + ":" + plugins.toAbsolutePath().normalize();
        Installation installation = installations.computeIfAbsent(key, unused -> new Installation());
        synchronized (installation) {
            if (installation.pending != null && !installation.pending.isDone()) {
                throw new IOException("ReSync Installation Is Still Completing. Retry When It Finishes");
            }
            installation.pending = null;
            recoverInstallation(instance, files, plugins, installation);
            if (!replace && isInstalled(instance)) return;
            checkExistingData(instance, files, plugins);
            String checksum = safeText(release.checksum()).toLowerCase(Locale.ROOT);
            if (!checksum.matches("[a-f0-9]{64}") || !safeText(release.id()).matches("[A-Za-z0-9-]+")) {
                throw new IOException("Release Identity Or Checksum Is Missing");
            }
            Path stage = plugins.resolve(".resync-install-" + UUID.randomUUID());
            ensureDirectory(files, stage);
            Path candidate = stage.resolve("ReSync.jar");
            String url = "https://restudiomc.net/api/releases/" + release.id() + "/file";
            BackendConfig backend = instance.getBackendConfig();
            try {
                if (backend != null && "SSH".equalsIgnoreCase(backend.type) && files instanceof FileSystemProvider.FencedUploads uploads) {
                    stageVerifiedSsh(uploads, stage, url, checksum);
                } else {
                    awaitTransfer(transfer.downloadFile(url, candidate, null), 90, "ReSync Release Download");
                    verifyReSyncJar(instance, files, candidate, checksum);
                }
            } catch (InvalidJar failure) {
                try { files.delete(List.of(stage)).get(10, TimeUnit.SECONDS); }
                catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
            Path target = plugins.resolve("ReSync.jar");
            InstanceResource installed = findReSyncResource(instance);
            if (!replace && (installed != null || Boolean.TRUE.equals(files.exists(target).get(10, TimeUnit.SECONDS)))) {
                throw new IOException("ReSync Changed During Setup. Refresh Resources And Retry");
            }
            Path original = installed == null || installed.getPath() == null ? target : installed.getPath();
            if (!Boolean.TRUE.equals(files.exists(original).get(10, TimeUnit.SECONDS))) original = target;
            Path previousPath = original;
            if (!original.toAbsolutePath().normalize().getParent().equals(plugins.toAbsolutePath().normalize())) {
                throw new IOException("Installed ReSync Plugin Is Outside The Plugins Directory");
            }
            if (!original.equals(target) && Boolean.TRUE.equals(files.exists(target).get(10, TimeUnit.SECONDS))) {
                throw new IOException("Multiple ReSync Jars Found. Keep One Plugin Before Updating");
            }
            boolean previous = Boolean.TRUE.equals(files.exists(original).get(10, TimeUnit.SECONDS));
            Properties journal = new Properties();
            journal.setProperty("stage", stage.getFileName().toString());
            journal.setProperty("original", original.getFileName().toString());
            journal.setProperty("checksum", checksum);
            StringWriter encoded = new StringWriter();
            journal.store(encoded, null);
            Path marker = plugins.resolve(".resync-install.properties");
            CompletableFuture<Void> publication = files.write(marker, encoded.toString())
                .thenCompose(unused -> previous ? files.rename(previousPath, stage.resolve("previous.jar")) : CompletableFuture.completedFuture(null))
                .thenCompose(unused -> files.rename(candidate, target))
                .thenCompose(unused -> files.delete(List.of(marker)))
                .thenRun(() -> invalidateReSyncResource(instance));
            try {
                awaitPublication(installation, publication);
            } catch (ExecutionException failure) {
                try { recoverInstallation(instance, files, plugins, installation); }
                catch (Exception recovery) { failure.addSuppressed(recovery); }
                throw failure;
            }
        }
    }

    private void stageVerifiedSsh(FileSystemProvider.FencedUploads uploads, Path stage, String url, String checksum) throws Exception {
        Path jar = Files.createTempDirectory("resync-install-").resolve("ReSync.jar");
        CompletableFuture<?> active = null;
        try {
            CompletableFuture<VerifiedTransfer> download = content.downloadVerified(url, jar, null, null, (bytes, total) -> {
                if (bytes > MAX_JAR_BYTES) throw new IllegalStateException("ReSync Jar Size Is Invalid");
            });
            active = download;
            VerifiedTransfer verified;
            try {
                verified = awaitTransfer(download, 90, "ReSync Release Download");
            } finally {
                if (!download.isDone()) content.cancelDownload(download);
            }
            if (verified.bytes().length() < 1 || verified.bytes().length() > MAX_JAR_BYTES) throw new IOException("ReSync Jar Size Is Invalid");
            if (!checksum.equals(verified.bytes().digest("sha256"))) throw new IOException("ReSync Checksum Verification Failed");
            requireUniversalJar(jar);
            AtomicBoolean revoked = new AtomicBoolean();
            CompletableFuture<Void> upload = uploads.upload(List.of(jar), stage, null, () -> {
                if (revoked.get()) throw new Async.Cancellation();
                try {
                    if (!verified.stamp().equals(VerifiedTransfer.witness(jar))) throw new IOException("Verified ReSync Jar Changed");
                } catch (IOException failure) {
                    throw new IllegalStateException(failure.getMessage(), failure);
                }
            });
            active = upload;
            try {
                awaitTransfer(upload, 120, "ReSync Upload");
            } finally {
                if (!upload.isDone()) {
                    revoked.set(true);
                    deleteTemporaryJar(jar);
                }
            }
        } finally {
            if (active == null) deleteTemporaryJar(jar);
            else active.whenComplete((ignored, failure) -> deleteTemporaryJar(jar));
        }
    }

    private <T> T awaitTransfer(CompletableFuture<T> operation, int seconds, String action) throws Exception {
        try {
            return operation.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException failure) {
            throw new IOException(action + " Timed Out", failure);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            String message = safeText(cause.getMessage());
            throw new IOException(action + " Failed" + (message.isBlank() ? "" : ": " + message), cause);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw failure;
        }
    }

    private void awaitPublication(Installation installation, CompletableFuture<Void> operation) throws Exception {
        installation.pending = operation;
        try {
            operation.get(publicationTimeout.toMillis(), TimeUnit.MILLISECONDS);
            installation.pending = null;
        } catch (TimeoutException failure) {
            throw new IOException("ReSync Installation Is Still Completing. Retry When It Finishes", failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw failure;
        }
    }

    private void recoverInstallation(Instance instance, FileSystemProvider files, Path plugins, Installation installation) throws Exception {
        Path marker = plugins.resolve(".resync-install.properties");
        if (!Boolean.TRUE.equals(files.exists(marker).get(10, TimeUnit.SECONDS))) return;
        Properties journal = new Properties();
        journal.load(new StringReader(files.read(marker).get(10, TimeUnit.SECONDS)));
        String stageName = journal.getProperty("stage", "");
        String originalName = journal.getProperty("original", "");
        if (!stageName.matches("\\.resync-install-[a-f0-9-]{36}") || originalName.isBlank() || !originalName.toLowerCase(Locale.ROOT).endsWith(".jar")
                || !Path.of(originalName).getFileName().toString().equals(originalName) || originalName.contains("\\") || originalName.contains("/")) {
            throw new IOException("ReSync Installation Recovery Record Is Invalid");
        }
        Path stage = plugins.resolve(stageName);
        Path target = plugins.resolve("ReSync.jar");
        boolean targetExists = Boolean.TRUE.equals(files.exists(target).get(10, TimeUnit.SECONDS));
        boolean backupExists = Boolean.TRUE.equals(files.exists(stage.resolve("previous.jar")).get(10, TimeUnit.SECONDS));
        boolean admitted = false;
        if (targetExists) {
            try {
                verifyReSyncJar(instance, files, target, journal.getProperty("checksum", ""));
                admitted = true;
            } catch (InvalidJar failure) {
                if (!backupExists && !Boolean.TRUE.equals(files.exists(stage.resolve("ReSync.jar")).get(10, TimeUnit.SECONDS))) throw failure;
            }
        }
        CompletableFuture<Void> recovery = CompletableFuture.completedFuture(null);
        if (!admitted && backupExists) {
            if (targetExists) recovery = files.rename(target, stage.resolve("rejected.jar"));
            recovery = recovery.thenCompose(unused -> files.rename(stage.resolve("previous.jar"), plugins.resolve(originalName)));
        }
        awaitPublication(installation, recovery.thenCompose(unused -> files.delete(List.of(marker))));
    }

    private void verifyReSyncJar(Instance instance, FileSystemProvider files, Path path, String expected) throws Exception {
        if (!expected.matches("[a-f0-9]{64}")) throw new IOException("Release Checksum Is Missing");
        Path local = path;
        CompletableFuture<Void> download = null;
        boolean remote = instance.getBackendConfig() == null || !"LOCAL".equalsIgnoreCase(instance.getBackendConfig().type);
        if (remote) local = Files.createTempDirectory("resync-verify-").resolve(path.getFileName());
        try {
            if (remote) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
                download = files.download(List.of(path), local.getParent(), null, () -> System.nanoTime() - deadline >= 0);
                awaitTransfer(download, 90, "ReSync Verification Download");
            }
            long bytes = Files.size(local);
            if (bytes < 1 || bytes > MAX_JAR_BYTES) throw new InvalidJar("ReSync Jar Size Is Invalid");
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(local)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            StringBuilder actual = new StringBuilder(64);
            for (byte value : digest.digest()) actual.append(String.format(Locale.ROOT, "%02x", value));
            if (!expected.contentEquals(actual)) throw new InvalidJar("ReSync Checksum Verification Failed");
            requireUniversalJar(local);
        } finally {
            if (remote) {
                Path temporaryJar = local;
                if (download == null) deleteTemporaryJar(temporaryJar);
                else download.whenComplete((ignored, failure) -> deleteTemporaryJar(temporaryJar));
            }
        }
    }

    private void requireUniversalJar(Path path) throws IOException {
        try (JarFile jar = new JarFile(path.toFile())) {
            boolean bukkit = jar.getJarEntry("plugin.yml") != null;
            boolean velocity = jar.getJarEntry("velocity-plugin.json") != null;
            if (bukkit && !velocity && jar.getJarEntry("restudio/resync/ReSync.class") != null
                && jar.getJarEntry("restudio/resync/network/paper/ReSyncNetworkAgent.class") == null) {
                throw new InvalidJar("This ReSync Release Predates Network Support. Choose Dev Or Use An Installed Universal Jar");
            }
            if (!bukkit || !velocity) {
                throw new InvalidJar("ReSync Universal Jar Is Required");
            }
        } catch (ZipException failure) {
            throw new InvalidJar("ReSync Jar Could Not Be Opened", failure);
        }
    }

    private void deleteTemporaryJar(Path jar) {
        try {
            Files.deleteIfExists(jar);
            Files.deleteIfExists(jar.getParent());
        } catch (IOException ignored) {
        }
    }

    private void ensureDirectory(FileSystemProvider fileSystem, Path path) throws Exception {
        Boolean exists = fileSystem.exists(path).get(20, TimeUnit.SECONDS);
        if (Boolean.TRUE.equals(exists)) {
            return;
        }
        fileSystem.createDirectory(path).get(30, TimeUnit.SECONDS);
    }

    private boolean isReStudioTarget(String serverId, ClientServerView startupServer) {
        FlowManager manager = FlowManager.getInstance();
        Instance instance = manager == null ? null : (Instance) manager.findInstanceByServerId(serverId, startupServer);
        if (instance != null) {
            BackendConfig backendConfig = instance.getBackendConfig();
            return backendConfig != null && "RESTUDIO".equalsIgnoreCase(safeText(backendConfig.type));
        }
        return startupServer != null && "RESTUDIO".equalsIgnoreCase(safeText(startupServer.backendType));
    }

    private Instance findInstance(String serverId, ClientServerView startupServer) {
        FlowManager manager = FlowManager.getInstance();
        return manager == null ? null : (Instance) manager.findInstanceByServerId(serverId, startupServer);
    }

    private String safeText(String value) {
        return value == null ? "" : value;
    }
}
