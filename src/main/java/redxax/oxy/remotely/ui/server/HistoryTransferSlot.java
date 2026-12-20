package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.ui.MinecraftUiPreviewRenderer;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import redxax.restudio.Remodel.minecraft.MinecraftGameItems;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.resync.protocol.TransferSlots;

final class HistoryTransferSlot extends AnimatedWidget {
    private record Slot(int x, int y, String name) {}

    record Material(String id, String texture, int height, Slot[] slots) {
        static Material read(String state) {
            int properties = state.indexOf('[');
            String id = properties < 0 ? state : state.substring(0, properties);
            if (!id.startsWith("minecraft:")) return null;
            String path = id.substring("minecraft:".length());
            return switch (path) {
                case "furnace", "blast_furnace", "smoker" -> new Material(id, path + ".png", 74, new Slot[]{
                    new Slot(56, 17, "Input"), new Slot(56, 53, "Fuel"), new Slot(116, 35, "Output")});
                case "chest", "trapped_chest" -> grid(id, "generic_54.png", 8, 18, 9,
                    state.contains("type=left") || state.contains("type=right") ? 6 : 3);
                case "barrel" -> grid(id, "generic_54.png", 8, 18, 9, 3);
                case "hopper" -> grid(id, "hopper.png", 44, 20, 5, 1);
                case "dropper", "dispenser" -> grid(id, "dispenser.png", 62, 17, 3, 3);
                case "crafter" -> grid(id, "crafter.png", 26, 17, 3, 3);
                case "brewing_stand" -> new Material(id, "brewing_stand.png", 77, new Slot[]{
                    new Slot(56, 51, "Bottle 1"), new Slot(79, 58, "Bottle 2"), new Slot(102, 51, "Bottle 3"),
                    new Slot(79, 17, "Ingredient"), new Slot(17, 17, "Fuel")});
                default -> path.endsWith("shulker_box") ? grid(id, "shulker_box.png", 8, 18, 9, 3) : null;
            };
        }

        private static Material grid(String id, String texture, int x, int y, int columns, int rows) {
            Slot[] slots = new Slot[columns * rows];
            for (int i = 0; i < slots.length; i++) slots[i] = new Slot(x + i % columns * 18, y + i / columns * 18, "Slot " + (i + 1));
            return new Material(id, texture, y + rows * 18, slots);
        }

        String slotName(int slot) {
            return slot >= 0 && slot < slots.length ? slots[slot].name : "Recorded Slot";
        }
    }

    private static final int WIDTH = 176;
    private final MinecraftGameAssets assets = ApplicationHostRegistry.gameAssets();
    private final MinecraftAssetReference texture;
    private final Material type;
    private final int changed;
    private final boolean complete;
    private int hovered = -1;
    private final MinecraftRenderItem[] contents;
    private final MinecraftRenderItem before, after;

    static HistoryTransferSlot create(Material type, int slot, MinecraftRenderItem item, int before, int after, TransferSlots.Container snapshot) {
        if (type == null || item == null || slot < 0 || slot >= type.slots.length || before < 0 || after < 0) return null;
        return new HistoryTransferSlot(type, slot, item, before, after, snapshot);
    }

    private HistoryTransferSlot(Material type, int slot, MinecraftRenderItem item, int before, int after, TransferSlots.Container snapshot) {
        super(0, 0, WIDTH, type.height + 4, "");
        this.type = type;
        this.texture = assets.containerTexture(type.texture);
        changed = slot;
        this.before = stack(item, before);
        this.after = stack(item, after);
        contents = new MinecraftRenderItem[type.slots.length];
        complete = snapshot != null && snapshot.size() == contents.length;
        if (complete) {
            for (var other : snapshot.unchanged()) contents[other.slot()] = MinecraftGameItems.of(other.id(), other.count());
        }
        animateElevation = false;
        enableHoverColors = false;
        entranceAnimationEnabled = false;
    }

    private static MinecraftRenderItem stack(MinecraftRenderItem item, int count) {
        return count == 0 ? null : new MinecraftRenderItem(item.id(), count, item.name(), item.lore(), item.modelData(), item.tag(), item.predicates());
    }

    boolean complete() { return complete; }

    void showAfter(boolean value) {
        contents[changed] = value ? after : before;
        hovered = -1;
        setHint("");
        invalidatePaint();
    }

    private int textureWidth() { return Math.min(WIDTH, Math.max(1, getWidth() - 8)); }

    @Override protected void updateContentPointer(int mouseX, int mouseY) {
        int width = textureWidth();
        float x = (mouseX - getX() - (getWidth() - width) / 2) * (float) WIDTH / width;
        float y = (mouseY - getY() - 2) * (float) WIDTH / width;
        int next = -1;
        for (int i = 0; i < contents.length; i++) {
            Slot slot = type.slots[i];
            if (x >= slot.x && x < slot.x + 16 && y >= slot.y && y < slot.y + 16) {
                next = i;
                break;
            }
        }
        if (next == hovered) return;
        hovered = next;
        if (next < 0) setHint("");
        else {
            var item = contents[next];
            String detail = item != null ? item.count() + " × " + RetraceScreen.blockName(item.id())
                : complete || changed == next ? "Empty" : "Not Recorded";
            setHint(type.slotName(next) + " • " + detail);
        }
    }

    @Override protected boolean livePaint() { return true; }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        int width = textureWidth();
        float scale = (float) width / WIDTH;
        var matrices = context.getMatrices();
        matrices.push();
        try {
            matrices.translate(getX() + (getWidth() - width) / 2, getY() + 2, 0);
            matrices.scale(scale, scale, 1);
            MinecraftUiPreviewRenderer.drawAssetRegion(context, assets, texture, 0, 0, WIDTH, type.height, 0, 0, WIDTH, type.height, 256, 256);
            for (int i = 0; i < contents.length; i++) {
                var item = contents[i];
                if (item == null) continue;
                Slot slot = type.slots[i];
                context.drawItem(item, slot.x, slot.y, 0);
                if (item.count() > 1) {
                    String count = String.valueOf(item.count());
                    context.drawText(count, slot.x + 16 - TextRenderer.tr.getWidth(count), slot.y + 9, 0xffffffff, true);
                }
            }
            Slot slot = type.slots[changed];
            context.fillBorder(slot.x - 1, slot.y - 1, slot.x + 17, slot.y + 17, 1, ThemeManager.getAccent("nice").getAccentColor());
        } finally {
            matrices.pop();
        }
    }
}
