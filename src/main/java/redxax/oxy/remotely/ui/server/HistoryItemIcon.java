package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.ui.ItemIconPreview;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.ui.widgets.IconButton;

final class HistoryItemIcon {
    static final int SIZE = 18;

    private HistoryItemIcon() {}

    static IconButton framed(MinecraftRenderItem item) {
        return new IconButton.Builder().minecraftItem(item).size(SIZE, SIZE)
            .active(false).enableHoverColors(false).animateElevation(false).entranceAnimation(false).build();
    }

    static MinecraftRenderItem resolve(String serverId, MinecraftRenderItem item) {
        if (item == null || item.isEmpty()) return null;
        if (!item.id().startsWith("provider:") && !item.id().startsWith("content:")) return item;
        var projected = ItemIconPreview.project(serverId, item.id()).toRenderItem();
        if (projected == null || projected.count() == item.count()) return projected;
        return new MinecraftRenderItem(projected.id(), item.count(), projected.name(), projected.lore(), projected.modelData(),
            projected.tag(), projected.predicates());
    }
}
