package redxax.oxy.remotely.ui.server;

import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Density;
import restudio.resync.protocol.Retrace.DensityGrid;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Heatmap;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;

final class HistoryHeat {
    record Grid(int x, int z, int size, int width, int height, int margin) {
        static Grid visible(int left, int top, int right, int bottom, Action action) {
            boolean fine = action == Action.HEATMAP_FINE || action == Action.PLAYER_HEATMAP;
            int margin = fine ? 8 : 2;
            int limit = fine ? Retrace.MAX_HEAT_CELLS : Retrace.MAX_BUCKETS;
            for (int step = 1; step > 0; step *= 2) {
                int x = Math.floorDiv(left, step), z = Math.floorDiv(top, step);
                long w = (long) Math.floorDiv(right, step) - x + 1 + margin * 2;
                long h = (long) Math.floorDiv(bottom, step) - z + 1 + margin * 2;
                if (w <= limit / h) return new Grid((x - margin) * step, (z - margin) * step, step, (int) w, (int) h, margin);
            }
            throw new IllegalArgumentException();
        }

        boolean covers(Grid other) {
            return size == other.size && x <= other.x + other.margin * size && z <= other.z + other.margin * size
                && x + width * size >= other.x + (other.width - other.margin) * size
                && z + height * size >= other.z + (other.height - other.margin) * size;
        }

        Bounds bounds(Bounds world) {
            int left = Math.max(x, world.minX()), top = Math.max(z, world.minZ());
            int right = Math.min(x + width * size - 1, world.maxX()), bottom = Math.min(z + height * size - 1, world.maxZ());
            return right < left || bottom < top ? null : new Bounds(left, world.minY(), top, right, world.maxY(), bottom);
        }

        int index(int wx, int wz) {
            int i = Math.floorDiv(wx - x, size), j = Math.floorDiv(wz - z, size);
            return i < 0 || j < 0 || i >= width || j >= height ? -1 : i + j * width;
        }
    }

    final Grid grid;
    final Action action;
    final Dimension dimension;
    final Filter filter;
    final long[] counts;
    final Bounds bounds;
    private final long first;
    long next, total;
    boolean gap, hidden, complete, failed;

    HistoryHeat(Grid grid, Action action, Dimension dimension, Filter filter, HistoryHeat previous, Bounds scope) {
        this.grid = grid;
        this.action = action;
        this.dimension = dimension;
        this.filter = filter;
        bounds = scope;
        if (previous != null && previous.bounds.equals(bounds) && previous.dimension.earliest() == dimension.earliest() && previous.complete && grid.equals(previous.grid) && previous.compatible(dimension, filter, action)
            && dimension.cut().sequence() > previous.dimension.cut().sequence()) {
            counts = previous.counts.clone();
            first = previous.dimension.cut().sequence() + 1;
            total = previous.total;
            gap = previous.gap;
            hidden = previous.hidden;
        } else {
            counts = new long[grid.width * grid.height];
            first = filter.first();
        }
    }

    boolean compatible(Dimension dimension, Filter filter, Action action) {
        return this.action == action && this.filter.equals(filter) && this.dimension.cut().sameWorld(dimension.cut());
    }

    Request request() {
        var match = new Filter(first, filter.from(), filter.until(), filter.actor(), filter.action(), filter.cause(), filter.transfer(), filter.actorId());
        return new Request(action, dimension.cut(), bounds, next, 1, new Heatmap(match, grid.size));
    }

    void append(Reply reply) {
        for (var entry : reply.entries()) {
            if (entry instanceof DensityGrid dense) {
                int start = grid.index(dense.x(), dense.z());
                for (int row = 0; row < dense.height(); row++) {
                    int from = row * dense.width(), to = start + row * grid.width;
                    for (int column = 0; column < dense.width(); column++) {
                        int count = dense.count(from + column);
                        counts[to + column] += count;
                        total += count;
                    }
                }
            } else if (entry instanceof Density sparse) {
                for (var bucket : sparse.buckets()) {
                    int i = grid.index(bucket.x(), bucket.z());
                    counts[i] += bucket.count();
                    total += bucket.count();
                }
            }
        }
        next = reply.next();
        complete = next == 0;
        gap |= reply.coverage() == Coverage.GAP;
        hidden |= reply.coverage() == Coverage.HIDDEN;
    }

}
