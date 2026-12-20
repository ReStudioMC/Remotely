package redxax.oxy.remotely.agent.runtime;

import restudio.rebase.agent.runtime.AgentConsent;
import restudio.rebase.agent.runtime.AgentConnector;
import restudio.rebase.agent.runtime.AgentWorkspace;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyComposition.AgentConnection;
import redxax.oxy.remotely.RemotelyComposition.AgentRoute;
import redxax.oxy.remotely.RemotelyManager;
import redxax.oxy.remotely.agent.RemotelyAgentStore;
import redxax.oxy.remotely.agent.resync.ReSyncAgentContributions;
import redxax.oxy.remotely.agent.resync.DesktopReSyncTools;
import redxax.oxy.remotely.agent.resync.ReSyncAgentScope;
import redxax.oxy.remotely.host.DesktopServerHost;
import restudio.rebase.Rebase;
import restudio.rebase.agent.AgentService;
import restudio.rebase.agent.AgentStore;
import restudio.rebase.agent.JvmAgentService;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentPackStore;
import restudio.rebase.agent.AgentTargets;
import restudio.rebase.agent.AgentControllerProtocol.Action;
import restudio.rebase.agent.AgentControllerProtocol.Attach;
import restudio.rebase.agent.AgentControllerProtocol.Attachment;
import restudio.rebase.agent.AgentControllerProtocol.Command;
import restudio.rebase.agent.AgentControllerProtocol.Environment;
import restudio.rebase.agent.AgentControllerProtocol.Facts;
import restudio.rebase.agent.AgentControllerProtocol.HistoryRead;
import restudio.rebase.agent.AgentControllerProtocol.ImageRead;
import restudio.rebase.agent.AgentControllerProtocol.ImagePart;
import restudio.rebase.agent.AgentControllerProtocol.Owner;
import restudio.rebase.agent.AgentControllerProtocol.Poll;
import restudio.rebase.agent.ControllerAgentClient;
import restudio.rebase.agent.ControllerAgentClient.Transport;
import restudio.rebase.agent.controller.ControllerAgentTransport;
import restudio.rebase.agent.InProcessAgentClient;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentCommandFailure;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentThreadStore;
import restudio.rebase.agent.catalog.AgentDirectory;
import restudio.rebase.agent.catalog.AgentDirectory.HostAvailability;
import restudio.rebase.agent.catalog.registry.AcpRegistry;
import restudio.rebase.agent.catalog.registry.AcpRegistryClient;
import restudio.rebase.agent.catalog.registry.AcpRegistryParser;
import redxax.oxy.remotely.host.agents.DesktopAgentDiscovery;
import redxax.oxy.remotely.host.agents.DesktopAgentSetup;
import restudio.rebase.agent.runtime.AgentSocketSecurity;
import restudio.rebase.agent.runtime.AgentHost;
import restudio.rebase.agent.catalog.AgentLaunch;
import restudio.rebase.agent.AgentLaunchSettings;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import restudio.rescreen.platform.Async;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerFeature;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.controller.ControllerWorkspaceKind;
import restudio.rebase.controller.jvm.ControllerTransfers.AgentWrites;
import restudio.rebase.controller.jvm.DesktopControllerSession;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmHttpClients;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.process.ControllerAccountPlatform;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.restudio.ReStudio.AuthorityPublication;


import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.util.Notification;

import java.nio.file.Path;
import java.io.File;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static restudio.rebase.util.Executors.IO;

public final class DesktopAgentRuntime {
    private DesktopAgentRuntime() {
    }

    public static AgentClient create(RemotelyClient client, boolean serial) {
        Objects.requireNonNull(client, "client");
        InstanceManager instances = Objects.requireNonNull(client.getComposition().createInstanceManager(), "instanceManager");
        RemotelyManager manager = Rebase.get() instanceof RemotelyManager desktop ? desktop : null;
        DesktopControllerSession controller = manager == null ? null : manager.controller();
        ReStudio studio = Objects.requireNonNull(ReStudio.getInstance(), "studio");
        return client.getComposition().bindAgentRuntime(() -> {
            if (controller == null) return local(client, instances, serial, manager);
            ControllerWorkspace profile;
            try {
                profile = controller.projection().snapshot().workspaces().get(controller.profileId());
            } catch (ControllerProjection.Unavailable unavailable) {
                return null;
            }
            if (profile == null || profile.removing()) return null;
            ControllerFeature feature = agentFeature(profile);
            if (feature == null) return null;
            if (feature.owner() == ControllerOwner.CLIENT) return local(client, instances, serial, manager);
            if (feature.owner() != ControllerOwner.SERVICE || feature.ready() != ControllerReady.READY) return null;
            DesktopAccount account = DesktopAccount.current(studio);
            return new AgentRoute(new ServiceOwner(profile.binding(), feature.revision(), account),
                    () -> connect(client, instances, serial, controller, profile, feature, account));
        }, controller == null ? null : changed -> {
            ControllerProjection projection = controller.projection();
            Runnable listener = () -> IO.execute(changed);
            AutoCloseable auth = studio.registerAuthorityPublication(new AuthorityPublication() {
                @Override public void begin() { }
                @Override public void end() { listener.run(); }
            });
            projection.addChangeListener(listener);
            return () -> {
                projection.removeChangeListener(listener);
                try { auth.close(); }
                catch (Exception failure) { throw new IllegalStateException("Agent Account Observation Could Not Be Closed", failure); }
            };
        });
    }

    private record ServiceOwner(ControllerBinding binding, String revision, DesktopAccount account) { }

    private record DesktopAccount(ReStudioEnvironment environment, String userId, UUID sessionId) {
        static DesktopAccount current(ReStudio studio) {
            ReStudioEnvironment environment = studio.getEnvironment();
            ReStudio.Authority authority = environment == ReStudioEnvironment.LOCAL ? null : studio.authority();
            return new DesktopAccount(environment, authority == null ? null : authority.userId(),
                    authority == null ? null : authority.sessionId());
        }

        String token(ReStudio studio) {
            if (!equals(current(studio))) return null;
            String value = studio.getSessionToken();
            return equals(current(studio)) ? value : null;
        }
    }

    private static AgentRoute local(RemotelyClient client, InstanceManager instances, boolean serial, RemotelyManager manager) {
        if (manager != null && manager.localAgentFenced()) return null;
        return new AgentRoute(ControllerOwner.CLIENT, () -> connect(client, instances, serial, null, null, null, null));
    }

    private static ControllerFeature agentFeature(ControllerWorkspace profile) {
        if (profile == null || profile.kind() != ControllerWorkspaceKind.PROFILE
                || !profile.product().equals("remotely") || profile.binding().association().source() != ControllerAssociation.Source.LOCAL) return null;
        return profile.features().stream().filter(feature -> feature.id().equals("agent")).findFirst().orElse(null);
    }

    private static AgentConnection connect(RemotelyClient client, InstanceManager instances, boolean serial,
                                           DesktopControllerSession controller, ControllerWorkspace profile, ControllerFeature feature,
                                           DesktopAccount account) {
        Thread ownerThread = Thread.currentThread();
        AtomicBoolean preparing = new AtomicBoolean(serial);
        Executor worker = task -> {
            if (preparing.get() && Thread.currentThread() == ownerThread) task.run();
            else IO.execute(task);
        };
        Consumer<Runnable> dispatch = task -> {
            if (preparing.get() && Thread.currentThread() == ownerThread) task.run();
            else client.getHost().execute(task);
        };
        ExecutorService storage = controller == null
                ? Executors.newSingleThreadExecutor(Thread.ofVirtual().name("remotely-agent-store").factory()) : null;
        boolean connected = false;
        try {
            RemotelyConfigStore config = Objects.requireNonNull(client.getComposition().configManager(), "configManager");
            RemotelyAgentStore settings = new RemotelyAgentStore(config);
            AgentWrites localStore = storage == null ? null : new AgentWrites(settings);
            AgentStore store = localStore == null ? settings : localStore;
            Executor write = task -> {
                if (preparing.get() && Thread.currentThread() == ownerThread) task.run();
                else if (storage != null) storage.execute(task);
                else client.getComposition().scheduler().execute(task);
            };
            Path applicationDirectory = client.getComposition().applicationDirectory();
            ReStudio studio = Objects.requireNonNull(ReStudio.getInstance(), "studio");
            AuthorityFence fence = new AuthorityFence(studio.authorityClock());
            AuthorityFence connectionFence = new AuthorityFence(studio.authorityClock());
            Supplier<List<Instance>> hostedInstances = List::of;
            if (client.getHost().serverScreenHost(client) instanceof DesktopServerHost serverHost) {
                hostedInstances = () -> serverHost.restudioInstances();
            }
            DesktopAgentRegistry registry = new DesktopAgentRegistry(instances, worker, hostedInstances);
            Identity identity = new Identity(studio);
            AgentConsent access = new AgentConsent(identity::principal, registry::owned, registry::taskOwned, fence, connectionFence);
            AgentDirectory[] owner = new AgentDirectory[1];
            Path agents = applicationDirectory.resolve("agents");
            DesktopAgentDiscovery discovery = new DesktopAgentDiscovery(IO, agents,
                    () -> owner[0] == null ? null : owner[0].snapshot());
            DesktopAgentSetup setup = new DesktopAgentSetup(IO, agents,
                    () -> owner[0] == null ? null : owner[0].snapshot(), providerId -> client.getHost().execute(() -> {
                        AgentDirectory current = owner[0];
                        if (current != null) {
                            try { current.refresh(providerId); } catch (IllegalStateException ignored) { }
                        }
                    }));
            HttpClient http = JvmHttpClients.shared(HttpClient.Redirect.NEVER, Duration.ofSeconds(10));
            AcpRegistry registrySource = new AcpRegistry(new AcpRegistryClient(new JvmHttpTransport(http, AcpRegistryParser.MAX_BYTES),
                    client.getComposition().scheduler(), HostAvailability.ready(), AcpRegistryClient.TransportPolicy.BOUNDED_CANCELLABLE_NO_REDIRECT),
                    client.getComposition().scheduler(), DesktopAgentDiscovery.platform());
            AgentLaunchSettings profiles = new AgentLaunchSettings(store, write::execute);
            Async<ControllerAgentClient> connection = controller == null ? null : Async.pending();
            AgentDirectory.Store profileStore = connection == null ? profiles : ControllerAgentClient.profileStore(connection);
            AgentDirectory directory = new AgentDirectory(profileStore, List.of(discovery, registrySource), setup, dispatch,
                    Map.of(AcpRegistry.ID, DesktopAgentDiscovery.ID));
            owner[0] = directory;
            if (connection == null) profiles.bind(directory);
            AgentPackStore packs = new AgentPackStore(store);
            if (controller != null) {
                var tools = new DesktopReSyncTools(resyncAccess(client, registry), () -> client.getFlowManager() != null);
                Runnable cleanup = () -> {
                    try { tools.close(); directory.close(); }
                    finally { registry.close(); }
                };
                try {
                    ControllerAgentClient remote = controllerClient(client, controller, profile, feature, account, studio, connection,
                            new ControllerAgentClient.Ports(directory, new AgentTargets(registry), access, packs, tools,
                                    (action, failure) -> reportCommandFailure(client, action, failure)));
                    connection.complete(remote);
                    prepareDirectory(directory);
                    return new AgentConnection(remote, cleanup,
                            () -> remote.historyReady().handle((ignored, failure) -> null));
                } catch (RuntimeException failure) {
                    connection.fail(failure);
                    cleanup.run();
                    throw failure;
                }
            }
            AgentThreadStore threads = new AgentThreadStore(store, write::execute);
            AgentWorkspace workspaces = new AgentWorkspace(AgentSocketSecurity.storageRoot(agents).resolve("workspaces"), registry, registry::localDirectory, threads, IO::execute);
            registry.workspaces(workspaces);
            Path relayDirectory = AgentSocketSecurity.storageRoot(agents).resolve("ipc");
            AgentConnector connector = new AgentConnector(client.getComposition().scheduler(),
                    launch -> host(launch, relayDirectory), setup::resolve, access::identity,
                    agentProfile -> directory.snapshot().candidates().values().stream().filter(candidate -> candidate.agentId().equals(agentProfile.agentId())
                                    && candidate.launch().executable().equals(agentProfile.launch().executable()) && candidate.launch().arguments().equals(agentProfile.launch().arguments())
                                    && candidate.launch().environment().equals(agentProfile.launch().environment()))
                            .sorted((left, right) -> (left.key().providerId() + ":" + left.key().id()).compareTo(right.key().providerId() + ":" + right.key().id())).toList(),
                    agentProfile -> admitSource(directory, agentProfile), workspaces);
            AgentService.Ports ports = new AgentService.Ports(registry, registry, client.getComposition().scheduler(), registry::resources,
                    ReSyncAgentContributions.from(resyncAccess(client, registry)), access);
            AgentService service = new JvmAgentService("remotely", "acp-platform-v1", AgentContext.Runtime.DESKTOP, ports, connector, dispatch, directory, threads, identity::owner);
            try {
                service.own(studio.registerAuthorityPublication(new AuthorityPublication() {
                    @Override public void begin() { fence.begin(); connectionFence.begin(); }
                    @Override public void end() { try { connectionFence.end(); } finally { fence.end(); } }
                }));
                service.own(connector);
                service.own(registry);
                prepareDirectory(directory);
                AgentClient local = InProcessAgentClient.owning(service, packs);
                connected = true;
                return new AgentConnection(local, null, () -> {
                    service.saveHistory();
                    return JvmAsyncBridge.fromFuture(CompletableFuture.runAsync(() -> {
                        if (service.historyPending()) throw new IllegalStateException("Saved Agent Conversations Could Not Be Flushed");
                        localStore.seal();
                        storage.shutdown();
                    }, storage));
                });
            } catch (RuntimeException failure) {
                registry.close();
                service.close();
                throw failure;
            }
        } finally {
            preparing.set(false);
            if (storage != null && !connected) storage.shutdown();
        }
    }

    private static String commandFailure(Action action) {
        return switch (action) {
            case OPEN -> "Conversation Could Not Be Opened";
            case SUBMIT -> "Message Delivery Unconfirmed";
            case DRAFT -> "Draft Status Not Synced";
            case READ_PROFILES -> "Agent Profiles Unavailable";
            case PUBLISH_ENVIRONMENT -> "Agent Launch Environment Not Synced";
            default -> {
                StringBuilder title = new StringBuilder("Agent");
                for (String word : action.name().split("_")) title.append(' ').append(word.charAt(0)).append(word.substring(1).toLowerCase(Locale.ROOT));
                yield title.append(" Failed").toString();
            }
        };
    }

    private static void reportCommandFailure(RemotelyClient client, Action action, Throwable failure) {
        if (ControllerAgentClient.recoverableConnection(failure)) return;
        String title = commandFailure(action);
        if (action == Action.DRAFT || action == Action.PUBLISH_ENVIRONMENT || action == Action.READ_PROFILES) {
            ReLog.logger(LogTypes.APPLICATION).component(DesktopAgentRuntime.class).warn(title, failure);
            return;
        }
        client.getHost().execute(() -> Notification.error(title, failure.getMessage(), failure));
    }

    static void prepareDirectory(AgentDirectory directory) {
        directory.ready().whenComplete((ignored, failure) -> {
            if (failure != null && !(failure instanceof Async.Cancellation)) {
                ReLog.logger(LogTypes.APPLICATION).component(DesktopAgentRuntime.class).warn("Agent Profile Load Failed", failure);
            }
        });
        directory.discover(DesktopAgentDiscovery.ID);
    }

    static Async<AgentDirectory.Snapshot> recoverProfiles(AgentDirectory directory, Async<Void> attached) {
        return attached.thenCompose(ignored -> directory.ready().exceptionallyCompose(failure -> {
            AgentDirectory.Snapshot snapshot = directory.snapshot();
            if (!ControllerAgentClient.recoverableConnection(failure) || !snapshot.saved().revision().equals("unloaded")
                    || snapshot.loading() || !snapshot.failures().containsKey("profiles")) return Async.completed(snapshot);
            return directory.reloadProfiles();
        }));
    }

    private static ControllerAgentClient controllerClient(RemotelyClient client, DesktopControllerSession controller,
                                                          ControllerWorkspace profile, ControllerFeature feature, DesktopAccount selected, ReStudio studio,
                                                          Async<ControllerAgentClient> connection, ControllerAgentClient.Ports ports) {
        String account;
        try { account = ControllerAccountPlatform.account().id(); }
        catch (IOException failure) { throw new IllegalStateException("Local Controller Account Is Unavailable", failure); }
        String profileId = profile.binding().profileId();
        AgentThreadStore.Owner partition = selected.sessionId() == null ? new AgentThreadStore.Owner("local:" + account, "profile:" + profileId)
                : new AgentThreadStore.Owner(selected.userId(), selected.environment().apiUrl());
        Owner owner = new Owner(account, profileId, partition);
        ControllerProjection projection = controller.projection();
        Map<String, String> environment = launchEnvironment();
        Transport transport = ControllerAgentTransport.bind(projection.transport(), profile.binding(), feature.revision());
        Transport observed = new Transport() {
            private final AtomicBoolean failed = new AtomicBoolean();

            @Override public Async<Attachment> attach(Attach request) {
                if (request.renewal() != null) return transport.attach(request);
                return transport.attach(request).whenComplete((value, failure) -> {
                    if (failure != null) {
                        if (failed.compareAndSet(false, true)) {
                            ReLog.logger(LogTypes.APPLICATION).component(DesktopAgentRuntime.class).warn("Agent Controller Attachment Failed", failure);
                        }
                        return;
                    }
                    failed.set(false);
                    connection.thenAccept(remote -> {
                        Async<Void> attached = remote.historyReady();
                        recoverProfiles(ports.directory(), attached);
                        if (environment.containsKey("PATH") && !value.environmentCommitted()) {
                            attached.thenCompose(ignored -> value.profileRevision() == null
                                            ? projection.client().local(profile.scope(), projection.clientId()).thenApply(local -> local.profile().revision())
                                            : Async.completed(value.profileRevision()))
                                    .thenCompose(revision -> remote.publishEnvironment(new Environment(account, profileId, revision, environment)));
                        }
                    });
                });
            }

            @Override public Async<Facts> facts(Poll request) { return transport.facts(request); }
            @Override public Async<ImagePart> image(ImageRead request) { return transport.image(request); }
            @Override public Async<AgentThread.HistoryPage> history(HistoryRead request) { return transport.history(request); }

            @Override public <T> Async<T> command(String id, Command request, Class<T> response) { return transport.command(id, request, response); }
        };
        String attachmentClientId = UUID.randomUUID().toString();
        return new ControllerAgentClient(observed,
                client.getComposition().scheduler(), owner, attachmentClientId, ports,
                selected.sessionId() == null ? null : () -> selected.token(studio), () -> selected.equals(DesktopAccount.current(studio)));
    }

    private static Map<String, String> launchEnvironment() {
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : List.of("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TERM")) {
            String value = System.getenv(key);
            if (value == null || value.length() > 8192 || value.chars().anyMatch(Character::isISOControl)) continue;
            if (key.equals("PATH") && Arrays.stream(value.split(Pattern.quote(File.pathSeparator), -1)).anyMatch(part -> !Path.of(part).isAbsolute())) continue;
            values.put(key, value);
        }
        return Map.copyOf(values);
    }

    private static AgentHost host(AgentLaunch launch, Path relayDirectory) {
        AgentHost.Command command = new AgentHost.Command(launch.argv(), Path.of(launch.directory()), launch.environment());
        String executable = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable).toAbsolutePath();
        return new AgentHost(command, relayDirectory, java, System.getProperty("restudio.desktop.classpath", System.getProperty("java.class.path", "")));
    }

    static Async<Void> admitSource(AgentDirectory directory, AgentProfile profile) {
        if (List.of(AgentProfile.MANUAL_AGENT_ID, "configured", "custom").contains(profile.agentId())) return Async.completed(null);
        AgentDirectory.Snapshot captured = directory.snapshot();
        if (captured.sources().containsKey(DesktopAgentDiscovery.ID) && !captured.refreshing().contains(DesktopAgentDiscovery.ID)) return Async.completed(null);
        Async<Void> admitted = Async.pending();
        directory.discover(DesktopAgentDiscovery.ID).whenComplete((ready, failure) -> {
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

    private static ReSyncAccess resyncAccess(RemotelyClient client, DesktopAgentRegistry registry) {
        return new ReSyncAccess() {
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
                if (ReSyncAgentScope.restricted(id)) {
                    var live = flow.existingFlowClient(ReSyncAgentScope.source(id));
                    if (live == null || !current.getAsBoolean()) return Async.failed(new ReSyncAccess.AcquisitionFailure(
                        ReSyncAccess.AcquisitionFailure.Kind.UNAVAILABLE, "The In-Game ReSync Connection Changed"));
                    return Async.completed(live);
                }
                return flow.acquireReSyncClientAsync(id, current).thenApply(value -> {
                    if (!admission.getAsBoolean() || !registry.owned(id)) throw new ReSyncAccess.AcquisitionFailure(
                        ReSyncAccess.AcquisitionFailure.Kind.AUTHORITY_CHANGED, "The original ReSync target authority changed. Start a new request for the current target.");
                    if (client.getFlowManager() != flow) throw new ReSyncAccess.AcquisitionFailure(
                        ReSyncAccess.AcquisitionFailure.Kind.UNAVAILABLE, "The ReSync connection manager changed during acquisition. Try again.");
                    return value;
                });
            }
        };
    }

    private static ReSyncFlowClient resync(RemotelyClient client, DesktopAgentRegistry registry, String id) {
        if (!registry.owned(id)) return null;
        FlowManager flow = client.getFlowManager();
        return flow == null ? null : flow.ensureReSyncFlowClient(ReSyncAgentScope.source(id));
    }
}
