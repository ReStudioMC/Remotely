package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.ui.widgets.management.ReplayScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;

final class InvestigationSession {
    private static final Map<String, InvestigationSession> sessions = new HashMap<>();

    record Camera(double x, double z, float zoom, float scroll) {}
    record Evidence(Cut source, Change change) {
        UUID player() {
            return source.authority().equals(change.actorId()) ? null : change.actorId();
        }

        Bounds block() {
            return new Bounds(change.x(), change.y(), change.z(), change.x(), change.y(), change.z());
        }

        Request resolve() {
            return new Request(Action.RESOLVE, source, block(), 0, 1,
                new Filter(change.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null));
        }
    }

    final ReSyncFlowClient flow;
    private final long generation;
    private final int collaboration;
    private final Set<Action> grants;
    private int users;
    private final ArrayList<Read> pending = new ArrayList<>();
    Dimension dimension;
    Bounds selection;
    Filter filter;
    Camera camera;
    Evidence selected;
    Cut moment, comparison;

    private InvestigationSession(ReSyncFlowClient flow) {
        this.flow = flow;
        generation = flow.retraceGeneration();
        collaboration = flow.collaborationGeneration();
        grants = Set.copyOf(flow.retraceActions());
    }

    static InvestigationSession acquire(ReSyncFlowClient source) {
        var current = sessions.get(source.getServerId());
        if (current == null || !current.valid(source)) {
            if (current != null) current.cancel();
            current = new InvestigationSession(source);
            sessions.put(source.getServerId(), current);
        }
        current.users++;
        return current;
    }

    boolean valid(ReSyncFlowClient source) {
        return source == flow && generation == flow.retraceGeneration() && collaboration == flow.collaborationGeneration()
            && grants.equals(flow.retraceActions())
            && sessions.get(flow.getServerId()) == this;
    }

    void release() {
        if (--users != 0) return;
        sessions.remove(flow.getServerId(), this);
        cancel();
    }

    private void cancel() {
        while (!pending.isEmpty()) pending.getLast().cancel();
    }

    void focus(Dimension next) {
        if (dimension != null && !dimension.cut().sameWorld(next.cut())) {
            camera = null;
            filter = null;
            selection = null;
            comparison = moment = null;
        }
        if (selected != null && (!selected.source.sameWorld(next.cut()) || selected.change.sequence() < next.earliest()
                || selected.change.sequence() > next.cut().sequence())) {
            selected = null;
            comparison = moment = null;
        }
        dimension = next;
    }

    void select(Evidence event) {
        if (!event.equals(selected)) {
            selected = event;
            moment = null;
        }
    }

    void replay(Screen parent, Evidence event) {
        if (!valid(flow) || event.player() == null || !ReplayScreen.canFind(flow)) return;
        select(event);
        var target = ReplayScreen.Moment.at(event.change(), event.source());
        ScreenManager.getInstance().navigate(parent, new ReplayScreen(parent, flow, target));
    }

    String name(UUID id, long time) {
        if (id == null) return "";
        String current = flow.retraceNames().getOrDefault(id, "");
        String incident = flow.retraceName(id, time);
        if (incident.isBlank()) return current;
        return current.isBlank() || current.equals(incident) ? incident : incident + " (Now " + current + ")";
    }

    final class Read {
        private Async<Reply> task;

        void cancel() {
            var previous = task;
            if (previous == null) return;
            task = null;
            pending.remove(this);
            flow.cancelRetrace(previous);
        }

        void start(Request request, String text, BiConsumer<Reply, Throwable> done) {
            dispatch(flowRequest(request, text), done);
        }

        <T> void start(Request request, String text, Function<Reply, T> decode, BiConsumer<T, Throwable> done) {
            var result = flowRequest(request, text);
            if (result != null) dispatch(result.thenApplyAsync(decode), done);
        }

        private Async<Reply> flowRequest(Request request, String text) {
            cancel();
            if (!valid(flow)) return null;
            task = flow.retrace(request, text);
            pending.add(this);
            return task;
        }

        private <T> void dispatch(Async<T> result, BiConsumer<T, Throwable> done) {
            if (result == null) return;
            var next = task;
            result.whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
                if (task != next) return;
                task = null;
                pending.remove(this);
                if (valid(flow)) done.accept(reply, failure);
            }));
        }
    }

    static String failure(Reply reply) {
        if (reply == null) return "History Request Failed";
        return switch (reply.status()) {
            case DENIED -> "History Access Denied";
            case STALE -> "History Changed • Refresh To Retry";
            case BUSY -> "History Is Busy • Retry";
            case MISSING -> "No Recorded History";
            default -> reply.message().isBlank() ? "History Unavailable" : reply.message();
        };
    }

    static String coverage(Retrace.Coverage value) {
        return switch (value) {
            case GAP -> "Partial History";
            case HIDDEN -> "Limited Access";
            case UNSEEN -> "No Recording In This Area";
            case STALE -> "History Changed";
            default -> "";
        };
    }
}
