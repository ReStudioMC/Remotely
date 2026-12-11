package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioPanelState;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DoubleSliderWidget;
import restudio.rescreen.ui.widgets.IconButton;
import java.util.ArrayList;
import java.util.List;

public class TradeDesignerScreen extends FocusedJsonResourceDesignerScreen implements CollaborativeSlotView {
    public TradeDesignerScreen(StudioScreen owner, String resourceId, JsonObject resource, String serverId, Object parent) {
        super(owner, ReSyncResourceDragPayload.TRADE_PROFILE, resourceId, resource, serverId, parent);
    }

    @Override
    protected void onResourceSnapshotRestored() {
        selectedTradeOfferIndex();
        keepSelectedTradeVisible();
    }

    @Override
    protected boolean hasResourceHistory() {
        return true;
    }

    @Override
    protected boolean sameResourceContent(JsonObject current, JsonObject saved) {
        return current.equals(saved) || tradeContent(current).equals(tradeContent(saved));
    }

    static JsonObject tradeContent(JsonObject source) {
        JsonObject trade = source.deepCopy();
        omitDefaultOne(trade, "level");
        if (trade.get("offers") instanceof JsonArray offers) {
            if (offers.isEmpty()) trade.remove("offers");
            for (JsonElement entry : offers) {
                if (entry instanceof JsonObject offer) {
                    for (String field : List.of("cost", "cost2", "result")) {
                        normalizeMaterial(offer, field);
                        omitDefaultOne(offer, field + "Amount");
                    }
                }
            }
        }
        return trade;
    }

    @Override
    protected void putJsonText(String field, String value) {
        if (value != null && !value.isBlank() && customRecipeItemSelectorField(field)
            && materialIdentity(value).equals(materialIdentity(jsonPathText(field)))) return;
        super.putJsonText(field, value);
    }

    @Override
    protected boolean remountPanelOnFieldReload() {
        return true;
    }

    @Override
    protected boolean retainResourcePanelRows() {
        return true;
    }

    @Override
    protected void refreshResourcePanelFields() {
        super.refreshResourcePanelFields();
        if (tradeLevelSlider != null) {
            int level = parseInt(jsonPathText("level"), 1, 1, 5);
            tradeLevelSlider.label = "Level " + level;
            tradeLevelSlider.setValue((level - 1) / 4.0);
        }
    }

    @Override
    protected void renderResourcePreview(IDrawContext context, int previewX, int previewY, int previewWidth, int previewHeight, int mouseX, int mouseY, int text, int muted) {
        renderTradeRealPreview(context, previewX, previewY, previewWidth, previewHeight, text, muted);
        drawTradeControls(context, mouseX, mouseY);
    }

    @Override
    protected List<String> editorFields() {
        return tradeFields();
    }

    @Override
    protected boolean editorUsesDisplayName() {
        return true;
    }

    @Override
    protected String fieldLabel(String field) {
        return "displayName".equals(field) ? "Merchant Name" : super.fieldLabel(field);
    }

    @Override
    protected List<ResourcePanelSection> editorSections(List<String> fields) {
        return appendRemainingSections(List.of(
            new ResourcePanelSection("Villager", fields.stream().filter(field -> List.of("displayName", "profession", "villagerType", "level").contains(field)).toList()),
            new ResourcePanelSection("Stock", fields.stream().filter(field -> List.of("maxUses", "restockTicks", "lootTable").contains(field)).toList()),
            new ResourcePanelSection("Selected Trade", fields.stream().filter(field -> field.startsWith("offers.")).toList(), true),
            new ResourcePanelSection("Actions", fields.stream().filter(field -> field.startsWith("hooks.")).toList())
        ), fields);
    }

    @Override
    protected AnimatedWidget customFieldRow(String field, String label, int rowWidth) {
        return "level".equals(field) ? tradeLevelSliderRow(label, rowWidth) : null;
    }

    @Override
    protected List<String> customSelectorOptions(String field) {
        return switch (field) {
            case "profession" -> villagerProfessionOptions();
            case "villagerType" -> villagerTypeOptions();
            default -> null;
        };
    }

    @Override
    protected boolean customDropdownField(String field) {
        return "villagerType".equals(field);
    }

    @Override
    protected boolean customRecipeItemSelectorField(String field) {
        return field.matches("offers\\.\\d+\\.(cost|cost2|result)");
    }

    @Override
    protected String jsonResourceDescription(String field, String label) {
        if (field == null) {
            return super.jsonResourceDescription(null, label);
        }
        if (field.matches("offers\\.\\d+\\.weight")) {
            return "Relative selection chance for this offer.\nHigher values make it more likely when offers are selected by weight.\n0 excludes it from weighted selection.";
        }
        return switch (field) {
            case "displayName" -> "Merchant name shown at the top of the trade window.\nAlso used by virtual merchants that are not attached to a villager.";
            case "profession" -> "Villager profession and appearance.\nSets the merchant's role and the title shown in the preview.\nNone leaves the villager unemployed.";
            case "villagerType" -> "Villager biome appearance.\nChanges the merchant's clothing without changing its offers.";
            case "level" -> "Villager career level.\n1 is Novice and 5 is Master.\nChanges the badge shown beside the profession.";
            case "maxUses" -> "Default number of times each offer can be completed before it runs out.\nMust be at least 1.";
            case "restockTicks" -> "Time between trade restocks in ticks.\n20 ticks = 1 second.\n24000 ticks = one Minecraft day.";
            case "lootTable" -> "Loot table linked to this merchant.\nControls the items it can drop.";
            case "hooks.openAction" -> "Action run after a player opens this merchant's trade window.\nReceives the player, merchant, and trade profile.";
            case "hooks.completeAction" -> "Action run after a player completes a trade.\nReceives the player and the traded result item.";
            case "hooks.deniedAction" -> "Action run when the trade window cannot open or a trade cannot complete.\nUse it to explain the failure or provide another outcome.";
            default -> super.jsonResourceDescription(field, label);
        };
    }

    protected List<String> villagerProfessionOptions() {
        return List.of("none", "armorer", "butcher", "cartographer", "cleric", "farmer", "fisherman", "fletcher", "leatherworker", "librarian", "mason", "nitwit", "shepherd", "toolsmith", "weaponsmith");
    }

    protected List<String> villagerTypeOptions() {
        return List.of("plains", "desert", "jungle", "savanna", "snow", "swamp", "taiga");
    }

    @Override
    protected boolean handleResourceMouseClicked(ReMouseEvent event) {
        int mouseX = (int) event.x();
        int mouseY = (int) event.y();
        if (event.button() == ReMouseButton.LEFT && handleTradePreviewClick(event)) {
            return true;
        }
        return event.button() == ReMouseButton.RIGHT && handleTradePreviewRightClick(mouseX, mouseY);
    }

    @Override
    protected boolean handleResourceMouseScrolled(ReScrollEvent event) {
        return changeTradePreviewItemAmount((int) event.x(), (int) event.y(), event.verticalAmount());
    }


    @Override
    protected boolean handleResourceKeyPressed(ReKeyEvent event) {
        if (!isStudioKeyboardInputFocused() && tradeOfferCount() > 0 && (event.key() == ReKey.UP || event.key() == ReKey.DOWN)) {
            int selected = selectedTradeOfferIndex();
            int next = selected < 0 ? 0 : Math.clamp(selected + (event.key() == ReKey.UP ? -1 : 1), 0, tradeOfferCount() - 1);
            selectTradeOffer(next, "");
            keepSelectedTradeVisible();
            return true;
        }
        if ((event.key() == ReKey.DELETE || event.key() == ReKey.BACKSPACE) && !isStudioKeyboardInputFocused() && selectedTradeOfferIndex() >= 0) {
            deleteSelectedTradeOffer();
            return true;
        }
        return super.handleResourceKeyPressed(event);
    }

    @Override
    protected CompactBindingSupport.FunctionShape runtimeFunctionShape(String functionBase) {
        return CompactBindingSupport.tradeActionShape();
    }

    @Override
    protected String defaultFunctionInputContext() {
        return "trade";
    }

    @Override
    protected String resourceDisplayName() {
        return "Trade";
    }

    protected int selectedTradeOfferIndex = -1;
    protected String selectedTradeItemField = "";
    protected int tradePreviewX;
    protected int tradePreviewY;
    protected int tradePreviewScale = 1;
    protected int tradePreviewOfferOffset;
    protected int tradePreviewVisibleOffers;
    protected int tradePreviewOfferScroll;
    protected int tradePreviewAddX;
    protected int tradePreviewAddY;
    protected int tradePreviewAddWidth;
    protected int tradePreviewAddHeight;
    protected final SlotCollaborationAuthority slotCollaboration = new SlotCollaborationAuthority();
    private final int tradeItemHighlightAnimationScope = SlotInteractionGrid.animationScope();
    private DoubleSliderWidget tradeLevelSlider;
    private final List<IconButton> tradeControls = List.of(
        tradeControl("up", "Move Up", () -> moveSelectedTradeOffer(-1)),
        tradeControl("down", "Move Down", () -> moveSelectedTradeOffer(1)),
        tradeControl("delete.png", "Delete Trade", this::deleteSelectedTradeOffer));

    protected record TradeItemSlot(String field, SlotInteractionGrid.SlotRect rect) {
    }

    protected AnimatedWidget tradeLevelSliderRow(String label, int rowWidth) {
        int level = parseInt(jsonPathText("level"), 1, 1, 5);
        DoubleSliderWidget[] ref = new DoubleSliderWidget[1];
        DoubleSliderWidget slider = new DoubleSliderWidget.Builder()
            .label("Level " + level)
            .value((level - 1) / 4.0)
            .size(rowWidth, ReSyncStudioPanelState.FIELD_HEIGHT)
            .onChange(() -> {
                DoubleSliderWidget widget = ref[0];
                if (widget == null) {
                    return;
                }
                int next = Math.clamp(1 + (int) Math.round(widget.getValue() * 4.0), 1, 5);
                widget.label = "Level " + next;
                putJsonText("level", String.valueOf(next));
            })
            .build();
        ref[0] = slider;
        tradeLevelSlider = slider;
        ReSyncStudioPanelState.disableEntrance(slider);
        return studioPanelState.row(label, slider, rowWidth, jsonResourceDescription("level", label));
    }

    protected void renderTradeRealPreview(IDrawContext context, int previewX, int previewY, int previewWidth, int previewHeight, int text, int muted) {
        MinecraftGameAssets gameAssets = getGameAssets();
        MinecraftAssetReference reference = gameAssets.asset("minecraft", "textures/gui/container/villager.png");
        int atlasWidth = 512;
        int atlasHeight = 256;
        int viewTextureWidth = 276;
        int viewTextureHeight = 166;
        int scale = 1;
        int viewWidth = viewTextureWidth * scale;
        int viewHeight = viewTextureHeight * scale;
        int viewX = previewX + Math.max(0, (previewWidth - viewWidth) / 2);
        int viewY = previewY + Math.max(0, (previewHeight - viewHeight) / 2);
        tradePreviewX = viewX;
        tradePreviewY = viewY;
        tradePreviewScale = scale;
        MinecraftUiPreviewRenderer.drawAssetRegion(context, gameAssets, reference, viewX, viewY, viewWidth, viewHeight,
            0, 0, viewTextureWidth, viewTextureHeight, atlasWidth, atlasHeight);
        drawMerchantPreviewTrades(context, gameAssets, viewX, viewY, scale, text, muted);
        drawMerchantPreviewSummary(context, viewX, viewY, scale, text, muted);
    }

    protected void drawMerchantPreviewTrades(IDrawContext context, MinecraftGameAssets gameAssets, int viewX, int viewY, int scale, int text, int muted) {
        JsonArray offers = tradeOfferArray(false);
        int count = offers != null ? offers.size() : 0;
        int selected = selectedTradeOfferIndex();
        int offerSlots = 6;
        int maxOffset = Math.max(0, count - offerSlots);
        int offset = Math.clamp(tradePreviewOfferScroll, 0, maxOffset);
        int visibleOffers = Math.min(offerSlots, count - offset);
        tradePreviewOfferScroll = offset;
        tradePreviewOfferOffset = offset;
        tradePreviewVisibleOffers = Math.max(0, visibleOffers);
        for (int i = 0; i < visibleOffers; i++) {
            int offerIndex = offset + i;
            int buttonY = viewY + (18 + i * 20) * scale;
            int rowX = viewX + 5 * scale;
            MinecraftUiPreviewRenderer.drawButton(context, gameAssets, rowX, buttonY, 88 * scale, 20 * scale, "", offerIndex == selected);
        }
        drawTradeHighlights(context);
        for (int i = 0; i < visibleOffers; i++) {
            int offerIndex = offset + i;
            JsonElement value = offers.get(offerIndex);
            if (!value.isJsonObject()) {
                continue;
            }
            JsonObject offer = value.getAsJsonObject();
            int buttonY = viewY + (18 + i * 20) * scale;
            int rowY = buttonY + scale;
            boolean disabled = !jsonText(offer, "enabled").isBlank() && !Boolean.parseBoolean(jsonText(offer, "enabled"));
            drawRecipeItem(context, jsonText(offer, "cost"), parseInt(jsonText(offer, "costAmount"), 1, 1, 64), viewX + 10 * scale, rowY + 2 * scale, scale);
            String cost2 = jsonText(offer, "cost2");
            if (!cost2.isBlank()) {
                drawRecipeItem(context, cost2, parseInt(jsonText(offer, "cost2Amount"), 1, 1, 64), viewX + 40 * scale, rowY + 2 * scale, scale);
            }
            drawMinecraftSprite(context, gameAssets, disabled ? "container/villager/trade_arrow_out_of_stock" : "container/villager/trade_arrow", viewX + 60 * scale, rowY + 3 * scale, 10 * scale, 9 * scale);
            drawRecipeItem(context, jsonText(offer, "result"), parseInt(jsonText(offer, "resultAmount"), 1, 1, 64), viewX + 73 * scale, rowY + 2 * scale, scale);
            if (disabled) {
                drawMinecraftSprite(context, gameAssets, "container/villager/out_of_stock", viewX + 187 * scale, viewY + 35 * scale, 28 * scale, 21 * scale);
            }
        }
        int addSlot = visibleOffers;
        tradePreviewAddX = viewX + 5 * scale;
        tradePreviewAddY = viewY + (18 + addSlot * 20) * scale;
        tradePreviewAddWidth = 88 * scale;
        tradePreviewAddHeight = 20 * scale;
        MinecraftUiPreviewRenderer.drawButton(context, gameAssets, tradePreviewAddX, tradePreviewAddY, tradePreviewAddWidth, tradePreviewAddHeight, "Add Trade", false);
        if (count > offerSlots) {
            int scrollerY = viewY + (18 + (maxOffset > 0 ? Math.round((float) offset / maxOffset * 92) : 0)) * scale;
            drawMinecraftSprite(context, gameAssets, "container/villager/scroller", viewX + 94 * scale, scrollerY, 6 * scale, 27 * scale);
        } else {
            drawMinecraftSprite(context, gameAssets, "container/villager/scroller_disabled", viewX + 94 * scale, viewY + 18 * scale, 6 * scale, 27 * scale);
        }
    }

    private IconButton tradeControl(String icon, String hint, Runnable action) {
        return new IconButton.Builder().imagePath(icon).hint(hint).size(18, 18).entranceAnimation(false).onClick(action).build();
    }

    private void drawTradeHighlights(IDrawContext context) {
        int selected = selectedTradeOfferIndex();
        if (!tradeOfferVisible(selected)) {
            return;
        }
        if (!slotCollaboration.isFollowing()) {
            for (TradeItemSlot slot : tradeVisibleItemSlots()) {
                if (slot.field().equals(selectedTradeItemField)) {
                    SlotInteractionGrid.SlotRect rect = slot.rect();
                    SlotInteractionGrid.drawHighlights(context, List.of(rect), ThemeManager.getDefaultAccent().getAccentColor(), true,
                        SlotInteractionGrid.animationKey("trade_item_slot", tradeItemHighlightAnimationScope, rect.slot()));
                }
            }
        }
    }

    private void drawTradeControls(IDrawContext context, int mouseX, int mouseY) {
        int selected = selectedTradeOfferIndex();
        if (!tradeOfferVisible(selected)) {
            return;
        }
        int controlX = tradePreviewX + 101 * tradePreviewScale;
        int rowY = tradePreviewY + (18 + (selected - tradePreviewOfferOffset) * 20) * tradePreviewScale;
        int controlY = Math.min(rowY, tradePreviewY + 166 * tradePreviewScale - 62);
        for (int i = 0; i < tradeControls.size(); i++) {
            IconButton button = tradeControls.get(i);
            button.setPosition(controlX, controlY + i * 22);
            button.setActive(i == 2 || canMoveTradeOffer(i == 0 ? -1 : 1));
            button.render(context, mouseX, mouseY, 0f);
        }
        for (IconButton button : tradeControls) {
            button.renderHintOverlay(context);
        }
    }

    private boolean tradeOfferVisible(int index) {
        return index >= tradePreviewOfferOffset && index < tradePreviewOfferOffset + tradePreviewVisibleOffers;
    }

    @Override
    public JsonArray collaborationSlots() {
        JsonArray slots = new JsonArray();
        if (!slotCollaboration.isFollowing() && selectedTradeOfferIndex() >= 0) {
            slots.add(selectedTradeOfferIndex());
        }
        return slots;
    }

    @Override
    public void applyCollaborationSlots(List<RemoteSlotSelection> selections) {
        slotCollaboration.apply(selections);
        Integer followed = slotCollaboration.followedSlot();
        if (followed != null && followed >= 0 && followed < tradeOfferCount() && followed != selectedTradeOfferIndex) {
            selectedTradeOfferIndex = followed;
            selectedTradeItemField = "";
            keepSelectedTradeVisible();
            mountResourcePanel();
        }
    }

    protected void drawMerchantPreviewSummary(IDrawContext context, int viewX, int viewY, int scale, int text, int muted) {
        String profession = formatOptionLabel(firstFilled(jsonPathText("profession"), "none"));
        String title = profession.equals("none") ? resourceDisplayName() : profession + " - " + tradeLevelName(parseInt(jsonPathText("level"), 1, 1, 5));
        int titleX = viewX + (49 + 138) * scale - textWidth(title) / 2;
        int tradesX = viewX + (5 + 48) * scale - textWidth("Trades") / 2;
        context.drawText(title, titleX, viewY + 6 * scale, 0xFF404040, false);
        context.drawText("Trades", tradesX, viewY + 6 * scale, 0xFF404040, false);
    }

    protected String tradeLevelName(int level) {
        return switch (Math.clamp(level, 1, 5)) {
            case 2 -> "Apprentice";
            case 3 -> "Journeyman";
            case 4 -> "Expert";
            case 5 -> "Master";
            default -> "Novice";
        };
    }

    protected int tradeOfferCount() {
        JsonArray offers = tradeOfferArray(false);
        return offers != null ? offers.size() : 0;
    }

    protected int selectedTradeOfferIndex() {
        int count = tradeOfferCount();
        if (selectedTradeOfferIndex < 0 || selectedTradeOfferIndex >= count) {
            selectedTradeOfferIndex = -1;
            selectedTradeItemField = "";
        }
        return selectedTradeOfferIndex;
    }

    protected JsonArray tradeOfferArray(boolean create) {
        if (resource.has("offers") && resource.get("offers").isJsonArray()) {
            return resource.getAsJsonArray("offers");
        }
        if (!create) {
            return null;
        }
        JsonArray offers = new JsonArray();
        resource.add("offers", offers);
        return offers;
    }

    protected void addTradeOffer() {
        if (deferResourceMutation(this::addTradeOffer)) {
            return;
        }
        slotCollaboration.markLocalInteraction();
        captureResourceSnapshot();
        JsonArray offers = tradeOfferArray(true);
        JsonObject offer = new JsonObject();
        offer.addProperty("cost", "minecraft:emerald");
        offer.addProperty("costAmount", 1);
        offer.addProperty("result", "minecraft:book");
        offer.addProperty("resultAmount", 1);
        offer.addProperty("weight", 1);
        offers.add(offer);
        selectedTradeOfferIndex = offers.size() - 1;
        selectedTradeItemField = "";
        tradePreviewOfferScroll = Math.max(0, offers.size() - 6);
        mountResourcePanel();
    }

    protected void deleteSelectedTradeOffer() {
        if (selectedTradeOfferIndex() < 0 || deferResourceMutation(this::deleteSelectedTradeOffer)) {
            return;
        }
        JsonArray offers = tradeOfferArray(false);
        if (offers == null || offers.size() == 0) {
            return;
        }
        slotCollaboration.markLocalInteraction();
        captureResourceSnapshot();
        int index = selectedTradeOfferIndex();
        offers.remove(index);
        selectedTradeOfferIndex = offers.isEmpty() ? -1 : Math.min(index, offers.size() - 1);
        selectedTradeItemField = "";
        tradePreviewOfferScroll = Math.clamp(tradePreviewOfferScroll, 0, Math.max(0, offers.size() - 6));
        keepSelectedTradeVisible();
        mountResourcePanel();
    }

    private boolean canMoveTradeOffer(int direction) {
        int index = selectedTradeOfferIndex();
        int target = index + direction;
        return index >= 0 && target >= 0 && target < tradeOfferCount();
    }

    private void moveSelectedTradeOffer(int direction) {
        if (!canMoveTradeOffer(direction) || deferResourceMutation(() -> moveSelectedTradeOffer(direction))) {
            return;
        }
        slotCollaboration.markLocalInteraction();
        captureResourceSnapshot();
        int index = selectedTradeOfferIndex();
        int target = index + direction;
        JsonArray offers = tradeOfferArray(false);
        JsonElement offer = offers.get(index);
        offers.set(index, offers.get(target));
        offers.set(target, offer);
        selectedTradeOfferIndex = target;
        if (!selectedTradeItemField.isBlank()) {
            selectedTradeItemField = "offers." + target + selectedTradeItemField.substring(selectedTradeItemField.lastIndexOf('.'));
        }
        keepSelectedTradeVisible();
        mountResourcePanel();
    }

    private void keepSelectedTradeVisible() {
        int selected = selectedTradeOfferIndex();
        if (selected >= 0) {
            tradePreviewOfferScroll = Math.clamp(tradePreviewOfferScroll, Math.max(0, selected - 5), selected);
        }
    }

    private void selectTradeOffer(int index, String field) {
        slotCollaboration.markLocalInteraction();
        if (selectedTradeOfferIndex == index && selectedTradeItemField.equals(field)) {
            return;
        }
        selectedTradeOfferIndex = index;
        selectedTradeItemField = field;
        setFocusedWidget(null);
        mountResourcePanel();
    }

    protected boolean handleTradePreviewClick(ReMouseEvent event) {
        int mouseX = (int) event.x();
        int mouseY = (int) event.y();
        if (tradeOfferVisible(selectedTradeOfferIndex())) {
            for (IconButton control : tradeControls) {
                if (control.isMouseOver(mouseX, mouseY)) {
                    control.mouseClicked(event);
                    setFocusedWidget(null);
                    return true;
                }
            }
        }
        String itemField = tradePreviewItemFieldAt(mouseX, mouseY);
        if (!itemField.isBlank()) {
            selectTradeOffer(tradeOfferIndex(itemField), itemField);
            showRecipeMaterialSelector(itemField, mouseX, mouseY);
            return true;
        }
        if (inside(mouseX, mouseY, tradePreviewAddX, tradePreviewAddY, tradePreviewAddWidth, tradePreviewAddHeight)) {
            addTradeOffer();
            return true;
        }
        for (int i = 0; i < tradePreviewVisibleOffers; i++) {
            int rowX = tradePreviewX + 5 * tradePreviewScale;
            int rowY = tradePreviewY + (18 + i * 20) * tradePreviewScale;
            if (inside(mouseX, mouseY, rowX, rowY, 88 * tradePreviewScale, 20 * tradePreviewScale)) {
                selectTradeOffer(tradePreviewOfferOffset + i, "");
                return true;
            }
        }
        if (inside(mouseX, mouseY, tradePreviewX, tradePreviewY, 276 * tradePreviewScale, 166 * tradePreviewScale)) {
            selectTradeOffer(-1, "");
            return true;
        }
        return false;
    }

    protected boolean handleTradePreviewRightClick(int mouseX, int mouseY) {
        String itemField = tradePreviewItemFieldAt(mouseX, mouseY);
        if (itemField.isBlank()) {
            return false;
        }
        if (deferResourceMutation(() -> handleTradePreviewRightClick(mouseX, mouseY))) {
            return true;
        }
        slotCollaboration.markLocalInteraction();
        captureResourceSnapshot();
        putJsonText(itemField, "");
        String amountField = tradePreviewAmountField(itemField);
        if (!amountField.isBlank()) {
            removeJsonPath(amountField);
        }
        selectedTradeOfferIndex = tradeOfferIndex(itemField);
        selectedTradeItemField = itemField;
        reloadFields();
        return true;
    }

    protected boolean changeTradePreviewItemAmount(int mouseX, int mouseY, double verticalAmount) {
        String itemField = tradePreviewItemFieldAt(mouseX, mouseY);
        if (itemField.isBlank()) {
            return changeTradePreviewTradeScroll(mouseX, mouseY, verticalAmount);
        }
        slotCollaboration.markLocalInteraction();
        if (jsonPathText(itemField).isBlank()) {
            return false;
        }
        String amountField = tradePreviewAmountField(itemField);
        if (amountField.isBlank()) {
            return false;
        }
        int amount = parseInt(jsonPathText(amountField), 1, 1, 64);
        int next = Math.clamp(amount + (verticalAmount > 0 ? 1 : -1), 1, 64);
        if (next == amount) {
            return false;
        }
        if (deferResourceMutation(() -> changeTradePreviewItemAmount(mouseX, mouseY, verticalAmount))) {
            return true;
        }
        captureResourceSnapshot();
        putJsonText(amountField, String.valueOf(next));
        selectTradeOffer(tradeOfferIndex(itemField), itemField);
        return true;
    }

    protected boolean changeTradePreviewTradeScroll(int mouseX, int mouseY, double verticalAmount) {
        int maxOffset = Math.max(0, tradeOfferCount() - 6);
        if (maxOffset <= 0 || !inside(mouseX, mouseY, tradePreviewX + 5 * tradePreviewScale, tradePreviewY + 18 * tradePreviewScale, 96 * tradePreviewScale, 122 * tradePreviewScale)) {
            return false;
        }
        int next = Math.clamp(tradePreviewOfferScroll + (verticalAmount > 0 ? -1 : 1), 0, maxOffset);
        if (next == tradePreviewOfferScroll) {
            return false;
        }
        tradePreviewOfferScroll = next;
        return true;
    }

    protected String tradePreviewItemFieldAt(int mouseX, int mouseY) {
        for (TradeItemSlot slot : tradeVisibleItemSlots()) {
            if (slot.rect().contains(mouseX, mouseY)) {
                return slot.field();
            }
        }
        return "";
    }

    protected List<TradeItemSlot> tradeVisibleItemSlots() {
        List<TradeItemSlot> slots = new ArrayList<>();
        int inset = Math.max(1, tradePreviewScale);
        int size = 16 * tradePreviewScale + inset * 2;
        for (int i = 0; i < tradePreviewVisibleOffers; i++) {
            int offerIndex = tradePreviewOfferOffset + i;
            int rowY = tradePreviewY + (18 + i * 20) * tradePreviewScale + tradePreviewScale;
            addTradeItemSlot(slots, offerIndex, "cost", tradePreviewX + 10 * tradePreviewScale - inset, rowY + 2 * tradePreviewScale - inset, size);
            addTradeItemSlot(slots, offerIndex, "cost2", tradePreviewX + 40 * tradePreviewScale - inset, rowY + 2 * tradePreviewScale - inset, size);
            addTradeItemSlot(slots, offerIndex, "result", tradePreviewX + 73 * tradePreviewScale - inset, rowY + 2 * tradePreviewScale - inset, size);
        }
        return slots;
    }

    protected void addTradeItemSlot(List<TradeItemSlot> slots, int offerIndex, String key, int x, int y, int size) {
        String field = "offers." + offerIndex + "." + key;
        slots.add(new TradeItemSlot(field, new SlotInteractionGrid.SlotRect(field.hashCode(), x, y, size)));
    }

    protected int tradeOfferIndex(String field) {
        if (field == null || !field.startsWith("offers.")) {
            return selectedTradeOfferIndex();
        }
        String[] parts = field.split("\\.");
        return parts.length > 1 && isIndex(parts[1]) ? Integer.parseInt(parts[1]) : selectedTradeOfferIndex();
    }

    protected String tradePreviewAmountField(String field) {
        if (field == null) {
            return "";
        }
        if (field.endsWith(".cost")) {
            return field + "Amount";
        }
        if (field.endsWith(".cost2")) {
            return field + "Amount";
        }
        if (field.endsWith(".result")) {
            return field + "Amount";
        }
        return "";
    }

    protected List<String> tradeFields() {
        List<String> fields = new ArrayList<>(List.of("displayName", "profession", "villagerType", "level", "maxUses", "restockTicks", "lootTable"));
        if (selectedTradeOfferIndex() >= 0) {
            int index = selectedTradeOfferIndex();
            fields.add("offers." + index + ".weight");
            if (!selectedTradeItemField.isBlank()) {
                fields.add(selectedTradeItemField);
                fields.add(tradePreviewAmountField(selectedTradeItemField));
            }
        }
        fields.addAll(List.of("hooks.openAction", "hooks.completeAction", "hooks.deniedAction"));
        return fields;
    }
}
