package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rescreen.game.PlayerSkins;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerEffect;
import restudio.rebase.minecraft.player.PlayerItem;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import redxax.restudio.Remodel.minecraft.MinecraftGameEntities;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerParticles;
import restudio.rescreen.platform.IDrawContext;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class PlayerAppearance implements AutoCloseable {
    private static final String[] ARMOR = {"boots", "leggings", "chestplate", "helmet"};

    private record Equipment(PlayerItem source, PlayerItemPreview.Stamp stamp, MinecraftRenderItem rendered) {}

    private UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final EntityPreviewWidget model = new EntityPreviewWidget();
    private final Map<String, PlayerItem> items = new LinkedHashMap<>();
    private final Map<String, Equipment> equipment = new LinkedHashMap<>();
    private PlayerData data;
    private String name;
    private boolean invisible;
    private boolean presented;
    private boolean dirty = true;
    private boolean projectedEquipment;

    PlayerAppearance(UnifiedPlayer player, PlayerManagerController controller) {
        this.player = player;
        this.controller = controller;
        model.setPreviewPadding(0);
        model.setMaximumSize(320);
        selectSkin();
    }

    void retarget(UnifiedPlayer value) {
        boolean changed = !player.getUuid().equals(value.getUuid());
        player = value;
        if (changed) {
            suspend();
            update(null);
        }
        if (changed || !Objects.equals(name, value.getName())) selectSkin();
    }

    private void selectSkin() {
        name = player.getName();
        model.setSkinName(PlayerSkins.identity(name, player.getUuid()));
        dirty = true;
    }

    void update(PlayerData value) {
        PlayerData previous = data;
        if (previous == value) return;
        data = value;
        if (previous == null || value == null || previous.inventory() != value.inventory()
                || previous.armor() != value.armor() || previous.offhand() != value.offhand()
                || previous.selectedSlot() != value.selectedSlot()) selectEquipment(value);
        if (previous == null || value == null || previous.effects() != value.effects()) updateEffects(value == null ? List.of() : value.effects());
    }

    void setAnimation(MinecraftPlayerAnimation animation) { model.setPlayerAnimation(animation); }

    void setLiveRenderer(EntityPreviewWidget.LiveRenderer renderer) { model.setLiveRenderer(renderer); }

    private String serverId() { return controller == null ? "" : controller.getReSyncServerId(); }

    private void selectEquipment(PlayerData value) {
        Map<String, PlayerItem> next = items(value);
        if (items.equals(next)) return;
        next.replaceAll((slot, item) -> item.equals(items.get(slot)) ? items.get(slot) : item);
        items.clear();
        items.putAll(next);
        equipment.keySet().retainAll(items.keySet());
        dirty = true;
    }

    private static Map<String, PlayerItem> items(PlayerData value) {
        return value == null ? new LinkedHashMap<>() : items(value.armor(), value.mainHand(), value.offhand().isEmpty() ? null : value.offhand().getFirst());
    }

    private static Map<String, PlayerItem> items(List<PlayerItem> armor, PlayerItem main, PlayerItem offhand) {
        Map<String, PlayerItem> next = new LinkedHashMap<>();
        int ordinal = 0;
        for (PlayerItem item : armor) {
            int slot = item.slot();
            int index = slot >= 100 && slot <= 103 ? slot - 100 : slot >= 0 && slot <= 3 ? slot : ordinal;
            if (index < ARMOR.length) next.put(ARMOR[index], item);
            ordinal++;
        }
        if (main != null) next.put("mainHand", main);
        if (offhand != null) next.put("offHand", offhand);
        return next;
    }

    static Map<String, MinecraftRenderItem> projectEquipment(String server, PlayerData data) {
        return projectEquipment(server, items(data));
    }

    static Map<String, MinecraftRenderItem> projectEquipment(String server, List<PlayerItem> armor, PlayerItem main, PlayerItem offhand) {
        return projectEquipment(server, items(armor, main, offhand));
    }

    private static Map<String, MinecraftRenderItem> projectEquipment(String server, Map<String, PlayerItem> items) {
        Map<String, MinecraftRenderItem> result = new LinkedHashMap<>();
        items.forEach((slot, item) -> {
            MinecraftRenderItem rendered = PlayerItemPreview.render(item, PlayerItemPreview.projection(server, item));
            if (rendered != null) result.put(slot, rendered);
        });
        return Map.copyOf(result);
    }

    private void updateEffects(List<PlayerEffect> effects) {
        List<MinecraftPlayerParticles.Effect> particles = new ArrayList<>();
        boolean hidden = false;
        for (PlayerEffect effect : effects) {
            if (effect.duration() == 0) continue;
            hidden |= effect.id() != null && effect.id().endsWith("invisibility");
            particles.add(new MinecraftPlayerParticles.Effect(effect.id(), effect.ambient(), effect.showParticles()));
        }
        model.setPlayerEffects(particles);
        if (hidden != invisible) {
            invisible = hidden;
            dirty = true;
        }
    }

    private void prepareModel() {
        if (!Objects.equals(name, player.getName())) selectSkin();
        if (!dirty && !projectedEquipment) return;
        String server = items.isEmpty() ? "" : serverId();
        projectedEquipment = false;
        for (Map.Entry<String, PlayerItem> entry : items.entrySet()) {
            String slot = entry.getKey();
            PlayerItem source = entry.getValue();
            PlayerItemPreview.Stamp stamp = PlayerItemPreview.stamp(server, source);
            projectedEquipment |= stamp != null;
            Equipment current = equipment.get(slot);
            if (current != null && current.source() == source && Objects.equals(current.stamp(), stamp)) continue;
            MinecraftRenderItem rendered = PlayerItemPreview.render(source, PlayerItemPreview.projection(server, source));
            equipment.put(slot, new Equipment(source, stamp, rendered));
            dirty = true;
        }
        if (!dirty) return;
        Map<String, MinecraftRenderItem> visible = new LinkedHashMap<>();
        equipment.forEach((slot, item) -> {
            if (item.rendered() != null) visible.put(slot, item.rendered());
        });
        Map<String, Object> tag = new LinkedHashMap<>();
        if (!visible.isEmpty()) tag.put("equipment", Map.copyOf(visible));
        if (invisible) tag.put("invisible", true);
        model.setEntity(MinecraftGameEntities.of("minecraft:player", name, null, null, false, false, tag));
        dirty = false;
    }

    void suspend() {
        if (!presented) return;
        presented = false;
        model.setEntity(null);
        model.suspendSkin();
        equipment.clear();
        dirty = true;
    }

    void render(IDrawContext context, float x, float y, float width, float height, float mouseX, float mouseY, float scale) {
        render(context, x, y, width, height, mouseX, mouseY, scale, EntityPreviewWidget.Tracking.MOUSE);
    }

    void render(IDrawContext context, float x, float y, float width, float height, float mouseX, float mouseY, float scale, EntityPreviewWidget.Tracking tracking) {
        prepareModel();
        presented = true;
        model.setPreviewScale(scale);
        context.pushScissorState();
        try {
            context.enableScissor(x, y, x + width, y + height);
            model.renderPreview(context, x, y, width, height, mouseX, mouseY, tracking);
        } finally {
            context.popScissorState();
        }
    }

    @Override public void close() { model.close(); }
}
