package redxax.oxy.remotely.ui.widgets.management;

import restudio.rebase.minecraft.player.PlayerItem;
import redxax.oxy.remotely.flow.ui.ItemIconPreview;
import redxax.restudio.Remodel.minecraft.MinecraftGameItems;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;

import java.util.LinkedHashMap;
import java.util.Map;

final class PlayerItemPreview {
    record Stamp(String serverId, ItemIconPreview.Stamp projection) {}

    private PlayerItemPreview() {
    }

    static Stamp stamp(String serverId, PlayerItem item) {
        return hasProjection(item) ? new Stamp(serverId, ItemIconPreview.stamp(serverId, item.id())) : null;
    }

    static ItemIconPreview.Projection projection(String serverId, PlayerItem item) {
        return hasProjection(item) ? ItemIconPreview.project(serverId, item.id()) : null;
    }

    private static boolean hasProjection(PlayerItem item) {
        return item != null && item.id() != null && item.count() > 0
                && (item.id().startsWith("provider:") || item.id().startsWith("content:"));
    }

    static MinecraftRenderItem render(PlayerItem item, ItemIconPreview.Projection projection) {
        if (item == null || item.id() == null || item.count() <= 0) return null;
        Map<String, Object> visualTag = visualTag(item);
        if (projection == null) return MinecraftGameItems.fromTag(item.id(), item.count(), visualTag);
        MinecraftRenderItem base = projection.toRenderItem();
        Map<String, Object> tag = new LinkedHashMap<>(base.tag());
        if (item.tag() != null) {
            tag.putAll(visualTag);
            Object baseComponents = base.tag().get("components");
            Object itemComponents = visualTag.get("components");
            if (baseComponents instanceof Map<?, ?> initial && itemComponents instanceof Map<?, ?> overrides) {
                Map<String, Object> components = new LinkedHashMap<>();
                initial.forEach((key, value) -> {
                    if (key != null && value != null) components.put(String.valueOf(key), value);
                });
                overrides.forEach((key, value) -> {
                    if (key != null && value != null) components.put(String.valueOf(key), value);
                });
                tag.put("components", Map.copyOf(components));
            }
        }
        MinecraftRenderItem tagged = MinecraftGameItems.fromTag(base.id(), item.count(), tag);
        if (tagged == null) return null;
        Map<String, Double> predicates = new LinkedHashMap<>(base.predicates());
        predicates.putAll(tagged.predicates());
        return new MinecraftRenderItem(tagged.id(), tagged.count(), tagged.name() != null ? tagged.name() : base.name(),
            tagged.lore().isEmpty() ? base.lore() : tagged.lore(), tagged.modelData() != null ? tagged.modelData() : base.modelData(), tagged.tag(), predicates);
    }

    private static Map<String, Object> visualTag(PlayerItem item) {
        if (item.visual().isEmpty()) return item.tag();
        Map<String, Object> tag = new LinkedHashMap<>(item.tag());
        Map<String, Object> components = new LinkedHashMap<>();
        if (tag.get("components") instanceof Map<?, ?> values) values.forEach((key, value) -> {
            if (key instanceof String text && value != null) components.put(text, value);
        });
        if (item.visual().get("components") instanceof Map<?, ?> values) values.forEach((key, value) -> {
            if (key instanceof String text && value != null) components.put(text, value);
        });
        if (!components.isEmpty()) tag.put("components", Map.copyOf(components));
        if (item.visual().get("customModelData") instanceof Number value) tag.put("CustomModelData", value);
        return MinecraftGameItems.copyTag(tag);
    }
}
