package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.data.flow.OptionCatalogLoader;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioPanelState;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import redxax.restudio.Remodel.minecraft.MinecraftGameEntities;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DoubleSliderWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class NpcDesignerScreen extends FocusedJsonResourceDesignerScreen {
    private static final String ENTITY_TYPE_OPTIONS_SOURCE = "server:minecraft:entity_type";
    private static final int EQUIPMENT_SLOT_SIZE = 24;
    private static final int PREVIEW_PADDING = 24;
    private EquipmentImages equipmentImages;
    private boolean equipmentClosed;

    private record EquipmentImages(MinecraftGameAssets assets, long revision, long lifecycle, Map<String, EquipmentTexture> textures) {
    }

    private static final class EquipmentTexture {
        private Async<MinecraftGameAssets.SpriteImage> pending;
        private MinecraftGameAssets.SpriteImage image;
        private boolean settled;
        private long retryAt;
    }
    private static final List<String> FALLBACK_ENTITY_TYPE_OPTIONS = List.of(
        "allay", "armadillo", "armor_stand", "axolotl", "bat", "bee",
        "blaze", "bogged", "breeze", "camel", "cat", "cave_spider",
        "chicken", "cod", "copper_golem", "cow", "creaking", "creeper",
        "dolphin", "donkey", "drowned", "elder_guardian", "ender_dragon", "enderman",
        "endermite", "evoker", "fox", "frog", "ghast", "giant",
        "glow_squid", "goat", "guardian", "happy_ghast", "hoglin", "horse",
        "husk", "illusioner", "iron_golem", "llama", "magma_cube", "mooshroom",
        "mule", "ocelot", "panda", "parrot", "phantom", "pig",
        "piglin", "piglin_brute", "pillager", "player", "polar_bear", "pufferfish",
        "rabbit", "ravager", "salmon", "sheep", "shulker", "silverfish",
        "skeleton", "skeleton_horse", "slime", "sniffer", "snow_golem", "spider",
        "squid", "stray", "strider", "tadpole", "trader_llama", "tropical_fish",
        "turtle", "vex", "villager", "vindicator", "wandering_trader", "warden",
        "witch", "wither", "wither_skeleton", "wolf", "zoglin", "zombie",
        "zombie_horse", "zombie_villager", "zombified_piglin"
    );

    protected EntityPreviewWidget npcEntityPreview;
    private final Map<String, ItemIconPreview.Projection> equipmentProjections = new LinkedHashMap<>();
    private final Map<String, MinecraftRenderItem> equipmentItems = new LinkedHashMap<>();
    private Map<String, Object> previewTag = Map.of();
    private String previewSkinName = "";
    private MinecraftRenderEntity previewEntity;
    private Map<String, Object> entityTag;
    protected final Map<String, IconButton> npcEquipmentButtons = new LinkedHashMap<>();

    protected record NpcEquipmentControl(String field, String label, String slotTexture) {
    }

    public NpcDesignerScreen(StudioScreen owner, String resourceId, JsonObject resource, String serverId, Object parent) {
        super(owner, ReSyncResourceDragPayload.NPC_DEFINITION, resourceId, resource, serverId, parent);
        ensureEntityTypeCatalogLoaded();
    }

    @Override
    protected int previewLeftReserve() {
        return host != null ? host.studioContentBrowserWidth() : 0;
    }

    @Override
    protected void renderResourcePreview(IDrawContext context, int previewX, int previewY, int previewWidth, int previewHeight, int mouseX, int mouseY, int text, int muted) {
        renderNpcRealPreview(context, previewX, previewY, previewWidth, previewHeight, mouseX, mouseY, text, muted);
    }

    @Override
    protected List<String> editorFields() {
        return npcFields();
    }

    @Override
    protected boolean editorUsesDisplayName() {
        return true;
    }

    @Override
    protected List<ResourcePanelSection> editorSections(List<String> fields) {
        return appendRemainingSections(List.of(
            new ResourcePanelSection("Appearance", fields.stream().filter(field -> List.of("displayName", "nametag", "entityType", "skin.username").contains(field)).toList(), true),
            new ResourcePanelSection("Behavior", fields.stream().filter(field -> List.of("ai", "gravity", "invulnerable", "followPlayer", "followRange", "hooks.damageAction").contains(field)).toList()),
            new ResourcePanelSection("Links", List.of("links")),
            new ResourcePanelSection("Interaction", List.of("hooks.interactAction", "hooks.rightClickAction", "hooks.leftClickAction")),
            new ResourcePanelSection("Lifecycle", List.of("hooks.spawnAction", "hooks.deathAction", "hooks.despawnAction"))
        ), fields);
    }

    @Override
    protected void sanitizeLegacyResourceFields() {
        if (npcPlayerEntityType()) {
            resource.addProperty("ai", false);
        }
    }

    @Override
    protected AnimatedWidget customFieldRow(String field, String label, int rowWidth) {
        if ("followRange".equals(field)) {
            return npcFollowRangeSliderRow(label, rowWidth);
        }
        if ("entityType".equals(field)) {
            return entityTypeFieldRow(field, label, rowWidth);
        }
        return null;
    }

    @Override
    protected boolean remountPanelOnFieldReload() {
        return true;
    }

    @Override
    protected List<String> customSelectorOptions(String field) {
        return switch (field) {
            case "entityType" -> entityTypeOptions();
            case "nametag" -> jsonResourceOptions(ReSyncResourceType.HOLOGRAM_DEFINITION);
            default -> null;
        };
    }

    @Override
    protected String customSelectorCatalogSource(String field) {
        return switch (field) {
            case "entityType" -> ENTITY_TYPE_OPTIONS_SOURCE;
            default -> null;
        };
    }

    @Override
    protected String selectorCreateResourceType(String field) {
        return "nametag".equals(field) ? ReSyncResourceDragPayload.HOLOGRAM_DEFINITION : super.selectorCreateResourceType(field);
    }

    @Override
    protected boolean customRebuildOnSelection(String field) {
        return "entityType".equals(field);
    }

    @Override
    protected void onSelectorValueChanged(String field, String value) {
        if (value == null || value.isBlank() || "none".equalsIgnoreCase(value)) {
            return;
        }
        if ("dialog".equals(field) || "links.dialog".equals(field)) {
            removeJsonPath("tradeProfile");
            removeJsonPath("links.tradeProfile");
        } else if ("tradeProfile".equals(field) || "links.tradeProfile".equals(field)) {
            removeJsonPath("dialog");
            removeJsonPath("links.dialog");
        }
    }

    @Override
    protected boolean handleSpecialJsonTextWrite(String field, String value) {
        if ("nametag".equals(field)) {
            putJsonPathText(field, value == null || "none".equalsIgnoreCase(value) ? "" : value);
            return true;
        }
        if (!"skin.username".equals(field) || value == null || value.isBlank()) {
            return false;
        }
        clearNpcSkinSources("skin.uuid", "skin.texture", "skin.signature", "skinUuid", "skinTexture", "skinSignature");
        putJsonPathText(field, value);
        return true;
    }

    private void clearNpcSkinSources(String... fields) {
        for (String field : fields) {
            removeJsonPath(field);
        }
    }

    @Override
    protected String fieldLabel(String field) {
        return switch (field) {
            case "displayName" -> "NPC Name";
            case "skin.username" -> "Username";
            case "nametag" -> "Hologram";
            default -> super.fieldLabel(field);
        };
    }

    @Override
    protected String jsonResourceDescription(String field, String label) {
        if (field == null) {
            return super.jsonResourceDescription(null, label);
        }
        return switch (field) {
            case "displayName" -> "Name shown above the NPC.\nAlso used in the designer preview.\nLeave empty to hide the name.";
            case "nametag" -> "Formatted nametag attached above this NPC.\nChoose None to use its normal display name.";
            case "entityType" -> "Minecraft entity used for this NPC.\nPlayer NPCs use Username for their skin.";
            case "ai" -> "Normal mob behavior.\nOn: the NPC can move and act on its own.\nOff: mob AI stays disabled.";
            case "gravity" -> "Controls whether gravity moves the NPC.\nTurn off to keep it from falling when unsupported.";
            case "invulnerable" -> "Prevents damage from reducing the NPC's health.\nDamage actions still receive attempted hits.";
            case "followPlayer" -> "Turns the NPC toward the nearest player.\nThe NPC looks at them without walking toward them.";
            case "followRange" -> "Maximum distance for Look At Player.\nThe nearest player within this many blocks becomes the target.";
            case "skin.username" -> "Minecraft username used for the player skin.\nOnly applies when Entity is Player.\nLeave empty to use the default skin.";
            case "dialog" -> "Dialog opened when a player interacts with the NPC.\nChoosing a dialog clears the trade profile.";
            case "tradeProfile" -> "Trades opened when a player interacts with the NPC.\nVillagers receive the trades directly; other NPCs open them virtually.";
            case "lootTable" -> "Items dropped when the NPC dies.\nLinked loot replaces the entity's normal drops.";
            case "links" -> "Choose Dialog, Trade, or Loot Table to edit its link.\nDialog and Trade replace each other. Loot Table is independent.\nNone clears all links.";
            case "equipment.mainHand" -> "Item held in the NPC's main hand.";
            case "equipment.offHand" -> "Item held in the NPC's off hand.";
            case "equipment.helmet" -> "Item worn in the NPC's helmet slot.";
            case "equipment.chestplate" -> "Item worn in the NPC's chestplate slot.";
            case "equipment.leggings" -> "Item worn in the NPC's leggings slot.";
            case "equipment.boots" -> "Item worn in the NPC's boots slot.";
            case "hooks.spawnAction" -> "Action run after this NPC is summoned.\nReceives the NPC and summon location.";
            case "hooks.interactAction" -> "Action run for every player interaction.\nRuns for both left and right clicks.";
            case "hooks.rightClickAction" -> "Action run when a player right-clicks the NPC.";
            case "hooks.leftClickAction" -> "Action run when a player left-clicks the NPC.";
            case "hooks.damageAction" -> "Action run whenever the NPC receives a damage attempt.\nIncludes the damager, damage amount, cause, and cancelled state.";
            case "hooks.deathAction" -> "Action run when the NPC dies.\nIncludes the killer and generated drops.";
            case "hooks.despawnAction" -> "Action run when the NPC is removed with the despawn command.";
            default -> super.jsonResourceDescription(field, label);
        };
    }

    @Override
    protected boolean handleResourceMouseClicked(ReMouseEvent event) {
        ensureNpcEquipmentButtons();
        if (event.button() == ReMouseButton.RIGHT) {
            for (Map.Entry<String, IconButton> entry : npcEquipmentButtons.entrySet()) {
                if (!entry.getValue().isMouseOver(event.x(), event.y())) {
                    continue;
                }
                captureResourceSnapshot();
                putJsonText(entry.getKey(), "");
                refreshNpcEquipmentButtons();
                return true;
            }
        }
        for (IconButton button : npcEquipmentButtons.values()) {
            if (button.mouseClicked(event.retarget(button, event.x(), event.y()))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void renderStudioOverlay(IDrawContext context, int mouseX, int mouseY, float delta) {
        for (IconButton button : npcEquipmentButtons.values()) {
            button.renderHintOverlay(context);
        }
        super.renderStudioOverlay(context, mouseX, mouseY, delta);
    }

    @Override
    protected String defaultFunctionInputContext() {
        return "npc";
    }

    @Override
    protected String resourceDisplayName() {
        return "NPC";
    }

    protected AnimatedWidget entityTypeFieldRow(String field, String label, int rowWidth) {
        ensureEntityTypeCatalogLoaded();
        String selected = jsonPathText(field);
        AnimatedButton button = new AnimatedButton.Builder()
            .label(selectorLabel(field, selected))
            .size(174, 18)
            .entranceAnimation(false)
            .build();
        registerResourceSelectorButton(field, button);
        button.setAction(() -> openEntityTypeSelector(field, button.getX(), button.getY() + button.getHeight()));
        return studioPanelState.row(label, button, rowWidth, jsonResourceDescription(field, label));
    }

    protected AnimatedWidget npcFollowRangeSliderRow(String label, int rowWidth) {
        int range = parseInt(jsonPathText("followRange"), 12, 1, 64);
        DoubleSliderWidget[] ref = new DoubleSliderWidget[1];
        DoubleSliderWidget slider = new DoubleSliderWidget.Builder()
            .label("Range " + range)
            .value((range - 1) / 63.0)
            .size(rowWidth, ReSyncStudioPanelState.FIELD_HEIGHT)
            .onChange(() -> {
                DoubleSliderWidget widget = ref[0];
                if (widget == null) {
                    return;
                }
                int next = Math.clamp(1 + (int) Math.round(widget.getValue() * 63.0), 1, 64);
                widget.label = "Range " + next;
                JsonObject saved = resourceEditHistory.savedSnapshot();
                boolean defaultRange = next == 12 && !(saved == null ? resource : saved).has("followRange");
                String value = defaultRange ? "" : String.valueOf(next);
                if (!value.equals(jsonPathText("followRange"))) putJsonText("followRange", value);
            })
            .build();
        ref[0] = slider;
        ReSyncStudioPanelState.disableEntrance(slider);
        return studioPanelState.row(label, slider, rowWidth, jsonResourceDescription("followRange", label));
    }

    protected List<String> entityTypeOptions() {
        ensureEntityTypeCatalogLoaded();
        List<String> values = OptionCatalogCache.getInstance().getValues(serverId, ENTITY_TYPE_OPTIONS_SOURCE);
        if (!values.isEmpty()) {
            LinkedHashSet<String> options = new LinkedHashSet<>(values);
            options.add("player");
            return new ArrayList<>(options);
        }
        return FALLBACK_ENTITY_TYPE_OPTIONS;
    }

    protected void ensureEntityTypeCatalogLoaded() {
        OptionCatalogLoader.preload(serverId, ENTITY_TYPE_OPTIONS_SOURCE);
    }

    protected void openEntityTypeSelector(String field, int mouseX, int mouseY) {
        String selected = jsonPathText(field);
        ItemSelectorWidget selector = new ItemSelectorWidget.Builder(this)
            .size(220, 240)
            .dismissOnSelect(true)
            .emptyMessage("No Entities")
            .asyncItems(OptionCatalogSelector.refreshAction(serverId, ENTITY_TYPE_OPTIONS_SOURCE),
                () -> OptionCatalogSelector.snapshot(serverId, ENTITY_TYPE_OPTIONS_SOURCE, Map.of(), this::entityTypeOptions,
                    () -> jsonPathText(field), value -> applyEntityTypeSelection(field, value), "No Entities"))
            .build();
        showStudioSelector(selector, OptionCatalogSelector.label(serverId, ENTITY_TYPE_OPTIONS_SOURCE, selected), mouseX, mouseY);
    }

    protected void applyEntityTypeSelection(String field, String value) {
        if (!isRealOption(value)) {
            return;
        }
        putJsonText(field, value);
        if ("minecraft:player".equals(normalizedNpcEntityType(value))) {
            putJsonPathText("ai", "false");
        }
        reloadFields();
    }

    protected void renderNpcRealPreview(IDrawContext context, int previewX, int previewY, int previewWidth, int previewHeight, int mouseX, int mouseY, int text, int muted) {
        prepareNpcEquipmentTextures();
        if (npcEntityPreview == null) {
            npcEntityPreview = new EntityPreviewWidget();
            npcEntityPreview.setMaximumSize(Integer.MAX_VALUE);
            npcEntityPreview.setPreviewPadding(PREVIEW_PADDING);
        }
        npcEntityPreview.setSkinName(jsonPathText("skin.username"));
        Map<String, Object> tag = npcEntityPreviewTag();
        String entityType = normalizedNpcEntityType();
        String displayName = firstFilled(jsonPathText("displayName"), id);
        boolean baby = npcBaby();
        if (previewEntity == null || !entityType.equals(previewEntity.id()) || !displayName.equals(previewEntity.name()) || baby != previewEntity.baby() || tag != entityTag) {
            entityTag = tag;
            previewEntity = MinecraftGameEntities.of(entityType, displayName, null, null, false, baby, tag);
            npcEntityPreview.setEntity(previewEntity);
        }
        npcEntityPreview.setPosition(previewX, previewY);
        npcEntityPreview.setSize(previewWidth, previewHeight);
        npcEntityPreview.render(context, mouseX, mouseY, 0f);
        ensureNpcEquipmentButtons();
        layoutNpcEquipmentButtons(previewX, previewY, previewWidth, previewHeight);
        refreshNpcEquipmentButtons();
        for (IconButton button : npcEquipmentButtons.values()) {
            button.render(context, mouseX, mouseY, 0f);
        }
    }

    protected void ensureNpcEquipmentButtons() {
        if (!npcEquipmentButtons.isEmpty()) {
            return;
        }
        for (NpcEquipmentControl control : npcEquipmentControls()) {
            IconButton button = new IconButton.Builder()
                .identifier(npcEquipmentSlotTexture(control))
                .label("")
                .size(EQUIPMENT_SLOT_SIZE, EQUIPMENT_SLOT_SIZE)
                .iconSize(16)
                .iconPadding(5)
                .active(false)
                .inClickableWhenInactive(true)
                .roundedCorners(false)
                .entranceAnimation(false)
                .hint(npcEquipmentHint(control, ""))
                .onClick(() -> showRecipeMaterialSelector(control.field(), buttonX(control.field()), buttonY(control.field())))
                .build();
            npcEquipmentButtons.put(control.field(), button);
        }
    }

    protected int buttonX(String field) {
        IconButton button = npcEquipmentButtons.get(field);
        return button != null ? button.getX() : 0;
    }

    protected int buttonY(String field) {
        IconButton button = npcEquipmentButtons.get(field);
        return button != null ? button.getY() + button.getHeight() : 0;
    }

    protected void layoutNpcEquipmentButtons(int previewX, int previewY, int previewWidth, int previewHeight) {
        int slotSize = EQUIPMENT_SLOT_SIZE;
        int gap = 5;
        int centerX = previewX + previewWidth / 2;
        int centerY = previewY + previewHeight / 2;
        int modelSize = Math.max(1, Math.min(previewWidth, previewHeight) - PREVIEW_PADDING * 2);
        int handOffset = Math.max(70, modelSize / 4);
        int armorX = Math.max(previewX + 14, centerX - handOffset - 36);
        int armorTop = Math.max(previewY + 18, centerY - (slotSize * 4 + gap * 3) / 2);
        List<NpcEquipmentControl> controls = npcEquipmentControls();
        for (int index = 2; index < controls.size(); index++) {
            positionNpcEquipmentButton(controls.get(index).field(), armorX, armorTop + (index - 2) * (slotSize + gap), slotSize, slotSize);
        }
        int handY = armorTop + 4 * (slotSize + gap);
        positionNpcEquipmentButton(controls.get(0).field(), Math.max(previewX + 14, centerX - handOffset), handY, slotSize, slotSize);
        positionNpcEquipmentButton(controls.get(1).field(), Math.min(previewX + previewWidth - slotSize - 14, centerX + handOffset - slotSize), handY, slotSize, slotSize);
    }

    protected void positionNpcEquipmentButton(String field, int x, int y, int width, int height) {
        IconButton button = npcEquipmentButtons.get(field);
        if (button == null) {
            return;
        }
        button.setPosition(x, y);
        button.setSize(width, height);
    }

    protected void refreshNpcEquipmentButtons() {
        for (NpcEquipmentControl control : npcEquipmentControls()) {
            IconButton button = npcEquipmentButtons.get(control.field());
            if (button == null) {
                continue;
            }
            String item = jsonPathText(control.field()).trim();
            MinecraftRenderItem preview = equipmentItems.get(control.field().substring("equipment.".length()));
            button.setIcon(npcEquipmentSlotTexture(control));
            button.setItemIcon(preview);
            button.setMessage("");
            button.setHint(npcEquipmentHint(control, item));
        }
    }

    protected String npcEquipmentHint(NpcEquipmentControl control, String item) {
        String state = item == null || item.isBlank() ? "Empty" : recipeItemSelectorLabel(item);
        return control.label() + " · " + state + "\n" + jsonResourceDescription(control.field(), control.label()) + "\nClick to choose. Right click to clear.";
    }

    private static final List<NpcEquipmentControl> EQUIPMENT_CONTROLS = List.of(
            new NpcEquipmentControl("equipment.mainHand", "Main Hand", "sword"),
            new NpcEquipmentControl("equipment.offHand", "Off Hand", "shield"),
            new NpcEquipmentControl("equipment.helmet", "Helmet", "helmet"),
            new NpcEquipmentControl("equipment.chestplate", "Chestplate", "chestplate"),
            new NpcEquipmentControl("equipment.leggings", "Leggings", "leggings"),
            new NpcEquipmentControl("equipment.boots", "Boots", "boots")
    );

    protected List<NpcEquipmentControl> npcEquipmentControls() {
        return EQUIPMENT_CONTROLS;
    }

    protected Identifier npcEquipmentSlotTexture(NpcEquipmentControl control) {
        EquipmentTexture texture = equipmentImages == null ? null : equipmentImages.textures().get(control.slotTexture());
        return texture == null || texture.image == null ? null : texture.image.image();
    }

    private void prepareNpcEquipmentTextures() {
        if (equipmentClosed) return;
        MinecraftGameAssets assets = getGameAssets();
        long revision = assets != null ? assets.contentRevision() : 0L;
        if (equipmentImages == null || equipmentImages.assets() != assets || equipmentImages.revision() != revision
                || !isResourceLifecycle(equipmentImages.lifecycle())) {
            releaseNpcEquipmentTextures();
            Map<String, EquipmentTexture> textures = new LinkedHashMap<>();
            for (NpcEquipmentControl control : npcEquipmentControls()) textures.put(control.slotTexture(), new EquipmentTexture());
            equipmentImages = new EquipmentImages(assets, revision, resourceLifecycle(), textures);
        }
        if (assets == null || !assets.supportsSprites()) return;
        EquipmentImages images = equipmentImages;
        long now = System.currentTimeMillis();
        for (Map.Entry<String, EquipmentTexture> slot : images.textures().entrySet()) {
            EquipmentTexture texture = slot.getValue();
            if (texture.settled || texture.pending != null) continue;
            if (now < texture.retryAt) {
                FrameSchedule.deadline(texture.retryAt);
                continue;
            }
            MinecraftAssetReference reference = assets.asset("minecraft", "textures/gui/sprites/container/slot/" + slot.getKey() + ".png");
            if (assets.pending(reference)) {
                assets.getImageId(reference);
                FrameSchedule.animate();
                continue;
            }
            try {
                texture.pending = assets.loadSprite(reference, revision);
                texture.pending.whenComplete((image, failure) -> ScreenManager.getInstance().execute(() ->
                    completeNpcEquipmentTexture(images, texture, image, failure)));
            } catch (RuntimeException failure) {
                completeNpcEquipmentTexture(images, texture, null, failure);
            }
        }
    }

    private void completeNpcEquipmentTexture(EquipmentImages images, EquipmentTexture texture, MinecraftGameAssets.SpriteImage image, Throwable failure) {
        if (equipmentClosed || equipmentImages != images || !isResourceLifecycle(images.lifecycle())
                || getGameAssets() != images.assets() || images.assets().contentRevision() != images.revision()) {
            if (image != null) image.close();
            FrameSchedule.request();
            return;
        }
        texture.pending = null;
        if (failure == null && image != null && image.revision() == images.revision() && image.image() != null) {
            texture.image = image;
            texture.settled = true;
        } else {
            if (image != null) image.close();
            texture.settled = failure == null;
            if (!texture.settled) texture.retryAt = System.currentTimeMillis() + 1000L;
        }
        FrameSchedule.request();
    }

    private void releaseNpcEquipmentTextures() {
        EquipmentImages images = equipmentImages;
        equipmentImages = null;
        if (images == null) return;
        for (EquipmentTexture texture : images.textures().values()) {
            if (texture.pending != null) texture.pending.cancel();
            if (texture.image != null) texture.image.close();
        }
    }

    protected boolean npcBaby() {
        String value = firstFilled(jsonPathText("baby"), jsonPathText("isBaby"), jsonPathText("IsBaby"));
        return "true".equalsIgnoreCase(value) || "yes".equalsIgnoreCase(value) || "1".equals(value);
    }

    protected Map<String, Object> npcEntityPreviewTag() {
        boolean changed = false;
        for (NpcEquipmentControl control : npcEquipmentControls()) {
            String key = control.field().substring("equipment.".length());
            String item = jsonPathText(control.field()).trim();
            ItemIconPreview.Projection projection = item.isBlank() ? null : ItemIconPreview.project(serverId, item);
            if (equipmentProjections.get(key) == projection) continue;
            changed = true;
            if (projection == null) {
                equipmentProjections.remove(key);
                equipmentItems.remove(key);
            } else {
                equipmentProjections.put(key, projection);
                equipmentItems.put(key, projection.toRenderItem());
            }
        }
        String skinName = jsonPathText("skin.username").trim();
        if (!skinName.equals(previewSkinName)) changed = true;
        if (changed) {
            previewSkinName = skinName;
            LinkedHashMap<String, Object> tag = new LinkedHashMap<>();
            if (!equipmentItems.isEmpty()) tag.put("equipment", Map.copyOf(equipmentItems));
            if (!skinName.isBlank()) {
                tag.put("skin", Map.of("username", skinName));
                tag.put("skinUsername", skinName);
            }
            previewTag = Map.copyOf(tag);
        }
        return previewTag;
    }

    @Override
    public void close() {
        closePreview();
        super.close();
    }

    @Override
    public void closed() {
        closePreview();
        super.closed();
    }

    @Override
    public void removed() {
        closePreview();
        super.removed();
    }

    private void closePreview() {
        equipmentClosed = true;
        releaseNpcEquipmentTextures();
        if (npcEntityPreview != null) npcEntityPreview.close();
    }

    protected String normalizedNpcEntityType() {
        return normalizedNpcEntityType(jsonPathText("entityType"));
    }

    private String normalizedNpcEntityType(String value) {
        String entityType = value.trim();
        if (entityType.isBlank()) {
            entityType = "villager";
        }
        entityType = entityType.toLowerCase(Locale.ROOT).replace(' ', '_');
        return entityType.contains(":") ? entityType : "minecraft:" + entityType;
    }

    protected boolean npcPlayerEntityType() {
        return "minecraft:player".equals(normalizedNpcEntityType());
    }

    protected List<String> npcFields() {
        List<String> fields = new ArrayList<>(List.of(
            "displayName", "nametag", "entityType", "ai", "gravity", "invulnerable", "followPlayer", "followRange", "links", "hooks.spawnAction", "hooks.interactAction",
            "hooks.rightClickAction", "hooks.leftClickAction", "hooks.damageAction", "hooks.deathAction", "hooks.despawnAction"
        ));
        if (npcPlayerEntityType()) {
            fields.remove("ai");
            fields.add(2, "skin.username");
        }
        return fields;
    }
}
