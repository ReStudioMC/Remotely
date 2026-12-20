package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.PlayerSectionState;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.RowWidget;

public final class PlayerMapDetails implements AutoCloseable {
    private final PlayerManagerController.ProfilePrewarm profile;
    private final InventoryWidget inventory;
    private final PlayerHudWidget status;
    private final PopupWidget panel;
    private final AnimatedButton message;
    private final IconButton view;
    private String badge = "";

    public PlayerMapDetails(PopupWidget.Builder builder, MinecraftPlayerLocation location, PlayerManagerController controller, Runnable watch, Runnable manage) {
        var player = new UnifiedPlayer(location.uuid(), location.name());
        player.updateOnline(location.online(), "map", 1);
        status = new PlayerHudWidget(controller.getReSyncServerId(), ApplicationHostRegistry::gameAssets, true);
        inventory = new InventoryWidget(0, 0, 176, 166, player, controller, null, InventoryWidget.Mode.INVENTORY, () -> false, null, null);
        message = new AnimatedButton.Builder().label("Loading Inventory").size(182, 18).active(false).build();
        view = new IconButton.Builder().label("Player View").imagePath("video.png").size(96, 18).onClick(watch).build();
        var actions = new RowWidget.Builder().size(196, 18).padding(4).addWidget(view)
            .addWidget(new IconButton.Builder().label("Manage").imagePath("person.png").size(96, 18).hint("Manage Player").onClick(manage).build()).build();
        panel = builder.addRow("", actions).addRow("status", "", status)
            .addRow("inventory", "", inventory).addRow("message", "", message).build();
        panel.setRowVisibility("status", false);
        panel.setRowVisibility("inventory", false);
        profile = controller.watchPreview(player, this::update);
    }

    private void update(PlayerManagementSnapshot snapshot) {
        var data = snapshot.playerData();
        status.update(data);
        if (status.isVisible() != (data != null)) panel.setRowVisibility("status", data != null);
        var items = snapshot.equipmentData();
        var state = snapshot.section(PlayerSection.INVENTORY);
        if (items != null) inventory.setData(items, state.revision(), snapshot.inventoryStreamId(PlayerSection.INVENTORY));
        if (inventory.isVisible() != (items != null)) panel.setRowVisibility("inventory", items != null);
        boolean stale = state.status() == PlayerSectionState.Status.STALE;
        String next = items == null || stale ? "" : "resync".equals(state.source()) ? "Live" : "Saved";
        if (!badge.equals(next)) {
            badge = next;
            panel.setTitleBadge(next);
        }
        if (message.isVisible() != (items == null || stale)) panel.setRowVisibility("message", items == null || stale);
        if (message.isVisible()) message.setMessage(stale ? "Last Known Inventory"
            : state.status() == PlayerSectionState.Status.LOADING ? "Loading Inventory" : "Inventory Unavailable");
        FrameSchedule.request();
    }

    public PopupWidget panel() { return panel; }

    public void sync(boolean available) {
        profile.sync();
        if (view.isActive() == available) return;
        view.setActive(available);
        view.setHint(available ? "Watch Player" : "Requires An Online Player And ReSync");
    }

    @Override public void close() {
        profile.close();
    }
}
