package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.ui.server.RetraceBatch.Cell;
import redxax.oxy.remotely.ui.server.RetraceBatch.Group;
import redxax.oxy.remotely.ui.server.RetraceBatch.Region;
import redxax.oxy.remotely.ui.server.RetraceBatch.RegionChanges;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rebase.resync.RetraceClient;
import restudio.rescreen.platform.Async;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.RetraceSection;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class RetraceDiffModel {
    private static final int MAX_CONTEXT = 5;
    private static final int REQUESTS = 4;
    private static final Comparator<Cell> CELL_ORDER = Comparator.comparingInt(Cell::y).thenComparingInt(Cell::z).thenComparingInt(Cell::x);

    record Side(MinecraftScene scene, Map<Cell, String> details, String warning) {}
    enum Kind { ADDED, REMOVED, REPLACED, RECORDED }
    record View(Region origin, Side before, Side after, List<Cell> changes, Map<Cell, Kind> kinds) {}
    record Progress(int loaded, int total) {}
    private record Section(RetraceSectionView view, String missing) {}
    private record Key(Cut cut, Region region) {}
    private record Piece(Region region, Section section, Set<Integer> changes, Map<Integer, String> evidence) {}

    static final class Archive {
        private final Map<Key, Section> sections = Collections.synchronizedMap(new LinkedHashMap<>(32, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Key, Section> eldest) {
                return size() > 48;
            }
        });
    }

    static Async<View> load(RetraceClient client, Archive archive, Cut later, Cut earlier, Group group, Bounds area, boolean audit,
                            boolean transfer, BooleanSupplier current, Consumer<View> preview, Consumer<Progress> progress) {
        var core = new LinkedHashMap<Region, RegionChanges>();
        for (RegionChanges changes : group.regions()) core.put(changes.region(), changes);
        var regions = later == null ? List.copyOf(core.keySet()) : neighborhood(core);
        var keys = new ArrayList<Key>();
        for (Region region : regions) {
            keys.add(new Key(later, region));
            if (earlier != null && !earlier.equals(later)) keys.add(new Key(earlier, region));
        }
        var resident = new LinkedHashMap<Key, Section>();
        Region origin = origin(regions);
        int start = core.size() * (earlier == null || earlier.equals(later) ? 1 : 2);
        return read(client, archive, keys, resident, 0, start, current, progress).thenCompose(ignored -> {
            if (resident.size() == keys.size()) {
                return Async.supplyAsync(() -> prepare(later, earlier, core, resident, origin, area, audit, transfer));
            }
            return Async.supplyAsync(() -> prepare(later, earlier, core, resident, origin, area, audit, transfer)).thenCompose(first -> {
                if (current.getAsBoolean()) preview.accept(first);
                return read(client, archive, keys, resident, start, keys.size(), current, progress)
                    .thenApplyAsync(result -> prepare(later, earlier, core, resident, origin, area, audit, transfer));
            });
        });
    }

    private static Async<Void> read(RetraceClient client, Archive archive, List<Key> keys, Map<Key, Section> resident, int start, int end,
                                    BooleanSupplier current, Consumer<Progress> progress) {
        if (!current.getAsBoolean()) return Async.failed(new IllegalStateException("History Access Changed"));
        if (start >= end) return Async.completed(null);
        int limit = Math.min(start + REQUESTS, end);
        var requests = new ArrayList<Async<Section>>(limit - start);
        for (int i = start; i < limit; i++) requests.add(read(client, archive, keys.get(i), current));
        return Async.allOf(requests.toArray(Async<?>[]::new)).thenCompose(ignored -> {
            if (!current.getAsBoolean()) return Async.failed(new IllegalStateException("History Access Changed"));
            for (int i = start; i < limit; i++) resident.put(keys.get(i), requests.get(i - start).getNow(null));
            progress.accept(new Progress(resident.size(), keys.size()));
            return read(client, archive, keys, resident, limit, end, current, progress);
        });
    }

    private static Async<Section> read(RetraceClient client, Archive archive, Key key, BooleanSupplier current) {
        if (key.cut == null) return Async.completed(new Section(new RetraceSectionView(null), "Section Context Unavailable"));
        Section cached = archive.sections.get(key);
        if (cached != null) return Async.completed(cached);
        Region region = key.region;
        return new RetraceProjection(client, key.cut, Action.SECTION, region.x() >> 4, region.y() >> 4, region.z() >> 4, current).section()
            .handle((value, error) -> {
                var result = new Section(new RetraceSectionView(value), error == null ? "" : missing(error));
                if (error == null && current.getAsBoolean()) archive.sections.put(key, result);
                return result;
            });
    }

    static String missing(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank() ? "Recorded Section Unavailable" : error.getMessage();
    }

    private static List<Region> neighborhood(Map<Region, RegionChanges> core) {
        var plan = new LinkedHashSet<>(core.keySet());
        var candidates = new LinkedHashSet<Region>();
        for (RegionChanges entry : core.values()) {
            Region region = entry.region();
            if (entry.edits().isEmpty()) candidates.add(new Region(region.x(), region.y() - 16, region.z()));
            for (int index : entry.edits().keySet()) {
                var cell = new Cell(region, index);
                int minX = (cell.x() - 5) & ~15, maxX = (cell.x() + 5) & ~15;
                int minY = (cell.y() - 6) & ~15, maxY = (cell.y() + 3) & ~15;
                int minZ = (cell.z() - 5) & ~15, maxZ = (cell.z() + 5) & ~15;
                for (int y = minY; y <= maxY; y += 16) {
                    for (int z = minZ; z <= maxZ; z += 16) {
                        for (int x = minX; x <= maxX; x += 16) candidates.add(new Region(x, y, z));
                    }
                }
            }
        }
        candidates.removeAll(plan);
        candidates.stream().sorted(Comparator.comparingLong(region -> distance(region, core.keySet())))
            .limit(MAX_CONTEXT).forEach(plan::add);
        return List.copyOf(plan);
    }

    private static long distance(Region region, Set<Region> core) {
        long best = Long.MAX_VALUE;
        for (Region anchor : core) {
            long cost = Math.abs(region.x() - (long) anchor.x()) + Math.abs(region.z() - (long) anchor.z())
                + Math.abs(region.y() - (long) anchor.y());
            best = Math.min(best, cost);
        }
        return best;
    }

    private static Region origin(List<Region> regions) {
        Region origin = regions.getFirst();
        for (Region region : regions) {
            origin = new Region(Math.min(origin.x(), region.x()), Math.min(origin.y(), region.y()), Math.min(origin.z(), region.z()));
        }
        return origin;
    }

    private static View prepare(Cut later, Cut earlier, Map<Region, RegionChanges> core, Map<Key, Section> sections,
                                Region origin, Bounds area, boolean audit, boolean transfer) {
        boolean comparing = audit || earlier != null;
        var before = new ArrayList<Piece>();
        var after = new ArrayList<Piece>();
        var changes = new ArrayList<Cell>();
        var kinds = new LinkedHashMap<Cell, Kind>();
        for (var entry : sections.entrySet()) {
            Key key = entry.getKey();
            if (!Objects.equals(key.cut, later)) continue;
            Region region = key.region;
            Section next = entry.getValue(), old = earlier == null ? next : sections.get(new Key(earlier, region));
            RegionChanges tracked = core.get(region);
            Map<Integer, RetraceBatch.Edit> evidence = tracked == null ? Map.of() : tracked.edits();
            var cells = new LinkedHashSet<>(evidence.keySet());
            if (tracked != null && earlier != null && old != null && old.missing.isBlank() && next.missing.isBlank()) {
                cells.clear();
                for (int i = 0; i < RetraceSection.CELLS; i++) {
                    if (!old.view.differs(next.view, i)) continue;
                    Cell cell = new Cell(region, i);
                    if (area == null || area.contains(cell.x(), cell.y(), cell.z())) cells.add(i);
                }
            }
            boolean override = audit && !transfer && !evidence.isEmpty();
            for (int i : cells) {
                Cell cell = new Cell(region, i);
                changes.add(cell);
                var edit = evidence.get(i);
                Boolean from = presence(old, override && edit != null ? edit.before() : null, i);
                Boolean to = presence(next, override && edit != null ? edit.after() : null, i);
                if (earlier != null && edit != null) {
                    if (from == null) from = presence(old, edit.before(), i);
                    if (to == null) to = presence(next, edit.after(), i);
                }
                kinds.put(cell, transfer || from == null || to == null ? Kind.RECORDED
                    : !from && to ? Kind.ADDED : from && !to ? Kind.REMOVED : Kind.REPLACED);
            }
            if (comparing && old != null) before.add(new Piece(region, old, cells, override ? values(evidence, true) : Map.of()));
            after.add(new Piece(region, next, cells, override ? values(evidence, false) : Map.of()));
        }
        long afterTick = later == null ? 0 : later.tick();
        var first = comparing ? build(before, origin, earlier == null ? afterTick : earlier.tick(), changes, false)
            : build(after, origin, afterTick, List.of(), true);
        var second = comparing ? build(after, origin, afterTick, changes, false) : null;
        changes.sort(CELL_ORDER);
        return new View(origin, first, second, List.copyOf(changes), Map.copyOf(kinds));
    }

    private static Boolean presence(Section section, String evidence, int index) {
        if (section == null) return evidence == null ? null : RetraceSectionView.recordedPresence(evidence);
        if (evidence != null) return section.view.presence(evidence, index);
        return section.missing.isBlank() ? section.view.occupied(index) : null;
    }

    private static Map<Integer, String> values(Map<Integer, RetraceBatch.Edit> evidence, boolean before) {
        var values = new HashMap<Integer, String>();
        evidence.forEach((index, edit) -> values.put(index, before ? edit.before() : edit.after()));
        return values;
    }

    private static Side build(List<Piece> pieces, Region origin, long tick, List<Cell> changes, boolean browsing) {
        var nodes = new ArrayList<MinecraftScene.Node>();
        var details = new LinkedHashMap<Cell, String>();
        var warnings = new LinkedHashSet<String>();
        var volume = new RetraceVolume(changes);
        int unavailable = 0;
        boolean interactive = false;
        boolean available = false;
        for (Piece piece : pieces) volume.add(piece.region, piece.section.view, piece.evidence);
        for (Piece piece : pieces) {
            if (!piece.section.missing.isBlank()) {
                unavailable++;
                warnings.add(piece.section.missing);
                if (piece.evidence.isEmpty()) continue;
            }
            available = true;
            var slice = piece.section.view.slice(piece.region, origin, piece.changes, piece.evidence, volume, browsing);
            nodes.addAll(slice.nodes());
            details.putAll(slice.details());
            interactive |= slice.interactive();
            if (!slice.status().isBlank()) warnings.add(slice.status());
        }
        MinecraftScene scene = null;
        if (available) {
            scene = new MinecraftScene();
            scene.animated(false);
            scene.orthographic(true);
            scene.ambientLight(.35f);
            scene.grid(false);
            scene.worldOrigin(origin.x(), origin.y(), origin.z());
            scene.time(tick);
            if (interactive) scene.nodes(nodes);
            else scene.terrain(nodes);
        }
        String warning = String.join(" • ", warnings);
        if (pieces.size() > 1 && unavailable != 0) warning = unavailable + " Of " + pieces.size() + " Sections Unavailable • " + warning;
        if (available && nodes.isEmpty() && warning.isBlank() && changes.isEmpty()) warning = "Recorded Empty Area";
        return new Side(scene, Map.copyOf(details), warning);
    }
}
