package redxax.oxy.remotely;

import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import restudio.rebase.collaboration.ServerCollaborationRuntime;

import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyViewStateStore;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.network.NetworkManager;
import redxax.oxy.remotely.session.TerminalSessionManager;
import redxax.oxy.remotely.flow.registry.NodeDiscoveryPreferences;
import redxax.oxy.remotely.flow.registry.NodeRegistry;
import redxax.oxy.remotely.ui.server.PanelServerProvider;
import redxax.oxy.remotely.ui.server.RemoteHostConnectionProvider;
import redxax.oxy.remotely.ui.server.ServerManagerScreen;
import redxax.oxy.remotely.ui.server.ServerImportCoordinator;
import redxax.oxy.remotely.ui.server.ServerTerminal;
import redxax.oxy.remotely.ui.server.rewind.RewindEditor;
import restudio.rebase.storage.StorageBreakdownIndex;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.text.FontRegistry;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.command.Keybinding;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncLiveServerSession;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rescreen.util.Notification;

import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class RemotelyClient {

    public static final Keybinding RECOVERY_SHORTCUT = Keybinding.of(ReKey.F9);
    public static volatile RemotelyClient INSTANCE;
    private static long ownerEpoch;
    private volatile Cleared clearedOwner;
    private volatile ApplicationHostRegistry.Cleared clearedHost;
    private final RemotelyComposition composition;
    private final ApplicationHost host;
    private final ServerUiCapabilityProvider serverUiCapabilityProvider;
    private final PanelServerProvider panelServerProvider;
    private final RemoteHostConnectionProvider remoteHostConnectionProvider;
    private String activeHostTab = "local";
    public static String os;
    public static ITextRenderer tr;
    private final List<Object> multiTerminalTabs = BrowserSafeState.list();
    private int activeMultiTerminalTabIndex = 0;
    private TerminalSessionManager sessionManager;
    private volatile FlowManager flowManager;
    private final Object flowLock = new Object();
    private NodeRegistry nodeRegistry;
    private NetworkManager<?, ?> networkManager;
    private RemotelyServerApi apiClient;
    private final Map<String, ClientServerView> restudioServerViews = BrowserSafeState.map();
    private StorageBreakdownIndex storageBreakdownIndex;
    private volatile RewindEditor rewindEditor;
    private final Object rewindLock = new Object();
    private ServerImportCoordinator serverImports;
    private volatile CollaborationComposition collaboration;
    private volatile boolean initialized;
    private enum StartupState { NEW, PREPARING, PREPARED, INSTALLING, READY, FAILED }
    private StartupState startupState = StartupState.NEW;
    private Async<Void> startupWork = Async.completed(null);
    private volatile Prepared prepared;
    private volatile ThemeManager.Prepared appearance;
    private boolean stopping;
    private boolean installed;
    private boolean detached;
    private final Supplier<Screen> primaryScreenSupplier = () -> new ServerManagerScreen(null, this);
    private volatile Predicate<ReKeyEvent> controllerUpdateShortcut;
    private final Predicate<ReKeyEvent> controllerShortcuts = event -> {
        if (INSTANCE != this || !initialized) return false;
        Predicate<ReKeyEvent> update = controllerUpdateShortcut;
        if (update != null && update.test(event) && getComposition().application() == RemotelyApplication.MOD) return true;
        if (!RECOVERY_SHORTCUT.matches(event)) return false;
        if (!event.repeat()) ServerManagerScreen.showControllerRecovery(getHost().serverScreenHost(this));
        return true;
    };
    private boolean resourcesClosed;
    private record Prepared(RemotelyConfigStore config, String platform, ThemeManager.Prepared appearance, NodeRegistry nodes) { }
    private boolean closeRunning;
    private Async<Void> closeAttempt;
    private volatile String closeStage = "Active";
    private final Set<String> closedResources = new HashSet<>();

    public StorageBreakdownIndex storageBreakdownIndex() {
        return storageBreakdownIndex;
    }

    void observeControllerUpdateShortcut(Predicate<ReKeyEvent> observer) { controllerUpdateShortcut = observer; }

    public synchronized ServerImportCoordinator serverImports() {
        if (stopping || resourcesClosed) throw new IllegalStateException("Remotely Is Closing");
        if (serverImports == null) serverImports = new ServerImportCoordinator(this);
        return serverImports;
    }

    public RemotelyClient(RemotelyComposition composition) {
        this.composition = Objects.requireNonNull(composition, "composition");
        this.host = composition.host();
        this.serverUiCapabilityProvider = Objects.requireNonNull(composition.serverUiCapabilityProvider(), "serverUiCapabilityProvider");
        this.panelServerProvider = Objects.requireNonNull(composition.panelServerProvider(), "panelServerProvider");
        this.remoteHostConnectionProvider = Objects.requireNonNull(composition.remoteHostConnectionProvider(), "remoteHostConnectionProvider");
    }

    public void initialize() {
        try {
            prepare();
            install();
        } catch (RuntimeException | Error failure) {
            closeCollaboration();
            throw failure;
        }
    }

    public void prepare() {
        Async<Void> work;
        synchronized (this) {
            ensureRunning();
            if (startupState == StartupState.PREPARED || startupState == StartupState.READY) return;
            if (startupState != StartupState.NEW) throw new IllegalStateException("Client Preparation Is Unavailable");
            startupState = StartupState.PREPARING;
            work = Async.pending();
            startupWork = work;
        }
        try {
            composition.markStartup("remotely.client.composition.begin");
            composition.prepare();
            composition.markStartup("remotely.client.composition.ready");
            sessionManager = composition.createTerminalSessionManager();
            composition.markStartup("remotely.client.storage-breakdown.begin");
            storageBreakdownIndex = new StorageBreakdownIndex(composition.storageBreakdownStore(), composition.storageBreakdownMaxChars());
            composition.markStartup("remotely.client.storage-breakdown.ready");
            RemotelyConfigStore config = composition.configManager();
            composition.markStartup("remotely.client.theme.begin");
            appearance = ThemeManager.prepare(composition.applicationDirectory(), config);
            composition.markStartup("remotely.client.theme.ready");
            composition.markStartup("remotely.client.collaboration.begin");
            collaboration = composition.createCollaboration(this);
            if (collaboration != null && config != null) collaboration.setDirectConnections(config.getCollaborationDirectConnections());
            composition.markStartup("remotely.client.collaboration.ready");
            composition.markStartup("remotely.client.network.begin");
            networkManager = composition.createNetworkManager();
            composition.markStartup("remotely.client.network.ready");
            if (networkManager != null) {
                if (!networkManager.getLoadError().isBlank()) {
                    ReLog.logger(LogTypes.NETWORK).source(LogSource.application("Remotely")).component(RemotelyClient.class).with("reason", networkManager.getLoadError()).error("Could not load networks");
                }
                if (!networkManager.getJobLoadError().isBlank()) {
                    ReLog.logger(LogTypes.NETWORK).source(LogSource.application("Remotely")).component(RemotelyClient.class).with("reason", networkManager.getJobLoadError()).error("Could not load network jobs");
                }
            }
            if (composition.capabilities().has(RemotelyComposition.Capability.LOCAL_STORAGE)) {
                composition.markStartup("remotely.client.snippets.begin");
                loadSnippets();
                composition.markStartup("remotely.client.snippets.ready");
            }
            String platform = composition.platformName();
            if (platform == null || platform.isBlank()) platform = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            composition.markStartup("remotely.client.api.begin");
            apiClient = composition.apiClient();
            if (apiClient == null && composition.capabilities().has(RemotelyComposition.Capability.REFLECTIVE_API_LOOKUP)) {
                apiClient = composition.createApiClient();
            }
            composition.markStartup("remotely.client.api.ready");
            composition.markStartup("remotely.client.platform.begin");
            composition.preparePlatform(this);
            composition.markStartup("remotely.client.platform.ready");
            synchronized (this) {
                ensureRunning();
                prepared = new Prepared(config, platform, appearance, null);
                startupState = StartupState.PREPARED;
            }
        } catch (RuntimeException | Error failure) {
            synchronized (this) { startupState = StartupState.FAILED; }
            throw failure;
        } finally {
            work.complete(null);
        }
    }

    public void install() {
        Prepared ready;
        Async<Void> work;
        synchronized (this) {
            ensureRunning();
            if (startupState == StartupState.READY) return;
            if (startupState != StartupState.PREPARED) throw new IllegalStateException("Client Is Not Prepared");
            ready = prepared;
            startupState = StartupState.INSTALLING;
            work = Async.pending();
            startupWork = work;
        }
        try {
            Config.applicationDir = composition.applicationDirectory();
            Config.configManager = ready.config();
            installed = true;
            composition.install();
            ApplicationHostRegistry.install(host);
            installCurrent(this);
            if (!ThemeManager.install(ready.appearance())) throw new IllegalStateException("Startup Appearance Changed");
            if (ready.config() != null) {
                Config.setConfigManagerWithoutThemeReload(ready.config());
                NodeDiscoveryPreferences.configure(ready.config());
            }
            host.ensureTextRenderer();
            os = ready.platform();
            FontRegistry.MONO_FONT = host.getFontIdentifier("remotely", "mono");
            if (flowManager != null) flowManager.install();
            else if (ready.nodes() != null) ready.nodes().install();
            Screen rootScreen = composition.createRootScreen(this);
            if (composition.capabilities().has(RemotelyComposition.Capability.PRIMARY_SCREEN)) {
                ScreenManager screens = ScreenManager.getInstance();
                if (Config.desktopMode && host.managesPrimaryScreen()) {
                    Screen primary = rootScreen == null ? primaryScreenSupplier.get() : rootScreen;
                    screens.setDesktopSuperScreen(primary);
                }
                screens.setDesktopSuperScreenSupplier(primaryScreenSupplier);
                screens.setKeyShortcutHandler(controllerShortcuts);
            }
            if (rootScreen != null) host.setScreen(rootScreen);
            composition.initializePlatform(this);
            synchronized (this) {
                ensureRunning();
                initialized = true;
                startupState = StartupState.READY;
            }
            ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely")).component(RemotelyClient.class).info("Client initialized");
        } catch (RuntimeException | Error failure) {
            if (rewindEditor != null) {
                try { rewindEditor.close(); }
                catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
                rewindEditor = null;
            }
            synchronized (this) { startupState = StartupState.FAILED; }
            throw failure;
        } finally {
            work.complete(null);
        }
    }

    public static synchronized void installCurrent(RemotelyClient client) {
        INSTANCE = client;
        ownerEpoch++;
    }

    public static synchronized Cleared clearIfCurrent(RemotelyClient owner) {
        if (owner == null || INSTANCE != owner) return null;
        installCurrent(null);
        return new Cleared(ownerEpoch);
    }

    public Cleared clearedOwner() {
        return clearedOwner;
    }

    public ApplicationHostRegistry.Cleared clearedHost() {
        return clearedHost;
    }

    public static final class Cleared {
        private final long epoch;
        private boolean consumed;

        private Cleared(long epoch) {
            this.epoch = epoch;
        }

        public boolean restore(RemotelyClient previous) {
            synchronized (RemotelyClient.class) {
                if (consumed) return false;
                consumed = true;
                if (ownerEpoch != epoch || INSTANCE != null) return false;
                installCurrent(previous);
                return true;
            }
        }
    }

    public boolean isInitialized() {
        return initialized;
    }

    boolean wasInstalled() {
        return installed;
    }

    private void ensureRunning() {
        if (stopping || resourcesClosed) throw new IllegalStateException("Client Is Closing Or Closed");
    }

    private boolean supportsDesktopIntegrations() {
        return composition.capabilities().has(RemotelyComposition.Capability.DESKTOP_INTEGRATIONS) && host.supportsDesktopIntegrations();
    }

    public void openMultiTerminal(Object parent) {
        if (supportsDesktopIntegrations()) {
            host.setLocalTerminalActivity();
        }
        host.openTerminal(parent, null, this);
    }

    public void openInstanceInTerminal(Object parent, Object instance) {
        if (CollaborationComposition.isGuest(instance)) {
            if (collaboration != null) collaboration.open(parent instanceof Screen screen ? screen : null, instance, this);
            return;
        }
        if (supportsDesktopIntegrations()) {
            host.setServerActivity(instance, "Terminal");
        }
        if (composition.environment() == RemotelyComposition.Environment.BROWSER) {
            host.openTerminal(parent, instance, this);
            return;
        }
        boolean found = multiTerminalTabs.stream().anyMatch(tab -> sameInstanceTab(tab, instance));
        if (!found) {
            multiTerminalTabs.add(instance);
        }

        for (int i = 0; i < multiTerminalTabs.size(); i++) {
            if (sameInstanceTab(multiTerminalTabs.get(i), instance)) {
                activeMultiTerminalTabIndex = i;
                break;
            }
        }

        host.openTerminal(parent, instance, this);
    }

    private boolean sameInstanceTab(Object tab, Object instance) {
        return Objects.equals(tab, instance);
    }

    public void openServerManager(Object parent) {
        if (supportsDesktopIntegrations()) {
            host.setManagerActivity();
        }
        if (composition.environment() == RemotelyComposition.Environment.DESKTOP && Config.desktopMode) {
            ScreenManager screens = ScreenManager.getInstance();
            Screen desktopSuper = screens.getDesktopSuperScreen();
            if (INSTANCE == this && desktopSuper instanceof ServerManagerScreen existing) {
                host.setScreen(existing);
                return;
            }
            host.setScreen(primaryScreenSupplier.get());
            return;
        }
        host.setScreen(new ServerManagerScreen(parent, this));
    }

    public void openFileExplorer(Object parent, Object path) {
        host.openFileExplorer(parent, path, this);
    }

    public void openInstanceFiles(Object parent, Object instance) {
        if (CollaborationComposition.isGuest(instance)) {
            if (collaboration != null) collaboration.openFiles(parent instanceof Screen screen ? screen : null, instance, host);
            return;
        }
        host.openInstanceFiles(parent, instance, this);
    }

    public void openServerTwin(Object parent, Object instance) {
        host.openServerTwin(parent, instance, this);
    }

    public CollaborationComposition collaboration() {
        return collaboration;
    }

    public ServerCollaborationRuntime collaborationRuntime() {
        return collaboration == null ? null : collaboration.runtime();
    }

    public void closeCollaboration() {
        CollaborationComposition current = collaboration;
        if (current == null) return;
        current.drainedClose().whenComplete((ignored, failure) -> {
            if (failure != null) notifyCloseFailure(failure, this::closeCollaboration);
            else synchronized (this) { if (collaboration == current) collaboration = null; }
        });
    }

    public void shutdownAllTerminals() {
        drainedClose().whenComplete((ignored, failure) -> {
            if (failure != null) notifyCloseFailure(failure, this::shutdownAllTerminals);
        });
    }

    public Async<Void> drainedClose() {
        return drainedClose(Async.completed(null));
    }

    public Async<Void> drainedClose(Async<Void> services) {
        Objects.requireNonNull(services);
        Async<Void> attempt;
        Async<Void> work;
        synchronized (this) {
            if (resourcesClosed) return Async.completed(null);
            if (closeRunning) return observeClose(closeAttempt);
            attempt = Async.pending();
            closeAttempt = attempt;
            closeRunning = true;
            stopping = true;
            closeStage = "Startup Settlement";
            prepared = null;
            work = startupWork;
        }
        invalidateAppearance();
        work.whenComplete((ignored, failure) -> {
            invalidateAppearance();
            drainCollaboration(attempt, services);
        });
        return observeClose(attempt);
    }

    static Async<Void> observeClose(Async<Void> operation) {
        Async<Void> result = Async.pending();
        operation.whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return result;
    }

    public String closeStage() { return closeStage; }

    private void invalidateAppearance() {
        ThemeManager.Prepared current = appearance;
        if (current != null) ThemeManager.invalidatePrepared(current);
    }

    private void drainCollaboration(Async<Void> attempt, Async<Void> services) {
        CollaborationComposition current = collaboration;
        Async<Void> drain;
        try {
            closeStage = "Collaboration Settlement";
            FlowManager activeFlow = flowManager;
            drain = (current == null ? Async.<Void>completed(null) : current.drainedClose())
                .thenCompose(ignored -> {
                    closeStage = "ReSync Settlement";
                    return activeFlow == null ? Async.completed(null) : activeFlow.drainedShutdown();
                }).thenCompose(ignored -> {
                    closeStage = "Service Settlement";
                    return services;
                });
        } catch (Throwable failure) {
            failClose(attempt, failure);
            return;
        }
        drain.whenComplete((ignored, failure) -> {
            if (failure != null) {
                failClose(attempt, failure);
                return;
            }
            Runnable detach = () -> {
                try {
                    closeStage = "UI Detachment";
                    detachUi();
                    Runnable release = () -> {
                        try {
                            closeStage = "Resource Release";
                            closeResources();
                            synchronized (this) {
                                resourcesClosed = true;
                                closeRunning = false;
                                if (collaboration == current) collaboration = null;
                            }
                            closeStage = "Complete";
                            attempt.complete(null);
                        } catch (Throwable error) {
                            failClose(attempt, error);
                        }
                    };
                    Async.supplyAsync(() -> {
                        release.run();
                        return null;
                    }).whenComplete((unused, error) -> {
                        if (error != null) failClose(attempt, error);
                    });
                } catch (Throwable error) {
                    failClose(attempt, error);
                }
            };
            try {
                closeStage = "UI Dispatch";
                host.execute(detach);
            } catch (Throwable error) {
                failClose(attempt, error);
            }
        });
    }

    private void failClose(Async<Void> attempt, Throwable failure) {
        synchronized (this) { closeRunning = false; }
        attempt.fail(failure);
    }

    private void detachUi() {
        if (detached) return;
        host.detachClient(this);
        if (installed) {
            ScreenManager screens = ScreenManager.getInstance();
            screens.clearDesktopSuperScreenSupplier(primaryScreenSupplier);
            screens.clearKeyShortcutHandler(controllerShortcuts);
            synchronized (RemotelyClient.class) {
                if (clearedOwner == null) {
                    clearedOwner = clearIfCurrent(this);
                    if (clearedOwner != null) clearedHost = ApplicationHostRegistry.clearIfCurrent(host);
                }
            }
        }
        initialized = false;
        detached = true;
    }

    void notifyCloseFailure(Throwable failure, Runnable retry) {
        ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely")).component(RemotelyClient.class)
                .operation("Close Client").error("Could Not Close Client Resources", failure);
        host.execute(() -> new Notification.Builder().message("Could Not Close Remotely")
                .description("Client Cleanup Is Incomplete. Retry Close")
                .type(Notification.Type.WARN).cause(failure).action("Retry Close", retry).build());
    }

    private void closeResources() {
        Throwable failure = closeResource(null, "Rewind", () -> {
            if (rewindEditor != null) {
                rewindEditor.close();
                rewindEditor = null;
            }
        });
        failure = closeResource(failure, "Server Imports", () -> { if (serverImports != null) serverImports.close(); });
        failure = closeResource(failure, "Platform", () -> composition.cleanupPlatform(this));
        failure = closeResource(failure, "Agents", composition::closeAgents);
        failure = closeResource(failure, "Server Terminals", () -> { if (installed) ServerTerminal.shutdownAll(); });
        failure = closeResource(failure, "Desktop Integrations", () -> {
            if (composition.capabilities().has(RemotelyComposition.Capability.DESKTOP_INTEGRATIONS)) host.shutdownDesktopIntegrations();
        });
        failure = closeResource(failure, "ReSync", () -> {
            FlowManager activeFlow = flowManager;
            if (activeFlow != null) activeFlow.shutdown();
        });
        failure = closeResource(failure, "Nodes", () -> { if (nodeRegistry != null) nodeRegistry.uninstall(); });
        failure = closeResource(failure, "Networks", () -> { if (networkManager != null) networkManager.close(); });
        failure = closeResource(failure, "Terminal Sessions", () -> {
            if (composition.capabilities().has(RemotelyComposition.Capability.PRIMARY_SCREEN)
                    || composition.capabilities().has(RemotelyComposition.Capability.LOCAL_PROCESSES)) {
                if (sessionManager != null) sessionManager.shutdownAll();
            }
        });
        failure = closeResource(failure, "Local Terminals", () -> {
            if (installed && composition.capabilities().has(RemotelyComposition.Capability.LOCAL_PROCESSES)) host.shutdownLocalTerminals();
        });
        failure = closeResource(failure, "Snippets", () -> {
            if (composition.capabilities().has(RemotelyComposition.Capability.LOCAL_STORAGE)) saveSnippets();
        });
        if (failure != null) throw new IllegalStateException("Could Not Close Client Resources", failure);
        failure = closeResource(null, "Composition", composition::closeResources);
        if (failure != null) throw new IllegalStateException("Could Not Close Client Composition", failure);
        invalidateAppearance();
        appearance = null;
    }

    private Throwable closeResource(Throwable failure, String name, Runnable action) {
        if (closedResources.contains(name)) return failure;
        try {
            action.run();
            closedResources.add(name);
        } catch (Throwable error) {
            IllegalStateException detail = new IllegalStateException("Could Not Close " + name, error);
            if (failure == null) return detail;
            failure.addSuppressed(detail);
        }
        return failure;
    }

    public void saveHostTab(String key) {
        activeHostTab = key;
    }

    public String getSavedHostTab() {
        return activeHostTab;
    }

    public RemotelyViewStateStore.State getBrowserViewState() {
        if (composition.environment() != RemotelyComposition.Environment.BROWSER
                || !(composition.configManager() instanceof RemotelyViewStateStore store)) {
            return RemotelyViewStateStore.State.empty();
        }
        RemotelyViewStateStore.State state = store.getViewState();
        return state == null ? RemotelyViewStateStore.State.empty() : state;
    }

    public void saveBrowserHostKey(String hostKey) {
        if (composition.environment() != RemotelyComposition.Environment.BROWSER
                || !(composition.configManager() instanceof RemotelyViewStateStore store)) {
            return;
        }
        RemotelyViewStateStore.State current = getBrowserViewState();
        store.setViewState(new RemotelyViewStateStore.State(hostKey, current.serverId(), current.tabId(), current.viewId(),
                current.terminalTabs(), current.terminalTabIndex()));
    }

    public void saveBrowserDetailState(String serverId, String tabId, String viewId) {
        if (composition.environment() != RemotelyComposition.Environment.BROWSER
                || !(composition.configManager() instanceof RemotelyViewStateStore store)) {
            return;
        }
        RemotelyViewStateStore.State current = getBrowserViewState();
        store.setViewState(new RemotelyViewStateStore.State(current.hostKey(), serverId, tabId, viewId,
                current.terminalTabs(), current.terminalTabIndex()));
    }

    public void clearBrowserDetailState() {
        if (composition.environment() != RemotelyComposition.Environment.BROWSER
                || !(composition.configManager() instanceof RemotelyViewStateStore store)) {
            return;
        }
        RemotelyViewStateStore.State current = getBrowserViewState();
        store.setViewState(new RemotelyViewStateStore.State(current.hostKey(), "", "", "",
                current.terminalTabs(), current.terminalTabIndex()));
    }

    public void saveBrowserTerminalState(List<RemotelyViewStateStore.TerminalTab> tabs, int activeIndex) {
        if (composition.environment() != RemotelyComposition.Environment.BROWSER
                || !(composition.configManager() instanceof RemotelyViewStateStore store)) {
            return;
        }
        RemotelyViewStateStore.State current = getBrowserViewState();
        store.setViewState(new RemotelyViewStateStore.State(current.hostKey(), current.serverId(), current.tabId(), current.viewId(),
                tabs, activeIndex));
    }

    public void saveSnippets() {}
    public void loadSnippets() {}

    public boolean openExternal() {
        if (!composition.capabilities().has(RemotelyComposition.Capability.LOCAL_PROCESSES)) {
            return host.openExternal();
        }
        return host.openExternal();
    }

    public List<Object> getMultiTerminalTabs() {
        return multiTerminalTabs;
    }

    public int getActiveMultiTerminalTabIndex() {
        return activeMultiTerminalTabIndex;
    }

    public void setActiveMultiTerminalTabIndex(int activeMultiTerminalTabIndex) {
        this.activeMultiTerminalTabIndex = activeMultiTerminalTabIndex;
    }

    public ApplicationHost getHost() {
        return host;
    }

    public RemotelyComposition getComposition() {
        return composition;
    }

    public ServerUiCapabilityProvider getServerUiCapabilityProvider() {
        return serverUiCapabilityProvider;
    }

    public PanelServerProvider getPanelServerProvider() {
        return panelServerProvider;
    }

    public RemoteHostConnectionProvider getRemoteHostConnectionProvider() {
        return remoteHostConnectionProvider;
    }

    public TerminalSessionManager getSessionManager() {
        return sessionManager;
    }

    public void ensureRewindEditor() {
        if (rewindEditor != null || stopping || resourcesClosed) return;
        synchronized (rewindLock) {
            if (rewindEditor != null || stopping || resourcesClosed) return;
            rewindEditor = new RewindEditor(this);
        }
    }

    public FlowManager getFlowManager() {
        FlowManager current = flowManager;
        if (current != null) return current;
        synchronized (flowLock) {
            if (flowManager != null) return flowManager;
            if (stopping || resourcesClosed) return null;
            RemotelyServerApi api = apiClient;
            if (api == null) {
                api = composition.apiClient();
                if (api == null && composition.capabilities().has(RemotelyComposition.Capability.REFLECTIVE_API_LOOKUP)) {
                    api = composition.createApiClient();
                }
                apiClient = api;
            }
            FlowManager created = composition.createFlowManager(this, api);
            if (created != null && installed) created.install();
            flowManager = created;
            return created;
        }
    }

    public RemotelyServerApi getApiClient() {
        return apiClient;
    }

    @SuppressWarnings("unchecked")
    public <T, R> NetworkManager<T, R> getNetworkManager() {
        return (NetworkManager<T, R>) networkManager;
    }

    @SuppressWarnings("unchecked")
    public <T, R> NetworkManager<T, R> getNetworkManager(Class<T> instanceType, Class<R> reservationType) {
        return (NetworkManager<T, R>) networkManager;
    }

    @SuppressWarnings("unchecked")
    public <T> NetworkManager<T, Object> getNetworkManager(Class<T> instanceType) {
        return (NetworkManager<T, Object>) networkManager;
    }

    @SuppressWarnings("unchecked")
    public <T extends NetworkManager<?, ?>> T getNetworkManagerAs(Class<T> managerType) {
        return (T) networkManager;
    }

    public void openReSyncStudio(Object parent, Object instance) {
        openReSyncStudio(parent, instance, null);
    }

    public void openReSyncStudio(Object parent, Object instance, ClientServerView serverView) {
        host.openReSyncStudio(parent, instance, serverView, this);
    }

    public void cacheReStudioServerViews(Map<String, ClientServerView> views) {
        restudioServerViews.clear();
        restudioServerViews.putAll(views);
    }

    public void openLiveReSyncStudio(ReSyncLiveServerSession session) {
        FlowManager activeFlow = getFlowManager();
        if (activeFlow == null) {
            new Notification.Builder().message("ReSync Studio Not Available").type(Notification.Type.WARN).build();
            return;
        }
        if (supportsDesktopIntegrations()) {
            host.setStudioActivity(null, session != null ? session.displayName() : "", "Live Studio");
        }
        activeFlow.openLiveReSyncStudio(session);
    }

}
