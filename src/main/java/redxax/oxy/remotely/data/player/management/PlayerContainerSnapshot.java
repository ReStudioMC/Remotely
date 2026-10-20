package redxax.oxy.remotely.data.player.management;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rebase.minecraft.player.PlayerItem;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public record PlayerContainerSnapshot(String key, String type, String title, String component, int topSize, int slotCount,
                                      List<PlayerItem> slots, Map<String, Integer> properties, long revision, long id, PlayerItem cursor, String entityType) {
    public PlayerContainerSnapshot {
        key = key == null ? "" : key;
        type = type == null ? "" : type;
        title = title == null ? "" : title;
        component = component == null ? "" : component;
        entityType = entityType == null ? "" : entityType;
        if (key.isBlank() || topSize < 0 || topSize > 128 || slotCount < topSize || slotCount > 256 || revision < 0 || id < 0) throw new IllegalArgumentException("Invalid Container Snapshot");
        slots = List.copyOf(slots);
        properties = Map.copyOf(properties);
        for (PlayerItem item : slots) if (item.slot() < 0 || item.slot() >= slotCount) throw new IllegalArgumentException("Invalid Container Slot");
        if (cursor != null && cursor.slot() != -1) throw new IllegalArgumentException("Invalid Carried Slot");
        if (cursor != null && (cursor.count() <= 0 || "minecraft:air".equals(cursor.id()))) cursor = null;
    }

    public Map<Integer, PlayerItem> items() {
        Map<Integer, PlayerItem> items = new LinkedHashMap<>();
        for (PlayerItem item : slots) if (item.count() > 0 && item.id() != null && !item.id().equals("minecraft:air")) items.put(item.slot(), item);
        return Map.copyOf(items);
    }

    public static Update read(JsonObject payload, boolean partial) {
        Map<String, Integer> properties = new LinkedHashMap<>();
        if (payload.has("containerProperties") && payload.get("containerProperties").isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : payload.getAsJsonObject("containerProperties").entrySet()) {
                if (entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isNumber()) properties.put(entry.getKey(), entry.getValue().getAsInt());
            }
        }
        List<PlayerItem> slots = ReSyncPlayerDataAdapter.rawItems(payload.has("containerItems") ? FlowJson.value(payload.get("containerItems")) : List.of());
        List<PlayerItem> carried = ReSyncPlayerDataAdapter.rawItems(payload.has("containerCursor") && payload.get("containerCursor").isJsonObject()
                ? List.of(FlowJson.value(payload.get("containerCursor"))) : List.of());
        PlayerContainerSnapshot value = new PlayerContainerSnapshot(FlowJson.string(payload, "containerKey", ""), FlowJson.string(payload, "containerType", ""),
                FlowJson.string(payload, "containerTitle", ""), FlowJson.string(payload, "containerComponent", ""), FlowJson.integer(payload, "containerTopSize", 0),
                FlowJson.integer(payload, "containerSlotCount", 0), slots, properties, FlowJson.longValue(payload, "containerRevision", -1L), FlowJson.longValue(payload, "containerId", 0L),
                carried.isEmpty() ? null : carried.getFirst(), FlowJson.string(payload, "containerEntityType", ""));
        return new Update(value, partial);
    }

    public record Update(PlayerContainerSnapshot snapshot, boolean partial) {
        public PlayerContainerSnapshot apply(PlayerContainerSnapshot previous) {
            if (!partial) return snapshot;
            if (previous == null || previous.id != snapshot.id || !previous.key.equals(snapshot.key) || !previous.type.equals(snapshot.type)
                    || previous.topSize != snapshot.topSize || previous.slotCount != snapshot.slotCount || snapshot.revision <= previous.revision) return previous;
            Map<Integer, PlayerItem> items = new LinkedHashMap<>(previous.items());
            for (PlayerItem item : snapshot.slots) {
                if (item.count() <= 0 || item.id() == null || item.id().equals("minecraft:air")) items.remove(item.slot());
                else items.put(item.slot(), item);
            }
            Map<String, Integer> properties = new LinkedHashMap<>(previous.properties);
            properties.putAll(snapshot.properties);
            return new PlayerContainerSnapshot(snapshot.key, snapshot.type, snapshot.title, snapshot.component, snapshot.topSize, snapshot.slotCount,
                    List.copyOf(items.values()), properties, snapshot.revision, snapshot.id, snapshot.cursor, snapshot.entityType);
        }
    }
}
