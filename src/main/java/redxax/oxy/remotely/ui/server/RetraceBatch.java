package redxax.oxy.remotely.ui.server;

import restudio.rebase.resync.RetraceClient;
import restudio.rescreen.platform.Async;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Compare;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class RetraceBatch {
    private static final int PAGE_SIZE = 128;
    private static final int MAX_PAGES = 20;
    private static final Comparator<Region> ORDER = Comparator.comparingInt(Region::x).thenComparingInt(Region::z).thenComparingInt(Region::y);

    record Region(int x, int y, int z) {
        static Region at(int x, int y, int z) { return new Region(x & ~15, y & ~15, z & ~15); }
    }

    record Cell(Region region, int index) {
        static Cell at(int x, int y, int z) {
            return new Cell(Region.at(x, y, z), (y & 15) << 8 | (z & 15) << 4 | (x & 15));
        }
        int x() { return region.x + (index & 15); }
        int y() { return region.y + (index >> 8); }
        int z() { return region.z + (index >> 4 & 15); }
        String id() { return "changed/" + x() + "/" + y() + "/" + z(); }
        String coords() { return x() + ", " + y() + ", " + z(); }
    }

    record Edit(String before, String after) {}
    record RegionChanges(Region region, Map<Integer, Edit> edits) {}
    record Group(List<RegionChanges> regions) {
        boolean contains(Region region) {
            return regions.stream().anyMatch(changes -> changes.region.equals(region));
        }

        boolean overlaps(Group other) {
            return regions.stream().anyMatch(changes -> other.contains(changes.region));
        }
    }
    record Index(List<Group> groups, int changes, String warning) {}
    private record Interval(Change first, Change last) {}

    private final RetraceClient client;
    private final Cut cut;
    private final Bounds area;
    private final Action action;
    private final Retrace.Params params;
    private final BooleanSupplier active;
    private final boolean players;
    private final Map<Cell, Interval> changes = new LinkedHashMap<>();
    private boolean gaps;
    private boolean previewed;
    private String warning = "";

    RetraceBatch(RetraceClient client, Cut cut, Cut other, Bounds area, Filter filter, boolean players, BooleanSupplier active) {
        this.client = client;
        this.cut = cut;
        this.area = area;
        this.active = active;
        this.players = players;
        action = other == null ? readAction(client, filter, players) : Action.COMPARE;
        params = other == null ? blockFilter(filter) : new Compare(other);
    }

    private static Action readAction(RetraceClient client, Filter filter, boolean players) {
        if (!players) return Action.INSPECT;
        var grants = client.retraceActions();
        if (grants.contains(Action.PLAYER_ACTIVITY) && (filter.actor() == 0 || filter.actorId() != null)) return Action.PLAYER_ACTIVITY;
        return grants.contains(Action.ACTIVITY) ? Action.ACTIVITY : Action.INSPECT;
    }

    private static Filter blockFilter(Filter filter) {
        if (filter.action() != null || filter.transfer() != null) return filter;
        return new Filter(filter.first(), filter.from(), filter.until(), filter.actor(), Retrace.BLOCK_CHANGE,
            filter.cause(), null, filter.actorId());
    }

    Async<Index> load(Consumer<Index> preview) {
        return page(0, 0, preview).thenApplyAsync(ignored -> index());
    }

    private Async<Void> page(long cursor, int count, Consumer<Index> preview) {
        if (!active.getAsBoolean()) return Async.failed(new IllegalStateException("History Access Changed"));
        Request request = new Request(action, cut, area, cursor, PAGE_SIZE, params);
        return client.retrace(request).handle((reply, failure) -> {
            if (failure != null || reply == null || reply.status() != Status.OK) {
                warning = changes.isEmpty() ? "Could Not Read Changes In This Area" : "Some Changes Could Not Be Loaded";
                if (reply != null && !reply.message().isBlank()) warning = reply.message();
                return 0L;
            }
            if (reply.coverage() == Coverage.UNSEEN && changes.isEmpty()) warning = "This Area Was Not Recorded";
            gaps |= reply.coverage() == Coverage.GAP || reply.coverage() == Coverage.HIDDEN || reply.coverage() == Coverage.STALE;
            for (var entry : reply.entries()) {
                if (!(entry instanceof Change change) || change.action() != Retrace.BLOCK_CHANGE || !area.contains(change.x(), change.y(), change.z())) continue;
                if (players && (change.actorId() == null || change.actorId().equals(cut.authority()) || change.coverage() != Coverage.COMPLETE)) continue;
                Cell cell = Cell.at(change.x(), change.y(), change.z());
                changes.merge(cell, new Interval(change, change), (old, next) -> new Interval(
                    old.first.sequence() <= next.first.sequence() ? old.first : next.first,
                    old.last.sequence() >= next.last.sequence() ? old.last : next.last));
            }
            long next = reply.next();
            if (next != 0 && (count + 1 >= MAX_PAGES || next <= cursor)) {
                warning = "More Changes Beyond The Preview Limit";
                return 0L;
            }
            return next;
        }).thenCompose(next -> {
            if (next == 0) return Async.completed(null);
            if (previewed || changes.isEmpty()) return page(next, count + 1, preview);
            previewed = true;
            return Async.supplyAsync(this::index).thenCompose(first -> {
                if (!active.getAsBoolean()) return Async.failed(new IllegalStateException("History Access Changed"));
                if (!first.groups().isEmpty()) preview.accept(first);
                return page(next, count + 1, preview);
            });
        });
    }

    private Index index() {
        var regions = new LinkedHashMap<Region, LinkedHashMap<Integer, Edit>>();
        changes.forEach((cell, interval) -> {
            if (action != Action.COMPARE && interval.first.before().equals(interval.last.after())) return;
            regions.computeIfAbsent(cell.region, ignored -> new LinkedHashMap<>())
                .put(cell.index, new Edit(interval.first.before(), interval.last.after()));
        });
        var unassigned = new HashSet<>(regions.keySet());
        var groups = new ArrayList<Group>();
        for (Region anchor : regions.keySet().stream().sorted(ORDER).toList()) {
            if (!unassigned.contains(anchor)) continue;
            List<Region> neighbors = cluster(anchor, unassigned);
            unassigned.removeAll(neighbors);
            groups.add(new Group(neighbors.stream().sorted(ORDER)
                .map(region -> new RegionChanges(region, Map.copyOf(regions.get(region)))).toList()));
        }
        int visible = regions.values().stream().mapToInt(Map::size).sum();
        return new Index(List.copyOf(groups), visible, warning.isBlank() && gaps ? "This Selection Has Incomplete History" : warning);
    }

    private static List<Region> cluster(Region anchor, Set<Region> unassigned) {
        List<Region> best = List.of(anchor);
        for (int dx = 0; dx >= -16; dx -= 16) {
            for (int dz = 0; dz >= -16; dz -= 16) {
                for (int dy = 0; dy >= -16; dy -= 16) {
                    var nearby = new ArrayList<Region>(8);
                    for (int x = dx; x <= dx + 16; x += 16) {
                        for (int z = dz; z <= dz + 16; z += 16) {
                            for (int y = dy; y <= dy + 16; y += 16) {
                                var region = new Region(anchor.x + x, anchor.y + y, anchor.z + z);
                                if (unassigned.contains(region)) nearby.add(region);
                            }
                        }
                    }
                    if (nearby.size() > best.size()) best = nearby;
                    if (best.size() == 8) return best;
                }
            }
        }
        return best;
    }
}
