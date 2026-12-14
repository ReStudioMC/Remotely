package redxax.oxy.remotely.ui.server;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.ui.widgets.management.PlayerContainerPreview;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.util.Notification;

import java.util.Map;
import java.util.function.BooleanSupplier;

final class MapContainerInspection {
    private record Target(String world, int x, int y, int z, long deadline) {}

    private final Screen owner;
    private final FlowManager manager;
    private final String serverId;
    private Target waiting;
    private Async<JsonObject> pending;
    private PopupWidget popup;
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
        dismiss();
        waiting = new Target(world, x, y, z, System.currentTimeMillis() + 8000);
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
        if (now >= waiting.deadline()) {
            waiting = null;
            notice(flow == null || !flow.isPlayerTrackingConnected()
                ? "Connect To The Running ReSync Server To View Its Contents" : "ReSync Did Not Return Live Container Access");
        } else {
            FrameSchedule.deadline(Math.min(waiting.deadline(), now + 100));
        }
    }

    private void request(ReSyncFlowClient flow, Target target) {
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
                admitted = null;
                notice("The Server Did Not Return The Container Contents");
                return;
            }
            switch (FlowJson.string(reply, "status", "unavailable")) {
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
            if (popup == null) admitted = null;
        }));
    }

    private void showSnapshot(JsonObject reply, int x, int y, int z) {
        try {
            PlayerContainerSnapshot snapshot = PlayerContainerSnapshot.read(reply.getAsJsonObject("data"), false).snapshot();
            Contents contents = new Contents(snapshot, serverId);
            int width = Math.max(1, Math.min(owner.getWidth() - 12, 226));
            contents.setHeight(contents.preview.preferredHeight(width - 16));
            popup = new PopupWidget.Builder("Live Container · " + x + ", " + y + ", " + z).width(width).padding(8)
                .setAntiOutOfBound(true).setResizable(false).addRow("", contents).onClose(() -> {
                    popup = null;
                    admitted = null;
                }).build();
            popup.setOwnerScreen(owner).centerOnOwner().show();
        } catch (RuntimeException unavailable) {
            notice("The Container Contents Are Unavailable");
        }
    }

    boolean dismiss() {
        ++ticket;
        boolean open = pending != null || waiting != null || popup != null;
        waiting = null;
        admitted = null;
        if (pending != null) {
            pending.cancel(false);
            pending = null;
        }
        PopupWidget previous = popup;
        popup = null;
        if (previous != null) previous.hideImmediately();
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
