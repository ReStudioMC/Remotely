package redxax.oxy.remotely;

import redxax.oxy.remotely.agent.runtime.DesktopAgentRuntime;
import redxax.oxy.remotely.agent.ui.DesktopAgentEmbeds;
import redxax.oxy.remotely.config.RemotelyConfigManager;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.DesktopCollaborationDownloads;
import redxax.oxy.remotely.collaboration.DesktopCollaborationRecovery;
import redxax.oxy.remotely.collaboration.NativeCollaborationAccount;
import restudio.rebase.collaboration.CollaborationRecovery;
import restudio.rebase.restudio.ReStudioEnvironment;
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
import restudio.rebase.minecraft.GameVersion;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.platform.jvm.DesktopControllerUpdates;
import restudio.rebase.platform.jvm.JvmClock;
import restudio.rebase.platform.jvm.DesktopReStudioHost;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rebase.restudio.AuthStateListener;
import restudio.rebase.restudio.SessionState;
import restudio.rebase.restudio.community.ReStudioCommunityProvider;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.desktop.StartupTiming;
import restudio.rescreen.debug.Profiler;
import restudio.rescreen.platform.desktop.DesktopStartup;
import restudio.rescreen.platform.desktop.DesktopMemory;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.api.ReStudioApiClient;
import restudio.rebase.ui.screens.editor.completion.CodeCompletionRegistry;
import restudio.rescreen.config.Config;
import restudio.rescreen.config.AppStoragePaths;
import redxax.oxy.remotely.session.TerminalSessionManager;
import redxax.oxy.remotely.settings.server.DesktopServerSettingsRegistry;
import redxax.oxy.remotely.util.DesktopTaskIdentities;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

public final class DesktopRemotelyComposition {
    private static DesktopState installed;

    private DesktopRemotelyComposition() {
    }

    public static synchronized DesktopControllerUpdates controllerUpdates() {
        return installed == null ? null : installed.controllerUpdates;
    }

    public static RemotelyComposition.Builder create(ApplicationHost host) {
        return create(host, null);
    }

    public static RemotelyComposition.Builder create(ApplicationHost host, DesktopStartup startup) {
        return create(host, startup, null);
    }

    static RemotelyComposition.Builder create(ApplicationHost host, DesktopStartup startup, StartupLane lane) {
        DesktopReStudioHost.install();
        StartupTiming.mark("remotely.composition.create.begin");
        DesktopMemory.configure();
        DesktopState desktop = new DesktopState(startup, lane);
        DesktopTaskIdentities.install();
        if (lane == null) CodeCompletionRegistry.installDefaults();
        ReSyncFlowClientFactory flowClientFactory = DesktopReSyncFlowClientFactory.create();
        ReSyncFlowClientFactory.installDesktop(flowClientFactory);
        DesktopReSyncDirectSockets.install();
        DesktopReSyncLocalInstances.install();
        ReSyncStorage.installDesktop(DesktopReSyncStorage::fromKey);
        Path applicationDirectory = DesktopRemotelyPaths.appDir();
        Path flowDirectory = applicationDirectory.resolve("data").resolve("flow");
        OptionCatalogCache.install(DesktopReSyncStorage.fromKey(flowDirectory.resolve("option_catalog_cache.json")), new DesktopReSyncClock(), lane != null);
        JvmTaskScheduler scheduler = new JvmTaskScheduler(Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())));
        RemotelyComposition.Builder builder = RemotelyComposition.builder(host)
                .startupMarker(StartupTiming::mark)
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
                .networkManagerFactory(() -> new DesktopNetworkManager(applicationDirectory, scheduler, lane != null))
                .instanceManagerFactory(() -> Rebase.get().getInstanceManager())
                .nodeRegistryFactory(NodeRegistry::new)
                .serverSettingsRegistryStorage(registry -> {
                    StartupTiming.mark("remotely.settings.storage.begin");
                    DesktopServerSettingsRegistry storage = new DesktopServerSettingsRegistry(registry, AppStoragePaths.config(applicationDirectory).resolve("server-settings"), lane);
                    StartupTiming.mark("remotely.settings.storage.ready");
                    return storage;
                })
                .apiClientFactory(DesktopRemotelyComposition::apiClient)
                .agentServiceFactory(client -> DesktopAgentRuntime.create(client, lane != null))
                .agentPreparationHook(desktop::promoteAgents)
                .agentEmbedsFactory(client -> new DesktopAgentEmbeds(client.getComposition()::createInstanceManager, host.serverScreenHost(client),
                        client::getApiClient, () -> {
                            var agents = client.getComposition().agents(client);
                            return agents == null ? null : agents.targets();
                        }))
                .collaboration(client -> collaboration(client, desktop))
                .preparationHook(desktop::prepare)
                .initializationHook(desktop::install)
                .cleanupHook(desktop::close);
        StartupTiming.mark("remotely.composition.create.ready");
        return builder;
    }

    private static CollaborationComposition collaboration(RemotelyClient client, DesktopState desktop) {
        NativeCollaborationAccount account = new NativeCollaborationAccount();
        if (!(Rebase.get() instanceof RemotelyManager manager)) throw new IllegalStateException("The Controller Product Owner Is Unavailable");
        Async<Void> attached = Async.pending();
        AtomicReference<Async<CollaborationRecovery>> opening = new AtomicReference<>();
        CollaborationComposition result = new CollaborationComposition(new ServerCollaborationClient(new ServerCollaborationClient.Transport() {
            @Override
            public Async<String> request(String method, String path, String body) {
                return ReStudioCommunityProviders.current().collaborationRequest(method, path, body);
            }

            @Override
            public Async<String> requestDrain(String path, String body, String hostProof) {
                return ReStudioCommunityProviders.current().collaborationDrainRequest(path, body, hostProof);
            }
        }), JvmWebSocketTransport.deferred(CollaborationWire.MAX_FRAME_BYTES), Clock.system(), client.getComposition().scheduler(), account, account::subject,
                () -> {
                    if (desktop.startup == null) return attached.thenApply(ignored -> openCollaborationRecovery(account, desktop));
                    Async<CollaborationRecovery> existing = opening.get();
                    if (existing != null && !existing.isDone()) return existing;
                    Async<CollaborationRecovery> recovery = attached.thenApplyAsync(ignored -> openCollaborationRecovery(account, desktop));
                    opening.set(recovery);
                    return recovery;
                }, DesktopCollaborationDownloads::download, desktop.lane == null);
        result.onPreparing(ignored -> desktop.requireCollaborationStartup());
        if (desktop.lane != null) {
            desktop.lane.defer(1, "collaboration", result::retryRecovery);
        }
        result.onClose(() -> {
            Async<CollaborationRecovery> recovery = opening.getAndSet(null);
            if (recovery != null) recovery.cancel();
        });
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
        attached.complete(null);
        return result;
    }

    private static CollaborationRecovery openCollaborationRecovery(NativeCollaborationAccount account, DesktopState desktop) {
        desktop.requireCollaborationStartup();
        Path directory = DesktopRemotelyPaths.appDir().resolve("data").resolve("collaboration-recovery");
        try {
            CollaborationRecovery recovery = new DesktopCollaborationRecovery(directory, account::recoveryAccount);
            desktop.requireCollaborationStartup();
            return recovery;
        } catch (IOException failure) { throw new UncheckedIOException(failure); }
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
            return api == null ? null : new ReStudioServerApi(api, () -> Rebase.get() == null ? List.of() : Rebase.get().getLocalBaseVersions().stream().map(GameVersion::getId).toList());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static final class DesktopState {
        private final DesktopStartup startup;
        private final StartupLane lane;
        private boolean agentPreparing;
        private long retryAgentPreparation;
        private InstanceManager instances;
        private Runnable networksChanged;
        private Runnable rpcChanged;
        private DiscordRpcService rpc;
        private TaskScheduler.ScheduledTask rpcDelay;
        private Async<Void> rpcWork = Async.completed(null);
        private DesktopControllerUpdates controllerUpdates;
        private Runnable controllerObserved;
        private volatile boolean closed;

        private DesktopState(DesktopStartup startup, StartupLane lane) {
            this.startup = startup;
            this.lane = lane;
        }

        private void requireCollaborationStartup() {
            if (closed || startup != null && startup.isStopping()) throw new Async.Cancellation();
        }

        private synchronized void promoteAgents(RemotelyClient client) {
            if (closed || agentPreparing || retryAgentPreparation != 0 && System.nanoTime() - retryAgentPreparation < 0) return;
            agentPreparing = true;
            Thread.ofVirtual().name("Remotely Agent Preparation").start(() -> {
                try {
                    if (!closed) client.getComposition().prepareAgents(client);
                } catch (RuntimeException | LinkageError failure) {
                    if (!closed) ReLog.logger(LogTypes.APPLICATION).component(DesktopRemotelyComposition.class).warn("Regen Preparation Failed", failure);
                } finally {
                    synchronized (this) {
                        agentPreparing = false;
                        retryAgentPreparation = System.nanoTime() + 250_000_000L;
                    }
                }
            });
        }

        private void prepare(RemotelyClient client) {
            long preparing = Profiler.start();
            StartupTiming.mark("remotely.desktop.prepare.begin");
            try {
                if (client.getHost() instanceof ReScreenApplicationHost host) {
                    long hosting = Profiler.start();
                    StartupTiming.mark("remotely.desktop.host-prepare.begin");
                    try { host.prepare(client, lane); }
                    finally {
                        Profiler.end("remotely.desktop.host-prepare", hosting);
                        StartupTiming.mark("remotely.desktop.host-prepare.settled");
                    }
                }
                long loading = Profiler.start();
                StartupTiming.mark("remotely.desktop.instances.begin");
                try { instances = client.getComposition().createInstanceManager(); }
                finally {
                    Profiler.end("remotely.desktop.instances", loading);
                    StartupTiming.mark("remotely.desktop.instances.settled");
                }
                if (instances == null) return;
                if (lane == null) {
                    try { client.getComposition().prepareAgents(client); }
                    catch (RuntimeException failure) {
                        ReLog.logger(LogTypes.APPLICATION).component(DesktopRemotelyComposition.class).warn("Regen Preparation Failed", failure);
                    }
                }
                long networking = Profiler.start();
                StartupTiming.mark("remotely.desktop.network.begin");
                DesktopNetworkManager network;
                try { network = DesktopNetworkAccess.manager(client); }
                finally {
                    Profiler.end("remotely.desktop.network", networking);
                    StartupTiming.mark("remotely.desktop.network.settled");
                }
                if (network != null && client.getComposition().capabilities().has(RemotelyComposition.Capability.INSTANCE_RECONCILIATION)) {
                    if (lane == null) recoverNetworks(network);
                    else {
                        network.reserveSavedRecovery();
                        lane.defer(-1, "saved-networks", () -> recoverNetworks(network));
                    }
                    networksChanged = changed(client, () -> network.reconcileInstanceBindings(instances.getAllInstances()));
                }
                if (!client.getComposition().capabilities().has(RemotelyComposition.Capability.DESKTOP_INTEGRATIONS)
                        || !client.getHost().supportsDesktopIntegrations()) return;
                if (lane == null && client.getComposition().configManager() instanceof RemotelyConfigManager config) {
                    long discord = Profiler.start();
                    StartupTiming.mark("remotely.desktop.discord.begin");
                    try {
                        rpc = new DiscordRpcService(config, instances);
                        rpcChanged = changed(client, rpc::refreshTrackedInstances);
                    } finally {
                        Profiler.end("remotely.desktop.discord", discord);
                        StartupTiming.mark("remotely.desktop.discord.settled");
                    }
                }
            } finally {
                Profiler.end("remotely.desktop.prepare", preparing);
                StartupTiming.mark("remotely.desktop.prepare.settled");
            }
        }

        private void recoverNetworks(DesktopNetworkManager network) {
            if (closed) return;
            long recovering = Profiler.start();
            StartupTiming.mark("remotely.network-recovery.begin");
            try {
                network.recoverCompletedJobs(instances.getAllInstances()).handle((unused, failure) -> {
                    if (!closed && !network.getJobLoadError().isBlank()) {
                        ReLog.logger(LogTypes.NETWORK).source(LogSource.application("Remotely"))
                                .component(DesktopRemotelyComposition.class)
                                .with("reason", network.getJobLoadError())
                                .error("Could not load network jobs");
                    }
                    if (failure != null && !closed) ReLog.logger(LogTypes.APPLICATION).component(DesktopRemotelyComposition.class).warn("Saved Network Recovery Did Not Finish", failure);
                    return failure;
                }).thenCompose(failure -> {
                    if (closed) return Async.completed(failure);
                    return network.recoverReleasedBindings(instances.getAllInstances()).handle((unused, orphanFailure) -> {
                        if (orphanFailure != null && !closed) ReLog.logger(LogTypes.APPLICATION).component(DesktopRemotelyComposition.class).warn("Released Network Binding Recovery Did Not Finish", orphanFailure);
                        return failure == null ? orphanFailure : failure;
                    });
                }).thenAccept(failure -> StartupTiming.mark(failure == null ? "remotely.network-recovery.ready" : "remotely.network-recovery.failed")).join();
            } finally { Profiler.end("remotely.network-recovery", recovering); }
            if (closed) return;
            long reconciling = Profiler.start();
            StartupTiming.mark("remotely.network-bindings.begin");
            try {
                network.reconcileInstanceBindings(instances.getAllInstances()).stream()
                        .filter(issue -> issue.code().equals("binding.identity.ambiguous"))
                        .forEach(issue -> ReLog.logger(LogTypes.NETWORK).component(DesktopRemotelyComposition.class)
                                .with("instanceId", issue.subject()).warn(issue.message()));
            } finally {
                Profiler.end("remotely.network-bindings", reconciling);
                StartupTiming.mark("remotely.network-bindings.settled");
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
            controllerUpdates = new DesktopControllerUpdates(client.getHost()::execute, () -> {
                if (Rebase.get() instanceof RemotelyManager manager) return manager.controller().refresh();
                throw new IllegalStateException("The Local Controller Session Is Unavailable");
            }, () -> {
                if (Rebase.get() instanceof RemotelyManager manager) manager.controller().reviewRecovery();
            });
            if (client.getHost().managesPrimaryScreen() || client.getComposition().application() == RemotelyApplication.MOD) {
                client.observeControllerUpdateShortcut(controllerUpdates::handleCheckShortcut);
            }
            if (Rebase.get() instanceof RemotelyManager manager) {
                controllerUpdates.observeRecovery(manager.controller().projection());
                controllerObserved = manager.observeController(starting -> controllerUpdates.watch(starting, manager::start));
            } else controllerUpdates.check();
            synchronized (DesktopRemotelyComposition.class) {
                installed = this;
                if (rpc != null) DiscordRpcBridge.install(rpc);
            }
            if (rpc == null) {
                if (lane != null && instances != null
                        && client.getComposition().capabilities().has(RemotelyComposition.Capability.DESKTOP_INTEGRATIONS)
                        && client.getHost().supportsDesktopIntegrations()
                        && client.getComposition().configManager() instanceof RemotelyConfigManager config) {
                    rpcDelay = client.getComposition().scheduler().schedule(() -> startDelayedDiscord(client, config), Duration.ofSeconds(12));
                }
                return;
            }
            activateDiscord(rpc);
        }

        private void startDelayedDiscord(RemotelyClient client, RemotelyConfigManager config) {
            if (closed) return;
            DiscordRpcService created;
            synchronized (this) {
                if (closed || rpc != null) return;
                created = new DiscordRpcService(config, instances);
                rpc = created;
                rpcChanged = changed(client, created::refreshTrackedInstances);
            }
            synchronized (DesktopRemotelyComposition.class) {
                if (!closed && installed == this) DiscordRpcBridge.install(created);
            }
            if (!closed) activateDiscord(created);
        }

        private void activateDiscord(DiscordRpcService service) {
            instances.addChangeListener(rpcChanged);
            service.setManagerActive();
            rpcWork = Async.supplyAsync(() -> {
                if (!closed) service.start();
                return null;
            });
            rpcWork.whenComplete((ignored, failure) -> {
                if (failure != null && !closed) ReLog.logger(LogTypes.APPLICATION).component(DesktopRemotelyComposition.class).warn("Discord Is Unavailable. Other Features Continue", failure);
            });
        }

        private void close(RemotelyClient client) {
            closed = true;
            if (rpcDelay != null) rpcDelay.cancel();
            if (lane != null) lane.close();
            if (controllerObserved != null) controllerObserved.run();
            client.observeControllerUpdateShortcut(null);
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
            if (rpc != null) rpc.shutdownAsync().join();
        }
    }
}
