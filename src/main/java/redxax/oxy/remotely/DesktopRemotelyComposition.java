package redxax.oxy.remotely;

import redxax.oxy.remotely.agent.runtime.DesktopAgentRuntime;
import redxax.oxy.remotely.agent.ui.DesktopAgentEmbeds;
import redxax.oxy.remotely.config.RemotelyConfigManager;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.ServerCollaborationClient;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.data.flow.DesktopReSyncDirectSockets;
import redxax.oxy.remotely.data.flow.DesktopReSyncLocalInstances;
import redxax.oxy.remotely.data.flow.DesktopReSyncFlowClientFactory;
import redxax.oxy.remotely.data.flow.DesktopReSyncClock;
import redxax.oxy.remotely.data.flow.DesktopReSyncStorage;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.data.flow.ReSyncFlowClientFactory;
import redxax.oxy.remotely.data.flow.ReSyncStorage;
import redxax.oxy.remotely.discord.DiscordRpcBridge;
import redxax.oxy.remotely.discord.DiscordRpcService;
import redxax.oxy.remotely.flow.registry.NodeRegistry;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ReScreenApplicationHost;
import redxax.oxy.remotely.metadata.DesktopMetadataRepository;
import redxax.oxy.remotely.metadata.catalog.ServerSettingsCatalogService;
import redxax.oxy.remotely.network.DesktopNetworkManager;
import redxax.oxy.remotely.network.DesktopNetworkAccess;
import redxax.oxy.remotely.ui.server.DesktopServerUiCapabilities;
import restudio.rebase.platform.jvm.DesktopStorageBreakdownStore;
import redxax.oxy.remotely.ui.server.DesktopPanelServerProvider;
import redxax.oxy.remotely.ui.server.DesktopRemoteHostConnectionProvider;
import redxax.oxy.remotely.ui.server.DesktopServerIconProvider;
import redxax.oxy.remotely.ui.server.DesktopTerminalSessionLifecycle;
import restudio.rebase.Rebase;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.platform.jvm.DesktopControllerUpdates;
import restudio.rebase.platform.jvm.JvmClock;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rebase.restudio.AuthStateListener;
import restudio.rebase.restudio.SessionState;
import restudio.rebase.restudio.community.ReStudioCommunityProvider;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.desktop.StartupTiming;
import restudio.rescreen.platform.desktop.DesktopStartup;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.api.ReStudioApiClient;
import restudio.rebase.ui.screens.editor.completion.CodeCompletionRegistry;
import restudio.rescreen.config.Config;
import restudio.rescreen.config.AppStoragePaths;
import redxax.oxy.remotely.session.TerminalSessionManager;
import redxax.oxy.remotely.settings.server.DesktopServerSettingsRegistry;
import redxax.oxy.remotely.util.DesktopTaskIdentities;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

public final class DesktopRemotelyComposition {
    private static DesktopState installed;

    private DesktopRemotelyComposition() {
    }

    public static RemotelyComposition.Builder create(ApplicationHost host) {
        return create(host, null);
    }

    public static RemotelyComposition.Builder create(ApplicationHost host, DesktopStartup startup) {
        StartupTiming.mark("remotely.composition.create.begin");
        DesktopState desktop = new DesktopState(startup);
        DesktopTaskIdentities.install();
        CodeCompletionRegistry.installDefaults();
        ReSyncFlowClientFactory flowClientFactory = DesktopReSyncFlowClientFactory.create();
        ReSyncFlowClientFactory.installDesktop(flowClientFactory);
        DesktopReSyncDirectSockets.install();
        DesktopReSyncLocalInstances.install();
        ReSyncStorage.installDesktop(DesktopReSyncStorage::fromKey);
        Path applicationDirectory = DesktopRemotelyPaths.appDir();
        Path flowDirectory = applicationDirectory.resolve("data").resolve("flow");
        OptionCatalogCache.install(DesktopReSyncStorage.fromKey(flowDirectory.resolve("option_catalog_cache.json")), new DesktopReSyncClock());
        JvmTaskScheduler scheduler = new JvmTaskScheduler();
        RemotelyComposition.Builder builder = RemotelyComposition.builder(host)
                .application(RemotelyApplication.APP)
                .environment(RemotelyComposition.Environment.DESKTOP)
                .capabilities(RemotelyComposition.Capabilities.desktop())
                .applicationDirectory(applicationDirectory)
                .storageBreakdownStore(new DesktopStorageBreakdownStore(applicationDirectory.resolve("cache").resolve("storage-breakdown")), 6_000_000)
                .reSyncFlowClientFactory(flowClientFactory)
                .configManagerFactory(DesktopRemotelyComposition::configManager)
                .scheduler(scheduler)
                .clock(new JvmClock())
                .serverUiCapabilityProvider(DesktopServerUiCapabilities.desktop())
                .panelServerProvider(DesktopPanelServerProvider.instance())
                .remoteHostConnectionProvider(DesktopRemoteHostConnectionProvider.instance())
                .serverIconProvider(new DesktopServerIconProvider(applicationDirectory))
                .serverSettingsCatalogServiceFactory(registry -> new ServerSettingsCatalogService(
                    DesktopMetadataRepository.create(applicationDirectory.resolve("data").resolve("metadata")), registry))
                .terminalSessionManagerFactory(() -> new TerminalSessionManager(new DesktopTerminalSessionLifecycle()))
                .networkManagerFactory(() -> new DesktopNetworkManager(applicationDirectory, scheduler))
                .instanceManagerFactory(() -> Rebase.get().getInstanceManager())
                .nodeRegistryFactory(NodeRegistry::new)
                .serverSettingsRegistryStorage(registry -> {
                    StartupTiming.mark("remotely.settings.storage.begin");
                    DesktopServerSettingsRegistry storage = new DesktopServerSettingsRegistry(registry, AppStoragePaths.config(applicationDirectory).resolve("server-settings"));
                    StartupTiming.mark("remotely.settings.storage.ready");
                    return storage;
                })
                .apiClientFactory(DesktopRemotelyComposition::apiClient)
                .agentServiceFactory(DesktopAgentRuntime::create)
                .agentEmbedsFactory(client -> new DesktopAgentEmbeds(client.getComposition()::createInstanceManager, host.serverScreenHost(client),
                        client::getApiClient, () -> client.getComposition().agents(client).targets()))
                .collaboration(DesktopRemotelyComposition::collaboration)
                .preparationHook(desktop::prepare)
                .initializationHook(desktop::install)
                .cleanupHook(desktop::close);
        StartupTiming.mark("remotely.composition.create.ready");
        return builder;
    }

    private static CollaborationComposition collaboration(RemotelyClient client) {
        NativeAccount account = new NativeAccount();
        CollaborationComposition result = new CollaborationComposition(new ServerCollaborationClient(new ServerCollaborationClient.Transport() {
            @Override
            public Async<String> request(String method, String path, String body) {
                return ReStudioCommunityProviders.current().collaborationRequest(method, path, body);
            }

            @Override
            public Async<String> requestDrain(String path, String body, String hostProof) {
                return ReStudioCommunityProviders.current().collaborationDrainRequest(path, body, hostProof);
            }
        }),
                new JvmWebSocketTransport(CollaborationWire.MAX_FRAME_BYTES), Clock.system(), client.getComposition().scheduler(), account, account::subject);
        if (!(Rebase.get() instanceof RemotelyManager manager)) throw new IllegalStateException("The Controller Product Owner Is Unavailable");
        manager.controllerOwners().attach(result);
        ReStudio studio = ReStudio.getInstance();
        if (studio != null) {
            AuthStateListener listener = new AuthStateListener() {
                @Override public void onLogin(String email) { result.accountChanged(); }
                @Override public void onLogout() { result.accountChanged(); }
                @Override public void onSessionExpired() { result.accountChanged(); }
                @Override public void onSessionStateChanged(SessionState state) { result.accountChanged(); }
            };
            studio.addListener(listener);
            result.onClose(() -> studio.removeListener(listener));
        }
        ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
        Runnable changed = result::accountChanged;
        provider.addAccountChangeListener(changed);
        result.onClose(() -> provider.removeAccountChangeListener(changed));
        result.attach(client);
        return result;
    }

    private static final class NativeAccount implements Supplier<String> {
        private ReStudio studio;
        private ReStudioCommunityProvider provider;
        private String instance = "";
        private String environment = "";
        private String session = "";
        private String user = "";
        private String authority = "";

        public synchronized String subject() {
            return get().isBlank() ? "" : provider.userId();
        }

        @Override
        public synchronized String get() {
            ReStudio current = ReStudio.getInstance();
            ReStudioCommunityProvider community = ReStudioCommunityProviders.current();
            if (studio != current || provider != community) {
                studio = current;
                provider = community;
                instance = UUID.randomUUID().toString();
                authority = "";
            }
            if (current == null || !current.isAuthenticated() || !community.isAuthenticated()
                    || current.getEnvironment() == null || current.getSessionId() == null || current.getUserId() == null
                    || community.userId() == null || community.userId().isBlank() || !current.getUserId().equals(community.userId())) {
                authority = "";
                return authority;
            }
            String nextEnvironment = current.getEnvironment().name();
            String nextSession = current.getSessionId().toString();
            String nextUser = current.getUserId();
            if (authority.isBlank() || !environment.equals(nextEnvironment) || !session.equals(nextSession) || !user.equals(nextUser)) {
                environment = nextEnvironment;
                session = nextSession;
                user = nextUser;
                authority = instance + ":" + environment + ":" + session + ":" + user;
            }
            return authority;
        }
    }

    private static RemotelyConfigStore configManager() {
        try {
            return Rebase.get().getConfigManager() instanceof RemotelyConfigManager config ? config : null;
        } catch (IllegalStateException exception) {
            return Config.configManager instanceof RemotelyConfigManager config ? config : null;
        }
    }

    private static RemotelyServerApi apiClient() {
        try {
            ReStudio studio = ReStudio.getInstance();
            if (studio == null) return null;
            ReStudioApiClient api = studio.getApi();
            return api == null ? null : new DesktopRemotelyServerApi(api);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static final class DesktopState {
        private final DesktopStartup startup;
        private InstanceManager instances;
        private Runnable networksChanged;
        private Runnable rpcChanged;
        private DiscordRpcService rpc;
        private Async<Void> rpcWork = Async.completed(null);
        private DesktopControllerUpdates controllerUpdates;
        private volatile boolean closed;

        private DesktopState(DesktopStartup startup) {
            this.startup = startup;
        }

        private void prepare(RemotelyClient client) {
            if (client.getHost() instanceof ReScreenApplicationHost host) host.prepare(client);
            instances = client.getComposition().createInstanceManager();
            if (instances == null) return;
            DesktopNetworkManager network = DesktopNetworkAccess.manager(client);
            if (network != null && client.getComposition().capabilities().has(RemotelyComposition.Capability.INSTANCE_RECONCILIATION)) {
                List<Instance> snapshot = instances.getAllInstances();
                network.recoverCompletedJobs(snapshot).handle((unused, failure) -> {
                    if (failure == null) network.reconcileInstanceBindings(instances.getAllInstances());
                    return null;
                }).join();
                networksChanged = changed(client, () -> network.reconcileInstanceBindings(instances.getAllInstances()));
            }
            if (!client.getComposition().capabilities().has(RemotelyComposition.Capability.DESKTOP_INTEGRATIONS)
                    || !client.getHost().supportsDesktopIntegrations()) return;
            if (client.getComposition().configManager() instanceof RemotelyConfigManager config) {
                rpc = new DiscordRpcService(config, instances);
                rpcChanged = changed(client, rpc::refreshTrackedInstances);
            }
        }

        private Runnable changed(RemotelyClient client, Runnable action) {
            return () -> {
                if (closed) return;
                try {
                    client.getComposition().scheduler().execute(() -> {
                        if (!closed) action.run();
                    });
                } catch (RuntimeException failure) {
                    if (!closed) throw failure;
                }
            };
        }

        private void install(RemotelyClient client) {
            if (closed) throw new IllegalStateException("Desktop Services Are Closed");
            if (networksChanged != null) instances.addChangeListener(networksChanged);
            controllerUpdates = new DesktopControllerUpdates(client.getHost()::execute);
            controllerUpdates.check();
            if (rpc == null) return;
            synchronized (DesktopRemotelyComposition.class) {
                installed = this;
                DiscordRpcBridge.install(rpc);
            }
            instances.addChangeListener(rpcChanged);
            rpc.setManagerActive();
            if (startup != null) {
                rpcWork = startup.background("Starting Discord", () -> {
                    if (!closed) rpc.start();
                    return null;
                });
            } else {
                rpcWork = Async.supplyAsync(() -> {
                    if (!closed) rpc.start();
                    return null;
                });
            }
        }

        private void close(RemotelyClient client) {
            closed = true;
            if (controllerUpdates != null) controllerUpdates.close();
            if (instances != null) {
                if (networksChanged != null) instances.removeChangeListener(networksChanged);
                if (rpcChanged != null) instances.removeChangeListener(rpcChanged);
            }
            synchronized (DesktopRemotelyComposition.class) {
                if (installed == this) {
                    installed = null;
                    DiscordRpcBridge.install(null);
                }
            }
            rpcWork.handle((ignored, failure) -> null).join();
            if (rpc != null) rpc.shutdown();
        }
    }
}
