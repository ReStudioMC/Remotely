package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import redxax.oxy.remotely.ui.widgets.management.PlayerHeadButton;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.WorldViewport;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.rescreen.ScreenSelection;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TabSwitchWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.VirtualizedListWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Read;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class HistoryMap extends ServerMap {
    private static final int PANEL_GAP = 2;
    private static final int ROW_HEIGHT = 28;
    private static final Player ALL = new Player(null, "All Actors");
    private static final Player PLAYERS = new Player(null, "Players Only");
    private record Player(UUID id, String name) {}
    private record Period(String label, long duration) {}
    private static final List<Period> PERIODS = List.of(new Period("All Time", 0), new Period("Last Hour", 3_600_000),
        new Period("Last Day", 86_400_000), new Period("Last Week", 604_800_000));
    private final Object server;
    private String world;
    private final FlowManager manager;
    private MapContainerInspection containers;
    private PlayerManagementScreen.WorldMapComposition composition;
    private final ReSyncWorldMapDataProvider provider;
    private InvestigationSession session;
    private InvestigationSession.Read discovery, density, localLookup;
    private InvestigationSession.Evidence destination;
    private HistoryFeed results;
    private HistoryTimeline timeline;
    private RecordedMap recorded;
    private final MapAnnotations annotations = new MapAnnotations(this, this::mapPoint);
    private HistoryEdits edits;
    private SquareButtonWidget options;
    private IconButton applyAll;
    private TabSwitchWidget dashboard;
    private Change highlighted;
    private boolean heatEnabled = true, followPlayback = true;
    private long followedSequence = -1;
    private SquareButtonWidget heatToggle;
    private RowWidget filterActions, worldActions, causeRow;
    private IconButton resetFilters;
    private int section;

    private RowWidget scope;
    private TabSwitchWidget range;
    private boolean playersOnly, viewportScope;
    private long revision, viewportDue;
    private Map<UUID, String> knownNames;
    private Bounds lastViewport;
    private final LinkedHashMap<UUID, String> players = new LinkedHashMap<>();
    private IconButton toggle;
    private SidePanel panel;
    private Container rows;
    private RowWidget header, heightFilter;
    private TextInputWidget lowerY, upperY;
    private IconButton applyHeight;
    private Integer bottomY, topY, displayedY;
    private Change locating;
    private Async<WorldMapChunkSnapshot> locatedSurface;
    private boolean automaticSlice;
    private RowWidget filters;
    private IconButton filterButton;
    private DropDownWidget<Integer> causes;
    private Integer cause;
    private SquareButtonWidget back, refresh, tools, close;
    private IconButton playerButton, feed;
    private TextInputWidget search;
    private VirtualizedListWidget rosterList;
    private List<Player> rosterPlayers = List.of();
    private DropDownWidget<String> worlds;
    private DropDownWidget<Period> times;
    private TabSwitchWidget changeTypes;
    private MountableButtonWidget status;
    private ReSyncFlowClient flow;
    private AutoCloseable watch, rosterWatch;
    private BooleanSupplier admitted;
    private RetraceScreen inspector;
    private Dimension dimension;
    private HistoryHeat heat;
    private HistoryHeat heatInFlight;
    private HeatDisplay heatDisplay;
    private record HeatDisplay(HistoryHeat source, long[] counts) {
        long count(int x, int z) {
            int index = source.grid.index(x, z);
            return index < 0 ? 0 : counts[index];
        }
    }
    private Bounds selection;
    private UUID actor;
    private Period period = PERIODS.getFirst();
    private Integer action;
    private Filter match;
    private long epoch, refreshAt, heatDueAt, nextHeatAt, pendingUntil, roster = -1;
    private float rosterScroll;
    private float feedScroll;
    private double pressX, pressY;
    private boolean pressed, suspended, discovering, inspected;
    private float lastX, lastY, lastZoom;
    private int lastWidth, lastHeight, panelTop = -1, panelBottom = -1;

    HistoryMap(Screen parent, Object server, String world, FlowManager manager, String liveServer,
               PlayerManagementScreen.WorldMapComposition composition, Consumer<MinecraftPlayerLocation> selected, ReSyncWorldMapDataProvider provider) {
        super(parent, composition.source(server, world, provider), world, selected);
        this.server = server;
        this.world = world == null || world.isBlank() ? "world" : world;
        this.manager = manager;
        this.liveServer = liveServer;
        containers = new MapContainerInspection(this, manager, liveServer);
        this.composition = composition;
        this.provider = provider;
    }

    void connect(ServerScreenHost host, String serverId) {
        if (!provider.connect(serverId)) return;
        liveServer = serverId;
        containers = new MapContainerInspection(this, manager, serverId);
        bindPack(host, server, serverId);
        invalidateScene();
    }

    @Override public void init() {
        super.init();
        if (toggle == null) {
            toggle = new IconButton.Builder().imagePath("history.png").label("History").size(76, 18).autoWidthOnTextChange(true)
                .hint("World History").onClick(() -> {
                    if (!historyOpen()) showHistory(actor);
                    else hidePanel();
                }).build();
            addMapAction(toggle);
            addMapAction(annotations.button);

        }
    }

    void investigate(UUID player, InvestigationSession.Evidence event, Integer type) {
        destination = event;
        action = type;
        playersOnly = false;
        viewportScope = false;
        showHistory(player);
        if (historyOpen()) {
            syncTypes();
        }
    }

    private void openDestination() {
        var event = destination;
        destination = null;
        if (event == null) return;
        if (!event.source().sameWorld(dimension.cut()) || event.change().sequence() < dimension.earliest()
                || event.change().sequence() > dimension.cut().sequence()) {
            new Notification("This World History Has Changed", Notification.Type.WARN);
            return;
        }
        showEvidence(event);
    }

    void showEvidence(InvestigationSession.Evidence event) {
        var details = inspect();

        details.evidence(event.source(), event.change());
    }

    void showHistory(UUID player) {
        viewport().camera(null);
        pendingUntil = System.currentTimeMillis() + 10_000;
        actor = player;
        if (historyOpen()) {
            selection = null;
            edits.blur();
            exitInspector();
            closeRoster();
            updatePlayers();
            filterChanged();
            pendingUntil = 0;
        }
        invalidateScene();
    }

    @Override public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        ReSyncFlowClient current = liveServer.isBlank() ? null : manager.existingFlowClient(liveServer);
        if (flow != current) {
            release();
            flow = current;
            if (flow != null) watch = flow.watchServerSettings();
        }
        annotations.tick(flow, world);
        containers.update(flow);

        boolean available = supports(Action.DISCOVER);
        if (toggle.active != available) {
            toggle.active = available;
            toggle.setHint(available ? "World History" : "Connect To ReSync With World History Access");
        }
        long now = System.currentTimeMillis();
        if (historyOpen() && !admitted.getAsBoolean()) {
            hidePanel();
            clearPanelContent();
        }
        if (panel != null) {
            if (!available && panel.isAvailable()) panel.hide();
            else if (available && !panel.isAvailable()) panel.show().collapse(false);
            positionPanel();
        }
        if (pendingUntil != 0) {
            if (available) {
                pendingUntil = 0;
                openPanel();
            } else if (now >= pendingUntil) {
                pendingUntil = 0;
                new Notification("World History Unavailable", Notification.Type.ERROR);
            } else FrameSchedule.deadline(now + 100);
        }
        if (historyOpen()) {
            update(now);
            if (!panel.isSheet() && Math.abs(panel.getAnimatedWidth() - panel.getConfiguredWidth()) > .5f) FrameSchedule.animate();
        } else if (panelExtent() > collapsedExtent() + 1) FrameSchedule.animate();
        else clearPanelContent();
        if (historyOpen()) {
            annotations.passive(null, null, null);
            if (dimension != null) edits.update(now, visibleArea(), viewedHeight(), mapRenderer());
            applyAll.setActive(!edits.busy());
            close.setActive(!edits.busy());
        } else annotations.passive(mapRenderer(), screenBounds(), viewedHeight());
        super.render(context, mouseX, mouseY, delta);
        containers.place(viewport());
        if (recorded != null) recorded.flush();
    }

    @Override protected boolean mapOverlayEnabled() { return recorded == null && super.mapOverlayEnabled(); }

    private boolean historyOpen() {
        return admitted != null;
    }

    private float panelExtent() {
        if (panel == null) return 0;
        return panel.isSheet() ? panel.getAnimatedHeight() : panel.getAnimatedWidth();
    }

    private int collapsedExtent() {
        return panel != null && panel.isSheet() && panel.isAvailable() ? getTotalBottomSidePanelHeight() : 0;
    }

    private boolean supports(Action feature) {
        return flow != null && flow.retraceActions().contains(feature);
    }

    private void update(long now) {
        if (inspector != null) {
            inspector.updateRepairs(now);
            inspector.updatePicker(now);
            return;
        }
        if (roster != manager.getPlayerTrackingSnapshotRevision(liveServer) || knownNames != flow.retraceNames()) updatePlayers();
        if (search != null) return;
        updateHeatViewport(now);
        if (viewportScope && selection == null && dimension != null && !isPanning && !timeline.playing() && viewportDue != 0) {
            if (now >= viewportDue) {
                viewportDue = 0;
                if (!visibleArea().equals(lastViewport)) filterChanged();
            } else FrameSchedule.deadline(viewportDue);
        }
        if (dimension != null && section == 0) results.update();
        timeline.update(now);
        if (recorded != null && recorded.supportsLiveSlices()) updateSlice();
        if (section != 0 || timeline.seeking() || discovering || results.loading() || !results.atStart() || isPanning || times.isExpanded() || worlds.isExpanded() || causes.isExpanded()) return;
        long current = flow.retraceRevision();
        if (current >= 0 && current == revision) return;
        if (now >= refreshAt) discover(false);
        else FrameSchedule.deadline(refreshAt);
    }

    HistoryFeed results() { return results; }

    InvestigationSession session() { return session; }

    private void syncTypes() {
        if (!supports(Action.TRANSFERS) && Objects.equals(action, Retrace.ITEM_TRANSFER)) action = null;
        changeTypes.setOptions(supports(Action.TRANSFERS) ? List.of("All Changes", "Blocks", "Items") : List.of("All Changes", "Blocks"));
        changeTypes.setCurrentIndex(action == null ? 0 : action == Retrace.BLOCK_CHANGE ? 1 : 2);
    }

    private void openPanel() {
        clearPanelContent();
        if (panel == null) createHistoryPanel();
        ReSyncFlowClient source = flow;
        session = InvestigationSession.acquire(flow);
        discovery = session.new Read();
        density = session.new Read();
        localLookup = session.new Read();
        section = 0;
        feedScroll = 0;
        edits = new HistoryEdits(this, annotations);
        dashboard.setCurrentIndex(0);
        results = new HistoryFeed(session, panel.container(), this::activityRow, this::feedChanged);
        var active = session;
        admitted = () -> manager.existingFlowClient(liveServer) == source && active.valid(source) && session == active;
        syncTypes();
        boolean spread = FlowJson.bool(flow.getPlayerControlCapabilities(), "retraceHideSpread", false);
        if (!spread && Objects.equals(cause, Retrace.HIDE_SPREAD)) cause = null;
        var options = new ArrayList<Integer>();
        options.add(-1);
        if (spread) options.add(Retrace.HIDE_SPREAD);
        options.addAll(List.of(1, 2, 4, 5, 11, 6, 7, 8, 3, 9, 10, 0));
        causes = new DropDownWidget.Builder<>(options).displayFunction(value -> value == -1 ? "All Causes" : Retrace.causeName(value))
            .selectedItem(cause == null ? -1 : cause).size(125, 18).entranceAnimation(false).onSelectionChanged(value -> {
                if (value == null || !historyOpen()) return;
                cause = value == -1 ? null : value;
                filterChanged();
            }).build();
        causeRow = new RowWidget.Builder().size(292, 18).padding(4).addWidget(causes).build();
        playerButton.setActive(supports(Action.INSPECT));
        if (!world.equals(worlds.getSelectedItem())) {
            var dimensions = new ArrayList<>(worlds.getItems());
            if (!dimensions.contains(world)) dimensions.addFirst(world);
            worlds.setItems(dimensions, world);
        }
        rows = panel.container();
        if (timeline == null) timeline = new HistoryTimeline(this);
        timeline.reset();
        panel.toolbar().setActive(true);
        panel.expand(false);
        if (supports(Action.INSPECT)) rosterWatch = manager.addPlayerTrackingListener(liveServer,
            update -> ScreenManager.getInstance().execute(this::invalidateScene), () -> ScreenManager.getInstance().execute(this::invalidateScene));
        toggle.setAccent(ThemeManager.getAccent("calm"));
        toolbar();
        updatePlayers();
        notice("Loading History", world);
        discover(true);
    }

    private void createHistoryPanel() {
        header = new RowWidget.Builder().padding(4).size(292, 18).build();
        panel = createSidePanel("world-history").left().collapsible("World History").inputPriority(true)
            .minWidth(228).maxWidth(470).maxWidthRatio(52).width(292)
            .padding(4).gap(3).columns(1).scrolling(true).toolbarRows(header);
        panel.container().scrollbarInside(true).reflowAnimation(false);
        panel.onUserVisibilityChanged(shown -> {
            if (shown) showHistory(actor);
            else {
                pendingUntil = 0;
                hidePanel();
            }
        });
        positionPanel();
        worlds = new DropDownWidget.Builder<>(List.of(world)).displayFunction(name -> name).size(94, 18)
            .entranceAnimation(false).hint("History Dimension").onSelectionChanged(this::switchWorld).build();
        back = icon("goback.png", "Back", this::back);
        refresh = icon("reload.png", "Refresh Live History", () -> { timeline.live(); discover(true); });
        tools = icon("settings.png", "History Settings", () -> {
            if (historyOpen()) inspect().tools(dimension);
        });
        close = icon("close.png", "Close History", this::hidePanel);
        playerButton = button("person.png", ALL.name(), this::openRoster);
        feed = button("history.png", "Dashboard", this::returnToFeed);
        options = icon("ContextMenu.png", "History Actions", this::actions);
        applyAll = button("checkmark.png", "Apply All", () -> edits.applyAll());
        applyAll.setHint("Apply All Local Block Previews • Skip Conflicts");
        dashboard = new TabSwitchWidget.Builder().options(List.of("Changes", "Filters")).size(292, 18)
            .entranceAnimation(false).onChange(this::section).build();
        times = new DropDownWidget.Builder<>(PERIODS).displayFunction(Period::label).selectedItem(period).size(90, 18)
            .entranceAnimation(false).onSelectionChanged(selected -> {
                if (!historyOpen() || selected == null || period.equals(selected)) return;
                period = selected;
                filterChanged();
            }).build();
        changeTypes = new TabSwitchWidget.Builder().options(List.of("All Changes", "Blocks")).size(292, 18).entranceAnimation(false)
            .onChange(index -> {
                if (!historyOpen()) return;
                Integer chosen = index == 0 ? null : Integer.valueOf(index == 1 ? Retrace.BLOCK_CHANGE : Retrace.ITEM_TRANSFER);
                if (Objects.equals(action, chosen)) return;
                action = chosen;
                filterChanged();
            }).build();
        range = new TabSwitchWidget.Builder().options(List.of("Dimension", "Viewport")).size(292, 18).entranceAnimation(false)
            .onChange(index -> {
                if (!historyOpen() || index == 2 || (index == 1) == viewportScope && selection == null) return;
                selection = null;
                edits.blur();
                viewportScope = index == 1;
                filterChanged();
            }).build();
        scope = new RowWidget.Builder().padding(4).size(292, 18).addWidget(range).build();

        filters = new RowWidget.Builder().padding(4).size(292, 18).addWidget(playerButton, times).build();
        filters.setFixedWidth(times, () -> Math.min(93, filters.getWidth() / 2));
        filterButton = button("checkmark.png", "Show Changes", () -> {
            if (heightsEdited()) applyHeights();
            if (!heightsEdited()) section(0);
        });
        resetFilters = button("reload.png", "Reset Filters", () -> {
            actor = null;
            playersOnly = false;
            cause = action = null;
            clearHeights();
            selection = edits.heights(null, null);
            period = PERIODS.getFirst();
            times.setItems(PERIODS, period);
            causes.setItems(List.copyOf(causes.getItems()), -1);
            updatePlayerButton();
            syncTypes();
            filterChanged();
        });
        lowerY = heightInput("Min Y");
        upperY = heightInput("Max Y");
        applyHeight = button("search.png", "Set Heights", this::applyHeights);
        heightFilter = new RowWidget.Builder().size(292, 18).padding(4).addWidget(lowerY, upperY, applyHeight,
            icon("close.png", "All Heights", () -> { clearHeights(); selection = edits.heights(null, null); filterChanged(); })).build();
        heightFilter.setFixedWidth(applyHeight, () -> 88);

        filterActions = new RowWidget.Builder().size(292, 18).padding(4).addWidget(filterButton, resetFilters).build();
        heatToggle = icon("map.png", "Toggle Activity Heatmap", () -> {
            heatEnabled = !heatEnabled;
            if (heatEnabled) heatDueAt = 1;
            else resetHeat();
            updateStatus();
            heatToggle.setAccent(heatEnabled ? ThemeManager.getAccent("calm") : ThemeManager.getDefaultAccent());
        });
        heatToggle.setAccent(ThemeManager.getAccent("calm"));
        worldActions = new RowWidget.Builder().size(292, 18).padding(4).addWidget(worlds, icon("calendar.png", "Go To Date And Time", this::date), heatToggle, refresh, tools).build();
        status = new MountableButtonWidget.Builder("").richText(false).entranceAnimation(false).build();
        status.setHeight(28);
        status.setClickableSurface(false);
    }

    private void positionPanel() {
        int top = mapTop() + PANEL_GAP;
        int bottom = Math.max(top, height - PANEL_GAP - getTotalBottomSidePanelHeight());
        if (panelTop == top && panelBottom == bottom) return;
        panelTop = top;
        panelBottom = bottom;
        panel.y(top).height(bottom - top);
        panel.updateContainerBounds();
    }

    void toolbar() {
        if (inspector != null || search != null) header.setWidgets(List.of(back, feed, close));
        else if (edits.multiple() && supports(Action.REPAIR_SELECTION) && panel.getConfiguredWidth() >= 248) {
            header.setWidgets(List.of(dashboard, applyAll, options, close));
            header.setFixedWidth(applyAll, () -> 72);
        } else header.setWidgets(List.of(dashboard, options, close));
        if (inspector != null) return;
        heatToggle.setActive(recorded == null && heatAction() != null);
        filterButton.setActive(dimension != null);

        options.setActive(dimension != null);
        momentChanged();
        range.setOptions(selection == null ? List.of("Dimension", "Viewport") : List.of("Dimension", "Viewport", "Selection"));
        range.setCurrentIndex(selection == null ? viewportScope ? 1 : 0 : 2);

    }

    private void switchWorld(String name) {
        if (!historyOpen() || name == null || world.equals(name)) return;
        worlds.setItems(List.copyOf(worlds.getItems()), world);
        WorldHistoryNavigation.openHistoryDimension(this, server, name, manager, liveServer, composition, actor);
    }

    @Override void displayDimension(String name, PlayerManagementScreen.WorldMapComposition next) {
        containers.dismiss();
        if (edits != null) edits.clear();
        liveMap();
        switchMap(next.source(server, name, provider), name);
        world = name;
        composition = next;
        ++epoch;
        pressed = discovering = false;
        if (!historyOpen()) return;
        exitInspector();
        dimension = null;
        clearHeights();
        selection = null;
        match = null;
        results.cancel();
        timeline.reset();
        resetHeat();
        var options = new ArrayList<>(worlds.getItems());
        if (!options.contains(name)) options.addFirst(name);
        worlds.setItems(options, name);
        toolbar();
        notice("Loading History", world);
        discover(true);
    }

    private void updatePlayers() {
        roster = manager.getPlayerTrackingSnapshotRevision(liveServer);
        knownNames = flow.retraceNames();
        players.clear();
        players.putAll(knownNames);
        var tracked = manager.getPlayerRoster(liveServer);
        var available = tracked == null ? manager.getOnlinePlayersForServer(liveServer) : tracked.getDossiers();
        for (var entry : available) {
            if (entry == null || entry.getPlayerName() == null || entry.getPlayerName().isBlank() || entry.getPlayerId() == null) continue;
            try { players.put(UUID.fromString(entry.getPlayerId()), entry.getPlayerName()); }
            catch (IllegalArgumentException ignored) {}
        }
        if (actor != null) players.putIfAbsent(actor, name(actor));
        updatePlayerButton();
        if (search != null) syncRoster();
    }

    private void updatePlayerButton() {
        playerButton.setMessage(actor == null ? playersOnly ? PLAYERS.name() : ALL.name() : name(actor));
        playerButton.setHint("Filter Activity By Player");
    }

    private void openRoster() {
        if (!historyOpen() || search != null) return;
        rosterScroll = rows.getCurrentScrollOffset();
        rosterList = new VirtualizedListWidget(ROW_HEIGHT, 3, 2, rows.scrollController());
        search = new TextInputWidget.Builder().placeholder("Search Players").size(180, 18).maxLength(64).entranceAnimation(false)
            .onChange(this::searchPlayers).build();
        syncRoster();
        rows.replaceWidgets(List.of(search, rosterList), false);
        rows.setScrollOffset(0);
        toolbar();
    }

    private void searchPlayers(String query) {
        if (!historyOpen() || rosterList == null) return;
        String text = query.strip().toLowerCase(Locale.ROOT);
        for (Player player : rosterPlayers) {
            rosterList.setItemVisible(rosterKey(player), rosterMatch(player, text));
        }
        rows.setScrollOffset(0);
    }

    private void syncRoster() {
        var choices = new ArrayList<Player>();
        players.forEach((id, label) -> choices.add(new Player(id, label)));
        choices.sort(Comparator.comparing(Player::name, String.CASE_INSENSITIVE_ORDER).thenComparing(Player::id));
        if (supports(Action.PLAYER_ACTIVITY)) choices.addFirst(PLAYERS);
        choices.addFirst(ALL);
        if (choices.equals(rosterPlayers)) return;
        Map<String, Player> previous = new LinkedHashMap<>();
        for (Player player : rosterPlayers) previous.put(rosterKey(player), player);
        String text = search.getText().strip().toLowerCase(Locale.ROOT);
        if (previous.isEmpty()) rosterList.appendItems(choices.stream().map(this::rosterItem).toList());
        for (int i = 0; i < choices.size(); i++) {
            Player player = choices.get(i);
            String key = rosterKey(player);
            int current = rosterList.itemIndex(key);
            if (current == -1) rosterList.insertItems(i, List.of(rosterItem(player)));
            else if (!previous.isEmpty()) {
                if (!player.equals(previous.get(key))) rosterList.updateItem(rosterItem(player));
                if (current != i) rosterList.moveItem(key, i);
            }
            rosterList.setItemVisible(key, rosterMatch(player, text));
        }
        rosterPlayers = List.copyOf(choices);
    }

    private VirtualizedListWidget.RetainedItem rosterItem(Player player) {
        return new VirtualizedListWidget.RetainedItem(rosterKey(player), roster, ROW_HEIGHT, () -> rosterRow(player),
            widget -> updateRosterRow((PlayerHeadButton) widget, player));
    }

    private static boolean rosterMatch(Player player, String text) {
        return player.id() == null || player.name().toLowerCase(Locale.ROOT).contains(text) || player.id().toString().contains(text);
    }

    private static String rosterKey(Player player) {
        return player.id() == null ? player == PLAYERS ? "players" : "all" : player.id().toString();
    }

    private PlayerHeadButton rosterRow(Player player) {
        var row = new PlayerHeadButton(player.name(), List.of(), () -> {
            if (!historyOpen()) return;
            if (Objects.equals(actor, player.id()) && playersOnly == (player == PLAYERS)) {
                closeRoster();
                return;
            }
            actor = player.id();
            playersOnly = player == PLAYERS;
            closeRoster();
            updatePlayerButton();
            filterChanged();
        });
        row.entranceAnimationEnabled = false;
        row.setHeight(ROW_HEIGHT);
        updateRosterRow(row, player);
        return row;
    }

    private void updateRosterRow(PlayerHeadButton row, Player player) {
        row.setName(player.name());
        if (player.id() == null) row.setIcon(Identifier.icon("person.png"));
        else row.setHead(player.name(), player.id());
        if (Objects.equals(actor, player.id()) && playersOnly == (player == PLAYERS)) row.setAccent(ThemeManager.getAccent("calm"));
    }

    private void closeRoster() {
        if (!historyOpen() || search == null) return;
        search = null;
        rosterList = null;
        rosterPlayers = List.of();
        toolbar();
        if (dimension == null || results.query() == null) {
            notice("Loading History", world);
            if (!discovering) discover(true);
        }
        else showPage(rosterScroll);
    }

    private String name(UUID id) {
        if (id == null) return "";
        String known = knownName(id);
        return known.isBlank() ? players.getOrDefault(id, id.toString().substring(0, 8)) : known;
    }

    String knownName(UUID id) {
        if (id == null) return "";
        var dossier = manager.getPlayerDossier(liveServer, id);
        return dossier == null || dossier.getPlayerName() == null || dossier.getPlayerName().isBlank()
            ? players.getOrDefault(id, "") : dossier.getPlayerName();
    }

    private void hidePanel() {
        if (!historyOpen()) return;
        localLookup.cancel();
        edits.clear();
        edits = null;
        liveMap();
        admitted = null;
        if (inspector != null) inspector.dispose();
        destination = null;
        inspector = null;
        ++epoch;
        resetHeat();
        if (rosterWatch != null) try { rosterWatch.close(); } catch (Exception ignored) {}
        rosterWatch = null;
        roster = -1;
        var focused = getFocusedWidget();
        if (containsWidget(rows, focused) || containsWidget(panel.toolbar(), focused)) setFocusedWidget(null);
        panel.toolbar().setActive(false);
        panel.collapse(false);
        toggle.setAccent(ThemeManager.getDefaultAccent());
        discovering = pressed = false;
        discovery.cancel();
        results.clear();
        timeline.reset();
        session.release();
        session = null;
        dimension = null;
        clearHeights();
        selection = null;
        match = null;
        players.clear();
        knownNames = null;
        results = null;
        FrameSchedule.animate();
    }

    private void clearPanelContent() {
        if (rows == null || historyOpen()) return;
        rows.clearWidgets();
        header.setWidgets(List.of());
        rows = null;
        search = null;
        rosterList = null;
        rosterPlayers = List.of();
    }

    private void release() {
        hidePanel();
        clearPanelContent();
        if (panel != null) panel.hide();
        if (watch != null) try { watch.close(); } catch (Exception ignored) {}
        watch = null;
        flow = null;
    }

    @Override protected void suspendPlayers() {
        super.suspendPlayers();
        provider.suspendPlayers();
    }

    @Override public void onSuspended() {
        suspended = true;
        if (edits != null) edits.publishing(false);
        annotations.close();
        if (historyOpen()) timeline.pause();
        if (recorded != null) recorded.cancelRequests();
        provider.setActive(false);
        containers.dismiss();
        super.onSuspended();
    }

    @Override public void onResumed() {
        provider.setActive(recorded == null);
        super.onResumed();
        suspended = false;
        if (edits != null) edits.publishing(true);
        if (historyOpen() && admitted.getAsBoolean() && heat != null && !heat.complete && !heat.failed) readHeat(heat);
    }

    @Override public void removed() {
        containers.dismiss();
        release();
        annotations.close();
        if (timeline != null) timeline.close();
        timeline = null;
        removeSidePanel(panel);
        panel = null;
        provider.close();
        super.removed();
    }

    private void filterChanged() {
        if (!historyOpen() || !supports(Action.INSPECT)) return;
        timeline.pause();
        feedScroll = 0;
        localLookup.cancel();
        highlighted = null;
        results.cancel();
        discovery.cancel();
        discovering = false;
        match = null;
        toolbar();
        if (dimension == null) discover(true);
        else reload(dimension, true);
    }

    private void discover(boolean manual) {
        if (!historyOpen()) return;
        long ticket = ++epoch;
        discovering = true;
        revision = flow.retraceRevision();
        refreshAt = System.currentTimeMillis() + (revision < 0 ? 10_000 : 500);
        discover(ticket, manual, new LinkedHashMap<>(), 0);
    }

    private void discover(long ticket, boolean manual, LinkedHashMap<String, Dimension> dimensions, long after) {
        request(new Request(Action.DISCOVER, null, null, after, 64, new Read()), ticket, reply -> {
            for (var entry : reply.entries()) {
                var value = (Dimension) entry;
                dimensions.putIfAbsent(value.cut().dimension(), value);
            }
            if (reply.next() != 0) {
                discover(ticket, manual, dimensions, reply.next());
                return;
            }
            discovering = false;
            List<String> options = new ArrayList<>(dimensions.keySet());
            if (!options.contains(world)) options.addFirst(world);
            if (!options.equals(worlds.getItems())) worlds.setItems(options, world);
            Dimension next = dimensions.get(world);
            if (!supports(Action.INSPECT)) {
                dimension = next;
                inspect().tools(next);
            } else if (next == null) {
                dimension = null;
                resetHeat();
                results.cancel();
                liveMap();
                timeline.reset();
                toolbar();
                notice("No Recorded Activity", "Choose A World Or Refresh After A Change");
            } else if (manual || !next.equals(dimension) || match == null || results.query() == null || heat != null && heat.failed
                || period.duration != 0 && System.currentTimeMillis() - period.duration - match.from() >= 30_000) {
                if (!manual && (search != null || !results.atStart() || times.isExpanded() || worlds.isExpanded() || causes.isExpanded())) {
                    revision = Long.MIN_VALUE;
                    return;
                }
                reload(next, manual);
            }
        });
    }

    private void reload(Dimension next, boolean manual) {
        if (dimension != null && !dimension.cut().sameWorld(next.cut())) {
            edits.clear();
            clearHeights();
            selection = null;
            resetHeat();
            results.cancel();
            liveMap();
            timeline.reset();
            toolbar();
        }
        if (manual && heat != null && heat.failed) resetHeat();
        dimension = next;
        session.focus(next);
        if (manual || results.query() == null) toolbar();
        long from = period.duration == 0 ? Long.MIN_VALUE : System.currentTimeMillis() - period.duration;
        if (!manual && match != null && period.duration != 0 && from - match.from() < 30_000) from = match.from();
        match = new Filter(next.earliest(), from, Long.MAX_VALUE, 0, action, cause, null, actor);
        session.filter = match;
        session.selection = selection;
        lastViewport = visibleArea();
        var request = new Request(activityAction(), dimension.cut(), area(), 0, 64, match);
        edits.sync(next, request);
        if (manual) results.search(request, "");
        else results.refresh(request, "");
        if (recorded == null) updateHeat();
        openDestination();
    }

    private void request(Request request, long ticket, Consumer<Reply> done) {
        discovery.start(request, "", (reply, failure) -> {
            if (ticket != epoch || !historyOpen() || !admitted.getAsBoolean()) return;
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK) {
                discovering = false;
                refreshAt = System.currentTimeMillis() + 10_000;
                if (results.query() == null) notice(InvestigationSession.failure(reply), "Refresh To Try Again");
                else status.setDescription(InvestigationSession.failure(reply));
                return;
            }
            done.accept(reply);
        });
    }

    private TextInputWidget heightInput(String label) {
        return new TextInputWidget.Builder().placeholder(label).hint(label + " • Limits History And Repairs").size(60, 18)
            .maxLength(6).entranceAnimation(false).onEnter(this::applyHeights).build();
    }

    private void clearHeights() {
        bottomY = topY = null;
        if (lowerY != null) {
            lowerY.setText("");
            upperY.setText("");
        }
    }

    private boolean heightsEdited() {
        return !lowerY.getText().equals(bottomY == null ? "" : bottomY.toString())
            || !upperY.getText().equals(topY == null ? "" : topY.toString());
    }

    private void applyHeights() {
        if (dimension == null) return;
        try {
            var scope = dimension.scope();
            Integer low = lowerY.getText().isBlank() ? null : Integer.valueOf(lowerY.getText());
            Integer high = upperY.getText().isBlank() ? null : Integer.valueOf(upperY.getText());
            if ((low != null && low < scope.minY()) || (high != null && high > scope.maxY())
                    || (low == null ? scope.minY() : low) > (high == null ? scope.maxY() : high)) throw new NumberFormatException();
            bottomY = low;
            topY = high;
            selection = edits.heights(low, high);
            lowerY.setText(low == null ? "" : low.toString());
            upperY.setText(high == null ? "" : high.toString());
            filterChanged();
        } catch (NumberFormatException invalid) {
            new Notification("Enter Heights From " + dimension.scope().minY() + " To " + dimension.scope().maxY() + " In Ascending Order", Notification.Type.WARN);
        }
    }

    private Bounds heights(Bounds bounds) {
        return new Bounds(bounds.minX(), bottomY == null ? bounds.minY() : Math.max(bottomY, bounds.minY()), bounds.minZ(),
            bounds.maxX(), topY == null ? bounds.maxY() : Math.min(topY, bounds.maxY()), bounds.maxZ());
    }

    private Bounds area() {
        return selection != null ? selection : heights(viewportScope ? lastViewport : dimension.scope());
    }

    private Bounds clipped(int minX, int minZ, int maxX, int maxZ) {
        Bounds b = dimension.scope();
        return new Bounds(Math.clamp(minX, b.minX(), b.maxX()), b.minY(), Math.clamp(minZ, b.minZ(), b.maxZ()),
            Math.clamp(maxX, b.minX(), b.maxX()), b.maxY(), Math.clamp(maxZ, b.minZ(), b.maxZ()));
    }

    private Bounds screenBounds() {
        double[] a = mapPoint(inset(), mapTop()), b = mapPoint(width - 1, height - getTotalBottomSidePanelHeight() - 1);
        return new Bounds((int) Math.floor(Math.min(a[0], b[0])), 0, (int) Math.floor(Math.min(a[1], b[1])),
            (int) Math.floor(Math.max(a[0], b[0])), 0, (int) Math.floor(Math.max(a[1], b[1])));
    }

    private Bounds visibleArea() {
        double[] a = mapPoint(inset(), mapTop()), b = mapPoint(width - 1, height - getTotalBottomSidePanelHeight() - 1);
        return clipped((int) Math.floor(Math.min(a[0], b[0])), (int) Math.floor(Math.min(a[1], b[1])),
            (int) Math.floor(Math.max(a[0], b[0])), (int) Math.floor(Math.max(a[1], b[1])));
    }

    private Request inspection() {
        return new Request(playersOnly ? Action.PLAYER_ACTIVITY : Action.INSPECT, dimension.cut(), area(), 0, 64, match);
    }

    private void openSelection(Action action) {
        if (!historyOpen() || dimension == null || match == null || !supports(action)) return;
        Bounds bounds = area();
        var details = inspect();
        switch (action) {
            case COMPARE -> details.compare(dimension, bounds);
            case TRANSFERS -> {
                if (playersOnly) details.inspect(new Request(Action.PLAYER_ACTIVITY, dimension.cut(), bounds, 0, 64, RetraceScreen.transfers(match)));
                else details.transfers(dimension, bounds, match);
            }
            case INSPECT -> details.inspect(inspection());
            default -> throw new IllegalArgumentException("Invalid History Action");
        }
    }

    private Action activityAction() {
        if (playersOnly && supports(Action.PLAYER_ACTIVITY)) return Action.PLAYER_ACTIVITY;
        return supports(Action.ACTIVITY) ? Action.ACTIVITY : Action.INSPECT;
    }

    private void feedChanged(HistoryFeed feed) {
        if (results != feed || search != null || inspector != null) return;
        if (feed.failed() && recorded == null) timeline.reset();
        else if (!feed.loading() || feed.events().isEmpty()) timeline.set(feed, feed.query().cut());
        var visible = rows.widgetSnapshot();
        if (section == 0 && !visible.contains(feed.widget())) showPage(0);
        else updateStatus();
    }

    private void actions() {
        if (dimension == null || match == null) return;
        var menu = new ContextMenuWidget.Builder(this);
        menu.addToggle("Follow Playback", followPlayback, value -> followPlayback = value);
        if (supports(Action.INSPECT)) {
            menu.addIconItem("Inspect Changes", "search.png", this::inspectActive, "Inspect This Area");
            menu.addIconItem("Advanced Search", "search.png", () -> inspect().filters(inspection()), "Search By Block Or Item");
        }
        if (supports(Action.COMPARE) && supports(Action.RESOLVE))
            menu.addIconItem("Compare Times", "copy.png", () -> openSelection(Action.COMPARE), "Compare This Area");
        if (supports(Action.TRANSFERS))
            menu.addIconItem("Transfers", "item.png", () -> openSelection(Action.TRANSFERS), "View Item Movement");
        if (edits.any()) {
            menu.addIconItem("Global History", "map.png", () -> focusSelection(null), "Keep Local Previews Pinned");
            edits.entries(menu);
            if (edits.multiple() && panel.getConfiguredWidth() < 248 && supports(Action.REPAIR_SELECTION))
                menu.addIconItem("Apply All", "checkmark.png", edits::applyAll, "Apply Local Block Previews And Skip Conflicts");
        }
        if (supports(Action.REPAIR_SELECTION) && timeline.shown() != null && !edits.editing())
            menu.addIconItem("Review Visible Area", "Rewind.png", () -> reviewLocal(heights(visibleArea()), timeline.shown(), timeline.time()), "Check Changes Since Global Time");
        if (supports(Action.REPAIR_JOBS))
            menu.addIconItem("Recent Repairs", "history.png", () -> inspect().inspect(new Request(Action.REPAIR_JOBS, dimension.cut(), dimension.scope(), 0, 16, new Read())), "Undo Or Redo Server Repairs");
        menu.addIconItem("Recordings", "video.png", this::openRecordings, "Open Player Recordings");
        showContextMenu(options.getX(), options.getY() + 20, menu);
    }

    private void section(int next) {
        if (!historyOpen() || section == next) return;
        if (section == 0) feedScroll = rows.getCurrentScrollOffset();
        section = next;
        dashboard.setCurrentIndex(next);
        showPage(next == 0 ? feedScroll : 0);
    }

    private List<AnimatedWidget> activityControls() {
        List<AnimatedWidget> content = new ArrayList<>();
        if (section == 0) content.add(worldActions);
        if (supports(Action.INSPECT)) content.add(filters);
        if (section == 1) {
            content.add(scope);
            content.add(changeTypes);
            content.add(causeRow);
            content.add(heightFilter);
            content.add(filterActions);
        }
        if (section == 0) content.add(status);
        return content;
    }

    private void showPage(float scroll) {
        if (search != null || inspector != null) return;
        toolbar();
        updateStatus();
        List<AnimatedWidget> content = activityControls();
        if (section == 0 && results.query() != null) content.add(results.widget());

        rows.replaceWidgets(content, true);
        rows.setScrollOffset(scroll);
    }

    private PlayerHeadButton activityRow(Change change) {
        Cut source = results.query().cut();
        var event = new InvestigationSession.Evidence(source, change);
        UUID id = event.player();
        String who = session.name(id, change.time());
        if (who.isBlank()) who = id == null ? Retrace.causeName(change.cause()) : name(id);
        String label = who + " • " + RetraceScreen.headline(change);
        String location = change.x() + ", " + change.y() + ", " + change.z();
        String time = HistoryTimeline.clock(change.time());
        var mounted = new ArrayList<AnimatedWidget>(3);
        var model = HistoryItemIcon.resolve(liveServer, RetraceScreen.changeModel(change));
        if (model != null) mounted.add(HistoryItemIcon.framed(model));
        mounted.add(icon("info.png", "Inspect Change", () -> showEvidence(event)));
        mounted.add(icon("map.png", "Locate " + location + " • Reveal Buried Changes", () -> {
            locate(change.x(), change.z());
            if (supports(Action.SECTIONS)) {
                at(change, source, false);
                locating = change;
            }
        }));
        var row = new PlayerHeadButton(label, mounted, () -> {
            if (!historyOpen() || !admitted.getAsBoolean()) return;
            if (supports(Action.RESOLVE) && supports(Action.SURFACE)) at(change, source, false);
            else showEvidence(event);
        });
        row.entranceAnimationEnabled = false;
        row.setHeight(ROW_HEIGHT);
        row.selectable = true;
        row.setRichText(false);
        row.setDescription(time + "   " + location);
        if (id != null) row.setHead(name(id), id);
        else row.setIcon(Identifier.icon("history.png"));
        String preview = RetraceScreen.summary(change, source, this::knownName);
        row.setHint("View At Change • " + label + "\n" + location + " • " + RetraceScreen.when(change.time()) + (preview.isBlank() ? "" : "\n" + preview));
        return row;
    }

    private void notice(String title, String detail) {
        if (search != null || inspector != null) return;
        status.setName(title);
        status.setDescription(detail);
        status.setHint(detail);
        List<AnimatedWidget> content = activityControls();
        if (!rows.widgetSnapshot().equals(content)) rows.replaceWidgets(content, false);
    }

    void updateStatus() {
        if (status == null || dimension == null || match == null || results.query() == null || inspector != null || search != null) return;
        if (section == 1) return;
        String label = playersOnly || actor != null ? "Player Activity" : "Recorded Changes";
        if (selection != null) label = selection.minX() == selection.maxX() && selection.minZ() == selection.maxZ()
            ? "Column " + selection.minX() + ", " + selection.minZ()
            : "Area " + selection.minX() + ", " + selection.minZ() + " to " + selection.maxX() + ", " + selection.maxZ();
        if (selection != null && selection.minX() == selection.maxX() && selection.minY() == selection.maxY() && selection.minZ() == selection.maxZ())
            label = "Block " + selection.minX() + ", " + selection.minY() + ", " + selection.minZ();
        Action heatmap = heatAction();
        HistoryHeat shown = heatDisplay == null ? heat : heatDisplay.source;
        String detail = "Heatmap Unavailable";
        if (heatmap != null) {
            if (shown == null) detail = "Loading Heatmap";
            else if (heat != null && heat.failed) detail = "Heatmap Unavailable • Refresh To Retry";
            else detail = shown.total + (shown.total == 1 ? " Change" : " Changes") + " On Heatmap" + (shown.complete ? "" : " • Loading");
        }
        if (shown != null && shown.gap) detail = "Partial Heatmap • " + detail;
        else if (shown != null && shown.hidden) detail = "Limited Access • " + detail;
        String state = results.status();
        if (!state.isBlank()) detail = state + " • " + detail;
        if (cause != null) label += " • " + Retrace.causeName(cause);
        if (action != null) label += " • " + Retrace.actionName(action);
        String coverage = detail;
        if (recorded != null) {
            detail = terrainWarning();
            if (detail == null) detail = viewedHeight() == null ? "Recorded Surface" : "Recorded Slice • Y " + viewedHeight();
            if (timeline.shown() != null) detail = HistoryTimeline.clock(timeline.time()) + " • " + detail;
            coverage = detail;
        } else if (selection == null && (state.isBlank() || !results.events().isEmpty())) {
            detail = (shown == null ? "" : shown.total + " On Map • ") + (shown != null && shown.gap ? "Partial History" : "Shift-Drag To Select");
        }
        if (edits.busy() || edits.editing()) detail = edits.status();
        status.setName(label);
        status.setDescription(detail);
        String controls = recorded != null || heatmap == null ? "" : "Violet To Pale Yellow • Fewer To More Changes\nClick A Hotspot To Inspect Its Changes\n";
        status.setHint(controls + "Shift-Drag To Select • Click To Clear • Right Click To Remove One\n" + coverage);
    }

    private int inset() {
        return panel == null ? 0 : Math.round(panel.getAnimatedWidth());
    }

    private Action heatAction() {
        if (edits != null && edits.any()) return null;
        if (playersOnly) return supports(Action.PLAYER_HEATMAP) ? Action.PLAYER_HEATMAP : null;
        if (supports(Action.HEATMAP_FINE)) return Action.HEATMAP_FINE;
        return supports(Action.HEATMAP) ? Action.HEATMAP : null;
    }

    private void resetHeat() {
        if (density != null) density.cancel();
        heat = heatInFlight = null;
        heatDisplay = null;
        heatDueAt = nextHeatAt = 0;
        clearHeatmap();
    }

    private void updateHeatViewport(long now) {
        if (dimension == null || match == null || suspended) return;
        WorldViewport viewport = super.worldViewport(List.of());
        int w = width - inset();
        if (viewport.targetX() != lastX || viewport.targetY() != lastY || viewport.targetZoom() != lastZoom
                || lastWidth != w || lastHeight != height) {
            lastX = viewport.targetX();
            lastY = viewport.targetY();
            lastZoom = viewport.targetZoom();
            lastWidth = w;
            lastHeight = height;
            if (viewportScope && selection == null) viewportDue = now + 240;
            if (recorded == null) heatDueAt = Math.max(now, nextHeatAt);
        }
        if (recorded != null || heatDueAt == 0 || edits.any()) return;
        if (now >= heatDueAt) updateHeat(viewport, now);
        else FrameSchedule.deadline(heatDueAt);
    }

    private void updateHeat() {
        updateHeat(super.worldViewport(List.of()), System.currentTimeMillis());
    }

    private void updateHeat(WorldViewport viewport, long now) {
        heatDueAt = 0;
        Action action = heatAction();
        int inset = inset();
        if (!heatEnabled || recorded != null || match == null || action == null || width <= inset || height <= 0) return;
        Bounds requested = area();
        double halfX = width * .5, halfZ = height * .5, zoom = viewport.targetZoom();
        int left = Math.max(requested.minX(), (int) Math.floor(viewport.targetX() + (inset - halfX) / zoom));
        double reach = terrainReach(halfZ, zoom);
        int top = Math.max(requested.minZ(), (int) Math.floor(viewport.targetY() - reach));
        int right = Math.min(requested.maxX(), (int) Math.floor(viewport.targetX() + halfX / zoom));
        int bottom = Math.min(requested.maxZ(), (int) Math.floor(viewport.targetY() + reach));
        if (right < left || bottom < top) {
            resetHeat();
            return;
        }
        var grid = HistoryHeat.Grid.visible(left, top, right, bottom, action);
        Bounds scope = grid.bounds(requested);
        if (heat != null && heat.bounds.equals(heat.grid.bounds(requested)) && heat.compatible(dimension, match, action) && heat.grid.covers(grid)) {
            if (!heat.failed && (heat.dimension.equals(dimension) || !heat.complete)) return;
            grid = heat.grid;
            scope = heat.bounds;
        }
        if (heatDisplay != null && (!heatDisplay.source.compatible(dimension, match, action)
                || !heatDisplay.source.bounds.equals(heatDisplay.source.grid.bounds(requested))
                || heatDisplay.source.dimension.earliest() != dimension.earliest())) {
            heatDisplay = null;
            clearHeatmap();
        }
        density.cancel();
        heatInFlight = null;
        heat = new HistoryHeat(grid, action, dimension, match, heat, scope);
        nextHeatAt = now + 80;
        readHeat(heat);
        updateStatus();
    }

    private void readHeat(HistoryHeat source) {
        if (suspended || heatInFlight != null || source == null || source.complete || source.failed) return;
        heatInFlight = source;
        density.start(source.request(), "", (reply, failure) -> {
            if (heatInFlight != source) return;
            heatInFlight = null;
            if (!historyOpen() || !admitted.getAsBoolean()) return;
            if (heat != source) {
                readHeat(heat);
                return;
            }
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK) {
                source.failed = true;
                if (reply != null && (reply.status() == Retrace.Status.DENIED || reply.status() == Retrace.Status.STALE)) {
                    heatDisplay = null;
                    clearHeatmap();
                }
                updateStatus();
                return;
            }
            source.append(reply);
            if (source.complete || source.total > 0 && (heatDisplay == null || heatDisplay.source == source && System.currentTimeMillis() >= nextHeatAt)) {
                nextHeatAt = System.currentTimeMillis() + 150;
                publishHeat(source);
                updateStatus();
            }
            if (source.complete && !source.dimension.equals(dimension)) {
                heatDueAt = nextHeatAt;
                FrameSchedule.deadline(heatDueAt);
            } else readHeat(source);
        });
    }

    private void publishHeat(HistoryHeat source) {
        var grid = source.grid;
        if (heatDisplay == null || !grid.equals(heatDisplay.source.grid) || !Arrays.equals(source.counts, heatDisplay.counts))
            heatmap(grid.x(), grid.z(), grid.size(), grid.width(), grid.height(), source.counts);
        heatDisplay = new HeatDisplay(source, source.complete ? source.counts : source.counts.clone());
    }

    @Override protected String mapHint(int x, int z) {
        if (recorded != null) return viewedHeight() == null ? recorded.hint(x, z) : "Slice Y " + viewedHeight();
        long value = heatDisplay == null ? 0 : heatDisplay.count(x, z);
        if (value == 0) return heat == null || heat.failed || heat.complete ? "" : "Loading Activity";
        int size = heatDisplay.source.grid.size();
        return value + (value == 1 ? " Change" : " Changes") + (size == 1 ? "" : " • " + size + " × " + size);
    }

    @Override protected WorldViewport worldViewport(List<ClipRect> controls) {
        int inset = inset();
        if (inset == 0) return super.worldViewport(controls);
        var regions = new ArrayList<>(controls);
        regions.add(new ClipRect(0, panelTop, inset, panelBottom));
        return super.worldViewport(regions);
    }

    @Override protected void drawMapSelection(IDrawContext context) {
        if (historyOpen()) edits.draw(context, inset(), mapTop(), width - getTotalRightSidePanelWidth(), height - getTotalBottomSidePanelHeight(), sliceInset(), inspector == null && search == null);
        annotations.draw(context);
        if (!historyOpen()) return;
        if (highlighted != null) outline(context, highlighted.x(), highlighted.z(), highlighted.x(), highlighted.z(), "nice");
    }

    private void outline(IDrawContext context, int x, int z, int endX, int endZ, String accent) {
        double[] a = viewport().mapScreen(x, z), b = viewport().mapScreen(endX + 1.0, endZ + 1.0);
        int color = ThemeManager.getAccent(accent).getAccentColor();
        ScreenSelection.drawBox(context, (float) a[0], (float) a[1], (float) b[0], (float) b[1], color & 0x14FFFFFF, color);
    }

    @Override protected boolean pickingLocation() {
        return recorded != null;
    }

    @Override protected boolean hasPlayers() { return recorded == null && super.hasPlayers(); }

    @Override protected boolean selectingMapArea() {
        return historyOpen() && search == null && inspector == null && dimension != null && match != null && supports(Action.INSPECT);
    }

    @Override protected void mapAreaSelected(int minX, int minZ, int maxX, int maxZ) {
        if (!selectingMapArea()) return;
        Bounds scope = dimension.scope();
        if (maxX < scope.minX() || minX > scope.maxX() || maxZ < scope.minZ() || minZ > scope.maxZ()) return;
        if (minX == maxX && minZ == maxZ && bottomY == null && topY == null) {
            var block = viewport().blockAt(getMouseX(), getMouseY());
            if (block != null && block.exact() && scope.contains(block.x(), block.y(), block.z())) {
                select(new Bounds(block.x(), block.y(), block.z(), block.x(), block.y(), block.z()));
                return;
            }
        }
        select(clipped(minX, minZ, maxX, maxZ));
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        pressed = false;
        boolean inside = historyOpen() && overMapControl(event.x(), event.y());
        if (!inside && selectingMapArea() && viewport().camera() == null && event.button() == ReMouseButton.RIGHT && edits.any()) {
            double[] point = mapPoint(event.x(), event.y());
            if (edits.removeAt((int) Math.floor(point[0]), (int) Math.floor(point[1]))) return true;
        }
        if (viewport().camera() == null && !overMapControl(event.x(), event.y()) && annotations.click(event)) return true;
        boolean pick = selectingMapArea() && !inside && !event.modifiers().shift()
            && event.button() == ReMouseButton.LEFT;
        boolean handled = super.mouseClicked(event);
        if (pick && isPanning) {
            pressed = true;
            pressX = event.x();
            pressY = event.y();
        }
        return inside || handled;
    }

    @Override protected boolean dispatchPanelOverlayMouseClicked(ReMouseEvent event) {
        return super.dispatchPanelOverlayMouseClicked(event) || closingPanelCovers(event.x(), event.y());
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        if (annotations.drag(event)) return true;
        if (pressed && Math.hypot(event.x() - pressX, event.y() - pressY) > 3) pressed = false;
        return super.mouseDragged(event);
    }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        if (annotations.release(event)) return true;
        boolean click = pressed && historyOpen() && isPanning && !mapAreaDragging() && event.button() == ReMouseButton.LEFT
            && event.action() != ReMouseEvent.Action.CANCELLED && Math.hypot(event.x() - pressX, event.y() - pressY) <= 3
            && !overMapControl(event.x(), event.y());
        pressed = false;
        inspected = false;
        boolean handled = super.mouseReleased(event);
        if (click && selectingMapArea() && !inspected) edits.dismiss();
        return handled || click;
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (historyOpen() && inspector == null && search == null && (edits.scroll(event) || timeline.scroll(event))) return true;
        return closingPanelCovers(event.x(), event.y()) || super.mouseScrolled(event);
    }

    private boolean closingPanelCovers(double x, double y) {
        if (historyOpen() || panelExtent() <= 1) return false;
        if (panel.isSheet()) return y >= height - panel.getAnimatedHeight();
        return x >= 0 && x < panel.getAnimatedWidth() && y >= panelTop && y <= panelBottom;
    }

    private void select(Bounds bounds) {
        if (edits.busy()) return;
        exitInspector();
        timeline.pause();
        resetHeat();
        edits.select(heights(bounds), new Request(activityAction(), dimension.cut(), bounds, 0, 64, match), timeline.shown(), timeline.time());
    }

    void focusSelection(Bounds bounds) {
        if (!historyOpen()) return;
        if (bounds == null) edits.blur();
        selection = bounds;
        if (section != 0) section(0);
        localLookup.cancel();
        highlighted = null;
        if (dimension == null || match == null) {
            filterChanged();
            return;
        }
        timeline.pause();
        feedScroll = 0;
        session.selection = selection;
        lastViewport = visibleArea();
        results.search(new Request(activityAction(), dimension.cut(), area(), 0, 64, match), "");
        toolbar();
        if (recorded == null) updateHeat();
    }

    void inspectActive() { openSelection(Action.INSPECT); }

    void committed() {
        if (!historyOpen()) return;
        toolbar();
        discover(true);
    }

    void reviewJob(Request request) {
        if (historyOpen() && inspector == null && search == null) inspect().inspect(request);
    }

    void highlightLocal(long time, Retrace.Moment point) {
        localLookup.cancel();
        if (results == null || inspector != null || search != null) return;
        highlighted = point == null || point.time() != time ? null : results.change(point.sequence());
        results.select(highlighted);
        updateStatus();
        Request range = results.query();
        if (highlighted != null || point == null || point.time() != time || range == null || range.action() == Action.INSPECT) return;
        long cursor = Math.max(0, range.cut().sequence() - point.sequence());
        var query = new Request(range.action(), range.cut(), range.bounds(), cursor, range.limit(), range.params());
        localLookup.start(query, "", (reply, failure) -> {
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK || !historyOpen() || inspector != null
                || !edits.editing() || !range.equals(results.query())) return;
            for (var entry : reply.entries()) {
                if (!(entry instanceof Change change) || change.sequence() != point.sequence()) continue;
                results.focus(reply, cursor);
                highlighted = change;
                results.select(change);
                return;
            }
        });
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        if (editingSlice()) return super.keyPressed(event);
        if (event.key() == ReKey.ESCAPE && (containers.dismiss() || clearPlayer())) return true;
        if (historyOpen() && event.key() == ReKey.ESCAPE && !mapAreaDragging()) {
            if (event.repeat() || inspector != null && inspector.dismissDialog()) return true;
            if (times.isExpanded() || worlds.isExpanded() || causes.isExpanded()) {
                worldActions.closeExpandedDropdowns();
                filters.closeExpandedDropdowns();
                causeRow.closeExpandedDropdowns();
                return true;
            }
            back();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override void dismissMapContainer() { if (containers != null) containers.dismiss(); }

    @Override protected void inspectBlock(int x, int y, int z, String state, boolean exact) {
        if (suspended || recorded != null || edits != null && edits.historical(x, y, z) || !MapContainerInspection.supported(state)) return;
        if (!exact || liveServer.isBlank()) {
            super.inspectBlock(x, y, z, state, exact);
            return;
        }
        inspected = true;
        clearPlayer();
        containers.inspect(world, x, y, z);
    }

    private void back() {
        if (!historyOpen()) return;
        if (inspector != null) {
            if (!inspector.back()) returnToFeed();
        } else if (search != null) closeRoster();
        else if (selection != null) focusSelection(null);
        else if (!edits.busy()) hidePanel();
    }

    private RetraceScreen inspect() {
        ++epoch;
        discovering = false;
        discovery.cancel();
        timeline.pause();
        timeline.visible(false);
        session.camera = new InvestigationSession.Camera(width / 2f - panX, height / 2f - panY, zoomLevel, rows.getCurrentScrollOffset());
        inspector = new RetraceScreen(this, rows, manager, flow, world, (int) Math.floor(width / 2.0 - panX),
            (int) Math.floor(height / 2.0 - panY), this::returnToFeed);
        toolbar();
        return inspector;
    }

    private void exitInspector() {
        if (inspector == null) return;
        timeline.visible(true);
        inspector.dispose();
        inspector = null;
        toolbar();
    }

    private void returnToFeed() {
        if (!historyOpen()) return;
        if (search != null) {
            closeRoster();
            return;
        }
        var camera = session.camera;
        exitInspector();
        if (!supports(Action.INSPECT)) hidePanel();
        else if (dimension != null && results.query() != null) {
            showPage(camera == null ? 0 : camera.scroll());
            timeline.set(results, results.query().cut());
            timeline.visible(true);
        }
        else discover(true);
    }

    void glide(double x, double z, boolean zoom) {
        clearPlayer();
        isZoomingToMouse = false;
        if (zoom) targetZoomLevel = Math.min(maxZoom, Math.max(6f, targetZoomLevel));
        targetPanX = width * .5f - (float) x + (inset() - getTotalRightSidePanelWidth()) * .5f / targetZoomLevel;
        float scaleY = verticalScale() * targetZoomLevel / zoomLevel;
        targetPanY = height * .5f - (float) z + (mapTop() - getTotalBottomSidePanelHeight()) * .5f / Math.max(.01f, scaleY);
        FrameSchedule.animate();
    }

    void locate(int x, int z) {
        if (!historyOpen()) return;
        isZoomingToMouse = false;
        targetZoomLevel = Math.max(zoomLevel, 6);
        centerOn(x + .5 - inset() / (2 * targetZoomLevel), z + .5);
    }

    void openPlayer(Change change) {
        if (historyOpen() && admitted.getAsBoolean()) WorldHistoryNavigation.openPlayer(this, server, change.actorId(), name(change.actorId()), change.actorId() + ":retrace");
    }

    void openRecordings() {
        if (historyOpen() && admitted.getAsBoolean()) WorldHistoryNavigation.openPlayer(this, server, actor, name(actor), (actor == null ? "server" : actor) + ":recordings");
    }

    void replay(Change change, Cut source) {
        if (historyOpen() && admitted.getAsBoolean()) session.replay(this, new InvestigationSession.Evidence(source, change));
    }

    void at(Change change, Cut source, boolean section) {
        var valid = admitted;
        if (valid == null || !valid.getAsBoolean()) return;
        var event = new InvestigationSession.Evidence(source, change);
        session.select(event);
        if (section) {
            ScreenManager.getInstance().navigate(this, new RetraceScene(this, flow, source, change, valid));
            return;
        }
        if (inspector != null) returnToFeed();
        if (edits.editing() && selection.contains(change.x(), change.y(), change.z())) edits.seek(change, false);
        else timeline.choose(change, source);
    }

    void before(Change change) {
        if (inspector != null) returnToFeed();
        if (edits.editing() && selection.contains(change.x(), change.y(), change.z())) edits.seek(change, true);
        else timeline.before(change);
    }

    void date() {
        if (dimension == null || !supports(Action.RESOLVE)) return;
        inspect().date(dimension, area());
    }

    void view(Cut cut, long time) {
        if (!historyOpen() || !admitted.getAsBoolean() || !supports(Action.SURFACE)) return;
        if (inspector != null) returnToFeed();
        timeline.pause();
        if (edits.editing()) edits.seek(cut, time);
        else timeline.show(cut, time, null);
    }

    Request terrainRequest(Request resolve) {
        return supports(Action.SURFACE_SEEK) ? RecordedMap.seek(resolve, recorded, visibleArea()) : resolve;
    }

    void showMoment(Cut cut, RecordedMap.Frame frame) {
        if (recorded == null) {
            discovery.cancel();
            discovering = false;
            containers.dismiss();
            resetHeat();
            provider.setActive(false);
            recorded = new RecordedMap(flow, cut, admitted, dimension.scope());
            if (frame != null) recorded.present(frame);
            switchTerrain(recorded);
            displayedY = viewedHeight();
        } else if (frame != null) recorded.present(frame);
        else recorded.compare(cut);
    }

    private void updateSlice() {
        if (!Objects.equals(displayedY, viewedHeight())) {
            automaticSlice = false;
            clearLocate();
            displayedY = viewedHeight();
            updateStatus();
        }
        if (locating == null && !automaticSlice || !timeline.ready() || loadingMoment()) return;
        Change selected = timeline.selected();
        if (locating != null && selected != null && locating.sequence() == selected.sequence()) {
            int x = selected.x(), z = selected.z();
            if (locatedSurface == null) locatedSurface = recorded.loadedChunk(world, x >> 4, z >> 4);
            if (!locatedSurface.isDone()) return;
            var surface = locatedSurface.getNow(null);
            boolean buried = features().autoSlice && RecordedLayers.buried(surface, x, selected.y(), z);
            viewHeight(buried ? selected.y() : null);
            displayedY = viewedHeight();
            automaticSlice = displayedY != null;
            updateStatus();
        } else if (automaticSlice && selected != null && selected.y() > displayedY) {
            automaticSlice = false;
            viewHeight(null);
            displayedY = null;
            updateStatus();
        }
        clearLocate();
    }

    private void clearLocate() {
        locating = null;
        locatedSurface = null;
    }

    void cancelMoment() {
        clearLocate();
        if (recorded != null && recorded.comparing()) recorded.compare(recorded.cut);
    }

    void liveMap() {
        if (recorded == null) return;
        highlighted = null;
        results.select(null);
        recorded.switchTo(null);
        recorded = null;
        clearLocate();
        if (automaticSlice) viewHeight(null);
        automaticSlice = false;
        displayedY = null;
        provider.setActive(!suspended);
        switchTerrain(composition.source(server, world, provider));
        session.moment = null;
        heatDueAt = 1;
        revision = -1;
    }

    Cut recordedCut() { return recorded == null ? null : recorded.cut; }
    boolean loadingMoment() { return recorded != null && recorded.comparing(); }

    String terrainWarning() {
        if (recorded == null || dimension == null) return null;
        Bounds bounds = visibleArea();
        if (viewedHeight() != null) return recorded.layerWarning(viewedHeight(), bounds);
        return recorded.warning(bounds.minX() >> 4, bounds.minZ() >> 4, bounds.maxX() >> 4, bounds.maxZ() >> 4);
    }

    void momentChanged() {
        if (dimension == null || timeline == null || match == null || !historyOpen()) return;
        if (edits != null) edits.global(timeline.shown(), timeline.time());
        if (edits == null || !edits.editing()) {
            highlighted = timeline.selected();
            if (!timeline.playing()) followedSequence = -1;
            else if (followPlayback && features().terrain3d && highlighted != null && followedSequence != highlighted.sequence() && !isPanning) {
                followedSequence = highlighted.sequence();
                if (recorded != null) recorded.focus(highlighted.x() >> 4, highlighted.z() >> 4);
                glide(highlighted.x() + .5, highlighted.z() + .5, false);
            }
            if (section == 0 && results != null) results.select(highlighted);
        }
        heatToggle.setActive(recorded == null && heatAction() != null);
        invalidateScene();
        updateStatus();
    }

    void reviewLocal(Bounds bounds, Cut at, long time) {
        if (dimension == null || match == null || at == null || !at.sameWorld(dimension.cut()) || !supports(Action.REPAIR_SELECTION)) return;
        if (at.sequence() >= dimension.cut().sequence()) {
            new Notification("Rewind To An Earlier Change", Notification.Type.WARN);
            return;
        }
        var filter = new Filter(Math.max(match.first(), at.sequence() + 1), match.from(), match.until(), match.actor(),
            match.action(), match.cause(), match.transfer(), match.actorId());
        var query = new Request(playersOnly ? Action.PLAYER_ACTIVITY : Action.INSPECT, dimension.cut(), bounds, 0, 64, filter);
        inspect().preview(query, time);
    }

    Request globalRange(Request query) {
        if (selection == null) return query;
        return new Request(query.action(), query.cut(), heights(viewportScope ? lastViewport : dimension.scope()), 0, query.limit(), query.params());
    }

    boolean localFocus() { return edits != null && edits.editing(); }

    private static SquareButtonWidget icon(String image, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().imagePath(image).hint(hint).size(18, 18).entranceAnimation(false).onClick(run).build();
    }

    private static IconButton button(String image, String label, Runnable run) {
        return new IconButton.Builder().imagePath(image).label(label).size(100, 18)
            .entranceAnimation(false).onClick(run).build();
    }
}
