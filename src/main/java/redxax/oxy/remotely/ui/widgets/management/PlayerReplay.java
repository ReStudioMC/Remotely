package redxax.oxy.remotely.ui.widgets.management;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.ui.widgets.management.PlayerReplayPage.Step;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.platform.Async;
import restudio.rescreen.rebit.ReBit;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.ReplayBundle;
import restudio.resync.protocol.Retrace;

import java.io.IOException;
import java.io.UncheckedIOException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static redxax.oxy.remotely.ui.widgets.management.SceneActors.wrap;
import static restudio.resync.protocol.PlayerRecording.PAGE_TICKS;

final class PlayerReplay implements AutoCloseable {
    static final long TICK = 50_000_000L;
    private static final long ORIGIN = 1_000_000_000L;
    private static final int MAX_PARTS = 128;
    private final UUID player;
    private final ReSyncFlowClient client;
    private final Listener listener;
    private final PlayerReplaySurface surface = new PlayerReplaySurface();
    private final Map<Integer, Page> pages = new HashMap<>();
    private Recording current;
    private ReplayBundle.Reader bundle;
    private Page showing;
    private volatile Fetch fetching;
    private JsonObject command;
    private long renewAt, seenRevision;
    private boolean refreshing;
    private int cursor;
    private volatile int target = -1;
    private long clock = ORIGIN, last;
    private double speed = 1;
    private boolean paused, closed, seeking;
    private PlayerVisualEvent admittedPose;

    interface Listener {
        void reset();
        void visual(PlayerVisualEvent event);
        default void preview(PlayerVisualEvent next) {}
        void data(PlayerData data);
        void changed();
        void error(String message);
    }

    record Recording(UUID player, String id, String name, long startedAt, int durationTicks, boolean active, int pages, long bytes) {
        String size() { return size(bytes); }

        static String size(long bytes) {
            if (bytes < 0) return "";
            long hundredths = (bytes + 5_000) / 10_000;
            if (hundredths == 0) return "<0.01 MB";
            return hundredths / 100 + "." + (hundredths % 100 < 10 ? "0" : "") + hundredths % 100 + " MB";
        }

    }

    private ReplayScreen.Target incident;
    private record Page(int index, PlayerReplayPage replay, Retrace.Cut[] cuts) {
        Page(int index, PlayerReplayPage replay) { this(index, replay, new Retrace.Cut[PAGE_TICKS]); }
        Retrace.Cut cut(int tick) { return cuts[tick % PAGE_TICKS]; }
    }

    static boolean playback(ReSyncFlowClient source) {
        if (source == null) return false;
        JsonObject caps = source.getPlayerControlCapabilities();
        return caps != null && FlowJson.integer(caps, "playerRecordingVersion", 0) == PlayerRecording.VERSION
            && FlowJson.bool(caps, "playerRecordingPlayback", true);
    }

    boolean authorized() {
        if (standalone()) return true;
        if (!playback(client)) return false;
        if (incident instanceof ReplayScreen.Moment moment) {
            return ReplayScreen.canFind(client) && (moment.world() == null || client.retraceActions().contains(Retrace.Action.INSPECT));
        }
        return true;
    }

    void open(ReplayScreen.Target incident) {
        this.incident = incident;
        if (!authorized()) { error(new IllegalStateException("Recording Playback Unavailable")); return; }
        if (incident instanceof ReplayScreen.Moment moment) {
            open("find", moment.recording() == null ? null : moment.recording().toString(), moment.millis());
        } else open("open", incident.recording().toString(), 0);
    }

    PlayerReplay(UUID player, ReSyncFlowClient client, Listener listener) {
        this.player = player;
        this.client = client;
        this.listener = listener;
    }

    boolean uncertainTerrain() { return showing != null && !showing.replay().visibility(); }
    Recording current() { return current; }
    boolean busy() { return command != null; }
    boolean loading() { return target >= 0; }
    boolean paused() { return paused; }
    int tick() { return loading() ? target : cursor; }
    double speed() { return speed; }
    long nanos() { return clock; }
    WorldMapSession surface() { return surface.session; }
    static long time(int tick) { return ORIGIN + tick * TICK; }

    boolean standalone() { return bundle != null; }

    void open(ReplayBundle.Reader reader) {
        if (closed || current != null || busy()) { reader.close(); return; }
        var header = reader.header();
        if (!player.equals(header.player())) throw new IllegalArgumentException("Incorrect Recording Owner");
        bundle = reader;
        current = new Recording(header.player(), header.recording().toString(), header.name(), header.startedAt(), header.durationTicks(), false, header.pages(), reader.size());
        paused = false;
        seek(0);
    }

    private JsonObject request(String action, String id) {
        return request(action, player, id);
    }

    static JsonObject request(String action, UUID player, String id) {
        JsonObject request = new JsonObject();
        request.addProperty("type", "player_recording");
        request.addProperty("action", action);
        if (player != null) request.addProperty("playerId", player.toString());
        request.addProperty("requestId", UUID.randomUUID().toString());
        if (id != null) request.addProperty("recordingId", id);
        return request;
    }

    private Async<JsonObject> send(JsonObject request) {
        return send(client, request);
    }

    static Async<JsonObject> send(ReSyncFlowClient client, JsonObject request) {
        return client.requestPlayerControl(request).thenApply(reply -> {
            if (!FlowJson.bool(reply, "success", false)) throw new IllegalStateException(FlowJson.string(reply, "error", "Recording Request Failed"));
            if (!request.get("requestId").equals(reply.get("requestId")) || !request.get("action").equals(reply.get("action"))
                    || !FlowJson.string(request, "playerId", "").equals(FlowJson.string(reply, "playerId", ""))) {
                throw new IllegalArgumentException("Invalid Recording Reply");
            }
            return reply;
        });
    }

    private void open(String action, String id, long since) {
        if (closed || busy() || current != null) return;
        JsonObject request = request(action, id);
        boolean find = "find".equals(action);
        if (FlowJson.integer(client.getPlayerControlCapabilities(), "recordingCatalogVersion", 0) == 1) {
            request.addProperty("recordingCatalogVersion", 1);
            seenRevision = client.recordingRevision(player);
            if (find && incident instanceof ReplayScreen.Moment moment) moment.bind(request);
        }
        if (find) request.addProperty("since", since);
        command = request;
        send(request).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || request != command) return;
            command = null;
            if (failure != null) {
                error(failure);
                return;
            }
            try {
                Recording entry = metadata(FlowJson.object(reply, "recording"), player);
                if (id != null && !id.equals(entry.id())) throw new IllegalArgumentException("Incorrect Recording");
                if (!authorized()) throw new IllegalStateException("Recording Access Changed");
                if (entry.durationTicks() <= 0 || entry.pages() != 1 + (entry.durationTicks() - 1) / PAGE_TICKS)
                    throw new IllegalArgumentException("Recording Is Not Ready");
                int frame = find ? FlowJson.integer(reply, "tick", -1) : 0;
                if (frame < 0 || frame >= entry.durationTicks()) throw new IllegalArgumentException("Invalid Recording Time");
                current = entry;
                paused = !(incident instanceof ReplayScreen.Saved);
                seek(frame);
            } catch (RuntimeException invalid) {
                error(invalid);
            }
        }));
        listener.changed();
    }

    static Recording metadata(JsonObject item, UUID expected) {
        UUID player = UUID.fromString(FlowJson.string(item, "playerId", ""));
        if (expected != null && !expected.equals(player)) throw new IllegalArgumentException("Incorrect Recording Owner");
        return new Recording(player, UUID.fromString(FlowJson.string(item, "id", "")).toString(), FlowJson.string(item, "name", ""),
                FlowJson.longValue(item, "startedAt", 0), FlowJson.integer(item, "durationTicks", 0),
                FlowJson.bool(item, "active", false), FlowJson.integer(item, "pages", 0), FlowJson.longValue(item, "bytes", -1));
    }

    void pause(boolean value) {
        if (current == null || paused == value) return;
        paused = value;
        last = System.nanoTime();
        if (!paused && !loading() && clock >= time(current.durationTicks())) seek(0);
        else listener.changed();
        FrameSchedule.request();
    }

    void speed(double rate) {
        if (!Double.isFinite(rate) || rate <= 0) return;
        speed = Math.clamp(rate, .1, 8);
        last = System.nanoTime();
        listener.changed();
    }

    void seek(int tick) {
        if (current == null) return;
        target = Math.clamp(tick, 0, current.durationTicks() - 1);
        Fetch pending = fetching;
        if (pending != null && pending.index != target / PAGE_TICKS) {
            fetching = null;
            pending.cancel();
        }
        seeking = showing == null || target != cursor + 1;
        resolve();
        listener.changed();
    }

    private void refresh(Recording entry, long now) {
        refreshing = true;
        seenRevision = client.recordingRevision(player);
        renewAt = now + 60_000_000_000L;
        send(request("open", entry.id())).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            refreshing = false;
            if (entry != current || closed || !authorized()) return;
            if (failure != null) {
                renewAt = System.nanoTime() + 10_000_000_000L;
                return;
            }
            try {
                Recording updated = metadata(FlowJson.object(reply, "recording"), player);
                if (!entry.id().equals(updated.id()) || updated.durationTicks() < entry.durationTicks()
                        || updated.pages() != 1 + (updated.durationTicks() - 1) / PAGE_TICKS)
                    throw new IllegalArgumentException("Recording Changed");
                if (entry.equals(updated)) return;
                current = updated;
                if (showing != null) prefetch();
                listener.changed();
            } catch (RuntimeException invalid) {
                error(invalid);
            }
        }));
    }

    void advance() {
        if (current == null) return;
        long now = System.nanoTime();
        if (!refreshing && !standalone() && (renewAt != 0 && now >= renewAt || current.active() && client.recordingRevision(player) > seenRevision)
                && authorized()) refresh(current, now);
        if (loading() || paused) return;
        long elapsed = Math.clamp((long) ((now - last) * speed), 0, 5 * TICK);
        last = now;
        long next = Math.min(time(current.durationTicks()), clock + elapsed);
        int through = Math.min(current.durationTicks() - 1, (int) ((next - ORIGIN) / TICK));
        Step latest = null;
        Step latestData = null;
        while (cursor < through) {
            if (cursor + 1 == (showing.index() + 1) * PAGE_TICKS) {
                flushStep(latest, latestData);
                latest = latestData = null;
                target = cursor + 1;
                seeking = false;
                resolve();
                if (loading()) {
                    listener.changed();
                    return;
                }
            } else {
                Step step = step(cursor + 1, latestData);
                if (step.dataChanged() && step.events().isEmpty()) latestData = step;
                else if (!step.events().isEmpty()) latestData = null;
                latest = step;
            }
        }
        flushStep(latest, latestData);
        clock = next;
        if (clock == time(current.durationTicks())) pause(true);
    }

    private void flushStep(Step latest, Step latestData) {
        if (latest == null) return;
        surface.show(latest.surface());
        Long previous = MinecraftPlayerAnimation.playback(clock);
        try {
            if (latestData != null) listener.data(latestData.data());
            preview(latest);
        } finally {
            MinecraftPlayerAnimation.playback(previous);
        }
    }

    private Step step(int tick, Step pendingData) {
        cursor = tick;
        clock = time(tick);
        var step = showing.replay().at(tick);
        Long previous = MinecraftPlayerAnimation.playback(clock);
        try {
            boolean hasEvents = !step.events().isEmpty();
            if (hasEvents) {
                if (step.dataChanged()) listener.data(step.data());
                else if (pendingData != null) listener.data(pendingData.data());
            }
            if (admittedPose != step.pose()) listener.visual(admittedPose = step.pose());
            if (step.update() != null) listener.visual(step.update());
            if (hasEvents) for (var event : step.events()) listener.visual(event);
        } finally {
            MinecraftPlayerAnimation.playback(previous);
        }
        return step;
    }

    private void resolve() {
        if (!loading()) return;
        int index = target / PAGE_TICKS;
        Page page = pages.get(index);
        if (page == null) {
            fetch(index);
            return;
        }
        int tick = target;
        target = -1;
        if (showing == null && incident instanceof ReplayScreen.Moment moment && moment.world() != null
                && (page.cut(tick) == null || !moment.world().sameWorld(page.cut(tick)))) {
            clear();
            error(new IllegalArgumentException("Recorded Frame Is Unavailable"));
            return;
        }
        showing = page;
        pages.keySet().removeIf(key -> Math.abs(key - index) > 1);
        last = System.nanoTime();
        if (seeking) restore(tick);
        else play(tick);
        prefetch();
        FrameSchedule.request();
    }

    private void prefetch() {
        int next = showing.index() + 1;
        if (next < current.pages() && !pages.containsKey(next)) fetch(next);
    }

    private void restore(int tick) {
        cursor = tick;
        clock = time(tick);
        Step step = showing.replay().at(tick);
        surface.show(step.surface());
        Long previous = MinecraftPlayerAnimation.playback(clock);
        try {
            listener.reset();
            listener.data(step.data());
            listener.visual(admittedPose = step.pose());
            listener.visual(step.scene());
            if (step.container() != null) listener.visual(step.container());
            if (step.swing() != null) listener.visual(step.swing());
            preview(step);
        } finally {
            MinecraftPlayerAnimation.playback(previous);
        }
    }

    private void play(int tick) {
        cursor = tick;
        clock = time(tick);
        var step = showing.replay().at(tick);
        surface.show(step.surface());
        Long previous = MinecraftPlayerAnimation.playback(clock);
        try {
            if (step.dataChanged()) listener.data(step.data());
            if (admittedPose != step.pose()) listener.visual(admittedPose = step.pose());
            if (step.update() != null) listener.visual(step.update());
            for (var event : step.events()) listener.visual(event);
            preview(step);
        } finally {
            MinecraftPlayerAnimation.playback(previous);
        }
    }

    private void preview(Step step) {
        int next = cursor + 1;
        if (next >= current.durationTicks()) return;
        Page page = next % PAGE_TICKS == 0 ? pages.get(next / PAGE_TICKS) : showing;
        if (page == null) return;
        var future = page.replay().at(next);
        if (future.update() != null) listener.preview(future.update());
        else if (step.update() != null && next + 1 < current.durationTicks()) {
            int after = next + 1;
            Page following = after / PAGE_TICKS == showing.index() ? showing : pages.get(after / PAGE_TICKS);
            if (following != null) {
                PlayerVisualEvent update = following.replay().at(after).update();
                if (update != null && update.motionEpoch() == step.update().motionEpoch()) listener.preview(update);
            }
        }
    }

    private Step adjacent(Step from, int tick) {
        if (tick < 0 || tick >= current.durationTicks()) return from;
        Page page = tick / PAGE_TICKS == showing.index() ? showing : pages.get(tick / PAGE_TICKS);
        if (page == null) return from;
        Step other = page.replay().at(tick);
        if (other == null || from.scene().motionEpoch() != other.scene().motionEpoch() || from.pose().motionEpoch() != other.pose().motionEpoch()) return from;
        var a = from.scene().scene();
        var b = other.scene().scene();
        if (!a.world().equals(b.world()) || Math.abs(a.x() - b.x()) + Math.abs(a.y() - b.y()) + Math.abs(a.z() - b.z()) > 5) return from;
        return other;
    }

    void camera(SceneActors.Position camera, int originX, int originY, int originZ) {
        Step start = showing.replay().at(cursor);
        Step end = adjacent(start, cursor + 1);
        Step before = adjacent(start, cursor - 1);
        Step after = end == start ? end : adjacent(end, cursor + 2);
        double t = Math.clamp((clock - time(cursor)) / (double) TICK, 0, 1);
        var a = before.scene().scene();
        var b = start.scene().scene();
        var c = end.scene().scene();
        var d = after.scene().scene();
        camera.x = (float) (b.x() - originX + offset(b.x() - a.x(), c.x() - b.x(), d.x() - c.x(), t));
        camera.y = (float) (b.y() - originY + offset(b.y() - a.y(), c.y() - b.y(), d.y() - c.y(), t));
        camera.z = (float) (b.z() - originZ + offset(b.z() - a.z(), c.z() - b.z(), d.z() - c.z(), t));
        var look = start.pose().look();
        if (look == null) {
            camera.yaw = camera.pitch = Float.NaN;
            return;
        }
        var previous = before.pose().look();
        var next = end.pose().look();
        var following = after.pose().look();
        if (previous == null) previous = look;
        if (next == null) next = look;
        if (following == null) following = next;
        camera.yaw = look.yaw() + (float) offset(wrap(look.yaw() - previous.yaw()), wrap(next.yaw() - look.yaw()), wrap(following.yaw() - next.yaw()), t);
        camera.pitch = look.pitch() + (float) offset(look.pitch() - previous.pitch(), next.pitch() - look.pitch(), following.pitch() - next.pitch(), t);
    }

    private static double offset(double before, double change, double after, double t) {
        if (change == 0 || t == 0) return 0;
        double u = 1 - t;
        return t * (t * (3 - 2 * t) * change + u * (u * slope(before, change) - t * slope(change, after)));
    }

    private static double slope(double a, double b) {
        return a * b > 0 ? 2 * a * b / (a + b) : 0;
    }

    private void fetch(int index) {
        if (fetching != null) return;
        Page previous = pages.get(index - 1);
        fetching = new Fetch(current, index, previous == null ? null : previous.replay());
        fetching.next();
    }

    private final class Fetch {
        final Recording recording;
        final int index;
        final PlayerReplayPage previous;
        final List<String> parts = new ArrayList<>();
        PlayerReplaySurface.State baseline;
        int length;
        final Retrace.Cut[] cuts = new Retrace.Cut[PAGE_TICKS];

        Fetch(Recording recording, int index, PlayerReplayPage previous) {
            this.recording = recording;
            this.index = index;
            this.previous = previous;
            if (index == 0 || previous != null) baseline = PlayerReplaySurface.State.EMPTY;
        }

        boolean obsolete() {
            int wanted = target;
            return fetching != this || wanted >= 0 && wanted / PAGE_TICKS != index;
        }

        void next() {
            ReplayBundle.Reader offline = bundle;
            if (offline != null) {
                Async.supplyAsync(() -> {
                    if (obsolete()) return null;
                    try {
                        if (baseline == null) baseline = PlayerReplaySurface.baseline(recording.id(), index, PlayerRecording.decodePage(offline.baseline(index)));
                        if (obsolete()) return null;
                        return new Page(index, PlayerReplayPage.read(player, recording, index, PlayerRecording.decodePage(offline.page(index)), previous, baseline));
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }).whenComplete(this::finish);
                return;
            }
            Async.supplyAsync(() -> {
                if (obsolete()) return Async.<JsonObject>completed(null);
                if (!authorized()) throw new IllegalStateException("Recording Access Changed");
                JsonObject request = request("page", recording.id());
                request.addProperty("page", index);
                request.addProperty("part", parts.size());
                request.addProperty("packedTerrain", true);
                request.addProperty("recordingVisibilityVersion", 1);
                request.addProperty("playerRecordingSparseVersion", 1);
                if (baseline == null) request.addProperty("baseline", true);
                pending = send(request);
                if (obsolete()) pending.cancel();
                return pending;
            }).thenCompose(result -> result).whenComplete(this::part);
        }

        private boolean rolling;
        private volatile Async<JsonObject> pending;

        void cancel() {
            var request = pending;
            if (request != null) request.cancel();
        }

        void part(JsonObject reply, Throwable failure) {
            if (obsolete() || failure != null || reply == null) {
                finish(null, failure);
                return;
            }
            rolling = FlowJson.bool(reply, "rolling", false);
            if (baseline != null && parts.isEmpty() && reply.has("cuts")) {
                try {
                    int previousTime = -1;
                    for (var item : FlowJson.array(reply, "cuts")) {
                        var fence = item.getAsJsonObject();
                        int at = fence.get("time").getAsInt() - index * PAGE_TICKS;
                        if (at <= previousTime || at >= PAGE_TICKS) throw new IllegalArgumentException("Invalid Recording Cut");
                        var c = fence.getAsJsonObject("cut");
                        var cut = new Retrace.Cut(UUID.fromString(c.get("authority").getAsString()), ReBit.readJsonInteger(FlowJson.value(c.get("incarnation"))),
                            c.get("dimension").getAsString(), ReBit.readJsonInteger(FlowJson.value(c.get("tick"))), ReBit.readJsonInteger(FlowJson.value(c.get("sequence"))));
                        cuts[at] = cut;
                        previousTime = at;
                    }
                } catch (RuntimeException invalid) {
                    finish(null, invalid);
                    return;
                }
            }
            String data = FlowJson.string(reply, "data", "");
            if (FlowJson.integer(reply, "page", -1) != index || FlowJson.integer(reply, "part", -1) != parts.size()
                    || data.isEmpty() || data.length() > PlayerRecording.MAX_ENCODED - length) {
                finish(null, new IllegalArgumentException("Invalid Recording Part"));
                return;
            }
            length += data.length();
            parts.add(data);
            if (FlowJson.bool(reply, "more", false)) {
                if (parts.size() < MAX_PARTS) next();
                else finish(null, new IllegalArgumentException("Too Many Recording Parts"));
                return;
            }
            boolean checkpoint = baseline == null;
            Async.supplyAsync(() -> {
                if (obsolete()) return null;
                String encoded = parts.size() == 1 ? parts.getFirst() : String.join("", parts);
                parts.clear();
                length = 0;
                if (checkpoint) {
                    baseline = PlayerReplaySurface.baseline(recording.id(), index, encoded);
                    return null;
                }
                var decoded = PlayerReplayPage.read(player, recording, index, encoded, previous, baseline);
                for (int i = 0; i < PAGE_TICKS && index * PAGE_TICKS + i < recording.durationTicks(); i++) {
                    if (cuts[i] == null && i > 0) cuts[i] = cuts[i - 1];
                    if (cuts[i] != null && !cuts[i].dimension().equals(decoded.at(index * PAGE_TICKS + i).scene().scene().world())) {
                        throw new IllegalArgumentException("Recording Dimension Changed");
                    }
                }
                return new Page(index, decoded, cuts);
            }).whenComplete((page, problem) -> {
                if (problem != null) finish(null, new IllegalArgumentException("Recording Is Damaged Or Unsupported", problem));
                else if (checkpoint && baseline != null && !obsolete()) next();
                else finish(page, null);
            });
        }

        void finish(Page page, Throwable failure) {
            ScreenManager.getInstance().execute(() -> done(page, failure));
        }

        void done(Page page, Throwable failure) {
            if (fetching != this) return;
            if (!authorized()) {
                clear();
                error(new IllegalStateException("Recording Access Changed"));
                return;
            }
            fetching = null;
            if (rolling && page != null) renewAt = System.nanoTime() + 60_000_000_000L;
            if (page != null && (loading() || showing != null && Math.abs(showing.index() - index) <= 1)) pages.put(index, page);
            if (!loading()) {
                if (showing != null && showing.index() + 1 != index) prefetch();
                return;
            }
            if (failure != null && target / PAGE_TICKS == index) {
                if (showing == null) clear();
                else {
                    target = -1;
                    paused = true;
                }
                error(failure);
                return;
            }
            resolve();
            listener.changed();
        }
    }

    private void error(Throwable failure) {
        String message = failure.getMessage();
        listener.error(message == null || message.isBlank() ? "Could Not Load Recording" : message);
        listener.changed();
    }

    private void clear() {
        if (bundle != null) bundle.close();
        bundle = null;
        current = null;
        renewAt = 0;
        Fetch pending = fetching;
        fetching = null;
        if (pending != null) pending.cancel();
        showing = null;
        admittedPose = null;
        pages.clear();
        surface.clearCache();
        cursor = 0;
        clock = ORIGIN;
        target = -1;
        paused = false;
    }

    @Override public void close() {
        closed = true;
        command = null;
        clear();
    }
}
