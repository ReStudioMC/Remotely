package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapFeatures;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rebase.ui.worldmap.WorldMapViewport;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.IconButton;

public final class PlayerWorldView implements WorldMapViewport.Camera {
    private final PlayerManagerController controller;
    private final UnifiedPlayer player;
    private final PlayerModelPreviewWidget preview;
    private final PlayerPreviewScene scene;
    private final PlayerManagerController.PlayerObservation presence;
    private PlayerManagerController.ProfilePrewarm profile;
    private volatile boolean online;
    private boolean closed, orbiting, drawn, watching;
    private int x, y, width, height;
    private long checkAt, waitingSince;

    public PlayerWorldView(MinecraftPlayerLocation location, PlayerManagerController controller, Screen owner, WorldMapFeatures features) {
        this.controller = controller;
        online = location.online();
        player = new UnifiedPlayer(location.uuid(), location.name());
        player.updateOnline(online, "map", 1);
        preview = new PlayerModelPreviewWidget(player, controller, FrameSchedule::request);
        preview.host(owner, location);
        scene = preview.world();
        scene.mapFeatures(features);
        scene.arrive(location.yaw());
        presence = controller.observePresence(snapshot -> {
            if (!snapshot.presenceKnown()) return;
            boolean next = snapshot.onlinePlayers().contains(location.uuid());
            if (online == next) return;
            online = next;
            FrameSchedule.request();
        });
    }

    @Override public void surface(WorldMapSession session) {
        if (!closed) preview.setSurface(session);
    }

    public void viewOptions(ReMouseEvent event) {
        if (!closed && !controlling()) preview.viewOptions(event);
    }

    public boolean firstPerson() { return scene.firstPerson(); }
    public boolean firstPersonSupported() { return online && PlayerPreviewScene.supportsFirstPerson(preview.source()); }
    public boolean soundsSupported() { return online && preview.source() != null && preview.source().supportsSceneLayers(); }
    public boolean controlling() { return preview.controlling(); }
    public String controlReason() { return preview.controlReason(); }

    public void toolbar(IconButton control, IconButton sound) { preview.toolbar(control, sound); }

    public void controlPlayer() {
        orbiting = false;
        preview.controlPlayer();
    }

    public void togglePerspective() {
        if (!firstPersonSupported() || controlling()) return;
        orbiting = false;
        scene.firstPerson(!scene.firstPerson(), preview.source());
        FrameSchedule.request();
    }

    public void sounds(boolean enabled) {
        if (!closed) scene.sounds(enabled);
    }

    private void sync(long now) {
        if (now < checkAt && watching == online) return;
        checkAt = now + 500;
        watching = online;
        preview.setVisualsActive(watching, true);
        if (!online || !controller.isReSyncPlayerManagementAvailable()) {
            if (profile != null) profile.close();
            profile = null;
            orbiting = false;
            return;
        }
        if (profile == null) {
            profile = controller.watchPreview(player, preview::update);
            waitingSince = now;
        } else profile.sync();
    }

    @Override public boolean ready(int width, int height) {
        if (closed) return false;
        long now = System.currentTimeMillis();
        sync(now);
        if (waitingSince == 0) waitingSince = now;
        if (!online || preview.prepareWorld(width, height) || now - waitingSince >= 1500) return true;
        FrameSchedule.deadline(Math.min(checkAt, waitingSince + 1500));
        return false;
    }

    @Override public void render(IDrawContext context, int x, int y, int width, int height, int mouseX, int mouseY, float delta) {
        if (closed || width <= 0 || height <= 0) return;
        long now = System.currentTimeMillis();
        sync(now);
        this.width = width;
        this.height = height;
        this.x = x;
        this.y = y;
        context.pushScissorState();
        try {
            context.enableScissor(x, y, x + width, y + height);
            context.fill(x, y, x + width, y + height, 0xFF101010);
            drawn = preview.renderWorld(context, x, y, width, height, mouseX, mouseY, delta);
            if (drawn) {
                waitingSince = 0;
                FrameSchedule.animate();
            } else {
                if (waitingSince == 0) waitingSince = now;
                String label = !online ? "Player Is Offline" : preview.source() == null ? "Player View Requires ReSync"
                        : now - waitingSince < 3000 ? "Loading Player View" : "Player View Unavailable";
                context.drawText(label, x + (width - TextRenderer.tr.getWidth(label)) / 2, y + height / 2 - 4, 0xFFFFFFFF, true);
                FrameSchedule.deadline(now + 500);
            }
        } finally {
            context.popScissorState();
        }
    }

    private boolean inside(double px, double py) {
        return !closed && drawn && px >= x && py >= y && px < x + width && py < y + height;
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!inside(event.x(), event.y())) return false;
        if (event.button() == ReMouseButton.RIGHT) {
            viewOptions(event);
        } else if (event.button() == ReMouseButton.LEFT && !firstPerson()) orbiting = true;
        else return false;
        return event.finish(true);
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        if (!orbiting || event.button() != ReMouseButton.LEFT) return false;
        scene.orbit((float) event.deltaX() * .75f, (float) event.deltaY() * .5f);
        FrameSchedule.request();
        return event.finish(true);
    }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        if (!orbiting || event.button() != ReMouseButton.LEFT && event.action() != ReMouseEvent.Action.CANCELLED) return false;
        orbiting = false;
        return event.finish(true);
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (!inside(event.x(), event.y())) return false;
        double factor = PlayerPreviewScene.zoomFactor(event);
        if (!Double.isFinite(factor) || factor <= 0) return false;
        if (scene.zoom(factor)) FrameSchedule.request();
        return event.finish(true);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (profile != null) profile.close();
        presence.close();
        preview.setSurface(null);
        preview.close();
    }
}
