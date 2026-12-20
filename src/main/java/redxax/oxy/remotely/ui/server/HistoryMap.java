package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import redxax.oxy.remotely.ui.widgets.management.PlayerHeadButton;
import redxax.oxy.remotely.ui.widgets.management.ReplayScreen;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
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
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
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

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class HistoryMap extends ServerMap {
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.ENGLISH).withZone(ZoneId.systemDefault());
    private static final int PANEL_GAP = 2;
    private static final int ROW_HEIGHT = 28;
    private static final Player ALL = new Player(null, "All Players");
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
    private final List<Long> cursors = new ArrayList<>();
    private final MapAnnotations annotations = new MapAnnotations(this, this::mapPoint);
    private final LinkedHashMap<UUID, String> players = new LinkedHashMap<>();
    private final LinkedHashMap<Change, PlayerHeadButton> activity = new LinkedHashMap<>();
    private IconButton toggle;
    private SidePanel panel;
    private Container rows;
    private RowWidget header;
    private RowWidget filters, shortcuts;
    private SquareButtonWidget back, refresh, tools, close, inspectArea;
    private IconButton playerButton, feed, compare, transfers;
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
    private Reply page;
    private long epoch, refreshAt, heatDueAt, nextHeatAt, jump, pendingUntil, roster = -1;
    private float savedScroll, savedZoom, savedX, savedZ, rosterScroll;
    private boolean restoreLocation;
    private double pressX, pressY;
    private boolean pressed, suspended, discovering, querying;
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

    void showHistory(UUID player) {
        viewport().camera(null);
        pendingUntil = System.currentTimeMillis() + 10_000;
        actor = player;
        if (historyOpen()) {
            selection = null;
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
        } else annotations.passive(mapRenderer(), screenBounds(), viewedHeight());
        super.render(context, mouseX, mouseY, delta);
    }

    @Override protected boolean mapOverlayEnabled() { return !historyOpen() && super.mapOverlayEnabled(); }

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
        if (inspector == null && roster != manager.getPlayerTrackingSnapshotRevision(liveServer)) updatePlayers();
        updateHeatViewport(now);
        if (inspector != null || search != null || discovering || querying || cursors.size() > 1 || activityAction() == Action.INSPECT) return;
        if (now >= refreshAt) {
            if (isPanning || page != null && rows.getCurrentScrollOffset() != 0 || times.isExpanded() || worlds.isExpanded()
                || heat != null && !heat.complete && !heat.failed) refreshAt = now + 1200;
            else discover(false);
        }
        FrameSchedule.deadline(refreshAt);
    }

    private void openPanel() {
        clearPanelContent();
        if (panel == null) createHistoryPanel();
        ReSyncFlowClient source = flow;
        int generation = source.collaborationGeneration();
        Set<Action> grants = source.retraceActions();
        admitted = () -> manager.existingFlowClient(liveServer) == source && generation == source.collaborationGeneration()
            && source.retraceActions().containsAll(grants);
        if (!supports(Action.TRANSFERS)) action = null;
        changeTypes.setOptions(supports(Action.TRANSFERS) ? List.of("All Changes", "Blocks", "Items") : List.of("All Changes", "Blocks"));
        changeTypes.setCurrentIndex(action == null ? 0 : action == Retrace.BLOCK_CHANGE ? 1 : 2);
        playerButton.setActive(supports(Action.INSPECT));
        if (!world.equals(worlds.getSelectedItem())) {
            var options = new ArrayList<>(worlds.getItems());
            if (!options.contains(world)) options.addFirst(world);
            worlds.setItems(options, world);
        }
        rows = panel.container();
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
            .minWidth(208).maxWidth(470).maxWidthRatio(52).width(310)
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
        refresh = icon("reload.png", "Refresh History", () -> discover(true));
        tools = icon("settings.png", "History Settings", () -> {
            if (historyOpen()) inspect().tools(dimension);
        });
        close = icon("close.png", "Close History", this::hidePanel);
        playerButton = button("person.png", ALL.name(), this::openRoster);
        feed = button("history.png", "Activity", this::returnToFeed);
        times = new DropDownWidget.Builder<>(PERIODS).displayFunction(Period::label).selectedItem(period).size(90, 20)
            .entranceAnimation(false).onSelectionChanged(selected -> {
                if (!historyOpen() || selected == null || period.equals(selected)) return;
                period = selected;
                filterChanged();
            }).build();
        changeTypes = new TabSwitchWidget.Builder().options(List.of("All Changes", "Blocks")).size(292, 18).entranceAnimation(false)
            .onChange(index -> {
                if (!historyOpen()) return;
                Integer chosen = index == 0 ? null : Retrace.BLOCK_CHANGE;
                if (Objects.equals(action, chosen)) return;
                action = chosen;
                filterChanged();
            }).build();
        filters = new RowWidget.Builder().padding(4).size(292, 20).addWidget(playerButton, times).build();
        filters.setFixedWidth(times, () -> Math.min(93, filters.getWidth() / 2));
        inspectArea = icon("search.png", "Inspect Selected Area", () -> openSelection(Action.INSPECT));
        compare = button("copy.png", "Compare", () -> openSelection(Action.COMPARE));
        transfers = button("item.png", "Transfers", () -> openSelection(Action.TRANSFERS));
        compare.setHint("Compare Recorded Moments In The Map Area");
        transfers.setHint("Inspect Item Transfers In The Map Area");
        shortcuts = new RowWidget.Builder().padding(4).size(292, 20).build();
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

    private void toolbar() {
        if (inspector != null || search != null) header.setWidgets(List.of(back, feed, close));
        else if (selection == null) header.setWidgets(List.of(worlds, refresh, tools));
        else header.setWidgets(List.of(back, worlds, refresh, tools));
        if (inspector != null) return;
        List<AnimatedWidget> actions = new ArrayList<>();
        if (selection != null && supports(Action.INSPECT)) actions.add(inspectArea);
        if (supports(Action.COMPARE) && supports(Action.RESOLVE)) actions.add(compare);
        if (supports(Action.TRANSFERS)) actions.add(transfers);
        shortcuts.setWidgets(actions);
        for (var widget : actions) widget.setActive(dimension != null);
    }

    private void switchWorld(String name) {
        if (!historyOpen() || name == null || world.equals(name)) return;
        worlds.setItems(List.copyOf(worlds.getItems()), world);
        WorldHistoryNavigation.openHistoryDimension(this, server, name, manager, liveServer, composition, actor);
    }

    @Override void displayDimension(String name, PlayerManagementScreen.WorldMapComposition next) {
        containers.dismiss();
        switchMap(next.source(server, name, provider), name);
        world = name;
        composition = next;
        ++jump;
        ++epoch;
        pressed = discovering = querying = false;
        if (!historyOpen()) return;
        exitInspector();
        dimension = null;
        selection = null;
        page = null;
        match = null;
        cursors.clear();
        activity.clear();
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
        playerButton.setMessage(actor == null ? ALL.name() : name(actor));
        playerButton.setHint("Filter Activity By Player");
    }

    private void openRoster() {
        if (!historyOpen() || search != null) return;
        rosterScroll = rows.getCurrentScrollOffset();
        rosterList = new VirtualizedListWidget(ROW_HEIGHT, 3, 2, rows.scrollController());
        search = new TextInputWidget.Builder().placeholder("Search Players").size(180, 20).maxLength(64).entranceAnimation(false)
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
        return player.id() == null || player.name().toLowerCase(Locale.ROOT).contains(text);
    }

    private static String rosterKey(Player player) {
        return player.id() == null ? "all" : player.id().toString();
    }

    private PlayerHeadButton rosterRow(Player player) {
        var row = new PlayerHeadButton(player.name(), List.of(), () -> {
            if (!historyOpen()) return;
            if (Objects.equals(actor, player.id())) {
                closeRoster();
                return;
            }
            actor = player.id();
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
        if (Objects.equals(actor, player.id())) row.setAccent(ThemeManager.getAccent("calm"));
    }

    private void closeRoster() {
        if (!historyOpen() || search == null) return;
        search = null;
        rosterList = null;
        rosterPlayers = List.of();
        toolbar();
        if (page == null) {
            notice("Loading History", world);
            if (!discovering && !querying) discover(true);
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
            ? "" : dossier.getPlayerName();
    }

    private void hidePanel() {
        if (!historyOpen()) return;
        admitted = null;
        if (inspector != null) inspector.dispose();
        inspector = null;
        restoreLocation = false;
        ++epoch;
        ++jump;
        resetHeat();
        if (rosterWatch != null) try { rosterWatch.close(); } catch (Exception ignored) {}
        rosterWatch = null;
        roster = -1;
        var focused = getFocusedWidget();
        if (containsWidget(rows, focused) || containsWidget(panel.toolbar(), focused)) setFocusedWidget(null);
        panel.toolbar().setActive(false);
        panel.collapse(false);
        toggle.setAccent(ThemeManager.getDefaultAccent());
        discovering = querying = pressed = false;
        dimension = null;
        selection = null;
        match = null;
        cursors.clear();
        players.clear();
        activity.clear();
        page = null;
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
        annotations.close();
        provider.setActive(false);
        containers.dismiss();
        ++jump;
        super.onSuspended();
    }

    @Override public void onResumed() {
        provider.setActive(true);
        super.onResumed();
        suspended = false;
        if (historyOpen() && admitted.getAsBoolean() && heat != null && !heat.complete && !heat.failed) readHeat(heat);
    }

    @Override public void removed() {
        containers.dismiss();
        release();
        annotations.close();
        removeSidePanel(panel);
        panel = null;
        provider.close();
        super.removed();
    }

    private void filterChanged() {
        if (!historyOpen() || !supports(Action.INSPECT)) return;
        page = null;
        match = null;
        resetHeat();
        toolbar();
        notice("Loading Changes", actor == null ? "All Players" : name(actor));
        if (dimension == null) discover(true);
        else reload(dimension, true);
    }

    private void discover(boolean manual) {
        if (!historyOpen()) return;
        long ticket = ++epoch;
        discovering = true;
        querying = false;
        refreshAt = System.currentTimeMillis() + 1200;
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
                page = null;
                toolbar();
                notice("No Recorded Activity", "Choose A World Or Refresh After A Change");
            } else if (manual || !next.equals(dimension) || match == null || page == null || heat != null && heat.failed
                || period.duration != 0 && System.currentTimeMillis() - period.duration - match.from() >= 30_000) {
                if (!manual && page != null && (search != null || rows.getCurrentScrollOffset() != 0 || times.isExpanded() || worlds.isExpanded())) return;
                reload(next, manual);
            }
        });
    }

    private void reload(Dimension next, boolean manual) {
        if (dimension != null && !dimension.cut().sameWorld(next.cut())) {
            selection = null;
            resetHeat();
            page = null;
            toolbar();
        }
        if (manual && heat != null && heat.failed) resetHeat();
        dimension = next;
        toolbar();
        long from = period.duration == 0 ? Long.MIN_VALUE : System.currentTimeMillis() - period.duration;
        if (!manual && match != null && period.duration != 0 && from - match.from() < 30_000) from = match.from();
        match = new Filter(next.earliest(), from, Long.MAX_VALUE, 0, action, null, null, actor);
        query(0, manual);
        updateHeat();
    }

    private void request(Request request, long ticket, Consumer<Reply> done) {
        flow.retrace(request).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (ticket != epoch || !historyOpen() || !admitted.getAsBoolean()) return;
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK) {
                discovering = querying = false;
                refreshAt = System.currentTimeMillis() + 10_000;
                if (page != null && (dimension == null || !page.cut().equals(dimension.cut()))) page = null;
                if (page == null) notice("History Unavailable", reply == null ? "Refresh To Try Again" : reply.message());
                else if (status != null) status.setDescription("Could Not Update • Refresh To Retry");
                return;
            }
            done.accept(reply);
        }));
    }

    private Bounds area() {
        if (selection != null) return selection;
        if (activityAction() != Action.INSPECT) return dimension.scope();
        double[] center = screenToWorld((width + inset()) * .5, height * .5);
        int x = (int) Math.floor(center[0]), z = (int) Math.floor(center[1]);
        return clipped(x - 32, z - 32, x + 32, z + 32);
    }

    private Bounds clipped(int minX, int minZ, int maxX, int maxZ) {
        Bounds b = dimension.scope();
        return new Bounds(Math.clamp(minX, b.minX(), b.maxX()), b.minY(), Math.clamp(minZ, b.minZ(), b.maxZ()),
            Math.clamp(maxX, b.minX(), b.maxX()), b.maxY(), Math.clamp(maxZ, b.minZ(), b.maxZ()));
    }

    private Bounds visibleArea() {
        double[] a = mapPoint(inset(), mapTop()), b = mapPoint(width, height);
        return clipped((int) Math.floor(Math.min(a[0], b[0])), (int) Math.floor(Math.min(a[1], b[1])),
            (int) Math.floor(Math.max(a[0], b[0])), (int) Math.floor(Math.max(a[1], b[1])));
    }

    private void openSelection(Action action) {
        if (!historyOpen() || dimension == null || match == null || !supports(action)) return;
        Bounds bounds = selection == null ? visibleArea() : selection;
        var details = inspect();
        switch (action) {
            case COMPARE -> details.compare(dimension, bounds);
            case TRANSFERS -> details.transfers(dimension, bounds, match);
            case INSPECT -> details.inspectActivity(new Request(Action.INSPECT, dimension.cut(), bounds, 0, 64, match));
            default -> throw new IllegalArgumentException("Invalid History Action");
        }
    }

    private Action activityAction() {
        if (supports(Action.PLAYER_ACTIVITY)) return Action.PLAYER_ACTIVITY;
        return supports(Action.ACTIVITY) ? Action.ACTIVITY : Action.INSPECT;
    }

    private void query(long after, boolean reset) {
        if (!historyOpen()) return;
        discovering = false;
        querying = true;
        refreshAt = System.currentTimeMillis() + 1200;
        long ticket = ++epoch;
        readPage(new Request(activityAction(), dimension.cut(), area(), after, 64, match), ticket, after, reset, 0, Coverage.EMPTY);
    }

    private void readPage(Request query, long ticket, long after, boolean reset, int skipped, Coverage prior) {
        request(query, ticket, result -> {
            Coverage coverage = prior == Coverage.GAP || result.coverage() == Coverage.GAP ? Coverage.GAP
                : prior == Coverage.HIDDEN ? Coverage.HIDDEN : result.coverage();
            List<Retrace.Entry> entries = RetraceScreen.playerEvents(result);
            if (entries.isEmpty() && result.next() != 0 && skipped < 12) {
                readPage(new Request(query.action(), query.cut(), query.bounds(), result.next(), query.limit(), query.params()),
                    ticket, after, reset, skipped + 1, coverage);
                return;
            }
            Reply reply = coverage == result.coverage() && entries.equals(result.entries()) ? result : new Reply(result.action(), result.cut(), result.status(),
                coverage, result.next(), result.message(), entries);
            querying = false;
            if (after == 0) cursors.clear();
            if (cursors.size() > 1 && cursors.get(cursors.size() - 2) == after) cursors.removeLast();
            else cursors.add(after);
            if (!reset && page != null && page.entries().equals(reply.entries()) && page.coverage() == reply.coverage()
                && (page.next() == 0) == (reply.next() == 0)) {
                page = reply;
                return;
            }
            page = reply;
            showPage(reset ? 0 : rows.getCurrentScrollOffset());
        });
    }

    private List<AnimatedWidget> activityControls() {
        List<AnimatedWidget> content = new ArrayList<>();
        if (supports(Action.INSPECT)) {
            content.add(filters);
            content.add(changeTypes);
        }
        if (!shortcuts.getWidgets().isEmpty()) content.add(shortcuts);
        content.add(status);
        return content;
    }

    private void showPage(float scroll) {
        if (search != null || inspector != null) return;
        toolbar();
        updateStatus();
        List<AnimatedWidget> content = activityControls();
        if (cursors.size() > 1) content.add(button("goback.png", page.action() != Action.INSPECT ? "Newer Changes" : "Previous Page", () -> {
            if (!querying && !discovering) query(cursors.get(cursors.size() - 2), true);
        }));
        if (page.entries().isEmpty() && page.next() == 0 && (page.coverage() == Coverage.EMPTY || page.coverage() == Coverage.COMPLETE)) {
            var empty = new MountableButtonWidget.Builder("No Matching Changes").description("Try Another Player Or Time")
                .richText(false).entranceAnimation(false).build();
            empty.setHeight(28);
            empty.setClickableSurface(false);
            content.add(empty);
        }
        var next = new LinkedHashMap<Change, PlayerHeadButton>();
        for (var entry : page.entries()) {
            Change change = (Change) entry;
            PlayerHeadButton row = activity.get(change);
            if (row == null) row = activityRow(change);
            next.put(change, row);
            content.add(row);
        }
        activity.clear();
        activity.putAll(next);
        if (page.next() != 0) content.add(button("goforward.png", page.entries().isEmpty() ? "Continue Search" : page.action() != Action.INSPECT ? "Older Changes" : "Next Page", () -> {
            if (!querying && !discovering) query(page.next(), true);
        }));
        rows.replaceWidgets(content, true);
        rows.setScrollOffset(scroll);
    }

    private PlayerHeadButton activityRow(Change change) {
        UUID id = change.actorId();
        String who = knownName(id);
        if (who.isBlank() && change.item() == null) who = name(id);
        boolean known = !who.isBlank();
        if (id != null && known) players.putIfAbsent(id, who);
        String label = (known ? who : "Unknown Player") + " • " + RetraceScreen.headline(change);
        String location = change.x() + ", " + change.y() + ", " + change.z();
        String time = CLOCK.format(Instant.ofEpochMilli(change.time()));
        var mounted = new ArrayList<AnimatedWidget>(2);
        var model = HistoryItemIcon.resolve(liveServer, RetraceScreen.changeModel(change));
        if (model != null) mounted.add(HistoryItemIcon.framed(model));
        mounted.add(icon("map.png", "Locate " + location, () -> locate(change.x(), change.z())));
        var row = new PlayerHeadButton(label, mounted, () -> {
            if (page == null) return;
            Cut source = page.cut();
            var details = inspect();
            restoreLocation = true;
            locate(change.x(), change.z());
            details.evidence(source, change);
        });
        row.entranceAnimationEnabled = false;
        row.setHeight(ROW_HEIGHT);
        row.setRichText(false);
        row.setDescription(time + "   " + location);
        if (id != null && known) row.setHead(who, id);
        else row.setIcon(Identifier.icon("steve.png"));
        String preview = RetraceScreen.summary(change, page.cut(), this::knownName);
        row.setHint(label + "\n" + location + " • " + RetraceScreen.when(change.time()) + (preview.isBlank() ? "" : "\n" + preview));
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

    private void updateStatus() {
        if (status == null || page == null || inspector != null || search != null) return;
        String label = activityAction() == Action.INSPECT ? "Nearby Player Activity" : "Player Activity";
        if (selection != null) label = selection.minX() == selection.maxX() && selection.minZ() == selection.maxZ()
            ? "Column " + selection.minX() + ", " + selection.minZ()
            : "Area " + selection.minX() + ", " + selection.minZ() + " to " + selection.maxX() + ", " + selection.maxZ();
        Action heatmap = heatAction();
        String detail = actor == null && (supports(Action.HEATMAP_FINE) || supports(Action.HEATMAP))
            ? "Select A Player To See The Heatmap" : "Heatmap Requires Updated ReSync";
        if (heatmap != null) {
            if (heat == null) detail = "Loading Heatmap";
            else if (heat.failed) detail = "Heatmap Unavailable • Refresh To Retry";
            else detail = heat.total + (heat.total == 1 ? " Change" : " Changes") + " On Heatmap" + (heat.complete ? "" : " • Loading");
        }
        if (page.coverage() == Coverage.GAP || heat != null && heat.gap) detail = "Partial History • " + detail;
        else if (page.coverage() == Coverage.HIDDEN || heat != null && heat.hidden) detail = "Limited Access • " + detail;
        else if (page.coverage() == Coverage.UNSEEN) detail = "No Recording In This Area";
        status.setName(label);
        status.setDescription(detail);
        String controls = heatmap == null ? "" : "Violet To Pale Yellow • Fewer To More Changes\nClick A Hotspot To Inspect Its Changes\n";
        status.setHint(controls + "Shift-Drag To Select An Area\n" + detail);
    }

    private int inset() {
        return panel == null ? 0 : Math.round(panel.getAnimatedWidth());
    }

    private Action heatAction() {
        if (supports(Action.PLAYER_HEATMAP)) return Action.PLAYER_HEATMAP;
        if (actor == null) return null;
        if (supports(Action.HEATMAP_FINE)) return Action.HEATMAP_FINE;
        return supports(Action.HEATMAP) ? Action.HEATMAP : null;
    }

    private void resetHeat() {
        heat = heatInFlight = null;
        heatDisplay = null;
        heatDueAt = nextHeatAt = 0;
        clearHeatmap();
    }

    private void updateHeatViewport(long now) {
        if (dimension == null || match == null || suspended || heatAction() == null) return;
        WorldViewport viewport = super.worldViewport(List.of());
        int w = width - inset();
        if (viewport.targetX() != lastX || viewport.targetY() != lastY || viewport.targetZoom() != lastZoom
                || lastWidth != w || lastHeight != height) {
            lastX = viewport.targetX();
            lastY = viewport.targetY();
            lastZoom = viewport.targetZoom();
            lastWidth = w;
            lastHeight = height;
            heatDueAt = Math.max(now, nextHeatAt);
        }
        if (heatDueAt == 0) return;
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
        if (match == null || action == null || width <= inset || height <= 0) return;
        double halfX = width * .5, halfZ = height * .5, zoom = viewport.targetZoom();
        Bounds scope = dimension.scope();
        int left = Math.max(scope.minX(), (int) Math.floor(viewport.targetX() + (inset - halfX) / zoom));
        double reach = terrainReach(halfZ, zoom);
        int top = Math.max(scope.minZ(), (int) Math.floor(viewport.targetY() - reach));
        int right = Math.min(scope.maxX(), (int) Math.floor(viewport.targetX() + halfX / zoom));
        int bottom = Math.min(scope.maxZ(), (int) Math.floor(viewport.targetY() + reach));
        if (right < left || bottom < top) return;
        var grid = HistoryHeat.Grid.visible(left, top, right, bottom, action);
        if (heat != null && heat.compatible(dimension, match, action) && heat.grid.covers(grid)) {
            if (heat.dimension.equals(dimension) && !heat.failed) return;
            grid = heat.grid;
        }
        if (heatDisplay != null && !heatDisplay.source.compatible(dimension, match, action)) {
            heatDisplay = null;
            clearHeatmap();
        }
        heat = new HistoryHeat(grid, action, dimension, match, heat);
        nextHeatAt = now + 80;
        readHeat(heat);
        updateStatus();
    }

    private void readHeat(HistoryHeat source) {
        if (suspended || heatInFlight != null || source == null || source.complete || source.failed) return;
        heatInFlight = source;
        flow.retrace(source.request()).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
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
            if (source.complete || heatDisplay == null && source.total > 0) {
                publishHeat(source);
                updateStatus();
            }
            readHeat(source);
        }));
    }

    private void publishHeat(HistoryHeat source) {
        var grid = source.grid;
        if (heatDisplay == null || !grid.equals(heatDisplay.source.grid) || !Arrays.equals(source.counts, heatDisplay.counts))
            heatmap(grid.x(), grid.z(), grid.size(), grid.width(), grid.height(), source.counts);
        heatDisplay = new HeatDisplay(source, source.complete ? source.counts : source.counts.clone());
    }

    @Override protected String mapHint(int x, int z) {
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

        annotations.draw(context);
    @Override protected boolean pickingLocation() {
        return historyOpen() && search == null && supports(Action.INSPECT);
    }

    @Override protected boolean selectingMapArea() {
        return pickingLocation() && dimension != null && match != null;
    }

    @Override protected void mapAreaSelected(int minX, int minZ, int maxX, int maxZ) {
        if (!selectingMapArea()) return;
        Bounds scope = dimension.scope();
        if (maxX < scope.minX() || minX > scope.maxX() || maxZ < scope.minZ() || minZ > scope.maxZ()) return;
        select(clipped(minX, minZ, maxX, maxZ));
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        pressed = false;
        boolean inside = historyOpen() && overMapControl(event.x(), event.y());
        boolean pick = pickingLocation() && dimension != null && match != null && !inside && !event.modifiers().shift()
        if (viewport().camera() == null && !overMapControl(event.x(), event.y()) && annotations.click(event)) return true;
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
        boolean handled = super.mouseReleased(event);
        if (click && selectingMapArea()) {
            double[] point = mapPoint(event.x(), event.y());
            pick((int) Math.floor(point[0]), (int) Math.floor(point[1]));
        }
        return handled || click;
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        return closingPanelCovers(event.x(), event.y()) || super.mouseScrolled(event);
    }

    private boolean closingPanelCovers(double x, double y) {
        if (historyOpen() || panelExtent() <= 1) return false;
        if (panel.isSheet()) return y >= height - panel.getAnimatedHeight();
        return x >= 0 && x < panel.getAnimatedWidth() && y >= panelTop && y <= panelBottom;
    }

    private void pick(int x, int z) {
        Bounds b = dimension.scope();
        if (!b.contains(x, b.minY(), z)) return;
        int step = heatDisplay != null && heatDisplay.count(x, z) > 0 ? heatDisplay.source.grid.size() : 1;
        int left = Math.floorDiv(x, step) * step, top = Math.floorDiv(z, step) * step;
        select(clipped(left, top, left + step - 1, top + step - 1));
    }

    private void select(Bounds bounds) {
        exitInspector();
        selection = bounds;
        toolbar();
        page = null;
        notice("Loading Activity", "Selected Area");
        query(0, true);
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        if (event.key() == ReKey.ESCAPE && containers.dismiss()) return true;
        if (historyOpen() && event.key() == ReKey.ESCAPE && !mapAreaDragging()) {
            if (event.repeat() || inspector != null && inspector.dismissDialog()) return true;
            if (times.isExpanded() || worlds.isExpanded()) {
                header.closeExpandedDropdowns();
                filters.closeExpandedDropdowns();
                return true;
            }
            back();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override protected void inspectBlock(int x, int y, int z, String state, boolean exact) {
        if (suspended || !MapContainerInspection.supported(state)) return;
        if (!exact || liveServer.isBlank()) {
            super.inspectBlock(x, y, z, state, exact);
            return;
        }
        containers.inspect(world, x, y, z);
    }

    private void back() {
        if (!historyOpen()) return;
        if (inspector != null) {
            if (!inspector.back()) returnToFeed();
        } else if (search != null) closeRoster();
        else if (selection != null) {
            selection = null;
            toolbar();
            page = null;
            notice("Loading Changes", world);
            query(0, true);
        } else hidePanel();
    }

    private RetraceScreen inspect() {
        ++epoch;
        querying = discovering = false;
        savedScroll = rows.getCurrentScrollOffset();
        savedZoom = zoomLevel;
        savedX = width / 2f - panX;
        savedZ = height / 2f - panY;
        restoreLocation = false;
        inspector = new RetraceScreen(this, rows, manager, flow, world, (int) Math.floor(width / 2.0 - panX),
            (int) Math.floor(height / 2.0 - panY), this::returnToFeed);
        toolbar();
        return inspector;
    }

    private void exitInspector() {
        if (inspector == null) return;
        ++jump;
        inspector.dispose();
        inspector = null;
        restoreLocation = false;
        toolbar();
    }

    private void returnToFeed() {
        if (!historyOpen()) return;
        if (search != null) {
            closeRoster();
            return;
        }
        if (restoreLocation) {
            isZoomingToMouse = false;
            zoomLevel = targetZoomLevel = savedZoom;
            centerOn(savedX, savedZ);
        }
        exitInspector();
        if (!supports(Action.INSPECT)) hidePanel();
        else if (page != null) showPage(savedScroll);
        else discover(true);
    }

    void locate(int x, int z) {
        if (!historyOpen()) return;
        isZoomingToMouse = false;
        targetZoomLevel = Math.max(zoomLevel, 6);
        centerOn(x + .5 - inset() / (2 * targetZoomLevel), z + .5);
    }

    void openPlayer(Change change) {
        if (historyOpen() && admitted.getAsBoolean()) WorldHistoryNavigation.openPlayer(this, server, change.actorId(), name(change.actorId()));
    }

    void openRecordings() {
        if (historyOpen() && admitted.getAsBoolean()) WorldHistoryNavigation.openPlayer(this, server, null, "", "server:recordings");
    }

    void replay(Change change, Cut source) {
        if (historyOpen() && admitted.getAsBoolean() && ReplayScreen.canFind(flow)) ScreenManager.getInstance().navigate(this,
            new ReplayScreen(this, flow, new ReplayScreen.Moment(change.actorId(), null, change.time(), source)));
    }

    void at(Change change, Cut source, boolean section) {
        var valid = admitted;
        if (valid == null || !valid.getAsBoolean()) return;
        if (section) {
            ScreenManager.getInstance().navigate(this, new RetraceScene(this, flow, source, change, valid));
            return;
        }
        Bounds block = new Bounds(change.x(), change.y(), change.z(), change.x(), change.y(), change.z());
        var filter = new Filter(change.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null);
        long ticket = ++jump;
        flow.retrace(new Request(Action.RESOLVE, source, block, 0, 1, filter)).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (ticket != jump || !valid.getAsBoolean() || suspended) return;
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK || reply.entries().isEmpty()) {
                new Notification("Recorded Moment Unavailable", Notification.Type.ERROR);
                return;
            }
            Cut cut = ((Dimension) reply.entries().getFirst()).cut();
            ScreenManager.getInstance().navigate(this, new RetraceMap(this, flow, cut, null, change.x(), change.z(), valid, change.time()));
        }));
    }

    private static SquareButtonWidget icon(String image, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().imagePath(image).hint(hint).size(18, 18).entranceAnimation(false).onClick(run).build();
    }

    private static IconButton button(String image, String label, Runnable run) {
        return new IconButton.Builder().imagePath(image).label(label).size(20, 20).autoWidthOnTextChange(true)
            .entranceAnimation(false).onClick(run).build();
    }
}
