package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.ui.NetworkReSync;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.settings.controllers.ServerSubdomainSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ReProxyServerSettingsController;
import restudio.rebase.restudio.api.models.ServerModels;
import redxax.oxy.remotely.network.ForwardingMode;
import redxax.oxy.remotely.network.HostedNetworkClient;
import redxax.oxy.remotely.util.TextLines;
import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkEditorConnection;
import redxax.oxy.remotely.network.NetworkDiscoveryResult;
import redxax.oxy.remotely.network.NetworkDissolvePending;
import redxax.oxy.remotely.network.NetworkJob;
import redxax.oxy.remotely.network.NetworkJobStatus;
import redxax.oxy.remotely.network.NetworkJobType;
import redxax.oxy.remotely.network.NetworkIncident;
import redxax.oxy.remotely.network.NetworkCondition;
import redxax.oxy.remotely.network.NetworkIncidentSeverity;
import redxax.oxy.remotely.network.NetworkIncidentSource;
import redxax.oxy.remotely.network.NetworkIncidentStatus;
import redxax.oxy.remotely.network.NetworkLifecycleJob;
import redxax.oxy.remotely.network.NetworkLifecycleOperation;
import redxax.oxy.remotely.network.NetworkLifecycleStep;
import redxax.oxy.remotely.network.NetworkLifecycleStatus;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.NetworkPathSync;
import redxax.oxy.remotely.network.NetworkRuntimeSnapshot;
import redxax.oxy.remotely.network.NetworkRuntimeConnectionState;
import redxax.oxy.remotely.network.NetworkRuntimeIdentity;
import redxax.oxy.remotely.network.NetworkRuntimeNodePresence;
import redxax.oxy.remotely.network.NetworkRuntimeNodeStatus;
import redxax.oxy.remotely.network.NetworkSharedDataPolicy;
import redxax.oxy.remotely.network.NetworkPreflightCheckStatus;
import redxax.oxy.remotely.network.NetworkPreflightCheck;
import redxax.oxy.remotely.network.NetworkPreflightStatus;
import redxax.oxy.remotely.network.NetworkPreflightReport;
import redxax.oxy.remotely.network.NetworkValidationIssue;
import redxax.oxy.remotely.network.RoutingGroup;
import redxax.oxy.remotely.network.SyncDataFamily;
import redxax.oxy.remotely.network.SyncLocationPolicy;
import redxax.oxy.remotely.network.SyncRealm;
import redxax.oxy.remotely.network.protocol.NetworkOperationStatus;
import redxax.oxy.remotely.network.protocol.NetworkOperationState;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.input.ReDropEvent;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.DeletionPopup;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.PathSelection;
import restudio.rebase.ui.widgets.PathSelectionWidget;
import restudio.rebase.ui.widgets.LifecycleButtonWidget;
import redxax.oxy.remotely.ui.widgets.NetworkTopologyWidget;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;

import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.PanelSection;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.TabsManager;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingEntryWidget;
import restudio.rescreen.ui.settings.SettingWidgetFactory;
import restudio.rescreen.ui.settings.options.ConfigOption;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MarkdownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.SearchUtils;
import restudio.rescreen.util.Notification;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

public class NetworkOverviewScreen extends ReScreen {
    private static final DateTimeFormatter ACTIVITY_TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault());

    public enum Section {
        OVERVIEW("Overview", "network.png"),
        SERVERS("Servers", "server.png"),
        JOIN_RULES("Join Rules", "merge.png"),
        RESOURCES("Resources", "resources.png"),
        SHARING("Sharing", "twoPeople.png"),
        SETTINGS("Settings", "settings.png");

        private final String label;
        private final String icon;

        Section(String label, String icon) {
            this.label = label;
            this.icon = icon;
        }

        public String label() { return label; }
        public String icon() { return icon; }
    }

    private Section section = Section.OVERVIEW;
    private final Map<Section, Container> sections = new LinkedHashMap<>();
    private final Map<Container, String> queries = new LinkedHashMap<>();
    private Container routingContainer;
    private NetworkResourcesPanel resourcesPanel;
    static final List<String> RIGHT_HEADER_ACTIONS = List.of("Save", "Close");
    private final Screen parent;
    private final String networkId;
    private volatile NetworkDefinition network;
    private NetworkDiscoveryResult discovery;
    private List<NetworkOverviewProvider.ServerView> instances = List.of();
    private final Map<String, NetworkOverviewProvider.ServerView> instancesById = new LinkedHashMap<>();
    private final Map<String, String> observedServerStates = new LinkedHashMap<>();
    private volatile long serverStateGeneration;
    private Map<String, NetworkOverviewProvider.NetworkCapability> capabilities = Map.of();
    private Map<String, Boolean> reSyncInstalled = Map.of();
    private Setting identitySetting;
    private PanelSection proxyAccess;
    private long proxyAccessRevision;
    private List<RoutingGroup> proxyAccessRules = List.of();
    private Boolean proxyAccessCollapsed;
    private PopupWidget commandsPopup;
    private BooleanSupplier commandAdmission;
    private SquareButtonWidget runCommandButton;
    private SquareButtonWidget broadcastButton;
    private String commandStatus;
    private ConfigOption<String> networkName;
    private final List<ConfigOption<?>> sharingOptions = new ArrayList<>();
    private Setting reSyncSetting;
    private MountableButtonWidget sharingStatus;
    private AnimatedButton reSyncInstall;
    private String sharingQuery = "";
    private final Map<PanelSection, Boolean> sharingDisclosure = new LinkedHashMap<>();
    private long pathBrowseGeneration;
    private List<RoutingGroup> routingGroups = List.of();
    private List<SyncRealm> syncRealms = List.of();
    private Container overviewContainer;
    private Container serversContainer;
    private Container resourcesContainer;
    private String openingResourceNode = "";
    private volatile long resourceGeneration;
    private long toolGeneration;
    private volatile long configGeneration;
    private long nextPresenceExpiry = Long.MAX_VALUE;
    private final List<TextInputWidget> secretInputs = new ArrayList<>();
    private PopupWidget connectionKeyPopup;
    private BooleanSupplier connectionKeyCurrent = () -> false;
    private boolean authListenerRegistered;
    private final Runnable authListener = () -> ScreenManager.getInstance().execute(this::checkConnectionKey);
    private Container sharingContainer;
    private Container settingsContainer;
    private ServerSubdomainSettingsController subdomain;
    private ReProxyServerSettingsController networkAddress;
    private NetworkSharingEditor sharingEditor;
    private final Map<Container, PlayerGroupEditor> playerGroupEditors = new LinkedHashMap<>();
    private SquareButtonWidget deletePlayerGroupButton;
    private Container.ContainerState sharingSummary;
    private NetworkTopologyWidget topologyWidget;
    private NetworkActivityFeed activityFeed;
    private PanelSection issuesSetting;
    private PanelSection activitySetting;
    private AnimatedWidget noServers;
    private NetworkJoinRules joinRules;
    private PanelSection playerDataSetting;
    private PanelSection pathSyncSetting;
    private final Map<String, MountableButtonWidget> activityRows = new LinkedHashMap<>();
    private final Map<String, AttentionItem> savedChecks = new LinkedHashMap<>();
    private final Map<String, AttentionItem> attentionItems = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> serverRows = new LinkedHashMap<>();
    private final Map<String, SquareButtonWidget> memberPower = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> playerDataRows = new LinkedHashMap<>();
    private final Map<String, PathSyncRow> pathSyncRows = new LinkedHashMap<>();
    private final NetworkOverviewProvider provider;
    private final Consumer<NetworkOverviewProvider.OverviewState> networkChangeListener = this::queueNetworkState;
    private final Consumer<NetworkRuntimeSnapshot> runtimeChangeListener = this::queueRuntimeSnapshot;
    private final BiConsumer<String, String> serverStateListener = this::queueServerState;
    private NetworkRuntimeSnapshot runtimeSnapshot;
    private List<NetworkIncident> incidents = List.of();
    private List<NetworkLifecycleJob> lifecycleJobs = List.of();
    private List<NetworkJob> activeJobs = List.of();
    private Map<String, Integer> transferFailureHeat = Map.of();
    private String serverSearchQuery = "";
    private LifecycleButtonWidget networkPowerButton;
    private boolean applyingNetworkChange;
    private boolean dissolving;
    private boolean contentReady;
    private long refreshGeneration;
    private boolean sharingReady;
    private boolean sharedChat;
    private boolean sharedResources;
    private List<NetworkPathSync> pathSyncs = List.of();
    private NetworkSharedDataPolicy.SelectionMode chatChannelMode;
    private String chatChannels;
    private long chatRetentionMillis;
    private NetworkSharedDataPolicy.SelectionMode resourceTypeMode;
    private String resourceTypes;
    private NetworkSharedDataPolicy.ConflictPolicy resourceConflictPolicy;
    private int maximumPayloadBytes;
    private boolean batchingLayout;
    private volatile boolean networkChangeListenerRegistered;
    private boolean runtimeChangeListenerRegistered;
    private boolean serverStateListenerRegistered;

    public NetworkOverviewScreen(Screen parent, NetworkOverviewProvider provider, String networkId) {
        this.parent = parent;
        enableNavigation(parent, this::close);
        this.networkId = networkId;
        this.provider = provider == null ? NetworkOverviewProvider.unavailableProvider() : provider;
    }

    public NetworkOverviewScreen openTab(Section target) {
        section = target;
        if (sections.containsKey(target)) tabs().setActiveTab(sections.get(target));
        return this;
    }

    @Override
    public void close() {
        Container active = container();
        PlayerGroupEditor editor = playerGroupEditors.get(active);
        if (editor != null) {
            tabs().removeTab(tabs().getTabs().indexOf(editor.tab));
            return;
        }
        if (active == sharingContainer && sharingEditor != null) {
            sharingEditor.back();
            return;
        }
        if (active == routingContainer && joinRules != null && joinRules.closeEditor()) return;
        if (active == overviewContainer && activityFeed != null && activityFeed.showingHistory()) {
            activityFeed.closeHistory();
            return;
        }
        ScreenManager.getInstance().goBack(this, parent);
    }

    public String getDesktopAppId() {
        return "network-overview";
    }

    public String getDesktopAppTitle() {
        return network == null ? "Network" : network.name();
    }

    public String getDesktopAppIconPath() {
        return "network.png";
    }

    @Override
    public void init() {
        Section selected = section;
        if (resourcesPanel != null) resourcesPanel.close();
        resourcesPanel = null;
        sections.clear();
        queries.clear();
        toolGeneration++;
        resourceGeneration++;
        openingResourceNode = "";
        super.init();
        contentReady = false;
        topologyWidget = null;
        activityFeed = null;
        issuesSetting = null;
        networkName = null;
        closeCommands();
        clearSecretInputs();
        closeSharingEditor();
        playerGroupEditors.values().forEach(PlayerGroupEditor::close);
        playerGroupEditors.clear();
        if (!provider.available()) {
            new Notification("Network Unavailable", Notification.Type.ERROR);
            ScreenManager.getInstance().goBack(this, parent);
            return;
        }
        registerNetworkChangeListener();
        registerRuntimeChangeListener();
        if (!serverStateListenerRegistered) {
            serverStateListenerRegistered = true;
            provider.addServerStateListener(serverStateListener);
        }
        setApplyingNetworkChange(true);
        activityRows.clear();
        attentionItems.clear();
        serverRows.clear();
        nextPresenceExpiry = Long.MAX_VALUE;
        memberPower.clear();
        joinRules = null;
        playerDataRows.clear();
        serverSearchQuery = "";
        networkPowerButton = new LifecycleButtonWidget(this, this::toggleNetworkPower, "Network")
                .lifecycleAction(LifecycleButtonWidget.Operation.START, () -> runNetworkLifecycle(NetworkLifecycleOperation.START))
                .lifecycleAction(LifecycleButtonWidget.Operation.STOP, () -> runNetworkLifecycle(NetworkLifecycleOperation.STOP))
                .lifecycleAction(LifecycleButtonWidget.Operation.RESTART, () -> runNetworkLifecycle(NetworkLifecycleOperation.RESTART))
                .menuAction("Rolling Restart", "Restart Backends One At A Time", "rotate.png", state -> rollingAvailable(),
                        () -> runNetworkLifecycle(NetworkLifecycleOperation.ROLLING_RESTART));
        deletePlayerGroupButton = new SquareButtonWidget.Builder().identifier(Identifier.icon("delete.png")).hint("Delete Player Group")
                .accentType(ThemeManager.getAccent("danger")).onClick(this::deleteActivePlayerGroup).visible(false).build();
        header()
            .addLeft(networkPowerButton)
            .addRight("close.png", this::close, RIGHT_HEADER_ACTIONS.getLast())
            .addRight("save.png", this::saveAll, RIGHT_HEADER_ACTIONS.getFirst())
            .addRight(deletePlayerGroupButton)
            .addRight("ContextMenu.png", this::sectionMenu, "Network Actions")
            .addRight("reload.png", () -> resourcesPanel.refresh(), "Refresh Resources")
            .addRight("update.png", () -> resourcesPanel.checkUpdates(), "Check Resource Updates")
            .addRight("plus.png", this::addToSection, "Add")
            .build();
        int contentY = 60;
        int contentHeight = Math.max(80, height - contentY - 6);
        for (Section target : Section.values()) {
            Container container = tabContainer("network_" + target.name().toLowerCase(Locale.ROOT), contentY, contentHeight);
            sections.put(target, container);
            if (target != Section.OVERVIEW) {
                SearchMode search = new SearchMode(false);
                search.setPlaceholder("Search " + target.label());
                search.setOnTextChange(query -> search(target, query));
                search.setOnSearchEnter(search.getOnTextChange());
                container.setSearchMode(search);
            }
            tabs().addTab(target.label(), container, target.icon());
        }
        overviewContainer = sections.get(Section.OVERVIEW);
        serversContainer = sections.get(Section.SERVERS);
        routingContainer = sections.get(Section.JOIN_RULES);
        resourcesContainer = sections.get(Section.RESOURCES);
        sharingContainer = sections.get(Section.SHARING);
        settingsContainer = sections.get(Section.SETTINGS);
        tabsManager.builder().allowAdd(false).allowClose(true).allowRename(false).allowReorder(false).position(6, 36).size(width - 12, 18)
            .onTabSelected(this::selectNetworkTab)
            .onTabCloseRequested(tab -> {
                if (tab == null || !playerGroupEditors.containsKey(tab.getContainer())) return false;
                if (tab == tabs().getActiveTab()) openTab(Section.SHARING);
                return true;
            })
            .onTabClosed(tab -> closePlayerGroupEditor(tab.getContainer()))
            .build();
        openTab(selected);
        syncHeaderActions();
        refresh();
    }

    private AnimatedButton networkAction(String name, Runnable action) {
        return new AnimatedButton.Builder().label(name).size(96, 18).fitContent().onClick(action).build();
    }

    private void showNetworkStatus(String title, String description, boolean retry) {
        for (Container container : sections.values()) {
            container.clearWidgets();
            Setting.Builder builder = new Setting.Builder(title);
            if (retry) builder.addRow(description, rowAction("reload.png", "Retry", this::refresh));
            else builder.addRow(description);
            Setting status = builder.build();
            container.addWidget(status);
            container.updateWidgetPositions();
        }
    }

    private void saveAll() {
        if (!contentReady || applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("save")) return;
        if (joinRules != null && !joinRules.apply()) {
            openTab(Section.JOIN_RULES);
            return;
        }
        if (sharingEditor != null && !sharingEditor.apply()) {
            openTab(Section.SHARING);
            return;
        }
        sharingOptions.forEach(ConfigOption::apply);
        String name = networkName.get().trim();
        if (name.isBlank() || name.length() > 64) {
            new Notification("Invalid Network Name", "Use Between 1 And 64 Characters", Notification.Type.ERROR);
            return;
        }
        Map<String, Boolean> features = new LinkedHashMap<>(network.features());
        if (network.featureEnabled(NetworkDefinition.FEATURE_SHARED_CHAT) != sharedChat) features.put(NetworkDefinition.FEATURE_SHARED_CHAT, sharedChat);
        if (network.featureEnabled(NetworkDefinition.FEATURE_SHARED_RESOURCES) != sharedResources) features.put(NetworkDefinition.FEATURE_SHARED_RESOURCES, sharedResources);
        if (!pathSyncs.equals(network.sharedDataPolicy().pathSyncs())) features.put(NetworkDefinition.FEATURE_PATH_SYNC, pathSyncs.stream().anyMatch(NetworkPathSync::enabled));
        NetworkSharedDataPolicy policy;
        try {
            policy = new NetworkSharedDataPolicy(chatChannelMode, commaSet(chatChannels), chatRetentionMillis, resourceTypeMode, commaSet(resourceTypes), pathSyncs, resourceConflictPolicy, maximumPayloadBytes);
        } catch (IllegalArgumentException exception) {
            Notification.error("Path Sync Invalid", exception);
            return;
        }
        if (!stagePlayerGroups()) return;
        boolean nameChanged = !name.equals(network.name());
        boolean routingChanged = !routingGroups.equals(network.routingGroups());
        boolean sharingChanged = !syncRealms.equals(network.syncRealms()) || !features.equals(network.features()) || !policy.equals(network.sharedDataPolicy());
        if (!nameChanged && !routingChanged && !sharingChanged) {
            new Notification("Network Is Current", network.name(), Notification.Type.INFO);
            return;
        }
        setApplyingNetworkChange(true);
        List<RoutingGroup> targetRouting = List.copyOf(routingGroups);
        List<SyncRealm> targetRealms = List.copyOf(syncRealms);
        Notification notification = operationNotification("Saving Network", network.name());
        NetworkOverviewProvider.SaveRequest request = new NetworkOverviewProvider.SaveRequest(
                network.revision(), name, targetRouting, targetRealms, features, policy);
        Async<NetworkDefinition> save = provider.save(networkId, request);
        save.whenComplete((updated, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            if (throwable != null) {
                notification.update().message("Network Settings Save Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                refresh();
                return;
            }
            notification.update().message("Network Saved").description(updated.name()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            refresh();
        }));
    }

    private void applyInitialState(NetworkOverviewProvider.OverviewState state) {
        network = state.network();
        instances = liveServers(state.servers());
        instancesById.clear();
        instances.forEach(instance -> instancesById.put(instance.id(), instance));
        discovery = state.discovery();
        runtimeSnapshot = latestRuntimeSnapshot(runtimeSnapshot, state.runtime());
        incidents = state.incidents();
        lifecycleJobs = state.lifecycleJobs();
        activeJobs = state.jobs();
        transferFailureHeat = state.transferFailureHeat();
        capabilities = state.capabilities();
        reSyncInstalled = state.reSyncInstalled();
        loadSharingDraft();
        routingGroups = List.copyOf(network.routingGroups());
        syncRealms = List.copyOf(network.syncRealms());
    }

    private Container tabContainer(String id, int y, int height) {
        return createContainer(id, 6, y, width - 12, height).columns(1).padding(4).verticalSpacing(2).layout(new ManagedLayout()).scrolling(true).backgroundDrawing(true);
    }

    private void buildContent() {
        batchingLayout = true;
        try {
            populateOverviewTab(overviewContainer);
            noServers = inactive("No Matching Servers", ThemeManager.getDefaultAccent());
            syncServerRows();
            populateRouting(routingContainer);
            populateResourcesTab(resourcesContainer);
            populateSharingTab(sharingContainer);
            populateSettingsTab(settingsContainer);
        } finally {
            batchingLayout = false;
        }
        overviewContainer.updateWidgetPositions();
        serversContainer.updateWidgetPositions();
        routingContainer.updateWidgetPositions();
        resourcesContainer.updateWidgetPositions();
        sharingContainer.updateWidgetPositions();
        settingsContainer.updateWidgetPositions();
    }

    private List<NetworkPathSync> pluginRules(List<NetworkResources.Copy> copies) {
        if (pathSyncs.isEmpty()) return List.of();
        Set<String> instances = copies.stream().map(copy -> copy.server().view().id()).collect(Collectors.toSet());
        Set<String> nodes = network.members().stream().filter(member -> instances.contains(member.instanceId()))
                .map(NetworkMember::nodeId).collect(Collectors.toSet());
        return NetworkPluginConfigs.rules(copies, pathSyncs).stream()
                .filter(rule -> rule.nodeIds().stream().anyMatch(nodes::contains)).toList();
    }

    String sharedPluginConfig(List<NetworkResources.Copy> copies) {
        List<NetworkPathSync> rules = pluginRules(copies);
        if (rules.isEmpty()) return "";
        List<NetworkPathSync> active = rules.stream().filter(NetworkPathSync::enabled).toList();
        boolean saved = network.sharedDataPolicy().pathSyncs().containsAll(rules);
        if (active.isEmpty()) return saved ? "Config Paused" : "Config Pause Pending";
        Set<String> nodes = active.stream().flatMap(rule -> rule.nodeIds().stream()).collect(Collectors.toSet());
        String names = network.members().stream().filter(member -> nodes.contains(member.nodeId()))
                .map(this::displayName).collect(Collectors.joining(", "));
        return (saved ? "Config · " : "Config Draft · ") + names;
    }

    void sharePluginConfig(List<NetworkResources.Copy> copies) {
        if (resourcesPanel == null || copies.isEmpty() || applyingNetworkChange) return;
        long generation = ++configGeneration;
        List<NetworkPathSync> rules = pluginRules(copies);
        if (rules.size() == 1) {
            openPathSync(rules.getFirst());
            return;
        }
        if (!rules.isEmpty()) {
            ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
            for (NetworkPathSync rule : rules) {
                menu.addIconItem(rule.name(), "folder.png", () -> pathSyncs.stream().filter(value -> value.id().equals(rule.id()))
                        .findFirst().ifPresent(this::openPathSync), String.join(", ", rule.paths()));
            }
            showContextMenu(getMouseX(), getMouseY(), menu);
            return;
        }
        if (!sharingReady || pathSyncServerMembers().size() < 2) {
            openTab(Section.SHARING);
            new Notification("File Sync Unavailable", sharingReady ? "Choose At Least Two Managed Backends" : "File Sync Requires ReSync On The Network", Notification.Type.WARN);
            return;
        }
        List<NetworkResources.Copy> installed = copies.stream().filter(copy -> copy.file().isEnabled() && !copy.file().pendingFile()).toList();
        if (installed.isEmpty()) {
            new Notification("No Active Copies", "Enable The Plugin Before Sharing Its Configuration", Notification.Type.WARN);
            return;
        }
        Set<String> ids = installed.stream().map(copy -> copy.server().view().id()).collect(Collectors.toCollection(LinkedHashSet::new));
        String plugin = installed.getFirst().file().getName();
        BooleanSupplier admitted = resourcesPanel.configAdmission();
        BooleanSupplier current = () -> networkChangeListenerRegistered && generation == configGeneration && admitted.getAsBoolean();
        int x = getMouseX();
        int y = getMouseY();
        NetworkPluginConfigs.discover(provider.serverHost(), installed, current).whenComplete((options, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current.getAsBoolean() || container() != resourcesContainer) return;
            Runnable browse = () -> editSharedFiles(plugin, ids.iterator().next(), ids, PathSelection.automatic());
            if (failure != null || options.isEmpty()) {
                if (failure != null) Notification.error("Could Not Find Plugin Files", rootMessage(failure), failure);
                browse.run();
                return;
            }
            Consumer<NetworkPluginConfigs.Option> choose = option -> {
                if (!current.getAsBoolean()) return;
                String source = ids.stream().filter(option.serverIds()::contains).findFirst().orElseThrow();
                editSharedFiles(plugin, source, ids, PathSelection.including(option.path()));
            };
            if (options.size() == 1) {
                choose.accept(options.getFirst());
                return;
            }
            ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
            for (NetworkPluginConfigs.Option option : options) {
                String names = installed.stream().filter(copy -> option.serverIds().contains(copy.server().view().id()))
                        .map(copy -> copy.server().name()).distinct().collect(Collectors.joining(", "));
                menu.addIconItem(option.path().substring(option.path().indexOf('/') + 1), "file.png", () -> choose.accept(option), names);
            }
            menu.addSeparator().addIconItem("Choose Files", "folder.png", () -> {
                if (current.getAsBoolean()) browse.run();
            }, "Browse " + plugin + " Files");
            showContextMenu(x, y, menu);
        }));
    }

    @Override
    public void updatePositions() {
        super.updatePositions();
        positionResourceHeader();
    }

    int resourceHeaderSpace() {
        int tabsEnd = tabsManager.getX() + (int) Math.ceil(tabsManager.scrollController().content());
        return resourcesContainer.getX() + resourcesContainer.getEffectiveWidth() - tabsEnd;
    }

    void positionResourceHeader() {
        if (resourcesPanel == null) return;
        if (container() != resourcesContainer) {
            resourcesPanel.hideHeader();
            return;
        }
        int top = tabsManager.getY() + tabsManager.getHeight() + 6;
        int headerWidth = resourcesPanel.headerWidth();
        boolean separate = headerWidth > 0 && headerWidth > resourceHeaderSpace();
        int body = separate ? top + tabsManager.getHeight() + 6 : top;
        if (resourcesContainer.getY() != body) {
            resourcesContainer.bounds(resourcesContainer.getX(), body, resourcesContainer.getWidth(), Math.max(80, height - body - 6));
            resourcesContainer.setAnchors(width, height);
            resourcesContainer.updateWidgetPositions();
        }
        resourcesPanel.positionHeader(separate ? top : tabsManager.getY());
    }

    private void populateResourcesTab(Container container) {
        resourcesPanel = new NetworkResourcesPanel(this, provider, container);
        resourcesPanel.sync(network, instancesById);
        schedulePresenceExpiry();
    }

    private void schedulePresenceExpiry() {
        nextPresenceExpiry = Long.MAX_VALUE;
        if (runtimeSnapshot == null || !runtimeSnapshot.connected()) return;
        long now = Clock.system().millis();
        for (NetworkRuntimeNodePresence node : runtimeSnapshot.nodes().values()) {
            if (node.fresh(now)) nextPresenceExpiry = Math.min(nextPresenceExpiry, node.expiresAt());
        }
        if (nextPresenceExpiry != Long.MAX_VALUE) FrameSchedule.deadline(nextPresenceExpiry);
    }

    void resourceServerMenu(NetworkOverviewProvider.ServerView view, Runnable browse) {
        NetworkMember member = network.members().stream().filter(value -> value.isManaged() && value.instanceId().equals(view.id())).findFirst().orElse(null);
        if (member == null) return;
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
        serverFileActions(menu, member);
        if (browse != null) menu.addIconItem("Browse Resources", "resources.png", browse, "Find Resources For " + view.name());
        showContextMenu(getMouseX(), getMouseY(), menu);
    }

    private void serverFileActions(ContextMenuWidget.Builder menu, NetworkMember member) {
        if (member.isManaged()) {
            menu.addIconItem("Open Files", "folder.png", () -> currentMember(member.nodeId()).ifPresent(value ->
                    openServerTool(value, ServerScreenHost.Action.FILE_EXPLORER)), "Browse " + displayName(member));
        }
        if (!member.isProxy() && (eligibleForReSync(member) || !member.isManaged() && member.resyncEnabled())) {
            menu.addIconItem("Open ReSync Studio", "ReSync.png", () -> openResources(member.nodeId()), "Edit Custom Content On " + displayName(member));
        }
    }

    void resourceInventoryChanged() {
        if (!contentReady || resourcesPanel == null) return;
        syncReSyncStatus();
        syncCommandStatus();
        syncAttentionRows();
        requestLayout(sharingContainer);
    }

    private Boolean installation(NetworkMember member) {
        if (!reSyncIssue(member).isBlank()) return null;
        Boolean checked = resourcesPanel == null ? null : resourcesPanel.reSyncInstalled(member.instanceId());
        if (checked != null) return checked;
        Boolean reported = reSyncInstalled.get(member.instanceId());
        return provider.reactorNetwork() && !Boolean.TRUE.equals(reported) ? null : reported;
    }

    private boolean inventoryPending() {
        return needsSharingInventory() && network.members().stream().filter(this::eligibleForReSync)
                .anyMatch(member -> installation(member) == null && reSyncIssue(member).isBlank());
    }

    private boolean inventoryFailed() {
        return network.members().stream().filter(this::sharingMember).anyMatch(member -> !reSyncIssue(member).isBlank());
    }

    private void retryInventory() {
        if (capabilities.keySet().stream().anyMatch(key -> key.startsWith("resyncInventory:"))) refresh();
        resourcesPanel.refresh();
    }

    private String externalStudioIssue(NetworkMember member) {
        if (!provider.resourcesCapability().supported()) return provider.resourcesCapability().reason();
        if (runtimeSnapshot == null || !runtimeSnapshot.connected()) return "Network Offline";
        NetworkRuntimeNodePresence presence = runtimeSnapshot.liveNode(member.nodeId(), Clock.system().millis()).orElse(null);
        if (presence == null || presence.status() == NetworkRuntimeNodeStatus.OFFLINE) return "External Server Offline";
        if (presence.status() == NetworkRuntimeNodeStatus.REVOKED) return "Server Access Revoked";
        return "";
    }

    @Override
    public void tick() {
        super.tick();
        if (!contentReady) return;
        long now = Clock.system().millis();
        if (resourcesPanel != null && (container() == resourcesContainer || container() == sharingContainer && needsSharingInventory())) resourcesPanel.tick(now);
        if (now >= nextPresenceExpiry) {
            if (contentReady) syncAttentionRows();
            schedulePresenceExpiry();
            if (network != null && serversContainer != null) {
                for (NetworkMember member : network.members()) {
                    MountableButtonWidget row = serverRows.get(member.nodeId());
                    if (row != null) updateMemberRow(serversContainer, row, member, runtimeSnapshot);
                }
            }
        }
        if (nextPresenceExpiry != Long.MAX_VALUE) FrameSchedule.deadline(nextPresenceExpiry);
    }

    private TextInputWidget secretInput(int limit, boolean editable) {
        TextInputWidget input = new TextInputWidget.Builder().size(200, 18).maxLength(limit).password(editable).active(editable).build();
        input.setCollaborationEnabled(false);
        secretInputs.add(input);
        return input;
    }

    private void watchConnection(BooleanSupplier admission) {
        if (!authListenerRegistered) {
            provider.addAuthStateListener(authListener);
            authListenerRegistered = true;
        }
        connectionKeyCurrent = admission;
    }

    private void clearSecretInputs() {
        secretInputs.forEach(input -> input.setText(""));
        secretInputs.clear();
        if (connectionKeyPopup != null) connectionKeyPopup.hide();
        connectionKeyPopup = null;
        connectionKeyCurrent = () -> false;
    }

    private void checkConnectionKey() {
        if (connectionKeyCurrent.getAsBoolean()) return;
        resourceGeneration++;
        openingResourceNode = "";
        clearSecretInputs();
    }

    private void operatorConnection() {
        NetworkOverviewProvider.NetworkCapability capability = provider.operatorCapability();
        if (!capability.supported()) {
            new Notification("Network Connection", capability.reason(), Notification.Type.INFO);
            return;
        }
        if (!openingResourceNode.isBlank()) return;
        BooleanSupplier admission = provider.mutationAdmission();
        watchConnection(admission);
        String operator = NetworkRuntimeIdentity.operatorNodeId(networkId);
        TextInputWidget endpoint = new TextInputWidget.Builder().placeholder("wss://").size(200, 18).maxLength(2048).build();
        TextInputWidget credential = secretInput(128, true);
        TextInputWidget token = secretInput(512, true);
        PopupWidget.Builder builder = new PopupWidget.Builder("Operator Access").width(352).onClose(this::clearSecretInputs);
        IconButton identity = new IconButton.Builder().label(operator).imagePath("person.png").size(180, 18).active(false).build();
        builder.addRow("Operator ID", identity, rowAction("copy.png", "Copy Operator ID", () -> {
            client.runtime().clipboardHandler().setClipboard(operator);
            new Notification("Operator ID Copied", network.name(), Notification.Type.SUCCESS);
        }));
        Runnable connect = () -> {
            if (!admission.getAsBoolean()) {
                clearSecretInputs();
                return;
            }
            NetworkEditorConnection connection;
            try {
                connection = new NetworkEditorConnection(endpoint.getText(), credential.getText(), token.getText());
            } catch (RuntimeException failure) {
                Notification.error("Connection Details Invalid", rootMessage(failure), failure);
                return;
            }
            clearSecretInputs();
            long generation = ++resourceGeneration;
            provider.configureOperator(networkId, connection).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                if (generation != resourceGeneration || !networkChangeListenerRegistered || !admission.getAsBoolean()) return;
                if (failure != null) {
                    Notification.error("Network Connection Failed", rootMessage(failure), failure);
                    return;
                }
                runtimeSnapshot = null;
                new Notification("Operator Access Saved", network.name(), Notification.Type.SUCCESS);
                refresh();
            }));
        };
        endpoint.onEnter = connect;
        credential.onEnter = connect;
        token.onEnter = connect;
        builder.addRow("Secure Hub Endpoint", endpoint, rowAction("link.png", "Connect Operator", connect));
        builder.addRow(new TitledRowWidget.Builder().fieldSpacing(4).minFieldWidth(132)
                .addField("Operator Credential", "For An Existing Connection", credential)
                .addField("Enrollment Token", "For A New Connection", token).build());
        connectionKeyPopup = showPopup(builder.build());
    }

    private void openResources(String nodeId) {
        NetworkMember member = currentMember(nodeId).filter(value -> !value.isProxy()).orElse(null);
        if (member == null || !openingResourceNode.isBlank()) return;
        if (member.isManaged()) {
            openServerTool(member, ServerScreenHost.Action.RESYNC_STUDIO);
            return;
        }
        String issue = externalStudioIssue(member);
        if (!issue.isBlank()) {
            new Notification("Studio Unavailable", issue, Notification.Type.WARN);
            return;
        }
        long generation = ++resourceGeneration;
        openingResourceNode = nodeId;
        BooleanSupplier current = () -> generation == resourceGeneration && networkChangeListenerRegistered
                && currentMember(nodeId).filter(member::equals).isPresent();
        Async<Void> opening;
        try {
            opening = provider.openResources(this, networkId, nodeId, current);
        } catch (RuntimeException failure) {
            opening = Async.failed(failure);
        }
        opening.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (generation != resourceGeneration || !networkChangeListenerRegistered) return;
            openingResourceNode = "";
            if (failure != null && current.getAsBoolean()) {
                Notification.error("Studio Unavailable", rootMessage(failure), failure);
            }
        }));
    }

    private void openServerTool(NetworkMember member, ServerScreenHost.Action action) {
        openServerTool(member, action, null);
    }

    private void openServerTool(NetworkMember member, ServerScreenHost.Action action, String softwareSetting) {
        NetworkOverviewProvider.ServerView server = instancesById.get(member.instanceId());
        ServerScreenHost host = provider.serverHost();
        if (server == null || host == null || server.serverId().isBlank()) {
            new Notification("Server Unavailable", displayName(member), Notification.Type.WARN);
            return;
        }
        Object target = resourcesPanel == null ? null : resourcesPanel.target(server.id());
        long generation = ++toolGeneration;
        BooleanSupplier admitted = provider.mutationAdmission();
        Async<Map<String, Object>> lookup = target == null ? provider.serverTargets(List.of(server)) : Async.completed(Map.of(server.id(), target));
        lookup.whenComplete((targets, failure) -> ScreenManager.getInstance().execute(() -> {
            if (generation != toolGeneration || !networkChangeListenerRegistered || !admitted.getAsBoolean()
                    || currentMember(member.nodeId()).filter(member::equals).isEmpty()) return;
            Object resolved = targets == null ? null : targets.get(server.id());
            ServerModels.ClientServerView view = resolved == null ? null : host.serverView(resolved);
            if (failure != null || view == null) {
                Notification.error("Server Unavailable", failure == null ? displayName(member) : rootMessage(failure), failure);
                return;
            }
            ServerScreenHost.ActionAvailability availability = host.serverActionAvailability(view, action);
            if (!availability.available()) {
                new Notification("Action Unavailable", availability.reason(), Notification.Type.WARN);
                return;
            }
            switch (action) {
                case FILE_EXPLORER -> host.openFileExplorer(this, view);
                case SERVER_CONFIGURATION -> {
                    if (softwareSetting == null) host.openServerConfiguration(this, view);
                    else {
                        host.openServerConfiguration(this, view, "Software Settings", null, softwareSetting);
                        new Notification("Managed By The Network", "Starting The Network Or Reapplying Settings Can Restore The Saved " + softwareSetting, Notification.Type.INFO);
                    }
                }
                case RESYNC_STUDIO -> host.openReSyncStudio(this, view);
                default -> throw new IllegalArgumentException("Unknown Server Tool");
            }
        }));
    }

    private void requestLayout(Container container) {
        if (!batchingLayout && container != null) {
            container.updateWidgetPositions();
        }
    }

    private void populateOverviewTab(Container container) {
        int topologyWidth = Math.max(220, container.getEffectiveWidth() - 8);
        topologyWidget = new NetworkTopologyWidget(this, 0, 0, topologyWidth,
                NetworkTopologyWidget.preferredHeight(topologyWidth, network.members().size()), network, discovery.observations(),
                () -> runtimeSnapshot, null, () -> transferFailureHeat, this::displayName, this::memberState, this::memberIcon,
                this::openMember);
        topologyWidget.setMemberMenu(this::memberMenu);
        topologyWidget.setRuleEditor(id -> {
            openTab(Section.JOIN_RULES);
            joinRules.editById(id);
        }, NetworkJoinRules::share);
        container.addWidget(topologyWidget);
        activitySetting = new PanelSection("In Progress", true);
        container.addWidget(activitySetting);
        issuesSetting = new PanelSection("Network Checks", true);
        issuesSetting.setVisible(false);
        container.addWidget(issuesSetting);
        activityFeed = new NetworkActivityFeed(this::historyRows, this::memberMenu, this::revealActivity);
        container.addWidget(activityFeed.widget());
        syncOverview();
        requestLayout(container);
    }

    private void syncOverview() {
        savedChecks.clear();
        for (NetworkValidationIssue issue : discovery.issues()) {
            if (issue.severity() == NetworkValidationIssue.Severity.INFO || "member.external.unmanaged".equals(issue.code())) continue;
            savedChecks.put("issue:" + issue.code() + ":" + issue.subject(), discoveryItem(issue));
        }
        for (NetworkIncident incident : incidents) {
            if (incident.status() != NetworkIncidentStatus.OPEN || incident.source() == NetworkIncidentSource.DISCOVERY
                    || incident.source() == NetworkIncidentSource.RUNTIME && incident.type().startsWith("runtime.")) continue;
            savedChecks.put("incident:" + incident.incidentId(), new AttentionItem(incident.summary(), incident.detail(), "",
                    incident.severity() == NetworkIncidentSeverity.CRITICAL, attentionMember(incident.nodeId()), Section.SERVERS));
        }
        syncActivityRows();
        syncAttentionRows();
    }

    private boolean running(NetworkMember member) {
        String state = memberState(member);
        return "RUNNING".equals(state) || "SAVED".equals(state) || "SAVING".equals(state);
    }

    private boolean needsSharingInventory() {
        return network != null && (!provider.reactorNetwork() || network.runtime().enabled());
    }

    private boolean eligibleForReSync(NetworkMember member) {
        NetworkOverviewProvider.ServerView server = instancesById.get(member.instanceId());
        return member.isManaged() && (server == null || server.supportsReSync());
    }

    private boolean sharingMember(NetworkMember member) {
        return eligibleForReSync(member) && (member.isProxy() || member.resyncEnabled());
    }

    private boolean reSyncAvailable() {
        return network != null && network.runtime().enabled() && network.proxyMember() != null
                && network.members().stream().anyMatch(member -> !member.isProxy() && sharingMember(member))
                && network.members().stream().filter(this::sharingMember).allMatch(member -> Boolean.TRUE.equals(installation(member)));
    }

    private boolean canAddReSyncServers() {
        return !provider.reactorNetwork() && networkSupports("resync")
                && network.members().stream().anyMatch(member -> !member.isProxy() && !member.resyncEnabled() && eligibleForReSync(member));
    }

    private boolean networkSupports(String operation) {
        if (capabilities.isEmpty()) return true;
        NetworkOverviewProvider.NetworkCapability capability = capabilities.get(operation);
        return capability != null && capability.supported();
    }

    private boolean requireNetworkCapability(String operation) {
        if (applyingNetworkChange) return false;
        if (networkSupports(operation)) return true;
        NetworkOverviewProvider.NetworkCapability capability = capabilities.get(operation);
        String reason = capability == null || capability.reason().isBlank() ? "Network Operation Is Unavailable" : capability.reason();
        new Notification("Action Unavailable", reason, Notification.Type.WARN);
        return false;
    }

    private void populateSharingTab(Container container) {
        sharingOptions.clear();
        sharingQuery = "";
        sharingDisclosure.clear();
        sharingReady = reSyncAvailable();
        pathSyncRows.clear();
        playerDataRows.clear();
        reSyncInstall = networkAction("Choose Servers", () -> {
            if (inventoryFailed()) retryInventory();
            else setupNetworkReSync();
        });
        sharingStatus = new MountableButtonWidget.Builder("Network Sharing").description("ReSync Required").addWidget(reSyncInstall).build();
        reSyncSetting = new Setting.Builder("ReSync").addRow("", sharingStatus).build();
        container.addWidget(reSyncSetting);

        pathSyncSetting = new PanelSection("Shared Files", true);
        playerDataSetting = new PanelSection("Player Groups", true);
        container.addWidget(pathSyncSetting);
        container.addWidget(playerDataSetting);
        syncPathSyncRows();
        syncPlayerDataRows();

        ConfigOption<Boolean> chatEnabled = ConfigOption.<Boolean>builder("Enabled").description("Send Chat Messages Between Servers With ReSync Enabled")
                .bind(() -> sharedChat, value -> sharedChat = value).defaultValue(false).resettable(false).dependsOn(() -> sharingReady).build();
        ConfigOption<NetworkSharedDataPolicy.SelectionMode> channelMode = ConfigOption.<NetworkSharedDataPolicy.SelectionMode>builder("Channels").description("Choose Which Channels Reach Other Servers")
                .options(List.of(NetworkSharedDataPolicy.SelectionMode.values())).display(this::selectionModeLabel)
                .bind(() -> chatChannelMode, value -> chatChannelMode = value).defaultValue(NetworkSharedDataPolicy.SelectionMode.ALL)
                .resettable(false).dependsOn(() -> sharingReady).visibleWhen(chatEnabled::get).build();
        ConfigOption<String> channelList = ConfigOption.<String>builder("Channel Names").description("Separate Channel Names With Commas")
                .bind(() -> chatChannels, value -> chatChannels = value).defaultValue("").resettable(false).dependsOn(() -> sharingReady)
                .visibleWhen(() -> chatEnabled.get() && channelMode.get() != NetworkSharedDataPolicy.SelectionMode.ALL).build();
        ConfigOption<Long> retention = ConfigOption.<Long>builder("Keep Offline Messages").description("How Long To Store Messages For Offline Servers")
                .options(List.of(60_000L, 120_000L, 900_000L, 3_600_000L, 86_400_000L)).display(this::durationLabel)
                .bind(() -> chatRetentionMillis, value -> chatRetentionMillis = value).defaultValue(120_000L)
                .resettable(false).dependsOn(() -> sharingReady).visibleWhen(chatEnabled::get).build();
        addSharingPolicy(container, "Shared Chat", chatEnabled, channelMode, channelList, retention);

        ConfigOption<Boolean> resourcesEnabled = ConfigOption.<Boolean>builder("Enabled")
                .description("Sync Custom ReSync Content Across Servers. Run /resync network status On Each Server To Check For Blocked Content.")
                .bind(() -> sharedResources, value -> sharedResources = value).defaultValue(false).resettable(false).dependsOn(() -> sharingReady).build();
        ConfigOption<NetworkSharedDataPolicy.SelectionMode> typeMode = ConfigOption.<NetworkSharedDataPolicy.SelectionMode>builder("Content Types").description("Choose Which Types Of Content To Sync")
                .options(List.of(NetworkSharedDataPolicy.SelectionMode.values())).display(this::selectionModeLabel)
                .bind(() -> resourceTypeMode, value -> resourceTypeMode = value).defaultValue(NetworkSharedDataPolicy.SelectionMode.ALL)
                .resettable(false).dependsOn(() -> sharingReady).visibleWhen(resourcesEnabled::get).build();
        ConfigOption<String> typeList = ConfigOption.<String>builder("Type Names").description("Separate Content Types With Commas")
                .bind(() -> resourceTypes, value -> resourceTypes = value).defaultValue("").resettable(false).dependsOn(() -> sharingReady)
                .visibleWhen(() -> resourcesEnabled.get() && typeMode.get() != NetworkSharedDataPolicy.SelectionMode.ALL).build();
        ConfigOption<NetworkSharedDataPolicy.ConflictPolicy> conflicts = ConfigOption.<NetworkSharedDataPolicy.ConflictPolicy>builder("Conflicts").description("Choose Which Copy Wins When Both Change")
                .options(List.of(NetworkSharedDataPolicy.ConflictPolicy.values())).display(this::conflictPolicyLabel)
                .bind(() -> resourceConflictPolicy, value -> resourceConflictPolicy = value).defaultValue(NetworkSharedDataPolicy.ConflictPolicy.NETWORK_WINS)
                .resettable(false).dependsOn(() -> sharingReady).visibleWhen(resourcesEnabled::get).build();
        ConfigOption<Integer> maximumSize = ConfigOption.<Integer>builder("File And Content Limit").description("Larger Files And Items Stay On Their Original Server")
                .editor(ConfigOption.Editor.DROPDOWN).options(List.of(65_536, 262_144, 500_000)).display(this::sizeLabel)
                .bind(() -> maximumPayloadBytes, value -> maximumPayloadBytes = value).defaultValue(NetworkSharedDataPolicy.DEFAULT_MAXIMUM_PAYLOAD_BYTES)
                .resettable(false).dependsOn(() -> sharingReady).build();
        addSharingPolicy(container, "ReSync Content", resourcesEnabled, typeMode, typeList, conflicts, maximumSize);
        syncReSyncStatus();
        requestLayout(container);
    }

    private void addSharingPolicy(Container container, String title, ConfigOption<Boolean> enabled, ConfigOption<?>... fields) {
        PanelSection section = new PanelSection(title, false);
        List<ConfigOption<?>> options = new ArrayList<>();
        options.add(enabled);
        options.addAll(List.of(fields));
        List<PanelContent.Entry> entries = new ArrayList<>();
        for (ConfigOption<?> option : options) {
            sharingOptions.add(option);
            SettingEntryWidget row = SettingWidgetFactory.createWidget(option);
            row.setHint(option.getDescription());
            entries.add(new PanelContent.Entry(row));
            option.addChangeListener(value -> filterSharingSection(section));
        }
        section.setEntries(entries);
        section.setTitleBadge(enabled.get() ? "On" : "Off");
        enabled.addChangeListener(value -> section.setTitleBadge(value ? "On" : "Off"));
        container.addWidget(section);
        filterSharingSection(section);
    }

    private void filterSharingSection(PanelSection section) {
        boolean searching = !sharingQuery.isBlank();
        boolean titleMatch = !searching || SearchUtils.getMatchScore(section.getTitle(), sharingQuery) >= 0.72;
        section.filter(widget -> (!(widget instanceof SettingEntryWidget entry) || entry.getOption().isVisible())
                && (titleMatch || SearchUtils.getMatchScore(widget.getMessage(), sharingQuery) >= 0.72));
        if (searching && section.isVisible()) {
            sharingDisclosure.putIfAbsent(section, section.isCollapsed);
            if (section.isCollapsed) section.collapse(false);
        } else if (!searching && sharingDisclosure.containsKey(section)) {
            section.collapse(sharingDisclosure.remove(section));
        }
    }

    private List<AnimatedWidget> sharingSections() {
        return sharingSummary == null ? sharingContainer.getWidgets() : sharingSummary.widgets();
    }

    private void filterSharing(String query) {
        if (sharingEditor != null) {
            sharingEditor.filter(query);
            return;
        }
        sharingQuery = query.trim();
        for (AnimatedWidget widget : sharingSections()) {
            if (widget instanceof PanelSection section) filterSharingSection(section);
            else if (widget instanceof Setting setting) setting.filter(sharingQuery);
        }
    }

    private void refreshSharing(NetworkDefinition previous) {
        NetworkSharedDataPolicy before = previous.sharedDataPolicy();
        NetworkSharedDataPolicy latest = network.sharedDataPolicy();
        if (pathSyncs.equals(before.pathSyncs()) && !pathSyncs.equals(latest.pathSyncs())) {
            pathSyncs = latest.pathSyncs();
            syncPathSyncRows();
        } else if (!before.pathSyncs().equals(latest.pathSyncs())) {
            resourcesPanel.syncConfigurations();
        }
        pathSyncSetting.setTitleBadge(pathSyncs.equals(latest.pathSyncs()) ? "" : "Save To Apply");
        if (!before.equals(latest) || !previous.features().equals(network.features())) {
            if (sharedChat == previous.featureEnabled(NetworkDefinition.FEATURE_SHARED_CHAT)) sharedChat = network.featureEnabled(NetworkDefinition.FEATURE_SHARED_CHAT);
            if (sharedResources == previous.featureEnabled(NetworkDefinition.FEATURE_SHARED_RESOURCES)) sharedResources = network.featureEnabled(NetworkDefinition.FEATURE_SHARED_RESOURCES);
            if (chatChannelMode == before.chatChannelMode()) chatChannelMode = latest.chatChannelMode();
            if (commaSet(chatChannels).equals(before.chatChannels())) chatChannels = String.join(", ", latest.chatChannels());
            if (chatRetentionMillis == before.chatRetentionMillis()) chatRetentionMillis = latest.chatRetentionMillis();
            if (resourceTypeMode == before.resourceTypeMode()) resourceTypeMode = latest.resourceTypeMode();
            if (commaSet(resourceTypes).equals(before.resourceTypes())) resourceTypes = String.join(", ", latest.resourceTypes());
            if (resourceConflictPolicy == before.resourceConflictPolicy()) resourceConflictPolicy = latest.resourceConflictPolicy();
            if (maximumPayloadBytes == before.maximumPayloadBytes()) maximumPayloadBytes = latest.maximumPayloadBytes();
            for (AnimatedWidget widget : sharingSections()) {
                if (!(widget instanceof PanelSection section) || section == playerDataSetting || section == pathSyncSetting) continue;
                for (PopupWidget.PopupRow row : section.getRows()) {
                    if (row.getWidgets().getFirst() instanceof SettingEntryWidget entry && !entry.isFocused()) entry.getOption().refresh();
                }
            }
        }
    }

    private String reSyncIssue(NetworkMember member) {
        NetworkOverviewProvider.NetworkCapability capability = capabilities.get("resyncInventory:" + member.instanceId());
        if (capability != null && !capability.supported()) return capability.reason();
        return resourcesPanel == null ? "" : resourcesPanel.reSyncIssue(member.instanceId());
    }

    private void syncReSyncStatus() {
        if (reSyncSetting == null) return;
        String issues = network.members().stream().filter(this::sharingMember).filter(member -> !reSyncIssue(member).isBlank())
                .map(member -> displayName(member) + ": " + reSyncIssue(member)).collect(Collectors.joining(" • "));
        sharingReady = reSyncAvailable();
        boolean checking = issues.isBlank() && inventoryPending();
        String required = checking ? "Checking ReSync On Compatible Servers" : sharingReady
                ? "ReSync Is Configured On Selected Servers" : "Choose Servers For Live Status And Sharing";
        if (!networkSupports("resync") && capabilities.containsKey("resync")) required = capabilities.get("resync").reason();
        if (provider.reactorNetwork() && !network.runtime().enabled()) required = "This Host Does Not Support ReSync Network Sharing";
        sharingStatus.setDescription(issues.isBlank() ? required : issues);
        sharingStatus.setHint(sharingStatus.description);
        reSyncInstall.setMessage(!issues.isBlank() ? "Retry" : provider.reactorNetwork() ? "Set Up ReSync" : "Choose Servers");
        reSyncInstall.setVisible(!issues.isBlank() || !checking && networkSupports("resync"));
        reSyncInstall.setActive(!applyingNetworkChange && !checking);
        boolean visible = !sharingReady || canAddReSyncServers();
        reSyncSetting.setVisible(visible);
        if (visible) reSyncSetting.fitContentHeight();
        if (contentReady && section == Section.SHARING) syncHeaderActions();
    }

    private String sharingUnavailableReason() {
        if (network == null || sharingStatus == null) return "Network Unavailable";
        if (!sharingReady) return sharingStatus.description;
        if (pathSyncServerMembers().size() < 2) return "Add At Least Two Managed Servers";
        return "";
    }

    private void populateSettingsTab(Container container) {
        networkName = ConfigOption.<String>builder("Network Name")
                .description("Display Name In The Server Manager And Network Tabs")
                .bind(() -> network.name(), null).defaultValue(network.name()).resettable(false)
                .dependsOn(() -> networkSupports("save") && !applyingNetworkChange).build();
        identitySetting = new Setting.Builder("General").addOption(networkName).build();
        container.addWidget(identitySetting);

        NetworkOverviewProvider.ServerView proxy = instancesById.get(network.proxyInstanceId());
        if (provider.reactorNetwork() && proxy != null && proxy.managed() && proxy.proxy() && !proxy.serverId().isBlank()) {
            if (subdomain == null) {
                subdomain = new ServerSubdomainSettingsController(RemotelyClient.INSTANCE, proxy.serverId(), true);
                subdomain.network(network.networkId());
                subdomain.owner(() -> this);
                subdomain.onChanged(() -> requestLayout(settingsContainer));
            }
            subdomain.settings().forEach(container::addWidget);
        } else if (!provider.reactorNetwork()) {
            ServerScreenHost host = RemotelyClient.INSTANCE.getHost().serverScreenHost(RemotelyClient.INSTANCE);
            ServerModels.ClientServerView server = host.reProxyNetworkServer(network.proxyInstanceId());
            if (server != null) {
                if (networkAddress == null) {
                    networkAddress = new ReProxyServerSettingsController(host, server, host.reProxyTarget(server), true);
                    networkAddress.owner(() -> this);
                    networkAddress.onChanged(() -> requestLayout(settingsContainer));
                }
                networkAddress.getSettings().forEach(container::addWidget);
            }
        }

        proxyAccess = new PanelSection("Proxy Access", false);
        proxyAccessRevision = -1;
        proxyAccessCollapsed = null;
        container.addWidget(proxyAccess);
        syncSettings();
        requestLayout(container);
    }

    private void syncSettings() {
        identitySetting.refreshState();
        syncCommandStatus();
        syncProxyAccess();
    }

    private void syncProxyAccess() {
        if (proxyAccess == null || proxyAccessRevision == network.revision() && proxyAccessRules.equals(routingGroups)) return;
        proxyAccessRevision = network.revision();
        proxyAccessRules = routingGroups;
        String mode = switch (network.forwarding().mode()) {
            case BUNGEEGUARD -> "BungeeGuard";
            case NONE -> "Forwarding Off";
            default -> titleCase(network.forwarding().mode().name()) + " Forwarding";
        };
        proxyAccess.setTitleBadge(mode + (network.forwarding().needsRepair() ? " · Repair Needed" : ""));
        NetworkMember proxy = network.proxyMember();
        String port = !network.entryPoints().isEmpty() ? Integer.toString(network.entryPoints().getFirst().port())
                : proxy == null ? "" : Integer.toString(proxy.port());
        List<RoutingGroup> rules = routingGroups;
        String hosts = rules.stream().flatMap(rule -> rule.forcedHosts().stream()).distinct().sorted().collect(Collectors.joining(", "));
        List<RoutingGroup> addressed = rules.stream().filter(rule -> !rule.forcedHosts().isEmpty()).toList();
        Runnable editHosts = rules.size() <= 1 ? () -> editJoinAddresses(rules.isEmpty() ? "" : rules.getFirst().id())
                : addressed.size() == 1 ? () -> editJoinAddresses(addressed.getFirst().id()) : null;
        proxyAccess.setEntries(List.of(
                accessValue("Player Port", port, "Where Velocity Listens For Player Connections", "Edit Listen Address",
                        proxy == null ? null : () -> openServerTool(proxy, ServerScreenHost.Action.SERVER_CONFIGURATION, "Listen Address"), menu -> {
                            if (!port.isBlank()) menu.addIconItem("Copy Port", "copy.png", () -> client.runtime().clipboardHandler().setClipboard(port), port);
                            addForwardingRepair(menu);
                        }),
                accessValue("Forced Hosts", hosts, "Join Addresses That Route Players To Specific Servers", "Edit Join Addresses", editHosts, menu -> {
                    if (rules.size() > 1) {
                        for (RoutingGroup rule : rules) {
                            if (editHosts != null && !rule.forcedHosts().isEmpty()) continue;
                            menu.addIconItem("Edit " + rule.name(), "edit.png", () -> editJoinAddresses(rule.id()), String.join(", ", rule.forcedHosts()));
                        }
                    }
                    if (!hosts.isBlank()) menu.addIconItem("Copy Hostnames", "copy.png", () -> client.runtime().clipboardHandler().setClipboard(hosts), hosts);
                }),
                accessValue("Proxy Authentication", network.forwarding().proxyOnlineMode() ? "Online Mode" : "Offline Mode",
                        "Online Mode Verifies Player Accounts With Mojang", "Edit Online Mode",
                        proxy == null ? null : () -> openServerTool(proxy, ServerScreenHost.Action.SERVER_CONFIGURATION, "Online Mode"), menu -> {
                            if (proxy != null) menu.addIconItem("Edit Player Forwarding", "edit.png",
                                    maintenanceAction(() -> openServerTool(proxy, ServerScreenHost.Action.SERVER_CONFIGURATION, "Player Forwarding")), mode);
                            addForwardingRepair(menu);
                        }),
                accessValue("Backend Firewall", network.forwarding().firewallVerified() ? "Owner Confirmed" : "Unverified",
                        "Allow Only The Proxy Through Your Host Firewall", "Backend Access", null, this::backendAccessMenu)));
        filterProxyAccess(queries.getOrDefault(settingsContainer, ""));
    }

    private void editJoinAddresses(String id) {
        openTab(Section.JOIN_RULES);
        joinRules.editAddresses(id);
    }

    private void backendAccessMenu(ContextMenuWidget.Builder menu) {
        for (NetworkMember member : network.members()) {
            if (member.isProxy()) continue;
            if (member.isManaged()) {
                menu.addIconItem("Edit Server IP · " + displayName(member), "edit.png",
                        maintenanceAction(() -> openServerTool(member, ServerScreenHost.Action.SERVER_CONFIGURATION, "Server IP")),
                        "Choose The Local Listen Address. Firewall Rules Are Managed By The Host");
            } else {
                String address = member.address() + ":" + member.port();
                menu.addIconItem("Copy Address · " + displayName(member), "copy.png", () -> client.runtime().clipboardHandler().setClipboard(address), address);
            }
        }
    }

    private PanelContent.Entry accessValue(String label, String value, String description, String action, Runnable edit,
                                           Consumer<ContextMenuWidget.Builder> options) {
        String shown = value.isBlank() ? "None" : value;
        Runnable open = () -> {
            if (applyingNetworkChange) return;
            ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
            if (edit != null) menu.addIconItem(action, "edit.png", maintenanceAction(edit), description);
            options.accept(menu);
            if (networkSupports("preflight")) menu.addIconItem("Test Joins", "flow.png", maintenanceAction(this::runPreflight), "Check Player Routes Through The Proxy");
            showContextMenu(getMouseX(), getMouseY(), menu);
        };
        Runnable select = edit == null ? open : maintenanceAction(edit);
        MountableButtonWidget row = new MountableButtonWidget(label + " · " + shown, "", description,
                List.of(rowAction("ContextMenu.png", label + " Actions", open)), select) {
            @Override
            public void onClick(double x, double y, int button) {
                if (button == 1) open.run();
                else super.onClick(x, y, button);
            }
        };
        row.setHint(edit == null ? label + " Actions" : action);
        row.setMessage(label + " " + shown + " " + action + " " + description);
        return new PanelContent.Entry(row);
    }

    private void filterProxyAccess(String query) {
        if (proxyAccess == null) return;
        boolean searching = !query.isBlank();
        boolean all = !searching || SearchUtils.getMatchScore(proxyAccess.getTitle(), query) >= 0.72;
        proxyAccess.filter(row -> all || SearchUtils.getMatchScore(row.getMessage(), query) >= 0.72);
        if (searching && proxyAccess.isVisible()) {
            if (proxyAccessCollapsed == null) proxyAccessCollapsed = proxyAccess.isCollapsed;
            if (proxyAccess.isCollapsed) proxyAccess.collapse(false);
        } else if (!searching && proxyAccessCollapsed != null) {
            proxyAccess.collapse(proxyAccessCollapsed);
            proxyAccessCollapsed = null;
        }
    }

    private void openCommands() {
        if (applyingNetworkChange || commandsPopup != null) return;
        commandAdmission = provider.mutationAdmission();
        PopupWidget.Builder commands = new PopupWidget.Builder("Network Commands").width(356).onClose(this::closeCommands);
        TextInputWidget command = new TextInputWidget.Builder().placeholder("Proxy Command").maxLength(2048).size(180, 18).build();
        command.onEnter = () -> executeProxyCommand(command);
        runCommandButton = rowAction("terminal.png", "Run Command", command.onEnter);
        TextInputWidget broadcast = new TextInputWidget.Builder().placeholder("Message Every Player").maxLength(8192).size(180, 18).build();
        broadcast.onEnter = () -> broadcastMessage(broadcast);
        broadcastButton = rowAction("chat.png", "Send Broadcast", broadcast.onEnter);
        if (networkSupports("command")) commands.addRow("Proxy Console", command, runCommandButton);
        if (networkSupports("broadcast")) commands.addRow("Broadcast", broadcast, broadcastButton);
        commandsPopup = showPopup(commands.build());
        syncCommandStatus();
    }

    private void closeCommands() {
        if (commandsPopup != null) commandsPopup.hide();
        commandsPopup = null;
        commandAdmission = null;
        commandStatus = null;
        runCommandButton = null;
        broadcastButton = null;
    }

    private void syncCommandStatus() {
        if (commandsPopup == null || network == null) return;
        if (!commandAdmission.getAsBoolean()) {
            closeCommands();
            return;
        }
        String status = "";
        if (!provider.reactorNetwork() && (runtimeSnapshot == null || !runtimeSnapshot.connected())) {
            NetworkMember proxy = network.proxyMember();
            if (!network.runtime().enabled() || proxy != null && Boolean.FALSE.equals(installation(proxy))) {
                status = networkSupports("resync") ? "Set Up ReSync In Maintenance" : "ReSync Unavailable";
            } else if (canStart(memberState(proxy))) status = "Start The Proxy";
            else if (runtimeSnapshot != null && runtimeSnapshot.state() == NetworkRuntimeConnectionState.UNAVAILABLE) status = "ReSync Offline";
            else status = "Waiting For ReSync";
        }
        if (!status.equals(commandStatus)) {
            commandStatus = status;
            commandsPopup.setTitleBadge(status);
            runCommandButton.setHint(status.isEmpty() ? "Run Command" : status);
            broadcastButton.setHint(status.isEmpty() ? "Send Broadcast" : status);
        }
        runCommandButton.setActive(!applyingNetworkChange && status.isEmpty() && networkSupports("command"));
        broadcastButton.setActive(!applyingNetworkChange && status.isEmpty() && networkSupports("broadcast"));
    }

    private boolean commandReady(String operation) {
        if (!requireNetworkCapability(operation)) return false;
        syncCommandStatus();
        if (commandsPopup == null) return false;
        if (commandStatus.isEmpty()) return true;
        new Notification("Commands Unavailable", commandStatus, Notification.Type.INFO);
        return false;
    }

    private IconButton confirmButton(String label, String icon, String hint, Runnable action) {
        return new IconButton.Builder().label(label).imagePath(icon).hint(hint).hintDelay(0.15f)
                .size(112, 18).animateElevation(false).onClick(action).build();
    }

    private Runnable maintenanceAction(Runnable action) {
        long revision = network.revision();
        BooleanSupplier current = provider.mutationAdmission();
        return () -> {
            if (!current.getAsBoolean()) {
                new Notification("Account Changed", "Reopen The Network To Continue", Notification.Type.WARN);
                return;
            }
            if (!applyingNetworkChange && confirmRevision(revision)) action.run();
        };
    }

    private void addForwardingRepair(ContextMenuWidget.Builder menu) {
        if (networkSupports("reconcile")) {
            if (!provider.reactorNetwork() && network.forwarding().needsRepair()) {
                menu.addIconItem("Repair Forwarding", "reload.png", maintenanceAction(() -> confirmForwarding(true)), "Set Up Modern Forwarding And A New Key");
            } else {
                menu.addIconItem("Reapply Settings", "reload.png", maintenanceAction(this::reconcile), "Write Saved Routing And Forwarding Settings To Servers");
            }
        }
    }

    private void openMaintenance() {
        if (!contentReady || applyingNetworkChange) return;
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
        if (networkSupports("command") || networkSupports("broadcast")) {
            menu.addIconItem("Network Commands", "terminal.png", maintenanceAction(this::openCommands), "Run A Proxy Command Or Broadcast A Message");
        }
        if (networkSupports("preflight")) menu.addIconItem("Test Joins", "flow.png", maintenanceAction(this::runPreflight), "Check How Players Reach Each Server");
        addForwardingRepair(menu);
        boolean install = !reSyncAvailable() && networkSupports("resync") || canAddReSyncServers();
        boolean operator = provider.operatorCapability().supported();
        boolean modern = network.forwarding().mode() == ForwardingMode.MODERN;
        boolean view = modern && network.members().stream().anyMatch(member -> !member.isManaged());
        boolean replace = modern && networkSupports("secretRotation");
        if (install || operator || view || replace) menu.addSeparator();
        if (install) reSyncMenuAction(menu);
        if (operator) menu.addIconItem("Operator Access", "link.png", maintenanceAction(this::operatorConnection), "Connect To An External Hub");
        if (view) {
            NetworkOverviewProvider.NetworkCapability key = provider.connectionKeyCapability();
            if (key.supported()) menu.addIconItem("View Forwarding Key", "shades.png", maintenanceAction(this::openConnectionKey), "Configure An External Server");
            else if (!provider.reactorNetwork() && network.proxyMember() != null) {
                menu.addIconItem("Open Proxy Files", "folder.png", maintenanceAction(() -> openServerTool(network.proxyMember(), ServerScreenHost.Action.FILE_EXPLORER)),
                        "Find The Forwarding Key In forwarding.secret");
            } else menu.addIconItem("View Forwarding Key", new IconButton.Builder().imagePath("shades.png").size(18, 18).active(false).build(), key.reason());
        }
        if (replace) menu.addIconItem("Replace Forwarding Key", "rotate.png", maintenanceAction(() -> confirmForwarding(false)), "Invalidate The Old Key And Update Managed Servers");
        if (networkSupports("dissolve")) {
            menu.addSeparator().addIconItem("Dissolve Network", "unmerge.png", maintenanceAction(this::confirmDissolve), "Disconnect Servers And Keep Their Files", ThemeManager.getAccent("danger"));
        }
        showContextMenu(getMouseX(), getMouseY(), menu);
    }

    private void reSyncMenuAction(ContextMenuWidget.Builder menu) {
        if (inventoryPending() || inventoryFailed()) {
            menu.addIconItem("Check ReSync", "ReSync.png", maintenanceAction(() -> openTab(Section.SHARING)), "Review Installation On Managed Servers In Sharing");
        } else {
            menu.addIconItem("Set Up ReSync", "ReSync.png", maintenanceAction(this::setupNetworkReSync), "Enable Commands And Sharing On Managed Servers");
        }
    }

    private void confirmDissolve() {
        if (!requireNetworkCapability("dissolve")) return;
        long managed = network.members().stream().filter(NetworkMember::isManaged).count();
        long external = network.members().size() - managed;
        String changes = "Restore " + managed + (managed == 1 ? " managed server" : " managed servers") + " to independent use";
        if (external > 0) changes += " and disconnect " + external + (external == 1 ? " external server" : " external servers");
        changes += ". Join rules and shared ReSync settings will be removed. Server files and worlds will stay in place.";
        confirmMaintenance("Dissolve Network", "unmerge.png", changes, this::dissolve);
    }

    private void confirmForwarding(boolean repair) {
        if (!requireNetworkCapability(repair ? "reconcile" : "secretRotation")) return;
        String changes = repair ? "Enable modern forwarding with a new key." : "The current key will stop working.";
        changes += " Stop all managed servers first.";
        if (network.members().stream().anyMatch(member -> !member.isManaged())) changes += " Update external servers with the new key before restarting.";
        confirmMaintenance(repair ? "Repair Forwarding" : "Replace Forwarding Key", "rotate.png", changes, repair ? this::reconcile : this::prepareSecretRotation);
    }

    private void confirmMaintenance(String action, String icon, String changes, Runnable apply) {
        Runnable confirmed = maintenanceAction(apply);
        PopupWidget.Builder dialog = new PopupWidget.Builder(action).width(356).rowGap(6);
        dialog.addRow(network.name(), overviewText(changes, 336, 46));
        IconButton cancel = confirmButton("Cancel", "goback.png", "Keep Current Settings", dialog.getWidget()::hide);
        IconButton confirm = confirmButton(action, icon, action, () -> {
            dialog.getWidget().hide();
            confirmed.run();
        });
        confirm.setAccent(ThemeManager.getAccent("danger"));
        dialog.addRow("", cancel, confirm);
        showPopup(dialog.build());
    }

    private void loadSharingDraft() {
        sharedChat = network.featureEnabled(NetworkDefinition.FEATURE_SHARED_CHAT);
        sharedResources = network.featureEnabled(NetworkDefinition.FEATURE_SHARED_RESOURCES);
        NetworkSharedDataPolicy policy = network.sharedDataPolicy();
        chatChannelMode = policy.chatChannelMode();
        chatChannels = String.join(", ", policy.chatChannels());
        chatRetentionMillis = policy.chatRetentionMillis();
        resourceTypeMode = policy.resourceTypeMode();
        resourceTypes = String.join(", ", policy.resourceTypes());
        pathSyncs = policy.pathSyncs();
        resourceConflictPolicy = policy.resourceConflictPolicy();
        maximumPayloadBytes = policy.maximumPayloadBytes();
    }

    private void showSharingEditor(NetworkSharingEditor editor) {
        openTab(Section.SHARING);
        sharingSummary = sharingContainer.saveState();
        sharingEditor = editor;
        sharingContainer.detachWidgets();
        sharingContainer.addWidget(editor);
        syncHeaderActions();
        if (header().searchBox != null) header().searchBox.setText("");
    }

    private void closeSharingEditor() {
        if (sharingEditor == null) return;
        pathBrowseGeneration++;
        sharingEditor = null;
        sharingContainer.clearWidgets();
        sharingContainer.restoreState(sharingSummary);
        sharingSummary = null;
        if (contentReady) {
            syncHeaderActions();
            queries.put(sharingContainer, sharingQuery);
            if (container() == sharingContainer && header().searchBox != null) header().searchBox.setText(sharingQuery);
            filterSharing(sharingQuery);
            sharingContainer.updateWidgetPositions();
        }
    }

    void editSharedFiles(String name, String sourceInstanceId, Set<String> instanceIds, PathSelection files) {
        Set<String> nodes = pathSyncServerMembers().stream().filter(member -> instanceIds.contains(member.instanceId()) || member.instanceId().equals(sourceInstanceId))
                .map(NetworkMember::nodeId).collect(Collectors.toCollection(LinkedHashSet::new));
        NetworkPathSync match = pathSyncs.stream().filter(sync -> sync.nodeIds().stream().anyMatch(nodes::contains))
                .filter(sync -> {
                    PathSelection current = new PathSelection(sync.paths(), sync.excluded());
                    return files.included().stream().anyMatch(path -> current.inheritedRule(path) == PathSelection.Rule.INCLUDED)
                            || sync.paths().stream().anyMatch(path -> files.inheritedRule(path) == PathSelection.Rule.INCLUDED);
                }).findFirst().orElse(null);
        editPaths(match, name, sourceInstanceId, nodes, files);
    }

    private void openPathSync(NetworkPathSync existing) {
        List<NetworkMember> members = pathSyncServerMembers();
        Set<String> selected = members.size() == 2 ? members.stream().map(NetworkMember::nodeId).collect(Collectors.toSet()) : Set.of();
        editPaths(existing, "", "", selected, PathSelection.automatic());
    }

    private void editPaths(NetworkPathSync existing, String name, String sourceId, Set<String> nodes, PathSelection presets) {
        if (sharingEditor != null) {
            openTab(Section.SHARING);
            new Notification("Sharing Draft Open", "Apply Or Cancel The Open Editor First", Notification.Type.INFO);
            return;
        }
        List<NetworkMember> members = pathSyncServerMembers();
        if (members.isEmpty() || existing == null && (!sharingReady || members.size() < 2)) {
            openTab(Section.SHARING);
            new Notification("File Sync Unavailable", sharingUnavailableReason(), Notification.Type.WARN);
            return;
        }
        Set<String> selected = existing == null ? nodes : existing.nodeIds();
        NetworkMember first = members.stream().filter(member -> member.instanceId().equals(sourceId)).findFirst()
                .orElseGet(() -> members.stream().filter(member -> selected.contains(member.nodeId())).findFirst().orElse(members.getFirst()));
        DropDownWidget<NetworkMember> source = new DropDownWidget.Builder<>(members).selectedItem(first).displayFunction(this::displayName).size(128, 18).build();
        Runnable remove = existing == null ? null : () -> {
            if (!pathSyncs.contains(existing)) throw new IllegalStateException("File Sync Changed. Reopen It To Continue");
            pathSyncs = pathSyncs.stream().filter(sync -> !sync.equals(existing)).toList();
            syncPathSyncRows();
        };
        NetworkSharingEditor editor = new NetworkSharingEditor(sharingContainer, existing == null ? name : existing.name(),
                members, this::displayName, selected, source, this::closeSharingEditor, remove);
        ToggleWidget enabled = new ToggleWidget.Builder().toggled(existing == null || existing.enabled()).build();
        DropDownWidget<NetworkSharedDataPolicy.ConflictPolicy> conflict = new DropDownWidget.Builder<>(List.of(NetworkSharedDataPolicy.ConflictPolicy.values()))
                .selectedItem(existing == null ? NetworkSharedDataPolicy.ConflictPolicy.NETWORK_WINS : existing.conflictPolicy())
                .displayFunction(this::conflictPolicyLabel).size(122, 18).build();
        TextAreaWidget commands = new TextAreaWidget.Builder().text(existing == null ? "" : String.join("\n", existing.commands()))
                .placeholder("One command per line").wordWrap(false).size(220, 58).build();
        Setting.Builder options = new Setting.Builder("File Sync");
        options.addRow(NetworkSharingEditor.toggleRow("Enabled", "Sync Edits And Deletions In Both Directions", enabled));
        options.addRow(NetworkSharingEditor.fieldRow("conflict", "Conflicts", "Choose Which Copy Wins When Both Change", conflict));
        options.addRow(new PopupWidget.PopupRow.Builder("After Sync", commands).description("Run console commands on each server that receives changes.").build());
        editor.addOptions(options.build());
        PathSelection selection = existing == null ? presets : new PathSelection(existing.paths(), existing.excluded());
        SharedFiles files = new SharedFiles(editor, selection, presets.included().stream().findFirst().orElse(null));
        editor.onApply(() -> {
            Set<String> chosen = editor.selected();
            if (enabled.getValue() && chosen.size() < 2) throw new IllegalArgumentException("Choose At Least Two Servers");
            if (!members.equals(pathSyncServerMembers()) || !members.stream().map(NetworkMember::nodeId).collect(Collectors.toSet()).containsAll(selected)) {
                throw new IllegalArgumentException("Servers Changed. Reopen File Sync");
            }
            List<String> lines = TextLines.stream(commands.getText()).map(String::trim).filter(value -> !value.isBlank()).toList();
            String id = existing == null ? "sync-" + UUID.randomUUID() : existing.id();
            String title = editor.name().isBlank() ? "File Sync" : editor.name();
            NetworkPathSync updated = new NetworkPathSync(id, title, enabled.getValue(), chosen, files.selection.included(), files.selection.excluded(), conflict.getSelectedItem(), lines);
            List<NetworkPathSync> draft = new ArrayList<>(pathSyncs);
            if (existing == null) draft.add(updated);
            else if (draft.contains(existing)) draft.set(draft.indexOf(existing), updated);
            else throw new IllegalArgumentException("File Sync Changed. Reopen It To Continue");
            validatePathSyncDraft(draft);
            pathSyncs = List.copyOf(draft);
            syncPathSyncRows();
        });
        source.setOnSelectionChanged(files::browse);
        showSharingEditor(editor);
        files.browse(first);
    }

    private final class SharedFiles {
        private final NetworkSharingEditor editor;
        private final PathSelection initial;
        private final String preferred;
        private final Setting includes = new Setting.Builder("Included").build();
        private final Setting ignores = new Setting.Builder("Ignored").build();
        private PathSelection selection;
        private PathSelectionWidget picker;

        private SharedFiles(NetworkSharingEditor editor, PathSelection initial, String preferred) {
            this.editor = editor;
            this.initial = initial;
            this.preferred = preferred;
            editor.addSummary(includes);
            editor.addSummary(ignores);
            changed(initial);
        }

        private void changed(PathSelection next) {
            selection = next;
            paths(includes, next.included());
            paths(ignores, next.excluded());
        }

        private void paths(Setting section, Set<String> paths) {
            List<PopupWidget.PopupRow> rows = new ArrayList<>();
            for (String path : paths.stream().sorted().toList()) {
                SquareButtonWidget clear = rowAction("close.png", "Clear Rule For " + path, () -> {
                    PathSelection next = selection.with(path, PathSelection.Rule.AUTOMATIC);
                    if (picker == null) changed(next);
                    else picker.setSelection(next);
                });
                int slash = path.lastIndexOf('/');
                String title = path.equals(".") ? "Server Folder" : path.substring(slash + 1);
                String location = slash < 0 ? (path.equals(".") ? "All Files And Folders" : "Server Folder") : path.substring(0, slash);
                MountableButtonWidget reveal = new MountableButtonWidget.Builder(title).description(location).addButton(clear).onClick(() -> {
                    if (picker != null) picker.reveal(path);
                }).build();
                reveal.setMessage(path);
                reveal.setHint(path);
                rows.add(new PopupWidget.PopupRow.Builder("", reveal).build());
            }
            section.setRows(rows);
            section.fitContentHeight();
            section.setTitleBadge(Integer.toString(rows.size()));
        }

        private void browse(NetworkMember member) {
            long generation = ++pathBrowseGeneration;
            picker = null;
            NetworkOverviewProvider.ServerView server = instancesById.get(member.instanceId());
            ServerScreenHost host = provider.serverHost();
            if (host == null || server == null) {
                unavailable(member, "Server Unavailable");
                return;
            }
            editor.content(new Setting.Builder("Files").addRow("Loading Files").build());
            BooleanSupplier admitted = provider.mutationAdmission();
            Object cached = resourcesPanel == null ? null : resourcesPanel.target(server.id());
            Async<Map<String, Object>> lookup = cached == null ? provider.serverTargets(List.of(server)) : Async.completed(Map.of(server.id(), cached));
            lookup.whenComplete((targets, failure) -> ScreenManager.getInstance().execute(() -> {
                if (generation != pathBrowseGeneration || editor != sharingEditor || !networkChangeListenerRegistered) return;
                if (failure != null || !admitted.getAsBoolean() || !network.members().contains(member)) {
                    unavailable(member, failure == null ? "Server Unavailable" : rootMessage(failure));
                    return;
                }
                try {
                    Object target = targets.get(server.id());
                    if (target == null) throw new IllegalStateException("Server Unavailable");
                    ServerScreenHost.StorageFiles files = host.storageFiles(target);
                    var access = files.provider().capability(CapabilityIds.FILES);
                    if (!access.available()) throw new IllegalStateException(access.detail());
                    picker = new PathSelectionWidget(NetworkOverviewScreen.this, files.root(), files.provider(), selection, initial).onChange(this::changed);
                    editor.content(picker);
                    String reveal = preferred != null ? preferred : selection.included().stream().findFirst().orElse(null);
                    if (reveal != null) picker.reveal(reveal);
                } catch (RuntimeException error) {
                    unavailable(member, rootMessage(error));
                }
            }));
        }

        private void unavailable(NetworkMember member, String reason) {
            AnimatedButton retry = networkAction("Retry", () -> browse(member));
            Setting.Builder status = new Setting.Builder("Files Unavailable");
            MountableButtonWidget row = new MountableButtonWidget.Builder(displayName(member)).description(reason).addWidget(retry).build();
            row.setHint(reason);
            status.addRow("", row);
            editor.content(status.build());
        }
    }

    private List<NetworkMember> pathSyncServerMembers() {
        return network.members().stream().filter(member -> !member.isProxy() && eligibleForReSync(member) && member.resyncEnabled()).toList();
    }

    private void validatePathSyncDraft(List<NetworkPathSync> draft) {
        for (NetworkPathSync sync : draft) {
            if (sync.enabled() && sync.nodeIds().size() < 2) throw new IllegalArgumentException("Choose At Least Two Servers For " + sync.name());
        }
        new NetworkSharedDataPolicy(NetworkSharedDataPolicy.SelectionMode.ALL, Set.of(), 120_000, NetworkSharedDataPolicy.SelectionMode.ALL, Set.of(), draft, NetworkSharedDataPolicy.ConflictPolicy.NETWORK_WINS, NetworkSharedDataPolicy.DEFAULT_MAXIMUM_PAYLOAD_BYTES);
    }

    private void openPlayerGroup(SyncRealm existing) {
        if (existing != null) {
            PlayerGroupEditor opened = playerGroupEditors.values().stream().filter(editor -> editor.id.equals(existing.id())).findFirst().orElse(null);
            if (opened != null) {
                tabs().setActiveTab(opened.container);
                return;
            }
        }
        String id = existing == null ? nextPlayerGroupId() : existing.id();
        ConfigOption<String> name = groupOption("Name", "Name This Group Of Shared Player Settings", existing == null ? "Shared Players" : existing.name()).build();
        ConfigOption<String> pluginData = groupOption("Namespaces", "Plugin Namespaces To Share, Separated By Commas", existing == null ? "" : String.join(", ", existing.persistentDataNamespaces())).build();
        ConfigOption<String> snapshots = groupOption("Recovery Copies", "Recent Copies To Keep For Each Player", Integer.toString(existing == null ? 20 : existing.retainedSnapshots())).build();
        ConfigOption<String> days = groupOption("Recovery Days", "Days To Keep A Recovery Copy Before It Expires", Integer.toString(existing == null ? 30 : existing.retentionDays())).build();
        ConfigOption<SyncLocationPolicy> location = groupOption("Return Location", "Where The Player Returns When Moving Between Servers", existing == null ? SyncLocationPolicy.NEVER : existing.locationPolicy())
            .options(List.of(SyncLocationPolicy.values())).display(this::locationLabel).build();
        Map<String, ConfigOption<Boolean>> servers = new LinkedHashMap<>();
        Map<SyncDataFamily, ConfigOption<Boolean>> families = new LinkedHashMap<>();
        Set<SyncDataFamily> initialFamilies = existing == null ? Set.of(SyncDataFamily.PRESENCE) : existing.dataFamilies();
        for (SyncDataFamily family : SyncDataFamily.values()) {
            families.put(family, groupOption(playerDataLabel(family), playerDataDescription(family), initialFamilies.contains(family)).build());
        }
        Setting.Builder membership = new Setting.Builder("Servers");
        for (NetworkMember member : network.members()) {
            if (member.isProxy()) continue;
            boolean selected = existing != null && existing.nodeIds().contains(member.nodeId());
            boolean eligible = eligibleForReSync(member) && member.resyncEnabled();
            String hint = eligible ? "Include This Server In The Player Group" : "Managed Servers With ReSync Can Join This Group";
            ConfigOption<Boolean> included = groupOption(displayName(member), hint, selected).dependsOn(() -> eligible || selected).build();
            servers.put(member.nodeId(), included);
            membership.addOption(included);
        }
        List<Setting> sections = new ArrayList<>();
        sections.add(new Setting.Builder("Group").addOption(name).addOption(families.get(SyncDataFamily.PRESENCE)).build());
        sections.add(membership.build());
        sections.add(groupSection("Inventory", families, SyncDataFamily.INVENTORY, SyncDataFamily.ENDER_CHEST));
        sections.add(groupSection("Player State", families, SyncDataFamily.EXPERIENCE, SyncDataFamily.VITALS, SyncDataFamily.EFFECTS, SyncDataFamily.PLAYER_STATE));
        sections.add(groupSection("Progress", families, SyncDataFamily.ADVANCEMENTS, SyncDataFamily.RECIPES, SyncDataFamily.STATISTICS));
        sections.add(new Setting.Builder("Location").addOption(families.get(SyncDataFamily.LOCATION)).addOption(location).build());
        sections.add(new Setting.Builder("Plugin Data").addOption(families.get(SyncDataFamily.PERSISTENT_DATA)).addOption(pluginData).build());
        sections.add(new Setting.Builder("Recovery").addOption(snapshots).addOption(days).build());
        Container editor = createContainer(6, 60, width - 12, Math.max(1, height - 66))
            .columns(1).padding(4).verticalSpacing(6).layout(new ManagedLayout()).scrolling(true).backgroundDrawing(false);
        SearchMode search = new SearchMode(false);
        search.setPlaceholder("Search Player Settings");
        search.setOnTextChange(query -> {
            queries.put(editor, query);
            sections.forEach(section -> section.filter(query));
            editor.updateWidgetPositions();
            editor.resetScroll();
        });
        search.setOnSearchEnter(search.getOnTextChange());
        editor.setSearchMode(search);
        for (Setting section : sections) {
            section.fitContentHeight();
            editor.addWidget(section);
        }
        PlayerGroupEditor groupEditor = new PlayerGroupEditor(id, existing, editor, search, name, pluginData, snapshots, days, location, servers, families);
        playerGroupEditors.put(editor, groupEditor);
        groupEditor.tab = tabs().addTab(existing == null ? "New Player Group" : existing.name(), editor, "ReSync.png");
        groupEditor.tab.setData(groupEditor);
        for (Setting section : sections) {
            for (PopupWidget.PopupRow row : section.getRows()) {
                if (row.getWidgets().getFirst() instanceof SettingEntryWidget entry) {
                    entry.getOption().addChangeListener(value -> groupEditor.tab.setUnsaved(true));
                }
            }
        }
        tabs().setActiveTab(editor);
        editor.updateWidgetPositions();
    }

    private <T> ConfigOption.Builder<T> groupOption(String name, String description, T value) {
        return ConfigOption.<T>builder(name).description(description).bind(() -> value, null).defaultValue(value).resettable(false);
    }

    private Setting groupSection(String title, Map<SyncDataFamily, ConfigOption<Boolean>> options, SyncDataFamily... families) {
        Setting.Builder section = new Setting.Builder(title);
        for (SyncDataFamily family : families) section.addOption(options.get(family));
        return section.build();
    }

    private void selectNetworkTab(TabsManager.Tab tab) {
        if (tab == null) return;
        Container active = tab.getContainer();
        if (active != resourcesContainer) configGeneration++;
        setActiveContainer(active);
        if (playerGroupEditors.containsKey(active)) section = Section.SHARING;
        positionResourceHeader();
        sections.forEach((target, view) -> {
            if (active == view) section = target;
        });
        if (header().searchBox != null) {
            String query = queries.getOrDefault(active, "");
            if (!query.equals(header().searchBox.getText())) header().searchBox.setText(query);
        }
        syncHeaderActions();
        if (resourcesPanel != null && (active == resourcesContainer || active == sharingContainer && needsSharingInventory())) resourcesPanel.activate();
    }

    private void syncHeaderActions() {
        AnimatedWidget add = header().getButtonByImagePath("plus.png");
        if (add == null) return;
        PlayerGroupEditor group = playerGroupEditors.get(container());
        header().setButtonVisible(deletePlayerGroupButton, group != null && group.original != null);
        deletePlayerGroupButton.setActive(!applyingNetworkChange);
        String action = switch (section) {
            case SERVERS -> "Add Server";
            case JOIN_RULES -> "Add Join Rule";
            case RESOURCES -> "Install Files";
            case SHARING -> sharingEditor == null && group == null ? "New File Sync Or Player Group" : "";
            default -> "";
        };
        boolean ready = contentReady && !applyingNetworkChange;
        String reason = contentReady && section == Section.SHARING ? sharingUnavailableReason() : "";
        add.setHint(reason.isBlank() ? action : reason);
        add.setActive(ready && reason.isBlank());
        header().setButtonVisible("plus.png", contentReady && !action.isEmpty());
        boolean resources = contentReady && section == Section.RESOURCES;
        header().setButtonVisible("update.png", resources);
        header().setButtonVisible("reload.png", resources);
        header().getButtonByImagePath("update.png").setActive(ready);
        header().getButtonByImagePath("reload.png").setActive(ready);
        AnimatedWidget tools = header().getButtonByImagePath("ContextMenu.png");
        tools.setHint(section == Section.SETTINGS ? "Commands And Maintenance" : "Network View And Actions");
        tools.setActive(ready);
        header().setButtonVisible("ContextMenu.png", contentReady && (section == Section.OVERVIEW || section == Section.SETTINGS));
        header().requestLayoutUpdate();
    }

    private void addToSection() {
        if (!contentReady || applyingNetworkChange) return;
        switch (section) {
            case SERVERS -> openAddServer();
            case JOIN_RULES -> joinRules.editById("");
            case RESOURCES -> resourcesPanel.pick();
            case SHARING -> {
                if (sharingEditor != null || playerGroupEditors.containsKey(container()) || !sharingUnavailableReason().isBlank()) return;
                ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
                menu.addIconItem("New File Sync", "folder.png", () -> openPathSync(null), "Choose Files And Servers");
                menu.addIconItem("New Player Group", "twoPeople.png", () -> openPlayerGroup(null), "Choose Which Player Data To Share");
                showContextMenu(getMouseX(), getMouseY(), menu);
            }
            default -> {}
        }
    }

    private void sectionMenu() {
        if (!contentReady || applyingNetworkChange) return;
        if (section == Section.SETTINGS) {
            openMaintenance();
            return;
        }
        if (section != Section.OVERVIEW) return;
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
        topologyWidget.addViewOptions(menu);
        menu.addSeparator();
        menu.addIconItem("Test Joins", "merge.png", this::runPreflight, "Check Player Entry Through The Proxy");
        if (activityFeed.showingHistory()) menu.addIconItem("Back To Activity", "goback.png", activityFeed::closeHistory, "Show Recent Server Events");
        else if (!lifecycleJobs.isEmpty() || !activeJobs.isEmpty()) {
            menu.addIconItem("Recent Operations", "terminal.png", activityFeed::openHistory, "Review Network Changes And Recovery Options");
        }
        menu.addIconItem("Refresh Network", "reload.png", this::refresh, "Reload Server And Network Status");
        showContextMenu(getMouseX(), getMouseY(), menu);
    }

    private void search(Section target, String value) {
        Container view = sections.get(target);
        String query = value == null ? "" : value;
        queries.put(view, query);
        if (!contentReady) return;
        switch (target) {
            case SERVERS -> {
                serverSearchQuery = query.trim().toLowerCase(Locale.ROOT);
                filterServers();
            }
            case JOIN_RULES -> searchRouting(query);
            case RESOURCES -> resourcesPanel.search(query);
            case SHARING -> filterSharing(query);
            case SETTINGS -> {
                filterProxyAccess(query);
                for (AnimatedWidget widget : view.getWidgets()) {
                    if (widget instanceof Setting setting) setting.filter(query);
                }
            }
            default -> { return; }
        }
        view.updateWidgetPositions();
        view.resetScroll();
    }

    @Override
    public void filesDropped(ReDropEvent event) {
        if (event != null && resourcesPanel != null && container() == resourcesContainer) resourcesPanel.filesDropped(event);
        else super.filesDropped(event);
    }

    private void deleteActivePlayerGroup() {
        PlayerGroupEditor editor = playerGroupEditors.get(container());
        if (editor == null || editor.original == null || applyingNetworkChange || !editor.current()) return;
        syncRealms = syncRealms.stream().filter(realm -> !realm.id().equals(editor.id)).toList();
        syncPlayerDataRows();
        openTab(Section.SHARING);
        tabs().removeTabConfirmed(tabs().getTabs().indexOf(editor.tab));
    }

    private void closePlayerGroupEditor(Container container) {
        PlayerGroupEditor editor = playerGroupEditors.remove(container);
        if (editor == null) return;
        queries.remove(container);
        editor.close();
    }

    private boolean stagePlayerGroups() {
        if (playerGroupEditors.isEmpty()) return true;
        Map<PlayerGroupEditor, SyncRealm> changes = new LinkedHashMap<>();
        List<SyncRealm> draft = new ArrayList<>(syncRealms);
        for (PlayerGroupEditor editor : playerGroupEditors.values()) {
            if (!editor.tab.isUnsaved() && editor.original != null) continue;
            if (!editor.current()) return false;
            try {
                SyncRealm updated = editor.read();
                if (editor.original == null) draft.add(updated);
                else draft.set(draft.indexOf(editor.original), updated);
                changes.put(editor, updated);
            } catch (IllegalArgumentException error) {
                tabs().setActiveTab(editor.container);
                Notification.error("Player Group Invalid", rootMessage(error), error);
                return false;
            }
        }
        if (changes.isEmpty()) return true;
        for (var change : changes.entrySet()) {
            SyncRealm updated = change.getValue();
            if (updated.dataFamilies().stream().allMatch(family -> family == SyncDataFamily.PRESENCE)) continue;
            for (SyncRealm other : draft) {
                if (updated.id().equals(other.id()) || other.dataFamilies().stream().allMatch(family -> family == SyncDataFamily.PRESENCE)) continue;
                for (String node : updated.nodeIds()) {
                    if (!other.nodeIds().contains(node)) continue;
                    tabs().setActiveTab(change.getKey().container);
                    new Notification("Player Group Invalid", displayNames(List.of(node)) + " Already Shares Player Data In " + other.name(), Notification.Type.WARN);
                    return false;
                }
            }
        }
        syncRealms = List.copyOf(draft);
        changes.forEach((editor, updated) -> {
            editor.original = updated;
            editor.tab.setName(updated.name());
            editor.tab.setUnsaved(false);
        });
        syncPlayerDataRows();
        syncHeaderActions();
        return true;
    }

    private SyncRealm buildPlayerGroup(String id, String rawName, Set<String> nodes, Set<SyncDataFamily> families, SyncLocationPolicy location, String rawPluginData, String rawSnapshots, String rawDays) {
        String name = rawName == null || rawName.isBlank() ? "Shared Players" : rawName.trim();
        if (families.isEmpty()) throw new IllegalArgumentException("Choose At Least One Kind Of Player Data");
        boolean stateful = families.stream().anyMatch(family -> family != SyncDataFamily.PRESENCE);
        if (nodes.size() < 2 && (stateful || !id.equals("presence"))) throw new IllegalArgumentException("Choose At Least Two Servers");
        if (families.contains(SyncDataFamily.LOCATION) && location == SyncLocationPolicy.NEVER) throw new IllegalArgumentException("Choose A Return Location Or Turn Off Location Sharing");
        int retainedSnapshots = recoveryValue(rawSnapshots, 10_000, "Copies Per Player");
        int retentionDays = recoveryValue(rawDays, 3650, "Keep For Days");
        Set<String> namespaces = commaSet(rawPluginData.toLowerCase(Locale.ROOT));
        if (families.contains(SyncDataFamily.PERSISTENT_DATA) && namespaces.isEmpty()) throw new IllegalArgumentException("Enter A Plugin Namespace");
        if (namespaces.stream().anyMatch(value -> !value.matches("[a-z0-9][a-z0-9._-]{0,63}"))) throw new IllegalArgumentException("Check Plugin Namespaces");
        return new SyncRealm(id, name, nodes, families, location, namespaces, retainedSnapshots, retentionDays);
    }

    private int recoveryValue(String raw, int limit, String name) {
        if (raw != null && raw.trim().matches("[0-9]{1,5}")) {
            int value = Integer.parseInt(raw.trim());
            if (value >= 1 && value <= limit) return value;
        }
        throw new IllegalArgumentException(name + " Must Be Between 1 And " + limit);
    }

    private String nextPlayerGroupId() {
        int index = 1;
        while (true) {
            String candidate = "players-" + index;
            boolean used = syncRealms.stream().anyMatch(realm -> realm.id().equals(candidate))
                || playerGroupEditors.values().stream().anyMatch(editor -> editor.id.equals(candidate));
            if (!used) return candidate;
            index++;
        }
    }

    private String playerDataLabel(SyncDataFamily family) {
        return switch (family) {
            case PRESENCE -> "Online Presence";
            case INVENTORY -> "Inventory";
            case ENDER_CHEST -> "Ender Chest";
            case EXPERIENCE -> "Experience";
            case VITALS -> "Health And Hunger";
            case EFFECTS -> "Potion Effects";
            case PLAYER_STATE -> "Player State";
            case ADVANCEMENTS -> "Advancements";
            case RECIPES -> "Discovered Recipes";
            case STATISTICS -> "Statistics";
            case LOCATION -> "Location";
            case PERSISTENT_DATA -> "Plugin Data";
        };
    }

    private String playerDataDescription(SyncDataFamily family) {
        return switch (family) {
            case PRESENCE -> "Show Which Server Each Player Is On";
            case INVENTORY -> "Carry Items, Armor, Offhand And Hotbar Selection";
            case ENDER_CHEST -> "Use One Ender Chest Across Servers";
            case EXPERIENCE -> "Keep Experience Points And Levels";
            case VITALS -> "Keep Health, Hunger And Air";
            case EFFECTS -> "Carry Active Potion Effects";
            case PLAYER_STATE -> "Keep Movement And Player Attributes";
            case ADVANCEMENTS -> "Keep Progress And Completed Criteria";
            case RECIPES -> "Keep Unlocked Crafting Recipes";
            case STATISTICS -> "Continue Player Statistics Across Servers";
            case LOCATION -> "Remember Where Players Left Off";
            case PERSISTENT_DATA -> "Share Data From Selected Plugins";
        };
    }

    private String locationLabel(SyncLocationPolicy policy) {
        return switch (policy) {
            case NEVER -> "Keep Location Local";
            case SAME_SERVER_ONLY -> "Return On Same Server";
            case REALM_RETURN_POINT -> "Use Group Return Point";
            case EXACT_COMPATIBLE_WORLD -> "Follow Compatible World";
        };
    }

    private Set<String> commaSet(String value) {
        if (value == null || value.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(part -> !part.isBlank()).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private String displayNames(Iterable<String> nodeIds) {
        List<String> names = new ArrayList<>();
        nodeIds.forEach(nodeId -> names.add(member(nodeId).map(this::displayName).orElse("Missing Server")));
        return String.join(", ", names);
    }

    private Optional<NetworkMember> member(String nodeId) {
        return network.members().stream().filter(member -> member.nodeId().equals(nodeId)).findFirst();
    }

    private Optional<NetworkMember> findMember(String name) {
        String normalized = name == null ? "" : name.trim();
        return network.members().stream().filter(member -> !member.isProxy()).filter(member -> displayName(member).equalsIgnoreCase(normalized) || member.routeName().equalsIgnoreCase(normalized)).findFirst();
    }

    private List<String> commaValues(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(",")).map(String::trim).filter(item -> !item.isBlank()).toList();
    }

    private PopupWidget showPopup(PopupWidget popup) {
        popup.setOwnerScreen(this);
        popup.setWidth(Math.min(popup.getWidth(), Math.max(1, width - 24)));
        popup.fitContentHeight(Math.max(80, Math.min(380, height * 3 / 4)));
        popup.centerOnOwner();
        addDrawableChild(popup);
        popup.show();
        return popup;
    }

    private String selectionModeLabel(NetworkSharedDataPolicy.SelectionMode mode) {
        return switch (mode) {
            case ALL -> "All";
            case ALLOW_LIST -> "Only Listed";
            case DENY_LIST -> "All Except Listed";
        };
    }

    private String conflictPolicyLabel(NetworkSharedDataPolicy.ConflictPolicy policy) {
        return policy == NetworkSharedDataPolicy.ConflictPolicy.NETWORK_WINS ? "Network Wins" : "Local Wins";
    }

    private String durationLabel(long millis) {
        if (millis % 86_400_000 == 0) {
            long days = millis / 86_400_000;
            return days + (days == 1 ? " Day" : " Days");
        }
        if (millis % 3_600_000 == 0) {
            long hours = millis / 3_600_000;
            return hours + (hours == 1 ? " Hour" : " Hours");
        }
        long minutes = Math.max(1, millis / 60_000);
        return minutes + (minutes == 1 ? " Minute" : " Minutes");
    }

    private String sizeLabel(int bytes) {
        if (bytes % 1_024 == 0) return bytes / 1_024 + " KiB";
        if (bytes % 1_000 == 0) return bytes / 1_000 + " KB";
        return bytes + " Bytes";
    }

    private AnimatedButton inactive(String label, Accent accent) {
        return new AnimatedButton.Builder().label(label).size(120, 18).accentType(accent).active(false).build();
    }

    private MountableButtonWidget memberRow(Container container, NetworkMember member, NetworkRuntimeSnapshot runtime) {
        String nodeId = member.nodeId();
        MountableButtonWidget row = new MountableButtonWidget(displayName(member), "", "", List.of(),
                () -> currentMember(nodeId).ifPresent(this::openMember)) {
            @Override
            public void onClick(double x, double y, int button) {
                if (button == 1) currentMember(nodeId).ifPresent(NetworkOverviewScreen.this::memberMenu);
                else super.onClick(x, y, button);
            }
        };
        row.setHint(member.isManaged() ? "Open Terminal • Right Click For Server Actions" : "Server Actions");
        if (member.isManaged()) {
            SquareButtonWidget power = rowAction("start.png", "Start Server", () -> currentMember(nodeId).ifPresent(this::toggleMemberPower));
            memberPower.put(nodeId, power);
            row.addMountedWidget(power);
            row.addMountedWidget(rowAction("folder.png", "Open Files", () -> currentMember(nodeId)
                    .ifPresent(value -> openServerTool(value, ServerScreenHost.Action.FILE_EXPLORER))));
        }
        row.addMountedWidget(rowAction("ContextMenu.png", "Server Actions", () -> currentMember(nodeId).ifPresent(this::memberMenu)));
        updateMemberRow(container, row, member, runtime);
        loadMemberIcon(member, row);
        return row;
    }

    private void memberMenu(NetworkMember member) {
        String nodeId = member.nodeId();
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(this);
        if (member.isManaged()) {
            menu.addIconItem("Open Terminal", "terminal.png", () -> currentMember(nodeId).ifPresent(this::openMember), displayName(member));
            menu.addIconItem("Server Settings", "settings.png", () -> currentMember(nodeId).ifPresent(value ->
                    openServerTool(value, ServerScreenHost.Action.SERVER_CONFIGURATION)), "Configure " + displayName(member));
        } else {
            String address = member.address() + ":" + member.port();
            menu.addIconItem("Copy Address", "copy.png", () -> client.runtime().clipboardHandler().setClipboard(address), address);
        }
        serverFileActions(menu, member);
        String state = memberState(member);
        if (member.isManaged() && networkSupports("memberLifecycle") && !applyingNetworkChange && (canStart(state) || running(member) || "STARTING".equals(state))) {
            boolean start = canStart(state);
            NetworkLifecycleOperation operation = start ? NetworkLifecycleOperation.START : NetworkLifecycleOperation.STOP;
            menu.addIconItem(start ? "Start Server" : "Stop Server", start ? "start.png" : "stop.png",
                    () -> currentMember(nodeId).ifPresent(value -> runMemberLifecycle(value, operation)), displayName(member));
        }
        NetworkRuntimeNodePresence presence = admissionPresence(member);
        if (member.isManaged() && !member.isProxy()) {
            menu.addSeparator();
            admissionActions(menu, member, presence);
        }
        if (eligibleForReSync(member)) {
            boolean installed = member.resyncEnabled() && network.runtime().enabled()
                    && (Boolean.TRUE.equals(installation(member)) || live(presence));
            if (!installed && networkSupports("resync")) {
                reSyncMenuAction(menu);
            } else if (installed && !member.isProxy() && running(member) && !live(presence) && networkSupports("enrollmentRenewal")) {
                menu.addIconItem("Reset ReSync Connection", "reload.png", () -> currentMember(nodeId).ifPresent(this::confirmEnrollment),
                        "Replace The Connection For This Server");
            }
        }
        if (!member.isProxy() && networkSupports(member.isManaged() ? "membership" : "externalMembership")) {
            menu.addSeparator().addIconItem("Detach Server", "unmerge.png", () -> currentMember(nodeId).ifPresent(value ->
                    confirmDetach(value, instancesById.get(value.instanceId()))), "Remove From This Network", ThemeManager.getAccent("danger"));
        }
        showContextMenu(getMouseX(), getMouseY(), menu);
    }

    private NetworkRuntimeNodePresence admissionPresence(NetworkMember member) {
        return runtimeSnapshot == null ? null : runtimeSnapshot.liveNode(member.nodeId(), Clock.system().millis()).orElse(null);
    }

    private String admissionIssue(NetworkMember member, NetworkRuntimeNodePresence presence) {
        if (applyingNetworkChange) return "Wait For The Current Network Operation";
        if (!eligibleForReSync(member)) return "This Server Does Not Support ReSync";
        if (!networkSupports("runtimeControl")) {
            NetworkOverviewProvider.NetworkCapability control = capabilities.get("runtimeControl");
            return control == null || control.reason().isBlank() ? "This Host Does Not Support Live Routing" : control.reason();
        }
        if (!network.runtime().enabled() || !member.resyncEnabled()) return "Enable ReSync On " + displayName(member);
        if (live(presence)) return "";
        if (presence != null && presence.status() == NetworkRuntimeNodeStatus.REVOKED) return "Reset The ReSync Connection";
        if (canStart(memberState(member))) return "Start " + displayName(member) + " First";
        if (canStart(memberState(network.proxyMember()))) return "Start The Proxy First";
        if (runtimeSnapshot == null || !runtimeSnapshot.connected()) return "Waiting For The ReSync Proxy";
        if (presence != null && presence.status() == NetworkRuntimeNodeStatus.OFFLINE) return "Waiting For " + displayName(member) + " To Connect";
        return "";
    }

    private void admissionActions(ContextMenuWidget.Builder menu, NetworkMember member, NetworkRuntimeNodePresence presence) {
        String issue = admissionIssue(member, presence);
        NetworkRuntimeNodeStatus current = live(presence) ? presence.status() : null;
        admissionAction(menu, member, current, issue, NetworkRuntimeNodeStatus.ONLINE, "Accept Players", "checkmark.png", "Allow New Joins");
        admissionAction(menu, member, current, issue, NetworkRuntimeNodeStatus.DRAINING, "Drain Server", "unmerge.png", "Block New Joins And Let Current Players Stay");
        admissionAction(menu, member, current, issue, NetworkRuntimeNodeStatus.MAINTENANCE, "Maintenance Mode", "hide.png", "Move Players To A Healthy Server And Block New Joins");
    }

    private void admissionAction(ContextMenuWidget.Builder menu, NetworkMember member, NetworkRuntimeNodeStatus current, String issue,
                                 NetworkRuntimeNodeStatus mode, String label, String icon, String hint) {
        if (current == mode || !issue.isBlank()) {
            IconButton button = new IconButton.Builder().imagePath(icon).size(18, 18).active(false).build();
            button.setSelected(current == mode);
            menu.addIconItem(label, button, current == mode ? "Current Mode" : issue);
            return;
        }
        menu.addIconItem(label, icon, () -> currentMember(member.nodeId()).ifPresent(value -> setRuntimeMode(value, mode)), hint);
    }

    private boolean live(NetworkRuntimeNodePresence presence) {
        return presence != null && presence.status() != NetworkRuntimeNodeStatus.OFFLINE && presence.status() != NetworkRuntimeNodeStatus.REVOKED;
    }

    private void confirmEnrollment(NetworkMember member) {
        DeletionPopup.show(this, List.of(DeletionPopup.entry("Reset ReSync For " + displayName(member), "ReSync.png"),
                DeletionPopup.entry("Restart This Server To Reconnect", "reload.png")),
                DeletionPopup.Action.action("Reset Connection", "reload.png", true, popup -> {
                    popup.hide();
                    currentMember(member.nodeId()).filter(member::equals).ifPresent(this::renewServerEnrollment);
                }));
    }

    private void updateMemberRow(Container container, MountableButtonWidget row, NetworkMember member, NetworkRuntimeSnapshot runtime) {
        NetworkRuntimeNodePresence presence = runtime == null ? null : runtime.liveNode(member.nodeId(), Clock.system().millis()).orElse(null);
        String role = member.isProxy() ? "Proxy" : member.isManaged() ? titleCase(member.role().name()) : "External";
        String state = memberState(member);
        String status = member.isManaged() ? state == null || state.isBlank() ? "Unavailable" : titleCase(state) : member.address() + ":" + member.port();
        String detail = role + "  •  " + status;
        if (!member.isProxy() && live(presence)) {
            if (member.isManaged() && !running(member)) detail = role;
            if (presence.status() != NetworkRuntimeNodeStatus.ONLINE) detail += "  •  " + titleCase(presence.status().name());
            detail += "  •  " + presence.players() + (presence.capacity() > 0 ? "/" + presence.capacity() : "") + " Players";
        }
        row.setName(displayName(member));
        row.setIcon(memberIcon(member));
        row.setDescription(detail);
        row.setHiddenText(member.isManaged() && !member.isProxy() ? member.routeName() : "");
        updateMemberPower(member);
        styleRow(container, row, "CRASHED".equals(state) ? ThemeManager.getAccent("danger") : ThemeManager.getDefaultAccent(), 32);
    }

    private void updateMemberPower(NetworkMember member) {
        SquareButtonWidget power = memberPower.get(member.nodeId());
        if (power == null) return;
        String state = memberState(member);
        boolean start = canStart(state);
        boolean available = state != null && !state.isBlank() && (start || running(member) || "STARTING".equals(state));
        power.setIcon(start ? "start.png" : "stop.png");
        power.setActive(available && !applyingNetworkChange && networkSupports("memberLifecycle"));
        power.setHint(!available ? "Server Power Unavailable" : start ? "Start Server" : "Stop Server");
    }

    private void renewServerEnrollment(NetworkMember member) {
        if (applyingNetworkChange || !requireNetworkCapability("enrollmentRenewal")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Reconnecting ReSync", displayName(member));
        provider.renewServerEnrollment(networkId, member.nodeId()).whenComplete((job, failure) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishOperation(notification, job, failure, "ReSync Connection Reset");
        }));
    }

    private Optional<NetworkMember> currentMember(String nodeId) {
        return network.members().stream().filter(member -> member.nodeId().equals(nodeId)).findFirst();
    }

    private String displayName(NetworkMember member) {
        if (member == null) {
            return "Unavailable";
        }
        NetworkOverviewProvider.ServerView instance = instancesById.get(member.instanceId());
        if (instance != null && instance.name() != null && !instance.name().isBlank()) {
            return instance.name();
        }
        String route = member.routeName().replace('-', ' ').trim();
        return route.isBlank() ? member.isProxy() ? "Proxy" : "External Server" : titleCase(route);
    }

    private String memberState(NetworkMember member) {
        if (member == null || !member.isManaged()) {
            return null;
        }
        NetworkOverviewProvider.ServerView instance = instancesById.get(member.instanceId());
        return instance == null ? null : instance.state();
    }

    private String networkState() {
        List<String> states = network.members().stream().filter(NetworkMember::isManaged).map(this::memberState).filter(state -> state != null).toList();
        if (states.stream().anyMatch(state -> state.equals("STARTING"))) {
            return "STARTING";
        }
        if (states.stream().anyMatch(state -> state.equals("STOPPING"))) {
            return "STOPPING";
        }
        if (states.stream().anyMatch(state -> state.equals("RUNNING") || state.equals("SAVED") || state.equals("SAVING"))) {
            return "RUNNING";
        }
        if (states.stream().anyMatch(state -> state.equals("CRASHED"))) {
            return "CRASHED";
        }
        return "STOPPED";
    }

    private void updateNetworkPowerButton() {
        if (networkPowerButton == null || network == null) {
            return;
        }
        networkPowerButton.setActive(networkSupports("lifecycle") && !applyingNetworkChange);
        AnimatedWidget saveButton = header().getButtonByImagePath("save.png");
        if (saveButton != null) saveButton.setActive(networkSupports("save") && !applyingNetworkChange);
        if (!applyingNetworkChange) {
            networkPowerButton.setBusy("");
            String state = networkState();
            networkPowerButton.updateState(state);
            if ("RUNNING".equals(state)) networkPowerButton.setMessage("");
        }
        header().requestLayoutUpdate();
    }

    private void setApplyingNetworkChange(boolean applying) {
        applyingNetworkChange = applying;
        updateNetworkPowerButton();
        syncHeaderActions();
        if (contentReady) {
            syncReSyncStatus();
            syncSettings();
        }
        if (topologyWidget != null) topologyWidget.setActive(!applying);
        if (network == null) return;
        network.members().forEach(this::updateMemberPower);
    }

    private void toggleNetworkPower() {
        if (network == null) {
            return;
        }
        lifecycle(canStart(networkState()) ? NetworkLifecycleOperation.START : NetworkLifecycleOperation.STOP);
    }

    private boolean rollingAvailable() {
        if (network == null || !network.runtime().enabled()) return false;
        int backends = 0;
        for (NetworkMember member : network.members()) {
            if (!member.isManaged()) continue;
            if (!running(member) || !member.resyncEnabled()) return false;
            if (!member.isProxy()) backends++;
            if (Boolean.TRUE.equals(installation(member))) continue;
            if (runtimeSnapshot == null || !runtimeSnapshot.connected() || !member.isProxy() && !live(admissionPresence(member))) return false;
        }
        return backends >= 2;
    }

    private void runNetworkLifecycle(NetworkLifecycleOperation operation) {
        if (network == null) return;
        if (operation == NetworkLifecycleOperation.ROLLING_RESTART && !rollingAvailable()) return;
        if (operation == NetworkLifecycleOperation.RESTART && !"RUNNING".equals(networkState())) return;
        if ((operation == NetworkLifecycleOperation.START) != canStart(networkState())) return;
        lifecycle(operation);
    }

    private void toggleMemberPower(NetworkMember member) {
        if (member == null) return;
        NetworkOverviewProvider.ServerView instance = instancesById.get(member.instanceId());
        if (instance == null || instance.serverId().isBlank()) {
            new Notification("Server Unavailable", displayName(member), Notification.Type.ERROR);
            return;
        }
        runMemberLifecycle(member, canStart(instance.state()) ? NetworkLifecycleOperation.START : NetworkLifecycleOperation.STOP);
    }

    private void runMemberLifecycle(NetworkMember member, NetworkLifecycleOperation operation) {
        if (applyingNetworkChange || member == null || !member.isManaged()) {
            return;
        }
        if (!requireNetworkCapability("memberLifecycle")) return;
        NetworkOverviewProvider.ServerView instance = instancesById.get(member.instanceId());
        if (instance == null) {
            new Notification("Server Unavailable", displayName(member), Notification.Type.ERROR);
            return;
        }
        if (!canStart(instance.state()) && !running(member) && !"STARTING".equals(instance.state())) return;
        if ((operation == NetworkLifecycleOperation.START) != canStart(instance.state())) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification(operation == NetworkLifecycleOperation.START ? "Starting Server" : "Stopping Server", displayName(member));
        provider.memberLifecycle(networkId, member.nodeId(), operation, operationProgress(notification, "Server")).whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            if (throwable != null || job == null || job.status() != NetworkLifecycleStatus.SUCCEEDED) {
                notification.update().message("Server Action Failed").description(throwable == null ? job == null ? "The server action did not finish" : job.message() : rootMessage(throwable)).cause(throwable)
                        .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            } else {
                notification.update().message(operation == NetworkLifecycleOperation.START ? "Server Started" : "Server Stopped").description(displayName(member)).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            }
            refresh();
        }));
    }

    private Identifier memberIcon(NetworkMember member) {
        NetworkOverviewProvider.ServerView instance = instancesById.get(member.instanceId());
        Identifier icon = instance == null ? null : instance.icon();
        return icon == null ? Identifier.icon(member.isProxy() ? "network.png" : "server.png") : icon;
    }

    private void loadMemberIcon(NetworkMember member, MountableButtonWidget row) {
        NetworkOverviewProvider.ServerView instance = instancesById.get(member.instanceId());
        if (instance != null && instance.icon() != null) {
            Identifier icon = instance.icon();
            row.setIcon(icon);
            if (topologyWidget != null) {
                topologyWidget.setMemberIcon(member.nodeId(), icon);
            }
        }
    }

    private String serverSearchText(NetworkMember member) {
        return (displayName(member) + " " + member.routeName() + " " + member.address()).toLowerCase(Locale.ROOT);
    }

    private void syncServerRows() {
        Set<String> desired = network.members().stream().map(NetworkMember::nodeId).collect(Collectors.toSet());
        serverRows.keySet().retainAll(desired);
        memberPower.keySet().retainAll(desired);
        List<AnimatedWidget> rows = new ArrayList<>();
        for (NetworkMember member : network.members()) {
            MountableButtonWidget row = serverRows.get(member.nodeId());
            if (row == null) {
                row = memberRow(serversContainer, member, runtimeSnapshot);
                serverRows.put(member.nodeId(), row);
            } else {
                updateMemberRow(serversContainer, row, member, runtimeSnapshot);
            }
            rows.add(row);
        }
        rows.add(noServers);
        filterServers();
        if (!rows.equals(serversContainer.getWidgets())) serversContainer.replaceWidgets(rows);
        requestLayout(serversContainer);
    }

    private MountableButtonWidget playerDataRow(SyncRealm realm) {
        MountableButtonWidget row = new MountableButtonWidget.Builder(realm.name()).build();
        row.setOnClick(() -> syncRealms.stream().filter(candidate -> candidate.id().equals(realm.id())).findFirst().ifPresent(this::openPlayerGroup));
        return row;
    }

    private void updatePlayerDataRow(MountableButtonWidget row, SyncRealm realm) {
        String families = realm.dataFamilies().stream().sorted().map(this::playerDataLabel).collect(Collectors.joining(", "));
        String members = displayNames(realm.nodeIds());
        row.setName(realm.name());
        row.setDescription(members + " · " + families);
        row.setMessage(realm.name() + " " + members + " " + families);
        row.setHint("Share " + families + " Between " + members);
        row.setAccent(ThemeManager.getDefaultAccent());
    }

    private void syncPlayerDataRows() {
        if (playerDataSetting == null) return;
        List<PanelContent.Entry> entries = new ArrayList<>();
        Set<String> current = new LinkedHashSet<>();
        for (SyncRealm realm : syncRealms) {
            current.add(realm.id());
            MountableButtonWidget row = playerDataRows.computeIfAbsent(realm.id(), ignored -> playerDataRow(realm));
            updatePlayerDataRow(row, realm);
            entries.add(new PanelContent.Entry(row));
        }
        playerDataRows.keySet().retainAll(current);
        playerDataSetting.setEntries(entries);
        playerDataSetting.setTitleBadge(syncRealms.equals(network.syncRealms()) ? "" : "Save To Apply");
        filterSharingSection(playerDataSetting);
        requestLayout(sharingContainer);
    }

    private final class PathSyncRow extends MountableButtonWidget {
        private final ToggleWidget enabled;

        private PathSyncRow(String id) {
            super("", "", "", List.of(), null);
            entrySurface = true;
            enabled = new ToggleWidget.Builder().onChange(value -> setPathSyncEnabled(id, value)).build();
            addMountedWidget(enabled);
            setOnClick(() -> pathSyncs.stream().filter(candidate -> candidate.id().equals(id)).findFirst().ifPresent(NetworkOverviewScreen.this::openPathSync));
        }

        private void update(NetworkPathSync sync) {
            enabled.setValue(sync.enabled());
            enabled.setHint(sync.enabled() ? "Pause File Sync" : "Enable File Sync");
            String paths = String.join(", ", sync.paths());
            String members = displayNames(sync.nodeIds());
            String ignored = String.join(", ", sync.excluded());
            setName(sync.name());
            setDescription((sync.enabled() ? "" : "Paused · ") + members + " · " + (paths.isBlank() ? "No Files Selected" : paths));
            setMessage(sync.name() + " " + members + " " + paths + " " + ignored);
            setHint("Sync " + paths + (ignored.isEmpty() ? "" : " · Ignore " + ignored) + (sync.commands().isEmpty() ? "" : " · " + sync.commands().size() + " Commands"));
            setAccent(sync.enabled() ? ThemeManager.getDefaultAccent() : ThemeManager.getAccent("neutral"));
        }
    }

    private void setPathSyncEnabled(String id, boolean enabled) {
        try {
            List<NetworkPathSync> draft = pathSyncs.stream().map(sync -> sync.id().equals(id) ? sync.withEnabled(enabled) : sync).toList();
            validatePathSyncDraft(draft);
            pathSyncs = draft;
        } catch (RuntimeException exception) {
            Notification.error("Path Sync Invalid", rootMessage(exception), exception);
        }
        syncPathSyncRows();
    }

    private void syncPathSyncRows() {
        if (pathSyncSetting == null) return;
        List<PanelContent.Entry> entries = new ArrayList<>();
        Set<String> current = new LinkedHashSet<>();
        for (NetworkPathSync sync : pathSyncs) {
            current.add(sync.id());
            PathSyncRow row = pathSyncRows.computeIfAbsent(sync.id(), PathSyncRow::new);
            row.update(sync);
            entries.add(new PanelContent.Entry(row));
        }
        pathSyncRows.keySet().retainAll(current);
        pathSyncSetting.setEntries(entries);
        pathSyncSetting.setTitleBadge(pathSyncs.equals(network.sharedDataPolicy().pathSyncs()) ? "" : "Save To Apply");
        filterSharingSection(pathSyncSetting);
        requestLayout(sharingContainer);
        if (resourcesPanel != null) resourcesPanel.syncConfigurations();
    }

    private void syncActivityRows() {
        if (activitySetting == null) return;
        Map<String, NetworkActivity> visible = new LinkedHashMap<>();
        boolean running = false;
        for (NetworkLifecycleJob job : lifecycleJobs) {
            if (!job.matches(network)) continue;
            if (job.status() == NetworkLifecycleStatus.RUNNING) running = true;
            else if (job.status() != NetworkLifecycleStatus.INTERRUPTED || !job.canResume(network, lifecycleJobs)) continue;
            visible.put("lifecycle:" + job.jobId(), lifecycleActivity(job));
        }
        for (NetworkJob job : activeJobs) {
            if (!currentJob(job)) continue;
            if (job.status() == NetworkJobStatus.RUNNING || job.status() == NetworkJobStatus.ROLLING_BACK) running = true;
            else if (job.status() != NetworkJobStatus.INTERRUPTED) continue;
            visible.put("job:" + job.jobId(), configurationActivity(job));
        }
        activityRows.keySet().retainAll(visible.keySet());
        List<PanelContent.Entry> entries = new ArrayList<>();
        visible.forEach((id, item) -> {
            MountableButtonWidget row = activityRows.computeIfAbsent(id, ignored -> new MountableButtonWidget.Builder("").build());
            entries.add(new PanelContent.Entry(row));
            row.setName(item.title());
            row.setDescription(activityTime(item.updatedAt()) + " • " + item.message());
            row.setHint(item.message());
            row.setIcon(Identifier.icon("terminal.png"));
            row.setOnClick(activityFeed::openHistory);
            row.clearMountedWidgets();
            addRecoveryActions(row, item);
        });
        activitySetting.setEntries(entries);
        activitySetting.setTitle(running ? "In Progress" : "Interrupted Operations");
        activitySetting.setVisible(!visible.isEmpty());
        requestLayout(overviewContainer);
    }

    private boolean currentJob(NetworkJob job) {
        if (!networkId.equals(job.networkId())) return false;
        if (job.networkRevision() == network.revision()) return true;
        return job.networkRevision() == network.revision() + 1 && switch (job.type()) {
            case ATTACH, ROUTING, REALMS, ROTATE_SECRET, ADOPT -> true;
            default -> false;
        };
    }

    private NetworkActivity lifecycleActivity(NetworkLifecycleJob job) {
        String target = "Network";
        if (!job.steps().isEmpty()) {
            NetworkLifecycleStep first = job.steps().getFirst();
            if (job.steps().stream().allMatch(step -> step.nodeId().equals(first.nodeId()))) {
                target = member(first.nodeId()).map(this::displayName).orElse(first.routeName());
            }
        }
        String title = titleCase(job.operation().name()) + " " + target + " • " + lifecycleStatus(job.status());
        String message = job.message();
        if (job.status() == NetworkLifecycleStatus.RUNNING && !job.steps().isEmpty()) {
            long completed = job.steps().stream().filter(NetworkLifecycleStep::complete).count();
            message = completed + " / " + job.steps().size() + " Steps • " + message;
        }
        boolean recover = job.canResume(network, lifecycleJobs);
        if (job.canResume() && !job.matches(network)) message = "Network Settings Changed • Start A New Operation";
        else if (job.canResume() && !recover) message = "Replaced By A Later Operation";
        Runnable resume = recover && networkSupports("lifecycleRecovery") ? () -> resumeLifecycle(job) : null;
        return new NetworkActivity(job.updatedAt(), title, message, resume, null);
    }

    private NetworkActivity configurationActivity(NetworkJob job) {
        boolean recover = currentJob(job) && networkSupports("jobRecovery") && job.status() == NetworkJobStatus.INTERRUPTED;
        return new NetworkActivity(job.updatedAt(), friendlyJobName(job.type()) + " • " + jobStatus(job.status()), job.message(),
                recover ? () -> resume(job) : null, recover && job.canRollback() ? () -> rollback(job) : null);
    }

    private void addRecoveryActions(MountableButtonWidget row, NetworkActivity item) {
        if (item.resume() != null) row.addMountedWidget(rowAction("reload.png", "Resume Operation", item.resume()));
        if (item.rollback() != null) row.addMountedWidget(rowAction("history.png", "Roll Back Changes", item.rollback(), ThemeManager.getAccent("danger")));
    }

    private static String activityTime(long timestamp) {
        return ACTIVITY_TIME.format(Instant.ofEpochMilli(timestamp));
    }

    private void revealActivity() {
        requestLayout(overviewContainer);
        overviewContainer.scrollToWidget(activityFeed.widget(), 0, 60);
    }

    private List<MountableButtonWidget> historyRows() {
        List<NetworkActivity> items = new ArrayList<>();
        lifecycleJobs.stream().sorted(Comparator.comparingLong(NetworkLifecycleJob::updatedAt).reversed()).limit(20)
                .map(this::lifecycleActivity).forEach(items::add);
        activeJobs.stream().sorted(Comparator.comparingLong(NetworkJob::updatedAt).reversed()).limit(20)
                .map(this::configurationActivity).forEach(items::add);
        items.sort(Comparator.comparingLong(NetworkActivity::updatedAt).reversed());
        List<MountableButtonWidget> rows = new ArrayList<>();
        for (NetworkActivity item : items.stream().limit(20).toList()) {
            String time = activityTime(item.updatedAt());
            String description = item.message().isBlank() ? time : time + " • " + item.message();
            MountableButtonWidget row = new MountableButtonWidget.Builder(item.title()).iconPath("terminal.png").description(description).build();
            row.setHint(description);
            row.setClickableSurface(false);
            addRecoveryActions(row, item);
            rows.add(row);
        }
        return rows;
    }

    private void syncAttentionRows() {
        if (activityFeed == null || network == null) return;
        boolean resized = activityFeed.sync(network, lifecycleJobs, activeJobs, runtimeSnapshot, this::displayName, this::memberState);
        Map<String, AttentionItem> desired = new LinkedHashMap<>(savedChecks);
        liveChecks(desired);
        if (!desired.equals(attentionItems)) {
            attentionItems.clear();
            attentionItems.putAll(desired);
            List<PanelContent.Entry> rows = new ArrayList<>();
            desired.forEach((id, item) -> {
                boolean retry = id.startsWith("resyncInventory:");
                boolean access = id.startsWith("issue:security.firewall.unverified:");
                String action = retry ? "Retry" : access ? "Proxy Access" : item.member() != null ? "Server Actions" : "Open " + item.target().label();
                MountableButtonWidget row = new MountableButtonWidget.Builder(item.title())
                        .iconPath(item.blocking() ? "report.png" : "info.png").description(item.description())
                        .hiddenText(action).onClick(() -> {
                            if (retry) retryInventory();
                            else if (access) {
                                openTab(Section.SETTINGS);
                                search(Section.SETTINGS, "");
                                if (header().searchBox != null) header().searchBox.setText("");
                                proxyAccess.collapse(false);
                                requestLayout(settingsContainer);
                            } else if (item.member() != null) currentMember(item.member().nodeId()).ifPresent(this::memberMenu);
                            else openTab(item.target());
                        }).build();
                row.setHint(item.detail().isBlank() ? item.description() : item.detail());
                rows.add(new PanelContent.Entry(row));
            });
            issuesSetting.setEntries(rows);
            issuesSetting.setVisible(!rows.isEmpty());
            resized = true;
        }
        if (resized) requestLayout(overviewContainer);
    }

    private AttentionItem discoveryItem(NetworkValidationIssue issue) {
        NetworkMember member = attentionMember(issue.subject());
        String code = issue.code();
        String title = switch (code) {
            case "security.firewall.unverified" -> "Backend Access Unverified";
            case "runtime.wss.pending" -> "Waiting For A ReSync Certificate";
            case "port.drift" -> "Server Port Changed";
            case "port.conflict", "member.port.duplicate" -> "Port Already In Use";
            case "host.drift" -> "Server Host Changed";
            case "backend.online-mode.drift" -> "Backend Online Mode Is Enabled";
            case "instance.unavailable" -> "Server Missing";
            case "backend.forwarding.unsupported" -> "Forwarding Unsupported";
            default -> code.startsWith("routing.") ? "Join Rule Invalid" : code.startsWith("realm.") ? "Player Group Invalid"
                    : issue.blocksPersistence() ? "Configuration Error" : "Configuration Warning";
        };
        String description = issue.message();
        String detail = "";
        if ("security.firewall.unverified".equals(code)) {
            description = "Remotely could not verify that only the proxy can reach backend ports.";
            detail = "Remotely could not verify the backend firewall. Keep backend ports private and allow connections from the proxy. This warning alone does not mean a server is exposed.";
        }
        Section target = code.startsWith("routing.") ? Section.JOIN_RULES : code.startsWith("realm.") || code.startsWith("path.") ? Section.SHARING : Section.SETTINGS;
        return new AttentionItem(member == null ? title : displayName(member) + " • " + title, description, detail, issue.blocksPersistence(), member, target);
    }

    private void liveChecks(Map<String, AttentionItem> desired) {
        NetworkMember proxy = network.proxyMember();
        boolean liveProxy = network.runtime().enabled() && running(proxy) && runtimeSnapshot != null;
        if (liveProxy && (runtimeSnapshot.state() == NetworkRuntimeConnectionState.UNAVAILABLE || runtimeSnapshot.state() == NetworkRuntimeConnectionState.RECONNECTING)) {
            desired.put("runtime.connection", new AttentionItem("ReSync Disconnected", "The proxy is running but live server data is unavailable.",
                    runtimeSnapshot.message(), false, proxy, Section.SERVERS));
        }
        long now = Clock.system().millis();
        Map<String, NetworkCondition> conditions = new LinkedHashMap<>();
        for (NetworkMember member : network.members()) {
            if (!eligibleForReSync(member)) continue;
            String issue = reSyncIssue(member);
            if (!issue.isBlank()) {
                desired.put("resyncInventory:" + member.instanceId(), new AttentionItem(displayName(member) + " • ReSync Check Failed",
                        issue, "", false, member, Section.SERVERS));
            }
            if (!running(member)) continue;
            if (!liveProxy || !runtimeSnapshot.connected()) continue;
            NetworkRuntimeNodePresence node = runtimeSnapshot.liveNode(member.nodeId(), now).orElse(null);
            NetworkCondition.collect(conditions, member, node, displayName(member));
        }
        conditions.forEach((key, condition) -> desired.put(key, new AttentionItem(condition.summary(), condition.detail(), "",
                condition.severity() == NetworkIncidentSeverity.CRITICAL, attentionMember(condition.nodeId()), Section.SERVERS)));
    }

    private NetworkMember attentionMember(String subject) {
        if (subject == null || subject.isBlank() || subject.equals(networkId)) return null;
        return network.members().stream().filter(member -> member.nodeId().equalsIgnoreCase(subject) || member.instanceId().equalsIgnoreCase(subject)
                || member.routeName().equalsIgnoreCase(subject) || displayName(member).equalsIgnoreCase(subject)).findFirst().orElse(null);
    }

    private MarkdownWidget overviewText(String text, int width, int height) {
        MarkdownWidget body = new MarkdownWidget("", 0, 0, width, height);
        body.setMediaEnabled(false);
        body.setText(text);
        return body;
    }

    private String friendlyJobName(NetworkJobType type) {
        return switch (type) {
            case QUICK_CREATE -> "Creating Network";
            case ATTACH -> "Adding Server";
            case DETACH -> "Removing Server";
            case ROUTING -> "Updating Join Rules";
            case REALMS -> "Updating Shared Data";
            case ROTATE_SECRET -> "Refreshing Connection Security";
            case RECONCILE -> "Repairing Network";
            case DELETE -> "Dissolving Network";
            case ADOPT -> "Connecting Existing Network";
            case LIFECYCLE -> "Updating Network";
        };
    }

    private SquareButtonWidget rowAction(String icon, String hint, Runnable action) {
        return rowAction(icon, hint, action, ThemeManager.getDefaultAccent());
    }

    private SquareButtonWidget rowAction(String icon, String hint, Runnable action, Accent accent) {
        return new SquareButtonWidget.Builder().imagePath(icon).hint(hint).hintDelay(0.15f).onClick(action).accentType(accent).animateElevation(false).size(18, 18).build();
    }

    private void styleRow(Container container, MountableButtonWidget row, Accent accent, int height) {
        row.setAccent(accent);
        row.setSize(Math.max(220, container.getEffectiveWidth() - 10), height);
    }

    private void filterServers() {
        boolean any = false;
        for (NetworkMember member : network.members()) {
            boolean visible = serverSearchQuery.isBlank() || serverSearchText(member).contains(serverSearchQuery);
            serverRows.get(member.nodeId()).setVisible(visible);
            any |= visible;
        }
        noServers.setVisible(!any);
    }

    private void openAddServer() {
        if (applyingNetworkChange || !networkSupports("externalMembership") && !requireNetworkCapability("membership")) return;
        ScreenManager.getInstance().setScreen(new NetworkMemberScreen(this, RemotelyClient.INSTANCE, provider, networkId, network, networkSupports("externalMembership")));
    }

    private void populateRouting(Container container) {
        joinRules = new NetworkJoinRules(this, container, draft -> {
            routingGroups = draft;
            syncRoutingRows();
            syncProxyAccess();
        });
        syncRoutingRows();
    }

    private void syncRoutingRows() {
        if (joinRules == null) return;
        joinRules.sync(network, routingGroups, this::displayName, this::memberIcon);
        requestLayout(routingContainer);
    }

    private void searchRouting(String query) {
        if (joinRules == null) return;
        joinRules.search(query);
        requestLayout(routingContainer);
    }

    private void runPreflight() {
        if (!requireNetworkCapability("preflight")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Checking Join Path", network.name());
        provider.preflight(networkId).whenComplete((report, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            if (throwable != null) {
                notification.update().message("Player Join Check Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                refresh();
                return;
            }
            boolean passed = report.status() == NetworkPreflightStatus.SUCCEEDED;
            String summary = report.summary();
            if (!passed) {
                summary = report.checks().stream().filter(check -> check.status() == NetworkPreflightCheckStatus.FAILED).findFirst()
                        .map(check -> report.summary() + ": " + check.label() + ". " + check.detail()).orElse(summary);
            }
            notification.update().message(passed ? "Join Path Ready" : "Player Join Check Failed").description(summary).type(passed ? Notification.Type.SUCCESS : Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            if (contentReady && networkChangeListenerRegistered && !dissolving) openPreflightReport(report);
            refresh();
        }));
    }

    private void openPreflightReport(NetworkPreflightReport report) {
        PopupWidget[] popup = new PopupWidget[1];
        PopupWidget.Builder builder = new PopupWidget.Builder("Test Joins").width(410).setMinSize(220, 48)
                .scrolling(true).onClose(() -> popup[0].hide());
        SquareButtonWidget retry = rowAction("reload.png", "Test Again", () -> {
            popup[0].hide();
            runPreflight();
        });
        builder.addRow(report.checks().isEmpty() ? "No Checks Returned" : report.summary(), retry);
        for (var check : report.checks().stream().sorted(Comparator.comparing(NetworkPreflightCheck::status).reversed()).toList()) {
            String icon = switch (check.status()) {
                case FAILED -> "report.png";
                case WARNING -> "info.png";
                case PASSED -> "checkmark.png";
            };
            MountableButtonWidget row = new MountableButtonWidget.Builder(check.label()).iconPath(icon).description(check.detail()).build();
            row.setClickableSurface(false);
            row.setHint(titleCase(check.status().name()) + " • " + check.detail());
            if (check.status() == NetworkPreflightCheckStatus.FAILED) row.setAccent(ThemeManager.getAccent("danger"));
            NetworkMember member = attentionMember(check.subject());
            if (member != null && member.isManaged() && instancesById.containsKey(member.instanceId())) {
                row.addMountedWidget(rowAction("external.png", "Open Server", () -> {
                    popup[0].hide();
                    currentMember(member.nodeId()).ifPresent(this::openMember);
                }));
            }
            builder.addRow("", row);
        }
        popup[0] = showPopup(builder.build());
    }

    private void prepareSecretRotation() {
        if (applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("secretRotation")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Refreshing Connection Security", network.name());
        provider.rotateSecret(networkId)
            .whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
                setApplyingNetworkChange(false);
                finishOperation(notification, job, throwable, "Connection Security Refreshed");
            }));
    }

    private boolean confirmRevision(long revision) {
        if (network.revision() == revision && networkChangeListenerRegistered) return true;
        new Notification("Network Changed", "Check The Current Servers And Try Again", Notification.Type.WARN);
        return false;
    }

    private void dissolve() {
        if (applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("dissolve")) return;
        dissolving = true;
        refreshGeneration++;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Dissolving Network", network.name());
        BooleanSupplier current = provider.mutationAdmission();
        provider.dissolve(networkId).whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
            dissolving = false;
            setApplyingNetworkChange(false);
            if (!current.getAsBoolean()) {
                notification.update().message("Account Changed").description("Refresh Your Servers To Check The Network").type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (throwable instanceof NetworkDissolvePending pending) {
                notification.update().message("Network Removed").description(pending.getMessage()).cause(pending).type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
            } else if (throwable != null) {
                String message = throwable instanceof HostedNetworkClient.OperationFailure ? "Dissolve Failed" : "Dissolve Not Confirmed";
                notification.update().message(message).description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                refresh(false);
                return;
            } else if (job == null || job.status() != NetworkJobStatus.SUCCEEDED) {
                notification.update().message("Dissolve Failed").description(job == null ? "Dissolve job did not finish" : job.message()).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                refresh(false);
                return;
            } else {
                NetworkValidationIssue warning = job.issues().stream().filter(issue -> issue.code().startsWith("dissolve.")).findFirst().orElse(null);
                String result = warning != null ? warning.message() : job.message().isBlank() ? network.name() : job.message();
                notification.update().message("Network Dissolved").description(result)
                        .type(warning == null ? Notification.Type.SUCCESS : Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
            }
            ScreenManager.getInstance().goBack(this, parent);
            if (parent instanceof ServerManagerScreen manager) manager.refreshNetworks(provider.inventoryNetworkId(networkId));
        }));
    }

    private void openMember(NetworkMember member) {
        if (!member.isManaged()) {
            memberMenu(member);
            return;
        }
        NetworkOverviewProvider.ServerView instance = instancesById.get(member.instanceId());
        if (instance == null || instance.serverId().isBlank()) {
            new Notification("Server Unavailable", displayName(member), Notification.Type.ERROR);
            return;
        }
        provider.openServer(this, instance.serverId());
    }

    private void openConnectionKey() {
        if (!openingResourceNode.isBlank() || !provider.connectionKeyCapability().supported()) return;
        BooleanSupplier admission = provider.connectionKeyAdmission();
        watchConnection(admission);
        long generation = ++resourceGeneration;
        long revision = network.revision();
        Async<String> request;
        try {
            request = provider.connectionKey(networkId);
        } catch (RuntimeException failure) {
            request = Async.failed(failure);
        }
        request.whenComplete((key, failure) -> ScreenManager.getInstance().execute(() -> {
            if (generation != resourceGeneration || !networkChangeListenerRegistered || network.revision() != revision || !admission.getAsBoolean()) return;
            if (failure != null || key == null || key.isBlank()) {
                Notification.error("Connection Key Unavailable", failure == null ? "Apply Network Settings Before Opening The Connection Key" : rootMessage(failure), failure);
                return;
            }
            TextInputWidget input = secretInput(256, false);
            input.setText(key.trim());
            SquareButtonWidget copy = rowAction("copy.png", "Copy Forwarding Key", () -> {
                if (!admission.getAsBoolean() || !confirmRevision(revision)) {
                    clearSecretInputs();
                    return;
                }
                client.runtime().clipboardHandler().setClipboard(input.getText());
                clearSecretInputs();
                new Notification("Forwarding Key Copied", "Use This Key On The External Server", Notification.Type.SUCCESS);
            });
            PopupWidget.Builder builder = new PopupWidget.Builder("Velocity Forwarding").width(352).onClose(this::clearSecretInputs);
            builder.addRow(new PopupWidget.PopupRow.Builder("Forwarding Key", input, copy)
                    .description("Allow Only The Proxy To Connect To The External Server").build());
            connectionKeyPopup = showPopup(builder.build());
        }));
    }

    private void confirmDetach(NetworkMember member, NetworkOverviewProvider.ServerView instance) {
        String issue = network.detachIssue(member);
        if (!issue.isBlank()) {
            openTab(network.members().size() <= 2 ? Section.SERVERS : Section.SHARING);
            new Notification("Before Detaching " + displayName(member), issue, Notification.Type.WARN);
            return;
        }
        long revision = network.revision();
        List<AnimatedWidget> details = new ArrayList<>();
        details.add(DeletionPopup.entry("Detach " + displayName(member), "server.png"));
        details.add(DeletionPopup.entry(member.isManaged() ? "Restore Independent Settings" : "Remove This Proxy Route", "unmerge.png"));
        long removed = network.routingGroups().stream().filter(rule -> rule.nodeIds().equals(List.of(member.nodeId()))).count();
        if (removed > 0) details.add(DeletionPopup.entry("Remove " + removed + (removed == 1 ? " Empty Join Rule" : " Empty Join Rules"), "merge.png"));
        details.add(DeletionPopup.entry("Keep Server Files And Worlds", "folder.png"));
        DeletionPopup.show(this, details,
                DeletionPopup.Action.action("Detach Server", "unmerge.png", true, popup -> {
                    popup.hide();
                    if (!confirmRevision(revision)) return;
                    if (!member.isManaged()) detachExternal(member);
                    else if (instance != null) detachManaged(member, instance);
                    else new Notification("Server Unavailable", displayName(member), Notification.Type.ERROR);
                }));
    }

    private void setRuntimeMode(NetworkMember member, NetworkRuntimeNodeStatus status) {
        if (!requireNetworkCapability("runtimeControl")) return;
        String issue = admissionIssue(member, admissionPresence(member));
        if (!issue.isBlank()) {
            new Notification("Player Routing Unavailable", issue, Notification.Type.WARN);
            return;
        }
        setApplyingNetworkChange(true);
        String action = status == NetworkRuntimeNodeStatus.ONLINE ? "Resuming" : status == NetworkRuntimeNodeStatus.DRAINING ? "Draining" : "Starting Maintenance";
        Notification notification = operationNotification(action + " Server", displayName(member));
        provider.runtimeNodeMode(networkId, member.nodeId(), status).whenComplete((unused, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            if (throwable != null) {
                notification.update().message("Server Update Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            notification.update().message("Server Updated").description(displayName(member) + " • " + titleCase(status.name())).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            refresh();
        }));
    }

    private void setupNetworkReSync() {
        if (applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("resync")) return;
        if (inventoryPending() || inventoryFailed()) {
            openTab(Section.SHARING);
            return;
        }
        if (provider.reactorNetwork()) {
            applyNetworkReSync(network.revision(), Set.of(), NetworkReSync.preferred());
            return;
        }
        NetworkMember proxy = network.proxyMember();
        if (proxy == null || !instancesById.containsKey(proxy.instanceId())) {
            new Notification("ReSync Setup Failed", "Network Proxy Is Unavailable", Notification.Type.ERROR);
            return;
        }
        long revision = network.revision();
        PopupWidget[] popup = new PopupWidget[1];
        PopupWidget.Builder builder = new PopupWidget.Builder("Set Up ReSync").width(420).scrolling(true);
        Set<String> selected = new LinkedHashSet<>();
        boolean missing = !Boolean.TRUE.equals(installation(proxy));
        builder.addRow(displayName(proxy), new MountableButtonWidget.Builder(missing ? "Proxy • Missing" : "Proxy • Installed").build());
        for (NetworkMember member : network.members()) {
            if (member.isProxy() || !eligibleForReSync(member)) continue;
            String issue = reSyncIssue(member);
            if (!issue.isBlank()) {
                builder.addRow(displayName(member), new MountableButtonWidget.Builder(issue).build());
                continue;
            }
            boolean installed = Boolean.TRUE.equals(installation(member));
            missing |= !installed;
            String id = member.instanceId();
            if (member.resyncEnabled()) {
                selected.add(id);
                builder.addRow(displayName(member), new MountableButtonWidget.Builder(installed ? "Enabled" : "Enabled • Missing").build());
            } else {
                if (installed && !network.runtime().enabled()) selected.add(id);
                builder.addToggle(displayName(member), installed ? "Use Installed ReSync" : "ReSync Is Missing", selected.contains(id), enabled -> {
                    if (enabled) selected.add(id);
                    else selected.remove(id);
                });
            }
        }
        NetworkReSync[] mode = {missing ? NetworkReSync.preferred() : NetworkReSync.INSTALLED};
        if (missing) builder.addDropdown("ReSync", "Dev Includes Network Support. Existing Plugins Are Kept",
                List.of(NetworkReSync.INSTALLED, NetworkReSync.STABLE, NetworkReSync.DEV), mode[0], NetworkReSync::label, value -> mode[0] = value);
        builder.addTitleAction("Enable ReSync", () -> {
            if (selected.isEmpty()) {
                new Notification("Choose A Server", "Select At Least One Backend For Sharing", Notification.Type.WARN);
                return;
            }
            popup[0].hide();
            applyNetworkReSync(revision, Set.copyOf(selected), mode[0]);
        }, PopupWidget.TitleActionRole.PRIMARY);
        popup[0] = showPopup(builder.build());
    }

    private void applyNetworkReSync(long revision, Set<String> selected, NetworkReSync mode) {
        if (!requireNetworkCapability("resync")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Setting Up ReSync", "Preparing Network Sharing");
        Async<NetworkJob> setup = provider.enableReSync(networkId, revision, selected, mode);
        setup.whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (resourcesPanel != null) resourcesPanel.refresh();
            setApplyingNetworkChange(false);
            if (throwable != null || job == null || job.status() != NetworkJobStatus.SUCCEEDED) {
                notification.update().message("ReSync Setup Failed").description(throwable != null ? rootMessage(throwable) : job == null ? "Network Job Did Not Finish" : job.message()).cause(throwable)
                        .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                refresh();
            } else {
                finishOperation(notification, job, null, "ReSync Configured");
            }
        }));
    }

    private void executeProxyCommand(TextInputWidget input) {
        String command = input.getText().trim();
        if (command.isBlank() || !commandReady("command")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Running Proxy Command", network.name());
        provider.executeProxyCommand(networkId, command).whenComplete((unused, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            if (throwable != null) {
                notification.update().message("Proxy Command Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (command.equals(input.getText().trim())) input.setText("");
            notification.update().message("Proxy Command Complete").description(network.name()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
        }));
    }

    private void broadcastMessage(TextInputWidget input) {
        String message = input.getText().trim();
        if (message.isBlank() || !commandReady("broadcast")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Broadcasting Message", network.name());
        provider.broadcastMessage(networkId, message).whenComplete((unused, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            if (throwable != null) {
                notification.update().message("Broadcast Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (message.equals(input.getText().trim())) input.setText("");
            notification.update().message("Broadcast Sent").description(network.name()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
        }));
    }

    private void detachExternal(NetworkMember member) {
        if (applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("externalMembership")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Detaching External Server", displayName(member));
        provider.detach(networkId, member.nodeId()).whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishOperation(notification, job, throwable, "External Server Removed");
        }));
    }

    private void detachManaged(NetworkMember member, NetworkOverviewProvider.ServerView instance) {
        if (applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("membership")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Detaching Server", displayName(member));
        provider.detach(networkId, member.nodeId()).whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishOperation(notification, job, throwable, "Server Detached");
        }));
    }

    private void reconcile() {
        if (applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("reconcile")) return;
        setApplyingNetworkChange(true);
        boolean enableForwarding = network.forwarding().mode() == ForwardingMode.NONE;
        Notification notification = operationNotification("Reapplying Network Settings", network.name());
        provider.reconcile(networkId).whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishOperation(notification, job, throwable, enableForwarding ? "Modern Forwarding Enabled" : "Network Settings Reapplied");
        }));
    }

    private void resume(NetworkJob job) {
        if (!currentJob(job) || !activeJobs.contains(job)) {
            new Notification("Operation Out Of Date", "Check the latest network activity.", Notification.Type.WARN);
            refresh();
            return;
        }
        if (!requireNetworkCapability("jobRecovery")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Resuming Network", job.message());
        provider.resumeJob(networkId, job.jobId()).whenComplete((updated, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishOperation(notification, updated, throwable);
        }));
    }

    private void rollback(NetworkJob job) {
        if (!currentJob(job) || !activeJobs.contains(job)) {
            new Notification("Operation Out Of Date", "Check the latest network activity.", Notification.Type.WARN);
            refresh();
            return;
        }
        if (!requireNetworkCapability("jobRecovery")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Rolling Back Network", job.message());
        provider.rollbackJob(networkId, job.jobId()).whenComplete((updated, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishOperation(notification, updated, throwable);
        }));
    }

    private void lifecycle(NetworkLifecycleOperation operation) {
        if (applyingNetworkChange) {
            return;
        }
        if (!requireNetworkCapability("lifecycle")) return;
        setApplyingNetworkChange(true);
        if (operation == NetworkLifecycleOperation.RESTART || operation == NetworkLifecycleOperation.ROLLING_RESTART) {
            networkPowerButton.setBusy(operation == NetworkLifecycleOperation.RESTART ? "Restarting" : "Rolling Restart");
        } else {
            networkPowerButton.updateState(operation == NetworkLifecycleOperation.START ? "STARTING" : "STOPPING");
        }
        header().requestLayoutUpdate();
        Notification notification = operationNotification(titleCase(operation.name()) + " Network", network.name());
        provider.lifecycle(networkId, operation, operationProgress(notification, "Network")).whenComplete((job, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishLifecycle(notification, job, throwable);
        }));
    }

    private void resumeLifecycle(NetworkLifecycleJob job) {
        if (!lifecycleJobs.contains(job) || !job.canResume(network, lifecycleJobs)) {
            new Notification("Operation Out Of Date", "Start a new operation with the current network settings.", Notification.Type.WARN);
            refresh();
            return;
        }
        if (!requireNetworkCapability("lifecycleRecovery")) return;
        setApplyingNetworkChange(true);
        Notification notification = operationNotification("Resuming " + titleCase(job.operation().name()), job.message());
        provider.resumeLifecycle(networkId, job.jobId(), operationProgress(notification, "Network")).whenComplete((updated, throwable) -> ScreenManager.getInstance().execute(() -> {
            setApplyingNetworkChange(false);
            finishLifecycle(notification, updated, throwable);
        }));
    }

    private Notification operationNotification(String message, String description) {
        return new Notification.Builder().message(message).description(description).type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
    }

    private Consumer<NetworkOperationStatus> operationProgress(Notification notification, String scope) {
        return status -> ScreenManager.getInstance().execute(() -> {
            String title = switch (status.stage()) {
                case VALIDATING -> "Checking Network";
                case PROVISIONING -> "Preparing Servers";
                case PLANNING -> "Preparing Network";
                case APPLYING -> "Configuring Network";
                case LIFECYCLE -> status.lifecycleJob() == null ? "Updating " + scope : switch (status.lifecycleJob().operation()) {
                    case START -> "Starting " + scope;
                    case STOP -> "Stopping " + scope;
                    case RESTART, ROLLING_RESTART -> "Restarting " + scope;
                    case DRAIN -> "Draining " + scope;
                };
                case VERIFYING -> "Checking Servers";
                case ROLLBACK -> "Restoring Network";
                case COMPLETE -> "Finishing Network Action";
            };
            List<String> details = new ArrayList<>();
            details.add(network == null ? "Network" : network.name());
            if (status.state() == NetworkOperationState.ADMITTED) details.add("Request Accepted");
            else if (!status.message().isBlank()) details.add(status.message());
            if (status.lifecycleJob() != null && !status.lifecycleJob().steps().isEmpty()) {
                long completed = status.lifecycleJob().steps().stream().filter(NetworkLifecycleStep::complete).count();
                details.add(completed + " Of " + status.lifecycleJob().steps().size() + " Steps Complete");
            }
            notification.update().message(title).description(String.join(" • ", details)).commit();
        });
    }

    private void finishOperation(Notification notification, NetworkJob job, Throwable throwable) {
        finishOperation(notification, job, throwable, "Network Ready");
    }

    private void finishOperation(Notification notification, NetworkJob job, Throwable throwable, String successMessage) {
        if (throwable != null) {
            notification.update().message("Network Operation Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            refresh();
            return;
        }
        if (job == null || (job.status() != NetworkJobStatus.SUCCEEDED && job.status() != NetworkJobStatus.ROLLED_BACK)) {
            String title = job == null ? "Network Operation Failed" : friendlyJobName(job.type()) + " • " + jobStatus(job.status());
            notification.update().message(title).description(job == null ? "Network operation did not finish" : job.message()).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            refresh();
            return;
        }
        NetworkValidationIssue warning = job.issues().stream().filter(issue -> issue.code().equals("detach.restore-point.missing")).findFirst().orElse(null);
        if (job.status() == NetworkJobStatus.SUCCEEDED && warning != null) {
            notification.update().message(successMessage).description(warning.message()).type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
            refresh();
            return;
        }
        String description = job.status() == NetworkJobStatus.SUCCEEDED && job.restartRequired() ? "Restart Affected Servers To Apply Changes" : job.message();
        notification.update().message(job.status() == NetworkJobStatus.ROLLED_BACK ? "Network Rolled Back" : successMessage).description(description).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
        refresh();
    }

    private void finishLifecycle(Notification notification, NetworkLifecycleJob job, Throwable throwable) {
        if (throwable != null) {
            notification.update().message("Network Operation Failed").description(rootMessage(throwable)).cause(throwable).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            refresh();
            return;
        }
        if (job == null || job.status() != NetworkLifecycleStatus.SUCCEEDED) {
            String title = job == null ? "Network Operation Failed" : titleCase(job.operation().name()) + " " + lifecycleStatus(job.status());
            notification.update().message(title).description(job == null ? "The network action did not finish" : job.message()).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            refresh();
            return;
        }
        notification.update().message(titleCase(job.operation().name()) + " Complete").description(job.message()).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
        refresh();
    }

    private void refresh() {
        refresh(true);
    }

    private void refresh(boolean reportFailure) {
        if (dissolving || !networkChangeListenerRegistered) return;
        if (!provider.available()) {
            if (!contentReady) showNetworkStatus("Network Unavailable", "Select To Retry", true);
            else if (reportFailure) new Notification("Network Unavailable", Notification.Type.ERROR);
            return;
        }
        if (!contentReady) showNetworkStatus("Loading Network", "Loading Servers And Settings", false);
        long generation = ++refreshGeneration;
        Async.supply(() -> provider.load(networkId)).thenCompose(value -> value).whenComplete((state, throwable) -> ScreenManager.getInstance().execute(() -> {
            if (generation != refreshGeneration || !networkChangeListenerRegistered) {
                return;
            }
            if (throwable != null || state == null || state.network() == null || !networkId.equals(state.network().networkId())) {
                if (!contentReady || reportFailure) {
                    String message = throwable == null ? "Network Data Is Unavailable" : rootMessage(throwable);
                    if (!contentReady) showNetworkStatus("Network Unavailable", message, true);
                    else Notification.error("Network Refresh Failed", message, throwable);
                }
                return;
            }
            applyNetworkState(state);
        }));
    }

    private void applyNetworkState(NetworkOverviewProvider.OverviewState state) {
        if (contentReady && state.network().revision() < network.revision()) return;
        if (!contentReady) {
            applyInitialState(state);
            for (Container container : sections.values()) {
                container.clearWidgets();
            }
            buildContent();
            contentReady = true;
            setApplyingNetworkChange(false);
            if (container() == resourcesContainer || container() == sharingContainer && needsSharingInventory()) resourcesPanel.activate();
            for (Section target : Section.values()) {
                String query = queries.get(sections.get(target));
                if (query != null && !query.isBlank()) search(target, query);
            }
            return;
        }
        NetworkDefinition previous = network;
        boolean nameDirty = networkName != null && !networkName.get().trim().equals(previous.name());
        boolean routingDirty = !routingGroups.equals(previous.routingGroups());
        boolean realmsDirty = !syncRealms.equals(previous.syncRealms());
        network = state.network();
        instances = liveServers(state.servers());
        instancesById.clear();
        instances.forEach(instance -> instancesById.put(instance.id(), instance));
        discovery = state.discovery();
        runtimeSnapshot = latestRuntimeSnapshot(runtimeSnapshot, state.runtime());
        incidents = state.incidents();
        lifecycleJobs = state.lifecycleJobs();
        activeJobs = state.jobs();
        transferFailureHeat = state.transferFailureHeat();
        capabilities = state.capabilities();
        reSyncInstalled = state.reSyncInstalled();
        if (!routingDirty) routingGroups = List.copyOf(network.routingGroups());
        if (!realmsDirty) syncRealms = List.copyOf(network.syncRealms());
        if (!nameDirty && networkName != null) networkName.set(network.name());
        updateNetworkPowerButton();
        topologyWidget.applyNetwork(network, discovery.observations());
        batchingLayout = true;
        try {
            syncServerRows();
            syncRoutingRows();
            refreshSharing(previous);
            syncPlayerDataRows();
            resourcesPanel.sync(network, instancesById);
            syncOverview();
            schedulePresenceExpiry();
            syncReSyncStatus();
            syncSettings();
        } finally {
            batchingLayout = false;
        }
        overviewContainer.updateWidgetPositions();
        serversContainer.updateWidgetPositions();
        routingContainer.updateWidgetPositions();
        resourcesContainer.updateWidgetPositions();
        sharingContainer.updateWidgetPositions();
        settingsContainer.updateWidgetPositions();
    }

    private void registerRuntimeChangeListener() {
        if (runtimeChangeListenerRegistered) {
            return;
        }
        provider.addRuntimeListener(runtimeChangeListener);
        runtimeChangeListenerRegistered = true;
    }

    private void registerNetworkChangeListener() {
        if (networkChangeListenerRegistered) {
            return;
        }
        provider.addListener(networkChangeListener);
        networkChangeListenerRegistered = true;
    }

    private void queueNetworkState(NetworkOverviewProvider.OverviewState state) {
        if (state != null && state.network() != null && networkId.equals(state.network().networkId())) {
            long generation = serverStateGeneration;
            ScreenManager.getInstance().execute(() -> {
                if (dissolving || !networkChangeListenerRegistered || generation != serverStateGeneration) return;
                if (contentReady && state.network().revision() < network.revision()) return;
                refreshGeneration++;
                applyNetworkState(state);
            });
        }
    }

    private List<NetworkOverviewProvider.ServerView> liveServers(List<NetworkOverviewProvider.ServerView> servers) {
        return servers.stream().map(server -> observedServerStates.containsKey(server.id()) ? withState(server, observedServerStates.get(server.id())) : server).toList();
    }

    private NetworkOverviewProvider.ServerView withState(NetworkOverviewProvider.ServerView server, String state) {
        return server.state().equals(state) ? server : new NetworkOverviewProvider.ServerView(server.id(), server.name(), server.proxy(), server.managed(),
                server.hostScope(), server.address(), server.port(), state, server.icon(), server.serverId(), server.supportsReSync());
    }

    private void queueServerState(String serverId, String state) {
        long generation = serverStateGeneration;
        ScreenManager.getInstance().execute(() -> {
            if (!serverStateListenerRegistered || generation != serverStateGeneration) return;
            observedServerStates.put(serverId, state);
            NetworkOverviewProvider.ServerView current = instancesById.get(serverId);
            if (current == null || current.state().equals(state)) return;
            NetworkOverviewProvider.ServerView updated = withState(current, state);
            instancesById.put(serverId, updated);
            instances = instances.stream().map(instance -> instance.id().equals(serverId) ? updated : instance).toList();
            updateNetworkPowerButton();
            if (contentReady) {
                syncCommandStatus();
                syncAttentionRows();
            }
            if (network != null && serversContainer != null) {
                for (NetworkMember member : network.members()) {
                    MountableButtonWidget row = serverRows.get(member.nodeId());
                    if (row != null && member.instanceId().equals(serverId)) updateMemberRow(serversContainer, row, member, runtimeSnapshot);
                }
            }
        });
    }

    private void queueRuntimeSnapshot(NetworkRuntimeSnapshot snapshot) {
        if (snapshot == null || !networkId.equals(snapshot.networkId())) {
            return;
        }
        ScreenManager.getInstance().execute(() -> applyRuntimeSnapshot(snapshot));
    }

    private void applyRuntimeSnapshot(NetworkRuntimeSnapshot snapshot) {
        if (!runtimeChangeListenerRegistered || snapshot == null || !networkId.equals(snapshot.networkId())) {
            return;
        }
        NetworkRuntimeSnapshot latest = latestRuntimeSnapshot(runtimeSnapshot, snapshot);
        if (latest == runtimeSnapshot) {
            return;
        }
        runtimeSnapshot = latest;
        if (contentReady) {
            syncCommandStatus();
            syncAttentionRows();
        }
        schedulePresenceExpiry();
        if (network == null || serversContainer == null) {
            return;
        }
        for (NetworkMember member : network.members()) {
            MountableButtonWidget row = serverRows.get(member.nodeId());
            if (row != null) {
                updateMemberRow(serversContainer, row, member, runtimeSnapshot);
            }
        }
    }

    private NetworkRuntimeSnapshot latestRuntimeSnapshot(NetworkRuntimeSnapshot current, NetworkRuntimeSnapshot candidate) {
        if (candidate == null || !networkId.equals(candidate.networkId())) {
            return current;
        }
        return current == null || candidate.updatedAt() >= current.updatedAt() ? candidate : current;
    }

    @Override
    public void removed() {
        closeCommands();
        contentReady = false;
        if (resourcesPanel != null) resourcesPanel.close();
        resourcesPanel = null;
        sections.clear();
        queries.clear();
        if (subdomain != null) subdomain.close();
        subdomain = null;
        if (networkAddress != null) networkAddress.cleanup();
        networkAddress = null;
        clearSecretInputs();
        if (authListenerRegistered) provider.removeAuthStateListener(authListener);
        authListenerRegistered = false;
        serverStateListenerRegistered = false;
        serverStateGeneration++;
        observedServerStates.clear();
        provider.removeServerStateListener(serverStateListener);
        refreshGeneration++;
        toolGeneration++;
        resourceGeneration++;
        openingResourceNode = "";
        closeSharingEditor();
        playerGroupEditors.values().forEach(PlayerGroupEditor::close);
        playerGroupEditors.clear();
        if (networkChangeListenerRegistered) {
            provider.removeListener(networkChangeListener);
        }
        if (runtimeChangeListenerRegistered) {
            provider.removeRuntimeListener(runtimeChangeListener);
        }
        networkChangeListenerRegistered = false;
        runtimeChangeListenerRegistered = false;
        super.removed();
    }

    private String lifecycleStatus(NetworkLifecycleStatus status) {
        return switch (status) {
            case READY -> "Ready";
            case RUNNING -> "Running";
            case INTERRUPTED -> "Interrupted";
            case SUCCEEDED -> "Complete";
            case FAILED -> "Failed";
        };
    }

    private String jobStatus(NetworkJobStatus status) {
        return switch (status) {
            case PLANNING -> "Planning";
            case READY -> "Ready";
            case RUNNING -> "Running";
            case INTERRUPTED -> "Interrupted";
            case ROLLING_BACK -> "Rolling Back";
            case SUCCEEDED -> "Complete";
            case ROLLED_BACK -> "Rolled Back";
            case FAILED -> "Failed";
            case BLOCKED -> "Blocked";
        };
    }

    private String titleCase(String value) {
        String normalized = value == null ? "" : value.toLowerCase(Locale.ROOT).replace('_', ' ');
        StringBuilder result = new StringBuilder(normalized.length());
        boolean capitalize = true;
        for (char character : normalized.toCharArray()) {
            result.append(capitalize ? Character.toUpperCase(character) : character);
            capitalize = character == ' ';
        }
        return result.toString();
    }

    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        String message = current.getMessage();
        return message == null || message.isBlank() ? "Network Operation Failed" : message;
    }

    private boolean canStart(String state) {
        return "STOPPED".equals(state) || "OFFLINE".equals(state) || "CRASHED".equals(state);
    }

    private final class PlayerGroupEditor {
        private final String id;
        private SyncRealm original;
        private final Container container;
        private final SearchMode search;
        private final ConfigOption<String> name;
        private final ConfigOption<String> pluginData;
        private final ConfigOption<String> snapshots;
        private final ConfigOption<String> days;
        private final ConfigOption<SyncLocationPolicy> location;
        private final Map<String, ConfigOption<Boolean>> servers;
        private final Map<SyncDataFamily, ConfigOption<Boolean>> families;
        private TabsManager.Tab tab;

        private PlayerGroupEditor(String id, SyncRealm original, Container container, SearchMode search, ConfigOption<String> name,
                                  ConfigOption<String> pluginData, ConfigOption<String> snapshots, ConfigOption<String> days,
                                  ConfigOption<SyncLocationPolicy> location, Map<String, ConfigOption<Boolean>> servers,
                                  Map<SyncDataFamily, ConfigOption<Boolean>> families) {
            this.id = id;
            this.original = original;
            this.container = container;
            this.search = search;
            this.name = name;
            this.pluginData = pluginData;
            this.snapshots = snapshots;
            this.days = days;
            this.location = location;
            this.servers = servers;
            this.families = families;
        }

        private boolean current() {
            SyncRealm latest = syncRealms.stream().filter(realm -> realm.id().equals(id)).findFirst().orElse(null);
            if (Objects.equals(latest, original)) return true;
            tabs().setActiveTab(container);
            new Notification("Player Group Changed", "Reopen The Group To See Its Latest Settings", Notification.Type.WARN);
            return false;
        }

        private SyncRealm read() {
            Set<String> nodes = servers.entrySet().stream().filter(entry -> entry.getValue().get()).map(Map.Entry::getKey).collect(Collectors.toCollection(LinkedHashSet::new));
            Set<SyncDataFamily> selected = families.entrySet().stream().filter(entry -> entry.getValue().get()).map(Map.Entry::getKey).collect(Collectors.toCollection(LinkedHashSet::new));
            Set<String> current = network.members().stream().filter(member -> !member.isProxy()).map(NetworkMember::nodeId).collect(Collectors.toSet());
            if (!current.containsAll(nodes) || original != null && !servers.keySet().containsAll(original.nodeIds())) {
                throw new IllegalArgumentException("Servers Changed. Reopen The Player Group");
            }
            return buildPlayerGroup(id, name.get(), nodes, selected, location.get(), pluginData.get(), snapshots.get(), days.get());
        }

        private void close() {
            search.setOnTextChange(null);
            search.setOnSearchEnter(null);
            container.clearWidgets();
        }
    }

    private record NetworkActivity(long updatedAt, String title, String message, Runnable resume, Runnable rollback) {
    }

    private record AttentionItem(String title, String description, String detail, boolean blocking, NetworkMember member, Section target) {
    }


}
