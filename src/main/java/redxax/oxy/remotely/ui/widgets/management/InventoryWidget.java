package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.management.PlayerOperationResult;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerItem;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import redxax.oxy.remotely.flow.ui.MinecraftUiPreviewRenderer;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import restudio.rescreen.game.tooltip.MinecraftTextComponents;
import restudio.rescreen.game.tooltip.MinecraftTooltip;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.IMatrixStack;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReMouseEvent;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.render.PaintFragment;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.SearchUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

public class InventoryWidget extends AnimatedWidget implements WidgetCleanup, WidgetComposite {
    private static final int INV_TEXTURE_WIDTH = 256;
    private static final int INV_TEXTURE_HEIGHT = 256;
    private static final int SLOT_SIZE = 18;
    private static final int ICON_SIZE = 16;
    private static final int INV_OFFSET_X = 7;
    private static final int INV_OFFSET_Y = 83;
    private static final int HOTBAR_OFFSET_X = 7;
    private static final int HOTBAR_OFFSET_Y = 141;
    private static final int ARMOR_OFFSET_X = 7;
    private static final int ARMOR_OFFSET_Y = 7;
    private static final int OFFHAND_OFFSET_X = 77;
    private static final int OFFHAND_OFFSET_Y = 61;
    private static final int CRAFT_OFFSET_X = 97;
    private static final int CRAFT_OFFSET_Y = 17;
    private static final int CRAFT_SLOT_0 = 80;
    private static final int CRAFT_SLOT_1 = 81;
    private static final int CRAFT_SLOT_2 = 82;
    private static final int CRAFT_SLOT_3 = 83;
    private static final int INV_TRIM_RIGHT = 80;
    private static final int INV_TRIM_BOTTOM = 90;
    private static final int CHEST_GUI_TEXTURE_WIDTH = 176;
    private static final int CHEST_GUI_TOP_MARGIN = 16;
    private static final int CHEST_GUI_SIDE_MARGIN = 7;
    private static final int CHEST_GUI_PLAYER_INV_OFFSET = 13;
    private static final int CHEST_GUI_HOTBAR_OFFSET = 71;
    private static final int CHEST_GUI_PLAYER_INV_HEIGHT = 96;
    private static final int CHEST_GUI_BOTTOM_TEXTURE_Y = 126;
    private static final int SEARCH_DIM_COLOR = 0x88000000;
    private static final Map<Integer, String> COMMAND_SLOTS = commandSlots();

    public enum Mode {
        INVENTORY,
        ENDER_CHEST
    }

    private UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final Mode mode;
    private final BooleanSupplier editableSupplier;
    private final Runnable interactionCallback;
    private final LongConsumer refreshScheduler;

    private final PlayerItemMoves itemMoves = new PlayerItemMoves();
    private final PaintFragment backgroundPaint = new PaintFragment();
    private final PaintFragment slotPaint = new PaintFragment();
    private final PlayerItem[] slotItems = new PlayerItem[63];
    private final MinecraftRenderItem[] slotRenderItems = new MinecraftRenderItem[63];
    private boolean backgroundKnown;
    private boolean slotsKnown;
    private MinecraftGameAssets backgroundAssets;
    private long backgroundRevision;
    private boolean backgroundAvailable;
    private boolean backgroundMasked;
    private int backgroundWidth;
    private int backgroundHeight;
    private int backgroundX;
    private int backgroundY;
    private long backgroundStamp;
    private String slotSearch;
    private int slotAccent;
    private int slotX;
    private int slotY;
    private int slotWidth;
    private int slotHeight;
    private long slotStamp;

    private final Map<Integer, PlayerItem> inventory = new HashMap<>();
    private final Map<Integer, PlayerItem> enderItems = new HashMap<>();
    private final PlayerItem[] armor = new PlayerItem[4];
    private PlayerItem offhand;

    private final Map<String, Integer> slotPositions = new LinkedHashMap<>();

    private int lastBaseX;
    private int lastBaseY;
    private float lastScale = 1f;
    private int lastVisibleW;
    private int lastVisibleH;
    private int lastGuiWidth;
    private int lastGuiHeight;

    private PlayerItem heldItem;
    private final Map<String, PlayerItem> dragSlots = new LinkedHashMap<>();
    private PlayerItem dragItem;
    private ReMouseButton dragButton;
    private String pressedSlot;
    private boolean dragging;
    private final Map<String, PlayerItem> pendingUpdates = new LinkedHashMap<>();
    private final Set<String> inFlightSlots = new HashSet<>();
    private final Set<String> failedSlots = new HashSet<>();
    private final IconButton recovery = new IconButton.Builder().imagePath("reload.png").size(14, 14).animateElevation(false)
            .hint("Refresh Inventory").onClick(this::refreshInventory).build();
    private final List<Widget> children = List.of(recovery);
    private final List<PlayerItem> pendingDrops = new ArrayList<>();
    private long lastClickAtMs;
    private String lastClickKey;
    private PlayerItem lastQuickItem;
    private boolean editInFlight;
    private PlayerData deferredData;
    private long deferredRevision = -1L;
    private String deferredOwner;
    private final Map<PlayerItem, Map<String, Object>> stackTags = new IdentityHashMap<>();
    private String searchQuery = "";
    private int lastMouseX;
    private int lastMouseY;
    private final PlayerAppearance appearance;
    private boolean playerPreviewVisible = true;
    private boolean playerPreviewMasked;
    private final Map<PlayerItem, ItemView> itemViews = new IdentityHashMap<>();
    private record ItemView(PlayerItemPreview.Stamp stamp, MinecraftRenderItem item) {}
    private PlayerData sourceData;
    private long sourceRevision = -1L;
    private Map<PlayerItem, PlayerItem> admittedItems = Map.of();
    private long targetGeneration;
    private long editRevision = -1;
    private long admittedRevision = -1;
    private String admittedOwner;
    private boolean suspended;
    private boolean closed;

    public InventoryWidget(int x, int y, int width, int height, UnifiedPlayer player, PlayerManagerController controller, PlayerData data, Mode mode, BooleanSupplier editableSupplier, Runnable interactionCallback, LongConsumer refreshScheduler) {
        super(x, y, width, height, "");
        setCursorHoverReactive(true);
        this.player = player;
        this.controller = controller;
        this.mode = mode;
        this.editableSupplier = editableSupplier;
        this.interactionCallback = interactionCallback;
        this.refreshScheduler = refreshScheduler;
        appearance = mode == Mode.INVENTORY ? new PlayerAppearance(player, controller) : null;
        setData(data);
        initSlotPositions();
        animateElevation = false;
        flat = true;
        transparent = true;
        active = true;
        enableHoverColors = false;
        entranceAnimationEnabled = false;
        recovery.setVisible(false);
    }

    @Override public List<Widget> getChildWidgets() { return children; }

    public void setData(PlayerData data) {
        setData(data, -1L);
    }

    public void setData(PlayerData data, long revision) {
        setData(data, revision, player != null && player.isOnline());
    }

    public void setData(PlayerData data, long revision, boolean animate) {
        setData(data, revision, null, animate);
    }

    public void setData(PlayerData data, long revision, String owner) {
        setData(data, revision, owner, player != null && player.isOnline());
    }

    public void setData(PlayerData data, long revision, String owner, boolean animate) {
        setData(data, revision, owner, animate, data);
    }

    void preview(PlayerData display) {
        if (appearance != null) appearance.update(display);
    }

    void setData(PlayerData data, long revision, String owner, boolean animate, PlayerData display) {
        if (closed) return;
        if (!Objects.equals(admittedOwner, owner)) {
            resetInteraction();
            sourceRevision = Long.MIN_VALUE;
            admittedOwner = owner;
            animate = false;
        }
        if (revision >= 0 && revision < admittedRevision) return;
        if (isInteractionActive()) {
            if (revision >= deferredRevision) {
                deferredData = data;
                deferredRevision = revision;
                deferredOwner = owner;
            }
            return;
        }
        admittedRevision = revision;
        if (!animate) itemMoves.clear();
        if (sourceData == data && sourceRevision == revision) return;
        boolean resident = owner != null && revision >= 0L && sourceRevision == revision && sourceData != null && data != null;
        sourceData = data;
        preview(display);
        if (resident) return;
        sourceRevision = revision;
        Map<PlayerItem, PlayerItem> previousItems = admittedItems;
        Map<PlayerItem, PlayerItem> nextItems = new HashMap<>();
        admittedItems = nextItems;
        inventory.clear();
        enderItems.clear();
        for (int index = 0; index < armor.length; index++) armor[index] = null;
        offhand = null;
        if (data == null) {
            itemMoves.clear();
            return;
        }
        if (data.inventory() != null) {
            for (PlayerItem item : data.inventory()) if (item != null) inventory.put(item.slot(), resident(item, previousItems, nextItems));
        }
        if (data.armor() != null) mapArmor(data.armor().stream().filter(Objects::nonNull).map(item -> resident(item, previousItems, nextItems)).toList());
        if (data.enderChest() != null && data.enderChest().items() != null) {
            for (PlayerItem item : data.enderChest().items()) if (item != null) enderItems.put(item.slot(), resident(item, previousItems, nextItems));
        }
        offhand = data.offhand() != null && !data.offhand().isEmpty() ? data.offhand().getFirst() : null;
        if (offhand != null) offhand = resident(offhand, previousItems, nextItems);
        itemMoves.admit(visibleItems(), animate);
    }

    private PlayerItem resident(PlayerItem item, Map<PlayerItem, PlayerItem> previous, Map<PlayerItem, PlayerItem> next) {
        PlayerItem resident = previous.getOrDefault(item, item);
        next.put(resident, resident);
        return resident;
    }

    public void retarget(UnifiedPlayer value) {
        Objects.requireNonNull(value);
        if (closed) return;
        boolean changed = player == null || !player.getUuid().equals(value.getUuid());
        if (changed) suspend();
        player = value;
        if (appearance != null) appearance.retarget(value);
        suspended = false;
    }

    public void cancelInteraction(PlayerData data, long revision, String owner) {
        if (closed) return;
        if (!Objects.equals(owner, admittedOwner)) {
            setData(data, revision, owner, false);
            return;
        }
        if (revision < admittedRevision) {
            data = sourceData;
            revision = admittedRevision;
        }
        if (Objects.equals(deferredOwner, owner) && deferredRevision >= 0L && deferredRevision >= revision) {
            data = deferredData;
            revision = deferredRevision;
        }
        resetInteraction();
        suspended = false;
        admittedOwner = owner;
        sourceRevision = Long.MIN_VALUE;
        itemMoves.clear();
        setData(data, revision, owner, false);
    }

    public void suspend() {
        if (closed) return;
        resetInteraction();
        suspended = true;
        sourceData = null;
        sourceRevision = -1L;
        admittedItems = Map.of();
        itemMoves.clear();
        suspendAppearance();
        stackTags.clear();
        inventory.clear();
        enderItems.clear();
        for (int index = 0; index < armor.length; index++) armor[index] = null;
        offhand = null;
        if (appearance != null) appearance.update(null);
    }

    private void resetInteraction() {
        targetGeneration++;
        heldItem = null;
        pendingUpdates.clear();
        inFlightSlots.clear();
        clearRecovery();
        pendingDrops.clear();
        editRevision = -1;
        admittedRevision = -1;
        admittedOwner = null;
        clearDrag();
        lastClickKey = null;
        lastClickAtMs = 0;
        lastQuickItem = null;
        editInFlight = false;
        deferredData = null;
        deferredRevision = -1L;
        deferredOwner = null;
        lastMouseX = Integer.MIN_VALUE;
        lastMouseY = Integer.MIN_VALUE;
    }

    void suspendAppearance() {
        if (backgroundKnown || slotsKnown || !itemViews.isEmpty()) clearPaint();
        if (!itemViews.isEmpty()) itemViews.clear();
        if (appearance != null) appearance.suspend();
    }

    public void setSearchQuery(String searchQuery) {
        this.searchQuery = searchQuery == null ? "" : searchQuery.trim();
    }

    public boolean isInteractionActive() {
        return heldItem != null || dragItem != null || !pendingUpdates.isEmpty() || !pendingDrops.isEmpty() || editInFlight;
    }

    @Override
    protected void drawContent(IDrawContext ctx, int mouseX, int mouseY) {
        if (dragItem != null && !ScreenManager.getInstance().isRenderingPointerAvailable()) cancelDrag();
        lastMouseX = mouseX;
        lastMouseY = mouseY;
        if (mode == Mode.ENDER_CHEST) {
            drawEnderChest(ctx, mouseX, mouseY);
        } else drawInventory(ctx, mouseX, mouseY);
        if (recovery.isVisible()) {
            recovery.setPosition(lastBaseX + 158, lastBaseY + 2);
            recovery.setActive(refreshScheduler != null && !isInteractionActive());
            recovery.render(ctx, mouseX, mouseY, 0f);
        }
    }

    @Override
    public void renderHintOverlay(IDrawContext context) {
        super.renderHintOverlay(context);
        if (heldItem != null && ScreenManager.getInstance().isRenderingPointerAvailable()) {
            context.pushScissorState();
            context.clearScissor();
            drawHeldItem(context, lastMouseX, lastMouseY);
            context.popScissorState();
        } else if (recovery.isVisible() && recovery.isMouseOver(lastMouseX, lastMouseY)) recovery.renderHintOverlay(context);
        else drawHoveredItemTooltip(context);
    }

    public boolean hasCursorItem() { return heldItem != null; }

    void resetItemMoves() { itemMoves.clear(); }

    void setPlayerAnimation(MinecraftPlayerAnimation animation) {
        if (appearance != null) appearance.setAnimation(animation);
    }

    void setLiveRenderer(EntityPreviewWidget.LiveRenderer renderer) {
        if (appearance != null) appearance.setLiveRenderer(renderer);
    }

    @Override
    public boolean capturesMiddleDrag(ReMouseEvent event) {
        if (event.button() != ReMouseButton.MIDDLE || !visible || !canManipulateInventory() || heldItem == null || !creative()) return false;
        SlotSelection selection = findSelection(event.x(), event.y());
        return selection != null && selection.commandSlot != null;
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (visible && !closed && recovery.isVisible() && dispatchMouseClicked(recovery, event)) return true;
        if (!visible || !canManipulateInventory()) return false;
        admitCurrentInventory();
        if (!canManipulateInventory()) return false;
        if (dragItem != null) cancelDrag();
        double mouseX = event.x();
        double mouseY = event.y();
        ReMouseButton button = event.button();
        SlotSelection selection = findSelection(mouseX, mouseY);
        if (selection == null || selection.commandSlot == null) {
            if (heldItem == null || isWithinWidgetBounds(mouseX, mouseY) || button != ReMouseButton.LEFT && button != ReMouseButton.RIGHT) return false;
            deleteCursor(button == ReMouseButton.RIGHT ? 1 : heldItem.count());
            markInteraction();
            flushPendingUpdatesIfReady();
            return true;
        }
        markInteraction();
        Screen screen = ScreenManager.getInstance().getCurrentScreen();
        if (screen != null) screen.setFocusedWidget(this);
        clearDrag();
        long now = System.currentTimeMillis();
        if (event.modifiers().shift() && (button == ReMouseButton.LEFT || button == ReMouseButton.RIGHT)) {
            PlayerItem template = selection.item != null ? selection.item : lastQuickItem;
            boolean collect = button == ReMouseButton.LEFT && lastQuickItem != null && template != null && canStack(lastQuickItem, template)
                    && Objects.equals(lastClickKey, selection.key) && now - lastClickAtMs <= 250L;
            boolean handled = collect ? quickMoveAll(selection.key, template) : quickMove(selection);
            lastQuickItem = template;
            lastClickKey = selection.key;
            lastClickAtMs = now;
            flushPendingUpdatesIfReady();
            return handled;
        }
        lastQuickItem = null;
        boolean doubleClick = button == ReMouseButton.LEFT && heldItem != null && Objects.equals(lastClickKey, selection.key) && now - lastClickAtMs <= 250L;
        lastClickAtMs = now;
        lastClickKey = selection.key;
        if (doubleClick) {
            boolean handled = handleDoubleClick(selection);
            flushPendingUpdatesIfReady();
            return handled;
        }
        if (button == ReMouseButton.MIDDLE && heldItem == null) {
            if (selection.item == null || !creative()) return false;
            heldItem = copyItem(selection.item, selection.item.maxStackSize());
            return true;
        }
        if (button != ReMouseButton.LEFT && button != ReMouseButton.RIGHT && (button != ReMouseButton.MIDDLE || !creative())) return false;
        if (heldItem != null) {
            dragItem = heldItem;
            dragButton = button;
            pressedSlot = selection.key;
            if ((selection.item == null || canStack(selection.item, dragItem)) && (selection.item == null || selection.item.count() < capacity(dragItem))) {
                dragSlots.put(selection.key, selection.item);
            }
            return true;
        }
        boolean handled = button == ReMouseButton.LEFT ? handleLeftClick(selection) : handleRightClick(selection);
        flushPendingUpdatesIfReady();
        return handled;
    }

    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        if (!visible || !canManipulateInventory() || dragItem == null || event.button() != dragButton) return false;
        admitCurrentInventory();
        if (!canManipulateInventory() || dragItem == null || event.button() != dragButton) return false;
        SlotSelection selection = findSelection(event.x(), event.y());
        if (selection == null || selection.commandSlot == null || dragSlots.containsKey(selection.key)) return true;
        if (selection.item != null && (!canStack(selection.item, dragItem) || selection.item.count() >= capacity(dragItem))) return true;
        if (dragButton != ReMouseButton.MIDDLE && dragSlots.size() >= dragItem.count()) return true;
        dragSlots.put(selection.key, selection.item);
        dragging = true;
        previewDrag();
        return true;
    }

    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        if (recovery.isVisible() && dispatchMouseReleased(recovery, event)) return true;
        if (dragItem == null || event.button() != dragButton) return false;
        admitCurrentInventory();
        if (dragItem == null || event.button() != dragButton) return false;
        if ((dragging || dragButton == ReMouseButton.MIDDLE) && !dragSlots.isEmpty()) {
            previewDrag();
            for (String key : dragSlots.keySet()) sendSlotUpdate(resolveCommandSlotByKey(key), resolveItemByKey(key));
        } else {
            heldItem = dragItem;
            PlayerItem slotItem = resolveItemByKey(pressedSlot);
            SlotSelection selection = new SlotSelection(pressedSlot, slotItem, resolveCommandSlotByKey(pressedSlot));
            if (dragButton == ReMouseButton.LEFT) handleLeftClick(selection);
            else handleRightClick(selection);
        }
        clearDrag();
        flushPendingUpdatesIfReady();
        return true;
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (!visible || !canManipulateInventory() || dragItem != null || event.repeat()) return false;
        admitCurrentInventory();
        if (!canManipulateInventory()) return false;
        if (event.key() == ReKey.Q && heldItem != null) {
            if (!dropAvailable()) return true;
            dropCursor(event.modifiers().control() ? heldItem.count() : 1);
            flushPendingUpdatesIfReady();
            return true;
        }
        if (heldItem != null) return false;
        SlotSelection selection = findSelection(lastMouseX, lastMouseY);
        if (selection == null || selection.commandSlot == null) return false;
        if (event.key() == ReKey.Q) {
            if (selection.item == null) return false;
            if (!dropAvailable()) return true;
            int count = event.modifiers().control() ? selection.item.count() : 1;
            queueDrop(copyItem(selection.item, count));
            writeSlot(selection.key, copyItem(selection.item, selection.item.count() - count));
            markInteraction();
            flushPendingUpdatesIfReady();
            return true;
        }
        String target = switch (event.key()) {
            case DIGIT_1 -> "hotbar_0";
            case DIGIT_2 -> "hotbar_1";
            case DIGIT_3 -> "hotbar_2";
            case DIGIT_4 -> "hotbar_3";
            case DIGIT_5 -> "hotbar_4";
            case DIGIT_6 -> "hotbar_5";
            case DIGIT_7 -> "hotbar_6";
            case DIGIT_8 -> "hotbar_7";
            case DIGIT_9 -> "hotbar_8";
            case F -> "offhand";
            default -> null;
        };
        if (target == null || target.equals(selection.key)) return false;
        PlayerItem other = resolveItemByKey(target);
        if (other != null && other.count() > capacity(other)) return true;
        writeSlot(selection.key, other);
        writeSlot(target, selection.item);
        markInteraction();
        flushPendingUpdatesIfReady();
        return true;
    }

    private void clearDrag() {
        dragItem = null;
        dragButton = null;
        pressedSlot = null;
        dragging = false;
        dragSlots.clear();
    }

    private void cancelDrag() {
        for (Map.Entry<String, PlayerItem> entry : dragSlots.entrySet()) setSlotItem(entry.getKey(), entry.getValue());
        heldItem = dragItem;
        clearDrag();
    }

    private boolean creative() { return sourceData != null && "creative".equalsIgnoreCase(sourceData.gameMode()); }

    private void previewDrag() {
        if (dragItem == null || dragSlots.isEmpty()) return;
        int each = dragButton == ReMouseButton.RIGHT ? 1 : dragItem.count() / dragSlots.size();
        int remaining = dragItem.count();
        for (Map.Entry<String, PlayerItem> entry : dragSlots.entrySet()) {
            PlayerItem original = entry.getValue();
            int count = original == null ? 0 : original.count();
            int transfer = dragButton == ReMouseButton.MIDDLE ? capacity(dragItem) - count
                    : Math.min(remaining, Math.min(each, capacity(dragItem) - count));
            setSlotItem(entry.getKey(), copyItem(dragItem, count + transfer));
            if (dragButton != ReMouseButton.MIDDLE) remaining -= transfer;
        }
        heldItem = remaining > 0 ? copyItem(dragItem, remaining) : null;
    }

    private void drawInventory(IDrawContext ctx, int mouseX, int mouseY) {
        MinecraftGameAssets gameAssets = getGameAssets();
        int availableW = Math.max(1, getWidth());
        int availableH = Math.max(1, getHeight());
        int bgW = INV_TEXTURE_WIDTH;
        int bgH = INV_TEXTURE_HEIGHT;
        int visibleW = Math.max(1, Math.min(bgW, INV_TEXTURE_WIDTH - INV_TRIM_RIGHT));
        int visibleH = Math.max(1, Math.min(bgH, INV_TEXTURE_HEIGHT - INV_TRIM_BOTTOM));
        float scale = 1f;
        int renderedW = Math.max(1, Math.round(visibleW * scale));
        int renderedH = Math.max(1, Math.round(visibleH * scale));
        int centerX = getX() + availableW / 2;
        int centerY = getY() + availableH / 2;
        int baseX = centerX - renderedW / 2;
        int baseY = centerY - renderedH / 2;
        lastBaseX = baseX;
        lastBaseY = baseY;
        lastScale = scale;
        lastVisibleW = renderedW;
        lastVisibleH = renderedH;

        boolean resident = settled();
        paintBackground(ctx, gameAssets, resident);

        if (playerPreviewVisible) {
            PlayerPreview preview = playerPreview();
            renderPlayer(ctx, preview.x(), preview.y(), preview.width(), preview.height(), mouseX, mouseY, preview.scale());
        }

        paintSlots(ctx, baseX, baseY, scale, resident);
        drawItemMoves(ctx);

    }

    private void drawEnderChest(IDrawContext ctx, int mouseX, int mouseY) {
        MinecraftGameAssets gameAssets = getGameAssets();
        int availableW = Math.max(1, getWidth());
        int availableH = Math.max(1, getHeight());
        int rows = 3;
        int topHeight = CHEST_GUI_TOP_MARGIN + rows * SLOT_SIZE;
        int centerX = getX() + availableW / 2;
        int centerY = getY() + availableH / 2;
        int baseX = centerX - CHEST_GUI_TEXTURE_WIDTH / 2;
        int baseY = centerY - (topHeight + CHEST_GUI_PLAYER_INV_HEIGHT) / 2;
        lastBaseX = baseX;
        lastBaseY = baseY;
        lastGuiWidth = CHEST_GUI_TEXTURE_WIDTH;
        lastGuiHeight = topHeight + CHEST_GUI_PLAYER_INV_HEIGHT;

        boolean resident = settled();
        paintBackground(ctx, gameAssets, resident);
        paintSlots(ctx, baseX, baseY, 1f, resident);
        drawItemMoves(ctx);

    }

    private boolean settled() {
        return !isInteractionActive() && inFlightSlots.isEmpty() && failedSlots.isEmpty() && !recovery.isVisible() && !itemMoves.moving();
    }

    private void paintBackground(IDrawContext context, MinecraftGameAssets assets, boolean resident) {
        if (!resident) {
            drawBackground(context, assets);
            return;
        }
        long revision = assets.revision();
        boolean available = assets.supportsSprites();
        if (!backgroundKnown || backgroundAssets != assets || backgroundRevision != revision || backgroundAvailable != available
                || backgroundMasked != playerPreviewMasked || backgroundWidth != getWidth() || backgroundHeight != getHeight()
                || backgroundX != getX() || backgroundY != getY()) {
            backgroundKnown = true;
            backgroundAssets = assets;
            backgroundRevision = revision;
            backgroundAvailable = available;
            backgroundMasked = playerPreviewMasked;
            backgroundWidth = getWidth();
            backgroundHeight = getHeight();
            backgroundX = getX();
            backgroundY = getY();
            backgroundStamp++;
        }
        backgroundPaint.prepare(context, backgroundStamp, getX(), getY(), getWidth(), getHeight(), paint -> drawBackground(paint, assets));
        context.drawFragment(backgroundPaint, getX(), getY());
    }

    private void drawBackground(IDrawContext ctx, MinecraftGameAssets gameAssets) {
        int baseX = lastBaseX;
        int baseY = lastBaseY;
        if (mode == Mode.ENDER_CHEST) {
            MinecraftAssetReference backgroundReference = gameAssets.containerTexture("generic_54.png");
            int topHeight = CHEST_GUI_TOP_MARGIN + 3 * SLOT_SIZE;
            if (gameAssets.exists(backgroundReference) || gameAssets.pending(backgroundReference)) {
                drawMinecraftTexture(ctx, gameAssets, backgroundReference, baseX, baseY, CHEST_GUI_TEXTURE_WIDTH, topHeight, 0, 0, CHEST_GUI_TEXTURE_WIDTH, topHeight);
                drawMinecraftTexture(ctx, gameAssets, backgroundReference, baseX, baseY + topHeight, CHEST_GUI_TEXTURE_WIDTH, CHEST_GUI_PLAYER_INV_HEIGHT, 0, CHEST_GUI_BOTTOM_TEXTURE_Y, CHEST_GUI_TEXTURE_WIDTH, CHEST_GUI_PLAYER_INV_HEIGHT);
            }

        } else {
            MinecraftAssetReference backgroundReference = gameAssets.containerTexture("inventory.png");
            int renderedW = lastVisibleW;
            int renderedH = lastVisibleH;
            int bgW = INV_TEXTURE_WIDTH;
            int bgH = INV_TEXTURE_HEIGHT;
            float scale = lastScale;
            if (gameAssets.exists(backgroundReference) || gameAssets.pending(backgroundReference)) {
                float clipX = ctx.scissorFollowsMatrices() ? 0 : renderX() - getX();
                float clipY = ctx.scissorFollowsMatrices() ? 0 : renderY() - getY();
                ctx.pushScissorState();
                try {
                    ctx.enableScissor(baseX + clipX, baseY + clipY, baseX + renderedW + clipX, baseY + renderedH + clipY);
                    if (playerPreviewMasked) {
                        drawInventoryRegion(ctx, gameAssets, backgroundReference, baseX, baseY, 0, 0, 176, 8);
                        drawInventoryRegion(ctx, gameAssets, backgroundReference, baseX, baseY, 0, 8, 26, 70);
                        drawInventoryRegion(ctx, gameAssets, backgroundReference, baseX, baseY, 75, 8, 101, 70);
                        drawInventoryRegion(ctx, gameAssets, backgroundReference, baseX, baseY, 0, 78, 176, 88);
                    } else {
                        drawMinecraftTexture(ctx, gameAssets, backgroundReference, baseX, baseY, Math.round(bgW * scale), Math.round(bgH * scale), 0, 0, bgW, bgH);
                    }
                } finally {
                    ctx.popScissorState();
                }
            }

        }
    }

    private void paintSlots(IDrawContext context, int baseX, int baseY, float scale, boolean resident) {
        if (!resident) {
            slotsKnown = false;
            drawSlots(context, baseX, baseY, scale, false);
            return;
        }
        Accent accent = ThemeManager.getAccent("nice");
        int color = accent == null ? 0xFF7ED957 : accent.getAccentColor();
        boolean changed = !slotsKnown || !Objects.equals(slotSearch, searchQuery) || slotAccent != color
                || slotX != getX() || slotY != getY() || slotWidth != getWidth() || slotHeight != getHeight();
        int count = mode == Mode.ENDER_CHEST ? 63 : 45;
        for (int index = 0; index < count; index++) {
            int slot = slotNumber(index);
            PlayerItem item = slotItem(slot);
            MinecraftRenderItem rendered = toRenderItem(item);
            if (slotItems[index] != item || slotRenderItems[index] != rendered) {
                changed = true;
                slotItems[index] = item;
                slotRenderItems[index] = rendered;
            }
        }
        if (changed) {
            slotsKnown = true;
            slotSearch = searchQuery;
            slotAccent = color;
            slotX = getX();
            slotY = getY();
            slotWidth = getWidth();
            slotHeight = getHeight();
            slotStamp++;
        }
        slotPaint.prepare(context, slotStamp, getX(), getY(), getWidth(), getHeight(), paint -> drawSlots(paint, baseX, baseY, scale, true));
        context.drawFragment(slotPaint, getX(), getY());
    }

    private int slotNumber(int index) {
        if (mode == Mode.ENDER_CHEST) return index < 27 ? 1000 + index : index < 54 ? index - 18 : index - 54;
        if (index < 27) return 9 + index;
        if (index < 36) return index - 27;
        if (index < 40) return 139 - index;
        return index == 40 ? 104 : index + 39;
    }

    private int slotIndex(int slot) {
        if (mode == Mode.ENDER_CHEST) return slot >= 1000 ? slot - 1000 : slot >= 9 ? slot + 18 : slot + 54;
        if (slot >= 100 && slot <= 103) return 139 - slot;
        if (slot == 104) return 40;
        if (slot >= 80) return slot - 39;
        return slot >= 9 ? slot - 9 : slot + 27;
    }

    private PlayerItem slotItem(int slot) {
        if (slot >= 1000) return enderItems.get(slot - 1000);
        if (slot >= 100 && slot <= 103) return armor[slot - 100];
        return slot == 104 ? offhand : inventory.get(slot);
    }

    private void drawSlots(IDrawContext ctx, int baseX, int baseY, float scale, boolean resident) {
        if (mode == Mode.ENDER_CHEST) {
            int rows = 3;
            int gridX = CHEST_GUI_SIDE_MARGIN;
            int gridY = CHEST_GUI_TOP_MARGIN;
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 9; col++) {
                    int slotIndex = row * 9 + col;
                    paintSlot(ctx, resident, 1000 + slotIndex, enderItems.get(slotIndex), baseX, baseY, gridX + col * SLOT_SIZE, gridY + row * SLOT_SIZE, 1f);
                }
            }

            int playerInvY = CHEST_GUI_TOP_MARGIN + rows * SLOT_SIZE + CHEST_GUI_PLAYER_INV_OFFSET;
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 9; col++) {
                    int slotIndex = 9 + row * 9 + col;
                    paintSlot(ctx, resident, slotIndex, inventory.get(slotIndex), baseX, baseY, gridX + col * SLOT_SIZE, playerInvY + row * SLOT_SIZE, 1f);
                }
            }

            int hotbarY = CHEST_GUI_TOP_MARGIN + rows * SLOT_SIZE + CHEST_GUI_HOTBAR_OFFSET;
            for (int col = 0; col < 9; col++) {
                paintSlot(ctx, resident, col, inventory.get(col), baseX, baseY, gridX + col * SLOT_SIZE, hotbarY, 1f);
            }
        } else {
            for (int row = 0; row < 3; row++) {
                for (int col = 0; col < 9; col++) {
                    int slotIndex = 9 + row * 9 + col;
                    int packed = slotPositions.getOrDefault("inv_" + slotIndex, pack(0, 0));
                    paintSlot(ctx, resident, slotIndex, inventory.get(slotIndex), baseX, baseY, unpackX(packed), unpackY(packed), scale);
                }
            }

            for (int col = 0; col < 9; col++) {
                int packed = slotPositions.getOrDefault("hotbar_" + col, pack(0, 0));
                paintSlot(ctx, resident, col, inventory.get(col), baseX, baseY, unpackX(packed), unpackY(packed), scale);
            }

            int helmet = slotPositions.getOrDefault("helmet", pack(0, 0));
            int chest = slotPositions.getOrDefault("chest", pack(0, 0));
            int legs = slotPositions.getOrDefault("legs", pack(0, 0));
            int boots = slotPositions.getOrDefault("boots", pack(0, 0));
            paintSlot(ctx, resident, 103, armor[3], baseX, baseY, unpackX(helmet), unpackY(helmet), scale);
            paintSlot(ctx, resident, 102, armor[2], baseX, baseY, unpackX(chest), unpackY(chest), scale);
            paintSlot(ctx, resident, 101, armor[1], baseX, baseY, unpackX(legs), unpackY(legs), scale);
            paintSlot(ctx, resident, 100, armor[0], baseX, baseY, unpackX(boots), unpackY(boots), scale);

            int offhandPacked = slotPositions.getOrDefault("offhand", pack(0, 0));
            paintSlot(ctx, resident, 104, offhand, baseX, baseY, unpackX(offhandPacked), unpackY(offhandPacked), scale);

            int craft0 = slotPositions.getOrDefault("craft_0", pack(0, 0));
            int craft1 = slotPositions.getOrDefault("craft_1", pack(0, 0));
            int craft2 = slotPositions.getOrDefault("craft_2", pack(0, 0));
            int craft3 = slotPositions.getOrDefault("craft_3", pack(0, 0));
            paintSlot(ctx, resident, 80, inventory.get(CRAFT_SLOT_0), baseX, baseY, unpackX(craft0), unpackY(craft0), scale);
            paintSlot(ctx, resident, 81, inventory.get(CRAFT_SLOT_1), baseX, baseY, unpackX(craft1), unpackY(craft1), scale);
            paintSlot(ctx, resident, 82, inventory.get(CRAFT_SLOT_2), baseX, baseY, unpackX(craft2), unpackY(craft2), scale);
            paintSlot(ctx, resident, 83, inventory.get(CRAFT_SLOT_3), baseX, baseY, unpackX(craft3), unpackY(craft3), scale);
        }
    }

    private void paintSlot(IDrawContext context, boolean resident, int slot, PlayerItem item, int baseX, int baseY, int x, int y, float scale) {
        if (!resident) {
            drawSlot(context, slot, item, baseX, baseY, x, y, scale);
            return;
        }
        int index = slotIndex(slot);
        drawItem(context, slotItems[index], slotRenderItems[index], baseX, baseY, x, y, scale);
    }

    private void clearPaint() {
        backgroundPaint.clear();
        slotPaint.clear();
        backgroundKnown = false;
        slotsKnown = false;
        backgroundAssets = null;
        slotSearch = null;
        Arrays.fill(slotItems, null);
        Arrays.fill(slotRenderItems, null);
    }

    private void drawHeldItem(IDrawContext ctx, int mouseX, int mouseY) {
        if (heldItem == null) {
            return;
        }
        MinecraftRenderItem renderItem = toRenderItem(heldItem);
        if (renderItem != null) {
            ctx.drawItem(renderItem, mouseX - 8, mouseY - 8, 0);
        }
        if (heldItem.count() > 1) {
            String text = String.valueOf(heldItem.count());
            int textW = TextRenderer.tr.getWidth(text);
            ctx.drawText(text, mouseX + 8 - textW, mouseY + 1, 0xFFFFFFFF, true);
        }
    }

    private Map<Integer, PlayerItem> visibleItems() {
        Map<Integer, PlayerItem> items = new LinkedHashMap<>();
        for (int slot = 0; slot < 36; slot++) {
            PlayerItem item = inventory.get(slot);
            if (item != null) items.put(slot, item);
        }
        if (mode == Mode.ENDER_CHEST) {
            for (int slot = 0; slot < 27; slot++) {
                PlayerItem item = enderItems.get(slot);
                if (item != null) items.put(1000 + slot, item);
            }
        } else {
            for (int slot = 0; slot < armor.length; slot++) if (armor[slot] != null) items.put(100 + slot, armor[slot]);
            if (offhand != null) items.put(104, offhand);
            for (int slot = CRAFT_SLOT_0; slot <= CRAFT_SLOT_3; slot++) {
                PlayerItem item = inventory.get(slot);
                if (item != null) items.put(slot, item);
            }
        }
        return items;
    }

    private PlayerItemMoves.Point itemPosition(int slot) {
        if (mode == Mode.ENDER_CHEST) {
            int x;
            int y;
            if (slot >= 1000 && slot < 1027) {
                int index = slot - 1000;
                x = CHEST_GUI_SIDE_MARGIN + index % 9 * SLOT_SIZE;
                y = CHEST_GUI_TOP_MARGIN + index / 9 * SLOT_SIZE;
            } else if (slot >= 9 && slot < 36) {
                x = CHEST_GUI_SIDE_MARGIN + (slot - 9) % 9 * SLOT_SIZE;
                y = CHEST_GUI_TOP_MARGIN + 3 * SLOT_SIZE + CHEST_GUI_PLAYER_INV_OFFSET + (slot - 9) / 9 * SLOT_SIZE;
            } else if (slot >= 0 && slot < 9) {
                x = CHEST_GUI_SIDE_MARGIN + slot * SLOT_SIZE;
                y = CHEST_GUI_TOP_MARGIN + 3 * SLOT_SIZE + CHEST_GUI_HOTBAR_OFFSET;
            } else return null;
            return new PlayerItemMoves.Point(lastBaseX + x, lastBaseY + y);
        }
        String key = slot >= 0 && slot < 9 ? "hotbar_" + slot : slot >= 9 && slot < 36 ? "inv_" + slot : switch (slot) {
            case 100 -> "boots";
            case 101 -> "legs";
            case 102 -> "chest";
            case 103 -> "helmet";
            case 104 -> "offhand";
            case CRAFT_SLOT_0 -> "craft_0";
            case CRAFT_SLOT_1 -> "craft_1";
            case CRAFT_SLOT_2 -> "craft_2";
            case CRAFT_SLOT_3 -> "craft_3";
            default -> null;
        };
        Integer packed = key == null ? null : slotPositions.get(key);
        return packed == null ? null : new PlayerItemMoves.Point(lastBaseX + Math.round(unpackX(packed) * lastScale), lastBaseY + Math.round(unpackY(packed) * lastScale));
    }

    private void drawItemMoves(IDrawContext context) {
        float scale = mode == Mode.ENDER_CHEST ? 1f : lastScale;
        itemMoves.draw(this::itemPosition, (item, x, y) -> {
            context.getMatrices().push();
            try {
                context.getMatrices().translate(x, y, 0);
                drawItem(context, item, 0, 0, 0, 0, scale);
            } finally {
                context.getMatrices().pop();
            }
        });
    }

    private void drawSlot(IDrawContext context, int slot, PlayerItem item, int baseX, int baseY, int slotX, int slotY, float scale) {
        drawItem(context, itemMoves.display(slot, item), baseX, baseY, slotX, slotY, scale);
        String command = COMMAND_SLOTS.get(slot);
        boolean pending = pendingUpdates.containsKey(command) || inFlightSlots.contains(command);
        boolean failed = failedSlots.contains(command);
        if (!pending && !failed) return;
        int left = baseX + Math.round(slotX * scale);
        int top = baseY + Math.round(slotY * scale);
        int size = Math.round(SLOT_SIZE * scale);
        int color = failed ? 0xCCE46D65 : 0xBBD9B65B;
        context.fill(left + 1, top + size - 1, left + size - 1, top + size, color);
        if (failed) {
            context.fill(left, top, left + 1, top + size, color);
            context.fill(left + size - 1, top, left + size, top + size, color);
        }
    }

    private static Map<Integer, String> commandSlots() {
        Map<Integer, String> slots = new HashMap<>();
        for (int slot = 0; slot < 36; slot++) slots.put(slot, slot < 9 ? "hotbar." + slot : "inventory." + (slot - 9));
        for (int slot = 0; slot < 27; slot++) slots.put(1000 + slot, "enderchest." + slot);
        slots.put(100, "armor.feet");
        slots.put(101, "armor.legs");
        slots.put(102, "armor.chest");
        slots.put(103, "armor.head");
        slots.put(104, "weapon.offhand");
        return Map.copyOf(slots);
    }

    private void drawItem(IDrawContext ctx, PlayerItem item, int baseX, int baseY, int slotX, int slotY, float scale) {
        if (item == null || item.id() == null || item.id().isBlank() || "minecraft:air".equalsIgnoreCase(item.id())) {
            return;
        }
        drawItem(ctx, item, toRenderItem(item), baseX, baseY, slotX, slotY, scale);
    }

    private void drawItem(IDrawContext ctx, PlayerItem item, MinecraftRenderItem renderItem, int baseX, int baseY, int slotX, int slotY, float scale) {
        if (item == null || item.id() == null || item.id().isBlank() || "minecraft:air".equalsIgnoreCase(item.id())) return;
        int slotSize = Math.round(SLOT_SIZE * scale);
        int iconSize = Math.max(8, Math.round(ICON_SIZE * scale));
        int left = baseX + Math.round(slotX * scale);
        int top = baseY + Math.round(slotY * scale);
        int iconX = left + (slotSize - iconSize) / 2;
        int iconY = top + (slotSize - iconSize) / 2;
        if (renderItem != null) {
            ctx.drawItem(renderItem, iconX, iconY, 0);
        }
        if (item.count() > 1) {
            String text = String.valueOf(item.count());
            int textW = TextRenderer.tr.getWidth(text);
            int textX = left + slotSize - textW - 1;
            int textY = top + slotSize - 8;
            ctx.drawText(text, textX, textY, 0xFFFFFFFF, true);
        }
        drawSearchOverlay(ctx, item, left, top, slotSize);
    }

    private void drawSearchOverlay(IDrawContext ctx, PlayerItem item, int left, int top, int slotSize) {
        if (searchQuery == null || searchQuery.isBlank()) {
            return;
        }
        if (matchesSearch(item)) {
            Accent accent = ThemeManager.getAccent("nice");
            int color = accent != null ? accent.getAccentColor() : 0xFF7ED957;
            ctx.fill(left, top, left + slotSize, top + 1, color);
            ctx.fill(left, top + slotSize - 1, left + slotSize, top + slotSize, color);
            ctx.fill(left, top, left + 1, top + slotSize, color);
            ctx.fill(left + slotSize - 1, top, left + slotSize, top + slotSize, color);
            return;
        }
        ctx.fill(left + 1, top + 1, left + slotSize - 1, top + slotSize - 1, SEARCH_DIM_COLOR);
    }

    private void drawHoveredItemTooltip(IDrawContext context) {
        if (heldItem != null) {
            return;
        }
        SlotSelection selection = findSelection(lastMouseX, lastMouseY);
        if (selection == null || selection.item == null) {
            return;
        }
        MinecraftRenderItem renderItem = toRenderItem(selection.item);
        MinecraftTooltip fallback = buildItemFallbackTooltip(selection.item);
        int screenWidth = getWidth();
        int screenHeight = getHeight();
        Screen screen = ScreenManager.getInstance().getCurrentScreen();
        if (screen != null) {
            screenWidth = screen.getWidth();
            screenHeight = screen.getHeight();
        }
        if (renderItem != null) {
            context.pushScissorState();
            context.clearScissor();
            context.drawMinecraftItemTooltip(renderItem, fallback, lastMouseX, lastMouseY, screenWidth, screenHeight);
            context.popScissorState();
            return;
        }
        context.pushScissorState();
        context.clearScissor();
        context.drawMinecraftTooltip(fallback, lastMouseX, lastMouseY, screenWidth, screenHeight);
        context.popScissorState();
    }

    private MinecraftTooltip buildItemFallbackTooltip(PlayerItem item) {
        MinecraftRenderItem rendered = toRenderItem(item);
        String title = rendered != null && rendered.name() != null && !rendered.name().isBlank()
            ? rendered.name() : formatLabel(item != null ? item.id() : null);
        if (title.isBlank()) {
            title = "Item";
        }
        return MinecraftTooltip.of(MinecraftTextComponents.fromValue(title));
    }

    private boolean matchesSearch(PlayerItem item) {
        if (searchQuery == null || searchQuery.isBlank()) {
            return true;
        }
        if (item == null || item.id() == null || item.id().isBlank() || "minecraft:air".equalsIgnoreCase(item.id())) {
            return false;
        }
        String query = searchQuery.trim();
        String lowered = query.toLowerCase(Locale.ROOT);
        String raw = item.id().toLowerCase(Locale.ROOT);
        String label = formatLabel(item.id()).toLowerCase(Locale.ROOT);
        return raw.contains(lowered) || label.contains(lowered) || SearchUtils.isFuzzyMatch(label, query) || SearchUtils.isFuzzyMatch(raw, query);
    }

    private void initSlotPositions() {
        slotPositions.put("helmet", pack(ARMOR_OFFSET_X, ARMOR_OFFSET_Y));
        slotPositions.put("chest", pack(ARMOR_OFFSET_X, ARMOR_OFFSET_Y + SLOT_SIZE));
        slotPositions.put("legs", pack(ARMOR_OFFSET_X, ARMOR_OFFSET_Y + SLOT_SIZE * 2));
        slotPositions.put("boots", pack(ARMOR_OFFSET_X, ARMOR_OFFSET_Y + SLOT_SIZE * 3));
        slotPositions.put("offhand", pack(OFFHAND_OFFSET_X, OFFHAND_OFFSET_Y));
        slotPositions.put("craft_0", pack(CRAFT_OFFSET_X, CRAFT_OFFSET_Y));
        slotPositions.put("craft_1", pack(CRAFT_OFFSET_X + SLOT_SIZE, CRAFT_OFFSET_Y));
        slotPositions.put("craft_2", pack(CRAFT_OFFSET_X, CRAFT_OFFSET_Y + SLOT_SIZE));
        slotPositions.put("craft_3", pack(CRAFT_OFFSET_X + SLOT_SIZE, CRAFT_OFFSET_Y + SLOT_SIZE));
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                int slotIndex = 9 + row * 9 + col;
                slotPositions.put("inv_" + slotIndex, pack(INV_OFFSET_X + col * SLOT_SIZE, INV_OFFSET_Y + row * SLOT_SIZE));
            }
        }
        for (int col = 0; col < 9; col++) {
            slotPositions.put("hotbar_" + col, pack(HOTBAR_OFFSET_X + col * SLOT_SIZE, HOTBAR_OFFSET_Y));
        }
    }

    private void mapArmor(Iterable<PlayerItem> items) {
        int nextIndex = 0;
        for (PlayerItem item : items) {
            if (item == null) {
                continue;
            }
            int slot = item.slot();
            int index = -1;
            if (slot >= 0 && slot <= 3) {
                index = slot;
            } else if (slot >= 100 && slot <= 103) {
                index = slot - 100;
            }
            if (index < 0) {
                while (nextIndex < armor.length && armor[nextIndex] != null) {
                    nextIndex++;
                }
                index = nextIndex < armor.length ? nextIndex : -1;
            }
            if (index >= 0 && index < armor.length) {
                armor[index] = item;
            }
        }
    }

    private int pack(int x, int y) {
        return (x << 16) | (y & 0xFFFF);
    }

    private int unpackX(int packed) {
        return (packed >> 16) & 0xFFFF;
    }

    private int unpackY(int packed) {
        return packed & 0xFFFF;
    }

    private boolean handleLeftClick(SlotSelection selection) {
        PlayerItem slotItem = selection.item;
        if (heldItem == null) {
            if (slotItem == null) {
                return false;
            }
            heldItem = copyItem(slotItem, slotItem.count());
            setSlotItem(selection.key, null);
            sendSlotUpdate(selection.commandSlot, null);
            return true;
        }
        int limit = capacity(heldItem);
        if (slotItem == null) {
            int transfer = Math.min(limit, heldItem.count());
            writeSlot(selection.key, copyItem(heldItem, transfer));
            heldItem = heldItem.count() > transfer ? copyItem(heldItem, heldItem.count() - transfer) : null;
            return true;
        }
        if (canStack(slotItem, heldItem)) {
            int transfer = Math.min(limit - slotItem.count(), heldItem.count());
            if (transfer <= 0) {
                return false;
            }
            PlayerItem updatedSlot = copyItem(slotItem, slotItem.count() + transfer);
            setSlotItem(selection.key, updatedSlot);
            sendSlotUpdate(selection.commandSlot, updatedSlot);
            int remain = heldItem.count() - transfer;
            heldItem = remain > 0 ? copyItem(heldItem, remain) : null;
            return true;
        }
        if (heldItem.count() > limit) return false;
        PlayerItem oldSlot = copyItem(slotItem, slotItem.count());
        setSlotItem(selection.key, copyItem(heldItem, heldItem.count()));
        sendSlotUpdate(selection.commandSlot, heldItem);
        heldItem = oldSlot;
        return true;
    }

    private boolean handleRightClick(SlotSelection selection) {
        PlayerItem slotItem = selection.item;
        if (heldItem == null) {
            if (slotItem == null) {
                return false;
            }
            int take = (slotItem.count() + 1) / 2;
            int remain = slotItem.count() - take;
            heldItem = copyItem(slotItem, take);
            PlayerItem updated = remain > 0 ? copyItem(slotItem, remain) : null;
            setSlotItem(selection.key, updated);
            sendSlotUpdate(selection.commandSlot, updated);
            return true;
        }
        if (slotItem != null && !canStack(slotItem, heldItem)) return handleLeftClick(selection);
        return placeOne(selection);
    }

    private boolean placeOne(SlotSelection selection) {
        if (heldItem == null || heldItem.count() <= 0) {
            return false;
        }
        PlayerItem slotItem = selection.item;
        if (slotItem == null) {
            PlayerItem placed = copyItem(heldItem, 1);
            setSlotItem(selection.key, placed);
            sendSlotUpdate(selection.commandSlot, placed);
            heldItem = heldItem.count() > 1 ? copyItem(heldItem, heldItem.count() - 1) : null;
            return true;
        }
        if (!canStack(slotItem, heldItem) || slotItem.count() >= capacity(heldItem)) {
            return false;
        }
        PlayerItem updatedSlot = copyItem(slotItem, slotItem.count() + 1);
        setSlotItem(selection.key, updatedSlot);
        sendSlotUpdate(selection.commandSlot, updatedSlot);
        heldItem = heldItem.count() > 1 ? copyItem(heldItem, heldItem.count() - 1) : null;
        return true;
    }

    private boolean handleDoubleClick(SlotSelection selection) {
        PlayerItem template = heldItem != null ? heldItem : selection.item;
        if (template == null) {
            return false;
        }
        int total = heldItem != null ? heldItem.count() : 0;
        for (String key : getGatherOrder()) {
            String commandSlot = resolveCommandSlotByKey(key);
            if (commandSlot == null) {
                continue;
            }
            PlayerItem slotItem = resolveItemByKey(key);
            if (!canStack(slotItem, template)) {
                continue;
            }
            if (total >= template.maxStackSize()) {
                break;
            }
            int take = Math.min(slotItem.count(), template.maxStackSize() - total);
            if (take <= 0) {
                continue;
            }
            total += take;
            heldItem = copyItem(template, total);
            int remain = slotItem.count() - take;
            PlayerItem updated = remain > 0 ? copyItem(slotItem, remain) : null;
            setSlotItem(key, updated);
            sendSlotUpdate(commandSlot, updated);
        }
        return heldItem != null;
    }

    private Iterable<String> getGatherOrder() {
        if (mode == Mode.ENDER_CHEST) {
            LinkedHashMap<String, Boolean> keys = new LinkedHashMap<>();
            for (int slotIndex = 0; slotIndex < 27; slotIndex++) {
                keys.put("ender_" + slotIndex, Boolean.TRUE);
            }
            for (int slotIndex = 9; slotIndex < 36; slotIndex++) {
                keys.put("inv_" + slotIndex, Boolean.TRUE);
            }
            for (int slotIndex = 0; slotIndex < 9; slotIndex++) {
                keys.put("hotbar_" + slotIndex, Boolean.TRUE);
            }
            return keys.keySet();
        }
        return slotPositions.keySet();
    }

    private void setSlotItem(String key, PlayerItem item) {
        sourceRevision = -1L;
        if (key.startsWith("ender_")) {
            int slot = parseIntSafe(key.substring("ender_".length()), -1);
            if (slot >= 0) {
                if (item == null) {
                    enderItems.remove(slot);
                } else {
                    enderItems.put(slot, item);
                }
            }
            return;
        }
        if (key.startsWith("inv_")) {
            int slot = parseIntSafe(key.substring("inv_".length()), -1);
            if (slot >= 0) {
                if (item == null) {
                    inventory.remove(slot);
                } else {
                    inventory.put(slot, item);
                }
            }
            return;
        }
        if (key.startsWith("hotbar_")) {
            int slot = parseIntSafe(key.substring("hotbar_".length()), -1);
            if (slot >= 0) {
                if (item == null) {
                    inventory.remove(slot);
                } else {
                    inventory.put(slot, item);
                }
            }
            return;
        }
        switch (key) {
            case "helmet" -> armor[3] = item;
            case "chest" -> armor[2] = item;
            case "legs" -> armor[1] = item;
            case "boots" -> armor[0] = item;
            case "offhand" -> offhand = item;
        }
    }

    private void sendSlotUpdate(String commandSlot, PlayerItem item) {
        if (commandSlot == null || player == null || player.getName() == null || player.getName().isBlank()) {
            return;
        }
        if (pendingUpdates.isEmpty() && pendingDrops.isEmpty()) editRevision = admittedRevision;
        pendingUpdates.put(commandSlot, item == null ? null : copyItem(item, item.count()));
    }

    private void queueDrop(PlayerItem item) {
        if (pendingUpdates.isEmpty() && pendingDrops.isEmpty()) editRevision = admittedRevision;
        for (int index = 0; index < pendingDrops.size(); index++) {
            PlayerItem existing = pendingDrops.get(index);
            if (canStack(existing, item) && existing.count() + item.count() <= item.maxStackSize()) {
                pendingDrops.set(index, copyItem(existing, existing.count() + item.count()));
                return;
            }
        }
        pendingDrops.add(item);
    }

    private boolean dropAvailable() {
        if (controller.canDropInventoryItems()) return true;
        showRecovery("Update ReSync To Drop Items.");
        return false;
    }

    private void dropCursor(int count) {
        queueDrop(copyItem(heldItem, count));
        deleteCursor(count);
    }

    private void deleteCursor(int count) {
        heldItem = copyItem(heldItem, heldItem.count() - count);
        clearDrag();
    }

    boolean canStack(PlayerItem first, PlayerItem second) {
        return first != null && second != null && Objects.equals(first.id(), second.id()) && first.maxStackSize() == second.maxStackSize()
                && stackTag(first).equals(stackTag(second));
    }

    private Map<String, Object> stackTag(PlayerItem item) {
        if (stackTags.size() >= 256 && !stackTags.containsKey(item)) stackTags.clear();
        return stackTags.computeIfAbsent(item, value -> {
            Map<String, Object> tag = new LinkedHashMap<>(value.tag());
            tag.remove("amount");
            tag.remove("count");
            tag.remove("Count");
            tag.remove("slot");
            tag.remove("Slot");
            return tag;
        });
    }

    private PlayerItem copyItem(PlayerItem item, int count) {
        return item == null || count <= 0 ? null : new PlayerItem(item.id(), count, item.slot(), item.tag(), item.maxStackSize(), item.visual());
    }

    private int capacity(PlayerItem item) {
        return item == null ? 0 : item.maxStackSize();
    }

    String equipmentSlot(PlayerItem item) {
        if (item == null || item.id() == null) return null;
        String id = item.id();
        if (id.endsWith("_helmet") || id.endsWith("_head") || id.endsWith("_skull") || id.equals("minecraft:carved_pumpkin")) return "helmet";
        if (id.endsWith("_chestplate") || id.equals("minecraft:elytra")) return "chest";
        if (id.endsWith("_leggings")) return "legs";
        if (id.endsWith("_boots")) return "boots";
        if (id.equals("minecraft:shield")) return "offhand";
        return null;
    }

    private void writeSlot(String key, PlayerItem item) {
        setSlotItem(key, item);
        sendSlotUpdate(resolveCommandSlotByKey(key), item);
    }

    private boolean quickMoveAll(String source, PlayerItem template) {
        if (heldItem != null || template == null) return false;
        boolean handled = false;
        for (String key : getGatherOrder()) {
            boolean group = mode == Mode.ENDER_CHEST ? key.startsWith("ender_") == source.startsWith("ender_")
                    : source.startsWith("hotbar_") ? key.startsWith("hotbar_") : key.startsWith("inv_");
            PlayerItem item = resolveItemByKey(key);
            if (!group || !canStack(item, template)) continue;
            handled |= quickMove(new SlotSelection(key, item, resolveCommandSlotByKey(key)));
        }
        return handled;
    }

    private boolean quickMove(SlotSelection selection) {
        if (heldItem != null || selection.item == null) return false;
        PlayerItem item = selection.item;
        List<String> targets = new ArrayList<>();
        boolean ender = selection.key.startsWith("ender_");
        boolean storage = selection.key.startsWith("inv_") || selection.key.startsWith("hotbar_");
        if (mode == Mode.ENDER_CHEST && storage) {
            for (int slot = 0; slot < 27; slot++) targets.add("ender_" + slot);
        } else {
            String equipment = mode == Mode.INVENTORY && storage ? equipmentSlot(item) : null;
            if (equipment != null && resolveItemByKey(equipment) == null) {
                writeSlot(equipment, copyItem(item, 1));
                writeSlot(selection.key, copyItem(item, item.count() - 1));
                return true;
            }
            if (mode == Mode.ENDER_CHEST || !storage) {
                for (int slot = 9; slot < 36; slot++) targets.add("inv_" + slot);
                for (int slot = 0; slot < 9; slot++) targets.add("hotbar_" + slot);
                if (ender) Collections.reverse(targets);
            } else if (selection.key.startsWith("hotbar_")) {
                for (int slot = 9; slot < 36; slot++) targets.add("inv_" + slot);
            } else {
                for (int slot = 0; slot < 9; slot++) targets.add("hotbar_" + slot);
            }
        }
        int remaining = item.count();
        for (int pass = 0; pass < 2 && remaining > 0; pass++) {
            for (String key : targets) {
                PlayerItem current = resolveItemByKey(key);
                if (key.equals(selection.key) || (pass == 0 ? current == null || !canStack(current, item) : current != null)) continue;
                int count = current == null ? 0 : current.count();
                int transfer = Math.min(remaining, Math.max(0, capacity(item) - count));
                if (transfer == 0) continue;
                writeSlot(key, copyItem(item, count + transfer));
                remaining -= transfer;
                if (remaining == 0) break;
            }
        }
        if (remaining == item.count()) return false;
        writeSlot(selection.key, copyItem(item, remaining));
        return true;
    }

    private void flushPendingUpdatesIfReady() {
        if (closed || suspended || editInFlight || heldItem != null || dragItem != null || pendingUpdates.isEmpty() && pendingDrops.isEmpty()) return;
        admitCurrentInventory();
        if (closed || suspended || pendingUpdates.isEmpty() && pendingDrops.isEmpty()) return;
        Map<String, PlayerItem> edits = new LinkedHashMap<>(pendingUpdates);
        inFlightSlots.clear();
        inFlightSlots.addAll(edits.keySet());
        pendingUpdates.clear();
        List<PlayerItem> drops = List.copyOf(pendingDrops);
        pendingDrops.clear();
        UnifiedPlayer target = player;
        long ticket = targetGeneration;
        String owner = admittedOwner;
        long revision = editRevision;
        editRevision = -1;
        editInFlight = true;
        controller.editPlayerInventory(target, edits, drops, revision).whenComplete((result, error) -> ScreenManager.getInstance().execute(() -> {
            if (closed || suspended || ticket != targetGeneration) return;
            admitCurrentInventory();
            if (closed || suspended || ticket != targetGeneration || !Objects.equals(owner, admittedOwner)) return;
            editInFlight = false;
            if (error != null || result == null || !result.success() || result.authoritativeData() == null || result.revision() < 0L) {
                rejectEdit(result, error);
                return;
            }
            inFlightSlots.clear();
            clearRecovery();
            PlayerData authoritative = result.revision() >= admittedRevision ? result.authoritativeData() : sourceData;
            if (result.revision() >= admittedRevision && (!Objects.equals(deferredOwner, owner) || result.revision() > deferredRevision)) {
                deferredData = result.authoritativeData();
                deferredRevision = result.revision();
                deferredOwner = owner;
            }
            admittedRevision = Math.max(admittedRevision, result.revision());
            if (!pendingUpdates.isEmpty() || !pendingDrops.isEmpty()) editRevision = admittedRevision;
            if (heldItem == null && dragItem == null && pendingUpdates.isEmpty() && pendingDrops.isEmpty()) {
                boolean deferred = Objects.equals(deferredOwner, owner) && deferredRevision >= admittedRevision;
                PlayerData next = deferred ? deferredData : authoritative;
                long nextRevision = deferred ? deferredRevision : admittedRevision;
                deferredData = null;
                deferredRevision = -1;
                deferredOwner = null;
                sourceData = null;
                sourceRevision = -1L;
                setData(next, nextRevision, owner, false);
            }
            flushPendingUpdatesIfReady();
            if (refreshScheduler != null) refreshScheduler.accept(0L);
        }));
    }

    private void rejectEdit(PlayerOperationResult result, Throwable error) {
        failedSlots.clear();
        failedSlots.addAll(inFlightSlots);
        failedSlots.addAll(pendingUpdates.keySet());
        inFlightSlots.clear();
        heldItem = null;
        clearDrag();
        pendingUpdates.clear();
        pendingDrops.clear();
        editRevision = -1L;
        PlayerData authoritative = result == null ? null : result.authoritativeData();
        long revision = result == null ? -1L : result.revision();
        if (revision < admittedRevision) {
            authoritative = sourceData;
            revision = admittedRevision;
        }
        if (Objects.equals(deferredOwner, admittedOwner) && deferredRevision >= 0L && deferredRevision >= revision) {
            authoritative = deferredData;
            revision = deferredRevision;
        }
        deferredData = null;
        deferredRevision = -1L;
        deferredOwner = null;
        sourceData = null;
        sourceRevision = -1L;
        setData(authoritative, revision, admittedOwner, false);
        String reason = result == null ? "" : result.reason();
        String message = switch (reason) {
            case "InventoryChanged" -> authoritative == null ? "Inventory Changed In Game. Refreshing Items." : "Inventory Changed In Game. Current Items Restored.";
            case "PlayerOffline" -> "Player Is Offline.";
            case "Unauthorized" -> "Inventory Editing Is Not Allowed.";
            case "PlayerDataUnavailable" -> "Player Data Is Unavailable.";
            case "InventoryDropsUnavailable" -> "Update ReSync To Drop Items.";
            default -> error == null && authoritative != null ? "Inventory Edit Failed. Current Items Restored." : "Inventory Edit Was Not Confirmed. Refreshing Items.";
        };
        showRecovery(message);
        if (refreshScheduler != null) refreshScheduler.accept(0L);
    }

    private void showRecovery(String message) {
        recovery.setHint(message + "\nRefresh Inventory, Then Try Your Edit Again.");
        recovery.setVisible(true);
    }

    private void clearRecovery() {
        failedSlots.clear();
        recovery.setVisible(false);
    }

    private void refreshInventory() {
        if (closed || suspended || isInteractionActive()) return;
        clearRecovery();
        if (refreshScheduler != null) refreshScheduler.accept(0L);
    }

    private SlotSelection findSelection(double mouseX, double mouseY) {
        if (mode == Mode.ENDER_CHEST) {
            return findEnderSelection(mouseX, mouseY);
        }
        for (Map.Entry<String, Integer> entry : slotPositions.entrySet()) {
            String key = entry.getKey();
            int packed = entry.getValue();
            int slotX = lastBaseX + Math.round(unpackX(packed) * lastScale);
            int slotY = lastBaseY + Math.round(unpackY(packed) * lastScale);
            int slotSize = Math.round(SLOT_SIZE * lastScale);
            if (mouseX < slotX || mouseX >= slotX + slotSize || mouseY < slotY || mouseY >= slotY + slotSize) {
                continue;
            }
            return new SlotSelection(key, resolveItemByKey(key), resolveCommandSlotByKey(key));
        }
        return null;
    }

    private SlotSelection findEnderSelection(double mouseX, double mouseY) {
        int gridX = CHEST_GUI_SIDE_MARGIN;
        int gridY = CHEST_GUI_TOP_MARGIN;
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                int slotIndex = row * 9 + col;
                int slotX = lastBaseX + gridX + col * SLOT_SIZE;
                int slotY = lastBaseY + gridY + row * SLOT_SIZE;
                if (mouseX < slotX || mouseX >= slotX + SLOT_SIZE || mouseY < slotY || mouseY >= slotY + SLOT_SIZE) {
                    continue;
                }
                return new SlotSelection("ender_" + slotIndex, enderItems.get(slotIndex), "enderchest." + slotIndex);
            }
        }
        int playerInvY = CHEST_GUI_TOP_MARGIN + 3 * SLOT_SIZE + CHEST_GUI_PLAYER_INV_OFFSET;
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                int slotIndex = 9 + row * 9 + col;
                int slotX = lastBaseX + gridX + col * SLOT_SIZE;
                int slotY = lastBaseY + playerInvY + row * SLOT_SIZE;
                if (mouseX < slotX || mouseX >= slotX + SLOT_SIZE || mouseY < slotY || mouseY >= slotY + SLOT_SIZE) {
                    continue;
                }
                return new SlotSelection("inv_" + slotIndex, inventory.get(slotIndex), "inventory." + (slotIndex - 9));
            }
        }
        int hotbarY = CHEST_GUI_TOP_MARGIN + 3 * SLOT_SIZE + CHEST_GUI_HOTBAR_OFFSET;
        for (int col = 0; col < 9; col++) {
            int slotX = lastBaseX + gridX + col * SLOT_SIZE;
            int slotY = lastBaseY + hotbarY;
            if (mouseX < slotX || mouseX >= slotX + SLOT_SIZE || mouseY < slotY || mouseY >= slotY + SLOT_SIZE) {
                continue;
            }
            return new SlotSelection("hotbar_" + col, inventory.get(col), "hotbar." + col);
        }
        return null;
    }

    private boolean isWithinWidgetBounds(double mouseX, double mouseY) {
        if (mode == Mode.ENDER_CHEST) {
            return mouseX >= lastBaseX && mouseX <= lastBaseX + lastGuiWidth && mouseY >= lastBaseY && mouseY <= lastBaseY + lastGuiHeight;
        }
        return mouseX >= lastBaseX && mouseX <= lastBaseX + lastVisibleW && mouseY >= lastBaseY && mouseY <= lastBaseY + lastVisibleH;
    }

    private PlayerItem resolveItemByKey(String key) {
        if (key.startsWith("ender_")) {
            int slot = parseIntSafe(key.substring("ender_".length()), -1);
            return slot >= 0 ? enderItems.get(slot) : null;
        }
        if (key.startsWith("inv_")) {
            int slot = parseIntSafe(key.substring("inv_".length()), -1);
            return slot >= 0 ? inventory.get(slot) : null;
        }
        if (key.startsWith("hotbar_")) {
            int slot = parseIntSafe(key.substring("hotbar_".length()), -1);
            return slot >= 0 ? inventory.get(slot) : null;
        }
        return switch (key) {
            case "helmet" -> armor[3];
            case "chest" -> armor[2];
            case "legs" -> armor[1];
            case "boots" -> armor[0];
            case "offhand" -> offhand;
            default -> null;
        };
    }

    private String resolveCommandSlotByKey(String key) {
        if (key.startsWith("ender_")) {
            int slot = parseIntSafe(key.substring("ender_".length()), -1);
            return slot >= 0 ? "enderchest." + slot : null;
        }
        if (key.startsWith("inv_")) {
            int slot = parseIntSafe(key.substring("inv_".length()), -1);
            return slot >= 9 ? "inventory." + (slot - 9) : null;
        }
        if (key.startsWith("hotbar_")) {
            int slot = parseIntSafe(key.substring("hotbar_".length()), -1);
            return slot >= 0 ? "hotbar." + slot : null;
        }
        return switch (key) {
            case "helmet" -> "armor.head";
            case "chest" -> "armor.chest";
            case "legs" -> "armor.legs";
            case "boots" -> "armor.feet";
            case "offhand" -> "weapon.offhand";
            default -> null;
        };
    }

    private int parseIntSafe(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (Exception e) {
            return fallback;
        }
    }

    private void markInteraction() {
        sourceRevision = -1L;
        itemMoves.clear();
        clearRecovery();
        if (interactionCallback != null) {
            interactionCallback.run();
        }
    }

    private boolean canManipulateInventory() {
        return !closed && !suspended && sourceData != null && admittedRevision >= 0L && editableSupplier != null && editableSupplier.getAsBoolean() && controller != null && controller.canEditPlayerInventory(player);
    }

    private void admitCurrentInventory() {
        if (closed || controller == null || player == null) return;
        PlayerManagementSnapshot snapshot = controller.getPlayerManagementService().getSnapshot(player);
        PlayerSection section = mode == Mode.ENDER_CHEST ? PlayerSection.ENDER_CHEST : PlayerSection.INVENTORY;
        long revision = snapshot.section(section).revision();
        String owner = snapshot.inventoryStreamId(section);
        if (!Objects.equals(owner, admittedOwner) || revision > admittedRevision && snapshot.playerData() != null) {
            setData(snapshot.playerData(), revision, owner, false);
        }
    }

    private MinecraftGameAssets getGameAssets() {
        var owner = paintOwner();
        var scope = owner == null ? null : owner.minecraftRenderScope();
        if (scope != null && scope.active()) return scope.assets();
        if (RemotelyClient.INSTANCE != null && RemotelyClient.INSTANCE.getHost() != null) {
            MinecraftGameAssets gameAssets = RemotelyClient.INSTANCE.getHost().getGameAssets();
            if (gameAssets != null) {
                return gameAssets;
            }
        }
        return MinecraftGameAssets.EMPTY;
    }

    private void drawMinecraftTexture(IDrawContext ctx, MinecraftGameAssets gameAssets, MinecraftAssetReference reference, int x, int y, int width, int height, int u, int v, int regionWidth, int regionHeight) {
        MinecraftUiPreviewRenderer.drawAssetRegion(ctx, gameAssets, reference, x, y, width, height, u, v, regionWidth, regionHeight, INV_TEXTURE_WIDTH, INV_TEXTURE_HEIGHT);
    }

    private void drawInventoryRegion(IDrawContext context, MinecraftGameAssets assets, MinecraftAssetReference reference,
                                     int baseX, int baseY, int u, int v, int width, int height) {
        float offsetX = context.scissorFollowsMatrices() ? 0 : renderX() - getX();
        float offsetY = context.scissorFollowsMatrices() ? 0 : renderY() - getY();
        context.pushScissorState();
        try {
            context.enableScissor(baseX + u + offsetX, baseY + v + offsetY, baseX + u + width + offsetX, baseY + v + height + offsetY);
            drawMinecraftTexture(context, assets, reference, baseX, baseY,
                INV_TEXTURE_WIDTH, INV_TEXTURE_HEIGHT, 0, 0, INV_TEXTURE_WIDTH, INV_TEXTURE_HEIGHT);
        } finally {
            context.popScissorState();
        }
    }

    public void setPlayerPreviewMasked(boolean masked) {
        playerPreviewMasked = masked;
    }

    void renderPlayerBackdrop(IDrawContext context) {
        if (mode != Mode.INVENTORY || !playerPreviewMasked || !isVisible()) return;
        MinecraftGameAssets assets = getGameAssets();
        MinecraftAssetReference reference = assets.containerTexture("inventory.png");
        if (!assets.exists(reference) && !assets.pending(reference)) return;
        PlayerPreview preview = playerPreview();
        IMatrixStack matrices = context.getMatrices();
        context.pushScissorState();
        matrices.push();
        try {
            matrices.translate(renderX() - getX(), renderY() - getY(), 0);
            drawInventoryRegion(context, assets, reference, preview.x() - 26, preview.y() - 8, 26, 8, 49, 70);
        } finally {
            matrices.pop();
            context.popScissorState();
        }
    }

    public void renderPlayer(IDrawContext context, int x, int y, int width, int height, int mouseX, int mouseY, float scale) {
        renderPlayer(context, (float) x, y, width, height, mouseX, mouseY, scale);
    }

    public void renderPlayer(IDrawContext context, float x, float y, float width, float height, float mouseX, float mouseY, float scale) {
        renderPlayer(context, x, y, width, height, mouseX, mouseY, scale, EntityPreviewWidget.Tracking.MOUSE);
    }

    void renderPlayer(IDrawContext context, float x, float y, float width, float height, float mouseX, float mouseY, float scale, EntityPreviewWidget.Tracking tracking) {
        if (appearance != null) appearance.render(context, x, y, width, height, mouseX, mouseY, scale, tracking);
    }

    record PlayerPreview(int x, int y, int width, int height, float scale) {}

    PlayerPreview playerPreview() {
        int baseX = getX() + getWidth() / 2 - (INV_TEXTURE_WIDTH - INV_TRIM_RIGHT) / 2;
        int baseY = getY() + getHeight() / 2 - (INV_TEXTURE_HEIGHT - INV_TRIM_BOTTOM) / 2;
        return new PlayerPreview(baseX + 26, baseY + 8, 50, 70, 1.8f);
    }

    void setPlayerPreviewVisible(boolean visible) { playerPreviewVisible = visible; }

    MinecraftGameAssets gameAssets() { return getGameAssets(); }

    @Override public void cleanup() {
        if (closed) return;
        suspend();
        closed = true;
        if (appearance != null) appearance.close();
        itemViews.clear();
    }

    private MinecraftRenderItem toRenderItem(PlayerItem item) {
        if (item == null) return null;
        String serverId = controller == null ? "" : controller.getReSyncServerId();
        PlayerItemPreview.Stamp stamp = PlayerItemPreview.stamp(serverId, item);
        ItemView cached = itemViews.get(item);
        if (cached != null && Objects.equals(cached.stamp(), stamp)) return cached.item();
        MinecraftRenderItem rendered = PlayerItemPreview.render(item, PlayerItemPreview.projection(serverId, item));
        if (itemViews.size() >= 256) itemViews.clear();
        itemViews.put(item, new ItemView(stamp, rendered));
        return rendered;
    }

    private String formatLabel(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.replace("minecraft:", "").replace('_', ' ');
        if (cleaned.isEmpty()) {
            return cleaned;
        }
        String[] parts = cleaned.split(" ");
        StringBuilder builder = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (!builder.isEmpty()) {
                builder.append(' ');
            }
            builder.append(part.substring(0, 1).toUpperCase(Locale.ROOT)).append(part.substring(1));
        }
        return builder.toString();
    }

    private record SlotSelection(String key, PlayerItem item, String commandSlot) {
    }
}
