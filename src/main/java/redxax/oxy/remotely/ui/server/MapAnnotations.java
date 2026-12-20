package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ScreenSelection;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.MapNotes;
import restudio.resync.protocol.MapNotes.Action;
import restudio.resync.protocol.MapNotes.Frame;
import restudio.resync.protocol.MapNotes.Kind;
import restudio.resync.protocol.MapNotes.Note;
import restudio.resync.protocol.MapNotes.Point;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Cut;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class MapAnnotations implements AutoCloseable {
    interface Projection { double[] world(double x, double y); }
    record Preview(UUID id, String editor, Bounds bounds, Cut cut, long millis) {}
    private record Key(Kind kind, UUID id) {}
    private static final Identifier PIN = Identifier.icon("pin.png");
    private static final Identifier PEN = Identifier.icon("edit.png");
    private final ServerMap owner;
    private final Projection projection;
    final IconButton button;
    private final LinkedHashMap<Key, Frame> notes = new LinkedHashMap<>();
    private final Map<Key, Long> versions = new LinkedHashMap<>();
    private final Map<UUID, Note> local = new LinkedHashMap<>();
    private final Set<UUID> published = new HashSet<>();
    private final Map<UUID, Note> changed = new LinkedHashMap<>();
    private final Map<UUID, Frame> pending = new LinkedHashMap<>();
    private List<Preview> previews = List.of();
    private ReSyncFlowClient flow;
    private int generation = -1;
    private String world;
    private UUID ticket;
    private AutoCloseable listener;
    private boolean ready, visible = true;
    private long keepAt, expires, flushAt, retryAt;
    private Kind tool;
    private final List<Point> stroke = new ArrayList<>();
    private MapCard editor;
    private TextInputWidget name;
    private UUID saving;
    private boolean dragging;
    private int strokeStart;
    private Frame selected;
    private RowWidget actions;
    private SquareButtonWidget commit;
    private double lastX, lastY;
    private InvestigationSession viewing;
    private InvestigationSession.Read discovery;
    private Dimension scope;
    private HistoryOverlay terrain;
    private List<Preview> showing = List.of();

    MapAnnotations(ServerMap owner, Projection projection) {
        this.owner = owner;
        this.projection = projection;
        button = new IconButton.Builder().imagePath("pin.png").size(18, 18).hint("Map Notes").onClick(this::tools).build();
        button.setActive(false);
    }

    void tick(ReSyncFlowClient current, String dimension) {
        if (actions != null && owner.viewport().camera() != null) actions.setVisible(false);
        long now = System.currentTimeMillis();
        if (world != null && !world.equals(dimension)) {
            close();
            local.clear();
            pending.clear();
        }
        world = dimension;
        int next = current == null ? -1 : current.subscriptions().generation();
        if (flow != current || generation != next) {
            close();
            flow = current;
            generation = next;
            retryAt = 0;
        }
        if (generation < 0 || world == null || world.isBlank() || FlowJson.integer(flow.getPlayerControlCapabilities(), "mapNotesVersion", 0) != MapNotes.VERSION) {
            if (listener != null) close();
            return;
        }
        if (ticket != null && now >= expires) {
            disconnect();
            retryAt = now + 1500;
        }
        if (ticket == null) {
            if (now < retryAt) {
                FrameSchedule.deadline(retryAt);
                return;
            }
            ticket = UUID.randomUUID();
            listener = flow.watchMapNotes(ticket, frame -> ScreenManager.getInstance().execute(() -> accept(frame)));
            flow.sendMapNote(new Frame(Action.WATCH, ticket, world), generation);
            keepAt = now + 12_000;
            expires = now + 24_000;
        }
        if (ready && now >= keepAt) {
            flow.sendMapNote(new Frame(Action.KEEP, ticket, world), generation);
            keepAt = now + 12_000;
            for (Frame frame : pending.values()) flow.sendMapNote(frame.forViewer(ticket), generation);
        }
        FrameSchedule.deadline(ready ? keepAt : expires);
        if (ready && !changed.isEmpty()) {
            if (now >= flushAt) {
                for (Note note : changed.values()) {
                    published.add(note.id());
                    send(Action.PUT, note, 0);
                }
                changed.clear();
                flushAt = now + 75;
            } else FrameSchedule.deadline(flushAt);
        }
        if (editor != null) editor.place(screen(stroke.getLast()), 10);
    }

    private void accept(Frame frame) {
        if (!frame.ticket().equals(ticket) || flow == null || generation != flow.subscriptions().generation()) return;
        expires = System.currentTimeMillis() + 30_000;
        if (frame.action() == Action.ERROR) {
            if (frame.mutation() == null) {
                disconnect();
                retryAt = System.currentTimeMillis() + 12_000;
            } else {
                pending.remove(frame.mutation());
                if (frame.mutation().equals(saving)) saving = null;
                new Notification(frame.author(), Notification.Type.WARN);
            }
        } else if (frame.action() == Action.READY) {
            ready = true;
            button.setActive(true);
            changed.putAll(local);
            for (Frame request : pending.values()) flow.sendMapNote(request.forViewer(ticket), generation);
        } else if (frame.note() != null) {
            pending.remove(frame.mutation());
            if (frame.mutation().equals(saving)) cancel();
            Note note = frame.note();
            Key key = new Key(note.kind(), note.id());
            if (versions.getOrDefault(key, -1L) >= frame.revision()) return;
            versions.put(key, frame.revision());
            if (selected != null && selected == notes.get(key)) cancel();
            notes.remove(key);
            if (frame.action() == Action.PUT && (note.kind() != Kind.PREVIEW || !published.contains(note.id()))) notes.put(key, frame);
            if (frame.action() == Action.REMOVE && note.kind() == Kind.PREVIEW && !local.containsKey(note.id())) published.remove(note.id());
            if (note.kind() == Kind.PREVIEW) refreshPreviews();
        }
        FrameSchedule.request();
    }

    private void refreshPreviews() {
        var next = new ArrayList<Preview>();
        for (Frame frame : notes.values()) {
            Note note = frame.note();
            if (note.kind() == Kind.PREVIEW && !local.containsKey(note.id()))
                next.add(new Preview(note.id(), frame.author(), note.bounds(), note.cut(), note.millis()));
        }
        if (next.size() > 8) next.subList(0, next.size() - 8).clear();
        if (!next.equals(previews)) previews = List.copyOf(next);
    }

    List<Preview> remote() { return visible ? previews : List.of(); }

    void passive(WorldMapRenderer renderer, Bounds visibleArea, Integer y) {
        if (renderer == null || visibleArea == null || !ready || remote().isEmpty() || !flow.retraceActions().contains(Retrace.Action.SURFACES)) {
            stopViewing();
            return;
        }
        if (viewing != null && !viewing.valid(flow)) stopViewing();
        if (viewing == null) {
            viewing = InvestigationSession.acquire(flow);
            discovery = viewing.new Read();
            discover(0);
        }
        if (scope == null) return;
        if (showing != previews) {
            for (var old : showing) {
                if (previews.stream().noneMatch(item -> item.id.equals(old.id) && item.cut.sameWorld(scope.cut()))) terrain.remove(old.id);
            }
            for (var item : previews) {
                if (!item.cut.sameWorld(scope.cut()) || showing.contains(item)) continue;
                terrain.put(item.id, item.bounds, item.cut, scope.scope());
            }
            showing = previews;
        }
        terrain.update(renderer, visibleArea, y);
    }

    private void discover(long after) {
        discovery.start(new Retrace.Request(Retrace.Action.DISCOVER, null, null, after, 64, new Retrace.Read()), "", (reply, error) -> {
            if (reply == null || reply.status() != Retrace.Status.OK) return;
            for (var entry : reply.entries()) {
                Dimension dimension = (Dimension) entry;
                if (previews.stream().noneMatch(item -> item.cut.sameWorld(dimension.cut()))) continue;
                scope = dimension;
                var session = viewing;
                terrain = new HistoryOverlay(flow, () -> viewing == session && session.valid(flow));
                FrameSchedule.request();
                return;
            }
            if (reply.next() != 0) discover(reply.next());
        });
    }

    private void stopViewing() {
        if (viewing == null) return;
        if (terrain != null) terrain.clear();
        discovery.cancel();
        viewing.release();
        scope = null;
        terrain = null;
        discovery = null;
        viewing = null;
        showing = List.of();
    }

    void drawPreview(IDrawContext context, Preview item) {
        Bounds bounds = item.bounds();
        var a = owner.viewport().mapScreen(bounds.minX(), bounds.minZ());
        var b = owner.viewport().mapScreen(bounds.maxX() + 1.0, bounds.maxZ() + 1.0);
        int color = ThemeManager.getDefaultAccent().getAccentColor();
        ScreenSelection.drawBox(context, (float) a[0], (float) a[1], (float) b[0], (float) b[1], color & 0x0FFFFFFF, color);
        String label = item.editor() + (item.millis() == 0 ? "" : " • " + HistoryTimeline.clock(item.millis()));
        context.drawText(label, (int) Math.min(a[0], b[0]), (int) Math.min(a[1], b[1]) - 11, color, true);
    }

    void preview(UUID id, Bounds bounds, Cut cut, long millis) {
        Note note = new Note(id, Kind.PREVIEW, false, true, "", List.of(), bounds, cut, millis);
        if (!note.equals(local.put(id, note))) {
            changed.put(id, note);
            FrameSchedule.request();
        }
    }

    void remove(UUID id) {
        Note note = local.remove(id);
        changed.remove(id);
        if (note == null) return;
        var key = new Key(Kind.PREVIEW, id);
        if (ready && published.contains(id)) send(Action.REMOVE, note, 0);
        notes.remove(key);
    }

    void clearPreviews() {
        for (UUID id : List.copyOf(local.keySet())) remove(id);
    }

    private UUID send(Action action, Note note, long revision) {
        if (!ready) return null;
        UUID mutation = UUID.randomUUID();
        var request = new Frame(action, ticket, world, mutation, revision, "", note);
        if (note.persist()) pending.put(mutation, request);
        flow.sendMapNote(request, generation);
        return mutation;
    }

    private void disconnect() {
        stopViewing();
        ready = false;
        button.setActive(false);
        if (listener != null) {
            flow.sendMapNote(new Frame(Action.CLOSE, ticket, world), generation);
            try { listener.close(); } catch (Exception ignored) {}
        }
        ticket = null;
        listener = null;
        notes.clear();
        versions.clear();
        published.clear();
        changed.clear();
        previews = List.of();
        cancel();
    }

    @Override public void close() {
        disconnect();
        flow = null;
        generation = -1;
    }

    private void tools() {
        if (tool != null) {
            cancel();
            return;
        }
        ContextMenuWidget[] menu = new ContextMenuWidget[1];
        menu[0] = new ContextMenuWidget.Builder(owner)
            .addIconItem("Add Waypoint", PIN, () -> arm(Kind.WAYPOINT), "Click A Location On The Map")
            .addIconItem("Draw", PEN, () -> arm(Kind.DRAWING), "Drag To Draw On The Map")
            .addSeparator()
            .addToggle("Show Map Notes", visible, value -> { visible = value; if (!value) cancel(); })
            .onClose(() -> owner.remove(menu[0])).build();
        owner.addDrawableChild(menu[0]);
        menu[0].show(button.getX(), button.getY() + button.getHeight());
    }

    private void arm(Kind kind) {
        cancel();
        visible = true;
        tool = kind;
        button.setSelected(true);
        button.setIcon(kind == Kind.WAYPOINT ? PIN : PEN);
        button.setHint(kind == Kind.WAYPOINT ? "Click To Mark • Right Click To Cancel" : "Drag To Draw • Right Click To Cancel");
    }

    private void cancel() {
        if (actions != null) owner.remove(actions);
        actions = null;
        commit = null;
        selected = null;
        if (editor != null) editor.close();
        editor = null;
        name = null;
        saving = null;
        dragging = false;
        stroke.clear();
        if (tool != null) {
            tool = null;
            button.setSelected(false);
            button.setIcon(PIN);
            button.setHint("Map Notes");
        }
    }

    private void label() {
        name = new TextInputWidget.Builder().size(154, 18).placeholder("Name").maxLength(48).onEnter(this::save).onEscape(this::cancel).build();
        var panel = MapCard.panel(tool == Kind.WAYPOINT ? "Waypoint" : "Drawing", 196, this::cancel)
            .addRow("", name).addTitleAction("Save", this::save, PopupWidget.TitleActionRole.PRIMARY).build();
        editor = new MapCard(owner, panel);
    }

    private void save() {
        if (saving != null || tool == null || stroke.isEmpty() || dragging) return;
        String label = name == null ? "" : name.getText().strip();
        for (int i = 0; i < label.length(); i++) {
            if (label.charAt(i) < 32 || label.charAt(i) == 127) {
                new Notification("Use A Single Line For The Name", Notification.Type.WARN);
                return;
            }
        }
        if (label.isBlank() && tool == Kind.WAYPOINT) label = "Waypoint";
        var note = new Note(UUID.randomUUID(), tool, true, true, label, stroke, null, null, 0);
        saving = send(Action.PUT, note, 0);
    }

    boolean click(ReMouseEvent event) {
        if (!ready || !visible || owner.viewport().camera() != null) return false;
        if (event.button() == ReMouseButton.RIGHT && tool != null) {
            cancel();
            return true;
        }
        if (tool == null) {
            if (event.button() == ReMouseButton.MIDDLE) return false;
            Frame hit = null;
            for (Frame frame : notes.values()) {
                if (frame.note().kind() != Kind.PREVIEW && hit(frame.note().points(), event.x(), event.y())) hit = frame;
            }
            if (selected != null) cancel();
            if (hit == null) return false;
            if (event.button() == ReMouseButton.RIGHT) showMenu(hit, (int) event.x(), (int) event.y());
            else {
                selected = hit;
                controls();
            }
            return true;
        }
        if (editor != null || event.button() != ReMouseButton.LEFT) return false;
        if (saving != null) return true;
        strokeStart = stroke.size();
        append(event);
        dragging = stroke.size() > strokeStart;
        return true;
    }

    private void showMenu(Frame frame, int x, int y) {
        Note note = frame.note();
        ContextMenuWidget[] menu = new ContextMenuWidget[1];
        menu[0] = new ContextMenuWidget.Builder(owner)
            .addIconItem(note.kind() == Kind.WAYPOINT ? "Remove Waypoint" : "Remove Drawing", "delete.png", () -> {
                if (notes.get(new Key(note.kind(), note.id())) == frame) send(Action.REMOVE, note, frame.revision());
            }, "Shared By " + frame.author())
            .onClose(() -> owner.remove(menu[0])).build();
        owner.addDrawableChild(menu[0]);
        menu[0].show(x, y);
    }

    boolean drag(ReMouseEvent event) {
        if (!dragging || event.button() != ReMouseButton.LEFT) return false;
        if (tool == Kind.DRAWING) append(event);
        return true;
    }

    boolean release(ReMouseEvent event) {
        if (!dragging || event.button() != ReMouseButton.LEFT) return false;
        dragging = false;
        if (event.action() == ReMouseEvent.Action.CANCELLED) stroke.subList(strokeStart, stroke.size()).clear();
        else if (tool == Kind.WAYPOINT) label();
        else {
            append(event);
            if (stroke.size() == strokeStart + 1) stroke.removeLast();
            if (!stroke.isEmpty()) controls();
        }
        FrameSchedule.request();
        return true;
    }

    private static SquareButtonWidget action(String icon, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().size(18, 18).imagePath(icon).hint(hint).onClick(run).animateLayout(false).entranceAnimation(false).build();
    }

    private void controls() {
        if (actions != null) return;
        var row = new RowWidget.Builder().size(selected == null ? 60 : 39, 18).padding(3).animateLayout(false).entranceAnimation(false);
        if (selected == null) {
            commit = action("checkmark.png", "Save Drawing", this::save);
            commit.setAccent(ThemeManager.getAccent("nice"));
            row.addWidget(commit, action("goback.png", "Undo Last Stroke", () -> {
                if (dragging || saving != null || stroke.isEmpty()) return;
                while (!stroke.isEmpty() && !stroke.removeLast().start()) {}
                if (stroke.isEmpty()) cancel();
            }));
        } else {
            Frame frame = selected;
            row.addWidget(action("delete.png", "Remove From Shared Map", () -> {
                if (selected == frame && saving == null) saving = send(Action.REMOVE, frame.note(), frame.revision());
            }));
        }
        actions = row.addWidget(action("close.png", selected == null ? "Discard Drawing" : "Deselect", this::cancel)).build();
        owner.addDrawableChild(actions);
        FrameSchedule.request();
    }

    private void outline(IDrawContext context, List<Point> points, int color) {
        if (actions == null) return;
        if (commit != null) commit.setActive(saving == null && !dragging);
        int right = owner.getWidth() - owner.getTotalRightSidePanelWidth() - 34;
        int left = owner.getTotalLeftSidePanelWidth() + 4;
        int top = owner.cardTop() + 4, bottom = owner.getHeight() - owner.getTotalBottomSidePanelHeight() - 4;
        double x = Double.POSITIVE_INFINITY, y = x, endX = -x, endY = -x;
        for (var point : points) {
            var pos = screen(point);
            x = Math.min(x, pos[0]);
            y = Math.min(y, pos[1]);
            endX = Math.max(endX, pos[0]);
            endY = Math.max(endY, pos[1]);
        }
        boolean show = !dragging && right - left >= actions.getWidth() && bottom - top >= 18;
        actions.setVisible(show);
        if (!show) return;
        ScreenSelection.drawBox(context, (float) x - 4, (float) y - 4, (float) endX + 4, (float) endY + 4, 0, color);
        MapCard.position(actions, Math.clamp(endX + 4 - actions.getWidth(), left, right - actions.getWidth()),
            Math.clamp(y - 26 < top ? endY + 8 : y - 26, top, bottom - 18));
    }

    private void append(ReMouseEvent event) {
        if (stroke.size() > strokeStart && Math.hypot(event.x() - lastX, event.y() - lastY) < .75) return;
        double[] pos = projection.world(event.x(), event.y());
        int x = (int) Math.floor(pos[0]), z = (int) Math.floor(pos[1]);
        if (x < -30_000_000 || x >= 30_000_000 || z < -30_000_000 || z >= 30_000_000) return;
        Point point = tool == Kind.WAYPOINT ? new Point(x, z)
            : new Point(x, z, Math.min(255, (int) ((pos[0] - x) * 256)), Math.min(255, (int) ((pos[1] - z) * 256)), strokeStart == stroke.size());
        if (stroke.size() > strokeStart && stroke.getLast().worldX() == point.worldX() && stroke.getLast().worldZ() == point.worldZ()) return;
        if (stroke.size() == MapNotes.MAX_POINTS) {
            int remove = -1;
            double best = Double.POSITIVE_INFINITY;
            for (int i = 1; i + 1 < stroke.size(); i++) {
                Point a = stroke.get(i - 1), b = stroke.get(i), c = stroke.get(i + 1);
                if (b.start() || c.start()) continue;
                double score = Math.abs((b.worldX() - a.worldX()) * (c.worldZ() - a.worldZ()) - (b.worldZ() - a.worldZ()) * (c.worldX() - a.worldX()));
                if (score < best) {
                    remove = i;
                    best = score;
                }
            }
            if (remove < 0) return;
            stroke.remove(remove);
            if (remove < strokeStart) strokeStart--;
        }
        stroke.add(point);
        lastX = event.x();
        lastY = event.y();
        FrameSchedule.request();
    }

    private double[] screen(Point point) {
        return owner.viewport().mapScreen(point.worldX(), point.worldZ());
    }

    private boolean hit(List<Point> points, double x, double y) {
        double[] a = screen(points.getFirst());
        if (points.size() == 1) return Math.abs(x - a[0]) <= 8 && Math.abs(y - a[1] + 6) <= 9;
        for (int i = 1; i < points.size(); i++) {
            double[] b = screen(points.get(i));
            if (points.get(i).start()) { a = b; continue; }
            double dx = b[0] - a[0], dy = b[1] - a[1];
            double t = Math.clamp(((x - a[0]) * dx + (y - a[1]) * dy) / Math.max(0.001, dx * dx + dy * dy), 0.0, 1.0);
            if (Math.hypot(x - a[0] - t * dx, y - a[1] - t * dy) < 5) return true;
            a = b;
        }
        return false;
    }

    void draw(IDrawContext context) {
        if (!visible || !ready || owner.viewport().camera() != null) {
            if (actions != null) actions.setVisible(false);
            return;
        }
        int color = ThemeManager.getDefaultAccent().getAccentColor();
        for (Frame frame : notes.values()) {
            Note note = frame.note();
            if (note.kind() != Kind.PREVIEW) draw(context, note.points(), note.label(), color);
        }
        for (var preview : showing) if (scope != null && preview.cut.sameWorld(scope.cut())) drawPreview(context, preview);
        if (selected != null) outline(context, selected.note().points(), color);
        if (!stroke.isEmpty()) {
            if (tool == Kind.DRAWING && stroke.size() > 1) outline(context, stroke, color);
            if (tool == Kind.WAYPOINT || stroke.size() > 1) draw(context, stroke, "", color);
        }
        else if (tool != null) context.drawPixelArt(tool == Kind.WAYPOINT ? PIN : PEN, owner.getMouseX() + 4, owner.getMouseY() - 16, 12, 12);
    }

    private void draw(IDrawContext context, List<Point> points, String label, int color) {
        double[] first = screen(points.getFirst());
        if (points.size() == 1) context.drawPixelArt(PIN, (float) first[0] - 7, (float) first[1] - 14, 14, 14);
        else {
            double[] a = first;
            for (int i = 1; i < points.size(); i++) {
                double[] b = screen(points.get(i));
                if (!points.get(i).start()) context.drawLine((float) a[0], (float) a[1], (float) b[0], (float) b[1], color, 2);
                a = b;
            }
        }
        if (!label.isBlank()) context.drawText(label, (int) first[0] + 8, (int) first[1] - 11, 0xFFFFFFFF, true);
    }
}
