package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.network.DesktopNetworkManager;
import redxax.oxy.remotely.network.ForwardingMode;
import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkDiscoveryResult;
import redxax.oxy.remotely.network.NetworkDiscoveryService;
import redxax.oxy.remotely.network.NetworkJob;
import redxax.oxy.remotely.network.NetworkJobStatus;
import redxax.oxy.remotely.network.NetworkJobType;
import redxax.oxy.remotely.network.NetworkLifecycleJob;
import redxax.oxy.remotely.network.NetworkLifecycleOperation;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.NetworkMemberRole;
import redxax.oxy.remotely.network.NetworkPreflightReport;
import redxax.oxy.remotely.network.NetworkRuntimeNodeStatus;
import redxax.oxy.remotely.network.NetworkRuntimeSnapshot;
import redxax.oxy.remotely.network.NetworkHostScope;
import redxax.oxy.remotely.network.protocol.NetworkMemberSource;
import restudio.rebase.Rebase;
import restudio.rebase.api.unified.InstanceApi;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public class DesktopNetworkOverviewProvider implements NetworkOverviewProvider {
    private final RemotelyClient client;
    private final DesktopNetworkManager manager;
    private final ServerIconManager iconManager;
    private record Observation(Instance instance, Consumer<InstanceState> listener) {}

    private final Set<Consumer<OverviewState>> listeners = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Consumer<List<NetworkDefinition>> definitionsChanged = ignored -> reloadListeners();
    private final List<BiConsumer<String, String>> serverStateListeners = new ArrayList<>();
    private final Map<String, Observation> observedInstances = new LinkedHashMap<>();
    private final Runnable inventoryChanged = this::inventoryChanged;
    private volatile long inventoryGeneration;
    private String loadedNetworkId = "";
    private long listenerGeneration;
    private boolean reloading;
    private InstanceManager observedManager;

    public DesktopNetworkOverviewProvider(RemotelyClient client, DesktopNetworkManager manager) {
        this.client = Objects.requireNonNull(client, "client");
        this.manager = Objects.requireNonNull(manager, "manager");
        this.iconManager = new ServerIconManager(new DesktopServerIconProvider(DesktopRemotelyPaths.appDir()));
    }

    @Override
    public Async<OverviewState> load(String networkId) {
        return Async.supplyAsync(() -> snapshot(networkId));
    }

    @Override
    public Async<Void> prepareResourceInventory(Object target) {
        if (!(target instanceof Instance instance)) return NetworkOverviewProvider.unavailable("Server Is Unavailable");
        return Async.supplyAsync(() -> {
            ServerBackend backend = instance.getBackend();
            if (backend == null) throw new IllegalStateException("Server Access Is Unavailable");
            ControllerUiAccess access = backend.getFeature(ControllerUiAccess.class).orElse(null);
            return access == null ? Async.<Void>completed(null) : access.refresh();
        }).thenCompose(ready -> ready);
    }

    @Override
    public BooleanSupplier mutationAdmission() {
        return NetworkOverviewProvider.mutationAdmission(client);
    }

    @Override
    public Async<OverviewState> loadForServer(String serverId) {
        NetworkDefinition network = manager.getNetworkForInstance(serverId).orElse(null);
        return network == null ? NetworkOverviewProvider.unavailable("Network Is Unavailable") : load(network.networkId());
    }

    @Override
    public Async<NetworkDefinition> save(String networkId, SaveRequest request) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(current -> {
            if (current.revision() != request.expectedRevision()) throw new IllegalStateException("Network Changed. Review Your Settings Before Saving");
            if (!request.routingGroups().equals(current.routingGroups()) || !request.syncRealms().equals(current.syncRealms())
                    || !request.features().equals(current.features()) || !request.sharedDataPolicy().equals(current.sharedDataPolicy())) {
                requireConfiguration(current, instances());
            }
            Async<NetworkDefinition> result = Async.completed(current);
            if (!request.name().equals(current.name())) {
                result = result.thenApply(updated -> {
                    NetworkDefinition renamed = manager.save(updated.renamed(request.name()));
                    manager.reconcileInstanceBindings(instances());
                    return renamed;
                });
            }
            if (!request.routingGroups().equals(current.routingGroups())) {
                result = result.thenCompose(updated -> manager.prepareRouting(updated, request.routingGroups(), instances())
                        .thenCompose(prepared -> manager.runPreparedRouting(prepared, instances(), "Network Overview"))
                        .thenApply(job -> requireSuccess(job, "Routing Changes Did Not Finish"))
                        .thenApply(ignored -> requireNetwork(networkId)));
            }
            if (!request.syncRealms().equals(current.syncRealms())
                    || !request.features().equals(current.features())
                    || !request.sharedDataPolicy().equals(current.sharedDataPolicy())) {
                result = result.thenCompose(updated -> manager.prepareSharedData(updated, request.syncRealms(), request.features(), request.sharedDataPolicy(), instances())
                        .thenCompose(prepared -> manager.runPreparedRealms(prepared, instances(), "Network Overview"))
                        .thenApply(job -> requireSuccess(job, "Shared Network Changes Did Not Finish"))
                        .thenApply(ignored -> requireNetwork(networkId)));
            }
            return result;
        });
    }

    @Override
    public Async<NetworkLifecycleJob> lifecycle(String networkId, NetworkLifecycleOperation operation) {
        return Async.supplyAsync(() -> requireNetwork(networkId))
                .thenCompose(network -> manager.runLifecycle(network, instances(), operation, "Network Overview"));
    }

    @Override
    public Async<NetworkLifecycleJob> memberLifecycle(String networkId, String memberId, NetworkLifecycleOperation operation) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            NetworkMember member = network.members().stream().filter(value -> value.nodeId().equals(memberId)).findFirst().orElse(null);
            return member == null ? NetworkOverviewProvider.unavailable("Server Is Unavailable")
                    : manager.runMemberLifecycle(network, member, instances(), operation, "Network Overview");
        });
    }

    @Override
    public Async<NetworkJob> attach(String networkId, AttachRequest request) {
        BooleanSupplier current = mutationAdmission();
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            requireAdmission(current);
            List<Instance> snapshot = instances();
            requireConfiguration(network, snapshot);
            Instance instance = findInstance(snapshot, request.serverId());
            if (instance == null) {
                return NetworkOverviewProvider.unavailable("Server Is Unavailable");
            }
            ServerScreenHost host = client.getHost().serverScreenHost(client);
            requireAttachment(network, instance, host);
            boolean installReSync = request.installReSync() && host.networkMemberSupportsReSync(instance);
            String address = defaultAddress(network, instance);
            int port = observedPort(instance, 25566);
            return requireStopped(network, snapshot, instance, host).thenCompose(ignored -> Async.supplyAsync(() -> {
                requireAdmission(current);
                requireRevision(network);
                requireAttachment(network, instance, host);
                if (installReSync) {
                    Instance proxy = findInstance(snapshot, network.proxyInstanceId());
                    List<Instance> targets = !network.runtime().enabled() && proxy != null && !NetworkReSyncSetup.isInstalled(proxy)
                            ? List.of(proxy, instance) : List.of(instance);
                    NetworkReSyncSetup.SetupResult result = NetworkReSyncSetup.installLatest(targets);
                    if (!result.successful()) throw new IllegalStateException(result.failureMessage());
                }
                return null;
            })).thenCompose(ignored -> {
                requireAdmission(current);
                requireRevision(network);
                return manager.prepareAttach(network, instance, instance.getName(), NetworkMemberRole.CUSTOM, request.joinRule(), address,
                        port, 0, installReSync, instances(), List.of());
            }).thenCompose(prepared -> {
                requireAdmission(current);
                return manager.runPreparedAttach(prepared, instances(), "Network Overview");
            });
        });
    }

    @Override
    public Async<NetworkJob> attachExternal(String networkId, ExternalAttachRequest request) {
        BooleanSupplier current = mutationAdmission();
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            requireAdmission(current);
            List<Instance> snapshot = instances();
            requireConfiguration(network, snapshot);
            return manager.prepareExternalAttach(network, request.name(), NetworkMemberRole.CUSTOM,
                    request.joinRule(), request.address(), request.port(), request.capacity(), snapshot, List.of())
                    .thenCompose(prepared -> {
                        requireAdmission(current);
                        requireRevision(network);
                        return manager.runPreparedAttach(prepared, instances(), "Network Overview");
                    });
        });
    }

    @Override
    public Async<NetworkJob> detach(String networkId, String memberId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            requireConfiguration(network, instances());
            NetworkMember member = network.members().stream().filter(value -> value.nodeId().equals(memberId)).findFirst().orElse(null);
            if (member == null) {
                return NetworkOverviewProvider.unavailable("Server Is Unavailable");
            }
            Instance instance = findInstance(member.instanceId());
            if (member.isManaged() && instance == null) {
                return NetworkOverviewProvider.unavailable("Server Is Unavailable");
            }
            return member.isManaged()
                    ? manager.detachSafely(network, instance, instances(), "Network Overview")
                    : manager.detachExternalSafely(network, member, instances(), "Network Overview");
        });
    }

    @Override
    public Async<NetworkJob> dissolve(String networkId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            requireConfiguration(network, instances());
            return manager.dissolveSafely(network, instances(), "Network Overview");
        });
    }

    @Override
    public Async<NetworkPreflightReport> preflight(String networkId) {
        return Async.supplyAsync(() -> requireNetwork(networkId))
                .thenCompose(network -> manager.runPreflight(network, instances()));
    }

    @Override
    public Async<NetworkJob> rotateSecret(String networkId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            List<Instance> snapshot = instances();
            requireConfiguration(network, snapshot);
            return applyModernForwarding(network, snapshot);
        });
    }

    @Override
    public Async<NetworkJob> reconcile(String networkId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            List<Instance> snapshot = instances();
            requireConfiguration(network, snapshot);
            manager.reconcileInstanceBindings(snapshot);
            return manager.runJob(network, snapshot, List.of(), NetworkJobType.RECONCILE, "Network Overview");
        });
    }

    private Async<NetworkJob> applyModernForwarding(NetworkDefinition network, List<Instance> instances) {
        return manager.prepareSecretRotation(network, instances)
                .thenCompose(prepared -> manager.runPreparedSecretRotation(prepared, instances, "Network Overview")
                        .whenComplete((job, failure) -> {
                            if (failure != null) manager.discardPreparedSecretRotation(prepared);
                        }));
    }

    @Override
    public NetworkCapability enrollmentCapability() {
        String issue = catalogIssue();
        return issue.isBlank() ? NetworkCapability.supported("enrollmentRenewal", "desktop")
                : NetworkCapability.unavailable("enrollmentRenewal", issue, "desktop");
    }

    @Override
    public Async<NetworkJob> renewServerEnrollment(String networkId, String nodeId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network ->
                manager.renewServerEnrollment(network, nodeId, instances(), "Network Overview"));
    }

    @Override
    public Async<NetworkJob> resumeJob(String networkId, String jobId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            requireConfiguration(network, instances());
            return manager.resumeJob(jobId, instances(), List.of());
        });
    }

    @Override
    public Async<NetworkJob> rollbackJob(String networkId, String jobId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            requireConfiguration(network, instances());
            return manager.rollbackJob(jobId, instances());
        });
    }

    @Override
    public Async<NetworkLifecycleJob> resumeLifecycle(String networkId, String jobId) {
        return Async.supply(() -> requireNetwork(networkId)).thenCompose(network -> manager.resumeLifecycle(jobId, instances()));
    }

    @Override
    public Async<Void> runtimeNodeMode(String networkId, String nodeId, NetworkRuntimeNodeStatus status) {
        return Async.supply(() -> requireNetwork(networkId)).thenCompose(network -> manager.setRuntimeNodeMode(networkId, nodeId, status));
    }

    @Override
    public Async<NetworkJob> installReSync(String networkId) {
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            List<Instance> snapshot = instances();
            requireConfiguration(network, snapshot);
            Map<String, Instance> managed = members(network, snapshot);
            List<Instance> backends = reSyncBackends(network, managed);
            if (backends.isEmpty()) return NetworkOverviewProvider.unavailable("Add A Managed Server That Supports ReSync");
            Instance proxy = managed.get(network.proxyInstanceId());
            if (proxy == null) return NetworkOverviewProvider.unavailable("Network Proxy Is Unavailable");
            List<Instance> targets = new ArrayList<>(backends);
            targets.addFirst(proxy);
            List<String> backendIds = backends.stream().map(Instance::getInstanceId).toList();
            return Async.supplyAsync(() -> {
                        requireRevision(network);
                        return NetworkReSyncSetup.installLatest(targets);
                    })
                    .thenApply(result -> {
                        if (!result.successful()) {
                            throw new IllegalStateException(result.failureMessage());
                        }
                        return network;
                    })
                    .thenCompose(updated -> manager.enableReSyncSafely(updated, backendIds, instances(), "Network Overview"));
        });
    }

    @Override
    public Async<Void> executeProxyCommand(String networkId, String command) {
        return Async.supply(() -> requireNetwork(networkId)).thenCompose(network -> manager.executeRuntimeProxyCommand(networkId, command));
    }

    @Override
    public Async<Void> broadcastMessage(String networkId, String message) {
        return Async.supply(() -> requireNetwork(networkId)).thenCompose(network -> manager.broadcastRuntimeMessage(networkId, message));
    }

    @Override
    public Async<NetworkCreationContext> serverCreationContext(String networkId) {
        String issue = catalogIssue();
        if (!issue.isBlank()) return NetworkOverviewProvider.unavailable(issue);
        NetworkDefinition network = manager.getNetwork(networkId).orElse(null);
        if (network == null) return NetworkOverviewProvider.unavailable("Network Is Unavailable");
        Instance proxy = findInstance(network.proxyInstanceId());
        if (proxy == null) return NetworkOverviewProvider.unavailable("Proxy Is Unavailable");
        BackendConfig backend = proxy.getBackendConfig();
        if (backend == null || "LOCAL".equalsIgnoreCase(backend.type)) return Async.completed(new NetworkCreationContext(false, null));
        if (!"SSH".equalsIgnoreCase(backend.type)) return NetworkOverviewProvider.unavailable("Create Servers Through This Server's Provider");
        ServerScreenHost host = client.getHost().serverScreenHost(client);
        String hostId = backend.credentials == null ? "" : backend.credentials.getOrDefault("hostId", "");
        String address = backend.credentials == null ? "" : backend.credentials.getOrDefault("host", "");
        String port = backend.credentials == null ? "22" : backend.credentials.getOrDefault("port", "22");
        String user = backend.credentials == null ? "" : backend.credentials.getOrDefault("user", "");
        return host.remoteHosts().thenApply(hosts -> {
            List<ServerScreenHost.HostView> matching = hosts.stream().filter(value -> !value.panel() && "SSH".equalsIgnoreCase(value.type()))
                    .filter(value -> !hostId.isBlank() ? value.id().equals(hostId) : !address.isBlank()
                            && value.address().equalsIgnoreCase(address) && Integer.toString(value.port()).equals(port) && value.user().equals(user)).toList();
            if (matching.size() != 1) throw new IllegalStateException("The Network's SSH Host Is Unavailable");
            return new NetworkCreationContext(false, matching.getFirst());
        });
    }

    @Override
    public Async<List<ServerView>> availableServers(String networkId) {
        return Async.supplyAsync(() -> {
            NetworkDefinition network = requireNetwork(networkId);
            NetworkMember proxy = network.proxyMember();
            if (proxy == null) return List.of();
            List<String> attached = manager.getNetworks().stream().flatMap(value -> value.members().stream()).map(NetworkMember::instanceId).toList();
            ServerScreenHost host = client.getHost().serverScreenHost(client);
            return instances().stream().filter(instance -> instance != null && !instance.isHidden() && !instance.isProxyServer()
                    && proxy.hostScope().equals(NetworkHostScope.resolve(instance)) && !attached.contains(instance.getInstanceId()))
                    .filter(instance -> host.networkMemberAvailability(host.serverView(instance)).available())
                    .filter(instance -> supportsBackend(network, instance))
                    .map(instance -> serverView(network, instance, null)).toList();
        });
    }

    @Override
    public ServerScreenHost.ActionAvailability serverDraftAvailability(String networkId, ServerConfigurationTarget target, NetworkMemberSource.Draft source) {
        String issue = catalogIssue();
        if (!issue.isBlank()) return ServerScreenHost.ActionAvailability.disabled(issue);
        NetworkDefinition network = manager.getNetwork(networkId).orElse(null);
        return network != null && target != null && target.raw() instanceof Instance instance && supportsBackend(network, instance)
                ? ServerScreenHost.ActionAvailability.enabled()
                : ServerScreenHost.ActionAvailability.disabled("Choose A Backend With Supported Forwarding For This Network");
    }

    @Override
    public Async<Void> validateServerAddition(String networkId) {
        BooleanSupplier current = mutationAdmission();
        return Async.supplyAsync(() -> requireNetwork(networkId)).thenCompose(network -> {
            requireAdmission(current);
            List<Instance> snapshot = instances();
            requireConfiguration(network, snapshot);
            return requireStopped(network, snapshot, null, client.getHost().serverScreenHost(client)).thenApply(ignored -> {
                requireAdmission(current);
                requireRevision(network);
                return null;
            });
        });
    }

    @Override
    public NetworkCapability resourcesCapability() {
        return NetworkOverviewProvider.resourcesCapability(client);
    }

    @Override
    public Async<Void> openResources(Screen current, String networkId, String nodeId, BooleanSupplier admission) {
        return Async.supplyAsync(() -> requireNetwork(networkId))
                .thenCompose(network -> NetworkOverviewProvider.openResources(client, network, nodeId, admission));
    }

    @Override
    public ServerScreenHost serverHost() {
        return client.getHost().serverScreenHost(client);
    }

    @Override
    public Async<Map<String, Object>> serverTargets(List<ServerView> servers) {
        return Async.supplyAsync(() -> {
            Map<String, Instance> snapshot = index(instances());
            Map<String, Object> targets = new LinkedHashMap<>();
            for (ServerView server : servers) {
                if (!server.managed()) continue;
                Instance instance = snapshot.get(server.id());
                if (instance != null && instance.isServer()) targets.put(server.id(), instance);
            }
            return Map.copyOf(targets);
        });
    }

    @Override
    public void openServer(Screen current, String serverId) {
        Instance instance = findInstance(serverId);
        if (instance == null) {
            throw new UnsupportedOperationException("Server Is Unavailable");
        }
        client.openInstanceInTerminal(current, instance);
    }

    @Override
    public synchronized void addListener(Consumer<OverviewState> listener) {
        if (listener == null || !listeners.add(listener)) return;
        if (listeners.size() == 1) manager.addListener(definitionsChanged);
        startObserving();
    }

    @Override
    public synchronized void removeListener(Consumer<OverviewState> listener) {
        if (!listeners.remove(listener) || !listeners.isEmpty()) return;
        manager.removeListener(definitionsChanged);
        listenerGeneration++;
        stopObserving();
    }

    @Override
    public void addRuntimeListener(Consumer<NetworkRuntimeSnapshot> listener) {
        manager.addRuntimeListener(listener);
    }

    @Override
    public void removeRuntimeListener(Consumer<NetworkRuntimeSnapshot> listener) {
        manager.removeRuntimeListener(listener);
    }

    @Override
    public void addServerStateListener(BiConsumer<String, String> listener) {
        List<String> ids;
        synchronized (this) {
            if (listener == null || serverStateListeners.contains(listener)) return;
            serverStateListeners.add(listener);
            startObserving();
            ids = List.copyOf(observedInstances.keySet());
        }
        for (String id : ids) publishServerState(id, listener);
    }

    @Override
    public synchronized void removeServerStateListener(BiConsumer<String, String> listener) {
        serverStateListeners.remove(listener);
        stopObserving();
    }

    @Override
    public long inventoryGeneration() {
        return inventoryGeneration;
    }

    private void startObserving() {
        if (observedManager != null) return;
        observedManager = Rebase.get().getInstanceManager();
        observedManager.addChangeListener(inventoryChanged);
        if (!loadedNetworkId.isBlank()) observeInstances(currentMembers());
    }

    private void stopObserving() {
        if (!listeners.isEmpty() || !serverStateListeners.isEmpty() || observedManager == null) return;
        observedManager.removeChangeListener(inventoryChanged);
        observedManager = null;
        for (Observation observation : observedInstances.values()) observation.instance().removeStateListener(observation.listener());
        observedInstances.clear();
        inventoryGeneration++;
    }

    private Map<String, Instance> currentMembers() {
        NetworkDefinition network = manager.getNetwork(loadedNetworkId).orElse(null);
        return network == null ? Map.of() : members(network, observedManager.getAllInstances());
    }

    private void inventoryChanged() {
        List<String> changed;
        synchronized (this) {
            if (observedManager == null || loadedNetworkId.isBlank()) return;
            changed = observeInstances(currentMembers());
        }
        if (changed.isEmpty()) return;
        reloadListeners();
        for (String id : changed) publishServerState(id, null);
    }

    private List<String> observeInstances(Map<String, Instance> current) {
        if (observedManager == null) return List.of();
        List<String> changed = new ArrayList<>();
        observedInstances.entrySet().removeIf(entry -> {
            Observation previous = entry.getValue();
            if (current.get(entry.getKey()) == previous.instance()) return false;
            previous.instance().removeStateListener(previous.listener());
            if (!current.containsKey(entry.getKey())) changed.add(entry.getKey());
            return true;
        });
        current.forEach((id, instance) -> {
            if (observedInstances.containsKey(id)) return;
            Consumer<InstanceState> listener = state -> publishServerState(id, null);
            observedInstances.put(id, new Observation(instance, listener));
            instance.addStateListener(listener);
            changed.add(id);
        });
        if (!changed.isEmpty()) inventoryGeneration++;
        return changed;
    }

    private void publishServerState(String id, BiConsumer<String, String> only) {
        List<BiConsumer<String, String>> recipients;
        InstanceState state;
        synchronized (this) {
            if (serverStateListeners.isEmpty() || only != null && !serverStateListeners.contains(only)) return;
            recipients = only == null ? List.copyOf(serverStateListeners) : List.of(only);
            Observation current = observedInstances.get(id);
            state = current == null ? null : current.instance().getState();
        }
        for (BiConsumer<String, String> listener : recipients) listener.accept(id, state == null ? "" : state.name());
    }

    @Override
    public boolean available() {
        return manager.available();
    }

    private void reloadListeners() {
        String id;
        long stamp;
        synchronized (this) {
            if (listeners.isEmpty() || loadedNetworkId.isBlank()) return;
            stamp = ++listenerGeneration;
            if (reloading) return;
            reloading = true;
            id = loadedNetworkId;
        }
        loadForListeners(id, stamp);
    }

    private void loadForListeners(String id, long stamp) {
        Async.supply(() -> load(id)).thenCompose(task -> task).whenComplete((state, failure) -> {
            List<Consumer<OverviewState>> recipients;
            long latest;
            synchronized (this) {
                latest = listenerGeneration;
                reloading = stamp != latest && !listeners.isEmpty() && id.equals(loadedNetworkId);
                recipients = stamp == latest && failure == null && id.equals(loadedNetworkId) ? List.copyOf(listeners) : List.of();
                if (recipients.isEmpty() && !reloading) return;
            }
            if (stamp != latest) loadForListeners(id, latest);
            else for (Consumer<OverviewState> listener : recipients) listener.accept(state);
        });
    }

    private static Map<String, Instance> index(Collection<Instance> instances) {
        Map<String, Instance> indexed = new LinkedHashMap<>();
        if (instances != null) {
            for (Instance instance : instances) if (instance != null) indexed.putIfAbsent(instance.getInstanceId(), instance);
        }
        return indexed;
    }

    private static Map<String, Instance> members(NetworkDefinition network, Collection<Instance> instances) {
        Map<String, Instance> members = new LinkedHashMap<>();
        for (NetworkMember member : network.members()) {
            if (member.isManaged()) members.put(member.instanceId(), null);
        }
        int remaining = members.size();
        for (Instance instance : instances) {
            if (remaining == 0) break;
            if (members.replace(instance.getInstanceId(), null, instance)) remaining--;
        }
        if (remaining > 0) members.values().removeIf(Objects::isNull);
        return members;
    }

    private OverviewState snapshot(String networkId) {
        NetworkDefinition network = manager.getNetwork(networkId).orElseThrow(() -> new IllegalStateException("Network Is Unavailable"));
        List<Instance> instances;
        Map<String, Instance> managed;
        List<String> changed;
        synchronized (this) {
            loadedNetworkId = networkId;
            instances = instances();
            managed = members(network, instances);
            changed = observeInstances(managed);
        }
        for (String id : changed) publishServerState(id, null);
        List<ServerView> servers = new ArrayList<>();
        for (NetworkMember member : network.members()) {
            if (!member.isManaged()) continue;
            Instance instance = managed.get(member.instanceId());
            if (instance != null) servers.add(serverView(network, instance, member));
        }
        NetworkDiscoveryResult discovery = manager.discover(network, instances, List.of());
        return new OverviewState(network, servers, discovery, manager.getRuntimeSnapshot(networkId),
                manager.getIncidents(networkId), manager.getLifecycleJobManager().getJobs(networkId), manager.getJobManager().getJobs(networkId),
                manager.getTransferFailureHeat(networkId), Map.of(), capabilities(network, managed));
    }

    private Map<String, NetworkCapability> capabilities(NetworkDefinition network, Map<String, Instance> instances) {
        String catalog = catalogIssue();
        ConfigurationIssues checks = catalog.isBlank() ? configurationIssues(network, instances) : new ConfigurationIssues(catalog, catalog);
        String issue = checks.changes();
        Map<String, NetworkCapability> capabilities = new LinkedHashMap<>();
        for (String operation : List.of("save", "membership", "externalMembership", "secretRotation", "reconcile", "jobRecovery", "dissolve")) {
            capabilities.put(operation, issue.isBlank() ? NetworkCapability.supported(operation, "desktop")
                    : NetworkCapability.unavailable(operation, issue, "desktop"));
        }
        String reSyncIssue = issue.isBlank() && reSyncBackends(network, instances).isEmpty() ? "Add A Managed Server That Supports ReSync" : issue;
        capabilities.put("resync", reSyncIssue.isBlank() ? NetworkCapability.supported("resync", "desktop")
                : NetworkCapability.unavailable("resync", reSyncIssue, "desktop"));
        for (String operation : List.of("preflight", "lifecycle", "memberLifecycle", "lifecycleRecovery", "runtimeControl", "command", "broadcast")) {
            capabilities.put(operation, catalog.isBlank() ? NetworkCapability.supported(operation, "desktop")
                    : NetworkCapability.unavailable(operation, catalog, "desktop"));
        }
        capabilities.put("enrollmentRenewal", checks.enrollment().isBlank() ? enrollmentCapability()
                : NetworkCapability.unavailable("enrollmentRenewal", checks.enrollment(), "desktop"));
        return Map.copyOf(capabilities);
    }

    private List<Instance> reSyncBackends(NetworkDefinition network, Map<String, Instance> instances) {
        ServerScreenHost host = serverHost();
        return network.members().stream().filter(member -> member.isManaged() && !member.isProxy())
                .map(member -> instances.get(member.instanceId())).filter(Objects::nonNull).filter(host::networkMemberSupportsReSync).toList();
    }

    private record ConfigurationIssues(String changes, String enrollment) {}

    public static String configurationIssue(NetworkDefinition network, Collection<Instance> instances) {
        return configurationIssues(network, index(instances)).changes();
    }

    private static ConfigurationIssues configurationIssues(NetworkDefinition network, Map<String, Instance> instances) {
        String changes = "";
        String enrollment = "A Managed Proxy Is Required For Server Enrollment Renewal";
        for (NetworkMember member : network.members()) {
            if (!member.isManaged() || !changes.isBlank() && !member.isProxy()) continue;
            Instance instance = instances.get(member.instanceId());
            String issue = "";
            if (instance == null) issue = "Managed Server " + member.routeName() + " Is Unavailable For Safe Configuration Changes";
            else if (!supportsConfiguration(instance)) issue = "Safe Configuration Writes Are Unavailable For " + instance.getName();
            if (member.isProxy()) enrollment = issue;
            if (changes.isBlank()) changes = issue;
        }
        return new ConfigurationIssues(changes, enrollment);
    }

    private static boolean supportsConfiguration(Instance instance) {
        try {
            ServerBackend backend = instance.getBackend();
            var files = backend == null ? null : backend.getFileSystem();
            return files != null && files.supportsAtomicWrites();
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private void requireConfiguration(NetworkDefinition network, Collection<Instance> instances) {
        String issue = configurationIssue(network, instances);
        if (!issue.isBlank()) throw new IllegalStateException(issue);
    }

    private static boolean supportsBackend(NetworkDefinition network, Instance instance) {
        return !instance.isProxyServer() && (network.forwarding().mode() != ForwardingMode.MODERN || NetworkDiscoveryService.supportsModernForwarding(instance));
    }

    private void requireAttachment(NetworkDefinition network, Instance instance, ServerScreenHost host) {
        NetworkMember proxy = network.proxyMember();
        if (instance.isHidden() || proxy == null || !proxy.hostScope().equals(NetworkHostScope.resolve(instance))) {
            throw new IllegalStateException("Choose A Server On This Network's Host");
        }
        ServerScreenHost.ActionAvailability availability = host.networkMemberAvailability(host.serverView(instance));
        if (!availability.available()) throw new IllegalStateException(availability.reason());
        if (!supportsBackend(network, instance)) throw new IllegalStateException("Choose A Backend With Supported Forwarding For This Network");
    }

    private Async<Void> requireStopped(NetworkDefinition network, List<Instance> snapshot, Instance selected, ServerScreenHost host) {
        Map<String, Instance> targets = new LinkedHashMap<>();
        for (NetworkMember member : network.members()) {
            if (!member.isManaged()) continue;
            Instance instance = findInstance(snapshot, member.instanceId());
            if (instance == null) return NetworkOverviewProvider.unavailable("Managed Server Is Unavailable");
            targets.put(instance.getInstanceId(), instance);
        }
        if (selected != null) targets.put(selected.getInstanceId(), selected);
        List<Async<Void>> checks = new ArrayList<>();
        for (Instance instance : targets.values()) {
            BackendConfig backend = instance.getBackendConfig();
            boolean local = backend == null || backend.type == null || backend.type.isBlank() || "LOCAL".equalsIgnoreCase(backend.type);
            if (local) {
                checks.add(host.localStatus(instance).thenApply(status -> {
                    if (status == null || !status.controllerAvailable() || host.isStaleLocalStatus(instance, status)) {
                        throw new IllegalStateException("Could Not Check Whether " + instance.getName() + " Has Stopped");
                    }
                    if (status.hasActiveProcesses() || !status.noKnownSession() && !status.stoppedWithoutProcesses()) {
                        throw new IllegalStateException("Stop Network Servers And The Selected Server Before Adding A Server");
                    }
                    return null;
                }));
            } else {
                checks.add(JvmAsyncBridge.fromFuture(InstanceApi.of(instance).console().getStatus()).thenApply(status -> {
                    if (status == null) throw new IllegalStateException("Could Not Check Whether " + instance.getName() + " Has Stopped");
                    if (status.state() != InstanceState.STOPPED && status.state() != InstanceState.CRASHED) {
                        throw new IllegalStateException("Stop Network Servers And The Selected Server Before Adding A Server");
                    }
                    return null;
                }));
            }
        }
        return JvmAsyncBridge.fromFuture(JvmAsyncBridge.toFuture(Async.allOf(checks.toArray(Async[]::new))).orTimeout(10, TimeUnit.SECONDS));
    }

    private void requireRevision(NetworkDefinition network) {
        if (requireNetwork(network.networkId()).revision() != network.revision()) {
            throw new IllegalStateException("The Network Changed. Reopen Server Setup");
        }
    }

    private static void requireAdmission(BooleanSupplier current) {
        if (!current.getAsBoolean()) throw new IllegalStateException("Server Setup Changed. Reopen The Network");
    }

    private String catalogIssue() {
        String error = manager.getLoadError();
        return error.isBlank() ? "" : "Network Metadata Is Unavailable. " + error;
    }

    private NetworkDefinition requireNetwork(String networkId) {
        String issue = catalogIssue();
        if (!issue.isBlank()) throw new IllegalStateException(issue);
        return manager.getNetwork(networkId).orElseThrow(() -> new IllegalStateException("Network Is Unavailable"));
    }

    private List<Instance> instances() {
        return Rebase.get().getInstanceManager().getAllInstances();
    }

    private Instance findInstance(String id) {
        return findInstance(instances(), id);
    }

    private Instance findInstance(Collection<Instance> instances, String id) {
        return instances.stream().filter(instance -> instance != null && instance.getInstanceId().equals(id)).findFirst().orElse(null);
    }

    private ServerView serverView(NetworkDefinition network, Instance instance, NetworkMember member) {
        InstanceState state = instance.getState();
        Identifier icon = iconManager.getQuickIconId(instance);
        return new ServerView(instance.getInstanceId(), instance.getName(), member != null && member.isProxy(), member == null || member.isManaged(),
                NetworkHostScope.resolve(instance), member == null ? defaultAddress(network, instance) : member.address(),
                member == null ? observedPort(instance, 25566) : member.port(), state == null ? "" : state.name(), icon,
                instance.getInstanceId(), serverHost().networkMemberSupportsReSync(instance));
    }

    private String defaultAddress(NetworkDefinition network, Instance instance) {
        NetworkMember proxy = network.proxyMember();
        if (proxy != null && proxy.hostScope().equals(NetworkHostScope.resolve(instance))) {
            return "127.0.0.1";
        }
        if (instance.getBackendConfig() == null || instance.getBackendConfig().credentials == null) {
            return "";
        }
        return instance.getBackendConfig().credentials.getOrDefault("host", "");
    }

    private int observedPort(Instance instance, int fallback) {
        try {
            int port = Integer.parseInt(instance.getServerProperties().getProperty("server-port", String.valueOf(fallback)).trim());
            return port >= 1 && port <= 65535 ? port : fallback;
        } catch (NumberFormatException exception) {
            return fallback;
        }
    }

    private NetworkJob requireSuccess(NetworkJob job, String message) {
        if (job == null || job.status() != NetworkJobStatus.SUCCEEDED) {
            throw new IllegalStateException(job == null ? message : job.message());
        }
        return job;
    }
}
