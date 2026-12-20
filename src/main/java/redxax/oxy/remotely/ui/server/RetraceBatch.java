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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class RetraceBatch {
    private static final int PAGE_SIZE = 128;
    private static final int DETAIL_BUDGET = 16 << 20;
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
    record RegionChanges(Region region, Map<Integer, Edit> edits, int count) {
        RegionChanges(Region region, Map<Integer, Edit> edits) { this(region, edits, edits.size()); }
        boolean deferred() { return count > edits.size(); }
    }
    record Group(List<RegionChanges> regions) {
        boolean contains(Region region) {
            return regions.stream().anyMatch(changes -> changes.region.equals(region));
        }

        boolean overlaps(Group other) {
            return regions.stream().anyMatch(changes -> other.contains(changes.region));
        }
    }
    record Index(List<Group> groups, int changes, String warning) {}
    private record Interval(long first, long last, String before, String after) {
        Interval include(Change value) {
            return new Interval(Math.min(first, value.sequence()), Math.max(last, value.sequence()),
                value.sequence() < first ? value.before() : before, value.sequence() > last ? value.after() : after);
        }
    }

    private static final class Section {
        final Map<Integer, Interval> values = new HashMap<>();
        long size;
        int count;
        boolean deferred;

        void add(int cell, Change change) {
            if (deferred) {
                count++;
                return;
            }
            Interval old = values.get(cell);
            var next = old == null ? new Interval(change.sequence(), change.sequence(), change.before(), change.after()) : old.include(change);
            if (old != null) size -= 2L * (old.before.length() + old.after.length());
            else size += 128;
            size += 2L * (next.before.length() + next.after.length());
            values.put(cell, next);
            count++;
        }
    }

    private final RetraceClient client;
    private final Cut cut;
    private final Bounds area;
    private final Action action;
    private final Retrace.Params params;
    private final BooleanSupplier active;
    private final boolean players;
    private final Map<Region, Section> changes = new LinkedHashMap<>();
    private long bytes, cursor;
    private boolean local;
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
        return Async.repeat(() -> page(preview), () -> true).thenApplyAsync(ignored -> {
            var result = index();
            changes.clear();
            return result;
        });
    }

    Async<Group> details(Group group, BooleanSupplier current) {
        if (group.regions.stream().noneMatch(RegionChanges::deferred)) return Async.completed(group);
        var regions = group.regions.stream().map(RegionChanges::region).toList();
        var bounds = new Bounds(Math.max(area.minX(), regions.stream().mapToInt(Region::x).min().orElseThrow()),
            Math.max(area.minY(), regions.stream().mapToInt(Region::y).min().orElseThrow()),
            Math.max(area.minZ(), regions.stream().mapToInt(Region::z).min().orElseThrow()),
            Math.min(area.maxX(), regions.stream().mapToInt(Region::x).max().orElseThrow() + 15),
            Math.min(area.maxY(), regions.stream().mapToInt(Region::y).max().orElseThrow() + 15),
            Math.min(area.maxZ(), regions.stream().mapToInt(Region::z).max().orElseThrow() + 15));
        Cut other = params instanceof Compare compare ? compare.other() : null;
        Filter filter = params instanceof Filter selected ? selected : null;
        var load = new RetraceBatch(client, cut, other, bounds, filter, players, current);
        load.local = true;
        load.previewed = true;
        return load.load(ignored -> {}).thenApply(index -> {
            if (!load.warning.isBlank()) throw new IllegalStateException(load.warning);
            return new Group(index.groups.stream().flatMap(value -> value.regions.stream()).filter(value -> group.contains(value.region)).toList());
        });
    }

    private Async<Boolean> page(Consumer<Index> preview) {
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
                var section = changes.computeIfAbsent(cell.region, ignored -> new Section());
                bytes -= section.size;
                section.add(cell.index, change);
                bytes += section.size;
                if (!local && bytes > DETAIL_BUDGET) {
                    bytes -= section.size;
                    section.values.clear();
                    section.size = 0;
                    section.deferred = true;
                }
            }
            if (reply.next() != 0 && reply.next() <= cursor) throw new IllegalStateException("History Cursor Did Not Advance");
            return reply.next();
        }).thenCompose(next -> {
            cursor = next;
            if (next == 0 || previewed || changes.isEmpty()) return Async.completed(next == 0);
            return Async.supplyAsync(this::index).thenApply(first -> {
                if (!active.getAsBoolean()) throw new IllegalStateException("History Access Changed");
                if (!first.groups().isEmpty()) {
                    previewed = true;
                    preview.accept(first);
                }
                return false;
            });
        });
    }

    private Index index() {
        var regions = new LinkedHashMap<Region, RegionChanges>();
        changes.forEach((region, section) -> {
            if (section.deferred) {
                regions.put(region, new RegionChanges(region, Map.of(), section.count));
                return;
            }
            var edits = new LinkedHashMap<Integer, Edit>();
            section.values.forEach((index, interval) -> {
                if (action != Action.COMPARE && interval.before.equals(interval.after)) return;
                edits.put(index, new Edit(interval.before, interval.after));
            });
            if (!edits.isEmpty()) regions.put(region, new RegionChanges(region, Map.copyOf(edits)));
        });
        var unassigned = new HashSet<>(regions.keySet());
        var groups = new ArrayList<Group>();
        for (Region anchor : regions.keySet().stream().sorted(ORDER).toList()) {
            if (!unassigned.contains(anchor)) continue;
            List<Region> neighbors = cluster(anchor, unassigned);
            unassigned.removeAll(neighbors);
            groups.add(new Group(neighbors.stream().sorted(ORDER)
                .map(regions::get).toList()));
        }
        int visible = regions.values().stream().mapToInt(RegionChanges::count).sum();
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
