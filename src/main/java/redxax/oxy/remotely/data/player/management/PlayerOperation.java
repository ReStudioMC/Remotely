package redxax.oxy.remotely.data.player.management;

import restudio.rebase.minecraft.player.PlayerItem;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public record PlayerOperation(String operationId, Type type, UUID playerId, String text, boolean flag, long baseRevision, List<InventoryEdit> inventoryEdits, List<PlayerItem> inventoryDrops) {
    public PlayerOperation(String operationId, Type type, UUID playerId, String text, boolean flag, long baseRevision, List<InventoryEdit> inventoryEdits) {
        this(operationId, type, playerId, text, flag, baseRevision, inventoryEdits, List.of());
    }

    public enum Type {
        KICK,
        BAN,
        UNBAN,
        OP,
        DEOP,
        WHITELIST,
        UNWHITELIST,
        COMMAND,
        INVENTORY_EDIT
    }

    public record InventoryEdit(String slot, PlayerItem item) {
        public InventoryEdit(String slot, String id, int count, int itemSlot, Map<String, Object> tag) {
            this(slot, new PlayerItem(id, count, itemSlot, tag));
        }
    }
}
