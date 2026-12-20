package redxax.oxy.remotely.data.flow;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rescreen.platform.Async;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;

final class RetraceQueries {
    private record Key(Request request, String text, long revision) {}
    private record Name(long time, String name) {}
    private final Map<UUID, List<Name>> names = new HashMap<>();
    private final Map<UUID, String> current = new HashMap<>();
    private Map<UUID, String> roster = Map.of();
    private int offset;
    private final LinkedHashMap<Key, Reply> pages = new LinkedHashMap<>(32, .75f, true);
    private final Map<Key, Pending> pending = new HashMap<>();
    private volatile long revision;
    private long committed = -1;
    private final boolean jobs;

    RetraceQueries(boolean jobs) {
        this.jobs = jobs;
        revision = jobs ? 0 : -1;
    }

    long revision() { return revision; }

    synchronized Map<UUID, String> names() {
        if (roster == null) roster = Map.copyOf(current);
        return roster;
    }

    synchronized String name(UUID id, long time) {
        var history = names.get(id);
        if (history == null) return "";
        for (int i = history.size() - 1; i >= 0; i--) {
            Name observed = history.get(i);
            if (observed.time > 0 && observed.time <= time) return observed.name;
        }
        return "";
    }

    synchronized void update(JsonObject event) {
        long next = FlowJson.longValue(event, "revision", -1);
        int start = FlowJson.integer(event, "offset", -1);
        if (!jobs || next < committed || start < 0 || start > offset) return;
        boolean changed = next != committed;
        committed = next;
        for (var entry : FlowJson.array(event, "names")) {
            if (start++ < offset) continue;
            offset++;
            try {
                JsonObject item = entry.getAsJsonObject();
                UUID id = UUID.fromString(FlowJson.string(item, "id", ""));
                String name = FlowJson.string(item, "name", "");
                long time = FlowJson.longValue(item, "time", -1);
                if (time < 0 || name.isBlank() || name.length() > 64) continue;
                names.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Name(time, name));
                current.put(id, name);
                changed = true;
                roster = null;
            } catch (IllegalArgumentException ignored) {}
        }
        if (changed) {
            pages.clear();
            revision++;
        }
    }

    Async<Reply> read(Request request, String text, BiFunction<Request, String, Async<Reply>> send) {
        String normalized = text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
        if (normalized.length() > Retrace.MAX_SEARCH_TEXT)
            return Async.completed(Retrace.refuse(request, Status.INVALID, "Search Text Is Too Long"));
        if (!request.action().readOnly()) return send.apply(request, "");
        Key key = new Key(request, normalized, revision);
        Pending work;
        Async<Reply> result;
        synchronized (this) {
            Reply cached = pages.get(key);
            if (cached != null) return Async.completed(cached);
            work = pending.get(key);
            if (work != null) return work.subscribe();
            work = new Pending(key, send);
            pending.put(key, work);
            result = work.subscribe();
        }
        work.page(request, Coverage.EMPTY, 0);
        return result;
    }

    private final class Pending {
        final Key key;
        final BiFunction<Request, String, Async<Reply>> send;
        final List<Async<Reply>> clients = new ArrayList<>();
        Async<Reply> active;

        Pending(Key key, BiFunction<Request, String, Async<Reply>> send) {
            this.key = key;
            this.send = send;
        }

        Async<Reply> subscribe() {
            Async<Reply> result = Async.pending();
            clients.add(result);
            return result.onCancel(() -> {
                Async<Reply> cancel;
                synchronized (RetraceQueries.this) {
                    if (!clients.remove(result) || !clients.isEmpty()) return;
                    pending.remove(key, this);
                    cancel = active;
                }
                if (cancel != null) cancel.cancel();
            });
        }

        void page(Request request, Coverage prior, int skipped) {
            Async<Reply> call = send.apply(request, jobs ? key.text : "");
            synchronized (RetraceQueries.this) {
                if (clients.isEmpty()) {
                    call.cancel();
                    return;
                }
                active = call;
            }
            call.whenComplete((reply, failure) -> {
                if (failure != null || reply.status() != Status.OK || !request.action().search()) {
                    finish(reply, failure);
                    return;
                }
                var entries = reply.entries();
                if (!jobs && !key.text.isEmpty()) entries = entries.stream().filter(e -> e instanceof Change c &&
                    (c.before() + " " + c.after() + " " + c.actorId() + " " + c.x() + " " + c.y() + " " + c.z() + " "
                    + Retrace.actionName(c.action()) + " " + Retrace.causeName(c.cause()) + " " + (c.item() == null ? "" : c.item().identity()))
                    .toLowerCase(Locale.ROOT).contains(key.text)).toList();
                Coverage coverage = prior == Coverage.GAP || reply.coverage() == Coverage.GAP ? Coverage.GAP
                    : prior == Coverage.HIDDEN ? prior : reply.coverage();
                if (entries.isEmpty() && reply.next() != 0) {
                    if (skipped >= 127) finish(Retrace.refuse(request, Status.UNSUPPORTED, "Update ReSync To Search This Range"), null);
                    else page(new Request(request.action(), request.cut(), request.bounds(), reply.next(), request.limit(), request.params()), coverage, skipped + 1);
                    return;
                }
                finish(new Reply(reply.action(), reply.cut(), reply.status(), coverage, reply.next(), reply.message(), entries), null);
            });
        }

        void finish(Reply reply, Throwable error) {
            List<Async<Reply>> targets;
            synchronized (RetraceQueries.this) {
                if (!pending.remove(key, this)) return;
                if (jobs && committed >= 0 && revision == key.revision && error == null && reply.status() == Status.OK && reply.coverage() != Coverage.GAP) {
                    pages.put(key, reply);
                    if (pages.size() > 48) pages.remove(pages.keySet().iterator().next());
                }
                targets = List.copyOf(clients);
                clients.clear();
            }
            for (var target : targets) {
                if (error == null) target.complete(reply);
                else target.fail(error);
            }
        }
    }
}
