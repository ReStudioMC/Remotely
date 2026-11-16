package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncConnectionManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncServerIdentity;
import redxax.oxy.remotely.flow.ui.ReSyncProvisioningService;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rescreen.platform.Async;
import restudio.resync.contract.install.ReSyncInstallationStatus;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.update.ReVersionUtils;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.Set;
import java.util.function.BooleanSupplier;

public final class BrowserReSyncProvisioningAdapter implements ReSyncProvisioningService.Adapter {
    private static final String LATEST_RELEASE_PATH = "/releases/resync/latest?platform=universal";

    private final BrowserApplicationHost owner;
    private final HttpTransport transport;
    private long lifecycleGeneration = 1L;
    private long operationGeneration = 1L;
    private String activeServerId = "";
    private final Set<String> knownServerIds = new HashSet<>();
    private final Map<String, StartupRead> startupProbes = new HashMap<>();
    private boolean invalidated;
    private String releaseChannel = "";
    private String releaseVersion;
    private Async<String> releaseRequest;
    private long releaseGeneration;

    public BrowserReSyncProvisioningAdapter() {
        this(null, new BrowserHttpTransport());
    }

    public BrowserReSyncProvisioningAdapter(HttpTransport transport) {
        this(null, transport);
    }

    BrowserReSyncProvisioningAdapter(BrowserApplicationHost owner, HttpTransport transport) {
        this.owner = owner;
        this.transport = Objects.requireNonNull(transport, "transport");
    }

    public void invalidateHost() {
        Set<String> affectedServers = new HashSet<>(knownServerIds);
        startupProbes.clear();
        activeServerId = "";
        advanceLifecycleGeneration();
        invalidateReadinessAndDisconnect(affectedServers);
        clearReleaseCache();
        invalidated = true;
    }

    public void invalidateSession() {
        Set<String> affectedServers = new HashSet<>(knownServerIds);
        startupProbes.clear();
        advanceLifecycleGeneration();
        invalidateReadinessAndDisconnect(affectedServers);
    }

    public void invalidateServerContext(String serverId) {
        String previousServerId = activeServerId;
        startupProbes.clear();
        activeServerId = normalizeServerId(serverId);
        if (!activeServerId.isBlank()) {
            knownServerIds.add(activeServerId);
        }
        advanceLifecycleGeneration();
        invalidateReadinessAndDisconnect(previousServerId);
    }

    @Override
    public BooleanSupplier readFence(String serverId, ServerModels.ClientServerView startupServer) {
        LifecycleFence fence = captureOperation(ReSyncServerIdentity.from(serverId, startupServer).serverId());
        RemotelyServerApi provider = api(FlowManager.getInstance());
        return () -> isContextCurrent(fence) && api(FlowManager.getInstance()) == provider;
    }

    @Override
    public Async<ReSyncProvisioningService.StartupProbeResult> computeStartupState(String serverId,
                                                                                     ServerModels.ClientServerView startupServer,
                                                                                     String loaderHint) {
        String canonicalServerId = ReSyncServerIdentity.from(serverId, startupServer).serverId();
        StartupRead existing = startupProbes.get(canonicalServerId);
        if (existing != null && !existing.result().isDone() && isCurrent(existing.fence())) {
            return ReSyncProvisioningService.observeStartup(existing.result(), () -> isCurrent(existing.fence()));
        }
        LifecycleFence fence = beginOperation(canonicalServerId);
        Async<ReSyncProvisioningService.StartupProbeResult> result = ReSyncProvisioningService.boundedRead(
            computeStartupStateInternal(canonicalServerId, startupServer, loaderHint, fence), Duration.ofSeconds(5));
        result.whenComplete((ignored, failure) -> {
            if (failure != null && isCurrent(fence)) operationGeneration = nextGeneration(operationGeneration);
        });
        if (!canonicalServerId.isBlank() && !result.isDone()) {
            StartupRead read = new StartupRead(fence, result);
            startupProbes.put(canonicalServerId, read);
            result.whenComplete((ignored, error) -> startupProbes.remove(canonicalServerId, read));
        }
        return ReSyncProvisioningService.observeStartup(result, () -> isCurrent(fence));
    }

    private Async<ReSyncProvisioningService.StartupProbeResult> computeStartupStateInternal(String serverId,
                                                                                     ServerModels.ClientServerView startupServer,
                                                                                     String loaderHint, LifecycleFence fence) {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null || serverId.isBlank()) {
            return Async.completed(new ReSyncProvisioningService.StartupProbeResult(
                ReSyncProvisioningService.StartupStatus.NOT_SUPPORTED, false, false));
        }
        if (!isCurrent(fence)) {
            return staleResult();
        }
        if (manager.isFlowClientConnected(serverId)) {
            if (currentProfile(manager, fence, serverId)) {
                return Async.completed(new ReSyncProvisioningService.StartupProbeResult(
                    ReSyncProvisioningService.StartupStatus.READY, false, false));
            }
            disconnect(manager, fence, serverId);
        }
        RemotelyServerApi api = api(manager);
        if (api == null) {
            disconnect(manager, fence, serverId);
            setRelayReadiness(fence, serverId, RemotelyServerApi.ReSyncReadinessReason.UNKNOWN);
            return unavailable("ReSync API Is Unavailable", RemotelyServerApi.ReSyncReadinessReason.UNKNOWN,
                ReSyncProvisioningService.StartupStatus.LOADING, fence);
        }
        return startupServerStatus(api, serverId, startupServer, fence).thenCompose(status -> {
            if (!isCurrent(fence)) return staleResult();
            if (status.installing || stopped(status.currentState)) {
                setRelayReadiness(fence, serverId, RemotelyServerApi.ReSyncReadinessReason.UNKNOWN);
                disconnect(manager, fence, serverId);
                return Async.completed(new ReSyncProvisioningService.StartupProbeResult(
                    ReSyncProvisioningService.StartupStatus.SERVER_STOPPED, false, false));
            }
            return api.getServerCapabilities(serverId).handle((capabilities, failure) ->
                    failure == null ? authoritativeCapabilityBlock(capabilities) : null)
                .thenCompose(block -> {
                    if (!isCurrent(fence)) return staleResult();
                    if (block != null) {
                        disconnect(manager, fence, serverId);
                        setRelayReadiness(fence, serverId, block.reasonCode());
                        if (block.reasonCode() == RemotelyServerApi.ReSyncReadinessReason.NOT_PROVISIONED) {
                            return api.getReSyncVersion(serverId).thenApply(version -> unavailableResult(
                                version == null || version.isBlank() ? block.reason() : "ReSync Configuration Needs Repair",
                                version == null || version.isBlank() ? block.reasonCode() : RemotelyServerApi.ReSyncReadinessReason.PROVISIONING_INCOMPLETE,
                                version == null || version.isBlank() ? block.status() : ReSyncProvisioningService.StartupStatus.SECURE_CONNECTION_REPAIR, fence));
                        }
                        return unavailable(block.reason(), block.reasonCode(), block.status(), fence);
                    }
                    return api.getReSyncConfig(serverId).thenCompose(config -> {
                        if (!isCurrent(fence)) return staleResult();
                        if (!hasReSyncConfig(config)) {
                            setRelayReadiness(fence, serverId, RemotelyServerApi.ReSyncReadinessReason.PROVISIONING_INCOMPLETE);
                            disconnect(manager, fence, serverId);
                            return api.getReSyncVersion(serverId).thenApply(version -> {
                                if (!isCurrent(fence)) return staleValue();
                                return new ReSyncProvisioningService.StartupProbeResult(
                                    version == null || version.isBlank() ? ReSyncProvisioningService.StartupStatus.SETUP
                                        : ReSyncProvisioningService.StartupStatus.SECURE_CONNECTION_REPAIR, false, false,
                                    version == null || version.isBlank() ? RemotelyServerApi.ReSyncReadinessReason.NOT_PROVISIONED
                                        : RemotelyServerApi.ReSyncReadinessReason.PROVISIONING_INCOMPLETE,
                                    version == null || version.isBlank() ? "ReSync Is Not Installed" : "ReSync Configuration Needs Repair");
                            });
                        }
                        manager.ensureFlowClientForStartup(serverId, startupServer, false);
                        if (!isCurrent(fence)) return staleResult();
                        return awaitConnection(manager, serverId, fence);
                    });
                });
        }).exceptionally(failure -> {
            if (!isCurrent(fence)) return staleValue();
            disconnect(manager, fence, serverId);
            setRelayReadiness(fence, serverId, RemotelyServerApi.ReSyncReadinessReason.UNKNOWN);
            return unavailableResult("ReSync Connection Probe Failed: " + errorMessage(failure), RemotelyServerApi.ReSyncReadinessReason.UPSTREAM_UNREACHABLE,
                ReSyncProvisioningService.StartupStatus.LOADING, fence);
        });
    }

    private Async<ServerModels.ServerStatus> startupServerStatus(RemotelyServerApi api, String serverId,
                                                                 ServerModels.ClientServerView server, LifecycleFence fence) {
        if (!isCurrent(fence)) return Async.failed(new Async.Cancellation());
        ApplicationHost application = owner == null ? ApplicationHostRegistry.current() : owner;
        if (application == null || !(application.serverScreenHost(RemotelyClient.INSTANCE) instanceof BrowserServerScreenHost host)) {
            return Async.failed(new IllegalStateException("Server Status Is Unavailable"));
        }
        return host.reSyncStatus(api, serverId, server, () -> isCurrent(fence));
    }

    @Override
    public Async<Boolean> isUpdateAvailable(String serverId, ServerModels.ClientServerView startupServer) {
        String canonicalServerId = ReSyncServerIdentity.from(serverId, startupServer).serverId();
        LifecycleFence fence = captureOperation(canonicalServerId);
        String channel = ReSyncProvisioningService.releaseChannel();
        selectReleaseChannel(channel);
        long generation = releaseGeneration;
        RemotelyServerApi api = api(FlowManager.getInstance());
        if (api == null || canonicalServerId.isBlank()) return Async.completed(false);
        return api.getReSyncVersion(canonicalServerId).thenCompose(installed -> {
            if (!isContextCurrent(fence) || generation != releaseGeneration || !channel.equals(ReSyncProvisioningService.releaseChannel())) return Async.completed(false);
            if (installed == null || installed.isBlank()) return Async.completed(false);
            return latestVersion().thenApply(latest -> isContextCurrent(fence) && generation == releaseGeneration
                && channel.equals(ReSyncProvisioningService.releaseChannel()) && newer(latest, installed));
        }).exceptionally(ignored -> false);
    }

    @Override
    public Async<Optional<ReSyncInstallationStatus>> installationStatus(String serverId,
                                                                        ServerModels.ClientServerView startupServer) {
        String canonicalServerId = ReSyncServerIdentity.from(serverId, startupServer).serverId();
        RemotelyServerApi api = api(FlowManager.getInstance());
        if (api == null || canonicalServerId.isBlank()) {
            return Async.completed(Optional.empty());
        }
        return api.getFileContent(canonicalServerId, ReSyncInstallationStatus.FILE_PATH)
            .thenApply(content -> Optional.of(ReSyncInstallationStatus.decode(content)))
            .exceptionally(ignored -> Optional.empty());
    }

    @Override
    public Async<ReSyncProvisioningService.OperationResult> archiveLegacyData(String serverId,
                                                                              ServerModels.ClientServerView startupServer,
                                                                              ReSyncInstallationStatus status) {
        String canonicalServerId = ReSyncServerIdentity.from(serverId, startupServer).serverId();
        RemotelyServerApi api = api(FlowManager.getInstance());
        if (api == null || canonicalServerId.isBlank()) {
            return Async.completed(ReSyncProvisioningService.OperationResult.failed("Server Files Are Unavailable"));
        }
        if (status == null || !status.blocksStartup()
            || !ReSyncInstallationStatus.ARCHIVE_MARKER_PATH.equals(status.markerPath())) {
            return Async.completed(ReSyncProvisioningService.OperationResult.failed(
                "ReSync Is Not Waiting For Legacy Data Archiving"));
        }
        return api.writeFile(canonicalServerId, status.markerPath(), UUID.randomUUID() + "\n")
            .thenApply(ignored -> ReSyncProvisioningService.OperationResult.successful())
            .exceptionally(error -> ReSyncProvisioningService.OperationResult.failed(errorMessage(error)));
    }

    @Override
    public Async<ReSyncProvisioningService.OperationResult> setup(String serverId,
                                                                     ServerModels.ClientServerView startupServer) {
        String canonicalServerId = ReSyncServerIdentity.from(serverId, startupServer).serverId();
        LifecycleFence fence = beginOperation(canonicalServerId);
        RemotelyServerApi api = api(FlowManager.getInstance());
        return api == null || !isCurrent(fence) ? unavailable() : operation(fence, api.provisionReSync(canonicalServerId, ReSyncProvisioningService.releaseChannel()));
    }

    @Override
    public Async<ReSyncProvisioningService.OperationResult> update(String serverId,
                                                                      ServerModels.ClientServerView startupServer) {
        String canonicalServerId = ReSyncServerIdentity.from(serverId, startupServer).serverId();
        LifecycleFence fence = beginOperation(canonicalServerId);
        RemotelyServerApi api = api(FlowManager.getInstance());
        return api == null || !isCurrent(fence) ? unavailable() : operation(fence, api.updateReSync(canonicalServerId, ReSyncProvisioningService.releaseChannel()));
    }

    @Override
    public String installedMessage(String serverId, ServerModels.ClientServerView startupServer) {
        return "ReSync Installed!\nRestart Your Server To Activate";
    }

    @Override
    public String updatedMessage(String serverId, ServerModels.ClientServerView startupServer) {
        return "Updated! Restart Server To Activate";
    }

    @Override
    public void clearReleaseCache() {
        releaseGeneration = nextGeneration(releaseGeneration);
        releaseVersion = null;
        releaseRequest = null;
        operationGeneration = nextGeneration(operationGeneration);
    }

    private Async<ReSyncProvisioningService.OperationResult> operation(LifecycleFence fence,
                                                                        Async<ServerModels.ReSyncProvisionResult> request) {
        return request.thenApply(result -> {
            if (!isCurrent(fence)) {
                return ReSyncProvisioningService.OperationResult.failed("ReSync Provisioning Was Superseded");
            }
            if (result == null || !result.success) {
                return ReSyncProvisioningService.OperationResult.failed(result == null ? "ReSync Provisioning Failed" : result.message);
            }
            FlowManager manager = FlowManager.getInstance();
            if (manager != null && isCurrent(fence)) {
                manager.disconnectServerConnection(fence.serverId());
            }
            setRelayReadiness(fence, fence.serverId(), RemotelyServerApi.ReSyncReadinessReason.UNKNOWN);
            return ReSyncProvisioningService.OperationResult.successful();
        })
            .exceptionally(error -> ReSyncProvisioningService.OperationResult.failed(errorMessage(error)));
    }

    private Async<ReSyncProvisioningService.OperationResult> unavailable() {
        return Async.completed(ReSyncProvisioningService.OperationResult.failed("ReSync Provisioning Is Unavailable"));
    }

    private Async<ReSyncProvisioningService.StartupProbeResult> staleResult() {
        return Async.completed(staleValue());
    }

    private ReSyncProvisioningService.StartupProbeResult staleValue() {
        return new ReSyncProvisioningService.StartupProbeResult(
            ReSyncProvisioningService.StartupStatus.LOADING, false, false);
    }

    private void disconnect(FlowManager manager, LifecycleFence fence, String serverId) {
        if (manager != null && isCurrent(fence)) {
            manager.disconnectServerConnection(serverId);
        }
    }

    private LifecycleFence beginOperation(String serverId) {
        String normalized = normalizeServerId(serverId);
        if (!Objects.equals(activeServerId, normalized)) {
            activeServerId = normalized;
            advanceLifecycleGeneration();
        }
        if (!normalized.isBlank()) {
            knownServerIds.add(normalized);
        }
        operationGeneration = nextGeneration(operationGeneration);
        return captureFence(normalized);
    }

    private LifecycleFence captureOperation(String serverId) {
        String normalized = normalizeServerId(serverId);
        if (!Objects.equals(activeServerId, normalized)) {
            activeServerId = normalized;
            advanceLifecycleGeneration();
        }
        if (!normalized.isBlank()) {
            knownServerIds.add(normalized);
        }
        return captureFence(normalized);
    }

    private LifecycleFence captureFence(String serverId) {
        BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
        return new LifecycleFence(lifecycleGeneration, operationGeneration, serverId,
            currentSubjectId(session), BrowserLaunchSession.authorityKey(), BrowserLaunchSession.authenticated(), api(FlowManager.getInstance()));
    }

    private boolean isCurrent(LifecycleFence fence) {
        return fence != null && fence.operationGeneration() == operationGeneration && isContextCurrent(fence);
    }

    private boolean isContextCurrent(LifecycleFence fence) {
        if (fence == null || invalidated || fence.lifecycleGeneration() != lifecycleGeneration
                || !Objects.equals(fence.serverId(), activeServerId) || fence.provider() != api(FlowManager.getInstance())) {
            return false;
        }
        if (owner != null && ApplicationHostRegistry.current() != owner) {
            return false;
        }
        FlowManager manager = FlowManager.getInstance();
        if (manager != null && manager.hasNetworkReSyncSession(fence.serverId())) return false;
        BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
        return fence.authenticated() == BrowserLaunchSession.authenticated()
            && Objects.equals(fence.authorityKey(), BrowserLaunchSession.authorityKey())
            && Objects.equals(fence.subjectId(), currentSubjectId(session));
    }

    private String currentSubjectId(BrowserLaunchSession.Metadata session) {
        return session == null || session.subjectId() == null ? "" : session.subjectId();
    }

    private String normalizeServerId(String serverId) {
        return serverId == null ? "" : serverId.trim();
    }

    private void advanceLifecycleGeneration() {
        lifecycleGeneration = nextGeneration(lifecycleGeneration);
    }

    private long nextGeneration(long value) {
        long next = value + 1L;
        return next <= 0L ? 1L : next;
    }

    private boolean currentProfile(FlowManager manager, LifecycleFence fence, String serverId) {
        if (!isCurrent(fence)) {
            return false;
        }
        ReSyncConnectionManager.ReSyncConnectionProfile profile = manager.reSyncConnectionProfile(serverId);
        return profile != null && Objects.equals(profile.apiKey(), fence.authorityKey())
            && Objects.equals(profile.wsUrl(), BrowserLaunchSession.reSyncUrl(serverId));
    }

    private void invalidateReadinessAndDisconnect(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return;
        }
        invalidateReadinessAndDisconnect(Set.of(serverId));
    }

    private void invalidateReadinessAndDisconnect(Set<String> serverIds) {
        if (!ownerIsCurrent() || serverIds == null || serverIds.isEmpty()) {
            return;
        }
        ApplicationHost current = ApplicationHostRegistry.current();
        FlowManager manager = FlowManager.getInstance();
        for (String serverId : serverIds) {
            if (serverId == null || serverId.isBlank()) {
                continue;
            }
            if (current instanceof BrowserApplicationHost host) {
                host.setReSyncRelayReadiness(serverId, RemotelyServerApi.ReSyncReadinessReason.UNKNOWN);
            }
            if (manager != null && !manager.hasNetworkReSyncSession(serverId)) {
                manager.disconnectServerConnection(serverId);
            }
        }
    }

    private boolean ownerIsCurrent() {
        return !invalidated && (owner == null || ApplicationHostRegistry.current() == owner);
    }

    private record LifecycleFence(long lifecycleGeneration, long operationGeneration, String serverId,
                                  String subjectId, String authorityKey, boolean authenticated, RemotelyServerApi provider) {
    }

    private record StartupRead(LifecycleFence fence, Async<ReSyncProvisioningService.StartupProbeResult> result) {
    }

    private RemotelyServerApi api(FlowManager manager) {
        return manager == null ? null : manager.getApiClient();
    }

    private Async<ReSyncProvisioningService.StartupProbeResult> unavailable(String reason,
                                                                              RemotelyServerApi.ReSyncReadinessReason reasonCode,
                                                                              ReSyncProvisioningService.StartupStatus status,
                                                                              LifecycleFence fence) {
        return Async.completed(unavailableResult(reason, reasonCode, status, fence));
    }

    private ReSyncProvisioningService.StartupProbeResult unavailableResult(String reason,
                                                                             RemotelyServerApi.ReSyncReadinessReason reasonCode,
                                                                             ReSyncProvisioningService.StartupStatus status,
                                                                             LifecycleFence fence) {
        if (!isCurrent(fence)) {
            return staleValue();
        }
        ApplicationHost current = ApplicationHostRegistry.current();
        if (current instanceof BrowserApplicationHost host) {
            host.reportReSyncReadiness(reason);
        }
        return new ReSyncProvisioningService.StartupProbeResult(status, false, false, reasonCode, reason);
    }

    private void setRelayReadiness(LifecycleFence fence, String serverId,
                                   RemotelyServerApi.ReSyncReadinessReason reasonCode) {
        if (!isCurrent(fence)) return;
        ApplicationHost current = ApplicationHostRegistry.current();
        if (current instanceof BrowserApplicationHost host) {
            host.setReSyncRelayReadiness(serverId, reasonCode);
        }
    }

    private Async<ReSyncProvisioningService.StartupProbeResult> awaitConnection(FlowManager manager,
                                                                                  String serverId,
                                                                                  LifecycleFence fence) {
        return manager.awaitFlowClientConnected(serverId, true).thenApply(readiness -> {
            if (!isCurrent(fence)) {
                return staleValue();
            }
            ReSyncFlowClient resolvedClient = manager.existingFlowClient(serverId);
            if (readiness == ReSyncFlowClient.ReadinessState.READY && manager.isFlowClientReady(serverId)) {
                setRelayReadiness(fence, serverId, RemotelyServerApi.ReSyncReadinessReason.NONE);
                return new ReSyncProvisioningService.StartupProbeResult(
                    ReSyncProvisioningService.StartupStatus.READY, false, false,
                    RemotelyServerApi.ReSyncReadinessReason.NONE, "");
            }
            if (readiness == ReSyncFlowClient.ReadinessState.INCOMPATIBLE) {
                String message = resolvedClient == null ? "ReSync Flow Contract Mismatch. Update ReSync And Remotely"
                    : resolvedClient.readinessFailureMessage();
                if (message == null || message.isBlank()) {
                    message = "ReSync Flow Contract Mismatch. Update ReSync And Remotely";
                }
                setRelayReadiness(fence, serverId, RemotelyServerApi.ReSyncReadinessReason.PROTOCOL_INCOMPATIBLE);
                return unavailableResult(message, RemotelyServerApi.ReSyncReadinessReason.PROTOCOL_INCOMPATIBLE,
                    ReSyncProvisioningService.StartupStatus.SECURE_CONNECTION_REPAIR, fence);
            }
            if (readiness == ReSyncFlowClient.ReadinessState.WAITING_FOR_REGISTRY
                    || readiness == ReSyncFlowClient.ReadinessState.CONNECTING) {
                return new ReSyncProvisioningService.StartupProbeResult(
                    ReSyncProvisioningService.StartupStatus.LOADING, false, false,
                    RemotelyServerApi.ReSyncReadinessReason.NONE, "");
            }
            ReSyncFlowClient failureClient = resolvedClient;
            if (failureClient == null) {
                return unavailableResult("ReSync Endpoint Unreachable. Check That The Server And ReSync Are Running",
                    RemotelyServerApi.ReSyncReadinessReason.UPSTREAM_UNREACHABLE,
                    ReSyncProvisioningService.StartupStatus.LOADING, fence);
            }
            RemotelyServerApi.ReSyncReadinessReason reasonCode = switch (failureClient.connectionFailure()) {
                case PROTOCOL_MISMATCH, RUNTIME_VERSION_MISMATCH, HANDSHAKE_REJECTED ->
                    RemotelyServerApi.ReSyncReadinessReason.PROTOCOL_INCOMPATIBLE;
                case ACCESS_DENIED -> RemotelyServerApi.ReSyncReadinessReason.CREDENTIAL_UNAVAILABLE;
                case ENDPOINT_UNREACHABLE, DISPLACED, NONE -> RemotelyServerApi.ReSyncReadinessReason.UPSTREAM_UNREACHABLE;
                case TLS_VALIDATION_FAILED -> RemotelyServerApi.ReSyncReadinessReason.INVALID_ENDPOINT;
            };
            if (failureClient.connectionFailure() == ReSyncFlowClient.ConnectionFailure.NONE) {
                return new ReSyncProvisioningService.StartupProbeResult(
                    ReSyncProvisioningService.StartupStatus.LOADING, false, false,
                    RemotelyServerApi.ReSyncReadinessReason.NONE, "");
            }
            String reason = failureClient.connectionFailure() == ReSyncFlowClient.ConnectionFailure.DISPLACED
                ? "This Server Is Connected In Another Remotely Window" : readinessMessage(reasonCode);
            setRelayReadiness(fence, serverId, reasonCode);
            return unavailableResult(reason, reasonCode, statusFor(reasonCode), fence);
        });
    }

    private boolean stopped(String state) {
        String value = state == null ? "" : state.trim();
        return value.equalsIgnoreCase("STOPPED") || value.equalsIgnoreCase("OFFLINE")
            || value.equalsIgnoreCase("SHUTDOWN");
    }

    private boolean hasReSyncConfig(ServerModels.ReSyncConfig config) {
        return config != null && config.port > 0;
    }

    private CapabilityBlock authoritativeCapabilityBlock(RemotelyServerApi.ServerCapabilities capabilities) {
        RemotelyServerApi.ReSyncAvailability reSync = capabilities == null ? null : capabilities.reSync();
        if (reSync == null) {
            return null;
        }
        RemotelyServerApi.ReSyncReadinessReason reasonCode = authoritativeReason(reSync.reasonCode())
            ? reSync.reasonCode() : null;
        RemotelyServerApi.ReSyncEndpointReadiness endpoint = reSync.endpoint();
        if (reasonCode == null && endpoint != null && authoritativeReason(endpoint.reasonCode())) {
            reasonCode = endpoint.reasonCode();
        }
        if (reasonCode == null) {
            return null;
        }
        String reason = reSync.reason();
        if (endpoint != null && endpoint.reasonCode() == reasonCode && !endpoint.reason().isBlank()) {
            reason = endpoint.reason();
        }
        if (reason == null || reason.isBlank()) {
            reason = readinessMessage(reasonCode);
        }
        return new CapabilityBlock(reasonCode, reason, statusFor(reasonCode));
    }

    private boolean authoritativeReason(RemotelyServerApi.ReSyncReadinessReason reasonCode) {
        return switch (reasonCode == null ? RemotelyServerApi.ReSyncReadinessReason.UNKNOWN : reasonCode) {
            case NOT_PROVISIONED, PROVISIONING_INCOMPLETE, CREDENTIAL_UNAVAILABLE,
                 INVALID_ENDPOINT, MISSING_TLS_PIN, PLAINTEXT_PUBLIC_ENDPOINT, RUNTIME_METADATA_STALE,
                 PROTOCOL_INCOMPATIBLE -> true;
            default -> false;
        };
    }

    private ReSyncProvisioningService.StartupStatus statusFor(RemotelyServerApi.ReSyncReadinessReason reasonCode) {
        return switch (reasonCode == null ? RemotelyServerApi.ReSyncReadinessReason.UNKNOWN : reasonCode) {
            case NOT_PROVISIONED -> ReSyncProvisioningService.StartupStatus.SETUP;
            case PROVISIONING_INCOMPLETE, CREDENTIAL_UNAVAILABLE -> ReSyncProvisioningService.StartupStatus.SECURE_CONNECTION_REPAIR;
            case INVALID_ENDPOINT, MISSING_TLS_PIN, PLAINTEXT_PUBLIC_ENDPOINT, RUNTIME_METADATA_STALE,
                 PROTOCOL_INCOMPATIBLE -> ReSyncProvisioningService.StartupStatus.SECURE_CONNECTION_REPAIR;
            default -> ReSyncProvisioningService.StartupStatus.LOADING;
        };
    }

    private String readinessMessage(RemotelyServerApi.ReSyncReadinessReason reasonCode) {
        return switch (reasonCode == null ? RemotelyServerApi.ReSyncReadinessReason.UNKNOWN : reasonCode) {
            case MISSING_TLS_PIN, PLAINTEXT_PUBLIC_ENDPOINT, RUNTIME_METADATA_STALE -> "ReSync TLS Setup Required";
            case PROTOCOL_INCOMPATIBLE -> "ReSync Runtime Must Be Updated";
            case UPSTREAM_UNREACHABLE -> "ReSync Endpoint Unreachable. Check That The Server And ReSync Are Running";
            case INVALID_ENDPOINT -> "ReSync Endpoint Is Invalid";
            case RUNTIME_VERSION_UNAVAILABLE -> "ReSync Version Is Unavailable";
            case NOT_PROVISIONED -> "ReSync Is Not Installed";
            case PROVISIONING_INCOMPLETE -> "ReSync Configuration Needs Repair";
            case CREDENTIAL_UNAVAILABLE -> "ReSync Credentials Are Unavailable";
            default -> "";
        };
    }

    private void selectReleaseChannel(String channel) {
        if (!channel.equals(releaseChannel)) {
            releaseGeneration = nextGeneration(releaseGeneration);
            releaseVersion = null;
            releaseRequest = null;
            releaseChannel = channel;
        }
    }

    private Async<String> latestVersion() {
        String channel = ReSyncProvisioningService.releaseChannel();
        selectReleaseChannel(channel);
        if (releaseVersion != null) return Async.completed(releaseVersion);
        if (releaseRequest != null) return releaseRequest;
        long generation = releaseGeneration;
        Async<String> pending = Async.pending();
        releaseRequest = pending;
        HttpRequest request = HttpRequest.newBuilder(URI.create(BrowserLaunchSession.apiBaseUrl() + LATEST_RELEASE_PATH + "&channel=" + channel))
                .timeout(Duration.ofSeconds(8)).GET().build();
        try {
            transport.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
                if (response == null || response.statusCode() < 200 || response.statusCode() >= 300
                        || response.body() == null || response.body().isBlank()) return "";
                return BrowserJson.string(BrowserJson.object(response.body()), "version").trim();
            }).whenComplete((version, failure) -> {
                boolean current = !invalidated && generation == releaseGeneration && channel.equals(releaseChannel)
                    && channel.equals(ReSyncProvisioningService.releaseChannel()) && releaseRequest == pending;
                String resolved = failure == null && version != null ? version : "";
                if (current) {
                    if (!resolved.isBlank()) releaseVersion = resolved;
                    releaseRequest = null;
                }
                pending.complete(current ? resolved : "");
            });
        } catch (RuntimeException failure) {
            if (releaseRequest == pending) releaseRequest = null;
            pending.complete("");
        }
        return pending;
    }

    private boolean newer(String latest, String installed) {
        return latest != null && !latest.isBlank() && installed != null && !installed.isBlank()
            && ReVersionUtils.isNewer(latest, installed);
    }

    private String errorMessage(Throwable error) {
        Throwable current = error;
        while (current != null && current.getCause() != null) current = current.getCause();
        String message = current == null ? null : current.getMessage();
        return message == null || message.isBlank() ? "ReSync Provisioning Failed" : message;
    }

    private record CapabilityBlock(RemotelyServerApi.ReSyncReadinessReason reasonCode, String reason,
                                   ReSyncProvisioningService.StartupStatus status) {
    }
}
