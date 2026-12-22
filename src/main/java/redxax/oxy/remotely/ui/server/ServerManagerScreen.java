package redxax.oxy.remotely.ui.server;

import restudio.rebase.instance.InstanceState;
import restudio.rebase.content.ContentModels.Namespace;
import restudio.rebase.content.ContentModels.PackDraft;
import restudio.rebase.content.app.PackInstalls;
import restudio.rebase.backend.DeveloperCapabilityProviders;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.controller.ControllerUpdateNotice;
import restudio.rebase.developer.search.WorkspaceFileIndex;
import restudio.rebase.developer.search.WorkspaceFileCatalog;
import restudio.rebase.developer.search.LogStartSearch;
import restudio.rebase.developer.search.BackupStartSearch;
import restudio.rebase.resource.marketplace.ResourceStartSearch;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.controller.ControllerRecoveryReview;
import restudio.rebase.ui.widgets.LifecycleButtonWidget;
import restudio.rebase.ui.widgets.StartCommandTerminal;
import redxax.oxy.remotely.network.NetworkAdoptionReport;
import redxax.oxy.remotely.network.HostedNetworkClient;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Snapshot;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyRecentItem;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistry;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.discord.DiscordRpcBridge;
import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkDissolvePending;
import redxax.oxy.remotely.network.NetworkGroupAttachmentTransaction;
import redxax.oxy.remotely.network.NetworkManager;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.NetworkRuntimeNodePresence;
import redxax.oxy.remotely.network.NetworkRuntimeNodeStatus;
import redxax.oxy.remotely.network.NetworkRuntimeSnapshot;
import redxax.oxy.remotely.ui.widgets.ReactorPlanWidget;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.restudio.api.ReStudioAdminClient;
import restudio.rebase.collaboration.DirectControllerLink;
import restudio.rescreen.platform.Async;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.desktop.DesktopBounds;
import restudio.rescreen.ui.desktop.DesktopGrid;
import restudio.rescreen.ui.desktop.DesktopGroup;
import restudio.rescreen.ui.desktop.DesktopGroupWidget;
import restudio.rebase.ui.widgets.account.ReStudioInboxButton;
import restudio.rebase.ui.screens.collaboration.CollaborationScreen;
import restudio.rescreen.ui.desktop.DesktopIconWidget;
import restudio.rescreen.ui.desktop.DesktopMetrics;
import restudio.rescreen.ui.desktop.DesktopShellScreen;
import restudio.rescreen.ui.desktop.DesktopTaskbarHelper;
import restudio.rescreen.ui.desktop.StartEntry;
import restudio.rescreen.ui.desktop.StartMenuWidget;
import restudio.rescreen.ui.desktop.StartHistory;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.TabsManager;
import restudio.rescreen.ui.rescreen.layout.DesktopLayout;
import restudio.rescreen.ui.rescreen.layout.FreeLayout;
import restudio.rescreen.ui.widgets.*;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;
import restudio.rescreen.util.Sound;

import java.lang.ref.WeakReference;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static restudio.rescreen.util.SoundUtils.playSound;

public class ServerManagerScreen extends DesktopShellScreen {
    private static final Identifier PACK_FALLBACK = Identifier.icon("download.png");
    private static WeakReference<ControllerPicker> controllerPicker = new WeakReference<>(null);
    @Override
    protected HttpTransport desktopWeatherTransport() { return serverHost().weatherTransport(); }
    private final RemotelyClient remotelyClient;
    private ServerScreenHost cachedServerHost;
    private CreationChoices creationChoices;
    private PopupWidget remoteHostTypePopup;
    private PopupWidget remoteHostPopup;
    private PopupWidget controllerPairing;
    private boolean remoteHostEditorRequested;
    private TextInputWidget remoteHostNameInput;
    private TextInputWidget remoteHostUserInput;
    private TextInputWidget remoteHostIpInput;
    private TextInputWidget remoteHostPortInput;
    private TextInputWidget remoteHostPasswordInput;
    private TextInputWidget remoteHostSftpPasswordInput;
    private TextInputWidget remoteHostKeyPathInput;
    private MountableButtonWidget remoteHostKeyUpload;
    private ToggleWidget remoteHostApproveRoot;
    private byte[] remoteHostPrivateKey = new byte[0];
    private Async<ServerScreenHost.HostView> remoteHostSetup;
    private PopupWidget remoteHostFingerprint;
    private PopupWidget remoteHostActionPopup;
    private PopupWidget webHostPairingPopup;
    private Async<Void> webHostPairingAttempt;
    private String browserHostAccount = "";
    private boolean refreshingBrowserHosts;
    private TextInputWidget remoteHostKeyPassphraseInput;
    private TextInputWidget remoteHostRegistryPathInput;
    private TextInputWidget remoteHostHomeInput;
    private RemoteHostType remoteHostType = RemoteHostType.SSH;
    private TabSwitchWidget remoteHostAuthModeSwitch;
    private TabsManager.Tab remoteHostEditTab;
    private MountableButtonWidget remoteHostUpdate;
    private long remoteHostFormGeneration;
    private final Object parent;
    private IconButton userButton;
    private ReStudioAdminClient.State adminState = ReStudioAdminClient.State.NONE;
    private String adminAccountKey = "";
    private long adminStateGeneration;
    private boolean allUsers;
    private boolean serverManagerContextMenuPressed;
    private String startHistoryAccount;
    private RemotelyConfigStore startHistoryConfig;
    private String startInventoryAuthority = "";
    private Object startInventoryApi;
    private StartSources searchSources;

    private boolean networkOperationInFlight;
    private final Set<String> deletingServers = new HashSet<>();

    private static final String ROW_REMOTE_HOST_USER = "remoteHostUser";
    private static final String ROW_REMOTE_HOST_IP = "remoteHostIp";
    private static final String ROW_REMOTE_HOST_PORT = "remoteHostPort";
    private static final String ROW_REMOTE_HOST_PASSWORD = "remoteHostPassword";
    private static final String ROW_REMOTE_HOST_SFTP_PASSWORD = "remoteHostSftpPassword";
    private static final String ROW_REMOTE_HOST_AUTH_MODE = "remoteHostAuthMode";
    private static final String ROW_REMOTE_HOST_KEY_PATH = "remoteHostKeyPath";
    private static final String ROW_REMOTE_HOST_KEY_UPLOAD = "remoteHostKeyUpload";
    private static final String ROW_REMOTE_HOST_PASSPHRASE = "remoteHostPassphrase";
    private static final String ROW_REMOTE_HOST_REGISTRY_PATH = "remoteHostRegistryPath";
    private static final String ROW_REMOTE_HOST_CONTROLLER_UPDATE = "remoteHostControllerUpdate";
    private static final String ROW_REMOTE_HOST_ROUTE = "remoteHostRoute";
    private static final String ROW_REMOTE_HOST_STORAGE = "remoteHostStorage";
    private static final String ROW_REMOTE_HOST_CONNECTION_SETUP = "remoteHostConnectionSetup";
    private static final String ROW_REMOTE_HOST_LAST_REQUEST = "remoteHostLastRequest";
    private static final String ROW_REMOTE_HOST_CREATION = "remoteHostCreation";
    private static final String ROW_REMOTE_HOST_WEB_PAIRING = "remoteHostWebPairing";
    private static final String ROW_REMOTE_HOST_HOME = "remoteHostHome";

    private enum RemoteHostType {
        SSH("SSH", "SSH", "Connect With A Password Or SSH Key", false),
        PTERO("PTERO", "Pterodactyl", "Connect Your Panel With A Client API Key", true),
        CALAGOPUS("CALAGOPUS", "Calagopus", "Connect Your Panel With An API Key", true),
        CRAFTY("CRAFTY", "Crafty Controller", "Connect Your Panel With An API Token", true);

        private final String id;
        private final String label;
        private final String description;
        private final boolean panel;

        RemoteHostType(String id, String label, String description, boolean panel) {
            this.id = id;
            this.label = label;
            this.description = description;
            this.panel = panel;
        }

        private static RemoteHostType fromId(String id) {
            for (RemoteHostType type : values()) {
                if (type.id.equalsIgnoreCase(id)) return type;
            }
            throw new IllegalArgumentException("Unknown Host Type: " + id);
        }
    }

    private static Identifier unknown, serverIcon, paper, vanilla, fabric, forge, neoforge, waterfall, velocity, leaf, quilt, spigot, bukkit, purpur;
    private final List<ServerModels.ClientServerView> restudioInstances = new ArrayList<>();
    private final Map<String, ServerModels.ClientServerView> restudioServerViews = new HashMap<>();
    private String restudioInstancesAccount = "";
    private long restudioInventoryRevision;
    private final Map<String, ServerModels.ClientServerView> browserServers = new LinkedHashMap<>();
    private final ServerIconManager iconManager;
    private final ServerScreenHost.InstanceRefresh instanceRefresh;
    private boolean displayedOnce;
    private boolean initializedOnce;
    private int remoteHostSelectionToken;
    private static final long PTERO_STATE_POLL_MS = 30_000L;
    private long lastPteroStatePollMs;
    private boolean pteroStatePollInFlight;
    private Container noServersOverlay;
    private boolean noServersOverlayVisible;
    private IconMessage localNoServersIcon;
    private IconMessage reactorsNoServersIcon;
    private IconMessage collaborationNoServersIcon;
    private IconMessage pteroNoServersIcon;
    private IconMessage sshNoServersIcon;
    private IconButton reactorInfo;
    private IconButton pteroInfo;
    private final List<ReactorPlanWidget> reactorPlanCards = new ArrayList<>();
    private final List<ServerModels.Plan> reactorPlans = new ArrayList<>();
    private String selectedReactorPlanName;
    private boolean reactorPlanSelectionVisible;
    private static final int REACTOR_PLAN_CARD_GAP = 14;
    private static final int REACTOR_PLAN_CARD_SIDE_MARGIN = 14;
    private long lastPersistentLocalProcessPollMs;
    private volatile boolean persistentLocalProcessPollInFlight;
    private static final long PERSISTENT_LOCAL_PROCESS_POLL_MS = 2000;
    private final Runnable statusPresentation = this::scheduleStatusPolling;
    private boolean watchingStatus;
    private Object statusScope;
    private TaskScheduler.ScheduledTask statusTimer;
    private boolean restoringHostTab;
    private List<String> hostTabOrder = List.of();
    private TabsManager.Tab localStatusTab;
    private List<StatusCard> localStatusCards = List.of();
    private long localStatusRevision;
    private final Map<TabsManager.Tab, List<StatusCard>> sshStatusCards = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, ControllerUpdateNotice> sshUpdateOffers = new IdentityHashMap<>();
    private List<StatusCard> observedCards = List.of();
    private final List<AutoCloseable> stateSubscriptions = new ArrayList<>();
    private final Runnable instanceChangeListener = this::queueStartSourceRefresh;
    private final Runnable networkChangeListener = () -> ScreenManager.getInstance().execute(this::refreshNetworks);
    private final Runnable runtimeChangeListener = this::queueServerRefresh;
    private final Runnable authStateListener = this::refreshForAuthStateChange;
    private List<ServerModels.ClientServerView> collaborationViews = List.of();
    private List<SharedCard> collaborationCards = List.of();
    private record SharedCard(String id, String name, String version, String software, String loader, String icon) { }
    private final Consumer<Snapshot> collaborationListener = this::collaborationChanged;
    private boolean collaborationListening;
    private boolean collaborationReadyRegistered;
    private boolean networkFetchInFlight;
    private long contextMenuRequestGeneration;
    private long restudioFetchGeneration;
    private boolean restudioFetchInFlight;
    private String restudioFetchAccount = "";
    private long callbackGeneration;
    private long networkFetchGeneration;
    private boolean networkRefreshRequired;
    private Notification networkRefreshFailure;
    private Notification restudioRefreshFailure;
    private List<DesktopGroup> instanceGroups = new ArrayList<>();
    private List<ServerScreenHost.NetworkView> networkViews = List.of();
    private List<ServerScreenHost.NetworkSetup> networkSetups = List.of();
    private List<ServerScreenHost.NetworkView> accountNetworkViews = List.of();
    private ServerScreenHost.AccountIdentity networkViewsAccount;
    private String networkViewsSession;
    private List<ServerModels.ClientServerView> currentServerViews = List.of();
    private final Map<TabsManager.Tab, List<ServerModels.ClientServerView>> pendingServerViews = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, List<ServerModels.ClientServerView>> directInventory = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, List<ServerModels.ClientServerView>> visibleInventory = new IdentityHashMap<>();
    private static final int SERVER_ICON_BATCH = 12;
    private static final long SERVER_ICON_BUDGET_NANOS = 2_000_000L;
    private final Map<TabsManager.Tab, ServerLoad> serverLoads = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, PackList> packLists = new IdentityHashMap<>();
    private final Set<TabsManager.Tab> dirtyTabs = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<TabsManager.Tab, Set<Object>> hostRefreshes = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, Long> tabChanges = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, Long> hostVersions = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, Long> loadedHostVersions = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, List<HostRow>> hostRows = new IdentityHashMap<>();
    private final Map<TabsManager.Tab, TabStamp> loadedTabs = new IdentityHashMap<>();
    private long inventoryChange;
    private long runtimeChange;
    private long restudioChange;
    private long collaborationChange;
    private long presentationChange;
    private long serverLoadTicket;
    private boolean serverLoadsSuspended;
    private record TabStamp(Object data, Container container, ServerScreenHost host, Object api, Object config,
                            ServerScreenHost.AccountIdentity account, String session, long generation, long inventory, long runtime,
                            long restudio, long restudioRevision, long collaboration, long presentation, long requested,
                            List<ServerScreenHost.NetworkView> networks, List<ServerScreenHost.NetworkSetup> setups) { }
    private record TargetRef(Object value) {
        @Override public boolean equals(Object other) { return other instanceof TargetRef target && value == target.value; }
        @Override public int hashCode() { return System.identityHashCode(value); }
    }
    private record HostLimits(Integer memory, Integer swap, Integer disk, Integer io, Integer cpu, String threads) { }
    private record HostRow(String id, String order, ServerScreenHost.ServerIdentity identity, ServerScreenHost.ServerState state,
                           ServerScreenHost.ServerIconAccent accent, TargetRef target, String name, String version, String loader,
                           String software, String uuid, String description, String ip, int port, String ipAlias, String subdomain,
                           String fullDomain, String nodeName, String sftpIp, int sftpPort, String sftpUser, HostLimits limits,
                           String invocation, String dockerImage, boolean suspended, boolean installing, boolean linkedModpack,
                           String backendType, Map<String, String> environment, ServerScreenHost.NetworkView network) { }
    private record HostResult(List<ServerModels.ClientServerView> servers, List<HostRow> rows) { }
    private final Set<String> pendingNetworkMembershipInstances = new HashSet<>();
    private boolean instanceChangeListenerRegistered;
    private boolean authStateListenerRegistered;
    private volatile boolean reactiveRefreshEnabled;

    private record AccountAvatarFence(long generation, ServerScreenHost host, ServerScreenHost.AccountIdentity account) {
    }

    public ServerManagerScreen(Object parent, RemotelyClient remotelyClient) {
        super();
        this.parent = parent;
        this.remotelyClient = remotelyClient;
        setStartCatalog(remotelyClient.getComposition().startCatalog());
        ServerScreenHost host = remotelyClient.getHost().serverScreenHost(remotelyClient);
        this.cachedServerHost = host;
        this.instanceRefresh = host.instanceRefresh();
        this.iconManager = new ServerIconManager(host.iconProvider());
        this.preserveStateOnDisplay = true;
    }

    public String getDesktopAppId() {
        return "server-manager";
    }

    public String getDesktopAppTitle() {
        return "Server Manager";
    }

    public String getDesktopAppIconPath() {
        return "remotely.png";
    }

    @Override
    public boolean shouldForceSuperScreen() {
        return Config.desktopMode;
    }

    private ServerScreenHost serverHost() {
        if (cachedServerHost == null) {
            cachedServerHost = remotelyClient.getHost().serverScreenHost(remotelyClient);
        }
        return cachedServerHost;
    }

    private boolean browserRuntime() {
        return remotelyClient.getComposition().environment() == RemotelyComposition.Environment.BROWSER;
    }

    private static String hostTabKey(Object data) {
        if (data instanceof ServerScreenHost.HostView host) {
            return "remote:" + host.id();
        }
        if ("RESTUDIO_MARKER".equals(data)) {
            return "restudio";
        }
        if ("RECOLLAB_MARKER".equals(data)) return "recollab";
        return data == null ? "local" : "";
    }

    private void restoreBrowserHostTab() {
        if (!browserRuntime() || !serverHost().authenticated()) {
            return;
        }
        selectHostTab(remotelyClient.getBrowserViewState().hostKey());
    }

    private boolean selectHostTab(String key) {
        if (key.isBlank()) return false;
        for (int index = 0; index < tabs().getTabs().size(); index++) {
            TabsManager.Tab tab = tabs().getTabs().get(index);
            if (key.equals(hostTabKey(tab.getData()))) {
                tabs().setActiveTab(index);
                return true;
            }
        }
        return false;
    }

    private boolean isActiveScreen() {
        return reactiveRefreshEnabled && ScreenManager.getInstance().getCurrentScreen() == this;
    }

    private boolean isCurrentTab(TabsManager.Tab tab) {
        return isActiveScreen() && tab != null && tabs().getTabs().contains(tab);
    }

    private boolean isCurrentCallback(long generation) {
        return isActiveScreen() && generation == callbackGeneration;
    }

    private boolean reactorOnlyServerManager() {
        return serverHost().serverManagerMode() == ServerScreenHost.ServerManagerMode.REACTOR_ONLY;
    }


    @Override
    public void init() {
        super.init();
        reactiveRefreshEnabled = true;
        serverLoadsSuspended = false;
        attachCollaborationListener();
        startSources().attach(this);
        if (!authStateListenerRegistered) {
            serverHost().addAuthStateListener(authStateListener);
            authStateListenerRegistered = true;
        }
        DiscordRpcBridge.setManagerActive();
        if (initializedOnce) {
            registerInstanceChangeListener();
            registerNetworkChangeListener();
            registerRuntimeChangeListener();
            initNoServersOverlay();
            if (Config.desktopMode) addDesktopControls();
            if (Config.desktopMode && taskbarHelper != null) {
                taskbarHelper.attach();
            }
            refreshAccountButton();
            if (authenticated() || reactorOnlyServerManager()) {
                maybeAddReStudioTab();
            } else {
                removeReStudioTab();
            }
            TabsManager.Tab activeTab = tabs().getActiveTab();
            if (activeTab != null) setActiveContainer(activeTab.getContainer());
            updateManagerActionControls();
            updatePositions();
            if (networkAccountChanged()) refreshForAuthStateChange();
            else if (networkRefreshRequired) refreshNetworks();
            if (reactorOnlyServerManager()) loadBrowserHostTabs();
            loadServersForCurrentTab();
            return;
        }
        registerInstanceChangeListener();
        registerNetworkChangeListener();
        registerRuntimeChangeListener();
        instanceRefresh.prepare();
        refreshInventoryViews();
        loadIcons();
        createPopups();

        Map<String, Identifier> defaultIcons = new HashMap<>();
        defaultIcons.put("vanilla", vanilla);
        defaultIcons.put("fabric", fabric);
        defaultIcons.put("forge", forge);
        defaultIcons.put("neoforge", neoforge);
        defaultIcons.put("paper", paper);
        defaultIcons.put("purpur", purpur);
        defaultIcons.put("quilt", quilt);
        defaultIcons.put("spigot", spigot);
        defaultIcons.put("bukkit", bukkit);
        defaultIcons.put("leaf", leaf);
        defaultIcons.put("velocity", velocity);
        defaultIcons.put("waterfall", waterfall);
        defaultIcons.put("unknown", unknown);
        iconManager.setDefaultIcons(defaultIcons);

        int taskbarHeight = DesktopMetrics.DEFAULT_TASKBAR_HEIGHT;
        ServerScreenHost.AccountIdentity account = serverHost().accountIdentity();

        userButton = new IconButton.Builder()
            .imagePath(account.avatarAsset())
            .label(accountLabel(account))
            .onClick(this::onAccountButtonClick)
            .size(18, 18)
            .autoWidthOnTextChange(true)
            .build();

        IconButton terminalButton = new IconButton.Builder()
            .imagePath("terminal.png")
            .hint("Terminal")
            .onClick(() -> serverHost().openGlobalTerminal(this))
            .size(18, 18)
            .autoWidthOnTextChange(true)
            .build();

        IconButton fileExplorerButton = new IconButton.Builder()
            .imagePath("explorer.png")
            .hint("File Explorer")
            .onClick(this::openFileExplorer)
            .size(18, 18)
            .autoWidthOnTextChange(true)
            .build();

        IconButton settingsButton = new IconButton.Builder()
            .imagePath("remotely.png")
            .hint("Settings")
            .onClick(() -> serverHost().openSettings(this))
            .size(18, 18)
            .autoWidthOnTextChange(true)
            .build();

        remotelyClient.getComposition().assistant(remotelyClient);

        setupDesktopTaskbar(taskbarHeight);
        var headerBuilder = header();
        ServerScreenHost.EnvironmentNotice notice = serverHost().environmentNotice();
        if (!Config.desktopMode && notice.visible()) {
            headerBuilder.primary(new IconButton.Builder().imagePath(notice.icon()).label(notice.label()).hint(notice.description())
                    .active(false).size(18, 18).autoWidthOnTextChange(true).build());
        }
        if (serverHost().supports(ServerScreenHost.Action.GLOBAL_TERMINAL)) headerBuilder.primary(terminalButton);
        if (serverHost().supports(ServerScreenHost.Action.FILE_EXPLORER)) headerBuilder.primary(fileExplorerButton);
        if (!Config.desktopMode && serverHost().supports(ServerScreenHost.Action.HOST_SETTINGS)) headerBuilder.primary(settingsButton);
        if (serverHost().supports(ServerScreenHost.Action.SIGN_IN) || serverHost().supports(ServerScreenHost.Action.SIGN_OUT)) headerBuilder.primary(userButton);
        headerBuilder.build();
        refreshAdminState();
        if (Config.desktopMode) addDesktopControls();
        refreshAccountAvatar();

        if (Config.desktopMode) {
            taskbarHelper = new DesktopTaskbarHelper(this, header(), header().leftButtons.size(), () -> desktopBounds().taskbarTabs().x());
            if (serverHost().supports(ServerScreenHost.Action.GLOBAL_TERMINAL)) {
                taskbarHelper.pinApp("server-details", terminalButton, () -> serverHost().openGlobalTerminal(this), "Terminal");
            }
            if (serverHost().supports(ServerScreenHost.Action.FILE_EXPLORER)) {
                taskbarHelper.pinApp("file-explorer", fileExplorerButton, this::openFileExplorer, "File Explorer");
            }
            taskbarHelper.attach();
        } else {
            taskbarHelper = null;
        }

        TabsManager.Builder tabsBuilder = tabs().builder()
            .rightToLeft(true)
            .allowAdd(true)
            .allowReorder(true)
            .allowRename(false).allowDetach(false).allowClose(false)
            .onPlusButtonClicked(() -> runManagerAction(ServerScreenHost.Action.REMOTE_HOST,
                    () -> serverHost().openRemoteHost(this)))
            .onTabSelected(this::onHostTabSelected)
            .onTabsReordered(this::saveHostTabOrder)
            .onTabClosed(this::closeServerTab)
            .onTabContextMenu(this::onHostTabContextMenu);
        layoutDesktopTabs(tabsBuilder);
        tabsBuilder.animateTabLayout(true).build();
        updateManagerActionControls();

        DesktopBounds.Bounds contentBounds = desktopBounds().content();
        Container desktopContainer = createContainer("desktop", contentBounds.x(), contentBounds.y(), contentBounds.width(), contentBounds.height());
        desktopContainer.scheduleHiddenChildrenOnly();
        DesktopLayout localLayout = new DesktopLayout();
        localLayout.setOnReorder(() -> saveServerOrder(desktopContainer, null));
        configureNetworkDrop(localLayout);
        desktopContainer.layout(localLayout).backgroundDrawing(false).enableSelecting(true).enableDoubleClick(false).disableScissorRegion(true).enableDoubleClick(false);

        setActiveContainer(desktopContainer);
        initNoServersOverlay();
        populateHostTabs();
        applyDesktopContentBounds();
        updatePositions();
        initializedOnce = true;
        if (remoteHostEditorRequested) openRemoteHostEditor();
    }

    protected void setupNoServersOverlay(Container overlayContainer) {
        localNoServersIcon = new IconMessage(0, 0, 64, 64, "No Local Servers\nChoose Create To Start", "remotely.png");
        reactorsNoServersIcon = new IconMessage(0, 0, 64, 64,
            "Reactor By ReStudio\nHigh-End & Affordable\nHosting For Everyone.\nOrder And Control Your\nServer Right Here & Now!", "Reactor.png");
        collaborationNoServersIcon = new IconMessage(0, 0, 64, 64, "No ReCollab Servers\nPaired And Shared Servers Appear Here", "ReCollab.png");
        pteroNoServersIcon = new IconMessage(0, 0, 64, 64, "Panel Host\nLoading Servers...\nOpen Your Panel If No Servers Appear.", "server.png");
        sshNoServersIcon = new IconMessage(0, 0, 64, 64, "No Servers On This Host", "server.png");
        reactorInfo = new IconButton.Builder().size(300, 18).label(authenticated() ? "Learn More Here" : "Sign In").imagePath("external").autoWidthOnTextChange(true).onClick(this::openReactorAccessAction).build();
        pteroInfo = new IconButton.Builder().size(300, 18).label("Open Panel").imagePath("external").autoWidthOnTextChange(true).onClick(this::openActivePteroPanel).build();

        noServersOverlay.addWidget(localNoServersIcon);
        noServersOverlay.addWidget(reactorsNoServersIcon);
        noServersOverlay.addWidget(collaborationNoServersIcon);
        noServersOverlay.addWidget(pteroNoServersIcon);
        noServersOverlay.addWidget(sshNoServersIcon);
        noServersOverlay.addWidget(reactorInfo);
        noServersOverlay.addWidget(pteroInfo);
    }

    private void ensureReactorPlanSelectionCardsCreated() {
        if (!reactorPlanCards.isEmpty()) {
            return;
        }
        for (int i = 0; i < 3; i++) {
            ReactorPlanWidget card = new ReactorPlanWidget(0, 0, 232, 132, null);
            card.setVisible(false);
            card.setActive(false);
            final int planIndex = i;
            card.setOnAction(() -> {
                if (!reactorPlanSelectionVisible) {
                    return;
                }
                if (planIndex >= reactorPlans.size()) {
                    return;
                }
                onReactorPlanSelected(reactorPlans.get(planIndex));
            });
            reactorPlanCards.add(card);
            addDrawableChild(card);
        }
    }

    private void initNoServersOverlay() {
        if (noServersOverlay != null) {
            if (!widgets.contains(noServersOverlay)) addDrawableChild(noServersOverlay);
            return;
        }
        DesktopBounds.Bounds contentBounds = desktopBounds().content();
        noServersOverlay = createContainer("server_manager_no_servers_overlay", contentBounds.x(), contentBounds.y(), contentBounds.width(), contentBounds.height());
        noServersOverlay.layout(new FreeLayout()).columns(1).padding(4).scrolling(false).enableSelecting(false).backgroundDrawing(false).disableScissorRegion(true);
        noServersOverlay.setVisible(false);
        noServersOverlay.setActive(false);
        setupNoServersOverlay(noServersOverlay);
        addDrawableChild(noServersOverlay);
    }

    private void updateNoServersOverlayVisibility(boolean visible) {
        if (noServersOverlay == null) {
            return;
        }

        Object tabData = (tabs().getActiveTab() != null) ? tabs().getActiveTab().getData() : null;
        updateOverlayIcons(tabData);
        if (visible && !setupsFor(tabData).isEmpty()) visible = false;

        if (noServersOverlayVisible == visible) {
            return;
        }
        noServersOverlayVisible = visible;
        noServersOverlay.setVisible(visible);
        noServersOverlay.setActive(visible);
    }

    private void showUserMenu() {
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(this);
        if (serverHost().impersonating()) {
            builder.addIconItem("Stop Impersonating", "person.png", this::stopImpersonating, "Return To Your Account");
        } else if (adminState.admin()) {
            builder.addIconItem("Impersonate User", "person.png", () -> ScreenManager.getInstance().setScreen(new AdminUsersScreen(this, serverHost())), "");
            builder.addIconItem(allUsers ? "Show My Servers" : "All Users' Servers", "twoPersons.png", this::toggleAllUsers, "Ctrl+Alt+A");
        }
        builder.addHeaderButton("ReCollab.png", () -> CollaborationScreen.open(this, "", ""), "ReCollab");
        if (serverHost().supports(ServerScreenHost.Action.INBOX)) {
            builder.addHeaderButton(new ReStudioInboxButton(() -> serverHost().openInbox(this)));
        }
        if (serverHost().supports(ServerScreenHost.Action.REPORTS)) {
            builder.addHeaderButton("report.png", () -> serverHost().openReports(this), "Reports And Feedback");
        }
        if (serverHost().supports(ServerScreenHost.Action.RESOURCES)) {
            builder.addHeaderButton("pool.png", () -> serverHost().openResources(this), "Resources");
        }
        if (serverHost().supports(ServerScreenHost.Action.SIGN_OUT)) {
            builder.addConfirmHeaderButton("close.png", () -> serverHost().signOut(this), "Sign Out", ThemeManager.getAccent("danger"));
        }
        showContextMenu(userButton.getX(), desktopBounds().taskbar().y(), builder);
    }

    public static void showControllerRecovery(ServerScreenHost serverHost) {
        ScreenManager screens = ScreenManager.getInstance();
        var owner = screens.getCurrentScreen();
        ControllerPicker current = controllerPicker.get();
        if (current != null && current.popup.isVisible() && current.popup.isActive()) {
            current.popup.show();
            return;
        }
        serverHost.remoteHosts().whenComplete((remoteHosts, failure) -> screens.execute(() -> {
            if (screens.getCurrentScreen() != owner) return;
            ControllerPicker open = controllerPicker.get();
            if (open != null && open.popup.isVisible() && open.popup.isActive()) return;
            if (failure != null) {
                if (serverHost.reviewLocalControllerRecovery()) return;
                Notification.error("Controller Recovery Unavailable", failure);
                return;
            }
            List<ServerScreenHost.HostView> hosts = remoteHosts.stream().filter(host -> !host.panel()).toList();
            if (hosts.isEmpty()) {
                if (serverHost.reviewLocalControllerRecovery()) return;
                serverHost.recoveryProjection(null).whenComplete((projection, problem) -> screens.execute(() -> {
                    if (screens.getCurrentScreen() == owner) browseRecovery(serverHost, null, "Local", projection, problem);
                }));
                return;
            }
            ControllerPicker picker = new ControllerPicker(serverHost, hosts);
            controllerPicker = new WeakReference<>(picker);
            picker.popup.show();
        }));
    }

    private static void browseRecovery(ServerScreenHost host, ServerScreenHost.HostView remote, String name, ControllerProjection projection, Throwable failure) {
        if (failure == null) {
            ControllerRecoveryReview.browse(projection.transport(), name, projection::refreshCommitted, null,
                    remote == null ? null : workspaces -> host.desktopRecovery(remote, projection, workspaces));
        } else if (!(failure instanceof Async.Cancellation)) {
            Notification.error(name + " · Controller Recovery Unavailable", failure);
        }
    }

    private static final class ControllerPicker {
        private final ServerScreenHost host;
        private final PopupWidget popup;
        private boolean connecting;

        private ControllerPicker(ServerScreenHost host, List<ServerScreenHost.HostView> remotes) {
            this.host = host;
            popup = new PopupWidget.Builder("Choose Controller").width(300).setAntiOutOfBound(true).virtualizeRows(true).build();
            popup.addRow("", new MountableButtonWidget.Builder("Local").description("Controller On This Device").onClick(() -> choose(null)).build());
            for (ServerScreenHost.HostView remote : remotes) {
                popup.addRow("", new MountableButtonWidget.Builder(remote.name()).description("SSH Controller").onClick(() -> choose(remote)).build());
            }
        }

        private void choose(ServerScreenHost.HostView remote) {
            if (connecting) return;
            if (remote == null && host.reviewLocalControllerRecovery()) {
                popup.hide();
                return;
            }
            connecting = true;
            String name = remote == null ? "Local" : remote.name();
            if (remote != null) popup.setTitle("Connecting To " + name);
            host.recoveryProjection(remote).whenComplete((projection, failure) -> ScreenManager.getInstance().execute(() -> {
                if (controllerPicker.get() != this || !popup.isVisible() || !popup.isActive()) return;
                connecting = false;
                if (failure == null) popup.hide();
                else popup.setTitle("Choose Controller");
                browseRecovery(host, remote, name, projection, failure);
            }));
        }
    }

    private boolean isMouseOverServerManagerContextMenu(double mouseX, double mouseY) {
        for (int i = widgets.size() - 1; i >= 0; i--) {
            if (widgets.get(i) instanceof ContextMenuWidget menu && menu.isVisible() && menu.isOpen() && menu.isMouseOver(mouseX, mouseY)) {
                return true;
            }
        }
        return false;
    }

    private void onAccountButtonClick() {
        if (authenticated() || serverHost().impersonating()) {
            showUserMenu();
            return;
        }
        openReStudioLogin();
    }

    private void updateOverlayIcons(Object tabData) {
        boolean isReactors = "RESTUDIO_MARKER".equals(tabData);
        boolean isRemote = tabData instanceof ServerScreenHost.HostView;
        boolean isPtero = tabData instanceof ServerScreenHost.HostView host && host.panel();
        updateReactorAccessAction();
        boolean isCollaboration = "RECOLLAB_MARKER".equals(tabData);
        if (localNoServersIcon != null) localNoServersIcon.setVisible(!isReactors && !isRemote && !isCollaboration);
        if (collaborationNoServersIcon != null) collaborationNoServersIcon.setVisible(isCollaboration);
        if (reactorsNoServersIcon != null) reactorsNoServersIcon.setVisible(isReactors);
        if (reactorInfo != null) reactorInfo.setVisible(isReactors);
        if (pteroNoServersIcon != null) pteroNoServersIcon.setVisible(isPtero);
        if (pteroInfo != null) pteroInfo.setVisible(isPtero);
        if (sshNoServersIcon != null) sshNoServersIcon.setVisible(isRemote && !isPtero);
    }

    private void updateReactorAccessAction() {
        if (reactorInfo == null) {
            return;
        }
        String label = authenticated() ? "Learn More Here" : "Sign In";
        if (label.equals(reactorInfo.getMessage())) return;
        reactorInfo.setMessage(label);
        positionEmptyState(reactorsNoServersIcon, reactorInfo);
    }

    private void openReactorAccessAction() {
        if (authenticated()) {
            serverHost().openReactorPlans(this);
            return;
        }
        openReStudioLogin();
    }

    private void openReStudioLogin() {
        serverHost().signIn(this);
    }

    private void openActivePteroPanel() {
        Object data = tabs().getActiveTab() != null ? tabs().getActiveTab().getData() : null;
        if (data instanceof ServerScreenHost.HostView host && host.panel()) {
            serverHost().openPanel(this, host);
        }
    }

    private void refreshAccountButton() {
        if (userButton == null) {
            return;
        }
        ServerScreenHost.AccountIdentity account = serverHost().accountIdentity();
        userButton.setMessage(accountLabel(account));
        userButton.setOnClick(this::onAccountButtonClick);
        userButton.setIcon(account.avatarAsset());
        refreshAccountAvatar();
        updateReactorAccessAction();
        refreshAdminState();
    }

    private String accountLabel(ServerScreenHost.AccountIdentity account) {
        return serverHost().impersonating() ? "Impersonating " + account.displayName()
                : account.displayName() + (allUsers ? " · All Users" : "");
    }

    private void refreshAdminState() {
        String account = accountKey(serverHost().accountIdentity());
        if (account.equals(adminAccountKey)) return;
        adminAccountKey = account;
        adminState = ReStudioAdminClient.State.NONE;
        allUsers = false;
        long stamp = ++adminStateGeneration;
        ReStudioAdminClient admin = serverHost().adminClient();
        if (admin == null || account.isBlank() || serverHost().impersonating()) return;
        admin.state().whenComplete((state, failure) -> ScreenManager.getInstance().execute(() -> {
            if (stamp != adminStateGeneration || !account.equals(accountKey(serverHost().accountIdentity()))) return;
            if (failure == null) adminState = state;
        }));
    }

    private void toggleAllUsers() {
        if (!adminState.admin() || serverHost().impersonating() || !authenticated()) return;
        allUsers = !allUsers;
        restudioFetchGeneration++;
        restudioFetchInFlight = false;
        clearRestudioModels();
        refreshReStudioTabs();
        refreshAccountButton();
        fetchReStudioServers();
        new Notification(allUsers ? "All Users' Servers" : "My Servers", "Server Visibility Updated", Notification.Type.INFO);
    }

    private void stopImpersonating() {
        ServerScreenHost host = serverHost();
        host.endImpersonation().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (host != serverHost()) return;
            if (failure != null) new Notification.Builder().message("Account Switch Failed").description(rootMessage(failure)).cause(failure).type(Notification.Type.WARN).build();
            refreshAccountButton();
            fetchReStudioServers();
        }));
    }

    private void refreshAccountAvatar() {
        if (userButton == null) {
            return;
        }
        ServerScreenHost host = serverHost();
        ServerScreenHost.AccountIdentity account = host.accountIdentity();
        if (!account.authenticated()) return;
        if (accountKey(account).isBlank()) return;
        AccountAvatarFence fence = new AccountAvatarFence(callbackGeneration, host, account);
        host.accountAvatar().whenComplete((avatar, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentAccountAvatar(fence)) {
                return;
            }
            ServerScreenHost.AccountIdentity current = host.accountIdentity();
            if (failure == null && userButton != null && compatibleAccountHydration(account, current)) {
                userButton.setMessage(accountLabel(current));
                userButton.setOnClick(this::onAccountButtonClick);
                if (avatar != null) userButton.setGeneratedIcon(avatar);
            }
        }));
    }

    private boolean isCurrentAccountAvatar(AccountAvatarFence fence) {
        return fence != null && fence.host() == serverHost() && isCurrentCallback(fence.generation())
                && compatibleAccountHydration(fence.account(), fence.host().accountIdentity());
    }

    static boolean compatibleAccountHydration(ServerScreenHost.AccountIdentity requested,
                                               ServerScreenHost.AccountIdentity current) {
        if (requested == null || current == null || !requested.authenticated() || !current.authenticated()) {
            return false;
        }
        if (!requested.subjectId().isBlank()) {
            return requested.subjectId().equals(current.subjectId());
        }
        return requested.displayName().equals(current.displayName());
    }

    private void refreshForAuthStateChange() {
        clearRefreshFailures();
        cancelServerLoads();
        clearLoadedTabs();
        directInventory.keySet().removeIf(tab -> "RESTUDIO_MARKER".equals(tab.getData()));
        startSources().changed();
        if (!reactiveRefreshEnabled) {
            return;
        }
        updateManagerActionControls();
        boolean authenticated = authenticated();
        boolean changed = networkAccountChanged();
        invalidateNetworkRequest();
        if (reactorOnlyServerManager()) loadBrowserHostTabs();
        if (changed) clearAccountNetworks();
        refreshAccountButton();
        if (!authenticated) {
            restudioFetchGeneration++;
            restudioFetchInFlight = false;
            restudioFetchAccount = "";
            clearRestudioModels();
        }
        if (authenticated || reactorOnlyServerManager()) {
            maybeAddReStudioTab();
            if (authenticated) {
                fetchReStudioServers();
            }
        } else {
            removeReStudioTab();
        }
        updatePositions();
        if (changed) loadServersForAllTabs();
        refreshNetworks();
    }

    private boolean networkAccountChanged() {
        ServerScreenHost.AccountIdentity account = serverHost().accountIdentity();
        return networkViewsAccount != null && (networkViewsAccount.authenticated() != account.authenticated()
                || !Objects.equals(networkViewsSession, serverHost().authenticationSession())
                || account.authenticated() && !compatibleAccountHydration(networkViewsAccount, account));
    }


    private void reloadInstancesSmartly() {
        instanceRefresh.reload();
        refreshInventoryViews();
    }

    private void refreshInventoryViews() {
        inventoryChange++;
        iconManager.clearAllRemoteTracking();
        refreshNetworks();
        requestAllTabs();
    }

    private void clearAccountNetworks() {
        accountNetworkViews = List.of();
        networkViewsAccount = null;
        networkViewsSession = null;
        publishNetworks();
    }

    private void publishNetworks() {
        List<ServerScreenHost.NetworkSetup> setups = serverHost().networkSetups();
        List<ServerScreenHost.NetworkView> local = serverHost().localNetworks();
        if (!setups.isEmpty() && !local.isEmpty()) {
            Set<String> committed = local.stream().map(ServerScreenHost.NetworkView::id).collect(Collectors.toSet());
            setups = setups.stream().filter(setup -> !committed.contains(setup.id().toString())).toList();
        }
        List<ServerScreenHost.NetworkView> combined = local;
        if (!accountNetworkViews.isEmpty()) {
            if (local.isEmpty()) combined = accountNetworkViews;
            else {
                List<ServerScreenHost.NetworkView> merged = new ArrayList<>(local);
                merged.addAll(accountNetworkViews);
                combined = List.copyOf(merged);
            }
        }
        if (networkViews.equals(combined) && networkSetups.equals(setups)) return;
        networkViews = combined;
        networkSetups = setups;
        requestAllTabs();
    }

    private void invalidateNetworkRequest() {
        networkFetchGeneration++;
        networkFetchInFlight = false;
        networkRefreshRequired = true;
    }

    void refreshNetworks() {
        networkRefreshRequired = true;
        if (!isActiveScreen() || serverLoadsSuspended) return;
        if (networkAccountChanged()) {
            invalidateNetworkRequest();
            clearAccountNetworks();
        } else publishNetworks();
        if (networkFetchInFlight) return;
        contextMenuRequestGeneration++;
        networkRefreshRequired = false;
        networkFetchInFlight = true;
        long requestGeneration = ++networkFetchGeneration;
        ServerScreenHost host = serverHost();
        ServerScreenHost.AccountIdentity account = host.accountIdentity();
        String session = host.authenticationSession();
        Async<List<ServerScreenHost.NetworkView>> request;
        try {
            request = host.accountNetworks();
        } catch (RuntimeException error) {
            request = Async.failed(error);
        }
        request.whenComplete((networks, failure) -> ScreenManager.getInstance().execute(() -> {
            if (requestGeneration != networkFetchGeneration) return;
            networkFetchInFlight = false;
            ServerScreenHost.AccountIdentity current = host.accountIdentity();
            if (!isActiveScreen() || serverLoadsSuspended || host != serverHost() || !Objects.equals(session, host.authenticationSession())
                    || account.authenticated() != current.authenticated()
                    || account.authenticated() && !compatibleAccountHydration(account, current)) {
                networkRefreshRequired = true;
                return;
            }
            if (networkRefreshRequired) return;
            if (failure == null && networks != null) {
                accountNetworkViews = List.copyOf(networks);
                networkViewsAccount = current;
                networkViewsSession = session;
                if (networkRefreshFailure != null) networkRefreshFailure.dismiss();
                networkRefreshFailure = null;
            } else if (failure != null && !(failure instanceof Async.Cancellation) && networkRefreshFailure == null) {
                networkRefreshFailure = Notification.error("Network Refresh Failed", rootMessage(failure), failure);
            }
            publishNetworks();
        }));
    }

    void refreshNetworks(String dissolvedId) {
        invalidateNetwork(dissolvedId);
        if (isActiveScreen()) loadServersForAllTabs();
        refreshNetworks();
    }

    private void invalidateNetwork(String dissolvedId) {
        invalidateNetworkRequest();
        accountNetworkViews = accountNetworkViews.stream().filter(network -> !network.id().equals(dissolvedId)).toList();
        networkViews = networkViews.stream().filter(network -> !network.id().equals(dissolvedId)).toList();
    }

    private void loadIcons() {
        try {
            serverIcon = Identifier.icon("reverse.png");
            unknown = Identifier.icon("unknown.png");
            paper = Identifier.icon("paper.png");
            vanilla = Identifier.icon("vanilla.png");
            fabric = Identifier.icon("fabric.png");
            forge = Identifier.icon("forge.png");
            neoforge = Identifier.icon("neoforge.png");
            waterfall = Identifier.icon("waterfall.png");
            velocity = Identifier.icon("velocity.png");
            leaf = Identifier.icon("leaf.png");
            quilt = Identifier.icon("quilt.png");
            spigot = Identifier.icon("spigot.png");
            bukkit = Identifier.icon("bukkit.png");
            purpur = Identifier.icon("purpur.png");
        } catch (Exception e) {
            Notification.error("Server Icons Could Not Load", e);
        }
    }

    private void populateHostTabs() {
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        if (config != null) hostTabOrder = List.copyOf(new LinkedHashSet<>(config.getServerManagerTabOrder()));
        if (reactorOnlyServerManager()) {
            maybeAddReStudioTab();
            addCollaborationTab();
            restoreBrowserHostTab();
            TabsManager.Tab activeTab = tabs().getActiveTab();
            if (activeTab != null) {
                setActiveContainer(activeTab.getContainer());
            }
            loadServersForAllTabs();
            loadBrowserHostTabs();
            return;
        }
        TabsManager.Tab local = addHostTab("Local", activeContainer, null);
        loadServersForTab(local);
        long generation = callbackGeneration;
        serverHost().remoteHosts().whenComplete((hosts, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            if (failure == null && hosts != null) {
                for (ServerScreenHost.HostView host : hosts) {
                    createRemoteHostTab(host);
                }
            }
            maybeAddReStudioTab();
            addCollaborationTab();
            restoreHostTab();
            TabsManager.Tab activeTab = tabs().getActiveTab();
            if (activeTab != null && activeTab != local) {
                loadServersForTab(activeTab);
            }
        }));
    }

    private void attachCollaborationListener() {
        if (collaborationListening) return;
        CollaborationComposition collaboration = remotelyClient.collaboration();
        if (collaboration == null) return;
        if (collaboration.runtime() != null) {
            collaborationListening = true;
            collaboration.runtime().addListener(collaborationListener);
            return;
        }
        if (!collaborationReadyRegistered) {
            collaborationReadyRegistered = true;
            collaboration.onReady(() -> ScreenManager.getInstance().execute(() -> {
                if (!reactiveRefreshEnabled || collaborationListening) return;
                if (remotelyClient.collaborationRuntime() != null) {
                    collaborationListening = true;
                    remotelyClient.collaborationRuntime().addListener(collaborationListener);
                    collaborationChanged(null);
                }
            }));
        }
    }

    private TabsManager.Tab addHostTab(String name, Container container, Object data) {
        int position = hostTabPosition(hostTabKey(data));
        List<TabsManager.Tab> current = tabs().getTabs();
        int index = 0;
        while (index < current.size() && hostTabPosition(hostTabKey(current.get(index).getData())) <= position) index++;
        TabsManager.Tab tab = tabs().addTab(index, name, container, null);
        tab.setData(data);
        return tab;
    }

    private void loadBrowserHostTabs() {
        loadBrowserHostTabs(false);
    }

    private void loadBrowserHostTabs(boolean pairingRefresh) {
        if (!serverHost().controllerSshHostSetup()) return;
        if (pairingRefresh && refreshingBrowserHosts) return;
        ServerScreenHost.AccountIdentity account = serverHost().accountIdentity();
        boolean accountHosts = serverHost().browserSshHostSetup();
        String owner = accountHosts && account.authenticated() ? accountKey(account) : "";
        if (!browserHostAccount.equals(owner)) {
            browserHostAccount = owner;
            if (controllerPairing == null || !controllerPairing.isVisible()) closeRemoteHostPopup();
            if (remoteHostPopup != null) resetRemoteHostFields();
            for (int index = tabs().getTabs().size() - 1; index >= 0; index--) {
                if (tabs().getTabs().get(index).getData() instanceof ServerScreenHost.HostView) tabs().removeTab(index);
            }
        }
        if (serverHost().browserSshHostSetup() && !account.authenticated()) {
            if (pairingRefresh) Notification.error("Hosts Could Not Refresh", "Sign In To Remotely Web, Then Refresh Hosts", null);
            return;
        }
        long generation = callbackGeneration;
        long formGeneration = remoteHostFormGeneration;
        if (pairingRefresh) refreshingBrowserHosts = true;
        Async.supply(serverHost()::remoteHosts).thenCompose(request -> request).whenComplete((hosts, failure) -> ScreenManager.getInstance().execute(() -> {
            if (pairingRefresh) refreshingBrowserHosts = false;
            if (!isCurrentCallback(generation)) return;
            ServerScreenHost.AccountIdentity currentAccount = serverHost().accountIdentity();
            if (accountHosts && !compatibleAccountHydration(account, currentAccount) || failure != null) {
                if (pairingRefresh && formGeneration == remoteHostFormGeneration) {
                    String detail = !currentAccount.authenticated() ? "Sign In To Remotely Web, Then Refresh Hosts"
                            : failure == null ? "Account Changed. Refresh Hosts Again." : rootMessage(failure);
                    Notification.error("Hosts Could Not Refresh", detail, failure);
                }
                return;
            }
            Map<String, ServerScreenHost.HostView> current = new LinkedHashMap<>();
            hosts.forEach(host -> current.put(host.id(), host));
            for (int index = tabs().getTabs().size() - 1; index >= 0; index--) {
                TabsManager.Tab tab = tabs().getTabs().get(index);
                if (tab.getData() instanceof ServerScreenHost.HostView previous) {
                    ServerScreenHost.HostView host = current.remove(previous.id());
                    if (host == null) tabs().removeTab(index);
                    else {
                        tab.setName(host.name());
                        tab.setData(host);
                    }
                }
            }
            current.values().forEach(this::createRemoteHostTab);
            restoreBrowserHostTab();
            updatePositions();
            if (pairingRefresh && formGeneration == remoteHostFormGeneration) controllerPairing.hide();
        }));
    }

    private int hostTabPosition(String key) {
        int savedPosition = hostTabOrder.indexOf(key);
        if (savedPosition >= 0) return savedPosition;
        return hostTabOrder.size() + switch (key) {
            case "local" -> 0;
            case "restudio" -> 2;
            case "recollab" -> 3;
            default -> 1;
        };
    }

    private void saveHostTabOrder(List<TabsManager.Tab> tabOrder) {
        Set<String> visible = new LinkedHashSet<>();
        for (TabsManager.Tab tab : tabOrder) {
            visible.add(hostTabKey(tab.getData()));
        }
        Iterator<String> reordered = visible.iterator();
        List<String> order = new ArrayList<>();
        for (String key : hostTabOrder) order.add(visible.contains(key) ? reordered.next() : key);
        reordered.forEachRemaining(order::add);
        persistHostTabOrder(order);
    }

    private void persistHostTabOrder(List<String> order) {
        hostTabOrder = List.copyOf(order);
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        if (config != null) config.setServerManagerTabOrder(hostTabOrder);
    }

    private void addCollaborationTab() {
        if (remotelyClient.collaboration() == null || tabs().getTabs().stream().anyMatch(tab -> "RECOLLAB_MARKER".equals(tab.getData()))) return;
        DesktopBounds.Bounds bounds = desktopBounds().content();
        Container container = createContainer("desktop_recollab", bounds.x(), bounds.y(), bounds.width(), bounds.height());
        DesktopLayout layout = new DesktopLayout();
        layout.setOnReorder(() -> saveServerOrder(container, null));
        container.layout(layout).backgroundDrawing(false).enableSelecting(true).disableScissorRegion(true);
        addHostTab("ReCollab", container, "RECOLLAB_MARKER");
        updatePositions();
    }

    private void refreshCollaborationTab() {
        if (tabsManager == null) return;
        tabs().getTabs().stream().filter(tab -> "RECOLLAB_MARKER".equals(tab.getData())).findFirst().ifPresent(this::loadServersForTab);
    }

    private List<ServerModels.ClientServerView> sharedServers() {
        CollaborationComposition collaboration = remotelyClient.collaboration();
        if (collaboration == null || !authenticated()) return List.of();
        return collaboration.views();
    }

    private void maybeAddReStudioTab() {
        if (hasReStudioTab()) {
            if (authenticated()) {
                fetchReStudioServers();
            }
            return;
        }
        DesktopBounds.Bounds contentBounds = desktopBounds().content();
        Container container = createContainer("desktop_restudio", contentBounds.x(), contentBounds.y(), contentBounds.width(), contentBounds.height());
        DesktopLayout remoteLayout = new DesktopLayout();
        configureNetworkDrop(remoteLayout);
        container.layout(remoteLayout).backgroundDrawing(false).enableSelecting(true).disableScissorRegion(true);
        addHostTab("Reactors", container, "RESTUDIO_MARKER");
        if (reactorOnlyServerManager()) {
            setActiveContainer(container);
            restoreBrowserHostTab();
        }
        updatePositions();
        if (authenticated()) {
            fetchReStudioServers();
        }
    }

    private void removeReStudioTab() {
        clearRestudioModels();
        if (tabsManager == null) {
            return;
        }
        for (int i = 0; i < tabs().getTabs().size(); i++) {
            TabsManager.Tab tab = tabs().getTabs().get(i);
            if (!"RESTUDIO_MARKER".equals(tab.getData())) {
                continue;
            }
            boolean wasActive = tabs().getActiveTab() == tab;
            tabs().removeTab(i);
            if (wasActive) {
                loadServersForCurrentTab();
            }
            return;
        }
    }

    private boolean hasReStudioTab() {
        for (TabsManager.Tab tab : tabs().getTabs()) {
            if ("RESTUDIO_MARKER".equals(tab.getData())) {
                return true;
            }
        }
        return false;
    }

    private void loadServersForCurrentTab() {
        ensureCurrentRestudioInventory();
        TabsManager.Tab tab = tabs().getActiveTab();
        invalidateTab(tab);
        loadServersForTab(tab);
    }

    private void ensureCurrentRestudioInventory() {
        if (reactorOnlyServerManager() && !authenticated()) {
            return;
        }
        if (!authenticated()) {
            clearRestudioModels();
            return;
        }
        ServerScreenHost.RestudioInventory inventory = serverHost().restudioInventory(allUsers);
        if (inventory != null && inventory.revision() != restudioInventoryRevision && !restudioFetchInFlight) {
            restudioInventoryRevision = inventory.revision();
            applyRestudioServers(inventory.servers(), accountKey(serverHost().accountIdentity()));
        } else if (!hasCurrentRestudioAccount() && !restudioFetchInFlight) {
            fetchReStudioServers();
        }
    }

    private void applyDesktopContentBounds() {
        if (tabsManager == null) {
            return;
        }
        DesktopBounds.Bounds contentBounds = desktopBounds().content();
        for (TabsManager.Tab tab : tabs().getTabs()) {
            Container container = tab.getContainer();
            if (container == null) {
                continue;
            }
            container.bounds(contentBounds.x(), contentBounds.y(), contentBounds.width(), contentBounds.height());
        }
    }

    private void loadServersForAllTabs() {
        if (tabsManager != null) tabs().getTabs().forEach(this::invalidateTab);
        requestAllTabs();
    }

    private void requestAllTabs() {
        if (tabsManager == null) {
            return;
        }
        applyDesktopContentBounds();
        for (TabsManager.Tab tab : tabs().getTabs()) {
            loadServersForTab(tab);
        }
    }

    private void collaborationChanged(Snapshot snapshot) {
        ScreenManager.getInstance().execute(() -> {
            if (!reactiveRefreshEnabled || remotelyClient.collaboration() == null) return;
            List<ServerModels.ClientServerView> current = remotelyClient.collaboration().views();
            List<SharedCard> cards = current.stream().map(server -> new SharedCard(server.identifier, server.name, server.version, server.software,
                    server.loader, server.environment == null ? "" : server.environment.get("collaboration.icon"))).toList();
            if (current.equals(collaborationViews) && cards.equals(collaborationCards)) return;
            collaborationViews = current;
            collaborationCards = cards;
            collaborationChange++;
            refreshCollaborationTab();
        });
    }

    private void queueServerRefresh() {
        ScreenManager.getInstance().execute(() -> {
            if (!reactiveRefreshEnabled) return;
            runtimeChange++;
            if (isActiveScreen() && !serverLoadsSuspended) loadServersForTab(tabs().getActiveTab());
        });
    }

    private void queueStartSourceRefresh() {
        ScreenManager.getInstance().execute(() -> {
            if (!reactiveRefreshEnabled) return;
            inventoryChange++;
            startSources().changed();
            ensureCurrentRestudioInventory();
            if (isActiveScreen() && !serverLoadsSuspended) loadServersForTab(tabs().getActiveTab());
        });
    }

    private void registerInstanceChangeListener() {
        if (instanceChangeListenerRegistered) {
            return;
        }
        serverHost().addInstanceChangeListener(instanceChangeListener);
        serverHost().addNetworkChangeListener(networkChangeListener);
        serverHost().addRuntimeChangeListener(runtimeChangeListener);
        instanceChangeListenerRegistered = true;
    }

    private void registerNetworkChangeListener() {
        if (!instanceChangeListenerRegistered) {
            registerInstanceChangeListener();
        }
    }

    private void registerRuntimeChangeListener() {
        if (!instanceChangeListenerRegistered) {
            registerInstanceChangeListener();
        }
    }

    private boolean isPersistentLocalInstance(ServerModels.ClientServerView instance) {
        return instance != null && instance.environment != null && "LOCAL".equalsIgnoreCase(instance.environment.get("backend"));
    }

    private void pollPersistentLocalServerStates() {
        TabsManager.Tab tab = tabs().getActiveTab();
        List<StatusCard> cards = localStatusCards;
        if (serverLoadsSuspended || tab != localStatusTab || cards.isEmpty()) return;
        if (persistentLocalProcessPollInFlight) return;
        lastPersistentLocalProcessPollMs = System.currentTimeMillis();
        persistentLocalProcessPollInFlight = true;
        long generation = callbackGeneration;
        long revision = localStatusRevision;
        ServerScreenHost host = serverHost();
        List<Async<ServerScreenHost.LocalStatus>> statuses = host.localStatuses(cards.stream().map(card -> card.target).toList());
        int[] remaining = {cards.size()};
        for (int index = 0; index < cards.size(); index++) {
            StatusCard card = cards.get(index);
            statuses.get(index).whenComplete((status, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                try {
                    if (!isCurrentCallback(generation) || failure != null || status == null) return;
                    host.applyLocalStatus(card.target, status, null);
                    if (revision != localStatusRevision || tab != tabs().getActiveTab()) return;
                    updateStatusCard(card, host.state(card.target));
                } finally {
                    if (--remaining[0] == 0) persistentLocalProcessPollInFlight = false;
                }
            }));
        }
    }

    private void updateStatusCard(StatusCard card, ServerScreenHost.ServerState state) {
        if (card.widget.getItem() != card.target || !card.admit(state)) return;
        contextMenuRequestGeneration++;
        card.widget.accentType = getDesktopIconAccent(card.target, false);
        card.widget.invalidatePaint();
    }

    private void observeStatusCards(TabsManager.Tab tab, List<StatusCard> cards) {
        if (observedCards.equals(cards)) return;
        observedCards = cards;
        for (AutoCloseable subscription : stateSubscriptions) {
            try { subscription.close(); }
            catch (Exception ignored) { }
        }
        stateSubscriptions.clear();
        ServerScreenHost host = serverHost();
        for (StatusCard card : cards) {
            stateSubscriptions.add(host.observeState(card.target, state -> ScreenManager.getInstance().executeQuiet(() -> {
                if (observedCards == cards && tabs().getActiveTab() == tab) updateStatusCard(card, state);
            })));
            updateStatusCard(card, host.state(card.target));
        }
    }

    private static final class StatusCard {
        final ServerModels.ClientServerView target;
        final DesktopIconWidget<ServerModels.ClientServerView> widget;
        private ServerScreenHost.ServerState state;

        StatusCard(ServerModels.ClientServerView target, DesktopIconWidget<ServerModels.ClientServerView> widget,
                        ServerScreenHost.ServerState state) {
            this.target = target;
            this.widget = widget;
            this.state = state;
        }

        boolean admit(ServerScreenHost.ServerState next) {
            if (state == next) return false;
            state = next;
            return true;
        }
    }

    private void addHostTab(ServerScreenHost.HostView host) {
        TabsManager.Tab tab = tabs().getTabs().stream().filter(value -> hostTabKey(value.getData()).equals(hostTabKey(host)))
                .findFirst().orElseGet(() -> createRemoteHostTab(host));
        tab.setName(host.name());
        tab.setData(host);
        tabs().setActiveTab(tabs().getTabs().indexOf(tab));
        loadServersForTab(tab);
    }

    private TabsManager.Tab createRemoteHostTab(ServerScreenHost.HostView host) {
        DesktopBounds.Bounds contentBounds = desktopBounds().content();
        Container container = createContainer("desktop_remote_" + host.id(), contentBounds.x(), contentBounds.y(), contentBounds.width(), contentBounds.height());
        DesktopLayout layout = new DesktopLayout();
        layout.setOnReorder(() -> saveServerOrder(container, host));
        configureNetworkDrop(layout);
        container.layout(layout).backgroundDrawing(false).enableSelecting(true).disableScissorRegion(true);
        return addHostTab(host.name(), container, host);
    }

    private void loadServersForTab(TabsManager.Tab tab) {
        if (!isActiveScreen() || serverLoadsSuspended) return;
        if (tab == null) updateNoServersOverlayVisibility(false);
        else dirtyTabs.add(tab);
    }

    private void invalidateTab(TabsManager.Tab tab) {
        if (tab != null) tabChanges.merge(tab, 1L, Long::sum);
    }

    private TabStamp tabStamp(TabsManager.Tab tab) {
        Object data = tab.getData();
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        ServerScreenHost host = serverHost();
        return new TabStamp(data, tab.getContainer(), host, remotelyClient.getApiClient(), config, host.accountIdentity(),
                Objects.requireNonNullElse(host.authenticationSession(), ""), callbackGeneration, inventoryChange, runtimeChange, restudioChange,
                restudioInventoryRevision, collaborationChange, presentationChange, tabChanges.getOrDefault(tab, 0L), networkViews, networkSetups);
    }

    private void restoreCurrentTab(TabsManager.Tab tab) {
        if (tab != tabs().getActiveTab()) return;
        List<ServerModels.ClientServerView> servers = visibleInventory.get(tab);
        if (servers == null) return;
        if (currentServerViews == servers) return;
        currentServerViews = servers;
        startInventoryAuthority = startSources().authority();
        startInventoryApi = remotelyClient.getApiClient();
        startSources().changed();
        updateNoServersOverlayVisibility(servers.isEmpty() && !hasPackInstalls(tab));
    }

    private void loadDirtyTab(TabsManager.Tab tab) {
        if (!isActiveScreen() || serverLoadsSuspended) {
            return;
        }
        contextMenuRequestGeneration++;
        if (tab == null) {
            updateNoServersOverlayVisibility(false);
            return;
        }

        if (!isCurrentTab(tab) || tab.getContainer() == null) {
            return;
        }
        TabStamp stamp = tabStamp(tab);
        TabStamp previous = loadedTabs.get(tab);
        if (previous != null && (previous.data() != stamp.data() || previous.container() != stamp.container())) {
            loadedTabs.remove(tab);
            loadedHostVersions.remove(tab);
            hostRows.remove(tab);
        }
        long hostVersion = hostVersions.getOrDefault(tab, 0L);
        ServerLoad running = serverLoads.get(tab);
        if (running != null && running.stamp.equals(stamp) && running.hostVersion == hostVersion) return;
        if (running == null && stamp.equals(loadedTabs.get(tab))
                && (!(tab.getData() instanceof ServerScreenHost.HostView) || loadedHostVersions.getOrDefault(tab, -1L) == hostVersion)) {
            restoreCurrentTab(tab);
            return;
        }
        cancelServerLoad(tab);

        Object tabData = tab.getData();

        if ("RESTUDIO_MARKER".equals(tabData) && !reactorOnlyServerManager() && !hasCurrentRestudioAccount()) {
            if (!authenticated()) {
                clearRestudioModels();
                return;
            }
            if (!restudioFetchInFlight) {
                fetchReStudioServers();
            }
            if (!restudioInstances.isEmpty()) {
                clearRestudioModels();
            }
        }

        ServerLoad load = new ServerLoad(tab, ++serverLoadTicket, stamp, hostVersion);
        serverLoads.put(tab, load);
        try {
            if ("RECOLLAB_MARKER".equals(tabData)) {
                load.prepare(sharedServers());
            } else if ("RESTUDIO_MARKER".equals(tabData)) {
                load.prepare(new ArrayList<>(restudioInstances));
            } else {
                if (tabData instanceof ServerScreenHost.HostView remote) {
                    load.loadHost(remote);
                    return;
                }
                load.request = load.host.localServers();
                load.request.whenComplete((servers, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (!load.current() || failure != null) {
                        load.stop();
                        return;
                    }
                    try {
                        load.prepare(servers);
                    } catch (RuntimeException | Error error) {
                        load.stop();
                        throw error;
                    }
                }));
            }
        } catch (RuntimeException | Error error) {
            load.stop();
            throw error;
        }
    }

    private void renderServerViews(ServerLoad load) {
        if (!load.current()) return;
        TabsManager.Tab tab = load.tab;
        Container targetContainer = load.container;
        Object tabData = load.data;
        List<ServerModels.ClientServerView> instances = new ArrayList<>(load.visible);

        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        if ("RESTUDIO_MARKER".equals(tabData)) {
            List<String> hidden = config == null ? List.of() : config.getHiddenRestudioServers();
            instances.removeIf(server -> isHiddenRestudioServer(hidden, server));
        }
        load.visible = List.copyOf(instances);
        if (tab == tabs().getActiveTab()) {
            currentServerViews = load.visible;
            updateManagerActionControls();
            startInventoryAuthority = startSources().authority();
            startInventoryApi = remotelyClient.getApiClient();
            startSources().changed();
        }

        String context = "local";
        if (tabData instanceof ServerScreenHost.HostView host) {
            context = "remote." + host.name();
        } else if ("RESTUDIO_MARKER".equals(tabData)) {
            context = "remote.restudio";
        } else if ("RECOLLAB_MARKER".equals(tabData)) {
            context = "remote.recollab";
        }

        List<String> order = config == null ? List.of() : config.getInstanceOrder(context);

        Map<String, Integer> orderMap = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            orderMap.put(order.get(i), i);
        }
        Map<String, Integer> naturalOrder = new HashMap<>();
        for (int index = 0; index < instances.size(); index++) {
            naturalOrder.put(getWidgetKey(instances.get(index)), index);
        }
        Map<String, Integer> visualOrder = new HashMap<>();
        for (ServerModels.ClientServerView instance : instances) {
            visualOrder.put(serverId(instance), orderMap.getOrDefault(getWidgetKey(instance), naturalOrder.getOrDefault(getWidgetKey(instance), Integer.MAX_VALUE)));
        }
        Map<String, ServerScreenHost.NetworkView> memberships = new HashMap<>();
        Map<String, Integer> networkAnchors = new HashMap<>();
        List<ServerScreenHost.NetworkView> networks = networkViews;
        for (ServerScreenHost.NetworkView network : networks) {
            for (String member : network.members()) {
                memberships.put(member, network);
                networkAnchors.merge(network.id(), visualOrder.getOrDefault(member, Integer.MAX_VALUE), Math::min);
            }
        }
        instances.sort(Comparator.comparingInt((ServerModels.ClientServerView instance) -> {
                ServerScreenHost.NetworkView network = memberships.get(serverId(instance));
                return network == null ? visualOrder.getOrDefault(serverId(instance), Integer.MAX_VALUE) : networkAnchors.getOrDefault(network.id(), Integer.MAX_VALUE);
            })
            .thenComparingInt(instance -> memberships.containsKey(serverId(instance)) ? 0 : 1)
            .thenComparing(instance -> {
                ServerScreenHost.NetworkView network = memberships.get(serverId(instance));
                return network == null ? getWidgetKey(instance) : network.id();
            }, String.CASE_INSENSITIVE_ORDER)
            .thenComparingInt(this::networkRoleOrder)
            .thenComparingInt(instance -> visualOrder.getOrDefault(serverId(instance), Integer.MAX_VALUE)));
        if (targetContainer.getLayout() instanceof DesktopLayout desktopLayout) {
            desktopLayout.setTopMargin(8);
        }

        Map<String, DesktopIconWidget<ServerModels.ClientServerView>> existingWidgets = new HashMap<>();
        Map<String, DesktopGroupWidget<ServerModels.ClientServerView>> existingGroups = new HashMap<>();
        Map<String, SetupGroup> previews = new HashMap<>();
        DesktopIconWidget<ServerModels.ClientServerView> createButton = null;

        for (AnimatedWidget w : targetContainer.getWidgets()) {
            if (w instanceof SetupGroup preview) {
                previews.put(preview.getGroup().id(), preview);
                continue;
            }
            if (w instanceof DesktopGroupWidget<?> rawGroup) {
                @SuppressWarnings("unchecked")
                DesktopGroupWidget<ServerModels.ClientServerView> group = (DesktopGroupWidget<ServerModels.ClientServerView>) rawGroup;
                existingGroups.put(group.getGroup().id(), group);
                for (DesktopIconWidget<ServerModels.ClientServerView> member : group.getMembers()) {
                    existingWidgets.put(getWidgetKey(member.getItem()), member);
                }
                continue;
            }
            if (w instanceof DesktopIconWidget<?> rawWidget) {
                if (rawWidget.getItem() == null) {
                    @SuppressWarnings("unchecked")
                    DesktopIconWidget<ServerModels.ClientServerView> diw = (DesktopIconWidget<ServerModels.ClientServerView>) rawWidget;
                    createButton = diw;
                } else if (rawWidget.getItem() instanceof ServerModels.ClientServerView instance) {
                    @SuppressWarnings("unchecked")
                    DesktopIconWidget<ServerModels.ClientServerView> diw = (DesktopIconWidget<ServerModels.ClientServerView>) rawWidget;
                    existingWidgets.put(getWidgetKey(instance), diw);
                }
            }
        }

        List<AnimatedWidget> toKeep = new ArrayList<>();
        List<StatusCard> localCards = tabData == null ? new ArrayList<>() : List.of();
        boolean ssh = tabData instanceof ServerScreenHost.HostView host && "SSH".equalsIgnoreCase(host.type());
        List<StatusCard> remoteCards = ssh ? new ArrayList<>() : List.of();
        Map<ServerModels.ClientServerView, StatusCard> previousCards = new IdentityHashMap<>();
        if (ssh) for (StatusCard card : sshStatusCards.getOrDefault(tab, List.of())) previousCards.put(card.target, card);
        for (ServerModels.ClientServerView server : instances) {
            ServerScreenHost.ServerState localState = tabData == null && isPersistentLocalInstance(server) ? load.host.state(server) : null;
            DesktopIconWidget<ServerModels.ClientServerView> existing = existingWidgets.get(getWidgetKey(server));
            DesktopIconWidget<ServerModels.ClientServerView> widget;
            if (existing != null) {
                existing.setItem(server);
                existing.setMessage(serverDisplayLabel(server));
                existing.setHint(serverDisplayHint(server));
                existing.accentType = getDesktopIconAccent(server, false);
                refreshServerIcon(existing);
                existingWidgets.remove(getWidgetKey(server));
                widget = existing;
            } else {
                widget = load.prepared.remove(getWidgetKey(server));
                if (widget == null) {
                    widget = createServerWidget(server, false);
                    load.created.add(widget);
                } else {
                    widget.setItem(server);
                    widget.setMessage(serverDisplayLabel(server));
                    widget.setHint(serverDisplayHint(server));
                    widget.accentType = getDesktopIconAccent(server, false);
                    refreshServerIcon(widget);
                }
            }
            toKeep.add(widget);
            if (localState != null) {
                localCards.add(new StatusCard(server, widget, localState));
            }
            if (ssh) {
                StatusCard previous = previousCards.get(server);
                remoteCards.add(previous != null && previous.widget == widget ? previous : new StatusCard(server, widget, load.host.state(server)));
            }
        }
        toKeep = collapseServerGroups(toKeep, context, existingGroups, previews);
        Set<String> temporary = load.setups.isEmpty() ? Set.of() : new HashSet<>();
        for (ServerScreenHost.NetworkSetup setup : load.setups) {
            SetupGroup group = previews.get("network:" + setup.id());
            if (group == null || !group.setup.equals(setup)) group = new SetupGroup(setup, serverIcon);
            toKeep.add(group);
            temporary.add(desktopWidgetKey(group));
        }
        toKeep = DesktopLayout.retainOrder(targetContainer.getWidgets(), withPackCards(tab, toKeep), this::desktopWidgetKey);

        boolean isPteroTab = tabData instanceof ServerScreenHost.HostView host && host.panel();
        boolean collaboration = "RECOLLAB_MARKER".equals(tabData);
        if (!isPteroTab && createButton == null) {
            createButton = createServerWidget(null, true);
            if (collaboration) {
                createButton.setMessage("Manage");
                createButton.setGeneratedIcon(Identifier.icon("ReCollab.png"));
            }
            load.created.add(createButton);
        }
        if (!isPteroTab) {
            if (collaboration) toKeep.add(createButton);
            else toKeep.addFirst(createButton);
        }

        String gridContext = "remotely:" + hostTabKey(tabData);
        if ("RESTUDIO_MARKER".equals(tabData) || "RECOLLAB_MARKER".equals(tabData)) gridContext += ":" + accountKey(serverHost().accountIdentity());
        toKeep = desktopWidgets(targetContainer, config, gridContext, this::desktopWidgetKey, toKeep, !isPteroTab && !collaboration ? "create" : null);
        if (targetContainer.getLayout() instanceof DesktopLayout layout && layout.isGrid()) layout.grid().temporaryEntries(temporary);
        contextMenuRequestGeneration++;
        targetContainer.replaceWidgets(toKeep);
        if (tabData == null) {
            boolean pollingChanged = localStatusTab != tab || localStatusCards.isEmpty() != localCards.isEmpty();
            localStatusTab = tab;
            localStatusCards = List.copyOf(localCards);
            localStatusRevision++;
            if (pollingChanged && tab == tabs().getActiveTab()) scheduleStatusPolling();
        }
        if (ssh) {
            sshStatusCards.put(tab, List.copyOf(remoteCards));
            if (tab == tabs().getActiveTab()) scheduleStatusPolling();
        }
        if (tab == tabs().getActiveTab()) {
            updateNoServersOverlayVisibility(instances.isEmpty() && !hasPackInstalls(tab));
            if (tabData == null) {
                pollPersistentLocalServerStates();
            }
        }
    }

    private void cancelServerLoad(TabsManager.Tab tab) {
        serverLoadTicket++;
        ServerLoad load = serverLoads.remove(tab);
        pendingServerViews.remove(tab);
        if (load != null) load.cancel();
    }

    private void closeServerTab(TabsManager.Tab tab) {
        closePackList(tab);
        dirtyTabs.remove(tab);
        cancelServerLoad(tab);
        loadedTabs.remove(tab);
        tabChanges.remove(tab);
        hostVersions.remove(tab);
        loadedHostVersions.remove(tab);
        hostRows.remove(tab);
        hostRefreshes.remove(tab);
        directInventory.remove(tab);
        visibleInventory.remove(tab);
        sshStatusCards.remove(tab);
        dismissSshUpdateOffer(tab);
    }

    private void dismissSshUpdateOffer(TabsManager.Tab tab) {
        ControllerUpdateNotice notice = sshUpdateOffers.remove(tab);
        if (notice != null) notice.dismiss();
    }

    private void refreshPackList(TabsManager.Tab tab) {
        if (tab == null || tab.getContainer() == null) return;
        Object target = tab.getData();
        ServerScreenHost.HostView host = target instanceof ServerScreenHost.HostView value ? value : null;
        boolean local = target == null && !reactorOnlyServerManager();
        var source = local || host != null ? serverHost().packInstallSource(host) : null;
        PackList list = packLists.get(tab);
        if (list != null && list.source != source) {
            closePackList(tab);
            updatePackCards(tab);
            list = null;
        }
        if (list == null && source != null) {
            list = new PackList(tab, source);
            packLists.put(tab, list);
        }
        if (list != null) list.installs.refresh();
    }

    private void closePackList(TabsManager.Tab tab) {
        PackList list = packLists.remove(tab);
        if (list != null) list.unlisten.run();
    }

    private boolean hasPackInstalls(TabsManager.Tab tab) {
        PackList list = packLists.get(tab);
        return list != null && list.installs.drafts().stream().anyMatch(draft -> draft.install().namespace() == Namespace.SERVER);
    }

    private void updatePackCards(TabsManager.Tab tab) {
        Container container = tab.getContainer();
        if (container == null || !isCurrentTab(tab)) return;
        List<AnimatedWidget> current = container.getWidgets();
        List<AnimatedWidget> normal = current.stream().filter(widget -> !isPackCard(widget)).toList();
        List<AnimatedWidget> next = DesktopLayout.retainOrder(current, withPackCards(tab, normal), this::desktopWidgetKey);
        if (!current.equals(next)) {
            boolean removed = next.stream().filter(ServerManagerScreen::isPackCard).count() < current.stream().filter(ServerManagerScreen::isPackCard).count();
            container.replaceWidgets(next);
            if (removed) {
                invalidateTab(tab);
                loadServersForTab(tab);
            }
        }
        if (tab == tabs().getActiveTab()) updateNoServersOverlayVisibility(currentServerViews.isEmpty() && !hasPackInstalls(tab));
    }

    private List<AnimatedWidget> withPackCards(TabsManager.Tab tab, List<AnimatedWidget> widgets) {
        PackList list = packLists.get(tab);
        if (list == null) return widgets;
        Map<String, DesktopIconWidget<PackDraft>> cards = new LinkedHashMap<>();
        for (PackDraft draft : list.installs.drafts()) {
            if (draft.install().namespace() != Namespace.SERVER) continue;
            DesktopIconWidget<PackDraft> card = list.cards.get(draft.id());
            if (card == null) {
                card = new DesktopIconWidget.Builder<>(draft, PACK_FALLBACK, draft.displayTitle())
                        .onClick((widget, button) -> {
                            if (button == 0 && packLists.get(tab) == list) {
                                serverHost().application().setScreen(new ServerDetailsScreen(this, remotelyClient, list.installs, widget.getItem()));
                            }
                        }).build();
                DesktopIconWidget<PackDraft> selected = card;
                card.setDetails(() -> PackInstalls.status(selected.getItem()).title(), () -> packCardProgress(selected.getItem()));
            }
            String artwork = list.installs.artwork(draft);
            String previousArtwork = list.artwork.put(draft.id(), artwork);
            if (!Objects.equals(previousArtwork, artwork) || card.getIconId() == null) {
                var assets = ScreenManager.getInstance().imageAssets();
                Identifier image = artwork == null || artwork.isBlank() ? null : assets.acquireRemoteImage(artwork);
                if (image == null) card.setIcon(PACK_FALLBACK);
                else {
                    card.setGeneratedIcon(image);
                    assets.releaseImage(image);
                }
            }
            var status = PackInstalls.status(draft);
            card.setItem(draft);
            if (!Objects.equals(card.getMessage(), draft.displayTitle())) card.setMessage(draft.displayTitle());
            card.setHint(status.detail());
            card.accentType = status.recoverable() ? ThemeManager.getAccent("danger") : ThemeManager.getAccent("calm");
            cards.put(draft.id(), card);
        }
        list.artwork.keySet().retainAll(cards.keySet());
        list.cards = cards;
        if (cards.isEmpty()) return widgets;
        List<AnimatedWidget> withInstalls = new ArrayList<>(widgets);
        withInstalls.addAll(cards.values());
        return withInstalls;
    }

    private static String packCardProgress(PackDraft draft) {
        int progress = PackInstalls.status(draft).progress();
        return progress < 0 ? "" : progress / 10 + "%";
    }

    private static boolean isPackCard(AnimatedWidget widget) {
        return widget instanceof DesktopIconWidget<?> card && card.getItem() instanceof PackDraft;
    }

    private final class PackList {
        private final PackInstalls.Source<?> source;
        private final PackInstalls<?> installs;
        private final Runnable unlisten;
        private final Map<String, String> artwork = new HashMap<>();
        private Map<String, DesktopIconWidget<PackDraft>> cards = new LinkedHashMap<>();

        private PackList(TabsManager.Tab tab, PackInstalls.Source<?> source) {
            this.source = source;
            installs = new PackInstalls<>(source);
            unlisten = installs.listen(() -> updatePackCards(tab));
        }
    }

    private static HostResult hostResult(ServerScreenHost host, List<ServerModels.ClientServerView> values,
                                         List<ServerScreenHost.NetworkView> networks) {
        List<ServerModels.ClientServerView> servers = values == null ? List.of() : List.copyOf(values);
        Map<String, ServerScreenHost.NetworkView> memberships = new HashMap<>();
        for (ServerScreenHost.NetworkView network : networks) {
            for (String member : network.members()) memberships.putIfAbsent(member, network);
        }
        List<HostRow> rows = new ArrayList<>(servers.size());
        for (ServerModels.ClientServerView server : servers) {
            String id = serverId(server);
            ServerModels.Limits limits = server.limits;
            HostLimits amounts = limits == null ? null : new HostLimits(limits.memory, limits.swap, limits.disk, limits.io, limits.cpu, limits.threads);
            Map<String, String> environment = server.environment == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(server.environment));
            rows.add(new HostRow(id, host.serverOrderKey(server), host.identity(server), host.state(server), host.serverIconAccent(server, false),
                    new TargetRef(host.iconTarget(server)), server.name, server.version, server.loader, server.software, server.uuid, server.description,
                    server.ip, server.port, server.ipAlias, server.subdomain, server.fullDomain, server.nodeName, server.sftpIp, server.sftpPort,
                    server.sftpUser, amounts, server.invocation, server.dockerImage, server.isSuspended, server.isInstalling, server.linkedModpack,
                    server.backendType, environment, memberships.get(id)));
        }
        return new HostResult(servers, List.copyOf(rows));
    }

    private void cancelServerLoads() {
        dirtyTabs.clear();
        hostRefreshes.clear();
        serverLoadTicket++;
        List<ServerLoad> loads = new ArrayList<>(serverLoads.values());
        serverLoads.clear();
        pendingServerViews.clear();
        loads.forEach(ServerLoad::cancel);
    }

    private void clearLoadedTabs() {
        loadedTabs.clear();
        loadedHostVersions.clear();
        hostRows.clear();
        localStatusTab = null;
        localStatusCards = List.of();
        localStatusRevision++;
        sshStatusCards.clear();
        sshUpdateOffers.values().forEach(ControllerUpdateNotice::dismiss);
        sshUpdateOffers.clear();
        observeStatusCards(null, List.of());
    }

    private final class ServerLoad implements Runnable {
        private final TabsManager.Tab tab;
        private final Container container;
        private final Object data;
        private final ServerScreenHost host = serverHost();
        private final ServerScreenHost.AccountIdentity account = host.accountIdentity();
        private final String session = host.authenticationSession();
        private final long generation = callbackGeneration;
        private final long restudioRequest = restudioFetchGeneration;
        private final long ticket;
        private final TabStamp stamp;
        private final long hostVersion;
        private final List<DesktopIconWidget<ServerModels.ClientServerView>> created = new ArrayList<>();
        private Map<String, DesktopIconWidget<ServerModels.ClientServerView>> prepared = new HashMap<>();
        private List<ServerModels.ClientServerView> servers = List.of();
        private List<ServerModels.ClientServerView> visible = List.of();
        private List<ServerScreenHost.NetworkSetup> setups = List.of();
        private List<ServerModels.ClientServerView> missing = List.of();
        private Async<List<ServerModels.ClientServerView>> request;
        private Async<HostResult> hostRequest;
        private ControllerUpdateNotice connecting;
        private List<HostRow> rows;
        private int index;
        private boolean cancelled;
        private boolean cleanupQueued;

        private ServerLoad(TabsManager.Tab tab, long ticket, TabStamp stamp, long hostVersion) {
            this.tab = tab;
            this.container = tab.getContainer();
            this.data = tab.getData();
            this.ticket = ticket;
            this.stamp = stamp;
            this.hostVersion = hostVersion;
        }

        private void loadHost(ServerScreenHost.HostView remote) {
            if (host.controllerSshHostSetup() && tabs().getActiveTab() == tab && !host.sshControllerConnected(remote)) {
                connecting = new ControllerUpdateNotice("SSH", remote.name(), action -> {
                    if (isActiveScreen() && isCurrentTab(tab) && tab.getData() == remote) action.run();
                });
                connecting.show("Connecting SSH Controller", "", Notification.Type.INFO, true);
            }
            hostRequest = Async.supplyAsync(() -> host.hostServers(remote)).thenCompose(value -> value)
                    .thenCompose(values -> Async.supplyAsync(() -> hostResult(host, values, stamp.networks())));
            hostRequest.whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
                if (!current()) {
                    stop();
                    return;
                }
                if (failure != null) {
                    ControllerUpdateNotice notice = connecting;
                    connecting = null;
                    stop();
                    if (host.controllerSshHostSetup() && tabs().getActiveTab() == tab && !(failure instanceof Async.Cancellation)) {
                        if (tab.getWidget() != null) tab.getWidget().setAccent(ThemeManager.getAccent("danger"));
                        Runnable retry = () -> {
                            if (tabs().getActiveTab() != tab || !isCurrentTab(tab)) return;
                            invalidateTab(tab);
                            loadServersForTab(tab);
                        };
                        if (notice == null) new Notification("SSH Controller Connection Failed", rootMessage(failure), Notification.Type.WARN, retry);
                        else notice.show("SSH Controller Connection Failed", rootMessage(failure), Notification.Type.WARN, false, "Retry", failure, retry);
                    } else if (notice != null) {
                        notice.dismiss();
                    }
                    return;
                }
                boolean updateAvailable = host.sshControllerUpdateAvailable(remote);
                if (!updateAvailable) dismissSshUpdateOffer(tab);
                if (tabs().getActiveTab() == tab && updateAvailable && !sshUpdateOffers.containsKey(tab)) {
                    ControllerUpdateNotice offer = connecting != null ? connecting : new ControllerUpdateNotice("SSH", remote.name(),
                            action -> { if (isActiveScreen() && isCurrentTab(tab) && tab.getData() == remote) action.run(); });
                    offer.show("SSH Controller Connected · Update Available", "Update The Controller On This Host", Notification.Type.WARN,
                            false, "Update", null, () -> setupHostController(tab, true));
                    sshUpdateOffers.put(tab, offer);
                    connecting = null;
                }
                if (connecting != null) {
                    connecting.show("SSH Controller Connected", "", Notification.Type.SUCCESS, false);
                    connecting = null;
                }
                if (host.controllerSshHostSetup() && tab.getWidget() != null) tab.getWidget().setAccent(ThemeManager.getDefaultAccent());
                rows = result.rows();
                try {
                    prepare(result.servers());
                } catch (RuntimeException | Error error) {
                    stop();
                    throw error;
                }
            }));
        }

        private boolean current() {
            ServerLoad latest = serverLoads.get(tab);
            if (cancelled || latest == null || latest.ticket != ticket || serverLoadsSuspended
                    || !isCurrentCallback(generation) || host != serverHost() || !isCurrentTab(tab)
                    || tab.getContainer() != container || tab.getData() != data
                    || !Objects.equals(session, host.authenticationSession())
                    || "RESTUDIO_MARKER".equals(data) && restudioRequest != restudioFetchGeneration) return false;
            ServerScreenHost.AccountIdentity current = host.accountIdentity();
            return account.authenticated() == current.authenticated()
                    && (!account.authenticated() || compatibleAccountHydration(account, current));
        }

        private void prepare(List<ServerModels.ClientServerView> servers) {
            if (!current()) {
                stop();
                return;
            }
            if (!stamp.equals(tabStamp(tab)) || data instanceof ServerScreenHost.HostView && hostVersion != hostVersions.getOrDefault(tab, 0L)) {
                stop();
                loadServersForTab(tab);
                return;
            }
            if (rows != null && stamp.equals(loadedTabs.get(tab)) && rows.equals(hostRows.get(tab))) {
                loadedHostVersions.put(tab, hostVersion);
                stop();
                return;
            }
            this.servers = servers == null ? List.of() : List.copyOf(servers);
            setups = setupsFor(data);
            visible = this.servers;
            if (!setups.isEmpty()) {
                Set<String> reserved = setups.stream().flatMap(setup -> setup.members().stream()).map(ServerScreenHost.NetworkSetup.Member::id).collect(Collectors.toSet());
                visible = visible.stream().filter(server -> !reserved.contains(serverId(server))).toList();
            }
            pendingServerViews.put(tab, visible);
            Set<String> keys = new HashSet<>();
            for (AnimatedWidget widget : container.getWidgets()) {
                if (widget instanceof DesktopGroupWidget<?> group) {
                    for (DesktopIconWidget<?> member : group.getMembers()) {
                        if (member.getItem() instanceof ServerModels.ClientServerView server) keys.add(getWidgetKey(server));
                    }
                } else if (widget instanceof DesktopIconWidget<?> icon && icon.getItem() instanceof ServerModels.ClientServerView server) {
                    keys.add(getWidgetKey(server));
                }
            }
            missing = new ArrayList<>();
            for (ServerModels.ClientServerView server : visible) {
                if (keys.add(getWidgetKey(server))) missing.add(server);
            }
            ScreenManager.getInstance().execute(missing.isEmpty() ? this::publish : this);
        }

        @Override
        public void run() {
            if (!current()) {
                stop();
                return;
            }
            try {
                long deadline = System.nanoTime() + SERVER_ICON_BUDGET_NANOS;
                int count = 0;
                while (index < missing.size() && count < SERVER_ICON_BATCH && (count == 0 || System.nanoTime() < deadline)) {
                    ServerModels.ClientServerView server = missing.get(index++);
                    DesktopIconWidget<ServerModels.ClientServerView> widget = createServerWidget(server, false);
                    created.add(widget);
                    prepared.put(getWidgetKey(server), widget);
                    count++;
                }
                ScreenManager.getInstance().execute(index < missing.size() ? this : this::publish);
            } catch (RuntimeException | Error error) {
                stop();
                throw error;
            }
        }

        private void publish() {
            if (!current()) {
                stop();
                return;
            }
            if (!stamp.equals(tabStamp(tab)) || data instanceof ServerScreenHost.HostView && hostVersion != hostVersions.getOrDefault(tab, 0L)) {
                stop();
                dirtyTabs.add(tab);
                return;
            }
            try {
                renderServerViews(this);
                if (current() && stamp.equals(tabStamp(tab))) {
                    visibleInventory.put(tab, visible);
                    if (data instanceof ServerScreenHost.HostView && hostVersion == hostVersions.getOrDefault(tab, 0L)) {
                        hostRows.put(tab, rows);
                        loadedHostVersions.put(tab, hostVersion);
                    }
                    if (!"RECOLLAB_MARKER".equals(data)) {
                        directInventory.put(tab, servers);
                        refreshCollaborationTab();
                    }
                    loadedTabs.put(tab, stamp);
                }
                else if (current()) ScreenManager.getInstance().execute(() -> loadServersForTab(tab));
            } finally {
                try {
                    Set<DesktopIconWidget<?>> attached = Collections.newSetFromMap(new IdentityHashMap<>());
                    for (AnimatedWidget widget : container.getWidgets()) {
                        if (widget instanceof DesktopGroupWidget<?> group) attached.addAll(group.getMembers());
                        else if (widget instanceof DesktopIconWidget<?> icon) attached.add(icon);
                    }
                    created.removeIf(attached::contains);
                } finally {
                    stop();
                }
            }
        }

        private void stop() {
            if (serverLoads.get(tab) == this) cancelServerLoad(tab);
            else cancel();
        }

        private void cancel() {
            if (!cancelled) {
                cancelled = true;
                if (connecting != null) connecting.dismiss();
                connecting = null;
                Async<List<ServerModels.ClientServerView>> pending = request;
                request = null;
                Async<HostResult> pendingHost = hostRequest;
                hostRequest = null;
                servers = List.of();
                missing = List.of();
                prepared = Map.of();
                if (pending != null) pending.cancel();
                if (pendingHost != null) pendingHost.cancel();
            }
            if (!cleanupQueued && !created.isEmpty()) {
                cleanupQueued = true;
                ScreenManager.getInstance().execute(this::cleanup);
            }
        }

        private void cleanup() {
            long deadline = System.nanoTime() + SERVER_ICON_BUDGET_NANOS;
            int count = 0;
            try {
                while (!created.isEmpty() && count < SERVER_ICON_BATCH && (count == 0 || System.nanoTime() < deadline)) {
                    created.removeLast().cleanup();
                    count++;
                }
            } finally {
                if (created.isEmpty()) cleanupQueued = false;
                else ScreenManager.getInstance().execute(this::cleanup);
            }
        }
    }

    private List<ServerScreenHost.NetworkSetup> setupsFor(Object data) {
        if (networkSetups.isEmpty() || data != null && !(data instanceof ServerScreenHost.HostView)) return List.of();
        String hostId = data instanceof ServerScreenHost.HostView host ? host.id() : "";
        List<ServerScreenHost.NetworkSetup> visible = new ArrayList<>();
        for (ServerScreenHost.NetworkSetup setup : networkSetups) {
            List<ServerScreenHost.NetworkSetup.Member> members = setup.members().stream().filter(member -> hostId.equals(member.hostId())).toList();
            if (!members.isEmpty()) visible.add(members.size() == setup.members().size() ? setup : new ServerScreenHost.NetworkSetup(setup.id(), setup.name(), members));
        }
        return visible;
    }

    private static final class SetupGroup extends DesktopGroupWidget<ServerScreenHost.NetworkSetup.Member> {
        private final ServerScreenHost.NetworkSetup setup;

        private SetupGroup(ServerScreenHost.NetworkSetup setup, Identifier serverIcon) {
            super(new DesktopGroup("network:" + setup.id(), setup.name(), setup.members().stream().map(ServerScreenHost.NetworkSetup.Member::id).toList()),
                    setup.members().stream().map(member -> {
                        Identifier icon = member.proxy() ? Identifier.icon("network.png") : serverIcon;
                        var widget = new DesktopIconWidget.Builder<>(member, icon, member.name()).build();
                        widget.setHint(member.name() + " • Setting Up");
                        return widget;
                    }).toList(), null);
            this.setup = setup;
            setHint("Creating " + setup.name());
        }

        @Override
        public boolean mouseReleased(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y())) return false;
            if (event.button() == ReMouseButton.LEFT) setExpanded(!isExpanded());
            return true;
        }
    }

    private List<AnimatedWidget> collapseServerGroups(List<AnimatedWidget> widgets, String context,
                                                     Map<String, DesktopGroupWidget<ServerModels.ClientServerView>> existingGroups, Map<String, SetupGroup> previews) {
        Map<String, DesktopIconWidget<ServerModels.ClientServerView>> icons = new LinkedHashMap<>();
        for (AnimatedWidget widget : widgets) {
            if (widget instanceof DesktopIconWidget<?> rawIcon && rawIcon.getItem() instanceof ServerModels.ClientServerView instance) {
                @SuppressWarnings("unchecked")
                DesktopIconWidget<ServerModels.ClientServerView> icon = (DesktopIconWidget<ServerModels.ClientServerView>) rawIcon;
                icons.put(serverId(instance), icon);
            }
        }
        Map<String, DesktopGroup> groupsByMember = new HashMap<>();
        Map<String, DesktopGroupWidget<ServerModels.ClientServerView>> groupWidgets = new HashMap<>();
        for (ServerScreenHost.NetworkView network : networkViews) {
            List<String> members = network.members().stream().filter(icons::containsKey).distinct().toList();
            if (members.isEmpty()) continue;
            DesktopGroup group = new DesktopGroup("network:" + network.id(), network.name(), members);
            List<DesktopIconWidget<ServerModels.ClientServerView>> memberIcons = members.stream().map(icons::get).filter(Objects::nonNull).toList();
            DesktopGroupWidget<ServerModels.ClientServerView> groupWidget = DesktopGroupWidget.reconcile(existingGroups.get(group.id()), group, memberIcons, (widget, button) -> showServerGroupMenu(widget, network));
            SetupGroup preview = previews.get(group.id());
            if (preview != null && preview.isExpanded()) groupWidget.setExpanded(true);
            groupWidget.setRenameAction((widget, name) -> saveNetworkName(network, name));
            members.forEach(member -> groupsByMember.put(member, group));
            groupWidgets.put(group.id(), groupWidget);
        }
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        List<ServerScreenHost.GroupView> configured = config == null ? List.of() : config.getInstanceGroups(context).stream()
                .map(group -> new ServerScreenHost.GroupView(group.id(), group.name(), group.members()))
                .toList();
        List<DesktopGroup> validManualGroups = new ArrayList<>();
        for (ServerScreenHost.GroupView group : configured) {
            List<String> members = group.members().stream().filter(icons::containsKey).filter(member -> !groupsByMember.containsKey(member)).distinct().toList();
            if (members.size() < 2) continue;
            DesktopGroup validGroup = new DesktopGroup(group.id(), group.name(), members);
            List<DesktopIconWidget<ServerModels.ClientServerView>> memberIcons = members.stream().map(icons::get).toList();
            DesktopGroupWidget<ServerModels.ClientServerView> groupWidget = DesktopGroupWidget.reconcile(existingGroups.get(validGroup.id()), validGroup, memberIcons, (widget, button) -> showServerGroupMenu(widget, null));
            groupWidget.setRenameAction((widget, name) -> renameServerGroup(widget.getGroup().id(), name));
            validManualGroups.add(validGroup);
            members.forEach(member -> groupsByMember.put(member, validGroup));
            groupWidgets.put(validGroup.id(), groupWidget);
        }
        instanceGroups = validManualGroups;
        List<AnimatedWidget> collapsed = new ArrayList<>();
        Set<String> renderedGroups = new HashSet<>();
        for (AnimatedWidget widget : widgets) {
            if (!(widget instanceof DesktopIconWidget<?> icon) || !(icon.getItem() instanceof ServerModels.ClientServerView instance)) {
                collapsed.add(widget);
                continue;
            }
            DesktopGroup group = groupsByMember.get(serverId(instance));
            if (group == null) {
                icon.restoreStandalone();
                collapsed.add(widget);
            } else if (renderedGroups.add(group.id())) {
                collapsed.add(groupWidgets.get(group.id()));
            }
        }
        return collapsed;
    }

    private void showServerGroupMenu(DesktopGroupWidget<ServerModels.ClientServerView> groupWidget, ServerScreenHost.NetworkView network) {
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(this);
        if (network != null) {
            builder.addIconItem("Open Network", "network.png", () -> openNetworkSection(network, NetworkOverviewScreen.Section.OVERVIEW), network.name());
            builder.addIconItem("Network Resources", "resources.png", () -> openNetworkSection(network, NetworkOverviewScreen.Section.RESOURCES), "Manage Plugins And Mods");
            builder.addSeparator();
        }
        for (DesktopIconWidget<ServerModels.ClientServerView> member : groupWidget.getMembers()) {
            ServerModels.ClientServerView instance = member.getItem();
            builder.addIconItem(serverDisplayLabel(instance), member.getIconId(), () -> onDesktopIconClick(member, 0), serverDisplayHint(instance));
        }
        if (network == null) {
            builder.addIconItem("Ungroup", "close.png", () -> {
                instanceGroups.removeIf(group -> group.id().equals(groupWidget.getGroup().id()));
                saveConfiguredGroups(activeServerGroupContext(), instanceGroups);
                loadServersForCurrentTab();
            }, "Keep Every Server");
        }
        showDesktopContextMenu(groupWidget.getX(), groupWidget.getY() + groupWidget.getHeight(), builder);
    }

    private String activeServerGroupContext() {
        TabsManager.Tab tab = tabs().getActiveTab();
        if (tab != null && tab.getData() instanceof ServerScreenHost.HostView host) {
            return "remote." + host.name();
        }
        if (tab != null && "RECOLLAB_MARKER".equals(tab.getData())) return "remote.recollab";
        return tab != null && "RESTUDIO_MARKER".equals(tab.getData()) ? "remote.restudio" : "local";
    }

    private void renameServerGroup(String groupId, String name) {
        instanceGroups.replaceAll(group -> group.id().equals(groupId) ? new DesktopGroup(group.id(), name, group.members()) : group);
        saveConfiguredGroups(activeServerGroupContext(), instanceGroups);
    }

    private void createServerGroup(List<ServerModels.ClientServerView> instances) {
        LinkedHashSet<String> members = instances.stream().map(ServerManagerScreen::serverId).collect(Collectors.toCollection(LinkedHashSet::new));
        if (members.size() < 2) {
            return;
        }
        List<DesktopGroup> groups = new ArrayList<>(instanceGroups);
        groups.replaceAll(group -> new DesktopGroup(group.id(), group.name(), group.members().stream().filter(member -> !members.contains(member)).toList()));
        groups.removeIf(group -> group.members().size() < 2);
        long number = groups.stream().filter(group -> group.name().startsWith("Group")).count() + 1;
        groups.add(new DesktopGroup(UUID.randomUUID().toString(), "Group " + number, new ArrayList<>(members)));
        instanceGroups = groups;
        saveConfiguredGroups(activeServerGroupContext(), groups);
        loadServersForCurrentTab();
    }

    private String desktopWidgetKey(AnimatedWidget widget) {
        if (widget instanceof DesktopGroupWidget<?> group) return "group:" + group.getGroup().id();
        if (widget instanceof DesktopIconWidget<?> icon && icon.getItem() instanceof ServerModels.ClientServerView server) return "server:" + getWidgetKey(server);
        if (widget instanceof DesktopIconWidget<?> icon && icon.getItem() instanceof PackDraft draft) return "install:" + draft.id();
        return widget instanceof DesktopIconWidget<?> icon && icon.getItem() == null ? "create" : null;
    }

    private String getWidgetKey(ServerModels.ClientServerView inst) {
        if (inst == null) return "create_button";
        return serverHost().serverOrderKey(inst);
    }

    private void saveServerOrder(Container container, ServerScreenHost.HostView host) {
        List<String> newOrderIds = new ArrayList<>();
        for (AnimatedWidget w : container.getWidgets()) {
            if (w instanceof DesktopIconWidget<?> diw && diw.getItem() instanceof ServerModels.ClientServerView instance) {
                newOrderIds.add(getWidgetKey(instance));
            } else if (w instanceof DesktopGroupWidget<?> groupWidget) {
                groupServers(groupWidget).map(this::getWidgetKey).forEach(newOrderIds::add);
            }
        }

        String context = "local";
        if (host != null) {
            context = "remote." + host.name();
        } else if (tabs().getActiveTab() != null && "RESTUDIO_MARKER".equals(tabs().getActiveTab().getData())) {
            context = "remote.restudio";
        } else if (tabs().getActiveTab() != null && "RECOLLAB_MARKER".equals(tabs().getActiveTab().getData())) {
            context = "remote.recollab";
        }

        serverHost().saveServerOrder(context, newOrderIds);
        presentationChange++;
    }

    private DesktopIconWidget<ServerModels.ClientServerView> createServerWidget(ServerModels.ClientServerView info, boolean isCreate) {
        String label = isCreate || info == null ? "Create" : serverDisplayLabel(info);
        Object iconValue = isCreate || info == null ? null : iconTarget(info);
        Identifier iconId = iconValue == null ? null : iconManager.getQuickIconId(iconValue);
        DesktopIconWidget<ServerModels.ClientServerView> widget = new DesktopIconWidget.Builder<>(info, (Identifier) null, label)
            .onClick(this::onDesktopIconClick)
            .build();
        Identifier fallback = isCreate || info == null ? Identifier.icon("server.png") : serverIcon;
        widget.setGeneratedIcon(iconId == null ? fallback : iconId);
        widget.accentType = getDesktopIconAccent(info, isCreate);
        if (isCreate || info == null) {
            return widget;
        }
        widget.setDetails(() -> widget.getItem().version, () -> widget.getItem().loader);
        Identifier filesIcon = Identifier.icon("explorer.png");
        Identifier settingsIcon = Identifier.icon("edit.png");
        LifecycleButtonWidget lifecycle = new LifecycleButtonWidget(this,
                () -> setServerPower(widget.getItem(), !isServerActive(widget.getItem())), "Server")
                .lifecycleAction(LifecycleButtonWidget.Operation.START, () -> setServerPower(widget.getItem(), true))
                .lifecycleAction(LifecycleButtonWidget.Operation.STOP, () -> setServerPower(widget.getItem(), false));
        widget.addTileAction(lifecycle.tileStyle(), () -> {
            ServerScreenHost.ServerState observed = serverHost().state(widget.getItem());
            InstanceState state = switch (observed) {
                case STARTING -> InstanceState.STARTING;
                case RUNNING -> InstanceState.RUNNING;
                case STOPPING -> InstanceState.STOPPING;
                case CRASHED -> InstanceState.CRASHED;
                case INSTALLING -> InstanceState.INSTALLING;
                default -> InstanceState.STOPPED;
            };
            lifecycle.update(state);
            boolean pending = searchSources != null && searchSources.lifecyclePending(widget.getItem());
            boolean waiting = observed == ServerScreenHost.ServerState.UNKNOWN && "SSH".equalsIgnoreCase(widget.getItem().backendType);
            lifecycle.setBusy(pending ? "Preparing Server" : waiting ? "Waiting For Server Status" : "");
            lifecycle.setActive(!pending && !waiting && state != InstanceState.STOPPING && state != InstanceState.INSTALLING);
        });
        widget.addTileAction(() -> "File Explorer", () -> filesIcon,
                () -> CollaborationComposition.isGuest(widget.getItem()) || serverHost().serverActionAvailability(widget.getItem(), ServerScreenHost.Action.FILE_EXPLORER).available(),
                () -> openServerTool(widget.getItem(), ServerScreenHost.Action.FILE_EXPLORER));
        widget.addTileAction(() -> "Server Settings", () -> settingsIcon,
                () -> CollaborationComposition.isGuest(widget.getItem()) || serverHost().serverActionAvailability(widget.getItem(), ServerScreenHost.Action.SERVER_CONFIGURATION).available(),
                () -> openServerTool(widget.getItem(), ServerScreenHost.Action.SERVER_CONFIGURATION));
        refreshServerIcon(widget);
        return widget;
    }

    private void refreshServerIcon(DesktopIconWidget<ServerModels.ClientServerView> widget) {
        ServerModels.ClientServerView server = widget.getItem();
        Object target = iconTarget(server);
        long generation = callbackGeneration;
        BooleanSupplier current = () -> {
            ServerModels.ClientServerView selected = widget.getItem();
            return generation == callbackGeneration && widget.getIconId() != null && selected != null
                    && (selected == server || target != null && target == iconTarget(selected));
        };
        Consumer<Identifier> loaded = icon -> {
            if (!current.getAsBoolean()) return;
            Identifier resolved = icon == null ? serverIcon : icon;
            if (!Objects.equals(widget.getIconId(), resolved)) {
                widget.setGeneratedIcon(resolved);
                startSources().changed();
            }
        };
        iconManager.loadIconIdAsync(target, loaded);
        iconManager.loadRemoteIconAsync(target, () -> {
            if (current.getAsBoolean()) iconManager.loadIconIdAsync(target, loaded);
        });
    }

    private Object iconTarget(ServerModels.ClientServerView server) {
        return serverHost().iconTarget(server);
    }

    private boolean isVelocityInstance(ServerModels.ClientServerView instance) {
        return instance != null && "VELOCITY".equalsIgnoreCase(instance.loader);
    }

    private String serverDisplayLabel(ServerModels.ClientServerView instance) {
        return serverName(instance);
    }

    private String serverDisplayHint(ServerModels.ClientServerView instance) {
        ServerScreenHost.NetworkView network = networkViews.stream().filter(value -> value.members().contains(serverId(instance))).findFirst().orElse(null);
        if (network == null) {
            return serverName(instance);
        }
        String id = serverId(instance);
        String role = network.proxyId().equals(id) ? "Proxy" : "Backend";
        NetworkRuntimeNodePresence presence = runtimePresence(network, id);
        String live = presence == null || presence.status() == NetworkRuntimeNodeStatus.OFFLINE
                || presence.status() == NetworkRuntimeNodeStatus.REVOKED || "Proxy".equals(role) ? ""
                : " • " + presence.players() + (presence.capacity() > 0 ? "/" + presence.capacity() : "") + " Players";
        return serverName(instance) + " • " + network.name() + " • " + role + live;
    }

    private NetworkRuntimeNodePresence runtimePresence(ServerScreenHost.NetworkView network, String instanceId) {
        NetworkManager<?, ?> manager = remotelyClient.getNetworkManager();
        if (network == null || instanceId == null || instanceId.isBlank() || manager == null) {
            return null;
        }
        try {
            NetworkDefinition definition = manager.getNetwork(network.id()).orElse(null);
            NetworkMember member = definition == null ? null : definition.members().stream()
                    .filter(candidate -> instanceId.equals(candidate.instanceId())).findFirst().orElse(null);
            if (member == null) {
                return null;
            }
            NetworkRuntimeSnapshot snapshot = manager.getRuntimeSnapshot(network.id());
            return snapshot != null && snapshot.connected() ? snapshot.node(member.nodeId()).orElse(null) : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private int networkRoleOrder(ServerModels.ClientServerView instance) {
        ServerScreenHost.NetworkView network = networkViews.stream().filter(value -> value.members().contains(serverId(instance))).findFirst().orElse(null);
        if (network == null) {
            return 2;
        }
        return network.proxyId().equals(serverId(instance)) ? 0 : 1;
    }

    private String rootMessage(Throwable throwable) {
        String description = NotificationDetails.preferredDescription(throwable);
        if (description != null) return description;
        if (throwable == null) return "Unknown Error";
        Throwable current = throwable;
        while (current.getCause() != null && current != current.getCause()) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? "Unknown Error" : message;
    }

    private void restoreHostTab() {
        restoringHostTab = true;
        try {
            if (!selectHostTab(remotelyClient.getSavedHostTab())) selectHostTab("local");
        } finally {
            restoringHostTab = false;
        }
    }

    private void onHostTabSelected(TabsManager.Tab tab) {
        if (creationChoices != null) disposeContextMenu(creationChoices.menu);
        startSources().changed();
        currentServerViews = List.of();
        updateNoServersOverlayVisibility(false);
        startInventoryAuthority = "";
        startInventoryApi = null;
        contextMenuRequestGeneration++;
        int selectionToken = ++remoteHostSelectionToken;
        String key = hostTabKey(tab.getData());
        remotelyClient.saveHostTab(key);
        if (browserRuntime()) {
            remotelyClient.saveBrowserHostKey(key);
        }
        applyDesktopContentBounds();
        setActiveContainer(tab.getContainer());
        updateManagerActionControls();

        Object data = tab.getData();
        if (data instanceof ServerScreenHost.HostView host) {
            handleRemoteHostTabSelected(tab, host, selectionToken);
        } else if ("RESTUDIO_MARKER".equals(data)) {
            fetchReStudioServers();
        } else if ("RECOLLAB_MARKER".equals(data)) {
            CollaborationComposition collaboration = remotelyClient.collaboration();
            if (collaboration != null) collaboration.ensureStarted();
        } else if (data == null && !restoringHostTab) {
            serverHost().localTabSelected();
        }

        if ("RESTUDIO_MARKER".equals(data) || reactorOnlyServerManager()) {
            ensureCurrentRestudioInventory();
        }
        if (tabStamp(tab).equals(loadedTabs.get(tab))) restoreCurrentTab(tab);
        loadServersForTab(tab);
        scheduleStatusPolling();
    }

    private void handleRemoteHostTabSelected(TabsManager.Tab tab, ServerScreenHost.HostView host, int selectionToken) {
        if (!isActiveScreen() || selectionToken != remoteHostSelectionToken) {
            return;
        }
        if (tabs().getActiveTab() != tab) {
            return;
        }
        if (serverHost().controllerSshHostSetup()) {
            if (tab.getWidget() != null) tab.getWidget().setAccent(ThemeManager.getAccent("calm"));
            invalidateTab(tab);
            return;
        }
        boolean connected = host.connected();
        ServerScreenHost.HostView target = connected ? host : host.withConnected(true);
        if (tab.getWidget() != null) {
            tab.getWidget().setAccent(connected ? ThemeManager.getDefaultAccent() : ThemeManager.getAccent("calm"));
        }
        Async<Void> connection = connected ? Async.completed(null) : serverHost().hostAction(host, "connect");
        Object refresh = beginHostRefresh(tab);
        connection.thenCompose(ignored -> {
                    if (!connected) tab.setData(target);
                    if (target.panel() || !"SSH".equalsIgnoreCase(target.type())) return serverHost().refreshRemoteInstance(target);
                    return serverHost().hostAction(target, "connect-controller").handle((ready, failure) -> null)
                            .thenCompose(ready -> serverHost().refreshRemoteInstance(target));
                })
                .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                    endHostRefresh(tab, refresh);
                    if (!isActiveScreen() || selectionToken != remoteHostSelectionToken || tabs().getActiveTab() != tab) {
                        return;
                    }
                    if (tab.getWidget() != null) {
                        tab.getWidget().setAccent(failure == null ? ThemeManager.getDefaultAccent() : ThemeManager.getAccent("danger"));
                    }
                    Throwable connectFailure = connected || target.panel() || connection.isCancelled() ? null : connection.failure();
                    if (connectFailure != null) {
                        Notification.error("Host Connection Failed", rootMessage(connectFailure), connectFailure);
                    }
                    if (!connected && failure == null) scheduleStatusPolling();
                    loadServersForTab(tab);
                }));
    }

    private Object beginHostRefresh(TabsManager.Tab tab) {
        Object token = new Object();
        hostRefreshes.computeIfAbsent(tab, ignored -> Collections.newSetFromMap(new IdentityHashMap<>())).add(token);
        return token;
    }

    private void endHostRefresh(TabsManager.Tab tab, Object token) {
        Set<Object> pending = hostRefreshes.get(tab);
        if (pending != null && pending.remove(token)) {
            hostVersions.merge(tab, 1L, Long::sum);
            if (pending.isEmpty()) hostRefreshes.remove(tab);
        }
    }

    private void fetchReStudioServers() {
        if (!authenticated()) {
            restudioFetchGeneration++;
            restudioFetchInFlight = false;
            restudioFetchAccount = "";
            clearRestudioModels();
            return;
        }
        String requestAccount = accountKey(serverHost().accountIdentity());
        boolean requestAllUsers = allUsers;
        String requestScope = requestAccount + ":all=" + requestAllUsers;
        if (restudioFetchInFlight && requestScope.equals(restudioFetchAccount)) {
            return;
        }
        long requestGeneration = ++restudioFetchGeneration;
        restudioFetchInFlight = true;
        restudioFetchAccount = requestScope;
        if (!requestAccount.equals(restudioInstancesAccount)) {
            clearRestudioModels();
            refreshReStudioTabs();
        }
        TabsManager.Tab restudioTab = tabs().getTabs().stream()
                .filter(tab -> "RESTUDIO_MARKER".equals(tab.getData()))
                .findFirst()
                .orElse(null);
        if (restudioTab != null && restudioTab.getWidget() != null) {
            restudioTab.getWidget().setAccent(ThemeManager.getAccent("calm"));
        }
        long generation = callbackGeneration;
        serverHost().restudioServers(requestAllUsers).whenComplete((servers, e) -> ScreenManager.getInstance().execute(() -> {
            if (requestGeneration == restudioFetchGeneration) {
                restudioFetchInFlight = false;
                restudioFetchAccount = "";
            }
            boolean currentRequest = isCurrentCallback(generation) && requestGeneration == restudioFetchGeneration
                    && authenticated() && requestAccount.equals(accountKey(serverHost().accountIdentity())) && requestAllUsers == allUsers;
            currentRequest = currentRequest && restudioTab != null && tabs().getTabs().contains(restudioTab)
                    && "RESTUDIO_MARKER".equals(restudioTab.getData());
            if (!currentRequest) {
                return;
            }
            if (restudioTab != null && restudioTab.getWidget() != null) {
                restudioTab.getWidget().setAccent(ThemeManager.getDefaultAccent());
            }
            if (e != null) {
                if (e instanceof Async.Cancellation) return;
                ServerScreenHost.RestudioInventory inventory = serverHost().restudioInventory(requestAllUsers);
                if (inventory != null) {
                    restudioInventoryRevision = inventory.revision();
                    applyRestudioServers(inventory.servers(), requestAccount);
                }
                if (restudioRefreshFailure == null) restudioRefreshFailure = Notification.error("ReStudio Servers Could Not Load", rootMessage(e), e);
                if (restudioTab != null && restudioTab.getWidget() != null) {
                    restudioTab.getWidget().setAccent(ThemeManager.getAccent("danger"));
                }
                return;
            }
            if (restudioRefreshFailure != null) restudioRefreshFailure.dismiss();
            restudioRefreshFailure = null;
            ServerScreenHost.RestudioInventory inventory = serverHost().restudioInventory(requestAllUsers);
            if (inventory != null) {
                restudioInventoryRevision = inventory.revision();
                applyRestudioServers(inventory.servers(), requestAccount);
            } else {
                applyRestudioServers(servers, requestAccount);
            }
        }));
    }

    private void applyRestudioServers(List<ServerModels.ClientServerView> servers, String account) {
        if (!restudioInstances.equals(servers == null ? List.of() : servers) || !restudioInstancesAccount.equals(account)) restudioChange++;
        restudioInstances.clear();
        restudioInstances.addAll(servers == null ? List.of() : servers);
        restudioServerViews.clear();
        if (servers != null) servers.forEach(server -> restudioServerViews.put(serverId(server), server));
        restudioInstancesAccount = account;
        remotelyClient.cacheReStudioServerViews(restudioServerViews);
        refreshReStudioTabs();
    }

    private void onHostTabContextMenu(TabsManager.Tab tab) {
        if (tab != null && tab.getData() instanceof ServerScreenHost.HostView) openRemoteHostPopup(tab);
    }

    private void addRemoteHostConnectionRows(TabsManager.Tab tab, ServerScreenHost.HostView host) {
        remoteHostPopup.removeRow(ROW_REMOTE_HOST_ROUTE);
        remoteHostPopup.removeRow(ROW_REMOTE_HOST_STORAGE);
        remoteHostPopup.removeRow(ROW_REMOTE_HOST_CONNECTION_SETUP);
        remoteHostPopup.removeRow(ROW_REMOTE_HOST_LAST_REQUEST);
        if (host == null || !serverHost().controllerSshHostSetup()) return;
        remoteHostPopup.addRow(new PopupWidget.PopupRow.Builder("Connection Route").id(ROW_REMOTE_HOST_ROUTE)
                .description(serverHost().sshConnectionRoute(host)).build());
        var storage = serverHost().sshServerStorageApproval(host);
        if (storage != null) {
            remoteHostPopup.addRow(ROW_REMOTE_HOST_STORAGE, "", new MountableButtonWidget.Builder("Allow Server Creation")
                    .description("Use ~/remotely/instances On This Host").onClick(() -> {
                        closeRemoteHostPopup();
                        storage.get().whenComplete((ignored, failure) -> remotelyClient.getHost().execute(() -> {
                            if (!isCurrentTab(tab) || failure instanceof Async.Cancellation) return;
                            if (failure != null) {
                                Notification.error("Server Storage Could Not Be Approved", NotificationDetails.describe(failure), failure);
                                return;
                            }
                            loadServersForTab(tab);
                        }));
                    }).build());
        }
        DirectControllerLink.Diagnostics diagnostics = serverHost().directHostDiagnostics(host);
        if (diagnostics == null) return;
        var setup = diagnostics.setup();
        String account = setup.cloudAdmission() == null ? "" : " · Account " + connectionTime(setup.cloudAdmission());
        remoteHostPopup.addRow(new PopupWidget.PopupRow.Builder("Connection Setup").id(ROW_REMOTE_HOST_CONNECTION_SETUP)
                .description(connectionTime(setup.total()) + account + " · Socket " + connectionTime(setup.socketConnect())
                        + " · Controller " + connectionTime(setup.controllerAdmission())).build());
        var request = diagnostics.lastRequest();
        if (request != null) {
            String detail = request.controllerQueue() == null ? " · Controller Timing Unavailable" :
                    " · Queue " + connectionTime(request.controllerQueue()) + " · Controller " + connectionTime(request.controllerExecution())
                            + " · Transport And Reply " + connectionTime(request.replyTransport());
            remoteHostPopup.addRow(new PopupWidget.PopupRow.Builder("Last Request").id(ROW_REMOTE_HOST_LAST_REQUEST)
                    .description(connectionTime(request.total()) + detail).build());
        }
    }

    private static String connectionTime(Duration duration) {
        long millis = duration.toMillis();
        return millis == 0 ? "<1 ms" : millis + " ms";
    }

    public void openRemoteHostEditor() {
        if (remoteHostPopup == null) {
            remoteHostEditorRequested = true;
            return;
        }
        remoteHostEditorRequested = false;
        if (serverHost().controllerSshHostSetup() && remoteHostType == RemoteHostType.SSH && remoteHostEditTab == null
                && (!remoteHostNameInput.getText().isBlank() || !remoteHostIpInput.getText().isBlank())) {
            openRemoteHostPopup(null);
            return;
        }
        resetRemoteHostFields();
        showRemoteHostTypes();
    }

    private Accent getDesktopIconAccent(ServerModels.ClientServerView info, boolean isCreate) {
        return switch (serverHost().serverIconAccent(info, isCreate)) {
            case NICE -> ThemeManager.getAccent("nice");
            case CALM -> ThemeManager.getAccent("calm");
            case DANGER -> ThemeManager.getAccent("danger");
            default -> ThemeManager.getDefaultAccent();
        };
    }

    private void onDesktopIconClick(DesktopIconWidget<ServerModels.ClientServerView> widget, int button) {
        if (button == 0) {
            if (widget.getItem() == null) {
                if ("RECOLLAB_MARKER".equals(tabs().getActiveTab().getData())) {
                    if (remotelyClient.collaboration() != null) remotelyClient.collaboration().openShared(this, remotelyClient);
                    return;
                }
                boolean isPteroTab = tabs().getActiveTab().getData() instanceof ServerScreenHost.HostView host && host.panel();
                if (isPteroTab) {
                    new Notification("Server Creation Managed By Panel", "Create Servers In Your Panel", Notification.Type.WARN);
                    return;
                }
                if ("RESTUDIO_MARKER".equals(tabs().getActiveTab().getData()) && !authenticated()) {
                    new Notification.Builder()
                        .message("Not Authenticated")
                        .description("Log In To Create ReStudio Servers")
                        .type(Notification.Type.ERROR)
                        .action("Log In", this::openReStudioLogin)
                        .build();
                    return;
                }
                playSound(Sound.CREATE);
                showCreateChoice(widget);
            } else {
                openServerScreen(widget.getItem());
            }
        } else if (button == 1) {
            if (widget.getItem() != null) {
                List<ServerModels.ClientServerView> selectedInstances = selectedServerInstances(widget);
                if (selectedInstances.size() > 1) {
                    showSelectedServersMenu(widget, selectedInstances);
                    return;
                }
                showServerContextMenu(widget, widget.getItem());
            }
        }
    }

    private void showServerContextMenu(DesktopIconWidget<ServerModels.ClientServerView> widget, ServerModels.ClientServerView server) {
        ServerScreenHost host = serverHost();
        TabsManager.Tab requestedTab = tabs().getActiveTab();
        if (!reactiveRefreshEnabled || requestedTab == null || ScreenManager.getInstance().getCurrentScreen() != this) {
            return;
        }
        ++contextMenuRequestGeneration;
        if (!isCurrentContextWidget(requestedTab, widget, server)) return;
        activeContainer.clearSelection();
        if (activeContainer.getWidgets().contains(widget)) activeContainer.addSelectedWidget(widget);
        boolean running = isServerActive(server);
        ServerScreenHost.ServerIdentity identity = host.identity(server);
        boolean isPanel = host.isPanel(server);
        boolean isReStudio = "RESTUDIO".equalsIgnoreCase(identity.backendType()) || host.serverOrderKey(server).startsWith("RESTUDIO_");
        ServerScreenHost.HostView remoteHost = isReStudio ? null : host.resolveRemoteHost(server, activeHostView());
        ServerScreenHost.NetworkView network = networkForServer(server);
        boolean canDuplicate = canServerManagerAction(server, ServerScreenHost.Action.DUPLICATE_SERVER, "server.duplicate");
        boolean canDelete = canServerManagerAction(server, ServerScreenHost.Action.DELETE_SERVER, "server.delete");
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(this)
                .addHeaderButton(running ? "stop.png" : "start.png", () -> setServerPower(server, !running), running ? "Stop Server" : "Start Server",
                        running ? ThemeManager.getAccent("danger") : ThemeManager.getAccent("nice"));
        if (!identity.local() && !isPanel && host.serverActionAvailability(server, ServerScreenHost.Action.DEVELOPMENT).available()) {
            builder.addHeaderButton("merge.png", () -> host.openDevelopment(this, server), "Development");
        }
        if (CollaborationComposition.isGuest(server) || host.serverActionAvailability(server, ServerScreenHost.Action.SERVER_CONFIGURATION).available()) {
            builder.addHeaderButton("edit.png", () -> openServerTool(server, ServerScreenHost.Action.SERVER_CONFIGURATION), "Edit Server's Settings");
        }
        builder.addHeaderButton("explorer.png", () -> openServerTool(server, ServerScreenHost.Action.FILE_EXPLORER), "Open Server's Files");
        if (remoteHost == null || !remoteHost.panel() && !isPanel) {
            builder.addHeaderButton("map.png", () -> openWorldScreen(server), "View World Map");
        }
        builder.addHeaderButton("ReSync.png", () -> openServerTool(server, ServerScreenHost.Action.RESYNC_STUDIO), "ReSync");
        if (network != null) {
            addManagedNetworkActions(builder, network);
        } else if (remotelyClient.getNetworkManager() != null && isVelocityProxy(server)) {
            builder.addIconItem("Import Network", "merge.png", () -> scanNetworkForAdoption(server), "Scan Velocity Without Changes");
        } else if (remotelyClient.getNetworkManager() != null && isLegacyProxy(server)) {
            builder.addIconItem("Migrate To Velocity", "merge.png", () -> scanLegacyMigration(server), "Review Existing Routes Before Migration");
        }
        if (canDuplicate) {
            builder.addHeaderButton("copy.png", () -> {
                if (ensureServerManagerAction(server, ServerScreenHost.Action.DUPLICATE_SERVER, "server.duplicate")) {
                    host.duplicateServer(this, server);
                }
            }, "Duplicate Server");
        }
        if (canDelete) {
            builder.addHeaderButton("delete.png", () -> {
                if (ensureServerManagerAction(server, ServerScreenHost.Action.DELETE_SERVER, "server.delete")) {
                    showDeleteServerPopup(server);
                }
            }, "Show Deletion Options", ThemeManager.getAccent("danger"));
        }
        builder.addIconItem("Customize Icon", "shades.png", () -> host.openIconCustomizer(this, server, remoteHost, this::loadServersForCurrentTab), "Change The Server Icon");
        showDesktopContextMenu(widget.getX() + widget.getWidth() + 4, widget.getY() + 24, builder);
    }

    private ServerScreenHost.NetworkView networkForServer(ServerModels.ClientServerView server) {
        String id = serverId(server);
        return networkViews.stream().filter(network -> network.members().contains(id)).findFirst().orElse(null);
    }

    private boolean isCurrentContextWidget(TabsManager.Tab tab, DesktopIconWidget<ServerModels.ClientServerView> widget,
                                           ServerModels.ClientServerView server) {
        Container container = tab.getContainer();
        if (tab != tabs().getActiveTab() || container == null || container != activeContainer
                || !widget.isVisible() || widget.getItem() != server) return false;
        List<AnimatedWidget> widgets = container.getWidgets();
        return widgets.contains(widget) || groupWidgets(widgets.stream())
                .anyMatch(group -> group.isVisible() && group.isExpanded() && group.getMembers().contains(widget));
    }

    private ServerModels.ClientServerView knownServerView(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        for (ServerModels.ClientServerView server : currentServerViews) {
            if (id.equals(serverId(server))) {
                return server;
            }
        }
        for (List<ServerModels.ClientServerView> servers : pendingServerViews.values()) {
            for (ServerModels.ClientServerView server : servers) {
                if (id.equals(serverId(server))) {
                    return server;
                }
            }
        }
        for (ServerModels.ClientServerView server : restudioServerViews.values()) {
            if (id.equals(serverId(server))) {
                return server;
            }
        }
        return null;
    }

    private boolean isRestudioServer(ServerModels.ClientServerView server) {
        ServerScreenHost.ServerIdentity identity = serverHost().identity(server);
        return "RESTUDIO".equalsIgnoreCase(identity.backendType()) || serverHost().serverOrderKey(server).startsWith("RESTUDIO_");
    }

    private boolean canUseAsNetworkBackend(ServerModels.ClientServerView server) {
        if (server == null || isVelocityInstance(server) || isLegacyProxy(server)) {
            return false;
        }
        ServerScreenHost.ServerIdentity identity = serverHost().identity(server);
        return !identity.installing() && serverHost().networkMemberAvailability(server).available()
                && networkForServer(server) == null;
    }

    private boolean canUseAsNetworkProxy(ServerModels.ClientServerView server) {
        if (!isVelocityProxy(server)) {
            return false;
        }
        ServerScreenHost.ServerIdentity identity = serverHost().identity(server);
        return !identity.installing() && serverHost().networkMemberAvailability(server).available()
                && networkForServer(server) == null;
    }

    private ServerModels.ClientServerView networkProxy(ServerScreenHost.NetworkView network) {
        if (network == null || network.proxyId().isBlank()) {
            return null;
        }
        ServerModels.ClientServerView proxy = knownServerView(network.proxyId());
        return isVelocityProxy(proxy) ? proxy : null;
    }

    private boolean canAttachNetworkBackend(ServerScreenHost.NetworkView network, ServerModels.ClientServerView server) {
        if (network == null || server == null || network.members().isEmpty() || networkOperationInFlight
                || pendingNetworkMembershipInstances.contains(serverId(server)) || network.members().contains(serverId(server))) {
            return false;
        }
        ServerModels.ClientServerView proxy = networkProxy(network);
        if (proxy == null || !isVelocityProxy(proxy)) {
            return false;
        }
        ServerScreenHost.ServerIdentity proxyIdentity = serverHost().identity(proxy);
        return !proxyIdentity.installing() && !serverHost().isPanel(proxy) && !isRestudioServer(proxy)
                && canUseAsNetworkBackend(server);
    }

    private boolean canStandaloneMutation(ServerModels.ClientServerView server) {
        ServerScreenHost.ServerIdentity identity = serverHost().identity(server);
        return identity.local() && !identity.installing() && !serverHost().isPanel(server)
                && !"RESTUDIO".equalsIgnoreCase(identity.backendType()) && networkForServer(server) == null;
    }

    private boolean canServerManagerAction(ServerModels.ClientServerView server, ServerScreenHost.Action action, String capability) {
        if (!reactorOnlyServerManager()) {
            return serverHost().serverActionAvailability(server, action).available();
        }
        if (server == null || !serverHost().authenticated() || !serverHost().supports(action)) {
            return false;
        }
        ServerUiCapabilityProvider.Availability availability = serverHost().capabilities(server).availability(server, capability);
        return availability.available() || "Server Capabilities Are Loading".equals(availability.reason());
    }

    private boolean ensureServerManagerAction(ServerModels.ClientServerView server, ServerScreenHost.Action action, String capability) {
        if (canServerManagerAction(server, action, capability)) {
            return true;
        }
        if (!reactorOnlyServerManager()) {
            new Notification("Action Unavailable", serverHost().serverActionAvailability(server, action).reason(), Notification.Type.WARN);
            return false;
        }
        ServerUiCapabilityProvider.Availability availability = server == null
                ? ServerUiCapabilityProvider.Availability.missing("No Server Is Selected")
                : serverHost().capabilities(server).availability(server, capability);
        String reason = availability.reason();
        if (reason.isBlank() || "Server Capabilities Are Loading".equals(reason)) {
            reason = action == ServerScreenHost.Action.DUPLICATE_SERVER
                    ? "Server Duplication Is Unavailable" : "Server Deletion Is Unavailable";
        }
        new Notification("Action Unavailable", reason, Notification.Type.WARN);
        return false;
    }

    private void addManagedNetworkActions(ContextMenuWidget.Builder builder, ServerScreenHost.NetworkView network) {
        ServerScreenHost.NetworkJobView latestJob = serverHost().latestNetworkJob(network);
        boolean canResume = latestJob != null && latestJob.canResume();
        boolean canRollback = latestJob != null && latestJob.canRollback() && latestJob.interruptedOrFailed();
        builder.addSubmenu(network.name(), "network.png", page -> {
            for (NetworkOverviewScreen.Section section : NetworkOverviewScreen.Section.values()) {
                page.addIconItem(section.label(), section.icon(), () -> openNetworkSection(network, section), network.name());
            }
            if (canResume || canRollback) page.addSeparator();
            if (canResume) {
                page.addIconItem("Resume Network", "reload.png", () -> resumeNetworkJob(network), "Resume Network", ThemeManager.getAccent("calm"));
            }
            if (canRollback) {
                page.addIconItem("Rollback Network", "history.png", () -> rollbackNetworkJob(network), "Rollback Network", ThemeManager.getAccent("danger"));
            }
        }, "Manage Network");
    }

    private List<ServerModels.ClientServerView> selectedServerInstances(DesktopIconWidget<ServerModels.ClientServerView> clickedWidget) {
        if (!activeContainer.getSelectedWidgets().contains(clickedWidget)) {
            return List.of(clickedWidget.getItem());
        }
        return serverWidgets(activeContainer.getSelectedWidgets().stream()).toList();
    }

    private List<ServerModels.ClientServerView> currentSelectedServerInstances() {
        if (activeContainer == null) {
            return List.of();
        }
        return serverWidgets(activeContainer.getSelectedWidgets().stream()).toList();
    }

    private void openNetworkCreationFromSelection(List<ServerModels.ClientServerView> selected) {
        Object target = tabs().getActiveTab() == null ? null : tabs().getActiveTab().getData();
        ServerScreenHost.ActionAvailability availability = serverHost().managerAction(ServerScreenHost.Action.NETWORK_CREATE, target);
        if (!availability.available()) {
            new Notification("Network Creation Unavailable", availability.reason(), Notification.Type.WARN);
            return;
        }
        List<ServerModels.ClientServerView> proxies = selected.stream().filter(this::isVelocityInstance).toList();
        if (proxies.size() > 1 || selected.stream().anyMatch(server -> isVelocityInstance(server) ? !canUseAsNetworkProxy(server) : !canUseAsNetworkBackend(server))) {
            new Notification("Invalid Selection", "Choose Standalone Backends And At Most One Velocity Proxy", Notification.Type.ERROR);
            return;
        }
        serverHost().application().setScreen(new NetworkCreationScreen(this, serverHost(), selected, NetworkCreationContext.from(serverHost(), target)));
    }

    private void openNetworkSection(ServerScreenHost.NetworkView network, NetworkOverviewScreen.Section section) {
        if (networkAccountChanged() || networkViews.stream().noneMatch(view -> view.id().equals(network.id()))) {
            new Notification("Network Unavailable", Notification.Type.ERROR);
            return;
        }
        serverHost().openNetworkSettings(this, network.id(), section);
    }

    void showNetworkSettings(String networkId) {
        serverHost().openNetworkSettings(this, networkId);
    }

    private void attachNetworkServerAutomatically(ServerScreenHost.NetworkView network, ServerModels.ClientServerView instance) {
        if (!canAttachNetworkBackend(network, instance)) {
            new Notification("Invalid Network Member", "Only Standalone Local Backends Can Join This Velocity Network", Notification.Type.WARN);
            loadServersForAllTabs();
            return;
        }
        if (networkOperationInFlight) {
            loadServersForAllTabs();
            return;
        }
        boolean reSyncEnabled = serverHost().networkReSyncEnabled(network) && serverHost().networkMemberSupportsReSync(instance);
        if (!reSyncEnabled) {
            runAutomaticNetworkAttach(network, instance, false);
            return;
        }
        PopupWidget[] popup = new PopupWidget[1];
        PopupWidget.Builder builder = new PopupWidget.Builder("Set Up ReSync").width(400);
        builder.addRow(new PopupWidget.PopupRow.Builder("Enable Live Server Features").id("resync").description("Use Existing ReSync Or Install It On " + serverName(instance) + " For Player Controls, Shared Features, Events, And Live Status.").build());
        builder.addTitleAction("Continue Without ReSync", () -> {
            popup[0].hide();
            runAutomaticNetworkAttach(network, instance, false);
        }, PopupWidget.TitleActionRole.SECONDARY);
        builder.addTitleAction("Enable ReSync", () -> {
            popup[0].hide();
            runAutomaticNetworkAttach(network, instance, true);
        }, PopupWidget.TitleActionRole.PRIMARY);
        popup[0] = builder.build();
        popup[0].setX((width - popup[0].getWidth()) / 2);
        popup[0].setY((height - popup[0].getHeight()) / 2);
        addDrawableChild(popup[0]);
        popup[0].show();
    }

    private void reloadNetworkMembers(ServerScreenHost.NetworkView network) {
        if (accountNetworkViews.stream().anyMatch(view -> view.id().equals(network.id()))) refreshNetworks();
        loadServersForAllTabs();
    }

    private void runAutomaticNetworkAttach(ServerScreenHost.NetworkView network, ServerModels.ClientServerView instance, boolean installReSync) {
        if (!canAttachNetworkBackend(network, instance)) {
            new Notification("Invalid Network Member", "Only Standalone Local Backends Can Join This Velocity Network", Notification.Type.WARN);
            loadServersForAllTabs();
            return;
        }
        networkOperationInFlight = true;
        pendingNetworkMembershipInstances.add(serverId(instance));
        Notification notification = new Notification.Builder().message(installReSync ? "Setting Up ReSync" : "Adding Server").description(installReSync ? "Preparing Live Server Features" : "Allocating Port And Updating Velocity").type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        long generation = callbackGeneration;
        serverHost().networkServerAction(network.id(), serverId(instance), installReSync ? "attach-resync" : "attach", installReSync).whenComplete((ignored, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            networkOperationInFlight = false;
            pendingNetworkMembershipInstances.remove(serverId(instance));
            if (throwable != null) {
                notification.update().message("Add Server Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            } else {
                notification.update().message("Server Added").description(serverName(instance) + " Is Ready").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            }
            reloadNetworkMembers(network);
        }));
    }

    private void applyNetworkConfiguration(ServerScreenHost.NetworkView network) {
        if (networkOperationInFlight) {
            return;
        }
        networkOperationInFlight = true;
        Notification notification = new Notification.Builder().message("Syncing Network").description("Applying Ports, Routes, And Forwarding").type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        long generation = callbackGeneration;
        serverHost().networkAction(network, "reconcile").whenComplete((ignored, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            networkOperationInFlight = false;
            if (throwable != null) {
                notification.update().message("Network Sync Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            } else {
                notification.update().message("Network Synced").description("Ports And Routes Are Current").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
                loadServersForAllTabs();
            }
        }));
    }

    private void dissolveNetwork(ServerScreenHost.NetworkView network) {
        if (networkOperationInFlight) {
            return;
        }
        networkOperationInFlight = true;
        Notification notification = new Notification.Builder().message("Dissolving Network").description("Restoring Standalone Settings").type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        long generation = callbackGeneration;
        ServerScreenHost host = serverHost();
        ServerScreenHost.AccountIdentity account = host.accountIdentity();
        var api = remotelyClient.getApiClient();
        host.networkAction(network, "dissolve").whenComplete((ignored, throwable) -> ScreenManager.getInstance().execute(() -> {
            ServerScreenHost.AccountIdentity current = host.accountIdentity();
            boolean owned = host == serverHost() && remotelyClient.getApiClient() == api && account.authenticated() == current.authenticated()
                    && (!account.authenticated() || compatibleAccountHydration(account, current));
            if (owned && (throwable == null || throwable instanceof NetworkDissolvePending)) invalidateNetwork(network.id());
            if (generation == callbackGeneration) networkOperationInFlight = false;
            if (!isCurrentCallback(generation)) {
                return;
            }
            if (!owned) {
                notification.update().message("Account Changed").description("Refresh Your Servers To Check The Network").type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (throwable instanceof NetworkDissolvePending pending) {
                notification.update().message("Network Removed").description(pending.getMessage()).cause(pending).type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
            } else if (throwable != null) {
                String message = throwable instanceof HostedNetworkClient.OperationFailure ? "Dissolve Failed" : "Dissolve Not Confirmed";
                notification.update().message(message).description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                refreshNetworks();
                return;
            } else {
                notification.update().message("Network Dissolved").description("Servers Restored As Standalone").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            }
            loadServersForAllTabs();
            refreshNetworks();
        }));
    }

    private void saveNetworkName(ServerScreenHost.NetworkView network, String requestedName) {
        String name = requestedName == null ? "" : requestedName.trim();
        if (name.isBlank()) {
            new Notification("Name Required", Notification.Type.ERROR);
            return;
        }
        long generation = callbackGeneration;
        serverHost().networkAction(network, "rename:" + name).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            if (failure != null) Notification.error("Network Update Failed", rootMessage(failure), failure);
            else { new Notification("Network Updated", name, Notification.Type.SUCCESS); reloadNetworkMembers(network); }
        }));
    }

    private void runNetworkLifecycle(ServerScreenHost.NetworkView network, String operation) {
        Notification notification = new Notification.Builder().message(operation).description(network.name()).type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        long generation = callbackGeneration;
        serverHost().networkAction(network, operation.toLowerCase(Locale.ROOT)).whenComplete((ignored, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            if (throwable != null) {
                notification.update().message("Network Needs Attention").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            } else {
                notification.update().message("Network Ready").description("Network Operation Complete").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            }
            loadServersForAllTabs();
        }));
    }

    private void scanNetworkForAdoption(ServerModels.ClientServerView proxy) {
        scanNetwork(proxy, false);
    }

    private void scanLegacyMigration(ServerModels.ClientServerView proxy) {
        scanNetwork(proxy, true);
    }

    private void scanNetwork(ServerModels.ClientServerView proxy, boolean migrate) {
        if (networkOperationInFlight || !ensureServerManagerAction(proxy, ServerScreenHost.Action.NETWORK_IMPORT, "network.import")) return;
        networkOperationInFlight = true;
        Notification notification = new Notification.Builder().message("Scanning Network").description(serverName(proxy))
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        long generation = callbackGeneration;
        Async<NetworkAdoptionReport> request;
        try {
            request = serverHost().scanNetwork(proxy, migrate);
        } catch (RuntimeException error) {
            request = Async.failed(error);
        }
        request.whenComplete((report, failure) -> ScreenManager.getInstance().execute(() -> {
            if (failure != null) {
                notification.update().message("Network Scan Failed").description(rootMessage(failure)).cause(failure).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            } else {
                notification.update().message("Network Scanned").description("Review Routes And Findings Before Importing").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            }
            if (!isCurrentCallback(generation)) return;
            networkOperationInFlight = false;
            if (failure != null) return;
            try {
                serverHost().openNetworkImport(this, proxy, report, migrate);
            } catch (RuntimeException error) {
                Notification.error("Network Import Unavailable", rootMessage(error), error);
            }
        }));
    }

    private boolean isVelocityProxy(ServerModels.ClientServerView instance) {
        return isVelocityInstance(instance);
    }

    private boolean isLegacyProxy(ServerModels.ClientServerView instance) {
        return instance != null && ("WATERFALL".equalsIgnoreCase(instance.loader) || "BUNGEECORD".equalsIgnoreCase(instance.loader));
    }

    private void resumeNetworkJob(ServerScreenHost.NetworkView network) {
        long generation = callbackGeneration;
        serverHost().networkAction(network, "resume").whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (isCurrentCallback(generation) && failure == null) loadServersForAllTabs();
        }));
    }

    private void rollbackNetworkJob(ServerScreenHost.NetworkView network) {
        long generation = callbackGeneration;
        serverHost().networkAction(network, "rollback").whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (isCurrentCallback(generation) && failure == null) loadServersForAllTabs();
        }));
    }

    private void detachNetworkServer(ServerScreenHost.NetworkView network, ServerModels.ClientServerView instance) {
        if (!canDetachNetworkBackend(network, instance)) {
            loadServersForAllTabs();
            return;
        }
        if (networkOperationInFlight) {
            loadServersForAllTabs();
            return;
        }
        networkOperationInFlight = true;
        pendingNetworkMembershipInstances.add(serverId(instance));
        Notification notification = new Notification.Builder().message("Detaching Server").description(serverName(instance)).type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        long generation = callbackGeneration;
        serverHost().networkServerAction(network.id(), serverId(instance), "detach", false).whenComplete((ignored, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            networkOperationInFlight = false;
            pendingNetworkMembershipInstances.remove(serverId(instance));
            if (throwable != null) {
                notification.update().message("Detach Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            } else {
                notification.update().message("Server Detached").description(serverName(instance) + " Is Standalone").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            }
            reloadNetworkMembers(network);
        }));
    }

    private boolean canDetachNetworkBackend(ServerScreenHost.NetworkView network, ServerModels.ClientServerView instance) {
        if (network == null || instance == null || network.proxyId().isBlank() || network.proxyId().equals(serverId(instance))) {
            return false;
        }
        if (hasMultipleNetworkBackends(network)) {
            return true;
        }
        new Notification("Backend Required", "Dissolve Network To Remove Its Last Backend", Notification.Type.WARN);
        return false;
    }

    private boolean hasMultipleNetworkBackends(ServerScreenHost.NetworkView network) {
        return network != null && !network.proxyId().isBlank()
                && network.members().stream().filter(member -> !network.proxyId().equals(member)).count() > 1;
    }

    private boolean canDeleteInstance(ServerModels.ClientServerView instance) {
        return instance != null && !instance.isInstalling;
    }

    private void attachNetworkServer(ServerScreenHost.NetworkView network, ServerModels.ClientServerView instance) {
        attachNetworkServerAutomatically(network, instance);
    }

    private void attachNetworkGroup(ServerScreenHost.NetworkView network, List<ServerModels.ClientServerView> members) {
        Set<String> existingMembers = new HashSet<>(network.members());
        List<ServerModels.ClientServerView> candidates = members.stream()
                .filter(instance -> !existingMembers.contains(serverId(instance)))
                .filter(instance -> canAttachNetworkBackend(network, instance))
                .toList();
        if (candidates.isEmpty() || networkOperationInFlight) {
            return;
        }
        long reSyncCandidates = serverHost().networkReSyncEnabled(network) ? candidates.stream().filter(serverHost()::networkMemberSupportsReSync).count() : 0;
        if (reSyncCandidates > 0) {
            PopupWidget[] popup = new PopupWidget[1];
            PopupWidget.Builder builder = new PopupWidget.Builder("Set Up ReSync").width(400);
            builder.addRow(new PopupWidget.PopupRow.Builder("Enable Live Server Features").id("resync")
                    .description("Use Existing ReSync Or Install It On " + reSyncCandidates + (reSyncCandidates == 1 ? " Server" : " Servers")
                            + " For Player Controls, Shared Features, Events, And Live Status.").build());
            builder.addTitleAction("Continue Without ReSync", () -> {
                popup[0].hide();
                runNetworkGroupAttach(network, candidates, false);
            }, PopupWidget.TitleActionRole.SECONDARY);
            builder.addTitleAction("Enable ReSync", () -> {
                popup[0].hide();
                runNetworkGroupAttach(network, candidates, true);
            }, PopupWidget.TitleActionRole.PRIMARY);
            popup[0] = builder.build();
            popup[0].setX((width - popup[0].getWidth()) / 2);
            popup[0].setY((height - popup[0].getHeight()) / 2);
            addDrawableChild(popup[0]);
            popup[0].show();
            return;
        }
        runNetworkGroupAttach(network, candidates, false);
    }

    private void runNetworkGroupAttach(ServerScreenHost.NetworkView network, List<ServerModels.ClientServerView> members, boolean installReSync) {
        List<ServerModels.ClientServerView> joinedMembers = members.stream().filter(instance -> canAttachNetworkBackend(network, instance)).toList();
        if (joinedMembers.isEmpty() || networkOperationInFlight) {
            return;
        }
        networkOperationInFlight = true;
        String groupContext = activeServerGroupContext();
        List<DesktopGroup> groups = new ArrayList<>(instanceGroups);
        joinedMembers.stream().map(ServerManagerScreen::serverId).forEach(pendingNetworkMembershipInstances::add);
        Notification notification = new Notification.Builder().message(installReSync ? "Setting Up ReSync" : "Adding Group").description(joinedMembers.size() + " Servers").type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        Async<Void> operations = NetworkGroupAttachmentTransaction.execute(joinedMembers,
                instance -> serverHost().networkServerAction(network.id(), serverId(instance), "attach", installReSync && serverHost().networkMemberSupportsReSync(instance))
                        .thenApply(ignored -> true),
                instance -> serverHost().networkServerAction(network.id(), serverId(instance), "detach", false));
        long generation = callbackGeneration;
        operations.whenComplete((unused, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            networkOperationInFlight = false;
            joinedMembers.stream().map(ServerManagerScreen::serverId).forEach(pendingNetworkMembershipInstances::remove);
            if (throwable != null) {
                notification.update().message("Add Group Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            } else {
                groups.removeIf(group -> group.members().stream().anyMatch(member -> joinedMembers.stream().anyMatch(instance -> serverId(instance).equals(member))));
                saveConfiguredGroups(groupContext, groups);
                if (groupContext.equals(activeServerGroupContext())) {
                    instanceGroups = groups;
                }
                notification.update().message("Group Added").description(joinedMembers.size() + " Servers Joined " + network.name()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            }
            reloadNetworkMembers(network);
        }));
    }


    private void configureNetworkDrop(DesktopLayout layout) {
        layout.setTopMargin(8);
        layout.setGroupSpacing(0, null);
        layout.setOnDrop(this::handleServerGroupDrop);
        layout.setDropTargetFilter(this::canGroupServerDrop);
        layout.setOnDropAt(null);
    }

    private boolean canGroupServerDrop(AnimatedWidget dragged, AnimatedWidget target) {
        if (dragged instanceof SetupGroup || target instanceof SetupGroup) return false;
        boolean draggable = dragged instanceof DesktopIconWidget<?> icon && icon.getItem() instanceof ServerModels.ClientServerView
                || dragged instanceof DesktopGroupWidget<?> group && !group.getGroup().id().startsWith("network:");
        boolean targetable = target instanceof DesktopIconWidget<?> icon && icon.getItem() instanceof ServerModels.ClientServerView
                || target instanceof DesktopGroupWidget<?>;
        if (!draggable || !targetable) {
            return false;
        }
        if (!(target instanceof DesktopGroupWidget<?> targetGroup) || !targetGroup.getGroup().id().startsWith("network:")) {
            return true;
        }
        String networkId = targetGroup.getGroup().id().substring("network:".length());
        ServerScreenHost.NetworkView network = networkViews.stream().filter(value -> value.id().equals(networkId)).findFirst().orElse(null);
        if (network == null || networkOperationInFlight) {
            return false;
        }
        if (dragged instanceof DesktopIconWidget<?> icon && icon.getItem() instanceof ServerModels.ClientServerView server) {
            return canAttachNetworkBackend(network, server);
        }
        if (dragged instanceof DesktopGroupWidget<?> group) {
            return groupServers(group).allMatch(server -> canAttachNetworkBackend(network, server));
        }
        return false;
    }

    private void handleServerGroupDrop(AnimatedWidget dragged, AnimatedWidget target) {
        if (dragged instanceof DesktopGroupWidget<?> draggedGroup) {
            List<ServerModels.ClientServerView> draggedMembers = groupServers(draggedGroup).collect(Collectors.toCollection(ArrayList::new));
            if (target instanceof DesktopGroupWidget<?> targetGroup && targetGroup.getGroup().id().startsWith("network:")) {
                networkViews.stream().filter(network -> ("network:" + network.id()).equals(targetGroup.getGroup().id())).findFirst().ifPresent(network -> attachNetworkGroup(network, draggedMembers));
                return;
            }
            if (target instanceof DesktopGroupWidget<?> targetGroup) {
                groupServers(targetGroup).forEach(draggedMembers::add);
                instanceGroups.removeIf(group -> group.id().equals(draggedGroup.getGroup().id()) || group.id().equals(targetGroup.getGroup().id()));
                instanceGroups.add(new DesktopGroup(targetGroup.getGroup().id(), targetGroup.getGroup().name(), draggedMembers.stream().map(ServerManagerScreen::serverId).distinct().toList()));
                saveConfiguredGroups(activeServerGroupContext(), instanceGroups);
                loadServersForCurrentTab();
                return;
            }
            if (target instanceof DesktopIconWidget<?> targetIcon && targetIcon.getItem() instanceof ServerModels.ClientServerView targetInstance) {
                draggedMembers.add(targetInstance);
                replaceServerGroup(draggedGroup.getGroup().id(), draggedMembers);
            }
            return;
        }
        if (!(dragged instanceof DesktopIconWidget<?> draggedIcon) || !(draggedIcon.getItem() instanceof ServerModels.ClientServerView draggedInstance)) {
            return;
        }
        if (target instanceof DesktopGroupWidget<?> groupWidget && groupWidget.getGroup().id().startsWith("network:")) {
            networkViews.stream().filter(network -> ("network:" + network.id()).equals(groupWidget.getGroup().id())).findFirst().ifPresent(network -> attachNetworkServer(network, draggedInstance));
            return;
        }
        if (target instanceof DesktopIconWidget<?> targetIcon && targetIcon.getItem() instanceof ServerModels.ClientServerView targetInstance) {
            createServerGroup(List.of(draggedInstance, targetInstance));
            return;
        }
        if (target instanceof DesktopGroupWidget<?> groupWidget) {
            List<ServerModels.ClientServerView> members = groupServers(groupWidget).collect(Collectors.toCollection(ArrayList::new));
            members.add(draggedInstance);
            replaceServerGroup(groupWidget.getGroup().id(), members);
        }
    }

    private void replaceServerGroup(String groupId, List<ServerModels.ClientServerView> members) {
        instanceGroups.replaceAll(group -> group.id().equals(groupId) ? new DesktopGroup(group.id(), group.name(), members.stream().map(ServerManagerScreen::serverId).distinct().toList()) : group);
        saveConfiguredGroups(activeServerGroupContext(), instanceGroups);
        loadServersForCurrentTab();
    }


    private void showSelectedServersMenu(DesktopIconWidget<ServerModels.ClientServerView> anchor, List<ServerModels.ClientServerView> selected) {
        List<ServerModels.ClientServerView> targets = List.copyOf(selected);
        long generation = callbackGeneration;
        TabsManager.Tab tab = tabs().getActiveTab();
        ServerScreenHost host = serverHost();
        String account = accountKey(host.accountIdentity());
        Consumer<Runnable> run = action -> {
            if (isCurrentCallback(generation) && tab == tabs().getActiveTab() && host == serverHost()
                    && account.equals(accountKey(host.accountIdentity()))) action.run();
        };
        String selection = targets.size() + " Servers";
        var power = targets.stream().collect(Collectors.partitioningBy(this::isServerActive));
        var stopped = power.get(false);
        var running = power.get(true);
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(this);
        if (!stopped.isEmpty()) {
            builder.addIconItem("Start (" + stopped.size() + ")", "start.png", () -> run.accept(() -> stopped.stream()
                    .filter(instance -> !isServerActive(instance)).forEach(instance -> setServerPower(instance, true))),
                    "Start Stopped Servers", ThemeManager.getAccent("nice"));
        }
        if (!running.isEmpty()) {
            builder.addIconItem("Stop (" + running.size() + ")", "stop.png", () -> run.accept(() -> running.stream()
                    .filter(this::isServerActive).forEach(instance -> setServerPower(instance, false))),
                    "Stop Running Servers", ThemeManager.getAccent("danger"));
        }
        builder.addSeparator().addIconItem("Group " + selection, "folder.png", () -> run.accept(() -> createServerGroup(targets)), "Keep These Servers Together");
        if (targets.stream().allMatch(this::canDuplicateServer)) {
            builder.addIconItem("Duplicate " + selection, "copy.png", () -> run.accept(() -> targets.forEach(this::duplicateInstance)), "Create A Copy Of Each Server");
        }
        builder.addSeparator();
        Runnable review = () -> run.accept(() -> showDeleteServersPopup(targets));
        if (targets.stream().allMatch(server -> canServerManagerAction(server, ServerScreenHost.Action.DELETE_SERVER, "server.delete"))) {
            builder.addIconItem("Hide Or Delete " + selection, "delete.png", review, "Review Hiding And Deletion Options", ThemeManager.getAccent("danger"));
        } else {
            builder.addIconItem("Hide " + selection, "hide.png", review, "Hide These Servers Without Deleting Files");
        }
        showDesktopContextMenu(anchor.getX() + anchor.getWidth() + 4, anchor.getY() + 24, builder);
    }

    private boolean isServerActive(ServerModels.ClientServerView instance) {
        if (instance == null) {
            return false;
        }
        return switch (serverHost().state(instance)) {
            case RUNNING, STARTING, STOPPING -> true;
            default -> false;
        };
    }

    private boolean canDuplicateServer(ServerModels.ClientServerView instance) {
        return canServerManagerAction(instance, ServerScreenHost.Action.DUPLICATE_SERVER, "server.duplicate");
    }

    private String normalizeNetworkRoute(String value) {
        String route = value == null ? "server" : value.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
        return route.isBlank() ? "server" : route;
    }

    private void setServerPower(ServerModels.ClientServerView instance, boolean start) {
        long generation = callbackGeneration;
        startSources().requestLifecycle(instance, start ? LifecycleButtonWidget.Operation.START : LifecycleButtonWidget.Operation.STOP,
                this, () -> isCurrentCallback(generation));
    }

    private void duplicateInstance(ServerModels.ClientServerView instance) {
        if (!ensureServerManagerAction(instance, ServerScreenHost.Action.DUPLICATE_SERVER, "server.duplicate")) {
            return;
        }
        long generation = callbackGeneration;
        serverHost().serverAction(instance, "duplicate").whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            new Notification.Builder().message(failure == null ? "Server Duplicated" : "Duplication Failed").description(failure == null ? "Server Is Ready" : rootMessage(failure)).cause(failure)
                    .type(failure == null ? Notification.Type.SUCCESS : Notification.Type.ERROR).build();
            if (failure == null) loadServersForCurrentTab();
        }));
    }

    private void customizeIcon(ServerModels.ClientServerView instance, ServerScreenHost.HostView remoteHost) {
        serverHost().openIconCustomizer(this, instance, remoteHost, this::loadServersForCurrentTab);
    }


    private void openFileExplorer() {
        serverHost().openGlobalFileExplorer(this);
    }

    private StartSources startSources() {
        searchSources = remotelyClient.getComposition().startSources(remotelyClient);
        return searchSources;
    }

    StartSources.Inventory startInventory() {
        Object tab = tabs().getActiveTab() == null ? null : tabs().getActiveTab().getData();
        return new StartSources.Inventory(startInventoryAuthority, startInventoryApi, hostTabKey(tab), tab instanceof ServerScreenHost.HostView host ? host : null, currentServerViews);
    }

    @Override
    protected void refreshStartEntries() {
        setStartTerminalProvider(StartCommandTerminal::new);
        setStartCategories(EnumSet.of(StartEntry.Category.SETTINGS, StartEntry.Category.FILES, StartEntry.Category.ACTIONS,
                StartEntry.Category.SERVERS, StartEntry.Category.RESOURCES, StartEntry.Category.THEMES, StartEntry.Category.LOGS,
                StartEntry.Category.BACKUPS, StartEntry.Category.UPDATES, StartEntry.Category.CALCULATOR));
        bindStartHistory();
        startSources().attach(this);
    }

    void startEntries(List<StartEntry> values) {
        List<StartEntry> entries = new ArrayList<>(values);
        addStartAction(entries, "files", "File Explorer", "Browse Files", ServerScreenHost.Action.FILE_EXPLORER, this::openFileExplorer);
        addStartAction(entries, "terminal", "Terminal", "Open Terminal", ServerScreenHost.Action.GLOBAL_TERMINAL, () -> serverHost().openGlobalTerminal(this));
        addStartAction(entries, "create", "Create Server", "Create, Install Or Import A Server", ServerScreenHost.Action.CREATE_SERVER, this::showCreateChoice);
        addStartAction(entries, "host", "Connect Host", "Connect A Remote Server Host", ServerScreenHost.Action.REMOTE_HOST, () -> serverHost().openRemoteHost(this));
        if (remotelyClient.collaboration() != null) entries.add(new StartEntry("action:pair-server-controller", "Pair RemotelyLink",
                "Use A Code From The Minecraft Server Terminal", StartEntry.Category.ACTIONS, Identifier.icon("ReCollab.png"), this::openPluginPairing,
                List.of("pair", "plugin", "mod", "ReCollab")));
        setStartEntries(entries);
    }

    void startScopes(List<StartMenuWidget.Scope> values, String selected, Consumer<String> listener) { setStartScopes(values, selected, listener); }
    void startStatus(String value) { setStartStatus(value); }
    void startLoading(boolean value) { setStartSearching(value); }
    void startProviders(List<String> values) { setStartResourceProviders(values); }
    void startRefresh(StartEntry.Category category, Runnable action) { setStartSearchRefresh(category, action); }
    void startResourceRefresh(Runnable action) { setStartResourceRefresh(action); }

    private void addStartAction(List<StartEntry> entries, String id, String title, String detail, ServerScreenHost.Action action, Runnable run) {
        String icon = switch (id) {
            case "files" -> "explorer.png";
            case "terminal" -> "terminal.png";
            case "create" -> "server.png";
            case "host" -> "reverse.png";
            default -> "change.png";
        };
        if (serverHost().supports(action)) entries.add(new StartEntry("action:" + id, title, detail, StartEntry.Category.ACTIONS,
                Identifier.icon(icon), run, List.of(title, detail)));
    }

    private void bindStartHistory() {
        String account = accountKey(serverHost().accountIdentity());
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        if (account.equals(startHistoryAccount) && config == startHistoryConfig) return;
        startHistoryAccount = account;
        startHistoryConfig = config;
        String key = "remotely.start.history." + Base64.getUrlEncoder().withoutPadding().encodeToString(account.getBytes(StandardCharsets.UTF_8));
        setStartHistory(startStore(config, account, key));
        setStartHome(startStore(config, account, key.replace(".history.", ".home.")),
                List.of("settings:global", "action:terminal", "action:files", "action:create", "start:resources", "desktop:layout"));
    }

    private StartHistory.Store startStore(RemotelyConfigStore config, String account, String key) {
        return new StartHistory.Store() {
            public String load() { return config == null ? "" : config.get(key, ""); }
            public void changed(String encoded) {
                if (config == null || config != remotelyClient.getComposition().configManager()
                        || !account.equals(accountKey(serverHost().accountIdentity()))) return;
                config.set(key, encoded);
                config.save();
            }
        };
    }

    public void openWorldScreen(ServerModels.ClientServerView instance) {
        openServerTool(instance, ServerScreenHost.Action.WORLD);
    }

    private void openServerTool(ServerModels.ClientServerView server, ServerScreenHost.Action action) {
        ServerScreenHost host = serverHost();
        if (CollaborationComposition.isGuest(server)) {
            CollaborationComposition collaboration = remotelyClient.collaboration();
            Object target = collaboration == null ? null : collaboration.cursorTarget(server.identifier);
            if (target == null) {
                openServerScreen(server);
                return;
            }
            server = host.serverView(target);
            if (server == null) {
                host.unavailable(action);
                return;
            }
            if (CollaborationComposition.isGuest(server)) {
                var access = host.serverActionAvailability(server, action);
                if (!access.available()) {
                    new Notification("Action Unavailable", access.reason(), Notification.Type.WARN);
                    return;
                }
            }
        }
        switch (action) {
            case SERVER_CONFIGURATION -> host.openServerConfiguration(this, server);
            case FILE_EXPLORER -> host.openFileExplorer(this, server);
            case WORLD -> host.openWorld(this, server);
            case RESYNC_STUDIO -> host.openReSyncStudio(this, server);
            default -> host.unavailable(action);
        }
    }

    private void createPopups() {
        creationChoices = new CreationChoices();
        createRemoteHostPopup();
        ensureReactorPlanSelectionCardsCreated();
    }

    private void showCreateChoice() {
        showCreateChoice(null);
    }

    private void showCreateChoice(AnimatedWidget source) {
        if (tabs().getActiveTab() != null && "RECOLLAB_MARKER".equals(tabs().getActiveTab().getData())) return;
        updateManagerActionControls();
        creationChoices.open(source);
    }

    private final class CreationChoices {
        private final IconButton network = button("Network", "network.png", () -> {
            List<ServerModels.ClientServerView> selected = serverWidgets(activeContainer.getSelectedWidgets().stream()).toList();
            choose(() -> openNetworkCreationFromSelection(selected));
        });
        private final IconButton empty = button("New Server", "create.png", () -> {
            Object target = target();
            choose(() -> {
                if ("RESTUDIO_MARKER".equals(target)) {
                    ResourcePoolScreen.openCreate(ServerManagerScreen.this, remotelyClient);
                } else if (target instanceof ServerScreenHost.HostView host && host.panel()) {
                    new Notification("Server Creation Managed By Panel", "Create Servers In Your Panel", Notification.Type.WARN);
                } else {
                    serverHost().createServer(ServerManagerScreen.this, target instanceof ServerScreenHost.HostView host ? host : null);
                }
            });
        });
        private final IconButton modpacks = button("Browse Modpacks", "download.png", () -> choose(ServerManagerScreen.this::openModpackInstallation));
        private final IconButton sync = button("Sync From Relaunched", "miniRelaunched.png", () -> {
            Object target = target();
            ServerScreenHost.HostView host = target instanceof ServerScreenHost.HostView value ? value : null;
            choose(() -> serverHost().createServerFromRelaunched(ServerManagerScreen.this, host, "RESTUDIO_MARKER".equals(target)));
        });
        private final IconButton importServer = button("Import Server", "explorer.png", () -> {
            boolean hosted = "RESTUDIO_MARKER".equals(target());
            choose(() -> {
                if (hosted) remotelyClient.serverImports().open(ServerManagerScreen.this);
                else openImportFileExplorer();
            });
        });
        private final IconButton server = MorphChoice.submenu("Server", "server.png", page -> page
                .addIconItem(empty.getMessage(), empty, null)
                .addIconItem(modpacks.getMessage(), modpacks, null)
                .addSeparator()
                .addIconItem(sync.getMessage(), sync, null)
                .addIconItem(importServer.getMessage(), importServer, null));
        private final ContextMenuWidget menu;

        private CreationChoices() {
            server.setOnClick(() -> update(target()));
            menu = new ContextMenuWidget.Builder(ServerManagerScreen.this)
                    .addIconItem(server.getMessage(), server, null)
                    .addIconItem(network.getMessage(), network, null)
                    .build();
            menu.setOpenSound(false);
        }

        private void open(AnimatedWidget source) {
            showContextMenu(source, server, menu);
        }

        private void choose(Runnable action) {
            menu.hide();
            action.run();
        }

        private void update(Object target) {
            boolean panel = target instanceof ServerScreenHost.HostView host && host.panel();
            server.setActive(!panel);
            server.setHint(panel ? "Create Servers In Your Panel" : "Create, Install Or Import A Server");
            applyManagerAction(network, ServerScreenHost.Action.NETWORK_CREATE, target, "Create A Proxy And Managed Servers");
            applyManagerAction(empty, ServerScreenHost.Action.CREATE_SERVER, target, "Create And Customize An Empty Server");
            applyManagerAction(modpacks, ServerScreenHost.Action.MODPACK_SERVER, target, "Install A Modpack As A Server");
            applyManagerAction(sync, ServerScreenHost.Action.RELAUNCHED_SYNC_SERVER, target, "Build A Server From A Relaunched Instance");
            applyManagerAction(importServer, ServerScreenHost.Action.IMPORT_SERVER, target, "Import An Existing Server");
        }

        private Object target() {
            TabsManager.Tab tab = tabs().getActiveTab();
            return tab == null ? null : tab.getData();
        }

        private IconButton button(String label, String image, Runnable action) {
            return new MorphChoice(label, image, action);
        }
    }

    private void openPluginPairing() {
        CollaborationComposition collaboration = remotelyClient.collaboration();
        if (collaboration != null) collaboration.openPluginPairing(this, () -> selectHostTab("recollab"));
        else new Notification("Pairing Unavailable", "ReCollab Is Unavailable", Notification.Type.WARN);
    }

    private void updateManagerActionControls() {
        Object target = tabs().getActiveTab() == null ? null : tabs().getActiveTab().getData();
        if (creationChoices != null) creationChoices.update(target);
        if (tabs().getPlusButton() != null) {
            applyManagerAction(tabs().getPlusButton(), ServerScreenHost.Action.REMOTE_HOST, target, "Add Remote Host");
        }
    }

    private void applyManagerAction(AnimatedWidget control, ServerScreenHost.Action action, Object target, String availableHint) {
        if (control == null) {
            return;
        }
        ServerScreenHost.ActionAvailability availability = serverHost().managerAction(action, target);
        boolean blockedByTab = "RECOLLAB_MARKER".equals(target) && action != ServerScreenHost.Action.REMOTE_HOST;
        boolean available = availability.available() && !blockedByTab;
        control.setActive(available);
        control.setHint(available ? availableHint : blockedByTab ? "Create Servers From Local Or Reactors" : availability.reason());
    }

    private void runManagerAction(ServerScreenHost.Action action, Runnable operation) {
        Object target = tabs().getActiveTab() == null ? null : tabs().getActiveTab().getData();
        ServerScreenHost.ActionAvailability availability = serverHost().managerAction(action, target);
        if (!availability.available()) {
            new Notification("Action Unavailable", availability.reason(), Notification.Type.WARN);
            return;
        }
        operation.run();
    }

    private record ServerDeletion(ServerModels.ClientServerView server, String id, String name, String backend, String path, boolean hosted) {}
    private record ServerDeletionKey(String id, String backend, String path) {}

    private void showDeleteServerPopup(ServerModels.ClientServerView server) {
        if (!ensureServerManagerAction(server, ServerScreenHost.Action.DELETE_SERVER, "server.delete")) return;
        showDeleteServersPopup(List.of(server));
    }

    private void showDeleteServersPopup(List<ServerModels.ClientServerView> servers) {
        ServerScreenHost host = serverHost();
        Map<ServerDeletionKey, ServerDeletion> unique = new LinkedHashMap<>();
        for (ServerModels.ClientServerView server : servers) {
            ServerScreenHost.ServerIdentity identity = host.identity(server);
            ServerDeletion target = new ServerDeletion(server, serverId(server), serverName(server), identity.backendType(), identity.path(), isRestudioServer(server));
            unique.putIfAbsent(new ServerDeletionKey(target.id(), target.backend(), target.path()), target);
        }
        List<ServerDeletion> selected = List.copyOf(unique.values());
        if (selected.isEmpty()) return;
        var api = remotelyClient.getApiClient();
        String account = accountKey(host.accountIdentity());
        long generation = callbackGeneration;
        List<AnimatedWidget> entries = new ArrayList<>();
        Map<ServerDeletion, TextInputWidget> confirmations = new LinkedHashMap<>();
        boolean canDelete = selected.stream().allMatch(target -> canServerManagerAction(target.server(), ServerScreenHost.Action.DELETE_SERVER, "server.delete"));
        for (ServerDeletion target : selected) {
            Object iconTarget = iconTarget(target.server());
            Identifier iconId = iconTarget != null ? iconManager.getQuickIconId(iconTarget) : null;
            IconButton entry = new IconButton.Builder().label(target.name()).identifier(iconId != null ? iconId : serverIcon).iconSize(24).size(0, 30).build();
            entry.setActive(false);
            if (iconTarget != null) iconManager.loadIconIdAsync(iconTarget, entry::setIcon);
            entries.add(entry);
            String path = host.identity(target.server()).path();
            if (path != null && !path.isBlank()) entries.add(DeletionPopup.entry(path, "folder.png"));
            if (canDelete && target.hosted()) {
                TextInputWidget confirmation = new TextInputWidget.Builder().placeholder(target.name()).size(300, 20).build();
                entries.add(DeletionPopup.entry("Enter The Server Name To Confirm", "edit.png"));
                entries.add(confirmation);
                confirmations.put(target, confirmation);
            }
        }
        if (canDelete && !confirmations.isEmpty()) {
            entries.add(DeletionPopup.entry("All Server Files And Worlds Will Be Deleted", "explorer.png"));
        }
        List<DeletionPopup.Action> actions = new ArrayList<>();
        BooleanSupplier sameOwner = () -> host == serverHost() && api == remotelyClient.getApiClient() && account.equals(accountKey(host.accountIdentity()));
        BooleanSupplier current = () -> isCurrentCallback(generation) && sameOwner.getAsBoolean();
        Consumer<PopupWidget> permanent = popup -> {
            if (!current.getAsBoolean()) return;
            for (Map.Entry<ServerDeletion, TextInputWidget> confirmation : confirmations.entrySet()) {
                if (!confirmation.getKey().name().equals(confirmation.getValue().getText())) {
                    new Notification("Name Does Not Match", "Enter The Name Of " + confirmation.getKey().name() + " Exactly To Delete It", Notification.Type.WARN);
                    return;
                }
            }
            popup.hide();
            deleteServers(selected, true, sameOwner);
        };
        if (canDelete) {
            if (confirmations.isEmpty() && host.serverManagerMode() != ServerScreenHost.ServerManagerMode.REACTOR_ONLY) {
                actions.add(DeletionPopup.Action.trash(popup -> {
                    if (!current.getAsBoolean()) return;
                    popup.hide();
                    deleteServers(selected, false, sameOwner);
                }));
            }
            actions.add(DeletionPopup.Action.permanent(permanent));
        }
        actions.add(DeletionPopup.Action.hide(popup -> {
            if (!current.getAsBoolean() || !validateServerTargets(selected, false)) return;
            popup.hide();
            for (ServerDeletion target : selected) hideServer(target.server());
        }));
        DeletionPopup.show(this, entries, actions.toArray(DeletionPopup.Action[]::new));
    }

    private boolean validateServerTargets(List<ServerDeletion> selected, boolean deleting) {
        for (ServerDeletion target : selected) {
            ServerModels.ClientServerView known = knownServerView(target.id());
            ServerScreenHost.ServerIdentity identity = serverHost().identity(target.server());
            ServerScreenHost.ServerIdentity knownIdentity = known == null ? identity : serverHost().identity(known);
            if (!target.id().equals(serverId(target.server())) || !target.name().equals(serverName(target.server()))
                    || !target.backend().equals(identity.backendType()) || !target.path().equals(identity.path())
                    || target.hosted() != isRestudioServer(target.server())
                    || known != null && (!target.name().equals(serverName(known)) || !target.backend().equals(knownIdentity.backendType())
                            || !target.path().equals(knownIdentity.path()))) {
                new Notification("Server Changed", target.name() + "\nReopen Deletion Options To Review This Server", Notification.Type.WARN);
                return false;
            }
            if (deleting && !ensureServerManagerAction(target.server(), ServerScreenHost.Action.DELETE_SERVER, "server.delete")) return false;
        }
        return true;
    }

    private void deleteServers(List<ServerDeletion> selected, boolean permanent, BooleanSupplier sameOwner) {
        Iterator<ServerDeletion> pending = selected.iterator();
        Async<?>[] lanes = new Async<?>[Math.min(4, selected.size())];
        for (int index = 0; index < lanes.length; index++) {
            Async<Void> done = Async.pending();
            lanes[index] = done;
            deleteServerLane(pending, permanent, sameOwner, done);
        }
        Async.allOf(lanes).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!sameOwner.getAsBoolean() || !isActiveScreen()) return;
            if (selected.stream().anyMatch(ServerDeletion::hosted)) fetchReStudioServers();
            loadServersForAllTabs();
        }));
    }

    private void deleteServerLane(Iterator<ServerDeletion> pending, boolean permanent, BooleanSupplier sameOwner, Async<Void> done) {
        while (sameOwner.getAsBoolean() && pending.hasNext()) {
            ServerDeletion target = pending.next();
            try {
                if (!validateServerTargets(List.of(target), true)) continue;
                deleteServer(target.server(), permanent).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() ->
                        deleteServerLane(pending, permanent, sameOwner, done)));
                return;
            } catch (RuntimeException failure) {
                Notification.error(permanent ? "Delete Failed" : "Move To Trash Failed", target.name() + "\n" + rootMessage(failure), failure);
            }
        }
        done.complete(null);
    }

    private void hideServer(ServerModels.ClientServerView server) {
        playSound(Sound.CLICK);
        long generation = callbackGeneration;
        ServerScreenHost host = serverHost();
        String account = accountKey(host.accountIdentity());
        Async.supply(() -> host.serverAction(server, "hide")).thenCompose(operation -> operation).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation) || host != serverHost() || !account.equals(accountKey(host.accountIdentity()))) {
                return;
            }
            new Notification.Builder().message(failure == null ? "Server Hidden" : "Hide Failed").description(failure == null ? serverName(server) : rootMessage(failure)).cause(failure)
                    .type(failure == null ? Notification.Type.SUCCESS : Notification.Type.ERROR).build();
            loadServersForAllTabs();
        }));
    }

    private String serverVersionAndSoftware(ServerModels.ClientServerView server) {
        String version = server.version == null || server.version.isBlank() ? "Unknown Version" : server.version;
        String software = server.loader == null || server.loader.isBlank() ? "Unknown Software" : server.loader;
        return version + "  •  " + software;
    }

    private String serverContextMetadata(ServerModels.ClientServerView server) {
        String backendType = serverHost().identity(server).backendType();
        String backend = backendType == null || backendType.isBlank() ? "Local" : switch (backendType.toUpperCase(Locale.ROOT)) {
            case "RESTUDIO" -> "Reactor";
            case "PTERO" -> "Pterodactyl";
            case "CALAGOPUS" -> "Calagopus";
            case "CRAFTY" -> "Crafty Controller";
            case "SSH", "SSH_CONTROLLER", "DIRECT_CONTROLLER" -> "SSH";
            default -> "Local";
        };
        String stateValue = serverHost().state(server).name();
        String state = stateValue.isBlank() ? "Unknown" : stateValue.charAt(0) + stateValue.substring(1).toLowerCase(Locale.ROOT);
        return backend + "  •  " + state;
    }

    private Async<Void> deleteServer(ServerModels.ClientServerView server, boolean permanent) {
        if (!ensureServerManagerAction(server, ServerScreenHost.Action.DELETE_SERVER, "server.delete")) {
            return Async.failed(new IllegalStateException("Server Deletion Is Unavailable"));
        }
        ServerScreenHost host = serverHost();
        var api = remotelyClient.getApiClient();
        String account = accountKey(host.accountIdentity());
        String deletion = account + ":" + serverId(server);
        if (deletingServers.contains(deletion)) {
            new Notification("Server Deletion Is Already In Progress", serverName(server), Notification.Type.INFO);
            return Async.failed(new IllegalStateException("Server Deletion Is Already In Progress"));
        }
        Runnable closeDeletedTabs = host.captureDeletedServerTabs(server);
        Async<Void> result = Async.pending();
        playSound(Sound.DELETE);
        Notification notification = new Notification.Builder()
                .message(permanent ? "Deleting Server" : "Moving Server To Trash")
                .description(serverName(server))
                .type(Notification.Type.INFO)
                .loading(true)
                .autoSlideOut(false)
                .build();
        deletingServers.add(deletion);
        Async.supply(() -> host.serverAction(server, permanent ? "delete" : "trash")).thenCompose(operation -> operation).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            deletingServers.remove(deletion);
            if (host != serverHost() || api != remotelyClient.getApiClient() || !account.equals(accountKey(host.accountIdentity()))) {
                notification.update().loading(false).autoSlideOut(true).commit();
                result.fail(new IllegalStateException("Server Account Changed"));
                return;
            }
            if (failure != null) {
                notification.update().message(permanent ? "Delete Failed" : "Move To Trash Failed").description(serverName(server) + "\n" + rootMessage(failure))
                        .cause(failure).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                result.fail(failure);
                return;
            }
            try {
                notification.update().message(permanent ? "Server Deleted" : "Moved To Trash").description(serverName(server)).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
                if (isRestudioServer(server)) {
                    restudioFetchGeneration++;
                    restudioFetchInFlight = false;
                    restudioFetchAccount = "";
                    restudioInstances.removeIf(value -> serverId(server).equals(serverId(value)));
                    restudioServerViews.values().removeIf(value -> serverId(server).equals(serverId(value)));
                    remotelyClient.cacheReStudioServerViews(restudioServerViews);
                }
                closeDeletedTabs.run();
            } finally {
                result.complete(null);
            }
        }));
        return result;
    }

    private void openReactorPlanSelection() {
        ensureReactorPlanSelectionCardsCreated();
        hideReactorPlanSelection();
        selectedReactorPlanName = null;
        reactorPlans.clear();

        List<ServerModels.Plan> fallbackPlans = List.of(
                createFallbackPlan("Relay", 4096, 200, 700),
                createFallbackPlan("Refine", 6144, 300, 1100),
                createFallbackPlan("Revenge", 8192, 400, 1400)
        );

        long generation = callbackGeneration;
        serverHost().reactorPlans().whenComplete((plans, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            List<ServerModels.Plan> source = failure != null || plans == null || plans.isEmpty() ? fallbackPlans : plans.stream().map(ServerManagerScreen::toPlan).toList();
            source.stream()
                    .filter(Objects::nonNull)
                    .filter(plan -> !"custom".equalsIgnoreCase(plan.name))
                    .sorted(Comparator.comparingLong(plan -> plan.priceCents))
                    .limit(3)
                    .forEach(reactorPlans::add);

            if (reactorPlans.isEmpty()) {
                reactorPlans.addAll(fallbackPlans);
            }

            rebuildReactorPlanSelectionCards();
            showReactorPlanSelection();
        }));
    }

    private static ServerModels.Plan toPlan(ServerScreenHost.PlanView view) {
        ServerModels.Plan plan = new ServerModels.Plan();
        plan.id = view.id();
        plan.name = view.name();
        plan.memoryMb = view.memoryMb();
        plan.diskMb = view.diskMb();
        plan.cpuPercent = view.cpuPercent();
        plan.priceCents = view.priceCents();
        return plan;
    }

    private void rebuildReactorPlanSelectionCards() {
        ensureReactorPlanSelectionCardsCreated();
        if (reactorPlanCards.isEmpty()) {
            return;
        }

        List<ServerModels.Plan> items = reactorPlans.isEmpty() ? List.of(
                createFallbackPlan("Relay", 4096, 200, 700),
                createFallbackPlan("Refine", 6144, 300, 1100),
                createFallbackPlan("Revenge", 8192, 400, 1400)
        ) : reactorPlans;

        for (int i = 0; i < reactorPlanCards.size(); i++) {
            ReactorPlanWidget card = reactorPlanCards.get(i);
            if (i >= items.size()) {
                card.setVisible(false);
                card.setActive(false);
                continue;
            }
            ServerModels.Plan plan = items.get(i);
            card.setVisible(true);
            card.setActive(true);
            card.setContent(
                    plan.name == null || plan.name.isBlank() ? "Reactor Plan" : plan.name,
                    formatPlanFriendlyDescription(plan),
                    formatPlanSpecs(plan),
                    formatPlanPrice(plan.priceCents)
            );
            if (selectedReactorPlanName != null && selectedReactorPlanName.equalsIgnoreCase(plan.name)) {
                card.accentType = ThemeManager.getAccent("nice");
            } else {
                card.accentType = ThemeManager.getDefaultAccent();
            }
        }
        positionReactorPlanSelectionCards();
    }

    private void onReactorPlanSelected(ServerModels.Plan plan) {
        if (plan == null || plan.name == null || plan.name.isBlank()) {
            return;
        }
        selectedReactorPlanName = plan.name;
        for (int i = 0; i < reactorPlanCards.size(); i++) {
            ReactorPlanWidget card = reactorPlanCards.get(i);
            ServerModels.Plan candidate = i < reactorPlans.size() ? reactorPlans.get(i) : null;
            if (candidate != null && candidate.name != null && candidate.name.equalsIgnoreCase(selectedReactorPlanName)) {
                card.accentType = ThemeManager.getAccent("nice");
                continue;
            }
            card.accentType = ThemeManager.getDefaultAccent();
        }
        openReactorConfigWithPlan();
    }

    private void openReactorConfigWithPlan() {
        if (selectedReactorPlanName == null || selectedReactorPlanName.isBlank()) {
            new Notification("Server Plan Required", Notification.Type.WARN);
            return;
        }
        hideReactorPlanSelection();
        client.setScreen(new ServerConfigurationScreen(this, null, null, remotelyClient, true, selectedReactorPlanName));
    }

    private void hideReactorPlanSelection() {
        reactorPlanSelectionVisible = false;
        for (ReactorPlanWidget card : reactorPlanCards) {
            card.setVisible(false);
            card.setActive(false);
        }
        loadServersForCurrentTab();
    }

    private void showReactorPlanSelection() {
        if (reactorPlanCards.isEmpty()) {
            return;
        }
        reactorPlanSelectionVisible = true;
        positionReactorPlanSelectionCards();
        for (int i = 0; i < reactorPlanCards.size(); i++) {
            ReactorPlanWidget card = reactorPlanCards.get(i);
            boolean hasPlan = i < reactorPlans.size();
            card.setVisible(hasPlan);
            card.setActive(hasPlan);
        }
        updateNoServersOverlayVisibility(false);
    }

    private void positionReactorPlanSelectionCards() {
        if (!reactorPlanSelectionVisible || reactorPlanCards.isEmpty()) {
            return;
        }
        int targetCardWidth = resolveReactorPlanCardWidth();
        int targetCardHeight = resolveReactorPlanCardHeight(targetCardWidth);
        for (ReactorPlanWidget card : reactorPlanCards) {
            card.setWidth(targetCardWidth);
            card.setHeight(targetCardHeight);
        }

        ReactorPlanWidget center = reactorPlanCards.get(1);
        int centerCardWidth = center.getWidth();
        int centerCardHeight = center.getHeight();
        int centerX = (width - centerCardWidth) / 2;
        int maxBottom = Math.max(80, height - 42);
        int centerY = Math.max(22, (maxBottom - centerCardHeight) / 2);
        center.setPosition(centerX, centerY);

        ReactorPlanWidget left = reactorPlanCards.getFirst();
        left.setPosition(Math.max(REACTOR_PLAN_CARD_SIDE_MARGIN, centerX - left.getWidth() - REACTOR_PLAN_CARD_GAP), centerY);

        ReactorPlanWidget right = reactorPlanCards.get(2);
        right.setPosition(Math.min(width - right.getWidth() - REACTOR_PLAN_CARD_SIDE_MARGIN, centerX + centerCardWidth + REACTOR_PLAN_CARD_GAP), centerY);
    }

    private int resolveReactorPlanCardWidth() {
        int available = width - (REACTOR_PLAN_CARD_SIDE_MARGIN * 2) - (REACTOR_PLAN_CARD_GAP * 2);
        int byLayout = available / 3;
        int lowerBound = Math.max(184, Math.round(width * 0.16f));
        int upperBound = Math.max(212, Math.round(width * 0.24f));
        return Math.clamp(byLayout, lowerBound, upperBound);
    }

    private int resolveReactorPlanCardHeight(int cardWidth) {
        if (!reactorPlanCards.isEmpty()) {
            return reactorPlanCards.getFirst().getPreferredHeight();
        }
        return Math.max(1, Math.round(cardWidth * 0.45f));
    }

    private ServerModels.Plan createFallbackPlan(String name, int memoryMb, int cpuPercent, long priceCents) {
        ServerModels.Plan plan = new ServerModels.Plan();
        plan.name = name;
        plan.memoryMb = memoryMb;
        plan.diskMb = 102400;
        plan.cpuPercent = cpuPercent;
        plan.databases = 5;
        plan.backups = 5;
        plan.allocations = 5;
        plan.priceCents = priceCents;
        return plan;
    }

    private String formatPlanSpecs(ServerModels.Plan plan) {
        return formatStorage(plan.memoryMb) + " RAM • " + formatStorage(plan.diskMb) + " Disk • " + formatCpuThreads(plan.cpuPercent) + " Threads";
    }

    private String formatPlanFriendlyDescription(ServerModels.Plan plan) {
        return switch (plan.name) {
            case "Relay" -> "Perfect For 10-15 Players";
            case "Refine" -> "Realistic For Anything";
            case "Revenge" -> "As Fast As It Can Be";
            default -> "";
        };
    }

    private String formatStorage(int valueMb) {
        if (valueMb <= 0) {
            return "0 MB";
        }
        if (valueMb >= 1024) {
            double gb = valueMb / 1024.0;
            long rounded = Math.round(gb);
            if (Math.abs(gb - rounded) < 0.05) {
                return rounded + " GB";
            }
            return String.format(Locale.US, "%.1f GB", gb);
        }
        return valueMb + " MB";
    }

    private String formatCpuThreads(int cpuPercent) {
        int percent = Math.max(0, cpuPercent);
        int threads = Math.max(1, (int) Math.round(percent / 100.0));
        return String.valueOf(threads);
    }

    private String formatPlanPrice(long priceCents) {
        if (priceCents <= 0) {
            return "$0.00/mo";
        }
        return String.format(Locale.US, "$%.2f/mo", priceCents / 100.0);
    }

    private void createRemoteHostPopup() {
        boolean browserSsh = serverHost().controllerSshHostSetup();
        PopupWidget.Builder types = new PopupWidget.Builder("Choose Host Type").width(300).setResizable(false);
        for (RemoteHostType type : RemoteHostType.values()) {
            boolean available = !browserSsh || !type.panel;
            MountableButtonWidget choice = new MountableButtonWidget.Builder(type.label)
                    .description(available ? type.description : "Connect This Panel In Desktop Remotely")
                    .onClick(() -> {
                        if (remoteHostType != type) {
                            resetRemoteHostFields();
                            remoteHostType = type;
                        }
                        remoteHostTypePopup.hide();
                        openRemoteHostPopup(null);
                    })
                    .build();
            choice.setActive(available);
            types.addRow("", choice);
        }
        types.addRow("", new MountableButtonWidget.Builder("RemotelyLink")
                .description("Use A Pairing Code From The Minecraft Server Terminal")
                .onClick(() -> {
                    remoteHostTypePopup.hide();
                    openPluginPairing();
                }).build());
        remoteHostTypePopup = types.build();
        remoteHostTypePopup.hide();
        addDrawableChild(remoteHostTypePopup);

        PopupWidget.Builder builder = new PopupWidget.Builder("Connect Remote Host").onClose(this::closeRemoteHostPopup)
                .width(340).setResizable(false).setAntiOutOfBound(true).setBoundOffset(header().headerSize)
                .addTitleAction(browserSsh ? "Connect" : "Test & Add", this::onConfirmRemoteHost,
                        serverHost().browserSshHostSetup() ? "Install And Pair Over Approved Public SSH" : "Connect Over SSH", PopupWidget.TitleActionRole.PRIMARY);
        if (serverHost().browserSshHostSetup()) {
            controllerPairing = new PopupWidget.Builder("Pair Existing Controller").width(400).setResizable(false)
                    .addRow(new PopupWidget.PopupRow.Builder("Edit The Saved SSH Host In Desktop Remotely").build())
                    .addRow(new PopupWidget.PopupRow.Builder("Choose Pair With Remotely Web").build())
                    .addRow(new PopupWidget.PopupRow.Builder("Use The Same Account And Environment In Both Apps").build())
                    .addTitleAction("Refresh Hosts", () -> loadBrowserHostTabs(true), PopupWidget.TitleActionRole.PRIMARY)
                    .build();
            controllerPairing.hide();
            addDrawableChild(controllerPairing);
            builder.addTitleAction("Pair Existing Controller", this::openControllerPairing,
                    "Connect To An Installed Controller Over LAN Or Tailscale", PopupWidget.TitleActionRole.SECONDARY);
        }
        builder.addTitleAction("Back", this::showRemoteHostTypes, PopupWidget.TitleActionRole.SECONDARY);

        remoteHostNameInput = new TextInputWidget.Builder().size(18, 18).build();
        builder.addRow("Host Name", remoteHostNameInput);
        remoteHostUserInput = new TextInputWidget.Builder().size(18, 18).text("root").build();
        builder.addRow(ROW_REMOTE_HOST_USER, "User Name", remoteHostUserInput);
        remoteHostIpInput = new TextInputWidget.Builder().size(18, 18).build();
        builder.addRow(ROW_REMOTE_HOST_IP, "IP Or Domain", remoteHostIpInput);
        remoteHostPortInput = new TextInputWidget.Builder().size(18, 18).text("22").build();
        builder.addRow(ROW_REMOTE_HOST_PORT, "Port", remoteHostPortInput);
        remoteHostAuthModeSwitch = new TabSwitchWidget.Builder().options(List.of("Password", "SSH Key")).currentIndex(0)
                .onChange(this::updateRemoteHostAdvancedVisibility).build();
        builder.addRow(ROW_REMOTE_HOST_AUTH_MODE, "Auth Mode", remoteHostAuthModeSwitch);
        remoteHostPasswordInput = new TextInputWidget.Builder().size(18, 18).password(true).build();
        builder.addRow(ROW_REMOTE_HOST_PASSWORD, "Password", remoteHostPasswordInput);
        remoteHostSftpPasswordInput = new TextInputWidget.Builder().size(18, 18).password(true).build();
        builder.addRow(ROW_REMOTE_HOST_SFTP_PASSWORD, "Panel Password", remoteHostSftpPasswordInput);
        remoteHostKeyPathInput = new TextInputWidget.Builder().size(18, 18).placeholder("Leave Empty For Auto Discovery").build();
        builder.addRow(ROW_REMOTE_HOST_KEY_PATH, "Key Path", remoteHostKeyPathInput);
        remoteHostKeyUpload = new MountableButtonWidget.Builder("Choose SSH Key").onClick(this::selectRemoteHostKey).build();
        builder.addRow(ROW_REMOTE_HOST_KEY_UPLOAD, "Private Key", remoteHostKeyUpload);
        remoteHostKeyPassphraseInput = new TextInputWidget.Builder().size(18, 18).password(true).build();
        builder.addRow(ROW_REMOTE_HOST_PASSPHRASE, "Passphrase", remoteHostKeyPassphraseInput);
        remoteHostHomeInput = new TextInputWidget.Builder().size(18, 18).placeholder("Leave Empty For SSH Default").build();
        builder.addRow(ROW_REMOTE_HOST_HOME, "Home Directory", remoteHostHomeInput);
        if (serverHost().controllerSshHostSetup()) {
            remoteHostApproveRoot = new ToggleWidget.Builder().compactTrack().build();
            builder.addRow(ROW_REMOTE_HOST_CREATION,
                    serverHost().browserSshHostSetup() ? "Allow Creation And Import In ~/remotely/instances" : "Allow Creation In ~/remotely/instances", remoteHostApproveRoot);
        }
        remoteHostRegistryPathInput = new TextInputWidget.Builder().size(18, 18).placeholder("Optional File Path For Multiple Users").build();
        builder.addRow(ROW_REMOTE_HOST_REGISTRY_PATH, "Shared Registry File", remoteHostRegistryPathInput);
        remoteHostUpdate = new MountableButtonWidget.Builder("Update Controller")
                .onClick(() -> setupHostController(remoteHostEditTab, true)).build();
        builder.addRow(ROW_REMOTE_HOST_CONTROLLER_UPDATE, "", remoteHostUpdate);
        builder.addRow(ROW_REMOTE_HOST_WEB_PAIRING, "", new MountableButtonWidget.Builder("Pair With Remotely Web")
                .description("Make This Saved SSH Controller Available In Remotely Web")
                .onClick(this::openWebHostPairing).build());

        remoteHostPopup = builder.build();
        remoteHostPopup.hide();
        addDrawableChild(remoteHostPopup);

        remoteHostNameInput.addOnEnter(w -> remoteHostPopup.setFocusedWidget(isPanelHostSelected() ? remoteHostIpInput : remoteHostUserInput));
        remoteHostUserInput.addOnEnter(w -> remoteHostPopup.setFocusedWidget(remoteHostIpInput));
        remoteHostIpInput.addOnEnter(w -> remoteHostPopup.setFocusedWidget(isPanelHostSelected() ? remoteHostPasswordInput : remoteHostPortInput));
        remoteHostPortInput.addOnEnter(w -> {
            if (remoteHostAuthModeSwitch.getCurrentIndex() != 1) remoteHostPopup.setFocusedWidget(remoteHostPasswordInput);
            else if (!serverHost().controllerSshHostSetup()) remoteHostPopup.setFocusedWidget(remoteHostKeyPathInput);
        });
        remoteHostPasswordInput.addOnEnter(w -> {
            if (remoteHostType == RemoteHostType.CRAFTY || serverHost().controllerSshHostSetup()) onConfirmRemoteHost();
            else remoteHostPopup.setFocusedWidget(isPanelHostSelected() ? remoteHostSftpPasswordInput : remoteHostHomeInput);
        });
        remoteHostSftpPasswordInput.addOnEnter(w -> onConfirmRemoteHost());
        remoteHostKeyPathInput.addOnEnter(w -> remoteHostPopup.setFocusedWidget(remoteHostKeyPassphraseInput));
        remoteHostKeyPassphraseInput.addOnEnter(w -> {
            if (serverHost().controllerSshHostSetup()) onConfirmRemoteHost();
            else remoteHostPopup.setFocusedWidget(remoteHostHomeInput);
        });
        remoteHostHomeInput.addOnEnter(w -> remoteHostPopup.setFocusedWidget(remoteHostRegistryPathInput));
        remoteHostRegistryPathInput.addOnEnter(w -> onConfirmRemoteHost());
    }

    private void showRemoteHostTypes() {
        closeRemoteHostPopup();
        remoteHostTypePopup.centerOnOwner();
        remoteHostTypePopup.show();
    }

    private void openControllerPairing() {
        if (controllerPairing == null) return;
        closeRemoteHostPopup();
        controllerPairing.centerOnOwner().show();
    }

    private void resetRemoteHostFields() {
        remoteHostFormGeneration++;
        remoteHostNameInput.setText("");
        remoteHostUserInput.setText("root");
        remoteHostIpInput.setText("");
        remoteHostPortInput.setText("22");
        remoteHostPasswordInput.setText("");
        remoteHostSftpPasswordInput.setText("");
        remoteHostAuthModeSwitch.setCurrentIndex(0);
        remoteHostKeyPathInput.setText("");
        remoteHostKeyPassphraseInput.setText("");
        remoteHostRegistryPathInput.setText("");
        remoteHostHomeInput.setText("");
        if (remoteHostApproveRoot != null) remoteHostApproveRoot.setValue(false);
        clearRemoteHostKey();
    }

    private void selectRemoteHostKey() {
        long generation = remoteHostFormGeneration;
        serverHost().selectSshHostKey().whenComplete((key, failure) -> ScreenManager.getInstance().execute(() -> {
            if (generation != remoteHostFormGeneration || !isActiveScreen()) {
                if (key != null) Arrays.fill(key, (byte) 0);
                return;
            }
            if (failure != null) {
                Notification.error("SSH Key Could Not Be Read", rootMessage(failure), failure);
                return;
            }
            if (key == null || key.length == 0) return;
            clearRemoteHostKey();
            remoteHostPrivateKey = key;
            remoteHostKeyUpload.setMessage("SSH Key Selected");
        }));
    }

    private void clearRemoteHostKey() {
        Arrays.fill(remoteHostPrivateKey, (byte) 0);
        remoteHostPrivateKey = new byte[0];
        if (remoteHostKeyUpload != null) remoteHostKeyUpload.setMessage("Choose SSH Key");
    }

    private void connectRemoteHostAsync(ServerScreenHost.HostView hostInfo, Runnable onSuccess) {
        long generation = callbackGeneration;
        serverHost().hostAction(hostInfo, "connect").whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            if (failure == null) {
                if (onSuccess != null) onSuccess.run();
            } else if (!(failure instanceof Async.Cancellation)) {
                Notification.error("Host Connection Failed", rootMessage(failure), failure);
            }
        }));
    }

    private void clearRestudioModels() {
        if (!restudioInstances.isEmpty() || !restudioInstancesAccount.isEmpty()) restudioChange++;
        restudioInstances.clear();
        restudioServerViews.clear();
        restudioInstancesAccount = "";
        restudioInventoryRevision = 0;
        remotelyClient.cacheReStudioServerViews(restudioServerViews);
    }

    private void refreshReStudioTabs() {
        if (!isActiveScreen() || tabsManager == null) {
            return;
        }
        for (TabsManager.Tab tab : tabs().getTabs()) {
            if ("RESTUDIO_MARKER".equals(tab.getData())) {
                loadServersForTab(tab);
            }
        }
    }

    private void testRemoteHostAsync(ServerScreenHost.HostView hostInfo, Notification notification, Runnable onSuccess, Runnable onFailure) {
        long generation = callbackGeneration;
        serverHost().hostAction(hostInfo, "test").whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            if (failure == null) {
                notification.update().description("Connecting... 100%").progress(100, 100).commit();
                notification.update().message("Host Ready").description("Connection ok").type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
                if (onSuccess != null) onSuccess.run();
            } else {
                notification.update().message("Host Connection Failed").description(rootMessage(failure)).cause(failure).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                if (onFailure != null) onFailure.run();
            }
        }));
    }

    private void openRemoteHostPopup(TabsManager.Tab editTab) {
        ServerScreenHost.HostView host = editTab != null && editTab.getData() instanceof ServerScreenHost.HostView value ? value : null;
        if (host != null) {
            RemoteHostType type;
            try {
                type = serverHost().controllerSshHostSetup() && !host.panel() ? RemoteHostType.SSH : RemoteHostType.fromId(host.type());
            } catch (IllegalArgumentException error) {
                Notification.error("Host Type Unavailable", error);
                return;
            }
            closeRemoteHostPopup();
            resetRemoteHostFields();
            remoteHostType = type;
            remoteHostNameInput.setText(host.name());
            remoteHostUserInput.setText(host.user());
            remoteHostIpInput.setText(host.address());
            remoteHostPortInput.setText(String.valueOf(host.port()));
            remoteHostAuthModeSwitch.setCurrentIndex("KEY".equalsIgnoreCase(host.authMode()) ? 1 : 0);
            remoteHostKeyPathInput.setText(host.keyPath());
            remoteHostRegistryPathInput.setText(host.registryPath());
            remoteHostHomeInput.setText(host.homePath());
        }
        remoteHostEditTab = editTab;
        remoteHostTypePopup.hide();
        remoteHostPopup.setTitle((host == null ? "Connect " : "Edit ") + remoteHostType.label + " Host");
        boolean editing = host != null;
        boolean paired = editing && serverHost().browserSshHostSetup();
        remoteHostPopup.clearTitleActions();
        if (!paired) {
            String action = editing ? "Save" : serverHost().controllerSshHostSetup() ? "Connect" : "Test & Add";
            remoteHostPopup.addTitleAction(action, this::onConfirmRemoteHost, PopupWidget.TitleActionRole.PRIMARY);
        }
        if (editing) {
            if (!host.panel()) remoteHostPopup.addTitleAction("Connect Controller", () -> setupHostController(editTab, false), PopupWidget.TitleActionRole.SECONDARY);
            remoteHostPopup.addTitleAction("Delete", () -> confirmRemoteHostRemoval(editTab, host), PopupWidget.TitleActionRole.DESTRUCTIVE);
            var update = serverHost().sshControllerUpdateAvailability(host);
            remoteHostUpdate.setActive(update.available());
            remoteHostUpdate.setDescription(update.available() ? "Install The Current Controller Release On This Host" : update.reason());
        } else {
            if (serverHost().browserSshHostSetup()) remoteHostPopup.addTitleAction("Pair Existing Controller", this::openControllerPairing,
                    "Connect To An Installed Controller Over LAN Or Tailscale", PopupWidget.TitleActionRole.SECONDARY);
            remoteHostPopup.addTitleAction("Back", this::showRemoteHostTypes, PopupWidget.TitleActionRole.SECONDARY);
        }
        addRemoteHostConnectionRows(editTab, host);
        for (PopupWidget.PopupRow row : remoteHostPopup.getRows()) {
            if (ROW_REMOTE_HOST_IP.equals(row.id)) row.setLabel(remoteHostType.panel ? "Panel URL" : "IP Or Domain");
            if (ROW_REMOTE_HOST_PASSWORD.equals(row.id)) row.setLabel(remoteHostType == RemoteHostType.CRAFTY ? "API Token" : remoteHostType.panel ? "API Key" : "Password");
        }
        updateRemoteHostAdvancedVisibility();
        remoteHostPopup.centerOnOwner();
        remoteHostPopup.show();
    }

    private void setupHostController(TabsManager.Tab tab, boolean update) {
        if (tab == null || !(tab.getData() instanceof ServerScreenHost.HostView host) || host.panel()) {
            new Notification("Controller Unavailable", "Choose An SSH Host", Notification.Type.WARN);
            return;
        }
        closeRemoteHostPopup();
        if (!update) {
            if (serverHost().controllerSshHostSetup()) connectRemoteHostAsync(host, () -> loadServersForTab(tab));
            else serverHost().hostAction(host, "setup-controller");
            return;
        }
        var available = serverHost().sshControllerUpdateAvailability(host);
        if (!available.available()) {
            new Notification("Controller Update Unavailable", available.reason(), Notification.Type.WARN);
            return;
        }
        if (!serverHost().controllerSshHostSetup()) {
            serverHost().updateSshController(host, ignored -> { }).whenComplete((ignored, failure) -> {
                if (failure != null) ScreenManager.getInstance().execute(() -> Notification.error("SSH Controller Update Failed", rootMessage(failure), failure));
            });
            return;
        }
        if (isCurrentTab(tab) && tab.getData() == host) updateSshController(tab, host);
    }

    private void updateSshController(TabsManager.Tab tab, ServerScreenHost.HostView host) {
        dismissSshUpdateOffer(tab);
        ControllerUpdateNotice notice = new ControllerUpdateNotice("SSH", host.name(), action -> {
            if (isCurrentTab(tab) && tab.getData() == host) action.run();
        });
        notice.updating("Connecting To The SSH Host");
        serverHost().updateSshController(host, detail -> remotelyClient.getHost().execute(() -> notice.progress(detail, -1)))
                .whenComplete((ignored, failure) -> remotelyClient.getHost().execute(() -> {
                    if (failure instanceof Async.Cancellation) {
                        notice.dismiss();
                        return;
                    }
                    if (failure != null) {
                        notice.paused(rootMessage(failure), failure, () -> setupHostController(tab, true));
                        return;
                    }
                    notice.updated("Connected To The Current Controller Release");
                    if (isCurrentTab(tab) && tab.getData() == host) {
                        invalidateTab(tab);
                        loadServersForTab(tab);
                    }
                }));
    }

    private void openWebHostPairing() {
        if (webHostPairingAttempt != null || remoteHostEditTab == null
                || !(remoteHostEditTab.getData() instanceof ServerScreenHost.HostView host)) return;
        long generation = callbackGeneration;
        long form = remoteHostFormGeneration;
        serverHost().prepareWebHostPairing(host).whenComplete((pairing, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation) || form != remoteHostFormGeneration || webHostPairingAttempt != null) return;
            if (failure != null) {
                new Notification("Web Pairing Unavailable", rootMessage(failure), Notification.Type.WARN);
                return;
            }
            closeWebHostPairing();
            ToggleWidget approveRoot = new ToggleWidget.Builder().compactTrack().build();
            webHostPairingPopup = new PopupWidget.Builder("Pair With Remotely Web").width(430).setResizable(false)
                    .onClose(this::closeWebHostPairing)
                    .addRow(new PopupWidget.PopupRow.Builder("Host · " + host.name()).build())
                    .addRow(new PopupWidget.PopupRow.Builder("SSH Address · " + host.address()).build())
                    .addRow(new PopupWidget.PopupRow.Builder("Account · " + pairing.account()).build())
                    .addRow(new PopupWidget.PopupRow.Builder("Environment · " + pairing.environment()).build())
                    .addRow(new PopupWidget.PopupRow.Builder("Use The Same Account And Environment In Remotely Web").build())
                    .addRow("Allow Creation And Import In ~/remotely/instances", approveRoot)
                    .addTitleAction("Pair Host", () -> {
                        boolean allowCreation = approveRoot.getValue();
                        closeWebHostPairing();
                        if (isCurrentCallback(generation) && form == remoteHostFormGeneration) pairWebHost(host, pairing, allowCreation);
                    }, PopupWidget.TitleActionRole.PRIMARY)
                    .addTitleAction("Cancel", this::closeWebHostPairing, PopupWidget.TitleActionRole.SECONDARY)
                    .build();
            addDrawableChild(webHostPairingPopup);
            webHostPairingPopup.centerOnOwner();
            webHostPairingPopup.show();
        }));
    }

    private void pairWebHost(ServerScreenHost.HostView host, ServerScreenHost.WebHostPairing pairing, boolean approveRoot) {
        if (webHostPairingAttempt != null) return;
        Notification notice = new Notification.Builder().message("Pairing " + host.name() + " With Remotely Web")
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        Async<Void> request = Async.supplyAsync(() -> pairing.approve().apply(approveRoot)).thenCompose(value -> value);
        webHostPairingAttempt = request;
        request.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (webHostPairingAttempt == request) webHostPairingAttempt = null;
            if (failure == null) {
                notice.update().message(host.name() + " Paired With Remotely Web").description("Refresh Hosts In Remotely Web")
                        .type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            } else {
                notice.update().message("Web Pairing Failed").description(rootMessage(failure))
                        .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            }
        }));
    }

    private void closeWebHostPairing() {
        if (webHostPairingPopup == null) return;
        PopupWidget popup = webHostPairingPopup;
        webHostPairingPopup = null;
        popup.hide();
        remove(popup);
    }

    private void onConfirmRemoteHost() {
        if (remoteHostEditTab != null && serverHost().browserSshHostSetup()) return;
        if (remoteHostSetup != null) return;
        TabsManager.Tab editTab = remoteHostEditTab;
        boolean isEditing = editTab != null && editTab.getData() instanceof ServerScreenHost.HostView;
        boolean isPanel = isPanelHostSelected();
        int port;
        try {
            port = isPanel ? 443 : Integer.parseInt(remoteHostPortInput.getText());
        } catch (NumberFormatException exception) {
            Notification.error("Host Port Invalid", "Port Must Be A Valid Number", exception);
            return;
        }
        String type = remoteHostType.id;
        String authMode = isPanel ? "PASSWORD" : (remoteHostAuthModeSwitch.getCurrentIndex() == 1 ? "KEY" : "PASSWORD");
        String address = remoteHostIpInput.getText();
        String name = remoteHostNameInput.getText();
        if (name == null || name.isBlank() || address == null || address.isBlank()) {
            new Notification("Host Details Required", "Host Name And Address Are Required", Notification.Type.ERROR);
            return;
        }
        String id = isEditing && editTab.getData() instanceof ServerScreenHost.HostView host ? host.id() : "";
        boolean browserSsh = serverHost().controllerSshHostSetup();
        boolean useKey = "KEY".equals(authMode);
        if (browserSsh) {
            String missing = null;
            if (port < 1 || port > 65535) missing = "Enter An SSH Port From 1 To 65535";
            else if (remoteHostUserInput.getText().isBlank()) missing = "Enter The SSH User Name";
            else if (!isEditing && useKey && remoteHostPrivateKey.length == 0) missing = "Choose An SSH Private Key";
            else if (!isEditing && !useKey && remoteHostPasswordInput.getText().isEmpty()) missing = "Enter The SSH Password";
            if (missing != null) {
                new Notification("SSH Details Required", missing, Notification.Type.ERROR);
                return;
            }
        }
        ServerScreenHost.RemoteHostDraft draft = new ServerScreenHost.RemoteHostDraft(id, name, isPanel ? "" : remoteHostUserInput.getText(), address, port, type, authMode,
                isPanel ? remoteHostSftpPasswordInput.getText() : remoteHostPasswordInput.getText(), isPanel ? remoteHostPasswordInput.getText() : "",
                remoteHostKeyPathInput.getText(), remoteHostKeyPassphraseInput.getText(), remoteHostRegistryPathInput.getText(),
                isPanel ? "" : remoteHostHomeInput.getText());
        long generation = callbackGeneration;
        long formGeneration = remoteHostFormGeneration;
        Notification.Builder notice = new Notification.Builder().message(isEditing ? "Saving Host" : browserSsh ? "Connecting To Host" : "Testing Host")
                .description(browserSsh ? "Opening The Host Connection" : "Connecting... 0%").type(Notification.Type.INFO).loading(true).autoSlideOut(false);
        Notification notification = (browserSsh ? notice : notice.progress(0, 100)).build();
        Async<ServerScreenHost.HostView> save;
        if (browserSsh) {
            byte[] key = useKey ? remoteHostPrivateKey.clone() : new byte[0];
            save = serverHost().setupSshHost(draft, key, remoteHostApproveRoot != null && remoteHostApproveRoot.getValue(), (fingerprint, confirm) -> {
                if (isCurrentCallback(generation) && formGeneration == remoteHostFormGeneration) showSshFingerprint(fingerprint, confirm);
            }, status -> {
                if (isCurrentCallback(generation) && formGeneration == remoteHostFormGeneration) notification.update().description(status).commit();
            });
            remoteHostSetup = save;
        } else save = isEditing ? serverHost().saveRemoteHost(draft) : serverHost().testAndSaveRemoteHost(draft);
        save.whenComplete((host, failure) -> ScreenManager.getInstance().execute(() -> {
            if (browserSsh && remoteHostSetup == save) {
                remoteHostSetup = null;
                hideSshFingerprint();
            }
            if (!isCurrentCallback(generation) || browserSsh && formGeneration != remoteHostFormGeneration || save.isCancelled()) {
                if (browserSsh) notification.dismiss();
                return;
            }
            if (failure != null) {
                if (serverHost().browserSshHostSetup() && failure instanceof ServerScreenHost.SshHostRouteUnavailable) {
                    notification.update().message("SSH Route Unavailable").description(rootMessage(failure)).type(Notification.Type.WARN)
                            .action("Pair Existing Controller", () -> {
                                if (isCurrentCallback(generation) && formGeneration == remoteHostFormGeneration) openControllerPairing();
                            }).loading(false).autoSlideOut(true).commit();
                    return;
                }
                if (browserSsh && failure instanceof ServerScreenHost.SshHostKeyChanged) showChangedSshFingerprint(draft, generation, formGeneration);
                else if (browserSsh) loadBrowserHostTabs();
                notification.update().message(isEditing ? "Host Save Failed" : "Host Connection Failed").description(rootMessage(failure)).cause(failure).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (!isEditing) {
                notification.update().description("Connecting... 100%").progress(100, 100).commit();
                notification.update().message("Host Ready").description(host.name()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
                addHostTab(host);
                if (formGeneration == remoteHostFormGeneration) {
                    if (browserSsh) resetRemoteHostFields();
                    closeRemoteHostPopup();
                }
                return;
            }
            notification.update().message("Host Ready").description(host.name()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            if (tabs().getTabs().contains(editTab)) {
                editTab.setName(host.name());
                editTab.setData(host);
                if (editTab == tabs().getActiveTab()) {
                    invalidateTab(editTab);
                    loadServersForTab(editTab);
                    scheduleStatusPolling();
                }
            }
            if (formGeneration == remoteHostFormGeneration) closeRemoteHostPopup();
        }));
    }

    private void showChangedSshFingerprint(ServerScreenHost.RemoteHostDraft draft, long generation, long formGeneration) {
        hideSshFingerprint();
        remoteHostFingerprint = new PopupWidget.Builder("SSH Host Fingerprint Changed").width(440).setResizable(false)
                .onClose(this::hideSshFingerprint)
                .addTitleAction("Clear Saved Fingerprint", () -> {
                    if (!isCurrentCallback(generation) || formGeneration != remoteHostFormGeneration) return;
                    try {
                        serverHost().forgetSshHostFingerprint(draft.address(), draft.port());
                        hideSshFingerprint();
                        new Notification("Saved Fingerprint Cleared", "Enter Your SSH Credentials And Connect To Verify The New Fingerprint", Notification.Type.INFO);
                    } catch (RuntimeException failure) {
                        Notification.error("Could Not Clear Saved Fingerprint", rootMessage(failure), failure);
                    }
                }, "Clear The Saved Fingerprint And Verify The New One On Your Next Connection", PopupWidget.TitleActionRole.PRIMARY)
                .addTitleAction("Cancel", this::hideSshFingerprint, PopupWidget.TitleActionRole.SECONDARY)
                .build();
        remoteHostFingerprint.centerOnOwner();
        remoteHostFingerprint.show();
    }

    private void showSshFingerprint(String fingerprint, Runnable confirm) {
        hideSshFingerprint();
        TextInputWidget value = new TextInputWidget.Builder().text(fingerprint).maxLength(50).build();
        remoteHostFingerprint = new PopupWidget.Builder("Verify SSH Host Fingerprint").width(410).setResizable(false)
                .addRow("SHA-256", value)
                .onClose(this::closeRemoteHostPopup)
                .addTitleAction("Trust And Connect", () -> {
                    hideSshFingerprint();
                    confirm.run();
                }, "Compare With A Trusted Host Fingerprint Before Connecting", PopupWidget.TitleActionRole.PRIMARY)
                .addTitleAction("Cancel", this::closeRemoteHostPopup, PopupWidget.TitleActionRole.SECONDARY)
                .build();
        remoteHostFingerprint.centerOnOwner();
        remoteHostFingerprint.show();
    }

    private void hideSshFingerprint() {
        if (remoteHostFingerprint == null) return;
        remoteHostFingerprint.hide();
        remoteHostFingerprint = null;
    }

    private void updateRemoteHostAdvancedVisibility() {
        boolean usePanel = isPanelHostSelected();
        boolean useSftp = usePanel && remoteHostType != RemoteHostType.CRAFTY;
        boolean useKey = !usePanel && remoteHostAuthModeSwitch != null && remoteHostAuthModeSwitch.getCurrentIndex() == 1;
        boolean browserSsh = serverHost().controllerSshHostSetup();
        boolean paired = remoteHostEditTab != null && serverHost().browserSshHostSetup();
        if (remoteHostPopup != null) {
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_USER, !usePanel && !paired);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_IP, true);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_PORT, !usePanel);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_PASSWORD, !paired && (usePanel || !useKey));
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_AUTH_MODE, !usePanel && !paired);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_SFTP_PASSWORD, useSftp);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_KEY_PATH, useKey && !browserSsh);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_KEY_UPLOAD, useKey && browserSsh && !paired);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_PASSPHRASE, useKey && !paired);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_REGISTRY_PATH, !usePanel && !browserSsh);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_HOME, !usePanel && !browserSsh);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_CONTROLLER_UPDATE, !usePanel && remoteHostEditTab != null);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_CREATION, remoteHostEditTab == null);
            remoteHostPopup.setRowVisibility(ROW_REMOTE_HOST_WEB_PAIRING, remoteHostType == RemoteHostType.SSH
                    && remoteHostEditTab != null && serverHost().supportsWebHostPairing());
        }
        remoteHostNameInput.setActive(!paired);
        remoteHostIpInput.setActive(!paired);
        if (remoteHostUserInput != null) {
            remoteHostUserInput.setActive(!usePanel && !paired);
            remoteHostUserInput.setVisible(!usePanel && !paired);
        }
        if (remoteHostPortInput != null) {
            remoteHostPortInput.setActive(!usePanel && !paired);
            remoteHostPortInput.setVisible(!usePanel);
        }
        if (remoteHostPasswordInput != null) {
            remoteHostPasswordInput.setActive(!paired && (usePanel || !useKey));
            remoteHostPasswordInput.setVisible(!paired && (usePanel || !useKey));
        }
        if (remoteHostSftpPasswordInput != null) {
            remoteHostSftpPasswordInput.setActive(useSftp);
            remoteHostSftpPasswordInput.setVisible(useSftp);
        }
        if (remoteHostKeyPathInput != null) {
            remoteHostKeyPathInput.setActive(useKey && !browserSsh);
            remoteHostKeyPathInput.setVisible(useKey && !browserSsh);
        }
        if (remoteHostKeyPassphraseInput != null) {
            remoteHostKeyPassphraseInput.setActive(useKey);
            remoteHostKeyPassphraseInput.setVisible(useKey);
        }
        if (remoteHostRegistryPathInput != null) {
            remoteHostRegistryPathInput.setActive(!usePanel && !browserSsh);
            remoteHostRegistryPathInput.setVisible(!usePanel && !browserSsh);
        }
        if (remoteHostHomeInput != null) {
            remoteHostHomeInput.setActive(!usePanel && !browserSsh);
            remoteHostHomeInput.setVisible(!usePanel && !browserSsh);
        }
        if (remoteHostAuthModeSwitch != null) {
            remoteHostAuthModeSwitch.setActive(!usePanel && !paired);
            remoteHostAuthModeSwitch.setVisible(!usePanel && !paired);
        }
    }

    private boolean isPanelHostSelected() {
        return remoteHostType.panel;
    }

    private void confirmRemoteHostRemoval(TabsManager.Tab tab, ServerScreenHost.HostView host) {
        if (!serverHost().controllerSshHostSetup()) {
            onDeleteRemoteHost(tab);
            return;
        }
        closeRemoteHostPopup();
        remoteHostActionPopup = new PopupWidget.Builder(serverHost().sshHostRemovalPrompt(host)).width(340).setResizable(false)
                .onClose(this::closeRemoteHostPopup)
                .addRow(new PopupWidget.PopupRow.Builder(serverHost().sshHostRemovalDetail()).build())
                .addTitleAction("Remove Host", () -> {
                    closeRemoteHostPopup();
                    if (isCurrentTab(tab) && tab.getData() == host) onDeleteRemoteHost(tab);
                }, PopupWidget.TitleActionRole.DESTRUCTIVE).build();
        remoteHostActionPopup.centerOnOwner().show();
    }

    private void onDeleteRemoteHost(TabsManager.Tab editTab) {
        if (editTab == null || !(editTab.getData() instanceof ServerScreenHost.HostView host)) return;
        long generation = callbackGeneration;
        long formGeneration = remoteHostFormGeneration;
        serverHost().hostAction(host, "delete").whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!isCurrentCallback(generation)) {
                return;
            }
            if (failure != null) {
                Notification.error("Host Delete Failed", rootMessage(failure), failure);
                return;
            }
            int tabIndex = tabs().getTabs().indexOf(editTab);
            if (tabIndex >= 0) {
                boolean wasActive = tabs().getActiveTab() == editTab;
                tabs().removeTab(tabIndex);
                if (wasActive) selectHostTab("local");
            }
            List<String> order = new ArrayList<>(hostTabOrder);
            if (order.remove(hostTabKey(host))) persistHostTabOrder(order);
            if (formGeneration == remoteHostFormGeneration) closeRemoteHostPopup();
        }));
    }

    private void openServerScreen(ServerModels.ClientServerView info) {
        if (CollaborationComposition.isGuest(info)) {
            if (remotelyClient.collaboration() != null) remotelyClient.collaboration().open(this, info, remotelyClient);
            return;
        }
        if (restudioServerViews.containsValue(info)) {
            serverHost().recordRecentRestudioServer(serverId(info), serverId(info), serverName(info));
        }
        if (!serverHost().mergeServerScreen(this, info, false)) {
            new Notification("Server Unavailable", "This Server Could Not Be Opened", Notification.Type.ERROR);
        }
    }

    private void openRecentRestudioItem(RemotelyRecentItem item) {
        if (!serverHost().openRecentRestudioItem(this, item)) {
            serverHost().removeRecentRestudioItem(item);
            new Notification("Recent Item Unavailable", "The Saved ReStudio Item Was Removed", Notification.Type.ERROR);
        }
    }

    public static void openServerScreen(String path) {
        if (path == null || path.isBlank() || RemotelyClient.INSTANCE == null) {
            return;
        }
        ServerScreenHost host = RemotelyClient.INSTANCE.getHost().serverScreenHost(RemotelyClient.INSTANCE);
        if (host.openRecentRestudioPath(ScreenManager.currentScreen, path)) {
            return;
        }
        host.openServerPath(ScreenManager.currentScreen, path);
    }

    private void closeRemoteHostPopup() {
        remoteHostFormGeneration++;
        remoteHostEditTab = null;
        closeWebHostPairing();
        if (controllerPairing != null) controllerPairing.hide();
        if (remoteHostActionPopup != null) {
            remoteHostActionPopup.hide();
            remoteHostActionPopup = null;
        }
        if (serverHost().controllerSshHostSetup()) {
            if (remoteHostSetup != null) {
                Async<ServerScreenHost.HostView> setup = remoteHostSetup;
                remoteHostSetup = null;
                setup.cancel();
            }
            hideSshFingerprint();
        }
        if (remoteHostPopup != null) remoteHostPopup.hide();
        if (remoteHostTypePopup != null) remoteHostTypePopup.hide();
    }

    private void openImportFileExplorer() {
        Object data = (tabs().getActiveTab() != null) ? tabs().getActiveTab().getData() : null;
        ServerModels.ClientServerView server = currentSelectedServerInstances().stream().findFirst().orElse(null);
        ServerScreenHost.HostView context = data instanceof ServerScreenHost.HostView value ? value : null;
        ServerScreenHost.HostView host = serverHost().resolveRemoteHost(server, context);
        serverHost().openImportExplorer(this, host, server);
    }

    private void openModpackInstallation() {
        Object data = (tabs().getActiveTab() != null) ? tabs().getActiveTab().getData() : null;
        ServerScreenHost.HostView host = data instanceof ServerScreenHost.HostView value ? value : null;
        serverHost().openModpackBrowser(this, host, "RESTUDIO_MARKER".equals(data));
    }

    private void clearRefreshFailures() {
        if (networkRefreshFailure != null) networkRefreshFailure.dismiss();
        if (restudioRefreshFailure != null) restudioRefreshFailure.dismiss();
        networkRefreshFailure = null;
        restudioRefreshFailure = null;
    }

    @Override
    public void removed() {
        if (creationChoices != null) disposeContextMenu(creationChoices.menu);
        if (serverHost().controllerSshHostSetup()) {
            closeRemoteHostPopup();
            clearRemoteHostKey();
            if (remoteHostPasswordInput != null) remoteHostPasswordInput.setText("");
            if (remoteHostKeyPassphraseInput != null) remoteHostKeyPassphraseInput.setText("");
        } else closeWebHostPairing();
        watchStatus(false);
        clearRefreshFailures();
        StartSources sources = searchSources;
        searchSources = null;
        if (sources != null) sources.detach(this);
        reactiveRefreshEnabled = false;
        serverLoadsSuspended = true;
        cancelServerLoads();
        clearLoadedTabs();
        List.copyOf(packLists.keySet()).forEach(this::closePackList);
        if (collaborationListening) {
            if (remotelyClient.collaborationRuntime() != null) remotelyClient.collaborationRuntime().removeListener(collaborationListener);
            collaborationListening = false;
        }
        invalidateNetworkRequest();
        contextMenuRequestGeneration++;
        restudioFetchGeneration++;
        restudioFetchInFlight = false;
        restudioFetchAccount = "";
        remoteHostSelectionToken++;
        callbackGeneration++;
        networkOperationInFlight = false;
        pteroStatePollInFlight = false;
        pendingNetworkMembershipInstances.clear();
        pendingServerViews.clear();
        clearRestudioModels();
        if (instanceChangeListenerRegistered) {
            serverHost().removeInstanceChangeListener(instanceChangeListener);
            serverHost().removeNetworkChangeListener(networkChangeListener);
            serverHost().removeRuntimeChangeListener(runtimeChangeListener);
            instanceChangeListenerRegistered = false;
        }
        if (authStateListenerRegistered) {
            serverHost().removeAuthStateListener(authStateListener);
            authStateListenerRegistered = false;
        }
        TabsManager.Tab activeTab = tabs().getActiveTab();
        if (activeTab != null) remotelyClient.saveHostTab(hostTabKey(activeTab.getData()));
        if (taskbarHelper != null) {
            taskbarHelper.detach();
        }
        super.removed();
    }

    @Override
    public void onSuspended() {
        if (networkFetchInFlight || authenticated()) invalidateNetworkRequest();
        if (creationChoices != null) disposeContextMenu(creationChoices.menu);
        watchStatus(false);
        StartSources sources = searchSources;
        searchSources = null;
        if (sources != null) sources.detach(this);
        serverLoadsSuspended = true;
        clearLoadedTabs();
        cancelServerLoads();
        if (sources != null) sources.changed();
        super.onSuspended();
    }

    @Override
    public void onDisplayed() {
        serverLoadsSuspended = false;
        super.onDisplayed();
        if (Config.desktopMode) addDesktopControls();
        playSound(Sound.SERVERMANAGER);
        applyDesktopContentBounds();
        refreshDisplayedInventory();
        watchStatus(true);
    }

    @Override
    public void onResumed() {
        startSources().attach(this);
        serverLoadsSuspended = false;
        super.onResumed();
        refreshDisplayedInventory();
        watchStatus(true);
    }

    private void refreshDisplayedInventory() {
        if (displayedOnce && instanceRefresh.refresh()) refreshInventoryViews();
        else if (networkRefreshRequired || networkAccountChanged()) refreshNetworks();
        else publishNetworks();
        displayedOnce = true;
        ensureCurrentRestudioInventory();
        loadServersForTab(tabs().getActiveTab());
    }

    @Override
    public void updatePositions() {
        super.updatePositions();
        relayoutDesktopTabs();
        applyDesktopContentBounds();
        positionReactorPlanSelectionCards();
        if (noServersOverlay != null) {
            DesktopBounds.Bounds contentBounds = desktopBounds().content();
            noServersOverlay.setPosition(contentBounds.x(), contentBounds.y());
            noServersOverlay.setSize(contentBounds.width(), contentBounds.height());
            noServersOverlay.updateWidgetPositions();
            positionEmptyState(localNoServersIcon, null);
            positionEmptyState(reactorsNoServersIcon, reactorInfo);
            positionEmptyState(collaborationNoServersIcon, null);
            positionEmptyState(pteroNoServersIcon, pteroInfo);
            positionEmptyState(sshNoServersIcon, null);
        }
    }

    private void positionEmptyState(IconMessage message, IconButton action) {
        DesktopBounds.Bounds area = desktopBounds().popupSafeArea();
        int textWidth = message.wrapText(area.width());
        int top = area.y();
        if (message != pteroNoServersIcon && area.width() < 2 * DesktopGrid.STEP_X + Math.max(64, textWidth)) {
            top += DesktopGrid.STEP_Y;
        }
        int bottom = area.bottom() - (action == null ? 0 : action.getHeight() + DesktopMetrics.DEFAULT_GAP);
        message.fitIcon(Math.min(64, area.width()), bottom - top);
        int messageWidth = Math.max(message.iconSize, textWidth);
        int messageHeight = message.getContentHeight();
        int y = Math.min(Math.max(height / 4, top), bottom - messageHeight);
        message.setWidth(messageWidth);
        message.setHeight(messageHeight);
        message.setPosition(area.x() + (area.width() - messageWidth) / 2, y);
        if (action != null) {
            action.setPosition(area.x() + (area.width() - action.getWidth()) / 2, y + messageHeight + DesktopMetrics.DEFAULT_GAP);
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (isActiveScreen() && !serverLoadsSuspended && tabsManager != null) refreshPackList(tabs().getActiveTab());
        if (!dirtyTabs.isEmpty() && isActiveScreen() && !serverLoadsSuspended) {
            List<TabsManager.Tab> pending = List.copyOf(dirtyTabs);
            for (TabsManager.Tab tab : pending) {
                if (hostRefreshes.containsKey(tab)) continue;
                dirtyTabs.remove(tab);
                loadDirtyTab(tab);
            }
        }
        if (reactiveRefreshEnabled && !remotelyClient.getComposition().searchClosed()) startSources().refresh();
        if (networkRefreshRequired && !networkFetchInFlight && !serverLoadsSuspended && isActiveScreen()) refreshNetworks();
    }

    private void watchStatus(boolean active) {
        if (watchingStatus == active) return;
        watchingStatus = active;
        ScreenManager manager = ScreenManager.getInstance();
        if (active) manager.addPresentationListener(statusPresentation);
        else manager.removePresentationListener(statusPresentation);
        scheduleStatusPolling();
    }

    private void scheduleStatusPolling() {
        statusScope = null;
        if (statusTimer != null) statusTimer.cancel();
        statusTimer = null;
        ScreenManager manager = ScreenManager.getInstance();
        TabsManager.Tab tab = tabs().getActiveTab();
        observeStatusCards(tab, watchingStatus && manager.presentationActive() && tab != null
                ? sshStatusCards.getOrDefault(tab, List.of()) : List.of());
        if (!watchingStatus || !manager.presentationActive()) return;
        if (tab == null) return;
        Object data = tab.getData();
        ServerScreenHost.HostView panel = data instanceof ServerScreenHost.HostView host && host.panel() ? host : null;
        if (data != null && panel == null) return;
        if (panel == null && (tab != localStatusTab || localStatusCards.isEmpty())) return;
        long period = panel == null ? PERSISTENT_LOCAL_PROCESS_POLL_MS : PTERO_STATE_POLL_MS;
        long last = panel == null ? lastPersistentLocalProcessPollMs : lastPteroStatePollMs;
        Object scope = new Object();
        statusScope = scope;
        long generation = callbackGeneration;
        statusTimer = TaskSchedulers.current().scheduleAtFixedRate(() -> manager.executeQuiet(() -> {
            if (statusScope != scope || !isCurrentCallback(generation) || tab != tabs().getActiveTab() || tab.getData() != data) return;
            if (panel == null) pollPersistentLocalServerStates();
            else pollPteroServerStates(panel);
        }), Duration.ofMillis(Math.max(0, last + period - System.currentTimeMillis())), Duration.ofMillis(period));
    }

    private void pollPteroServerStates(ServerScreenHost.HostView host) {
        if (pteroStatePollInFlight) return;
        lastPteroStatePollMs = System.currentTimeMillis();
        pteroStatePollInFlight = true;
        TabsManager.Tab activeTab = tabs().getActiveTab();
        long generation = callbackGeneration;
        serverHost().refreshRemoteInstance(host).whenComplete((v, e) -> ScreenManager.getInstance().executeQuiet(() -> {
            pteroStatePollInFlight = false;
            if (isCurrentCallback(generation) && tabs().getActiveTab() == activeTab && activeTab != null && activeTab.getData() == host) {
                hostVersions.merge(activeTab, 1L, Long::sum);
                loadServersForTab(activeTab);
            }
        }));
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (event.key() == ReKey.A && event.modifiers().control() && event.modifiers().alt() && adminState.admin() && !serverHost().impersonating()) {
            toggleAllUsers();
            return true;
        }
        if (reactorPlanSelectionVisible && event.key() == ReKey.ESCAPE) {
            hideReactorPlanSelection();
            return true;
        }
        if (reactorPlanSelectionVisible) {
            return true;
        }
        if (event.key() == ReKey.R && event.modifiers().control() && !event.modifiers().alt()) {
            reloadInstancesSmartly();
            return true;
        }
        if (super.keyPressed(event)) {
            return true;
        }
        if (event.key() == ReKey.ESCAPE) {
            close();
            return true;
        }
        return false;
    }

    @Override
    public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        ReStudioInboxButton.updateAccountBadge(userButton);
        super.render(context, mouseX, mouseY, delta);
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (activeContainer != null) {
            DesktopLayout layout = activeContainer.getLayout() instanceof DesktopLayout desktop ? desktop : null;
            boolean iconGesture = layout != null && layout.startsIconGesture(activeContainer, event);
            if (!iconGesture) {
                groupWidgets(activeContainer.getWidgets().stream()).filter(DesktopGroupWidget::isExpanded)
                        .filter(group -> layout == null ? !group.isMouseOver(event.x(), event.y()) : !layout.isScreenMouseOver(activeContainer, group, event))
                        .forEach(group -> group.setExpanded(false));
            }
        }
        if (isMouseOverServerManagerContextMenu(event.x(), event.y())) {
            serverManagerContextMenuPressed = true;
            super.mouseClicked(event);
            return true;
        }
        if (reactorPlanSelectionVisible) {
            for (int i = reactorPlanCards.size() - 1; i >= 0; i--) {
                ReactorPlanWidget card = reactorPlanCards.get(i);
                if (!card.isVisible() || !card.isActive()) {
                    continue;
                }
                if (card.mouseClicked(event.retarget(card, event.x(), event.y()))) {
                    return true;
                }
            }
            return true;
        }
        if (noServersOverlayVisible && reactorInfo.isVisible() && reactorInfo.isMouseOver(event.x(), event.y())) {
            return reactorInfo.mouseClicked(event.retarget(reactorInfo, event.x(), event.y()));
        }
        if (noServersOverlayVisible && pteroInfo.isVisible() && pteroInfo.isMouseOver(event.x(), event.y())) {
            return pteroInfo.mouseClicked(event.retarget(pteroInfo, event.x(), event.y()));
        }
        return super.mouseClicked(event);
    }

    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        if (serverManagerContextMenuPressed) {
            serverManagerContextMenuPressed = false;
            return true;
        }
        if (reactorPlanSelectionVisible) {
            for (int i = reactorPlanCards.size() - 1; i >= 0; i--) {
                ReactorPlanWidget card = reactorPlanCards.get(i);
                if (!card.isVisible() || !card.isActive()) {
                    continue;
                }
                if (card.mouseReleased(event.retarget(card, event.x(), event.y()))) {
                    return true;
                }
            }
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        if (reactorPlanSelectionVisible) {
            for (int i = reactorPlanCards.size() - 1; i >= 0; i--) {
                ReactorPlanWidget card = reactorPlanCards.get(i);
                if (!card.isVisible() || !card.isActive()) {
                    continue;
                }
                if (card.mouseDragged(event.retarget(card, event.x(), event.y(), event.deltaX(), event.deltaY()))) {
                    return true;
                }
            }
            return true;
        }
        return super.mouseDragged(event);
    }

    @Override
    public boolean mouseScrolled(ReScrollEvent event) {
        if (reactorPlanSelectionVisible) {
            for (int i = reactorPlanCards.size() - 1; i >= 0; i--) {
                ReactorPlanWidget card = reactorPlanCards.get(i);
                if (!card.isVisible() || !card.isActive()) {
                    continue;
                }
                if (card.mouseScrolled(event.retarget(card, event.x(), event.y()))) {
                    return true;
                }
            }
            return true;
        }
        return super.mouseScrolled(event);
    }

    @Override
    public void mouseMoved(ReMouseEvent event) {
        if (reactorPlanSelectionVisible) {
            for (ReactorPlanWidget card : reactorPlanCards) {
                if (!card.isVisible() || !card.isActive()) {
                    continue;
                }
                card.mouseMoved(event.retarget(card, event.x(), event.y()));
            }
        }
        super.mouseMoved(event);
    }

    public List<ServerModels.ClientServerView> getRestudioInstances() {
        ServerScreenHost.AccountIdentity account = serverHost().accountIdentity();
        if (account == null || !account.authenticated() || !accountKey(account).equals(restudioInstancesAccount)) {
            return List.of();
        }
        return restudioInstances;
    }

    @Override
    public void close() {
        if (parent == null && !remotelyClient.getHost().shouldCloseRootScreen()) {
            return;
        }
        remotelyClient.getHost().openParentScreen(this, parent);
    }

    private boolean authenticated() {
        return serverHost().authenticated();
    }

    private static String accountKey(ServerScreenHost.AccountIdentity account) {
        if (account == null || !account.authenticated()) {
            return "";
        }
        if (!account.subjectId().isBlank()) {
            return "subject:" + account.subjectId();
        }
        return account.displayName().isBlank() ? "" : "name:" + account.displayName();
    }

    private boolean hasCurrentRestudioAccount() {
        ServerScreenHost.AccountIdentity account = serverHost().accountIdentity();
        return account.authenticated() && accountKey(account).equals(restudioInstancesAccount);
    }

    private ServerScreenHost.HostView activeHostView() {
        Object data = tabs().getActiveTab() == null ? null : tabs().getActiveTab().getData();
        return data instanceof ServerScreenHost.HostView host ? host : null;
    }

    public ServerScreenHost.HostView diagnosticHost() {
        return tabsManager == null ? null : activeHostView();
    }

    private static Stream<ServerModels.ClientServerView> serverWidgets(Stream<? extends AnimatedWidget> widgets) {
        return widgets.<ServerModels.ClientServerView>mapMulti((widget, sink) -> {
            if (widget instanceof DesktopIconWidget<?> icon
                    && icon.getItem() instanceof ServerModels.ClientServerView server) sink.accept(server);
        });
    }

    private static Stream<ServerModels.ClientServerView> groupServers(DesktopGroupWidget<?> group) {
        if (group == null) return Stream.empty();
        return group.getMembers().stream().<ServerModels.ClientServerView>mapMulti((widget, sink) -> {
            if (widget.getItem() instanceof ServerModels.ClientServerView server) sink.accept(server);
        });
    }

    private static Stream<DesktopGroupWidget<?>> groupWidgets(Stream<? extends AnimatedWidget> widgets) {
        return widgets.<DesktopGroupWidget<?>>mapMulti((widget, sink) -> {
            if (widget instanceof DesktopGroupWidget<?> group) sink.accept(group);
        });
    }

    private static String serverId(ServerModels.ClientServerView server) {
        if (server == null) {
            return "";
        }
        if (server.identifier != null && !server.identifier.isBlank()) {
            return server.identifier;
        }
        return server.uuid == null ? "" : server.uuid;
    }

    private static String serverName(ServerModels.ClientServerView server) {
        if (server == null) {
            return "Server";
        }
        if (server.name != null && !server.name.isBlank()) {
            return server.name;
        }
        String id = serverId(server);
        return id.isBlank() ? "Server" : id;
    }

    private static boolean isHiddenRestudioServer(List<String> hiddenServers, ServerModels.ClientServerView server) {
        if (server == null || hiddenServers == null || hiddenServers.isEmpty()) {
            return false;
        }
        String id = serverId(server);
        if (!id.isBlank() && hiddenServers.contains(id)) {
            return true;
        }
        String name = serverName(server);
        return !name.isBlank() && hiddenServers.contains(name);
    }

    private void saveConfiguredGroups(String context, List<DesktopGroup> groups) {
        List<ServerScreenHost.GroupView> views = groups == null ? List.of() : groups.stream()
                .filter(Objects::nonNull)
                .map(group -> new ServerScreenHost.GroupView(group.id(), group.name(), group.members()))
                .toList();
        serverHost().saveConfiguredGroups(context, views);
        presentationChange++;
    }

}
