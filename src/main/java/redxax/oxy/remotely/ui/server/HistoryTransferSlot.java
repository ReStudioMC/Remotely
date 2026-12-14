package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.ui.MinecraftUiPreviewRenderer;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;

import java.util.List;

final class HistoryTransferSlot extends AnimatedWidget implements WidgetComposite {
    record Material(String id, String texture, boolean furnace, int rows) {
        static Material read(String state) {
            int properties = state.indexOf('[');
            String id = properties < 0 ? state : state.substring(0, properties);
            if (!id.startsWith("minecraft:")) return null;
            String path = id.substring("minecraft:".length());
            return switch (path) {
                case "furnace", "blast_furnace", "smoker" -> new Material(id, path + ".png", true, 0);
                case "chest", "trapped_chest" -> new Material(id, "generic_54.png", false,
                    state.contains("type=left") || state.contains("type=right") ? 6 : 3);
                case "barrel" -> new Material(id, "generic_54.png", false, 3);
                case "hopper", "dropper", "dispenser", "brewing_stand", "crafter" -> new Material(id, "", false, 0);
                default -> path.endsWith("shulker_box") ? new Material(id, "shulker_box.png", false, 3) : null;
            };
        }

        String slotName(int slot) {
            if (furnace) {
                switch (slot) {
                    case 0: return "Input";
                    case 1: return "Fuel";
                    case 2: return "Output";
                }
            }
            return slot < 0 ? "Recorded Slot" : "Slot " + ((long) slot + 1);
        }
    }

    private static final int WIDTH = 176;
    private final MinecraftGameAssets assets;
    private final MinecraftAssetReference texture;
    private final List<IconButton> contents;
    private final int textureHeight;
    private final int slotX, slotY;

    static HistoryTransferSlot create(Material type, int slot, MinecraftRenderItem item, int count) {
        if (type.texture.isBlank() || slot < 0) return null;
        if (type.furnace) {
            return switch (slot) {
                case 0 -> new HistoryTransferSlot(type.texture, item, count, 56, 17, 74);
                case 1 -> new HistoryTransferSlot(type.texture, item, count, 56, 53, 74);
                case 2 -> new HistoryTransferSlot(type.texture, item, count, 116, 35, 74);
                default -> null;
            };
        }
        if (slot >= type.rows * 9) return null;
        return new HistoryTransferSlot(type.texture, item, count, 8 + slot % 9 * 18, 18 + slot / 9 * 18, 18 + type.rows * 18);
    }

    private HistoryTransferSlot(String texture, MinecraftRenderItem item, int count, int slotX, int slotY, int textureHeight) {
        super(0, 0, WIDTH, textureHeight + 4, "");
        assets = ApplicationHostRegistry.gameAssets();
        this.texture = assets.containerTexture(texture);
        contents = count <= 0 ? List.of() : List.of(HistoryItemIcon.framed(new MinecraftRenderItem(item.id(), count, item.name(),
            item.lore(), item.modelData(), item.tag(), item.predicates())));
        contents.forEach(icon -> icon.setAnimateLayoutPosition(false));
        this.slotX = slotX;
        this.slotY = slotY;
        this.textureHeight = textureHeight;
        animateElevation = false;
        enableHoverColors = false;
        entranceAnimationEnabled = false;
        setHint("Only The Highlighted Slot Was Recorded");
    }

    @Override protected boolean livePaint() {
        return true;
    }

    @Override public List<IconButton> getChildWidgets() {
        return contents;
    }

    @Override protected void prepareChildren(IDrawContext context, int mouseX, int mouseY, float delta) {
        int width = textureWidth();
        int x = getX() + (getWidth() - width) / 2;
        int y = getY() + 2;
        float scale = (float) width / WIDTH;
        for (IconButton icon : contents) {
            icon.setPosition(x + Math.round((slotX + 8) * scale) - HistoryItemIcon.SIZE / 2,
                y + Math.round((slotY + 8) * scale) - HistoryItemIcon.SIZE / 2);
        }
        super.prepareChildren(context, mouseX, mouseY, delta);
    }

    private int textureWidth() {
        return Math.min(WIDTH, Math.max(1, getWidth() - 8));
    }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        int width = textureWidth();
        float scale = (float) width / WIDTH;
        int x = getX() + (getWidth() - width) / 2;
        int y = getY() + 2;
        MinecraftUiPreviewRenderer.drawAssetRegion(context, assets, texture, x, y, width, Math.round(textureHeight * scale),
            0, 0, WIDTH, textureHeight, 256, 256);
        int left = x + Math.round((slotX - 1) * scale), top = y + Math.round((slotY - 1) * scale);
        int right = x + Math.round((slotX + 17) * scale), bottom = y + Math.round((slotY + 17) * scale);
        for (IconButton icon : contents) {
            icon.submitPrepared(context, mouseX, mouseY, 0f);
            left = Math.min(left, icon.getX() - 1);
            top = Math.min(top, icon.getY() - 1);
            right = Math.max(right, icon.getX() + icon.getWidth() + 1);
            bottom = Math.max(bottom, icon.getY() + icon.getHeight() + 1);
        }
        context.fillBorder(left, top, right, bottom, 1, 0xffe6b53e);
    }
}
