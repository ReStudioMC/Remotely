package redxax.oxy.remotely.ui.server;

import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Seek;

import java.util.LinkedHashMap;
import java.util.function.Consumer;

final class HistoryFrames {
    private record Point(Cut origin, long first, long time) {}
    private record Key(Point point, Cut base, Bounds initial, int limit) {
        static Key of(Request query) {
            if (query.params() instanceof Filter filter) return new Key(new Point(query.cut(), filter.first(), filter.until()), null, null, 0);
            if (!(query.params() instanceof Seek seek)) return null;
            return new Key(new Point(query.cut(), seek.first(), seek.time()), seek.base(),
                seek.base() == null ? query.bounds() : null, query.limit());
        }
    }

    private final LinkedHashMap<Key, RecordedMap.Frame> cache = new LinkedHashMap<>(32, .75f, true);
    private final LinkedHashMap<Point, Cut> resolved = new LinkedHashMap<>(32, .75f, true);
    private final InvestigationSession.Read read;
    private final InvestigationSession session;
    private Request pending;
    private Consumer<RecordedMap.Frame> waiting;
    private int weight;
    private final int capacity;

    HistoryFrames(InvestigationSession session) {
        this(session, 512);
    }

    HistoryFrames(InvestigationSession session, int capacity) {
        this.capacity = capacity;
        this.session = session;
        read = session.new Read();
    }

    void cancel() {
        read.cancel();
        waiting = null;
        pending = null;
    }

    private static int size(RecordedMap.Frame frame) {
        return 1 + frame.updates().size();
    }

    void load(Request query, Consumer<RecordedMap.Frame> done) {
        load(query, done, false);
    }

    private void load(Request query, Consumer<RecordedMap.Frame> done, boolean preparing) {
        if (!session.valid(session.flow)) return;
        var key = Key.of(query);
        if (key != null) {
            if (!preparing && pending != null && pending.action() == Action.SURFACE_SEEK && key.equals(Key.of(pending))
                && pending.bounds().contains(query.bounds().minX(), 0, query.bounds().minZ())
                && pending.bounds().contains(query.bounds().maxX(), 0, query.bounds().maxZ())) {
                waiting = done;
                return;
            }
            var frame = cache.get(key);
            if (frame != null && (key.base == null || frame.covers(query.bounds()))) {
                done.accept(frame);
                return;
            }
            if (!preparing && (key.base != null || query.action() == Action.RESOLVE) && !query.equals(pending)) {
                Cut known = resolved.get(key.point);
                if (known != null) {
                    done.accept(new RecordedMap.Frame(known, null, null, null));
                    return;
                }
            }
        }
        waiting = done;
        if (query.equals(pending)) return;
        pending = query;
        read.start(query, "", reply -> RecordedMap.Frame.decode(query, reply), (decoded, failure) -> {
            pending = null;
            var listener = waiting;
            waiting = null;
            if (decoded != null && key != null) {
                resolved.put(key.point, decoded.target());
                if (resolved.size() > 256) resolved.pollFirstEntry();
                if (decoded.updates() != null) {
                    var previous = cache.put(key, decoded);
                    weight += size(decoded) - (previous == null ? 0 : size(previous));
                    while (weight > capacity || cache.size() > 128) weight -= size(cache.pollFirstEntry().getValue());
                }
            }
            listener.accept(decoded);
        });
    }

    void prepare(Request first, HistoryIndex index, long time) {
        if (pending != null || !(first.params() instanceof Seek seek) || seek.base() == null) return;
        Bounds area = first.bounds();
        var margin = new Bounds(Math.max(-30_000_000, area.minX() - 64), 0, Math.max(-30_000_000, area.minZ() - 64),
            Math.min(29_999_999, area.maxX() + 64), 0, Math.min(29_999_999, area.maxZ() + 64));
        prepare(new Request(first.action(), first.cut(), margin, 0, first.limit(), seek), index, time, 8);
    }

    private void prepare(Request query, HistoryIndex index, long time, int remaining) {
        load(query, frame -> {
            if (frame == null || frame.updates() == null || remaining <= 1) return;
            var point = index.next(time);
            if (point == null) return;
            var next = new Request(Action.SURFACE_SEEK, query.cut(), query.bounds(), 0, query.limit(),
                new Seek(frame.target(), point.sequence(), Long.MAX_VALUE));
            prepare(next, index, point.time(), remaining - 1);
        }, true);
    }
}
