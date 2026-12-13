package redxax.oxy.remotely.ui.widgets.management;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.resync.protocol.PlayerRecording;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
    private List<Recording> recordings = List.of();
    private Recording active, current;
    private Page showing;
    private volatile Fetch fetching;
    private JsonObject command;
    private long nextStatus;
    private boolean checking;
    private int page, cursor, total = -1, totalTicks;
    private long totalBytes, since;
    private String order = "newest";
    private volatile int target = -1;
    private long clock = ORIGIN, last;
    private double speed = 1;
    private boolean more, paused, closed, seeking;
    private PlayerVisualEvent admittedPose;

    interface Listener {
        void reset();
        void visual(PlayerVisualEvent event);
        default void preview(PlayerVisualEvent next) {}
        void data(PlayerData data);
        void changed();
        void error(String message);
    }

    record Recording(String id, String name, long startedAt, int durationTicks, boolean active, int pages, long bytes) {
        String size() { return size(bytes); }

        static String size(long bytes) {
            if (bytes < 0) return "";
            long hundredths = (bytes + 5_000) / 10_000;
            if (hundredths == 0) return "<0.01 MB";
            return hundredths / 100 + "." + (hundredths % 100 < 10 ? "0" : "") + hundredths % 100 + " MB";
        }

        String details() {
            String label = (active ? "Recording · " : "") + PlayerReplayControls.duration(durationTicks);
            if (bytes >= 0) label += " · " + size();
            return active ? label : label + " · " + name;
        }
    }

    private record Page(int index, PlayerReplayPage replay) {}

    PlayerReplay(UUID player, ReSyncFlowClient client, Listener listener) {
        this.player = player;
        this.client = client;
        this.listener = listener;
    }

    List<Recording> recordings() { return recordings; }
    int page() { return page; }
    int total() { return total; }
    int totalTicks() { return totalTicks; }
    long totalBytes() { return totalBytes; }
    boolean more() { return more; }
    Recording active() { return active; }
    Recording current() { return current; }
    boolean busy() { return command != null; }
    String pending() { return FlowJson.string(command, "action", ""); }
    boolean loading() { return target >= 0; }
    boolean paused() { return paused; }
    int tick() { return loading() ? target : cursor; }
    double speed() { return speed; }
    long nanos() { return clock; }
    WorldMapSession surface() { return surface.session; }
    static long time(int tick) { return ORIGIN + tick * TICK; }

    void list(int page) { if (page >= 0) submit("list", null, page); }

    void filter(long since, String order) {
        if (closed || busy() || current != null) return;
        this.since = since;
        this.order = order;
        list(0);
    }

    void start() { if (active == null) submit("start", null, 0); }
    void stop() { if (active != null) submit("stop", active.id(), 0); }
    void open(String id) { if (id != null && !id.isBlank()) submit("open", id, 0); }
    void delete(String id) {
        if (id == null || recordings.stream().noneMatch(entry -> !entry.active() && id.equals(entry.id()))) return;
        submit("delete", id, page);
    }

    void refreshActive() {
        Recording entry = active;
        if (closed || entry == null || entry.bytes() < 0 || current != null || busy() || checking) return;
        long now = System.nanoTime();
        if (now < nextStatus) return;
        nextStatus = now + PAGE_TICKS * TICK;
        checking = true;
        send(request("status", entry.id())).thenApply(reply -> metadata(FlowJson.object(reply, "recording")))
                .whenComplete((updated, failure) -> ScreenManager.getInstance().execute(() -> {
            checking = false;
            if (failure != null || closed || busy() || entry != active) return;
            if (!entry.id().equals(updated.id()) || entry.equals(updated)) return;
            if (!updated.active()) {
                active = null;
                list(page);
                return;
            }
            if (total >= 0 && page == 0) {
                totalTicks += updated.durationTicks() - entry.durationTicks();
                totalBytes += updated.bytes() - entry.bytes();
            }
            active = updated;
            recordings = recordings.stream().map(item -> item.id().equals(entry.id()) ? updated : item).toList();
            listener.changed();
        }));
    }

    private JsonObject request(String action, String id) {
        JsonObject request = new JsonObject();
        request.addProperty("type", "player_recording");
        request.addProperty("action", action);
        request.addProperty("playerId", player.toString());
        request.addProperty("requestId", UUID.randomUUID().toString());
        if (id != null) request.addProperty("recordingId", id);
        return request;
    }

    private Async<JsonObject> send(JsonObject request) {
        return client.requestPlayerControl(request).thenApply(reply -> {
            if (!FlowJson.bool(reply, "success", false)) throw new IllegalStateException(FlowJson.string(reply, "error", "Recording Request Failed"));
            if (!request.get("requestId").equals(reply.get("requestId")) || !request.get("action").equals(reply.get("action"))
                    || !request.get("playerId").equals(reply.get("playerId"))) throw new IllegalArgumentException("Invalid Recording Reply");
            return reply;
        });
    }

    private void submit(String action, String id, int index) {
        if (closed || busy() || current != null) return;
        JsonObject request = request(action, id);
        if ("list".equals(action)) {
            request.addProperty("page", index);
            request.addProperty("since", since);
            request.addProperty("order", order);
        }
        command = request;
        send(request).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || request != command) return;
            command = null;
            if (failure != null) {
                error(failure);
                return;
            }
            try {
                if ("list".equals(action)) {
                    List<Recording> entries = new ArrayList<>();
                    for (JsonElement entry : FlowJson.array(reply, "recordings")) entries.add(metadata(entry.getAsJsonObject()));
                    recordings = List.copyOf(entries);
                    page = FlowJson.integer(reply, "page", index);
                    total = FlowJson.integer(reply, "total", -1);
                    totalBytes = FlowJson.longValue(reply, "totalBytes", 0);
                    totalTicks = FlowJson.integer(reply, "totalTicks", 0);
                    if (page == 0) {
                        active = entries.stream().filter(Recording::active).findFirst().orElse(null);
                        nextStatus = System.nanoTime() + PAGE_TICKS * TICK;
                    }
                    more = FlowJson.bool(reply, "more", false);
                } else if ("delete".equals(action)) {
                    if (!id.equals(FlowJson.string(reply, "recordingId", ""))) throw new IllegalArgumentException("Incorrect Recording");
                    recordings = recordings.stream().filter(entry -> !id.equals(entry.id())).toList();
                    list(recordings.isEmpty() && !more ? Math.max(0, index - 1) : index);
                    return;
                } else {
                    Recording entry = metadata(FlowJson.object(reply, "recording"));
                    String expected = id == null ? request.get("requestId").getAsString() : id;
                    if (!expected.equals(entry.id())) throw new IllegalArgumentException("Incorrect Recording");
                    if ("open".equals(action)) {
                        if (entry.active() || entry.durationTicks() <= 0 || entry.pages() != 1 + (entry.durationTicks() - 1) / PAGE_TICKS)
                            throw new IllegalArgumentException("Recording Is Not Ready");
                        current = entry;
                        paused = false;
                        seek(0);
                        return;
                    }
                    active = entry.active() ? entry : null;
                    list(0);
                    return;
                }
            } catch (RuntimeException invalid) {
                error(invalid);
                return;
            }
            listener.changed();
        }));
        listener.changed();
    }

    private Recording metadata(JsonObject item) {
        if (!player.toString().equals(FlowJson.string(item, "playerId", ""))) throw new IllegalArgumentException("Incorrect Recording Owner");
        return new Recording(UUID.fromString(FlowJson.string(item, "id", "")).toString(), FlowJson.string(item, "name", ""),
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
        seeking = showing == null || target != cursor + 1;
        resolve();
        listener.changed();
    }

    void advance() {
        if (current == null || loading() || paused) return;
        long now = System.nanoTime();
        long elapsed = Math.clamp((long) ((now - last) * speed), 0, 5 * TICK);
        last = now;
        long next = Math.min(time(current.durationTicks()), clock + elapsed);
        int through = Math.min(current.durationTicks() - 1, (int) ((next - ORIGIN) / TICK));
        PlayerReplayPage.Step latest = null;
        PlayerReplayPage.Step latestData = null;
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
                PlayerReplayPage.Step step = step(cursor + 1, latestData);
                if (step.dataChanged() && step.events().isEmpty()) latestData = step;
                else if (!step.events().isEmpty()) latestData = null;
                latest = step;
            }
        }
        flushStep(latest, latestData);
        clock = next;
        if (clock == time(current.durationTicks())) pause(true);
    }

    private void flushStep(PlayerReplayPage.Step latest, PlayerReplayPage.Step latestData) {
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

    private PlayerReplayPage.Step step(int tick, PlayerReplayPage.Step pendingData) {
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
        PlayerReplayPage.Step step = showing.replay().at(tick);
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

    private void preview(PlayerReplayPage.Step step) {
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
        if (paused || future.pose() == admittedPose || step.pose().motionEpoch() != future.pose().motionEpoch()) return;
        if (future.pose().pose().crouching() == step.pose().pose().crouching()
                && future.pose().pose().usingItem() == step.pose().pose().usingItem()
                && future.pose().pose().dead() == step.pose().pose().dead()) listener.visual(admittedPose = future.pose());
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
            Async.supplyAsync(() -> {
                if (obsolete()) return Async.<JsonObject>completed(null);
                JsonObject request = request("page", recording.id());
                request.addProperty("page", index);
                request.addProperty("part", parts.size());
                request.addProperty("packedTerrain", true);
                if (baseline == null) request.addProperty("baseline", true);
                return send(request);
            }).thenCompose(result -> result).whenComplete(this::part);
        }

        void part(JsonObject reply, Throwable failure) {
            if (obsolete() || failure != null || reply == null) {
                finish(null, failure);
                return;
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
                return new Page(index, PlayerReplayPage.read(player, recording, index, encoded, previous, baseline));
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
            fetching = null;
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

    void leave() {
        if (closed) return;
        if ("open".equals(pending()) || "list".equals(pending())) command = null;
        clear();
        listener.changed();
    }

    private void clear() {
        current = null;
        fetching = null;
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
