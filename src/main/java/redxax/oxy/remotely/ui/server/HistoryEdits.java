package redxax.oxy.remotely.ui.server;

import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.ScreenSelection;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.RepairJob;
import restudio.resync.protocol.Retrace.Request;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

final class HistoryEdits {
    private final HistoryMap owner;
    private final MapAnnotations annotations;
    private final HistoryOverlay overlay;
    private final InvestigationSession session;
    private final ArrayList<Selection> selections = new ArrayList<>();
    private final LinkedHashMap<UUID, MapAnnotations.Preview> others = new LinkedHashMap<>();
    private final List<Box> occupied = new ArrayList<>();
    private List<MapAnnotations.Preview> remote = List.of();
    private List<Selection> submitted = List.of();
    private Selection active;
    private Dimension world;
    private Cut global;
    private long globalTime;
    private boolean publishing = true;
    private final HistoryCommit commit;

    HistoryEdits(HistoryMap owner, MapAnnotations annotations) {
        this.owner = owner;
        this.annotations = annotations;
        session = owner.session();
        overlay = new HistoryOverlay(session.flow, () -> session.valid(session.flow));
        commit = new HistoryCommit(session, this::settled);
    }

    private record Box(int x, int y, int right, int bottom) {
        boolean intersects(Box other) {
            return x < other.right && other.x < right && y < other.bottom && other.y < bottom;
        }
    }

    private static SquareButtonWidget button(String icon, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().imagePath(icon).hint(hint).size(18, 18).animateLayout(false).entranceAnimation(false).onClick(run).build();
    }

    private final class Selection {
        final UUID id = UUID.randomUUID();
        final Bounds original;
        Bounds bounds;
        final HistoryFrames frames = new HistoryFrames(session, 96);
        final HistoryScale scale = new HistoryScale(this::seek);
        final SquareButtonWidget undo = button("goback.png", "Undo Change In Preview", () -> step(false));
        final SquareButtonWidget redo = button("goforward.png", "Redo Change In Preview", () -> step(true));
        final SquareButtonWidget apply = button("checkmark.png", "Apply Selection", () -> apply(this));
        final SquareButtonWidget menu = button("ContextMenu.png", "Selection Options", this::options);
        final SquareButtonWidget close = button("close.png", "Remove Selection", () -> remove(this));
        final PopupWidget bar;
        final SquareButtonWidget pin = button("history.png", "Zoom To Selection", this::expand);
        double[] a, b;
        boolean collapsed;
        Cut cut;
        long time, desired = -1, resolving, sequence, nextRead;
        boolean busy, follow, overlap, highlightPending;
        Request query, excluded;
        RepairJob repair;
        Cut restored;
        long restoredTime;
        boolean reversing;
        String hint;

        Selection(Bounds original, Bounds bounds, Cut cut, long time) {
            this.original = original;
            this.bounds = bounds;
            this.cut = cut;
            this.time = time;
            var row = new RowWidget.Builder().size(270, 18).padding(3).animateLayout(false).build();
            row.setWidgets(List.of(undo, redo, scale, apply, menu, close));
            apply.setAccent(ThemeManager.getAccent("nice"));
            bar = new PopupWidget.Builder("").setHeaderVisible(false).setResizable(false).setAntiOutOfBound(false)
                .setMinSize(1, 1).size(278, 26).padding(4).rowGap(0).addRow("", row).build();
            bar.setOwnerScreen(owner);
            bar.setCollaborationKey("history:" + id);
            bar.setAnimateLayout(false);
            bar.setAnimateLayoutPosition(false);
            bar.setVisible(true);
            bar.fitContentHeight();
            pin.setVisible(false);
            owner.addDrawableChild(pin);
            owner.addDrawableChild(bar);
            scale.follow(time);
        }

        void sync(Request range) {
            var next = new Request(range.action(), world.cut(), bounds, 0, 64, range.params());
            if (next.equals(query)) return;
            if (query != null && (!query.bounds().equals(bounds) || !query.params().equals(next.params()) || query.action() != next.action())) {
                scale.reset();
                scale.follow(time);
            }
            if (!reversing && time == Long.MAX_VALUE && !cut.equals(world.cut())) {
                cut = world.cut();
                projectTime(this, null);
                publish(this);
            }
            query = next;
            scale.load(session, next, System.currentTimeMillis(), List.of());
        }

        long cursor() { return desired >= 0 ? desired : busy ? resolving : time; }

        boolean journal(boolean forward) {
            return repair != null && repair.selection().bounds().equals(bounds) && !overlap
                && (forward ? repair.redoable() > 0 : repair.undoable() > 0);
        }

        void step(boolean forward) {
            if (commit.busy()) return;
            if (reversing || time == Long.MAX_VALUE && desired < 0 && !busy && journal(forward)) {
                focus(this);
                follow = false;
                if (reversing) set(world.cut(), Long.MAX_VALUE);
                else set(forward ? restored : repair.selection().cut(), forward ? restoredTime : Long.MAX_VALUE, true);
                return;
            }
            HistoryIndex index = scale.index();
            if (index == null || index.size() == 0) return;
            long cursor = cursor();
            var last = index.at(Long.MAX_VALUE);
            if (forward) {
                var point = index.next(cursor);
                if (point == null) return;
                seek(point.time());
            } else {
                var current = cursor >= last.time() ? last : index.at(cursor);
                if (current == null) return;
                var before = index.at(current.time() - 1);
                seek(before == null ? Math.max(0, current.time() - 1) : before.time());
            }
        }

        void seek(long value) {
            var point = scale.point(value);
            seek(value, point == null || point.time() != value ? 0 : point.sequence());
        }

        void seek(long value, long exact) {
            if (commit.busy()) return;
            focus(this);
            follow = false;
            reversing = false;
            desired = value;
            sequence = exact;
            scale.follow(value);
            FrameSchedule.request();
        }

        void resolve(long now) {
            if (desired < 0 || busy) return;
            if (now < nextRead) {
                FrameSchedule.deadline(nextRead);
                return;
            }
            busy = true;
            long at = resolving = desired;
            desired = -1;
            nextRead = now + 45;
            Filter filter = new Filter(sequence, Long.MIN_VALUE, sequence == 0 ? at : Long.MAX_VALUE, 0, null, null, null);
            var request = new Request(Action.RESOLVE, world.cut(), bounds, 0, 1, filter);
            frames.load(overlay.terrainRequest(id, request), frame -> {
                busy = false;
                if (frame != null) {
                    var next = frame.target();
                    if (desired < 0 || scale.dragging()) {
                        time = at;
                        cut = next;
                        if (desired < 0) scale.reveal(at);
                        changed(this, frame);
                        highlightPending = true;
                    }
                } else if (desired < 0) {
                    scale.follow(time);
                    new Notification("No Earlier Terrain Recorded Here", Notification.Type.WARN);
                }
                FrameSchedule.request();
            });
        }

        void options() {
            if (!selections.contains(this)) return;
            focus(this);
            var items = new ContextMenuWidget.Builder(owner)
                .addToggle("Follow Global Time", follow, value -> {
                    follow = value;
                    if (value) useGlobal();
                }).addIconItem("Inspect Changes", "search.png", owner::inspectActive, "Search Within This Area")
                .addIconItem("Reset Preview", "reload.png", () -> {
                    follow = false;
                    set(world.cut(), Long.MAX_VALUE);
                }, "Show Latest Recorded Terrain");
            if (excluded != null) {
                var job = excluded;
                items.addIconItem("Review Exclusions", "info.png", () -> owner.reviewJob(job), "See Why Blocks Were Skipped");
            }
            if (canRepair() && !reversing) {
                items.addIconItem("Review Repair", "history.png", () -> review(this), "Review Exclusions Or Force Repair");
            }
            owner.showContextMenu(menu.getX(), menu.getY() + 20, items);
        }

        void set(Cut next, long at) {
            set(next, at, false);
        }

        void set(Cut next, long at, boolean journal) {
            reversing = journal;
            frames.cancel();
            busy = false;
            desired = -1;
            time = at;
            cut = next;
            scale.follow(at);
            highlightPending = true;
            changed(this);
        }

        void useGlobal() {
            set(global == null ? world.cut() : global, global == null ? Long.MAX_VALUE : globalTime);
        }

        String stamp() {
            if (reversing) return repair.undoable() > 0 ? "Undo Repair" : "Redo Repair";
            return time == Long.MAX_VALUE ? "Latest" : HistoryTimeline.clock(time);
        }

        boolean edited() { return reversing || cut.sequence() < world.cut().sequence() && time != Long.MAX_VALUE; }

        void update(long now) {
            resolve(now);
            if (highlightPending && !scale.dragging() && !busy && desired < 0) {
                highlightPending = false;
                if (active == this) owner.highlightLocal(time, scale.point(time));
            }
            String state = overlay.state(id);
            boolean waiting = busy || desired >= 0 || commit.busy();
            var index = scale.index();
            boolean latest = cursor() == Long.MAX_VALUE;
            undo.setActive(!commit.busy() && (reversing ? journal(true) : latest && journal(false) || index != null && index.at(cursor()) != null));
            redo.setActive(!commit.busy() && (reversing ? journal(false) : latest && journal(true) || index != null && index.next(cursor()) != null));
            apply.setActive(canRepair() && edited() && !waiting && !scale.dragging() && !state.equals("Loading"));
            close.setActive(!commit.busy());
            menu.setActive(!commit.busy());
            String next = (overlap ? "Overlap • Last Edit Wins\n" : "") + stamp()
                + " • Y " + bounds.minY() + (bounds.maxY() == bounds.minY() ? "" : " To " + bounds.maxY())
                + (state.isEmpty() ? "" : "\n" + state);
            if (!next.equals(hint)) {
                hint = next;
                if (active == this) owner.updateStatus();
                undo.setHint(reversing ? "Cancel Redo" : latest && journal(false) ? "Preview Undo Repair" : "Undo Change In Preview");
                redo.setHint(reversing ? "Cancel Undo" : latest && journal(true) ? "Preview Redo Repair" : "Redo Change In Preview");
                menu.setHint("Selection Options\n" + hint);
                apply.setHint("Apply Selection\n" + hint);
                menu.setAccent(overlap ? ThemeManager.getAccent("danger") : follow ? ThemeManager.getAccent("calm") : ThemeManager.getDefaultAccent());
            }
        }

        void expand() {
            if (!selections.contains(this)) return;
            focus(this);
            owner.glide((bounds.minX() + bounds.maxX() + 1) * .5, (bounds.minZ() + bounds.maxZ() + 1) * .5, true);
        }

        Box project() {
            a = owner.viewport().mapScreen(bounds.minX(), bounds.minZ());
            b = owner.viewport().mapScreen(bounds.maxX() + 1.0, bounds.maxZ() + 1.0);
            return new Box((int) Math.round(Math.min(a[0], b[0])), (int) Math.round(Math.min(a[1], b[1])),
                (int) Math.round(Math.max(a[0], b[0])), (int) Math.round(Math.max(a[1], b[1])));
        }

        void place(Box area, int left, int top, int right, int bottom, boolean show) {
            int count = Math.min(13, scale.eventSeries().size());
            float zoom = owner.viewport().zoom();
            int desiredWidth = 132 + Math.round(Math.min(146, Math.max(0, count - 1) * 12) * Math.min(1, zoom / 3));
            if (!scale.dragging()) collapsed = zoom < (collapsed ? 1.3f : 1f) || right - left < 138;
            int width = collapsed ? 18 : Math.min(desiredWidth, right - left);
            boolean visible = show && width >= 18 && right > area.x && left < area.right && top < area.bottom && bottom > area.y;
            if (visible && !scale.dragging()) {
                int h = collapsed ? 18 : bar.getHeight();
                int x = Math.clamp(area.right + 5, left, right - width);
                if (x < area.right && area.x - width - 5 >= left) x = area.x - width - 5;
                int y = Math.max(top, Math.min(bottom - h, x < area.right && x + width > area.x ? area.y - h - 5 : area.y));
                Box chosen = null;
                for (int step = 0; step <= occupied.size() * 2 + 2; step++) {
                    int py = y + (step % 2 == 0 ? -step / 2 : (step + 1) / 2) * (h + 3);
                    if (py < top || py + h > bottom) continue;
                    Box option = new Box(x, py, x + width, py + h);
                    if (occupied.stream().noneMatch(option::intersects)) {
                        chosen = option;
                        break;
                    }
                }
                visible = chosen != null;
                if (visible) {
                    occupied.add(chosen);
                    if (!collapsed && bar.getWidth() != width) bar.setWidth(width);
                    double ax = x < area.x ? Math.min(a[0], b[0]) : Math.max(a[0], b[0]);
                    double ay = Math.min(a[1], b[1]);
                    MapCard.position(collapsed ? pin : bar, chosen.x + (x == left || x == right - width ? 0 : ax - Math.round(ax)),
                        chosen.y + (chosen.y == top || chosen.y == bottom - h ? 0 : ay - Math.round(ay)));
                }
            }
            if (pin.isVisible() != (visible && collapsed)) pin.setVisible(visible && collapsed);
            if (bar.isVisible() != (visible && !collapsed)) bar.setVisible(visible && !collapsed);
        }

        void dispose() {
            frames.cancel();
            scale.reset();
            owner.remove(pin);
            owner.remove(bar);
            overlay.remove(id);
            annotations.remove(id);
        }
    }

    void entries(ContextMenuWidget.Builder menu) {
        menu.addSubmenu("Selections", page -> {
            for (var item : selections.reversed()) {
                Bounds b = item.bounds;
                String name = b.minX() + ", " + b.minZ() + " • " + item.stamp();
                page.addIconItem(name, "map.png", () -> {
                    if (!selections.contains(item)) return;
                    item.expand();
                }, "Locate Selection");
            }
        }, "Go To A Pinned Preview");
    }

    boolean multiple() { return selections.size() > 1; }

    String status() {
        if (commit.busy()) return "Applying Block Repairs";
        if (active == null) return "";
        String state = overlay.state(active.id);
        return active.stamp() + (state.isBlank() ? "" : " • " + state) + (active.overlap ? " • Overlap" : "");
    }

    boolean historical(int x, int y, int z) {
        for (var item : selections.reversed()) if (item.bounds.contains(x, y, z)) return item.edited();
        for (var item : others.values()) if (item.bounds().contains(x, y, z) && item.millis() != 0) return true;
        return false;
    }

    private boolean canRepair() { return session.flow.retraceActions().contains(Action.REPAIR_SELECTION); }
    boolean any() { return !selections.isEmpty(); }
    boolean editing() { return active != null; }
    boolean busy() { return commit.busy(); }

    void select(Bounds bounds, Request range, Cut shown, long time) {
        if (world == null || commit.busy()) return;
        for (Selection existing : selections) {
            if (existing.bounds.equals(bounds)) {
                focus(existing);
                return;
            }
        }
        var item = new Selection(range.bounds(), bounds, shown == null ? world.cut() : shown, shown == null ? Long.MAX_VALUE : time);
        item.sync(range);
        selections.add(item);
        changed(item);
        focus(item);
    }

    void sync(Dimension dimension, Request query) {
        world = dimension;
        for (var selection : selections) selection.sync(query);
    }

    void global(Cut cut, long millis) {
        if (commit.busy() || Objects.equals(global, cut) && globalTime == millis) return;
        global = cut;
        globalTime = millis;
        for (var item : List.copyOf(selections)) {
            if (item.follow) item.useGlobal();
            else if (item.time == Long.MAX_VALUE && !item.reversing) projectTime(item, null);
        }
    }

    void blur() { active = null; }

    Bounds heights(Integer low, Integer high) {
        if (active == null) return null;
        Bounds b = active.original;
        if (commit.busy() || b.minY() == b.maxY()) return active.bounds;
        var next = new Bounds(b.minX(), low == null ? b.minY() : low, b.minZ(), b.maxX(), high == null ? b.maxY() : high, b.maxZ());
        if (!next.equals(active.bounds)) {
            active.bounds = next;
            active.set(active.cut, active.time);
        }
        return next;
    }

    private void focus(Selection item) {
        if (active == item) return;
        active = item;
        item.highlightPending = true;
        owner.focusSelection(item.bounds);
    }

    void seek(Change change, boolean before) {
        if (active != null) active.seek(before ? Math.max(0, change.time() - 1) : change.time(), before ? 0 : change.sequence());
    }

    void seek(Cut cut, long millis) {
        if (active == null || commit.busy()) return;
        active.follow = false;
        active.set(cut, millis);
    }

    private void changed(Selection item) {
        changed(item, null);
    }

    private void changed(Selection item, RecordedMap.Frame frame) {
        selections.remove(item);
        selections.add(item);
        overlaps();
        projectTime(item, frame);
        publish(item);
    }

    private void projectTime(Selection item, RecordedMap.Frame frame) {
        if (global == null && item.time == Long.MAX_VALUE && !item.reversing && !item.overlap) overlay.remove(item.id);
        else overlay.put(item.id, item.bounds, item.cut, world.scope(), frame);
    }

    private void publish(Selection item) {
        if (publishing) annotations.preview(item.id, item.bounds, item.cut, item.time == Long.MAX_VALUE ? 0 : item.time);
    }

    void publishing(boolean enabled) {
        publishing = enabled;
        if (enabled) selections.forEach(this::publish);
        else annotations.clearPreviews();
    }

    private void overlaps() {
        for (var item : selections) item.overlap = false;
        for (int i = 0; i < selections.size(); i++) {
            var a = selections.get(i);
            for (int j = i + 1; j < selections.size(); j++) {
                var b = selections.get(j);
                if (HistoryRegions.overlaps(a.bounds, b.bounds)) a.overlap = b.overlap = true;
            }
        }
    }

    private void remove(Selection item) {
        if (!selections.remove(item)) return;
        item.dispose();
        overlaps();
        if (active == item) {
            active = null;
            owner.focusSelection(null);
        } else if (selections.isEmpty()) owner.focusSelection(null);
        else owner.toolbar();
    }

    void dismiss() {
        if (commit.busy() || !any()) return;
        for (var item : selections) item.dispose();
        selections.clear();
        active = null;
        owner.focusSelection(null);
    }

    boolean removeAt(int x, int z) {
        if (commit.busy()) return false;
        for (int i = selections.size() - 1; i >= 0; i--) {
            Selection item = selections.get(i);
            if (!item.bounds.contains(x, item.bounds.minY(), z)) continue;
            remove(item);
            return true;
        }
        return false;
    }

    void clear() {
        for (var item : selections) item.dispose();
        selections.clear();
        active = null;
        others.clear();
        submitted = List.of();
        remote = List.of();
        global = null;
        world = null;
        overlay.clear();
        commit.close();
    }

    boolean scroll(ReScrollEvent event) {
        for (var item : selections) if (item.bar.isVisible() && item.scale.mouseScrolled(event)) return true;
        return false;
    }

    void update(long now, Bounds visible, Integer height, WorldMapRenderer renderer) {
        commit.tick(now);
        if (world == null) return;
        if (remote != annotations.remote()) syncRemote(annotations.remote());
        boolean camera = owner.viewport().camera() != null;
        for (var item : List.copyOf(selections)) {
            if (camera) {
                item.bar.setVisible(false);
                item.pin.setVisible(false);
            }
            item.update(now);
        }
        overlay.update(renderer, visible, height);
    }

    private void syncRemote(List<MapAnnotations.Preview> previews) {
        remote = previews;
        others.entrySet().removeIf(entry -> {
            if (remote.stream().anyMatch(value -> value.id().equals(entry.getKey()))) return false;
            overlay.remove(entry.getKey());
            return true;
        });
        for (var value : remote) {
            if (!value.cut().sameWorld(world.cut()) || selections.stream().anyMatch(item -> item.id.equals(value.id()))) continue;
            if (!value.equals(others.put(value.id(), value))) overlay.put(value.id(), value.bounds(), value.cut(), world.scope());
        }
    }

    void draw(IDrawContext context, int left, int top, int right, int bottom, int inset, boolean controls) {
        if (world == null || right <= left || bottom <= top) return;
        if (!any() && others.isEmpty()) return;
        boolean dim = false;
        var outside = List.of(new Bounds(left, 0, top, right - 1, 0, bottom - 1));
        occupied.clear();
        for (var item : selections.reversed()) {
            Box box = item.project();
            item.place(box, left + 4, top + 4, right - inset - 4, bottom - 4, controls);
            if (!item.collapsed && box.x < box.right && box.y < box.bottom && box.x < right && box.right > left && box.y < bottom && box.bottom > top) {
                dim = true;
                outside = HistoryRegions.subtract(outside, new Bounds(box.x, 0, box.y, box.right - 1, 0, box.bottom - 1));
            }
        }
        if (dim) for (var rect : outside) context.fill(rect.minX(), rect.minZ(), rect.maxX() + 1, rect.maxZ() + 1, 0x66000000);
        for (var item : selections) {
            int color = ThemeManager.getAccent(item == active ? "nice" : "calm").getAccentColor();
            ScreenSelection.drawBox(context, (float) item.a[0], (float) item.a[1], (float) item.b[0], (float) item.b[1], 0, color);
        }
        for (var item : others.values()) annotations.drawPreview(context, item);
    }

    void applyAll() { apply(null); }

    private void review(Selection item) {
        if (!item.edited()) {
            new Notification("Rewind This Selection First", Notification.Type.WARN);
            return;
        }
        var parts = parts(item);
        if (parts.size() == 1) owner.reviewLocal(parts.getFirst(), item.cut, item.time);
        else new Notification("Select A Single Uncovered Area To Review", Notification.Type.WARN);
    }

    private List<Bounds> parts(Selection item) {
        List<Bounds> parts = List.of(item.bounds);
        for (int i = selections.indexOf(item) + 1; i < selections.size(); i++) parts = HistoryRegions.subtract(parts, selections.get(i).bounds);
        return parts;
    }

    private void apply(Selection only) {
        if (commit.busy() || !canRepair()) return;
        var targets = new ArrayList<HistoryCommit.Target>();
        var applying = new ArrayList<Selection>();
        for (var item : selections) {
            if (only != null && item != only && !HistoryRegions.overlaps(only.bounds, item.bounds)) continue;
            if (item.busy || item.desired >= 0 || item.scale.dragging() || overlay.state(item.id).equals("Loading")) {
                new Notification("Wait For The Selection To Load", Notification.Type.WARN);
                return;
            }
            if (only != null && item != only || !item.edited()) continue;
            var regions = parts(item);
            if (item.reversing && (item.overlap || !item.bounds.equals(item.repair.selection().bounds()))) {
                new Notification("Selection Changed • Reset Preview First", Notification.Type.WARN);
                return;
            }
            if (!regions.isEmpty()) applying.add(item);
            for (var bounds : regions) targets.add(new HistoryCommit.Target(bounds, item.cut, (Filter) item.query.params(), item.query.action() == Action.PLAYER_ACTIVITY, item.reversing ? item.repair : null));
        }
        if (targets.isEmpty()) {
            new Notification("Rewind An Uncovered Selection First", Notification.Type.WARN);
            return;
        }
        submitted = List.copyOf(applying);
        commit.start(world, targets);
        if (!commit.busy()) submitted = List.of();
        owner.updateStatus();
    }

    private void settled(boolean clean) {
        var review = commit.review();
        for (var item : submitted) {
            var job = commit.completed(item.bounds);
            item.excluded = review != null && HistoryRegions.overlaps(item.bounds, review.bounds()) ? review : null;
            if (job == null && !clean) continue;
            if (!item.reversing) {
                item.restored = item.cut;
                item.restoredTime = item.time;
            }
            item.repair = job != null && job.changed() == job.eligible() && job.unsupported() == 0 && item.excluded == null ? job : null;
            if (job != null && job.changed() == 0 && !item.reversing) continue;
            item.follow = false;
            item.set(world.cut(), Long.MAX_VALUE);
        }
        submitted = List.of();
        owner.committed();
    }
}
