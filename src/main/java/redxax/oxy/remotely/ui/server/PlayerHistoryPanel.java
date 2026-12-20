package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.ui.widgets.management.CaptureSettingsEditor;
import redxax.oxy.remotely.ui.widgets.management.ReplayScreen;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TabSwitchWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Request;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class PlayerHistoryPanel {
    private final PlayerManagementScreen screen;
    private final Container rows;
    private final Map<String, Dimension> dimensions = new LinkedHashMap<>();
    private final MountableButtonWidget status = PlayerManagementScreen.line("Recorded Changes", "", "history.png");
    private InvestigationSession session;
    private InvestigationSession.Read discovery;
    private HistoryFeed feed;
    private UUID player;
    private Dimension dimension;
    private String world;
    private Integer type;
    private String text = "";
    private TextInputWidget input;
    private DropDownWidget<String> worlds;
    private long revision, due, nextRefresh;
    private boolean active, discovering;
    private InvestigationSession.Evidence selection;

    PlayerHistoryPanel(PlayerManagementScreen screen, Container rows) {
        this.screen = screen;
        this.rows = rows;
        status.setClickableSurface(false);
    }

    private ReSyncFlowClient source() {
        var client = RemotelyClient.INSTANCE;
        String id = screen.controller.getReSyncServerId();
        return client == null || id == null || id.isBlank() ? null : client.getFlowManager().existingFlowClient(id);
    }

    void update(UUID player, boolean active) {
        if (!active && !this.active) return;
        this.active = active;
        var source = source();
        if (session != null && !session.valid(source)) close();
        this.active = active;
        if (!active) return;
        if (source == null || !source.retraceActions().contains(Action.DISCOVER)) {
            if (rows.widgetSnapshot().isEmpty()) rows.addWidget(PlayerManagementScreen.line("Retrace Unavailable", "Connect To ReSync With History Access", "history.png"));
            return;
        }
        if (session == null) {
            session = InvestigationSession.acquire(source);
            discovery = session.new Read();
            feed = new HistoryFeed(session, rows, this::row, this::progress);
            this.player = player;
            if (session.dimension != null) world = session.dimension.cut().dimension();
            if (session.filter != null) type = session.filter.action();
            refresh();
            return;
        }
        if (!Objects.equals(player, this.player)) {
            this.player = player;
            if (!discovering) show();
            return;
        }
        if (discovering) return;
        if (!Objects.equals(selection, session.selected)) {
            if (session.selected != null && dimensions.containsKey(session.selected.source().dimension())) world = session.selected.source().dimension();
            show();
            return;
        }
        long now = System.currentTimeMillis();
        if (due != 0) {
            if (now >= due) search();
        } else if (now >= nextRefresh && (revision < 0 || revision != source.retraceRevision()) && !feed.loading() && feed.atStart()
                && (input == null || !input.isFocused()) && (worlds == null || !worlds.isExpanded())) refresh(false);
        else if (dimension != null) feed.update();
    }

    void refresh() {
        refresh(true);
    }

    private void refresh(boolean manual) {
        if (session == null || !session.valid(source())) return;
        feed.cancel();
        revision = session.flow.retraceRevision();
        nextRefresh = System.currentTimeMillis() + (revision < 0 ? 10_000 : 1500);
        discovering = true;
        dimensions.clear();
        if (dimension == null) rows.replaceWidgets(List.of(PlayerManagementScreen.line("Searching History", "", "history.png")), false);
        discover(0, manual, player);
    }

    private void discover(long after, boolean manual, UUID actor) {
        discovery.start(new Request(Action.DISCOVER, null, null, after, 64, new Retrace.Read()), "", (reply, failure) -> {
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK) {
                discovering = false;
                dimension = null;
                rows.replaceWidgets(List.of(PlayerManagementScreen.line(InvestigationSession.failure(reply), "Refresh To Retry", "history.png")), false);
                return;
            }
            for (var entry : reply.entries()) {
                Dimension value = (Dimension) entry;
                dimensions.putIfAbsent(value.cut().dimension(), value);
            }
            if (reply.next() != 0) discover(reply.next(), manual, actor);
            else {
                discovering = false;
                var next = dimensions.get(world);
                if (!manual && next != null && dimension != null && next.cut().sameWorld(dimension.cut()) && Objects.equals(actor, player)
                        && worlds != null && worlds.getItems().equals(List.copyOf(dimensions.keySet())) && Objects.equals(selection, session.selected)) {
                    dimension = next;
                    if (due == 0) search(false);
                } else show();
            }
        });
    }

    private void show() {
        if (session == null) return;
        var flow = session.flow;
        var content = new ArrayList<AnimatedWidget>();
        var controls = new ArrayList<AnimatedWidget>();
        if (CaptureSettingsEditor.available(flow)) controls.add(button("ReSync Settings", "settings.png", () -> CaptureSettingsEditor.open(screen, flow, player)));
        if (ReplayScreen.canFind(flow)) controls.add(button("Recordings", "video.png", () -> screen.navigateRoute((player == null ? "server" : player) + ":recordings")));
        if (!controls.isEmpty()) content.add(new RowWidget.Builder().size(250, 22).padding(4).addWidget(controls.toArray(AnimatedWidget[]::new)).build());
        float scroll = rows.getCurrentScrollOffset();
        boolean preserve = !Objects.equals(selection, session.selected);
        selection = session.selected;
        dimension = dimensions.get(world);
        if (dimension == null && !dimensions.isEmpty()) {
            world = dimensions.keySet().iterator().next();
            dimension = dimensions.get(world);
        }
        if (dimension == null || !flow.retraceActions().contains(Action.INSPECT)) {
            content.add(PlayerManagementScreen.line(dimension == null ? "No Recorded Activity" : "History Access Required", "", "history.png"));
            rows.replaceWidgets(content, false);
            return;
        }
        worlds = new DropDownWidget.Builder<>(List.copyOf(dimensions.keySet())).selectedItem(world).size(100, 20)
            .displayFunction(value -> value).entranceAnimation(false).onSelectionChanged(value -> {
                if (value == null || value.equals(world)) return;
                world = value;
                show();
            }).build();
        var map = button("Inspect Changes", "map.png", () -> open(null));
        content.add(new RowWidget.Builder().size(250, 22).padding(4).addWidget(worlds, map).build());
        var transfers = flow.retraceActions().contains(Action.TRANSFERS);
        if (!transfers && Objects.equals(type, Retrace.ITEM_TRANSFER)) type = null;
        var types = new TabSwitchWidget.Builder().size(250, 20).options(transfers ? List.of("All Changes", "Blocks", "Items") : List.of("All Changes", "Blocks"))
            .currentIndex(type == null ? 0 : type == Retrace.ITEM_TRANSFER ? 2 : 1).onChange(index -> {
                type = index == 0 ? null : Integer.valueOf(index == 1 ? Retrace.BLOCK_CHANGE : Retrace.ITEM_TRANSFER);
                search();
            }).build();
        content.add(types);
        input = new TextInputWidget.Builder().size(250, 20).placeholder("Search Recorded Changes").maxLength(100).text(text)
            .onChange(value -> {
                text = value;
                due = System.currentTimeMillis() + 220;
                feed.cancel();
                feed.widget().setVisible(false);
                status.setDescription("Searching");
            }).build();
        content.add(input);
        if (selection != null && selection.source().sameWorld(dimension.cut()) && selection.change().sequence() >= dimension.earliest()
                && selection.change().sequence() <= dimension.cut().sequence() && (player == null || player.equals(selection.player()))) {
            content.add(eventRow(selection, "Selected • "));
        }
        content.add(status);
        content.add(feed.widget());
        rows.replaceWidgets(content, false);
        if (preserve && !feed.failed() && feed.query() != null && feed.query().equals(query())) rows.setScrollOffset(scroll);
        else search();
    }

    private void search() {
        search(true);
    }

    private void search(boolean manual) {
        due = 0;
        if (dimension == null || session == null || !session.valid(source())) return;
        feed.widget().setVisible(true);
        var request = query();
        if (manual) feed.search(request, text.strip());
        else feed.refresh(request, text.strip());
    }

    private Request query() {
        var flow = session.flow;
        var match = session.filter;
        boolean shared = session.dimension != null && session.dimension.cut().sameWorld(dimension.cut()) && match != null;
        var filter = new Filter(dimension.earliest(), shared ? match.from() : Long.MIN_VALUE, shared ? match.until() : Long.MAX_VALUE,
            0, type, shared ? match.cause() : null, shared ? match.transfer() : null, player);
        var action = flow.retraceActions().contains(Action.ACTIVITY) ? Action.ACTIVITY : Action.INSPECT;
        var bounds = shared && session.selection != null ? session.selection : dimension.scope();
        return new Request(action, dimension.cut(), bounds, 0, 64, filter);
    }

    private void progress(HistoryFeed feed) {
        status.setName(player == null ? "Server Activity" : "Recorded Player Activity");
        status.setDescription(feed.status().isBlank() ? world : feed.status());
    }

    private AnimatedWidget row(Change change) {
        return eventRow(new InvestigationSession.Evidence(feed.query().cut(), change), "");
    }

    private AnimatedWidget eventRow(InvestigationSession.Evidence event, String prefix) {
        Change change = event.change();
        String name = session.name(event.player(), change.time());
        String who = name.isBlank() ? event.player() == null ? Retrace.causeName(change.cause()) : event.player().toString() : name;
        String position = change.x() + ", " + change.y() + ", " + change.z();
        var builder = new MountableButtonWidget.Builder(prefix + who + " • " + RetraceScreen.headline(change))
            .description(RetraceScreen.when(change.time()) + " • " + position).richText(false).entranceAnimation(false).onClick(() -> open(event));
        if (event.player() != null && change.time() > 0 && ReplayScreen.canFind(session.flow)) {
            if (ReplayScreen.canPreserve(session.flow)) builder.addWidget(new SquareButtonWidget.Builder().imagePath("pin.png")
                .hint("Preserve Evidence • Keep The Matching Recording Until Released").size(18, 18)
                .onClick(() -> {
                    if (usable()) ReplayScreen.preserve(session.flow, ReplayScreen.Moment.at(change, event.source()));
                }).build());
            builder.addWidget(new SquareButtonWidget.Builder().imagePath("video.png").hint("Replay At Time").size(18, 18)
                .onClick(() -> {
                    if (!usable()) return;
                    session.replay(screen, event);
                }).build());
        }
        builder.addWidget(new SquareButtonWidget.Builder().imagePath("map.png").hint("Locate On Map").size(18, 18).onClick(() -> open(event)).build());
        var row = builder.build();
        row.setHeight(28);
        row.setHint("Inspect Changes • " + position + "\n" + RetraceScreen.summary(change, event.source(), id -> session.name(id, change.time())));
        return row;
    }

    private boolean usable() {
        return active && session != null && session.valid(source()) && WorldHistoryNavigation.playerAccess(screen.controller.getInstance());
    }

    private void open(InvestigationSession.Evidence event) {
        if (!usable()) return;
        var app = RemotelyClient.INSTANCE;
        var target = screen.controller.getInstance();
        var current = session;
        String destination = world;
        UUID actor = player;
        Integer kind = type;
        if (event != null) current.select(event);
        Consumer<WorldMapScreen> focus = map -> {
            if (map instanceof HistoryMap history && current.valid(source())) history.investigate(actor, event, kind);
            else new Notification("World History Unavailable", Notification.Type.WARN);
        };
        if (CollaborationComposition.isGuest(target)) {
            var guest = app.collaboration().guest(target);
            if (guest == null || !guest.worldMapAvailable()) {
                new Notification("World Map Access Required", Notification.Type.WARN);
                return;
            }
            BooleanSupplier valid = () -> usable() && current == session && Objects.equals(actor, player)
                && destination.equals(world) && app.collaboration().guest(target) == guest;
            CollaborationComposition.openWorldMap(screen, app, guest, destination, valid).whenComplete((map, failure) -> app.getHost().execute(() -> {
                if (failure == null && ScreenManager.getInstance().isScreenActive(map)) focus.accept(map);
                else if (failure != null && valid.getAsBoolean()) Notification.error("World Map Unavailable", failure);
            }));
        } else focus.accept(WorldHistoryNavigation.openMap(screen, target, destination, app.getFlowManager(), current.flow.getServerId()));
    }

    private IconButton button(String title, String icon, Runnable action) {
        return new IconButton.Builder().label(title).imagePath(icon).size(80, 20).entranceAnimation(false).onClick(() -> {
            if (usable()) action.run();
        }).build();
    }

    void close() {
        active = false;
        if (session == null) return;
        discovery.cancel();
        feed.clear();
        session.release();
        session = null;
        selection = null;
        dimension = null;
        dimensions.clear();
        feed = null;
        worlds = null;
        input = null;
        due = 0;
        rows.clearWidgets();
    }
}
