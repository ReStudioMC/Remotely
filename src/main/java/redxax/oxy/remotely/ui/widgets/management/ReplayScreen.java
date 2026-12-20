package redxax.oxy.remotely.ui.widgets.management;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.resync.protocol.ReplayBundle;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.resync.protocol.Retrace;
import java.util.UUID;

public final class ReplayScreen extends ReScreen {
    public sealed interface Target permits Moment, Saved {
        UUID player();
        UUID recording();
    }

    record Saved(UUID player, UUID recording, String name) implements Target {}

    public record Moment(UUID player, UUID recording, long millis, Retrace.Cut world) implements Target {
        public Moment {
            if (player == null || millis <= 0) throw new IllegalArgumentException();
        }

        void bind(JsonObject request) {
            if (world == null) return;
            request.addProperty("recordingWorld", world.dimension());
            request.addProperty("recordingAuthority", world.authority().toString());
            request.addProperty("recordingIncarnation", Long.toString(world.incarnation()));
            request.addProperty("recordingTick", Long.toString(world.tick()));
            request.addProperty("recordingSequence", Long.toString(world.sequence()));
        }

        public static Moment at(Retrace.Change change, Retrace.Cut source) {
            return new Moment(change.actorId(), null, change.time(), new Retrace.Cut(source.authority(), source.incarnation(),
                source.dimension(), change.tick(), change.sequence()));
        }
    }

    public static boolean canFind(ReSyncFlowClient source) {
        return PlayerReplay.playback(source) && FlowJson.integer(source.getPlayerControlCapabilities(), "playerRecordingFindVersion", 0) == 1;
    }

    public static boolean canPreserve(ReSyncFlowClient source) {
        return canFind(source) && FlowJson.integer(source.getPlayerControlCapabilities(), "recordingCatalogVersion", 0) == 1
            && source.retraceActions().contains(Retrace.Action.PIN) && source.retraceActions().contains(Retrace.Action.INSPECT);
    }

    public static void preserve(ReSyncFlowClient source, Moment moment) {
        if (!canPreserve(source) || moment.world() == null) return;
        long generation = source.retraceGeneration();
        var request = PlayerReplay.request("find", moment.player(), null);
        request.addProperty("since", moment.millis());
        request.addProperty("recordingCatalogVersion", 1);
        moment.bind(request);
        PlayerReplay.send(source, request).thenCompose(reply -> {
            if (!canPreserve(source) || source.retraceGeneration() != generation) return Async.failed(new IllegalStateException("Recording Access Changed"));
            var entry = PlayerReplay.metadata(FlowJson.object(reply, "recording"), moment.player());
            int frame = FlowJson.integer(reply, "tick", -1);
            if (entry.active()) return Async.failed(new IllegalStateException("Wait Until This Recording Is Saved"));
            if (frame < 0 || frame >= entry.durationTicks()) return Async.failed(new IllegalStateException("Invalid Recording Time"));
            return new ReplayFiles(source, UUID.fromString(entry.id())).pin(entry.durationTicks(), true);
        }).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (failure != null) Notification.error("Could Not Preserve Evidence", failure);
            else new Notification("Recording Protected", "Remove Protection In Recordings To Allow Cleanup", Notification.Type.SUCCESS);
        }));
    }

    private final Screen parent;
    private final ReSyncFlowClient source;
    private final Target incident;

    public ReplayScreen(Screen parent, ReSyncFlowClient source, Target incident) {
        this.parent = parent;
        this.source = source;
        this.incident = incident;
        reader = null;
    }

    private final ReplayBundle.Reader reader;
    private PlayerModelPreviewWidget preview;
    private boolean released;
    private boolean suspended;
    private boolean ended;
    private AutoCloseable watch;

    ReplayScreen(Screen parent, ReplayBundle.Reader reader) {
        this.parent = parent;
        this.reader = reader;
        source = null;
        incident = null;
    }

    public String getDesktopAppId() { return "replay"; }
    public String getDesktopAppTitle() {
        return reader != null ? "Replay · " + reader.header().name() : incident instanceof Saved saved ? "Replay · " + saved.name() : "Replay";
    }
    public String getDesktopAppIconPath() { return "history.png"; }

    @Override public void init() {
        super.init();
        header().addLeft("close.png", this::close, "Close Replay").build();
        boolean first = preview == null;
        if (first) {
            if (source != null) watch = source.watchServerSettings();
            var owner = reader == null ? new UnifiedPlayer(incident.player(), incident instanceof Saved saved ? saved.name() : "")
                    : new UnifiedPlayer(reader.header().player(), reader.header().name());
            preview = new PlayerModelPreviewWidget(owner, null, this::previewChanged);
            preview.setVisible(false);
            setLoading(true);
        }
        addDrawableChild(preview);
        if (first && reader == null) preview.open(source, incident);
        else if (first) preview.open(reader);
    }

    private void previewChanged() {
        boolean playing = preview.hasScreenOverlay();
        preview.setVisible(playing);
        setLoading(false);
        if (playing) {
            if (suspended) preview.pauseReplay();
        } else if (!released) {
            ended = true;
            if (client.isScreenActive(this)) close();
        }
    }

    @Override protected PlayerModelPreviewWidget opaqueOverlay() {
        return preview != null && preview.hasScreenOverlay() ? preview : null;
    }

    @Override protected void advanceFrame(float delta) {
        super.advanceFrame(delta);
        if (ended && client.isScreenActive(this)) {
            close();
            return;
        }
        PlayerModelPreviewWidget playback = opaqueOverlay();
        if (playback != null) playback.advance();
    }

    @Override protected boolean captureKeyPressed(ReKeyEvent event) {
        PlayerModelPreviewWidget playback = opaqueOverlay();
        if (playback != null) return playback.keyPressed(event.retarget(playback));
        if (event.key() == ReKey.ESCAPE && !event.repeat()) {
            close();
            return event.finish(true);
        }
        return super.captureKeyPressed(event);
    }

    @Override public void removed() {
        released = true;
        closeWatch();
        if (preview != null) preview.close();
        if (reader != null) reader.close();
        super.removed();
    }

    @Override public void onSuspended() {
        suspended = true;
        if (preview != null) preview.pauseReplay();
        closeWatch();
        super.onSuspended();
    }

    @Override public void onResumed() {
        super.onResumed();
        suspended = false;
        if (watch == null && source != null) watch = source.watchServerSettings();
    }

    private void closeWatch() {
        if (watch != null) try { watch.close(); } catch (Exception ignored) {}
        watch = null;
    }

    @Override public void close() {
        client.goBack(this, parent);
        if (!client.isScreenActive(this)) client.discardHistoryScreen(this);
    }
}
