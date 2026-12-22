package redxax.oxy.remotely.ui.widgets.management;

import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerAttributeValue;
import restudio.rebase.minecraft.player.PlayerItem;
import redxax.oxy.remotely.flow.ui.ItemIconPreview;
import redxax.oxy.remotely.flow.ui.MinecraftUiPreviewRenderer;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.game.tooltip.MinecraftTextComponents;
import restudio.rescreen.game.tooltip.MinecraftTooltip;
import restudio.rescreen.game.tooltip.MinecraftTooltipLine;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.render.PaintFragment;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.widgets.AnimatedWidget;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;

public final class PlayerHudWidget extends AnimatedWidget implements WidgetCleanup {
    private static final int WIDTH = 182;
    private static final int HEIGHT = 49;
    private static final int OFFHAND = 9;
    private static final int HOTBAR_HEIGHT = 22;
    private static final int FULL_WIDTH = WIDTH + 2 * 29;
    private static final int MAX_HEARTS = 1024;
    private final boolean statusOnly;
    private final PaintFragment hudPaint = new PaintFragment();
    private final PaintFragment crosshairPaint = new PaintFragment();
    private final MinecraftRenderItem[] hudItems = new MinecraftRenderItem[OFFHAND + 1];
    private MinecraftGameAssets hudAssets;
    private long hudAssetRevision = Long.MIN_VALUE;
    private boolean hudSprites;
    private long hudRevision;
    private final String serverId;
    private final Supplier<MinecraftGameAssets> assetSource;
    private final Map<String, Sprite> sprites = new LinkedHashMap<>();
    private final PlayerItem[] items = new PlayerItem[OFFHAND + 1];
    private final MinecraftRenderItem[] renderedItems = new MinecraftRenderItem[OFFHAND + 1];
    private final PlayerItemPreview.Stamp[] itemStamps = new PlayerItemPreview.Stamp[OFFHAND + 1];
    private final String[] counts = new String[OFFHAND + 1];
    private final MinecraftTooltip[] tooltips = new MinecraftTooltip[OFFHAND + 1];
    private boolean expanded;
    private boolean offhandRight;
    private boolean creative;
    private boolean spectator;
    private String heart = "heart_";
    private boolean hungry;
    private boolean tooltipsEnabled;
    private int hoveredSlot = -1;
    private PlayerData hoveredData;
    private MinecraftRenderItem hoveredItem;
    private MinecraftTooltip hoveredTooltip;
    private int hoveredX;
    private int hoveredY;
    private PlayerData data;
    private int armor = -1;
    private int health;
    private int absorption;
    private int healthHearts = 10;
    private int totalHearts = 10;
    private int heartRows = 1;
    private int rowSpacing = 10;
    private MinecraftGameAssets assets;
    private long assetRevision = Long.MIN_VALUE;
    private boolean assetSprites;
    private String level = "";
    private int levelWidth;
    private long fontRevision = Long.MIN_VALUE;

    private record Sprite(MinecraftAssetReference reference, int u, int v, int regionWidth, int regionHeight,
                          int textureWidth, int textureHeight, int width, int height) {
    }

    public PlayerHudWidget(String serverId, Supplier<MinecraftGameAssets> assets) {
        this(serverId, assets, false);
    }

    PlayerHudWidget(String serverId, Supplier<MinecraftGameAssets> assets, boolean statusOnly) {
        super(0, 0, WIDTH, statusOnly ? HEIGHT - HOTBAR_HEIGHT : HEIGHT, "");
        this.statusOnly = statusOnly;
        this.serverId = serverId;
        assetSource = Objects.requireNonNull(assets);
        animateElevation = false;
        entranceAnimationEnabled = false;
        enableHoverColors = false;
        transparent = true;
        active = false;
    }

    public int preferredWidth() {
        return WIDTH;
    }

    public int preferredHeight() {
        return HEIGHT + (heartRows - 1) * rowSpacing - (statusOnly ? HOTBAR_HEIGHT : 0);
    }

    @Override protected boolean livePaint() { return false; }
    @Override protected boolean scalesContentWithRenderGeometry() { return expanded || super.scalesContentWithRenderGeometry(); }

    void setExpanded(boolean value) {
        if (expanded == value) return;
        expanded = value;
        clearHovered();
        if (!value) {
            clearRenderAdjustment();
            setHeight(preferredHeight());
        }
        publishHud(true);
    }

    int placeExpanded(int x, int y, int width, int height, boolean leftHanded, boolean touch) {
        if (offhandRight != leftHanded) {
            offhandRight = leftHanded;
            publishHud(true);
        }
        float raster = ScreenManager.getInstance().getGuiScale();
        int limit = Math.max(1, (int) Math.min(width * raster / 320, height * raster / 240));
        float target = Math.min(limit, Math.max(2, Math.round(raster))) / raster;
        float scale = Math.min(Math.min(width / (float) FULL_WIDTH, height / (float) HEIGHT), touch ? Math.max(1, target) : target);
        int rows = creative ? 24 : preferredHeight();
        float left = x + (width - FULL_WIDTH * scale) * .5f;
        float top = y + height - rows * scale;
        setWidth(FULL_WIDTH);
        setHeight(rows);
        setPosition(Math.round(left), Math.round(top));
        setRenderAdjustment(left - getX(), top - getY(), FULL_WIDTH * (scale - 1), rows * (scale - 1));
        return spectator ? y + height : (int) top;
    }

    float expandedScale() { return renderWidth() / FULL_WIDTH; }

    void crosshair(IDrawContext context, int x, int y, int width, int height) {
        if (spectator) return;
        float scale = expandedScale();
        float cx = x + width * .5f, cy = y + height * .5f;
        context.getMatrices().push();
        try {
            context.getMatrices().translate(cx - 7.5f * scale, cy - 7.5f * scale, 0);
            context.getMatrices().scale(scale, scale, 1);
            if (sprites.containsKey("crosshair")) {
                crosshairPaint.prepare(context, assetRevision, 0, 0, 15, 15, paint -> draw(paint, "crosshair", 0, 0));
                context.drawFragment(crosshairPaint, 0, 0);
            } else {
                context.drawInvertedRect(0, 7, 15, 8);
                context.drawInvertedRect(7, 0, 8, 7);
                context.drawInvertedRect(7, 8, 8, 15);
            }
        } finally { context.getMatrices().pop(); }
    }

    public void setTooltipsEnabled(boolean enabled) {
        tooltipsEnabled = enabled;
        if (!enabled) clearHovered();
    }

    public void update(PlayerData value) {
        if (data == value) return;
        PlayerData previous = data;
        clearHovered();
        data = value;
        if (!statusOnly && (previous == null || value == null || previous.inventory() != value.inventory() || previous.offhand() != value.offhand())) updateItems();
        boolean modeChanged = previous == null || value == null || !Objects.equals(previous.gameMode(), value.gameMode());
        if (modeChanged) {
            creative = value != null && "creative".equalsIgnoreCase(value.gameMode());
            spectator = value != null && "spectator".equalsIgnoreCase(value.gameMode());
        }
        boolean effectsChanged = previous == null || value == null || previous.effects() != value.effects();
        if (effectsChanged) {
            String nextHeart = "heart_";
            boolean nextHungry = false;
            if (value != null) for (var effect : value.effects()) {
                if (effect.id() == null) continue;
                switch (effect.id()) {
                    case "minecraft:poison", "poison" -> nextHeart = "poison_";
                    case "minecraft:wither", "wither" -> { if (!nextHeart.equals("poison_")) nextHeart = "wither_"; }
                    case "minecraft:hunger", "hunger" -> nextHungry = true;
                }
            }
            effectsChanged = !nextHeart.equals(heart) || nextHungry != hungry;
            heart = nextHeart;
            hungry = nextHungry;
        }
        int nextArmor = value != null && previous != null && value.attributes() == previous.attributes() ? armor : armorValue(value);
        if (previous != null && value != null && nextArmor == armor && previous.health() == value.health() && previous.absorption() == value.absorption()
                && (previous.attributes() == value.attributes() || previous.maximumHealth() == value.maximumHealth())
                && previous.food() == value.food() && previous.experienceLevel() == value.experienceLevel()
                && previous.experienceProgress() == value.experienceProgress() && previous.selectedSlot() == value.selectedSlot()) {
            publishHud(modeChanged || effectsChanged);
            return;
        }
        armor = nextArmor;
        health = value == null || !Double.isFinite(value.health()) ? 0 : (int) Math.ceil(Math.clamp(value.health(), 0, MAX_HEARTS * 2));
        absorption = value == null ? 0 : (int) Math.ceil(Math.min(value.absorption(), MAX_HEARTS * 2));
        healthHearts = value == null ? 10 : Math.max(1, (int) Math.ceil(Math.min(Math.max(value.maximumHealth(), health), MAX_HEARTS * 2) / 2));
        totalHearts = Math.min(MAX_HEARTS, healthHearts + (absorption + 1) / 2);
        heartRows = (totalHearts + 9) / 10;
        rowSpacing = Math.max(3, 12 - heartRows);
        setHeight(expanded && creative ? 24 : preferredHeight());
        if (previous == null || value == null || previous.experienceLevel() != value.experienceLevel()) {
            level = data != null && data.experienceLevel() > 0 ? String.valueOf(data.experienceLevel()) : "";
            fontRevision = Long.MIN_VALUE;
        }
        publishHud(true);
    }

    private void updateItems() {
        PlayerItem[] nextItems = new PlayerItem[OFFHAND + 1];
        if (data != null && data.inventory() != null) {
            for (PlayerItem item : data.inventory()) {
                if (item != null && item.slot() >= 0 && item.slot() < OFFHAND) nextItems[item.slot()] = item;
            }
            if (!data.offhand().isEmpty()) nextItems[OFFHAND] = data.offhand().getFirst();
        }
        for (int slot = 0; slot < items.length; slot++) {
            PlayerItem item = nextItems[slot];
            PlayerItemPreview.Stamp stamp = PlayerItemPreview.stamp(serverId, item);
            if (Objects.equals(items[slot], item) && Objects.equals(itemStamps[slot], stamp)) continue;
            items[slot] = item;
            refreshItem(slot, item, stamp);
            counts[slot] = item != null && item.count() > 1 ? String.valueOf(item.count()) : "";
        }
    }

    @Override
    public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        clearHovered();
        super.render(context, mouseX, mouseY, delta);
    }

    @Override
    protected void preparePaintData() {
        super.preparePaintData();
        refreshAssets();
        if (!statusOnly) refreshItems();
        publishHud(false);
    }

    @Override
    protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        clearHovered();
        if (data == null || expanded && spectator) return;
        int x = getX() + (getWidth() - WIDTH) / 2;
        int bottom = getY() + getHeight();
        hudPaint.prepare(context, hudRevision, getX(), getY(), getWidth(), getHeight(), paint -> drawHud(paint, x, bottom));
        context.drawFragment(hudPaint, getX(), getY());
        recordHovered(context, mouseX, mouseY);
    }

    private void publishHud(boolean barsChanged) {
        boolean changed = barsChanged || hudAssets != assets || hudAssetRevision != assetRevision || hudSprites != assetSprites;
        if (!changed) {
            for (int slot = 0; slot < renderedItems.length; slot++) {
                if (hudItems[slot] != renderedItems[slot]) { changed = true; break; }
            }
        }
        if (!changed) return;
        hudAssets = assets;
        hudAssetRevision = assetRevision;
        hudSprites = assetSprites;
        System.arraycopy(renderedItems, 0, hudItems, 0, renderedItems.length);
        hudRevision++;
        invalidatePaint();
    }

    private void drawHud(IDrawContext paint, int x, int bottom) {
        if (!expanded || !creative) drawStatus(paint, x, bottom);
        if (statusOnly) return;
        draw(paint, "hotbar", x, bottom - 22);
        if (data.selectedSlot() >= 0 && data.selectedSlot() < OFFHAND) draw(paint, "selection", x - 1 + data.selectedSlot() * 20, bottom - 23);
        for (int slot = 0; slot < (expanded ? renderedItems.length : OFFHAND); slot++) {
            MinecraftRenderItem item = renderedItems[slot];
            if (item == null || item.isEmpty()) continue;
            int itemX = x + 3 + slot * 20;
            if (slot == OFFHAND) {
                draw(paint, offhandRight ? "offhand_right" : "offhand_left", offhandRight ? x + WIDTH : x - 29, bottom - 23);
                itemX = offhandRight ? x + WIDTH + 10 : x - 26;
            }
            paint.drawItem(item, itemX, bottom - 19, 0);
            if (!counts[slot].isEmpty()) {
                int countWidth = TextRenderer.getWidth(counts[slot]);
                paint.drawText(counts[slot], itemX + 17 - countWidth, bottom - 10, 0xFFFFFFFF, true);
            }
        }
    }

    private void drawStatus(IDrawContext paint, int x, int bottom) {
        int armorY = bottom - preferredHeight();
        if (statusOnly) bottom += HOTBAR_HEIGHT;
        int heartY = bottom - 39;
        if (armor > 0) {
            for (int index = 0; index < 10; index++) {
                String sprite = armor > index * 2 + 1 ? "armor_full" : armor == index * 2 + 1 ? "armor_half" : "armor_empty";
                draw(paint, sprite, x + index * 8, armorY);
            }
        }
        if (Double.isFinite(data.health()) && data.health() >= 0) {
            for (int index = totalHearts - 1; index >= 0; index--) {
                int heartX = x + index % 10 * 8;
                int rowY = heartY - index / 10 * rowSpacing;
                draw(paint, "heart_empty", heartX, rowY);
                int amount = index < healthHearts ? health - index * 2 : absorption - (index - healthHearts) * 2;
                if (amount > 0) {
                    String type = index < healthHearts || "wither_".equals(heart) ? heart : "absorption_";
                    draw(paint, type + (amount > 1 ? "full" : "half"), heartX, rowY);
                }
            }
        }
        if (data.food() >= 0) {
            int food = Math.clamp(data.food(), 0, 20);
            for (int index = 0; index < 10; index++) {
                int foodX = x + WIDTH - 9 - index * 8;
                draw(paint, hungry ? "hunger_empty" : "food_empty", foodX, heartY);
                if (food > index * 2 + 1) draw(paint, hungry ? "hunger_full" : "food_full", foodX, heartY);
                else if (food == index * 2 + 1) draw(paint, hungry ? "hunger_half" : "food_half", foodX, heartY);
            }
        }
        if (Float.isFinite(data.experienceProgress()) && data.experienceProgress() >= 0) {
            draw(paint, "experience_empty", x, bottom - 29);
            int progress = (int) Math.min(WIDTH, Math.floor(183f * Math.clamp(data.experienceProgress(), 0f, 1f)));
            Sprite bar = sprites.get("experience_full");
            if (progress > 0 && bar != null) {
                int source = Math.max(1, Math.round((float) bar.regionWidth() * progress / WIDTH));
                MinecraftUiPreviewRenderer.drawAssetRegion(paint, assets, bar.reference(), x, bottom - 29, progress, bar.height(),
                        bar.u(), bar.v(), source, bar.regionHeight(), bar.textureWidth(), bar.textureHeight());
            }
        }
        drawLevel(paint, bottom - 35);
    }

    private void clearHovered() {
        hoveredSlot = -1;
        hoveredData = null;
        hoveredItem = null;
        hoveredTooltip = null;
    }

    int slotAt(double px, double py) {
        if (data == null || !isVisible() || expanded && spectator || renderWidth() <= 0 || renderHeight() <= 0) return -1;
        double x = (px - renderX()) * getWidth() / renderWidth() - (getWidth() - WIDTH) / 2;
        double y = (py - renderY()) * getHeight() / renderHeight() - getHeight();
        if (y < -21 || y >= -1) return -1;
        int offhandX = offhandRight ? WIDTH + 8 : -28;
        if (expanded && x >= offhandX && x < offhandX + 20) return OFFHAND;
        return x >= 1 && x < 181 ? (int) ((x - 1) / 20) : -1;
    }

    MinecraftGameAssets gameAssets() { return assets; }

    private void recordHovered(IDrawContext context, int mouseX, int mouseY) {
        if (!tooltipsEnabled || !context.scissorsContains(mouseX, mouseY)) return;
        int slot = slotAt(mouseX, mouseY);
        if (slot < 0) return;
        MinecraftRenderItem item = renderedItems[slot];
        if (item == null || item.isEmpty()) return;
        hoveredSlot = slot;
        hoveredData = data;
        hoveredItem = item;
        hoveredTooltip = tooltips[slot];
        hoveredX = mouseX;
        hoveredY = mouseY;
    }

    @Override
    public void renderHintOverlay(IDrawContext context) {
        boolean valid = tooltipsEnabled && isVisible() && hoveredSlot >= 0 && data == hoveredData
            && renderedItems[hoveredSlot] == hoveredItem && tooltips[hoveredSlot] == hoveredTooltip;
        MinecraftRenderItem item = hoveredItem;
        MinecraftTooltip tooltip = hoveredTooltip;
        int mouseX = hoveredX;
        int mouseY = hoveredY;
        clearHovered();
        if (!valid) return;
        int screenWidth = getWidth();
        int screenHeight = getHeight();
        Screen screen = ScreenManager.getInstance().getCurrentScreen();
        if (screen != null) {
            screenWidth = screen.getWidth();
            screenHeight = screen.getHeight();
        }
        context.pushScissorState();
        try {
            context.clearScissor();
            context.drawMinecraftItemTooltip(item, tooltip, mouseX, mouseY, screenWidth, screenHeight);
        } finally {
            context.popScissorState();
        }
    }

    private MinecraftTooltip fallback(MinecraftRenderItem item, ItemIconPreview.Projection projection) {
        if (item == null || item.isEmpty()) return null;
        String title = item.name();
        if (title == null || title.isBlank()) title = projection != null ? projection.label() : fallbackName(item.id());
        List<MinecraftTooltipLine> lines = new ArrayList<>();
        lines.add(new MinecraftTooltipLine(MinecraftTextComponents.fromValue(title)));
        lines.addAll(MinecraftTextComponents.fromPlainLore(item.lore()));
        return new MinecraftTooltip(lines);
    }

    private String fallbackName(String id) {
        String value = id == null ? "" : id.replace("minecraft:", "").replace('_', ' ');
        StringBuilder name = new StringBuilder();
        for (String word : value.split(" ")) {
            if (word.isEmpty()) continue;
            if (!name.isEmpty()) name.append(' ');
            name.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return name.isEmpty() ? "Item" : name.toString();
    }

    private int armorValue(PlayerData value) {
        if (value == null || value.attributes() == null) return -1;
        for (PlayerAttributeValue attribute : value.attributes()) {
            if (attribute == null || attribute.id() == null || !Double.isFinite(attribute.current())) continue;
            String id = attribute.id().toLowerCase(Locale.ROOT);
            if (id.startsWith("minecraft:")) id = id.substring("minecraft:".length());
            if ("armor".equals(id) || "generic.armor".equals(id)) return (int) Math.floor(Math.clamp(attribute.current(), 0d, 20d));
        }
        return -1;
    }

    private void drawLevel(IDrawContext context, int y) {
        if (level.isEmpty()) return;
        long revision = TextRenderer.metricsRevision();
        if (fontRevision != revision) {
            fontRevision = revision;
            levelWidth = TextRenderer.getWidth(level);
        }
        int x = getX() + (getWidth() - levelWidth) / 2;
        context.drawText(level, x + 1, y, 0xFF000000, false);
        context.drawText(level, x - 1, y, 0xFF000000, false);
        context.drawText(level, x, y + 1, 0xFF000000, false);
        context.drawText(level, x, y - 1, 0xFF000000, false);
        context.drawText(level, x, y, 0xFF80FF20, false);
    }

    private void refreshItems() {
        for (int slot = 0; slot < items.length; slot++) {
            if (itemStamps[slot] == null) continue;
            PlayerItem item = items[slot];
            PlayerItemPreview.Stamp stamp = PlayerItemPreview.stamp(serverId, item);
            if (!Objects.equals(itemStamps[slot], stamp)) refreshItem(slot, item, stamp);
        }
    }

    private void refreshItem(int slot, PlayerItem item, PlayerItemPreview.Stamp stamp) {
        ItemIconPreview.Projection projection = PlayerItemPreview.projection(serverId, item);
        itemStamps[slot] = stamp;
        renderedItems[slot] = PlayerItemPreview.render(item, projection);
        tooltips[slot] = fallback(renderedItems[slot], projection);
    }

    private void refreshAssets() {
        MinecraftGameAssets next = assetSource.get();
        if (next == null) next = MinecraftGameAssets.EMPTY;
        boolean available = next.supportsSprites();
        long revision = next.revision();
        if (assets == next && assetRevision == revision && assetSprites == available) return;
        assets = next;
        assetRevision = revision;
        assetSprites = available;
        sprites.clear();
        crosshairPaint.clear();
        sprite("crosshair", "hud/crosshair", 15, 15, "icons.png", 0, 0);
        sprite("hotbar", "hud/hotbar", 182, 22, "widgets.png", 0, 0);
        sprite("selection", "hud/hotbar_selection", 24, 23, "widgets.png", 0, 22);
        sprite("offhand_left", "hud/hotbar_offhand_left", 29, 24, "widgets.png", 24, 22);
        sprite("offhand_right", "hud/hotbar_offhand_right", 29, 24, "widgets.png", 53, 22);
        sprite("armor_empty", "hud/armor_empty", 9, 9, "icons.png", 16, 9);
        sprite("armor_half", "hud/armor_half", 9, 9, "icons.png", 25, 9);
        sprite("armor_full", "hud/armor_full", 9, 9, "icons.png", 34, 9);
        sprite("heart_empty", "hud/heart/container", 9, 9, "icons.png", 16, 0);
        sprite("heart_full", "hud/heart/full", 9, 9, "icons.png", 52, 0);
        sprite("heart_half", "hud/heart/half", 9, 9, "icons.png", 61, 0);
        sprite("poison_full", "hud/heart/poisoned_full", 9, 9, "icons.png", 88, 0);
        sprite("poison_half", "hud/heart/poisoned_half", 9, 9, "icons.png", 97, 0);
        sprite("wither_full", "hud/heart/withered_full", 9, 9, "icons.png", 124, 0);
        sprite("wither_half", "hud/heart/withered_half", 9, 9, "icons.png", 133, 0);
        sprite("absorption_full", "hud/heart/absorbing_full", 9, 9, "icons.png", 160, 0);
        sprite("absorption_half", "hud/heart/absorbing_half", 9, 9, "icons.png", 169, 0);
        sprite("food_empty", "hud/food_empty", 9, 9, "icons.png", 16, 27);
        sprite("food_full", "hud/food_full", 9, 9, "icons.png", 52, 27);
        sprite("food_half", "hud/food_half", 9, 9, "icons.png", 61, 27);
        sprite("hunger_empty", "hud/food_empty_hunger", 9, 9, "icons.png", 133, 27);
        sprite("hunger_full", "hud/food_full_hunger", 9, 9, "icons.png", 88, 27);
        sprite("hunger_half", "hud/food_half_hunger", 9, 9, "icons.png", 97, 27);
        sprite("experience_empty", "hud/experience_bar_background", 182, 5, "icons.png", 0, 64);
        sprite("experience_full", "hud/experience_bar_progress", 182, 5, "icons.png", 0, 69);
    }

    private void sprite(String key, String path, int width, int height, String legacy, int u, int v) {
        MinecraftAssetReference reference = assets.asset("minecraft", "textures/gui/sprites/" + path + ".png");
        if (assets.exists(reference) || assets.pending(reference)) {
            MinecraftGameAssets.ImageDimensions dimensions = assets.getImageDimensions(reference);
            int sourceWidth = dimensions != null && dimensions.width() > 0 ? dimensions.width() : width;
            int sourceHeight = dimensions != null && dimensions.height() > 0 ? dimensions.height() : height;
            sprites.put(key, new Sprite(reference, 0, 0, sourceWidth, sourceHeight, sourceWidth, sourceHeight, width, height));
            return;
        }
        reference = assets.asset("minecraft", "textures/gui/" + legacy);
        if (!assets.exists(reference) && !assets.pending(reference)) return;
        MinecraftGameAssets.ImageDimensions dimensions = assets.getImageDimensions(reference);
        int textureWidth = dimensions != null && dimensions.width() > 0 ? dimensions.width() : 256;
        int textureHeight = dimensions != null && dimensions.height() > 0 ? dimensions.height() : 256;
        int sourceHeight = "selection".equals(key) ? 22 : height;
        sprites.put(key, new Sprite(reference, u * textureWidth / 256, v * textureHeight / 256, width * textureWidth / 256,
            sourceHeight * textureHeight / 256, textureWidth, textureHeight, width, sourceHeight));
    }

    private void draw(IDrawContext context, String key, int x, int y) {
        Sprite sprite = sprites.get(key);
        if (sprite == null) return;
        MinecraftUiPreviewRenderer.drawAssetRegion(context, assets, sprite.reference(), x, y, sprite.width(), sprite.height(),
            sprite.u(), sprite.v(), sprite.regionWidth(), sprite.regionHeight(), sprite.textureWidth(), sprite.textureHeight());
    }

    @Override
    public void cleanup() {
        clearHovered();
        hudPaint.clear();
        crosshairPaint.clear();
        hudAssets = null;
        hudAssetRevision = Long.MIN_VALUE;
        hudSprites = false;
        Arrays.fill(hudItems, null);
    }

}
