package redxax.oxy.remotely.ui.server;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.ui.widgets.management.PlayerContainerPreview;
import restudio.rebase.ui.worldmap.WorldMapViewport;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.util.Notification;

import java.util.Map;
import java.util.function.BooleanSupplier;

final class MapContainerInspection {
    private record Target(String world, int x, int y, int z, long requestedAt) {}

    private final Screen owner;
    private final FlowManager manager;
    private final String serverId;
    private Target waiting;
    private Async<JsonObject> pending;
    private MapCard card;
    private Target displayed;
    private Contents contents;
    private BooleanSupplier admitted;
    private long ticket;

    MapContainerInspection(Screen owner, FlowManager manager, String serverId) {
        this.owner = owner;
        this.manager = manager;
        this.serverId = serverId;
    }

    static boolean supported(String state) {
        return state != null && HistoryTransferSlot.Material.read(state) != null;
    }

    void inspect(String world, int x, int y, int z) {
        Target last = displayed == null ? waiting : displayed;
        boolean same = last != null && last.world().equals(world) && last.x() == x && last.y() == y && last.z() == z;
        long now = System.currentTimeMillis();
        if (same && (waiting != null || pending != null || now < last.requestedAt() + 500)) return;
        if (!same) dismiss();
        waiting = new Target(world, x, y, z, now);
        ReSyncFlowClient flow = manager.existingFlowClient(serverId);
        if (flow == null || !flow.isPlayerTrackingConnected()) manager.ensureFlowClient(serverId, false);
        else if (flow.getPlayerControlCapabilities() == null) flow.requestPlayerControlCapabilities();
        update(flow);
    }

    void update(ReSyncFlowClient flow) {
        if (admitted != null && !admitted.getAsBoolean()) {
            boolean reading = pending != null;
            dismiss();
            if (reading) notice("ReSync Access Changed While Reading The Container");
        }
        if (waiting == null) return;
        JsonObject capabilities = flow == null ? null : flow.getPlayerControlCapabilities();
        if (capabilities != null) {
            Target target = waiting;
            waiting = null;
            if (FlowJson.integer(capabilities, "blockContainerInspectionVersion", 0) == 1) request(flow, target);
            else notice("ReSync Did Not Grant Live Container Access");
            return;
        }
        long now = System.currentTimeMillis();
        if (now >= waiting.requestedAt() + 8000) {
            waiting = null;
            notice(flow == null || !flow.isPlayerTrackingConnected()
                ? "Connect To The Running ReSync Server To View Its Contents" : "ReSync Did Not Return Live Container Access");
        } else {
            FrameSchedule.deadline(Math.min(waiting.requestedAt() + 8000, now + 100));
        }
    }

    private void request(ReSyncFlowClient flow, Target target) {
        displayed = target;
        int generation = flow.collaborationGeneration();
        BooleanSupplier current = () -> manager.existingFlowClient(serverId) == flow && generation == flow.collaborationGeneration()
            && FlowJson.integer(flow.getPlayerControlCapabilities(), "blockContainerInspectionVersion", 0) == 1;
        admitted = current;
        long request = ++ticket;
        pending = flow.requestPlayerControl("inspectBlockContainer", null,
            Map.of("world", target.world(), "x", target.x(), "y", target.y(), "z", target.z()));
        pending.whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (request != ticket) return;
            pending = null;
            if (!current.getAsBoolean() || !ScreenManager.getInstance().isScreenActive(owner)) {
                dismiss();
                if (ScreenManager.getInstance().isScreenActive(owner)) notice("ReSync Access Changed While Reading The Container");
                return;
            }
            if (failure != null) {
                dismiss();
                notice("The Server Did Not Return The Container Contents");
                return;
            }
            String status = FlowJson.string(reply, "status", "unavailable");
            if (!status.equals("ok")) dismiss();
            switch (status) {
                case "not_container" -> notice("This Block No Longer Holds A Live Container");
                case "unloaded" -> notice("Load The Container In Minecraft First");
                case "invalid" -> notice("This Block Is Unavailable In The Live World");
                case "partner_unloaded" -> notice("Load Both Halves Of The Chest In Minecraft First");
                case "loot_pending" -> notice("Open The Container In Minecraft To Generate Its Loot First");
                case "too_large" -> notice("The Container Contents Are Too Large To Show");
                case "denied" -> notice("Live Container Access Is Required");
                case "ok" -> showSnapshot(reply, target.x(), target.y(), target.z());
                default -> notice("The Container Contents Are Unavailable");
            }
        }));
    }

    private void showSnapshot(JsonObject reply, int x, int y, int z) {
        try {
            PlayerContainerSnapshot snapshot = PlayerContainerSnapshot.read(reply.getAsJsonObject("data"), false).snapshot();
            if (contents != null) {
                contents.preview.update(snapshot, true);
                contents.setHeight(contents.preview.contentHeight());
                FrameSchedule.request();
                return;
            }
            contents = new Contents(snapshot, serverId);
            int width = contents.preview.contentWidth() + 10;
            var panel = MapCard.panel("Live • " + x + ", " + y + ", " + z, width, this::dismiss).addRow("", contents).build();
            card = new MapCard(owner, panel);
        } catch (RuntimeException unavailable) {
            dismiss();
            notice("The Container Contents Are Unavailable");
        }
    }

    void place(WorldMapViewport viewport) {
        if (card == null) return;
        double[] point = viewport.mapScreen(displayed.x() + .5, displayed.y() + 1.0, displayed.z() + .5);
        card.place(point, 8 + Math.round(viewport.zoom() * .5f));
    }

    boolean dismiss() {
        ++ticket;
        boolean open = pending != null || waiting != null || card != null;
        waiting = null;
        admitted = null;
        if (pending != null) {
            pending.cancel(false);
            pending = null;
        }
        displayed = null;
        if (contents != null) contents.preview.clear();
        contents = null;
        if (card != null) card.close();
        card = null;
        return open;
    }

    static void notice(String detail) {
        new Notification.Builder().message("Container Unavailable").description(detail).type(Notification.Type.ERROR).build();
    }

    private static final class Contents extends AnimatedWidget {
        private final PlayerContainerPreview preview;
        private int pointerX, pointerY;

        Contents(PlayerContainerSnapshot snapshot, String serverId) {
            super(0, 0, 176, 1, "");
            preview = new PlayerContainerPreview(ApplicationHostRegistry::gameAssets, serverId, true);
            preview.update(snapshot, false);
            setSize(preview.contentWidth(), preview.contentHeight());
            animateElevation = false;
            entranceAnimationEnabled = false;
            enableHoverColors = false;
            transparent = true;
            setClickableSurface(false);
        }

        @Override protected boolean livePaint() { return true; }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            pointerX = mouseX;
            pointerY = mouseY;
            preview.draw(context, getX(), getY(), getWidth(), getHeight(), mouseX, mouseY);
        }

        @Override public void renderHintOverlay(IDrawContext context) {
            preview.drawTooltip(context, pointerX, pointerY);
        }
    }
}
