package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.model.PlayerAvatarUrl;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerItem;
import redxax.oxy.remotely.flow.ui.ItemIconPreview;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import redxax.restudio.Remodel.minecraft.MinecraftGameEntities;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerParticles;
import restudio.rescreen.platform.IDrawContext;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.List;

final class PlayerAppearance implements AutoCloseable {
    private UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final EntityPreviewWidget model = new EntityPreviewWidget();
    private final Map<String, PlayerItem> items = new LinkedHashMap<>();
    private final Map<String, ItemIconPreview.Projection> projections = new LinkedHashMap<>();
    private PlayerData data;
    private String name;
    private boolean dirty = true;

    PlayerAppearance(UnifiedPlayer player, PlayerManagerController controller) {
        this.player = player;
        this.controller = controller;
        model.setPreviewPadding(0);
        model.setMaximumSize(320);
        model.setSkinName(PlayerAvatarUrl.identity(player.getName(), player.getUuid()));
    }

    void retarget(UnifiedPlayer value) {
        if (player == value) return;
        boolean changed = !player.getUuid().equals(value.getUuid());
        player = value;
        if (changed) {
            data = null;
            name = null;
            dirty = true;
            model.setSkinName(PlayerAvatarUrl.identity(value.getName(), value.getUuid()));
            items.clear();
            projections.clear();
        }
    }

    void update(PlayerData value) {
        if (data == value && Objects.equals(name, player.getName())) return;
        data = value;
        dirty = true;
    }

    void setAnimation(MinecraftPlayerAnimation animation) { model.setPlayerAnimation(animation); }

    private String serverId() { return controller == null ? "" : controller.getReSyncServerId(); }

    private boolean changed() {
        if (dirty || !Objects.equals(name, player.getName())) return true;
        for (Map.Entry<String, PlayerItem> entry : items.entrySet()) {
            if (projections.get(entry.getKey()) != PlayerItemPreview.projection(serverId(), entry.getValue())) return true;
        }
        return false;
    }

    private void rebuild() {
        dirty = false;
        name = player.getName();
        model.setSkinName(PlayerAvatarUrl.identity(name, player.getUuid()));
        items.clear();
        projections.clear();
        if (data != null) {
            if (data.armor() != null) {
                String[] slots = {"boots", "leggings", "chestplate", "helmet"};
                int next = 0;
                for (PlayerItem item : data.armor()) {
                    if (item == null) continue;
                    int slot = item.slot();
                    int index = slot >= 100 && slot <= 103 ? slot - 100 : slot >= 0 && slot <= 3 ? slot : next;
                    if (index >= 0 && index < slots.length) items.put(slots[index], item);
                    next++;
                }
            }
            PlayerItem mainHand = data.mainHand();
            if (mainHand != null) items.put("mainHand", mainHand);
            if (data.offhand() != null && !data.offhand().isEmpty()) items.put("offHand", data.offhand().getFirst());
        }
        Map<String, Object> equipment = new LinkedHashMap<>();
        model.setPlayerEffects(data == null || data.effects() == null ? List.of() : data.effects().stream()
                .filter(effect -> effect.duration() != 0)
                .map(effect -> new MinecraftPlayerParticles.Effect(effect.id(), effect.ambient(), effect.showParticles())).toList());
        for (Map.Entry<String, PlayerItem> entry : items.entrySet()) {
            ItemIconPreview.Projection projection = PlayerItemPreview.projection(serverId(), entry.getValue());
            projections.put(entry.getKey(), projection);
            MinecraftRenderItem item = PlayerItemPreview.render(entry.getValue(), projection);
            if (item != null) equipment.put(entry.getKey(), item);
        }
        Map<String, Object> tag = new LinkedHashMap<>();
        if (!equipment.isEmpty()) tag.put("equipment", Map.copyOf(equipment));
        if (data != null && data.effects() != null && data.effects().stream().anyMatch(effect -> effect.duration() != 0 && effect.id() != null && effect.id().endsWith("invisibility"))) tag.put("invisible", true);
        model.setEntity(MinecraftGameEntities.of("minecraft:player", name, null, null, false, false, tag.isEmpty() ? Map.of() : Map.copyOf(tag)));
    }

    void render(IDrawContext context, float x, float y, float width, float height, float mouseX, float mouseY, float scale) {
        render(context, x, y, width, height, mouseX, mouseY, scale, EntityPreviewWidget.Tracking.MOUSE);
    }

    void render(IDrawContext context, float x, float y, float width, float height, float mouseX, float mouseY, float scale, EntityPreviewWidget.Tracking tracking) {
        if (changed()) rebuild();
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
