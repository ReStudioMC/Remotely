package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.ui.server.RetraceBatch.Cell;
import redxax.oxy.remotely.ui.server.RetraceBatch.Edit;
import redxax.oxy.remotely.ui.server.RetraceBatch.Group;
import redxax.oxy.remotely.ui.server.RetraceBatch.Index;
import redxax.oxy.remotely.ui.server.RetraceBatch.Region;
import redxax.oxy.remotely.ui.server.RetraceBatch.RegionChanges;
import redxax.oxy.remotely.ui.server.RetraceDiffModel.Kind;
import redxax.oxy.remotely.ui.server.RetraceDiffModel.Progress;
import redxax.oxy.remotely.ui.server.RetraceDiffModel.Side;
import redxax.oxy.remotely.ui.server.RetraceDiffModel.View;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.FadeMask;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TabSwitchWidget;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static restudio.rescreen.render.TextRenderer.tr;

final class RetraceScene extends ReScreen {
    private static final int REMOVED = 0xfff56f7e;
    private static final int ADDED = 0xff65d994;
    private static final int REPLACED = 0xfff5c46b;
    private static final int RECORDED = 0xffa7d6fa;
    private static final int[] EDGES = {0, 1, 2, 3, 4, 5, 6, 7, 0, 2, 1, 3, 4, 6, 5, 7, 0, 4, 1, 5, 2, 6, 3, 7};
    private final Screen parent;
    private final ReSyncFlowClient source;
    private final BooleanSupplier admitted;
    private final Cut initial, other;
    private Change change;
    private Cell focus;
    private Request transferQuery;
    private String transferSearch;
    private final List<Long> newerTransfers = new ArrayList<>();
    private Async<Retrace.Reply> moving;
    private String from, to;
    private final Bounds area;
    private final Filter filter;
    private final boolean players;
    private long moment;
    private final Map<Group, View> views = new LinkedHashMap<>(4, .75f, true);
    private RetraceDiffModel.Archive archive = new RetraceDiffModel.Archive();
    private Async<Index> batch;
    private RetraceBatch selection;
    private int overviewStart, overviewEnd;
    private Group viewGroup;
    private Async<?> pending;
    private Progress loading;
    private Index index;
    private View view;
    private AutoCloseable watch;
    private IconButton label, overviewButton;
    private SquareButtonWidget previous, next;
    private Rect canvas;
    private TabSwitchWidget modes;
    private Mode mode = Mode.CHANGES;
    private Markers markers;
    private List<OverviewTile> tiles = List.of();
    private MinecraftScene.Camera camera = new MinecraftScene.Camera(42, 33, 24, 8, 8, 8, 45);
    private Cell selected;
    private int group, pressedX, pressedY;
    private boolean dragged, overview;
    private boolean automaticFrame;
    private boolean indexed;
    private ReMouseButton pressed = ReMouseButton.UNKNOWN;
    private String problem = "";
    private volatile long generation;
    private volatile long batchGeneration;

    private record Rect(int x, int y, int width, int height) {
        boolean contains(double mx, double my) {
            return mx >= x && mx < x + width && my >= y && my < y + height;
        }
    }

    private record OverviewTile(int group, RegionChanges changes, Rect bounds) {}
    private enum Mode { BEFORE, CHANGES, AFTER }

    private record Mark(Cell cell, float x, float y, float depth, float size) {}
    private record Markers(View view, MinecraftScene scene, MinecraftScene.Camera camera, Rect bounds, int width, int height,
                           List<Mark> hitTargets, Map<Kind, float[]> lines) {
        boolean matches(View current, MinecraftScene selected, Rect rect) {
            return view == current && scene == selected && camera.equals(selected.camera()) && bounds.equals(rect)
                && width == selected.width() && height == selected.height();
        }
    }

    RetraceScene(Screen parent, ReSyncFlowClient source, Cut cut, Cut other, int x, int y, int z, BooleanSupplier admitted) {
        this(parent, source, cut, other, Cell.at(x, y, z), null, null, null, false, admitted, 0);
    }

    RetraceScene(Screen parent, ReSyncFlowClient source, Cut cut, Cut other, int x, int y, int z, BooleanSupplier admitted, long moment) {
        this(parent, source, cut, other, Cell.at(x, y, z), null, null, null, false, admitted, moment);
    }

    RetraceScene(Screen parent, ReSyncFlowClient source, Cut selection, Change change, BooleanSupplier admitted) {
        this(parent, source, selection, null, Cell.at(change.x(), change.y(), change.z()), null, null, change, false, admitted, change.time());
    }

    RetraceScene(Screen parent, ReSyncFlowClient source, Cut selection, Bounds area, Filter filter, BooleanSupplier admitted) {
        this(parent, source, selection, null, center(area), area, filter, null, false, admitted, 0);
    }

    RetraceScene(Screen parent, ReSyncFlowClient source, Cut later, Cut earlier, Bounds area, BooleanSupplier admitted) {
        this(parent, source, later, earlier, center(area), area, null, null, false, admitted, 0);
    }

    static RetraceScene activity(Screen parent, ReSyncFlowClient source, Cut selection, Bounds area, Filter filter, BooleanSupplier admitted) {
        return new RetraceScene(parent, source, selection, null, center(area), area, filter, null, true, admitted, 0);
    }

    private RetraceScene(Screen parent, ReSyncFlowClient source, Cut cut, Cut other, Cell focus, Bounds area, Filter filter,
                         Change change, boolean players, BooleanSupplier admitted, long moment) {
        this.parent = parent;
        this.source = source;
        this.admitted = admitted;
        this.initial = cut;
        this.other = other;
        this.change = change;
        this.focus = focus;
        this.area = area;
        this.filter = filter;
        this.players = players;
        this.moment = moment;
    }

    private static Cell center(Bounds area) {
        return Cell.at(midpoint(area.minX(), area.maxX()), midpoint(area.minY(), area.maxY()), midpoint(area.minZ(), area.maxZ()));
    }

    private static int midpoint(int min, int max) {
        return (int) (min + ((long) max - min) / 2);
    }

    public String getDesktopAppId() { return "historical-section"; }
    public String getDesktopAppTitle() { return comparing() ? "Block Changes" : "Historical Section"; }
    public String getDesktopAppIconPath() { return "history.png"; }

    @Override public void init() {
        if (watch == null) watch = source.watchServerSettings();
        super.init();
        header().reset();
        label = new IconButton.Builder().size(18, 18).imagePath("history.png").autoWidthOnTextChange(true)
            .label(getDesktopAppTitle()).onClick(this::resetView).hint("Frame Scene").build();
        overviewButton = new IconButton.Builder().size(18, 18).imagePath("map.png").autoWidthOnTextChange(true)
            .label("Areas").onClick(this::toggleOverview).hint("Browse Changed Areas").build();
        previous = arrow("goback.png", "Previous Change", -1);
        next = arrow("goforward.png", "Next Change", 1);
        var back = new IconButton.Builder().size(18, 18).imagePath("goback.png").autoWidthOnTextChange(true)
            .label("Back").hint("Back To History").onClick(this::close).build();
        header().navigation(back).primary(label)
            .tools(overviewButton).tools(previous).tools(next).tools("reload.png", this::load, "Refresh History").build();
        if (comparing()) {
            List<String> options = transfer() ? List.of("Source", "Transfer", "Destination") : List.of("Before", "Changes", "After");
            modes = new TabSwitchWidget.Builder().options(options).currentIndex(mode.ordinal()).size(240, 20)
                .entranceAnimation(false).onChange(this::setMode).build();
            addDrawableChild(modes);
        }
        layout();
        if (view == null && pending == null && batch == null) load();
        else updateHeader();
    }

    RetraceScene transfers(Request query, String search) {
        transferQuery = query;
        transferSearch = search;
        return this;
    }

    private void transferFocus() {
        var at = Cell.at(change.x(), change.y(), change.z());
        var endpoint = mode == Mode.CHANGES ? null : RetraceScreen.endpoint(change, initial, mode == Mode.BEFORE);
        focus = endpoint == null ? at : endpoint;
        from = RetraceScreen.transferLocation(change, initial, true, id -> parent instanceof HistoryMap map ? map.knownName(id) : "");
        to = RetraceScreen.transferLocation(change, initial, false, id -> parent instanceof HistoryMap map ? map.knownName(id) : "");
        if (parent instanceof HistoryMap map && map.session() != null) map.session().select(new InvestigationSession.Evidence(initial, change));
    }

    private void transferStep(int direction) {
        if (moving != null || !admitted.getAsBoolean()) return;
        boolean players = transferQuery.action() == Action.PLAYER_ACTIVITY;
        Action action = players ? Action.PLAYER_ACTIVITY : direction > 0 ? Action.TRANSFERS : Action.ACTIVITY;
        if (!source.retraceActions().contains(action) || players && direction < 0 && newerTransfers.isEmpty()) return;
        long cursor = players && direction < 0 ? initial.sequence() - newerTransfers.getLast()
            : action == Action.TRANSFERS ? change.sequence() : initial.sequence() - change.sequence() + 1;
        var filter = (Filter) transferQuery.params();
        var match = new Filter(filter.first(), filter.from(), filter.until(), filter.actor(), Retrace.ITEM_TRANSFER, filter.cause(), filter.transfer(), filter.actorId());
        var query = new Request(action, initial, transferQuery.bounds(), cursor, 1, match);
        var task = source.retrace(query, transferSearch);
        moving = task;
        task.whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (moving != task || !admitted.getAsBoolean()) return;
            moving = null;
            if (failure != null || reply == null || reply.status() != Status.OK) {
                new Notification(InvestigationSession.failure(reply), Notification.Type.ERROR);
                return;
            }
            if (reply.entries().isEmpty()) {
                new Notification(direction > 0 ? "Last Recorded Transfer" : "First Recorded Transfer", Notification.Type.INFO);
                return;
            }
            var event = (Change) reply.entries().getFirst();
            if (event.item() == null) {
                new Notification("Missing Transfer Details", Notification.Type.WARN);
                return;
            }
            if (players) {
                if (direction > 0) newerTransfers.add(change.sequence());
                else newerTransfers.removeLast();
            }
            change = event;
            moment = event.time();
            load();
        }));
    }

    private boolean transfer() {
        return change != null && change.item() != null;
    }

    private void setMode(int index) {
        mode = Mode.values()[index];
        if (transfer()) {
            Cell previous = focus;
            transferFocus();
            if (!previous.equals(focus)) load();
        }
        markers = null;
        invalidateScene();
    }

    private SquareButtonWidget arrow(String icon, String title, int direction) {
        return new SquareButtonWidget.Builder().imagePath(icon).hint(title).size(18, 18).onClick(() -> step(direction)).build();
    }

    private boolean comparing() {
        return area != null || other != null || change != null;
    }

    @Override public void updatePositions() {
        super.updatePositions();
        layout();
    }

    private void layout() {
        int top = comparing() ? 77 : 55;
        canvas = new Rect(8, top, Math.max(1, width - 16), Math.max(1, height - top - 42));
        if (modes != null) {
            int tabWidth = Math.max(1, Math.min(290, width - 16));
            modes.setSize(tabWidth, 20);
            modes.setPosition((width - tabWidth) / 2, 35);
        }
        layoutOverview();
    }

    private void load() {
        cancel();
        view = null;
        markers = null;
        views.clear();
        viewGroup = null;
        if (!transfer()) archive = new RetraceDiffModel.Archive();
        index = null;
        selected = null;
        problem = "";
        group = 0;
        overview = false;
        indexed = area == null;
        updateHeader();
        if (area == null) {
            if (transfer()) transferFocus();
            Map<Integer, Edit> evidence = change == null ? Map.of() : Map.of(focus.index(), new Edit(change.before(), change.after()));
            index = new Index(List.of(new Group(List.of(new RegionChanges(focus.region(), evidence)))), evidence.size(), "");
            loadGroup(0, null);
            return;
        }
        long token = batchGeneration;
        selection = new RetraceBatch(source, later(), earlier(), area, filter, players, () -> currentBatch(token));
        batch = selection.load(result ->
            ScreenManager.getInstance().execute(() -> {
                if (currentBatch(token) && index == null) applyIndex(result);
            }));
        updateHeader();
        batch.whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!currentBatch(token)) return;
            batch = null;
            indexed = true;
            if (failure != null) problem = RetraceDiffModel.missing(failure);
            else applyIndex(result);
            updateHeader();
        }));
    }

    private boolean currentBatch(long token) {
        return token == batchGeneration && admitted.getAsBoolean();
    }

    private void applyIndex(Index result) {
        Group previousGroup = viewGroup;
        index = result;
        layoutOverview();
        if (result.groups().isEmpty()) {
            cancelScene();
            view = null;
            viewGroup = null;
            selected = null;
            markers = null;
            problem = result.warning().isBlank() ? "No Block Differences In This Area" : result.warning();
            return;
        }
        int nearest = nearestGroup();
        if (previousGroup != null) {
            Region anchor = selected != null ? selected.region() : previousGroup.regions().getFirst().region();
            for (int i = 0; i < result.groups().size(); i++) {
                Group next = result.groups().get(i);
                if (!next.contains(anchor)) continue;
                if (next.equals(previousGroup)) group = i;
                else loadGroup(i, selected);
                return;
            }
            for (int i = 0; i < result.groups().size(); i++) {
                if (previousGroup.overlaps(result.groups().get(i))) {
                    loadGroup(i, selected);
                    return;
                }
            }
        }
        loadGroup(nearest, null);
    }

    private Cut later() {
        return other != null && other.sequence() > initial.sequence() ? other : initial;
    }

    private Cut earlier() {
        return other == null || later().equals(initial) ? other : initial;
    }

    private int nearestGroup() {
        int nearest = 0;
        double best = Double.POSITIVE_INFINITY;
        for (int i = 0; i < index.groups().size(); i++) {
            for (RegionChanges changes : index.groups().get(i).regions()) {
                Region region = changes.region();
                double dx = (region.x() + 8.0) - focus.x(), dz = (region.z() + 8.0) - focus.z();
                double distance = dx * dx + dz * dz;
                if (distance < best) {
                    best = distance;
                    nearest = i;
                }
            }
        }
        return nearest;
    }

    private void loadGroup(int selectedGroup, Cell cell) {
        Group regions = index.groups().get(selectedGroup);
        View previewView = viewGroup != null && viewGroup.overlaps(regions) ? view : null;
        cancelScene();
        group = selectedGroup;
        if (group < overviewStart || group >= overviewEnd) layoutOverview();
        viewGroup = regions;
        selected = cell;
        markers = null;
        view = previewView;
        View cached = views.get(regions);
        problem = "";
        if (cached != null) {
            install(cached);
            updateHeader();
            return;
        }
        long token = generation;
        BooleanSupplier current = () -> current(token);
        Consumer<View> preview = result -> ScreenManager.getInstance().execute(() -> {
            if (!current.getAsBoolean() || view != null) return;
            install(result);
            updateHeader();
        });
        Consumer<Progress> progress = result -> ScreenManager.getInstance().execute(() -> {
            if (!current.getAsBoolean()) return;
            loading = result;
            updateHeader();
        });
        RetraceDiffModel.Archive retained = archive;
        Async<Group> details = area == null ? Async.completed(regions) : selection.details(regions, current);
        Async<View> load = change == null
            ? details.thenCompose(group -> {
                if (group.regions().isEmpty()) return Async.failed(new IllegalStateException("No Net Differences In This Area"));
                return RetraceDiffModel.load(source, retained, later(), earlier(), group, area, filter != null, false, current, preview, progress);
            })
            : resolve(current).thenCompose(cut -> RetraceDiffModel.load(source, retained, cut, null, regions, null, true,
                change.action() != Retrace.BLOCK_CHANGE, current, preview, progress));
        pending = load;
        updateHeader();
        load.whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current(token)) return;
            pending = null;
            loading = null;
            if (failure != null) problem = RetraceDiffModel.missing(failure);
            else {
                install(result);
                views.put(regions, result);
                if (views.size() > 3) views.remove(views.keySet().iterator().next());
            }
            updateHeader();
        }));
    }

    private void install(View result) {
        View previous = view;
        view = result;
        markers = null;
        chooseDefault();
        if (previous == null || automaticFrame && !previous.changes().equals(result.changes())) {
            resetView();
        } else if (!previous.origin().equals(result.origin())) {
            Region old = previous.origin(), next = result.origin();
            camera = new MinecraftScene.Camera(camera.yaw(), camera.pitch(), camera.distance(),
                camera.x() + (old.x() - next.x()), camera.y() + (old.y() - next.y()), camera.z() + (old.z() - next.z()), camera.fov());
        }
    }

    private void chooseDefault() {
        if (selected == null || !view.changes().contains(selected)) {
            selected = change != null && view.changes().contains(focus) ? focus : null;
        }
    }

    private Async<Cut> resolve(BooleanSupplier current) {
        if (!source.retraceActions().contains(Action.RESOLVE)) return Async.completed(null);
        var bounds = new Bounds(change.x(), change.y(), change.z(), change.x(), change.y(), change.z());
        var filter = new Filter(change.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null);
        return source.retrace(new Request(Action.RESOLVE, initial, bounds, 0, 1, filter)).handle((reply, failure) -> {
            if (failure != null || !current.getAsBoolean() || reply.status() != Status.OK || reply.entries().size() != 1
                || !(reply.entries().getFirst() instanceof Dimension dimension)) return null;
            return dimension.cut();
        });
    }

    private boolean current(long token) {
        return token == generation && admitted.getAsBoolean();
    }

    private void step(int direction) {
        if (transferQuery != null) {
            transferStep(direction);
            return;
        }
        if (overview) {
            int target = direction > 0 ? overviewEnd : overviewStart - 1;
            if (overviewStart > 0 || overviewEnd < index.groups().size()) loadGroup(Math.floorMod(target, index.groups().size()), null);
            else stepGroup(direction);
            return;
        }
        if (view == null || view.changes().isEmpty()) {
            stepGroup(direction);
            return;
        }
        int end = view.changes().size() - 1;
        int position = selected == null ? direction > 0 ? -1 : end + 1 : view.changes().indexOf(selected);
        int next = position + direction;
        if (next >= 0 && next <= end) select(view.changes().get(next), true);
        else if (index.groups().size() > 1) stepGroup(direction);
        else select(view.changes().get(Math.floorMod(next, end + 1)), true);
    }

    private void stepGroup(int direction) {
        if (index == null || index.groups().size() < 2) return;
        loadGroup(Math.floorMod(group + direction, index.groups().size()), null);
    }

    private void select(Cell cell, boolean frame) {
        if (cell == null || !view.changes().contains(cell)) return;
        selected = cell;
        if (frame) {
            automaticFrame = false;
            Region origin = view.origin();
            camera = new MinecraftScene.Camera(camera.yaw(), camera.pitch(), Math.min(7, camera.distance()),
                cell.x() - origin.x() + .5f, cell.y() - origin.y() + .5f, cell.z() - origin.z() + .5f, camera.fov());
        }
        updateHeader();
        invalidateScene();
    }

    private void resetView() {
        if (view == null) return;
        automaticFrame = true;
        List<Cell> cells = view.changes();
        Region origin = view.origin();
        Cell anchor = focus;
        if (area != null && index != null && !index.groups().isEmpty()) {
            Region region = index.groups().get(group).regions().getFirst().region();
            anchor = Cell.at(region.x() + 8, region.y() + 8, region.z() + 8);
        }
        float x = anchor.x() - origin.x() + .5f, y = anchor.y() - origin.y() + .5f, z = anchor.z() - origin.z() + .5f;
        float distance = 28;
        if (!cells.isEmpty()) {
            Cell first = cells.getFirst();
            int minX = first.x(), maxX = minX, minY = first.y(), maxY = minY, minZ = first.z(), maxZ = minZ;
            for (Cell cell : cells) {
                minX = Math.min(minX, cell.x()); maxX = Math.max(maxX, cell.x());
                minY = Math.min(minY, cell.y()); maxY = Math.max(maxY, cell.y());
                minZ = Math.min(minZ, cell.z()); maxZ = Math.max(maxZ, cell.z());
            }
            x = ((minX - origin.x()) + (maxX - origin.x()) + 1) * .5f;
            y = ((minY - origin.y()) + (maxY - origin.y()) + 1) * .5f;
            z = ((minZ - origin.z()) + (maxZ - origin.z()) + 1) * .5f;
            float dx = maxX - minX + 2, dy = maxY - minY + 2, dz = maxZ - minZ + 2;
            float aspect = canvas == null ? 1 : Math.clamp(canvas.width() / (float) canvas.height(), .55f, 1.8f);
            distance = Math.max(9, (float) Math.sqrt(dx * dx + dy * dy + dz * dz) * 1.45f / Math.min(1, aspect));
        }
        camera = new MinecraftScene.Camera(18, 57, distance, x, y, z, 50);
        markers = null;
        invalidateScene();
    }

    private void updateHeader() {
        String title = getDesktopAppTitle();
        if (view == null && (pending != null || batch != null)) title = loadingLabel();
        else if (change != null) title = RetraceScreen.headline(change);
        else if (view != null && comparing()) {
            int count = view.changes().size();
            if (count > 0) title = count + (count == 1 ? " Changed Block" : " Changed Blocks");
            else if (view.before().scene() != null && view.after().scene() != null) title = "No Visual Differences";
        }
        label.setMessage(title);
        label.setHint(title + "\nFrame Scene");
        boolean multiple = index != null && index.groups().size() > 1;
        boolean canNavigate = transferQuery != null || multiple || view != null && view.changes().size() > 1;
        overviewButton.setVisible(multiple);
        overviewButton.setMessage(overview ? "Scene" : "Areas");
        if (modes != null) modes.setVisible(!overview);
        header().setButtonVisible(previous, canNavigate && (transferQuery == null || (transferQuery.action() == Action.PLAYER_ACTIVITY
            ? !newerTransfers.isEmpty() : source.retraceActions().contains(Action.ACTIVITY))));
        header().setButtonVisible(next, canNavigate);
        requestLayoutUpdate();
        invalidateScene();
    }

    private void toggleOverview() {
        overview = !overview;
        updateHeader();
    }

    private void layoutOverview() {
        if (index == null || index.groups().isEmpty() || width < 90 || height < 90) {
            tiles = List.of();
            return;
        }
        var entries = new ArrayList<OverviewTile>();
        int minX = Integer.MAX_VALUE, minZ = minX, maxX = Integer.MIN_VALUE, maxZ = maxX;
        int window = Math.clamp(width * height / 512, 64, 512);
        overviewStart = Math.min(group, index.groups().size() - 1) / window * window;
        overviewEnd = Math.min(index.groups().size(), overviewStart + window);
        for (Group groups : index.groups().subList(overviewStart, overviewEnd)) {
            for (RegionChanges entry : groups.regions()) {
                Region region = entry.region();
                minX = Math.min(minX, region.x()); minZ = Math.min(minZ, region.z());
                maxX = Math.max(maxX, region.x()); maxZ = Math.max(maxZ, region.z());
            }
        }
        double columns = (maxX - (double) minX) / 16 + 1, rows = (maxZ - (double) minZ) / 16 + 1;
        double scale = Math.min(52, Math.min((width - 72) / columns, (height - 110) / rows));
        scale = Math.max(.25, scale);
        int size = Math.max(3, (int) Math.floor(scale) - 2);
        double startX = (width - columns * scale) * .5, startY = 62 + Math.max(0, (height - 85 - rows * scale) * .5);
        var layers = new LinkedHashMap<Long, Integer>();
        for (int i = overviewStart; i < overviewEnd; i++) {
            for (RegionChanges entry : index.groups().get(i).regions()) {
                Region region = entry.region();
                long key = ((long) region.x() << 32) | (region.z() & 0xffffffffL);
                int depth = layers.merge(key, 1, Integer::sum) - 1;
                int x = (int) (startX + (region.x() - (double) minX) / 16 * scale) + depth * 3;
                int y = (int) (startY + (region.z() - (double) minZ) / 16 * scale) - depth * 3;
                entries.add(new OverviewTile(i, entry, new Rect(x, y, size, size)));
            }
        }
        tiles = List.copyOf(entries);
    }

    @Override public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        if (!admitted.getAsBoolean()) {
            close();
            return;
        }
        super.render(context, mouseX, mouseY, delta);
        if (overview) {
            paintOverview(context, mouseX, mouseY);
            return;
        }
        if (canvas == null) return;
        if (view == null) {
            paintStatus(context);
            return;
        }
        Side side = shown();
        String title = comparing() ? switch (mode) {
            case BEFORE -> transfer() ? "Source" : "Before";
            case AFTER -> transfer() ? "Destination" : "After";
            case CHANGES -> transfer() ? "Transfer Location" : "Changes";
        } : "Recorded Terrain";
        if (mode == Mode.CHANGES && comparing() && side == view.before() && view.after().scene() == null) {
            title += " • Before View";
        }
        if (transfer()) title += " • " + switch (mode) {
            case BEFORE -> from;
            case CHANGES -> from + " → " + to;
            case AFTER -> to;
        };
        if (transfer() && mode != Mode.CHANGES && RetraceScreen.endpoint(change, initial, mode == Mode.BEFORE) == null) title += " • At Recorded Transfer Location";
        if (moment > 0) title += "  •  " + RetraceScreen.when(moment);
        drawPane(context, side, title, mouseX, mouseY);
        drawFooter(context);
    }

    private Side shown() {
        if (!comparing() || mode == Mode.BEFORE) return view.before();
        if (mode == Mode.CHANGES && view.after().scene() == null) return view.before();
        return view.after();
    }

    private String loadingLabel() {
        if (index == null) return "Finding Changes";
        return loading == null ? "Loading Recorded Terrain" : "Loading Terrain " + loading.loaded() + " / " + loading.total();
    }

    private void paintStatus(IDrawContext context) {
        int background = ThemeManager.getColor(ThemeColor.innerBackground);
        String status = pending == null && batch == null ? problem : loadingLabel();
        if (status.isBlank()) return;
        int available = Math.max(1, canvas.width() - 24);
        int start = (width - Math.min(available, tr.getWidth(status))) / 2;
        context.fill(canvas.x(), canvas.y(), canvas.x() + canvas.width(), canvas.y() + canvas.height(), background);
        text(context, status, start, canvas.y() + canvas.height() / 2, available, ThemeManager.getColor(ThemeColor.text), background);
    }

    private void drawFooter(IDrawContext context) {
        int background = ThemeManager.getColor(ThemeColor.innerBackground);
        int fg = ThemeManager.getColor(ThemeColor.text);
        int y = canvas.y() + canvas.height() + 4;
        context.fill(canvas.x(), y, canvas.x() + canvas.width(), y + 34, background);
        if (comparing() && !transfer()) {
            int x = canvas.x() + 6;
            for (Kind kind : Kind.values()) {
                if (kind == Kind.RECORDED && !view.kinds().containsValue(kind)) continue;
                String label = kindLabel(kind);
                int labelWidth = tr.getWidth(label);
                if (x + labelWidth + 18 > canvas.x() + canvas.width()) break;
                context.fill(x, y + 7, x + 7, y + 14, color(kind));
                text(context, label, x + 11, y + 6, labelWidth + 1, fg, background);
                x += labelWidth + 22;
            }
        } else {
            text(context, "Drag To Rotate  •  Right Drag To Pan  •  Scroll To Zoom", canvas.x() + 6, y + 6,
                canvas.width() - 12, fg, background);
        }
        String info = selected == null
            ? comparing() ? "Click A Highlight To Inspect  •  Drag To Rotate  •  Scroll To Zoom" : ""
            : cellLabel(selected);
        if (batch != null) info += (info.isBlank() ? "" : "  •  ") + "Finding More Areas";
        else if (pending != null) info += (info.isBlank() ? "" : "  •  ") + "Loading Nearby Terrain";
        if (!info.isBlank()) text(context, info, canvas.x() + 6, y + 21, canvas.width() - 12, fg, background);
    }

    private String cellLabel(Cell cell) {
        if (transfer()) return cell.coords() + " • " + from + " → " + to;
        Kind kind = view.kinds().getOrDefault(cell, Kind.RECORDED);
        String before = view.before().details().get(cell);
        String after = view.after() == null ? null : view.after().details().get(cell);
        return kindLabel(kind) + "  " + cell.coords() + (before == null || after == null ? ""
            : "  •  " + oneLine(before) + " → " + oneLine(after));
    }

    private static String oneLine(String detail) {
        int end = detail.indexOf('\n');
        return end < 0 ? detail : detail.substring(0, end);
    }

    private void paintOverview(IDrawContext context, int mouseX, int mouseY) {
        int background = ThemeManager.getColor(ThemeColor.innerBackground);
        int text = ThemeManager.getColor(ThemeColor.text);
        context.fill(8, 35, width - 8, height - 8, background);
        String title = index.changes() + " Changes • Areas " + (overviewStart + 1) + " To " + overviewEnd + " Of " + index.groups().size();
        if (!index.warning().isBlank()) title += " • " + index.warning();
        text(context, title, 14, 43, width - 28, text, background);
        OverviewTile hovered = overviewTile(mouseX, mouseY);
        for (OverviewTile tile : tiles) {
            Rect r = tile.bounds();
            int alpha = Math.min(220, 95 + tile.changes().count() * 4);
            int color = tile.group() == group ? ADDED : (alpha << 24) | (text & 0xffffff);
            context.fill(r.x(), r.y(), r.x() + r.width(), r.y() + r.height(), color);
            if (tile == hovered) context.fillBorder(r.x() - 1, r.y() - 1, r.x() + r.width() + 1, r.y() + r.height() + 1, 1, text);
        }
        if (hovered != null) {
            Region region = hovered.changes().region();
            tooltip(context, mouseX, mouseY, List.of("Section " + region.x() + ", " + region.y() + ", " + region.z(),
                hovered.changes().count() + " Changes"));
        }
    }

    private OverviewTile overviewTile(double x, double y) {
        for (int i = tiles.size() - 1; i >= 0; i--) {
            OverviewTile tile = tiles.get(i);
            if (tile.bounds().contains(x, y)) return tile;
        }
        return null;
    }

    private void drawPane(IDrawContext context, Side side, String title, int mouseX, int mouseY) {
        Rect rect = canvas;
        int background = ThemeManager.getColor(ThemeColor.innerBackground);
        int textColor = ThemeManager.getColor(ThemeColor.text);
        int x = rect.x(), y = rect.y(), width = rect.width(), height = rect.height();
        context.fill(x, y - 19, x + width, y + height, background);
        text(context, title, x + 5, y - 13, Math.max(1, width - 10), textColor, background);
        String warning = side.warning();
        if (warning.isBlank() && !problem.isBlank()) warning = problem;
        if (warning.isBlank() && index != null) warning = index.warning();
        MinecraftScene scene = side.scene();
        if (scene == null) {
            String state = warning.isBlank() ? "This View Was Not Recorded" : warning;
            text(context, state, x + 10, y + height / 2, Math.max(1, width - 20), textColor, background);
            return;
        }
        if (width < 3 || height < 3) return;
        scene.camera(camera);
        scene.viewport(width, height);
        Cell hovered;
        context.pushScissorState();
        try {
            context.enableScissor(x + 1, y + 1, x + width - 1, y + height - 1);
            try {
                context.drawMinecraftScene(scene, x, y, width, height);
            } catch (UnsupportedOperationException unavailable) {
                warning = "3D Rendering Unavailable";
            }
            hovered = rect.contains(mouseX, mouseY) ? hovered(mouseX, mouseY) : null;
            outlines(context, scene, rect, hovered);
            if (warning.isBlank()) warning = scene.diagnostic();
            if (!warning.isBlank()) {
                int warningWidth = Math.min(width - 2, tr.getWidth(warning) + 10);
                context.fill(x + 1, y + 1, x + 1 + warningWidth, y + 16, background);
                text(context, warning, x + 5, y + 4, Math.max(1, warningWidth - 8), textColor, background);
            }
        } finally {
            context.popScissorState();
        }
        if (hovered != null && pressed == ReMouseButton.UNKNOWN) paintHover(context, mouseX, mouseY, hovered);
    }

    private void outlines(IDrawContext context, MinecraftScene scene, Rect rect, Cell hovered) {
        if (mode == Mode.CHANGES && comparing()) {
            for (var entry : markers(scene, rect).lines.entrySet()) {
                context.drawLines(entry.getValue(), 0xd0181b20, 3.5f);
                context.drawLines(entry.getValue(), color(entry.getKey()), 1.8f);
            }
        }
        Cell highlight = hovered == null ? selected : hovered;
        if (highlight == null) return;
        var lines = new float[48];
        int count = box(scene, rect, highlight, lines, 0);
        if (count > 0) {
            float[] shape = count == lines.length ? lines : Arrays.copyOf(lines, count);
            context.drawLines(shape, 0xe0181b20, 4f);
            context.drawLines(shape, color(view.kinds().getOrDefault(highlight, Kind.RECORDED)), 2.4f);
        }
    }

    private Markers markers(MinecraftScene scene, Rect rect) {
        if (markers != null && markers.matches(view, scene, rect)) return markers;
        Region origin = view.origin();
        var hitTargets = new ArrayList<Mark>();
        var paths = new EnumMap<Kind, float[]>(Kind.class);
        var counts = new EnumMap<Kind, Integer>(Kind.class);
        float sx = rect.width() / (float) Math.max(1, scene.width());
        float sy = rect.height() / (float) Math.max(1, scene.height());
        view.kinds().values().forEach(kind -> counts.merge(kind, 1, Integer::sum));
        counts.forEach((kind, size) -> paths.put(kind, new float[size * 16]));
        counts.clear();
        for (Cell cell : view.changes()) {
            var p = scene.project(cell.x() - origin.x() + .5f, cell.y() - origin.y() + .5f, cell.z() - origin.z() + .5f);
            if (!p.visible()) continue;
            float x = rect.x() + p.x() * sx, y = rect.y() + p.y() * sy;
            if (!rect.contains(x, y)) continue;
            float radius = Math.clamp(.29f * Math.min(sx, sy) / scene.worldPerPixel(p.depth()), 3.5f, 9.5f);
            hitTargets.add(new Mark(cell, x, y, p.depth(), radius));
            Kind kind = view.kinds().getOrDefault(cell, Kind.RECORDED);
            var vertices = paths.get(kind);
            int i = counts.getOrDefault(kind, 0);
            i = line(vertices, i, x - radius, y, x, y - radius);
            i = line(vertices, i, x, y - radius, x + radius, y);
            i = line(vertices, i, x + radius, y, x, y + radius);
            i = line(vertices, i, x, y + radius, x - radius, y);
            counts.put(kind, i);
        }
        paths.entrySet().removeIf(entry -> !counts.containsKey(entry.getKey()));
        paths.replaceAll((kind, data) -> counts.get(kind) == data.length ? data : Arrays.copyOf(data, counts.get(kind)));
        markers = new Markers(view, scene, scene.camera(), rect, scene.width(), scene.height(), List.copyOf(hitTargets), paths);
        return markers;
    }

    private static int line(float[] values, int index, float x1, float y1, float x2, float y2) {
        values[index] = x1;
        values[index + 1] = y1;
        values[index + 2] = x2;
        values[index + 3] = y2;
        return index + 4;
    }

    private static int color(Kind kind) {
        return switch (kind) {
            case ADDED -> ADDED;
            case REMOVED -> REMOVED;
            case REPLACED -> REPLACED;
            case RECORDED -> RECORDED;
        };
    }

    private static String kindLabel(Kind kind) {
        return switch (kind) {
            case ADDED -> "Added";
            case REMOVED -> "Removed";
            case REPLACED -> "Replaced";
            case RECORDED -> "Recorded";
        };
    }

    private int box(MinecraftScene scene, Rect rect, Cell cell, float[] segments, int count) {
        if (scene.width() < 1 || scene.height() < 1) return count;
        Region origin = view.origin();
        int x = cell.x() - origin.x(), y = cell.y() - origin.y(), z = cell.z() - origin.z();
        var points = new MinecraftScene.Point[8];
        for (int i = 0; i < points.length; i++) points[i] = scene.project(x + (i & 1), y + (i >> 1 & 1), z + (i >> 2 & 1));
        float sx = rect.width() / (float) scene.width(), sy = rect.height() / (float) scene.height();
        for (int i = 0; i < EDGES.length; i += 2) {
            var a = points[EDGES[i]];
            var b = points[EDGES[i + 1]];
            if (a.visible() && b.visible()) {
                segments[count++] = rect.x() + a.x() * sx;
                segments[count++] = rect.y() + a.y() * sy;
                segments[count++] = rect.x() + b.x() * sx;
                segments[count++] = rect.y() + b.y() * sy;
            }
        }
        return count;
    }

    private void paintHover(IDrawContext context, int mouseX, int mouseY, Cell cell) {
        String before = view.before().details().get(cell);
        String after = view.after() == null ? null : view.after().details().get(cell);
        if (change != null && change.item() != null) {
            before = from;
            after = to;
        }
        var lines = new ArrayList<String>();
        lines.add(cell.coords());
        if (before != null) lines.add((comparing() ? "Before  " : "") + before.replace('\n', ' '));
        if (after != null) lines.add("After  " + after.replace('\n', ' '));
        if (change != null && (before == null || after == null || before.contains("Unavailable") || after.contains("Unavailable"))) {
            String detail = RetraceScreen.summary(change, initial, id -> parent instanceof HistoryMap map ? map.knownName(id) : "");
            if (!detail.isBlank()) lines.add(detail);
        }
        tooltip(context, mouseX, mouseY, lines);
    }

    private void tooltip(IDrawContext context, int mx, int my, List<String> lines) {
        int bg = ThemeManager.getColor(ThemeColor.inClickableBackground);
        int fg = ThemeManager.getColor(ThemeColor.text);
        int w = Math.max(1, Math.min(width - 16, lines.stream().mapToInt(tr::getWidth).max().orElse(0) + 14));
        int h = lines.size() * 13 + 8;
        int x = Math.max(4, Math.min(mx + 12, width - w - 4));
        int y = Math.max(34, Math.min(my + 12, height - h - 4));
        context.fill(x, y, x + w, y + h, bg);
        context.fillBorder(x, y, x + w, y + h, 1, ThemeManager.getColor(ThemeColor.innerBorder));
        for (String line : lines) {
            text(context, line, x + 7, y + 5, Math.max(1, w - 14), fg, bg);
            y += 13;
        }
    }

    private static void text(IDrawContext context, String text, int x, int y, int width, int tint, int background) {
        if (width < 1) return;
        FadeMask fade = FadeMask.text(x, y, width, ITextRenderer.fontHeight + 2, x, tr.getWidth(text), Math.min(12, width), background);
        context.renderFaded(fade, () -> context.drawText(text, x, y, tint, false));
    }

    private Rect viewport(double x, double y) {
        return canvas != null && canvas.contains(x, y) ? canvas : null;
    }

    private Cell hovered(double x, double y) {
        Rect rect = viewport(x, y);
        if (view == null || rect == null) return null;
        MinecraftScene scene = shown().scene();
        if (scene == null || scene.width() == 0 || scene.height() == 0) return null;
        Mark nearest = null;
        double distance = Double.POSITIVE_INFINITY;
        for (Mark mark : markers(scene, rect).hitTargets) {
            double dx = x - mark.x, dy = y - mark.y;
            double gap = dx * dx + dy * dy;
            double hit = Math.max(8, mark.size + 2);
            if (gap > hit * hit) continue;
            if (gap < distance || gap == distance && nearest != null && mark.depth < nearest.depth) {
                nearest = mark;
                distance = gap;
            }
        }
        return nearest == null ? null : nearest.cell;
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (overview && event.button() == ReMouseButton.LEFT) {
            OverviewTile tile = overviewTile(event.x(), event.y());
            if (tile != null) {
                overview = false;
                var entry = tile.changes();
                Cell cell = entry.edits().isEmpty() ? null : new Cell(entry.region(), entry.edits().keySet().stream().min(Integer::compare).orElseThrow());
                loadGroup(tile.group(), cell);
                if (view != null) resetView();
                return true;
            }
        }
        if (!overview && (event.button() == ReMouseButton.LEFT || event.button() == ReMouseButton.RIGHT) && viewport(event.x(), event.y()) != null) {
            setFocusedWidget(null);
            pressed = event.button();
            dragged = false;
            pressedX = (int) event.x();
            pressedY = (int) event.y();
            return true;
        }
        return super.mouseClicked(event);
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        if (pressed == ReMouseButton.UNKNOWN || pressed != event.button()) return super.mouseDragged(event);
        dragged |= Math.abs(pressedX - event.x()) + Math.abs(pressedY - event.y()) > 3;
        if (dragged) {
            automaticFrame = false;
            float dx = (float) event.deltaX(), dy = (float) event.deltaY();
            if (pressed == ReMouseButton.RIGHT) {
                MinecraftScene scene = view == null ? null : shown().scene();
                if (scene != null) {
                    scene.camera(camera);
                    scene.pan(dx, dy);
                    camera = scene.camera();
                }
            } else {
                camera = new MinecraftScene.Camera(camera.yaw() + dx * .5f, Math.clamp(camera.pitch() + dy * .5f, -82, 82),
                    camera.distance(), camera.x(), camera.y(), camera.z(), camera.fov());
            }
            invalidateScene();
        }
        return true;
    }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        if (pressed == ReMouseButton.UNKNOWN || pressed != event.button()) return super.mouseReleased(event);
        pressed = ReMouseButton.UNKNOWN;
        if (!dragged && event.button() == ReMouseButton.LEFT && view != null) select(hovered(event.x(), event.y()), event.clickCount() > 1);
        return true;
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (overview || viewport(event.x(), event.y()) == null) return super.mouseScrolled(event);
        automaticFrame = false;
        float zoom = event.isPinch() ? (float) (1 / event.scaleFactor()) : (float) Math.pow(.88, event.verticalAmount());
        camera = new MinecraftScene.Camera(camera.yaw(), camera.pitch(), Math.clamp(camera.distance() * zoom, 1, 160),
            camera.x(), camera.y(), camera.z(), camera.fov());
        invalidateScene();
        return true;
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        switch (event.key()) {
            case LEFT -> step(-1);
            case RIGHT -> step(1);
            case PAGE_UP -> stepGroup(-1);
            case PAGE_DOWN -> stepGroup(1);
            case HOME -> resetView();
            case ESCAPE -> {
                if (!event.repeat()) {
                    if (overview) toggleOverview();
                    else close();
                }
            }
            default -> { return super.keyPressed(event); }
        }
        return true;
    }

    private void cancel() {
        batchGeneration++;
        if (moving != null) {
            var task = moving;
            moving = null;
            source.cancelRetrace(task);
        }
        if (batch != null) batch.cancel();
        batch = null;
        cancelScene();
    }

    private void cancelScene() {
        generation++;
        if (pending != null) pending.cancel();
        pending = null;
        loading = null;
        pressed = ReMouseButton.UNKNOWN;
    }

    @Override public void removed() {
        closeWatch();
        cancel();
        view = null;
        markers = null;
        views.clear();
        archive = new RetraceDiffModel.Archive();
        viewGroup = null;
        index = null;
        modes = null;
        super.removed();
    }

    @Override public void onSuspended() {
        closeWatch();
        cancel();
        super.onSuspended();
    }

    @Override public void onResumed() {
        super.onResumed();
        if (watch == null) watch = source.watchServerSettings();
        if (!admitted.getAsBoolean()) return;
        if (index == null || !indexed) load();
        else if (!index.groups().isEmpty() && !views.containsKey(viewGroup)) loadGroup(group, selected);
    }

    private void closeWatch() {
        if (watch != null) try { watch.close(); } catch (Exception ignored) {}
        watch = null;
    }

    @Override public void close() { client.goBack(this, parent); }
}
