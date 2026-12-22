package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.agent.ui.AgentSidePanel;
import redxax.oxy.remotely.agent.ui.AgentFocus;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.config.RemotelyViewStateStore;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.session.TerminalSession;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewId;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewLease;
import redxax.oxy.remotely.servers.ReProxyManager;
import redxax.oxy.remotely.servers.ReProxyTarget;
import redxax.oxy.remotely.ui.settings.controllers.ControllerProxySettings;
import redxax.oxy.remotely.ui.settings.controllers.ReProxyAddresses;
import redxax.oxy.remotely.ui.settings.controllers.ReProxyPicker;
import redxax.oxy.remotely.ui.server.containers.PlayersContainer;
import redxax.oxy.remotely.ui.widgets.InstanceResourceWidget;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.collaboration.CollaborationChannel;
import restudio.rebase.collaboration.CollaborationService.Identity;
import restudio.rebase.collaboration.CollaborationService.Presence;
import restudio.rebase.content.ContentModels.PackDraft;
import restudio.rebase.content.app.PackInstalls;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rebase.controller.ControllerNativeRecovery;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.resource.ResourcePoolModels;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.ui.screens.resources.PackDownloadsWidget;
import restudio.rebase.ui.screens.resources.ResourceContainer;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.ui.widgets.LifecycleButtonWidget;
import restudio.rebase.ui.widgets.CollaborationBadge;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rebase.ui.widgets.ViewSwitcherWidget;
import restudio.rescreen.debug.IDebugInfoProvider;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReDropEvent;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenRoute;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.desktop.DesktopWindowBehaviorProvider;
import restudio.rescreen.ui.rescreen.*;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.IconMessage;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.resync.permissions.LuckPermsManagementContract;
import restudio.rescreen.util.UiTasks;

import java.util.*;
import java.time.Duration;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static restudio.rescreen.config.Config.desktopMode;

public class ServerDetailsScreen extends ReScreen implements IDebugInfoProvider, DesktopWindowBehaviorProvider, ServerDevelopmentHost {
    private static final Identifier REPROXY_CONNECT = Identifier.icon("reverse.png");

    private final RemotelyClient remotelyClient;
    private ServerScreenHost cachedServerHost;
    private final Object parent;
    private PackInstalls<?> packInstalls;
    private PackDraft pendingPack;
    private String packWindowId;
    private PackInstalls.Details<?> packDetails;
    private ServerTerminal packTerminal;
    private PackDownloadsWidget packDownloads;
    private IconButton resumePackButton;
    private IconButton discardPackButton;
    private String lastPackText;
    private Object initialInstanceToOpen;
    private String collaborationInitialView = "";
    private Object collaborationInitialTarget;
    private BooleanSupplier collaborationInitialCurrent = () -> true;
    private Async<Void> collaborationInitialOpened;
    private final RemotelyViewStateStore.State browserRestoreState;
    private Object instance;
    private final Map<TabsManager.Tab, TabContext> tabContexts = new HashMap<>();
    private ViewSwitcherWidget viewSwitcher;
    private BiFunction<Object, String, List<Presence>> collaborationLookup;
    private Function<Identity, Identifier> collaborationAvatars;
    private Consumer<Presence> collaborationFollow;
    private boolean initializing;
    private boolean presentationDirty;
    private boolean importBlocked;
    private Map<String, Integer> pendingViewIndices = Map.of();
    private List<DevelopmentRestoreState> pendingDevelopment = List.of();
    private int pendingActiveTab = -1;
    private Consumer<ServerScreenHost.ServerState> stateListener = this::onStateChanged;
    private long stateGeneration;
    private final Runnable terminalSourcesChanged = () -> screenHost().application().execute(() -> {
        if (this.closed) return;
        closeProxyObservation();
        refreshTerminalViews(true);
        for (TabContext context : tabContexts.values()) refreshServerView(context);
        TabContext active = getActiveContext();
        if (active != null && !active.views.isEmpty()) onViewChanged(active, active.views.get(Math.clamp(active.selectedViewIndex, 0, active.views.size() - 1)));
    });
    private final Runnable networkChanged = () -> screenHost().application().execute(() -> {
        if (!this.closed) invalidateNetworkMemberships();
    });
    private boolean openDevelopmentOnStart;
    private boolean clearBrowserDetailStateOnRemove;
    private LifecycleButtonWidget startIconButton;
    private IconButton reProxyStartButton;
    private IconButton reProxyStartProgress;
    private IconButton reProxyStopProgress;
    private TabContext proxyContext;
    private AutoCloseable proxyObservation;
    private long proxyBinding;
    private boolean proxySuspended;
    private ToggleWidget developmentModeToggle;
    private boolean applyingDevelopmentMode;
    private PopupWidget serverHealthPopup;
    private ServerRecovery serverRecovery;
    private TabContext serverHealthPopupContext;
    private Object sidecarInstance;
    private ServerDevelopmentPanel developmentPanel;

    private final Map<TabContext, TerminalSession> contextInfos = new HashMap<>();
    private final Map<String, ViewId> viewIds = new HashMap<>();
    private final Map<ViewId, ViewLease> viewLeases = new HashMap<>();
    private final Map<ViewId, Async<TerminalReady>> terminalAdmissions = new HashMap<>();
    private Async<Void> terminalRecovery;
    private final Map<TargetStamp, ServerView> serverViews = new HashMap<>();
    private final Set<ViewId> readyAdmissions = new HashSet<>();
    private final Map<ViewId, TerminalPlaceholder> terminalMessages = new HashMap<>();
    private final Map<ViewId, Long> terminalTargetGenerations = new HashMap<>();
    private long terminalViewGeneration;
    private record ServerView(Object target, TargetStamp stamp, ServerModels.ClientServerView server,
                              ServerScreenHost.ServerState state, ServerUiCapabilityProvider capabilities) { }
    private record TerminalReady(TerminalObservation.Admission admission, ServerView view) { }
    private record RestoredTab(NewTerminalTargetProvider.Tab tab, TerminalReady ready) { }
    private final Map<TabContext, ViewId> contextViewIds = new IdentityHashMap<>();
    private final Map<TabContext, ReScreen> lifecyclePopupHosts = new IdentityHashMap<>();
    private final Map<TabContext, BooleanSupplier> lifecycleGuards = new IdentityHashMap<>();
    private final Map<TabContext, Runnable> pendingLifecycle = new IdentityHashMap<>();
    private final Map<TabContext, ServerHealthPrompt> lifecycleHealthPrompts = new LinkedHashMap<>();
    private final Map<String, Async<Object>> lifecycleTargetRequests = new HashMap<>();
    private boolean backgroundLifecycleOwner;
    private final Map<TabContext, DevelopmentTabState> developmentTabs = new IdentityHashMap<>();
    private TaskScheduler.ScheduledTask statusScheduler;
    private Object statusSchedulerOwner;
    private final Runnable statusPresentation = this::updateStatusScheduler;
    private ResourcePoolController resourcePoolController;
    private IconButton resourcePoolButton;
    private ResourcePoolModels.Allocation activePoolAllocation;
    private ResourcePoolModels.Progress activePoolProgress;
    private SearchMode headerSearchMode;
    private SearchMode resourcesSearchMode;
    private SearchMode playersSearchMode;
    private final Set<String> localControllerFailureNotices = new HashSet<>();
    private final Set<String> sharedMetricsOutcomes = new HashSet<>();
    private final Map<String, Long> serverHealthChecksInFlight = new HashMap<>();
    private final HealthRepairRequestGate serverHealthRepairRequests = new HealthRepairRequestGate();
    private final Runnable serverHealthAuthStateListener = this::onServerHealthAuthStateChanged;
    private long serverHealthRequestSequence;
    private volatile long serverHealthAccountGeneration;
    private boolean serverHealthAuthStateListenerRegistered;
    private final Map<String, Consumer<ServerScreenHost.ServerState>> restartListeners = new HashMap<>();
    private final Map<String, Async<Void>> restartRequests = new HashMap<>();
    private ItemSelectorWidget terminalTargetSelector;
    private final Map<String, ProxyChange> proxyChanges = new HashMap<>();
    private Async<List<ServerScreenHost.HostView>> terminalHostsRequest;
    private Async<List<ServerModels.ClientServerView>> terminalServersRequest;
    private long terminalSelectorGeneration;
    private Async<Object> newTerminalTargetRequest;
    private Async<NewTerminalTargetProvider.State> terminalRestoreRequest;
    private Async<List<RestoredTab>> terminalFilterRequest;
    private long newTerminalTargetGeneration;
    private volatile boolean closed;
    private AgentSidePanel assistantPanel;
    private Object agentIconTarget;
    private Object agentIconSource;
    private static final long KILL_CONFIRM_MS = 5_000;
    private String killConfirmInstanceId;
    private String killingInstanceId;
    private long killConfirmUntilMs;
    private static final int TERMINAL_SCROLLBAR_WIDTH = 2;
    private final ScrollbarController terminalScrollbarController = new ScrollbarController();
    private TerminalWidget scrollbarTerminal;

    enum ServerHealthRepair {
        NONE,
        EULA,
        SERVER_JAR,
        FORGE_SETUP,
        JAVA_RUNTIME,
        START_SCRIPT
    }

    record HealthRepairKey(String serverKey, String accountKey) {
    }

    record HealthRepairRequest(long requestGeneration, long lifecycleGeneration, long accountGeneration,
                               HealthRepairKey key, Object context, Object popup) {
    }

    static final class HealthRepairRequestGate {
        private final Map<HealthRepairKey, HealthRepairRequest> activeRequests = new HashMap<>();
        private long requestGeneration;
        private long lifecycleGeneration;

        HealthRepairRequest tryStart(String serverKey, String accountKey, long accountGeneration, Object context, Object popup) {
            HealthRepairKey key = new HealthRepairKey(serverKey, accountKey);
            if (activeRequests.containsKey(key)) return null;
            HealthRepairRequest request = new HealthRepairRequest(++requestGeneration, lifecycleGeneration,
                    accountGeneration, key, context, popup);
            activeRequests.put(key, request);
            return request;
        }

        boolean current(HealthRepairRequest request, String accountKey, long accountGeneration,
                        Object context, Object popup) {
            return request != null && request.lifecycleGeneration() == lifecycleGeneration
                    && request.accountGeneration() == accountGeneration && request.key().accountKey().equals(accountKey)
                    && request.context() == context && request.popup() == popup
                    && activeRequests.get(request.key()) == request;
        }

        void finish(HealthRepairRequest request) {
            if (request != null && request.lifecycleGeneration() == lifecycleGeneration) {
                activeRequests.remove(request.key(), request);
            }
        }

        void invalidateServer(String serverKey) {
            activeRequests.entrySet().removeIf(entry -> entry.getKey().serverKey().equals(serverKey));
        }

        void invalidatePopup(Object popup) {
            activeRequests.entrySet().removeIf(entry -> entry.getValue().popup() == popup);
        }

        void invalidate() {
            lifecycleGeneration++;
            activeRequests.clear();
        }
    }

    record MetricsRequest(long requestGeneration, long lifecycleGeneration) {
    }

    static final class MetricsRequestGate {
        private long requestGeneration;
        private long lifecycleGeneration;
        private long lastRequestAtMs;
        private MetricsRequest activeRequest;
        private ServerScreenHost.ServerState lifecycleState = ServerScreenHost.ServerState.UNKNOWN;

        MetricsRequest tryStart(long nowMs) {
            return tryStart(nowMs, 1_000);
        }

        MetricsRequest tryStart(long nowMs, long intervalMs) {
            if (activeRequest != null && nowMs - lastRequestAtMs <= 5_000) return null;
            if (nowMs - lastRequestAtMs < intervalMs) return null;
            lastRequestAtMs = nowMs;
            activeRequest = new MetricsRequest(++requestGeneration, lifecycleGeneration);
            return activeRequest;
        }

        boolean current(MetricsRequest request) {
            return request != null && request.equals(activeRequest) && request.lifecycleGeneration() == lifecycleGeneration;
        }

        void finish(MetricsRequest request) {
            if (current(request)) activeRequest = null;
        }

        void transition(ServerScreenHost.ServerState state) {
            ServerScreenHost.ServerState resolved = state == null ? ServerScreenHost.ServerState.UNKNOWN : state;
            if (lifecycleState == resolved) return;
            lifecycleState = resolved;
            invalidate();
        }

        void invalidate() {
            lifecycleGeneration++;
            activeRequest = null;
        }
    }

    private static final class DevelopmentTabState {
        private final Object remote;
        private final Object local;
        private final List<ViewEntry> remoteViews;
        private final List<ViewEntry> localViews;
        private TerminalSession remoteSession;
        private TerminalSession localSession;
        private final ViewId remoteId;
        private final ViewId localId;
        private int remoteView;
        private int localView;
        private boolean localActive;

        private DevelopmentTabState(Object remote, Object local, List<ViewEntry> remoteViews, List<ViewEntry> localViews,
                                    TerminalSession remoteSession, TerminalSession localSession, ViewId remoteId, ViewId localId, int remoteView) {
            this.remote = remote;
            this.local = local;
            this.remoteViews = remoteViews;
            this.localViews = localViews;
            this.remoteSession = remoteSession;
            this.localSession = localSession;
            this.remoteId = remoteId;
            this.localId = localId;
            this.remoteView = remoteView;
        }
    }

    private record ServerHealthPrompt(TabContext context, TerminalSession info, ServerHealth health) {
    }

    private record DevelopmentRestoreState(Object remote, Object local, boolean localActive,
                                            int remoteView, int localView, boolean panelVisible) {
    }

    public ServerDetailsScreen(Object parent, RemotelyClient client) {
        this(parent, client, null, false);
    }

    public ServerDetailsScreen(Object parent, RemotelyClient client, Object initialInstanceToOpen) {
        this(parent, client, initialInstanceToOpen, false);
    }

    public ServerDetailsScreen(Object parent, RemotelyClient client, Object initialInstanceToOpen, boolean openDevelopmentOnStart) {
        super();
        this.parent = parent;
        this.remotelyClient = client;
        this.initialInstanceToOpen = initialInstanceToOpen;
        this.browserRestoreState = client == null ? RemotelyViewStateStore.State.empty() : client.getBrowserViewState();
        this.openDevelopmentOnStart = openDevelopmentOnStart;
    }

    ServerDetailsScreen(Object parent, RemotelyClient client, PackInstalls<?> installs, PackDraft draft) {
        this(parent, client);
        packInstalls = installs;
        pendingPack = draft;
        packWindowId = "server-install:" + draft.id();
    }

    static ServerDetailsScreen lifecycleOwner(ReScreen parent, RemotelyClient client) {
        ServerDetailsScreen owner = new ServerDetailsScreen(parent, client);
        owner.backgroundLifecycleOwner = true;
        owner.width = Math.max(300, parent.getWidth());
        owner.height = Math.max(200, parent.getHeight());
        owner.screenHost().addAuthStateListener(owner.serverHealthAuthStateListener);
        owner.serverHealthAuthStateListenerRegistered = true;
        return owner;
    }

    public boolean servesLifecycle(RemotelyClient client) {
        return !closed && pendingPack == null && remotelyClient == client;
    }

    public static boolean reuse(Object parent, RemotelyClient client, Object target, boolean development) {
        if (client == null) return false;
        Screen source = parent instanceof Screen screen ? screen : null;
        if (source == null && !desktopMode) source = client.getHost().getCurrentScreen();
        if (source == null) return false;
        Screen match = desktopMode ? source : source.findNavigationScreen(screen -> screen instanceof ServerDetailsScreen details
                && details.servesLifecycle(client) && !details.backgroundLifecycleOwner);
        if (!(match instanceof ServerDetailsScreen details) || !details.servesLifecycle(client) || details.backgroundLifecycleOwner) return false;
        if (details != source) {
            client.getHost().setScreen(details);
            if (!details.servesLifecycle(client) || !source.sharesNavigationWith(details)
                    || !ScreenManager.getInstance().isScreenActive(details)) return true;
        }
        if (target != null) details.addInstanceTab(target);
        if (development) details.openDevelopment(target);
        return true;
    }

    public void requestLifecycle(Object target, LifecycleButtonWidget.Operation operation, ReScreen popupHost) {
        requestLifecycle(target, operation, popupHost, () -> true);
    }

    public void requestLifecycle(Object target, LifecycleButtonWidget.Operation operation, ReScreen popupHost, BooleanSupplier current) {
        if (closed || target == null || operation == null || popupHost == null || current == null || !current.getAsBoolean()) return;
        String key = killKey(target);
        if (lifecycleTargetRequests.containsKey(key) || pendingLifecycle.keySet().stream().anyMatch(context -> sameInstance(context.instance, target))) return;
        String account = serverHealthAccountKey(screenHost().accountIdentity());
        NewTerminalTargetProvider provider = screenHost().newTerminalTargetProvider();
        Async<Object> request = provider.resolve(developmentSource(target));
        if (request == null) return;
        lifecycleTargetRequests.put(key, request);
        request.whenComplete((resolved, failure) -> screenHost().application().execute(() -> {
            if (lifecycleTargetRequests.get(key) != request) return;
            lifecycleTargetRequests.remove(key);
            if (closed || !current.getAsBoolean() || !account.equals(serverHealthAccountKey(screenHost().accountIdentity()))) return;
            if (failure != null || resolved == null || !provider.supports(resolved)) {
                screenHost().application().notify("Server Action Unavailable", failure == null ? "Server Is Unavailable" : message(failure), ReSyncNotificationLevel.WARN, failure);
                return;
            }
            TabContext context = tabContexts.values().stream().filter(value -> sameInstance(value.instance, resolved)).findFirst().orElse(null);
            if (context == null) {
                createAndAddTab(resolved, false, false);
                context = tabContexts.values().stream().filter(value -> sameInstance(value.instance, resolved)).findFirst().orElse(null);
            }
            if (context == null) return;
            ServerUiCapabilityProvider.Availability availability = screenHost().lifecycleAvailability(resolved);
            if (!availability.available()) {
                screenHost().application().notify("Server Action Unavailable", availability.reason(), ReSyncNotificationLevel.WARN, failure);
                return;
            }
            lifecyclePopupHosts.put(context, popupHost);
            BooleanSupplier guard = () -> current.getAsBoolean() && account.equals(serverHealthAccountKey(screenHost().accountIdentity()));
            lifecycleGuards.put(context, guard);
            TerminalSession info = initializeTabContext(context);
            if (info != null) runLifecycleOperation(context, info, operation);
            else {
                ViewId view = contextViewIds.get(context);
                Async<TerminalReady> admission = terminalAdmissions.get(view);
                if (admission == null || readyAdmissions.contains(view)) return;
                TabContext waiting = context;
                long screenGeneration = terminalViewGeneration;
                long targetGeneration = terminalTargetGenerations.getOrDefault(view, 0L);
                pendingLifecycle.putIfAbsent(context, () -> {
                    if (closed || terminalViewGeneration != screenGeneration || !guard.getAsBoolean()
                            || !view.equals(contextViewIds.get(waiting))
                            || terminalTargetGenerations.getOrDefault(view, 0L) != targetGeneration) return;
                    runLifecycleOperation(waiting, contextInfos.get(waiting), operation);
                });
            }
        }));
    }

    boolean lifecyclePending(Object target) {
        String key = killKey(target);
        return lifecycleTargetRequests.containsKey(key) || pendingLifecycle.keySet().stream().anyMatch(context -> sameInstance(context.instance, target))
                || serverHealthChecksInFlight.containsKey(key) || restartListeners.containsKey(key) || restartRequests.containsKey(key)
                || serverHealthPopupContext != null && sameInstance(serverHealthPopupContext.instance, target);
    }

    void retainLifecycleTargets(List<Object> targets) {
        if (!backgroundLifecycleOwner) return;
        for (Map.Entry<TabsManager.Tab, TabContext> entry : new ArrayList<>(tabContexts.entrySet())) {
            TabContext context = entry.getValue();
            if (lifecyclePending(context.instance) || targets.stream().anyMatch(target -> sameInstance(context.instance, target))) continue;
            removeRestartListener(context.instance);
            clearPerServerState(context.instance);
            if (serverHealthPopupContext == context) hideServerHealthPopup();
            lifecyclePopupHosts.remove(context);
            lifecycleGuards.remove(context);
            pendingLifecycle.remove(context);
            lifecycleHealthPrompts.remove(context);
            releaseSession(contextInfos.remove(context));
            ViewId removed = contextViewIds.remove(context);
            if (removed != null) {
                terminalAdmissions.remove(removed);
                terminalMessages.remove(removed);
                terminalTargetGenerations.remove(removed);
                viewIds.values().removeIf(id -> id.equals(removed));
            }
            removeViewSwitcher(context);
            tabContexts.remove(entry.getKey());
            int tabIndex = tabs().getTabs().indexOf(entry.getKey());
            if (tabIndex >= 0) tabs().removeTabRaw(tabIndex);
        }
    }

    void closeLifecycleOwner() {
        if (!backgroundLifecycleOwner || closed) return;
        closed = true;
        lifecycleTargetRequests.values().forEach(Async::cancel);
        lifecycleTargetRequests.clear();
        tabContexts.values().forEach(context -> removeRestartListener(context.instance));
        if (serverHealthAuthStateListenerRegistered) {
            screenHost().removeAuthStateListener(serverHealthAuthStateListener);
            screenHost().removeInstanceChangeListener(terminalSourcesChanged);
            screenHost().removeNetworkChangeListener(networkChanged);
        }
        serverHealthAuthStateListenerRegistered = false;
        serverHealthChecksInFlight.clear();
        serverHealthRepairRequests.invalidate();
        hideServerHealthPopup();
        destroyAllSessions();
        tabContexts.values().forEach(this::removeViewSwitcher);
        tabContexts.clear();
        contextInfos.clear();
        developmentTabs.clear();
        lifecyclePopupHosts.clear();
        lifecycleGuards.clear();
        pendingLifecycle.clear();
        lifecycleHealthPrompts.clear();
        tabs().clearTabs();
    }

    private ServerScreenHost screenHost() {
        if (cachedServerHost == null) {
            cachedServerHost = remotelyClient == null || remotelyClient.getHost() == null
                    ? ServerScreenHost.of(new EmptyApplicationHost()) : remotelyClient.getHost().serverScreenHost(remotelyClient);
        }
        return cachedServerHost;
    }

    private ServerDetailsTarget detailsTarget(Object target) {
        return screenHost().detailsTarget(target);
    }

    private AgentFocus agentFocus(TabContext context) {
        ServerDetailsTarget target = context == null ? ServerDetailsTarget.unavailable(null) : detailsTarget(context.instance);
        Object source = context == null ? null : context.instance;
        ServerIconProvider provider = screenHost().iconProvider();
        if (agentIconSource != source) {
            agentIconSource = source;
            Object iconTarget = source instanceof CollaborationGuestTarget guest ? guest.view()
                    : source instanceof ServerModels.ClientServerView view ? screenHost().iconTarget(view) : source;
            agentIconTarget = iconTarget;
            if (iconTarget != null) {
                provider.loadIconIdAsync(iconTarget, ignored -> {});
                provider.loadRemoteIconAsync(iconTarget, () -> {
                    if (!closed && agentIconTarget == iconTarget) provider.loadIconIdAsync(iconTarget, ignored -> {});
                });
            }
        }
        Identifier icon = agentIconTarget == null ? null : provider.getQuickIconId(agentIconTarget);
        if (icon == null || icon.equals(Identifier.icon("unknown.png"))) icon = Identifier.icon("terminal.png");
        String id = target.agentTargetId();
        String name = target.name();
        return new AgentFocus("server", id, "", "", "", name.isBlank() ? "Server" : name, id, Map.of(), icon);
    }

    private boolean browserRuntime() {
        return remotelyClient != null && remotelyClient.getComposition().environment() == RemotelyComposition.Environment.BROWSER;
    }

    private void restoreBrowserView(TabContext context) {
        if (!browserRuntime() || context == null || browserRestoreState.serverId().isBlank() || context.instance == null) {
            return;
        }
        String targetId = detailsTarget(context.instance).id();
        String tabId = detailsTarget(context.id).id();
        if (!browserRestoreState.serverId().equals(targetId)
                || !browserRestoreState.tabId().isBlank() && !browserRestoreState.tabId().equals(tabId)) {
            return;
        }
        int restoredIndex = viewIndex(context.views, browserRestoreState.viewId());
        if (restoredIndex >= 0) {
            context.selectedViewIndex = restoredIndex;
        }
    }

    private int viewIndex(List<ViewEntry> views, String viewId) {
        if (views == null || viewId == null || viewId.isBlank()) {
            return -1;
        }
        for (int index = 0; index < views.size(); index++) {
            if (viewId.equalsIgnoreCase(viewName(views.get(index)))) {
                return index;
            }
        }
        return -1;
    }

    private void persistBrowserViewContext(TabContext context) {
        if (!browserRuntime() || remotelyClient == null || !screenHost().authenticated()) {
            return;
        }
        if (context == null || context.instance == null) {
            remotelyClient.clearBrowserDetailState();
            return;
        }
        ServerModels.ClientServerView server = screenHost().serverView(context.instance);
        if (CollaborationComposition.isGuest(context.instance) || CollaborationComposition.isGuest(server)) {
            remotelyClient.clearBrowserDetailState();
            return;
        }
        String serverId = detailsTarget(server).id();
        if (server == null || serverId.isBlank()) {
            remotelyClient.clearBrowserDetailState();
            return;
        }
        String tabId = detailsTarget(context.id).id();
        if (tabId.isBlank()) {
            tabId = serverId;
        }
        String viewId = context.selectedViewIndex >= 0 && context.selectedViewIndex < context.views.size()
                ? viewName(context.views.get(context.selectedViewIndex)) : "";
        remotelyClient.saveBrowserDetailState(serverId, tabId, viewId);
    }

    @Override
    public ReScreen screen() {
        return this;
    }

    @Override
    public ServerDevelopmentProvider developmentProvider() {
        return screenHost().developmentProvider();
    }

    @Override
    public String developmentConfigPath() {
        return screenHost().developmentConfigPath();
    }

    @Override
    public String developmentInstanceId(Object instance) {
        return detailsTarget(instance).id();
    }

    @Override
    public String developmentInstanceName(Object instance) {
        return detailsTarget(instance).name();
    }

    @Override
    public void init(){
        if (pendingPack != null) {
            initPackInstall();
            return;
        }
        ReLog.logger(LogTypes.USER_INTERFACE).component(ServerDetailsScreen.class).with("tabs", tabContexts.size()).debug("Server Details Initialized");
        terminalViewGeneration++;
        closeProxyObservation();
        proxySuspended = false;
        initializing = true;
        cancelNewTerminalTargetRequest();
        if (terminalFilterRequest != null) terminalFilterRequest.cancel();
        terminalFilterRequest = null;
        Map<String, Integer> previousViewIndices = new HashMap<>();
        for (Map.Entry<TabsManager.Tab, TabContext> entry : tabContexts.entrySet()) {
            TabContext context = entry.getValue();
            DevelopmentTabState development = developmentTabs.get(context);
            if (development != null) {
                TerminalSession active = development.localActive ? development.localSession : development.remoteSession;
                Async<TerminalReady> admission = terminalAdmissions.get(development.localActive ? development.localId : development.remoteId);
                if (active != null && active.current() && active.getTerminalWidget() != null && (admission == null || admission.isDone())) {
                    if (development.localActive) development.localView = context.selectedViewIndex;
                    else development.remoteView = context.selectedViewIndex;
                }
            }
            Object keyTarget = development == null ? context.instance == null ? context.id : context.instance : development.remote;
            previousViewIndices.put(reinitializationKey(keyTarget), context.selectedViewIndex);
        }
        terminalAdmissions.clear();
        readyAdmissions.clear();
        List<DevelopmentRestoreState> developmentRestores = developmentTabs.values().stream().map(previous -> new DevelopmentRestoreState(
                previous.remote, previous.local, previous.localActive, previous.remoteView, previous.localView,
                developmentPanel != null && developmentPanel.isRequestedVisible())).toList();
        int previousActiveTabIndex = tabs().getActiveTabIndex();
        if (!tabContexts.isEmpty()) {
            pendingViewIndices = previousViewIndices;
            pendingDevelopment = developmentRestores;
            pendingActiveTab = previousActiveTabIndex;
        }
        closeServerRecovery();
        closed = false;
        if (!serverHealthAuthStateListenerRegistered) {
            screenHost().addAuthStateListener(serverHealthAuthStateListener);
            screenHost().addInstanceChangeListener(terminalSourcesChanged);
            screenHost().addNetworkChangeListener(networkChanged);
            serverHealthAuthStateListenerRegistered = true;
        }
        if (resourcePoolController != null) {
            resourcePoolController.dispose();
        }
        var poolApi = remotelyClient == null ? null : remotelyClient.getApiClient();
        resourcePoolController = poolApi == null ? null : new ResourcePoolController(poolApi, remotelyClient.getComposition().scheduler(),
                () -> screenHost().accountIdentity().subjectId());
        if (resourcePoolController != null) {
            resourcePoolController.listen(snapshot -> screenHost().application().execute(() -> applyResourcePool(snapshot)));
        }
        stopStatusScheduler();
        for (TabContext context : new ArrayList<>(tabContexts.values())) {
            removeViewSwitcher(context);
            if (context instanceof ServerTabStatusContext statusContext) statusContext.invalidateMetricsRequest();
            if (context.capabilityProvider != null && context.capabilityListener != null) {
                context.capabilityProvider.removeCapabilityListener(context.capabilityListener);
            }
            cleanupTarget(context.instance);
            DevelopmentTabState development = developmentTabs.get(context);
            if (development != null) {
                cleanupTarget(development.remote);
                cleanupTarget(development.local);
            }
        }
        restartListeners.clear();
        lifecycleTargetRequests.values().forEach(Async::cancel);
        lifecycleTargetRequests.clear();
        lifecyclePopupHosts.clear();
        lifecycleGuards.clear();
        pendingLifecycle.clear();
        lifecycleHealthPrompts.clear();
        serverHealthChecksInFlight.clear();
        serverHealthRepairRequests.invalidate();
        localControllerFailureNotices.clear();
        statusContexts.clear();
        tabContexts.clear();
        contextInfos.clear();
        contextViewIds.clear();
        developmentTabs.clear();
        disposeDevelopmentPanel();
        hideServerHealthPopup();
        super.init();
        tabs().clearTabs();
        if (previousActiveTabIndex >= 0) setSavedTabIndex(previousActiveTabIndex);
        header().reset();
        statusBar().size(14).visible(false).build();
        setupHeader();
        setupTabs();
        if (assistantPanel != null) assistantPanel.close();
        assistantPanel = null;
        if (remotelyClient.getComposition().assistantVisible()) assistantPanel = remotelyClient.getComposition().assistant(remotelyClient).mount(this, () -> {
            TabContext focused = getActiveContext();
            return agentFocus(focused);
        }).bounds(() -> 60, () -> 20 + getTotalBottomSidePanelHeight());
        applyStatusBarForActiveTab();
        ScreenManager.getInstance().addPresentationListener(statusPresentation);
        updateStatusScheduler();
        initializing = false;
        finishTabRestore();
        TabContext context = getActiveContext();
        if (context != null) {
            if (!context.views.isEmpty()) onViewChanged(context, context.views.get(Math.clamp(context.selectedViewIndex, 0, context.views.size() - 1)));
        }
    }

    private void initPackInstall() {
        closePackDetails();
        tabContexts.clear();
        super.init();
        closed = false;
        tabs().clearTabs();
        header().reset();
        header().addRight("close.png", this::closeScreen, "Close");
        resumePackButton = new IconButton.Builder().imagePath("download.png").label("Resume Install").size(18, 18)
                .autoWidthOnTextChange(true).onClick(this::resumePack).build();
        discardPackButton = new IconButton.Builder().imagePath("delete.png").label("Discard Draft").size(18, 18).autoWidthOnTextChange(true)
                .accentType(ThemeManager.getAccent("danger")).onClick(this::confirmDiscardPack).build();
        header().addLeft(resumePackButton);
        header().addLeft(discardPackButton);
        headerSearchMode = new SearchMode(false);
        headerSearchMode.setPlaceholder("Search Logs...");
        headerSearchMode.setSearchTarget(this::getActiveTerminalWidget);
        header().setSearchMode(headerSearchMode, false);
        statusBar().size(14).visible(false).build();
        tabs().builder().position(5, 35).size(width - 10, 18).allowAdd(false).allowClose(false).allowReorder(false).allowRename(false).build();
        Container terminal = terminalContainer(0);
        packTerminal = ServerTerminal.installLog(5, 60, width - 10, Math.max(1, height - 65));
        packDownloads = new PackDownloadsWidget(InstanceResourceWidget::download);
        TabContext context = new TabContext(null, pendingPack);
        context.mainContainer = terminal;
        context.addView(packDownloads, "download.png", "Downloads", null);
        context.addView(packTerminal, "terminal.png", "Install Log", null);
        registerTab(tabs().addTab(pendingPack.displayTitle(), terminal, "download.png"), context);
        terminal.addWidget(packDownloads);
        tabs().setActiveTab(0);
        setActiveContainer(terminal);
        showViewSwitcher(context);
        updatePositions();
        packDetails = new PackInstalls.Details<>(packInstalls, pendingPack.id(), this::packInstalled, this::close, this::updatePackDetails);
        updatePackDetails();
        header().build();
    }

    private void updatePackDetails() {
        PackInstalls.Details<?> details = packDetails;
        if (closed || details == null || packTerminal == null) return;
        PackDraft latest = details.draft();
        if (latest != null) {
            pendingPack = latest;
            TabsManager.Tab tab = tabs().getActiveTab();
            if (tab != null && !latest.displayTitle().equals(tab.getName())) tab.setName(latest.displayTitle());
        }
        String text = details.text();
        packDownloads.update(text, pendingPack.resources());
        if (!Objects.equals(lastPackText, text)) {
            lastPackText = text;
            if (text != null && !text.isBlank()) appendPackText(text);
        }
        PackInstalls.Status status = details.status();
        boolean browser = status != null && status.browser();
        boolean resumable = status != null && status.recoverable();
        String action = browser ? "Continue Install" : "Resume Install";
        boolean labelChanged = !action.equals(resumePackButton.getMessage());
        boolean layoutChanged = labelChanged || resumePackButton.isVisible() != (browser || resumable) || discardPackButton.isVisible() != resumable;
        if (labelChanged) resumePackButton.setMessage(action);
        resumePackButton.setVisible(browser || resumable);
        resumePackButton.setActive(browser || !details.busy());
        discardPackButton.setVisible(resumable);
        discardPackButton.setActive(!details.busy());
        if (layoutChanged) header().requestLayoutUpdate();
    }

    private void appendPackText(String text) {
        StringBuilder line = new StringBuilder(text.length() + 2);
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            if (character == '\n') line.append("\r\n");
            else if (character == '\t' || !Character.isISOControl(character)) line.append(character);
        }
        packTerminal.appendOutput(line.append("\r\n").toString());
    }

    private void resumePack() {
        if (packDetails != null) packDetails.resume();
    }

    private void confirmDiscardPack() {
        PackInstalls.Details<?> details = packDetails;
        if (details == null || details.busy() || details.draft() == null || details.status() == null || !details.status().recoverable()) return;
        PackDraft draft = details.draft();
        PopupWidget.Builder confirmation = new PopupWidget.Builder("Discard Install Draft").width(300).setAntiOutOfBound(true);
        confirmation.addRow("Discard The Saved Progress For " + draft.displayTitle() + "?");
        confirmation.addTitleAction("Discard Draft", () -> {
            confirmation.getWidget().hide();
            if (packDetails == details && draft.equals(details.draft())) details.discard();
        }, PopupWidget.TitleActionRole.DESTRUCTIVE);
        confirmation.build().centerOnOwner().show();
    }

    private void packInstalled(Object installed) {
        if (closed || pendingPack == null) return;
        closePackDetails();
        setActiveContainer(null);
        tabContexts.clear();
        packInstalls = null;
        pendingPack = null;
        initialInstanceToOpen = installed;
        init();
    }

    private void closePackDetails() {
        if (packDetails != null) packDetails.close();
        packDetails = null;
        if (packDownloads != null) packDownloads.cleanup();
        packDownloads = null;
        tabContexts.values().forEach(this::removeViewSwitcher);
        if (packTerminal != null) {
            packTerminal.shutdown();
            packTerminal = null;
            terminalScrollbarController.handleMouseReleased();
            terminalScrollbarController.setScrollController(null);
            scrollbarTerminal = null;
        }
        lastPackText = null;
    }

    private Container terminalContainer(int statusPadding) {
        Container terminal = createContainer("root", 5, 60, width - 10, Math.max(1, height - 65 - statusPadding));
        terminal.layout(new ManagedLayout()).backgroundDrawing(true).disableScissorRegion(false).verticalSpacing(14).padding(0).setRelativeScissor(-1, -1, -1, -3);
        return terminal;
    }

    private void finishTabRestore() {
        if (initializing || tabs().getTabs().isEmpty()) return;
        List<DevelopmentRestoreState> development = pendingDevelopment;
        Map<String, Integer> indices = pendingViewIndices;
        int active = pendingActiveTab;
        pendingDevelopment = List.of();
        pendingViewIndices = Map.of();
        pendingActiveTab = -1;
        restoreViewIndices(indices);
        development.forEach(this::restoreDevelopment);
        if (active >= 0 && active < tabs().getTabs().size()) tabs().setActiveTab(active);
        Set<ViewId> retained = new HashSet<>(contextViewIds.values());
        developmentTabs.values().forEach(state -> {
            retained.add(state.remoteId);
            retained.add(state.localId);
        });
        for (Map.Entry<ViewId, ViewLease> entry : new ArrayList<>(viewLeases.entrySet())) {
            if (!retained.contains(entry.getKey())) {
                entry.getValue().close();
                viewLeases.remove(entry.getKey());
            }
        }
        viewIds.values().removeIf(id -> !retained.contains(id));
        terminalMessages.keySet().removeIf(id -> !retained.contains(id));
        pruneServerViews();
        if (openDevelopmentOnStart) {
            openDevelopmentOnStart = false;
            TabContext context = getActiveContext();
            if (development.isEmpty() && context != null && sameTab(context.instance, canonicalTab(initialInstanceToOpen))) {
                openDevelopment(context.instance);
            }
        }
    }

    private String reinitializationKey(Object target) {
        if (target instanceof String value) return "terminal:" + value;
        if (target instanceof NewTerminalTargetProvider.Shell shell) return "terminal:" + shell.id();
        String id = detailsTarget(target).id();
        return id.isBlank() ? "object:" + System.identityHashCode(target) : "server:" + id;
    }

    private void restoreViewIndices(Map<String, Integer> previousViewIndices) {
        if (previousViewIndices.isEmpty()) return;
        for (TabContext context : tabContexts.values()) {
            DevelopmentTabState development = developmentTabs.get(context);
            Object keyTarget = development == null ? context.instance == null ? context.id : context.instance : development.remote;
            Integer index = previousViewIndices.get(reinitializationKey(keyTarget));
            if (index != null) context.selectedViewIndex = Math.max(0, index);
        }
        TabsManager.Tab active = tabs().getActiveTab();
        if (active != null) onTabSelected(active);
    }

    private void restoreDevelopment(DevelopmentRestoreState restore) {
        if (restore.remote() == null || restore.local() == null) return;
        if (developmentProvider().available()) ensureDevelopmentPanel();
        openDevelopmentTab(restore.remote(), restore.local());
        TabsManager.Tab tab = tabs().getActiveTab();
        TabContext context = tab == null ? null : tabContexts.get(tab);
        DevelopmentTabState development = context == null ? null : developmentTabs.get(context);
        if (context == null || development == null) return;
        development.remoteView = Math.max(0, restore.remoteView());
        development.localView = Math.max(0, restore.localView());
        context.selectedViewIndex = development.localActive ? development.localView : development.remoteView;
        setDevelopmentLocal(false);
        if (restore.localActive()) setDevelopmentLocal(true);
        if (developmentPanel != null) developmentPanel.restoreVisibility(restore.panelVisible());
    }

    public String getDesktopAppId() {
        return packWindowId == null ? "server-details" : packWindowId;
    }

    public String getDesktopAppTitle() {
        return pendingPack == null ? "Terminal" : pendingPack.displayTitle();
    }

    public String getDesktopAppIconPath() {
        return pendingPack == null ? "terminal.png" : "download.png";
    }

    @Override
    public DesktopWindowBehavior getDesktopWindowBehavior() {
        return packWindowId == null ? DesktopWindowBehavior.MERGE_INTO_EXISTING : DesktopWindowBehavior.SINGLETON;
    }

    @Override
    public boolean mergeIntoExistingDesktopWindow(Screen existingScreen) {
        if (!(existingScreen instanceof ServerDetailsScreen existing)) {
            return false;
        }
        if (collaborationInitialOpened != null && (collaborationInitialOpened.isCancelled() || !collaborationInitialCurrent.getAsBoolean())) {
            clearCollaborationInitialView();
            return true;
        }
        if (initialInstanceToOpen != null) {
            if (!collaborationInitialView.isBlank() && collaborationInitialCurrent.getAsBoolean()) {
                existing.clearCollaborationInitialView();
                existing.collaborationInitialTarget = initialInstanceToOpen;
                existing.collaborationInitialView = collaborationInitialView;
                existing.collaborationInitialCurrent = collaborationInitialCurrent;
                existing.collaborationInitialOpened = collaborationInitialOpened;
                collaborationInitialOpened = null;
                clearCollaborationInitialView();
            }
            existing.addInstanceTab(initialInstanceToOpen);
            if (!existing.collaborationInitialView.isBlank() && existing.collaborationInitialCurrent.getAsBoolean()
                    && existing.collaborationNavigate(initialInstanceToOpen, existing.collaborationInitialView)) existing.finishCollaborationInitialView(existing.getActiveContext());
            if (openDevelopmentOnStart) {
                existing.openDevelopment(initialInstanceToOpen);
            }
        }
        return true;
    }

    @Override
    public void close(){
        clearCollaborationInitialView();
        clearBrowserDetailStateOnRemove = true;
        if (desktopMode && isDesktopWindow()) {
            var overlay = ScreenManager.getInstance().getDesktopWindowsOverlay();
            if (overlay != null) {
                overlay.requestCloseWindowForScreen(this);
                return;
            }
        }
        screenHost().closeServerScreen(this, parent);
    }

    public void closeScreen() {
        close();
    }

    protected void setupHeader(){
        header().addRight("close.png", this::closeScreen, "Close");
        if (screenHost().supports(ServerScreenHost.Action.RESYNC_STUDIO)) header().addRight("ReSync.png", this::openReSyncStudio, "ReSync");
        if (screenHost().collaboration() != null || screenHost().supports(ServerScreenHost.Action.WORLD)) header().addRight("map.png", this::openInstanceWorlds, "View World Map");
        if (screenHost().supports(ServerScreenHost.Action.FILE_EXPLORER)) header().addRight("explorer.png", this::exploreInstanceFiles, "File Explorer");
        if (screenHost().supports(ServerScreenHost.Action.SERVER_CONFIGURATION)) header().addRight("edit.png", this::openInstanceSettings, "Server Settings");
        if (screenHost().supports(ServerScreenHost.Action.DEVELOPMENT)) header().addRight("merge.png", this::openDevModeScreen, "Development");
        developmentModeToggle = new ToggleWidget.Builder().label("Local").toggled(true).size(66, 18)
                .animateElevation(false).entranceAnimation(false).onChange(() -> {
                    if (!applyingDevelopmentMode) setDevelopmentLocal(developmentModeToggle.getValue());
                }).build();
        developmentModeToggle.setVisible(false);
        developmentModeToggle.setHint("Switch Local And Remote");
        header().addLeft(developmentModeToggle);
        startIconButton = new LifecycleButtonWidget(this, this::launchOrStopInstance, "Server")
                .lifecycleAction(LifecycleButtonWidget.Operation.START, () -> runLifecycleOperation(LifecycleButtonWidget.Operation.START), state -> !activeImportPending())
                .lifecycleAction(LifecycleButtonWidget.Operation.STOP, () -> runLifecycleOperation(LifecycleButtonWidget.Operation.STOP))
                .menuAction("Restart Server", "Restart Server", "reload.png", this::restartAvailable,
                        () -> runLifecycleOperation(LifecycleButtonWidget.Operation.RESTART))
                .lifecycleAction(LifecycleButtonWidget.Operation.KILL, () -> runLifecycleOperation(LifecycleButtonWidget.Operation.KILL), state -> canKillActiveServer())
                .menuAction("Review Recovery", "Review Unfinished Requests", "history.png", state -> {
                    TabContext context = getActiveContext();
                    return context != null && context.instance != null && recoveryActionAvailable(detailsTarget(context.instance));
                }, this::showRecovery)
                .menuAction("Allow Background Reads", "Allow Regen To Read This Server When Remotely Is Closed", "Reactor.png", state -> {
                    TabContext context = getActiveContext();
                    return context != null && screenHost().backgroundRegenAvailable(context.instance);
                }, this::approveBackgroundRegen)
                .shiftAction("Restart Server", "Restart Server", "reload.png", this::restartAvailable);
        header().addLeft(startIconButton);
        resourcePoolButton = new IconButton.Builder().imagePath("Reactor.png").hint("Pool Resources")
                .onClick(this::showResourcePool).size(18, 18).build();
        resourcePoolButton.setVisible(false);
        header().addLeft(resourcePoolButton);
        ServerScreenHost.EnvironmentNotice notice = screenHost().environmentNotice();
        if (notice.visible()) {
            header().addLeft(new IconButton.Builder().imagePath(notice.icon()).label(notice.label()).hint(notice.description())
                    .active(false).size(18, 18).autoWidthOnTextChange(true).build());
        }
        header().addLeft("resources.png", () -> {
            TerminalSession info = getCurrentInfo();
            if (info != null && info.getResourceContainer() != null) info.getResourceContainer().openInstanceResources();
            else {
                ViewEntry entry = resourceEntry(getActiveContext());
                if (info != null && entry != null && entry.resourceProvider != null && entry.resourceProvider.instance() != null) {
                    entry.resourceProvider.openBrowser(this);
                }
            }
        }, "Resources");
        reProxyStartButton = new IconButton.Builder().identifier(REPROXY_CONNECT).hint("Start ReProxy").size(18, 18).onClick(() -> {
            TabContext context = getActiveContext();
            if (context != null) startReProxy(context);
        }).build();
        header().addLeft(reProxyStartButton);
        reProxyStartProgress = addProxyProgress("loadingBlue", "Starting ReProxy");
        reProxyStopProgress = addProxyProgress("loadingRed", "Stopping ReProxy");
        header().addLeft("closeReverse.png", () -> {
            TabContext context = getActiveContext();
            if (context != null) stopReProxy(context);
        }, "Stop ReProxy");
        applyProxyButtons(proxyContext == null ? null : proxyContext.proxyView);
        header().addLeft("download.png", () -> {
            TerminalSession info = getCurrentInfo();
            if (info != null && info.getResourceContainer() != null) info.getResourceContainer().showUpdateAllDialog();
        }, "Update All Resources");
        headerSearchMode = new SearchMode(false);
        headerSearchMode.setPlaceholder("Search Logs...");
        headerSearchMode.setSearchTarget(this::getActiveTerminalWidget);
        resourcesSearchMode = new SearchMode(false);
        resourcesSearchMode.setPlaceholder("Search Resources...");
        resourcesSearchMode.setOnTextChange(query -> {
            TerminalSession info = getCurrentInfo();
            if (info != null && info.getResourceContainer() != null && header().liveUpdate) info.getResourceContainer().search(query);
        });
        resourcesSearchMode.setOnSearchEnter(query -> {
            TerminalSession info = getCurrentInfo();
            if (info != null && info.getResourceContainer() != null) info.getResourceContainer().search(query);
        });
        playersSearchMode = new SearchMode(false);
        playersSearchMode.setPlaceholder("Search Players...");
        playersSearchMode.setOnTextChange(query -> {
            TerminalSession info = getCurrentInfo();
            if (info != null && info.getPlayersContainer() != null && header().liveUpdate) info.getPlayersContainer().search(query);
        });
        playersSearchMode.setOnSearchEnter(query -> {
            TerminalSession info = getCurrentInfo();
            if (info != null && info.getPlayersContainer() != null) info.getPlayersContainer().search(query);
        });
        header().setSearchMode(headerSearchMode, true);
        onViewChanged(null, null);
        header().build();
    }

    private void approveBackgroundRegen() {
        TabContext context = getActiveContext();
        if (context == null || !screenHost().backgroundRegenAvailable(context.instance)) return;
        screenHost().approveBackgroundRegen(context.instance).whenComplete((ignored, failure) -> {
            if (failure == null) new Notification("Background Reads Enabled", "Regen Can Read Server Status And Online Players", Notification.Type.INFO);
            else if (!(failure instanceof Async.Cancellation)) new Notification("Background Reads Unavailable", failure.getMessage(), Notification.Type.INFO);
        });
    }

    protected void setupTabs() {
        tabs().builder()
            .position(5, 35).size(width - 10, 18)
            .allowAdd(true).allowClose(true).allowReorder(true).allowRename(true)
            .onPlusButtonClicked(this::showTerminalTargets)
            .onTabSelected(this::onTabSelected)
            .onTabClosed(this::onTabClosed)
            .onTabsReordered(this::onTabsReordered)
            .onTabRenamed(this::onTabRenamed)
            .onTabContextMenu(this::showTabContextMenu)
            .build();

        NewTerminalTargetProvider targetProvider = screenHost().newTerminalTargetProvider();
        List<Object> tabStore = getTabStore();
        List<NewTerminalTargetProvider.Tab> canonicalTabs = new ArrayList<>();
        for (Object entry : tabStore) {
            Object canonical = canonicalTab(entry);
            if (canonical == null || !targetProvider.supports(canonical)) continue;
            boolean duplicate = canonicalTabs.stream().anyMatch(existing -> sameTab(existing.target(), canonical));
            if (!duplicate) canonicalTabs.add(new NewTerminalTargetProvider.Tab(canonical,
                    canonical instanceof NewTerminalTargetProvider.Shell shell ? shell.name() : detailsTarget(canonical).name()));
        }
        Object requestedInstance = canonicalTab(initialInstanceToOpen);
        if (requestedInstance != null && !targetProvider.supports(requestedInstance)) requestedInstance = null;
        if (initialInstanceToOpen != null && requestedInstance == null) {
            host().notify("Server Unavailable", "The Requested Server Connection Has Ended. Reconnect And Open It Again", ReSyncNotificationLevel.WARN);
            return;
        }
        List<Object> canonicalTargets = canonicalTabs.stream().map(NewTerminalTargetProvider.Tab::target).toList();
        int activeIndex = requestedInstance == null ? getSavedTabIndex() : indexOfInstance(canonicalTargets, requestedInstance);
        if (requestedInstance != null && activeIndex < 0) {
            canonicalTabs.add(new NewTerminalTargetProvider.Tab(requestedInstance, detailsTarget(requestedInstance).name()));
            activeIndex = canonicalTabs.size() - 1;
        } else if (requestedInstance != null) {
            NewTerminalTargetProvider.Tab existing = canonicalTabs.get(activeIndex);
            canonicalTabs.set(activeIndex, new NewTerminalTargetProvider.Tab(requestedInstance, existing.name()));
        } else if (canonicalTabs.isEmpty()) {
            String localTerminalId = UUID.randomUUID().toString();
            if (targetProvider.supports(localTerminalId)) {
                canonicalTabs.add(new NewTerminalTargetProvider.Tab(localTerminalId, "Terminal"));
                activeIndex = 0;
            } else {
                activeIndex = -1;
            }
        }
        if (activeIndex < 0 || activeIndex >= canonicalTabs.size()) {
            activeIndex = 0;
        }
        NewTerminalTargetProvider.State current = new NewTerminalTargetProvider.State(canonicalTabs, activeIndex);
        if (requestedInstance != null) {
            applyTerminalState(targetProvider, current);
            return;
        }
        terminalRestoreRequest = targetProvider.restore(current);
        Async<NewTerminalTargetProvider.State> request = terminalRestoreRequest;
        if (request == null) {
            applyTerminalState(targetProvider, current);
        } else if (request.isDone()) {
            Throwable failure = request.failure();
            applyTerminalState(targetProvider, failure == null ? request.value() : current);
        } else {
            request.whenComplete((state, failure) -> screenHost().application().execute(() -> {
                if (closed || terminalRestoreRequest != request) return;
                terminalRestoreRequest = null;
                if (failure != null) host().notify("Terminal Unavailable", message(failure), ReSyncNotificationLevel.WARN, failure);
                applyTerminalState(targetProvider, failure == null ? state : current);
            }));
        }
    }

    private void applyTerminalState(NewTerminalTargetProvider provider, NewTerminalTargetProvider.State state) {
        if (closed || !tabs().getTabs().isEmpty()) return;
        terminalRestoreRequest = null;
        long generation = terminalViewGeneration;
        ServerScreenHost host = screenHost();
        Map<TargetStamp, ServerView> resident = Map.copyOf(serverViews);
        Async<List<RestoredTab>> request = Async.supplyAsync(() -> state == null ? List.<NewTerminalTargetProvider.Tab>of()
                : state.tabs().stream().filter(tab -> provider.supports(tab.target())).toList()).thenCompose(tabs -> {
            List<Async<RestoredTab>> requests = new ArrayList<>();
            for (NewTerminalTargetProvider.Tab tab : tabs) {
                Object target = tab.target();
                if (target instanceof String || target instanceof NewTerminalTargetProvider.Shell) {
                    requests.add(Async.completed(new RestoredTab(tab, null)));
                    continue;
                }
                requests.add(readServer(() -> host.terminalAdmission(target))
                        .handle((admission, failure) -> failure == null ? admission : TerminalObservation.Admission.unavailable(message(failure)))
                        .thenApplyAsync(admission -> {
                            ServerView view = prepareServerView(host, target, admission, resident);
                            if ((view == null ? host.serverView(target) : view.server()) == null) return null;
                            return new RestoredTab(tab, new TerminalReady(admission, view));
                        }));
            }
            return Async.allOf(requests.toArray(Async<?>[]::new)).thenApply(ignored -> requests.stream()
                    .map(Async::value).filter(Objects::nonNull).toList());
        });
        terminalFilterRequest = request;
        request.whenComplete((restored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || terminalViewGeneration != generation || terminalFilterRequest != request || !tabs().getTabs().isEmpty()) return;
            terminalFilterRequest = null;
            if (failure != null) {
                host().notify("Terminal Unavailable", message(failure), ReSyncNotificationLevel.WARN, failure);
                return;
            }
            for (RestoredTab tab : restored) {
                TerminalReady ready = tab.ready();
                if (ready == null || ready.admission() == null || !ready.admission().available()) continue;
                ViewId id = viewIds.computeIfAbsent(reinitializationKey(tab.tab().target()), ignored -> ViewId.create());
                if (ready.view() != null) serverViews.put(ready.view().stamp(), ready.view());
                terminalAdmissions.put(id, Async.completed(ready));
                readyAdmissions.add(id);
            }
            installTerminalState(state, restored.stream().map(RestoredTab::tab).toList());
        }));
    }

    private ServerView prepareServerView(ServerScreenHost host, Object target, TerminalObservation.Admission admission,
                                         Map<TargetStamp, ServerView> resident) {
        if (admission == null || !admission.available()) return null;
        ServerView view = resident.get(admission.stamp());
        if (view != null) return view;
        ServerModels.ClientServerView server = host.serverView(target);
        ServerScreenHost.ServerState state = host.state(target);
        ServerUiCapabilityProvider capabilities = server == null ? null : host.capabilities(server);
        if (!admission.available()) throw new SecurityException("Terminal Target Authority Changed");
        return new ServerView(target, admission.stamp(), server, state, capabilities);
    }

    private void installTerminalState(NewTerminalTargetProvider.State state, List<NewTerminalTargetProvider.Tab> restored) {
        List<Object> tabStore = getTabStore();
        tabStore.clear();
        tabStore.addAll(restored.stream().map(NewTerminalTargetProvider.Tab::target).toList());
        int activeIndex = restored.isEmpty() ? -1 : Math.clamp(state.activeIndex(), 0, restored.size() - 1);
        if (state != null && state.activeIndex() >= 0 && state.activeIndex() < state.tabs().size()) {
            Object selected = state.tabs().get(state.activeIndex()).target();
            for (int i = 0; i < restored.size(); i++) {
                if (sameTab(restored.get(i).target(), selected)) {
                    activeIndex = i;
                    break;
                }
            }
        }
        for (int i = 0; i < restored.size(); i++) {
            NewTerminalTargetProvider.Tab tab = restored.get(i);
            createAndAddTab(tab.target(), false, i == activeIndex, tab.name());
        }
        if (activeIndex >= 0 && activeIndex < tabs().getTabs().size()) {
            tabs().setActiveTab(activeIndex);
        } else if (!tabs().getTabs().isEmpty()) {
            tabs().setActiveTab(0);
        }
        if (!tabStore.isEmpty()) persistTerminalState();
        finishTabRestore();
    }

    private List<Object> getTabStore() {
        return remotelyClient.getMultiTerminalTabs();
    }

    private int getSavedTabIndex() {
        return remotelyClient.getActiveMultiTerminalTabIndex();
    }

    private void setSavedTabIndex(int index) {
        remotelyClient.setActiveMultiTerminalTabIndex(index);
    }

    private void createAndAddTab(Object tabInfo, boolean setActive) {
        createAndAddTab(tabInfo, setActive, true, "");
    }

    private void createAndAddTab(Object tabInfo, boolean setActive, boolean initialize) {
        createAndAddTab(tabInfo, setActive, initialize, "");
    }

    private void createAndAddTab(Object tabInfo, boolean setActive, boolean initialize, String savedName) {
        Object inst = tabInfo instanceof String || tabInfo instanceof NewTerminalTargetProvider.Shell ? null : tabInfo;
        String localId = tabInfo instanceof NewTerminalTargetProvider.Shell shell ? shell.id() : tabInfo instanceof String id ? id : null;
        String name = savedName == null || savedName.isBlank()
                ? tabInfo instanceof NewTerminalTargetProvider.Shell shell ? shell.name() : inst != null ? detailsTarget(inst).name() : "Terminal"
                : savedName;
        if (inst == null && localId == null) {
            long count = contextInfos.values().stream().filter(TerminalSession::isLocalTerminalMode).count() + 1;
            name = "Terminal " + count;
        }

        int statusPad = inst != null ? 15 : 0;
        Container main = terminalContainer(statusPad);

        TabContext ctx = inst != null ? new ServerTabStatusContext(inst, tabInfo) : new TabContext(null, tabInfo);
        ctx.mainContainer = main;

        contextViewIds.put(ctx, viewIds.computeIfAbsent(reinitializationKey(tabInfo), ignored -> ViewId.create()));
        contextInfos.put(ctx, initialize ? initializeTabContext(ctx, tabInfo, inst, localId, statusPad) : null);
        if (initialize) restoreBrowserView(ctx);
        TabsManager.Tab tab = tabs().addTab(name, main);
        tab.setData(tabInfo);
        registerTab(tab, ctx);
        if (ctx instanceof TabStatusContext statusContext) {
            registerStatusContext(tab, statusContext);
        }

        if (setActive) {
            tabs().setActiveTab(tabs().getTabs().size() - 1);
        }
    }

    private boolean hasTerminalView(ViewId viewId) {
        return contextViewIds.containsValue(viewId) || developmentTabs.values().stream().anyMatch(state -> viewId.equals(state.remoteId) || viewId.equals(state.localId));
    }

    private TerminalSession initializeTabContext(TabContext ctx) {
        if (ctx == null) return null;
        TerminalSession existing = contextInfos.get(ctx);
        if (existing != null && existing.current() && existing.getTerminalWidget() != null) {
            bindSessionHost(existing);
            return existing;
        }

        Object tabInfo = ctx.id;
        Object inst = ctx.instance;
        String localId = tabInfo instanceof NewTerminalTargetProvider.Shell shell ? shell.id() : tabInfo instanceof String id ? id : null;
        int statusPad = inst != null ? 15 : 0;
        TerminalSession info = initializeTabContext(ctx, tabInfo, inst, localId, statusPad);
        contextInfos.put(ctx, info);
        DevelopmentTabState development = developmentTabs.get(ctx);
        if (development != null) {
            List<ViewEntry> views = development.localActive ? development.localViews : development.remoteViews;
            views.clear();
            views.addAll(ctx.views);
            if (development.localActive) development.localSession = info;
            else development.remoteSession = info;
        }
        return info;
    }

    private TerminalSession initializeTabContext(TabContext ctx, Object tabInfo, Object requested, String localId, int statusPad){
        Object inst = screenHost().collaborationRouteTarget(requested);
        ctx.instance = inst;
        ViewId viewId = contextViewIds.computeIfAbsent(ctx, ignored -> ViewId.create());
        long targetGeneration = terminalTargetGenerations.getOrDefault(viewId, 0L);
        Object target = inst == null ? tabInfo : inst;
        Async<TerminalReady> request = terminalAdmissions.get(viewId);
        if (request == null) {
            if (CollaborationComposition.isGuest(target)) {
                CollaborationGuestTarget guest = screenHost().collaborationGuest(target);
                if (guest == null || !guest.active()) {
                    ctx.retryTerminalAdmission = true;
                    showTerminalMessage(ctx, viewId, "Connecting...");
                    return null;
                }
            }
            logTerminal("Terminal Admission Requested", ctx);
            readyAdmissions.remove(viewId);
            long screenGeneration = terminalViewGeneration;
            long stateVersion = ctx.stateVersion;
            long viewGeneration = ctx.serverViewGeneration;
            ServerScreenHost host = screenHost();
            Map<TargetStamp, ServerView> resident = Map.copyOf(serverViews);
            Async<TerminalReady> pending = Async.supplyAsync(() -> host.terminalAdmission(target))
                    .thenCompose(value -> value).thenApplyAsync(admission ->
                            new TerminalReady(admission, inst == null ? null : prepareServerView(host, target, admission, resident)));
            terminalAdmissions.put(viewId, pending);
            pending.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (closed || terminalViewGeneration != screenGeneration || terminalAdmissions.get(viewId) != pending || !hasTerminalView(viewId)
                            || terminalTargetGenerations.getOrDefault(viewId, 0L) != targetGeneration) return;
                    TabContext owner = tabContexts.values().stream().filter(candidate -> viewId.equals(contextViewIds.get(candidate))).findFirst().orElse(null);
                    Map.Entry<TabContext, DevelopmentTabState> side = developmentTabs.entrySet().stream()
                            .filter(entry -> viewId.equals(entry.getValue().remoteId) || viewId.equals(entry.getValue().localId)).findFirst().orElse(null);
                    DevelopmentTabState development = side == null ? null : side.getValue();
                    boolean local = development != null && viewId.equals(development.localId);
                    Object selectedTarget = development == null ? owner == null ? null : owner.instance == null ? owner.id : owner.instance
                            : local ? development.local : development.remote;
                    if (selectedTarget == null || !sameTab(selectedTarget, target)) return;
                    if (failure == null && value != null && value.view() != null && value.admission().available()) {
                        ServerView view = value.view();
                        ServerView residentView = serverViews.get(view.stamp());
                        if (owner != null && owner.serverViewGeneration != viewGeneration && residentView != null) view = residentView;
                        if (owner != null && owner.stateVersion != stateVersion && view.stamp().equals(owner.stateStamp)) {
                            view = new ServerView(view.target(), view.stamp(), view.server(), owner.observedState, view.capabilities());
                        }
                        serverViews.put(view.stamp(), view);
                    }
                    readyAdmissions.add(viewId);
                    TabContext receiving = owner;
                    boolean temporary = receiving == null;
                    if (temporary) {
                        receiving = new ServerTabStatusContext(inst, tabInfo);
                        receiving.mainContainer = side.getKey().mainContainer;
                        receiving.views.addAll(local ? development.localViews : development.remoteViews);
                        contextInfos.put(receiving, local ? development.localSession : development.remoteSession);
                    }
                    if (development != null) receiving.selectedViewIndex = local ? development.localView : development.remoteView;
                    contextViewIds.put(receiving, viewId);
                    TerminalSession initialized = initializeTabContext(receiving, tabInfo, inst, localId, statusPad);
                    if (temporary) {
                        contextViewIds.remove(receiving);
                        contextInfos.remove(receiving);
                    }
                    if (owner != null) contextInfos.put(owner, initialized);
                    if (development != null) {
                        List<ViewEntry> views = local ? development.localViews : development.remoteViews;
                        views.clear();
                        views.addAll(receiving.views);
                        if (local) development.localSession = initialized;
                        else development.remoteSession = initialized;
                        if (development.localActive == local) {
                            contextInfos.put(side.getKey(), initialized);
                            if (side.getKey() != receiving) {
                                side.getKey().clearViews();
                                side.getKey().views.addAll(views);
                            }
                            owner = side.getKey();
                            owner.selectedViewIndex = local ? development.localView : development.remoteView;
                        }
                    }
                    Runnable action = owner == null ? null : pendingLifecycle.remove(owner);
                    if (action != null && initialized != null) action.run();
                    if (owner != null && getActiveContext() == owner) {
                        TabsManager.Tab active = tabs().getActiveTab();
                        if (failure == null && initialized != null && active != null) onTabSelected(active);
                        else if (!owner.views.isEmpty()) onViewSwitched(owner, Math.clamp(owner.selectedViewIndex, 0, owner.views.size() - 1));
                    }
                    if (failure instanceof ControllerNativeRecovery.ActionRequired) watchTerminalRecovery();
                }));
            showTerminalMessage(ctx, viewId, "Connecting...");
            return null;
        }
        if (!request.isDone() || !readyAdmissions.contains(viewId)) {
            showTerminalMessage(ctx, viewId, "Connecting...");
            return null;
        }
        TerminalReady ready = request.failure() == null ? request.value() : null;
        TerminalObservation.Admission admission = ready == null ? null : ready.admission();
        if (admission == null || !admission.available()) {
            Throwable failure = request.failure();
            String reason = failure == null ? admission == null ? "Terminal Access Is Unavailable" : admission.reason() : message(failure);
            logTerminal("Terminal Admission Unavailable", ctx);
            if (failure != null) logTerminalFailure("Admission", ctx, failure);
            showTerminalMessage(ctx, viewId, reason, failure instanceof ControllerNativeRecovery.ActionRequired);
            return null;
        }
        terminalAdmissions.remove(viewId);
        readyAdmissions.remove(viewId);
        ViewLease previous = viewLeases.get(viewId);
        if (previous != null && (!previous.current() || !previous.observation().stamp().equals(admission.stamp()))) {
            previous.close();
            viewLeases.remove(viewId);
        }
        ViewLease lease = remotelyClient.getSessionManager().acquire(viewId, admission.stamp(), inst, localId);
        viewLeases.put(viewId, lease);
        TerminalSession info = lease.session();
        if (contextInfos.get(ctx) != info) {
            for (ViewEntry view : ctx.views) view.loadedToolbarWidgets().forEach(widget -> widget.setVisible(false));
            ctx.clearViews();
        }
        info.setHost(screenHost());
        try { lease.observation().bind(screenHost(), remotelyClient.getApiClient(), admission, lease); }
        catch (RuntimeException failure) {
            logTerminalFailure("Bind", ctx, failure);
            releaseSession(info);
            terminalAdmissions.put(viewId, Async.failed(failure));
            readyAdmissions.add(viewId);
            showTerminalMessage(ctx, viewId, message(failure));
            return null;
        }
        if (!lease.current()) {
            releaseSession(info);
            showTerminalMessage(ctx, viewId, "Terminal Access Is Unavailable");
            return null;
        }
        pruneServerViews();
        if (info.getTerminalWidget() != null) {
            bindImportOperation(info.getTerminalWidget(), knownServerView(ctx));
            info.setInstance(inst);
            bindSessionHost(info);
            if (ctx.views.isEmpty()) {
                ctx.addView(info.getTerminalWidget(), "terminal.png", "Terminal", null);
                ServerModels.ClientServerView server = knownServerView(ctx);
                if (server != null) {
                    addResourcesView(ctx, info, inst, server, statusPad);
                    addPlayersView(ctx, info, inst, statusPad);
                }
            }
            logTerminal("Terminal Admission Bound", ctx);
            return info;
        }
        try {
            ServerModels.ClientServerView server = knownServerView(ctx);
            TerminalWidget terminal = tabInfo instanceof NewTerminalTargetProvider.Shell shell
                    ? screenHost().createShellTerminal(shell, 5, 60, width - 10, height - 66, lease)
                    : server == null ? screenHost().createLocalTerminal(localId, 5, 60, width - 10, height - 66, lease)
                    : screenHost().createTerminal(remotelyClient.getApiClient(), server, localId, 5, 60,
                    width - 10, height - 66 - statusPad, ServerTerminalPlatform.guard(screenHost().terminalProvider(remotelyClient.getApiClient(), server), lease));
            if (terminal == null) throw new IllegalStateException("Terminal Attach Is Unavailable");
            terminal.entranceAnimationEnabled = false;
            info.setTerminalWidget(terminal);
            bindImportOperation(terminal, server);
            if (terminal instanceof ServerTerminal serverTerminal) {
                serverTerminal.ownMaintenance();
                serverTerminal.bindLease(lease, remotelyClient.getComposition().configManager());
            }
            lease.observation().refreshOutput();
            terminal.start();
            if (server != null) {
                setupTerminalListeners(inst, info);
            }
            screenHost().configureTerminalInput(remotelyClient.getApiClient(), server, terminal);
            if (ctx.views.isEmpty()) {
                ctx.addView(terminal, "terminal.png", "Terminal", null);
                if (server != null) {
                    addResourcesView(ctx, info, inst, server, statusPad);
                    addPlayersView(ctx, info, inst, statusPad);
                }
            }
            logTerminal("Terminal Admission Bound", ctx);
            return info;
        } catch (RuntimeException failure) {
            logTerminalFailure("Create", ctx, failure);
            releaseSession(info);
            terminalAdmissions.put(viewId, Async.failed(failure));
            readyAdmissions.add(viewId);
            showTerminalMessage(ctx, viewId, message(failure));
            return null;
        }
    }

    private ServerView knownView(TabContext context) {
        if (context == null || context.instance == null) return null;
        ViewId id = contextViewIds.get(context);
        ViewLease lease = viewLeases.get(id);
        if (lease == null || !lease.current()) return null;
        ServerView view = serverViews.get(lease.observation().stamp());
        return view != null && sameTab(view.target(), context.instance) ? view : null;
    }

    private ServerModels.ClientServerView knownServerView(TabContext context) {
        ServerView view = knownView(context);
        return view == null ? null : view.server();
    }

    private ServerUiCapabilityProvider knownCapabilities(TabContext context) {
        ServerView view = knownView(context);
        return view == null || view.capabilities() == null ? ServerUiCapabilityProvider.unavailable() : view.capabilities();
    }

    private ServerScreenHost.ServerState knownState(TabContext context) {
        ServerView view = knownView(context);
        return view == null || view.state() == null ? ServerScreenHost.ServerState.UNKNOWN : view.state();
    }

    private void pruneServerViews() {
        Set<TargetStamp> retained = new HashSet<>();
        for (ViewLease lease : viewLeases.values()) if (lease.current()) retained.add(lease.observation().stamp());
        for (Async<TerminalReady> request : terminalAdmissions.values()) {
            TerminalReady ready = request.getNow(null);
            if (ready != null && ready.admission() != null && ready.admission().available()) retained.add(ready.admission().stamp());
        }
        serverViews.keySet().removeIf(stamp -> !retained.contains(stamp));
    }

    private void refreshServerView(TabContext context) {
        refreshServerView(context, true);
    }

    private void refreshServerView(TabContext context, boolean refresh) {
        if (context == null || context.instance == null) return;
        context.serverViewDirty |= refresh;
        ViewId id = contextViewIds.get(context);
        ViewLease lease = viewLeases.get(id);
        if (lease == null || !lease.current()) return;
        Object target = context.instance;
        TargetStamp stamp = lease.observation().stamp();
        long generation = terminalViewGeneration;
        long targetGeneration = terminalTargetGenerations.getOrDefault(id, 0L);
        long request = ++context.serverViewGeneration;
        long stateVersion = context.stateVersion;
        ServerView resident = context.serverViewDirty ? null : knownView(context);
        ServerScreenHost host = screenHost();
        Async.supplyAsync(() -> {
            if (!lease.current()) throw new SecurityException("Terminal Target Authority Changed");
            ServerModels.ClientServerView server = resident == null ? host.serverView(target) : resident.server();
            ServerScreenHost.ServerState state = host.state(target);
            ServerUiCapabilityProvider capabilities = resident == null ? server == null ? null : host.capabilities(server) : resident.capabilities();
            if (!lease.current()) throw new SecurityException("Terminal Target Authority Changed");
            return new ServerView(target, stamp, server, state, capabilities);
        }).whenComplete((view, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || terminalViewGeneration != generation || context.serverViewGeneration != request
                    || terminalTargetGenerations.getOrDefault(id, 0L) != targetGeneration || context.instance != target
                    || contextViewIds.get(context) != id || viewLeases.get(id) != lease || !lease.current()
                    || !stamp.equals(lease.observation().stamp()) || !tabContexts.containsValue(context)) return;
            if (failure != null || view == null) return;
            ServerView next = view;
            if (context.stateVersion != stateVersion && stamp.equals(context.stateStamp)) {
                next = new ServerView(target, stamp, view.server(), context.observedState, view.capabilities());
            }
            serverViews.put(stamp, next);
            context.serverViewDirty = false;
            ServerModels.ClientServerView shared = next.server();
            if (CollaborationComposition.isGuest(target) && shared != null && !developmentTabs.containsKey(context)) {
                tabContexts.entrySet().stream().filter(entry -> entry.getValue() == context).findFirst().ifPresent(entry -> {
                    TabsManager.Tab tab = entry.getKey();
                    String name = shared.name;
                    if (name != null && !name.isBlank() && !Objects.equals(tab.getName(), name)) tab.setName(name);
                    Identifier icon = host.iconProvider().getQuickIconId(host.iconTarget(shared));
                    if (icon != null) tab.setIcon(icon);
                });
            }
            if (getActiveContext() == context) {
                bindCapabilityListener(context, next.server());
                onStateChanged(next.state(), false);
            }
        }));
    }

    private void addResourcesView(TabContext context, TerminalSession session, Object target, ServerModels.ClientServerView server, int statusPad) {
        ResourceContainerAdapter existing = session.getResourceContainer();
        if (existing != null) {
            List<AnimatedWidget> tools = existing.selectorsRow() == null ? List.of() : List.of(existing.selectorsRow());
            context.addView(existing.widget(), "resources.png", "Resources", tools);
            return;
        }
        ResourceContainerProvider provider = screenHost().resourceSearchProvider(target);
        if ((provider == null || !provider.supportsContainer()) && target != server) provider = screenHost().resourceSearchProvider(server);
        if (provider == null || !provider.supportsContainer()) return;
        ResourceContainerProvider source = provider;
        ViewEntry entry = new ViewEntry(() -> {
            ResourceContainerAdapter resources = session.getResourceContainer();
            if (resources == null) {
                resources = new CanonicalResourceContainerAdapter(new ResourceContainer(this, source, 5, 60, width - 10,
                        height - 66 - statusPad, InstanceResourceWidget::new, true));
                session.setResourceContainer(resources);
            }
            return resources.widget();
        }, "resources.png", "Resources", () -> {
            ResourceContainerAdapter resources = session.getResourceContainer();
            return resources == null || resources.selectorsRow() == null ? List.of() : List.of(resources.selectorsRow());
        });
        entry.resourceProvider = source;
        context.views.add(entry);
    }

    private ViewEntry resourceEntry(TabContext context) {
        if (context == null) return null;
        return context.views.stream().filter(view -> "Resources".equals(view.hint())).findFirst().orElse(null);
    }

    private void addPlayersView(TabContext context, TerminalSession session, Object target, int statusPad) {
        ServerUiCapabilityProvider provider = knownCapabilities(context);
        context.views.add(new ViewEntry(() -> {
            PlayersContainer players = session.getPlayersContainer();
            if (players == null) {
                players = new PlayersContainer(this, target, session.getTerminalWidget(), 5, 60,
                        width - 10, height - 66 - statusPad, provider);
                session.setPlayersContainer(players);
            }
            return players;
        }, "steve.png", "Players", () -> session.getPlayersContainer().toolbar()));
    }

    private void showTerminalMessage(TabContext context, ViewId viewId, String reason) {
        showTerminalMessage(context, viewId, reason, false);
    }

    private void showTerminalMessage(TabContext context, ViewId viewId, String reason, boolean reviewRecovery) {
        TerminalPlaceholder placeholder = terminalMessages.get(viewId);
        if (placeholder == null || placeholder.reviewRecovery != reviewRecovery) {
            placeholder = new TerminalPlaceholder(viewId, context.instance, reviewRecovery);
            terminalMessages.put(viewId, placeholder);
        }
        placeholder.message(reason);
        if (context.views.size() == 1 && context.views.getFirst().widget() == placeholder.widget) return;
        TerminalSession session = contextInfos.get(context);
        if (session != null && session.getResourceContainer() != null) session.getResourceContainer().setSelectorsVisible(false);
        for (ViewEntry view : context.views) view.loadedToolbarWidgets().forEach(widget -> widget.setVisible(false));
        if (getActiveContext() == context && viewSwitcher != null) {
            viewSwitcher.setVisible(false);
            viewSwitcher = null;
        }
        context.clearViews();
        context.addView(placeholder.widget, "terminal.png", "Terminal", null);
    }

    private boolean terminalMessageCurrent(ViewId viewId, TerminalPlaceholder expected) {
        if (closed) return false;
        TabContext context = getActiveContext();
        TerminalPlaceholder placeholder = terminalMessages.get(viewId);
        return context != null && placeholder == expected && viewId.equals(contextViewIds.get(context))
                && context.selectedViewIndex >= 0 && context.selectedViewIndex < context.views.size()
                && context.views.get(context.selectedViewIndex).widget() == placeholder.widget;
    }

    private final class TerminalPlaceholder {
        private final AnimatedWidget widget;
        private final ServerTerminalPlatform platform;
        private final boolean reviewRecovery;
        private ServerTerminalPlatform.Access failure;

        private TerminalPlaceholder(ViewId viewId, Object target, boolean reviewRecovery) {
            this.reviewRecovery = reviewRecovery;
            boolean guest = CollaborationComposition.isGuest(target);
            if (guest) {
                ServerModels.ClientServerView server = screenHost().serverView(target);
                platform = screenHost().terminalPlatform(remotelyClient.getApiClient(), server);
            } else platform = null;
            if (guest || reviewRecovery) {
                widget = new ServerTerminal.AccessView(() -> {
                    ServerTerminalPlatform.Access access = platform == null ? null : platform.access();
                    return access == null ? failure : access;
                }, () -> terminalMessageCurrent(viewId, this));
            } else {
                IconMessage message = new IconMessage(0, 0, 0, 0, "", "terminal.png");
                message.setCentered(true);
                widget = message;
            }
        }

        private void message(String reason) {
            if (widget instanceof IconMessage message) {
                if (!Objects.equals(message.getMessage(), reason)) message.setMessage(reason);
            } else if (failure == null || !Objects.equals(failure.message(), reason)) {
                failure = new ServerTerminalPlatform.Access(reason, Identifier.icon("terminal.png"), reviewRecovery ? "Review Recovery" : "",
                        reviewRecovery ? screenHost()::reviewLocalControllerRecovery : null);
            }
        }
    }

    private void bindSessionHost(TerminalSession info) {
        if (info.getResourceContainer() != null) info.getResourceContainer().setHost(this);
        if (info.getPlayersContainer() != null) info.getPlayersContainer().setHost(this);
    }

    private void setupTerminalListeners(Object inst, TerminalSession info) {
        if (info != null && info.current()) info.lease().observation().refreshOutput();
    }

    private PlayersContainer presentedPlayers;

    private void presentPlayers(PlayersContainer players) {
        if (presentedPlayers == players) return;
        if (presentedPlayers != null) presentedPlayers.setPresentedHost(null);
        presentedPlayers = players;
        if (players != null) players.setPresentedHost(screenHost());
    }

    protected void onViewChanged(TabContext context, ViewEntry activeView){
        if (context != null && getActiveContext() != context) return;
        if (pendingPack != null) {
            setHeaderSearch(activeView != null && activeView.widget() == packTerminal ? headerSearchMode : null);
            header().requestLayoutUpdate();
            return;
        }
        TerminalSession info = contextInfos.get(context);
        if (info != null && (!info.current() || info.getTerminalWidget() == null)) info = null;
        presentPlayers(activeView != null && activeView.widget() instanceof PlayersContainer players ? players : null);
        Object target = context == null ? null : context.instance;
        ServerModels.ClientServerView serverView = knownServerView(context);
        boolean server = info != null && !info.isLocalTerminalMode() && serverView != null;
        if (server) {
            screenHost().application().setServerActivity(context.instance, viewName(activeView));
        } else if (info != null) {
            screenHost().application().setLocalTerminalActivity();
        }
        if (context != null && !ScreenManager.getInstance().presentationActive()) {
            presentationDirty = true;
            return;
        }
        boolean panel = server && screenHost().isPanel(context.instance);
        DevelopmentTabState development = developmentTabs.get(context);
        boolean developmentAvailable = development != null || server && !CollaborationComposition.isGuest(target) && screenHost().supportsDevelopment(target);
        CollaborationGuestTarget guest = screenHost().collaborationGuest(target);
        ServerModels.ClientServerView toolsServer = guest == null ? serverView : guest.view();
        ServerUiCapabilityProvider toolsCapabilities = guest == null ? knownCapabilities(context) : guest.capabilities();
        boolean sharedResources = guest != null && guest.active() && guest.controllerAvailable()
                && guest.capabilities().action("content.inventory").available();
        if (info != null && sharedResources && resourceEntry(context) == null) {
            addResourcesView(context, info, target, toolsServer, 15);
            if (resourceEntry(context) != null) showViewSwitcher(context);
        }
        header().setButtonVisible("steve.png", server && !screenHost().collaborationResourceId(target).isBlank());
        header().setButtonVisible("history.png", target != null && recoveryActionAvailable(detailsTarget(target)));
        header().setButtonVisible("ReSync.png", (server || guest != null) && serverActionAvailable(toolsServer, ServerScreenHost.Action.RESYNC_STUDIO));
        header().setButtonVisible("map.png", toolsServer != null && screenHost().serverActionAvailability(toolsServer, ServerScreenHost.Action.WORLD).available());
        header().setButtonVisible("explorer.png", toolsServer != null && serverActionAvailable(toolsServer, ServerScreenHost.Action.FILE_EXPLORER)
                && toolsCapabilities.availability(toolsServer, ServerUiCapabilityProvider.Capability.FILES).available());
        header().setButtonVisible("edit.png", serverActionAvailable(toolsServer, ServerScreenHost.Action.SERVER_CONFIGURATION));
        header().setButtonVisible("merge.png", !panel && developmentAvailable && (development != null || serverActionAvailable(serverView, ServerScreenHost.Action.DEVELOPMENT)));
        if (context != null) bindCapabilityListener(context, serverView);
        if (server) showProxy(context, info);
        else {
            closeProxyObservation();
            applyProxyButtons(null);
        }
        if (developmentModeToggle != null) {
            developmentModeToggle.setVisible(developmentTabs.containsKey(context));
            if (development != null) updateDevelopmentModeToggle(development.localActive);
        }
        boolean resourceView = info != null && info.getResourceContainer() != null && activeView != null
                && info.getResourceContainer().widget() == activeView.widget();
        header().setButtonVisible("resources.png", info != null && (guest == null ? server : sharedResources) && resourceEntry(context) != null);
        boolean resourceUpdates = resourceView && info.getResourceContainer().capability(ResourceContainerAdapter.CAPABILITY_UPDATE_SELECTION).available();
        header().setButtonVisible("download.png", resourceUpdates);
        if (info != null && info.getResourceContainer() != null) {
            info.getResourceContainer().setSelectorsVisible(resourceView);
            if (resourceView) info.getResourceContainer().ensureSelectorsSynced();
            if (!resourceView) info.getResourceContainer().resetLoadingState();
        }
        updateStartButton(context, info);
        if (activeView == null || info == null) {
            if (context instanceof ServerTabStatusContext status) {
                status.invalidateMetricsRequest();
                if (context.metrics != null) clearStatusMetrics(context, status);
            }
            setHeaderSearch(null);
            header().requestLayoutUpdate();
            return;
        }
        ResourceContainerAdapter resources = info.getResourceContainer();
        if (resources != null && resources.widget() == activeView.widget()) {
            setHeaderSearch(resourcesSearchMode);
            if (header().searchBox != null) resources.search(header().searchBox.getText());
            resources.setSelectorsVisible(true);
            resources.loadResources();
        } else if (activeView.widget() instanceof TerminalWidget) {
            String query = header().searchBox == null ? "" : header().searchBox.getText();
            setHeaderSearch(headerSearchMode);
            headerSearchMode.search(query);
        } else if (info.getPlayersContainer() != null && info.getPlayersContainer() == activeView.widget()) {
            setHeaderSearch(playersSearchMode);
            if (header().searchBox != null) info.getPlayersContainer().search(header().searchBox.getText());
        } else {
            setHeaderSearch(null);
        }
        header().requestLayoutUpdate();
    }

    private boolean serverActionAvailable(ServerModels.ClientServerView server, ServerScreenHost.Action action) {
        if (server == null || !screenHost().supports(action)) return false;
        return screenHost().serverActionAvailability(server, action).available();
    }

    private void setHeaderSearch(SearchMode mode) {
        header().setSearchMode(mode == null ? headerSearchMode : mode, mode != null);
        if (header().searchBox == null) return;
        header().searchBox.setVisible(mode != null);
        header().searchBox.setActive(mode != null);
        if (mode == null) header().searchBox.setFocused(false);
    }

    protected void onTabSelected(TabsManager.Tab tab){
        if (tab == null) return;
        closeServerRecovery();
        for (TerminalSession session : contextInfos.values()) {
            if (session != null && session.getResourceContainer() != null) {
                session.getResourceContainer().setSelectorsVisible(false);
            }
        }
        for (TabContext candidate : tabContexts.values()) {
            if (candidate instanceof ServerTabStatusContext statusContext) statusContext.invalidateMetricsRequest();
            for (ViewEntry view : candidate.views) {
                view.loadedToolbarWidgets().forEach(widget -> widget.setVisible(false));
            }
        }
        TabContext context = tabContexts.get(tab);
        if (context == null) return;

        if (instance != null && instance != context.instance) {
            CollaborationGuestTarget previous = screenHost().collaborationGuest(instance);
            if (previous != null && previous != screenHost().collaborationGuest(context.instance)) {
                CollaborationComposition.dismissWorldPicker(this, previous);
            }
        }
        if (instance != null) screenHost().removeStateListener(instance, stateListener);
        long binding = ++stateGeneration;
        if (viewSwitcher != null && viewSwitcher != context.viewSwitcher) {
            viewSwitcher.setVisible(false);
            viewSwitcher = null;
        }

        instance = context.instance;
        screenRoute(instance == null ? null : new ScreenRoute(instance, "details", currentViewName(context)));
        setActiveContainer(context.mainContainer);
        ViewId viewId = contextViewIds.get(context);
        Async<TerminalReady> failed = terminalAdmissions.get(viewId);
        if (failed != null && readyAdmissions.contains(viewId) && failed.isDone() && failed.failure() != null) {
            terminalAdmissions.remove(viewId);
            readyAdmissions.remove(viewId);
        }
        if (context.instance != null) bindCapabilityListener(context, knownServerView(context));
        TerminalSession info = initializeTabContext(context);
        if (!collaborationInitialCurrent.getAsBoolean() || collaborationInitialOpened != null && collaborationInitialOpened.isCancelled()) clearCollaborationInitialView();
        if (!collaborationInitialView.isBlank() && sameInstance(context.instance, collaborationInitialTarget)) {
            int initialView = viewIndex(context.views, collaborationInitialView);
            if (initialView >= 0) {
                context.selectedViewIndex = initialView;
            }
        }
        if (context.instance != null) {
            Object target = context.instance;
            long generation = terminalViewGeneration;
            stateListener = newState -> queueState(context, target, generation, binding, newState, true);
            screenHost().addStateListener(context.instance, stateListener);
            screenHost().setViewContext(detailsTarget(context.instance).id());
            if (knownView(context) != null) onStateChanged(knownState(context), false);
            refreshServerView(context, false);
            screenHost().onServerTabSelected(context.instance);
        } else if (info != null) {
            screenHost().setViewContext(info.getLocalTerminalId());
        }

        showViewSwitcher(context);
        if (context.views.isEmpty()) {
            onViewChanged(context, null);
            updatePositions();
        } else {
            onViewSwitched(context, context.selectedViewIndex);
        }

        setSavedTabIndex(tabs().getActiveTabIndex());
        applyStatusBarForActiveTab();
        refreshResourcePool();
        if (developmentPanel != null) {
            DevelopmentTabState development = developmentTabs.get(context);
            if (development == null) developmentPanel.activeServerChanged(context.instance);
            else developmentPanel.developmentModeChanged(development.remote, development.local, development.localActive);
        }
        persistBrowserViewContext(context);
        persistTerminalState();
    }

    private void showViewSwitcher(TabContext context) {
        if (context.views.size() < 2) {
            if (viewSwitcher != null) viewSwitcher.setVisible(false);
            viewSwitcher = null;
            return;
        }
        if (context.viewSwitcher == null) {
            context.viewSwitcher = new ViewSwitcherWidget(this, context.mainContainer);
            context.viewSwitcher.setOnChange(selected -> onViewSwitched(context, selected));
        }
        viewSwitcher = context.viewSwitcher;
        if (!context.switcherViews.equals(context.views)) {
            context.switcherViews = List.copyOf(context.views);
            viewSwitcher.replaceViews(context.switcherViews.stream()
                    .map(view -> new ViewSwitcherWidget.View(view.icon(), view.hint(), () -> view.isLoaded() ? view.widget() : context.mainContainer))
                    .toList());
        }
        if (viewSwitcher.getWidget() == null) viewSwitcher.build();
        viewSwitcher.getWidget().setCurrentIndex(Math.clamp(context.selectedViewIndex, 0, context.views.size() - 1));
        viewSwitcher.setVisible(true);
        refreshCollaborationViews();
    }

    private void removeViewSwitcher(TabContext context) {
        if (context.viewSwitcher == null) return;
        if (viewSwitcher == context.viewSwitcher) viewSwitcher = null;
        context.viewSwitcher.cleanup();
        context.viewSwitcher = null;
        context.switcherViews = List.of();
    }

    private void refreshResourcePool() {
        activePoolAllocation = null;
        activePoolProgress = null;
        if (resourcePoolButton != null) {
            resourcePoolButton.setVisible(false);
        }
        TabContext context = getActiveContext();
        if (resourcePoolController != null && screenHost().accountIdentity().authenticated()
                && screenHost().managerAction(ServerScreenHost.Action.RESOURCES, context == null ? null : context.instance).available()) {
            resourcePoolController.refresh();
        }
    }

    private void applyResourcePool(ResourcePoolController.Snapshot snapshot) {
        if (closed || resourcePoolButton == null) {
            return;
        }
        TabContext context = getActiveContext();
        String serverId = context == null || context.instance == null ? "" : detailsTarget(context.instance).id();
        ResourcePoolModels.Allocation found = null;
        ResourcePoolModels.Progress progress = null;
        for (ResourcePoolController.PoolView pool : snapshot.pools()) {
            for (ResourcePoolModels.Allocation allocation : pool.allocations()) {
                if (!allocation.serverId().equals(serverId)) {
                    continue;
                }
                found = allocation;
                progress = allocation.currentRequestId() == null
                        ? pool.progress().values().stream().filter(value -> value.operation().serverId().equals(serverId))
                        .findFirst().orElse(null) : pool.progress().get(allocation.currentRequestId());
                break;
            }
            if (found != null) {
                break;
            }
        }
        activePoolAllocation = found;
        activePoolProgress = progress;
        resourcePoolButton.setVisible(found != null);
        if (found != null) {
            boolean pendingRestart = poolPendingRestart(found);
            String hint = found.serverState() != ResourcePoolModels.ServerState.ACTIVE
                    ? ResourcePoolController.lifecycleMessage(found)
                    : pendingRestart ? "Pool Resources • Pending Restart" : "Pool Resources • " + poolTitle(found.state().name());
            if (progress != null) {
                hint += " • " + poolTitle(progress.operation().state().name());
            }
            resourcePoolButton.setHint(hint);
        }
    }

    private void showResourcePool() {
        ResourcePoolModels.Allocation allocation = activePoolAllocation;
        if (allocation == null) {
            return;
        }
        PopupWidget[] popup = new PopupWidget[1];
        PopupWidget.Builder builder = new PopupWidget.Builder("Pool Resources").width(380)
                .onClose(() -> popup[0].hide());
        if (allocation.serverState() != ResourcePoolModels.ServerState.ACTIVE) {
            builder.addRow(poolDetail("Server", ResourcePoolController.lifecycleMessage(allocation)));
        }
        builder.addRow(poolDetail("Desired", poolCompute(allocation.desired())));
        builder.addRow(poolDetail("Reserved", poolCompute(allocation.reserved())));
        builder.addRow(poolDetail("Effective", poolCompute(allocation.effective())));
        boolean cleanupPending = allocation.state() == ResourcePoolModels.AllocationState.DISABLED
                && "0".equals(allocation.retained().diskMiB()) && !"0".equals(allocation.retained().backupMiB());
        builder.addRow(cleanupPending ? poolDetail("Storage", "Backups Awaiting Cleanup")
                : poolDetail("Disk", allocation.retained().diskMiB() + " MiB • Server Files And Backups Share This Limit"));
        if (poolPendingRestart(allocation)) {
            builder.addRow(poolDetail("Restart", "Pending Restart Keeps Reserved Compute"));
        }
        if (activePoolProgress != null) {
            builder.addRow(poolDetail("Progress", poolProgress(activePoolProgress)));
        }
        if (allocation.editable() && allocation.state() == ResourcePoolModels.AllocationState.ACTIVE) {
            builder.addTitleAction("Disable", () -> {
                popup[0].hide();
                disablePoolResources(allocation);
            }, "Disable Pool Resources", PopupWidget.TitleActionRole.DESTRUCTIVE);
        }
        popup[0] = builder.build();
        popup[0].setX((width - popup[0].getWidth()) / 2);
        popup[0].setY((height - popup[0].getHeight()) / 2);
        addDrawableChild(popup[0]);
        popup[0].show();
    }

    private PopupWidget.PopupRow poolDetail(String name, String value) {
        AnimatedButton detail = new AnimatedButton.Builder().size(260, 22).label(value)
                .accentType(ThemeManager.getAccent("calm")).build();
        return new PopupWidget.PopupRow.Builder(name, detail).contentWidth().build();
    }

    private void disablePoolResources(ResourcePoolModels.Allocation allocation) {
        Notification notice = new Notification.Builder().message("Submitting Disable").description(allocation.serverId())
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        resourcePoolController.disable(allocation).whenComplete((progress, failure) -> screenHost().application().execute(() -> {
            if (failure != null) {
                notice.update().message("Disable Needs Attention").description(ResourcePoolController.message(failure)).cause(failure)
                        .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                resourcePoolController.refresh();
                return;
            }
            boolean settled = progress.operation().state() == ResourcePoolModels.OperationState.SETTLED;
            boolean review = progress.operation().state() == ResourcePoolModels.OperationState.UNKNOWN
                    || progress.hosting() != null && progress.hosting().state() == ResourcePoolModels.HostingState.NEEDS_REVIEW;
            notice.update().message(review ? "Disable Needs Review" : settled ? "Resources Disabled" : "Disable Submitted")
                    .description(review && progress.hosting() != null && progress.hosting().reason() != null
                            ? progress.hosting().reason() : settled ? allocation.serverId() : "Resources Stay Reserved Until Disable Settles")
                    .type(review ? Notification.Type.WARN : settled ? Notification.Type.SUCCESS : Notification.Type.INFO)
                    .loading(false).autoSlideOut(true).commit();
            resourcePoolController.refresh();
        }));
    }

    private static String poolCompute(ResourcePoolModels.Compute compute) {
        return compute.ramMiB() + " MiB RAM / " + compute.cpuQuotaPercent() + "% CPU";
    }

    private static boolean poolPendingRestart(ResourcePoolModels.Allocation allocation) {
        return allocation.state() == ResourcePoolModels.AllocationState.ACTIVE
                && (!allocation.desired().ramMiB().equals(allocation.effective().ramMiB())
                || !allocation.desired().cpuQuotaPercent().equals(allocation.effective().cpuQuotaPercent()));
    }

    private static String poolProgress(ResourcePoolModels.Progress progress) {
        String value = poolTitle(progress.operation().state().name());
        if (progress.hosting() != null) {
            value += " • " + poolTitle(progress.hosting().state().name());
            if (progress.hosting().reason() != null && !progress.hosting().reason().isBlank()) {
                value += " • " + progress.hosting().reason();
            }
        }
        return value;
    }

    private static String poolTitle(String value) {
        StringBuilder result = new StringBuilder();
        for (String word : value.toLowerCase(Locale.ROOT).split("_")) {
            if (!result.isEmpty()) result.append(' ');
            result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return result.toString();
    }

    private void onTabClosed(TabsManager.Tab tab){
        TabContext context = tabContexts.remove(tab);
        if (context == null) return;
        CollaborationComposition.dismissWorldPicker(this, screenHost().collaborationGuest(context.instance));
        removeViewSwitcher(context);
        if (proxyContext == context) closeProxyObservation();
        ReLog.logger(LogTypes.USER_INTERFACE).component(ServerDetailsScreen.class)
                .with("view", Objects.toString(contextViewIds.get(context), "")).with("guest", CollaborationComposition.isGuest(context.instance))
                .with("remainingTabs", tabContexts.size()).debug("Terminal Tab Closed");
        pendingLifecycle.remove(context);
        if (sameInstance(context.instance, collaborationInitialTarget)) clearCollaborationInitialView();
        if (context instanceof ServerTabStatusContext statusContext) statusContext.invalidateMetricsRequest();
        if (serverHealthPopupContext == context) hideServerHealthPopup();
        cleanupTarget(context.instance);
        clearPerServerState(context.instance);
        if (context.capabilityProvider != null && context.capabilityListener != null) {
            context.capabilityProvider.removeCapabilityListener(context.capabilityListener);
        }
        TerminalSession info = contextInfos.remove(context);
        ViewId viewId = contextViewIds.remove(context);
        if (viewId != null) terminalAdmissions.remove(viewId);
        if (viewId != null) readyAdmissions.remove(viewId);
        if (viewId != null) terminalMessages.remove(viewId);
        if (viewId != null) terminalTargetGenerations.remove(viewId);
        if (viewId != null) viewIds.values().removeIf(id -> id.equals(viewId));
        if (info != null && remotelyClient != null) releaseSession(info);
        DevelopmentTabState development = developmentTabs.remove(context);
        if (development != null) {
            viewIds.values().removeIf(id -> id.equals(development.remoteId) || id.equals(development.localId));
            terminalAdmissions.remove(development.remoteId);
            terminalAdmissions.remove(development.localId);
            readyAdmissions.remove(development.remoteId);
            readyAdmissions.remove(development.localId);
            terminalMessages.remove(development.remoteId);
            terminalMessages.remove(development.localId);
            terminalTargetGenerations.remove(development.remoteId);
            terminalTargetGenerations.remove(development.localId);
            cleanupTarget(development.remote);
            cleanupTarget(development.local);
            clearPerServerState(development.remote);
            clearPerServerState(development.local);
            if (remotelyClient != null) {
                if (development.remoteSession != null && development.remoteSession != info) releaseSession(development.remoteSession);
                if (development.localSession != null && development.localSession != info) releaseSession(development.localSession);
            }
        }
        disconnectClosedTerminal(context.instance);
        if (development != null) {
            disconnectClosedTerminal(development.remote);
            disconnectClosedTerminal(development.local);
        }
        pruneServerViews();
        statusContexts.remove(tab);
        syncTabStoreFromTabs();
        if (tabs().getTabs().isEmpty()) {
            screenHost().application().execute(() -> {
                if (closed || !tabs().getTabs().isEmpty()) return;
                ScreenManager screens = ScreenManager.getInstance();
                if (isDesktopWindow() || screens.isScreenActive(this)) closeScreen();
                else screens.discardHistoryScreen(this);
            });
        }
        else {
            setSavedTabIndex(tabs().getActiveTabIndex());
            persistBrowserViewContext(getActiveContext());
        }
    }

    private void bindCapabilityListener(TabContext context, ServerModels.ClientServerView server) {
        CollaborationGuestTarget shared = screenHost().collaborationGuest(context.instance);
        ServerUiCapabilityProvider provider = shared != null ? shared.capabilities() : server == null ? null : knownCapabilities(context);
        ServerModels.ClientServerView observed = shared == null ? server : shared.view();
        if (context.capabilityProvider == provider) return;
        if (context.capabilityProvider != null && context.capabilityListener != null) {
            context.capabilityProvider.removeCapabilityListener(context.capabilityListener);
        }
        context.capabilityProvider = provider;
        context.capabilityListener = null;
        if (provider == null) return;
        Runnable listener = () -> screenHost().application().execute(() -> {
            if (closed || !tabContexts.containsValue(context) || context.capabilityProvider != provider) return;
            refreshServerView(context);
            TerminalSession session = contextInfos.get(context);
            CollaborationGuestTarget guest = screenHost().collaborationGuest(context.instance);
            if (session == null || !session.current()) {
                boolean admitted = provider.admittedObservation(observed).filter(value -> value.inventory().action("console.terminal").supported()).isPresent();
                if (admitted || guest != null && guest.active()) refreshTerminalViews(true);
            }
            if (proxyContext == context && guest != null && context.proxyView != null
                    && (context.proxyView.key() != null) != (guest.controllerAvailable() && guest.capabilities().action("proxy.status").available())) {
                closeProxyObservation();
            }
            ViewEntry active = context.views.isEmpty() ? null
                    : context.views.get(Math.clamp(context.selectedViewIndex, 0, context.views.size() - 1));
            onViewChanged(context, active);
            if (context instanceof ServerTabStatusContext status) {
                status.capabilitiesChanged();
                if (context == getActiveContext()) refreshActiveStatusBarResources();
            }
        });
        context.capabilityListener = listener;
        provider.addCapabilityListener(listener);
    }

    private void showTabContextMenu(TabsManager.Tab tab, ReMouseEvent event) {
        tabs().menu(tab)
            .closeActions()
            .action("Close All Tabs", "close.png", () -> tabs().closeTabs(tabs().getTabView()), "Close All Tabs")
            .separator()
            .renameAction("Rename Tab", "edit.png", "Rename Tab")
            .show(event.x(), event.y());
    }

    private void onTabRenamed(TabsManager.Tab tab){
        TabContext context = tab == null ? null : tabContexts.get(tab);
        if (context == null || context.instance == null) return;
        DevelopmentTabState development = developmentTabs.get(context);
        Object target = development == null ? context.instance : development.remote;
        String previousName = detailsTarget(target).name();
        String name = tab.getName();
        CollaborationGuestTarget guest = screenHost().collaborationGuest(target);
        (guest == null ? screenHost().renameInstance(target, name) : guest.rename(name))
                .whenComplete((ignored, failure) -> {
                    screenHost().application().execute(() -> {
                        if (tabContexts.get(tab) == context) {
                            if (failure != null) tab.setName(previousName);
                            else if (guest != null && guest.active()) tab.setName(guest.name());
                            persistTerminalState();
                        }
                        if (failure != null) host().notify("Rename Failed", message(failure), ReSyncNotificationLevel.WARN, failure);
                    });
                });
        persistTerminalState();
    }

    private void onTabsReordered(List<TabsManager.Tab> newOrder) {
        syncTabStoreFromTabs(newOrder);
        setSavedTabIndex(tabs().getActiveTabIndex());
        persistBrowserViewContext(getActiveContext());
    }

    private void syncTabStoreFromTabs() {
        syncTabStoreFromTabs(tabs().getTabs());
    }

    private void syncTabStoreFromTabs(List<TabsManager.Tab> tabOrder) {
        List<Object> newTabOrder = new ArrayList<>();
        for (TabsManager.Tab tab : tabOrder) {
            TabContext context = tabContexts.get(tab);
            if (context != null) {
                DevelopmentTabState development = developmentTabs.get(context);
                newTabOrder.add(development != null ? development.remote : context.instance != null ? context.instance : context.id);
            }
        }
        List<Object> tabStore = getTabStore();
        tabStore.clear();
        tabStore.addAll(newTabOrder);
        persistTerminalState();
    }

    private void persistTerminalState() {
        NewTerminalTargetProvider provider = screenHost().newTerminalTargetProvider();
        List<NewTerminalTargetProvider.Tab> persisted = new ArrayList<>();
        for (TabsManager.Tab tab : tabs().getTabs()) {
            TabContext context = tabContexts.get(tab);
            if (context == null) continue;
            DevelopmentTabState development = developmentTabs.get(context);
            Object target = development != null ? development.remote : context.instance != null ? context.instance : context.id;
            if (target != null && provider.supports(target)) persisted.add(new NewTerminalTargetProvider.Tab(target, tab.getName()));
        }
        provider.persist(new NewTerminalTargetProvider.State(persisted, tabs().getActiveTabIndex()));
    }

    private enum ProxyChange { START, STOP }

    private record ProxyView(String key, ControllerProxySettings.Status status) { }

    private static String reProxyKey(ServerScreenHost host, Object instance) {
        if (instance == null) return null;
        ReProxyTarget target = host.reProxyTarget(instance);
        if (target != null) return target.key();
        return host.managedReProxy(instance) ? "managed:" + System.identityHashCode(instance) : null;
    }

    private void showProxy(TabContext context, TerminalSession session) {
        if (proxySuspended) return;
        TargetStamp stamp = session.lease().observation().stamp();
        if (context.proxyTarget != context.instance || context.proxySession != session || !Objects.equals(context.proxyStamp, stamp)) {
            closeProxyObservation();
            if (context.proxyView != null && context.proxyView.status() != null && !context.proxyView.status().address().isBlank()
                    && context instanceof ServerTabStatusContext bar) bar.proxyAddressChanged("");
            context.proxyTarget = context.instance;
            context.proxySession = session;
            context.proxyStamp = stamp;
            context.proxyView = null;
        }
        if (proxyContext != context) {
            closeProxyObservation();
            proxyContext = context;
            loadProxy(context, session);
        }
        applyProxyButtons(context.proxyView);
    }

    private void closeProxyObservation() {
        if (proxyContext != null) {
            proxyBinding++;
            proxyContext = null;
        }
        if (proxyObservation != null) {
            try { proxyObservation.close(); } catch (Exception ignored) { }
            proxyObservation = null;
        }
    }

    private boolean currentProxy(TabContext context, TerminalSession session, Object target, TargetStamp stamp) {
        return !closed && proxyContext == context && getActiveContext() == context && context.instance == target
                && contextInfos.get(context) == session && session.current() && stamp.equals(session.lease().observation().stamp());
    }

    private void loadProxy(TabContext context, TerminalSession session) {
        Object target = context.proxyTarget;
        TargetStamp stamp = context.proxyStamp;
        long binding = proxyBinding;
        ServerScreenHost host = screenHost();
        Async.supplyAsync(() -> {
            String key = reProxyKey(host, target);
            return key != null && host.supportsReProxy(target) ? key : null;
        }).whenComplete((key, failure) -> host.application().execute(() -> {
            if (binding != proxyBinding || !currentProxy(context, session, target, stamp)) return;
            if (key != null) {
                proxyObservation = host.observeReProxy(target, () -> host.application().execute(() -> {
                    if (binding == proxyBinding && currentProxy(context, session, target, stamp)) applyProxyStatus(context, key, host.reProxyStatus(target));
                }));
            }
            applyProxyStatus(context, key, key == null ? null : host.reProxyStatus(target));
            if (key != null && !proxyChanges.containsKey(key)) refreshProxy(context, key);
        }));
    }

    private void refreshProxy(TabContext context, String key) {
        Object target = context.proxyTarget;
        TerminalSession session = context.proxySession;
        TargetStamp stamp = context.proxyStamp;
        long binding = proxyBinding;
        ServerScreenHost host = screenHost();
        host.refreshReProxy(target, () -> host.application().execute(() -> {
            if (binding == proxyBinding && currentProxy(context, session, target, stamp) && context.proxyView != null
                    && key.equals(context.proxyView.key())) applyProxyStatus(context, key, host.reProxyStatus(target));
        }));
    }

    private void applyProxyStatus(TabContext context, String key, ControllerProxySettings.Status status) {
        ProxyView previous = context.proxyView;
        ProxyView next = new ProxyView(key, status);
        if (next.equals(previous)) return;
        context.proxyView = next;
        applyProxyButtons(context.proxyView);
        String oldAddress = previous == null || previous.status() == null ? "" : previous.status().address();
        String address = status == null ? "" : status.address();
        if (!oldAddress.equals(address) && context instanceof ServerTabStatusContext bar) bar.proxyAddressChanged(address);
    }

    private void refreshActiveProxy() {
        if (!ScreenManager.getInstance().presentationActive()) {
            presentationDirty = true;
            return;
        }
        TabContext context = getActiveContext();
        TerminalSession session = context == null ? null : contextInfos.get(context);
        if (session != null && session.current() && session.getTerminalWidget() != null
                && !session.isLocalTerminalMode() && knownServerView(context) != null) showProxy(context, session);
    }

    private IconButton addProxyProgress(String icon, String hint) {
        IconButton button = new IconButton.Builder().identifier(Identifier.animatedIcon(icon)).hint(hint).size(18, 18).active(false).build();
        button.setVisible(false);
        header().addLeft(button);
        return button;
    }

    private void applyProxyButtons(ProxyView view) {
        if (reProxyStartButton == null || reProxyStartProgress == null || reProxyStopProgress == null) return;
        String key = view == null ? null : view.key();
        boolean available = key != null && view.status() != null;
        boolean enabled = available && view.status().enabled();
        ProxyChange change = available ? proxyChanges.get(key) : null;
        header().setButtonVisible(reProxyStartButton, available && change == null && !enabled);
        header().setButtonVisible(reProxyStartProgress, change == ProxyChange.START);
        header().setButtonVisible(reProxyStopProgress, change == ProxyChange.STOP);
        header().setButtonVisible("closeReverse.png", available && change == null && enabled);
    }

    private void startReProxy(TabContext context) {
        String key = context.proxyView == null ? null : context.proxyView.key();
        if (key == null || proxyChanges.containsKey(key)) return;
        Object target = context.instance;
        ReProxyAddresses addresses = screenHost().reProxyAddresses(target);
        if (addresses == null) {
            changeReProxy(context, true);
            return;
        }
        proxyChanges.put(key, ProxyChange.START);
        applyProxyButtons(context.proxyView);
        Async<Void> data = addresses.refresh();
        data.whenComplete((ignored, failure) -> screenHost().application().execute(() -> {
            if (closed || proxyContext != context || context.instance != target) {
                proxyChanges.remove(key);
                addresses.close();
                return;
            }
            String address = failure == null ? addresses.current() : "";
            if (!address.isBlank()) {
                followReProxy(context, target, key, addresses.use(address, true));
            } else {
                proxyChanges.remove(key);
                applyProxyButtons(context.proxyView);
                ReProxyPicker.show(this, reProxyStartButton, addresses, data, true, request -> followReProxy(context, target, key, request));
            }
        }));
    }

    private void followReProxy(TabContext context, Object target, String key, Async<Void> request) {
        proxyChanges.put(key, ProxyChange.START);
        if (proxyContext == context && context.instance == target) applyProxyButtons(context.proxyView);
        request.whenComplete((ignored, failure) -> screenHost().application().execute(() -> {
            finishReProxyChange(context, target, key);
            if (closed) return;
            boolean cancelled = false;
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) if (cause instanceof Async.Cancellation) cancelled = true;
            if (failure != null && !cancelled) reProxyFailure(failure);
        }));
    }

    private void stopReProxy(TabContext context) {
        changeReProxy(context, false);
    }

    private void changeReProxy(TabContext context, boolean enabled) {
        String key = context.proxyView == null ? null : context.proxyView.key();
        if (key == null || proxyChanges.putIfAbsent(key, enabled ? ProxyChange.START : ProxyChange.STOP) != null) return;
        Object target = context.instance;
        applyProxyButtons(context.proxyView);
        Runnable done = () -> screenHost().application().execute(() -> finishReProxyChange(context, target, key));
        if (enabled) screenHost().startReProxy(target, done);
        else screenHost().stopReProxy(target, done);
    }

    private void finishReProxyChange(TabContext context, Object target, String key) {
        ServerScreenHost host = screenHost();
        if (proxyChanges.get(key) == ProxyChange.STOP && host.managedReProxy(target)
                && currentProxy(context, context.proxySession, target, context.proxyStamp) && host.reProxyStatus(target).enabled()) {
            host.refreshReProxy(target, () -> host.application().execute(() -> applyReProxyChange(context, target, key)));
            return;
        }
        applyReProxyChange(context, target, key);
    }

    private void applyReProxyChange(TabContext context, Object target, String key) {
        ProxyChange change = proxyChanges.remove(key);
        if (currentProxy(context, context.proxySession, target, context.proxyStamp)
                && context.proxyView != null && key.equals(context.proxyView.key())) {
            ControllerProxySettings.Status status = screenHost().reProxyStatus(target);
            if (Objects.equals(context.proxyView.status(), status)) applyProxyButtons(context.proxyView);
            else applyProxyStatus(context, key, status);
            if (change == ProxyChange.START) refreshProxy(context, key);
        } else if (proxyContext != null) applyProxyButtons(proxyContext.proxyView);
    }

    private void reProxyFailure(Throwable failure) {
        screenHost().application().notify("ReProxy Connection Failed", ReProxyManager.failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
    }

    private void showTerminalTargets() {
        hideTerminalTargets();
        long generation = ++terminalSelectorGeneration;
        String localHint = screenHost().newTerminalTargetProvider().supports("local")
                ? "Open A Shell On This PC" : "Local Terminals Require A Connected Desktop Host";
        ItemSelectorWidget.Builder builder = new ItemSelectorWidget.Builder(this)
                .size(Math.min(300, Math.max(210, width - 20)), 240)
                .entryHeight(18)
                .searchPlaceholder("Search Terminals")
                .emptyMessage("No Terminals")
                .onClose(this::hideTerminalTargets)
                .beginBatch();
        builder.addSectionHeader("Local")
                .addItem("Local Terminal", "terminal.png", localHint, "local terminal shell", this::addNewTerminalTab)
                .addSectionHeader("Remote Hosts")
                .addItem("Loading Hosts", null);
        ItemSelectorWidget selector = builder.endBatch().build();
        terminalTargetSelector = selector;
        addDrawableChild(selector);
        SquareButtonWidget plus = tabs().getPlusButton();
        selector.show(Math.min(plus.getX() + plus.getWidth() + 4, Math.max(4, width - selector.getWidth() - 4)),
                plus.getY() + plus.getHeight() + 4);
        List<FileExplorerProviders.Root> serverRoots = FileExplorerProviders.serverRoots();
        Async<List<ServerModels.ClientServerView>> serversRequest = screenHost().restudioServers();
        terminalServersRequest = serversRequest;
        Async<List<ServerScreenHost.HostView>> request = screenHost().remoteHosts();
        terminalHostsRequest = request;
        request.whenComplete((hosts, failure) -> screenHost().application().execute(() -> {
            if (closed || generation != terminalSelectorGeneration || terminalTargetSelector != selector || !selector.isOpen()) return;
            terminalHostsRequest = null;
            builder.beginBatch().clearItems().addSectionHeader("Local")
                    .addItem("Local Terminal", "terminal.png", localHint, "local terminal shell", this::addNewTerminalTab)
                    .addSectionHeader("Remote Hosts");
            List<ServerScreenHost.HostView> sshHosts = hosts == null ? List.of() : hosts.stream()
                    .filter(host -> host != null && !host.id().isBlank() && "SSH".equalsIgnoreCase(host.type())).toList();
            if (failure != null) {
                builder.addItem("Hosts Unavailable", message(failure), "remote ssh host", () ->
                        host().notify("Terminal Unavailable", message(failure), ReSyncNotificationLevel.WARN, failure));
            } else if (sshHosts.isEmpty()) {
                builder.addItem("No SSH Hosts", "Add A Remote Host In Servers", "remote ssh host", () -> screenHost().openRemoteHost(this));
            } else {
                for (ServerScreenHost.HostView host : sshHosts) {
                    builder.addItem(host.name(), "terminal.png", host.user() + "@" + host.address() + ":" + host.port(),
                            host.name() + " " + host.address() + " " + host.user(), () -> {
                                NewTerminalTargetProvider.Shell shell = new NewTerminalTargetProvider.Shell(UUID.randomUUID().toString(), host.id(), host.name());
                                NewTerminalTargetProvider provider = screenHost().newTerminalTargetProvider();
                                if (!provider.supports(shell)) {
                                    host().notify("Terminal Unavailable", "SSH Host Is Unavailable", ReSyncNotificationLevel.WARN, failure);
                                    return;
                                }
                                getTabStore().add(shell);
                                createAndAddTab(shell, true);
                                persistTerminalState();
                            });
                }
            }
            builder.addSectionHeader("Servers");
            Set<String> serverIds = new HashSet<>();
            for (FileExplorerProviders.Root root : serverRoots) {
                if (root.context() instanceof ServerModels.ClientServerView) continue;
                addTerminalServer(builder, root.context(), root.name(), root.path().toString(), root.icon(), serverIds);
            }
            for (ServerModels.ClientServerView server : screenHost().connectedSshTerminalServers()) {
                addTerminalServer(builder, server, server.name, server.nodeName,
                        screenHost().iconProvider().getQuickIconId(screenHost().iconTarget(server)), serverIds);
            }
            builder.endBatch();
            serversRequest.whenComplete((servers, serverFailure) -> screenHost().application().execute(() -> {
                if (closed || generation != terminalSelectorGeneration || terminalTargetSelector != selector || !selector.isOpen()) return;
                terminalServersRequest = null;
                builder.beginBatch();
                RemotelyConfigStore config = remotelyClient.getComposition().configManager();
                List<String> hidden = config == null ? List.of() : config.getHiddenRestudioServers();
                if (servers != null) {
                    for (ServerModels.ClientServerView server : servers) {
                        if (server == null || hidden.contains(detailsTarget(server).id()) || hidden.contains(server.name)) continue;
                        addTerminalServer(builder, server, server.name, server.nodeName,
                                screenHost().iconProvider().getQuickIconId(screenHost().iconTarget(server)), serverIds);
                    }
                }
                if (serverFailure != null) {
                    builder.addItem("Servers Unavailable", message(serverFailure), "server console", () ->
                            host().notify("Terminal Unavailable", message(serverFailure), ReSyncNotificationLevel.WARN, serverFailure));
                } else if (serverIds.isEmpty()) {
                    builder.addItem("No Servers", "Add A Server In Servers", "server console", () -> screenHost().createServer(this));
                }
                builder.endBatch();
            }));
        }));
    }

    private void addTerminalServer(ItemSelectorWidget.Builder builder, Object target, String name, String hint,
                                   Identifier icon, Set<String> serverIds) {
        Object canonical = developmentSource(target);
        if (canonical == null || !screenHost().newTerminalTargetProvider().supports(canonical)) return;
        String id = detailsTarget(canonical).id();
        if (id.isBlank() || !serverIds.add(id)) return;
        String label = name == null || name.isBlank() ? detailsTarget(canonical).name() : name;
        builder.addIconItem(label, icon == null ? Identifier.icon("terminal.png") : icon, hint,
                label + " " + id + " " + (hint == null ? "" : hint), () -> addInstanceTab(canonical));
    }

    private void hideTerminalTargets() {
        terminalSelectorGeneration++;
        ItemSelectorWidget selector = terminalTargetSelector;
        terminalTargetSelector = null;
        if (selector != null) {
            selector.hide();
            remove(selector);
        }
        Async<List<ServerScreenHost.HostView>> request = terminalHostsRequest;
        terminalHostsRequest = null;
        if (request != null) request.cancel();
        Async<List<ServerModels.ClientServerView>> serversRequest = terminalServersRequest;
        terminalServersRequest = null;
        if (serversRequest != null) serversRequest.cancel();
    }

    private void addNewTerminalTab() {
        if (newTerminalTargetRequest != null) return;
        NewTerminalTargetProvider provider = screenHost().newTerminalTargetProvider();
        if (!provider.supports("local")) {
            host().notify("Terminal Unavailable", "Local Terminals Require A Connected Desktop Host", ReSyncNotificationLevel.WARN);
            return;
        }
        long generation = ++newTerminalTargetGeneration;
        Async<Object> request;
        try {
            request = provider.newTarget(List.copyOf(getTabStore()));
        } catch (RuntimeException exception) {
            host().notify("Terminal Unavailable", message(exception), ReSyncNotificationLevel.WARN, exception);
            return;
        }
        if (request == null) {
            host().notify("Terminal Unavailable", "Terminal Target Is Unavailable", ReSyncNotificationLevel.WARN);
            return;
        }
        newTerminalTargetRequest = request;
        if (request.isDone()) {
            Throwable failure = request.failure();
            completeNewTerminalTarget(provider, request, generation, failure == null ? request.value() : null, failure);
        } else {
            request.whenComplete((target, failure) -> screenHost().application().execute(() ->
                    completeNewTerminalTarget(provider, request, generation, target, failure)));
        }
    }

    private void completeNewTerminalTarget(NewTerminalTargetProvider provider, Async<Object> request, long generation,
                                           Object target, Throwable failure) {
        if (generation != newTerminalTargetGeneration || newTerminalTargetRequest != request || closed) return;
        newTerminalTargetRequest = null;
        if (failure != null) {
            host().notify("Terminal Unavailable", message(failure), ReSyncNotificationLevel.WARN, failure);
            return;
        }
        if (target == null || !provider.supports(target)) {
            host().notify("Terminal Unavailable", "Terminal Target Is Unavailable", ReSyncNotificationLevel.WARN, failure);
            return;
        }
        if (target instanceof String || target instanceof NewTerminalTargetProvider.Shell) {
            getTabStore().add(target);
            createAndAddTab(target, true);
            persistTerminalState();
        } else {
            addInstanceTab(target);
        }
    }

    private void cancelNewTerminalTargetRequest() {
        hideTerminalTargets();
        newTerminalTargetGeneration++;
        Async<Object> request = newTerminalTargetRequest;
        newTerminalTargetRequest = null;
        if (request != null) request.cancel();
    }

    public void addInstanceTab(Object instanceToAdd) {
        if (closed) return;
        Object canonicalInstance = developmentSource(instanceToAdd);
        if (canonicalInstance == null) return;
        NewTerminalTargetProvider provider = screenHost().newTerminalTargetProvider();
        if (CollaborationComposition.isGuest(canonicalInstance)) {
            CollaborationComposition collaboration = screenHost().collaboration();
            ServerModels.ClientServerView server = screenHost().serverView(canonicalInstance);
            if (collaboration != null && server != null && collaboration.views().stream().anyMatch(view -> view == server)) {
                addResolvedInstanceTab(provider, server);
            }
            return;
        }
        Async<Object> request = provider.resolve(canonicalInstance);
        if (request == null) return;
        if (request.isDone()) {
            if (request.failure() == null) addResolvedInstanceTab(provider, request.value());
        } else {
            request.whenComplete((target, failure) -> screenHost().application().execute(() -> {
                if (!closed && failure == null) addResolvedInstanceTab(provider, target);
            }));
        }
    }

    private void addResolvedInstanceTab(NewTerminalTargetProvider provider, Object canonicalInstance) {
        if (canonicalInstance == null || !provider.supports(canonicalInstance)) return;
        List<TabsManager.Tab> openTabs = tabs().getTabs();
        for (int i = 0; i < openTabs.size(); i++) {
            TabContext context = tabContexts.get(openTabs.get(i));
            DevelopmentTabState development = context == null ? null : developmentTabs.get(context);
            if (context != null && (sameInstance(context.instance, canonicalInstance)
                    || development != null && (sameInstance(development.remote, canonicalInstance) || sameInstance(development.local, canonicalInstance)))) {
                tabs().setActiveTab(i);
                setSavedTabIndex(i);
                persistTerminalState();
                return;
            }
        }
        List<Object> tabStore = getTabStore();
        if (tabStore.stream().noneMatch(tab -> tab instanceof Object instance && sameInstance(instance, canonicalInstance))) {
            tabStore.add(canonicalInstance);
        }
        createAndAddTab(canonicalInstance, true);
        persistTerminalState();
    }

    @Override
    public void openDevelopmentTab(Object remote, Object local) {
        if (remote == null || local == null) return;
        TabsManager.Tab existing = tabContexts.entrySet().stream().filter(entry -> {
            DevelopmentTabState development = developmentTabs.get(entry.getValue());
            return sameInstance(development == null ? entry.getValue().instance : development.remote, remote);
        }).map(Map.Entry::getKey).findFirst().orElse(null);
        if (existing == null) {
            NewTerminalTargetProvider provider = screenHost().newTerminalTargetProvider();
            Async<Object> request = provider.resolve(developmentSource(remote));
            if (request == null) return;
            long expected = terminalViewGeneration;
            request.whenComplete((resolved, failure) -> screenHost().application().execute(() -> {
                if (closed || expected != terminalViewGeneration || failure != null || resolved == null || !provider.supports(resolved)) return;
                addResolvedInstanceTab(provider, resolved);
                openDevelopmentTab(resolved, local);
            }));
            return;
        }
        tabs().setActiveTab(tabs().getTabs().indexOf(existing));
        TabsManager.Tab tab = tabs().getActiveTab();
        TabContext context = tab == null ? null : tabContexts.get(tab);
        if (context == null) return;
        DevelopmentTabState state = developmentTabs.get(context);
        if (state == null || !sameInstance(state.remote, remote) || !sameInstance(state.local, local)) {
            if (state != null) {
                switchDevelopmentMode(context, tab, state, false);
                terminalAdmissions.remove(state.localId);
                terminalMessages.remove(state.localId);
                terminalTargetGenerations.merge(state.localId, 1L, Long::sum);
                if (state.localSession != null) releaseSession(state.localSession);
            }
            TerminalSession remoteSession = contextInfos.get(context);
            TabContext localContext = new ServerTabStatusContext(local, local);
            localContext.mainContainer = context.mainContainer;
            ViewId remoteId = contextViewIds.get(context);
            ViewId localId = viewIds.computeIfAbsent(reinitializationKey(remote) + ":development", ignored -> ViewId.create());
            contextViewIds.put(localContext, localId);
            TerminalSession localSession = initializeTabContext(localContext, local, local, null, 15);
            contextViewIds.remove(localContext);
            state = new DevelopmentTabState(remote, local, new ArrayList<>(context.views), new ArrayList<>(localContext.views), remoteSession, localSession, remoteId, localId, context.selectedViewIndex);
            developmentTabs.put(context, state);
            tab.setData(remote);
            tab.setName(detailsTarget(remote).name());
        }
        switchDevelopmentMode(context, tab, state, true);
    }

    void setDevelopmentLocal(boolean local) {
        TabsManager.Tab tab = tabs().getActiveTab();
        TabContext context = tab == null ? null : tabContexts.get(tab);
        DevelopmentTabState state = context == null ? null : developmentTabs.get(context);
        if (state != null) switchDevelopmentMode(context, tab, state, local);
    }

    @Override
    public boolean isActiveDevelopment(Object remote) {
        TabContext context = getActiveContext();
        DevelopmentTabState state = context == null ? null : developmentTabs.get(context);
        return state != null && sameInstance(state.remote, remote);
    }

    private void switchDevelopmentMode(TabContext context, TabsManager.Tab tab, DevelopmentTabState state, boolean local) {
        if (state.localActive == local && sameInstance(context.instance, local ? state.local : state.remote)) return;
        if (context instanceof ServerTabStatusContext statusContext) statusContext.invalidateMetricsRequest();
        if (context.instance != null) screenHost().removeStateListener(context.instance, stateListener);
        for (ViewEntry view : context.views) {
            List<AnimatedWidget> tools = view.loadedToolbarWidgets();
            if (tools != null) tools.forEach(tool -> tool.setVisible(false));
        }
        TerminalSession departing = state.localActive ? state.localSession : state.remoteSession;
        if (departing != null && departing.current() && departing.getTerminalWidget() != null) {
            if (state.localActive) state.localView = context.selectedViewIndex;
            else state.remoteView = context.selectedViewIndex;
        }
        state.localActive = local;
        context.instance = local ? state.local : state.remote;
        context.id = state.remote;
        context.clearViews();
        context.views.addAll(local ? state.localViews : state.remoteViews);
        context.selectedViewIndex = Math.clamp(local ? state.localView : state.remoteView, 0, Math.max(0, context.views.size() - 1));
        contextInfos.put(context, local ? state.localSession : state.remoteSession);
        contextViewIds.put(context, local ? state.localId : state.remoteId);
        tab.setData(state.remote);
        tab.setName(detailsTarget(state.remote).name());
        updateDevelopmentModeToggle(local);
        onTabSelected(tab);
    }

    private void updateDevelopmentModeToggle(boolean local) {
        if (developmentModeToggle == null) return;
        applyingDevelopmentMode = true;
        developmentModeToggle.setValue(local);
        developmentModeToggle.setMessage(local ? "Local" : "Remote");
        developmentModeToggle.setAccent(ThemeManager.getDefaultAccent());
        developmentModeToggle.setVisible(true);
        applyingDevelopmentMode = false;
    }

    private Object developmentSource(Object candidate){
        return screenHost().developmentSource(candidate);
    }

    private int indexOfInstance(List<Object> entries, Object candidate) {
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) instanceof Object instance && sameInstance(instance, candidate)) return i;
        }
        return -1;
    }

    @Override
    public void closeInstanceTab(Object instanceToClose) {
        if (instanceToClose == null) return;
        List<TabsManager.Tab> openTabs = tabs().getTabs();
        for (int i = 0; i < openTabs.size(); i++) {
            TabContext context = tabContexts.get(openTabs.get(i));
            DevelopmentTabState development = context == null ? null : developmentTabs.get(context);
            if (context != null && (sameInstance(context.instance, instanceToClose)
                    || development != null && (sameInstance(development.remote, instanceToClose) || sameInstance(development.local, instanceToClose)))) {
                tabs().removeTab(i);
                return;
            }
        }
    }

    void closeDeletedServerTabs(ServerScreenHost host, String key) {
        if (closed || tabsManager == null || backgroundLifecycleOwner || key.isBlank() || screenHost() != host) return;
        if (key.equals(host.serverTabKey(initialInstanceToOpen))) {
            initialInstanceToOpen = null;
            openDevelopmentOnStart = false;
        }
        List<TabsManager.Tab> open = tabs().getTabs();
        for (int index = open.size() - 1; index >= 0; index--) {
            TabContext context = tabContexts.get(open.get(index));
            if (context == null) continue;
            DevelopmentTabState development = developmentTabs.get(context);
            if (key.equals(host.serverTabKey(context.instance)) || development != null
                    && (key.equals(host.serverTabKey(development.remote)) || key.equals(host.serverTabKey(development.local)))) {
                tabs().removeTabConfirmed(index);
            }
        }
    }

    private boolean sameInstance(Object a, Object b){
        if (a == b) return true;
        if (a instanceof String || b instanceof String) return Objects.equals(a, b);
        String aId = detailsTarget(a).id();
        String bId = detailsTarget(b).id();
        return !aId.isBlank() && aId.equals(bId);
    }

    private boolean sameTab(Object a, Object b) {
        return a instanceof String || b instanceof String || a instanceof NewTerminalTargetProvider.Shell || b instanceof NewTerminalTargetProvider.Shell
                ? Objects.equals(a, b) : sameInstance(a, b);
    }

    private Object canonicalTab(Object candidate) {
        if (candidate instanceof String || candidate instanceof NewTerminalTargetProvider.Shell) return candidate;
        Object canonical = developmentSource(candidate);
        if (canonical != null || !CollaborationComposition.isGuest(candidate)) return canonical;
        CollaborationGuestTarget guest = screenHost().collaborationGuest(candidate);
        return guest != null && guest.active() ? guest.view() : null;
    }

    private void launchOrStopInstance() {
        launchOrStopInstance(true);
    }

    private void launchOrStopInstance(boolean allowRestart){
        TabContext context = getActiveContext();
        TerminalSession info = context == null ? null : contextInfos.get(context);
        launchOrStopInstance(context, info, allowRestart);
    }

    private void launchOrStopInstance(TabContext context, TerminalSession info, boolean allowRestart) {
        if (context == null || context.instance == null || info == null || info.isLocalTerminalMode()) return;
        ServerScreenHost.ServerState state = stateOf(context.instance);
        if (importPending(info) && state != ServerScreenHost.ServerState.RUNNING && state != ServerScreenHost.ServerState.STOPPING) return;
        if (allowRestart && hasShiftDown() && (state == ServerScreenHost.ServerState.RUNNING
                || CollaborationComposition.isGuest(context.instance) && restartAvailable(null))) {
            restartInstance(context, contextInfos.get(context));
            return;
        }
        if (state == ServerScreenHost.ServerState.STOPPING) {
            if (isKilling(context.instance)) return;
            ServerUiCapabilityProvider.Availability kill = screenHost().killAvailability(context.instance);
            if (!kill.available()) {
                screenHost().application().notify("Server Kill Failed", kill.reason().isBlank() ? "Server Kill Is Unavailable" : kill.reason(), ReSyncNotificationLevel.WARN);
                return;
            }
            if (!isKillConfirmationActive(context.instance)) {
                armKillConfirmation(context.instance);
                updateStartButton(context, info);
                return;
            }
            killStoppingServer(context, info);
            return;
        }
        if (state == ServerScreenHost.ServerState.RUNNING || state == ServerScreenHost.ServerState.STARTING) {
            stopReProxyIfForwarded(context.instance);
            boolean localTerminal = screenHost().isLocal(context.instance) && info != null
                    && info.getTerminalWidget() instanceof ServerTerminalLifecycle;
            String operationId = screenHost().activeOperationId(context.instance);
            if (info != null && info.getTerminalWidget() instanceof ServerTerminalLifecycle lifecycle) {
                lifecycle.notifyStopRequested();
                operationId = screenHost().activeOperationId(context.instance);
            }
            if (localTerminal) {
                updateStartButton(context, info);
                return;
            }
            if (operationId.isBlank()) operationId = screenHost().requestStop(context.instance);
            screenHost().setState(context.instance, ServerScreenHost.ServerState.STOPPING);
            Async<Void> operation = screenHost().stopServer(remotelyClient.getApiClient(), context.instance);
            String requestedOperationId = operationId;
            ServerScreenHost.ServerState priorState = state;
            operation.whenComplete((ignored, failure) -> screenHost().application().execute(() -> {
                if (failure != null && currentLifecycleOperation(context, info, requestedOperationId)) {
                    screenHost().restoreRunning(context.instance, requestedOperationId, message(failure));
                    screenHost().setState(context.instance, priorState);
                    screenHost().application().notify("Server Stop Failed", message(failure), ReSyncNotificationLevel.ERROR, failure);
                }
                updateStartButton(context, contextInfos.get(context));
            }));
            return;
        }
        startInstance(context, info);
    }

    private void runLifecycleOperation(LifecycleButtonWidget.Operation operation) {
        TabContext context = getActiveContext();
        TerminalSession info = context == null ? null : contextInfos.get(context);
        runLifecycleOperation(context, info, operation);
    }

    private void runLifecycleOperation(TabContext context, TerminalSession info, LifecycleButtonWidget.Operation operation) {
        if (context == null || context.instance == null || info == null || info.isLocalTerminalMode()) return;
        if ((operation == LifecycleButtonWidget.Operation.START || operation == LifecycleButtonWidget.Operation.RESTART) && importPending(info)) return;
        if (operation == LifecycleButtonWidget.Operation.RESTART && CollaborationComposition.isGuest(context.instance)) {
            restartInstance(context, info);
            return;
        }
        ServerScreenHost.ServerState state = stateOf(context.instance);
        InstanceState instanceState;
        try {
            instanceState = InstanceState.valueOf(state.name());
        } catch (IllegalArgumentException exception) {
            instanceState = InstanceState.STOPPED;
        }
        if (!LifecycleButtonWidget.supports(operation, instanceState)) return;
        switch (operation) {
            case START, STOP -> launchOrStopInstance(context, info, false);
            case RESTART -> restartInstance(context, info);
            case KILL -> {
                if (canKillActiveServer()) killStoppingServer(context, info);
            }
        }
    }

    private boolean canKillActiveServer() {
        TabContext context = getActiveContext();
        return context != null && context.instance != null && stateOf(context.instance) == ServerScreenHost.ServerState.STOPPING
                && screenHost().killAvailability(context.instance).available() && !isKilling(context.instance);
    }

    private boolean restartAvailable(InstanceState state) {
        if (activeImportPending()) return false;
        TabContext context = getActiveContext();
        if (context == null || !CollaborationComposition.isGuest(context.instance)) {
            return LifecycleButtonWidget.supports(LifecycleButtonWidget.Operation.RESTART, state);
        }
        ServerModels.ClientServerView server = screenHost().serverView(context.instance);
        return server != null && !restartRequests.containsKey(killKey(context.instance))
                && screenHost().capabilities(server).availability(server, "server.restart").available();
    }

    private void restartInstance(TabContext context, TerminalSession info){
        if (context == null || context.instance == null) return;
        if (CollaborationComposition.isGuest(context.instance)) {
            if (!isServerContextAvailable(context, info)) return;
            ServerModels.ClientServerView server = screenHost().serverView(context.instance);
            String key = killKey(context.instance);
            if (server == null || restartRequests.containsKey(key)) return;
            String account = serverHealthAccountKey(screenHost().accountIdentity());
            try {
                Async<Void> request = screenHost().capabilities(server).setPower(server, "restart");
                restartRequests.put(key, request);
                request.whenComplete((ignored, failure) -> screenHost().application().execute(() -> {
                    if (!restartRequests.remove(key, request) || !isServerContextAvailable(context, info)
                            || !account.equals(serverHealthAccountKey(screenHost().accountIdentity()))) return;
                    if (failure != null) screenHost().application().notify("Server Restart Failed", message(failure), ReSyncNotificationLevel.ERROR, failure);
                    updateStartButton(context, info);
                }));
            } catch (RuntimeException failure) {
                screenHost().application().notify("Server Restart Failed", message(failure), ReSyncNotificationLevel.ERROR, failure);
            }
            return;
        }
        ServerScreenHost.ServerState priorState = stateOf(context.instance);
        String key = killKey(context.instance);
        if (restartListeners.containsKey(key)) return;
        Consumer<ServerScreenHost.ServerState> listener = new Consumer<>() {
            private boolean stopping;

            @Override
            public void accept(ServerScreenHost.ServerState nextState) {
                if (nextState == ServerScreenHost.ServerState.STOPPING) {
                    stopping = true;
                    return;
                }
                if (!stopping) return;
                boolean stopped = nextState == ServerScreenHost.ServerState.STOPPED || nextState == ServerScreenHost.ServerState.CRASHED;
                if (!stopped && nextState != ServerScreenHost.ServerState.RUNNING && nextState != ServerScreenHost.ServerState.STARTING) return;
                screenHost().application().execute(() -> {
                    if (!restartListeners.remove(key, this)) return;
                    screenHost().removeStateListener(context.instance, this);
                    if (stopped) startInstance(context, info);
                });
            }
        };
        restartListeners.put(key, listener);
        screenHost().addStateListener(context.instance, listener);
        stopReProxyIfForwarded(context.instance);
        boolean localTerminal = screenHost().isLocal(context.instance) && info != null
                && info.getTerminalWidget() instanceof ServerTerminalLifecycle;
        String operationId = screenHost().activeOperationId(context.instance);
        if (info != null && info.getTerminalWidget() instanceof ServerTerminalLifecycle lifecycle) {
            lifecycle.notifyStopRequested();
            operationId = screenHost().activeOperationId(context.instance);
        }
        if (localTerminal) {
            updateStartButton(context, info);
            return;
        }
        if (operationId.isBlank()) operationId = screenHost().requestStop(context.instance);
        screenHost().setState(context.instance, ServerScreenHost.ServerState.STOPPING);
        String requestedOperationId = operationId;
        screenHost().stopServer(remotelyClient.getApiClient(), context.instance).whenComplete((ignored, failure) -> {
            screenHost().application().execute(() -> {
                if (failure == null) {
                    updateStartButton(context, info);
                    return;
                }
                screenHost().removeStateListener(context.instance, listener);
                if (restartListeners.get(key) == listener) restartListeners.remove(key);
                if (!currentLifecycleOperation(context, info, requestedOperationId)) return;
                screenHost().restoreRunning(context.instance, requestedOperationId, message(failure));
                screenHost().setState(context.instance, priorState);
                screenHost().application().notify("Server Restart Failed", message(failure), ReSyncNotificationLevel.ERROR, failure);
                updateStartButton(context, info);
            });
        });
    }

    private void startInstance(TabContext context, TerminalSession info){
        if (!canContinueServerStart(context, info)) return;
        ServerModels.ClientServerView server = screenHost().serverView(context.instance);
        if (server == null) return;
        String healthKey = killKey(context.instance);
        String account = serverHealthAccountKey(screenHost().accountIdentity());
        long accountGeneration = serverHealthAccountGeneration;
        long requestId = ++serverHealthRequestSequence;
        if (serverHealthChecksInFlight.putIfAbsent(healthKey, requestId) != null) return;
        updateStartButton(context, info);
        readServer(() -> screenHost().serverHealth(server), Duration.ofSeconds(65)).whenComplete((health, failure) -> screenHost().application().execute(() -> {
            if (!Objects.equals(serverHealthChecksInFlight.get(healthKey), requestId)) return;
            serverHealthChecksInFlight.remove(healthKey);
            updateStartButton(context, info);
            if (accountGeneration != serverHealthAccountGeneration || !account.equals(serverHealthAccountKey(screenHost().accountIdentity()))
                    || !canContinueServerStart(context, info)) return;
            if (failure != null) {
                screenHost().application().notify("Health Check Failed", message(failure), ReSyncNotificationLevel.ERROR, failure);
                return;
            }
            if (health == null) {
                screenHost().application().notify("Health Check Failed", "Server Health Unavailable", ReSyncNotificationLevel.ERROR, failure);
                return;
            }
            if (!health.healthy()) {
                showServerHealthPopup(context, info, health);
                return;
            }
            proceedWithServerStart(context, info);
        }));
    }

    private <T> Async<T> readServer(Supplier<Async<T>> request) {
        return readServer(request, Duration.ofSeconds(10));
    }

    private <T> Async<T> readServer(Supplier<Async<T>> request, Duration timeout) {
        try { return Async.withTimeout(Async.supplyAsync(request).thenCompose(value -> value), remotelyClient.getComposition().scheduler(), timeout); }
        catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private boolean canContinueServerStart(TabContext context, TerminalSession info){
        return !closed && context != null && context.instance != null && info != null && tabContexts.containsValue(context)
                && contextInfos.get(context) == info && info.current()
                && lifecycleGuards.getOrDefault(context, () -> true).getAsBoolean()
                && (stateOf(context.instance) == ServerScreenHost.ServerState.STOPPED
                || stateOf(context.instance) == ServerScreenHost.ServerState.CRASHED
                || stateOf(context.instance) == ServerScreenHost.ServerState.UNKNOWN);
    }

    private boolean isServerContextAvailable(TabContext context, TerminalSession info){
        return !closed && context != null && context.instance != null && info != null && tabContexts.containsValue(context)
                && contextInfos.get(context) == info && info.current()
                && lifecycleGuards.getOrDefault(context, () -> true).getAsBoolean();
    }

    private boolean currentLifecycleOperation(TabContext context, TerminalSession info, String operationId) {
        return isServerContextAvailable(context, info) && Objects.equals(operationId, screenHost().activeOperationId(context.instance));
    }

    private void onServerHealthAuthStateChanged() {
        serverHealthAccountGeneration++;
        screenHost().application().execute(() -> {
            if (closed) return;
            if (proxyContext != null) applyProxyStatus(proxyContext, null, null);
            closeProxyObservation();
            invalidateNetworkMemberships();
            serverHealthChecksInFlight.clear();
            lifecycleHealthPrompts.clear();
            lifecycleTargetRequests.values().forEach(Async::cancel);
            lifecycleTargetRequests.clear();
            pendingLifecycle.clear();
            tabContexts.values().forEach(context -> removeRestartListener(context.instance));
            serverHealthRepairRequests.invalidate();
            hideServerHealthPopup();
            refreshTerminalViews(true);
            refreshActiveProxy();
        });
    }

    private void hideServerHealthPopup() {
        if (serverHealthPopup != null) {
            serverHealthRepairRequests.invalidatePopup(serverHealthPopup);
            serverHealthPopup.hide();
        }
        serverHealthPopup = null;
        serverHealthPopupContext = null;
    }

    private boolean recoveryActionAvailable(ServerDetailsTarget target) {
        ServerUiCapabilityProvider.Availability availability = target.recoveryAvailability();
        return availability.available() || availability.retryable();
    }

    public void showRecovery() {
        closeServerRecovery();
        TabContext context = getActiveContext();
        if (closed || context == null || context.instance == null) return;
        ServerDetailsTarget target = detailsTarget(context.instance);
        ServerUiCapabilityProvider.Availability availability = target.recoveryAvailability();
        if (!availability.available() && !availability.retryable()) {
            new Notification("Recovery Unavailable", availability.reason(), Notification.Type.ERROR);
            return;
        }
        try {
            serverRecovery = new ServerRecovery(this, target, () -> !closed && getActiveContext() == context && tabContexts.containsValue(context));
        } catch (RuntimeException failure) {
            Notification.error("Recovery Unavailable", availability.reason().isBlank() ? "Recovery Requests Could Not Be Loaded. Try Again" : availability.reason(), failure);
        }
    }

    private void closeServerRecovery() {
        if (serverRecovery == null) return;
        serverRecovery.close();
        serverRecovery = null;
    }

    private void hideServerHealthPopup(PopupWidget popup) {
        if (popup != null) {
            serverHealthRepairRequests.invalidatePopup(popup);
            popup.hide();
        }
        if (serverHealthPopup == popup) {
            serverHealthPopup = null;
            serverHealthPopupContext = null;
        }
    }

    private void updateStartButton(TabContext context, TerminalSession info){
        if (!ScreenManager.getInstance().presentationActive()) {
            presentationDirty = true;
            return;
        }
        if (startIconButton == null || getActiveContext() != context) return;
        boolean visible = info != null && info.current() && !info.isLocalTerminalMode() && context != null && context.instance != null;
        startIconButton.setVisible(visible);
        if (!visible) return;
        ServerScreenHost.ServerState state = stateOf(context.instance);
        boolean checking = serverHealthChecksInFlight.containsKey(killKey(context.instance));
        boolean importing = activeImportPending();
        ServerUiCapabilityProvider.Availability availability = screenHost().lifecycleAvailability(context.instance);
        startIconButton.setBusy(importing ? "Import Pending" : checking ? "Checking Server" : "");
        startIconButton.setActive(availability.available() && !checking && !importing
                && (state != ServerScreenHost.ServerState.STOPPING || screenHost().killAvailability(context.instance).available()));
        if (state == ServerScreenHost.ServerState.UNKNOWN || state == ServerScreenHost.ServerState.STOPPED
                || state == ServerScreenHost.ServerState.CRASHED) {
            clearKillConfirmation(context.instance);
            startIconButton.updateState(state.name());
        } else {
            if (state != ServerScreenHost.ServerState.STOPPING) clearKillConfirmation(context.instance);
            startIconButton.updateState(state.name(), state == ServerScreenHost.ServerState.STOPPING
                    && isKillConfirmationActive(context.instance), state == ServerScreenHost.ServerState.STOPPING
                    && isKilling(context.instance));
        }
        header().requestLayoutUpdate();
    }

    private void armKillConfirmation(Object instance) {
        if (instance == null) {
            return;
        }
        killConfirmInstanceId = killKey(instance);
        killConfirmUntilMs = System.currentTimeMillis() + KILL_CONFIRM_MS;
    }

    private boolean isKillConfirmationActive(Object instance) {
        if (instance == null || killConfirmInstanceId == null || System.currentTimeMillis() > killConfirmUntilMs) {
            return false;
        }
        return Objects.equals(killConfirmInstanceId, killKey(instance));
    }

    private boolean isKilling(Object instance) {
        return instance != null && killingInstanceId != null && Objects.equals(killingInstanceId, killKey(instance));
    }

    private void clearKillConfirmation(Object instance) {
        if (instance == null || Objects.equals(killConfirmInstanceId, killKey(instance))) {
            killConfirmInstanceId = null;
            killConfirmUntilMs = 0;
        }
        if (instance == null || Objects.equals(killingInstanceId, killKey(instance))) {
            killingInstanceId = null;
        }
    }

    private String killKey(Object instance) {
        if (instance == null) {
            return "";
        }
        String id = detailsTarget(instance).id();
        if (!id.isBlank()) return id;
        String path = detailsTarget(instance).path();
        return path.isBlank() ? String.valueOf(System.identityHashCode(instance)) : path;
    }

    private ServerScreenHost.ServerState stateOf(Object target) {
        TabContext active = getActiveContext();
        if (active != null && active.instance == target) return knownState(active);
        ServerScreenHost.ServerState state = screenHost().state(target);
        return state == ServerScreenHost.ServerState.UNKNOWN ? detailsTarget(target).state() : state;
    }

    private void killStoppingServer(TabContext context, TerminalSession info){
        if (context == null || context.instance == null) return;
        killingInstanceId = killKey(context.instance);
        killConfirmInstanceId = null;
        killConfirmUntilMs = 0;
        stopReProxyIfForwarded(context.instance);
        updateStartButton(context, info);
        String operationId = screenHost().activeOperationId(context.instance);
        if (operationId.isBlank()) operationId = screenHost().requestStop(context.instance);
        screenHost().setState(context.instance, ServerScreenHost.ServerState.STOPPING);
        String requestedOperationId = operationId;
        screenHost().killServer(remotelyClient.getApiClient(), context.instance).whenComplete((ignored, failure) ->
                screenHost().application().execute(() -> {
                    boolean local = screenHost().isLocal(context.instance);
                    if (failure != null && (local ? isServerContextAvailable(context, info) : currentLifecycleOperation(context, info, requestedOperationId))) {
                        clearKillConfirmation(context.instance);
                        if (!local) {
                            screenHost().restoreRunning(context.instance, requestedOperationId, message(failure));
                            screenHost().setState(context.instance, ServerScreenHost.ServerState.RUNNING);
                        }
                        screenHost().application().notify("Server Kill Failed", message(failure), ReSyncNotificationLevel.ERROR, failure);
                    }
                    updateStartButton(context, info);
                }));
    }

    private void stopReProxyIfForwarded(Object instance){
        if (instance != null && screenHost().isReProxyForwarded(instance)) screenHost().stopReProxy(instance, null);
    }

    private boolean isQuickServer(Object instance){
        return screenHost().isQuickServer(instance);
    }

    private boolean isQuickServerRuntimeOpen(Object instance){
        return isQuickServer(instance) && screenHost().isReProxyForwarded(instance)
                && screenHost().localPortOpen(instance);
    }

    private boolean isLocalPortOpen(Object target){
        return screenHost().localPortOpen(target);
    }

    private void showServerHealthPopup(TabContext context, TerminalSession info, ServerHealth status){
        if (context == null || status == null) return;
        if (serverHealthPopup != null && serverHealthPopupContext != context && lifecyclePopupHosts.containsKey(context)) {
            lifecycleHealthPrompts.put(context, new ServerHealthPrompt(context, info, status));
            return;
        }
        hideServerHealthPopup();
        ServerHealthPopupState state = new ServerHealthPopupState(context, info, status);
        serverHealthPopup = state.popup;
        serverHealthPopupContext = context;
        state.show();
    }

    private void showNextLifecycleHealthPrompt() {
        if (closed || serverHealthPopup != null) return;
        for (ServerHealthPrompt prompt : new ArrayList<>(lifecycleHealthPrompts.values())) {
            lifecycleHealthPrompts.remove(prompt.context());
            if (!canContinueServerStart(prompt.context(), prompt.info())) continue;
            showServerHealthPopup(prompt.context(), prompt.info(), prompt.health());
            return;
        }
    }

    private final class ServerHealthPopupState {
        private final TabContext context;
        private final TerminalSession info;
        private final String healthKey;
        private final PopupWidget popup;
        private ServerHealth status;
        private final IconButton launchButton;
        private final IconButton launchAnywayButton;
        private final PopupWidget.PopupRow launchRow;
        private final PopupWidget.PopupRow launchAnywayRow;
        private ServerHealthRepair repair = ServerHealthRepair.NONE;
        private HealthRepairRequest repairRequest;

        private ServerHealthPopupState(TabContext context, TerminalSession info, ServerHealth status) {
            this.context = context;
            this.info = info;
            this.status = status;
            healthKey = killKey(context.instance);

            PopupWidget.Builder builder = new PopupWidget.Builder("Server Health • " + detailsTarget(context.instance).name())
                    .width(350).setResizable(false).setAntiOutOfBound(true);
            popup = builder.getWidget();
            launchButton = new IconButton.Builder().size(0, 18).label("Launch Server").imagePath("start.png")
                    .autoWidthOnTextChange(true).accentType(ThemeManager.getAccent("nice")).onClick(() -> launch(false)).build();
            launchAnywayButton = new IconButton.Builder().size(0, 18).label("Launch Anyway").imagePath("report.png")
                    .autoWidthOnTextChange(true).accentType(ThemeManager.getAccent("danger")).onClick(() -> launch(true)).build();
            launchRow = new PopupWidget.PopupRow.Builder("", launchButton).id("launch").build();
            launchAnywayRow = new PopupWidget.PopupRow.Builder("", launchAnywayButton).id("launch-anyway").build();
            refresh();
            builder.build();
            popup.onClose = () -> {
                serverHealthRepairRequests.invalidatePopup(popup);
                if (serverHealthPopup == popup) {
                    serverHealthPopup = null;
                    serverHealthPopupContext = null;
                    screenHost().application().execute(ServerDetailsScreen.this::showNextLifecycleHealthPrompt);
                }
            };
        }

        private void show() {
            lifecyclePopupHosts.getOrDefault(context, ServerDetailsScreen.this).addDrawableChild(popup);
            popup.show();
        }

        private void refresh() {
            List<PopupWidget.PopupRow> rows = new ArrayList<>();
            for (ServerHealth.LaunchCheck check : status.launchChecks()) {
                if (check.state().allowsLaunch()) continue;
                ServerModels.ClientServerView owner = check.relatedServerId() == null ? null : screenHost().localServer(check.relatedServerId());
                rows.add(issueRow(check, owner != null));
                if (owner != null) rows.add(portOwnerRow(owner, check.relatedServerId()));
            }
            if (rows.isEmpty() || status.launchAvailability() != ServerHealth.LaunchAvailability.AVAILABLE) {
                MountableButtonWidget summary = status.healthy()
                        ? new MountableButtonWidget.Builder("Ready To Launch").iconPath("checkmark.png").description("All Launch Checks Passed").build()
                        : new MountableButtonWidget.Builder("Launch Checks " + availabilityLabel(status.launchAvailability())).iconPath("report.png").build();
                rows.addFirst(new PopupWidget.PopupRow.Builder("", summary).id("launch-checks").build());
            }
            launchButton.setActive(repair == ServerHealthRepair.NONE && status.healthy());
            launchAnywayButton.setActive(repair == ServerHealthRepair.NONE);
            rows.add(status.healthy() ? launchRow : launchAnywayRow);
            popup.setRows(rows);
        }

        private PopupWidget.PopupRow issueRow(ServerHealth.LaunchCheck check, boolean knownOwner) {
            ServerHealthRepair target = repairFor(status.gameId(), check.id());
            String action = repairAction(target);
            String title = target == ServerHealthRepair.EULA ? "Minecraft EULA"
                    : target == ServerHealthRepair.START_SCRIPT && check.label().equals("Startup") ? "Startup Script" : check.label();
            boolean failed = check.state() == ServerHealth.CheckState.FAILED;
            boolean repairing = healthRepairing(repair, target);
            String description = issueDescription(check, target, repairing, knownOwner);
            String icon = switch (target) {
                case EULA -> "info.png";
                case SERVER_JAR, FORGE_SETUP, JAVA_RUNTIME -> "java.png";
                case START_SCRIPT -> "script.png";
                case NONE -> check.id().equals("network:server-port") ? "reverse.png" : "report.png";
            };
            MountableButtonWidget.Builder issue = new MountableButtonWidget.Builder(title).iconPath(icon);
            if (target == ServerHealthRepair.EULA) {
                issue.addWidget(new IconButton.Builder().label("Read EULA").imagePath("external.png").autoWidthOnTextChange(true)
                        .onClick(() -> screenHost().openExternal("https://www.minecraft.net/en-us/eula")).build());
            }
            if (target != ServerHealthRepair.NONE && failed && !repairing) {
                ServerUiCapabilityProvider.Availability availability = repairAvailability(action);
                if (availability.available()) {
                    String label = switch (target) {
                        case EULA -> "Accept EULA";
                        case FORGE_SETUP -> "Set Up Forge";
                        case JAVA_RUNTIME -> "Install Java";
                        case START_SCRIPT -> "Fix Startup";
                        default -> "Repair";
                    };
                    IconButton.Builder button = new IconButton.Builder().label(label).autoWidthOnTextChange(true);
                    if (target == ServerHealthRepair.EULA) button.imagePath("checkmark.png");
                    issue.addWidget(button
                            .accentType(ThemeManager.getAccent("nice")).active(repair == ServerHealthRepair.NONE)
                            .onClick(() -> repair(target, check, action)).build());
                } else if (!availability.reason().isBlank()) {
                    description = availability.reason();
                }
            }
            return new PopupWidget.PopupRow.Builder("", issue.description(description).build()).id(check.id()).build();
        }

        private PopupWidget.PopupRow portOwnerRow(ServerModels.ClientServerView server, String id) {
            Identifier icon = screenHost().iconProvider().getQuickIconId(screenHost().iconTarget(server));
            MountableButtonWidget row = new MountableButtonWidget.Builder(server.name)
                    .icon(icon == null ? Identifier.icon("server.png") : icon)
                    .description("Running On This Port")
                    .addWidget(new IconButton.Builder().label("Open Server").imagePath("external.png").autoWidthOnTextChange(true)
                            .onClick(() -> {
                                ServerModels.ClientServerView current = screenHost().localServer(id);
                                if (current == null) return;
                                hideServerHealthPopup(popup);
                                addInstanceTab(current);
                            }).build())
                    .build();
            return new PopupWidget.PopupRow.Builder("", row).id("port-owner-" + id).build();
        }

        private String issueDescription(ServerHealth.LaunchCheck check, ServerHealthRepair target, boolean repairing, boolean knownOwner) {
            if (repairing) return switch (target) {
                case EULA -> "Accepting EULA";
                case FORGE_SETUP -> "Setting Up Forge";
                case JAVA_RUNTIME -> "Installing Java On The Host";
                default -> "Repairing";
            };
            if (check.state() != ServerHealth.CheckState.FAILED) return "Could Not Verify";
            if (check.id().equals("network:server-port")) {
                if (knownOwner) return "Stop The Server Below Or Choose Another Port";
                return "Choose Another Port In Server Settings";
            }
            return switch (target) {
                case EULA -> "Accept To Launch";
                case FORGE_SETUP -> "Forge Needs To Be Installed";
                case SERVER_JAR, START_SCRIPT, JAVA_RUNTIME -> "Required To Launch";
                case NONE -> "Check Failed";
            };
        }

        private ServerUiCapabilityProvider.Availability repairAvailability(String action) {
            return screenHost().healthRepairAvailability(screenHost().serverView(context.instance), action);
        }

        private ServerHealth.LaunchCheck currentCheck(String id) {
            return status.launchChecks().stream().filter(check -> check.id().equals(id)).findFirst().orElse(null);
        }

        private void repair(ServerHealthRepair target, ServerHealth.LaunchCheck check, String action) {
            if (!isServerContextAvailable(context, info)) {
                hideServerHealthPopup(popup);
                return;
            }
            ServerHealth.LaunchCheck current = currentCheck(check.id());
            if (current == null || current.state() != ServerHealth.CheckState.FAILED || repair != ServerHealthRepair.NONE) return;
            ServerUiCapabilityProvider.Availability availability = repairAvailability(action);
            if (!availability.available()) {
                screenHost().application().notify("Repair Unavailable", availability.reason(), ReSyncNotificationLevel.WARN);
                return;
            }
            ServerScreenHost.AccountIdentity account = screenHost().accountIdentity();
            HealthRepairRequest request = serverHealthRepairRequests.tryStart(healthKey, serverHealthAccountKey(account),
                    serverHealthAccountGeneration, context, popup);
            if (request == null) return;
            repairRequest = request;
            repair = target;
            refresh();
            screenHost().repairServer(screenHost().serverView(context.instance), action)
                    .whenComplete((ignored, error) -> screenHost().application().execute(
                            () -> completeRepair(request, target, error, check.label() + " Repair Failed")));
        }

        private void completeRepair(HealthRepairRequest request, ServerHealthRepair target, Throwable error, String title) {
            if (!currentRepair(request, target)) return;
            if (error == null) {
                refreshAfterRepair(request, target);
                return;
            }
            screenHost().application().notify(title, message(error), ReSyncNotificationLevel.ERROR, error);
            finishRepair(request, target);
        }

        private void refreshAfterRepair(HealthRepairRequest request, ServerHealthRepair target) {
            if (!currentRepair(request, target)) return;
            ServerModels.ClientServerView server = screenHost().serverView(context.instance);
            if (server == null) {
                finishRepair(request, target);
                return;
            }
            screenHost().serverHealth(server).whenComplete((updated, error) -> screenHost().application().execute(() -> {
                if (!currentRepair(request, target)) return;
                if (error != null || updated == null) {
                    screenHost().application().notify("Health Refresh Failed", error == null ? "Server Health Unavailable" : message(error), ReSyncNotificationLevel.ERROR, error);
                    finishRepair(request, target);
                    return;
                }
                status = updated;
                finishRepair(request, target);
            }));
        }

        private boolean currentRepair(HealthRepairRequest request, ServerHealthRepair target) {
            return repairRequest == request && repair == target && serverHealthPopup == popup
                    && serverHealthPopupContext == context && isServerContextAvailable(context, info)
                    && serverHealthRepairRequests.current(request, serverHealthAccountKey(screenHost().accountIdentity()),
                    serverHealthAccountGeneration, context, popup);
        }

        private void finishRepair(HealthRepairRequest request, ServerHealthRepair target) {
            if (!currentRepair(request, target)) return;
            serverHealthRepairRequests.finish(request);
            repairRequest = null;
            repair = ServerHealthRepair.NONE;
            refresh();
        }

        private void launch(boolean anyway) {
            if (!canContinueServerStart(context, info)) {
                hideServerHealthPopup(popup);
                return;
            }
            if (repair != ServerHealthRepair.NONE || !anyway && !status.healthy()) return;
            hideServerHealthPopup(popup);
            proceedWithServerStart(context, info);
            screenHost().application().execute(ServerDetailsScreen.this::showNextLifecycleHealthPrompt);
        }
    }

    private static ServerHealthRepair repairFor(String gameId, String checkId) {
        if (!ServerHealth.MINECRAFT_JAVA.equals(gameId)) return ServerHealthRepair.NONE;
        return switch (checkId) {
            case "minecraft:eula" -> ServerHealthRepair.EULA;
            case "minecraft:server-jar" -> ServerHealthRepair.SERVER_JAR;
            case "minecraft:forge-installation" -> ServerHealthRepair.FORGE_SETUP;
            case "minecraft:java-runtime" -> ServerHealthRepair.JAVA_RUNTIME;
            case "startup" -> ServerHealthRepair.START_SCRIPT;
            default -> ServerHealthRepair.NONE;
        };
    }

    static boolean healthRepairing(ServerHealthRepair active, ServerHealthRepair target) {
        return target != ServerHealthRepair.NONE && active == target;
    }

    static String serverHealthAccountKey(ServerScreenHost.AccountIdentity account) {
        if (account == null || !account.authenticated()) return "anonymous";
        return account.subjectId().isBlank() ? "account:" + account.displayName() : "subject:" + account.subjectId();
    }

    private static String repairAction(ServerHealthRepair repair) {
        return switch (repair) {
            case EULA -> "eula";
            case SERVER_JAR -> "server-jar";
            case FORGE_SETUP, START_SCRIPT -> "start-script";
            case JAVA_RUNTIME -> "java-runtime";
            case NONE -> "";
        };
    }

    static String healthRepairAction(String gameId, String checkId) {
        return repairAction(repairFor(gameId, checkId));
    }

    private static String availabilityLabel(ServerHealth.LaunchAvailability availability) {
        return switch (availability) {
            case AVAILABLE -> "Unavailable";
            case UNSUPPORTED -> "Unsupported";
            case ADAPTER_UNAVAILABLE -> "Adapter Unavailable";
        };
    }

    private void proceedWithServerStart(TabContext context, TerminalSession info){
        if (context == null || context.instance == null) return;
        if (!canContinueServerStart(context, info)) return;
        TerminalWidget terminal = info == null ? null : info.getTerminalWidget();
        ServerTerminalLifecycle lifecycle = terminal instanceof ServerTerminalLifecycle value ? value : null;
        if (!screenHost().isLocal(context.instance)) screenHost().prepareTerminalStart(terminal);
        String operationId = screenHost().activeOperationId(context.instance);
        if (lifecycle != null) {
            lifecycle.notifyStartRequested();
            if (screenHost().isLocal(context.instance)) {
                updateStartButton(context, info);
                return;
            }
            String activeOperationId = screenHost().activeOperationId(context.instance);
            if (activeOperationId != null && !activeOperationId.isBlank()) operationId = activeOperationId;
        }
        if (operationId.isBlank()) operationId = screenHost().requestStart(context.instance);
        screenHost().setState(context.instance, ServerScreenHost.ServerState.STARTING);
        String requestedOperationId = operationId;
        screenHost().startServer(remotelyClient.getApiClient(), context.instance).whenComplete((ignored, failure) ->
                screenHost().application().execute(() -> {
                    if (failure != null && currentLifecycleOperation(context, info, requestedOperationId)) {
                        String reason = message(failure);
                        screenHost().failServerOperation(context.instance, requestedOperationId, ServerScreenHost.ServerState.CRASHED, reason);
                        screenHost().setState(context.instance, ServerScreenHost.ServerState.CRASHED);
                        if (lifecycle != null) lifecycle.notifyStopRequested();
                        screenHost().application().notify("Server Start Failed", reason, ReSyncNotificationLevel.ERROR, failure);
                    }
                    updateStartButton(context, info);
                }));
    }

    private Object ensureSidecar(){
        TabContext context = getActiveContext();
        return context == null ? null : context.instance;
    }

    private void exploreInstanceFiles(){
        Object target = ensureSidecar();
        if (target != null) screenHost().openFileExplorer(this, screenHost().serverView(target));
    }

    private void openInstanceWorlds() {
        Object target = ensureSidecar();
        if (target != null) screenHost().openWorld(this, screenHost().serverView(target));
    }

    private void openReSyncStudio(){
        TabContext context = getActiveContext();
        if (context != null) screenHost().openReSyncStudio(this, screenHost().serverView(context.instance));
    }

    private void openDevModeScreen() {
        TabContext context = getActiveContext();
        if (context == null || context.instance == null) return;
        DevelopmentTabState development = developmentTabs.get(context);
        if (development == null && !screenHost().supportsDevelopment(context.instance)) {
            new Notification.Builder().message("Development Unavailable").description("Remote Servers Only").type(Notification.Type.ERROR).build();
            return;
        }
        openDevelopment(development == null ? context.instance : development.remote, true);
    }

    private ServerDevelopmentPanel ensureDevelopmentPanel() {
        if (developmentPanel == null) developmentPanel = new ServerDevelopmentPanel(this, screenHost().capabilities(null));
        return developmentPanel;
    }

    private void disposeDevelopmentPanel() {
        ServerDevelopmentPanel panel = developmentPanel;
        developmentPanel = null;
        if (panel != null) panel.dispose();
    }

    @Override
    protected void onSidePanelWidthChanged() {
        super.onSidePanelWidthChanged();
        if (developmentPanel != null) {
            developmentPanel.layout();
        }
    }

    public void openDevelopment(Object source) {
        openDevelopment(source, false);
    }

    private void openDevelopment(Object source, boolean toggle) {
        if (source == null || CollaborationComposition.isGuest(source)) return;
        if (developmentPanel == null && !developmentProvider().available()) {
            screenHost().openDevelopment(this, screenHost().serverView(source));
            return;
        }
        ServerDevelopmentPanel panel = ensureDevelopmentPanel();
        if (toggle) panel.toggle(source);
        else panel.open(source);
    }

    public void refreshDevelopmentAvailability(Object source) {
        TabContext context = getActiveContext();
        if (context == null || context.instance == null || !sameTab(context.instance, source)) return;
        ViewEntry active = context.views.isEmpty() ? null
                : context.views.get(Math.clamp(context.selectedViewIndex, 0, context.views.size() - 1));
        onViewChanged(context, active);
    }

    public void openInstanceSettings(){
        Object target = ensureSidecar();
        if (target != null) screenHost().openServerConfiguration(this, target);
    }

    private boolean isPteroInstance(Object instance){
        return screenHost().isPanel(instance);
    }

    @Override
    public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        super.render(context, mouseX, mouseY, delta);
        renderTerminalScrollbar(context, mouseX, mouseY);
    }

    private void updateKillConfirmationExpiry() {
        if (killConfirmInstanceId == null) return;
        if (System.currentTimeMillis() <= killConfirmUntilMs) {
            FrameSchedule.deadline(killConfirmUntilMs + 1);
            return;
        }
        killConfirmInstanceId = null;
        killConfirmUntilMs = 0;
        TabContext context = getActiveContext();
        if (context == null) {
            return;
        }
        TerminalSession info = contextInfos.get(context);
        updateStartButton(context, info);
    }

    private void renderTerminalScrollbar(IDrawContext context, int mouseX, int mouseY) {
        TerminalWidget terminal = getActiveTerminalWidget();
        if (!shouldRenderTerminalScrollbar(terminal)) return;
        terminalScrollbarController.render(
            context,
            mouseX,
            mouseY,
            getTerminalScrollbarTotalHeight(terminal),
            getTerminalScrollbarOffset(terminal),
            getTerminalScrollbarX(terminal),
            getTerminalScrollbarY(terminal),
            TERMINAL_SCROLLBAR_WIDTH,
            getTerminalScrollbarHeight(terminal),
            terminal.getVisibleHeight()
        );
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        TabContext context = getActiveContext();
        if (event.button() == ReMouseButton.LEFT && context != null && context.selectedViewIndex >= 0 && context.selectedViewIndex < context.views.size()) {
            ViewEntry activeView = context.views.get(context.selectedViewIndex);
            ResourceContainerAdapter resources = contextInfos.get(context) == null ? null : contextInfos.get(context).getResourceContainer();
            if (resources != null && activeView.widget() == resources.widget()) resources.clearSelectionOutsideResource(event.x(), event.y());
        }
        if (handleTerminalScrollbarPressed(event.x(), event.y())) {
            return true;
        }
        return super.mouseClicked(event);
    }

    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        TerminalWidget terminal = getActiveTerminalWidget();
        if (shouldRenderTerminalScrollbar(terminal) && terminalScrollbarController.handleMouseDragged((int) event.y(), getTerminalScrollbarTotalHeight(terminal), getTerminalScrollbarHeight(terminal), terminal.getVisibleHeight())) {
            terminal.scrollController().setTarget(terminalScrollbarController.getPendingOffset());
            return true;
        }
        return super.mouseDragged(event);
    }

    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        boolean handled = terminalScrollbarController.isDragging();
        if (handled) {
            terminalScrollbarController.handleMouseReleased();
            return true;
        }
        return super.mouseReleased(event);
    }

    private boolean handleTerminalScrollbarPressed(double mouseX, double mouseY) {
        TerminalWidget terminal = getActiveTerminalWidget();
        if (!shouldRenderTerminalScrollbar(terminal)) return false;
        boolean handled = terminalScrollbarController.handleMousePressed(
            (int) mouseX,
            (int) mouseY,
            getTerminalScrollbarTotalHeight(terminal),
            getTerminalScrollbarOffset(terminal),
            getTerminalScrollbarX(terminal),
            getTerminalScrollbarY(terminal),
            TERMINAL_SCROLLBAR_WIDTH,
            getTerminalScrollbarHeight(terminal),
            terminal.getVisibleHeight()
        );
        if (handled) {
            terminal.scrollController().setTarget(terminalScrollbarController.getPendingOffset());
        }
        return handled;
    }

    private TerminalWidget getActiveTerminalWidget() {
        TabContext ctx = getActiveContext();
        TerminalWidget terminal = ctx == null || ctx.selectedViewIndex < 0 || ctx.selectedViewIndex >= ctx.views.size() ? null
                : ctx.views.get(ctx.selectedViewIndex).widget() instanceof TerminalWidget active ? active : null;
        if (scrollbarTerminal != terminal) {
            terminalScrollbarController.handleMouseReleased();
            terminalScrollbarController.setScrollController(terminal == null ? null : terminal.scrollController());
            scrollbarTerminal = terminal;
        }
        return terminal;
    }

    private TerminalWidget collaborationTerminal;

    public boolean collaborationTyping() {
        TerminalWidget terminal = getActiveTerminalWidget();
        return terminal != null && terminal.collaborationTyping();
    }

    public void collaborationTypists(List<TerminalWidget.CollaborationTypist> typists) {
        TerminalWidget terminal = getActiveTerminalWidget();
        if (terminal != collaborationTerminal) {
            if (collaborationTerminal != null) collaborationTerminal.collaborationTypists(List.of());
            collaborationTerminal = terminal;
        }
        if (terminal != null) terminal.collaborationTypists(typists);
    }

    private String currentViewName(TabContext ctx) {
        if (ctx == null || ctx.selectedViewIndex < 0 || ctx.selectedViewIndex >= ctx.views.size()) {
            return "Terminal";
        }
        return viewName(ctx.views.get(ctx.selectedViewIndex));
    }

    public void collaborationPresence(BiFunction<Object, String, List<Presence>> lookup,
                                      Function<Identity, Identifier> avatars, Consumer<Presence> follow) {
        collaborationLookup = lookup;
        collaborationAvatars = avatars;
        collaborationFollow = follow;
        refreshCollaborationViews();
    }

    private void refreshCollaborationViews() {
        if (viewSwitcher == null || viewSwitcher.getWidget() == null || tabsManager == null) return;
        TabContext context = getActiveContext();
        if (context == null || context.viewSwitcher != viewSwitcher) return;
        var switcher = viewSwitcher.getWidget();
        int width = switcher.getWidth();
        for (int index = 0; index < context.views.size(); index++) {
            CollaborationBadge badge;
            if (switcher.getAccessory(index) instanceof CollaborationBadge existing) {
                badge = existing;
            } else {
                badge = new CollaborationBadge();
                switcher.setAccessory(index, badge);
            }
            List<Presence> presence = collaborationLookup == null ? List.of() : collaborationLookup.apply(context.instance, viewName(context.views.get(index)));
            badge.update(presence, collaborationAvatars, collaborationFollow);
        }
        switcher.setWidth(context.views.size() * 19 + switcher.getAccessoryWidth());
        if (width != switcher.getWidth()) updatePositions();
    }

    private String viewName(ViewEntry activeView) {
        return activeView != null && activeView.hint() != null && !activeView.hint().isBlank() ? activeView.hint() : "Terminal";
    }

    private boolean shouldRenderTerminalScrollbar(TerminalWidget terminal) {
        return terminal != null && getTerminalScrollbarHeight(terminal) > 0
                && (terminal.scrollController().canScroll() || !terminal.scrollController().markers().isEmpty());
    }

    private int getTerminalScrollbarTotalHeight(TerminalWidget terminal) {
        return Math.round(terminal.scrollViewport().content());
    }

    private float getTerminalScrollbarOffset(TerminalWidget terminal) {
        return terminal.scrollController().offset();
    }

    private int getTerminalScrollbarX(TerminalWidget terminal) {
        return terminal.getX() + terminal.getWidth() + 2;
    }

    private int getTerminalScrollbarY(TerminalWidget terminal) {
        return terminal.getY();
    }

    private int getTerminalScrollbarHeight(TerminalWidget terminal) {
        return terminal.getHeight();
    }

    @Override
    public void updatePositions() {
        super.updatePositions();
        if (developmentPanel != null) {
            developmentPanel.layout();
        }

        for (TabContext c : tabContexts.values()) {
            if (c == null || c.mainContainer == null) continue;
            if (!getGroupManager().isManaged(c.mainContainer)) {
                int pad = c.instance != null ? 15 : 0;
                c.mainContainer.setWidth(width - 10);
                c.mainContainer.setHeight(height - 65 - pad);
                c.mainContainer.updateWidgetPositions();
            }
            layoutView(c);
        }

        TabContext ctx = getActiveContext();
        if (ctx == null) return;

        int topY = 36;
        int rightX = width - 5;
        if (viewSwitcher != null && viewSwitcher.getWidget() != null) {
            rightX -= viewSwitcher.getWidget().getWidth();
            viewSwitcher.setPosition(rightX, topY);
            rightX--;
        }

        if (ctx.selectedViewIndex >= 0 && ctx.selectedViewIndex < ctx.views.size()) {
            for (AnimatedWidget toolbarWidget : ctx.views.get(ctx.selectedViewIndex).loadedToolbarWidgets()) {
                if (toolbarWidget == null || !toolbarWidget.isVisible()) continue;
                rightX -= toolbarWidget.getWidth();
                toolbarWidget.setPosition(rightX, topY);
                rightX--;
            }
            if (!getGroupManager().isManaged(ctx.mainContainer)) {
                tabs().setWidth(Math.max(100, rightX - 10));
                tabs().updateLayout();
            }
        }
    }

    @Override
    protected void onContainerGroupLayoutUpdated() {
        for (TabContext context : tabContexts.values()) layoutView(context);
    }

    @Override
    public Size contentSize(Widget widget, Size screenSize) {
        if (!(widget instanceof TerminalWidget)) return null;
        for (TabContext context : tabContexts.values()) {
            if (context.mainContainer == null || context.selectedViewIndex < 0 || context.selectedViewIndex >= context.views.size()
                    || context.views.get(context.selectedViewIndex).widget() != widget) continue;
            Container container = context.mainContainer;
            Size size = getGroupManager().sizeAt(container, screenSize);
            if (size == null) size = new Size(screenSize.width() - 10, screenSize.height() - 65 - (context.instance == null ? 0 : 15));
            return new Size(Math.max(1, size.width() - container.getWidth() + container.getEffectiveWidth()),
                    Math.max(1, size.height() - container.getHeight() + container.getContentHeight()));
        }
        return null;
    }

    private void layoutView(TabContext context) {
        if (context.mainContainer == null || context.selectedViewIndex < 0 || context.selectedViewIndex >= context.views.size()) return;
        AnimatedWidget widget = context.views.get(context.selectedViewIndex).widget();
        if (widget == null) return;
        Container container = context.mainContainer;
        int x = container.getX();
        int y = container.getContentTop();
        int contentWidth = container.getEffectiveWidth();
        int contentHeight = container.getContentHeight();
        if (widget.getX() != x || widget.getY() != y || widget.getWidth() != contentWidth || widget.getHeight() != contentHeight) {
            widget.setPosition(x, y);
            widget.setWidth(contentWidth);
            widget.setHeight(contentHeight);
            if (widget instanceof Container nested) nested.updateWidgetPositions();
        }
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (event.key() == ReKey.ESCAPE) {
            close();
            return true;
        }
        if (event.key() == ReKey.R && event.modifiers().control() && !event.modifiers().alt()) {
            TerminalSession info = getCurrentInfo();
            if (info != null && info.getResourceContainer() != null) info.getResourceContainer().loadResources(true);
            return true;
        }
        if (event.key() == ReKey.GRAVE_ACCENT && event.modifiers().control()) {
            if (viewSwitcher != null) {
                TabContext ctx = getActiveContext();
                int i = ctx.selectedViewIndex + 1;
                if(i >= ctx.views.size()) i = 0;
                viewSwitcher.setActiveIndex(i);
            }
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void tick() {
        super.tick();
        if (pendingPack != null) {
            if (packDetails != null) packDetails.tick();
            return;
        }
        updateKillConfirmationExpiry();
        if (assistantPanel != null) assistantPanel.tick();
        if (developmentPanel != null) developmentPanel.tick();
    }

    private void refreshPresentedTerminal() {
        if (!shouldRefreshStatusResources()) return;
        if (presentationDirty) {
            presentationDirty = false;
            TabContext context = getActiveContext();
            ViewEntry active = context == null || context.views.isEmpty() ? null
                    : context.views.get(Math.clamp(context.selectedViewIndex, 0, context.views.size() - 1));
            onViewChanged(context, active);
        }
        refreshTerminalViews(false);
        boolean importing = activeImportPending();
        if (importBlocked != importing) {
            importBlocked = importing;
            TabContext context = getActiveContext();
            updateStartButton(context, context == null ? null : contextInfos.get(context));
        }
        TabContext context = getActiveContext();
        TerminalSession session = contextInfos.get(context);
        if (context != null && session != null && session.current() && context.selectedViewIndex >= 0 && context.selectedViewIndex < context.views.size()
                && context.views.get(context.selectedViewIndex).widget() == session.getTerminalWidget()
                && session.getTerminalWidget() instanceof ServerTerminal terminal) {
            terminal.pollMaintenance(System.currentTimeMillis());
        }
        refreshActiveStatusBarResources();
    }

    private void bindImportOperation(TerminalWidget terminal, ServerModels.ClientServerView server) {
        if (!(terminal instanceof ServerTerminal view) || server == null || !"RESTUDIO".equalsIgnoreCase(screenHost().identity(server).backendType())) return;
        String id = server.identifier == null || server.identifier.isBlank() ? server.uuid : server.identifier;
        if (id == null || id.isBlank()) return;
        ServerImportCoordinator imports = remotelyClient.serverImports();
        view.setOperationSource(() -> imports.terminalOperation(id), () -> imports.observeServer(id));
    }

    private boolean activeImportPending() {
        TabContext context = getActiveContext();
        TerminalSession info = context == null ? null : contextInfos.get(context);
        return importPending(info);
    }

    private static boolean importPending(TerminalSession info) {
        return info != null && info.getTerminalWidget() instanceof ServerTerminal terminal && terminal.importPending();
    }

    private void watchTerminalRecovery() {
        if (terminalRecovery != null) return;
        Async<Void> recovery = screenHost().recoveryProjection(null).thenCompose(ControllerProjection::whenNativeRecoveryReady);
        terminalRecovery = recovery;
        recovery.whenComplete((ignored, failure) -> screenHost().application().execute(() -> {
            if (closed || terminalRecovery != recovery) return;
            terminalRecovery = null;
            if (failure != null) return;
            Async<TerminalReady> admission = terminalAdmissions.get(contextViewIds.get(getActiveContext()));
            if (admission != null && admission.isDone() && admission.failure() instanceof ControllerNativeRecovery.ActionRequired) refreshTerminalViews(true);
        }));
    }

    private void refreshTerminalViews(boolean retry) {
        if (closed || initializing || remotelyClient == null) return;
        for (Map.Entry<TabsManager.Tab, TabContext> entry : new ArrayList<>(tabContexts.entrySet())) {
            TabContext context = entry.getValue();
            TerminalSession previous = contextInfos.get(context);
            CollaborationGuestTarget guest = screenHost().collaborationGuest(context.instance);
            boolean guestReady = guest != null && guest.active();
            boolean guestChanged = guestReady && (context.guestTarget != guest || !context.guestReady);
            context.guestTarget = guest;
            context.guestReady = guestReady;
            if (guestChanged) context.retryTerminalAdmission = true;
            else if (!guestReady) context.retryTerminalAdmission = false;
            if (guest != null) {
                context.instance = guest.view();
                if (previous != null && previous.current()) previous.setInstance(guest.view());
            }
            if (previous != null && previous.current()) {
                context.retryTerminalAdmission = false;
                continue;
            }
            boolean refresh = retry || context.retryTerminalAdmission;
            if (previous == null && (!refresh || getActiveContext() != context)) continue;
            if (guestChanged) logTerminal("Collaboration Terminal Became Available", context);
            ViewId id = contextViewIds.get(context);
            Async<TerminalReady> pending = terminalAdmissions.get(id);
            if (pending != null) {
                if (!refresh || !pending.isDone()) continue;
                terminalAdmissions.remove(id);
            }
            context.retryTerminalAdmission = false;
            TerminalSession initialized = initializeTabContext(context);
            if (getActiveContext() == context) {
                if (initialized != null && initialized.current()) onTabSelected(entry.getKey());
                else if (!context.views.isEmpty()) onViewSwitched(context, Math.clamp(context.selectedViewIndex, 0, context.views.size() - 1));
            }
        }
    }

    @Override
    public void filesDropped(ReDropEvent event){
        TabContext context = getActiveContext();
        if (context == null || context.instance == null || event == null) return;
        screenHost().importDroppedFiles(context.instance, event.files()).whenComplete((result, failure) -> screenHost().application().execute(() -> {
            if (failure != null) {
                screenHost().application().notify("Import Failed", message(failure), ReSyncNotificationLevel.WARN, failure);
                return;
            }
            if (result == null) return;
            if (result.imported() > 0) {
                screenHost().application().notify("Import Complete", "Added " + result.imported() + " "
                        + itemLabel(result.imported()) + ".", ReSyncNotificationLevel.SUCCESS);
                TerminalSession info = contextInfos.get(context);
                if (result.resourcesChanged() && info != null && info.getResourceContainer() != null) {
                    info.getResourceContainer().loadResources(true);
                }
            }
            if (result.failed() > 0) {
                screenHost().application().notify("Import Incomplete", "Could Not Add " + result.failed() + " "
                        + itemLabel(result.failed()) + ".", ReSyncNotificationLevel.WARN, failure);
            }
        }));
    }

    private static String itemLabel(int count) {
        return count == 1 ? "Item" : "Items";
    }

    protected void onStateChanged(ServerScreenHost.ServerState newState){
        onStateChanged(newState, true);
    }

    private void onStateChanged(ServerScreenHost.ServerState newState, boolean refreshPlayers) {
        queueState(getActiveContext(), instance, terminalViewGeneration, stateGeneration, newState, refreshPlayers);
    }

    private void queueState(TabContext context, Object target, long generation, long binding,
                            ServerScreenHost.ServerState newState, boolean refreshPlayers) {
        long version = refreshPlayers || context == null ? -1 : context.stateVersion;
        screenHost().application().execute(() -> {
            if (closed || terminalViewGeneration != generation || stateGeneration != binding || getActiveContext() != context
                    || context != null && (context.instance != target || !refreshPlayers && context.stateVersion != version)) return;
            if (context != null && refreshPlayers) {
                if (context == proxyContext && newState != context.observedState && CollaborationComposition.isGuest(target)
                        && context.proxyView != null && context.proxyView.key() != null
                        && (newState == ServerScreenHost.ServerState.RUNNING || newState == ServerScreenHost.ServerState.STOPPED
                        || newState == ServerScreenHost.ServerState.CRASHED)) refreshProxy(context, context.proxyView.key());
                context.stateVersion++;
                context.observedState = newState;
                ServerView view = knownView(context);
                context.stateStamp = view == null ? null : view.stamp();
                if (view != null) {
                    serverViews.put(view.stamp(), new ServerView(view.target(), view.stamp(), view.server(), newState, view.capabilities()));
                }
            }
            if (context instanceof ServerTabStatusContext statusContext) statusContext.lifecycleChanged(newState);
            if (context != null && !context.views.isEmpty()) {
                int index = Math.clamp(context.selectedViewIndex, 0, context.views.size() - 1);
                context.selectedViewIndex = index;
                onViewChanged(context, context.views.get(index));
            }
            TerminalSession info = context == null ? null : contextInfos.get(context);
            if (context instanceof ServerTabStatusContext statusContext
                    && (newState == ServerScreenHost.ServerState.STOPPED
                    || newState == ServerScreenHost.ServerState.CRASHED)) {
                clearStatusMetrics(context, statusContext);
            }
            if (refreshPlayers && info != null && info.getPlayersContainer() != null) info.getPlayersContainer().fullRefresh();
        });
    }

    private TerminalSession getCurrentInfo() {
        TabContext ctx = getActiveContext();
        return ctx == null ? null : contextInfos.get(ctx);
    }

    private void updateStatusScheduler() {
        if (closed || proxySuspended || !Presentation.active()) {
            stopStatusScheduler();
            return;
        }
        if (statusScheduler != null) return;
        TaskScheduler scheduler = remotelyClient == null || remotelyClient.getComposition() == null
                ? TaskScheduler.direct() : remotelyClient.getComposition().scheduler();
        if (scheduler == null) scheduler = TaskScheduler.direct();
        Object owner = new Object();
        statusSchedulerOwner = owner;
        statusScheduler = scheduler.scheduleAtFixedRate(() -> ScreenManager.getInstance().executeQuiet(() -> {
            if (statusSchedulerOwner == owner) refreshPresentedTerminal();
        }), Duration.ZERO, Duration.ofSeconds(1));
    }

    private void stopStatusScheduler() {
        statusSchedulerOwner = null;
        if (statusScheduler != null) statusScheduler.cancel();
        statusScheduler = null;
    }

    private void applyStatusBarForActiveTab() {
        TabContext ctx = getActiveContext();
        boolean show = ctx instanceof ServerTabStatusContext;

        if (statusBarBuilder != null) {
            statusBarBuilder.visible(show);
            if (!show) {
                statusBarBuilder.clear();
                statusBarBuilder.build();
            }
        }

        if (show) {
            updateActiveStatusBar();
        }
    }

    private void refreshActiveStatusBarResources(){
        if (!shouldRefreshStatusResources()) return;
        TabContext ctx = getActiveContext();
        if (!(ctx instanceof ServerTabStatusContext statusCtx) || ctx.instance == null) return;
        long nowMs = System.currentTimeMillis();
        statusCtx.refreshConnectionInfo(nowMs);
        MetricsRequest request = statusCtx.tryStartRequest(nowMs);
        if (request == null) return;
        Object target = ctx.instance;
        if (!statusCtx.metricsAvailable()) {
            clearStatusMetrics(ctx, statusCtx);
            statusCtx.finishRequest(request);
            return;
        }
        long generation = terminalViewGeneration;
        readServer(() -> screenHost().serverView(target) == null ? Async.completed(null)
                : screenHost().metrics(remotelyClient.getApiClient(), target)).whenComplete((metrics, failure) ->
                ScreenManager.getInstance().executeQuiet(() -> {
                    if (terminalViewGeneration != generation || ctx.instance != target || !isCurrentStatusContext(ctx) || !statusCtx.isCurrentRequest(request)) {
                        reportSharedMetrics(target, statusCtx.isCurrentRequest(request) ? "Dropped: View Changed" : "Dropped: Request Replaced");
                        statusCtx.finishRequest(request);
                        return;
                    }
                    if (failure == null && metrics != null && statusCtx.metricsAvailable() && !isInactiveMetricsState(ctx.instance)) {
                        reportSharedMetrics(target, metrics.memoryBytes() > 0 || metrics.uptimeMs() > 0 ? "Received Values" : "Received Empty Values");
                        ctx.metrics = metrics;
                        statusCtx.update(metrics);
                        updateActivityMetrics(ctx, metrics);
                    } else {
                        reportSharedMetrics(target, failure != null ? "Failed: " + message(failure)
                                : metrics == null ? "Failed: No Result" : "Cleared: Server State " + stateOf(target));
                        clearStatusMetrics(ctx, statusCtx);
                    }
                    TerminalSession info = contextInfos.get(ctx);
                    if (isLocalInstance(ctx.instance) && info != null && info.current()) {
                        readServer(() -> info.lease().observation().localStatus()).whenComplete((status, localFailure) -> ScreenManager.getInstance().executeQuiet(() -> {
                            if (terminalViewGeneration != generation || ctx.instance != target || !isCurrentStatusContext(ctx)
                                    || contextInfos.get(ctx) != info || !info.current()) return;
                            if (localFailure != null) {
                                String key = detailsTarget(ctx.instance).id() + "|" + message(localFailure);
                                if (localControllerFailureNotices.add(key)) {
                                    screenHost().application().notify("Local Controller Unavailable", message(localFailure), ReSyncNotificationLevel.WARN, localFailure);
                                }
                            } else if (status != null && !screenHost().isStaleLocalStatus(ctx.instance, status)) {
                                if (status.lastError().isBlank()) clearLocalControllerFailureNotice(ctx.instance);
                                else notifyLocalControllerFailure(ctx, status);
                                applyLocalControllerState(ctx, contextInfos.get(ctx), status);
                            }
                        }));
                    }
                    statusCtx.finishRequest(request);
                    updateStartButton(ctx, contextInfos.get(ctx));
                }));
    }

    private void reportSharedMetrics(Object target, String outcome) {
        if (!CollaborationComposition.isGuest(target) || sharedMetricsOutcomes.size() >= 32) return;
        if (!sharedMetricsOutcomes.add(detailsTarget(target).id() + "|" + outcome)) return;
        ReLog.logger(LogTypes.NETWORK).component(ServerDetailsScreen.class).operation("Shared Server Statistics")
                .with("outcome", outcome).warn("Shared Server Statistics Outcome");
    }

    private boolean isInactiveMetricsState(Object target) {
        return switch (stateOf(target)) {
            case STOPPED, CRASHED -> true;
            default -> false;
        };
    }

    private void clearStatusMetrics(TabContext context, ServerTabStatusContext statusContext) {
        if (context == null) return;
        context.metrics = null;
        statusContext.clearMetrics();
        if (context.instance != null) {
            screenHost().application().updateServerActivityMetrics(context.instance, 0, 0, 0, 0, 0, 0);
        }
    }

    private void updateActivityMetrics(TabContext context, ServerScreenHost.ServerMetrics metrics) {
        if (context == null || context.instance == null || metrics == null) return;
        int cpu = (int) Math.clamp(Math.round(metrics.cpuPercent()), 0L, (long) Integer.MAX_VALUE);
        screenHost().application().updateServerActivityMetrics(context.instance, metrics.players(), metrics.maxPlayers(),
                metrics.uptimeMs(), cpu, toMegabytes(metrics.memoryBytes()), toMegabytes(metrics.memoryLimitBytes()));
    }

    private static String formatCpuPercent(double percent) {
        if (percent > 0 && percent < 0.01) return "<0.01%";
        return String.format(Locale.ROOT, percent > 0 && percent < 1 ? "%.2f%%" : "%.0f%%", percent);
    }

    private static int toMegabytes(long bytes) {
        if (bytes <= 0) return 0;
        long megabytes = Math.round(bytes / (1024d * 1024d));
        return megabytes >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(1, megabytes);
    }

    private boolean shouldRefreshStatusResources(){
        if (closed || !Presentation.active()) return false;
        if (screenHost().application().getCurrentScreen() == this) return true;
        if (!isDesktopWindow()) return false;
        var overlay = client.getDesktopWindowsOverlay();
        var activeWindow = overlay == null ? null : overlay.getActiveWindow();
        return activeWindow != null && activeWindow.getScreen() == this && activeWindow.isVisible() && !activeWindow.isMinimized();
    }

    private boolean isCurrentStatusContext(TabContext context) {
        return shouldRefreshStatusResources() && getActiveContext() == context && tabContexts.containsValue(context);
    }

    private ServerScreenHost.LocalStatus localControllerStatus(TabContext ctx){
        if (ctx == null || ctx.instance == null) return null;
        return null;
    }

    private boolean isLocalInstance(Object instance){
        return detailsTarget(instance).local();
    }

    private void applyLocalControllerState(TabContext ctx, TerminalSession info, ServerScreenHost.LocalStatus status){
        if (ctx == null || status == null || status.state().isBlank()) return;
        screenHost().applyLocalStatus(ctx.instance, status, info);
        updateStartButton(ctx, info);
    }

    private void notifyLocalControllerFailure(TabContext ctx, ServerScreenHost.LocalStatus status){
        if (ctx == null || status == null || status.lastError().isBlank()) return;
        String key = detailsTarget(ctx.instance).id() + "|" + status.lastError();
        if (localControllerFailureNotices.add(key)) {
            screenHost().application().notify("Server Unavailable", status.lastError(), ReSyncNotificationLevel.ERROR);
        }
    }

    private void clearLocalControllerFailureNotice(Object instance){
        if (instance == null) return;
        localControllerFailureNotices.removeIf(value -> value.startsWith(detailsTarget(instance).id() + "|"));
    }

    private static String formatBytes(long bytes) {
        if (bytes <= 0) return "-";
        double b = bytes;
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int idx = 0;
        while (b >= 1024 && idx < units.length - 1) {
            b /= 1024;
            idx++;
        }
        if (idx <= 1) return String.format(Locale.ROOT, "%.0f%s", b, units[idx]);
        return String.format(Locale.ROOT, "%.1f%s", b, units[idx]);
    }

    private static String formatUptime(long uptimeMs) {
        if (uptimeMs <= 0) return "-";
        long totalSeconds = uptimeMs / 1000;
        long days = totalSeconds / 86400;
        long hours = (totalSeconds % 86400) / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;

        if (days > 0) return days + "d " + hours + "h";
        if (hours > 0) return hours + "h " + minutes + "m";
        if (minutes > 0) return minutes + "m " + seconds + "s";
        return seconds + "s";
    }

    private void invalidateNetworkMemberships() {
        for (TabContext context : tabContexts.values()) {
            if (context instanceof ServerTabStatusContext status) status.clearNetwork();
        }
    }

    private TabContext getActiveContext() {
        return tabs().getActiveTab() == null ? null : tabContexts.get(tabs().getActiveTab());
    }

    public Object collaborationTarget() {
        TabContext context = getActiveContext();
        return context == null ? null : context.instance;
    }

    public String collaborationView() { return getActiveTerminalWidget() != null ? "terminal" : currentViewName(getActiveContext()); }

    public record CollaborationTab(TabsManager.Tab tab, Object target, String view) { }
    private List<CollaborationTab> collaborationTabs = List.of();

    public List<CollaborationTab> collaborationTabs() {
        if (tabsManager == null) return List.of();
        int count = 0;
        boolean current = true;
        for (TabsManager.Tab tab : tabs().getTabView()) {
            TabContext context = tabContexts.get(tab);
            if (context == null) continue;
            if (count >= collaborationTabs.size()) current = false;
            else {
                CollaborationTab previous = collaborationTabs.get(count);
                if (previous.tab() != tab || previous.target() != context.instance || !Objects.equals(previous.view(), currentViewName(context))) current = false;
            }
            count++;
        }
        if (current && count == collaborationTabs.size()) return collaborationTabs;
        List<CollaborationTab> result = new ArrayList<>(count);
        for (TabsManager.Tab tab : tabs().getTabView()) {
            TabContext context = tabContexts.get(tab);
            if (context != null) result.add(new CollaborationTab(tab, context.instance, currentViewName(context)));
        }
        collaborationTabs = List.copyOf(result);
        return collaborationTabs;
    }

    public boolean activateCollaborationTab(String canonicalId) {
        return tabsManager != null && tabs().activateTab(canonicalId);
    }

    public boolean collaborationNavigate(Object target, String view) {
        if (tabsManager == null || target == null || view == null) return false;
        String requestedView = view.startsWith("details:") ? view.substring(8) : view;
        for (TabsManager.Tab tab : tabs().getTabs()) {
            TabContext context = tabContexts.get(tab);
            if (context == null || !sameInstance(context.instance, target)) continue;
            int index = viewIndex(context.views, requestedView);
            if (index < 0) return false;
            if (tabs().getActiveTab() != tab) tabs().setActiveTab(tabs().getTabs().indexOf(tab));
            if (context.selectedViewIndex != index) {
                if (viewSwitcher != null) viewSwitcher.setActiveIndex(index);
                else onViewSwitched(context, index);
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean navigateRoute(String state) {
        ScreenRoute route = screenRoute();
        return route != null && collaborationNavigate(route.target(), state);
    }

    public void collaborationInitialView(String view) {
        collaborationInitialView(view, () -> true);
    }

    public void collaborationInitialView(String view, BooleanSupplier current) {
        clearCollaborationInitialView();
        setCollaborationInitialView(view, current);
    }

    public Async<Void> collaborationInitialRoute(String view, BooleanSupplier current) {
        clearCollaborationInitialView();
        Async<Void> result = Async.pending();
        collaborationInitialOpened = result;
        setCollaborationInitialView(view, current);
        return result;
    }

    private void setCollaborationInitialView(String view, BooleanSupplier current) {
        collaborationInitialView = view == null ? "" : view.startsWith("details:") ? view.substring(8) : view;
        collaborationInitialTarget = initialInstanceToOpen;
        collaborationInitialCurrent = Objects.requireNonNull(current);
        if (collaborationInitialView.isBlank()) { clearCollaborationInitialView(); return; }
        if (!current.getAsBoolean()) clearCollaborationInitialView();
        if (tabsManager != null && !collaborationInitialView.isBlank() && collaborationNavigate(collaborationInitialTarget, collaborationInitialView)) finishCollaborationInitialView(getActiveContext());
    }

    private void clearCollaborationInitialView() {
        Async<Void> result = collaborationInitialOpened;
        collaborationInitialOpened = null;
        collaborationInitialView = "";
        collaborationInitialTarget = null;
        collaborationInitialCurrent = () -> true;
        if (result != null) result.cancel();
    }

    private void finishCollaborationInitialView(TabContext context) {
        if (collaborationInitialView.isBlank()) return;
        if (!collaborationInitialCurrent.getAsBoolean() || collaborationInitialOpened != null && collaborationInitialOpened.isCancelled()) {
            clearCollaborationInitialView();
            return;
        }
        if (context == null || context != getActiveContext() || !sameInstance(context.instance, collaborationInitialTarget)) return;
        int index = viewIndex(context.views, collaborationInitialView);
        TerminalSession session = contextInfos.get(context);
        if (index < 0 || context.selectedViewIndex != index || session == null || !session.current() || !context.views.get(index).isLoaded()) return;
        Async<Void> result = collaborationInitialOpened;
        collaborationInitialOpened = null;
        clearCollaborationInitialView();
        if (result != null) result.complete(null);
    }

    @Override public Map<String, Widget> collaborationContainers() {
        Map<String, Widget> result = new LinkedHashMap<>(super.collaborationContainers());
        if (tabsManager != null && tabs().getActiveTab() != null) result.put("main", tabs().getActiveTab().getContainer());
        return result;
    }

    private void registerTab(TabsManager.Tab tab, TabContext context) {
        if (tab == null || context == null) return;
        tabContexts.put(tab, context);
        tab.setContainer(context.mainContainer);
    }

    private void disconnectClosedTerminal(Object target) {
        if (target == null || remotelyClient == null || remotelyClient.collaboration() == null) return;
        if (remotelyClient.getSessionManager().sessions().stream().anyMatch(session -> sameInstance(session.getInstance(), target))) return;
        ServerModels.ClientServerView server = screenHost().serverView(target);
        remotelyClient.collaboration().disconnectTerminal(server).whenComplete((ignored, failure) -> {
            if (failure != null) screenHost().application().execute(() ->
                    screenHost().application().notify("Disconnect Failed", message(failure), ReSyncNotificationLevel.ERROR, failure));
        });
    }

    private void unregisterTarget(Object target) {
        if (target == null) return;
        screenHost().removeStateListener(target, stateListener);
    }

    private void removeRestartListener(Object target) {
        if (target == null) return;
        String key = killKey(target);
        Async<Void> request = restartRequests.remove(key);
        if (request != null) request.cancel();
        Consumer<ServerScreenHost.ServerState> listener = restartListeners.remove(key);
        if (listener != null) screenHost().removeStateListener(target, listener);
    }

    private void cleanupTarget(Object target) {
        if (target == null) return;
        TabContext active = getActiveContext();
        if (!closed && !initializing && active != null && tabContexts.containsValue(active) && sameInstance(active.instance, target)) return;
        removeRestartListener(target);
        unregisterTarget(target);
    }

    private void clearPerServerState(Object target) {
        if (target == null) return;
        String key = killKey(target);
        serverHealthChecksInFlight.remove(key);
        serverHealthRepairRequests.invalidateServer(key);
        clearLocalControllerFailureNotice(target);
    }

    private void onViewSwitched(TabContext context, int index) {
        if (context == null || context.views.isEmpty()) return;
        context.selectedViewIndex = Math.clamp(index, 0, context.views.size() - 1);
        ViewEntry active = context.views.get(context.selectedViewIndex);
        if (getActiveContext() == context && context.instance != null) screenRoute(new ScreenRoute(context.instance, "details", viewName(active)));
        active.ensureLoaded();
        context.mainContainer.detachWidgets();
        if (active.widget() != null) {
            if (active.widget() instanceof Container container) container.backgroundDrawing(false);
            context.mainContainer.addWidget(active.widget());
        }
        for (ViewEntry view : context.views) {
            boolean visible = view == active;
            for (AnimatedWidget toolbarWidget : view.loadedToolbarWidgets()) {
                if (toolbarWidget == null) continue;
                toolbarWidget.setVisible(visible);
                if (visible && !widgets.contains(toolbarWidget)) addDrawableChild(toolbarWidget);
            }
        }
        onViewChanged(context, active);
        if (active.widget() instanceof TerminalWidget terminal) {
            terminal.setFocused(true);
            setFocusedWidget(terminal);
        }
        updatePositions();
        if (pendingPack != null) return;
        persistBrowserViewContext(context);
        finishCollaborationInitialView(context);
    }

    private class TabContext {
        private Object instance;
        private Object id;
        private CollaborationGuestTarget guestTarget;
        private boolean guestReady;
        private boolean retryTerminalAdmission;
        private Container mainContainer;
        private final List<ViewEntry> views = new ArrayList<>();
        private ViewSwitcherWidget viewSwitcher;
        private List<ViewEntry> switcherViews = List.of();
        private int selectedViewIndex;
        private ServerScreenHost.ServerMetrics metrics;
        private ServerUiCapabilityProvider capabilityProvider;
        private Runnable capabilityListener;
        private ServerScreenHost.ServerState observedState = ServerScreenHost.ServerState.UNKNOWN;
        private TargetStamp stateStamp;
        private long stateVersion;
        private long serverViewGeneration;
        private boolean serverViewDirty;
        private Object proxyTarget;
        private TerminalSession proxySession;
        private TargetStamp proxyStamp;
        private ProxyView proxyView;

        private TabContext(Object instance, Object id) {
            this.instance = instance;
            this.id = id;
        }

        private void addView(AnimatedWidget widget, String icon, String hint, List<AnimatedWidget> toolbarWidgets) {
            views.add(new ViewEntry(widget, icon, hint, toolbarWidgets));
        }

        private void clearViews() {
            views.clear();
            switcherViews = List.of();
            if (viewSwitcher != null) viewSwitcher.clearViewBindings();
        }
    }

    private static final class ViewEntry {
        private AnimatedWidget widget;
        private Supplier<AnimatedWidget> loader;
        private Supplier<List<AnimatedWidget>> toolbarLoader;
        private ResourceContainerProvider resourceProvider;
        private final String icon;
        private final String hint;
        private List<AnimatedWidget> toolbarWidgets;

        private ViewEntry(AnimatedWidget widget, String icon, String hint, List<AnimatedWidget> toolbarWidgets) {
            this.widget = widget;
            this.icon = icon;
            this.hint = hint;
            this.toolbarWidgets = toolbarWidgets == null ? List.of() : toolbarWidgets;
        }

        private ViewEntry(Supplier<AnimatedWidget> loader, String icon, String hint) {
            this((AnimatedWidget) null, icon, hint, null);
            this.loader = loader;
        }

        private ViewEntry(Supplier<AnimatedWidget> loader, String icon, String hint, Supplier<List<AnimatedWidget>> toolbarLoader) {
            this(loader, icon, hint);
            this.toolbarLoader = toolbarLoader;
        }

        private AnimatedWidget widget() {
            return widget;
        }

        private String icon() {
            return icon;
        }

        private String hint() {
            return hint;
        }

        private List<AnimatedWidget> loadedToolbarWidgets() {
            return toolbarWidgets;
        }

        private boolean isLoaded() {
            return widget != null;
        }

        private void ensureLoaded() {
            if (widget == null && loader != null) {
                widget = loader.get();
                loader = null;
                if (toolbarLoader != null) {
                    toolbarWidgets = toolbarLoader.get();
                    toolbarLoader = null;
                }
            }
        }
    }

    private final class ServerTabStatusContext extends TabContext implements TabStatusContext {
        private static final long CONNECTION_REFRESH_MS = 30_000;
        private static final long COPIED_DISPLAY_MS = 2_000;
        private static final long NETWORK_REFRESH_MS = 30_000;
        private IconButton connectionWidget;
        private IconButton uptimeWidget;
        private IconButton cpuWidget;
        private IconButton ramWidget;
        private IconButton networkWidget;
        private CollaborationChannel.Connection guestConnection;
        private Object statusTarget;
        private String connectionInfo = "Loading...";
        private long copiedUntilMs;
        private long copyActionToken;
        private boolean connectionRequestInFlight;
        private long connectionRequestSequence;
        private long lastConnectionRequestAtMs;
        private boolean networkRequestInFlight;
        private long networkRequestSequence;
        private long nextNetworkRequestAtMs;
        private ServerScreenHost.NetworkView network;
        private final MetricsRequestGate metricsRequests = new MetricsRequestGate();
        private boolean metricsAdvertised;

        private ServerTabStatusContext(Object instance, Object id) {
            super(instance, id);
        }

        private Object target() {
            return ((TabContext) this).instance;
        }

        private ServerTerminalPlatform.Access access() {
            TerminalPlaceholder placeholder = terminalMessages.get(contextViewIds.get(this));
            return placeholder == null || placeholder.platform == null ? null : placeholder.platform.access();
        }

        private void resetTarget() {
            if (statusTarget == target()) return;
            statusTarget = target();
            connectionRequestSequence++;
            connectionRequestInFlight = false;
            lastConnectionRequestAtMs = 0;
            connectionInfo = "Loading...";
            copiedUntilMs = 0;
            copyActionToken++;
            clearNetwork();
            metricsAdvertised = metricsAvailable();
        }

        @Override
        public String getContextId() {
            return detailsTarget(target()).id();
        }

        @Override
        public void setupStatusBar(StatusBarBuilder builder) {
            resetTarget();
            if (connectionWidget == null) {
                connectionWidget = new IconButton.Builder().imagePath("clipboard.png").label(connectionInfo)
                        .hint("Click To Copy").autoWidthOnTextChange(true).size(0, 14).iconSize(12).iconPadding(2)
                        .transparent(true).animateElevation(false).entranceAnimation(false).elevateOnFocused(false).build();
            }
            if (uptimeWidget == null) uptimeWidget = statusButton("Uptime: -");
            if (cpuWidget == null) cpuWidget = statusButton("Cpu: -");
            if (ramWidget == null) ramWidget = statusButton("Ram: -");
            if (!metricsAvailable()) clearMetrics();
            if (networkWidget == null) {
                networkWidget = new IconButton.Builder().imagePath("network.png").label("")
                        .autoWidthOnTextChange(true).size(0, 14).iconSize(12).iconPadding(2)
                        .transparent(true).animateElevation(false).entranceAnimation(false).elevateOnFocused(false)
                        .onClick(this::showNetworkMenu).build();
                networkWidget.setOnRightClick(event -> showNetworkMenu());
            }
            updateConnectionWidget();
            updateNetworkWidget();
            builder.addLeftReserved(connectionWidget);
            builder.addLeftReserved(networkWidget);
            builder.addRight(uptimeWidget);
            builder.addRight(cpuWidget);
            builder.addRight(ramWidget);
        }

        private IconButton statusButton(String label) {
            return new IconButton.Builder().label(label).autoWidthOnTextChange(true).transparent(true)
                    .animateElevation(false).entranceAnimation(false).build();
        }

        private void refreshConnectionInfo(long nowMs) {
            resetTarget();
            refreshNetworkInfo(nowMs);
            if (access() != null || !addressAvailable()) {
                if (connectionRequestInFlight) connectionRequestSequence++;
                connectionRequestInFlight = false;
                lastConnectionRequestAtMs = 0;
                copiedUntilMs = 0;
                updateConnectionWidget();
                return;
            }
            if (connectionRequestInFlight) return;
            if (nowMs - lastConnectionRequestAtMs < CONNECTION_REFRESH_MS) return;
            lastConnectionRequestAtMs = nowMs;
            connectionRequestInFlight = true;
            long requestId = ++connectionRequestSequence;
            Object target = target();
            readServer(() -> screenHost().connectionInfo(target)).whenComplete((value, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                if (requestId != connectionRequestSequence) return;
                connectionRequestInFlight = false;
                if (closed || target() != target || !tabContexts.containsValue(this)) return;
                reportSharedMetrics(target, failure != null ? "Address Failed: " + message(failure)
                        : value == null || value.isBlank() ? "Address Empty" : "Address Received");
                updateConnectionInfo(failure == null ? value : "Unknown");
            }));
        }

        private void updateConnectionInfo(String value) {
            connectionInfo = value == null || value.isBlank() ? "Unknown" : value.endsWith(":25565")
                    ? value.substring(0, value.length() - 6) : value;
            updateConnectionWidget();
        }

        private void proxyAddressChanged(String address) {
            resetTarget();
            connectionRequestSequence++;
            connectionRequestInFlight = false;
            lastConnectionRequestAtMs = address.isBlank() ? 0 : System.currentTimeMillis();
            copiedUntilMs = 0;
            copyActionToken++;
            updateConnectionInfo(address.isBlank() ? "Loading..." : address);
        }

        private void updateConnectionWidget() {
            if (connectionWidget == null) return;
            ServerTerminalPlatform.Access access = access();
            if (access != null) {
                connectionWidget.setVisible(true);
                connectionWidget.setMessage(access.message());
                connectionWidget.setIcon("ReCollab.png");
                connectionWidget.setHint(access.message());
                connectionWidget.setOnClick(null);
                return;
            }
            CollaborationGuestTarget guest = screenHost().collaborationGuest(target());
            if (!addressAvailable() || guest != null && guest.pluginController() && "Unknown".equals(connectionInfo)) {
                connectionWidget.setVisible(false);
                connectionWidget.setOnClick(null);
                return;
            }
            connectionWidget.setVisible(true);
            boolean copied = System.currentTimeMillis() < copiedUntilMs;
            String address = connectionInfo;
            Object target = target();
            connectionWidget.setMessage(copied ? "Copied" : address);
            connectionWidget.setIcon(copied ? "checkmark.png" : "clipboard.png");
            connectionWidget.setHint("Click To Copy");
            connectionWidget.setOnClick("Unknown".equals(connectionInfo) || "Loading...".equals(connectionInfo) ? null : () -> {
                if (closed || getActiveContext() != this || target() != target || access() != null || !Objects.equals(connectionInfo, address)) return;
                try {
                    screenHost().application().setClipboard(address);
                    copiedUntilMs = System.currentTimeMillis() + COPIED_DISPLAY_MS;
                    long token = ++copyActionToken;
                    updateConnectionWidget();
                    UiTasks.runLater(COPIED_DISPLAY_MS, () -> screenHost().application().execute(() -> {
                        if (copyActionToken == token) {
                            copiedUntilMs = 0;
                            updateConnectionWidget();
                        }
                    }));
                    screenHost().application().notify("IP Copied", "Server Address Copied", ReSyncNotificationLevel.SUCCESS);
                } catch (RuntimeException ignored) {
                }
            });
        }

        private void clearNetwork() {
            networkRequestSequence++;
            networkRequestInFlight = false;
            nextNetworkRequestAtMs = 0;
            network = null;
            updateNetworkWidget();
        }

        private void refreshNetworkInfo(long nowMs) {
            if (CollaborationComposition.isGuest(target())) {
                if (network != null || networkRequestInFlight) clearNetwork();
                if (nowMs >= nextNetworkRequestAtMs) {
                    nextNetworkRequestAtMs = nowMs + 500;
                    updateNetworkWidget();
                }
                return;
            }
            if (access() != null) {
                if (network != null || networkRequestInFlight) clearNetwork();
                return;
            }
            if (networkRequestInFlight || nowMs < nextNetworkRequestAtMs) return;
            Object target = target();
            networkRequestInFlight = true;
            long requestId = ++networkRequestSequence;
            nextNetworkRequestAtMs = nowMs + NETWORK_REFRESH_MS;
            readServer(() -> screenHost().networkForServer(target)).whenComplete((view, failure) -> screenHost().application().execute(() -> {
                if (requestId != networkRequestSequence) return;
                networkRequestInFlight = false;
                if (closed || target() != target || !tabContexts.containsValue(this)) return;
                network = failure == null ? view : null;
                if (failure == null && detailsTarget(target).local()) nextNetworkRequestAtMs = Long.MAX_VALUE;
                updateNetworkWidget();
            }));
        }

        private void updateNetworkWidget() {
            if (networkWidget == null) return;
            if (CollaborationComposition.isGuest(target())) {
                CollaborationGuestTarget guest = screenHost().collaborationGuest(target());
                CollaborationChannel.Connection connection = guest == null ? CollaborationChannel.Connection.OFFLINE : guest.connection();
                if (connection == guestConnection) return;
                guestConnection = connection;
                networkWidget.setVisible(connection != CollaborationChannel.Connection.OFFLINE);
                networkWidget.setCompact(false);
                networkWidget.setMessage(connection.label());
                networkWidget.setHint("Copy ReCollab Connection Details");
                return;
            }
            guestConnection = null;
            networkWidget.setVisible(network != null);
            if (network == null) return;
            networkWidget.setMessage(network.name());
            networkWidget.setCompact(false);
            networkWidget.setCompact(width < 420 || networkWidget.getWidth() > width / 4);
            networkWidget.setHint("Manage " + network.name());
        }

        private void showNetworkMenu() {
            if (closed || getActiveContext() != this) return;
            if (CollaborationComposition.isGuest(target())) {
                CollaborationGuestTarget guest = screenHost().collaborationGuest(target());
                if (guest == null || !guest.active()) return;
                String report = guest.connectionReport();
                if (report.isEmpty()) return;
                screenHost().application().setClipboard(report);
                screenHost().application().notify("ReCollab", "Connection Details Copied", ReSyncNotificationLevel.SUCCESS);
                return;
            }
            if (network == null) return;
            String id = network.id();
            Object target = target();
            long account = serverHealthAccountGeneration;
            ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(ServerDetailsScreen.this);
            for (NetworkOverviewScreen.Section section : NetworkOverviewScreen.Section.values()) {
                if (section == NetworkOverviewScreen.Section.SETTINGS) menu.addSeparator();
                menu.addIconItem(section.label(), section.icon(), () -> {
                    if (closed || getActiveContext() != this || target() != target || account != serverHealthAccountGeneration
                            || network == null || !id.equals(network.id())) return;
                    screenHost().openNetworkSettings(ServerDetailsScreen.this, id, section);
                }, network.name());
            }
            showContextMenu(networkWidget.getX(), networkWidget.getY(), menu);
        }

        private MetricsRequest tryStartRequest(long nowMs) {
            return metricsRequests.tryStart(nowMs, CollaborationComposition.isGuest(target()) ? 5_000 : 1_000);
        }

        private boolean isCurrentRequest(MetricsRequest request) {
            return metricsRequests.current(request);
        }

        private void finishRequest(MetricsRequest request) {
            metricsRequests.finish(request);
        }

        private void lifecycleChanged(ServerScreenHost.ServerState state) {
            metricsRequests.transition(state);
        }

        private void invalidateMetricsRequest() {
            metricsRequests.invalidate();
        }

        private boolean addressAvailable() {
            if (!CollaborationComposition.isGuest(target())) return true;
            CollaborationGuestTarget guest = screenHost().collaborationGuest(target());
            return guest != null && guest.connectionInfoAvailable();
        }

        private boolean metricsAvailable() {
            if (!CollaborationComposition.isGuest(target())) return true;
            CollaborationGuestTarget guest = screenHost().collaborationGuest(target());
            return guest != null && guest.capabilities().availability(guest.view(), ServerUiCapabilityProvider.Capability.RESOURCES).available();
        }

        private void capabilitiesChanged() {
            updateConnectionWidget();
            boolean available = metricsAvailable();
            if (available == metricsAdvertised) return;
            metricsAdvertised = available;
            metricsRequests.invalidate();
            metricsRequests.lastRequestAtMs = 0;
            clearStatusMetrics(this, this);
        }

        private void update(ServerScreenHost.ServerMetrics usage) {
            if (usage == null) return;
            if (cpuWidget != null) cpuWidget.setVisible(true);
            if (ramWidget != null) ramWidget.setVisible(true);
            if (uptimeWidget != null) {
                uptimeWidget.setMessage("Uptime: " + formatUptime(usage.uptimeMs()));
                uptimeWidget.setHint("");
            }
            if (cpuWidget != null) cpuWidget.setMessage("CPU: " + formatCpuPercent(usage.cpuPercent()));
            if (ramWidget != null) ramWidget.setMessage("RAM: " + formatBytes(usage.memoryBytes()) + (usage.memoryLimitBytes() > 0 ? "/" + formatBytes(usage.memoryLimitBytes()) : ""));
        }

        private void clearMetrics() {
            boolean available = metricsAvailable();
            if (cpuWidget != null) cpuWidget.setVisible(available);
            if (ramWidget != null) ramWidget.setVisible(available);
            if (uptimeWidget != null) {
                uptimeWidget.setMessage(available ? "Uptime: -" : "Metrics Unavailable");
                uptimeWidget.setHint(available ? "" : "This Session Does Not Provide Uptime, CPU Or Memory Usage");
            }
            if (cpuWidget != null) cpuWidget.setMessage("CPU: -");
            if (ramWidget != null) ramWidget.setMessage("RAM: -");
        }
    }

    @Override
    public List<String> getLeftLines(){
        TabContext context = getActiveContext();
        if (context == null) return List.of("No Active Context");
        TerminalSession info = contextInfos.get(context);
        if (info != null && context.id instanceof NewTerminalTargetProvider.Shell shell) {
            return List.of("Mode: SSH Terminal", "Host: " + shell.name(), "Term ID: " + shell.id());
        }
        if (info != null && info.isLocalTerminalMode()) {
            return List.of("Mode: Local Terminal", "Term ID: " + info.getLocalTerminalId());
        }
        ServerScreenHost.ServerIdentity identity = screenHost().identity(context.instance);
        ServerScreenHost.ServerState state = stateOf(context.instance);
        ServerUiCapabilityProvider capabilities = screenHost().capabilities(screenHost().serverView(context.instance));
        String backend = identity.backendType().isBlank() ? "Unavailable" : identity.backendType();
        String console = capabilities.availability(screenHost().serverView(context.instance), ServerUiCapabilityProvider.Capability.CONSOLE).available()
                ? "Available" : "Unavailable";
        List<String> lines = new ArrayList<>(List.of("Mode: Server", "Server: " + detailsTarget(context.instance).name(),
                "State: " + state, "Backend: " + backend,
                "Console: " + console));
        return lines;
    }

    @Override
    public List<String> getRightLines(){
        TabContext context = getActiveContext();
        if (context == null) return List.of();
        List<String> info = new ArrayList<>();
        if (context.metrics != null) {
            info.add("Uptime: " + formatUptime(context.metrics.uptimeMs()));
            info.add("CPU: " + formatCpuPercent(context.metrics.cpuPercent()));
            info.add("Players: " + context.metrics.players() + (context.metrics.maxPlayers() > 0 ? "/" + context.metrics.maxPlayers() : ""));
        }
        ServerView view = knownView(context);
        var flows = remotelyClient.getFlowManager();
        if (view != null && view.capabilities() != null && flows != null) {
            var client = flows.existingFlowClient(view.capabilities().reSyncServerId(view.target()));
            if (client != null && client.isConnectedState() && knownView(context) == view) {
                info.add("LuckPerms: " + (client.isPluginChannelAvailable(LuckPermsManagementContract.CHANNEL_ID) ? "Available" : "Unavailable"));
            }
        }
        info.add("View: " + currentViewName(context));
        return info;
    }

    @Override
    public void onSuspended() {
        if (pendingPack != null) {
            super.onSuspended();
            return;
        }
        proxySuspended = true;
        stopStatusScheduler();
        closeProxyObservation();
        ReLog.logger(LogTypes.USER_INTERFACE).component(ServerDetailsScreen.class).with("tabs", tabContexts.size())
                .with("terminalViews", viewLeases.size()).debug("Server Details Suspended With Sessions Retained");
        super.onSuspended();
    }

    @Override
    public void onResumed() {
        super.onResumed();
        if (pendingPack != null) {
            packInstalls.refreshNow();
            return;
        }
        proxySuspended = false;
        updateStatusScheduler();
        ReLog.logger(LogTypes.USER_INTERFACE).component(ServerDetailsScreen.class).with("tabs", tabContexts.size())
                .with("terminalViews", viewLeases.size()).debug("Server Details Resumed");
        refreshTerminalViews(true);
        refreshActiveProxy();
    }

    private void logTerminal(String event, TabContext context) {
        ViewId view = contextViewIds.get(context);
        ViewLease lease = view == null ? null : viewLeases.get(view);
        ReLog.logger(LogTypes.NETWORK).component(ServerDetailsScreen.class).operation("Terminal View")
                .with("view", view == null ? "" : view.value()).with("guest", context != null && CollaborationComposition.isGuest(context.instance))
                .with("current", lease != null && lease.current()).debug(event);
    }

    private void logTerminalFailure(String phase, TabContext context, Throwable failure) {
        ViewId view = contextViewIds.get(context);
        ReLog.logger(LogTypes.NETWORK).component(ServerDetailsScreen.class).operation("Terminal View")
                .with("phase", phase).with("view", view == null ? "" : view.value())
                .with("guest", context != null && CollaborationComposition.isGuest(context.instance))
                .error("Terminal View Could Not Open", failure);
    }

    @Override
    public void removed(){
        if (pendingPack != null) {
            closed = true;
            closePackDetails();
            tabContexts.clear();
            super.removed();
            return;
        }
        presentPlayers(null);
        stopStatusScheduler();
        ScreenManager.getInstance().removePresentationListener(statusPresentation);
        ReLog.logger(LogTypes.USER_INTERFACE).component(ServerDetailsScreen.class).with("tabs", tabContexts.size())
                .with("terminalViews", viewLeases.size()).debug("Server Details Removed And Terminal Views Released");
        terminalScrollbarController.handleMouseReleased();
        terminalScrollbarController.setScrollController(null);
        scrollbarTerminal = null;
        clearCollaborationInitialView();
        closeServerRecovery();
        if (assistantPanel != null) { assistantPanel.close(); assistantPanel = null; }
        closed = true;
        closeProxyObservation();
        tabContexts.values().forEach(this::removeViewSwitcher);
        if (cachedServerHost == null) {
            super.removed();
            return;
        }
        CollaborationComposition.dismissWorldPicker(this, screenHost().collaborationGuest(instance));
        lifecycleTargetRequests.values().forEach(Async::cancel);
        lifecycleTargetRequests.clear();
        lifecyclePopupHosts.clear();
        lifecycleGuards.clear();
        pendingLifecycle.clear();
        lifecycleHealthPrompts.clear();
        proxyChanges.clear();
        if (serverHealthAuthStateListenerRegistered) {
            screenHost().removeAuthStateListener(serverHealthAuthStateListener);
            screenHost().removeInstanceChangeListener(terminalSourcesChanged);
            screenHost().removeNetworkChangeListener(networkChanged);
            serverHealthAuthStateListenerRegistered = false;
        }
        cancelNewTerminalTargetRequest();
        Async<NewTerminalTargetProvider.State> restoreRequest = terminalRestoreRequest;
        terminalRestoreRequest = null;
        if (restoreRequest != null) restoreRequest.cancel();
        if (terminalFilterRequest != null) terminalFilterRequest.cancel();
        terminalFilterRequest = null;
        hideServerHealthPopup();
        serverHealthChecksInFlight.clear();
        serverHealthRepairRequests.invalidate();
        if (resourcePoolController != null) {
            resourcePoolController.dispose();
            resourcePoolController = null;
        }
        disposeDevelopmentPanel();
        if (shouldClearBrowserDetailState(clearBrowserDetailStateOnRemove, browserRuntime(), remotelyClient != null)) remotelyClient.clearBrowserDetailState();
        else persistBrowserViewContext(getActiveContext());
        syncTabStoreFromTabs();
        destroyAllSessions();
        for (TabContext context : new ArrayList<>(tabContexts.values())) {
            if (context instanceof ServerTabStatusContext statusContext) statusContext.invalidateMetricsRequest();
            if (context.capabilityProvider != null && context.capabilityListener != null) {
                context.capabilityProvider.removeCapabilityListener(context.capabilityListener);
            }
            cleanupTarget(context.instance);
            clearPerServerState(context.instance);
            DevelopmentTabState development = developmentTabs.get(context);
            if (development != null) {
                cleanupTarget(development.remote);
                cleanupTarget(development.local);
                clearPerServerState(development.remote);
                clearPerServerState(development.local);
            }
        }
        restartListeners.clear();
        localControllerFailureNotices.clear();
        statusContexts.clear();
        tabContexts.clear();
        contextInfos.clear();
        developmentTabs.clear();
        super.removed();
    }

    static boolean shouldClearBrowserDetailState(boolean explicitClose, boolean browserRuntime, boolean hasClient) {
        return explicitClose && browserRuntime && hasClient;
    }

    private void releaseSession(TerminalSession session) {
        if (session == null) return;
        session.close();
        viewLeases.values().removeIf(lease -> lease == session.lease());
    }

    private void destroyAllSessions() {
        terminalViewGeneration++;
        Async<Void> recovery = terminalRecovery;
        terminalRecovery = null;
        if (recovery != null) recovery.cancel();
        new ArrayList<>(viewLeases.values()).forEach(ViewLease::close);
        viewLeases.clear();
        terminalAdmissions.clear();
        serverViews.clear();
        readyAdmissions.clear();
        terminalMessages.clear();
        terminalTargetGenerations.clear();
        viewIds.clear();
        contextViewIds.clear();
    }

    private static final class EmptyApplicationHost implements ApplicationHost {
        @Override public void setScreen(Screen screen) {
        }

        @Override public Screen getCurrentScreen() {
            return null;
        }

        @Override public void ensureTextRenderer() {
        }

        @Override public MinecraftGameAssets getGameAssets() {
            return MinecraftGameAssets.EMPTY;
        }

        @Override public Object getFontIdentifier(String namespace, String path) {
            return null;
        }

        @Override public void openParentScreen(Screen currentScreen, Object parent) {
        }

        @Override public void setClipboard(String text) {
        }

        @Override public boolean shouldCloseRootScreen() {
            return false;
        }

        @Override public String getGameVersion() {
            return "";
        }

        @Override public String getGameUserName() {
            return "";
        }

        @Override public String getGameUUID() {
            return "";
        }
    }

    private ApplicationHost host() {
        return screenHost().application();
    }

    private static String message(Throwable failure) {
        if (failure == null) return "Unknown Error";
        Throwable current = failure;
        while (current.getCause() != null) current = current.getCause();
        String message = current.getMessage();
        return message == null || message.isBlank() ? "Unknown Error" : message;
    }
}
