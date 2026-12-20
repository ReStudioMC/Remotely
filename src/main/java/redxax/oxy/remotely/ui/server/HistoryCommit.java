package redxax.oxy.remotely.ui.server;

import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.Repair;
import restudio.resync.protocol.Retrace.RepairJob;
import restudio.resync.protocol.Retrace.RepairScope;
import restudio.resync.protocol.Retrace.RepairState;
import restudio.resync.protocol.Retrace.Request;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

final class HistoryCommit {
    record Target(Bounds bounds, Cut at, Filter filter, boolean playersOnly, RepairJob previous) {
        Target(Bounds bounds, Cut at, Filter filter, boolean playersOnly) { this(bounds, at, filter, playersOnly, null); }
    }

    private final Map<Bounds, RepairJob> completed = new HashMap<>();
    RepairJob completed(Bounds bounds) { return completed.get(bounds); }
    private final Set<Action> actions;
    private final InvestigationSession.Read read;
    private final Consumer<Boolean> finished;
    private final ArrayDeque<Request> checks = new ArrayDeque<>();
    private final ArrayDeque<Request> ready = new ArrayDeque<>();
    private boolean busy, unchanged;
    private RepairJob waiting, excluded;
    private int changed, skipped;
    private String detail;
    private long due;

    HistoryCommit(InvestigationSession session, Consumer<Boolean> finished) {
        actions = session.flow.retraceActions();
        this.read = session.new Read();
        this.finished = finished;
    }

    static Request preview(Set<Action> actions, Cut cut, Bounds bounds, RepairScope scope) {
        var action = scope.timeline() && actions.contains(Action.REPAIR_TIMELINE) ? Action.REPAIR_TIMELINE : Action.REPAIR_SELECTION;
        return new Request(action, cut, bounds, 0, 1, scope);
    }

    Request review() {
        return excluded != null ? control(excluded, Action.REPAIR_JOB) : null;
    }

    boolean busy() { return busy; }

    void start(Dimension world, List<Target> targets) {
        if (busy || targets.isEmpty()) return;
        completed.clear();
        for (var item : targets) {
            var previous = item.previous;
            if (previous != null) {
                if (!item.bounds.equals(previous.selection().bounds()) || !world.cut().sameWorld(previous.selection().cut())
                    || previous.state() != RepairState.COMPLETE || previous.force() || (previous.undoable() > 0) == (previous.redoable() > 0)) {
                    close();
                    new Notification("Selection Changed • Check Recent Repairs", Notification.Type.WARN);
                    return;
                }
                ready.add(control(previous, previous.undoable() > 0 ? Action.REPAIR_UNDO : Action.REPAIR_REDO));
                continue;
            }
            if (!item.at.sameWorld(world.cut()) || item.at.sequence() >= world.cut().sequence() || item.at.sequence() < world.earliest()) {
                close();
                new Notification("Refresh History And Select A Recorded Time", Notification.Type.WARN);
                return;
            }
            Filter match = item.filter;
            if (match.action() != null && match.action() != Retrace.BLOCK_CHANGE) {
                close();
                new Notification("Choose Blocks Or All Changes To Repair Blocks", Notification.Type.WARN);
                return;
            }
            Filter blocks = new Filter(Math.max(match.first(), item.at.sequence() + 1), match.from(), match.until(), match.actor(),
                Retrace.BLOCK_CHANGE, match.cause(), match.transfer(), match.actorId());
            checks.add(preview(actions, world.cut(), item.bounds, new RepairScope(blocks, List.of(), item.playersOnly, "")));
        }
        excluded = null;
        changed = skipped = 0;
        unchanged = false;
        detail = "";
        busy = true;
        advance();
    }

    void tick(long now) {
        if (waiting == null) return;
        if (now < due) {
            FrameSchedule.deadline(due);
            return;
        }
        var job = waiting;
        waiting = null;
        send(control(job, Action.REPAIR_JOB));
    }

    private static Request control(RepairJob job, Action action) {
        var scope = job.selection();
        return new Request(action, scope.cut(), scope.bounds(), 0, 1, new Repair(job.operation(), job.revision(), UUID.randomUUID()));
    }

    private void advance() {
        if (!checks.isEmpty()) send(checks.remove());
        else if (!ready.isEmpty()) send(ready.remove());
        else settle("");
    }

    private void send(Request request) {
        read.start(request, "", (reply, failure) -> {
            if (!busy) return;
            if (failure != null || reply == null || reply.status() != Retrace.Status.OK || reply.entries().isEmpty()
                    || !(reply.entries().getFirst() instanceof RepairJob job)) {
                settle(InvestigationSession.failure(reply) + " • Check Recent Repairs");
                return;
            }
            if (job.active()) {
                waiting = job;
                due = System.currentTimeMillis() + 220;
                FrameSchedule.deadline(due);
                return;
            }
            if (job.state() == RepairState.READY && job.action() == Action.REPAIR_SELECTION && !job.force()) {
                if (job.eligible() > 0) ready.add(control(job, Action.REPAIR_APPLY));
                else if (job.conflicts() == 0 && job.unsupported() == 0) unchanged = true;
                if (job.conflicts() + job.unsupported() > 0) {
                    if (excluded == null) excluded = job;
                    if (detail.isBlank()) detail = job.detail();
                }
                skipped += job.conflicts() + job.unsupported();
            } else if (job.state() == RepairState.COMPLETE) {
                changed += job.changed();
                completed.put(job.selection().bounds(), job);
                if (job.changed() < job.eligible()) {
                    if (excluded == null) excluded = job;
                    if (detail.isBlank()) detail = job.detail().isBlank() ? "Blocks Changed During Repair" : job.detail();
                }
                skipped += Math.max(0, job.eligible() - job.changed());
            } else if (job.state() == RepairState.FAILED && job.action() == Action.REPAIR_SELECTION) {
                if (job.selected() > 0 || !job.detail().equals("No Eligible Changes")) {
                    skipped += Math.max(1, job.conflicts() + job.unsupported());
                    if (excluded == null) excluded = job;
                    if (detail.isBlank()) detail = job.detail();
                }
            } else {
                settle("Repair Interrupted • Check Recent Repairs");
                return;
            }
            advance();
        });
    }

    private void settle(String problem) {
        close();
        boolean clean = problem.isBlank() && skipped == 0 && changed > 0;
        String summary = changed == 0 ? "No Blocks Changed" : changed == 1 ? "1 Block Repaired" : changed + " Blocks Repaired";
        if (skipped > 0) summary += " • " + skipped + " Excluded";
        if (!problem.isBlank()) summary += "\n" + problem;
        else if (!detail.isBlank()) summary += "\n" + detail;
        else if (excluded != null) summary += "\nOpen Selection Options To Review Exclusions";
        else if (changed == 0 && unchanged) summary = "Already At The Requested State";
        else if (changed == 0) summary += "\nNo Matching Block Changes After This Time";
        boolean matched = unchanged && changed == 0 && skipped == 0 && problem.isBlank();
        new Notification(summary, clean ? Notification.Type.SUCCESS : matched ? Notification.Type.INFO : Notification.Type.WARN);
        finished.accept(clean);
    }

    void close() {
        busy = false;
        waiting = null;
        read.cancel();
        checks.clear();
        ready.clear();
    }
}
