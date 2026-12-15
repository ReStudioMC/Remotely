package redxax.oxy.remotely.network;

import redxax.oxy.remotely.data.flow.ReSyncFrameTransport;

import redxax.oxy.remotely.util.AsyncTools;

import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.flow.ui.NetworkReSync;
import redxax.oxy.remotely.flow.ui.ReSyncProvisioningService;
import redxax.oxy.remotely.servers.JvmReProxyConnectorCapability;
import redxax.oxy.remotely.servers.ReProxyManager;
import restudio.rebase.reproxy.ReProxyModels.AddressSpec;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import redxax.oxy.remotely.network.config.NetworkConfigurationAdapter;
import redxax.oxy.remotely.network.config.NetworkConfigurationAdapters;
import redxax.oxy.remotely.network.config.DesktopStructuredDocumentParser;
import restudio.rebase.api.unified.InstanceApi;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.feature.PortForwardFeature;
import restudio.rebase.backend.impl.LocalBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.instance.LimboSoftware;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rebase.platform.jvm.JvmClock;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rescreen.platform.websocket.WebSocketTransport;

import restudio.resync.network.NetworkEvent;
import restudio.resync.network.NetworkNodeStatus;
import restudio.resync.network.NetworkSnapshotMetadata;
import restudio.resync.network.NetworkStateReconciliationRequest;
import restudio.resync.network.PlayerTransfer;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import restudio.rescreen.platform.Async;
import restudio.rescreen.debug.Profiler;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.desktop.StartupTiming;
import restudio.rescreen.util.WatchServiceManager;
import restudio.rebase.platform.jvm.JvmAsyncBridge;


import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public final class DesktopNetworkManager implements NetworkManager<Instance, PortReservation> {
    static {
        NetworkHostScope.installResolver(DesktopNetworkHostScope::describe);
    }

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private final NetworkRepository repository;
    private final NetworkSecretStore secretStore;
    private final NetworkRuntimeMonitor runtimeMonitor;
    private final TaskScheduler runtimeScheduler;
    private final boolean ownsRuntimeScheduler;
    private final NetworkIncidentManager incidentManager;
    private final NetworkPortAllocator portAllocator;
    private final NetworkProviderAllocationService providerAllocationService;
    private final NetworkDiscoveryService discoveryService;
    private final NetworkDesiredStatePlanner desiredStatePlanner;
    private final NetworkDetachPlanner detachPlanner;
    private final NetworkAdoptionService adoptionService;
    private final NetworkConfigurationTransaction configurationTransaction;
    private final NetworkJobOwnership ownership;
    private final NetworkJobManager jobManager;
    private final NetworkLifecycleJobManager lifecycleJobManager;
    private final NetworkPreflightManager preflightManager;
    private final Map<String, NetworkDefinition> networks = new LinkedHashMap<>();
    private final Set<String> mutationLocks = new LinkedHashSet<>();
    private final Object mutationGuard = new Object();
    private final Set<Path> catalogChanges = new LinkedHashSet<>();
    private volatile Runnable stopCatalogWatch = () -> {};
    private volatile Runnable stopJobWatch = () -> {};
    private volatile boolean catalogLoaded;
    private boolean refreshScheduled;
    private boolean notifyingViews;
    private final List<Consumer<List<NetworkDefinition>>> listeners = BrowserSafeState.list();
    private volatile NetworkCatalog networkCatalog = NetworkCatalog.empty();
    private volatile Map<String, Instance> runtimeInstances = Map.of();
    private final Object runtimeEndpointLock = new Object();
    private volatile Map<String, RuntimeEndpoint> runtimeEndpoints = Map.of();
    private long endpointGeneration;
    private long metadataEpoch;
    private volatile boolean closed;
    private volatile boolean selectingSavedRecovery;
    private final Set<String> recoveringSavedNetworks = ConcurrentHashMap.newKeySet();
    private final Set<String> releasedNetworks = ConcurrentHashMap.newKeySet();
    private volatile Collection<Instance> recoveryInstances;

    private record RuntimeEndpoint(Instance instance, BackendConfig config, String path, String type, Map<String, String> credentials, long revision, String stamp) {
    }

    private record RecoveryInventory(Map<String, Instance> available, Map<String, List<Instance>> ambiguous) {
        static RecoveryInventory from(Collection<Instance> instances) {
            Map<String, Instance> available = new LinkedHashMap<>();
            Map<String, List<Instance>> ambiguous = new LinkedHashMap<>();
            InstanceManager.instancesById(instances == null ? List.of() : instances).forEach((id, matches) -> {
                if (matches.size() == 1) available.put(id, matches.getFirst());
                else ambiguous.put(id, matches);
            });
            return new RecoveryInventory(Collections.unmodifiableMap(available), Collections.unmodifiableMap(ambiguous));
        }

        void requireUnambiguous(String networkId, Collection<String> memberIds) {
            if (ambiguous.isEmpty()) return;
            List<String> conflicts = memberIds.stream().filter(ambiguous::containsKey).toList();
            if (!conflicts.isEmpty()) throw new IllegalStateException("Duplicate Network Server Identity In " + networkId + ": " + conflicts);
        }
    }

    private volatile String loadError = "";

    public DesktopNetworkManager(Path applicationDirectory) {
        this(applicationDirectory, JvmWebSocketTransport.deferred(), new JvmTaskScheduler(), new JvmClock(), true, false);
    }

    public DesktopNetworkManager(Path applicationDirectory, TaskScheduler scheduler) {
        this(applicationDirectory, scheduler, false);
    }

    public DesktopNetworkManager(Path applicationDirectory, TaskScheduler scheduler, boolean lazyHistory) {
        this(applicationDirectory, JvmWebSocketTransport.deferred(), scheduler, new JvmClock(), false, lazyHistory);
    }

    public DesktopNetworkManager(Path applicationDirectory, WebSocketTransport webSocketTransport) {
        this(applicationDirectory, webSocketTransport, new JvmTaskScheduler(), new JvmClock(), true, false);
    }

    public DesktopNetworkManager(Path applicationDirectory, WebSocketTransport webSocketTransport,
                          TaskScheduler scheduler, Clock clock) {
        this(applicationDirectory, webSocketTransport, scheduler, clock, false, false);
    }

    private DesktopNetworkManager(Path applicationDirectory, WebSocketTransport webSocketTransport,
                           TaskScheduler scheduler, Clock clock, boolean ownsRuntimeScheduler, boolean lazyHistory) {
        Path dataDirectory = DesktopRemotelyPaths.dataDir(applicationDirectory);
        this.repository = new NetworkRepository(dataDirectory);
        this.secretStore = new NetworkSecretStore();
        this.runtimeScheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.ownsRuntimeScheduler = ownsRuntimeScheduler;
        this.runtimeMonitor = new NetworkRuntimeMonitor(new NetworkRuntimeMonitor.Access() {
            @Override
            public String credential(String networkId, String nodeId) {
                return secretStore.resolveRuntimeCredential(networkId, nodeId);
            }

            @Override
            public void saveCredential(String networkId, String nodeId, String credential) {
                secretStore.saveRuntimeCredential(networkId, nodeId, credential);
            }

            @Override
            public boolean saveCredential(String networkId, String nodeId, String credential, String expectedStamp) {
                synchronized (runtimeEndpointLock) {
                    if (!Objects.equals(runtimeEndpointStamp(networkId), expectedStamp)) return false;
                    secretStore.saveRuntimeCredential(networkId, nodeId, credential);
                    return true;
                }
            }

            @Override
            public String enrollmentToken(String networkId, String nodeId) {
                return secretStore.getOrCreateEnrollmentToken(networkId, nodeId);
            }

            @Override
            public String endpointStamp(String networkId) {
                return runtimeEndpointStamp(networkId);
            }

            @Override
            public void routesStale(String networkId) {
                catalogChanged(repository.getDirectory().resolve(networkId + ".json"));
            }

            @Override
            public Async<NetworkRuntimeMonitor.Endpoint> open(String networkId, NetworkRuntimePolicy policy) {
                return AsyncTools.supply(runtimeScheduler, () -> openRuntimeEndpoint(networkId, policy));
            }
        }, webSocketTransport, runtimeScheduler, clock);
        this.incidentManager = new NetworkIncidentManager(dataDirectory);
        this.runtimeMonitor.addListener(this::observeRuntimeIncidents);
        this.runtimeMonitor.addEventListener(this::observeRuntimeEvent);
        this.portAllocator = new NetworkPortAllocator();
        this.providerAllocationService = new NetworkProviderAllocationService();
        this.discoveryService = new NetworkDiscoveryService(portAllocator);
        this.desiredStatePlanner = new NetworkDesiredStatePlanner();
        this.detachPlanner = new NetworkDetachPlanner();
        this.adoptionService = new NetworkAdoptionService();
        this.configurationTransaction = new NetworkConfigurationTransaction();
        this.ownership = new NetworkJobOwnership(dataDirectory);
        this.jobManager = new NetworkJobManager(dataDirectory, configurationTransaction, true, ownership);
        this.lifecycleJobManager = new NetworkLifecycleJobManager(dataDirectory, runtimeMonitor, true, ownership);
        this.preflightManager = new NetworkPreflightManager(dataDirectory, new NetworkPreflightService(discoveryService, desiredStatePlanner, secretStore, configurationTransaction, runtimeMonitor), lazyHistory);
        if (lazyHistory) {
            runtimeScheduler.execute(this::initializeBackgroundCatalog);
        } else {
            stopCatalogWatch = watchCatalog();
            reload();
            stopJobWatch = ownership.watch(runtimeScheduler, jobManager, lifecycleJobManager, this::notifyNetworkViews, id -> {
                releasedNetworks.add(id);
                recoverReleasedNetworks();
            });
            jobManager.reload();
            lifecycleJobManager.reload();
        }
    }

    private void initializeBackgroundCatalog() {
        if (closed) return;
        Runnable catalogWatch = watchCatalog();
        Runnable jobWatch = ownership.watch(runtimeScheduler, jobManager, lifecycleJobManager, this::notifyNetworkViews, id -> {
            releasedNetworks.add(id);
            recoverReleasedNetworks();
        });
        boolean alreadyClosed;
        synchronized (this) {
            alreadyClosed = closed;
            if (!alreadyClosed) {
                stopCatalogWatch = catalogWatch;
                stopJobWatch = jobWatch;
            }
        }
        if (alreadyClosed) {
            catalogWatch.run();
            jobWatch.run();
            return;
        }
        ensureCatalogLoaded();
    }

    private synchronized void ensureCatalogLoaded() {
        if (closed || catalogLoaded) return;
        reload(Set.of());
    }

    private synchronized void refreshRuntime(Collection<NetworkDefinition> definitions, Collection<Instance> instances) {
        refreshRuntime(definitions, Collections.unmodifiableMap(indexInstances(instances)));
    }

    private synchronized void refreshRuntime(Collection<NetworkDefinition> definitions, Map<String, Instance> indexed) {
        Map<String, RuntimeEndpoint> admitted = new LinkedHashMap<>();
        Map<String, RuntimeEndpoint> previous = runtimeEndpoints;
        for (NetworkDefinition network : definitions) {
            NetworkMember proxy = network.proxyMember();
            Instance instance = proxy == null ? null : indexed.get(proxy.instanceId());
            BackendConfig config = instance == null ? null : instance.getBackendConfig();
            String path = instance == null ? "" : instance.getPath();
            String type = config == null ? "" : config.type;
            Map<String, String> credentials = config == null || config.credentials == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(config.credentials));
            RuntimeEndpoint current = previous.get(network.networkId());
            if (current == null || current.instance() != instance || current.config() != config || !Objects.equals(current.path(), path)
                    || !Objects.equals(current.type(), type) || !current.credentials().equals(credentials) || current.revision() != network.revision()) {
                current = new RuntimeEndpoint(instance, config, path, type, credentials, network.revision(), Long.toString(++endpointGeneration));
            }
            admitted.put(network.networkId(), current);
        }
        Map<String, RuntimeEndpoint> prepared = Map.copyOf(admitted);
        synchronized (runtimeEndpointLock) {
            runtimeEndpoints = prepared;
            runtimeInstances = indexed;
        }
        runtimeMonitor.refresh(definitions);
    }

    private String runtimeEndpointStamp(String networkId) {
        RuntimeEndpoint endpoint = runtimeEndpoints.get(networkId);
        return endpoint == null ? "" : endpoint.stamp();
    }

    private NetworkRuntimeMonitor.Endpoint openRuntimeEndpoint(String networkId, NetworkRuntimePolicy policy) {
        RuntimeEndpoint endpoint = runtimeEndpoints.get(networkId);
        Instance instance = endpoint == null ? null : endpoint.instance();
        if (instance == null) throw new IllegalStateException("Proxy Instance Is Unavailable");
        BackendConfig config = instance.getBackendConfig();
        Map<String, String> credentials = config == null || config.credentials == null ? Map.of() : config.credentials;
        if (config != endpoint.config() || !Objects.equals(instance.getPath(), endpoint.path())
                || !Objects.equals(config == null ? "" : config.type, endpoint.type()) || !endpoint.credentials().equals(credentials)) {
            throw new IllegalStateException("Proxy Connection Settings Changed. Save The Server Settings And Retry");
        }
        if (policy.security() != NetworkTransportSecurity.LOOPBACK) return new NetworkRuntimeMonitor.Endpoint(policy.hubUrl(), null);
        ServerBackend backend = instance.getBackend();
        if (backend == null) throw new IllegalStateException("Proxy Connection Is Unavailable");
        PortForwardFeature feature = backend.getFeature(PortForwardFeature.class).orElse(null);
        if (feature == null) {
            if (backend instanceof LocalBackend) return new NetworkRuntimeMonitor.Endpoint(policy.hubUrl(), null);
            throw new IllegalStateException("Proxy Runtime Tunnel Is Unavailable");
        }
        PortForwardFeature.Forward forward;
        try {
            forward = feature.open(policy.hubAddress(), policy.hubPort());
        } catch (IOException failure) {
            throw new IllegalStateException("Proxy Runtime Tunnel Could Not Open", failure);
        }
        Runnable close = () -> {
            try {
                forward.close();
            } catch (IOException ignored) {
            }
        };
        try {
            return new NetworkRuntimeMonitor.Endpoint("ws://127.0.0.1:" + forward.localPort(), close);
        } catch (RuntimeException failure) {
            close.run();
            throw failure;
        }
    }

    private Runnable watchCatalog() {
        try {
            Path directory = Files.createDirectories(repository.getDirectory());
            return WatchServiceManager.getInstance().observeExisting(directory, event -> {
                if (closed || event.kind() != StandardWatchEventKinds.OVERFLOW && !event.path().getFileName().toString().endsWith(".json")) return;
                catalogChanged(event.path());
            });
        } catch (IOException | RuntimeException failure) {
            ReLog.logger(LogTypes.NETWORK).component(DesktopNetworkManager.class).warn("Could Not Watch Saved Networks", failure);
            return () -> {};
        }
    }

    private void catalogChanged(Path path) {
        synchronized (mutationGuard) {
            catalogChanges.add(path);
        }
        scheduleCatalogRefresh();
    }

    private void scheduleCatalogRefresh() {
        synchronized (mutationGuard) {
            if (closed || refreshScheduled || catalogChanges.isEmpty() || !mutationLocks.isEmpty()) return;
            refreshScheduled = true;
        }
        try {
            runtimeScheduler.schedule(this::refreshCatalog, Duration.ofMillis(120));
        } catch (RuntimeException failure) {
            synchronized (mutationGuard) {
                refreshScheduled = false;
            }
            if (!closed) ReLog.logger(LogTypes.NETWORK).component(DesktopNetworkManager.class).warn("Could Not Refresh Saved Networks", failure);
        }
    }

    private synchronized void refreshCatalog() {
        Set<Path> changes;
        synchronized (mutationGuard) {
            refreshScheduled = false;
            if (closed || !mutationLocks.isEmpty()) return;
            changes = Set.copyOf(catalogChanges);
            catalogChanges.clear();
        }
        reload(changes);
        recoverReleasedNetworks();
    }

    public synchronized void reload() {
        reload(Set.of());
    }

    private void reload(Set<Path> changes) {
        if (closed) return;
        catalogLoaded = true;
        String previousError = loadError;
        try {
            boolean incremental = !changes.isEmpty() && previousError.isBlank() && !changes.contains(repository.getDirectory());
            NetworkRepository.Catalog loaded = repository.loadCatalog(incremental ? networks : Map.of(), changes);
            if (!changes.isEmpty() && previousError.isBlank() && loaded.failure() == null && loaded.networks().size() == networks.size()
                    && loaded.networks().stream().allMatch(network -> network.equals(networks.get(network.networkId())))) return;
            if (loaded.failure() == null) networks.clear();
            loaded.networks().forEach(network -> networks.put(network.networkId(), network));
            loadError = loaded.failure() == null ? "" : loaded.failure().getMessage();
        } catch (NetworkPersistenceException | IllegalArgumentException exception) {
            loadError = exception.getMessage() == null ? "Failed to load networks" : exception.getMessage();
        }
        metadataEpoch++;
        notifyListeners();
    }

    public synchronized Async<Void> retryLoad(Collection<Instance> instances) {
        if (loadError.isBlank()) return Async.completed(null);
        if (selectingSavedRecovery) return Async.failed(new IllegalStateException("Network Recovery Is Already In Progress"));
        reserveSavedRecovery();
        return AsyncTools.supply(runtimeScheduler, () -> recoverCompletedJobs(instances)).thenCompose(recovery -> recovery)
                .thenCompose(unused -> recoverReleasedBindings(instances)).whenComplete((unused, failure) -> {
                    selectingSavedRecovery = false;
                    reconcileInstanceBindings(instances);
                });
    }

    public List<NetworkDefinition> getNetworks() {
        return networkCatalog.networks();
    }

    public Optional<NetworkDefinition> getNetwork(String networkId) {
        return Optional.ofNullable(networkCatalog.byId().get(networkId));
    }

    public Optional<NetworkDefinition> getNetworkForInstance(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(networkCatalog.byInstanceId().get(instanceId));
    }

    public synchronized Optional<NetworkJob> getRecoverableCreationJob(String instanceId) {
        if (instanceId == null || instanceId.isBlank()) {
            return Optional.empty();
        }
        return jobManager.getJobs().stream().filter(job -> job.type() == NetworkJobType.QUICK_CREATE && job.canResume()).filter(job -> {
            try {
                return creationCandidateFromContext(job.context()).members().stream().anyMatch(member -> member.instanceId().equals(instanceId));
            } catch (RuntimeException exception) {
                return false;
            }
        }).findFirst();
    }

    public synchronized void requireCreationRemovalSafe(String instanceId) {
        for (NetworkJob job : jobManager.getJobs()) {
            if (job.type() != NetworkJobType.QUICK_CREATE || job.status() == NetworkJobStatus.ROLLED_BACK) continue;
            NetworkDefinition candidate = creationCandidateFromContext(job.context());
            if (candidate.members().stream().noneMatch(member -> member.instanceId().equals(instanceId))) continue;
            if (job.status() == NetworkJobStatus.BLOCKED && job.documents().isEmpty()) continue;
            throw new IllegalStateException("Network Recovery Is Required Before Removing This Server");
        }
    }

    public synchronized NetworkDefinition save(NetworkDefinition network) {
        ensureCatalogLoaded();
        String id = network.networkId();
        try (NetworkJobOwnership.Lease lease = ownership.tryAcquire(id)) {
            if (lease == null) throw new IllegalStateException("Network Has An Active Operation");
            refreshOwned(id, networks.get(id));
            return saveInternal(network, false);
        }
    }

    private NetworkDefinition saveInternal(NetworkDefinition network, boolean allowLocked) {
        Objects.requireNonNull(network, "Network is required");
        requireCatalog();
        if (!allowLocked) requireSavedRecovery(network.networkId());
        if (jobManager.getJobs(network.networkId()).stream().anyMatch(job -> enrollmentRenewal(job)
                && "true".equals(job.context().get("enrollmentMetadataPending")))) {
            throw new IllegalStateException("Complete Server Enrollment Recovery Before Changing This Network");
        }
        synchronized (mutationGuard) {
            if (!allowLocked && mutationLocks.contains(network.networkId())) {
                throw new IllegalStateException("Network has an active operation");
            }
        }
        NetworkValidator.requireValid(network);
        validateGlobalMembership(List.of(network), network.networkId());
        NetworkDefinition existing = networks.get(network.networkId());
        if (existing == null && network.revision() > 1) {
            throw new IllegalStateException("Network No Longer Exists");
        }
        if (existing != null && network.revision() < existing.revision()) {
            throw new IllegalArgumentException("Network revision cannot move backwards");
        }
        if (existing != null && network.revision() == existing.revision() && !network.equals(existing)) {
            throw new IllegalArgumentException("Changed network content requires a new revision");
        }
        repository.save(network, existing);
        networks.put(network.networkId(), network);
        notifyListeners();
        return network;
    }

    public synchronized Async<NetworkAdoptionReport> scanForAdoption(Instance proxy, Collection<Instance> instances) {
        return adoptionService.scan(proxy, instances, getNetworks());
    }

    public synchronized Async<NetworkAdoptionReport> scanLegacyMigration(Instance proxy, Collection<Instance> instances) {
        return adoptionService.scanLegacyMigration(proxy, instances, getNetworks());
    }

    public synchronized Async<NetworkCreationPreparedPlan> prepareCreation(NetworkCreationRequest request, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        Objects.requireNonNull(request, "Network creation request is required");
        List<Instance> snapshot = instances == null ? List.of() : instances.stream().filter(Objects::nonNull).toList();
        Set<String> selectedIds = new LinkedHashSet<>();
        selectedIds.add(request.proxyInstanceId());
        request.backends().stream().filter(member -> member.management() == NetworkMemberManagement.MANAGED).map(NetworkCreationMember::instanceId).forEach(selectedIds::add);
        List<PortReservation> reservations = externalReservations == null ? List.of() : List.copyOf(externalReservations);
        return resolveProviderAllocations(instancesForIds(snapshot, selectedIds)).thenCompose(allocations -> prepareCreationResolved(request, snapshot, reservations, allocations));
    }

    private Async<NetworkCreationPreparedPlan> prepareCreationResolved(NetworkCreationRequest request, Collection<Instance> instances,
                                                                        List<PortReservation> externalReservations, Map<String, NetworkProviderAllocation> providerAllocations) {
        NetworkSecretStore.Secret secret = secretStore.createForwardingSecret();
        Map<String, Instance> indexed = indexInstances(instances);
        return NetworkPortChecks.allocate(externalReservations,
                reservations -> buildCreationCandidate(request, instances, reservations, secret.reference(), providerAllocations),
                candidate -> NetworkPortChecks.endpoints(candidate, indexed))
                .thenCompose(candidate -> prepareCreationCandidate(candidate, instances, externalReservations))
                .whenComplete((prepared, failure) -> {
                    if (failure != null) secretStore.deleteForwardingSecret(secret.reference());
                });
    }

    private synchronized Async<NetworkCreationPreparedPlan> prepareCreationCandidate(NetworkDefinition candidate, Collection<Instance> instances,
                                                                                      Collection<PortReservation> externalReservations) {
        try {
            NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(candidate, instances, externalReservations)), secretStore);
            if (!plan.canApply()) {
                secretStore.deleteEnrollmentTokens(candidate);
                return Async.failed(new IllegalStateException(plan.issues().stream().filter(NetworkValidationIssue::blocksPersistence).map(NetworkValidationIssue::message).findFirst().orElse("Network creation is blocked")));
            }
            return configurationTransaction.prepare(plan, instances).handle((prepared, throwable) -> {
                if (throwable != null) {
                    secretStore.deleteEnrollmentTokens(candidate);
                    throw new IllegalStateException(throwable);
                }
                return new NetworkCreationPreparedPlan(candidate, prepared);
            });
        } catch (RuntimeException exception) {
            secretStore.deleteEnrollmentTokens(candidate);
            return Async.failed(exception);
        }
    }

    public synchronized void discardPreparedCreation(NetworkCreationPreparedPlan creationPrepared) {
        if (creationPrepared == null || networks.containsKey(creationPrepared.candidate().networkId())) {
            return;
        }
        boolean jobOwnsSecret = jobManager.getJobs(creationPrepared.candidate().networkId()).stream().anyMatch(job -> job.context().getOrDefault("secretReference", "").equals(creationPrepared.candidate().forwarding().secretReference()));
        if (!jobOwnsSecret) {
            secretStore.deleteForwardingSecret(creationPrepared.candidate().forwarding().secretReference());
            secretStore.deleteEnrollmentTokens(creationPrepared.candidate());
        }
    }

    public synchronized Async<NetworkJob> runPreparedCreation(NetworkCreationPreparedPlan creationPrepared, Collection<Instance> instances, String initiator) {
        return runPreparedCreation(creationPrepared, instances, initiator, null, "", null, () -> true);
    }

    public synchronized Async<NetworkJob> runPreparedCreation(NetworkCreationPreparedPlan creationPrepared, Collection<Instance> instances, String initiator,
                                                              AddressSpec address, String account, String requestId, BooleanSupplier admitted) {
        Objects.requireNonNull(creationPrepared, "Prepared network creation is required");
        List<Instance> snapshot = instances == null ? List.of() : instances.stream().filter(Objects::nonNull).toList();
        ReProxyManager.CreationIntent intent;
        try {
            NetworkDefinition candidate = creationPrepared.candidate();
            Instance proxy = indexInstances(snapshot).get(candidate.proxyInstanceId());
            int port = candidate.members().stream().filter(NetworkMember::isProxy).findFirst().orElseThrow().port();
            intent = address == null ? null : ReProxyManager.CreationIntent.create(account,
                    JvmReProxyConnectorCapability.server(proxy), port, address, requestId);
            if (intent != null && (ReProxyManager.pendingCreation(JvmReProxyConnectorCapability.server(proxy)) || !admitted.getAsBoolean())) {
                return Async.failed(new IllegalStateException("Resume The Proxy's Saved Address Before Creating A Network"));
            }
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
        Set<String> selectedIds = creationPrepared.candidate().members().stream().filter(NetworkMember::isManaged).map(NetworkMember::instanceId).collect(Collectors.toCollection(LinkedHashSet::new));
        return resolveProviderAllocations(instancesForIds(snapshot, selectedIds)).thenCompose(allocations ->
                runPreparedCreationResolved(creationPrepared, snapshot, initiator, allocations, intent, admitted));
    }

    private synchronized Async<NetworkJob> runPreparedCreationResolved(NetworkCreationPreparedPlan creationPrepared, Collection<Instance> instances, String initiator,
                                                                       Map<String, NetworkProviderAllocation> providerAllocations,
                                                                       ReProxyManager.CreationIntent address, BooleanSupplier admitted) {
        NetworkDefinition candidate = creationPrepared.candidate();
        if (address != null && !admitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
        if (networks.containsKey(candidate.networkId())) {
            return Async.failed(new IllegalStateException("Network already exists"));
        }
        validateProviderAllocations(candidate, instances, providerAllocations);
        validateGlobalMembership(List.of(candidate), candidate.networkId());
        return withMutationLock(candidate.networkId(), () -> NetworkPortChecks.requireAvailable(candidate, indexInstances(instances), false)
                .thenCompose(unused -> {
                    synchronized (this) {
                        if (closed || !admitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
                        if (networks.containsKey(candidate.networkId())) return Async.failed(new IllegalStateException("Network Already Exists"));
                        validateGlobalMembership(List.of(candidate), candidate.networkId());
                        Map<String, String> context = new LinkedHashMap<>(Map.of(
                                "network", GSON.toJson(candidate), "secretReference", candidate.forwarding().secretReference(),
                                "creationMetadataPending", "true", "bindings", GSON.toJson(captureCreationBindings(candidate, instances))
                        ));
                        if (address != null) context.put("reproxyCreation", GSON.toJson(address));
                        return jobManager.executePrepared(candidate, creationPrepared.prepared(), instances, NetworkJobType.QUICK_CREATE, initiator, context);
                    }
                }).thenCompose(job -> {
            if (job.status() != NetworkJobStatus.SUCCEEDED && !(job.status() == NetworkJobStatus.RUNNING
                    && "true".equals(job.context().get("creationConfigurationApplied")))) {
                return Async.completed(job);
            }
            return finishCreation(job, instances, address == null ? null : admitted);
        }));
    }

    public synchronized Async<NetworkSecretRotationPreparedPlan> prepareSecretRotation(NetworkDefinition network, Collection<Instance> instances) {
        Objects.requireNonNull(network, "Network is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before secret rotation review started"));
        }
        if (current.forwarding().mode() != ForwardingMode.MODERN && current.forwarding().mode() != ForwardingMode.NONE) {
            return Async.failed(new IllegalStateException("Connection Key Changes Require Modern Or Disabled Forwarding"));
        }
        if (current.members().stream().anyMatch(member -> !member.isManaged())) {
            return Async.failed(new IllegalStateException("Detach Or Import External Backends Before Changing The Connection Key"));
        }
        try {
            requireManagedServersStopped(current, instances, "Stop Every Managed Network Server Before Rotating The Secret");
        } catch (RuntimeException exception) {
            return Async.failed(exception);
        }
        NetworkSecretStore.Secret secret = secretStore.createForwardingSecret();
        try {
            NetworkForwardingPolicy forwarding = new NetworkForwardingPolicy(ForwardingMode.MODERN, current.forwarding().proxyOnlineMode(), secret.reference(), current.forwarding().firewallVerified());
            NetworkDefinition candidate = current.withForwarding(forwarding);
            NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(candidate, instances, List.of())), secretStore);
            if (!plan.canApply()) {
                secretStore.deleteForwardingSecret(secret.reference());
                return Async.failed(new IllegalStateException(plan.issues().stream().filter(NetworkValidationIssue::blocksPersistence).map(NetworkValidationIssue::message).findFirst().orElse("Forwarding secret rotation is blocked")));
            }
            return configurationTransaction.prepare(plan, instances).handle((prepared, throwable) -> {
                if (throwable != null) {
                    secretStore.deleteForwardingSecret(secret.reference());
                    throw new IllegalStateException(throwable);
                }
                return new NetworkSecretRotationPreparedPlan(current, candidate, prepared);
            });
        } catch (RuntimeException exception) {
            secretStore.deleteForwardingSecret(secret.reference());
            return Async.failed(exception);
        }
    }

    public synchronized void discardPreparedSecretRotation(NetworkSecretRotationPreparedPlan rotationPrepared) {
        if (rotationPrepared == null) {
            return;
        }
        NetworkDefinition current = networks.get(rotationPrepared.baseNetwork().networkId());
        if (current != null && current.revision() == rotationPrepared.candidate().revision() && current.forwarding().secretReference().equals(rotationPrepared.candidate().forwarding().secretReference())) {
            return;
        }
        boolean jobOwnsSecret = jobManager.getJobs(rotationPrepared.baseNetwork().networkId()).stream().filter(job -> job.type() == NetworkJobType.ROTATE_SECRET).anyMatch(job -> job.context().getOrDefault("newSecretReference", "").equals(rotationPrepared.candidate().forwarding().secretReference()));
        if (!jobOwnsSecret) {
            secretStore.deleteForwardingSecret(rotationPrepared.candidate().forwarding().secretReference());
        }
    }

    public synchronized Async<NetworkJob> runPreparedSecretRotation(NetworkSecretRotationPreparedPlan rotationPrepared, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(rotationPrepared, "Prepared secret rotation is required");
        NetworkDefinition current = networks.get(rotationPrepared.baseNetwork().networkId());
        if (current == null || current.revision() != rotationPrepared.baseNetwork().revision()) {
            return Async.failed(new IllegalStateException("Network changed after secret rotation review"));
        }
        NetworkDefinition candidate = rotationPrepared.candidate();
        if (!candidate.networkId().equals(current.networkId()) || candidate.revision() != current.revision() + 1 || candidate.forwarding().secretReference().equals(current.forwarding().secretReference())) {
            return Async.failed(new IllegalStateException("Prepared secret rotation is invalid"));
        }
        try {
            requireManagedServersStopped(current, instances, "Stop Every Managed Network Server Before Rotating The Secret");
        } catch (RuntimeException exception) {
            return Async.failed(exception);
        }
        Map<String, String> context = Map.of(
            "network", GSON.toJson(candidate),
            "oldSecretReference", current.forwarding().secretReference(),
            "newSecretReference", candidate.forwarding().secretReference()
        );
        return withMutationLock(current.networkId(), () -> jobManager.executePrepared(candidate, rotationPrepared.prepared(), instances, NetworkJobType.ROTATE_SECRET, initiator, context).thenCompose(job -> {
            if (job.status() == NetworkJobStatus.ROLLED_BACK) {
                deleteUnusedSecret(candidate.forwarding().secretReference());
                return Async.completed(job);
            }
            if (job.status() != NetworkJobStatus.SUCCEEDED) {
                return Async.completed(job);
            }
            return finalizeSecretRotation(job, instances).thenApply(unused -> job);
        }));
    }

    public synchronized NetworkAdoptionReport resolveAdoptionRoute(NetworkAdoptionReport report, String routeName, Instance instance, Collection<Instance> instances) {
        return adoptionService.resolveRoute(report, routeName, instance, instances, getNetworks());
    }

    public synchronized NetworkAdoptionReport resolveExternalAdoptionRoute(NetworkAdoptionReport report, String routeName) {
        return adoptionService.resolveExternalRoute(report, routeName);
    }

    public synchronized Async<NetworkDefinition> adoptNetwork(String name, NetworkAdoptionReport report, Collection<Instance> instances) {
        Objects.requireNonNull(report, "Adoption report is required");
        if (!report.canAdopt()) {
            return Async.failed(new IllegalStateException(report.issues().stream().filter(NetworkValidationIssue::blocksPersistence).map(NetworkValidationIssue::message).findFirst().orElse("Resolve adoption findings first")));
        }
        List<Instance> snapshot = instances == null ? List.of() : instances.stream().filter(Objects::nonNull).toList();
        Map<String, Instance> instancesById = indexInstances(snapshot);
        Instance proxy = instancesById.get(report.proxyInstanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Velocity proxy is unavailable"));
        }
        Set<String> selectedIds = new LinkedHashSet<>();
        selectedIds.add(proxy.getInstanceId());
        report.routes().stream().filter(route -> route.management() == NetworkMemberManagement.MANAGED).map(NetworkAdoptionRoute::instanceId).forEach(selectedIds::add);
        return resolveProviderAllocations(instancesForIds(snapshot, selectedIds)).thenCompose(allocations -> adoptNetworkResolved(name, report, instancesById, allocations));
    }

    private synchronized Async<NetworkDefinition> adoptNetworkResolved(String name, NetworkAdoptionReport report, Map<String, Instance> instancesById, Map<String, NetworkProviderAllocation> providerAllocations) {
        Instance proxy = instancesById.get(report.proxyInstanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Velocity proxy is unavailable"));
        }
        if (getNetworkForInstance(proxy.getInstanceId()).isPresent()) {
            return Async.failed(new IllegalStateException("Velocity proxy already belongs to a network"));
        }
        return adoptionService.readForwardingSecret(proxy, report).thenCompose(secret -> {
            NetworkSecretStore.Secret importedSecret = secret.isBlank() ? null : secretStore.importForwardingSecret(secret);
            try {
                NetworkDefinition network;
                synchronized (this) {
                    if (getNetworkForInstance(proxy.getInstanceId()).isPresent()) {
                        throw new IllegalStateException("Velocity proxy already belongs to a network");
                    }
                    network = buildAdoptedNetwork(name, report, instancesById, importedSecret == null ? "" : importedSecret.reference(), providerAllocations);
                }
                AtomicBoolean committed = new AtomicBoolean();
                return withMutationLock(network.networkId(), () -> {
                    synchronized (this) {
                        saveInternal(network, true);
                        committed.set(true);
                    }
                    List<InstanceBinding> previousBindings = network.members().stream().map(NetworkMember::instanceId).map(instancesById::get).filter(Objects::nonNull)
                            .map(instance -> new InstanceBinding(instance, instance.getNetworkId(), instance.getNetworkNodeId(), instance.getNetworkRevision())).toList();
                    List<Async<Void>> updates = new ArrayList<>();
                    for (NetworkMember member : network.members()) {
                        Instance instance = instancesById.get(member.instanceId());
                        if (instance == null) continue;
                        instance.bindNetwork(network.networkId(), member.nodeId(), network.revision());
                        updates.add(save(instance));
                    }
                    return awaitBindings(updates).thenApply(unused -> network)
                            .exceptionallyCompose(throwable -> rollbackAdoption(network, previousBindings, importedSecret, throwable));
                }).whenComplete((result, failure) -> {
                    if (failure != null && !committed.get() && importedSecret != null) secretStore.deleteForwardingSecret(importedSecret.reference());
                });
            } catch (RuntimeException exception) {
                if (importedSecret != null) {
                    secretStore.deleteForwardingSecret(importedSecret.reference());
                }
                return Async.failed(exception);
            }
        });
    }

    Async<NetworkDefinition> rollbackAdoption(NetworkDefinition network, List<InstanceBinding> bindings, NetworkSecretStore.Secret importedSecret, Throwable failure) {
        Throwable cause = unwrapCompletion(failure);
        List<Async<Void>> metadataRollbacks = new ArrayList<>();
        try {
            synchronized (this) {
                repository.delete(network);
                incidentManager.delete(network.networkId());
                networks.remove(network.networkId());
                notifyListeners();
            }
            for (InstanceBinding binding : bindings) {
                binding.restore();
                metadataRollbacks.add(save(binding.instance()));
            }
        } catch (RuntimeException rollbackFailure) {
            cause.addSuppressed(unwrapCompletion(rollbackFailure));
            return Async.failed(cause);
        }
        return awaitBindings(metadataRollbacks).handle((unused, rollbackFailure) -> {
            if (rollbackFailure != null) {
                cause.addSuppressed(unwrapCompletion(rollbackFailure));
            } else if (importedSecret != null) {
                try {
                    secretStore.deleteForwardingSecret(importedSecret.reference());
                } catch (RuntimeException secretFailure) {
                    cause.addSuppressed(unwrapCompletion(secretFailure));
                }
            }
            throw new IllegalStateException(cause);
        });
    }

    private Throwable unwrapCompletion(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    public synchronized Async<NetworkDefinition> attach(NetworkDefinition network, Instance instance, String routeName, NetworkMemberRole role, String hostScope, String address, int port, int capacity, boolean resyncEnabled) {
        return Async.failed(new IllegalStateException("Safe attach requires a reconciliation job"));
    }

    public synchronized Async<NetworkJob> updateRoutingSafely(NetworkDefinition network, List<RoutingGroup> routingGroups, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before routing update started"));
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        Instance proxy = instancesById.get(current.proxyInstanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Proxy is unavailable"));
        }
        List<RoutingGroup> normalizedGroups = routingGroups == null ? List.of() : List.copyOf(routingGroups);
        NetworkDefinition candidate = current.nextRevision(current.members(), normalizedGroups, current.syncRealms(), current.desiredState());
        NetworkValidator.requireValid(candidate);
        Map<String, String> context = Map.of("routingGroups", GSON.toJson(candidate.routingGroups()), "baseRevision", String.valueOf(current.revision()), "candidate", GSON.toJson(candidate));
        return withMutationLock(current.networkId(), () -> {
            NetworkReconciliationPlan plan = routingPlan(current, candidate, instances, List.of());
            return jobManager.execute(candidate, plan, instances, NetworkJobType.ROUTING, initiator, context).thenCompose(job -> {
                if (job.status() != NetworkJobStatus.SUCCEEDED) {
                    return Async.completed(job);
                }
                return finalizeRouting(job, instances).thenApply(unused -> job);
            });
        });
    }

    public synchronized Async<NetworkRoutingPreparedPlan> prepareRouting(NetworkDefinition network, List<RoutingGroup> routingGroups, Collection<Instance> instances) {
        Objects.requireNonNull(network, "Network is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before routing review started"));
        }
        Instance proxy = indexInstances(instances).get(current.proxyInstanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Proxy is unavailable"));
        }
        List<RoutingGroup> normalizedGroups = routingGroups == null ? List.of() : List.copyOf(routingGroups);
        NetworkDefinition candidate = buildRoutingCandidate(current, normalizedGroups);
        NetworkValidator.requireValid(candidate);
        NetworkReconciliationPlan plan = routingPlan(current, candidate, instances, List.of());
        return configurationTransaction.prepare(plan, instances).thenApply(prepared -> new NetworkRoutingPreparedPlan(current, normalizedGroups, prepared));
    }

    public synchronized Async<NetworkJob> runPreparedRouting(NetworkRoutingPreparedPlan routingPrepared, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(routingPrepared, "Prepared routing changes are required");
        NetworkDefinition current = networks.get(routingPrepared.baseNetwork().networkId());
        if (current == null || current.revision() != routingPrepared.baseNetwork().revision()) {
            return Async.failed(new IllegalStateException("Network changed after routing review"));
        }
        NetworkDefinition candidate = buildRoutingCandidate(current, routingPrepared.routingGroups());
        if (candidate.revision() != routingPrepared.prepared().plan().networkRevision()) {
            return Async.failed(new IllegalStateException("Prepared routing revision is stale"));
        }
        Map<String, String> context = Map.of("routingGroups", GSON.toJson(candidate.routingGroups()), "baseRevision", String.valueOf(current.revision()), "candidate", GSON.toJson(candidate));
        return withMutationLock(current.networkId(), () -> jobManager.executePrepared(candidate, routingPrepared.prepared(), instances, NetworkJobType.ROUTING, initiator, context).thenCompose(job -> {
            if (job.status() != NetworkJobStatus.SUCCEEDED) {
                return Async.completed(job);
            }
            return finalizeRouting(job, instances).thenApply(unused -> job);
        }));
    }

    public synchronized Async<NetworkRealmPreparedPlan> prepareRealms(NetworkDefinition network, List<SyncRealm> realms, Collection<Instance> instances) {
        return prepareSharedData(network, realms, network.features(), instances);
    }

    public synchronized Async<NetworkRealmPreparedPlan> prepareSharedData(NetworkDefinition network, List<SyncRealm> realms, Map<String, Boolean> features, Collection<Instance> instances) {
        return prepareSharedData(network, realms, features, network.sharedDataPolicy(), instances);
    }

    public synchronized Async<NetworkRealmPreparedPlan> prepareSharedData(NetworkDefinition network, List<SyncRealm> realms, Map<String, Boolean> features, NetworkSharedDataPolicy sharedDataPolicy, Collection<Instance> instances) {
        Objects.requireNonNull(network, "Network is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalStateException("Network changed before shared data review"));
        }
        try {
            NetworkDefinition candidate = buildSharedDataCandidate(current, realms, features, sharedDataPolicy);
            NetworkValidator.requireValid(candidate);
            NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(candidate, instances, List.of())), secretStore);
            return configurationTransaction.prepare(plan, instances).thenApply(prepared -> new NetworkRealmPreparedPlan(current, candidate.syncRealms(), candidate.features(), candidate.sharedDataPolicy(), prepared));
        } catch (RuntimeException exception) {
            return Async.failed(exception);
        }
    }

    public synchronized Async<NetworkJob> runPreparedRealms(NetworkRealmPreparedPlan realmPrepared, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(realmPrepared, "Prepared realm changes are required");
        NetworkDefinition current = networks.get(realmPrepared.baseNetwork().networkId());
        if (current == null || current.revision() != realmPrepared.baseNetwork().revision()) {
            return Async.failed(new IllegalStateException("Network changed after shared data review"));
        }
        try {
            NetworkDefinition candidate = buildSharedDataCandidate(current, realmPrepared.realms(), realmPrepared.features(), realmPrepared.sharedDataPolicy());
            if (candidate.revision() != realmPrepared.prepared().plan().networkRevision()) {
                return Async.failed(new IllegalStateException("Prepared shared data revision is stale"));
            }
            Map<String, String> context = Map.of(
                "syncRealms", GSON.toJson(candidate.syncRealms()),
                "features", GSON.toJson(candidate.features()),
                "sharedDataPolicy", GSON.toJson(candidate.sharedDataPolicy()),
                "baseRevision", String.valueOf(current.revision()),
                "candidate", GSON.toJson(candidate)
            );
            return withMutationLock(current.networkId(), () -> reconcileItemStateTransition(current, candidate).thenCompose(unused -> jobManager.executePrepared(candidate, realmPrepared.prepared(), instances, NetworkJobType.REALMS, initiator, context)).thenCompose(job -> {
                if (job.status() != NetworkJobStatus.SUCCEEDED) {
                    return Async.completed(job);
                }
                return finalizeRealms(job, instances).thenApply(unused -> job);
            }));
        } catch (RuntimeException exception) {
            return Async.failed(exception);
        }
    }

    public Async<NetworkJob> applyRealms(NetworkDefinition network, List<SyncRealm> realms, Collection<Instance> instances, String initiator) {
        return prepareRealms(network, realms, instances).thenCompose(prepared -> runPreparedRealms(prepared, instances, initiator));
    }

    public synchronized Async<NetworkJob> enableReSyncSafely(NetworkDefinition network, Collection<String> instanceIds, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalStateException("Network changed before ReSync setup"));
        }
        Set<String> requested = instanceIds == null ? Set.of() : instanceIds.stream().filter(Objects::nonNull).map(String::trim).filter(value -> !value.isBlank()).collect(Collectors.toCollection(LinkedHashSet::new));
        if (requested.isEmpty()) {
            return Async.failed(new IllegalArgumentException("Choose at least one managed server for ReSync"));
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        Instance proxy = instancesById.get(current.proxyInstanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Proxy is unavailable"));
        }
        if (requested.stream().map(instancesById::get).filter(Objects::nonNull).anyMatch(instance -> instance.getLimboSoftware() != null)) {
            return Async.failed(new IllegalArgumentException("ReSync Is Unavailable On Limbo Servers"));
        }
        return withMutationLock(current.networkId(), () -> {
            List<PortReservation> reservations = portAllocator.discover(getNetworks(), instances, List.of());
            return NetworkPortChecks.allocate(reservations, occupied -> {
                NetworkDefinition candidate = buildReSyncCandidate(current, requested, proxy, occupied);
                NetworkValidator.requireValid(candidate);
                return candidate;
            }, candidate -> current.runtime().enabled() ? List.of() : NetworkPortChecks.endpoints(candidate, Map.of(proxy.getInstanceId(), proxy))
                    .stream().filter(NetworkPortChecks.Endpoint::hub).toList()).thenCompose(candidate -> {
                NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(candidate, instances, List.of())), secretStore);
                Map<String, String> context = Map.of("candidate", GSON.toJson(candidate), "baseRevision", String.valueOf(current.revision()));
                return jobManager.execute(candidate, plan, instances, NetworkJobType.ADOPT, initiator, context).thenCompose(job -> {
                    if (job.status() != NetworkJobStatus.SUCCEEDED) return Async.completed(job);
                    return finalizeReSync(job, instances).thenApply(unused -> job);
                });
            });
        });
    }

    private Async<Void> reconcileItemStateTransition(NetworkDefinition current, NetworkDefinition candidate) {
        Set<String> families = new LinkedHashSet<>();
        Set<String> nodes = new LinkedHashSet<>();
        collectChangedItemFamily(current, candidate, SyncDataFamily.INVENTORY, "inventory", families, nodes);
        collectChangedItemFamily(current, candidate, SyncDataFamily.ENDER_CHEST, "ender-chest", families, nodes);
        if (families.isEmpty()) {
            return Async.completed(null);
        }
        candidate.members().stream().filter(member -> !member.isProxy() && member.isManaged() && member.resyncEnabled()).map(NetworkMember::nodeId).forEach(nodes::add);
        NetworkStateReconciliationRequest request = new NetworkStateReconciliationRequest(UUID.randomUUID().toString(), nodes, families);
        return runtimeMonitor.reconcilePlayerState(current.networkId(), request);
    }

    private void collectChangedItemFamily(NetworkDefinition current, NetworkDefinition candidate, SyncDataFamily family, String wireName, Set<String> families, Set<String> nodes) {
        Set<String> currentNodes = realmNodes(current, family);
        Set<String> candidateNodes = realmNodes(candidate, family);
        if (currentNodes.equals(candidateNodes)) {
            return;
        }
        families.add(wireName);
        nodes.addAll(currentNodes);
        nodes.addAll(candidateNodes);
    }

    private Set<String> realmNodes(NetworkDefinition network, SyncDataFamily family) {
        return network.syncRealms().stream().filter(realm -> realm.dataFamilies().contains(family)).flatMap(realm -> realm.nodeIds().stream()).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public Async<NetworkJob> attachSafely(NetworkDefinition network, Instance instance, String requestedRouteName, NetworkMemberRole role, String routingGroupId, String address, int preferredPort, int capacity, boolean resyncEnabled, Collection<Instance> instances, Collection<PortReservation> externalReservations, String initiator) {
        List<Instance> instanceSnapshot = instances == null ? List.of() : List.copyOf(instances);
        return prepareAttach(network, instance, requestedRouteName, role, routingGroupId, address, preferredPort,
                capacity, resyncEnabled, instanceSnapshot, externalReservations)
                .thenCompose(prepared -> runPreparedAttach(prepared, instanceSnapshot, initiator));
    }

    public Async<NetworkAttachPreparedPlan> prepareAttach(NetworkDefinition network, Instance instance, String requestedRouteName, NetworkMemberRole role, String routingGroupId, String address, int preferredPort, int capacity, boolean resyncEnabled, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        List<Instance> instanceSnapshot = instances == null ? List.of() : List.copyOf(instances);
        List<PortReservation> reservationSnapshot = externalReservations == null ? List.of() : List.copyOf(externalReservations);
        return AsyncTools.supply(runtimeScheduler, () -> ensureForwardingSecret(network, instanceSnapshot))
            .thenCompose(future -> future)
            .thenCompose(unused -> providerAllocationService.resolve(instance))
            .thenCompose(allocation -> prepareAttachResolved(network, instance, requestedRouteName, role, routingGroupId, address, preferredPort, capacity, resyncEnabled, instanceSnapshot, reservationSnapshot, allocation));
    }

    private Async<Void> ensureForwardingSecret(NetworkDefinition network, Collection<Instance> instances) {
        Objects.requireNonNull(network, "Network is required");
        if (network.forwarding().mode() == ForwardingMode.NONE || network.forwarding().mode() == ForwardingMode.LEGACY
            || !secretStore.resolveForwardingSecret(network.forwarding().secretReference()).isBlank()) {
            return Async.completed(null);
        }
        Instance proxy = indexInstances(instances).get(network.proxyInstanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Forwarding Key Cannot Be Recovered Because The Proxy Is Unavailable"));
        }
        return ownership.run(network.networkId(), false, () -> {
            requireCurrent(network.networkId(), network);
            return adoptionService.scan(proxy, List.of(), List.of())
                    .thenCompose(report -> adoptionService.readForwardingSecret(proxy, report))
                    .thenAccept(secret -> secretStore.restoreForwardingSecret(network.forwarding().secretReference(), secret));
        });
    }

    private Async<NetworkAttachPreparedPlan> prepareAttachResolved(NetworkDefinition network, Instance instance, String requestedRouteName, NetworkMemberRole role, String routingGroupId, String address, int preferredPort, int capacity, boolean resyncEnabled, Collection<Instance> instances, List<PortReservation> externalReservations, NetworkProviderAllocation providerAllocation) {
        Map<String, Instance> indexed = indexInstances(instances);
        return NetworkPortChecks.allocate(externalReservations, reservations -> resolveAttach(network, instance,
                requestedRouteName, role, routingGroupId, address, preferredPort, capacity, resyncEnabled, instances, reservations, providerAllocation),
                resolved -> attachPortEndpoints(resolved.base(), resolved.candidate(), resolved.member(), indexed))
                .thenCompose(resolved -> prepareAttachCandidate(resolved, instances, externalReservations));
    }

    private synchronized Async<NetworkAttachPreparedPlan> prepareAttachCandidate(ResolvedAttach resolved, Collection<Instance> instances,
                                                                                 Collection<PortReservation> externalReservations) {
        NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(resolved.candidate(), instances, externalReservations)), secretStore);
        if (!plan.canApply()) {
            return Async.failed(new IllegalStateException(plan.issues().stream().filter(NetworkValidationIssue::blocksPersistence).map(NetworkValidationIssue::message).findFirst().orElse("Server attach is blocked")));
        }
        return configurationTransaction.prepare(plan, instances).thenApply(prepared -> new NetworkAttachPreparedPlan(resolved.base(), resolved.candidate(), resolved.member(), resolved.routingGroupId(), prepared));
    }

    public synchronized Async<NetworkAttachPreparedPlan> prepareExternalAttach(NetworkDefinition network, String requestedRouteName, NetworkMemberRole role, String routingGroupId, String address, int port, int capacity, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        ResolvedAttach resolved;
        try {
            resolved = resolveExternalAttach(network, requestedRouteName, role, routingGroupId, address, port, capacity, instances, externalReservations);
        } catch (RuntimeException exception) {
            return Async.failed(exception);
        }
        NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(resolved.candidate(), instances, externalReservations)), secretStore);
        if (!plan.canApply()) {
            return Async.failed(new IllegalStateException(plan.issues().stream().filter(NetworkValidationIssue::blocksPersistence).map(NetworkValidationIssue::message).findFirst().orElse("External route attach is blocked")));
        }
        return configurationTransaction.prepare(plan, instances).thenApply(prepared -> new NetworkAttachPreparedPlan(resolved.base(), resolved.candidate(), resolved.member(), resolved.routingGroupId(), prepared));
    }

    public synchronized Async<NetworkJob> runPreparedAttach(NetworkAttachPreparedPlan attachPrepared, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(attachPrepared, "Prepared server attach is required");
        Instance attached = indexInstances(instances).get(attachPrepared.member().instanceId());
        return providerAllocationService.resolve(attached).thenCompose(allocation -> runPreparedAttachResolved(attachPrepared, instances, initiator, allocation));
    }

    private synchronized Async<NetworkJob> runPreparedAttachResolved(NetworkAttachPreparedPlan attachPrepared, Collection<Instance> instances, String initiator, NetworkProviderAllocation providerAllocation) {
        NetworkDefinition current = networks.get(attachPrepared.baseNetwork().networkId());
        if (current == null || current.revision() != attachPrepared.baseNetwork().revision()) {
            return Async.failed(new IllegalStateException("Network changed after attach review"));
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        Instance proxy = instancesById.get(current.proxyInstanceId());
        Instance attached = instancesById.get(attachPrepared.member().instanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Proxy Is Unavailable"));
        }
        if (attachPrepared.member().isManaged() && attached == null) {
            return Async.failed(new IllegalStateException("Server Is Unavailable"));
        }
        if (attached != null && getNetworkForInstance(attached.getInstanceId()).isPresent()) {
            return Async.failed(new IllegalStateException("Server already belongs to a network"));
        }
        validateProviderAllocation(attachPrepared.member(), attached, providerAllocation);
        NetworkDefinition candidate = attachPrepared.candidate();
        if (!candidate.networkId().equals(current.networkId()) || candidate.revision() != current.revision() + 1) {
            return Async.failed(new IllegalStateException("Prepared attach candidate is stale"));
        }
        if (candidate.revision() != attachPrepared.prepared().plan().networkRevision()) {
            return Async.failed(new IllegalStateException("Prepared attach revision is stale"));
        }
        NetworkDiscoveryResult discovery = discoverObserved(candidate, instances, List.of());
        List<NetworkValidationIssue> errors = discovery.issues().stream().filter(NetworkValidationIssue::blocksPersistence).toList();
        if (!errors.isEmpty()) {
            return Async.failed(new IllegalStateException(errors.getFirst().message()));
        }
        return withMutationLock(current.networkId(), () -> NetworkPortChecks.requireAvailable(
                attachPortEndpoints(current, candidate, attachPrepared.member(), instancesById), false).thenCompose(unused -> {
            NetworkMemberRestorePoint restorePoint = attachPrepared.member().isManaged() ? captureRestorePoint(attachPrepared.member(), attachPrepared.prepared()) : null;
            Map<String, String> context = attachContext(candidate, attachPrepared.member(), attachPrepared.routingGroupId(), restorePoint);
            return jobManager.executePrepared(candidate, attachPrepared.prepared(), instances, NetworkJobType.ATTACH, initiator, context)
                    .thenCompose(job -> finishAttach(job, instances, restorePoint));
        }));
    }

    private static List<NetworkPortChecks.Endpoint> attachPortEndpoints(NetworkDefinition current, NetworkDefinition candidate,
                                                                       NetworkMember added, Map<String, Instance> instances) {
        return NetworkPortChecks.endpoints(candidate, instances).stream().filter(endpoint ->
                endpoint.instance().getInstanceId().equals(added.instanceId()) || endpoint.hub() && !current.runtime().enabled())
                .toList();
    }

    private synchronized ResolvedAttach resolveAttach(NetworkDefinition network, Instance instance, String requestedRouteName, NetworkMemberRole role, String routingGroupId, String address, int preferredPort, int capacity, boolean resyncEnabled, Collection<Instance> instances, Collection<PortReservation> externalReservations, NetworkProviderAllocation providerAllocation) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(instance, "Instance is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            throw new IllegalArgumentException("Network changed before attach started");
        }
        if (current.members().stream().anyMatch(member -> member.instanceId().equals(instance.getInstanceId())) || getNetworkForInstance(instance.getInstanceId()).isPresent()) {
            throw new IllegalArgumentException("Instance already belongs to a network");
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        Instance proxy = instancesById.get(current.proxyInstanceId());
        if (proxy == null) {
            throw new IllegalStateException("Proxy is unavailable");
        }
        boolean providerManaged = providerAllocationService.isProviderManaged(instance);
        if (providerManaged && providerAllocation == null) {
            throw new IllegalStateException("Provider Allocation Is Required For " + instance.getName());
        }
        String hostScope = providerManaged ? providerAllocation.hostScope() : NetworkHostScope.resolve(instance);
        boolean sameHost = !providerManaged && current.proxyMember() != null && current.proxyMember().hostScope().equals(hostScope);
        String resolvedAddress = providerManaged ? providerAllocation.address() : address == null ? "" : address.trim();
        if (sameHost) {
            resolvedAddress = "127.0.0.1";
        } else if (resolvedAddress.isBlank()) {
            throw new IllegalArgumentException("Cross-host attach requires a reachable backend address");
        } else if (!current.forwarding().firewallVerified()) {
            throw new IllegalStateException(providerManaged ? "Verify Provider Firewall Or Private-Network Protection Before Attach" : "Verify private-network or firewall protection before cross-host attach");
        }
        requireConfigurableBackend(instance);
        String resolvedRouteName = routeName(requestedRouteName == null || requestedRouteName.isBlank() ? instance.getName() : requestedRouteName);
        String resolvedGroupId = routingGroupId == null ? "" : routingGroupId.trim();
        List<PortReservation> reservations = portAllocator.discover(getNetworks(), instances, externalReservations).stream().filter(reservation -> !reservation.ownerId().equals(instance.getInstanceId())).toList();
        int resolvedPort = providerManaged ? providerAllocation.port() : portAllocator.allocate(hostScope, preferredPort, NetworkPortAllocator.DEFAULT_RANGE_START, NetworkPortAllocator.DEFAULT_RANGE_END, reservations);
        if (providerManaged && reservations.stream().anyMatch(reservation -> reservation.hostScope().equals(hostScope) && reservation.port() == resolvedPort)) {
            throw new IllegalStateException("Provider Allocation Is Already Reserved For " + instance.getName());
        }
        NetworkMember member = new NetworkMember(instance.getInstanceId(), UUID.randomUUID().toString(), resolvedRouteName, role, hostScope, resolvedAddress, resolvedPort, capacity, resyncEnabled && instance.getLimboSoftware() == null);
        NetworkDefinition candidate = current.withMember(member, resolvedGroupId);
        if (member.resyncEnabled() && !current.runtime().enabled()) candidate = enableReSync(current, candidate);
        candidate = ensureAttachRuntime(candidate, proxy, reservations);
        return new ResolvedAttach(current, candidate, member, resolvedGroupId);
    }

    private static void requireConfigurableBackend(Instance instance) {
        if (instance == null || instance.isProxyServer()) throw new IllegalArgumentException("Selected Backend Is Unavailable");
        if (instance.getLimboSoftware() == LimboSoftware.OTHER) {
            throw new IllegalArgumentException("Configure This Limbo In Velocity And Import The Network Or Register An External Route");
        }
    }

    private ResolvedAttach resolveExternalAttach(NetworkDefinition network, String requestedRouteName, NetworkMemberRole role, String routingGroupId, String address, int port, int capacity, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        Objects.requireNonNull(network, "Network is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            throw new IllegalArgumentException("Network changed before attach started");
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        Instance proxy = instancesById.get(current.proxyInstanceId());
        if (proxy == null) {
            throw new IllegalStateException("Proxy is unavailable");
        }
        String resolvedAddress = address == null ? "" : address.trim();
        if (resolvedAddress.isBlank() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("External Backend Address And Port Are Required");
        }
        String resolvedRouteName = routeName(requestedRouteName == null || requestedRouteName.isBlank() ? "external" : requestedRouteName);
        String resolvedGroupId = routingGroupId == null ? "" : routingGroupId.trim();
        String hostScope = loopbackAddress(resolvedAddress) ? NetworkHostScope.resolve(proxy) : "external:" + resolvedAddress.toLowerCase(Locale.ROOT);
        List<PortReservation> reservations = portAllocator.discover(getNetworks(), instances, externalReservations);
        boolean occupied = reservations.stream().anyMatch(reservation -> reservation.hostScope().equals(hostScope) && reservation.port() == port);
        if (occupied) {
            throw new IllegalStateException("External Backend Port Is Already Reserved");
        }
        NetworkMember member = new NetworkMember("external:" + UUID.randomUUID(), UUID.randomUUID().toString(), resolvedRouteName, role, hostScope, resolvedAddress, port, capacity, false, NetworkMemberManagement.EXTERNAL);
        NetworkDefinition candidate = current.withMember(member, resolvedGroupId);
        return new ResolvedAttach(current, candidate, member, resolvedGroupId);
    }

    public synchronized Async<NetworkDefinition> detach(NetworkDefinition network, Instance instance) {
        return Async.failed(new IllegalStateException("Safe detach requires the proxy, backend, and full instance collection"));
    }

    public synchronized Async<NetworkJob> dissolveSafely(NetworkDefinition network, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null) {
            return Async.failed(new IllegalArgumentException("Network no longer exists"));
        }
        Map<String, String> context = Map.of(
            "operation", "dissolve",
            "removedNetwork", GSON.toJson(current),
            "managedMemberIds", current.members().stream().filter(NetworkMember::isManaged).map(NetworkMember::instanceId).collect(Collectors.joining(",")),
            "memberIds", current.members().stream().map(NetworkMember::instanceId).collect(Collectors.joining(",")),
            "nodeIds", current.members().stream().filter(member -> !member.isProxy()).map(NetworkMember::nodeId).collect(Collectors.joining(",")),
            "secretReference", current.forwarding().secretReference()
        );
        return withMutationLock(current.networkId(), () -> {
            NetworkDiscoveryResult discovery = discoverObserved(current, instances, List.of());
            NetworkReconciliationPlan plan = detachPlanner.planDissolve(DesktopNetworkPlanInput.from(discovery));
            return jobManager.execute(current, plan, instances, NetworkJobType.DELETE, initiator, context).thenCompose(job -> {
                String cleanupMessage = job.status() == NetworkJobStatus.SUCCEEDED ? "Network dissolved and reachable servers restored" : "Network Dissolved. Some Server Files Require Manual Review: " + job.message();
                Async<Void> cleanup = job.status() == NetworkJobStatus.SUCCEEDED ? Async.completed(null) : applyDissolveFallback(current, plan, instances);
                return cleanup.thenCompose(unused -> {
                    NetworkJob completed;
                    synchronized (this) {
                        if (closed) return Async.failed(new IllegalStateException("Network Manager Is Closed"));
                        completed = jobManager.completeBestEffort(job, cleanupMessage);
                    }
                    return Async.completed(null).thenCompose(ignored -> finalizeDissolve(completed, instances)).handle((ignored, failure) -> {
                        if (failure == null) return Async.completed(jobManager.getJob(completed.jobId()).orElseThrow());
                        synchronized (this) {
                            if (!closed && loadError.isBlank() && jobManager.getLoadError().isBlank() && !networks.containsKey(completed.networkId())
                                    && !NetworkJobManager.completedFinalization(completed) && jobManager.getJob(completed.jobId()).filter(completed::equals).isPresent()) {
                                return Async.<NetworkJob>failed(new NetworkDissolvePending(failure));
                            }
                        }
                        return Async.<NetworkJob>failed(failure);
                    }).thenCompose(result -> result);
                });
            });
        });
    }

    private Async<Void> applyDissolveFallback(NetworkDefinition network, NetworkReconciliationPlan plan, Collection<Instance> instances) {
        Map<NetworkConfigDocumentKey, List<NetworkConfigMutation>> documents = plan.mutations().stream().collect(Collectors.groupingBy(
            mutation -> new NetworkConfigDocumentKey(mutation.instanceId(), mutation.path()), LinkedHashMap::new, Collectors.toList()));
        List<Async<Void>> attempts = new ArrayList<>();
        for (List<NetworkConfigMutation> mutations : documents.values()) {
            NetworkReconciliationPlan documentPlan = new NetworkReconciliationPlan("", network.networkId(), network.revision(), 0, mutations, List.of(), NetworkPlanStrategy.DETACH);
            attempts.add(configurationTransaction.prepare(documentPlan, instances)
                .thenCompose(prepared -> configurationTransaction.apply(prepared, network, instances))
                .handle((result, throwable) -> null));
        }
        return Async.allOf(attempts.toArray(Async[]::new));
    }

    public synchronized Async<NetworkJob> detachSafely(NetworkDefinition network, Instance instance, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(instance, "Instance is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before detach started"));
        }
        NetworkMember member = current.members().stream().filter(candidate -> candidate.instanceId().equals(instance.getInstanceId())).findFirst().orElse(null);
        if (member == null) {
            return Async.failed(new IllegalArgumentException("Instance is not a network member"));
        }
        return detachMemberSafely(current, member, instance, instances, initiator);
    }

    public synchronized Async<NetworkJob> detachExternalSafely(NetworkDefinition network, NetworkMember member, Collection<Instance> instances, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(member, "Network member is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before detach started"));
        }
        NetworkMember currentMember = current.members().stream().filter(candidate -> candidate.nodeId().equals(member.nodeId())).findFirst().orElse(null);
        if (currentMember == null || currentMember.isManaged()) {
            return Async.failed(new IllegalArgumentException("External network member is unavailable"));
        }
        return detachMemberSafely(current, currentMember, null, instances, initiator);
    }

    private Async<NetworkJob> detachMemberSafely(NetworkDefinition current, NetworkMember member, Instance instance, Collection<Instance> instances, String initiator) {
        String issue = current.detachIssue(member);
        if (!issue.isBlank()) return Async.failed(new IllegalArgumentException(issue));
        Map<String, Instance> instancesById = indexInstances(instances);
        Instance proxy = instancesById.get(current.proxyInstanceId());
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Proxy is unavailable"));
        }
        if (member.isManaged() && instance == null) {
            return Async.failed(new IllegalStateException("Server Is Unavailable"));
        }
        return withMutationLock(current.networkId(), () -> (member.isManaged() ? resolveRestorePoint(current, member, instances) : Async.<NetworkMemberRestorePoint>completed(null))
                .thenCompose(original -> configurationTransaction.observeServerProperties(current, instances).thenCompose(unused -> {
            NetworkDiscoveryResult discovery = discoverObserved(current, instances, List.of());
            NetworkReconciliationPlan plan = detachPlanner.plan(DesktopNetworkPlanInput.from(discovery), member.instanceId(), original,
                    entry -> entry.sensitive() ? secretStore.resolveRestoreValue(entry.value()) : entry.value());
            Map<String, String> context = new LinkedHashMap<>();
            context.put("instanceId", member.instanceId());
            context.put("nodeId", member.nodeId());
            context.put("management", member.management().name());
            context.put("candidate", GSON.toJson(current.withoutMember(member.instanceId())));
            if (original != null) context.put("restorePoint", GSON.toJson(original));
            return jobManager.execute(current, plan, instances, NetworkJobType.DETACH, initiator, context).thenCompose(job -> {
                if (job.status() != NetworkJobStatus.SUCCEEDED) return Async.completed(job);
                return finalizeDetach(job, instances).thenApply(completed -> job);
            });
        })));
    }

    public synchronized void delete(String networkId, Collection<Instance> instances) {
        NetworkDefinition network = networks.get(networkId);
        if (network == null) {
            return;
        }
        throw new IllegalStateException("Safe network deletion requires a dissolve job");
    }

    public String getLoadError() {
        return loadError;
    }

    public Path getDirectory() {
        return repository.getDirectory();
    }

    public NetworkSecretStore getSecretStore() {
        return secretStore;
    }

    public NetworkPortAllocator getPortAllocator() {
        return portAllocator;
    }

    public NetworkJobManager getJobManager() {
        return jobManager;
    }

    @Override
    public String getJobLoadError() {
        return jobManager.getLoadError();
    }

    public NetworkLifecycleJobManager getLifecycleJobManager() {
        return lifecycleJobManager;
    }

    public NetworkPreflightManager getPreflightManager() {
        return preflightManager;
    }

    public synchronized Async<NetworkPreflightReport> runPreflight(NetworkDefinition network, Collection<Instance> instances) {
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before preflight started"));
        }
        return withMutationLock(current.networkId(), () -> preflightManager.run(current, instances, getNetworks()));
    }

    public synchronized Async<NetworkLifecycleJob> runLifecycle(NetworkDefinition network, Collection<Instance> instances, NetworkLifecycleOperation operation, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(operation, "Lifecycle operation is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before the lifecycle operation started"));
        }
        boolean starting = operation == NetworkLifecycleOperation.START || operation == NetworkLifecycleOperation.RESTART || operation == NetworkLifecycleOperation.ROLLING_RESTART;
        if (!starting) return runLifecycleReady(current, instances, operation, initiator);
        if (current.forwarding().needsRepair()) {
            return runJob(current, instances, List.of(), NetworkJobType.RECONCILE, initiator + " Repair").thenCompose(job -> {
                if (job.status() != NetworkJobStatus.SUCCEEDED) return Async.failed(new IllegalStateException(job.message()));
                NetworkDefinition repaired = getNetwork(current.networkId()).orElseThrow(() -> new IllegalStateException("Network Is Unavailable"));
                if (repaired.revision() != current.revision() + 1 || repaired.forwarding().mode() != ForwardingMode.MODERN) {
                    return Async.failed(new IllegalStateException("Network Changed During Startup Repair. Try Again"));
                }
                return runLifecycleReady(repaired, instances, operation, initiator);
            });
        }
        return ensureForwardingSecret(current, instances).thenCompose(unused -> runLifecycleReady(current, instances, operation, initiator));
    }

    private synchronized Async<NetworkLifecycleJob> runLifecycleReady(NetworkDefinition network, Collection<Instance> instances, NetworkLifecycleOperation operation, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(operation, "Lifecycle operation is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before the lifecycle operation started"));
        }
        return withMutationLock(current.networkId(), () -> {
            boolean starting = operation == NetworkLifecycleOperation.START || operation == NetworkLifecycleOperation.RESTART || operation == NetworkLifecycleOperation.ROLLING_RESTART;
            Async<NetworkJob> preflight = starting ? prepareStartup(current, instances, initiator) : Async.completed(null);
            return preflight.thenCompose(configurationJob -> {
                if (configurationJob != null && configurationJob.status() != NetworkJobStatus.SUCCEEDED) {
                    return Async.failed(new IllegalStateException(configurationJob.message()));
                }
                refreshRuntime(getNetworks(), instances);
                return lifecycleJobManager.execute(current, instances, operation, initiator);
            }).thenCompose(job -> {
                if (job.status() != NetworkLifecycleStatus.SUCCEEDED) {
                    return Async.completed(job);
                }
                return finalizeLifecycle(job, instances).thenApply(unused -> job);
            });
        });
    }

    private Async<NetworkJob> prepareStartup(NetworkDefinition current, Collection<Instance> instances, String initiator) {
        NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(current, instances, List.of())), secretStore);
        List<NetworkValidationIssue> blocking = plan.issues().stream().filter(NetworkValidationIssue::blocksPersistence).toList();
        if (!blocking.isEmpty()) {
            return Async.failed(new IllegalStateException(blocking.getFirst().message()));
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        return NetworkPortChecks.requireAvailable(current, instancesById, true)
                .thenCompose(unused -> ensureRuntimePlugins(current, instancesById))
                .thenCompose(unused -> configurationTransaction.prepare(plan, instances)).thenCompose(prepared -> {
            List<NetworkJobDocument> changes = configurationTransaction.describe(prepared, current, instances).stream().filter(NetworkJobDocument::changed).toList();
            if (changes.isEmpty()) {
                return Async.completed(null);
            }
            boolean allStopped = current.members().stream().map(NetworkMember::instanceId).map(instancesById::get).filter(Objects::nonNull).allMatch(this::isStopped);
            if (!allStopped) {
                String paths = changes.stream().map(change -> change.key().path()).limit(3).collect(Collectors.joining(", "));
                return Async.failed(new IllegalStateException("Stop The Network Before Applying Pending Configuration In " + paths));
            }
            return jobManager.executePrepared(current, prepared, instances, NetworkJobType.RECONCILE, initiator + " Preflight").thenCompose(job -> {
                if (job.status() != NetworkJobStatus.SUCCEEDED) {
                    return Async.completed(job);
                }
                return configurationTransaction.prepare(plan, instances).thenApply(verified -> {
                    List<NetworkJobDocument> remaining = configurationTransaction.describe(verified, current, instances).stream().filter(NetworkJobDocument::changed).toList();
                    if (!remaining.isEmpty()) {
                        String paths = remaining.stream().map(change -> change.key().path()).limit(3).collect(Collectors.joining(", "));
                        throw new IllegalStateException("Network Configuration Still Differs After Apply: " + paths);
                    }
                    return job;
                });
            });
        });
    }

    private Async<Void> ensureRuntimePlugins(NetworkDefinition network, Map<String, Instance> instances) {
        if (!network.runtime().enabled()) return Async.completed(null);
        return AsyncTools.run(runtimeScheduler, () -> {
            ReSyncProvisioningService provisioning = new ReSyncProvisioningService();
            for (NetworkMember member : network.members()) {
                if (!member.isManaged() || !member.isProxy() && !member.resyncEnabled()) continue;
                Instance instance = instances.get(member.instanceId());
                if (instance == null) throw new IllegalStateException("Network Server Is Unavailable: " + member.routeName());
                if (provisioning.isInstalled(instance)) continue;
                try {
                    var observed = InstanceApi.of(instance).console().getStatus().get(10, TimeUnit.SECONDS);
                    if (observed.state() != InstanceState.STOPPED && observed.state() != InstanceState.CRASHED) {
                        throw new IllegalStateException("Stop " + instance.getName() + " Before Installing Its ReSync Plugin");
                    }
                } catch (Exception failure) {
                    throw new IllegalStateException("Cannot Prepare " + instance.getName() + ": " + failure.getMessage(), failure);
                }
                ReSyncProvisioningService.OperationResult result = provisioning.ensureNetworkPlugin(instance, NetworkReSync.preferred());
                if (!result.success()) throw new IllegalStateException("Cannot Install ReSync On " + instance.getName() + ": " + result.failureMessage());
            }
        });
    }

    public synchronized Async<NetworkLifecycleJob> runMemberLifecycle(NetworkDefinition network, NetworkMember member, Collection<Instance> instances, NetworkLifecycleOperation operation, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(member, "Network member is required");
        Objects.requireNonNull(operation, "Lifecycle operation is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before the server action started"));
        }
        if (current.members().stream().noneMatch(candidate -> candidate.nodeId().equals(member.nodeId()) && candidate.instanceId().equals(member.instanceId()))
                || !indexInstances(instances).containsKey(member.instanceId())) {
            return Async.failed(new IllegalArgumentException("Server is unavailable"));
        }
        if (operation != NetworkLifecycleOperation.START) return runMemberLifecycleReady(current, member, instances, operation, initiator);
        if (current.forwarding().needsRepair()) {
            return runJob(current, instances, List.of(), NetworkJobType.RECONCILE, initiator + " Repair").thenCompose(job -> {
                if (job.status() != NetworkJobStatus.SUCCEEDED) return Async.failed(new IllegalStateException(job.message()));
                NetworkDefinition repaired = getNetwork(current.networkId()).orElseThrow(() -> new IllegalStateException("Network Is Unavailable"));
                if (repaired.revision() != current.revision() + 1 || repaired.forwarding().mode() != ForwardingMode.MODERN) {
                    return Async.failed(new IllegalStateException("Network Changed During Startup Repair. Try Again"));
                }
                return runMemberLifecycleReady(repaired, member, instances, operation, initiator);
            });
        }
        return ensureForwardingSecret(current, instances).thenCompose(unused -> runMemberLifecycleReady(current, member, instances, operation, initiator));
    }

    private synchronized Async<NetworkLifecycleJob> runMemberLifecycleReady(NetworkDefinition network, NetworkMember member, Collection<Instance> instances, NetworkLifecycleOperation operation, String initiator) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(member, "Network member is required");
        Objects.requireNonNull(operation, "Lifecycle operation is required");
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before the server action started"));
        }
        NetworkMember currentMember = current.members().stream().filter(candidate -> candidate.nodeId().equals(member.nodeId())).findFirst().orElse(null);
        Instance instance = currentMember == null ? null : indexInstances(instances).get(currentMember.instanceId());
        if (currentMember == null || instance == null) {
            return Async.failed(new IllegalArgumentException("Server is unavailable"));
        }
        return withMutationLock(current.networkId(), () -> {
            Async<NetworkJob> preflight = operation == NetworkLifecycleOperation.START ? prepareStartup(current, instances, initiator) : Async.completed(null);
            return preflight.thenCompose(job -> {
                if (job != null && job.status() != NetworkJobStatus.SUCCEEDED) return Async.failed(new IllegalStateException(job.message()));
                refreshRuntime(getNetworks(), instances);
                return lifecycleJobManager.executeMember(current, currentMember, instance, operation, initiator);
            });
        });
    }

    public synchronized Async<NetworkLifecycleJob> resumeLifecycle(String jobId, Collection<Instance> instances) {
        NetworkLifecycleJob job = lifecycleJobManager.getJob(jobId).orElseThrow(() -> new IllegalArgumentException("Network lifecycle job does not exist: " + jobId));
        NetworkDefinition current = networks.get(job.networkId());
        if (current == null) {
            return Async.failed(new IllegalArgumentException("Network no longer exists"));
        }
        if (!lifecycleJobManager.canResume(job, current)) {
            return Async.failed(new IllegalStateException("This operation is out of date. Refresh the network and start a new operation."));
        }
        return withMutationLock(current.networkId(), () -> {
            if (lifecycleJobManager.getJob(jobId).filter(job::equals).isEmpty() || !lifecycleJobManager.canResume(job, current)) {
                return Async.failed(new IllegalStateException("Network Operation Changed. Refresh Before Continuing"));
            }
            boolean starting = job.operation() == NetworkLifecycleOperation.START || job.operation() == NetworkLifecycleOperation.RESTART
                || job.operation() == NetworkLifecycleOperation.ROLLING_RESTART;
            Async<NetworkJob> preparation = starting ? prepareStartup(current, instances, "Network Recovery") : Async.completed(null);
            return preparation.thenCompose(prepared -> {
                if (prepared != null && prepared.status() != NetworkJobStatus.SUCCEEDED) return Async.failed(new IllegalStateException(prepared.message()));
                refreshRuntime(getNetworks(), instances);
                return lifecycleJobManager.resume(jobId, current, instances);
            }).thenCompose(updated -> {
                if (!NetworkManager.shouldRecoverLifecycle(updated, current)) return Async.completed(updated);
                return finalizeLifecycle(updated, instances).thenApply(unused -> updated);
            });
        });
    }

    public synchronized NetworkDiscoveryResult discover(NetworkDefinition network, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        return discoverObserved(network, instances, externalReservations);
    }

    private synchronized NetworkDiscoveryResult discoverObserved(NetworkDefinition network, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        NetworkDiscoveryResult discovery = discoveryService.discover(network, instances, getNetworks(), externalReservations);
        if (networks.containsKey(network.networkId())) {
            incidentManager.observeDiscovery(discovery);
        }
        return discovery;
    }

    public synchronized NetworkReconciliationPlan plan(NetworkDefinition network, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        return desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discover(network, instances, externalReservations)), secretStore);
    }

    public synchronized Async<NetworkJob> runJob(NetworkDefinition network, Collection<Instance> instances, Collection<PortReservation> externalReservations, NetworkJobType type, String initiator) {
        NetworkDefinition current = networks.get(network.networkId());
        if (current == null || current.revision() != network.revision()) {
            return Async.failed(new IllegalArgumentException("Network changed before the job started"));
        }
        if (type == NetworkJobType.RECONCILE && current.forwarding().needsRepair()) {
            return configurationTransaction.observeServerProperties(current, instances)
                    .thenCompose(unused -> prepareSecretRotation(current, instances))
                    .thenCompose(prepared -> runPreparedSecretRotation(prepared, instances, initiator)
                    .whenComplete((job, failure) -> {
                        if (failure != null) discardPreparedSecretRotation(prepared);
                    }));
        }
        Async<Void> secretReady = type == NetworkJobType.RECONCILE ? ensureForwardingSecret(current, instances) : Async.completed(null);
        return secretReady.thenCompose(unused -> withMutationLock(current.networkId(), () -> {
            synchronized (this) {
                NetworkDefinition latest = networks.get(current.networkId());
                if (latest == null || latest.revision() != current.revision()) {
                    return Async.failed(new IllegalArgumentException("Network changed before the job started"));
                }
            }
            Async<Void> observed = type == NetworkJobType.RECONCILE
                    ? configurationTransaction.observeServerProperties(current, instances) : Async.completed(null);
            return observed.thenCompose(ignored -> {
                NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(current, instances, externalReservations)), secretStore);
                return jobManager.execute(current, plan, instances, type, initiator);
            });
        }));
    }

    public Async<NetworkJob> renewServerEnrollment(NetworkDefinition network, String nodeId, Collection<Instance> instances, String initiator) {
        return withMutationLock(network.networkId(), () -> {
            NetworkDefinition current = getNetwork(network.networkId()).orElseThrow(() -> new IllegalStateException("Network Is Unavailable"));
            if (current.revision() != network.revision()) throw new IllegalStateException("Network Changed Before Server Enrollment Renewal");
            NetworkMember member = requireEnrollmentMember(current, nodeId, instances);
            NetworkEnrollment enrollment = secretStore.createEnrollment();
            NetworkReconciliationPlan plan = enrollmentPlan(current, member, enrollment, null);
            return configurationTransaction.prepare(plan, instances).thenCompose(prepared -> {
                requireEnrollmentDocuments(current, member, prepared);
                Map<String, String> context = Map.of("operation", "renew-enrollment", "nodeId", member.nodeId(),
                        "enrollmentPrevious", secretStore.saveRestoreValue(secretStore.resolveEnrollmentToken(current.networkId(), member.nodeId())),
                        "enrollmentProposed", secretStore.saveRestoreValue(enrollment.token()), "enrollmentMetadataPending", "true");
                return jobManager.executePrepared(current, prepared, instances, NetworkJobType.RECONCILE, initiator, context)
                        .thenApply(this::finishEnrollment);
            });
        });
    }

    private NetworkMember requireEnrollmentMember(NetworkDefinition network, String nodeId, Collection<Instance> instances) {
        NetworkMember member = network.members().stream().filter(value -> value.nodeId().equals(nodeId) && value.isManaged()
                && !value.isProxy() && value.resyncEnabled()).findFirst().orElseThrow(() -> new IllegalStateException("Choose A Managed ReSync Backend"));
        NetworkMember proxy = network.members().stream().filter(value -> value.isProxy() && value.isManaged()
                && value.instanceId().equals(network.proxyInstanceId())).findFirst().orElseThrow(() -> new IllegalStateException("A Managed Proxy Is Required"));
        if (!network.runtime().enabled()) throw new IllegalStateException("ReSync Network Is Disabled");
        Map<String, Instance> indexed = indexInstances(instances);
        for (NetworkMember selected : List.of(proxy, member)) {
            Instance instance = indexed.get(selected.instanceId());
            if (instance == null) throw new IllegalStateException("Managed Server " + selected.routeName() + " Is Unavailable");
            ServerBackend backend = instance.getBackend();
            if (backend == null || backend.getFileSystem() == null || !backend.getFileSystem().supportsAtomicWrites()) {
                throw new IllegalStateException("Safe Configuration Writes Are Unavailable For " + selected.routeName());
            }
        }
        return member;
    }

    private NetworkReconciliationPlan enrollmentPlan(NetworkDefinition network, NetworkMember member, NetworkEnrollment enrollment, String planId) {
        return new NetworkReconciliationPlan(planId, network.networkId(), network.revision(), 0, List.of(
                new NetworkConfigMutation(member.instanceId(), "plugins/.resync-network.properties", ConfigurationFormat.PROPERTIES,
                        "network.enrollment-token", "", enrollment.token(), true, true, "Renew Server Enrollment"),
                new NetworkConfigMutation(network.proxyInstanceId(), "plugins/resyncvelocity/network.properties", ConfigurationFormat.PROPERTIES,
                        "node." + member.nodeId() + ".enrollment-token-hash", "", enrollment.hash(), true, false, "Renew Server Enrollment")), List.of());
    }

    private void requireEnrollmentDocuments(NetworkDefinition network, NetworkMember member, NetworkPreparedPlan prepared) {
        NetworkConfigurationAdapter adapter = new NetworkConfigurationAdapters(new DesktopStructuredDocumentParser()).get(ConfigurationFormat.PROPERTIES);
        for (NetworkDocumentSnapshot document : prepared.documents().values()) {
            NetworkConfigurationAdapter.Reader reader = adapter.prepare(document.content());
            if (!document.exists() || !network.networkId().equals(reader.read("network.id")) || !"true".equalsIgnoreCase(reader.read("network.enabled"))) {
                throw new IllegalStateException("Managed ReSync Settings Do Not Match This Network");
            }
            if (document.key().instanceId().equals(member.instanceId()) && !member.nodeId().equals(reader.read("network.node-id"))) {
                throw new IllegalStateException("Managed ReSync Settings Do Not Match This Server");
            }
            if (document.key().instanceId().equals(network.proxyInstanceId())
                    && (!commaSeparated(reader.read("nodes")).contains(member.nodeId()) || !"BACKEND".equals(reader.read("node." + member.nodeId() + ".role")))) {
                throw new IllegalStateException("ReSync Hub Does Not Register This Backend");
            }
        }
    }

    private boolean enrollmentRenewal(NetworkJob job) {
        return "renew-enrollment".equals(job.context().get("operation"));
    }

    private NetworkJob finishEnrollment(NetworkJob job) {
        if (job.status() == NetworkJobStatus.ROLLED_BACK) return jobManager.completeEnrollmentMetadata(job.jobId());
        if (job.status() != NetworkJobStatus.SUCCEEDED || !"true".equals(job.context().get("enrollmentMetadataPending"))) return job;
        try {
            secretStore.replaceEnrollmentToken(job.networkId(), job.context().get("nodeId"),
                    secretStore.resolveRestoreValue(job.context().get("enrollmentPrevious")),
                    secretStore.resolveRestoreValue(job.context().get("enrollmentProposed")));
            return jobManager.completeEnrollmentMetadata(job.jobId());
        } catch (RuntimeException exception) {
            return jobManager.failCompletion(job.jobId(), "Server Enrollment Renewal Requires Recovery", exception);
        }
    }

    private Async<NetworkJob> resumeEnrollment(NetworkJob job, NetworkDefinition network, Collection<Instance> instances) {
        return withReviewedJob(job, () -> {
            if (getNetwork(network.networkId()).orElseThrow().revision() != job.networkRevision()) {
                throw new IllegalStateException("Network Changed Before Server Enrollment Recovery");
            }
            NetworkMember member = requireEnrollmentMember(network, job.context().get("nodeId"), instances);
            String token = secretStore.resolveRestoreValue(job.context().get("enrollmentProposed"));
            NetworkEnrollment enrollment = secretStore.enrollmentValue(token);
            return jobManager.resume(job.jobId(), network, enrollmentPlan(network, member, enrollment, job.jobId()), instances)
                    .thenApply(this::finishEnrollment);
        });
    }

    public synchronized Async<NetworkJob> resumeJob(String jobId, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        NetworkJob job = jobManager.getJob(jobId).orElseThrow(() -> new IllegalArgumentException("Network job does not exist: " + jobId));
        NetworkDefinition current = networks.get(job.networkId());
        if (current != null && job.type() == NetworkJobType.QUICK_CREATE
                && "true".equals(job.context().get("creationMetadataPending"))
                && "true".equals(job.context().get("creationConfigurationApplied"))
                && !job.context().getOrDefault("reproxyCreation", "").isBlank()) {
            NetworkDefinition candidate = creationCandidateFromContext(job.context());
            if (!current.equals(candidate)) return Async.failed(new IllegalStateException("Network Changed Before Address Recovery"));
            return withReviewedJob(job, () -> finishCreation(job, instances, null));
        }
        if (current == null && job.type() == NetworkJobType.QUICK_CREATE) {
            NetworkDefinition candidate = creationCandidateFromContext(job.context());
            List<Instance> snapshot = instances == null ? List.of() : instances.stream().filter(Objects::nonNull).toList();
            Set<String> selectedIds = candidate.members().stream().filter(NetworkMember::isManaged).map(NetworkMember::instanceId).collect(Collectors.toCollection(LinkedHashSet::new));
            return resolveProviderAllocations(instancesForIds(snapshot, selectedIds)).thenCompose(allocations -> resumeCreationJob(job, candidate, snapshot, externalReservations, allocations));
        }
        if (current == null) {
            return Async.failed(new IllegalArgumentException("Network no longer exists"));
        }
        if (enrollmentRenewal(job)) return resumeEnrollment(job, current, instances);
        if (job.type() == NetworkJobType.ROTATE_SECRET) {
            try {
                requireManagedServersStopped(current, instances, "Stop Every Managed Network Server Before Resuming Secret Rotation");
            } catch (RuntimeException exception) {
                return Async.failed(exception);
            }
        }
        if (job.type() == NetworkJobType.ATTACH) {
            NetworkMember member = memberFromAttachContext(job.context());
            Instance attached = indexInstances(instances).get(member.instanceId());
            return providerAllocationService.resolve(attached).thenCompose(allocation -> resumeExistingJob(job, current, instances, externalReservations, allocation));
        }
        return resumeExistingJob(job, current, instances, externalReservations, null);
    }

    private synchronized Async<NetworkJob> resumeExistingJob(NetworkJob job, NetworkDefinition reviewedNetwork, Collection<Instance> instances, Collection<PortReservation> externalReservations, NetworkProviderAllocation providerAllocation) {
        NetworkDefinition current = networks.get(reviewedNetwork.networkId());
        if (current == null || current.revision() != reviewedNetwork.revision()) {
            return Async.failed(new IllegalStateException("Network changed before job recovery"));
        }
        return withReviewedJob(job, () ->
                (job.type() == NetworkJobType.DETACH || job.type() == NetworkJobType.RECONCILE
                        ? configurationTransaction.observeServerProperties(current, instances) : Async.<Void>completed(null)).thenCompose(ignored -> {
            NetworkDefinition plannedNetwork = switch (job.type()) {
                case ATTACH -> attachCandidateFromContext(current, job.context());
                case ROUTING -> buildRoutingCandidate(current, routingGroupsFromContext(job.context()));
                case REALMS -> buildSharedDataCandidate(current, realmsFromContext(job.context()), featuresFromContext(job.context(), current.features()), sharedDataPolicyFromContext(job.context(), current.sharedDataPolicy()));
                case ROTATE_SECRET -> secretRotationCandidateFromContext(job.context());
                case ADOPT -> reSyncCandidateFromContext(job.context());
                default -> current;
            };
            if (job.type() == NetworkJobType.ATTACH) {
                NetworkMember member = memberFromAttachContext(job.context());
                validateProviderAllocation(member, indexInstances(instances).get(member.instanceId()), providerAllocation);
            }
            NetworkDiscoveryResult discovery = discoverObserved(plannedNetwork, instances, externalReservations);
            NetworkReconciliationPlan plan = switch (job.type()) {
                case DETACH -> detachPlanner.plan(DesktopNetworkPlanInput.from(discovery), job.context().getOrDefault("instanceId", ""),
                        restorePointFromContext(job.context()), entry -> entry.sensitive() ? secretStore.resolveRestoreValue(entry.value()) : entry.value());
                case DELETE -> detachPlanner.planDissolve(DesktopNetworkPlanInput.from(discovery));
                case ROUTING -> routingPlan(current, plannedNetwork, instances, externalReservations);
                default -> desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discovery), secretStore);
            };
            return jobManager.resume(job.jobId(), plannedNetwork, plan, instances).thenCompose(updated -> {
                if (updated.type() == NetworkJobType.ROTATE_SECRET && updated.status() == NetworkJobStatus.ROLLED_BACK) {
                    deleteUnusedSecret(updated.context().getOrDefault("newSecretReference", ""));
                    return Async.completed(updated);
                }
                if (updated.status() != NetworkJobStatus.SUCCEEDED) {
                    return Async.completed(updated);
                }
                if (updated.type() == NetworkJobType.DETACH) {
                    return finalizeDetach(updated, instances).thenApply(unused -> updated);
                }
                if (updated.type() == NetworkJobType.ATTACH) {
                    return finalizeAttach(updated, instances).thenApply(unused -> updated);
                }
                if (updated.type() == NetworkJobType.ROUTING) {
                    return finalizeRouting(updated, instances).thenApply(unused -> updated);
                }
                if (updated.type() == NetworkJobType.REALMS) {
                    return finalizeRealms(updated, instances).thenApply(unused -> updated);
                }
                if (updated.type() == NetworkJobType.ADOPT) {
                    return finalizeReSync(updated, instances).thenApply(unused -> updated);
                }
                if (updated.type() == NetworkJobType.ROTATE_SECRET) {
                    return finalizeSecretRotation(updated, instances).thenApply(unused -> updated);
                }
                if (updated.type() == NetworkJobType.DELETE) {
                    return finalizeDissolve(updated, instances).thenApply(unused -> updated);
                }
                return Async.completed(updated);
            });
        }));
    }

    private synchronized Async<NetworkJob> resumeCreationJob(NetworkJob job, NetworkDefinition candidate, Collection<Instance> instances, Collection<PortReservation> externalReservations, Map<String, NetworkProviderAllocation> providerAllocations) {
        validateProviderAllocations(candidate, instances, providerAllocations);
        return withReviewedJob(job, () -> {
            if (getNetwork(candidate.networkId()).isPresent()) return Async.failed(new IllegalStateException("Network Was Already Created"));
            NetworkReconciliationPlan plan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(candidate, instances, externalReservations)), secretStore);
            return NetworkPortChecks.requireAvailable(candidate, indexInstances(instances), true)
                    .thenCompose(unused -> jobManager.resume(job.jobId(), candidate, plan, instances)).thenCompose(updated -> updated.status() == NetworkJobStatus.SUCCEEDED
                    || updated.status() == NetworkJobStatus.RUNNING && "true".equals(updated.context().get("creationConfigurationApplied"))
                    ? finishCreation(updated, instances, null) : Async.completed(updated));
        });
    }

    public synchronized Async<NetworkJob> rollbackJob(String jobId, Collection<Instance> instances) {
        NetworkJob job = jobManager.getJob(jobId).orElseThrow(() -> new IllegalArgumentException("Network job does not exist: " + jobId));
        NetworkDefinition network = networks.get(job.networkId());
        if (job.type() == NetworkJobType.QUICK_CREATE) {
            try {
                NetworkDefinition candidate = creationCandidateFromContext(job.context());
                List<InstanceBinding> bindings = restoreCreationBindings(candidate, instances, job.context().getOrDefault("bindings", ""));
                return withReviewedJob(job, () -> rollbackCreationJob(job, candidate, bindings, instances));
            } catch (RuntimeException failure) {
                return Async.failed(failure);
            }
        }
        if (network == null) {
            return Async.failed(new IllegalArgumentException("Network no longer exists"));
        }
        if (enrollmentRenewal(job)) {
            if (job.status() == NetworkJobStatus.SUCCEEDED) return Async.failed(new IllegalStateException("Renewed Server Enrollment Requires A New Renewal To Change"));
            String proposed = secretStore.resolveRestoreValue(job.context().get("enrollmentProposed"));
            if (proposed.equals(secretStore.resolveEnrollmentToken(job.networkId(), job.context().get("nodeId")))) {
                return Async.failed(new IllegalStateException("Resume Server Enrollment Renewal To Complete Its Saved Settings"));
            }
            return withReviewedJob(job, () -> jobManager.rollback(jobId, instances).thenApply(this::finishEnrollment));
        }
        if (job.type() == NetworkJobType.DETACH && network.members().stream().noneMatch(member -> member.instanceId().equals(job.context().getOrDefault("instanceId", "")))) {
            return Async.failed(new IllegalStateException("Completed detach cannot be rolled back into network membership"));
        }
        if (job.type() == NetworkJobType.ATTACH && network.members().stream().anyMatch(member -> member.instanceId().equals(job.context().getOrDefault("instanceId", "")))) {
            return Async.failed(new IllegalStateException("Completed attach cannot be rolled back out of network membership"));
        }
        if (job.type() == NetworkJobType.ROUTING && network.revision() == job.networkRevision()) {
            return Async.failed(new IllegalStateException("Completed routing changes cannot be rolled back without a new routing revision"));
        }
        if (job.type() == NetworkJobType.REALMS && network.revision() == job.networkRevision()) {
            return Async.failed(new IllegalStateException("Completed realm changes cannot be rolled back without a new realm revision"));
        }
        if (job.type() == NetworkJobType.ROTATE_SECRET && network.revision() == job.networkRevision()) {
            return Async.failed(new IllegalStateException("Completed secret rotation cannot be rolled back without a new rotation"));
        }
        if (job.type() == NetworkJobType.ROTATE_SECRET) {
            try {
                requireManagedServersStopped(network, instances, "Stop Every Managed Network Server Before Rolling Back Secret Rotation");
            } catch (RuntimeException exception) {
                return Async.failed(exception);
            }
        }
        return withReviewedJob(job, () -> jobManager.rollback(jobId, instances).thenCompose(updated -> {
            if (updated.status() == NetworkJobStatus.ROLLED_BACK && updated.type() == NetworkJobType.ROTATE_SECRET) {
                deleteUnusedSecret(updated.context().getOrDefault("newSecretReference", ""));
            }
            if (updated.status() == NetworkJobStatus.ROLLED_BACK && updated.type() == NetworkJobType.REALMS) {
                return reloadReSyncBackends(network, instances).thenApply(unused -> updated);
            }
            return Async.completed(updated);
        }));
    }

    public void reserveSavedRecovery() {
        selectingSavedRecovery = true;
    }

    public Async<Void> recoverCompletedJobs(Collection<Instance> instances) {
        ensureCatalogLoaded();
        recoveryInstances = instances;
        if (!loadError.isBlank()) reload();
        if (!loadError.isBlank()) {
            selectingSavedRecovery = false;
            return Async.failed(new IllegalStateException(loadError));
        }
        List<NetworkJob> jobs = jobManager.recoveryJobs(null, this::shouldRecoverSavedJob);
        List<NetworkLifecycleJob> lifecycle = lifecycleJobManager.recoveryJobs(null,
                job -> NetworkManager.shouldRecoverLifecycle(job, networkCatalog.byId().get(job.networkId())));
        StartupTiming.mark("remotely.network-recovery.jobs." + jobs.size());
        StartupTiming.mark("remotely.network-recovery.lifecycle." + lifecycle.size());
        if (jobs.isEmpty() && lifecycle.isEmpty()) {
            selectingSavedRecovery = false;
            recoverReleasedNetworks();
            return Async.completed(null);
        }
        RecoveryInventory inventory = RecoveryInventory.from(instances);
        Map<String, List<Supplier<Async<Void>>>> byNetwork = new LinkedHashMap<>();
        for (NetworkJob job : jobs) {
            byNetwork.computeIfAbsent(job.networkId(), ignored -> new ArrayList<>()).add(() -> recoverCompletedJob(job, inventory));
        }
        for (NetworkLifecycleJob job : lifecycle) {
            byNetwork.computeIfAbsent(job.networkId(), ignored -> new ArrayList<>()).add(() -> recoverCompletedLifecycleJob(job, inventory));
        }
        recoveringSavedNetworks.addAll(byNetwork.keySet());
        selectingSavedRecovery = false;
        List<Async<Throwable>> scopes = new ArrayList<>();
        byNetwork.forEach((networkId, recovery) -> scopes.add(recoverNetwork(recovery).handle((ignored, failure) -> {
            recoveringSavedNetworks.remove(networkId);
            recoverReleasedNetworks();
            return failure;
        })));
        return Async.allOf(scopes.toArray(Async[]::new)).thenRun(() ->
                requireRecoverySuccess(scopes.stream().map(Async::value).filter(Objects::nonNull).toList()));
    }

    private synchronized void recoverReleasedNetworks() {
        if (closed || releasedNetworks.isEmpty() || recoveryInstances == null || selectingSavedRecovery || !recoveringSavedNetworks.isEmpty() || !loadError.isBlank()) return;
        synchronized (mutationGuard) {
            if (!mutationLocks.isEmpty() || !catalogChanges.isEmpty()) return;
        }
        for (String id : Set.copyOf(releasedNetworks)) {
            releasedNetworks.remove(id);
            List<NetworkJob> jobs = jobManager.recoveryJobs(id, jobManager::pendingMetadata);
            List<NetworkLifecycleJob> lifecycle = lifecycleJobManager.recoveryJobs(id, lifecycleJobManager::pendingMetadata);
            if (jobs.isEmpty() && lifecycle.isEmpty()) continue;
            reload(Set.of(repository.getDirectory().resolve(id + ".json")));
            if (!loadError.isBlank()) return;
            RecoveryInventory inventory = RecoveryInventory.from(recoveryInstances);
            List<Supplier<Async<Void>>> recovery = new ArrayList<>();
            for (NetworkJob job : jobs) {
                if (shouldRecoverSavedJob(job)) recovery.add(() -> recoverCompletedJob(job, inventory));
            }
            for (NetworkLifecycleJob job : lifecycle) {
                if (NetworkManager.shouldRecoverLifecycle(job, networks.get(id))) recovery.add(() -> recoverCompletedLifecycleJob(job, inventory));
            }
            if (recovery.isEmpty()) continue;
            recoveringSavedNetworks.add(id);
            recoverNetwork(recovery).whenComplete((unused, failure) -> {
                recoveringSavedNetworks.remove(id);
                if (failure != null) ReLog.logger(LogTypes.NETWORK).component(DesktopNetworkManager.class).warn("Saved Network Recovery Did Not Finish", failure);
                recoverReleasedNetworks();
            });
            return;
        }
    }

    private Async<Void> recoverNetwork(List<Supplier<Async<Void>>> jobs) {
        List<Throwable> failures = new ArrayList<>();
        Async<Void> recovery = Async.completed(null);
        for (Supplier<Async<Void>> job : jobs) {
            recovery = recovery.thenCompose(ignored -> job.get()).handle((ignored, failure) -> {
                if (failure != null) failures.add(failure);
                return null;
            });
        }
        return recovery.thenRun(() -> requireRecoverySuccess(failures));
    }

    private static void requireRecoverySuccess(List<Throwable> failures) {
        if (failures.isEmpty()) return;
        IllegalStateException failure = new IllegalStateException("Saved Network Recovery Did Not Finish", failures.getFirst());
        failures.stream().skip(1).forEach(failure::addSuppressed);
        throw failure;
    }

    private boolean shouldRecoverSavedJob(NetworkJob job) {
        if (job.type() == NetworkJobType.DELETE && NetworkJobManager.completedFinalization(job)) return false;
        return shouldRecoverCompleted(job);
    }

    public Async<Void> recoverReleasedBindings(Collection<Instance> instances) {
        ensureCatalogLoaded();
        if (instances == null || !loadError.isBlank()) return Async.completed(null);
        Map<String, Set<String>> orphans = new LinkedHashMap<>();
        NetworkCatalog catalog = networkCatalog;
        for (Instance instance : instances) {
            if (instance == null || !instance.isNetworkMember() || catalog.byId().containsKey(instance.getNetworkId())
                    || catalog.byInstanceId().containsKey(instance.getInstanceId())) continue;
            orphans.computeIfAbsent(instance.getNetworkId(), ignored -> new LinkedHashSet<>()).add(instance.getInstanceId());
        }
        if (orphans.isEmpty()) return Async.completed(null);
        RecoveryInventory inventory = RecoveryInventory.from(instances);
        List<Throwable> failures = new ArrayList<>();
        Async<Void> recovery = Async.completed(null);
        for (var orphan : orphans.entrySet()) {
            List<NetworkJob> dissolves = jobManager.recoveryJobs(orphan.getKey(), job -> job.type() == NetworkJobType.DELETE
                    && NetworkJobManager.completedFinalization(job)
                    && commaSeparated(job.context().get("memberIds")).stream().anyMatch(orphan.getValue()::contains));
            for (NetworkJob job : dissolves) {
                recovery = recovery.thenCompose(ignored -> withMutationLock(job.networkId(), "", true, () -> {
                    if (getNetwork(job.networkId()).isPresent() || jobManager.getJob(job.jobId()).filter(job::equals).isEmpty()) return Async.completed(null);
                    requireRecoveryTargets(job, null, inventory);
                    return finalizeDissolve(job, inventory.available().values());
                })).handle((ignored, failure) -> {
                    if (failure != null) failures.add(failure);
                    return null;
                });
            }
        }
        return recovery.thenRun(() -> requireRecoverySuccess(failures));
    }

    private boolean shouldRecoverCompleted(NetworkJob job) {
        NetworkDefinition network = networkCatalog.byId().get(job.networkId());
        if (enrollmentRenewal(job) || job.type() == NetworkJobType.QUICK_CREATE) return true;
        if (job.type() == NetworkJobType.DELETE) return network == null || network.revision() == job.networkRevision();
        if (network == null) return false;
        if (job.type() == NetworkJobType.DETACH) {
            String instanceId = job.context().getOrDefault("instanceId", "");
            boolean member = network.members().stream().anyMatch(value -> value.instanceId().equals(instanceId));
            return network.revision() == job.networkRevision() && member || network.revision() == job.networkRevision() + 1 && !member;
        }
        return network.revision() == job.networkRevision() || network.revision() + 1 == job.networkRevision();
    }

    private void requireSavedRecovery(String networkId) {
        boolean selecting = selectingSavedRecovery;
        boolean checking = selecting || ownership.following(networkId) || releasedNetworks.contains(networkId);
        if (recoveringSavedNetworks.contains(networkId) || checking && (!jobManager.recoveryJobs(networkId,
                job -> (selecting || jobManager.pendingMetadata(job)) && shouldRecoverSavedJob(job)).isEmpty()
                || !lifecycleJobManager.recoveryJobs(networkId, job -> (selecting || lifecycleJobManager.pendingMetadata(job))
                && NetworkManager.shouldRecoverLifecycle(job, networkCatalog.byId().get(networkId))).isEmpty())) {
            throw new IllegalStateException("Saved Network Recovery Is Still In Progress");
        }
    }

    private Async<Void> recoverCompletedJob(NetworkJob job, RecoveryInventory inventory) {
        try (var ignored = Profiler.scope("remotely.network.finalization.recovery-dispatch")) {
            return profileFinalization("remotely.network.finalization.recovery", () -> dispatchCompletedJob(job, inventory));
        }
    }

    private Async<Void> dispatchCompletedJob(NetworkJob job, RecoveryInventory inventory) {
        boolean enrollment = enrollmentRenewal(job) && "true".equals(job.context().get("enrollmentMetadataPending"));
        return withMutationLock(job.networkId(), enrollment ? job.jobId() : "", true, () -> {
            NetworkJob current = jobManager.getJob(job.jobId()).orElse(null);
            if (!job.equals(current) || !shouldRecoverCompleted(job)) return Async.completed(null);
            NetworkDefinition network = getNetwork(job.networkId()).orElse(null);
            if (enrollment) {
                if (network == null || network.revision() != job.networkRevision()) return Async.failed(new IllegalStateException("Network Changed Before Server Enrollment Recovery"));
                NetworkJob recovered = finishEnrollment(job);
                return recovered.status() == NetworkJobStatus.SUCCEEDED || recovered.status() == NetworkJobStatus.ROLLED_BACK
                        ? Async.completed(null) : Async.failed(new IllegalStateException(recovered.message()));
            }
            Collection<Instance> instances = inventory.available().values();
            if (job.type() == NetworkJobType.QUICK_CREATE) {
                boolean dissolved = jobManager.getJobs(job.networkId()).stream().anyMatch(value -> value.type() == NetworkJobType.DELETE
                        && value.status() == NetworkJobStatus.SUCCEEDED && "dissolve".equals(value.context().get("operation")));
                if (dissolved || network != null && network.revision() > job.networkRevision()) {
                    jobManager.completeCreationMetadata(job.jobId());
                    return Async.completed(null);
                }
                requireRecoveryTargets(job, network, inventory);
                return finalizeCreation(job, instances);
            }
            requireRecoveryTargets(job, network, inventory);
            return switch (job.type()) {
                case DELETE -> finalizeDissolve(job, instances);
                case DETACH -> finalizeDetach(job, instances);
                case ATTACH -> finalizeAttach(job, instances);
                case ROUTING -> finalizeRouting(job, instances);
                case REALMS -> finalizeRealms(job, instances);
                case ADOPT -> finalizeReSync(job, instances);
                case ROTATE_SECRET -> finalizeSecretRotation(job, instances);
                default -> Async.completed(null);
            };
        });
    }

    private void requireRecoveryTargets(NetworkJob job, NetworkDefinition network, RecoveryInventory inventory) {
        if (inventory.ambiguous().isEmpty()) return;
        Set<String> ids = new LinkedHashSet<>();
        if (network != null) network.members().forEach(member -> ids.add(member.instanceId()));
        String contextKey = switch (job.type()) {
            case DELETE -> "removedNetwork";
            case ADOPT, ATTACH -> "candidate";
            case QUICK_CREATE, ROTATE_SECRET -> "network";
            default -> "";
        };
        String encoded = contextKey.isBlank() ? "" : job.context().getOrDefault(contextKey, "");
        if (!encoded.isBlank()) {
            GSON.fromJson(encoded, NetworkDefinition.class).migrated().members().forEach(member -> ids.add(member.instanceId()));
        }
        switch (job.type()) {
            case ATTACH, DETACH -> ids.add(job.context().getOrDefault("instanceId", ""));
            case QUICK_CREATE -> job.documents().forEach(document -> ids.add(document.key().instanceId()));
            case DELETE -> ids.addAll(commaSeparated(job.context().get("memberIds")));
            default -> { }
        }
        inventory.requireUnambiguous(job.networkId(), ids);
    }

    private Async<Void> recoverCompletedLifecycleJob(NetworkLifecycleJob job, RecoveryInventory inventory) {
        try (var ignored = Profiler.scope("remotely.network.lifecycle-finalization.recovery-dispatch")) {
            return profileFinalization("remotely.network.lifecycle-finalization.recovery", () -> dispatchCompletedLifecycleJob(job, inventory));
        }
    }

    private Async<Void> dispatchCompletedLifecycleJob(NetworkLifecycleJob job, RecoveryInventory inventory) {
        NetworkDefinition network = getNetwork(job.networkId()).orElse(null);
        return NetworkManager.shouldRecoverLifecycle(job, network) ? withMutationLock(job.networkId(), "", true, () -> {
            if (lifecycleJobManager.getJob(job.jobId()).filter(job::equals).isEmpty()) return Async.completed(null);
            NetworkDefinition current = getNetwork(job.networkId()).orElse(null);
            if (!NetworkManager.shouldRecoverLifecycle(job, current)) return Async.completed(null);
            inventory.requireUnambiguous(job.networkId(), current.members().stream().map(NetworkMember::instanceId).toList());
            return finalizeLifecycle(job, inventory.available().values());
        }) : Async.completed(null);
    }

    public Async<NetworkPreparedPlan> prepare(NetworkReconciliationPlan plan, Collection<Instance> instances) {
        return configurationTransaction.prepare(plan, instances);
    }

    public synchronized Async<NetworkJob> runPreparedJob(NetworkPreparedPlan prepared, Collection<Instance> instances, NetworkJobType type, String initiator) {
        NetworkDefinition current = networks.get(prepared.plan().networkId());
        if (current == null) {
            return Async.failed(new IllegalArgumentException("Network no longer exists"));
        }
        return withMutationLock(current.networkId(), () -> jobManager.executePrepared(current, prepared, instances, type, initiator));
    }

    public synchronized List<NetworkValidationIssue> reconcileInstanceBindings(Collection<Instance> instances) {
        ensureCatalogLoaded();
        if (instances == null || closed || selectingSavedRecovery || !loadError.isBlank()) {
            return List.of();
        }
        recoveryInstances = instances;
        recoverReleasedNetworks();
        RecoveryInventory inventory = RecoveryInventory.from(instances);
        List<NetworkValidationIssue> issues = new ArrayList<>();
        Map<String, List<NetworkMember>> updates = new LinkedHashMap<>();
        inventory.ambiguous().forEach((id, matches) -> {
            if (getNetworkForInstance(id).isPresent() || matches.stream().anyMatch(Instance::isNetworkMember)) {
                issues.add(new NetworkValidationIssue(NetworkValidationIssue.Severity.WARNING, "binding.identity.ambiguous", id, "Duplicate Network Server Identity"));
            }
        });
        for (Instance instance : inventory.available().values()) {
            Optional<NetworkDefinition> owner = getNetworkForInstance(instance.getInstanceId());
            if (owner.isEmpty()) {
                if (instance.isNetworkMember()) {
                    issues.add(new NetworkValidationIssue(NetworkValidationIssue.Severity.WARNING, "binding.owner.unavailable", instance.getInstanceId(), "Kept The Saved Membership While Its Network Is Unavailable"));
                }
                continue;
            }
            NetworkDefinition network = owner.get();
            if (recoveringSavedNetworks.contains(network.networkId()) || ownership.owns(network.networkId())) continue;
            if (network.networkId().equals(instance.getNetworkId()) && instance.getNetworkRevision() > network.revision()) {
                issues.add(new NetworkValidationIssue(NetworkValidationIssue.Severity.WARNING, "binding.revision.newer", instance.getInstanceId(), "Kept Newer Network Membership"));
                continue;
            }
            NetworkMember member = network.members().stream().filter(candidate -> candidate.instanceId().equals(instance.getInstanceId())).findFirst().orElseThrow();
            if (!network.networkId().equals(instance.getNetworkId()) || !member.nodeId().equals(instance.getNetworkNodeId()) || network.revision() != instance.getNetworkRevision()) {
                updates.computeIfAbsent(network.networkId(), ignored -> new ArrayList<>()).add(member);
            }
        }
        updates.forEach((id, members) -> {
            NetworkDefinition network = networks.get(id);
            ownership.run(id, true, () -> {
                requireCurrent(id, network);
                List<Async<Void>> saves = new ArrayList<>();
                for (NetworkMember member : members) {
                    Instance instance = inventory.available().get(member.instanceId());
                    String previousId = instance.getNetworkId();
                    Supplier<Async<Void>> update = () -> {
                        InstanceBinding previous = new InstanceBinding(instance, previousId, instance.getNetworkNodeId(), instance.getNetworkRevision());
                        instance.bindNetwork(id, member.nodeId(), network.revision());
                        issues.add(new NetworkValidationIssue(NetworkValidationIssue.Severity.INFO, "binding.reconciled", member.instanceId(), "Updated network binding to revision " + network.revision()));
                        return save(instance).whenComplete((unused, failure) -> {
                            if (failure != null && id.equals(instance.getNetworkId()) && member.nodeId().equals(instance.getNetworkNodeId())
                                    && network.revision() == instance.getNetworkRevision()) previous.restore();
                        });
                    };
                    saves.add(!id.equals(previousId) && NetworkJob.isUuid(previousId) ? ownership.run(previousId, true, update) : update.get());
                }
                return awaitBindings(saves);
            }).whenComplete((unused, failure) -> {
                if (failure != null) ReLog.logger(LogTypes.NETWORK).component(DesktopNetworkManager.class).warn("Could Not Update Network Membership", failure);
            });
        });
        refreshRuntime(getNetworks(), inventory.available());
        return List.copyOf(issues);
    }

    @Override
    public boolean editorAvailable() {
        return true;
    }

    @Override
    public ReSyncFrameTransport editorTransport(String networkId, String nodeId) {
        return runtimeMonitor.editorTransport(networkId, nodeId);
    }

    public NetworkRuntimeSnapshot getRuntimeSnapshot(String networkId) {
        NetworkDefinition network = networkCatalog.byId().get(networkId);
        return network == null ? NetworkRuntimeSnapshot.disabled(networkId) : runtimeMonitor.snapshot(network);
    }

    public List<NetworkIncident> getIncidents(String networkId) {
        return incidentManager.incidents(networkId);
    }

    public int getOpenIncidentCount(String networkId) {
        return incidentManager.openCount(networkId);
    }

    public Map<String, Integer> getTransferFailureHeat(String networkId) {
        return incidentManager.transferFailureHeat(networkId);
    }

    public void addRuntimeListener(Consumer<NetworkRuntimeSnapshot> listener) {
        runtimeMonitor.addListener(listener);
    }

    public void removeRuntimeListener(Consumer<NetworkRuntimeSnapshot> listener) {
        runtimeMonitor.removeListener(listener);
    }

    public void addRuntimeEventListener(Consumer<NetworkEvent> listener) {
        runtimeMonitor.addEventListener(listener);
    }

    public void removeRuntimeEventListener(Consumer<NetworkEvent> listener) {
        runtimeMonitor.removeEventListener(listener);
    }

    public Async<Void> setRuntimeNodeMode(String networkId, String nodeId, NetworkRuntimeNodeStatus status) {
        return runtimeMonitor.setNodeMode(networkId, nodeId, NetworkNodeStatus.valueOf(status.name()));
    }

    public Async<Void> executeRuntimeProxyCommand(String networkId, String command) {
        return runtimeMonitor.executeProxyCommand(networkId, command);
    }

    public Async<Void> broadcastRuntimeMessage(String networkId, String message) {
        return runtimeMonitor.broadcast(networkId, message);
    }

    public Async<List<NetworkSnapshotMetadata>> listRuntimeSnapshots(String networkId, UUID playerId, int limit) {
        return runtimeMonitor.listSnapshots(networkId, playerId, limit);
    }

    public Async<List<NetworkSnapshotMetadata>> listRuntimeSnapshots(String networkId, UUID playerId, int offset, int limit) {
        return runtimeMonitor.listSnapshots(networkId, playerId, offset, limit);
    }

    public Async<NetworkSnapshotMetadata> readRuntimeSnapshot(String networkId, String snapshotId) {
        return runtimeMonitor.readSnapshot(networkId, snapshotId);
    }

    public Async<NetworkSnapshotMetadata> pinRuntimeSnapshot(String networkId, String snapshotId, boolean pinned) {
        return runtimeMonitor.pinSnapshot(networkId, snapshotId, pinned);
    }

    public Async<PlayerTransfer> restoreRuntimeSnapshot(String networkId, String snapshotId, String targetNodeId) {
        return runtimeMonitor.restoreSnapshot(networkId, snapshotId, targetNodeId);
    }

    private void observeRuntimeIncidents(NetworkRuntimeSnapshot snapshot) {
        NetworkDefinition network;
        synchronized (this) {
            network = networks.get(snapshot.networkId());
        }
        if (network != null) {
            incidentManager.observeRuntime(network, snapshot);
        }
    }

    private void observeRuntimeEvent(NetworkEvent event) {
        NetworkDefinition network;
        synchronized (this) {
            network = networks.get(event.networkId());
        }
        if (network != null) {
            incidentManager.observeEvent(network, event);
        }
    }

    public void close() {
        synchronized (this) {
            closed = true;
            metadataEpoch++;
        }
        stopCatalogWatch.run();
        stopJobWatch.run();
        runtimeMonitor.close();
        synchronized (runtimeEndpointLock) {
            runtimeEndpoints = Map.of();
        }
        if (ownsRuntimeScheduler && runtimeScheduler instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }

    public void addListener(Consumer<List<NetworkDefinition>> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Consumer<List<NetworkDefinition>> listener) {
        listeners.remove(listener);
    }

    private void validateGlobalMembership(List<NetworkDefinition> candidates, String replacingNetworkId) {
        Map<String, String> ownership = new LinkedHashMap<>();
        for (NetworkDefinition existing : networks.values()) {
            if (existing.networkId().equals(replacingNetworkId)) {
                continue;
            }
            existing.members().forEach(member -> ownership.put(member.instanceId(), existing.networkId()));
        }
        for (NetworkDefinition candidate : candidates) {
            for (NetworkMember member : candidate.members()) {
                String owner = ownership.putIfAbsent(member.instanceId(), candidate.networkId());
                if (owner != null && !owner.equals(candidate.networkId())) {
                    throw new IllegalArgumentException("Instance " + member.instanceId() + " belongs to multiple networks");
                }
            }
        }
    }

    private void notifyListeners() {
        List<NetworkDefinition> snapshot = networks.values().stream().sorted(Comparator.comparing(NetworkDefinition::name, String.CASE_INSENSITIVE_ORDER)).toList();
        Map<String, NetworkDefinition> byInstanceId = new LinkedHashMap<>();
        LinkedHashSet<String> conflicts = new LinkedHashSet<>();
        for (NetworkDefinition network : snapshot) {
            for (NetworkMember member : network.members()) {
                NetworkDefinition owner = byInstanceId.putIfAbsent(member.instanceId(), network);
                if (owner != null && owner != network) conflicts.add(member.instanceId());
            }
        }
        if (!conflicts.isEmpty()) {
            conflicts.forEach(byInstanceId::remove);
            loadError = "Instance " + conflicts.getFirst() + " belongs to multiple networks";
        }
        networkCatalog = new NetworkCatalog(snapshot, Map.copyOf(networks), Map.copyOf(byInstanceId));
        refreshRuntime(loadError.isBlank() ? snapshot : List.of(), runtimeInstances);
        notifyNetworkViews();
    }

    private synchronized void notifyNetworkViews() {
        if (closed || notifyingViews) return;
        notifyingViews = true;
        try {
            List<NetworkDefinition> snapshot = networkCatalog.networks();
            for (Consumer<List<NetworkDefinition>> listener : List.copyOf(listeners)) {
                try {
                    listener.accept(snapshot);
                } catch (RuntimeException failure) {
                    ReLog.logger(LogTypes.NETWORK).component(DesktopNetworkManager.class).warn("Network List Update Failed", failure);
                }
            }
        } finally {
            notifyingViews = false;
        }
    }

    private NetworkDefinition buildAdoptedNetwork(String name, NetworkAdoptionReport report, Map<String, Instance> instancesById, String secretReference, Map<String, NetworkProviderAllocation> providerAllocations) {
        Instance proxy = instancesById.get(report.proxyInstanceId());
        NetworkProviderAllocation proxyAllocation = providerAllocations.get(proxy.getInstanceId());
        boolean providerManagedProxy = providerAllocationService.isProviderManaged(proxy);
        if (providerManagedProxy && proxyAllocation == null) {
            throw new IllegalStateException("Provider Allocation Is Required For " + proxy.getName());
        }
        String proxyScope = providerManagedProxy ? proxyAllocation.hostScope() : NetworkHostScope.resolve(proxy);
        String proxyAddress = providerManagedProxy ? proxyAllocation.address() : report.bindAddress();
        int entryPort = providerManagedProxy ? proxyAllocation.port() : report.entryPort();
        NetworkMember proxyMember = new NetworkMember(proxy.getInstanceId(), UUID.randomUUID().toString(), "proxy", NetworkMemberRole.PROXY, proxyScope, proxyAddress, entryPort, 0, false);
        List<NetworkMember> members = new ArrayList<>();
        members.add(proxyMember);
        Set<String> providerEndpoints = new LinkedHashSet<>();
        if (providerManagedProxy) {
            providerEndpoints.add(proxyScope + ":" + entryPort);
        }
        Set<String> fallbackRoutes = new LinkedHashSet<>(report.fallbackRoutes());
        for (NetworkAdoptionRoute route : report.routes()) {
            NetworkMemberRole role = fallbackRoutes.contains(route.routeName()) && fallbackRoutes.stream().findFirst().orElse("").equals(route.routeName()) ? NetworkMemberRole.LOBBY : NetworkMemberRole.GAMEPLAY;
            if (route.management() == NetworkMemberManagement.EXTERNAL) {
                String hostScope = loopbackAddress(route.address()) ? proxyScope : "external:" + route.address().toLowerCase(Locale.ROOT);
                members.add(new NetworkMember(route.instanceId(), UUID.randomUUID().toString(), route.routeName(), role, hostScope, route.address(), route.port(), 0, false, NetworkMemberManagement.EXTERNAL));
                continue;
            }
            Instance backend = instancesById.get(route.instanceId());
            if (backend == null || backend.isProxyServer() || getNetworkForInstance(backend.getInstanceId()).isPresent()) {
                throw new IllegalStateException("Adoption backend is unavailable: " + route.routeName());
            }
            if (providerAllocationService.isProviderManaged(backend)) {
                NetworkProviderAllocation allocation = providerAllocations.get(backend.getInstanceId());
                if (allocation == null) {
                    throw new IllegalStateException("Provider Allocation Is Required For " + route.routeName());
                }
                if (!providerEndpoints.add(allocation.hostScope() + ":" + allocation.port())) {
                    throw new IllegalStateException("Provider Allocation Is Used More Than Once: " + allocation.address() + ":" + allocation.port());
                }
                members.add(new NetworkMember(backend.getInstanceId(), UUID.randomUUID().toString(), route.routeName(), role, allocation.hostScope(), allocation.address(), allocation.port(), 0, false));
                continue;
            }
            members.add(new NetworkMember(backend.getInstanceId(), UUID.randomUUID().toString(), route.routeName(), role, NetworkHostScope.resolve(backend), route.address(), route.port(), 0, false));
        }
        NetworkForwardingPolicy forwarding = new NetworkForwardingPolicy(report.forwardingMode(), report.proxyOnlineMode(), secretReference, false);
        NetworkDefinition base = NetworkDefinition.create(name == null || name.isBlank() ? proxy.getName() + " Network" : name, proxy.getInstanceId(), forwarding, List.of(new NetworkEntryPoint("primary", report.bindAddress(), entryPort, report.forcedHosts().keySet())), members);
        Map<String, NetworkMember> membersByRoute = members.stream().filter(member -> !member.isProxy()).collect(Collectors.toMap(NetworkMember::routeName, member -> member));
        List<RoutingGroup> groups = adoptedRoutingGroups(report, membersByRoute);
        NetworkDesiredState desiredState = isStopped(proxy) ? NetworkDesiredState.STOPPED : NetworkDesiredState.RUNNING;
        Map<String, Boolean> features = Map.of(
            NetworkDefinition.FEATURE_RUNTIME, false,
            NetworkDefinition.FEATURE_PRESENCE, false,
            NetworkDefinition.FEATURE_SHARED_STATE, false,
            NetworkDefinition.FEATURE_FLOW_EVENTS, false,
            NetworkDefinition.FEATURE_SHARED_CHAT, false,
            NetworkDefinition.FEATURE_SHARED_RESOURCES, false,
            NetworkDefinition.FEATURE_PATH_SYNC, false
        );
        return new NetworkDefinition(base.schemaVersion(), base.networkId(), base.name(), base.revision(), base.proxyInstanceId(), desiredState, base.forwarding(), base.entryPoints(), base.members(), groups, List.of(), NetworkRuntimePolicy.disabled(), features, base.sharedDataPolicy(), base.createdAt(), base.updatedAt());
    }

    private List<RoutingGroup> adoptedRoutingGroups(NetworkAdoptionReport report, Map<String, NetworkMember> membersByRoute) {
        List<RoutingGroup> groups = new ArrayList<>();
        List<String> fallbackNodes = report.fallbackRoutes().stream().map(membersByRoute::get).filter(Objects::nonNull).map(NetworkMember::nodeId).toList();
        Set<String> fallbackHosts = report.forcedHosts().entrySet().stream().filter(entry -> entry.getValue().equals(report.fallbackRoutes())).map(Map.Entry::getKey).collect(Collectors.toCollection(LinkedHashSet::new));
        if (!fallbackNodes.isEmpty()) {
            groups.add(new RoutingGroup("fallback", "Fallback", RoutingStrategy.ORDERED, fallbackNodes, Map.of(), "", fallbackHosts, ""));
        }
        Map<List<String>, Set<String>> forcedRoutes = new LinkedHashMap<>();
        report.forcedHosts().forEach((host, routes) -> {
            if (!routes.equals(report.fallbackRoutes())) {
                forcedRoutes.computeIfAbsent(routes, ignored -> new LinkedHashSet<>()).add(host);
            }
        });
        int index = 1;
        for (Map.Entry<List<String>, Set<String>> entry : forcedRoutes.entrySet()) {
            List<String> nodeIds = entry.getKey().stream().map(membersByRoute::get).filter(Objects::nonNull).map(NetworkMember::nodeId).toList();
            if (!nodeIds.isEmpty()) {
                groups.add(new RoutingGroup("forced-" + index, "Forced Hosts " + index, RoutingStrategy.ORDERED, nodeIds, Map.of(), fallbackNodes.isEmpty() ? "" : "fallback", entry.getValue(), ""));
                index++;
            }
        }
        return List.copyOf(groups);
    }

    private String routeName(String name) {
        String normalized = name == null ? "server" : name.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
        return normalized.isBlank() ? "server" : normalized;
    }

    private boolean loopbackAddress(String address) {
        return address != null && (address.equalsIgnoreCase("localhost") || address.equals("127.0.0.1") || address.equals("::1") || address.equals("[::1]") || address.equals("0:0:0:0:0:0:0:1") || address.equals("[0:0:0:0:0:0:0:1]"));
    }

    private Map<String, Integer> withoutKey(Map<String, Integer> values, String key) {
        Map<String, Integer> copy = new LinkedHashMap<>(values);
        copy.remove(key);
        return copy;
    }

    private Async<Void> finalizeDissolve(NetworkJob job, Collection<Instance> instances) {
        Set<String> memberIds = new LinkedHashSet<>();
        Map<String, String> removed = new LinkedHashMap<>();
        String removedValue = job.context().getOrDefault("removedNetwork", "");
        if (!removedValue.isBlank()) {
            NetworkDefinition previous = GSON.fromJson(removedValue, NetworkDefinition.class).migrated();
            if (!previous.networkId().equals(job.networkId()) || previous.revision() != job.networkRevision()) {
                return Async.failed(new IllegalStateException("Removed Network Does Not Match Its Job"));
            }
            previous.members().forEach(member -> removed.put(member.instanceId(), member.nodeId()));
        }
        Set<String> nodeIds = commaSeparated(job.context().getOrDefault("nodeIds", ""));
        nodeIds.add(NetworkRuntimeIdentity.operatorNodeId(job.networkId()));
        String persistedMemberIds = job.context().getOrDefault("memberIds", "");
        if (!persistedMemberIds.isBlank()) {
            for (String memberId : persistedMemberIds.split(",")) {
                if (!memberId.isBlank()) {
                    memberIds.add(memberId.trim());
                }
            }
        }
        synchronized (this) {
            requireMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current != null) {
                if (current.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before dissolve was committed"));
                }
                String encoded = job.context().getOrDefault("removedNetwork", "");
                if (!encoded.isBlank() && !current.equals(GSON.fromJson(encoded, NetworkDefinition.class).migrated())) {
                    return Async.failed(new IllegalStateException("Network Conflicts With Its Dissolve Job"));
                }
                current.members().stream().map(NetworkMember::instanceId).forEach(memberIds::add);
                current.members().forEach(member -> removed.put(member.instanceId(), member.nodeId()));
                current.members().stream().filter(member -> !member.isProxy()).map(NetworkMember::nodeId).forEach(nodeIds::add);
                repository.delete(current);
                networks.remove(current.networkId());
                notifyListeners();
            }
        }
        memberIds.forEach(id -> removed.putIfAbsent(id, ""));
        return finalizeBindings(job, null, instances, removed, () -> {
            incidentManager.delete(job.networkId());
            deleteUnusedSecret(job.context().getOrDefault("secretReference", ""));
            nodeIds.forEach(nodeId -> secretStore.deleteEnrollmentToken(job.networkId(), nodeId));
            secretStore.deleteRuntimeCredential(job.networkId(), NetworkRuntimeIdentity.operatorNodeId(job.networkId()));
            return Async.completed(null);
        });
    }

    private Async<Void> reloadReSyncBackends(NetworkDefinition network, Collection<Instance> instances) {
        Map<String, Instance> instancesById = indexInstances(instances);
        List<Async<Throwable>> reloads = new ArrayList<>();
        for (NetworkMember member : network.members()) {
            if (!member.isManaged() || member.isProxy() || !member.resyncEnabled()) continue;
            Instance instance = instancesById.get(member.instanceId());
            if (instance == null || isStopped(instance)) continue;
            Async<Void> reload;
            try { reload = JvmAsyncBridge.fromFuture(InstanceApi.of(instance).console().execute("resync network reload")); }
            catch (RuntimeException failure) { reload = Async.failed(failure); }
            reloads.add(reload.handle((unused, failure) -> failure));
        }
        return Async.allOf(reloads.toArray(Async[]::new)).thenRun(() -> {
            for (Async<Throwable> reload : reloads) {
                if (reload.value() != null) throw new IllegalStateException("Network Reload Failed", reload.value());
            }
        });
    }

    private Async<Void> finalizeLifecycle(NetworkLifecycleJob job, Collection<Instance> instances) {
        if (job.operation() == NetworkLifecycleOperation.DRAIN) {
            return Async.completed(null);
        }
        NetworkDesiredState desiredState = lifecycleDesiredState(job.operation());
        NetworkDefinition updated;
        long jobEpoch;
        synchronized (this) {
            jobEpoch = requireLifecycleMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current == null) {
                return Async.failed(new IllegalStateException("Network no longer exists"));
            }
            if (current.revision() > job.networkRevision()) {
                if (current.revision() == job.networkRevision() + 1 && current.desiredState() != desiredState) {
                    return Async.failed(new IllegalStateException("Network lifecycle state conflicts with a newer revision"));
                }
                updated = current;
            } else {
                if (current.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before lifecycle state was committed"));
                }
                updated = current.nextRevision(current.members(), current.routingGroups(), current.syncRealms(), desiredState);
                commitFinalization(updated);
            }
        }
        List<BindingTarget> targets = new ArrayList<>();
        NetworkLifecycleJobManager.FinalizationTicket ticket;
        long epoch;
        synchronized (this) {
            requireLifecycleMetadataJob(job);
            Map<String, Instance> indexed = indexInstances(instances);
            for (NetworkMember member : updated.members()) {
                Instance instance = indexed.get(member.instanceId());
                if (instance == null && member.isManaged()) return Async.failed(new IllegalStateException("Network Server Is Unavailable: " + member.routeName()));
                if (instance != null && instance.isTemporary()) return Async.failed(new IllegalStateException("Network Server Metadata Is Temporary"));
                targets.add(new BindingTarget(instance, bindingIdentity(member.instanceId(), instance, updated.networkId(), member.nodeId(), updated.revision()), ""));
            }
            targets.sort(Comparator.comparing(target -> target.identity().instanceId()));
            epoch = metadataEpoch;
            requireLifecycleTargets(job, updated, instances, targets, epoch, false);
            NetworkJobManager.FinalizationState state = new NetworkJobManager.FinalizationState(updated, targets.stream().map(BindingTarget::identity).toList());
            ticket = lifecycleJobManager.prepareFinalization(job, state, jobEpoch);
            boolean matches = targets.stream().allMatch(target -> target.instance() == null || bindingMatches(target.instance(), target.identity()));
            if (ticket.completed() && !matches) Profiler.record("remotely.network.lifecycle-finalization.binding-mismatch", 0);
            if (ticket.completed() && matches) {
                requireLifecycleTargets(job, updated, instances, targets, epoch, true);
                lifecycleJobManager.checkFinalization(ticket);
                Profiler.record("remotely.network.lifecycle-finalization.skipped", 0);
                return Async.completed(null);
            }
            lifecycleJobManager.invalidateFinalization(ticket);
        }
        List<Async<Throwable>> saves = new ArrayList<>();
        for (BindingTarget target : targets) {
            if (target.instance() == null) continue;
            Async<Void> saved;
            try {
                synchronized (this) {
                    requireLifecycleTargets(job, updated, instances, targets, epoch, false);
                    lifecycleJobManager.checkFinalization(ticket);
                    saved = profileFinalization("remotely.network.lifecycle-finalization.member-save",
                            () -> saveBinding(job.networkId(), job.networkRevision(), target));
                }
            } catch (RuntimeException failure) { saved = Async.failed(failure); }
            saves.add(saved.handle((unused, failure) -> failure));
        }
        return Async.allOf(saves.toArray(Async[]::new)).thenRun(() -> {
            for (Async<Throwable> saved : saves) {
                if (saved.value() != null) throw new IllegalStateException("Network Lifecycle Metadata Save Failed", saved.value());
            }
            synchronized (this) {
                requireLifecycleTargets(job, updated, instances, targets, epoch, true);
                lifecycleJobManager.completeFinalization(ticket);
            }
        });
    }

    private long requireLifecycleMetadataJob(NetworkLifecycleJob job) {
        requireCatalog();
        return lifecycleJobManager.requireFinalizationJob(job);
    }

    private void requireLifecycleTargets(NetworkLifecycleJob job, NetworkDefinition network, Collection<Instance> instances,
                                         List<BindingTarget> targets, long epoch, boolean bound) {
        requireLifecycleMetadataJob(job);
        requireFinalizationTargets(job.networkId(), job.networkRevision(), network, instances, targets, epoch, bound);
    }

    private static NetworkDesiredState lifecycleDesiredState(NetworkLifecycleOperation operation) {
        return operation == NetworkLifecycleOperation.STOP ? NetworkDesiredState.STOPPED : NetworkDesiredState.RUNNING;
    }

    private Async<Void> finalizeDetach(NetworkJob job, Collection<Instance> instances) {
        String instanceId = requiredContext(job.context(), "instanceId");
        String nodeId = requiredContext(job.context(), "nodeId");
        NetworkMemberRestorePoint restorePoint = restorePointFromContext(job.context());
        NetworkDefinition updated;
        synchronized (this) {
            requireMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current == null) return Async.failed(new IllegalStateException("Network No Longer Exists"));
            NetworkMember member = current.members().stream().filter(candidate -> candidate.instanceId().equals(instanceId)).findFirst().orElse(null);
            if (member == null) {
                if (current.revision() != job.networkRevision() + 1) return Async.failed(new IllegalStateException("Network Changed Before Detach Completion"));
                requireCommittedCandidate(job, current);
                updated = current;
            } else {
                if (!member.nodeId().equals(nodeId) || current.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network Changed Before Detach Membership Was Committed"));
                }
                if (member.isManaged() && !indexInstances(instances).containsKey(instanceId)) {
                    return Async.failed(new IllegalStateException("Detached Server Is Unavailable For Metadata Update"));
                }
                updated = completionCandidate(job, current.withoutMember(instanceId));
                commitFinalization(updated);
            }
        }
        return finalizeBindings(job, updated, instances, Map.of(instanceId, nodeId), () -> {
            secretStore.deleteEnrollmentToken(job.networkId(), nodeId);
            deleteRestoreSecrets(restorePoint);
            return Async.completed(null);
        });
    }

    private Set<String> commaSeparated(String value) {
        Set<String> values = new LinkedHashSet<>();
        if (value == null || value.isBlank()) {
            return values;
        }
        for (String part : value.split(",")) {
            if (!part.isBlank()) {
                values.add(part.trim());
            }
        }
        return values;
    }

    private Async<Void> finalizeAttach(NetworkJob job, Collection<Instance> instances) {
        Map<String, Instance> instancesById = indexInstances(instances);
        NetworkMember member = memberFromAttachContext(job.context());
        Instance attached = instancesById.get(member.instanceId());
        if (member.isManaged() && attached == null) {
            return Async.failed(new IllegalStateException("Attached server is unavailable for metadata update"));
        }
        NetworkDefinition updated;
        synchronized (this) {
            requireMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current == null) {
                return Async.failed(new IllegalStateException("Network no longer exists"));
            }
            NetworkMember existing = current.members().stream().filter(candidate -> candidate.instanceId().equals(member.instanceId())).findFirst().orElse(null);
            if (existing != null) {
                if (!existing.equals(member) || current.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before attach membership was committed"));
                }
                requireCommittedCandidate(job, current);
                updated = current;
            } else {
                if (current.revision() + 1 != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before attach membership was committed"));
                }
                updated = attachCandidateFromContext(current, job.context());
                if (updated.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Attach revision does not match the prepared job"));
                }
                commitFinalization(updated);
            }
        }
        return finalizeBindings(job, updated, instances, Map.of(), () -> Async.completed(null));
    }

    private Async<NetworkJob> finishAttach(NetworkJob job, Collection<Instance> instances, NetworkMemberRestorePoint restorePoint) {
        if (job.status() != NetworkJobStatus.SUCCEEDED) {
            if (job.status() == NetworkJobStatus.ROLLED_BACK || job.status() == NetworkJobStatus.BLOCKED) deleteRestoreSecrets(restorePoint);
            return Async.completed(job);
        }
        return finalizeAttach(job, instances).thenApply(unused -> job);
    }

    private Async<Void> finalizeRouting(NetworkJob job, Collection<Instance> instances) {
        NetworkDefinition updated;
        synchronized (this) {
            requireMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current == null) {
                return Async.failed(new IllegalStateException("Network no longer exists"));
            }
            if (current.revision() == job.networkRevision()) {
                if (!current.routingGroups().equals(routingGroupsFromContext(job.context()))) return Async.failed(new IllegalStateException("Committed Network Conflicts With Its Job"));
                requireCommittedCandidate(job, current);
                updated = current;
            } else {
                long baseRevision;
                try {
                    baseRevision = Long.parseLong(requiredContext(job.context(), "baseRevision"));
                } catch (NumberFormatException exception) {
                    return Async.failed(new IllegalStateException("Routing job context is invalid", exception));
                }
                if (current.revision() != baseRevision || current.revision() + 1 != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before routing was committed"));
                }
                updated = completionCandidate(job, buildRoutingCandidate(current, routingGroupsFromContext(job.context())));
                if (updated.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Routing revision does not match the prepared job"));
                }
                commitFinalization(updated);
            }
        }
        return finalizeBindings(job, updated, instances, Map.of(), () -> Async.completed(null));
    }

    private Async<Void> finalizeRealms(NetworkJob job, Collection<Instance> instances) {
        NetworkDefinition updated;
        synchronized (this) {
            requireMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current == null) {
                return Async.failed(new IllegalStateException("Network no longer exists"));
            }
            if (current.revision() == job.networkRevision()) {
                if (!current.syncRealms().equals(realmsFromContext(job.context()))
                        || !current.features().equals(featuresFromContext(job.context(), current.features()))
                        || !current.sharedDataPolicy().equals(sharedDataPolicyFromContext(job.context(), current.sharedDataPolicy()))) return Async.failed(new IllegalStateException("Committed Network Conflicts With Its Job"));
                requireCommittedCandidate(job, current);
                updated = current;
            } else {
                long baseRevision;
                try {
                    baseRevision = Long.parseLong(requiredContext(job.context(), "baseRevision"));
                } catch (NumberFormatException exception) {
                    return Async.failed(new IllegalStateException("Realm job context is invalid", exception));
                }
                if (current.revision() != baseRevision || current.revision() + 1 != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before realms were committed"));
                }
                updated = completionCandidate(job, buildSharedDataCandidate(current, realmsFromContext(job.context()), featuresFromContext(job.context(), current.features()), sharedDataPolicyFromContext(job.context(), current.sharedDataPolicy())));
                if (updated.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Realm revision does not match the prepared job"));
                }
                commitFinalization(updated);
            }
        }
        return finalizeBindings(job, updated, instances, Map.of(), () -> reloadReSyncBackends(updated, instances));
    }

    private Async<Void> finalizeReSync(NetworkJob job, Collection<Instance> instances) {
        NetworkDefinition updated;
        synchronized (this) {
            requireMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current == null) {
                return Async.failed(new IllegalStateException("Network no longer exists"));
            }
            if (current.revision() == job.networkRevision()) {
                if (!current.equals(reSyncCandidateFromContext(job.context()))) return Async.failed(new IllegalStateException("Committed Network Conflicts With Its Job"));
                updated = current;
            } else {
                long baseRevision;
                try {
                    baseRevision = Long.parseLong(requiredContext(job.context(), "baseRevision"));
                } catch (NumberFormatException exception) {
                    return Async.failed(new IllegalStateException("ReSync setup job context is invalid", exception));
                }
                if (current.revision() != baseRevision || current.revision() + 1 != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before ReSync setup was committed"));
                }
                updated = reSyncCandidateFromContext(job.context());
                if (updated.revision() != job.networkRevision() || !updated.networkId().equals(current.networkId())) {
                    return Async.failed(new IllegalStateException("ReSync setup revision does not match the prepared job"));
                }
                commitFinalization(updated);
            }
        }
        return finalizeBindings(job, updated, instances, Map.of(), () -> reloadReSyncBackends(updated, instances));
    }

    private Async<Void> finalizeSecretRotation(NetworkJob job, Collection<Instance> instances) {
        NetworkDefinition candidate = secretRotationCandidateFromContext(job.context());
        String oldSecretReference = job.context().get("oldSecretReference");
        if (oldSecretReference == null || !candidate.networkId().equals(job.networkId()) || candidate.revision() != job.networkRevision()
                || oldSecretReference.equals(candidate.forwarding().secretReference())) {
            return Async.failed(new IllegalStateException("Forwarding Secret Rotation Does Not Match Its Job"));
        }
        NetworkDefinition committed;
        synchronized (this) {
            requireMetadataJob(job);
            NetworkDefinition current = networks.get(job.networkId());
            if (current == null) {
                return Async.failed(new IllegalStateException("Network no longer exists"));
            }
            if (current.revision() == candidate.revision()) {
                if (!current.equals(candidate)) {
                    return Async.failed(new IllegalStateException("Forwarding secret rotation conflicts with the committed revision"));
                }
                committed = current;
            } else {
                if (current.revision() + 1 != candidate.revision() || !current.forwarding().secretReference().equals(oldSecretReference) || candidate.revision() != job.networkRevision()) {
                    return Async.failed(new IllegalStateException("Network changed before forwarding secret rotation was committed"));
                }
                committed = commitFinalization(candidate);
            }
        }
        return finalizeBindings(job, committed, instances, Map.of(), () -> { deleteUnusedSecret(oldSecretReference); return Async.completed(null); });
    }
    private Async<Void> finalizeCreation(NetworkJob job, Collection<Instance> instances) {
        return finalizeCreation(job, instances, null);
    }

    private Async<NetworkJob> finishCreation(NetworkJob job, Collection<Instance> instances, BooleanSupplier admitted) {
        return finalizeCreation(job, instances, admitted).handle((ignored, failure) -> {
            NetworkJob current = jobManager.getJob(job.jobId()).orElseThrow();
            if (failure != null && current.status() != NetworkJobStatus.ROLLED_BACK
                    && (current.status() != NetworkJobStatus.FAILED || !committedCreation(current))) {
                throw new IllegalStateException(unwrapCompletion(failure));
            }
            return current;
        });
    }

    private Async<Void> finalizeCreation(NetworkJob job, Collection<Instance> instances, BooleanSupplier admitted) {
        NetworkDefinition candidate;
        ReProxyManager.CreationIntent address;
        BooleanSupplier addressAdmission;
        try {
            candidate = creationCandidateFromContext(job.context());
            address = creationAddress(job, candidate);
            addressAdmission = address == null ? () -> true : admitted == null
                    ? ReProxyManager.creationAdmission(address).current() : admitted;
            if (!addressAdmission.getAsBoolean()) throw new Async.Cancellation();
        } catch (Throwable failure) {
            if (committedCreation(job)) {
                jobManager.failCompletion(job.jobId(), "Network Created. Its Address Needs Recovery", failure);
            } else if ("true".equals(job.context().get("creationConfigurationApplied"))) {
                NetworkDefinition applied = creationCandidateFromContext(job.context());
                List<InstanceBinding> previous = restoreCreationBindings(applied, instances, job.context().getOrDefault("bindings", ""));
                return rollbackFinalizedCreation(job, applied, previous, instances, failure);
            }
            return Async.failed(failure);
        }
        if (address != null && committedCreation(job)) {
            NetworkDefinition current = getNetwork(candidate.networkId()).orElse(null);
            if (!candidate.equals(current)) return Async.failed(new IllegalStateException("Network Changed Before Address Recovery"));
            return completeCreationAddress(job, candidate, instances, address, addressAdmission);
        }
        if (address == null && candidate.equals(getNetwork(candidate.networkId()).orElse(null))) {
            jobManager.completeCreationMetadata(job.jobId());
            return Async.completed(null);
        }
        List<InstanceBinding> previousBindings = restoreCreationBindings(candidate, instances, job.context().getOrDefault("bindings", ""));
        List<Async<Void>> metadataUpdates = new ArrayList<>();
        try {
            synchronized (this) {
                NetworkDefinition current = networks.get(candidate.networkId());
                if (current != null && (current.revision() != candidate.revision() || !current.equals(candidate))) {
                    throw new IllegalStateException("Created Network Metadata Conflicts With The Completed Job");
                }
                validateGlobalMembership(List.of(candidate), candidate.networkId());
            }
            Map<String, Instance> instancesById = indexInstances(instances);
            for (NetworkMember member : candidate.members()) {
                if (!addressAdmission.getAsBoolean()) throw new Async.Cancellation();
                Instance instance = instancesById.get(member.instanceId());
                if (instance == null) {
                    if (!member.isManaged()) continue;
                    throw new IllegalStateException("Created Network Server Is Unavailable: " + member.routeName());
                }
                instance.bindNetwork(candidate.networkId(), member.nodeId(), candidate.revision());
                metadataUpdates.add(profileFinalization("remotely.network.creation.member-save", () -> save(instance)));
            }
        } catch (RuntimeException failure) {
            metadataUpdates.add(Async.failed(failure));
        }
        return awaitBindings(metadataUpdates).thenRun(() -> {
                    if (!addressAdmission.getAsBoolean()) throw new Async.Cancellation();
                    commitCreationMetadata(candidate);
                })
                .exceptionallyCompose(failure -> rollbackFinalizedCreation(job, candidate, previousBindings, instances, failure))
                .thenCompose(ignored -> address == null ? Async.completed(null)
                        : completeCreationAddress(job, candidate, instances, address, addressAdmission))
                .thenRun(() -> { if (address == null) jobManager.completeCreationMetadata(job.jobId()); });
    }

    private ReProxyManager.CreationIntent creationAddress(NetworkJob job, NetworkDefinition candidate) {
        String encoded = job.context().getOrDefault("reproxyCreation", "");
        if (encoded.isBlank()) return null;
        if (encoded.length() > 32_768) throw new IllegalStateException("Saved Network Address Request Is Too Large");
        ReProxyManager.CreationIntent intent = GSON.fromJson(encoded, ReProxyManager.CreationIntent.class);
        NetworkMember proxy = candidate.members().stream().filter(NetworkMember::isProxy).findFirst().orElseThrow();
        if (intent == null || !candidate.proxyInstanceId().equals(intent.instanceId()) || proxy.port() != intent.port()) {
            throw new IllegalStateException("Saved Network Address Belongs To Another Proxy");
        }
        return intent;
    }

    private boolean committedCreation(NetworkJob job) {
        if (!"true".equals(job.context().get("creationConfigurationApplied"))) return false;
        NetworkDefinition current = getNetwork(job.networkId()).orElse(null);
        return current != null && current.equals(creationCandidateFromContext(job.context()));
    }

    private Async<Void> completeCreationAddress(NetworkJob job, NetworkDefinition candidate, Collection<Instance> instances,
                                               ReProxyManager.CreationIntent intent, BooleanSupplier admitted) {
        try {
            Instance proxy = indexInstances(instances).get(candidate.proxyInstanceId());
            if (proxy == null || !candidate.networkId().equals(proxy.getNetworkId()) || proxy.getNetworkRevision() != candidate.revision()) {
                throw new IllegalStateException("Network Proxy Changed Before Address Recovery");
            }
            requireManagedServersStopped(candidate, instances, "Stop Every Network Server Before Recovering Its Address");
            String path = proxy.getPath();
            BackendConfig backend = proxy.getBackendConfig();
            NetworkMember member = candidate.members().stream().filter(NetworkMember::isProxy).findFirst().orElseThrow();
            NetworkDefinition committed = getNetwork(candidate.networkId()).orElseThrow();
            if (!candidate.equals(committed)) throw new IllegalStateException("Network Changed Before Address Recovery");
            var server = JvmReProxyConnectorCapability.server(proxy);
            BooleanSupplier current = () -> admitted.getAsBoolean() && InstanceManager.getInstance().getInstanceById(proxy.getInstanceId()) == proxy
                    && Objects.equals(path, proxy.getPath()) && backend == proxy.getBackendConfig()
                    && committed == getNetwork(candidate.networkId()).orElse(null) && candidate.networkId().equals(proxy.getNetworkId())
                    && member.nodeId().equals(proxy.getNetworkNodeId()) && candidate.revision() == proxy.getNetworkRevision()
                    && intent.port() == server.port();
            if (!current.getAsBoolean()) throw new Async.Cancellation();
            jobManager.beginCreationAddress(job.jobId());
            return ReProxyManager.prepareCreation(server, intent, current)
                    .thenRun(() -> {
                        if (!current.getAsBoolean()) throw new Async.Cancellation();
                        jobManager.completeCreationMetadata(job.jobId());
                    }).exceptionallyCompose(failure -> {
                        jobManager.failCompletion(job.jobId(), "Network Created. Its Address Needs Recovery", failure);
                        return Async.failed(failure);
                    });
        } catch (Throwable failure) {
            jobManager.failCompletion(job.jobId(), "Network Created. Its Address Needs Recovery", failure);
            return Async.failed(failure);
        }
    }

    private synchronized void commitCreationMetadata(NetworkDefinition candidate) {
        NetworkDefinition current = networks.get(candidate.networkId());
        if (current == null) {
            saveInternal(candidate, true);
            return;
        }
        if (current.revision() != candidate.revision() || !current.equals(candidate)) {
            throw new IllegalStateException("Created Network Metadata Conflicts With The Completed Job");
        }
    }

    private List<CreationBinding> captureCreationBindings(NetworkDefinition network, Collection<Instance> instances) {
        Map<String, Instance> instancesById = indexInstances(instances);
        return network.members().stream().map(NetworkMember::instanceId).map(instancesById::get).filter(Objects::nonNull)
            .map(instance -> new CreationBinding(instance.getInstanceId(), instance.getNetworkId(), instance.getNetworkNodeId(), instance.getNetworkRevision())).toList();
    }

    private List<InstanceBinding> restoreCreationBindings(NetworkDefinition network, Collection<Instance> instances, String encoded) {
        Map<String, Instance> instancesById = indexInstances(instances);
        Map<String, CreationBinding> stored = new LinkedHashMap<>();
        if (encoded != null && !encoded.isBlank()) {
            try {
                CreationBinding[] values = GSON.fromJson(encoded, CreationBinding[].class);
                if (values != null) {
                    for (CreationBinding value : values) {
                        if (value != null && value.instanceId() != null && !value.instanceId().isBlank()) stored.put(value.instanceId(), value);
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
        List<InstanceBinding> bindings = new ArrayList<>();
        for (NetworkMember member : network.members()) {
            Instance instance = instancesById.get(member.instanceId());
            if (instance == null) continue;
            CreationBinding value = stored.get(member.instanceId());
            bindings.add(value == null ? new InstanceBinding(instance, "", "", 0)
                : new InstanceBinding(instance, value.networkId(), value.nodeId(), value.revision()));
        }
        return List.copyOf(bindings);
    }

    private Async<Void> rollbackFinalizedCreation(NetworkJob job, NetworkDefinition candidate, List<InstanceBinding> bindings,
                                                  Collection<Instance> instances, Throwable failure) {
        Throwable cause = unwrapCompletion(failure);
        if (getNetwork(candidate.networkId()).isPresent()) return Async.failed(cause);
        return rollbackCreationJob(job, candidate, bindings, instances).handle((rolledBack, rollbackFailure) -> {
            if (rollbackFailure != null) cause.addSuppressed(unwrapCompletion(rollbackFailure));
            else if (rolledBack == null || rolledBack.status() != NetworkJobStatus.ROLLED_BACK) {
                cause.addSuppressed(new IllegalStateException(rolledBack == null ? "Network Creation Needs Recovery" : rolledBack.message()));
            }
            return null;
        }).thenCompose(ignored -> Async.failed(cause));
    }

    private Async<NetworkJob> rollbackCreationJob(NetworkJob job, NetworkDefinition candidate, List<InstanceBinding> bindings,
                                                 Collection<Instance> instances) {
        try {
            NetworkDefinition current = getNetwork(candidate.networkId()).orElse(null);
            if (current != null && !candidate.equals(current)) throw new IllegalStateException("Created Network Changed Before Rollback");
            requireManagedServersStopped(candidate, instances, "Stop Every Network Server Before Restoring Its Creation");
            return jobManager.rollback(job.jobId(), instances, () -> rollbackCreationMetadata(candidate, bindings));
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    private Async<Void> rollbackCreationMetadata(NetworkDefinition candidate, List<InstanceBinding> bindings) {
        try {
            synchronized (this) {
                NetworkDefinition current = networks.get(candidate.networkId());
                if (current != null && current.equals(candidate)) {
                    repository.delete(current);
                    networks.remove(current.networkId());
                    notifyListeners();
                    incidentManager.delete(current.networkId());
                } else if (current != null) {
                    throw new IllegalStateException("Created Network Metadata Changed Before Rollback");
                }
            }
            List<Async<Void>> metadataRollbacks = new ArrayList<>();
            for (InstanceBinding binding : bindings) {
                binding.restore();
                metadataRollbacks.add(save(binding.instance()));
            }
            return awaitBindings(metadataRollbacks).thenRun(() -> {
                boolean secretStillUsed;
                synchronized (this) {
                    secretStillUsed = networks.values().stream().anyMatch(network -> network.forwarding().secretReference().equals(candidate.forwarding().secretReference()));
                }
                if (!secretStillUsed) secretStore.deleteForwardingSecret(candidate.forwarding().secretReference());
                secretStore.deleteEnrollmentTokens(candidate);
            });
        } catch (RuntimeException rollbackFailure) {
            return Async.failed(rollbackFailure);
        }
    }

    private synchronized NetworkDefinition buildCreationCandidate(NetworkCreationRequest request, Collection<Instance> instances, Collection<PortReservation> externalReservations, String secretReference, Map<String, NetworkProviderAllocation> providerAllocations) {
        if (request.name().isBlank()) {
            throw new IllegalArgumentException("Network Name Is Required");
        }
        if (request.entryPort() < 1) {
            throw new IllegalArgumentException("Entry Port Is Required");
        }
        if (request.backends().isEmpty()) {
            throw new IllegalArgumentException("Select At Least One Backend");
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        Instance proxy = instancesById.get(request.proxyInstanceId());
        if (proxy == null || !NetworkDiscoveryService.isVelocity(proxy)) {
            throw new IllegalArgumentException("Select One Velocity Proxy");
        }
        if (!isStopped(proxy)) {
            throw new IllegalStateException("Stop Every Selected Server Before Creating The Network");
        }
        Set<String> selectedIds = new LinkedHashSet<>();
        selectedIds.add(proxy.getInstanceId());
        for (NetworkCreationMember backend : request.backends()) {
            if (!selectedIds.add(backend.instanceId())) {
                throw new IllegalArgumentException("A Server Is Selected More Than Once");
            }
        }
        if (selectedIds.stream().anyMatch(instanceId -> getNetworkForInstance(instanceId).isPresent())) {
            throw new IllegalStateException("Detach Selected Servers From Their Existing Network First");
        }
        List<PortReservation> reservations = new ArrayList<>(portAllocator.discover(getNetworks(), instances, externalReservations == null ? List.of() : externalReservations).stream().filter(reservation -> !selectedIds.contains(reservation.ownerId())).toList());
        NetworkProviderAllocation proxyAllocation = providerAllocations.get(proxy.getInstanceId());
        boolean providerManagedProxy = providerAllocationService.isProviderManaged(proxy);
        if (providerManagedProxy && proxyAllocation == null) {
            throw new IllegalStateException("Provider Allocation Is Required For " + proxy.getName());
        }
        String proxyScope = providerManagedProxy ? proxyAllocation.hostScope() : NetworkHostScope.resolve(proxy);
        int proxyPort = providerManagedProxy ? proxyAllocation.port() : portAllocator.allocate(proxyScope, request.entryPort(), NetworkPortAllocator.DEFAULT_RANGE_START, NetworkPortAllocator.DEFAULT_RANGE_END, reservations);
        if (providerManagedProxy && reservations.stream().anyMatch(reservation -> reservation.hostScope().equals(proxyScope) && reservation.port() == proxyPort)) {
            throw new IllegalStateException("Provider Proxy Allocation Is Already Reserved");
        }
        reservations.add(new PortReservation(proxyScope, proxyPort, providerManagedProxy ? "provider-allocation" : "network-plan", proxy.getInstanceId(), proxy.getName()));
        boolean resyncEnabled = request.backends().stream().filter(backend -> backend.management() == NetworkMemberManagement.MANAGED && backend.resyncEnabled())
                .map(backend -> instancesById.get(backend.instanceId())).filter(Objects::nonNull).anyMatch(backend -> backend.getLimboSoftware() == null);
        NetworkMember proxyMember = new NetworkMember(proxy.getInstanceId(), UUID.randomUUID().toString(), "proxy", NetworkMemberRole.PROXY, proxyScope, providerManagedProxy ? proxyAllocation.address() : "127.0.0.1", proxyPort, 0, resyncEnabled);
        List<NetworkMember> members = new ArrayList<>();
        members.add(proxyMember);
        Set<String> routes = new LinkedHashSet<>();
        for (NetworkCreationMember backendRequest : request.backends()) {
            Instance backend = instancesById.get(backendRequest.instanceId());
            String route = routeName(backendRequest.routeName().isBlank() ? backend == null ? "external" : backend.getName() : backendRequest.routeName());
            if (!routes.add(route)) {
                throw new IllegalArgumentException("Backend Route Names Must Be Unique");
            }
            if (backendRequest.management() == NetworkMemberManagement.EXTERNAL) {
                String address = backendRequest.address();
                if (address.isBlank() || backendRequest.preferredPort() < 1) {
                    throw new IllegalArgumentException("External Backend Address And Port Are Required For " + route);
                }
                String scope = loopbackAddress(address) ? proxyScope : "external:" + address.toLowerCase(Locale.ROOT);
                boolean sameHost = scope.equals(proxyScope);
                if (!sameHost && !request.firewallVerified()) {
                    throw new IllegalStateException("Verify Private-Network Or Firewall Protection For External Backends");
                }
                int port = backendRequest.preferredPort();
                boolean occupied = reservations.stream().anyMatch(reservation -> reservation.hostScope().equals(scope) && reservation.port() == port);
                if (occupied) {
                    throw new IllegalStateException("External Backend Port Is Already Reserved For " + route);
                }
                reservations.add(new PortReservation(scope, port, "external-network-node", backendRequest.instanceId(), route));
                members.add(new NetworkMember(backendRequest.instanceId(), UUID.randomUUID().toString(), route, backendRequest.role(), scope, address, port, backendRequest.capacity(), false, NetworkMemberManagement.EXTERNAL));
                continue;
            }
            requireConfigurableBackend(backend);
            boolean enroll = backendRequest.resyncEnabled() && backend.getLimboSoftware() == null;
            if (!isStopped(backend)) {
                throw new IllegalStateException("Stop Every Selected Server Before Creating The Network");
            }
            if (providerAllocationService.isProviderManaged(backend)) {
                NetworkProviderAllocation allocation = providerAllocations.get(backend.getInstanceId());
                if (allocation == null) {
                    throw new IllegalStateException("Provider Allocation Is Required For " + route);
                }
                if (!request.firewallVerified()) {
                    throw new IllegalStateException("Verify Provider Firewall Or Private-Network Protection For " + route);
                }
                boolean occupied = reservations.stream().anyMatch(reservation -> reservation.hostScope().equals(allocation.hostScope()) && reservation.port() == allocation.port());
                if (occupied) {
                    throw new IllegalStateException("Provider Allocation Is Already Reserved For " + route);
                }
                reservations.add(new PortReservation(allocation.hostScope(), allocation.port(), "provider-allocation", backend.getInstanceId(), backend.getName()));
                members.add(new NetworkMember(backend.getInstanceId(), UUID.randomUUID().toString(), route, backendRequest.role(), allocation.hostScope(), allocation.address(), allocation.port(), backendRequest.capacity(), enroll));
                continue;
            }
            String scope = NetworkHostScope.resolve(backend);
            boolean sameHost = scope.equals(proxyScope);
            String address = sameHost ? "127.0.0.1" : backendRequest.address();
            if (!sameHost && address.isBlank()) {
                throw new IllegalArgumentException("Cross-Host Backend Address Is Required For " + route);
            }
            if (!sameHost && !request.firewallVerified()) {
                throw new IllegalStateException("Verify Private-Network Or Firewall Protection For Cross-Host Backends");
            }
            int preferredPort = backendRequest.preferredPort() > 0 ? backendRequest.preferredPort() : observedPort(backend, 25566);
            int port = portAllocator.allocate(scope, preferredPort, NetworkPortAllocator.DEFAULT_RANGE_START, NetworkPortAllocator.DEFAULT_RANGE_END, reservations);
            reservations.add(new PortReservation(scope, port, "network-plan", backend.getInstanceId(), backend.getName()));
            members.add(new NetworkMember(backend.getInstanceId(), UUID.randomUUID().toString(), route, backendRequest.role(), scope, address, port, backendRequest.capacity(), enroll));
        }
        Map<String, NetworkMember> membersByRoute = members.stream().filter(member -> !member.isProxy()).collect(Collectors.toMap(NetworkMember::routeName, member -> member, (first, second) -> first, LinkedHashMap::new));
        List<NetworkMember> fallbackMembers = request.fallbackRoutes().stream().map(this::routeName).map(membersByRoute::get).filter(Objects::nonNull).distinct().toList();
        if (!request.fallbackRoutes().isEmpty() && fallbackMembers.size() != request.fallbackRoutes().stream().map(this::routeName).distinct().count()) {
            throw new IllegalArgumentException("Fallback Routing References An Unknown Backend");
        }
        if (fallbackMembers.isEmpty()) {
            fallbackMembers = members.stream().filter(member -> !member.isProxy() && member.role() == NetworkMemberRole.LOBBY).toList();
        }
        if (fallbackMembers.isEmpty()) {
            fallbackMembers = List.of(members.stream().filter(member -> !member.isProxy()).findFirst().orElseThrow());
        }
        List<NetworkMember> resolvedFallbackMembers = fallbackMembers;
        NetworkForwardingPolicy forwarding = new NetworkForwardingPolicy(ForwardingMode.MODERN, true, secretReference, request.firewallVerified());
        NetworkDefinition base = NetworkDefinition.create(request.name(), proxy.getInstanceId(), forwarding, List.of(NetworkEntryPoint.primary(proxyPort)), members);
        List<RoutingGroup> routingGroups = new ArrayList<>();
        Set<String> fallbackHosts = request.forcedHosts().entrySet().stream().filter(entry -> entry.getValue().stream().map(this::routeName).toList().equals(resolvedFallbackMembers.stream().map(NetworkMember::routeName).toList())).map(Map.Entry::getKey).collect(Collectors.toCollection(LinkedHashSet::new));
        routingGroups.add(new RoutingGroup("fallback", "Fallback", RoutingStrategy.ORDERED, resolvedFallbackMembers.stream().map(NetworkMember::nodeId).toList(), Map.of(), "", fallbackHosts, ""));
        Map<List<String>, Set<String>> forcedRoutes = new LinkedHashMap<>();
        request.forcedHosts().forEach((host, routeNames) -> {
            List<String> normalizedRoutes = routeNames.stream().map(this::routeName).toList();
            if (!normalizedRoutes.equals(resolvedFallbackMembers.stream().map(NetworkMember::routeName).toList())) {
                forcedRoutes.computeIfAbsent(normalizedRoutes, ignored -> new LinkedHashSet<>()).add(host);
            }
        });
        int forcedIndex = 1;
        for (Map.Entry<List<String>, Set<String>> entry : forcedRoutes.entrySet()) {
            List<String> nodes = entry.getKey().stream().map(membersByRoute::get).filter(Objects::nonNull).map(NetworkMember::nodeId).toList();
            if (nodes.size() != entry.getKey().size()) {
                throw new IllegalArgumentException("Forced Host Routing References An Unknown Backend");
            }
            routingGroups.add(new RoutingGroup("forced-" + forcedIndex, "Forced Hosts " + forcedIndex, RoutingStrategy.ORDERED, nodes, Map.of(), "fallback", entry.getValue(), ""));
            forcedIndex++;
        }
        Set<String> presenceNodes = members.stream().filter(member -> member.isProxy() || member.resyncEnabled()).map(NetworkMember::nodeId).collect(Collectors.toCollection(LinkedHashSet::new));
        List<SyncRealm> realms = presenceNodes.size() > 1 ? List.of(SyncRealm.presence("presence", "Presence", presenceNodes)) : List.of();
        List<NetworkMember> runtimeMembers = members.stream().filter(member -> !member.isProxy() && member.isManaged() && member.resyncEnabled()).toList();
        NetworkRuntimePolicy runtime = NetworkRuntimePolicy.disabled();
        if (!runtimeMembers.isEmpty()) {
            int hubPort = portAllocator.allocate(proxyScope, 12442, 12000, 12999, reservations);
            boolean loopbackRuntime = runtimeMembers.stream().allMatch(member -> NetworkRuntimePolicy.sharesLoopback(proxyMember, member));
            String hubAddress = loopbackRuntime ? "127.0.0.1" : providerManagedProxy ? proxyAllocation.address() : reachableHost(proxy);
            runtime = new NetworkRuntimePolicy(true, hubAddress, hubPort, loopbackRuntime ? NetworkTransportSecurity.LOOPBACK : NetworkTransportSecurity.WSS, loopbackRuntime);
        }
        Map<String, Boolean> features = new LinkedHashMap<>(base.features());
        if (runtimeMembers.isEmpty()) {
            features.put(NetworkDefinition.FEATURE_RUNTIME, false);
            features.put(NetworkDefinition.FEATURE_PRESENCE, false);
            features.put(NetworkDefinition.FEATURE_FLOW_EVENTS, false);
            features.put(NetworkDefinition.FEATURE_SHARED_CHAT, false);
            features.put(NetworkDefinition.FEATURE_SHARED_RESOURCES, false);
            features.put(NetworkDefinition.FEATURE_PATH_SYNC, false);
        }
        NetworkDefinition candidate = new NetworkDefinition(base.schemaVersion(), request.networkId().toString(), base.name(), base.revision(), base.proxyInstanceId(), base.desiredState(), base.forwarding(), base.entryPoints(), base.members(), routingGroups, realms, runtime, features, base.sharedDataPolicy(), base.createdAt(), base.updatedAt());
        NetworkValidator.requireValid(candidate);
        return candidate;
    }

    private NetworkDefinition creationCandidateFromContext(Map<String, String> context) {
        try {
            NetworkDefinition candidate = GSON.fromJson(requiredContext(context, "network"), NetworkDefinition.class);
            NetworkValidator.requireValid(candidate);
            return candidate;
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Network creation job context is invalid", exception);
        }
    }

    private NetworkDefinition reSyncCandidateFromContext(Map<String, String> context) {
        try {
            NetworkDefinition candidate = GSON.fromJson(requiredContext(context, "candidate"), NetworkDefinition.class);
            NetworkValidator.requireValid(candidate);
            return candidate;
        } catch (RuntimeException exception) {
            throw new IllegalStateException("ReSync setup job context is invalid", exception);
        }
    }

    private NetworkDefinition secretRotationCandidateFromContext(Map<String, String> context) {
        try {
            NetworkDefinition candidate = GSON.fromJson(requiredContext(context, "network"), NetworkDefinition.class);
            NetworkValidator.requireValid(candidate);
            if (candidate.forwarding().mode() != ForwardingMode.MODERN || !candidate.forwarding().secretReference().equals(requiredContext(context, "newSecretReference"))) {
                throw new IllegalStateException("Forwarding secret rotation context does not match its candidate network");
            }
            return candidate;
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Forwarding secret rotation job context is invalid", exception);
        }
    }

    private NetworkReconciliationPlan routingPlan(NetworkDefinition current, NetworkDefinition candidate, Collection<Instance> instances, Collection<PortReservation> externalReservations) {
        NetworkDiscoveryResult discovery = discoverObserved(candidate, instances, externalReservations == null ? List.of() : externalReservations);
        NetworkReconciliationPlan desired = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discovery), secretStore);
        List<NetworkConfigMutation> mutations = new ArrayList<>(desired.mutations());
        Set<String> desiredHosts = candidate.routingGroups().stream().flatMap(group -> group.forcedHosts().stream()).collect(Collectors.toCollection(LinkedHashSet::new));
        current.routingGroups().stream().flatMap(group -> group.forcedHosts().stream()).filter(host -> !desiredHosts.contains(host)).distinct().forEach(host -> mutations.add(new NetworkConfigMutation(candidate.proxyInstanceId(), "velocity.toml", ConfigurationFormat.TOML, "forced-hosts." + host, "", "", false, true, "Remove " + host, NetworkMutationAction.REMOVE)));
        return new NetworkReconciliationPlan(desired.planId(), desired.networkId(), desired.networkRevision(), desired.createdAt(), mutations, desired.issues(), desired.strategy());
    }

    private NetworkDefinition buildRoutingCandidate(NetworkDefinition network, List<RoutingGroup> routingGroups) {
        return network.nextRevision(network.members(), routingGroups, network.syncRealms(), network.desiredState());
    }

    private NetworkDefinition buildRealmCandidate(NetworkDefinition network, List<SyncRealm> realms) {
        return buildSharedDataCandidate(network, realms, network.features());
    }

    private NetworkDefinition buildSharedDataCandidate(NetworkDefinition network, List<SyncRealm> realms, Map<String, Boolean> features) {
        return buildSharedDataCandidate(network, realms, features, network.sharedDataPolicy());
    }

    private NetworkDefinition buildSharedDataCandidate(NetworkDefinition network, List<SyncRealm> realms, Map<String, Boolean> features, NetworkSharedDataPolicy sharedDataPolicy) {
        List<SyncRealm> normalized = realms == null ? List.of() : List.copyOf(realms);
        Map<String, Boolean> normalizedFeatures = features == null ? network.features() : Map.copyOf(new LinkedHashMap<>(features));
        return network.withSharedData(normalized, normalizedFeatures, sharedDataPolicy);
    }

    private List<RoutingGroup> routingGroupsFromContext(Map<String, String> context) {
        try {
            RoutingGroup[] groups = GSON.fromJson(requiredContext(context, "routingGroups"), RoutingGroup[].class);
            return groups == null ? List.of() : List.of(groups);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Routing job context is invalid", exception);
        }
    }

    private List<SyncRealm> realmsFromContext(Map<String, String> context) {
        try {
            SyncRealm[] realms = GSON.fromJson(requiredContext(context, "syncRealms"), SyncRealm[].class);
            return realms == null ? List.of() : List.of(realms);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Realm job context is invalid", exception);
        }
    }

    private Map<String, Boolean> featuresFromContext(Map<String, String> context, Map<String, Boolean> fallback) {
        String encoded = context.get("features");
        if (encoded == null || encoded.isBlank()) {
            return fallback;
        }
        try {
            Map<String, Boolean> features = GSON.fromJson(encoded, new TypeToken<Map<String, Boolean>>() {
            }.getType());
            return features == null ? fallback : Map.copyOf(new LinkedHashMap<>(features));
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Shared data job context is invalid", exception);
        }
    }

    private NetworkSharedDataPolicy sharedDataPolicyFromContext(Map<String, String> context, NetworkSharedDataPolicy fallback) {
        String encoded = context.get("sharedDataPolicy");
        if (encoded == null || encoded.isBlank()) {
            return fallback;
        }
        try {
            NetworkSharedDataPolicy policy = GSON.fromJson(encoded, NetworkSharedDataPolicy.class);
            return policy == null ? fallback : policy;
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Shared data policy job context is invalid", exception);
        }
    }

    NetworkDefinition buildReSyncCandidate(NetworkDefinition network, Collection<String> instanceIds, Instance proxy, Collection<PortReservation> reservations) {
        Set<String> enabledIds = network.members().stream().filter(member -> !member.isProxy() && member.isManaged() && member.resyncEnabled()).map(NetworkMember::instanceId).collect(Collectors.toCollection(LinkedHashSet::new));
        if (instanceIds != null) {
            instanceIds.stream().filter(Objects::nonNull).map(String::trim).filter(value -> !value.isBlank()).forEach(enabledIds::add);
        }
        Set<String> managedIds = network.members().stream().filter(member -> !member.isProxy() && member.isManaged()).map(NetworkMember::instanceId).collect(Collectors.toSet());
        if (!managedIds.containsAll(enabledIds)) {
            throw new IllegalArgumentException("ReSync can only be enabled for managed backend servers");
        }
        List<NetworkMember> members = network.members().stream().map(member -> {
            boolean enabled = member.isProxy() ? !enabledIds.isEmpty() : member.isManaged() && enabledIds.contains(member.instanceId());
            return new NetworkMember(member.instanceId(), member.nodeId(), member.routeName(), member.role(), member.hostScope(), member.address(), member.port(), member.capacity(), enabled, member.management());
        }).toList();
        NetworkDefinition candidate = network.nextRevision(members, network.routingGroups(), network.syncRealms(), network.desiredState());
        return ensureAttachRuntime(enableReSync(network, candidate), proxy, reservations);
    }

    private NetworkDefinition enableReSync(NetworkDefinition previous, NetworkDefinition network) {
        Set<String> presenceNodes = network.members().stream().filter(member -> member.isProxy() || member.resyncEnabled()).map(NetworkMember::nodeId).collect(Collectors.toCollection(LinkedHashSet::new));
        List<SyncRealm> realms = new ArrayList<>();
        boolean presenceUpdated = false;
        for (SyncRealm realm : network.syncRealms()) {
            if (!realm.defaultPresence()) {
                realms.add(realm);
                continue;
            }
            Set<String> nodes = new LinkedHashSet<>(realm.nodeIds());
            nodes.addAll(presenceNodes);
            realms.add(new SyncRealm(realm.id(), realm.name(), nodes, realm.dataFamilies(), realm.locationPolicy(), realm.persistentDataNamespaces(), realm.retainedSnapshots(), realm.retentionDays()));
            presenceUpdated = true;
        }
        if (!presenceUpdated && presenceNodes.size() > 1 && realms.stream().noneMatch(realm -> realm.id().equals("presence"))) {
            realms.add(SyncRealm.presence("presence", "Presence", presenceNodes));
        }
        Map<String, Boolean> features = new LinkedHashMap<>(network.features());
        features.put(NetworkDefinition.FEATURE_RUNTIME, true);
        features.put(NetworkDefinition.FEATURE_PRESENCE, true);
        features.put(NetworkDefinition.FEATURE_FLOW_EVENTS, true);
        if (previous.members().stream().noneMatch(member -> !member.isProxy() && member.isManaged() && member.resyncEnabled())) {
            features.put(NetworkDefinition.FEATURE_SHARED_CHAT, true);
            features.put(NetworkDefinition.FEATURE_SHARED_RESOURCES, true);
        }
        return new NetworkDefinition(network.schemaVersion(), network.networkId(), network.name(), network.revision(), network.proxyInstanceId(), network.desiredState(), network.forwarding(), network.entryPoints(), network.members(), network.routingGroups(), realms, network.runtime(), features, network.sharedDataPolicy(), network.createdAt(), network.updatedAt());
    }

    private NetworkDefinition ensureAttachRuntime(NetworkDefinition candidate, Instance proxy, Collection<PortReservation> reservations) {
        List<NetworkMember> runtimeMembers = candidate.members().stream().filter(member -> !member.isProxy() && member.isManaged() && member.resyncEnabled()).toList();
        if (runtimeMembers.isEmpty()) {
            return candidate;
        }
        NetworkMember proxyMember = candidate.proxyMember();
        if (proxyMember == null) {
            return candidate;
        }
        if (!proxyMember.resyncEnabled()) {
            List<NetworkMember> enabledMembers = candidate.members().stream().map(member -> member.isProxy()
                ? new NetworkMember(member.instanceId(), member.nodeId(), member.routeName(), member.role(), member.hostScope(), member.address(), member.port(), member.capacity(), true, member.management())
                : member).toList();
            candidate = new NetworkDefinition(candidate.schemaVersion(), candidate.networkId(), candidate.name(), candidate.revision(), candidate.proxyInstanceId(), candidate.desiredState(), candidate.forwarding(), candidate.entryPoints(), enabledMembers, candidate.routingGroups(), candidate.syncRealms(), candidate.runtime(), candidate.features(), candidate.sharedDataPolicy(), candidate.createdAt(), candidate.updatedAt());
            proxyMember = candidate.proxyMember();
        }
        NetworkMember resolvedProxyMember = proxyMember;
        boolean loopback = runtimeMembers.stream().allMatch(member -> NetworkRuntimePolicy.sharesLoopback(resolvedProxyMember, member));
        NetworkRuntimePolicy currentRuntime = candidate.runtime();
        int hubPort = currentRuntime.enabled() ? currentRuntime.hubPort() : allocateRuntimePort(candidate, resolvedProxyMember, reservations);
        NetworkRuntimePolicy runtime;
        if (loopback && (!currentRuntime.enabled() || currentRuntime.security() == NetworkTransportSecurity.LOOPBACK)) {
            runtime = new NetworkRuntimePolicy(true, "127.0.0.1", hubPort, NetworkTransportSecurity.LOOPBACK, true);
        } else if (currentRuntime.enabled() && currentRuntime.security() == NetworkTransportSecurity.WSS) {
            runtime = currentRuntime;
        } else {
            String address = !loopbackAddress(resolvedProxyMember.address()) ? resolvedProxyMember.address() : reachableHost(proxy);
            runtime = new NetworkRuntimePolicy(true, address, hubPort, NetworkTransportSecurity.WSS, false);
        }
        return new NetworkDefinition(candidate.schemaVersion(), candidate.networkId(), candidate.name(), candidate.revision(), candidate.proxyInstanceId(), candidate.desiredState(), candidate.forwarding(), candidate.entryPoints(), candidate.members(), candidate.routingGroups(), candidate.syncRealms(), runtime, candidate.features(), candidate.sharedDataPolicy(), candidate.createdAt(), candidate.updatedAt());
    }

    private int allocateRuntimePort(NetworkDefinition candidate, NetworkMember proxy, Collection<PortReservation> reservations) {
        List<PortReservation> occupied = new ArrayList<>();
        if (reservations != null) {
            occupied.addAll(reservations);
        }
        candidate.members().forEach(member -> occupied.add(new PortReservation(member.hostScope(), member.port(), "network-member", member.instanceId(), member.routeName())));
        candidate.entryPoints().forEach(entry -> occupied.add(new PortReservation(proxy.hostScope(), entry.port(), "network-entry", candidate.networkId(), entry.id())));
        return portAllocator.allocate(proxy.hostScope(), 12442, 12000, 12999, occupied);
    }

    private NetworkMemberRestorePoint captureRestorePoint(NetworkMember member, NetworkPreparedPlan prepared) {
        Map<String, NetworkRestoreEntry> entries = new LinkedHashMap<>();
        List<String> createdSecrets = new ArrayList<>();
        try {
            for (NetworkConfigMutation mutation : prepared.plan().mutations()) {
                if (!mutation.instanceId().equals(member.instanceId())) continue;
                NetworkRestoreEntry entry = restoreEntry(mutation.path(), mutation.format(), mutation.key(), mutation.currentPresent(), mutation.currentValue(), mutation.sensitive(), createdSecrets);
                entries.put(mutation.path() + "\u0000" + mutation.key(), entry);
            }
            return new NetworkMemberRestorePoint(NetworkMemberRestorePoint.CURRENT_SCHEMA_VERSION, member.instanceId(), member.nodeId(), 0, List.copyOf(entries.values()));
        } catch (RuntimeException exception) {
            createdSecrets.forEach(secretStore::deleteRestoreValue);
            throw exception;
        }
    }

    private NetworkMemberRestorePoint captureRestorePoint(NetworkMember member, Collection<NetworkConfigMutation> templates, Map<NetworkConfigDocumentKey, NetworkDocumentSnapshot> originals) {
        NetworkConfigurationAdapters adapters = new NetworkConfigurationAdapters(new DesktopStructuredDocumentParser());
        Map<String, NetworkRestoreEntry> entries = new LinkedHashMap<>();
        List<String> createdSecrets = new ArrayList<>();
        try {
            for (NetworkConfigMutation template : templates) {
                if (!template.instanceId().equals(member.instanceId())) continue;
                NetworkConfigDocumentKey documentKey = new NetworkConfigDocumentKey(member.instanceId(), template.path());
                NetworkDocumentSnapshot original = originals.get(documentKey);
                if (original == null) throw new IllegalStateException("Original configuration backup is missing for " + template.path());
                NetworkConfigurationAdapter adapter = adapters.get(template.format());
                boolean present = original.exists() && adapter.contains(original.content(), template.key());
                String value = present ? adapter.read(original.content(), template.key()) : "";
                NetworkRestoreEntry entry = restoreEntry(template.path(), template.format(), template.key(), present, value, template.sensitive(), createdSecrets);
                entries.put(template.path() + "\u0000" + template.key(), entry);
            }
            return new NetworkMemberRestorePoint(NetworkMemberRestorePoint.CURRENT_SCHEMA_VERSION, member.instanceId(), member.nodeId(), 0, List.copyOf(entries.values()));
        } catch (RuntimeException exception) {
            createdSecrets.forEach(secretStore::deleteRestoreValue);
            throw exception;
        }
    }

    private NetworkRestoreEntry restoreEntry(String path, ConfigurationFormat format, String key, boolean present, String value, boolean sensitive, List<String> createdSecrets) {
        String storedValue = value == null ? "" : value;
        if (sensitive && present) {
            storedValue = secretStore.saveRestoreValue(storedValue);
            createdSecrets.add(storedValue);
        }
        return new NetworkRestoreEntry(path, format, key, present, storedValue, sensitive);
    }

    private Async<NetworkMemberRestorePoint> resolveRestorePoint(NetworkDefinition network, NetworkMember member, Collection<Instance> instances) {
        NetworkJob attachJob = jobManager.getJobs(network.networkId()).stream().filter(job -> job.type() == NetworkJobType.ATTACH).filter(job -> job.context().getOrDefault("instanceId", "").equals(member.instanceId())).filter(job -> job.context().getOrDefault("nodeId", "").equals(member.nodeId())).findFirst().orElse(null);
        if (attachJob == null) return Async.completed(null);
        NetworkMemberRestorePoint stored;
        try {
            stored = restorePointFromContext(attachJob.context());
        } catch (RuntimeException exception) {
            stored = null;
        }
        if (stored != null && stored.entries().stream().filter(NetworkRestoreEntry::present).filter(NetworkRestoreEntry::sensitive).allMatch(entry -> secretStore.canResolveRestoreValue(entry.value()))) return Async.completed(stored);
        List<NetworkJobDocument> documents = attachJob.documents().stream().filter(document -> document.key().instanceId().equals(member.instanceId())).toList();
        if (documents.isEmpty()) return Async.completed(null);
        NetworkReconciliationPlan currentPlan = desiredStatePlanner.plan(DesktopNetworkPlanInput.from(discoverObserved(network, instances, List.of())), secretStore);
        List<NetworkConfigMutation> templates = currentPlan.mutations().stream().filter(mutation -> mutation.instanceId().equals(member.instanceId())).toList();
        return configurationTransaction.readOriginalDocuments(attachJob.jobId(), documents, instances).handle((originals, throwable) -> throwable == null ? captureRestorePoint(member, templates, originals) : null);
    }

    private NetworkMemberRestorePoint restorePointFromContext(Map<String, String> context) {
        String encoded = context == null ? "" : context.getOrDefault("restorePoint", "");
        if (encoded.isBlank()) return null;
        try {
            return GSON.fromJson(encoded, NetworkMemberRestorePoint.class);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Original server configuration restore point is invalid", exception);
        }
    }

    private void deleteRestoreSecrets(NetworkMemberRestorePoint restorePoint) {
        if (restorePoint == null) return;
        restorePoint.entries().stream().filter(NetworkRestoreEntry::sensitive).filter(NetworkRestoreEntry::present).map(NetworkRestoreEntry::value).forEach(secretStore::deleteRestoreValue);
    }

    private Map<String, String> attachContext(NetworkDefinition candidate, NetworkMember member, String routingGroupId, NetworkMemberRestorePoint restorePoint) {
        Map<String, String> context = new LinkedHashMap<>();
        context.put("instanceId", member.instanceId());
        context.put("nodeId", member.nodeId());
        context.put("routeName", member.routeName());
        context.put("role", member.role().name());
        context.put("hostScope", member.hostScope());
        context.put("address", member.address());
        context.put("port", String.valueOf(member.port()));
        context.put("capacity", String.valueOf(member.capacity()));
        context.put("resyncEnabled", String.valueOf(member.resyncEnabled()));
        context.put("management", member.management().name());
        context.put("routingGroupId", routingGroupId == null ? "" : routingGroupId);
        context.put("candidate", GSON.toJson(candidate));
        if (restorePoint != null) context.put("restorePoint", GSON.toJson(restorePoint));
        return Map.copyOf(context);
    }

    private NetworkDefinition attachCandidateFromContext(NetworkDefinition current, Map<String, String> context) {
        String encoded = context.getOrDefault("candidate", "");
        NetworkDefinition candidate = encoded.isBlank() ? current.withMember(memberFromAttachContext(context), context.getOrDefault("routingGroupId", "")) : GSON.fromJson(encoded, NetworkDefinition.class).migrated();
        if (!candidate.networkId().equals(current.networkId()) || candidate.revision() != current.revision() + 1) {
            throw new IllegalStateException("Attach job candidate is stale");
        }
        NetworkValidator.requireValid(candidate);
        return candidate;
    }

    private NetworkMember memberFromAttachContext(Map<String, String> context) {
        try {
            return new NetworkMember(requiredContext(context, "instanceId"), requiredContext(context, "nodeId"), requiredContext(context, "routeName"), NetworkMemberRole.valueOf(requiredContext(context, "role")), requiredContext(context, "hostScope"), requiredContext(context, "address"), Integer.parseInt(requiredContext(context, "port")), Integer.parseInt(context.getOrDefault("capacity", "0")), Boolean.parseBoolean(context.getOrDefault("resyncEnabled", "true")), NetworkMemberManagement.valueOf(context.getOrDefault("management", NetworkMemberManagement.MANAGED.name())));
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("Attach job context is invalid", exception);
        }
    }

    private Async<Map<String, NetworkProviderAllocation>> resolveProviderAllocations(Collection<Instance> instances) {
        List<Instance> providers = instances == null ? List.of() : instances.stream().filter(Objects::nonNull).filter(providerAllocationService::isProviderManaged).toList();
        if (providers.isEmpty()) {
            return Async.completed(Map.of());
        }
        List<Async<NetworkProviderAllocation>> resolutions = providers.stream().map(providerAllocationService::resolve).toList();
        return Async.allOf(resolutions.toArray(Async[]::new)).thenApply(unused -> {
            Map<String, NetworkProviderAllocation> allocations = new LinkedHashMap<>();
            resolutions.stream().map(Async::join).filter(Objects::nonNull).forEach(allocation -> allocations.put(allocation.instanceId(), allocation));
            return Map.copyOf(allocations);
        });
    }

    private List<Instance> instancesForIds(Collection<Instance> instances, Collection<String> instanceIds) {
        if (instances == null || instanceIds == null || instanceIds.isEmpty()) {
            return List.of();
        }
        Set<String> ids = new LinkedHashSet<>(instanceIds);
        return instances.stream().filter(Objects::nonNull).filter(instance -> ids.contains(instance.getInstanceId())).toList();
    }

    private void validateProviderAllocations(NetworkDefinition network, Collection<Instance> instances, Map<String, NetworkProviderAllocation> allocations) {
        Map<String, Instance> instancesById = indexInstances(instances);
        for (NetworkMember member : network.members()) {
            if (!member.isManaged()) {
                continue;
            }
            Instance instance = instancesById.get(member.instanceId());
            validateProviderAllocation(member, instance, allocations.get(member.instanceId()));
        }
    }

    private void validateProviderAllocation(NetworkMember member, Instance instance, NetworkProviderAllocation allocation) {
        boolean providerEndpoint = member.hostScope().startsWith("ptero:") || member.hostScope().startsWith("calagopus:") || member.hostScope().startsWith("restudio:");
        if (instance == null) {
            if (providerEndpoint) {
                throw new IllegalStateException("Provider Server Is Unavailable For " + member.routeName());
            }
            return;
        }
        if (!providerAllocationService.isProviderManaged(instance)) {
            if (providerEndpoint) {
                throw new IllegalStateException("Provider Backend Changed After Review For " + member.routeName());
            }
            return;
        }
        if (allocation == null) {
            throw new IllegalStateException("Provider Allocation Is Unavailable For " + member.routeName());
        }
        if (!member.address().equalsIgnoreCase(allocation.address()) || member.port() != allocation.port() || !member.hostScope().equals(allocation.hostScope())) {
            throw new IllegalStateException("Provider Allocation Changed After Review For " + member.routeName());
        }
    }

    private String requiredContext(Map<String, String> context, String key) {
        String value = context == null ? "" : context.getOrDefault(key, "").trim();
        if (value.isBlank()) {
            throw new IllegalArgumentException("Missing job context " + key);
        }
        return value;
    }

    private Map<String, Instance> indexInstances(Collection<Instance> instances) {
        Map<String, Instance> indexed = new LinkedHashMap<>();
        if (instances != null) {
            instances.stream().filter(Objects::nonNull).forEach(instance -> {
                if (indexed.putIfAbsent(instance.getInstanceId(), instance) != null) throw new IllegalArgumentException("Duplicate Network Server Identity");
            });
        }
        return indexed;
    }

    private void requireManagedServersStopped(NetworkDefinition network, Collection<Instance> instances, String message) {
        Map<String, Instance> instancesById = indexInstances(instances);
        for (NetworkMember member : network.members()) {
            if (!member.isManaged()) {
                continue;
            }
            Instance instance = instancesById.get(member.instanceId());
            if (instance == null) {
                throw new IllegalStateException("Server Is Unavailable: " + member.routeName());
            }
            if (!isStopped(instance)) {
                throw new IllegalStateException(message);
            }
        }
    }

    private synchronized void deleteUnusedSecret(String secretReference) {
        if (secretReference == null || secretReference.isBlank()) {
            return;
        }
        boolean used = networks.values().stream().anyMatch(network -> network.forwarding().secretReference().equals(secretReference));
        if (!used) {
            secretStore.deleteForwardingSecret(secretReference);
        }
    }

    private boolean isStopped(Instance instance) {
        return instance.getState() == InstanceState.STOPPED || instance.getState() == InstanceState.CRASHED;
    }

    private int observedPort(Instance instance, int fallback) {
        try {
            int port = Integer.parseInt(instance.getServerProperties().getProperty("server-port", String.valueOf(fallback)).trim());
            return port >= 1 && port <= 65535 ? port : fallback;
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private String reachableHost(Instance instance) {
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().credentials == null) {
            return "";
        }
        String host = instance.getBackendConfig().credentials.getOrDefault("host", "").trim();
        if (!host.contains("://")) {
            return host;
        }
        try {
            String resolved = URI.create(host).getHost();
            return resolved == null ? "" : resolved;
        } catch (IllegalArgumentException exception) {
            return "";
        }
    }

    private void releaseMutationLock(String networkId) {
        synchronized (mutationGuard) {
            mutationLocks.remove(networkId);
        }
        scheduleCatalogRefresh();
        recoverReleasedNetworks();
    }

    private <T> Async<T> withMutationLock(String networkId, Supplier<Async<T>> operation) {
        return withMutationLock(networkId, "", false, operation);
    }

    private <T> Async<T> withReviewedJob(NetworkJob job, Supplier<Async<T>> operation) {
        return withMutationLock(job.networkId(), job.jobId(), false, () -> {
            if (jobManager.getJob(job.jobId()).filter(job::equals).isEmpty()) {
                return Async.failed(new IllegalStateException("Network Operation Changed. Refresh Before Continuing"));
            }
            return operation.get();
        });
    }

    private synchronized void requireCurrent(String networkId, NetworkDefinition expected) {
        requireCatalog();
        Path target = repository.getDirectory().resolve(networkId + ".json");
        NetworkRepository.Catalog loaded = repository.loadCatalog(networks, Set.of(target));
        if (loaded.failure() == null && Objects.equals(networks.get(networkId), expected) && loaded.networks().size() == networks.size()
                && loaded.networks().stream().allMatch(network -> network.equals(networks.get(network.networkId())))) return;
        catalogChanged(target);
        if (loaded.failure() != null) throw loaded.failure();
        throw new IllegalStateException("Network Changed In Another Remotely Session. Refresh And Try Again");
    }

    private void refreshOwned(String networkId, NetworkDefinition expected) {
        requireCurrent(networkId, expected);
        boolean changed = jobManager.refreshOwned(networkId);
        changed |= lifecycleJobManager.refreshOwned(networkId);
        if (changed) notifyNetworkViews();
    }

    private <T> Async<T> withMutationLock(String networkId, String recoveryJobId, boolean saved, Supplier<Async<T>> operation) {
        synchronized (mutationGuard) {
            if (!mutationLocks.add(networkId)) {
                return saved ? Async.completed(null) : Async.failed(new IllegalStateException("Network has an active operation"));
            }
        }
        NetworkDefinition expected = networkCatalog.byId().get(networkId);
        Async<T> result = Async.pending();
        try {
            AsyncTools.supply(runtimeScheduler, () -> ownership.run(networkId, saved, () -> {
                refreshOwned(networkId, expected);
                if (!saved) requireSavedRecovery(networkId);
                if (jobManager.getJobs(networkId).stream().anyMatch(job -> enrollmentRenewal(job) && !job.jobId().equals(recoveryJobId)
                        && "true".equals(job.context().get("enrollmentMetadataPending")))) {
                    throw new IllegalStateException("Resume Or Roll Back Server Enrollment Renewal Before Changing This Network");
                }
                return operation.get();
            })).thenCompose(future -> future).whenComplete((value, failure) -> {
                releaseMutationLock(networkId);
                if (failure == null) result.complete(value);
                else result.fail(failure);
            });
        } catch (RuntimeException exception) {
            releaseMutationLock(networkId);
            result.fail(exception);
        }
        return result;
    }

    private NetworkDefinition completionCandidate(NetworkJob job, NetworkDefinition fallback) {
        String encoded = job.context().getOrDefault("candidate", "");
        if (encoded.isBlank()) return fallback;
        NetworkDefinition candidate = GSON.fromJson(encoded, NetworkDefinition.class).migrated();
        if (!candidate.networkId().equals(fallback.networkId()) || candidate.revision() != fallback.revision()) {
            throw new IllegalStateException("Network Candidate Does Not Match Its Job");
        }
        NetworkDefinition comparable = new NetworkDefinition(candidate.schemaVersion(), candidate.networkId(), candidate.name(), candidate.revision(), candidate.proxyInstanceId(),
                candidate.desiredState(), candidate.forwarding(), candidate.entryPoints(), candidate.members(), candidate.routingGroups(), candidate.syncRealms(), candidate.runtime(),
                candidate.features(), candidate.sharedDataPolicy(), candidate.createdAt(), fallback.updatedAt());
        if (!comparable.equals(fallback)) throw new IllegalStateException("Network Candidate Conflicts With Its Job");
        return candidate;
    }

    private void requireCommittedCandidate(NetworkJob job, NetworkDefinition current) {
        if (!completionCandidate(job, current).equals(current)) throw new IllegalStateException("Committed Network Conflicts With Its Job");
    }

    private void requireCatalog() {
        if (closed) throw new IllegalStateException("Network Manager Is Closed");
        if (!loadError.isBlank()) throw new IllegalStateException("Network Metadata Is Unavailable: " + loadError);
    }

    private void requireMetadataJob(NetworkJob job) {
        requireCatalog();
        jobManager.requireFinalizationJob(job);
    }

    private record BindingTarget(Instance instance, NetworkJobManager.FinalizationMember identity, String previousNode) {
    }

    private NetworkJobManager.FinalizationMember bindingIdentity(String instanceId, Instance instance, String networkId, String nodeId, long revision) {
        if (instance == null) return new NetworkJobManager.FinalizationMember(instanceId, "", "", "", Map.of(), networkId, nodeId, revision, false, false);
        BackendConfig config = instance.getBackendConfig();
        return new NetworkJobManager.FinalizationMember(instanceId, instance.getPath(), instance.getStorageMode().name(),
                config == null || config.type == null ? "" : config.type, config == null ? Map.of() : config.credentials,
                networkId, nodeId, revision, instance.isTemporary(), true);
    }

    private boolean bindingMatches(Instance instance, NetworkJobManager.FinalizationMember identity) {
        return identity.networkId().equals(instance.getNetworkId()) && identity.nodeId().equals(instance.getNetworkNodeId())
                && identity.revision() == instance.getNetworkRevision();
    }

    private Async<Void> finalizeBindings(NetworkJob job, NetworkDefinition network, Collection<Instance> instances,
                                         Map<String, String> removed, Supplier<Async<Void>> effects) {
        Map<String, Instance> indexed = indexInstances(instances);
        Map<String, BindingTarget> targets = new LinkedHashMap<>();
        if (network != null) {
            for (NetworkMember member : network.members()) {
                Instance instance = indexed.get(member.instanceId());
                if (instance == null && member.isManaged()) return Async.failed(new IllegalStateException("Network Server Is Unavailable: " + member.routeName()));
                if (instance != null && instance.isTemporary()) return Async.failed(new IllegalStateException("Network Server Metadata Is Temporary"));
                targets.put(member.instanceId(), new BindingTarget(instance,
                        bindingIdentity(member.instanceId(), instance, network.networkId(), member.nodeId(), network.revision()), ""));
            }
        }
        Set<String> requiredRemoved = job.type() == NetworkJobType.DETACH
                ? NetworkMemberManagement.EXTERNAL.name().equals(job.context().get("management")) ? Set.of() : removed.keySet()
                : job.context().containsKey("managedMemberIds") ? commaSeparated(job.context().get("managedMemberIds")) : removed.keySet();
        for (String id : removed.keySet()) {
            NetworkDefinition owner = networkCatalog.byInstanceId().get(id);
            if (network == null && owner != null && !job.networkId().equals(owner.networkId())) continue;
            Instance instance = indexed.get(id);
            if (network != null && instance == null && requiredRemoved.contains(id)) return Async.failed(new IllegalStateException("Removed Server Is Unavailable For Metadata Update"));
            if (instance != null && instance.isTemporary()) return Async.failed(new IllegalStateException("Network Server Metadata Is Temporary"));
            if (instance != null && !instance.getNetworkId().isBlank() && (!job.networkId().equals(instance.getNetworkId())
                    || !removed.get(id).isBlank() && !removed.get(id).equals(instance.getNetworkNodeId()) || instance.getNetworkRevision() > job.networkRevision())) {
                return Async.failed(new IllegalStateException("Removed Server Binding Changed"));
            }
            targets.put(id, new BindingTarget(instance, bindingIdentity(id, instance, "", "", 0), removed.get(id)));
        }
        List<BindingTarget> prepared = targets.values().stream().sorted(Comparator.comparing(target -> target.identity().instanceId())).toList();
        NetworkJobManager.FinalizationState state = new NetworkJobManager.FinalizationState(network, prepared.stream().map(BindingTarget::identity).toList());
        NetworkJobManager.FinalizationTicket ticket;
        long epoch;
        synchronized (this) {
            requireMetadataJob(job);
            if (!Objects.equals(networks.get(job.networkId()), network)) return Async.failed(new IllegalStateException("Network Changed Before Metadata Completion"));
            epoch = metadataEpoch;
            requireFinalizationTargets(job, network, instances, prepared, epoch, false);
            ticket = jobManager.prepareFinalization(job, state);
            boolean matches = prepared.stream().allMatch(target -> target.instance() == null || bindingMatches(target.instance(), target.identity()));
            if (ticket.completed() && !matches) Profiler.record("remotely.network.finalization.binding-mismatch", 0);
            if (ticket.completed() && matches) {
                requireFinalizationTargets(job, network, instances, prepared, epoch, true);
                jobManager.checkFinalization(ticket);
                Profiler.record("remotely.network.finalization.skipped", 0);
                return Async.completed(null);
            }
            jobManager.invalidateFinalization(ticket);
        }
        List<Async<Throwable>> saves = new ArrayList<>();
        for (BindingTarget target : prepared) {
            if (target.instance() == null) continue;
            Async<Void> saved;
            try {
                synchronized (this) {
                    requireMetadataJob(job);
                    if (metadataEpoch != epoch || !Objects.equals(networks.get(job.networkId()), network)) throw new IllegalStateException("Network Changed Before Metadata Save");
                    requireFinalizationTargets(job, network, instances, prepared, epoch, false);
                    jobManager.checkFinalization(ticket);
                    saved = profileFinalization("remotely.network.finalization.member-save", () -> saveBinding(job, target));
                }
            } catch (RuntimeException failure) { saved = Async.failed(failure); }
            saves.add(saved.handle((unused, failure) -> failure));
        }
        return Async.allOf(saves.toArray(Async[]::new)).thenCompose(unused -> {
            for (Async<Throwable> saved : saves) {
                if (saved.value() != null) return Async.failed(saved.value());
            }
            synchronized (this) {
                requireFinalizationTargets(job, network, instances, prepared, epoch, true);
                jobManager.checkFinalization(ticket);
                return profileFinalization("remotely.network.finalization.effects", effects);
            }
        }).thenRun(() -> {
            synchronized (this) {
                requireFinalizationTargets(job, network, instances, prepared, epoch, true);
                jobManager.completeFinalization(ticket);
            }
        });
    }

    private void requireFinalizationTargets(NetworkJob job, NetworkDefinition network, Collection<Instance> instances,
                                            List<BindingTarget> targets, long epoch, boolean bound) {
        requireMetadataJob(job);
        requireFinalizationTargets(job.networkId(), job.networkRevision(), network, instances, targets, epoch, bound);
    }

    private void requireFinalizationTargets(String networkId, long networkRevision, NetworkDefinition network, Collection<Instance> instances,
                                            List<BindingTarget> targets, long epoch, boolean bound) {
        if (metadataEpoch != epoch || networks.get(networkId) != network) {
            throw new IllegalStateException("Network Changed During Metadata Completion");
        }
        Map<String, Instance> indexed = indexInstances(instances);
        for (BindingTarget target : targets) {
            NetworkJobManager.FinalizationMember identity = target.identity();
            Instance instance = indexed.get(identity.instanceId());
            NetworkDefinition owner = networkCatalog.byInstanceId().get(identity.instanceId());
            if (owner != null && !owner.networkId().equals(identity.networkId())) {
                throw new IllegalStateException("Network Server Membership Changed During Metadata Completion");
            }
            if (!bound && instance != null && !instance.getNetworkId().isBlank() && (!networkId.equals(instance.getNetworkId())
                    || !identity.networkId().isBlank() && (!identity.nodeId().equals(instance.getNetworkNodeId()) || instance.getNetworkRevision() > identity.revision())
                    || identity.networkId().isBlank() && (instance.getNetworkRevision() > networkRevision
                    || !target.previousNode().isBlank() && !target.previousNode().equals(instance.getNetworkNodeId())))) {
                throw new IllegalStateException("Network Server Binding Changed During Metadata Completion");
            }
            if (instance != target.instance() || !identity.equals(bindingIdentity(identity.instanceId(), instance, identity.networkId(), identity.nodeId(), identity.revision()))
                    || bound && instance != null && !bindingMatches(instance, identity)) {
                throw new IllegalStateException("Network Server Changed During Metadata Completion");
            }
        }
    }

    private Async<Void> saveBinding(NetworkJob job, BindingTarget target) {
        return saveBinding(job.networkId(), job.networkRevision(), target);
    }

    private Async<Void> saveBinding(String networkId, long networkRevision, BindingTarget target) {
        Instance instance = target.instance();
        NetworkJobManager.FinalizationMember identity = target.identity();
        synchronized (instance) {
            if (!instance.getNetworkId().isBlank() && (!networkId.equals(instance.getNetworkId())
                    || !identity.networkId().isBlank() && (!identity.nodeId().equals(instance.getNetworkNodeId()) || instance.getNetworkRevision() > identity.revision())
                    || identity.networkId().isBlank() && (instance.getNetworkRevision() > networkRevision
                    || !target.previousNode().isBlank() && !target.previousNode().equals(instance.getNetworkNodeId())))) {
                throw new IllegalStateException("Network Server Binding Changed Before Metadata Save");
            }
            if (!identity.equals(bindingIdentity(identity.instanceId(), instance, identity.networkId(), identity.nodeId(), identity.revision()))) {
                throw new IllegalStateException("Network Server Changed Before Metadata Save");
            }
            if (identity.networkId().isBlank()) instance.clearNetworkBinding();
            else instance.bindNetwork(identity.networkId(), identity.nodeId(), identity.revision());
            return save(instance);
        }
    }

    private NetworkDefinition commitFinalization(NetworkDefinition network) {
        try (var ignored = Profiler.scope("remotely.network.finalization.network-persist")) {
            return saveInternal(network, true);
        }
    }

    private Async<Void> profileFinalization(String stage, Supplier<Async<Void>> operation) {
        long started = Profiler.start();
        Async<Void> result;
        try {
            result = Objects.requireNonNull(operation.get());
        } catch (RuntimeException | Error failure) {
            Profiler.record(stage + ".failed", 0);
            Profiler.end(stage, started);
            throw failure;
        }
        result.whenComplete((unused, failure) -> {
            if (failure != null) Profiler.record(stage + ".failed", 0);
            Profiler.end(stage, started);
        });
        return result;
    }

    private Async<Void> awaitBindings(List<Async<Void>> saves) {
        List<Async<Throwable>> results = saves.stream().map(save -> save.handle((unused, failure) -> failure)).toList();
        return Async.allOf(results.toArray(Async[]::new)).thenCompose(unused -> {
            for (Async<Throwable> result : results) {
                if (result.value() != null) return Async.failed(result.value());
            }
            return Async.completed(null);
        });
    }

    private Async<Void> save(Instance instance) {
        try {
            return JvmAsyncBridge.fromFuture(instance.save());
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    private record NetworkCatalog(List<NetworkDefinition> networks, Map<String, NetworkDefinition> byId, Map<String, NetworkDefinition> byInstanceId) {
        private static NetworkCatalog empty() {
            return new NetworkCatalog(List.of(), Map.of(), Map.of());
        }
    }

    private record ResolvedAttach(NetworkDefinition base, NetworkDefinition candidate, NetworkMember member, String routingGroupId) {
    }

    record InstanceBinding(Instance instance, String networkId, String nodeId, long revision) {
        private void restore() {
            if (networkId == null || networkId.isBlank() || nodeId == null || nodeId.isBlank()) {
                instance.clearNetworkBinding();
                return;
            }
            instance.bindNetwork(networkId, nodeId, revision);
        }
    }

    private record CreationBinding(String instanceId, String networkId, String nodeId, long revision) {
    }

}
