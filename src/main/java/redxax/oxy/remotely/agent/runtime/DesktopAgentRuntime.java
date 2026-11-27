package redxax.oxy.remotely.agent.runtime;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.agent.AgentService;
import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentCommandFailure;
import redxax.oxy.remotely.agent.AgentThreadStore;
import redxax.oxy.remotely.agent.catalog.AgentDirectory;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.HostAvailability;
import redxax.oxy.remotely.agent.catalog.registry.AcpRegistry;
import redxax.oxy.remotely.agent.catalog.registry.AcpRegistryClient;
import redxax.oxy.remotely.agent.catalog.registry.AcpRegistryParser;
import redxax.oxy.remotely.host.agents.DesktopAgentDiscovery;
import redxax.oxy.remotely.host.agents.DesktopAgentSetup;
import redxax.oxy.remotely.host.DesktopAgentSocketSecurity;
import redxax.oxy.remotely.agent.ui.AgentLaunchSettings;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import restudio.rescreen.platform.Async;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.restudio.ReStudio.AuthorityPublication;

import restudio.rebase.util.Executors;

import java.nio.file.Path;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DesktopAgentRuntime {
    private DesktopAgentRuntime() {
    }

    public static AgentService create(RemotelyClient client) {
        return create(client, false);
    }

    public static AgentService create(RemotelyClient client, boolean serial) {
        Objects.requireNonNull(client, "client");
        Thread ownerThread = Thread.currentThread();
        AtomicBoolean preparing = new AtomicBoolean(serial);
        Executor worker = task -> {
            if (preparing.get() && Thread.currentThread() == ownerThread) task.run();
            else Executors.IO.execute(task);
        };
        Consumer<Runnable> dispatch = task -> {
            if (preparing.get() && Thread.currentThread() == ownerThread) task.run();
            else client.getHost().execute(task);
        };
        try {
            InstanceManager instances = Objects.requireNonNull(client.getComposition().createInstanceManager(), "instanceManager");
            RemotelyConfigStore config = Objects.requireNonNull(client.getComposition().configManager(), "configManager");
            Path applicationDirectory = client.getComposition().applicationDirectory();
            ReStudio studio = Objects.requireNonNull(ReStudio.getInstance(), "studio");
            AuthorityFence fence = new AuthorityFence(studio.authorityClock());
            AuthorityFence connectionFence = new AuthorityFence(studio.authorityClock());
            DesktopAgentRegistry registry = new DesktopAgentRegistry(instances, worker);
            Identity identity = new Identity(studio);
            AgentConsent access = new AgentConsent(identity::principal, registry::owned, registry::taskOwned, fence, connectionFence);
            AgentDirectory[] owner = new AgentDirectory[1];
            Path agents = applicationDirectory.resolve("agents");
            DesktopAgentDiscovery discovery = new DesktopAgentDiscovery(Executors.IO, agents,
                    () -> owner[0] == null ? null : owner[0].snapshot());
            DesktopAgentSetup setup = new DesktopAgentSetup(Executors.IO, agents,
                    () -> owner[0] == null ? null : owner[0].snapshot(), providerId -> client.getHost().execute(() -> {
                        AgentDirectory current = owner[0];
                        if (current != null) {
                            try { current.refresh(providerId); } catch (IllegalStateException ignored) { }
                        }
                    }));
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
            AcpRegistry registrySource = new AcpRegistry(new AcpRegistryClient(new JvmHttpTransport(http, AcpRegistryParser.MAX_BYTES),
                    client.getComposition().scheduler(), HostAvailability.ready(), AcpRegistryClient.TransportPolicy.BOUNDED_CANCELLABLE_NO_REDIRECT),
                    client.getComposition().scheduler(), DesktopAgentDiscovery.platform());
            AgentLaunchSettings profiles = new AgentLaunchSettings(config, task -> {
                if (preparing.get() && Thread.currentThread() == ownerThread) task.run();
                else client.getComposition().scheduler().execute(task);
            });
            AgentDirectory directory = new AgentDirectory(profiles, List.of(discovery, registrySource), setup, dispatch,
                    Map.of(AcpRegistry.ID, DesktopAgentDiscovery.ID));
            owner[0] = directory;
            profiles.bind(directory);
            AgentThreadStore threads = new AgentThreadStore(config, worker::execute);
            DesktopAgentWorkspace workspaces = new DesktopAgentWorkspace(DesktopAgentSocketSecurity.storageRoot(agents).resolve("workspaces"), registry, threads, Executors.IO::execute);
            registry.workspaces(workspaces);
            DesktopAgentConnector connector = new DesktopAgentConnector(client.getComposition().scheduler(),
                    DesktopAgentSocketSecurity.storageRoot(agents).resolve("ipc"), setup::resolve, access::identity,
                    profile -> directory.snapshot().candidates().values().stream().filter(candidate -> candidate.agentId().equals(profile.agentId())
                                    && candidate.launch().executable().equals(profile.launch().executable()) && candidate.launch().arguments().equals(profile.launch().arguments())
                                    && candidate.launch().environment().equals(profile.launch().environment()))
                            .sorted((left, right) -> (left.key().providerId() + ":" + left.key().id()).compareTo(right.key().providerId() + ":" + right.key().id())).toList(),
                    profile -> admitSource(directory, profile), workspaces);
            AgentService.Ports ports = new AgentService.Ports(registry, registry, client.getComposition().scheduler(), registry::resources,
                    new ReSyncAccess() {
                        @Override public ReSyncFlowClient current(String id) { return resync(client, registry, id); }
                        @Override public String unavailableReason(String id) {
                            return !registry.owned(id) ? "Target Access Is Unavailable" : client.getFlowManager() == null ? "ReSync Is Unavailable" : "";
                        }
                        @Override public Async<ReSyncFlowClient> acquire(String id, BooleanSupplier admission) {
                            FlowManager flow = client.getFlowManager();
                            if (!admission.getAsBoolean() || !registry.owned(id)) return Async.failed(new ReSyncAccess.AcquisitionFailure(
                                ReSyncAccess.AcquisitionFailure.Kind.AUTHORITY_CHANGED, "The original ReSync target authority changed. Start a new request for the current target."));
                            if (flow == null) return Async.failed(new ReSyncAccess.AcquisitionFailure(
                                ReSyncAccess.AcquisitionFailure.Kind.UNAVAILABLE, "ReSync is unavailable."));
                            BooleanSupplier current = () -> admission.getAsBoolean() && registry.owned(id) && client.getFlowManager() == flow;
                            return flow.acquireReSyncClientAsync(id, current).thenApply(value -> {
                                if (!admission.getAsBoolean() || !registry.owned(id)) throw new ReSyncAccess.AcquisitionFailure(
                                    ReSyncAccess.AcquisitionFailure.Kind.AUTHORITY_CHANGED, "The original ReSync target authority changed. Start a new request for the current target.");
                                if (client.getFlowManager() != flow) throw new ReSyncAccess.AcquisitionFailure(
                                    ReSyncAccess.AcquisitionFailure.Kind.UNAVAILABLE, "The ReSync connection manager changed during acquisition. Try again.");
                                return value;
                            });
                        }
                    }, access);
            AgentService service = new AgentService("remotely", "acp-platform-v1", AgentContext.Runtime.DESKTOP, ports, connector, dispatch, directory, threads, identity::owner);
            try {
                service.own(studio.registerAuthorityPublication(new AuthorityPublication() {
                    @Override public void begin() { fence.begin(); connectionFence.begin(); }
                    @Override public void end() { try { connectionFence.end(); } finally { fence.end(); } }
                }));
                service.own(connector);
                service.own(registry);
                service.own(() -> http.shutdownNow());
                directory.ready().whenComplete((value, failure) -> {
                    if (failure == null) directory.refresh(discovery.id());
                });
                return service;
            } catch (RuntimeException failure) {
                registry.close();
                service.close();
                throw failure;
            }
        } finally {
            preparing.set(false);
        }
    }

    static Async<Void> admitSource(AgentDirectory directory, AgentProfile profile) {
        if (List.of(AgentProfile.MANUAL_AGENT_ID, "configured", "custom").contains(profile.agentId())) return Async.completed(null);
        AgentDirectory.Snapshot captured = directory.snapshot();
        if (captured.sources().containsKey(DesktopAgentDiscovery.ID) && !captured.refreshing().contains(DesktopAgentDiscovery.ID)) return Async.completed(null);
        Async<Void> admitted = Async.pending();
        directory.refresh(DesktopAgentDiscovery.ID).whenComplete((ready, failure) -> {
            if (failure != null) admitted.fail(new AgentCommandFailure(AgentCommandFailure.Reason.DISCOVERY, failure));
            else admitted.complete(null);
        });
        return admitted;
    }

    private static final class Identity {
        private static final long LOCAL_LIFETIME_NANOS = 43_200_000_000_000L;
        private final ReStudio studio;
        private final String session = "desktop:" + UUID.randomUUID();
        private ReStudio.Authority authority;
        private ReStudioEnvironment environment;
        private AgentConsent.Principal principal;
        private AgentThreadStore.Owner owner;

        private Identity(ReStudio studio) {
            this.studio = studio;
        }

        private synchronized AgentConsent.Principal principal() {
            refresh();
            return principal;
        }

        private synchronized AgentThreadStore.Owner owner() {
            refresh();
            return studio.getEnvironment() == environment && AuthorityFence.remainingNanos(principal.deadlineNanos(), studio.authorityClock().nanos()) > 0 ? owner : null;
        }

        private void refresh() {
            ReStudioEnvironment nextEnvironment = studio.getEnvironment();
            ReStudio.Authority next = studio.authority();
            long now = studio.authorityClock().nanos();
            if (principal != null && next == authority && nextEnvironment == environment
                    && (next != null || AuthorityFence.remainingNanos(principal.deadlineNanos(), now) > LOCAL_LIFETIME_NANOS / 2)) return;
            authority = next;
            environment = nextEnvironment;
            principal = next == null ? new AgentConsent.Principal("local-desktop", session + ":" + environment.apiUrl(), now + LOCAL_LIFETIME_NANOS)
                    : new AgentConsent.Principal(next.userId(), next.sessionId().toString(), next.deadlineNanos());
            owner = new AgentThreadStore.Owner(principal.userId(), environment.apiUrl());
        }
    }

    private static ReSyncFlowClient resync(RemotelyClient client, DesktopAgentRegistry registry, String id) {
        if (!registry.owned(id)) return null;
        FlowManager flow = client.getFlowManager();
        return flow == null ? null : flow.ensureReSyncFlowClient(id);
    }
}
