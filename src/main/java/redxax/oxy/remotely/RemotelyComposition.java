package redxax.oxy.remotely;

import restudio.rebase.agent.AgentClient;
import restudio.rebase.controller.ControllerOwner;
import redxax.oxy.remotely.agent.ui.AgentAssistant;
import redxax.oxy.remotely.agent.ui.AgentEmbeds;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.StartSources;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.live.ReactorNotices;

import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClientFactory;
import redxax.oxy.remotely.data.flow.ReSyncFrameTransportFactory;
import redxax.oxy.remotely.data.flow.ReSyncIdentityProvider;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.flow.registry.NodeRegistry;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.metadata.catalog.ServerSettingsCatalogService;
import redxax.oxy.remotely.metadata.catalog.SkriptRegistryValues;
import redxax.oxy.remotely.session.TerminalSessionManager;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistry;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistryStorage;
import redxax.oxy.remotely.ui.server.PanelServerProvider;
import redxax.oxy.remotely.ui.server.RemoteHostConnectionProvider;
import redxax.oxy.remotely.ui.server.ServerIconManager;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.ui.screens.editor.completion.skript.SkriptMinecraftValues;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.desktop.StartCatalog;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class RemotelyComposition {
    public enum Environment {
        DESKTOP,
        ANDROID,
        BROWSER
    }

    public enum Capability {
        LOCAL_STORAGE,
        LOCAL_PROCESSES,
        NATIVE_RENDERING,
        DESKTOP_INTEGRATIONS,
        PRIMARY_SCREEN,
        REBASE_BOOTSTRAP,
        RESTUDIO_BOOTSTRAP,
        REVERSE_PROXY_AUTOSTART,
        PACK_CONTENT,
        STORAGE_MIGRATION,
        INSTANCE_RECONCILIATION,
        NODE_REGISTRY,
        REFLECTIVE_API_LOOKUP
    }

    public record Capabilities(Set<Capability> enabled) {
        public Capabilities {
            enabled = enabled == null || enabled.isEmpty() ? Set.of() : Set.copyOf(enabled);
        }

        public static Capabilities browser() {
            return new Capabilities(Set.of());
        }

        public static Capabilities desktop() {
            return new Capabilities(EnumSet.allOf(Capability.class));
        }

        public boolean has(Capability capability) {
            return capability != null && enabled.contains(capability);
        }

        public Capabilities with(Capability... capabilities) {
            EnumSet<Capability> copy = EnumSet.noneOf(Capability.class);
            copy.addAll(enabled);
            if (capabilities != null) {
                copy.addAll(Arrays.asList(capabilities));
            }
            return new Capabilities(copy);
        }
    }

    private final StartCatalog startCatalog = new StartCatalog();
    private StartSources startSources;
    private ReactorNotices reactorNotices;
    private RemotelyServerApi liveApi;
    private final RemotelyApplication application;
    private final Environment environment;
    private final ApplicationHost host;
    private final Capabilities capabilities;
    private final Object applicationDirectory;
    private final String platformName;
    private final RemotelyConfigStore configManager;
    private final Supplier<RemotelyConfigStore> configManagerFactory;
    private final RemotelyServerApi apiClient;
    private final ServerUiCapabilityProvider serverUiCapabilityProvider;
    private final PanelServerProvider panelServerProvider;
    private final RemoteHostConnectionProvider remoteHostConnectionProvider;
    private final ServerIconProvider serverIconProvider;
    private final Supplier<?> networkManagerFactory;
    private final BiFunction<RemotelyClient, RemotelyServerApi, FlowManager> flowManagerFactory;
    private final ReSyncFlowClientFactory reSyncFlowClientFactory;
    private final TaskScheduler scheduler;
    private final Clock clock;
    private final ReSyncFrameTransportFactory reSyncFrameTransportFactory;
    private final ReSyncIdentityProvider reSyncIdentityProvider;
    private final Supplier<?> instanceManagerFactory;
    private final Supplier<?> terminalSessionManagerFactory;
    private final Supplier<NodeRegistry> nodeRegistryFactory;
    private final Function<RemotelyClient, Screen> rootScreenFactory;
    private final Supplier<RemotelyServerApi> apiClientFactory;
    private final Consumer<RemotelyClient> preparationHook;
    private final Consumer<RemotelyClient> initializationHook;
    private final Consumer<RemotelyClient> cleanupHook;
    private final Consumer<String> startupMarker;
    private boolean platformCleaned;
    private final Function<ServerSettingsRegistry, ServerSettingsRegistryStorage> serverSettingsRegistryStorageFactory;
    private volatile ServerSettingsRegistry.StorageSnapshot serverSettingsRegistryStorageSnapshot;
    private final ServerSettingsRegistry preparedSettings = ServerSettingsRegistry.empty();
    private ServerSettingsRegistryStorage preparedStorage;
    private RemotelyConfigStore preparedConfig;
    private boolean prepared;
    private boolean installed;
    private final Function<ServerSettingsRegistry, ServerSettingsCatalogService> serverSettingsCatalogServiceFactory;
    private volatile ServerSettingsCatalogService serverSettingsCatalogService;
    private volatile TaskSchedulers.Cleared clearedScheduler;
    private volatile TaskScheduler previousScheduler;
    private final KeyValueStore storageBreakdownStore;
    private final int storageBreakdownMaxChars;
    private final Function<RemotelyClient, CollaborationComposition> collaborationFactory;
    private final Function<RemotelyClient, AgentClient> agentServiceFactory;
    private final Consumer<RemotelyClient> agentPreparationHook;
    private final Function<RemotelyClient, AgentEmbeds> agentEmbedsFactory;
    private volatile AgentClient agentService;
    private final Object agentLock = new Object();
    private Supplier<AgentRoute> agentRuntime;
    private Runnable stopAgentObservation;
    private Object agentOwner;
    private Runnable agentCleanup;
    private Supplier<Async<Void>> agentFlush;
    private Async<Void> agentDrained = Async.completed(null);
    private Supplier<Async<Void>> drainingAgent;
    private AgentAssistant assistant;
    private volatile boolean agentsClosed;

    private RemotelyComposition(Builder builder) {
        application = builder.application;
        environment = builder.environment;
        host = Objects.requireNonNull(builder.host, "host");
        capabilities = builder.capabilities;
        applicationDirectory = builder.applicationDirectory;
        platformName = builder.platformName;
        configManager = builder.configManager;
        configManagerFactory = builder.configManagerFactory;
        apiClient = builder.apiClient;
        serverUiCapabilityProvider = builder.serverUiCapabilityProvider;
        panelServerProvider = builder.panelServerProvider;
        remoteHostConnectionProvider = builder.remoteHostConnectionProvider;
        serverIconProvider = builder.serverIconProvider;
        networkManagerFactory = builder.networkManagerFactory;
        flowManagerFactory = builder.flowManagerFactory;
        reSyncFlowClientFactory = builder.reSyncFlowClientFactory;
        scheduler = builder.scheduler;
        clock = builder.clock;
        reSyncFrameTransportFactory = builder.reSyncFrameTransportFactory;
        reSyncIdentityProvider = builder.reSyncIdentityProvider;
        instanceManagerFactory = builder.instanceManagerFactory;
        terminalSessionManagerFactory = builder.terminalSessionManagerFactory;
        nodeRegistryFactory = builder.nodeRegistryFactory;
        rootScreenFactory = builder.rootScreenFactory;
        apiClientFactory = builder.apiClientFactory;
        preparationHook = builder.preparationHook;
        initializationHook = builder.initializationHook;
        cleanupHook = builder.cleanupHook;
        serverSettingsRegistryStorageFactory = builder.serverSettingsRegistryStorageFactory;
        serverSettingsCatalogServiceFactory = builder.serverSettingsCatalogServiceFactory;
        serverSettingsCatalogService = builder.serverSettingsCatalogService;
        storageBreakdownStore = builder.storageBreakdownStore;
        storageBreakdownMaxChars = builder.storageBreakdownMaxChars;
        collaborationFactory = builder.collaborationFactory;
        agentServiceFactory = builder.agentServiceFactory;
        agentPreparationHook = builder.agentPreparationHook;
        agentEmbedsFactory = builder.agentEmbedsFactory;
        startupMarker = builder.startupMarker;
    }

    public void markStartup(String stage) {
        startupMarker.accept(stage);
    }

    public void prepare() {
        if (prepared) return;
        preparedConfig = configManagerFactory == null ? configManager : configManagerFactory.get();
        preparedStorage = Objects.requireNonNull(serverSettingsRegistryStorageFactory.apply(preparedSettings), "serverSettingsRegistryStorage");
        preparedSettings.installStorage(preparedStorage);
        if (serverSettingsCatalogService == null && serverSettingsCatalogServiceFactory != null) {
            serverSettingsCatalogService = Objects.requireNonNull(serverSettingsCatalogServiceFactory.apply(preparedSettings), "serverSettingsCatalogService");
        }
        prepared = true;
    }

    public void install() {
        if (installed) return;
        if (!prepared) throw new IllegalStateException("Composition Is Not Prepared");
        serverSettingsRegistryStorageSnapshot = ServerSettingsRegistry.getInstance().installPrepared(preparedSettings, preparedStorage);
        installed = true;
        previousScheduler = TaskSchedulers.current();
        TaskSchedulers.configure(scheduler);
        FileExplorerProviders.installScheduler(this, scheduler);
        if (serverSettingsCatalogService != null) {
            SkriptMinecraftValues.installFactory(this, (target, filesystem) -> {
                RemotelyClient client = RemotelyClient.INSTANCE;
                if (client == null || client.getComposition() != this) return null;
                ServerScreenHost screens = host.serverScreenHost(client);
                var server = screens.serverView(target);
                if (server == null) return null;
                String serverId = screens.identity(target).id();
                if (serverId.isBlank()) return null;
                return new SkriptRegistryValues(serverSettingsCatalogService, client.getFlowManager(), serverId, server.version);
            });
        }
        if (environment == Environment.DESKTOP) {
            ServerIconManager icons = new ServerIconManager(serverIconProvider);
            FileExplorerProviders.installServerIconResolver(serverIconProvider, instance -> {
                icons.resolveIconPath(instance, true, null);
                return icons.getIconId(instance);
            });
        }
    }

    public void closeResources() {
        SkriptMinecraftValues.clearFactory(this);
        RuntimeException failure = null;
        failure = closeResource(failure, this::closeAgents);
        failure = closeResource(failure, this::closeLiveFeatures);
        if (serverSettingsCatalogService != null) failure = closeResource(failure, serverSettingsCatalogService::close);
        failure = closeResource(failure, serverIconProvider::close);
        ServerSettingsRegistry.StorageSnapshot snapshot = serverSettingsRegistryStorageSnapshot;
        if (snapshot != null) failure = closeResource(failure, snapshot::restore);
        failure = closeResource(failure, preparedSettings::close);
        if (installed) {
            FileExplorerProviders.clearServerIconResolver(serverIconProvider);
            FileExplorerProviders.clearScheduler(this);
            if (clearedScheduler == null) {
                clearedScheduler = TaskSchedulers.clearIfCurrent(scheduler);
                if (clearedScheduler != null) clearedScheduler.restore(previousScheduler);
            }
        }
        if (failure != null) throw failure;
        prepared = false;
        preparedStorage = null;
        preparedConfig = null;
    }

    public void closeScheduler() {
        if (!(scheduler instanceof AutoCloseable closeable)) return;
        try {
            closeable.close();
        } catch (Exception failure) {
            throw new IllegalStateException("Could Not Close Session Scheduler", failure);
        }
    }

    private static RuntimeException closeResource(RuntimeException failure, Runnable close) {
        try {
            close.run();
        } catch (Throwable error) {
            if (failure == null) failure = new IllegalStateException("Could Not Close Composition Resources");
            failure.addSuppressed(error);
        }
        return failure;
    }

    public static Builder browser(ApplicationHost host) {
        return new Builder(host)
                .application(RemotelyApplication.APP)
                .environment(Environment.BROWSER)
                .platformName("web")
                .capabilities(Capabilities.browser())
                .serverSettingsRegistryStorage(ignored -> ServerSettingsRegistryStorage.unavailable())
                .panelServerProvider(PanelServerProvider.unavailable())
                .remoteHostConnectionProvider(RemoteHostConnectionProvider.unavailable());
    }

    public static Builder builder(ApplicationHost host) {
        return new Builder(host);
    }

    public RemotelyApplication application() {
        return application;
    }

    public Environment environment() {
        return environment;
    }

    public boolean assistantVisible() {
        return environment != Environment.BROWSER && environment != Environment.ANDROID;
    }

    public ApplicationHost host() {
        return host;
    }

    public Capabilities capabilities() {
        return capabilities;
    }

    public <T> T applicationDirectory() {
        return (T) applicationDirectory;
    }

    public String platformName() {
        return platformName;
    }

    public RemotelyConfigStore configManager() {
        return prepared ? preparedConfig : configManagerFactory == null ? configManager : configManagerFactory.get();
    }

    public RemotelyServerApi apiClient() {
        return apiClient;
    }

    public ServerUiCapabilityProvider serverUiCapabilityProvider() {
        return serverUiCapabilityProvider;
    }

    public PanelServerProvider panelServerProvider() {
        return panelServerProvider;
    }

    public RemoteHostConnectionProvider remoteHostConnectionProvider() {
        return remoteHostConnectionProvider;
    }

    public ServerIconProvider serverIconProvider() {
        return serverIconProvider;
    }

    public <T> T createNetworkManager() {
        return networkManagerFactory == null ? null : (T) networkManagerFactory.get();
    }

    public FlowManager createFlowManager(RemotelyClient client, RemotelyServerApi resolvedApiClient) {
        if (flowManagerFactory != null) {
            return flowManagerFactory.apply(client, resolvedApiClient);
        }
        return new FlowManager(client, resolvedApiClient, reSyncFlowClientFactory, scheduler, clock, null);
    }

    public ReSyncFlowClientFactory reSyncFlowClientFactory() {
        return reSyncFlowClientFactory;
    }

    public TaskScheduler scheduler() {
        return scheduler;
    }

    public TaskSchedulers.Cleared clearedScheduler() {
        return clearedScheduler;
    }

    public Clock clock() {
        return clock;
    }

    public ReSyncFrameTransportFactory reSyncFrameTransportFactory() {
        return reSyncFrameTransportFactory;
    }

    public ReSyncIdentityProvider reSyncIdentityProvider() {
        return reSyncIdentityProvider;
    }

    public <T> T createInstanceManager() {
        return instanceManagerFactory == null ? null : (T) instanceManagerFactory.get();
    }

    public TerminalSessionManager createTerminalSessionManager() {
        return terminalSessionManagerFactory == null ? new TerminalSessionManager() : (TerminalSessionManager) terminalSessionManagerFactory.get();
    }

    public RemotelyServerApi createApiClient() {
        return apiClientFactory == null ? null : apiClientFactory.get();
    }

    public void preparePlatform(RemotelyClient client) {
        if (preparationHook != null) preparationHook.accept(client);
    }

    public void initializePlatform(RemotelyClient client) {
        if (initializationHook != null) {
            initializationHook.accept(client);
        }
        liveApi = client.getApiClient();
        if (liveApi != null) liveApi.configureLiveSessions(scheduler);
        reactorNotices = new ReactorNotices(client);
    }

    public void cleanupPlatform(RemotelyClient client) {
        if (platformCleaned) return;
        closeLiveFeatures();
        if (cleanupHook != null) cleanupHook.accept(client);
        platformCleaned = true;
    }

    private void closeLiveFeatures() {
        ReactorNotices notices = reactorNotices;
        RemotelyServerApi api = liveApi;
        reactorNotices = null;
        liveApi = null;
        try {
            if (notices != null) notices.close();
        } finally {
            if (api != null) api.closeLiveSessions();
        }
    }

    public Screen createRootScreen(RemotelyClient client) {
        return rootScreenFactory == null ? null : rootScreenFactory.apply(client);
    }

    public NodeRegistry createNodeRegistry() {
        return nodeRegistryFactory == null ? null : nodeRegistryFactory.get();
    }

    public ServerSettingsRegistry serverSettingsRegistry() {
        return preparedSettings;
    }

    public ServerSettingsRegistry.StorageSnapshot serverSettingsRegistryStorageSnapshot() {
        return serverSettingsRegistryStorageSnapshot;
    }

    public ServerSettingsCatalogService serverSettingsCatalogService() {
        return serverSettingsCatalogService;
    }

    public KeyValueStore storageBreakdownStore() {
        return storageBreakdownStore;
    }

    public int storageBreakdownMaxChars() {
        return storageBreakdownMaxChars;
    }

    public AgentClient agents(RemotelyClient client) {
        if (agentPreparationHook == null) return prepareAgents(client);
        if (agentsClosed) return null;
        AgentClient current = agentService;
        if (current == null) agentPreparationHook.accept(client);
        return current;
    }

    AgentClient prepareAgents(RemotelyClient client) {
        if (agentsClosed || agentServiceFactory == null) return null;
        synchronized (agentLock) {
            if (agentsClosed) return null;
            if (agentRuntime != null) return refreshAgents();
            if (agentService == null) agentService = agentServiceFactory.apply(client);
            return agentService;
        }
    }

    public record AgentRoute(Object owner, Supplier<AgentConnection> connect) { }

    public record AgentConnection(AgentClient client, Runnable cleanup, Supplier<Async<Void>> flush) { }

    public AgentClient bindAgentRuntime(Supplier<AgentRoute> runtime, Function<Runnable, Runnable> observe) {
        synchronized (agentLock) {
            if (agentsClosed) return null;
            if (agentRuntime == null) {
                if (observe != null) stopAgentObservation = observe.apply(this::invalidateAgentRuntime);
                agentRuntime = Objects.requireNonNull(runtime);
            }
            return refreshAgents();
        }
    }

    private void invalidateAgentRuntime() {
        synchronized (agentLock) {
            if (agentsClosed || agentRuntime == null || agentService == null) return;
            AgentRoute route = agentRuntime.get();
            if (route == null || !Objects.equals(agentOwner, route.owner())) retireAgentClient();
        }
    }

    private AgentClient refreshAgents() {
        AgentRoute route = agentRuntime.get();
        if (route != null && Objects.equals(agentOwner, route.owner()) && agentService != null) return agentService;
        retireAgentClient();
        if (route == null || !agentDrained.isDone() || agentDrained.failure() != null) return null;
        AgentConnection connected = route.connect().get();
        agentCleanup = connected.cleanup();
        agentFlush = connected.flush();
        agentService = connected.client();
        agentOwner = route.owner();
        return agentService;
    }

    private void retireAgentClient() {
        AgentClient previous = agentService;
        Runnable cleanup = agentCleanup;
        Supplier<Async<Void>> flush = agentFlush;
        agentService = null;
        agentCleanup = null;
        agentFlush = null;
        agentOwner = null;
        try {
            if (previous != null) previous.close();
        } catch (RuntimeException failure) {
            if (flush != null) {
                agentDrained = flush.get().thenCompose(ignored -> Async.failed(failure));
                return;
            }
            throw failure;
        } finally {
            if (cleanup != null) cleanup.run();
        }
        if (flush != null) {
            drainingAgent = flush;
            flushAgent();
        }
    }

    private void flushAgent() {
        Supplier<Async<Void>> flush = drainingAgent;
        agentDrained = flush.get();
        agentDrained.whenComplete((ignored, failure) -> {
            synchronized (agentLock) {
                if (failure == null && drainingAgent == flush) drainingAgent = null;
            }
        });
    }

    Async<Void> drainLocalAgent() {
        synchronized (agentLock) {
            if (agentOwner == ControllerOwner.CLIENT) retireAgentClient();
            else if (drainingAgent != null && agentDrained.isDone() && agentDrained.failure() != null) flushAgent();
            Async<Void> settlement = Async.pending();
            agentDrained.whenComplete((value, failure) -> {
                if (failure == null) settlement.complete(value);
                else settlement.fail(failure);
            });
            return settlement;
        }
    }

    public StartCatalog startCatalog() { return startCatalog; }

    public boolean searchClosed() { return agentsClosed; }

    public synchronized StartSources startSources(RemotelyClient client) {
        if (agentsClosed) throw new IllegalStateException("Workspace Search Is Closed");
        if (startSources == null) startSources = new StartSources(client, startCatalog);
        return startSources;
    }

    private void searchContext(RemotelyClient client, ReScreen screen) {
        StartSources current;
        synchronized (this) {
            if (agentsClosed) return;
            current = startSources;
        }
        if (current == null && screen != null) current = startSources(client);
        if (current != null) current.context(screen);
    }

    private void refreshSearch() {
        StartSources current;
        synchronized (this) { current = agentsClosed ? null : startSources; }
        if (current != null) current.refresh();
    }

    public synchronized AgentAssistant assistant(RemotelyClient client) {
        if (agentsClosed) throw new IllegalStateException("Agents Are Closed");
        if (assistant == null) {
            ServerScreenHost screens = host.serverScreenHost(client);
            assistant = new AgentAssistant(() -> agents(client), configManager(), target -> screens.detailsTarget(target).id(), startCatalog, screen -> searchContext(client, screen), this::refreshSearch)
                    .visible(assistantVisible()).prepared(() -> agentService != null).embeds(agentEmbedsFactory.apply(client));
        }
        return assistant;
    }

    public void closeAgents() {
        AgentAssistant previousAssistant;
        StartSources previousSources;
        synchronized (this) {
            agentsClosed = true;
            previousAssistant = assistant;
            previousSources = startSources;
            startSources = null;
            assistant = null;
        }
        try {
            if (previousAssistant != null) previousAssistant.close();
        } finally {
            try {
                synchronized (agentLock) {
                    if (stopAgentObservation != null) stopAgentObservation.run();
                    stopAgentObservation = null;
                    agentRuntime = null;
                    retireAgentClient();
                }
            } finally {
                if (previousSources != null) previousSources.close();
            }
        }
    }

    public CollaborationComposition createCollaboration(RemotelyClient client) {
        return collaborationFactory == null ? null : collaborationFactory.apply(client);
    }

    public static final class Builder {
        private final ApplicationHost host;
        private RemotelyApplication application = RemotelyApplication.APP;
        private Environment environment = Environment.BROWSER;
        private Capabilities capabilities = Capabilities.browser();
        private Object applicationDirectory;
        private String platformName;
        private RemotelyConfigStore configManager;
        private Supplier<RemotelyConfigStore> configManagerFactory;
        private RemotelyServerApi apiClient;
        private ServerUiCapabilityProvider serverUiCapabilityProvider = ServerUiCapabilityProvider.unavailable();
        private PanelServerProvider panelServerProvider = PanelServerProvider.unavailable();
        private RemoteHostConnectionProvider remoteHostConnectionProvider = RemoteHostConnectionProvider.unavailable();
        private ServerIconProvider serverIconProvider = ServerIconProvider.logical();
        private Supplier<?> networkManagerFactory;
        private BiFunction<RemotelyClient, RemotelyServerApi, FlowManager> flowManagerFactory;
        private ReSyncFlowClientFactory reSyncFlowClientFactory;
        private TaskScheduler scheduler;
        private Clock clock;
        private ReSyncFrameTransportFactory reSyncFrameTransportFactory;
        private ReSyncIdentityProvider reSyncIdentityProvider;
        private Supplier<?> instanceManagerFactory;
        private Supplier<?> terminalSessionManagerFactory;
        private Supplier<NodeRegistry> nodeRegistryFactory;
        private Function<RemotelyClient, Screen> rootScreenFactory;
        private Supplier<RemotelyServerApi> apiClientFactory;
        private Consumer<RemotelyClient> preparationHook;
        private Consumer<RemotelyClient> initializationHook;
        private Consumer<RemotelyClient> cleanupHook;
        private Function<ServerSettingsRegistry, ServerSettingsRegistryStorage> serverSettingsRegistryStorageFactory;
        private Function<ServerSettingsRegistry, ServerSettingsCatalogService> serverSettingsCatalogServiceFactory;
        private ServerSettingsCatalogService serverSettingsCatalogService;
        private KeyValueStore storageBreakdownStore;
        private int storageBreakdownMaxChars = 1_500_000;
        private Function<RemotelyClient, CollaborationComposition> collaborationFactory;
        private Function<RemotelyClient, AgentClient> agentServiceFactory;
        private Consumer<RemotelyClient> agentPreparationHook;
        private Function<RemotelyClient, AgentEmbeds> agentEmbedsFactory = client -> AgentEmbeds.CARDS;
        private Consumer<String> startupMarker = stage -> { };

        private Builder(ApplicationHost host) {
            this.host = Objects.requireNonNull(host, "host");
        }

        public Builder agentEmbedsFactory(Function<RemotelyClient, AgentEmbeds> factory) {
            agentEmbedsFactory = Objects.requireNonNull(factory, "agentEmbedsFactory");
            return this;
        }

        public Builder collaboration(Function<RemotelyClient, CollaborationComposition> factory) {
            collaborationFactory = Objects.requireNonNull(factory, "collaborationFactory");
            return this;
        }

        public Builder application(RemotelyApplication application) {
            this.application = Objects.requireNonNull(application, "application");
            return this;
        }

        public Builder environment(Environment environment) {
            this.environment = Objects.requireNonNull(environment, "environment");
            return this;
        }

        public Builder capabilities(Capabilities capabilities) {
            this.capabilities = Objects.requireNonNull(capabilities, "capabilities");
            return this;
        }

        public Builder enable(Capability... capabilities) {
            this.capabilities = this.capabilities.with(capabilities);
            return this;
        }

        public Builder applicationDirectory(Object applicationDirectory) {
            this.applicationDirectory = applicationDirectory;
            return this;
        }

        public Builder platformName(String platformName) {
            this.platformName = platformName;
            return this;
        }

        public Builder configManager(RemotelyConfigStore configManager) {
            this.configManager = configManager;
            this.configManagerFactory = null;
            return this;
        }

        public Builder configManagerFactory(Supplier<RemotelyConfigStore> configManagerFactory) {
            this.configManagerFactory = configManagerFactory;
            this.configManager = null;
            return this;
        }

        public Builder apiClient(RemotelyServerApi apiClient) {
            this.apiClient = apiClient;
            return this;
        }

        public Builder serverUiCapabilityProvider(ServerUiCapabilityProvider provider) {
            this.serverUiCapabilityProvider = Objects.requireNonNull(provider, "serverUiCapabilityProvider");
            return this;
        }

        public Builder panelServerProvider(PanelServerProvider provider) {
            this.panelServerProvider = Objects.requireNonNull(provider, "panelServerProvider");
            return this;
        }

        public Builder remoteHostConnectionProvider(RemoteHostConnectionProvider provider) {
            this.remoteHostConnectionProvider = Objects.requireNonNull(provider, "remoteHostConnectionProvider");
            return this;
        }

        public Builder serverSettingsCatalogService(ServerSettingsCatalogService serverSettingsCatalogService) {
            this.serverSettingsCatalogService = serverSettingsCatalogService;
            serverSettingsCatalogServiceFactory = null;
            return this;
        }

        public Builder serverSettingsCatalogServiceFactory(Function<ServerSettingsRegistry, ServerSettingsCatalogService> factory) {
            serverSettingsCatalogServiceFactory = Objects.requireNonNull(factory, "serverSettingsCatalogServiceFactory");
            serverSettingsCatalogService = null;
            return this;
        }

        public Builder serverIconProvider(ServerIconProvider provider) {
            this.serverIconProvider = Objects.requireNonNull(provider, "serverIconProvider");
            return this;
        }

        public Builder storageBreakdownStore(KeyValueStore store, int maxChars) {
            storageBreakdownStore = store;
            storageBreakdownMaxChars = Math.max(1, maxChars);
            return this;
        }

        public Builder agentPreparationHook(Consumer<RemotelyClient> hook) {
            agentPreparationHook = Objects.requireNonNull(hook, "agentPreparationHook");
            return this;
        }

        public Builder agentServiceFactory(Function<RemotelyClient, AgentClient> factory) {
            agentServiceFactory = Objects.requireNonNull(factory, "agentServiceFactory");
            return this;
        }

        public Builder networkManagerFactory(Supplier<?> networkManagerFactory) {
            this.networkManagerFactory = networkManagerFactory;
            return this;
        }

        public Builder flowManagerFactory(BiFunction<RemotelyClient, RemotelyServerApi, FlowManager> flowManagerFactory) {
            this.flowManagerFactory = flowManagerFactory;
            return this;
        }

        public Builder reSyncFlowClientFactory(ReSyncFlowClientFactory reSyncFlowClientFactory) {
            this.reSyncFlowClientFactory = reSyncFlowClientFactory;
            return this;
        }

        public Builder scheduler(TaskScheduler scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Builder reSyncFrameTransportFactory(ReSyncFrameTransportFactory factory) {
            this.reSyncFrameTransportFactory = factory;
            return this;
        }

        public Builder reSyncIdentityProvider(ReSyncIdentityProvider provider) {
            this.reSyncIdentityProvider = provider;
            return this;
        }

        public Builder instanceManagerFactory(Supplier<?> instanceManagerFactory) {
            this.instanceManagerFactory = instanceManagerFactory;
            return this;
        }

        public Builder terminalSessionManagerFactory(Supplier<?> terminalSessionManagerFactory) {
            this.terminalSessionManagerFactory = terminalSessionManagerFactory;
            return this;
        }

        public Builder nodeRegistryFactory(Supplier<NodeRegistry> nodeRegistryFactory) {
            this.nodeRegistryFactory = nodeRegistryFactory;
            return this;
        }

        public Builder rootScreenFactory(Function<RemotelyClient, Screen> rootScreenFactory) {
            this.rootScreenFactory = rootScreenFactory;
            return this;
        }

        public Builder apiClientFactory(Supplier<RemotelyServerApi> apiClientFactory) {
            this.apiClientFactory = apiClientFactory;
            return this;
        }

        public Builder preparationHook(Consumer<RemotelyClient> preparationHook) {
            this.preparationHook = preparationHook;
            return this;
        }

        public Builder initializationHook(Consumer<RemotelyClient> initializationHook) {
            this.initializationHook = initializationHook;
            return this;
        }

        public Builder cleanupHook(Consumer<RemotelyClient> cleanupHook) {
            this.cleanupHook = cleanupHook;
            return this;
        }

        public Builder serverSettingsRegistryStorage(Function<ServerSettingsRegistry, ServerSettingsRegistryStorage> factory) {
            serverSettingsRegistryStorageFactory = Objects.requireNonNull(factory, "serverSettingsRegistryStorageFactory");
            return this;
        }

        public Builder startupMarker(Consumer<String> startupMarker) {
            this.startupMarker = Objects.requireNonNull(startupMarker, "startupMarker");
            return this;
        }

        public RemotelyComposition build() {
            if (environment == Environment.BROWSER && apiClient != null && serverUiCapabilityProvider == ServerUiCapabilityProvider.unavailable()) {
                serverUiCapabilityProvider = ServerUiCapabilityProvider.api(apiClient);
            }
            RemotelyComposition composition = new RemotelyComposition(this);
            try {
                if (serverSettingsRegistryStorageFactory == null) {
                    throw new IllegalStateException("Server settings registry storage must be configured");
                }
                return composition;
            } catch (RuntimeException | Error failure) {
                try { composition.closeResources(); }
                catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
                try { composition.closeScheduler(); }
                catch (Throwable cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }
    }
}
