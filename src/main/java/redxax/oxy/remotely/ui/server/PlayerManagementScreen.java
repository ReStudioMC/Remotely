package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import restudio.rebase.ui.worldmap.WorldMapSource;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.packcontent.ServerPackContent;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.player.PlayerStreamStatus;
import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.player.management.PlayerManagementService;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.PlayerSectionState;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.minecraft.player.PlayerData;
import redxax.oxy.remotely.ui.server.management.PlayerInventorySections;
import redxax.oxy.remotely.ui.widgets.management.InventoryWidget;
import redxax.oxy.remotely.ui.widgets.management.PlayerActionMenu;
import redxax.oxy.remotely.ui.widgets.management.PlayerDetails;
import redxax.oxy.remotely.ui.widgets.management.PlayerHeadButton;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.widgets.management.PlayerModelPreviewWidget;
import redxax.oxy.remotely.ui.widgets.management.PlayerRecordingPanel;
import restudio.rebase.ui.widgets.ViewSwitcherWidget;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenRoute;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.desktop.DesktopWindowBehaviorProvider;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.rescreen.TabsManager;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.ScreenWindowWidget;
import restudio.rescreen.ui.screens.DesktopWindowsOverlay;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Identifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

public final class PlayerManagementScreen extends ReScreen implements DesktopWindowBehaviorProvider {
    UnifiedPlayer player;
    final PlayerManagerController controller;
    private final Object parent;
    private final String appId;
    private final Consumer<PlayerManagerController.PlayerListSnapshot> rosterListener = this::acceptRoster;
    private final Map<UUID, PlayerHeadButton> rosterRows = new LinkedHashMap<>();
    private final Map<UUID, IconButton> rosterStatus = new LinkedHashMap<>();
    private final Map<UUID, PlayerModelPreviewWidget> rosterPreviews = new LinkedHashMap<>();
    private UUID expandedPlayer;
    private UUID rosterReveal;
    private float rosterRevealOffset;
    private boolean rosterLayoutReady;
    private boolean serverSelected;
    private final Map<UUID, Container> playerTabs = new LinkedHashMap<>();
    private Identifier serverIcon = Identifier.icon("server.png");
    private static final int DETAIL_FACES = 64;
    private final Map<UUID, PlayerHead> faces = new LinkedHashMap<>(DETAIL_FACES, 0.75f, true);
    private Map<UUID, UnifiedPlayer> playersById = Map.of();
    private final Map<String, Setting> facets = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> facetRows = new LinkedHashMap<>();
    private final Map<String, PopupWidget.PopupRow> facetEntries = new LinkedHashMap<>();
    private final MountableButtonWidget dataNotice = line("Loading Player Data", "", "info.png");
    private final MountableButtonWidget extensionNotice = line("Loading Player Extensions", "Waiting For Player Data", "manager.png");
    private List<UnifiedPlayer> players = List.of();
    private SidePanel roster;
    private IconButton serverOverview;
    private IconButton title;
    private IconButton connectionStatus;
    private IconButton refreshButton;
    private long historySizeAt;
    private IPlayerHistoryProvider historySizeOwner;
    private long connectionHintAt;
    private int connectionHintFlags;
    private int connectionHintVersion;
    private String connectionHintState = "";
    private String connectionHintReason = "";
    private TextInputWidget rosterSearch;
    private Container overview;
    private Container inventory;
    private Container enderChest;
    private Container analytics;
    private Container extensions;
    private Container recordings;
    private Container retrace;
    private PlayerHistoryPanel historyPanel;
    private Container selectedTab;
    private TabsManager.Tab recordingsTab;
    private PlayerRecordingPanel recordingPanel;
    private PlayerOverviewSection profile;
    private PlayerDashboard dashboard;
    private PlayerInventorySections inventorySections;
    private ViewSwitcherWidget inventoryView;
    private int pendingInventoryIndex = -1;
    private String pendingRoute;
    private SearchMode analyticsSearch;
    private SearchMode inventorySearch;
    private PlayerManagementService owner;
    private PlayerManagementService.Subscription subscription;
    private UUID boundPlayer;
    private PlayerManagementSnapshot snapshot;
    private PlayerManagementSnapshot pending;
    private PlayerData displayedInventory;
    private String inventoryOwner;
    private String enderOwner;
    private PlayerSectionState<?> inventoryState;
    private PlayerSectionState<?> enderState;
    private AutoCloseable watch;
    private long generation;
    private long refreshAt;
    private long analyticsAt;
    private Object presentationScope;
    private TaskScheduler.ScheduledTask presentationTask;
    private boolean connected;
    private boolean disposed;
    private boolean suspended;
    private boolean uiActive;
    private boolean presentationListening;
    private final Runnable presentationListener = this::syncPresentation;
    private ServerPackContent.Lease renderScopeLease;
    private ScreenWindowWidget window;
    private final BiConsumer<ScreenWindowWidget, Boolean> windowVisibility = (source, minimized) -> {
        if (!disposed && source == window) syncPresentation();
    };
    private String rosterQuery = "";
    private String inventoryQuery = "";
    private int inventoryIndex;

    public PlayerManagementScreen(UnifiedPlayer player, PlayerManagerController controller, Object parent) {
        this.player = Objects.requireNonNull(player);
        expandedPlayer = player.getUuid();
        rosterReveal = expandedPlayer;
        this.controller = Objects.requireNonNull(controller);
        this.parent = parent;
        appId = "player-management-" + controller.getReSyncServerId();
        enableNavigation();
    }

    @FunctionalInterface
    public interface WorldMapComposition {
        WorldMapSource source(Object server, String worldName, ReSyncWorldMapDataProvider live);
    }

    boolean accepts(PlayerManagerController controller) {
        return !disposed && this.controller == controller;
    }

    boolean matches(PlayerManagerController controller, UUID player, boolean summary) {
        return accepts(controller) && (summary ? serverSelected : this.player.getUuid().equals(player));
    }

    void revealPlayer() {
        if (serverSelected) selectPlayer(player.getUuid());
    }

    @Override public String getDesktopAppId() { return appId; }
    @Override public String getDesktopAppTitle() { return "Player Management"; }
    @Override public String getDesktopAppIconPath() { return "steve.png"; }
    @Override public DesktopWindowBehavior getDesktopWindowBehavior() { return DesktopWindowBehavior.DEFAULT_REPLACE; }

    @Override public void init() {
        super.init();
        disposed = false;
        suspended = false;
        rosterLayoutReady = false;
        Object routeTarget = controller.getInstance();
        if (routeTarget != null && screenRoute() == null) screenRoute(new ScreenRoute(routeTarget, "player", player.getUuid().toString()));
        if (renderScopeLease == null && RemotelyClient.INSTANCE != null && RemotelyClient.INSTANCE.getHost() != null) {
            ServerScreenHost host = RemotelyClient.INSTANCE.getHost().serverScreenHost(RemotelyClient.INSTANCE);
            renderScopeLease = ServerPackContent.acquire(host, controller.getInstance(), controller.getReSyncServerId());
            setMinecraftRenderScope(renderScopeLease.scope());
        }
        statusBar().visible(false).build();
        analyticsSearch = search("Search Sessions, Events And Statistics", value -> { if (dashboard != null) dashboard.search(value); });
        inventorySearch = search("Search Inventory", value -> { inventoryQuery = value == null ? "" : value; displayedInventory = null; renderInventory(); });
        title = new IconButton.Builder().label(PlayerDetails.name(player)).imagePath("steve.png").size(120, 18).autoWidthOnTextChange(true).onClick(this::copyUuid).build();
        connectionStatus = new IconButton.Builder().label("Disconnected").imagePath("ReSync.png").size(104, 18).autoWidthOnTextChange(true).enableHoverColors(false).animateElevation(false).build();
        connectionStatus.setRestartHintOnChange(false);
        historySizeAt = 0;
        historySizeOwner = null;
        connectionHintState = "";
        connectionHintAt = 0L;
        refreshButton = new IconButton.Builder().imagePath("reload.png").size(18, 18).hint("Refresh Players").onClick(this::refresh).build();
        header().size(28).addLeft(title).addLeft(connectionStatus).addRight("close.png", this::close, "Close").addRight(refreshButton).build();
        roster = createSidePanel("player-roster").collapsible("Players").left().y(54).width(208).minWidth(208).maxWidth(280).maxWidthRatio(45).padding(3).gap(0).scrolling(true).show();
        roster.container().enableSelecting(false);
        rosterSearch = new TextInputWidget.Builder().placeholder("Find Players").search(true).size(150, 18).build();
        rosterSearch.onChange = () -> { rosterReveal = null; rosterQuery = rosterSearch.getText().toLowerCase(Locale.ROOT); renderRoster(); roster.container().resetScroll(); };
        loadServerIcon();
        serverOverview = new IconButton.Builder().label("Server Overview").identifier(serverIcon).size(148, 18).onClick(this::selectServer).build();
        serverOverview.selectable = true;
        overview = content("player_overview", null);
        inventory = content("player_inventory", inventorySearch);
        enderChest = content("player_ender_chest", inventorySearch);
        analytics = content("player_analytics", analyticsSearch);
        extensions = content("player_extensions", null);
        recordings = content("player_recordings", null);
        if (historyPanel != null) historyPanel.close();
        retrace = content("player_retrace", null);
        historyPanel = new PlayerHistoryPanel(this, retrace);
        if (recordingPanel != null) recordingPanel.close();
        recordingPanel = new PlayerRecordingPanel(this, recordings, controller, this::playerFace);
        dashboard = new PlayerDashboard(this, analytics);
        addDrawableChild(dashboard.rangeControl());
        tabs().builder().position(5, 31).size(Math.max(100, width - 10), 18).allowAdd(false).allowClose(false).allowRename(false).allowReorder(false).onTabSelected(this::selectTab).build();
        tabs().addTab("Overview", overview, "info.png");
        tabs().addTab("Inventory", inventory, "armor.png");
        tabs().addTab("Analytics", analytics, "graph.png");
        tabs().addTab("Extensions", extensions, "manager.png");
        tabs().addTab("Retrace", retrace, "history.png");
        recordingsTab = tabs().addTab("Recordings", recordings, "video.png");
        recordingsTab.setVisible(false);
        inventoryView = new ViewSwitcherWidget(this, inventory);
        inventoryView.register("armor.png", "Inventory", () -> null);
        inventoryView.register("folder.png", "Ender Chest", () -> null);
        inventoryView.setOnChange(index -> {
            if (index != inventoryIndex && interacting()) {
                pendingInventoryIndex = index;
                inventoryView.setActiveIndex(inventoryIndex);
                return;
            }
            inventoryIndex = index;
            if (inventory != null) routeState(inventory);
            if (inventoryTab()) activateInventory();
        });
        inventoryView.build();
        setupPlayer();
        activateTab(overview);
        bindWindow();
        syncPresentation();
        updatePositions();
        if (pendingRoute != null) {
            String route = pendingRoute;
            pendingRoute = null;
            navigateRoute(route);
        }
    }

    @Override public boolean navigateRoute(String state) {
        String[] parts = state.split(":", -1);
        if (parts.length > 3) return false;
        UUID id;
        try { id = parts[0].equals("server") ? null : UUID.fromString(parts[0]); }
        catch (IllegalArgumentException invalid) { return false; }
        String tab = parts.length > 1 ? parts[1] : "overview";
        if (!List.of("overview", "inventory", "analytics", "extensions", "recordings", "retrace").contains(tab)) return false;
        if (parts.length > 2 && !List.of("0", "1").contains(parts[2])) return false;
        if (overview == null || inventoryView == null) { pendingRoute = state; return true; }
        if (id == null) { selectServer("recordings".equals(tab) ? recordings : "retrace".equals(tab) ? retrace : analytics); return true; }
        boolean resumeWatch = serverSelected && player.getUuid().equals(id);
        rosterReveal = id;
        rosterRevealOffset = roster.container().getScrollOffset();
        expandedPlayer = id;
        if (!player.getUuid().equals(id)) {
            UnifiedPlayer selected = playersById.get(id);
            if (selected == null) selected = controller.getOnlinePlayers().stream().filter(value -> value.getUuid().equals(id)).findFirst().orElseGet(() -> new UnifiedPlayer(id, ""));
            adoptPlayer(selected);
        }
        serverSelected = false;
        if (resumeWatch) bind();
        expandedPlayer = id;
        renderRoster();
        if (parts.length > 2) inventoryView.setActiveIndex(Integer.parseInt(parts[2]));
        activateTab(switch (tab) { case "inventory" -> inventory; case "analytics" -> analytics; case "extensions" -> extensions; case "recordings" -> recordings; case "retrace" -> retrace; default -> overview; });
        return true;
    }

    private void routeState(Container container) {
        ScreenRoute route = screenRoute();
        if (route == null) return;
        String tab = container == inventory ? "inventory" : container == analytics ? "analytics" : container == extensions ? "extensions"
            : container == recordings ? "recordings" : container == retrace ? "retrace" : "overview";
        String state = (serverSelected ? "server" : player.getUuid().toString()) + ":" + tab + (container == inventory ? ":" + inventoryIndex : "");
        if (!state.equals(route.state())) screenRoute(route.state(state));
    }

    private Container content(String id, SearchMode mode) {
        Container container = createContainer(id, 184, 54, Math.max(100, width - 189), Math.max(80, height - 59));
        container.layout(new ManagedLayout()).padding(4).columns(1).verticalSpacing(4).scrolling(true).enableSelecting(false);
        container.setSearchMode(mode);
        return container;
    }

    private void setupPlayer() {
        if (profile == null) profile = new PlayerOverviewSection(this, overview);
        else if (overviewActive()) profile.retarget(player);
        if (!overview.getWidgets().contains(dataNotice)) overview.addWidget(dataNotice);
        if (inventorySections == null) inventorySections = new PlayerInventorySections(player, controller, this::canEditInventory, () -> { }, delay -> refreshAt = System.currentTimeMillis() + Math.max(1, delay), description -> line("Inventory", description, "armor.png"));
        else inventorySections.retarget(player);
        if (!extensions.getWidgets().contains(extensionNotice)) extensions.addWidget(extensionNotice);
        displayedInventory = null;
        if (!player.getUuid().equals(boundPlayer)) {
            snapshot = null;
            pending = null;
        }
        if (overviewActive()) updateDataNotice(snapshot);
        updateTitle();
        bind();
    }

    private void bind() {
        if (!uiActive) return;
        PlayerManagementService nextOwner = controller.getPlayerManagementService();
        boolean nextConnected = controller.isReSyncPlayerManagementAvailable();
        if (subscription != null && owner == nextOwner && player.getUuid().equals(boundPlayer)) {
            if (connected != nextConnected || serverSelected) closeWatch();
            if (connected != nextConnected && inventorySections != null) {
                inventorySections.cancelInteractions();
            }
            connected = nextConnected;
            if (connected && !serverSelected && watch == null) watch = controller.watchPlayer(player.getUuid());
            boolean warmed = !serverSelected && controller.claimProfilePrewarm(player, owner);
            if (inventorySections != null) inventorySections.updateFeedback();
            if (!serverSelected && !warmed) owner.refresh(player, true);
            return;
        }
        long ticket = ++generation;
        rosterPreviews.values().forEach(preview -> preview.setVisualsActive(false, false));
        if (subscription != null) subscription.close();
        closeWatch();
        if (owner != nextOwner || !player.getUuid().equals(boundPlayer)) {
            snapshot = null;
            if (dashboard != null) dashboard.playerData(null);
            pending = null;
            displayedInventory = null;
            refreshAt = 0;
        }
        if (inventorySections != null) {
            if (owner != nextOwner) {
                inventorySections.suspend();
                inventorySections.retarget(player);
            } else if (connected != nextConnected) inventorySections.cancelInteractions();
        }
        owner = nextOwner;
        boundPlayer = player.getUuid();
        subscription = owner.subscribe(player, value -> {
            if (!disposed && uiActive && generation == ticket && owner == nextOwner && owner == controller.getPlayerManagementService() && value != null) {
                snapshot = value;
                dashboard.playerData(value);
                PlayerModelPreviewWidget preview = rosterPreviews.get(player.getUuid());
                if (preview != null && !serverSelected && player.getUuid().equals(expandedPlayer)) preview.update(value);
                if (overviewActive()) renderOverview();
                else if (profile != null) profile.updateMap(value);
                if (inventoryTab()) {
                    pending = value;
                    renderInventory();
                }
                if (extensionsTab()) renderExtensions();
            }
        });
        connected = nextConnected;
        if (connected && !serverSelected) watch = controller.watchPlayer(player.getUuid());
        if (!serverSelected) controller.claimProfilePrewarm(player, owner);
        if (dashboard != null && analyticsTab()) dashboard.refresh(false);
    }

    private final Object rosterDeliveryLock = new Object();
    private PlayerManagerController.PlayerListSnapshot pendingRoster;
    private PlayerManagementService pendingRosterOwner;
    private boolean rosterDeliveryQueued;

    private void acceptRoster(PlayerManagerController.PlayerListSnapshot value) {
        synchronized (rosterDeliveryLock) {
            if (disposed || !uiActive) return;
            pendingRoster = value;
            pendingRosterOwner = controller.getPlayerManagementService();
            if (rosterDeliveryQueued) return;
            rosterDeliveryQueued = true;
        }
        ScreenManager.getInstance().executeQuiet(() -> {
            PlayerManagerController.PlayerListSnapshot latest;
            PlayerManagementService source;
            synchronized (rosterDeliveryLock) {
                latest = pendingRoster;
                source = pendingRosterOwner;
                pendingRoster = null;
                pendingRosterOwner = null;
                rosterDeliveryQueued = false;
            }
            if (disposed || !uiActive || latest == null || source != controller.getPlayerManagementService()) return;
            players = latest.players();
            playersById = players.stream().collect(Collectors.toUnmodifiableMap(UnifiedPlayer::getUuid, valuePlayer -> valuePlayer));
            UnifiedPlayer current = playersById.getOrDefault(player.getUuid(), player);
            if (current != player) adoptPlayer(current);
            else renderRoster();
            if (analyticsTab()) dashboard.refresh(false);
        });
    }

    private void renderRoster() {
        if (roster == null || serverOverview == null) return;
        serverOverview.setMessage(recordingsActive() ? "All Recordings" : retraceActive() ? "Server Activity" : controller.getServerName());
        serverOverview.setGeneratedIcon(serverIcon);
        serverOverview.setSelected(serverSelected);
        List<AnimatedWidget> entries = new ArrayList<>(List.of(rosterSearch, serverOverview));
        for (UnifiedPlayer current : players) {
            PlayerHeadButton row = rosterRows.computeIfAbsent(current.getUuid(), id -> {
                IconButton status = new IconButton.Builder().label("Offline").transparent(true).enableHoverColors(false).centered(true)
                        .animateElevation(false).size(38, 14).onClick(() -> selectPlayer(id)).build();
                rosterStatus.put(id, status);
                PlayerHeadButton entry = new PlayerHeadButton(PlayerDetails.name(current), List.of(status), () -> selectPlayer(id));
                entry.headerPadding(2).mountedGap(2);
                entry.setHeight(18);
                entry.selectable = true;
                return entry;
            });
            row.setName(PlayerDetails.name(current));
            boolean expanded = current.getUuid().equals(expandedPlayer);
            if (expanded) {
                PlayerModelPreviewWidget preview = rosterPreviews.computeIfAbsent(current.getUuid(), id -> {
                    PlayerModelPreviewWidget content = new PlayerModelPreviewWidget(current, controller, this::syncMap);
                    row.bodyPadding(5).bodyGap(0).bodySurface(false);
                    row.setEmbeddedBody(List.of(content), true);
                    return content;
                });
                preview.setWidth(Math.max(1, roster.getConfiguredWidth() - 16));
                if (snapshot != null && snapshot.player().getUuid().equals(current.getUuid())) preview.update(snapshot);
            }
            boolean wasExpanded = row.isEmbeddedBodyVisible();
            if (wasExpanded != expanded) row.setEmbeddedBody(null, expanded);
            rosterStatus.get(current.getUuid()).setLabelParts(List.of(new IconButton.LabelPart(current.isOnline() ? "Online" : "Offline", true)));
            row.setAccent(!serverSelected && current.getUuid().equals(player.getUuid()) ? ThemeManager.getDefaultAccent() : null);
            row.setSelected(!serverSelected && current.getUuid().equals(player.getUuid()));
            row.setHead(current.getName(), current.getUuid());
            boolean visible = rosterQuery.isBlank() || (PlayerDetails.name(current) + " " + current.getUuid()).toLowerCase(Locale.ROOT).contains(rosterQuery);
            PlayerModelPreviewWidget preview = rosterPreviews.get(current.getUuid());
            if (preview != null && (wasExpanded && !expanded || row.isVisible() && !visible)) preview.suspendAppearance();
            row.setVisible(visible);
            if (preview != null) syncPreview(current.getUuid(), preview);
            entries.add(row);
        }
        Container rows = roster.container();
        if (!entries.equals(rows.widgetSnapshot())) rows.replaceWidgetsFromIndex(0, entries);
        revealRosterPlayer();
        Set<UUID> retained = players.stream().map(UnifiedPlayer::getUuid).collect(Collectors.toSet());
        rosterRows.keySet().retainAll(retained);
        faces.entrySet().removeIf(entry -> {
            if (retained.contains(entry.getKey()) || player.getUuid().equals(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        rosterStatus.keySet().retainAll(retained);
        rosterPreviews.entrySet().removeIf(entry -> {
            if (retained.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        updateTitle();
    }

    private void revealRosterPlayer() {
        if (!rosterLayoutReady || rosterReveal == null || roster == null) return;
        PlayerHeadButton row = rosterRows.get(rosterReveal);
        Container rows = roster.container();
        if (row == null || !row.isVisible() || rows.getContentHeight() <= 0 || !rows.widgetSnapshot().contains(row)) return;
        if (rows.getScrollOffset() == rosterRevealOffset) rows.scrollToWidget(row);
        rosterReveal = null;
    }

    private void selectServer() {
        selectServer(recordingsActive() ? recordings : retraceActive() ? retrace : analytics);
    }

    private void selectServer(Container target) {
        rosterReveal = null;
        serverSelected = true;
        expandedPlayer = null;
        closeWatch();
        dashboard.selectionChanged();
        renderRoster();
        activateTab(target);
    }

    void selectPlayer(UUID id) {
        if (!player.getUuid().equals(id) && WorldHistoryNavigation.focusPlayer(controller, id, recordingsActive() ? id + ":recordings" : retraceActive() ? id + ":retrace" : null)) return;
        rosterReveal = null;
        UnifiedPlayer selected = playersById.get(id);
        if (selected == null && !player.getUuid().equals(id)) return;
        boolean wasServer = serverSelected;
        serverSelected = false;
        expandedPlayer = id;
        if (player.getUuid().equals(id)) {
            if (wasServer) bind();
            dashboard.selectionChanged();
            dashboard.playerData(snapshot);
            renderRoster();
            Container target = wasServer && !recordingsActive() && !retraceActive() ? playerTabs.getOrDefault(id, overview) : tabs().getActiveTab().getContainer();
            activateTab(target);
            return;
        }
        adoptPlayer(selected);
    }

    void selectNearbyPlayer(MinecraftPlayerLocation location) {
        UUID id = location.uuid();
        if (WorldHistoryNavigation.focusPlayer(controller, id, id + ":overview")) return;
        UnifiedPlayer selected = playersById.get(id);
        if (selected == null) {
            selected = new UnifiedPlayer(id, location.name());
            selected.updateOnline(location.online(), "map", 1);
        }
        expandedPlayer = rosterReveal = id;
        rosterRevealOffset = roster.container().getScrollOffset();
        playerTabs.put(id, overview);
        adoptPlayer(selected);
    }

    private void adoptPlayer(UnifiedPlayer selected) {
        boolean changed = !player.getUuid().equals(selected.getUuid());
        boolean sourceChanged = player.presence() != selected.presence() || !Objects.equals(player.getName(), selected.getName());
        player = selected;
        if (changed) serverSelected = false;
        dashboard.selectionChanged();
        if (changed || sourceChanged) setupPlayer();
        else {
            if (profile != null && overviewActive()) profile.retarget(player);
            if (inventorySections != null) inventorySections.retarget(player);
            updateTitle();
        }
        renderRoster();
        if (changed) activateTab(recordingsActive() ? recordings : retraceActive() ? retrace : playerTabs.getOrDefault(player.getUuid(), analyticsTab() ? analytics : overview));
    }

    private void activateTab(Container target) {
        if (target == recordings && recordingsTab != null && !recordingsTab.isVisible()) {
            recordingsTab.setVisible(true);
            tabs().updateLayout();
        }
        TabsManager.Tab active = tabs().getActiveTab();
        if (active != null && active.getContainer() == target) selectTab(active);
        else tabs().setActiveTab(target);
    }

    private void selectTab(TabsManager.Tab tab) {
        if (tab == null) return;
        if (tab == recordingsTab && !tab.isVisible()) {
            activateTab(selectedTab == extensions ? overview : extensions);
            return;
        }
        selectedTab = tab.getContainer();
        refreshButton.setHint(recordingsActive() ? "Refresh Recordings" : retraceActive() ? "Refresh History" : "Refresh Players");
        serverOverview.setMessage(recordingsActive() ? "All Recordings" : retraceActive() ? "Server Activity" : controller.getServerName());
        if (serverSelected && tab.getContainer() != analytics && tab.getContainer() != recordings && tab.getContainer() != retrace) {
            serverSelected = false;
            expandedPlayer = player.getUuid();
            dashboard.selectionChanged();
            dashboard.playerData(snapshot);
            bind();
            renderRoster();
        }
        if (!serverSelected) playerTabs.put(player.getUuid(), tab.getContainer());
        routeState(tab.getContainer());
        if (tab.getContainer() == inventory) activateInventory();
        else setActiveContainer(tab.getContainer());
        if (inventoryView != null) inventoryView.getWidget().setVisible(inventoryTab());
        dashboard.rangeControl().setVisible(analyticsTab());
        dashboard.active(uiActive && analyticsTab());
        syncMap();
        if (profile != null && overviewActive()) {
            profile.retarget(player);
            renderOverview();
        }
        if (extensionsTab()) renderExtensions();
        updateActivity();
        if (uiActive && analyticsTab()) {
            restoreSearchText(dashboard.searchText());
            dashboard.refresh(false);
            analyticsAt = System.currentTimeMillis() + 2000;
        } else if (inventoryTab()) restoreSearchText(inventoryQuery);
        updatePositions();
    }

    private void restoreSearchText(String value) {
        if (header().searchBox instanceof TextInputWidget input && !Objects.equals(input.getText(), value)) input.setText(value);
    }

    private boolean inventoryTab() { return tabs().getActiveTab() != null && tabs().getActiveTab().getContainer() == inventory; }
    private boolean analyticsTab() { return tabs().getActiveTab() != null && tabs().getActiveTab().getContainer() == analytics; }
    private boolean extensionsTab() { return tabs().getActiveTab() != null && tabs().getActiveTab().getContainer() == extensions; }
    private boolean retraceActive() { return retrace != null && selectedTab == retrace; }
    private boolean recordingsActive() { return recordingsTab != null && tabs().getActiveTab() == recordingsTab; }
    private void activateInventory() { setActiveContainer(inventoryIndex == 0 ? inventory : enderChest); renderInventory(); }

    private void renderOverview() {
        profile.update(snapshot);
        updateDataNotice(snapshot);
    }

    private boolean canEditInventory() {
        PlayerSection section = inventoryIndex == 0 ? PlayerSection.INVENTORY : PlayerSection.ENDER_CHEST;
        return snapshot != null && snapshot.section(section).writable() && controller.canEditPlayerInventory(player);
    }

    private boolean interacting() {
        return List.of(inventory, enderChest).stream().flatMap(container -> container.getWidgets().stream()).anyMatch(widget -> widget instanceof InventoryWidget view && view.isInteractionActive());
    }

    boolean previewNeedsSurface() {
        PlayerModelPreviewWidget preview = rosterPreviews.get(player.getUuid());
        return uiActive && !serverSelected && connected && player.isOnline() && preview != null
                && preview.needsSurface() && (preview.hasScreenOverlay() || previewActive());
    }

    private boolean previewActive() {
        PlayerHeadButton row = rosterRows.get(player.getUuid());
        return uiActive && !disposed && !serverSelected && connected && roster != null && roster.isVisible()
                && row != null && row.isVisible() && row.inViewport()
                && player.getUuid().equals(expandedPlayer) && (window == null || !window.isMinimized());
    }

    private void syncPreview(UUID id, PlayerModelPreviewWidget preview) {
        boolean selected = uiActive && !serverSelected && id.equals(expandedPlayer);
        boolean active = selected && connected && (preview.hasScreenOverlay() || previewActive());
        preview.setSurface(active && profile != null ? profile.surface(id) : null);
        preview.setVisualsActive(active, selected);
    }

    private void updateActivity() {
        if (historyPanel != null) historyPanel.update(serverSelected ? null : player.getUuid(), uiActive && retraceActive());
        if (recordingPanel == null || recordingsTab == null) return;
        boolean available = recordingPanel.available(uiActive) || recordingsActive();
        if (recordingsTab.isVisible() != available) {
            recordingsTab.setVisible(available);
            tabs().updateLayout();
        }
        recordingPanel.update(serverSelected ? null : player.getUuid(), !serverSelected && player.isOnline(), uiActive && recordingsActive());
    }

    private void syncMap() {
        if (profile != null) profile.active(uiActive && overviewActive() && !hasOpaqueOverlay());
    }

    private void renderInventory() {
        if (inventorySections == null) return;
        if (snapshot == null && owner != null) snapshot = owner.getSnapshot(player);
        if (snapshot == null) return;
        String nextInventoryOwner = snapshot.inventoryStreamId(PlayerSection.INVENTORY);
        String nextEnderOwner = snapshot.inventoryStreamId(PlayerSection.ENDER_CHEST);
        boolean ownerChanged = !Objects.equals(inventoryOwner, nextInventoryOwner) || !Objects.equals(enderOwner, nextEnderOwner);
        if (interacting() && !ownerChanged) return;
        if (owner != null) {
            snapshot = owner.getSnapshot(player);
            nextInventoryOwner = snapshot.inventoryStreamId(PlayerSection.INVENTORY);
            nextEnderOwner = snapshot.inventoryStreamId(PlayerSection.ENDER_CHEST);
            ownerChanged = !Objects.equals(inventoryOwner, nextInventoryOwner) || !Objects.equals(enderOwner, nextEnderOwner);
            if (interacting() && !ownerChanged) return;
        }
        if (ownerChanged) displayedInventory = null;
        PlayerData data = snapshot.playerData();
        PlayerSectionState<?> nextInventory = snapshot.section(PlayerSection.INVENTORY);
        PlayerSectionState<?> nextEnder = snapshot.section(PlayerSection.ENDER_CHEST);
        if (!ownerChanged && displayedInventory == data
                && sameState(inventoryState, nextInventory) && sameState(enderState, nextEnder)) { pending = null; return; }
        inventorySections.render(inventory, data, nextInventory.revision(), nextInventoryOwner, InventoryWidget.Mode.INVENTORY, inventoryQuery, inventoryFeedback(nextInventory));
        inventorySections.render(enderChest, data, nextEnder.revision(), nextEnderOwner, InventoryWidget.Mode.ENDER_CHEST, inventoryQuery, inventoryFeedback(nextEnder));
        displayedInventory = data;
        inventoryOwner = nextInventoryOwner;
        enderOwner = nextEnderOwner;
        inventoryState = nextInventory;
        enderState = nextEnder;
        pending = null;
    }

    private void updateDataNotice(PlayerManagementSnapshot value) {
        PlayerSectionState<?> state = value == null ? null : value.section(PlayerSection.OVERVIEW);
        String message = state == null ? "" : state.message();
        boolean loading = state == null || state.status() == PlayerSectionState.Status.LOADING;
        boolean visible = loading || message != null && !message.isBlank();
        dataNotice.setName(loading ? "Loading Player Data" : value.playerData() == null ? "Player Data Unavailable" : "Partial Player Data");
        dataNotice.setDescription(message == null ? "" : message.replace("\n", " · "));
        dataNotice.setVisible(visible);
        overview.updateWidgetPositions();
    }

    private static boolean sameState(PlayerSectionState<?> first, PlayerSectionState<?> second) {
        return first != null && second != null && first.status() == second.status() && first.writable() == second.writable()
                && first.revision() == second.revision() && Objects.equals(first.source(), second.source()) && Objects.equals(first.message(), second.message());
    }

    private String inventoryFeedback(PlayerSectionState<?> state) {
        if (state.status() == PlayerSectionState.Status.LOADING && state.value() == null) return "Loading Player Data";
        if (state.status() != PlayerSectionState.Status.UNSUPPORTED && state.status() != PlayerSectionState.Status.FAILED) return null;
        return state.message() == null || state.message().isBlank() ? "Saved Data Or ReSync Is Needed" : state.message();
    }

    private void renderExtensions() {
        facets.values().forEach(section -> section.setVisible(false));
        extensionNotice.setName("No Player Extensions");
        extensionNotice.setDescription(connected ? "No Extensions Were Shared" : "Player Extensions Need ReSync");
        extensionNotice.setVisible(snapshot == null || snapshot.extensionFacets().isEmpty());
        if (snapshot == null) { extensions.updateWidgetPositions(); return; }
        for (PlayerFacetState facet : snapshot.extensionFacets().values()) {
            Setting section = facets.computeIfAbsent(facet.getFacetId(), id -> {
                Setting widget = new Setting.Builder(facet.getMetadata() != null && facet.getMetadata().getTitle() != null ? facet.getMetadata().getTitle() : PlayerDetails.label(id)).build();
                extensions.addWidget(widget);
                return widget;
            });
            section.setTitle(facet.getMetadata() != null && facet.getMetadata().getTitle() != null ? facet.getMetadata().getTitle() : PlayerDetails.label(facet.getFacetId()));
            section.setVisible(true);
            List<PopupWidget.PopupRow> rows = new ArrayList<>();
            flatten(facet.getFacetId(), "", facet.getData(), rows, 0);
            section.setRows(rows);
        }
        extensions.updateWidgetPositions();
    }

    private void flatten(String facet, String path, Map<?, ?> values, List<PopupWidget.PopupRow> rows, int depth) {
        for (var entry : values.entrySet()) {
            String name = path.isBlank() ? String.valueOf(entry.getKey()) : path + " / " + entry.getKey();
            if (entry.getValue() instanceof Map<?, ?> nested && depth < 4) { flatten(facet, name, nested, rows, depth + 1); continue; }
            MountableButtonWidget widget = facetRows.computeIfAbsent(facet + ":" + name, key -> line(PlayerDetails.label(name), "", "info.png"));
            widget.setDescription(String.valueOf(entry.getValue()));
            widget.setHint(name + "\n" + entry.getValue());
            rows.add(facetEntries.computeIfAbsent(facet + ":" + name, key -> new PopupWidget.PopupRow.Builder("", widget).id(name).minHeight(30).build()));
        }
    }

    @Override public void tick() {
        super.tick();
        if (disposed) return;
        bindWindow();
        syncPresentation();
        if (!uiActive || owner == null) return;
        if (!inventoryTab()) {
            refreshInventoryWhenDue();
            return;
        }
        boolean editing = interacting();
        if (editing && inventorySections != null) inventorySections.updateFeedback();
        if (pendingInventoryIndex >= 0 && !editing) {
            int index = pendingInventoryIndex;
            pendingInventoryIndex = -1;
            inventoryView.setActiveIndex(index);
        }
        if (pending != null && !editing) renderInventory();
        if (!editing) refreshInventoryWhenDue();
    }

    private void schedulePresentation(Object scope) {
        presentationTask = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().executeQuiet(() -> {
            if (presentationScope != scope || !uiActive) return;
            try { updatePresentation(); }
            finally { if (presentationScope == scope && uiActive) schedulePresentation(scope); }
        }), Duration.ofMillis(250));
    }

    private void updatePresentation() {
        if (owner == null) return;
        if (owner != controller.getPlayerManagementService() || connected != controller.isReSyncPlayerManagementAvailable()) bind();
        syncMap();
        rosterPreviews.forEach(this::syncPreview);
        refreshInventoryWhenDue();
        boolean analyticsVisible = analyticsTab();
        dashboard.active(analyticsVisible);
        if (analyticsVisible && System.currentTimeMillis() >= analyticsAt) { analyticsAt = System.currentTimeMillis() + 2000; dashboard.refresh(false); }
        updateHistorySize();
        if (!serverSelected && !Objects.equals(title.getIconId(), playerFace(player.getUuid()))) updateTitle();
        if (inventorySections != null) inventorySections.updateFeedback();
        if (profile != null && overviewActive()) profile.tick();
        updateConnectionStatus();
        updateActivity();
    }

    private void refreshInventoryWhenDue() {
        if (refreshAt <= 0 || refreshAt > System.currentTimeMillis() || interacting()) return;
        refreshAt = 0;
        owner.refresh(player, true);
    }

    private boolean overviewActive() {
        return !serverSelected && tabs().getActiveTab() != null && tabs().getActiveTab().getContainer() == overview;
    }

    private void updateHistorySize() {
        if (title == null) return;
        IPlayerHistoryProvider source = controller.getHistoryProvider();
        long now = System.currentTimeMillis();
        if (source == historySizeOwner && now < historySizeAt) return;
        historySizeOwner = source;
        historySizeAt = now + 30000;
        if (source == null) { updateTitleHint("History Unavailable"); return; }
        AsyncTools.withTimeout(AsyncTools.supply(TaskSchedulers.current(), source::storage).thenCompose(value -> value), TaskSchedulers.current(), Duration.ofSeconds(3))
                .whenComplete((storage, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (disposed || !uiActive || source != controller.getHistoryProvider() || historySizeOwner != source) return;
            if (failure != null || storage == null || storage.bytes() < 0) {
                updateTitleHint("Presence History Size Is Unavailable");
                return;
            }
            updateTitleHint("Presence History · " + (storage.complete() ? "" : "≥ ") + String.format(Locale.ROOT, "%.2f MB", storage.bytes() / 1_000_000d));
        }));
    }

    private void updateTitleHint(String hint) {
        if (hint.equals(title.getHint())) return;
        title.setHint(hint);
        if (title.isHovered()) FrameSchedule.request();
    }

    private void bindWindow() {
        DesktopWindowsOverlay overlay = ScreenManager.getInstance().getDesktopWindowsOverlay();
        ScreenWindowWidget next = overlay == null ? null : overlay.getWindowForScreen(this);
        if (next == window) return;
        if (window != null) window.removeOnMinimizedChanged(windowVisibility);
        window = next;
        if (window != null) window.addOnMinimizedChanged(windowVisibility);
    }

    private void syncPresentation() {
        boolean interested = !disposed && !suspended && (window == null || !window.isMinimized());
        if (interested != presentationListening) {
            presentationListening = interested;
            if (interested) ScreenManager.getInstance().addPresentationListener(presentationListener);
            else ScreenManager.getInstance().removePresentationListener(presentationListener);
        }
        boolean active = interested && ScreenManager.getInstance().presentationActive();
        if (active == uiActive) return;
        uiActive = active;
        if (active) {
            controller.addPlayerListener(rosterListener);
            bind();
            updateActivity();
            syncMap();
            if (dashboard != null) {
                boolean analyticsVisible = analyticsTab();
                dashboard.active(analyticsVisible);
                if (analyticsVisible) {
                    dashboard.refresh(false);
                    analyticsAt = System.currentTimeMillis() + 2000;
                }
            }
            rosterPreviews.forEach(this::syncPreview);
            Object scope = new Object();
            presentationScope = scope;
            schedulePresentation(scope);
        } else {
            updateActivity();
            presentationScope = null;
            if (presentationTask != null) presentationTask.cancel();
            presentationTask = null;
            generation++;
            controller.removePlayerListener(rosterListener);
            if (subscription != null) subscription.close();
            subscription = null;
            closeWatch();
            synchronized (rosterDeliveryLock) {
                pendingRoster = null;
                pendingRosterOwner = null;
            }
            if (profile != null) profile.suspend();
            if (dashboard != null) dashboard.active(false);
            rosterRows.values().forEach(PlayerHeadButton::onViewportExit);
            faces.values().forEach(PlayerHead::release);
            rosterPreviews.values().forEach(preview -> {
                preview.setSurface(null);
                preview.setVisualsActive(false, false);
                preview.suspendAppearance();
            });
        }
    }

    @Override public void onSuspended() {
        suspended = true;
        syncPresentation();
        super.onSuspended();
    }

    @Override public void onResumed() {
        super.onResumed();
        suspended = false;
        bindWindow();
        syncPresentation();
    }

    private void updateConnectionStatus() {
        if (connectionStatus == null) return;
        PlayerStreamStatus stream = controller.playerStreamStatus();
        boolean inventory = inventoryTab();
        boolean editable = inventory && canEditInventory();
        boolean running = controller.isServerRunning();
        String reason = inventory && !editable ? controller.inventoryEditReason(player) : "";
        String label = connected ? stream.receivedAt() > 0 ? "Connected" : "Connecting" : "Disconnected";
        if (!connected && snapshot != null) {
            PlayerSectionState<?> state = snapshot.section(PlayerSection.OVERVIEW);
            label = state.status() == PlayerSectionState.Status.LOADING ? "Loading Player Data" : snapshot.playerData() == null ? "Live Data Unavailable"
                    : state.source() != null && state.source().startsWith("rcon") ? "Live Player Data" : "Saved Player Data";
        }
        if (!label.equals(connectionStatus.getMessage())) connectionStatus.setMessage(label);
        long now = System.nanoTime();
        PlayerStreamStatus.Freshness freshness = stream.freshness();
        long age = freshness.sourceAge(now);
        long uncertainty = freshness.clockUncertainty(now);
        String state = !connected ? running && stream.receivedAt() > 0 ? "Reconnecting" : "Disconnected"
                : stream.receivedAt() <= 0 ? "Waiting" : freshness.pendingResync() > 0 ? "Syncing Player Data" : !freshness.clockKnown(now) ? "Timing Unknown"
                : age < 0 ? "Waiting" : age + uncertainty >= 12000L ? "Stale" : uncertainty > 1000 ? "Timing Uncertain" : "Live";
        int flags = (connected ? 1 : 0) | (inventory ? 2 : 0) | (editable ? 4 : 0) | (stream.visuals() ? 8 : 0)
                | (stream.containers() ? 16 : 0) | (stream.inventoryEditing() ? 32 : 0) | (stream.metrics().available() ? 64 : 0) | (stream.diagnostics() ? 128 : 0);
        long tick = System.nanoTime();
        if ((connectionStatus.isHovered() && tick >= connectionHintAt) || flags != connectionHintFlags || stream.batchVersion() != connectionHintVersion
                || !state.equals(connectionHintState) || !Objects.equals(reason, connectionHintReason)) {
            connectionHintAt = tick + 1_000_000_000L;
            connectionHintFlags = flags;
            connectionHintVersion = stream.batchVersion();
            connectionHintState = state;
            connectionHintReason = reason;
            String hint = connectionHint(stream, state, age, inventory, editable, reason);
            if (!hint.equals(connectionStatus.getHint())) {
                connectionStatus.setHint(hint);
                if (connectionStatus.isHovered()) FrameSchedule.request();
            }
        }
        connectionStatus.setAccent(ThemeManager.getAccent("Live".equals(state) ? "nice" : "calm"));
    }

    private String connectionHint(PlayerStreamStatus stream, String state, long age, boolean inventory, boolean editable, String reason) {
        StringBuilder hint = new StringBuilder("Connection: ").append(state);
        PlayerStreamStatus.Freshness freshness = stream.freshness();
        long uncertainty = freshness.clockUncertainty(System.nanoTime());
        hint.append("\nSource Sample: ").append(age < 0 ? "Unknown" : updateAge(age));
        hint.append("\nClock Uncertainty: ").append(uncertainty < 0 ? "Unknown" : uncertainty + "ms");
        if (!freshness.sequence().isEmpty()) {
            hint.append("\nBatch: ").append(freshness.sequence());
            hint.append("\nRound Trip: ").append(freshness.rttMillis()).append("ms · Clock Offset: ").append(freshness.offsetMillis()).append("ms");
            hint.append("\nQueued Frames: ").append(freshness.queuedFrames()).append(" · Queued Callbacks: ").append(freshness.queuedCallbacks());
            hint.append("\nRejected Batches: ").append(freshness.rejectedBatches()).append(" · Waiting For Baseline: ").append(freshness.pendingResync());
        }
        if (snapshot != null) {
            String message = snapshot.section(PlayerSection.OVERVIEW).message();
            if (message != null && !message.isBlank()) hint.append('\n').append(message);
        }
        if (!connected) hint.append("\nLive Data Needs RCON Or ReSync");
        if (inventory) hint.append('\n').append(editable ? "Live Inventory Editing" : "Read Only" + (reason == null || reason.isBlank() ? "" : " · " + reason));
        hint.append("\nLive Preview: ").append(stream.visuals() ? "Available" : "Unavailable");
        hint.append("\nContainer Preview: ").append(stream.containers() ? "Available" : "Unavailable");
        hint.append("\nInventory Editing: ").append(stream.inventoryEditing() ? "Available" : "Unavailable");
        if (stream.batchVersion() > 0) hint.append("\nStream Version: ").append(stream.batchVersion());
        PlayerStreamStatus.Metrics metrics = stream.metrics();
        if (metrics.available()) {
            hint.append("\nCapture: ").append(milliseconds(metrics.captureMs())).append(" Avg · ").append(milliseconds(metrics.capturePeakMs())).append(" Peak");
            hint.append("\nEncode: ").append(milliseconds(metrics.encodeMs())).append(" Avg · ").append(milliseconds(metrics.encodePeakMs())).append(" Peak");
            hint.append("\nTraffic: ").append(traffic(metrics.bytesPerSecond())).append(" · ").append(Math.max(0L, metrics.framesPerSecond())).append(" Frames/s");
            hint.append("\nSubscriptions: ").append(Math.max(0, metrics.subscriptions())).append(" · Pending Updates: ").append(Math.max(0, metrics.pendingUpdates()));
        } else hint.append("\nPerformance: ").append(!connected ? "Unavailable" : stream.diagnostics() ? "Waiting For Server Metrics"
                : stream.receivedAt() <= 0 ? "Waiting For Server Capabilities" : "Unavailable With This ReSync Version");
        return hint.toString();
    }

    private String updateAge(long millis) {
        long seconds = millis / 1000L;
        if (seconds == 0) return "Just Now";
        if (seconds < 60) return seconds + "s Ago";
        if (seconds < 3600) return seconds / 60 + "m " + seconds % 60 + "s Ago";
        return seconds / 3600 + "h " + seconds / 60 % 60 + "m Ago";
    }

    private String milliseconds(double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.2f ms", Math.max(0d, value)) : "Unavailable";
    }

    private String traffic(long bytes) {
        double value = Math.max(0L, bytes);
        if (value < 1024) return (long) value + " B/s";
        if (value < 1048576) return String.format(Locale.ROOT, "%.1f KiB/s", value / 1024);
        if (value < 1073741824) return String.format(Locale.ROOT, "%.1f MiB/s", value / 1048576);
        return String.format(Locale.ROOT, "%.1f GiB/s", value / 1073741824);
    }

    private void refresh() {
        if (retraceActive()) {
            historyPanel.refresh();
            return;
        }
        if (recordingsActive()) {
            recordingPanel.refresh();
            return;
        }
        historySizeAt = 0;
        controller.refreshPlayerSnapshots();
        if (owner != null && !serverSelected) owner.refresh(player, true);
        if (dashboard != null && analyticsTab()) dashboard.refresh(true);
    }

    @Override protected void onSidePanelWidthChanged() {
        super.onSidePanelWidthChanged();
        updatePositions();
    }

    @Override public void updatePositions() {
        super.updatePositions();
        if (roster == null || overview == null) return;
        roster.y(54).height(Math.max(60, height - 59));
        roster.updateContainerBounds();
        rosterLayoutReady = true;
        revealRosterPlayer();
        if (rosterSearch != null) rosterSearch.setWidth(Math.max(80, roster.getConfiguredWidth() - 6));
        int left = roster.layoutWidth(5);
        int width = Math.max(100, this.width - left - 5);
        int context = inventoryTab() ? 43 : analyticsTab() ? 88 : 0;
        tabs().layoutBounds(5, 31, Math.max(80, this.width - 10 - context), 18);
        for (Container container : List.of(overview, inventory, enderChest, analytics, extensions, retrace, recordings)) {
            container.setPosition(left, 54);
            container.setSize(width, Math.max(80, height - 59));
            container.updateWidgetPositions();
        }
        if (profile != null && overviewActive()) profile.resize();
        if (inventorySections != null && inventoryTab()) inventorySections.resize();
        if (inventoryView != null && inventoryView.getWidget() != null) {
            inventoryView.setPosition(this.width - 43, 31);
            if (inventoryView != null) inventoryView.getWidget().setVisible(inventoryTab());
        }
        if (dashboard != null) {
            dashboard.rangeControl().setPosition(this.width - 88, 31);
            dashboard.rangeControl().setVisible(analyticsTab());
            if (analyticsTab()) dashboard.resize();
        }
    }

    private void loadServerIcon() {
        RemotelyClient client = RemotelyClient.INSTANCE;
        ServerIconProvider icons = client == null || client.getHost() == null ? ServerIconProvider.logical() : client.getHost().serverScreenHost(client).iconProvider();
        Object target = controller.getInstance();
        Identifier quick = icons.getQuickIconId(target);
        if (quick != null) serverIcon = quick;
        icons.loadIconIdAsync(target, value -> ScreenManager.getInstance().execute(() -> {
            if (disposed || value == null) return;
            serverIcon = value;
            if (serverOverview != null) serverOverview.setGeneratedIcon(value);
            updateTitle();
        }));
    }

    Identifier serverIcon() { return serverIcon; }

    void showAnalytics() {
        serverSelected = false;
        dashboard.selectionChanged();
        dashboard.playerData(snapshot);
        renderRoster();
        activateTab(analytics);
    }
    List<UnifiedPlayer> players() { return players; }
    Identifier playerFace(UUID id) {
        if (id == null) return Identifier.icon("steve.png");
        UnifiedPlayer current = player.getUuid().equals(id) ? player : playersById.get(id);
        if (current == null) return Identifier.icon("steve.png");
        PlayerHead head = faces.computeIfAbsent(id, ignored -> new PlayerHead());
        head.update(current.getName(), id);
        if (faces.size() > DETAIL_FACES) {
            var entries = faces.entrySet().iterator();
            while (entries.hasNext()) {
                Map.Entry<UUID, PlayerHead> oldest = entries.next();
                if (player.getUuid().equals(oldest.getKey())) continue;
                oldest.getValue().close();
                entries.remove();
                break;
            }
        }
        return head.image();
    }
    boolean disposed() { return disposed; }
    boolean serverSelected() { return serverSelected; }

    private void updateTitle() {
        if (title == null) return;
        title.setMessage(serverSelected ? controller.getServerName() : PlayerDetails.name(player));
        title.setIcon(serverSelected ? serverIcon : playerFace(player.getUuid()));
        title.setHint("");
        title.setActive(!serverSelected);
    }

    void copyUuid() { if (!serverSelected) ScreenManager.getInstance().getClipboardHandler().setClipboard(player.getUuid().toString()); }
    void executePlayerAction(PlayerAction action) { PlayerActionMenu.custom(this, () -> player, controller, action); }

    void choose(IconButton anchor, List<String> labels, IntConsumer selected) {
        ItemSelectorWidget[] menu = new ItemSelectorWidget[1];
        ItemSelectorWidget.Builder builder = new ItemSelectorWidget.Builder(this).size(210, Math.min(260, labels.size() * 24 + 40)).onClose(() -> remove(menu[0]));
        for (int index = 0; index < labels.size(); index++) {
            int value = index;
            builder.addItem(labels.get(index), "settings.png", "", labels.get(index), () -> selected.accept(value));
        }
        menu[0] = builder.build();
        addDrawableChild(menu[0]);
        menu[0].show(anchor.getX(), anchor.getY() + anchor.getHeight() + 3);
    }

    private static SearchMode search(String hint, Consumer<String> changed) {
        SearchMode mode = new SearchMode(false);
        mode.setPlaceholder(hint);
        mode.setOnTextChange(changed);
        mode.setOnSearchEnter(changed);
        return mode;
    }

    static MountableButtonWidget line(String name, String description, String icon) {
        MountableButtonWidget row = new MountableButtonWidget.Builder(name).description(description).iconPath(icon).build();
        row.setHeight(30);
        return row;
    }

    private void closeWatch() { if (watch != null) { try { watch.close(); } catch (Exception ignored) { } watch = null; } }

    private void disposePlayer() {
        if (disposed) return;
        disposed = true;
        syncPresentation();
        setMinecraftRenderScope(null);
        if (renderScopeLease != null) renderScopeLease.close();
        renderScopeLease = null;
        if (window != null) window.removeOnMinimizedChanged(windowVisibility);
        window = null;
        generation++;
        controller.removePlayerListener(rosterListener);
        if (subscription != null) subscription.close();
        subscription = null;
        boundPlayer = null;
        closeWatch();
        if (profile != null) profile.close();
        profile = null;
        playerTabs.clear();
        if (historyPanel != null) historyPanel.close();
        if (recordingPanel != null) recordingPanel.close();
        facets.clear();
        facetRows.clear();
        facetEntries.clear();
        if (dashboard != null) dashboard.close();
        if (inventorySections != null) inventorySections.close();
        inventorySections = null;
        rosterPreviews.values().forEach(PlayerModelPreviewWidget::close);
        rosterPreviews.clear();
        rosterRows.clear();
        rosterStatus.clear();
        faces.values().forEach(PlayerHead::close);
        faces.clear();
        if (inventoryView != null) inventoryView.cleanup();
    }

    @Override public void removed() {
        disposePlayer();
        super.removed();
    }

    @Override protected PlayerModelPreviewWidget opaqueOverlay() {
        PlayerModelPreviewWidget preview = rosterPreviews.get(player.getUuid());
        return preview != null && preview.hasScreenOverlay() && preview.paintOwner() == this && preview.isVisible()
                && !preview.isPresentationSuppressed() ? preview : null;
    }

    @Override protected void advanceFrame(float delta) {
        super.advanceFrame(delta);
        PlayerModelPreviewWidget preview = opaqueOverlay();
        if (preview != null) preview.advance();
    }

    @Override public boolean capturesMiddleDrag(ReMouseEvent event) {
        PlayerModelPreviewWidget preview = rosterPreviews.get(player.getUuid());
        return preview != null && preview.capturesMiddleDrag(event) || super.capturesMiddleDrag(event);
    }

    @Override protected boolean captureKeyPressed(ReKeyEvent event) {
        PlayerModelPreviewWidget preview = rosterPreviews.get(player.getUuid());
        if (preview != null && preview.hasScreenOverlay()) return preview.keyPressed(event.retarget(preview));
        return super.captureKeyPressed(event);
    }

    @Override protected boolean captureTextInput(ReTextInputEvent event) {
        PlayerModelPreviewWidget preview = opaqueOverlay();
        if (preview != null && preview.textInput(event.retarget(preview))) return true;
        return super.captureTextInput(event);
    }

    @Override public boolean keyReleased(ReKeyEvent event) {
        PlayerModelPreviewWidget preview = opaqueOverlay();
        if (preview != null && preview.keyReleased(event.retarget(preview))) return true;
        return super.keyReleased(event);
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        if (event.key() == ReKey.ESCAPE && profile != null && profile.dismissContainer()) return true;
        if (super.keyPressed(event)) return true;
        if (event.key() != ReKey.ESCAPE) return false;
        close();
        return true;
    }

    @Override public void close() {
        if (ScreenManager.getInstance().goBack(this)) return;
        if (isDesktopWindow()) {
            DesktopWindowsOverlay overlay = ScreenManager.getInstance().getDesktopWindowsOverlay();
            if (overlay != null && overlay.requestCloseWindowForScreen(this)) return;
        }
        disposePlayer();
        if (RemotelyClient.INSTANCE != null && RemotelyClient.INSTANCE.getHost() != null) { RemotelyClient.INSTANCE.getHost().openParentScreen(this, parent); return; }
        if (parent instanceof Screen screen) { ScreenManager.getInstance().setScreen(screen); return; }
        super.close();
    }
}
