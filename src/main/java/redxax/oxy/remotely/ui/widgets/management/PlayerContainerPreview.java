package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.oxy.remotely.flow.ui.ItemIconPreview;
import redxax.oxy.remotely.flow.ui.MinecraftUiPreviewRenderer;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rebase.minecraft.player.PlayerItem;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.game.MinecraftRenderScope;
import restudio.rescreen.game.tooltip.MinecraftTextComponent;
import restudio.rescreen.game.tooltip.MinecraftTextComponents;
import restudio.rescreen.game.tooltip.MinecraftTooltip;
import restudio.rescreen.game.tooltip.MinecraftTooltipLine;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.text.rich.MinecraftText;
import restudio.rescreen.text.rich.RichStyle;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.SimpleJsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PlayerContainerPreview {
    private static final Pattern ARGUMENT = Pattern.compile("%(?:(\\d+)\\$)?s|%%");
    private final Supplier<MinecraftGameAssets> assetSource;
    private final String serverId;
    private final boolean topOnly;
    private final PlayerItemMoves moves = new PlayerItemMoves(false);
    private final Map<PlayerItem, ItemView> items = new IdentityHashMap<>();
    private PlayerContainerSnapshot snapshot;
    private Map<Integer, PlayerItem> slots = Map.of();
    private Layout layout;
    private float left, top, scale;
    private InventoryWidget controlled;
    private PlayerContainerClicks clicks;
    private MinecraftGameAssets assets;
    private long assetRevision = Long.MIN_VALUE;
    private long readinessRevision = Long.MIN_VALUE;
    private long languageGeneration;
    private long languageRevision = Long.MIN_VALUE;
    private boolean languageLoading;
    private boolean languageReady;
    private Map<String, String> translations = Map.of();
    private List<RichText.Glyph> title = List.of();
    private MinecraftTextComponent titleComponent;
    private MinecraftRenderScope titleScope;
    private long titleScopeRevision;
    private boolean titleDirty;
    private boolean titleHasPackTags;
    private List<TitleGlyph> titleLayout = List.of();
    private ITextRenderer titleRenderer;
    private long titleMetrics = Long.MIN_VALUE;
    private float titleWidth;
    private ItemView hovered;

    private record ItemView(PlayerItemPreview.Stamp stamp, MinecraftRenderItem item, MinecraftTooltip tooltip) {}
    private record TitleGlyph(RichText.Glyph glyph, float width) {}
    private record Layout(String menu, String texture, int width, int height, int inventoryX, int inventoryY, int titleX, int titleY,
                          boolean centeredTitle, Map<Integer, PlayerItemMoves.Point> positions) {}

    public PlayerContainerPreview(Supplier<MinecraftGameAssets> assetSource) {
        this(assetSource, "");
    }

    public PlayerContainerPreview(Supplier<MinecraftGameAssets> assetSource, String serverId) {
        this(assetSource, serverId, false);
    }

    public PlayerContainerPreview(Supplier<MinecraftGameAssets> assetSource, String serverId, boolean topOnly) {
        this.assetSource = assetSource;
        this.serverId = serverId == null ? "" : serverId;
        this.topOnly = topOnly;
    }

    public void update(PlayerContainerSnapshot value, boolean animate) {
        if (value == null) { clear(); return; }
        if (snapshot == value) return;
        clearHover();
        boolean titleChanged = snapshot == null || !snapshot.title().equals(value.title()) || !snapshot.component().equals(value.component());
        boolean changed = snapshot == null || (snapshot.id() != 0 && snapshot.id() != value.id()) || !snapshot.key().equals(value.key()) || snapshot.topSize() != value.topSize() || snapshot.slotCount() != value.slotCount()
                || !snapshot.entityType().equals(value.entityType()) || !snapshot.properties().getOrDefault("horseStrength", 0).equals(value.properties().getOrDefault("horseStrength", 0))
                || !snapshot.properties().getOrDefault("horseChested", 0).equals(value.properties().getOrDefault("horseChested", 0));
        snapshot = value;
        if (changed) {
            layout = layout(value);
            moves.clear();
            items.clear();
        }
        Map<Integer, PlayerItem> slots = new LinkedHashMap<>(value.items());
        if (value.cursor() != null) slots.put(-1, value.cursor());
        slots.replaceAll((slot, item) -> item.equals(this.slots.get(slot)) ? this.slots.get(slot) : item);
        this.slots = Map.copyOf(slots);
        if (controlled == null) moves.admit(this.slots, animate && !changed);
        else if (changed || clicks == null) clicks = new PlayerContainerClicks(controlled, layout.menu(), value, this.slots);
        else clicks.update(value.revision(), this.slots);
        if (titleChanged) {
            titleComponent = MinecraftTextComponents.fromJson(value.component());
            titleDirty = true;
            titleHasPackTags = hasPackTags(value.title()) || hasPackTags(value.component());
        }
    }

    void control(InventoryWidget inventory) {
        if (controlled == inventory) return;
        controlled = inventory;
        moves.clear();
        clicks = inventory == null || snapshot == null ? null : new PlayerContainerClicks(inventory, layout.menu(), snapshot, slots);
    }

    void predict(int serial, long menuId, String command, int rawSlot, int button) {
        if (clicks == null || snapshot.id() != menuId || command == null || rawSlot == -1) return;
        clicks.predict(serial, command, rawSlot, button);
        clearHover();
        FrameSchedule.request();
    }

    void acknowledge(int serial, boolean success, long revision) {
        if (clicks != null && clicks.acknowledge(serial, success, revision)) {
            clearHover();
            FrameSchedule.request();
        }
    }

    int rawSlot(double mouseX, double mouseY) {
        if (layout == null || scale <= 0) return -1;
        float x = (float) (mouseX - left) / scale, y = (float) (mouseY - top) / scale;
        if (x < 0 || y < 0 || x >= layout.width() || y >= layout.height()) return -999;
        PlayerItemMoves.Point point = slotAt(x, y);
        if (point != null) {
            for (int i = 0; i < snapshot.slotCount(); i++) if (point == layout.positions().get(i)) return i;
        }
        return -1;
    }

    public void clear() {
        scale = 0;
        clearHover();
        snapshot = null;
        clicks = null;
        layout = null;
        slots = Map.of();
        title = List.of();
        titleComponent = null;
        titleScope = null;
        titleLayout = List.of();
        moves.clear();
        items.clear();
    }

    public int contentWidth() { return layout == null ? 176 : layout.width(); }
    public int contentHeight() {
        if (layout == null) return 166;
        if (!topOnly) return layout.height();
        return layout.inventoryY() - (layout.menu().startsWith("generic_9x") ? 12 : 6);
    }
    public int preferredHeight(int width) { return Math.max(1, Math.round(contentHeight() * Math.min(1f, Math.max(1, width) / (float) contentWidth()))); }

    public void draw(IDrawContext context, int x, int y, int width, int height) {
        draw(context, (float) x, y, width, height);
    }

    public void draw(IDrawContext context, float x, float y, int width, int height) {
        draw(context, x, y, width, height, Float.NaN, Float.NaN);
    }

    public void draw(IDrawContext context, float x, float y, int width, int height, float mouseX, float mouseY) {
        draw(context, x, y, width, height, mouseX, mouseY, 1f);
    }

    void draw(IDrawContext context, float x, float y, int width, int height, float mouseX, float mouseY, float guiScale) {
        clearHover();
        if (snapshot == null || layout == null || context == null || width <= 0 || height <= 0) return;
        syncAssets();
        int contentHeight = contentHeight();
        scale = Math.min(guiScale, Math.min(width / (float) layout.width(), height / (float) contentHeight));
        left = x + (width - layout.width() * scale) / 2f;
        top = y + (height - contentHeight * scale) / 2f;
        float localX = (mouseX - left) / scale;
        float localY = (mouseY - top) / scale;
        context.pushScissorState();
        context.getMatrices().push();
        try {
            context.enableScissor(x, y, x + width, y + height);
            context.getMatrices().translate(left, top, 0);
            context.getMatrices().scale(scale, scale, 1f);
            background(context);
            if (controlled != null && layout.menu().equals("player")) controlled.renderPlayer(context, 26, 8, 50, 70, localX, localY, 1.8f);
            properties(context);
            labels(context);
            PlayerItemMoves.Point target = slotAt(localX, localY);
            boolean highlight = target != null && target != layout.positions().get(-1);
            if (highlight) highlight(context, target, "container/slot_highlight_back");
            Map<Integer, PlayerItem> visible = clicks == null ? slots : clicks.visible();
            for (Map.Entry<Integer, PlayerItem> entry : visible.entrySet()) {
                if (controlled != null && entry.getKey() == -1) continue;
                PlayerItemMoves.Point point = layout.positions().get(entry.getKey());
                if (point == null) continue;
                PlayerItem displayed = moves.display(entry.getKey(), entry.getValue());
                item(context, displayed, point.x(), point.y());
                if (displayed != null && point == target) hovered = items.get(displayed);
            }
            if (highlight) highlight(context, target, "container/slot_highlight_front");
            moves.draw(layout.positions()::get, (item, px, py) -> item(context, item, px, py));
            if (controlled != null && visible.get(-1) != null) {
                hovered = null;
                item(context, visible.get(-1), localX - 9, localY - 9);
            }
        } finally {
            context.getMatrices().pop();
            context.popScissorState();
        }
    }

    private PlayerItemMoves.Point slotAt(float x, float y) {
        if (!(x >= 0 && x < layout.width() && y >= 0 && y < contentHeight())) return null;
        for (int slot = controlled != null || snapshot.cursor() == null ? 0 : -1; slot < snapshot.slotCount(); slot++) {
            PlayerItemMoves.Point point = layout.positions().get(slot);
            if (point != null && x >= point.x() && x < point.x() + 18 && y >= point.y() && y < point.y() + 18) return point;
        }
        return null;
    }

    private void highlight(IDrawContext context, PlayerItemMoves.Point point, String sprite) {
        sprite(context, sprite, (int) point.x() - 3, (int) point.y() - 3, 24, 24, 0, 0, 24, 24);
    }

    public void clearHover() { hovered = null; }

    public void drawTooltip(IDrawContext context, int mouseX, int mouseY) {
        ItemView view = hovered;
        clearHover();
        if (view == null || view.item() == null || view.item().isEmpty()) return;
        Screen screen = ScreenManager.getInstance().getCurrentScreen();
        if (screen == null) return;
        context.pushScissorState();
        try {
            context.clearScissor();
            context.drawMinecraftItemTooltip(view.item(), view.tooltip(), mouseX, mouseY, screen.getWidth(), screen.getHeight());
        } finally {
            context.popScissorState();
        }
    }

    private void background(IDrawContext context) {
        boolean chest = layout.menu().startsWith("generic_9x");
        if (topOnly) {
            int panelHeight = contentHeight() - 2;
            int bottom = chest ? 220 : layout.height() - 2;
            region(context, layout.texture(), 0, 0, layout.width(), panelHeight, 0, 0, 256, 256);
            region(context, layout.texture(), 0, panelHeight, layout.width(), 2, 0, bottom, 256, 256);
        } else if (chest) {
            int top = snapshot.topSize() / 9 * 18 + 17;
            region(context, layout.texture(), 0, 0, 176, top, 0, 0, 256, 256);
            region(context, layout.texture(), 0, top, 176, 96, 0, 126, 256, 256);
        } else region(context, layout.texture(), 0, 0, layout.width(), layout.height(), 0, 0, layout.menu().equals("merchant") ? 512 : 256, 256);
    }

    private void labels(IDrawContext context) {
        if (layout.menu().equals("player")) {
            vanillaLabel(context, "container.crafting", "Crafting", 97, 8);
            return;
        }
        if (layout.menu().equals("beacon")) {
            context.drawText("Primary Power", 62 - TextRenderer.tr.getWidth("Primary Power") / 2, 10, 0xFFE0E0E0, false);
            context.drawText("Secondary Power", 169 - TextRenderer.tr.getWidth("Secondary Power") / 2, 10, 0xFFE0E0E0, false);
            return;
        }
        if (layout.menu().equals("lectern")) {
            int page = Math.max(0, property("page", 0)) + 1;
            String label = "Page " + page;
            context.drawText(label, 148 - TextRenderer.tr.getWidth(label), 16, 0xFF000000, false);
            return;
        }
        updateTitle();
        long metrics = TextRenderer.metricsRevision();
        ITextRenderer renderer = TextRenderer.getTr();
        if (titleMetrics != metrics || titleRenderer != renderer) {
            titleMetrics = metrics;
            titleRenderer = renderer;
            titleWidth = 0;
            List<TitleGlyph> measured = new ArrayList<>();
            for (RichText.Glyph glyph : title) {
                Float advance = MinecraftText.advance(glyph, null);
                float width = advance == null ? renderer.getGlyphWidth(glyph, null) : advance;
                measured.add(new TitleGlyph(glyph, width));
                titleWidth += width;
            }
            titleLayout = List.copyOf(measured);
        }
        float x = layout.menu().equals("merchant") ? 187 - titleWidth / 2 : layout.centeredTitle() ? (layout.width() - titleWidth) / 2 : layout.titleX();
        for (TitleGlyph glyph : titleLayout) {
            glyph.glyph().drawAt(context, x, layout.titleY(), 0xFF404040, false, null, null);
            x += glyph.width();
        }
        if (snapshot.slotCount() >= snapshot.topSize() + 36) vanillaLabel(context, "container.inventory", "Inventory", layout.inventoryX(), layout.inventoryY() - 12);
        if (layout.menu().equals("merchant")) {
            String trades = translations.getOrDefault("merchant.trades", "Trades");
            if (!trades.isEmpty()) context.drawText(trades, 53 - TextRenderer.tr.getWidth(trades) / 2, 6, 0xFF404040, false);
        }
    }

    private void vanillaLabel(IDrawContext context, String key, String fallback, int x, int y) {
        String label = translations.getOrDefault(key, fallback);
        if (!label.isEmpty()) context.drawText(label, x, y, 0xFF404040, false);
    }

    private void properties(IDrawContext context) {
        String menu = layout.menu();
        if (menu.equals("furnace") || menu.equals("blast_furnace") || menu.equals("smoker")) {
            int burn = (int) Math.ceil(13f * ratio("burnProgress", "burnDuration")) + 1;
            if (property("burnProgress", 0) > 0) sprite(context, "container/" + menu + "/lit_progress", 56, 50 - burn, 14, burn, 0, 14 - burn, 14, 14);
            int cook = (int) Math.ceil(24f * ratio("cookProgress", "cookDuration"));
            if (cook > 0) sprite(context, "container/" + menu + "/burn_progress", 79, 34, cook, 16, 0, 0, 24, 16);
        } else if (menu.equals("brewing_stand")) {
            int fuel = Math.clamp((18 * property("fuelLevel", 0) + 19) / 20, 0, 18);
            if (fuel > 0) sprite(context, "container/brewing_stand/fuel_length", 60, 44, fuel, 4, 0, 0, 18, 4);
            int ticks = property("brewTicks", 0);
            if (ticks > 0) {
                int progress = Math.clamp((int) (28f * (1f - ticks / (float) Math.max(1, property("brewDuration", 400)))), 0, 28);
                if (progress > 0) sprite(context, "container/brewing_stand/brew_progress", 97, 16, 9, progress, 0, 0, 9, 28);
                int bubbles = switch (ticks / 2 % 7) { case 0 -> 29; case 1 -> 24; case 2 -> 20; case 3 -> 16; case 4 -> 11; case 5 -> 6; default -> 0; };
                if (bubbles > 0) sprite(context, "container/brewing_stand/bubbles", 63, 43 - bubbles, 12, bubbles, 0, 29 - bubbles, 12, 29);
            }
        } else if (menu.equals("crafter_3x3")) {
            int mask = property("disabledSlots", 0);
            for (int slot = 0; slot < 9; slot++) {
                PlayerItemMoves.Point point = layout.positions().get(slot);
                if ((mask & 1 << slot) != 0) sprite(context, "container/crafter/disabled_slot", (int) point.x(), (int) point.y(), 18, 18, 0, 0, 18, 18);
            }
            sprite(context, "container/crafter/" + (property("powered", 0) != 0 ? "powered_redstone" : "unpowered_redstone"), 97, 35, 16, 16, 0, 0, 16, 16);
        } else if (menu.equals("grindstone") && (slots.containsKey(0) || slots.containsKey(1)) && !slots.containsKey(2)) {
            sprite(context, "container/grindstone/error", 92, 31, 28, 21, 0, 0, 28, 21);
        } else if (menu.equals("anvil") && property("repairCost", 0) > 0) {
            String cost = "Enchantment Cost: " + property("repairCost", 0);
            context.drawText(cost, 166 - TextRenderer.tr.getWidth(cost), 69, 0xFF80FF20, true);
        } else if (menu.equals("enchantment")) {
            for (int offer = 0; offer < 3; offer++) {
                int cost = property("offer" + offer + "Cost", 0);
                sprite(context, "container/enchanting_table/" + (cost > 0 ? "enchantment_slot" : "enchantment_slot_disabled"), 60, 14 + offer * 19, 108, 19, 0, 0, 108, 19);
                if (cost > 0) {
                    sprite(context, "container/enchanting_table/level_" + (offer + 1), 61, 15 + offer * 19, 16, 16, 0, 0, 16, 16);
                    String text = String.valueOf(cost);
                    context.drawText(text, 164 - TextRenderer.tr.getWidth(text), 23 + offer * 19, 0xFF80FF20, true);
                }
            }
        } else if (menu.equals("merchant") && property("tradeMaxUses", 0) > 0 && property("tradeUses", 0) >= property("tradeMaxUses", 0)) {
            sprite(context, "container/villager/out_of_stock", 182, 35, 28, 21, 0, 0, 28, 21);
        } else if (menu.equals("horse")) {
            int columns = horseColumns();
            if (columns > 0) sprite(context, "container/horse/chest_slots", 79, 17, columns * 18, 54, 0, 0, 90, 54);
            if (!snapshot.entityType().contains("llama")) sprite(context, "container/slot", 7, 17, 18, 18, 0, 0, 18, 18);
            if (property("horseCanEquipArmor", 0) != 0 || property("horseStrength", 0) > 0) sprite(context, "container/slot", 7, 35, 18, 18, 0, 0, 18, 18);
        }
    }

    private int property(String name, int fallback) { return snapshot.properties().getOrDefault(name, fallback); }
    private float ratio(String progress, String duration) { return Math.clamp(property(progress, 0) / (float) Math.max(1, property(duration, 1000)), 0f, 1f); }
    private int horseColumns() { return property("horseChested", 0) == 0 ? 0 : Math.clamp(property("horseStrength", 0) > 0 ? property("horseStrength", 0) : 5, 1, 5); }

    private void item(IDrawContext context, PlayerItem value, float x, float y) {
        if (value == null || value.count() <= 0) return;
        PlayerItemPreview.Stamp stamp = PlayerItemPreview.stamp(serverId, value);
        ItemView cached = items.get(value);
        if (cached == null || !Objects.equals(cached.stamp(), stamp)) {
            ItemIconPreview.Projection projection = PlayerItemPreview.projection(serverId, value);
            MinecraftRenderItem rendered = PlayerItemPreview.render(value, projection);
            List<MinecraftTooltipLine> lines = new ArrayList<>();
            if (rendered != null) {
                String name = rendered.name();
                if (name == null || name.isBlank()) name = projection == null ? PlayerDetails.label(value.id()) : projection.label();
                lines.add(new MinecraftTooltipLine(MinecraftTextComponents.fromValue(name)));
                lines.addAll(MinecraftTextComponents.fromPlainLore(rendered.lore()));
            }
            cached = new ItemView(stamp, rendered, new MinecraftTooltip(lines));
            if (items.size() > 512) items.clear();
            items.put(value, cached);
        }
        context.getMatrices().push();
        try {
            context.getMatrices().translate(x + 1, y + 1, 0);
            if (cached.item() != null) context.drawItem(cached.item(), 0, 0, 0);
            if (value.count() > 1) {
                String count = String.valueOf(value.count());
                context.drawText(count, 17 - TextRenderer.tr.getWidth(count), 9, 0xFFFFFFFF, true);
            }
        } finally {
            context.getMatrices().pop();
        }
    }

    private void sprite(IDrawContext context, String name, int x, int y, int width, int height, int u, int v, int textureWidth, int textureHeight) {
        region(context, "textures/gui/sprites/" + name + ".png", x, y, width, height, u, v, textureWidth, textureHeight);
    }

    private void region(IDrawContext context, String path, int x, int y, int width, int height, int u, int v, int textureWidth, int textureHeight) {
        if (width <= 0 || height <= 0) return;
        MinecraftAssetReference reference = assets.asset("minecraft", path);
        MinecraftUiPreviewRenderer.drawAssetRegion(context, assets, reference, x, y, width, height,
                u, v, width, height, textureWidth, textureHeight);
    }

    private void syncAssets() {
        MinecraftGameAssets next = assetSource == null ? MinecraftGameAssets.EMPTY : assetSource.get();
        if (next == null) next = MinecraftGameAssets.EMPTY;
        long revision = next.contentRevision();
        long readiness = next.revision();
        if (assets != next || assetRevision != revision) {
            assets = next;
            assetRevision = revision;
            readinessRevision = Long.MIN_VALUE;
            items.clear();
            translations = Map.of();
            languageGeneration++;
            languageLoading = false;
            languageReady = false;
            languageRevision = Long.MIN_VALUE;
            titleDirty = true;
        }
        if (readinessRevision != readiness) {
            readinessRevision = readiness;
            titleMetrics = Long.MIN_VALUE;
        }
        if (languageLoading || languageReady || languageRevision == readiness || next == MinecraftGameAssets.EMPTY) return;
        languageLoading = true;
        languageRevision = readiness;
        long generation = languageGeneration;
        MinecraftGameAssets source = next;
        AsyncTools.supply(TaskSchedulers.current(), () -> language(source)).whenComplete((language, failure) -> ScreenManager.getInstance().execute(() -> {
            if (languageGeneration != generation || assets != source || assetRevision != revision) return;
            languageLoading = false;
            Throwable problem = failure;
            while (problem != null && problem.getCause() != null) problem = problem.getCause();
            languageReady = !(problem instanceof RenderPending);
            translations = failure == null && language != null ? language : Map.of();
            titleDirty = true;
            FrameSchedule.request();
        }));
    }

    private void updateTitle() {
        if (snapshot == null) return;
        Screen screen = titleHasPackTags ? ScreenManager.getInstance().getRenderingScreen() : null;
        MinecraftRenderScope scope = screen == null ? null : screen.minecraftRenderScope();
        if (scope != null && !scope.active()) scope = null;
        long revision = scope == null ? 0 : scope.revision();
        if (!titleDirty && titleScope == scope && titleScopeRevision == revision) return;
        List<RichText.Glyph> title = new ArrayList<>();
        boolean translated = component(titleComponent, RichStyle.EMPTY, title, 0, scope);
        if (title.isEmpty() && !translated) literal(translations.getOrDefault(snapshot.title(), snapshot.title()), RichStyle.EMPTY, title, scope);
        if (!this.title.equals(title)) {
            this.title = List.copyOf(title);
            titleMetrics = Long.MIN_VALUE;
        }
        titleDirty = false;
        titleScope = scope;
        titleScopeRevision = revision;
    }

    private Map<String, String> language(MinecraftGameAssets source) {
        Map<String, String> result = new HashMap<>();
        loadLanguage(source, "en_us", result);
        loadLanguage(source, "global", result);
        return Map.copyOf(result);
    }

    private void loadLanguage(MinecraftGameAssets source, String language, Map<String, String> translations) {
        try {
            byte[] data = source.readBytes(source.asset("minecraft", "lang/" + language + ".json"));
            if (data == null) return;
            String json = new String(data, StandardCharsets.UTF_8);
            for (Map.Entry<String, Object> entry : new SimpleJsonParser(json).parse().entrySet()) {
                if (entry.getValue() instanceof String text) translations.put(entry.getKey(), text);
            }
        } catch (RenderPending pending) {
            throw pending;
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private Layout layout(PlayerContainerSnapshot value) {
        String key = value.key().startsWith("minecraft:") ? value.key().substring(10) : value.key();
        String texture = key;
        int width = key.equals("merchant") ? 276 : key.equals("beacon") ? 230 : key.equals("lectern") ? 192 : 176;
        int height = key.equals("hopper") ? 133 : key.equals("beacon") ? 219 : key.equals("lectern") ? 192 : key.equals("shulker_box") ? 167 : 166;
        int inventoryX = key.equals("beacon") ? 36 : key.equals("merchant") ? 108 : 8;
        int inventoryY = key.equals("hopper") ? 51 : key.equals("beacon") ? 137 : 84;
        int titleX = key.equals("crafting") ? 29 : key.equals("anvil") ? 60 : key.equals("smithing") ? 44 : key.equals("merchant") ? 130 : 8;
        int titleY = key.equals("smithing") ? 15 : key.equals("loom") || key.equals("cartography_table") ? 4 : key.equals("stonecutter") ? 5 : 6;
        boolean centered = key.equals("generic_3x3") || key.equals("furnace") || key.equals("blast_furnace") || key.equals("smoker") || key.equals("brewing_stand") || key.equals("crafter_3x3");
        Map<Integer, PlayerItemMoves.Point> points = new LinkedHashMap<>();
        if (key.startsWith("generic_9x")) {
            int rows = Math.clamp(value.topSize() / 9, 1, 6);
            texture = "generic_54";
            height = 114 + rows * 18;
            inventoryY = 31 + rows * 18;
            grid(points, 0, 9, rows, 8, 18);
        } else switch (key) {
            case "player" -> {
                texture = "inventory";
                put(points, 0, 154, 28);
                grid(points, 1, 2, 2, 98, 18);
                grid(points, 5, 1, 4, 8, 8);
                put(points, 45, 77, 62);
            }
            case "generic_3x3" -> { texture = "dispenser"; grid(points, 0, 3, 3, 62, 17); }
            case "hopper" -> grid(points, 0, 5, 1, 44, 20);
            case "shulker_box" -> grid(points, 0, 9, 3, 8, 18);
            case "furnace", "blast_furnace", "smoker" -> positions(points, 56, 17, 56, 53, 116, 35);
            case "brewing_stand" -> positions(points, 56, 51, 79, 58, 102, 51, 79, 17, 17, 17);
            case "crafting" -> { texture = "crafting_table"; put(points, 0, 124, 35); grid(points, 1, 3, 3, 30, 17); }
            case "anvil" -> positions(points, 27, 47, 76, 47, 134, 47);
            case "enchantment" -> { texture = "enchanting_table"; positions(points, 15, 47, 35, 47); }
            case "beacon" -> positions(points, 136, 110);
            case "loom" -> positions(points, 13, 26, 33, 26, 23, 45, 143, 57);
            case "cartography_table" -> positions(points, 15, 15, 15, 52, 145, 39);
            case "grindstone" -> positions(points, 49, 19, 49, 40, 129, 34);
            case "smithing" -> positions(points, 8, 48, 26, 48, 44, 48, 98, 48);
            case "stonecutter" -> positions(points, 20, 33, 143, 33);
            case "merchant" -> { texture = "villager"; positions(points, 136, 37, 162, 37, 220, 37); }
            case "crafter_3x3" -> { texture = "crafter"; grid(points, 0, 3, 3, 26, 17); put(points, 45, 134, 35); }
            case "lectern" -> texture = "../book";
            case "horse" -> {
                positions(points, 8, 18, 8, 36);
                int columns = value.properties().getOrDefault("horseChested", 0) == 0 ? 0 : Math.clamp(value.properties().getOrDefault("horseStrength", 0) > 0 ? value.properties().get("horseStrength") : 5, 1, 5);
                if (columns > 0) grid(points, 2, columns, 3, 80, 18);
            }
            default -> { }
        }
        if (!topOnly && !key.equals("lectern")) {
            int first = key.equals("crafter_3x3") ? 9 : value.topSize();
            grid(points, first, 9, 3, inventoryX, inventoryY);
            grid(points, first + 27, 9, 1, inventoryX, inventoryY + 58);
        }
        points.put(-1, new PlayerItemMoves.Point(width - 25, 4));
        return new Layout(key, key.equals("lectern") ? "textures/gui/book.png" : "textures/gui/container/" + texture + ".png", width, height, inventoryX, inventoryY, titleX, titleY, centered, Map.copyOf(points));
    }

    private void positions(Map<Integer, PlayerItemMoves.Point> points, int... coordinates) {
        for (int index = 0; index < coordinates.length; index += 2) put(points, index / 2, coordinates[index], coordinates[index + 1]);
    }

    private void grid(Map<Integer, PlayerItemMoves.Point> points, int first, int columns, int rows, int x, int y) {
        for (int row = 0; row < rows; row++) for (int column = 0; column < columns; column++) put(points, first + row * columns + column, x + column * 18, y + row * 18);
    }

    private void put(Map<Integer, PlayerItemMoves.Point> points, int slot, int x, int y) { points.put(slot, new PlayerItemMoves.Point(x - 1, y - 1)); }

    private boolean component(MinecraftTextComponent component, RichStyle inherited, List<RichText.Glyph> glyphs, int depth, MinecraftRenderScope scope) {
        if (component == null || depth > 64) return false;
        boolean translated = false;
        Integer shadow = component.raw().get("shadow_color") instanceof Number color ? color.intValue() : inherited.shadow();
        RichStyle style = new RichStyle(component.color() == null ? inherited.color() : component.color(), shadow,
                component.bold() == null ? inherited.bold() : component.bold(), component.italic() == null ? inherited.italic() : component.italic(),
                component.underlined() == null ? inherited.underlined() : component.underlined(), component.strikethrough() == null ? inherited.strikethrough() : component.strikethrough(),
                component.obfuscated() == null ? inherited.obfuscated() : component.obfuscated(), null, null,
                component.font() == null ? inherited.font() : component.font());
        if (component.text() != null) literal(component.text(), style, glyphs, scope);
        else if (component.translate() != null) {
            translated = translations.containsKey(component.translate());
            String pattern = translations.getOrDefault(component.translate(), component.fallback() == null ? component.translate() : component.fallback());
            Matcher matcher = ARGUMENT.matcher(pattern);
            int start = 0;
            int argument = 0;
            while (matcher.find()) {
                literal(pattern.substring(start, matcher.start()), style, glyphs, scope);
                if (matcher.group().equals("%%")) literal("%", style, glyphs, scope);
                else {
                    int selected;
                    try { selected = matcher.group(1) == null ? argument++ : Integer.parseInt(matcher.group(1)) - 1; } catch (NumberFormatException ignored) { selected = -1; }
                    if (selected >= 0 && selected < component.with().size()) component(component.with().get(selected), style, glyphs, depth + 1, scope);
                    else literal(matcher.group(), style, glyphs, scope);
                }
                start = matcher.end();
            }
            literal(pattern.substring(start), style, glyphs, scope);
        } else if (component.fallback() != null) literal(component.fallback(), style, glyphs, scope);
        for (MinecraftTextComponent child : component.extra()) translated |= component(child, style, glyphs, depth + 1, scope);
        return translated;
    }

    private static boolean hasPackTags(String text) {
        return text.contains("<glyph:") || text.contains("<g:") || text.contains("<shift:") || text.contains("%nexo_");
    }

    private void literal(String text, RichStyle style, List<RichText.Glyph> glyphs, MinecraftRenderScope scope) {
        if (scope != null && hasPackTags(text)) {
            try {
                String resolved = scope.text(text);
                if (!resolved.equals(text)) {
                    component(MinecraftTextComponents.fromMiniMessage(resolved), style, glyphs, 0, null);
                    return;
                }
            } catch (RenderPending | IllegalArgumentException unavailable) {
            }
        }
        text.codePoints().forEach(code -> glyphs.add(new RichText.Glyph(new String(Character.toChars(code)), style, null)));
    }
}
