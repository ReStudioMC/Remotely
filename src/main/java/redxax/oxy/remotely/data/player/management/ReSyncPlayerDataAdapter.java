package redxax.oxy.remotely.data.player.management;

import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingJson;
import restudio.rebase.minecraft.player.PlayerAttributeValue;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerEffect;
import restudio.rebase.minecraft.player.PlayerEnderChest;
import restudio.rebase.minecraft.player.PlayerItem;
import restudio.rebase.minecraft.player.PlayerLocation;
import redxax.oxy.remotely.flow.data.FlowJson;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

public final class ReSyncPlayerDataAdapter {
    private ReSyncPlayerDataAdapter() {
    }

    public static PlayerDataContribution adapt(PlayerDossier dossier, long connectionGeneration) {
        return adapt(dossier, connectionGeneration, null);
    }

    public static PlayerDataContribution adapt(PlayerDossier dossier, long connectionGeneration, PlayerDataContribution previous) {
        if (dossier == null) return null;
        PlayerFacetState facet = dossier.getFacets().get("playerData");
        if (facet == null || facet.getData().isEmpty()) return null;
        PlayerFacetState location = dossier.getFacets().get("worldLocation");
        return adapt(facet.getData(), location == null ? null : location.getData(), facet.getUpdatedAt(), connectionGeneration, previous, facet.getInventoryStreamId());
    }

    public static PlayerDataContribution adapt(Map<String, Object> data, long observedAt, long connectionGeneration) {
        return adapt(data, null, observedAt, connectionGeneration, null, null);
    }

    private static PlayerDataContribution adapt(Map<String, Object> data, Map<String, Object> worldLocation, long observedAt,
                                                long connectionGeneration, PlayerDataContribution previous, String inventoryStreamId) {
        if (data == null || data.isEmpty()) return null;
        long inventoryRevision = PlayerTrackingJson.revision(data, "inventoryRevision", -1L);
        long stateRevision = PlayerTrackingJson.revision(data, "stateRevision", 0L);
        PlayerData resident = previous != null && inventoryRevision >= 0 && previous.inventoryRevision() == inventoryRevision
                && inventoryStreamId != null && inventoryStreamId.equals(previous.inventoryStreamId()) ? previous.data() : null;
        PlayerData inventory = resident != null && previous.sections().contains(PlayerSection.INVENTORY) ? resident : null;
        PlayerData ender = resident != null && previous.sections().contains(PlayerSection.ENDER_CHEST) ? resident : null;
        int selected = data.containsKey("selectedSlot") || inventory == null ? selectedSlot(data.get("selectedSlot")) : inventory.selectedSlot();
        PlayerData playerData = new PlayerData(number(data.get("health"), -1d), integer(data.get("food"), -1), decimal(data.get("saturation"), -1f),
            integer(data.get("experienceLevel"), -1), decimal(data.get("experienceProgress"), -1f), integer(data.get("totalExperience"), -1),
            location(worldLocation == null ? map(data.get("location")) : worldLocation), text(data.get("gameMode")), bool(data.get("flying")), bool(data.get("fallFlying")),
            inventory == null ? items(data.get("inventory"), true) : inventory.inventory(),
            inventory == null ? items(data.get("armor")) : inventory.armor(), inventory == null ? items(data.get("offhand")) : inventory.offhand(),
            ender == null ? new PlayerEnderChest(items(data.get("enderChest"))) : ender.enderChest(),
            effects(data.get("effects")), attributes(data.get("attributes")), Collections.emptyMap(), Collections.emptyList(), observedAt, true, selected, number(data.get("absorption"), 0));
        long revision = Math.max(stateRevision, Math.max(0L, inventoryRevision));
        EnumSet<PlayerSection> sections = EnumSet.of(PlayerSection.OVERVIEW);
        if (inventory != null || data.containsKey("inventory")) sections.add(PlayerSection.INVENTORY);
        if (ender != null || data.containsKey("enderChest")) sections.add(PlayerSection.ENDER_CHEST);
        if (data.containsKey("effects")) sections.add(PlayerSection.EFFECTS);
        return new PlayerDataContribution(playerData, sections, "resync", observedAt, connectionGeneration, revision, inventoryRevision, inventoryStreamId);
    }

    private static PlayerLocation location(Map<String, Object> value) {
        if (value.isEmpty() || !value.containsKey("x") || !value.containsKey("y") || !value.containsKey("z")) return null;
        return new PlayerLocation(number(value.get("x"), 0d), number(value.get("y"), 0d), number(value.get("z"), 0d), decimal(value.get("yaw"), 0f), decimal(value.get("pitch"), 0f), text(value.get("dimension")));
    }

    private static List<PlayerItem> items(Object value) {
        return items(value, false);
    }

    private static List<PlayerItem> items(Object value, boolean inventory) {
        return items(value, inventory, false);
    }

    public static List<PlayerItem> rawItems(Object value) {
        return items(value, false, true);
    }

    private static List<PlayerItem> items(Object value, boolean inventory, boolean keepEmpty) {
        if (!(value instanceof List<?> list)) return List.of();
        List<PlayerItem> items = new ArrayList<>();
        for (Object entry : list) {
            Map<String, Object> item = map(entry);
            String id = text(item.get("id"));
            if (id == null || id.isBlank() || !keepEmpty && "minecraft:air".equalsIgnoreCase(id)) continue;
            items.add(new PlayerItem(id, integer(item.get("count"), 1), integer(item.get("slot"), inventory ? -1 : items.size()), map(item.get("tag")), integer(item.get("maxStackSize"), 64), map(item.get("visual"))));
        }
        return List.copyOf(items);
    }

    private static List<PlayerEffect> effects(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        List<PlayerEffect> effects = new ArrayList<>();
        for (Object entry : list) {
            Map<String, Object> effect = map(entry);
            String id = text(effect.get("id"));
            if (id == null || id.isBlank()) continue;
            effects.add(new PlayerEffect(id, integer(effect.get("amplifier"), 0), integer(effect.get("duration"), 0), bool(effect.get("ambient")), bool(effect.get("showParticles")), !effect.containsKey("showIcon") || bool(effect.get("showIcon"))));
        }
        return List.copyOf(effects);
    }

    private static List<PlayerAttributeValue> attributes(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        List<PlayerAttributeValue> attributes = new ArrayList<>();
        for (Object entry : list) {
            Map<String, Object> attribute = map(entry);
            String id = text(attribute.get("id"));
            if (id == null || id.isBlank()) continue;
            double base = number(attribute.get("base"), 0d);
            attributes.add(new PlayerAttributeValue(id, base, number(attribute.get("value"), number(attribute.get("current"), base))));
        }
        return List.copyOf(attributes);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : Map.of();
    }

    private static String text(Object value) {
        return value == null ? null : FlowJson.text(value);
    }

    private static boolean bool(Object value) {
        return value instanceof Boolean bool ? bool : value != null && Boolean.parseBoolean(FlowJson.text(value));
    }

    private static int selectedSlot(Object value) {
        int slot = integer(value, -1);
        return value instanceof Number number && number.doubleValue() == slot && slot >= 0 && slot <= 8 ? slot : -1;
    }

    private static int integer(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static float decimal(Object value, float fallback) {
        return value instanceof Number number ? number.floatValue() : fallback;
    }

    private static double number(Object value, double fallback) {
        return value instanceof Number number ? number.doubleValue() : fallback;
    }
}
