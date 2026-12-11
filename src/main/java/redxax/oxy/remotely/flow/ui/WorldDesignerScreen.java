package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.world.WorldDashboardEntry;
import redxax.oxy.remotely.data.flow.world.WorldInventoryGroup;
import redxax.oxy.remotely.data.flow.world.WorldOperationResult;
import redxax.oxy.remotely.data.flow.world.WorldProfileSettings;
import redxax.oxy.remotely.data.flow.world.WorldRegistryEntry;
import redxax.oxy.remotely.data.flow.world.WorldRegistryJson;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.data.FlowWorkspaceDocument;
import redxax.oxy.remotely.flow.ui.studio.ReSyncCollaborativeView;
import redxax.oxy.remotely.flow.ui.studio.ReSyncContentBrowserWidget;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioPanelState;
import redxax.oxy.remotely.flow.ui.studio.StudioHeaderProvider;
import redxax.oxy.remotely.flow.ui.studio.StudioSaveProvider;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import redxax.oxy.remotely.flow.ui.studio.StudioSelectorView;
import redxax.oxy.remotely.flow.ui.studio.WorldResourceCreator;
import redxax.oxy.remotely.flow.ui.studio.WorldStudioDocumentView;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.desktop.DesktopWindowBehaviorProvider;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsForm;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.JsonTreeParser;
import restudio.rescreen.util.Notification;
import restudio.resync.flow.workspace.WorkspacePatch;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import static restudio.rescreen.config.Config.desktopMode;

public class WorldDesignerScreen extends StudioScreen implements DesktopWindowBehaviorProvider, StudioHeaderProvider, StudioSaveProvider, StudioSelectorView, WorldStudioDocumentView, ReSyncCollaborativeView {
    private static final List<String> DIFFICULTY_OPTIONS = List.of("PEACEFUL", "EASY", "NORMAL", "HARD");
    private static final List<String> GAME_MODE_OPTIONS = List.of("SURVIVAL", "CREATIVE", "ADVENTURE", "SPECTATOR");
    private static final List<String> EDITABLE_WORLD_FIELDS = List.of(
        "difficulty", "isolatedPlayerState", "timeLockEnabled", "lockedTime", "weatherLockEnabled", "lockedStorm", "lockedThundering");
    private static final List<String> EDITABLE_PROFILE_FIELDS = List.of(
        "alias", "hidden", "accessPermission", "bypassPermission", "respawnWorld", "forceGameMode", "gameMode",
        "customSpawnEnabled", "spawnX", "spawnY", "spawnZ", "spawnYaw", "spawnPitch", "pvpEnabled",
        "keepSpawnLoaded", "autoSaveEnabled", "animalSpawnsEnabled", "monsterSpawnsEnabled", "hungerEnabled",
        "autoHealEnabled", "bedRespawnEnabled", "anchorRespawnEnabled", "nonLivingEntitySpawnsEnabled",
        "arrivalMessage", "denyMessage", "inventoryGroupId", "linkedNetherWorld", "linkedEndWorld", "linkedOverworld",
        "netherScale", "endScale", "autoLinkNetherPortal", "autoLinkEndPortal");

    private final String worldName;
    private final String serverId;
    private final Object parent;
    protected final StudioScreen host;
    private final Container detailPane;
    private final List<AnimatedWidget> groupWidgets = new ArrayList<>();
    private boolean showingGroups;
    private MountableButtonWidget worldSummary;
    private final SquareButtonWidget saveWorldAction = new SquareButtonWidget.Builder().imagePath("save.png").hint("Save")
        .accentType(ThemeManager.getAccent("nice")).entranceAnimation(false).onClick(this::requestStudioSave).build();
    private Setting savedGroups;
    private final Map<String, MountableButtonWidget> groupRows = new LinkedHashMap<>();
    private final VersionedEditorDraft<JsonObject> worldDraft;
    private final List<AnimatedWidget> detailWidgets = new ArrayList<>();
    private SquareButtonWidget actionsButton;
    private ItemSelectorWidget activePlayerSelector;
    private WorldDetailForm detailForm;
    private final History<JsonObject> worldHistory = documentHistory(this::worldDocumentSnapshot, this::restoreWorldDocument,
        this::collaborationEditVersion, (current, saved) -> editableWorldDocument(current).equals(editableWorldDocument(saved)));
    private final HistoryRebaseCoordinator<JsonObject> historyRebase;
    private volatile long collaborationLifecycle = 1L;
    private boolean worldHistoryReady;
    private boolean applyingWorldDocument;
    private boolean applyingCollaborationDocument;
    private boolean initialized;
    private WorldRegistryEntry encodedWorld;
    private long encodedWorldUpdatedAt;
    private JsonObject encodedWorldDocument;
    private int x;
    private int y;
    private int width;
    private int height;
    private int viewportWidth;
    private int viewportHeight;
    private int fittedWidth = -1;

    @Override
    public JsonObject collaborationDocument() {
        WorldRegistryEntry world = liveWorld();
        return world != null ? worldDocument(world) : null;
    }

    private WorldRegistryEntry liveWorld() {
        FlowManager manager = worldManager();
        return manager != null ? manager.getWorld(serverId, worldName) : null;
    }

    private JsonObject worldDocument(WorldRegistryEntry world) {
        JsonObject document = encodedWorldDocument(world);
        if (detailForm == null) {
            return document;
        }
        WorldProfileSettings profile = world.getProfileSettings();
        JsonObject profileDocument = document.getAsJsonObject("profileSettings");
        if (profileDocument == null) {
            profileDocument = new JsonObject();
            document.add("profileSettings", profileDocument);
        }
        profileDocument.addProperty("alias", detailForm.alias.getText());
        profileDocument.addProperty("hidden", detailForm.hidden.getValue());
        profileDocument.addProperty("accessPermission", detailForm.accessPermission.getText());
        profileDocument.addProperty("bypassPermission", detailForm.bypassPermission.getText());
        profileDocument.addProperty("respawnWorld", safeText(detailForm.respawnWorld.value()));
        profileDocument.addProperty("forceGameMode", detailForm.forceGameMode.getValue());
        profileDocument.addProperty("gameMode", safeText(detailForm.gameMode.value()));
        profileDocument.addProperty("customSpawnEnabled", detailForm.customSpawn.getValue());
        profileDocument.addProperty("spawnX", valueOr(detailForm.spawnX, profile.getSpawnX()));
        profileDocument.addProperty("spawnY", valueOr(detailForm.spawnY, profile.getSpawnY()));
        profileDocument.addProperty("spawnZ", valueOr(detailForm.spawnZ, profile.getSpawnZ()));
        profileDocument.addProperty("spawnYaw", floatValueOr(detailForm.spawnYaw, profile.getSpawnYaw()));
        profileDocument.addProperty("spawnPitch", floatValueOr(detailForm.spawnPitch, profile.getSpawnPitch()));
        profileDocument.addProperty("pvpEnabled", detailForm.pvp.getValue());
        profileDocument.addProperty("keepSpawnLoaded", detailForm.keepSpawn.getValue());
        profileDocument.addProperty("autoSaveEnabled", detailForm.autoSave.getValue());
        profileDocument.addProperty("animalSpawnsEnabled", detailForm.animals.getValue());
        profileDocument.addProperty("monsterSpawnsEnabled", detailForm.monsters.getValue());
        profileDocument.addProperty("hungerEnabled", detailForm.hunger.getValue());
        profileDocument.addProperty("autoHealEnabled", detailForm.autoHeal.getValue());
        profileDocument.addProperty("bedRespawnEnabled", detailForm.bedRespawn.getValue());
        profileDocument.addProperty("anchorRespawnEnabled", detailForm.anchorRespawn.getValue());
        profileDocument.addProperty("nonLivingEntitySpawnsEnabled", detailForm.miscSpawns.getValue());
        profileDocument.addProperty("arrivalMessage", detailForm.arrivalMessage.getText());
        profileDocument.addProperty("denyMessage", detailForm.denyMessage.getText());
        profileDocument.addProperty("inventoryGroupId", inventoryGroupStoredValue(detailForm.inventoryGroup.value()));
        profileDocument.addProperty("linkedNetherWorld", safeText(detailForm.netherWorld.value()));
        profileDocument.addProperty("linkedEndWorld", safeText(detailForm.endWorld.value()));
        profileDocument.addProperty("linkedOverworld", safeText(detailForm.overworld.value()));
        profileDocument.addProperty("netherScale", valueOr(detailForm.netherScale, profile.getNetherScale()));
        profileDocument.addProperty("endScale", valueOr(detailForm.endScale, profile.getEndScale()));
        profileDocument.addProperty("autoLinkNetherPortal", detailForm.autoNether.getValue());
        profileDocument.addProperty("autoLinkEndPortal", detailForm.autoEnd.getValue());
        document.addProperty("difficulty", safeText(detailForm.difficulty.value()));
        document.addProperty("isolatedPlayerState", detailForm.isolated.getValue());
        document.addProperty("timeLockEnabled", detailForm.timeLock.getValue());
        document.addProperty("lockedTime", longValueOr(detailForm.lockedTime, world.getLockedTime()));
        document.addProperty("weatherLockEnabled", detailForm.weatherLock.getValue());
        document.addProperty("lockedStorm", detailForm.storm.getValue());
        document.addProperty("lockedThundering", detailForm.thundering.getValue());
        return document;
    }

    @Override
    public long collaborationLifecycle() {
        return collaborationLifecycle;
    }

    @Override
    public long collaborationEditVersion() {
        return worldDraft.editVersion();
    }

    @Override
    public JsonObject collaborationBaseline() {
        return worldHistory.savedSnapshot();
    }

    @Override
    public boolean requestCollaborationDocument(Consumer<CollaborationDocumentSnapshot> completion) {
        if (completion == null) {
            return false;
        }
        long lifecycle = collaborationLifecycle;
        return worldDraft.requestProjection(ReSyncResourceDragPayload.WORLD, worldName, this::collaborationDocument,
            projection -> completion.accept(collaborationSnapshot(lifecycle, projection)));
    }

    private CollaborationDocumentSnapshot collaborationSnapshot(long lifecycle,
                                                                 VersionedEditorDraft.ProjectionSnapshot projection) {
        RuntimeException failure = projection.failure();
        JsonObject document = null;
        if (failure == null) {
            try {
                document = parseWorldDocument(projection.payload());
                if (document == null) {
                    failure = new IllegalStateException("Collaboration Snapshot Is Empty");
                }
            } catch (RuntimeException | Error exception) {
                failure = exception instanceof RuntimeException runtime ? runtime : new IllegalStateException(exception);
            }
        }
        if (failure == null && collaborationLifecycle != lifecycle) {
            document = null;
            failure = new IllegalStateException("Collaboration Snapshot Expired");
        }
        return new CollaborationDocumentSnapshot(this, lifecycle, projection.editVersion(), document, failure);
    }

    @Override
    public boolean applyCollaborationDocument(JsonObject document, List<WorkspacePatch<JsonElement>> patches,
                                              Consumer<CollaborationDocumentApplyResult> completion) {
        return applyCollaborationDocument(document, patches, -1L, completion);
    }

    @Override
    public boolean applyCollaborationDocument(JsonObject document, List<WorkspacePatch<JsonElement>> patches,
                                              long expectedEditVersion, Consumer<CollaborationDocumentApplyResult> completion) {
        if (completion == null) {
            return false;
        }
        long lifecycle = collaborationLifecycle;
        JsonObject semanticDocument = document != null ? document.deepCopy() : null;
        return worldDraft.runMutation(() -> {
            if (expectedEditVersion >= 0L && worldDraft.editVersion() != expectedEditVersion) {
                throw new IllegalStateException("Collaboration Edit Changed");
            }
            if (semanticDocument == null) {
                throw new IllegalArgumentException("Collaboration Document Is Required");
            }
            if (liveWorld() == null) {
                throw new IllegalStateException("World Is Unavailable");
            }
            applyCollaborationDocument(semanticDocument, List.of());
        }, result ->
            completion.accept(new CollaborationDocumentApplyResult(this, lifecycle, result.beforeEditVersion(),
                result.afterEditVersion(), result.successful(), result.failure())));
    }

    @Override
    public void applyCollaborationDocument(JsonObject document, List<WorkspacePatch<JsonElement>> patches) {
        JsonObject semanticDocument = document != null ? document.deepCopy() : null;
        if (worldDraft.defer(() -> applyCollaborationDocument(semanticDocument, List.of()))) {
            return;
        }
        FlowManager manager = worldManager();
        if (manager == null || semanticDocument == null || manager.getWorld(serverId, worldName) == null) {
            return;
        }
        worldDraft.markMutation();
        applyingWorldDocument = true;
        applyingCollaborationDocument = true;
        try {
            manager.applyCollaborativeWorld(serverId, decodeWorldDocument(semanticDocument));
            invalidateEncodedWorld();
            refreshDetails();
        } finally {
            applyingCollaborationDocument = false;
            applyingWorldDocument = false;
        }
    }

    @Override
    public void rebaseCollaborationHistory(List<WorkspacePatch<JsonElement>> patches) {
        if (patches == null || patches.isEmpty()) {
            return;
        }
        historyRebase.request(patches, copiedPatches -> snapshot -> {
            JsonObject rebased = snapshot == null ? new JsonObject() : snapshot.deepCopy();
            FlowWorkspaceDocument.apply(rebased, copiedPatches);
            return rebased.deepCopy();
        });
    }

    @Override
    public boolean hasUnsavedChanges() {
        return worldHistoryReady && detailForm != null && (detailForm.hasInvalidNumbers() || worldHistory.isDirty());
    }

    private JsonObject worldDocumentSnapshot() {
        JsonObject document = collaborationDocument();
        if (document != null) {
            return document;
        }
        return detailForm != null && detailForm.lastWorld != null ? worldDocument(detailForm.lastWorld) : new JsonObject();
    }

    static JsonObject encodeWorldDocument(WorldRegistryEntry world) {
        return WorldRegistryJson.write(world);
    }

    static JsonObject parseWorldDocument(String payload) {
        JsonElement parsed = JsonTreeParser.parse(payload);
        if (!parsed.isJsonObject()) {
            throw new IllegalArgumentException("World Document Must Be An Object");
        }
        return parsed.getAsJsonObject();
    }

    static WorldRegistryEntry decodeWorldDocument(JsonObject document) {
        return WorldRegistryJson.read(document);
    }

    static void preserveUneditedProfileSettings(WorldProfileSettings source, WorldProfileSettings target) {
        if (source == null || target == null) {
            return;
        }
        target.setEntryFeeEnabled(source.isEntryFeeEnabled());
        target.setEntryFee(source.getEntryFee());
    }

    private JsonObject encodedWorldDocument(WorldRegistryEntry world) {
        if (world != encodedWorld || encodedWorldDocument == null || world.getUpdatedAt() != encodedWorldUpdatedAt) {
            encodedWorld = world;
            encodedWorldUpdatedAt = world.getUpdatedAt();
            encodedWorldDocument = encodeWorldDocument(world);
        }
        return encodedWorldDocument.deepCopy();
    }

    private void invalidateEncodedWorld() {
        encodedWorld = null;
        encodedWorldDocument = null;
    }

    private JsonObject editableWorldDocument(JsonObject document) {
        JsonObject editable = new JsonObject();
        copyFields(document, editable, EDITABLE_WORLD_FIELDS);
        JsonObject profile = document != null && document.has("profileSettings") && document.get("profileSettings").isJsonObject()
            ? document.getAsJsonObject("profileSettings") : null;
        JsonObject editableProfile = new JsonObject();
        copyFields(profile, editableProfile, EDITABLE_PROFILE_FIELDS);
        editable.add("profileSettings", editableProfile);
        return editable;
    }

    private void copyFields(JsonObject source, JsonObject target, List<String> fields) {
        if (source == null) {
            return;
        }
        for (String field : fields) {
            JsonElement value = source.get(field);
            if (value != null) {
                target.add(field, value.deepCopy());
            }
        }
    }

    private void restoreWorldDocument(JsonObject snapshot) {
        JsonObject semanticSnapshot = snapshot != null ? snapshot.deepCopy() : null;
        if (worldDraft.defer(() -> restoreWorldDocument(semanticSnapshot))) {
            return;
        }
        FlowManager manager = worldManager();
        if (manager == null || semanticSnapshot == null || semanticSnapshot.size() == 0) {
            return;
        }
        worldDraft.markMutation();
        if (detailForm != null && manager.getWorld(serverId, worldName) == null) {
            closeInputs(detailPane);
            detailForm.update(decodeWorldDocument(semanticSnapshot), true);
            return;
        }
        JsonObject current = collaborationDocument();
        JsonObject restored = current != null ? current.deepCopy() : semanticSnapshot.deepCopy();
        FlowWorkspaceDocument.apply(restored, FlowWorkspaceDocument.diff(
            editableWorldDocument(current), editableWorldDocument(semanticSnapshot)));
        applyingWorldDocument = true;
        try {
            manager.applyCollaborativeWorld(serverId, decodeWorldDocument(restored));
            invalidateEncodedWorld();
            closeInputs(detailPane);
            refreshDetails();
        } finally {
            applyingWorldDocument = false;
        }
    }

    private void captureWorldHistory() {
        if (worldHistoryReady && !applyingWorldDocument) {
            worldHistory.capture();
        }
    }

    private double valueOr(TextInputWidget input, double fallback) {
        Double value = parseNullableDouble(input.getText());
        return value != null ? value : fallback;
    }

    private float floatValueOr(TextInputWidget input, float fallback) {
        Float value = parseNullableFloat(input.getText());
        return value != null ? value : fallback;
    }

    private long longValueOr(TextInputWidget input, long fallback) {
        Long value = parseNullableLong(input.getText());
        return value != null ? value : fallback;
    }

    @Override
    protected String studioServerId() { return serverId; }

    public WorldDesignerScreen(String worldName, String serverId, Object parent) {
        this.worldName = safeText(worldName);
        this.serverId = safeText(serverId);
        this.parent = parent;
        this.host = parent instanceof StudioScreen screen ? screen : null;
        this.detailPane = new Container("world-detail", 0, 0, 300, 100);
        this.detailPane.layout(new ManagedLayout()).columns(1).padding(5).verticalSpacing(4)
            .scrolling(true).backgroundDrawing(true).reflowAnimation(false);
        this.worldDraft = new VersionedEditorDraft<>(new JsonObject(), JsonTreeParser::write,
            WorldDesignerScreen::parseWorldDocument, (previous, replacement) -> {}, failure -> {},
            () -> new Notification("Editor Busy", "Try Again", Notification.Type.WARN));
        this.historyRebase = new HistoryRebaseCoordinator<>(worldHistory,
            () -> serverId + ":" + worldName, () -> collaborationLifecycle,
            () -> new Notification("Editor Busy", "Try Again", Notification.Type.WARN));
    }

    @Override
    public void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        refreshDetails();
    }

    @Override
    public List<AnimatedWidget> getStudioHeaderButtons() {
        saveWorldAction.setActive(detailForm != null);
        return List.of(saveWorldAction);
    }

    @Override
    public void resize(int width, int height) {
        viewportWidth = width;
        viewportHeight = height;
        updateLayout();
    }

    @Override
    public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        worldDraft.drain();
        historyRebase.drain();
        init();
        updateLayout();
        detailPane.render(context, mouseX, mouseY, delta);
    }

    @Override
    protected Iterable<Widget> screenOverlayContainers() {
        if (!initialized) return super.screenOverlayContainers();
        List<Widget> roots = new ArrayList<>();
        roots.add(detailPane);
        for (Widget widget : detailPane.getOverlayChildren()) {
            if (widget.isVisible() && widget instanceof Setting card) roots.addAll(card.getOverlayChildren());
        }
        return roots;
    }

    @Override
    public void removed() {
        collaborationLifecycle++;
        historyRebase.close();
        worldDraft.close();
        super.removed();
    }

    @Override
    public void close() {
        collaborationLifecycle++;
        historyRebase.close();
        worldDraft.close();
        super.close();
    }


    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (routeStudioContextMenuMouseClicked(event)) {
            return true;
        }
        init();
        if (activePlayerSelector != null && activePlayerSelector.visible && Widget.dispatchMouseClicked(activePlayerSelector, event)) {
            return true;
        }
        captureWorldHistory();
        return dispatchWorldInput(() -> Widget.dispatchMouseClicked(detailPane, event));
    }


    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        if (routeStudioContextMenuMouseReleased(event)) {
            return true;
        }
        if (activePlayerSelector != null && activePlayerSelector.visible && Widget.dispatchMouseReleased(activePlayerSelector, event)) {
            return true;
        }
        return dispatchWorldInput(() -> Widget.dispatchMouseReleased(detailPane, event));
    }


    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        if (routeStudioContextMenuMouseDragged(event)) {
            return true;
        }
        if (activePlayerSelector != null && activePlayerSelector.visible && Widget.dispatchMouseDragged(activePlayerSelector, event)) {
            return true;
        }
        return dispatchWorldInput(() -> Widget.dispatchMouseDragged(detailPane, event));
    }


    @Override
    public boolean mouseScrolled(ReScrollEvent event) {
        if (activePlayerSelector != null && activePlayerSelector.visible && Widget.dispatchMouseScrolled(activePlayerSelector, event)) {
            return true;
        }
        return dispatchWorldInput(() -> Widget.dispatchMouseScrolled(detailPane, event));
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (handleStudioSaveShortcut(event)) {
            return true;
        }
        if (handleStudioHistoryShortcut(event)) {
            return true;
        }
        if (activePlayerSelector != null && activePlayerSelector.visible && Widget.dispatchKeyPressed(activePlayerSelector, event)) {
            return true;
        }
        captureWorldHistory();
        return dispatchWorldInput(() -> Widget.dispatchKeyPressed(detailPane, event));
    }

    @Override
    public boolean textInput(ReTextInputEvent event) {
        if (activePlayerSelector != null && activePlayerSelector.visible && Widget.dispatchTextInput(activePlayerSelector, event)) {
            return true;
        }
        captureWorldHistory();
        return dispatchWorldInput(() -> Widget.dispatchTextInput(detailPane, event));
    }

    private boolean dispatchWorldInput(BooleanSupplier dispatch) {
        JsonObject before = editableWorldDocument(worldDocumentSnapshot());
        long version = worldDraft.editVersion();
        boolean handled = dispatch.getAsBoolean();
        if (version == worldDraft.editVersion() && !before.equals(editableWorldDocument(worldDocumentSnapshot()))) {
            worldDraft.markMutation();
        }
        return handled;
    }

    @Override
    public boolean hasActiveStudioSelector() {
        return activePlayerSelector != null && activePlayerSelector.visible;
    }

    @Override
    public boolean requestStudioSave() {
        if (detailForm == null) return false;
        saveCurrentWorld();
        return true;
    }

    private void saveCurrentWorld() {
        if (detailForm == null) {
            return;
        }
        FlowManager manager = worldManager();
        WorldRegistryEntry world = manager != null ? manager.getWorld(serverId, worldName) : null;
        if (world == null) {
            return;
        }
        saveWorld(world, detailForm);
    }

    private void showCurrentWorldActionsMenu() {
        FlowManager manager = worldManager();
        if (manager == null) {
            return;
        }
        WorldRegistryEntry world = manager.getWorld(serverId, worldName);
        boolean loaded = world != null && world.isLoaded();
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(this)
            .addHeaderButton("steve.png", () -> showWorldTeleportPopup(worldName), "Teleport Player")
            .addHeaderButton("search.png", () -> manager.whoWorld(serverId, worldName), "View Players")
            .addIconItem("World Map", "map.png", () -> manager.openWorldMap(serverId, null, worldName), "")
            .addIconItem("Inventory Groups", "resources.png", this::showInventoryGroupsPopup, "")
            .addIconItem("World History", "history.png", () -> manager.requestWorldAuditSnapshot(serverId), "")
            .addSubmenu("Manage World", "settings.png", worldActions -> worldActions
                    .addIconItem(loaded ? "Unload World" : "Load World", loaded ? "hide.png" : "add.png", () -> {
                        if (loaded) {
                            showWorldUnloadPopup(worldName);
                        } else {
                            manager.loadWorld(serverId, worldName);
                        }
                    }, "")
                    .addIconItem("Clone World", "copy.png", () -> showCloneWorldPopup(worldName), "")
                    .addIconItem("Purge Entities", "delete.png", () -> showWorldPurgePopup(worldName), "", ThemeManager.getAccent("calm"))
                    .addIconItem("Delete World", "delete.png", () -> WorldResourceCreator.showDeletePopup(this, serverId, worldName, this::refreshDetails),
                            "", ThemeManager.getAccent("danger")), "Load, Clone, Clean Up Or Delete This World");
        if (actionsButton != null) {
            showContextMenu(actionsButton.getX(), actionsButton.getY() + actionsButton.getHeight() + 2, builder);
            return;
        }
        showContextMenu(x + 20, y + 20, builder);
    }

    private FlowManager worldManager() {
        return FlowManager.getInstance();
    }

    private void updateLayout() {
        int panelWidth = host != null ? host.studioContentBrowserPanelWidth() : 0;
        int padding = host != null ? ReSyncContentBrowserWidget.STUDIO_CONTENT_BROWSER_GAP : 18;
        x = panelWidth + padding;
        y = ReSyncContentBrowserWidget.STUDIO_CONTENT_BROWSER_TOP;
        width = Math.max(120, viewportWidth - x - padding);
        height = Math.max(80, viewportHeight - y - ReSyncContentBrowserWidget.STUDIO_CONTENT_BROWSER_BOTTOM);
        detailPane.bounds(x, y, width, height);
        fitCards();
    }

    private void fitCards() {
        int currentWidth = detailPane.getEffectiveWidth();
        if (fittedWidth == currentWidth) return;
        fittedWidth = currentWidth;
        for (AnimatedWidget widget : detailWidgets) {
            if (widget.isVisible() && widget instanceof Setting card && !card.isCollapsed) card.fitContentHeight();
        }
        for (AnimatedWidget widget : groupWidgets) {
            if (widget.isVisible() && widget instanceof Setting card && !card.isCollapsed) card.fitContentHeight();
        }
        detailPane.updateWidgetPositions();
    }

    @Override
    public void refreshWorlds() {
        refreshDetails();
    }

    private void refreshDetails() {
        FlowManager manager = worldManager();
        WorldRegistryEntry world = manager != null ? manager.getWorld(serverId, worldName) : null;
        if (world == null) {
            if (hasUnsavedChanges()) {
                return;
            }
            clearDetailWidgets();
            addWorldWidget(emptyDetailButton());
            detailForm = null;
            worldHistoryReady = false;
            worldHistory.invalidate();
            showWorld();
            return;
        }
        if (detailForm != null && worldName.equalsIgnoreCase(detailForm.worldName)) {
            boolean replaceDraft = applyingWorldDocument || !hasUnsavedChanges();
            boolean authoritativeChange = replaceDraft && !editableWorldDocument(worldDocumentSnapshot())
                .equals(editableWorldDocument(encodedWorldDocument(world)));
            detailForm.update(world, replaceDraft);
            refreshGroupRows();
            if (authoritativeChange && !applyingWorldDocument && worldHistoryReady) {
                worldHistory.clear();
            }
            return;
        }
        clearDetailWidgets();
        WorldProfileSettings profile = world.getProfileSettings();
        int rowWidth = Math.max(120, detailPane.getWidth() - 18);
        int halfWidth = rowWidth / 2 - 5;
        int thirdWidth = rowWidth / 3 - 5;
        TextInputWidget alias = detailInput("Alias", profile.getAlias(), halfWidth);
        DropdownField difficulty = dropdownField(DIFFICULTY_OPTIONS,
            safeText(world.getDifficulty()).isBlank() ? "NORMAL" : safeText(world.getDifficulty()).toUpperCase(Locale.ROOT), halfWidth);
        ToggleWidget hidden = detailToggle("Hidden", profile.isHidden(), 92);
        ToggleWidget forceGameMode = detailToggle("Force Game Mode", profile.isForceGameMode(), 132);
        DropdownField gameMode = dropdownField(GAME_MODE_OPTIONS,
            safeText(profile.getGameMode()).isBlank() ? "SURVIVAL" : safeText(profile.getGameMode()).toUpperCase(Locale.ROOT), halfWidth);
        ToggleWidget pvp = detailToggle("PVP", profile.isPvpEnabled(), 70);
        ToggleWidget autoSave = detailToggle("Auto Save", profile.isAutoSaveEnabled(), 105);
        ToggleWidget keepSpawn = detailToggle("Keep Spawn", profile.isKeepSpawnLoaded(), 112);
        ToggleWidget animals = detailToggle("Animals", profile.isAnimalSpawnsEnabled(), 92);
        ToggleWidget monsters = detailToggle("Monsters", profile.isMonsterSpawnsEnabled(), 100);
        ToggleWidget hunger = detailToggle("Hunger", profile.isHungerEnabled(), 90);
        ToggleWidget autoHeal = detailToggle("Auto Heal", profile.isAutoHealEnabled(), 100);
        ToggleWidget bedRespawn = detailToggle("Bed Respawn", profile.isBedRespawnEnabled(), 118);
        ToggleWidget anchorRespawn = detailToggle("Anchor Respawn", profile.isAnchorRespawnEnabled(), 132);
        ToggleWidget miscSpawns = detailToggle("Misc Spawns", profile.isNonLivingEntitySpawnsEnabled(), 115);
        TextInputWidget accessPermission = detailInput("Access Permission", profile.getAccessPermission(), halfWidth);
        TextInputWidget bypassPermission = detailInput("Bypass Permission", profile.getBypassPermission(), halfWidth);
        TextInputWidget arrivalMessage = detailInput("Arrival Message", profile.getArrivalMessage(), halfWidth);
        TextInputWidget denyMessage = detailInput("Deny Message", profile.getDenyMessage(), halfWidth);
        DropdownField respawnWorld = dropdownField(worldNameOptions(), profile.getRespawnWorld(), halfWidth);
        DropdownField inventoryGroup = dropdownField(inventoryGroupOptions(), inventoryGroupDropdownValue(profile.getInventoryGroupId()), halfWidth, this::inventoryGroupLabel);
        ToggleWidget customSpawn = detailToggle("Custom Spawn", profile.isCustomSpawnEnabled(), 120);
        TextInputWidget spawnX = detailInput("X", formatDecimal(profile.getSpawnX()), 82);
        TextInputWidget spawnY = detailInput("Y", formatDecimal(profile.getSpawnY()), 82);
        TextInputWidget spawnZ = detailInput("Z", formatDecimal(profile.getSpawnZ()), 82);
        TextInputWidget spawnYaw = detailInput("Yaw", formatDecimal(profile.getSpawnYaw()), 82);
        TextInputWidget spawnPitch = detailInput("Pitch", formatDecimal(profile.getSpawnPitch()), 82);
        DropdownField netherWorld = dropdownField(linkedWorldOptions(), profile.getLinkedNetherWorld(), thirdWidth);
        DropdownField endWorld = dropdownField(linkedWorldOptions(), profile.getLinkedEndWorld(), thirdWidth);
        DropdownField overworld = dropdownField(linkedWorldOptions(), profile.getLinkedOverworld(), thirdWidth);
        TextInputWidget netherScale = detailInput("Nether Scale", formatDecimal(profile.getNetherScale()), thirdWidth);
        TextInputWidget endScale = detailInput("End Scale", formatDecimal(profile.getEndScale()), thirdWidth);
        ToggleWidget autoNether = detailToggle("Auto Nether", profile.isAutoLinkNetherPortal(), 112);
        ToggleWidget autoEnd = detailToggle("Auto End", profile.isAutoLinkEndPortal(), 92);
        ToggleWidget isolated = detailToggle("Isolated State", world.isIsolatedPlayerState(), 125);
        ToggleWidget timeLock = detailToggle("Time Lock", world.isTimeLockEnabled(), 100);
        TextInputWidget lockedTime = detailInput("Locked Time", String.valueOf(world.getLockedTime()), 120);
        ToggleWidget weatherLock = detailToggle("Weather Lock", world.isWeatherLockEnabled(), 118);
        ToggleWidget storm = detailToggle("Storm", world.isLockedStorm(), 78);
        ToggleWidget thundering = detailToggle("Thunder", world.isLockedThundering(), 92);
        MountableButtonWidget statusMetric = message("World Status", "", "hide.png");
        MountableButtonWidget playersMetric = message("Players Unavailable", "Waiting for a world snapshot", "steve.png");
        MountableButtonWidget environmentMetric = message("Environment", "", "earth.png");
        MountableButtonWidget generatorMetric = message("Generator", "", "resources.png");

        worldSummary = message(worldName, "", "earth.png");
        actionsButton = new SquareButtonWidget.Builder().imagePath("ContextMenu.png").hint("World Actions")
            .entranceAnimation(false).onClick(this::showCurrentWorldActionsMenu).build();
        worldSummary.addMountedWidget(actionsButton);
        addWorldWidget(worldSummary);
        Setting overview = worldCard("Overview");
        addCardRow(overview, "status", fields().minFieldWidth(190)
            .addField("", statusMetric).addField("", playersMetric).build());
        addCardRow(overview, "generation", fields().minFieldWidth(190)
            .addField("", environmentMetric).addField("", generatorMetric).build());

        Setting identity = worldCard("World Settings");
        addField(identity, "alias", "Display Alias", "A friendly name for this world", alias);
        addField(identity, "difficulty", "Difficulty", "The difficulty applied to this world", difficulty.widget());
        addField(identity, "hidden", "Hidden World", "Hide this world from player world lists", hidden);
        addField(identity, "saving", "Auto Save", "Allow automatic world saving", autoSave);
        addField(identity, "spawn-loaded", "Keep Spawn Loaded", "Keep the world spawn area loaded", keepSpawn);
        Setting access = worldCard("Access And Messages");
        addField(access, "permission", "Access Permission", "Leave empty to allow entry without a permission", accessPermission);
        addField(access, "bypass", "Bypass Permission", "Permission used to bypass access restrictions", bypassPermission);
        addField(access, "arrival", "Arrival Message", "Message shown when a player arrives", arrivalMessage);
        addField(access, "denial", "Denial Message", "Message shown when entry is denied", denyMessage);

        Setting play = worldCard("Gameplay");
        addField(play, "pvp", "Player Combat", "Allow players to damage one another", pvp);
        addField(play, "mode-lock", "Force Game Mode", "Apply the selected game mode when players enter", forceGameMode);
        addField(play, "game-mode", "Game Mode", "Used when Force Game Mode is enabled", gameMode.widget());
        addField(play, "hunger", "Hunger", "Allow hunger to decrease in this world", hunger);
        addField(play, "healing", "Natural Healing", "Allow players to heal naturally", autoHeal);
        addField(play, "animals", "Animal Spawns", "Allow animals to spawn", animals);
        addField(play, "monsters", "Monster Spawns", "Allow hostile mobs to spawn", monsters);
        addField(play, "entities", "Other Entity Spawns", "Allow nonliving entities to spawn", miscSpawns);

        Setting spawn = worldCard("Spawn And Respawn");
        addField(spawn, "custom", "Custom Spawn", "Use the coordinates below as the world spawn", customSpawn);
        addCardRow(spawn, "coordinates", fields().minFieldWidth(110).addField("X", spawnX).addField("Y", spawnY).addField("Z", spawnZ).build());
        addCardRow(spawn, "rotation", fields().addField("Yaw", "Horizontal rotation in degrees", spawnYaw)
            .addField("Pitch", "Vertical rotation in degrees", spawnPitch).build());
        addField(spawn, "respawn", "Respawn World", "Destination used for respawning", respawnWorld.widget());
        addField(spawn, "beds", "Bed Respawn", "Allow players to respawn at their bed", bedRespawn);
        addField(spawn, "anchors", "Anchor Respawn", "Allow players to respawn at a respawn anchor", anchorRespawn);
        Setting state = worldCard("Player State");
        addField(state, "group", "Inventory Group", "Player state shared during world transfers", inventoryGroup.widget());
        addField(state, "isolation", "Isolated Player State", "Keep player state separate for this world", isolated);

        Setting links = worldCard("Portal Links");
        addField(links, "overworld", "Overworld", "The linked overworld destination", overworld.widget());
        addField(links, "nether", "Nether World", "The linked nether destination", netherWorld.widget());
        addField(links, "nether-scale", "Nether Scale", "Scale applied when converting nether portal coordinates", netherScale);
        addField(links, "nether-auto", "Auto Link Nether Portals", "Automatically link portals to the selected nether world", autoNether);
        addField(links, "end", "End World", "The linked end destination", endWorld.widget());
        addField(links, "end-scale", "End Scale", "Scale applied when converting end portal coordinates", endScale);
        addField(links, "end-auto", "Auto Link End Portals", "Automatically link portals to the selected end world", autoEnd);

        Setting weather = worldCard("Time And Weather");
        addField(weather, "time-lock", "Lock Time", "Keep the world at a fixed time of day", timeLock);
        addField(weather, "time", "Locked Time", "Time in ticks, such as 1000 for day or 13000 for night", lockedTime);
        addField(weather, "weather-lock", "Lock Weather", "Keep the selected weather conditions active", weatherLock);
        addField(weather, "storm", "Storm", "Use rainy weather while the weather lock is enabled", storm);
        addField(weather, "thunder", "Thunder", "Use thunder while the weather lock is enabled", thundering);
        detailForm = new WorldDetailForm(world.getWorldName(), alias, difficulty, hidden, forceGameMode, gameMode, pvp, autoSave,
            keepSpawn, animals, monsters, hunger, autoHeal, bedRespawn, anchorRespawn, miscSpawns, accessPermission,
            bypassPermission, arrivalMessage, denyMessage, respawnWorld, inventoryGroup, customSpawn, spawnX, spawnY, spawnZ,
            spawnYaw, spawnPitch, netherWorld, endWorld, overworld, netherScale, endScale, autoNether, autoEnd, isolated,
            timeLock, lockedTime, weatherLock, storm, thundering, statusMetric, playersMetric, environmentMetric, generatorMetric);
        detailForm.update(world, true);
        showWorld();
        if (!worldHistoryReady) {
            worldHistoryReady = true;
            worldHistory.clear();
        }
    }

    private void clearDetailWidgets() {
        for (AnimatedWidget widget : detailWidgets) detailPane.removeWidget(widget);
        detailWidgets.clear();
        clearGroupWidgets();
    }

    private void clearGroupWidgets() {
        for (AnimatedWidget widget : groupWidgets) detailPane.removeWidget(widget);
        groupWidgets.clear();
        groupRows.clear();
        savedGroups = null;
    }

    private void showWorld() {
        showGroups(false);
    }

    private void showGroups(boolean visible) {
        boolean changed = showingGroups != visible;
        if (changed) closeInputs(detailPane);
        showingGroups = visible;
        detailWidgets.forEach(widget -> widget.setVisible(!visible));
        groupWidgets.forEach(widget -> widget.setVisible(visible));
        fittedWidth = -1;
        detailPane.updateWidgetPositions();
        fitCards();
        if (changed) detailPane.resetScroll();
    }

    private void closeInputs(Widget widget) {
        widget.setFocused(false);
        widget.clearFocus();
        if (widget instanceof WidgetComposite composite) {
            for (Widget child : composite.getChildWidgets()) closeInputs(child);
        }
    }

    private void addWorldWidget(AnimatedWidget widget) {
        widget.entranceAnimationEnabled = false;
        widget.setAnimateLayout(false);
        fittedWidth = -1;
        widget.setVisible(!showingGroups);
        detailWidgets.add(widget);
        detailPane.addWidget(widget);
    }

    private Setting worldCard(String title) {
        Setting card = new Setting.Builder(title).build();
        addWorldWidget(card);
        return card;
    }

    private void addCardRow(Setting card, String id, AnimatedWidget widget) {
        ReSyncStudioPanelState.disableEntrance(widget);
        widget.setAnimateLayout(false);
        card.addRow(new PopupWidget.PopupRow.Builder("", widget).id(id).build());
        if (!card.isCollapsed) card.fitContentHeight();
        fittedWidth = -1;
    }

    private void addField(Setting card, String id, String title, String description, AnimatedWidget control) {
        addCardRow(card, id, SettingsForm.field(title, description, control));
    }

    private TitledRowWidget.Builder fields() {
        return new TitledRowWidget.Builder().size(Math.max(120, detailPane.getWidth() - 28), 0)
            .minFieldWidth(180).fieldSpacing(10).labelGap(5).wrapFields(true).autoHeight();
    }

    private MountableButtonWidget message(String title, String description, String icon) {
        MountableButtonWidget widget = new MountableButtonWidget.Builder(title).description(description).entranceAnimation(false).build();
        widget.setIcon(Identifier.icon(icon));
        widget.setAnimateLayout(false);
        widget.setAnimateElevation(false);
        widget.setEnableHoverColors(false);
        widget.setHint(description);
        return widget;
    }

    private class WorldDetailForm {
        private WorldRegistryEntry lastWorld;
        private final String worldName;
        private final TextInputWidget alias;
        private final DropdownField difficulty;
        private final ToggleWidget hidden;
        private final ToggleWidget forceGameMode;
        private final DropdownField gameMode;
        private final ToggleWidget pvp;
        private final ToggleWidget autoSave;
        private final ToggleWidget keepSpawn;
        private final ToggleWidget animals;
        private final ToggleWidget monsters;
        private final ToggleWidget hunger;
        private final ToggleWidget autoHeal;
        private final ToggleWidget bedRespawn;
        private final ToggleWidget anchorRespawn;
        private final ToggleWidget miscSpawns;
        private final TextInputWidget accessPermission;
        private final TextInputWidget bypassPermission;
        private final TextInputWidget arrivalMessage;
        private final TextInputWidget denyMessage;
        private final DropdownField respawnWorld;
        private final DropdownField inventoryGroup;
        private final ToggleWidget customSpawn;
        private final TextInputWidget spawnX;
        private final TextInputWidget spawnY;
        private final TextInputWidget spawnZ;
        private final TextInputWidget spawnYaw;
        private final TextInputWidget spawnPitch;
        private final DropdownField netherWorld;
        private final DropdownField endWorld;
        private final DropdownField overworld;
        private final TextInputWidget netherScale;
        private final TextInputWidget endScale;
        private final ToggleWidget autoNether;
        private final ToggleWidget autoEnd;
        private final ToggleWidget isolated;
        private final ToggleWidget timeLock;
        private final TextInputWidget lockedTime;
        private final ToggleWidget weatherLock;
        private final ToggleWidget storm;
        private final ToggleWidget thundering;
        private final MountableButtonWidget statusMetric;
        private final MountableButtonWidget playersMetric;
        private final MountableButtonWidget environmentMetric;
        private final MountableButtonWidget generatorMetric;

        private WorldDetailForm(String worldName, TextInputWidget alias, DropdownField difficulty, ToggleWidget hidden,
                                ToggleWidget forceGameMode, DropdownField gameMode, ToggleWidget pvp, ToggleWidget autoSave,
                                ToggleWidget keepSpawn, ToggleWidget animals, ToggleWidget monsters, ToggleWidget hunger,
                                ToggleWidget autoHeal, ToggleWidget bedRespawn, ToggleWidget anchorRespawn, ToggleWidget miscSpawns,
                                TextInputWidget accessPermission, TextInputWidget bypassPermission, TextInputWidget arrivalMessage,
                                TextInputWidget denyMessage, DropdownField respawnWorld, DropdownField inventoryGroup,
                                ToggleWidget customSpawn, TextInputWidget spawnX, TextInputWidget spawnY, TextInputWidget spawnZ,
                                TextInputWidget spawnYaw, TextInputWidget spawnPitch, DropdownField netherWorld,
                                DropdownField endWorld, DropdownField overworld, TextInputWidget netherScale,
                                TextInputWidget endScale, ToggleWidget autoNether, ToggleWidget autoEnd, ToggleWidget isolated,
                                ToggleWidget timeLock, TextInputWidget lockedTime, ToggleWidget weatherLock, ToggleWidget storm,
                                ToggleWidget thundering, MountableButtonWidget statusMetric, MountableButtonWidget playersMetric,
                                MountableButtonWidget environmentMetric, MountableButtonWidget generatorMetric) {
            this.worldName = safeText(worldName);
            this.alias = alias;
            this.difficulty = difficulty;
            this.hidden = hidden;
            this.forceGameMode = forceGameMode;
            this.gameMode = gameMode;
            this.pvp = pvp;
            this.autoSave = autoSave;
            this.keepSpawn = keepSpawn;
            this.animals = animals;
            this.monsters = monsters;
            this.hunger = hunger;
            this.autoHeal = autoHeal;
            this.bedRespawn = bedRespawn;
            this.anchorRespawn = anchorRespawn;
            this.miscSpawns = miscSpawns;
            this.accessPermission = accessPermission;
            this.bypassPermission = bypassPermission;
            this.arrivalMessage = arrivalMessage;
            this.denyMessage = denyMessage;
            this.respawnWorld = respawnWorld;
            this.inventoryGroup = inventoryGroup;
            this.customSpawn = customSpawn;
            this.spawnX = spawnX;
            this.spawnY = spawnY;
            this.spawnZ = spawnZ;
            this.spawnYaw = spawnYaw;
            this.spawnPitch = spawnPitch;
            this.netherWorld = netherWorld;
            this.endWorld = endWorld;
            this.overworld = overworld;
            this.netherScale = netherScale;
            this.endScale = endScale;
            this.autoNether = autoNether;
            this.autoEnd = autoEnd;
            this.isolated = isolated;
            this.timeLock = timeLock;
            this.lockedTime = lockedTime;
            this.weatherLock = weatherLock;
            this.storm = storm;
            this.thundering = thundering;
            this.statusMetric = statusMetric;
            this.playersMetric = playersMetric;
            this.environmentMetric = environmentMetric;
            this.generatorMetric = generatorMetric;
        }

        private void update(WorldRegistryEntry world, boolean replaceDraft) {
            lastWorld = world;
            WorldProfileSettings profile = world.getProfileSettings();
            if (!replaceDraft) {
                difficulty.refreshOptions(DIFFICULTY_OPTIONS, difficulty.value());
                gameMode.refreshOptions(GAME_MODE_OPTIONS, gameMode.value());
                respawnWorld.refreshOptions(worldNameOptions(), respawnWorld.value());
                inventoryGroup.refreshOptions(inventoryGroupOptions(), inventoryGroup.value());
                netherWorld.refreshOptions(linkedWorldOptions(), netherWorld.value());
                endWorld.refreshOptions(linkedWorldOptions(), endWorld.value());
                overworld.refreshOptions(linkedWorldOptions(), overworld.value());
                updateMetrics(world);
                return;
            }
            updateInput(alias, profile.getAlias());
            difficulty.refreshOptions(DIFFICULTY_OPTIONS, safeText(world.getDifficulty()).isBlank() ? "NORMAL" : safeText(world.getDifficulty()).toUpperCase(Locale.ROOT));
            hidden.setValue(profile.isHidden());
            forceGameMode.setValue(profile.isForceGameMode());
            gameMode.refreshOptions(GAME_MODE_OPTIONS, safeText(profile.getGameMode()).isBlank() ? "SURVIVAL" : safeText(profile.getGameMode()).toUpperCase(Locale.ROOT));
            pvp.setValue(profile.isPvpEnabled());
            autoSave.setValue(profile.isAutoSaveEnabled());
            keepSpawn.setValue(profile.isKeepSpawnLoaded());
            animals.setValue(profile.isAnimalSpawnsEnabled());
            monsters.setValue(profile.isMonsterSpawnsEnabled());
            hunger.setValue(profile.isHungerEnabled());
            autoHeal.setValue(profile.isAutoHealEnabled());
            bedRespawn.setValue(profile.isBedRespawnEnabled());
            anchorRespawn.setValue(profile.isAnchorRespawnEnabled());
            miscSpawns.setValue(profile.isNonLivingEntitySpawnsEnabled());
            updateInput(accessPermission, profile.getAccessPermission());
            updateInput(bypassPermission, profile.getBypassPermission());
            updateInput(arrivalMessage, profile.getArrivalMessage());
            updateInput(denyMessage, profile.getDenyMessage());
            respawnWorld.refreshOptions(worldNameOptions(), profile.getRespawnWorld());
            inventoryGroup.refreshOptions(inventoryGroupOptions(), inventoryGroupDropdownValue(profile.getInventoryGroupId()));
            customSpawn.setValue(profile.isCustomSpawnEnabled());
            updateNumber(spawnX, formatDecimal(profile.getSpawnX()), parseNullableDouble(spawnX.getText()));
            updateNumber(spawnY, formatDecimal(profile.getSpawnY()), parseNullableDouble(spawnY.getText()));
            updateNumber(spawnZ, formatDecimal(profile.getSpawnZ()), parseNullableDouble(spawnZ.getText()));
            updateNumber(spawnYaw, formatDecimal(profile.getSpawnYaw()), parseNullableFloat(spawnYaw.getText()));
            updateNumber(spawnPitch, formatDecimal(profile.getSpawnPitch()), parseNullableFloat(spawnPitch.getText()));
            netherWorld.refreshOptions(linkedWorldOptions(), profile.getLinkedNetherWorld());
            endWorld.refreshOptions(linkedWorldOptions(), profile.getLinkedEndWorld());
            overworld.refreshOptions(linkedWorldOptions(), profile.getLinkedOverworld());
            updateNumber(netherScale, formatDecimal(profile.getNetherScale()), parseNullableDouble(netherScale.getText()));
            updateNumber(endScale, formatDecimal(profile.getEndScale()), parseNullableDouble(endScale.getText()));
            autoNether.setValue(profile.isAutoLinkNetherPortal());
            autoEnd.setValue(profile.isAutoLinkEndPortal());
            isolated.setValue(world.isIsolatedPlayerState());
            timeLock.setValue(world.isTimeLockEnabled());
            updateNumber(lockedTime, String.valueOf(world.getLockedTime()), parseNullableLong(lockedTime.getText()));
            weatherLock.setValue(world.isWeatherLockEnabled());
            storm.setValue(world.isLockedStorm());
            thundering.setValue(world.isLockedThundering());
            updateMetrics(world);
        }

        private void updateMetrics(WorldRegistryEntry world) {
            WorldDashboardEntry dashboard = findWorldDashboard(world.getWorldName());
            String status = dashboard != null && !safeText(dashboard.getStatus()).isBlank()
                ? worldOptionLabel(dashboard.getStatus()) : world.isLoaded() ? "Loaded" : "Unloaded";
            statusMetric.setName(status);
            statusMetric.setDescription(world.isLoaded() ? "World is loaded on the server" : "World is not currently loaded");
            statusMetric.setIcon(Identifier.icon(world.isLoaded() ? "starting.png" : "hide.png"));
            statusMetric.setAccent(ThemeManager.getAccent(world.isLoaded() ? "nice" : "calm"));
            playersMetric.setName(dashboard == null ? "Players Unavailable" : dashboard.getPlayerCount() + " Players");
            playersMetric.setDescription(dashboard == null ? "Waiting for a world snapshot" : "Currently in this world");
            environmentMetric.setName(safeText(world.getEnvironment()).isBlank() ? "Unknown" : worldOptionLabel(world.getEnvironment()));
            environmentMetric.setDescription("World environment");
            generatorMetric.setName(safeText(world.getGenerator()).isBlank() ? "Default" : world.getGenerator());
            generatorMetric.setDescription("World generator");
            String display = safeText(alias.getText());
            worldSummary.setName(display.isBlank() ? worldName : display);
            worldSummary.setDescription(worldName + " · " + environmentMetric.name + " · " + status);
            worldSummary.setHint(worldSummary.description);
        }

        private boolean hasInvalidNumbers() {
            return parseNullableDouble(spawnX.getText()) == null || parseNullableDouble(spawnY.getText()) == null
                || parseNullableDouble(spawnZ.getText()) == null || parseNullableFloat(spawnYaw.getText()) == null
                || parseNullableFloat(spawnPitch.getText()) == null || parseNullableDouble(netherScale.getText()) == null
                || parseNullableDouble(endScale.getText()) == null || parseNullableLong(lockedTime.getText()) == null;
        }

        private void updateInput(TextInputWidget input, String value) {
            if (input != null && !input.isFocused() && !Objects.equals(input.getText(), safeText(value))) {
                input.setText(safeText(value));
            }
        }

        private void updateNumber(TextInputWidget input, String value, Number current) {
            if (!applyingCollaborationDocument || current != null) {
                updateInput(input, value);
            }
        }

    }

    private TitledRowWidget row(String title, int rowWidth, AnimatedWidget... widgets) {
        TitledRowWidget.Builder builder = new TitledRowWidget.Builder()
            .title(title)
            .description("Group changes use Save Group or Create Group. Back returns to the group list.")
            .size(rowWidth, 0)
            .minFieldWidth(110)
            .fieldSpacing(6)
            .wrapFields(true)
            .autoHeight();
        for (AnimatedWidget widget : widgets) {
            builder.addField("", widget);
        }
        return builder.build();
    }

    private void addDetailWidget(AnimatedWidget widget) {
        ReSyncStudioPanelState.disableEntrance(widget);
        widget.setAnimateLayout(false);
        groupWidgets.add(widget);
        fittedWidth = -1;
        detailPane.addWidget(widget);
    }

    private TextInputWidget detailInput(String placeholder, String value, int width) {
        TextInputWidget input = new TextInputWidget.Builder()
            .placeholder(placeholder)
            .forcePlaceholder(false)
            .text(safeText(value))
            .size(Math.max(60, width), 20)
            .build();
        input.entranceAnimationEnabled = false;
        return input;
    }

    private DropdownField dropdownField(List<String> options, String selected, int width) {
        return dropdownField(options, selected, width, this::worldOptionLabel);
    }

    private DropdownField dropdownField(List<String> options, String selected, int width, Function<String, String> labeler) {
        return new DropdownField(options, selected, width, labeler);
    }

    private final class DropdownField {
        private final DropDownWidget<String> dropdown;
        private final Function<String, String> labeler;
        private List<String> options;

        private DropdownField(List<String> options, String selected, int width, Function<String, String> labeler) {
            this.labeler = labeler == null ? WorldDesignerScreen.this::worldOptionLabel : labeler;
            this.options = optionsWithSelection(options, selected);
            String resolved = resolveOptionValue(this.options, selected);
            dropdown = new DropDownWidget.Builder<>(new ArrayList<>(this.options))
                .displayFunction(value -> this.labeler.apply(safeText(value)))
                .selectedItem(resolved)
                .size(Math.max(80, width), 20)
                .maxVisibleItems(10)
                .entranceAnimation(false)
                .build();
            dropdown.setOverlayOnly(true);
            dropdown.setOnSelectionChanged(value -> {
                if (!applyingWorldDocument) worldDraft.markMutation();
            });
        }

        private DropDownWidget<String> widget() {
            return dropdown;
        }

        private String value() {
            String selected = dropdown.getSelectedItem();
            return selected == null ? "" : selected;
        }

        private void refreshOptions(List<String> nextOptions, String preferredValue) {
            String keep = !applyingWorldDocument && (dropdown.isFocused() || dropdown.isHovered()) ? value() : preferredValue;
            List<String> next = optionsWithSelection(nextOptions, keep);
            String resolved = resolveOptionValue(next, keep);
            if (!options.equals(next) || !Objects.equals(dropdown.getSelectedItem(), resolved)) {
                options = next;
                dropdown.setItems(new ArrayList<>(options), resolved);
            }
        }

        private List<String> optionsWithSelection(List<String> values, String selected) {
            List<String> result = new ArrayList<>(normalizeOptions(values));
            String keep = safeText(selected);
            if (result.stream().noneMatch(value -> value.equalsIgnoreCase(keep))) result.addFirst(keep);
            return result;
        }

        private List<String> normalizeOptions(List<String> values) {
            if (values == null || values.isEmpty()) {
                return List.of("");
            }
            LinkedHashSet<String> normalized = new LinkedHashSet<>();
            for (String value : values) {
                if (value != null) {
                    normalized.add(value);
                }
            }
            return new ArrayList<>(normalized);
        }
    }

    private List<String> linkedWorldOptions() {
        List<String> options = new ArrayList<>();
        options.add("");
        options.addAll(worldNameOptions());
        return options;
    }

    private String inventoryGroupDropdownValue(String groupId) {
        String text = safeText(groupId);
        return text.isBlank() ? "No Group" : text;
    }

    private String inventoryGroupLabel(String value) {
        return inventoryGroupDropdownValue(value);
    }

    private String inventoryGroupStoredValue(String value) {
        return "No Group".equals(value) ? "" : safeText(value);
    }

    private String resolveOptionValue(List<String> options, String value) {
        if (options == null || options.isEmpty()) {
            return safeText(value);
        }
        String text = safeText(value);
        for (String option : options) {
            if (safeText(option).equalsIgnoreCase(text)) {
                return option;
            }
        }
        return options.getFirst();
    }

    private String worldOptionLabel(String value) {
        if (value == null || value.isBlank()) {
            return "None";
        }
        String cleaned = value.trim().replace('_', ' ').replace('-', ' ');
        StringBuilder builder = new StringBuilder();
        for (String part : cleaned.split("\\s+")) {
            if (part.isBlank()) {
                continue;
            }
            if (!builder.isEmpty()) {
                builder.append(' ');
            }
            builder.append(part.substring(0, 1).toUpperCase(Locale.ROOT));
            if (part.length() > 1) {
                builder.append(part.substring(1).toLowerCase(Locale.ROOT));
            }
        }
        return builder.isEmpty() ? value : builder.toString();
    }

    private ToggleWidget detailToggle(String label, boolean value, int width) {
        return new ToggleWidget.Builder()
            .label(label)
            .toggled(value)
            .size(width, 20)
            .entranceAnimation(false)
            .build();
    }

    private void saveWorld(WorldRegistryEntry world, WorldDetailForm form) {
        FlowManager manager = worldManager();
        if (manager == null || world == null || form == null) {
            return;
        }
        TextInputWidget alias = form.alias;
        DropdownField difficulty = form.difficulty;
        ToggleWidget hidden = form.hidden;
        ToggleWidget forceGameMode = form.forceGameMode;
        DropdownField gameMode = form.gameMode;
        ToggleWidget pvp = form.pvp;
        ToggleWidget autoSave = form.autoSave;
        ToggleWidget keepSpawn = form.keepSpawn;
        ToggleWidget animals = form.animals;
        ToggleWidget monsters = form.monsters;
        ToggleWidget hunger = form.hunger;
        ToggleWidget autoHeal = form.autoHeal;
        ToggleWidget bedRespawn = form.bedRespawn;
        ToggleWidget anchorRespawn = form.anchorRespawn;
        ToggleWidget miscSpawns = form.miscSpawns;
        TextInputWidget accessPermission = form.accessPermission;
        TextInputWidget bypassPermission = form.bypassPermission;
        TextInputWidget arrivalMessage = form.arrivalMessage;
        TextInputWidget denyMessage = form.denyMessage;
        DropdownField respawnWorld = form.respawnWorld;
        DropdownField inventoryGroup = form.inventoryGroup;
        ToggleWidget customSpawn = form.customSpawn;
        TextInputWidget spawnX = form.spawnX;
        TextInputWidget spawnY = form.spawnY;
        TextInputWidget spawnZ = form.spawnZ;
        TextInputWidget spawnYaw = form.spawnYaw;
        TextInputWidget spawnPitch = form.spawnPitch;
        DropdownField netherWorld = form.netherWorld;
        DropdownField endWorld = form.endWorld;
        DropdownField overworld = form.overworld;
        TextInputWidget netherScale = form.netherScale;
        TextInputWidget endScale = form.endScale;
        ToggleWidget autoNether = form.autoNether;
        ToggleWidget autoEnd = form.autoEnd;
        ToggleWidget isolated = form.isolated;
        ToggleWidget timeLock = form.timeLock;
        TextInputWidget lockedTime = form.lockedTime;
        ToggleWidget weatherLock = form.weatherLock;
        ToggleWidget storm = form.storm;
        ToggleWidget thundering = form.thundering;
        Double parsedSpawnX = parseNullableDouble(spawnX.getText());
        Double parsedSpawnY = parseNullableDouble(spawnY.getText());
        Double parsedSpawnZ = parseNullableDouble(spawnZ.getText());
        Float parsedSpawnYaw = parseNullableFloat(spawnYaw.getText());
        Float parsedSpawnPitch = parseNullableFloat(spawnPitch.getText());
        Double parsedNetherScale = parseNullableDouble(netherScale.getText());
        Double parsedEndScale = parseNullableDouble(endScale.getText());
        Long parsedLockedTime = parseNullableLong(lockedTime.getText());
        if (parsedSpawnX == null || parsedSpawnY == null || parsedSpawnZ == null || parsedSpawnYaw == null || parsedSpawnPitch == null) {
            new Notification("World Action Failed", "Enter Valid Spawn Coordinates And Try Again", Notification.Type.ERROR);
            return;
        }
        if (parsedNetherScale == null || parsedNetherScale <= 0.0 || parsedEndScale == null || parsedEndScale <= 0.0) {
            new Notification("World Action Failed", "Enter A Valid Portal Scale And Try Again", Notification.Type.ERROR);
            return;
        }
        if (parsedLockedTime == null || parsedLockedTime < 0L) {
            new Notification("World Action Failed", "Enter A Valid World Time And Try Again", Notification.Type.ERROR);
            return;
        }
        WorldProfileSettings profile = new WorldProfileSettings();
        preserveUneditedProfileSettings(world.getProfileSettings(), profile);
        profile.setAlias(alias.getText());
        profile.setHidden(hidden.getValue());
        profile.setAccessPermission(accessPermission.getText());
        profile.setBypassPermission(bypassPermission.getText());
        profile.setRespawnWorld(safeText(respawnWorld.value()));
        profile.setForceGameMode(forceGameMode.getValue());
        profile.setGameMode(safeText(gameMode.value()));
        profile.setCustomSpawnEnabled(customSpawn.getValue());
        profile.setSpawnX(parsedSpawnX);
        profile.setSpawnY(parsedSpawnY);
        profile.setSpawnZ(parsedSpawnZ);
        profile.setSpawnYaw(parsedSpawnYaw);
        profile.setSpawnPitch(parsedSpawnPitch);
        profile.setPvpEnabled(pvp.getValue());
        profile.setKeepSpawnLoaded(keepSpawn.getValue());
        profile.setAutoSaveEnabled(autoSave.getValue());
        profile.setAnimalSpawnsEnabled(animals.getValue());
        profile.setMonsterSpawnsEnabled(monsters.getValue());
        profile.setHungerEnabled(hunger.getValue());
        profile.setAutoHealEnabled(autoHeal.getValue());
        profile.setBedRespawnEnabled(bedRespawn.getValue());
        profile.setAnchorRespawnEnabled(anchorRespawn.getValue());
        profile.setNonLivingEntitySpawnsEnabled(miscSpawns.getValue());
        profile.setArrivalMessage(arrivalMessage.getText());
        profile.setDenyMessage(denyMessage.getText());
        profile.setInventoryGroupId(inventoryGroupStoredValue(inventoryGroup.value()));
        profile.setLinkedNetherWorld(safeText(netherWorld.value()));
        profile.setLinkedEndWorld(safeText(endWorld.value()));
        profile.setLinkedOverworld(safeText(overworld.value()));
        profile.setNetherScale(parsedNetherScale);
        profile.setEndScale(parsedEndScale);
        profile.setAutoLinkNetherPortal(autoNether.getValue());
        profile.setAutoLinkEndPortal(autoEnd.getValue());
        String worldName = world.getWorldName();
        boolean difficultyChanged = !safeText(difficulty.value()).equalsIgnoreCase(safeText(world.getDifficulty()));
        boolean isolatedChanged = isolated.getValue() != world.isIsolatedPlayerState();
        boolean timeLockChanged = timeLock.getValue() != world.isTimeLockEnabled() || parsedLockedTime != world.getLockedTime();
        boolean weatherLockChanged = weatherLock.getValue() != world.isWeatherLockEnabled() || storm.getValue() != world.isLockedStorm() || thundering.getValue() != world.isLockedThundering();
        int operationCount = 1 + (difficultyChanged ? 1 : 0) + (isolatedChanged ? 1 : 0) + (timeLockChanged ? 1 : 0) + (weatherLockChanged ? 1 : 0);
        long saveSequence = manager.beginWorldSaveNotification(serverId, worldName, operationCount);
        markChangesSaving(saveSequence);
        if (difficultyChanged) {
            manager.suppressNextWorldSuccessNotification(serverId, "setDifficulty");
            manager.setWorldDifficulty(serverId, worldName, safeText(difficulty.value()));
        }
        manager.suppressNextWorldSuccessNotification(serverId, "setWorldProfile");
        manager.setWorldProfile(serverId, worldName, profile);
        if (isolatedChanged) {
            manager.suppressNextWorldSuccessNotification(serverId, "setIsolatedPlayerState");
            manager.setWorldIsolatedState(serverId, worldName, isolated.getValue());
        }
        if (timeLockChanged) {
            manager.suppressNextWorldSuccessNotification(serverId, "setTimeLock");
            manager.setWorldTimeLock(serverId, worldName, timeLock.getValue(), parsedLockedTime);
        }
        if (weatherLockChanged) {
            manager.suppressNextWorldSuccessNotification(serverId, "setWeatherLock");
            manager.setWorldWeatherLock(serverId, worldName, weatherLock.getValue(), storm.getValue(), thundering.getValue());
        }
    }

    private IconButton emptyDetailButton() {
        IconButton button = new IconButton.Builder()
            .label("World Unavailable")
            .imagePath("earth.png")
            .size(Math.max(160, detailPane.getWidth() - 18), 22)
            .entranceAnimation(false)
            .build();
        button.active = false;
        return button;
    }

    private void showCloneWorldPopup(String sourceWorld) {
        PopupWidget.Builder builder = new PopupWidget.Builder("Clone World")
            .setResizable(false)
            .setAntiOutOfBound(true)
            .setBoundOffset(desktopMode ? 35 : 0)
            .width(400);
        TextInputWidget worldInput = new TextInputWidget.Builder().placeholder("Target World").size(220, 18).build();
        ToggleWidget loadAfter = detailToggle("Load After", true, 100);
        builder.addRow("Target", worldInput);
        builder.addRow("", loadAfter);
        PopupWidget[] popupRef = new PopupWidget[1];
        IconButton cloneButton = new IconButton.Builder()
            .label("Clone")
            .imagePath("copy.png")
            .accentType(ThemeManager.getAccent("nice"))
            .size(110, 20)
            .onClick(() -> {
                String targetWorld = safeText(worldInput.getText()).trim();
                if (!WorldUiSupport.isValidSimpleId(targetWorld)) {
                    new Notification("World Action Failed", "Enter A World Name With Letters, Numbers, Underscores Or Hyphens", Notification.Type.ERROR);
                    return;
                }
                if (WorldUiSupport.containsIgnoreCase(worldNameOptions(), targetWorld)) {
                    new Notification("World Action Failed", "Choose Another World Name", Notification.Type.ERROR);
                    return;
                }
                worldManager().cloneWorld(serverId, sourceWorld, targetWorld, loadAfter.getValue());
                if (host != null) {
                    host.openWorkspaceResource(ReSyncResourceDragPayload.WORLD, targetWorld);
                }
                if (popupRef[0] != null) {
                    popupRef[0].hide();
                }
            })
            .build();
        builder.addTitleAction("Clone", () -> cloneButton.onClick(0, 0, 0), PopupWidget.TitleActionRole.PRIMARY);
        popupRef[0] = builder.build();
        addDrawableChild(popupRef[0]);
        popupRef[0].show();
    }

    private void showWorldUnloadPopup(String worldName) {
        showFallbackPopup(worldName, fallbackWorld -> worldManager().unloadWorld(serverId, worldName, fallbackWorld));
    }

    private void showFallbackPopup(String worldName, Consumer<String> action) {
        List<String> fallbackOptions = fallbackWorldOptions(worldName);
        PopupWidget.Builder builder = fallbackBuilder("Unload World", worldName, 130);
        TextInputWidget fallbackInput = new TextInputWidget.Builder()
            .text(selectDefaultFallbackWorld(worldName, fallbackOptions))
            .placeholder("Fallback World")
            .size(220, 18)
            .build();
        builder.addRow("Fallback", fallbackInput);
        PopupWidget[] popupRef = new PopupWidget[1];
        IconButton actionButton = new IconButton.Builder()
            .label("Unload")
            .imagePath("hide.png")
            .accentType(ThemeManager.getAccent("danger"))
            .size(110, 20)
            .onClick(() -> {
                String fallbackWorld = safeText(fallbackInput.getText()).trim();
                if (!WorldUiSupport.containsIgnoreCase(fallbackOptions, fallbackWorld)) {
                    new Notification("World Action Failed", "Select A World From The Fallback List", Notification.Type.ERROR);
                    return;
                }
                action.accept(fallbackWorld);
                if (popupRef[0] != null) {
                    popupRef[0].hide();
                }
            })
            .build();
        builder.addTitleAction("Unload", () -> actionButton.onClick(0, 0, 0), PopupWidget.TitleActionRole.DESTRUCTIVE);
        popupRef[0] = builder.build();
        addDrawableChild(popupRef[0]);
        popupRef[0].show();
    }

    private PopupWidget.Builder fallbackBuilder(String title, String worldName, int height) {
        return new PopupWidget.Builder(title + " | " + worldName)
            .setResizable(false)
            .setAntiOutOfBound(true)
            .setBoundOffset(desktopMode ? 35 : 0)
            .width(430);
    }

    private void showWorldPurgePopup(String worldName) {
        PopupWidget.Builder builder = new PopupWidget.Builder("Purge Entities")
            .setResizable(false)
            .setAntiOutOfBound(true)
            .setBoundOffset(desktopMode ? 35 : 0)
            .width(420);
        ToggleWidget monsters = detailToggle("Monsters", true, 96);
        ToggleWidget animals = detailToggle("Animals", false, 90);
        ToggleWidget ambient = detailToggle("Ambient", false, 90);
        ToggleWidget misc = detailToggle("Misc", false, 80);
        ToggleWidget vehicles = detailToggle("Vehicles", false, 92);
        ToggleWidget items = detailToggle("Items", false, 80);
        builder.addRow("Types", monsters, animals, ambient);
        builder.addRow("More", misc, vehicles, items);
        PopupWidget[] popupRef = new PopupWidget[1];
        IconButton purgeButton = new IconButton.Builder()
            .label("Purge")
            .imagePath("delete.png")
            .accentType(ThemeManager.getAccent("danger"))
            .size(110, 20)
            .onClick(() -> {
                if (!monsters.getValue() && !animals.getValue() && !ambient.getValue() && !misc.getValue() && !vehicles.getValue() && !items.getValue()) {
                    new Notification("World Action Failed", "Select Purge Types", Notification.Type.ERROR);
                    return;
                }
                worldManager().purgeWorld(serverId, worldName, monsters.getValue(), animals.getValue(), ambient.getValue(), misc.getValue(), vehicles.getValue(), items.getValue());
                if (popupRef[0] != null) {
                    popupRef[0].hide();
                }
            })
            .build();
        builder.addTitleAction("Purge", () -> purgeButton.onClick(0, 0, 0), PopupWidget.TitleActionRole.DESTRUCTIVE);
        popupRef[0] = builder.build();
        addDrawableChild(popupRef[0]);
        popupRef[0].show();
    }

    private void showWorldTeleportPopup(String worldName) {
        PopupWidget.Builder builder = new PopupWidget.Builder("Teleport Player")
            .onClose(this::closePlayerSelector)
            .setResizable(false)
            .setAntiOutOfBound(true)
            .setBoundOffset(desktopMode ? 35 : 0)
            .width(440);
        String[] selectedPlayer = {""};
        AnimatedButton playerButton = new AnimatedButton.Builder()
            .label("Select Player")
            .size(220, 18)
            .entranceAnimation(false)
            .build();
        playerButton.setAction(() -> showPlayerSelector(playerButton, selectedPlayer[0], player -> {
            selectedPlayer[0] = player;
            playerButton.setMessage(player.isBlank() ? "Select Player" : player);
        }));
        TextInputWidget xInput = new TextInputWidget.Builder().placeholder("X").size(82, 18).build();
        TextInputWidget yInput = new TextInputWidget.Builder().placeholder("Y").size(82, 18).build();
        TextInputWidget zInput = new TextInputWidget.Builder().placeholder("Z").size(82, 18).build();
        TextInputWidget yawInput = new TextInputWidget.Builder().placeholder("Yaw").size(82, 18).build();
        TextInputWidget pitchInput = new TextInputWidget.Builder().placeholder("Pitch").size(82, 18).build();
        builder.addRow("Player", playerButton);
        builder.addRow("Position", xInput, yInput, zInput);
        builder.addRow("Rotation", yawInput, pitchInput);
        PopupWidget[] popupRef = new PopupWidget[1];
        IconButton spawnButton = new IconButton.Builder()
            .label("Spawn")
            .imagePath("earth.png")
            .size(105, 20)
            .onClick(() -> {
                String playerName = safeText(selectedPlayer[0]).trim();
                if (playerName.isBlank()) {
                    new Notification("World Action Failed", "Player Required", Notification.Type.ERROR);
                    return;
                }
                worldManager().teleportPlayerToWorldSpawn(serverId, playerName, worldName);
                closePlayerSelector();
                if (popupRef[0] != null) {
                    popupRef[0].hide();
                }
            })
            .build();
        IconButton teleportButton = new IconButton.Builder()
            .label("Teleport")
            .imagePath("steve.png")
            .accentType(ThemeManager.getAccent("nice"))
            .size(120, 20)
            .onClick(() -> {
                String playerName = safeText(selectedPlayer[0]).trim();
                if (playerName.isBlank()) {
                    new Notification("World Action Failed", "Player Required", Notification.Type.ERROR);
                    return;
                }
                if (!WorldUiSupport.isCompleteOrBlank(xInput.getText(), yInput.getText(), zInput.getText())
                    || !WorldUiSupport.isCompleteOrBlank(yawInput.getText(), pitchInput.getText())) {
                    new Notification("World Action Failed", "Complete Coordinates", Notification.Type.ERROR);
                    return;
                }
                worldManager().teleportPlayerToWorld(serverId, playerName, worldName, parseNullableDouble(xInput.getText()),
                    parseNullableDouble(yInput.getText()), parseNullableDouble(zInput.getText()), parseNullableFloat(yawInput.getText()),
                    parseNullableFloat(pitchInput.getText()));
                closePlayerSelector();
                if (popupRef[0] != null) {
                    popupRef[0].hide();
                }
            })
            .build();
        builder.addTitleAction("Spawn", () -> spawnButton.onClick(0, 0, 0), PopupWidget.TitleActionRole.SECONDARY);
        builder.addTitleAction("Teleport", () -> teleportButton.onClick(0, 0, 0), PopupWidget.TitleActionRole.PRIMARY);
        popupRef[0] = builder.build();
        addDrawableChild(popupRef[0]);
        popupRef[0].show();
    }

    private void showPlayerSelector(AnimatedWidget anchor, String selected, Consumer<String> onSelected) {
        FlowManager manager = worldManager();
        if (manager == null || anchor == null || onSelected == null) {
            return;
        }
        closePlayerSelector();
        manager.requestPlayerTrackingSnapshot(serverId);
        List<PlayerDossier> players = manager.getOnlinePlayersForServer(serverId);
        var overlay = ScreenManager.getInstance().getPopupOverlay();
        ItemSelectorWidget[] selectorRef = new ItemSelectorWidget[1];
        ItemSelectorWidget selector = new ItemSelectorWidget.Builder(overlay)
            .size(220, 240)
            .dismissOnSelect(true)
            .emptyMessage("No Players")
            .onClose(() -> closePlayerSelector(selectorRef[0]))
            .build();
        selector.setLayer(900);
        selector.setPriority(30);
        selectorRef[0] = selector;
        activePlayerSelector = selector;
        for (PlayerDossier player : players) {
            if (player == null || safeText(player.getPlayerName()).isBlank()) {
                continue;
            }
            String name = player.getPlayerName();
            String uuid = safeText(player.getPlayerId());
            selector.addItem(name, uuid, name + " " + uuid, () -> onSelected.accept(name));
        }
        selector.setSelectedItem(selected);
        overlay.addDrawableChild(selector);
        selector.show(anchor.getX(), anchor.getY() + anchor.getHeight());
    }

    private void closePlayerSelector() {
        closePlayerSelector(activePlayerSelector);
    }

    private void closePlayerSelector(ItemSelectorWidget selector) {
        if (selector == null) {
            return;
        }
        selector.onClose = null;
        selector.hide();
        ScreenManager.getInstance().getPopupOverlay().remove(selector);
        if (selector == activePlayerSelector) {
            activePlayerSelector = null;
        }
    }

    private void showInventoryGroupsPopup() {
        if (worldManager() == null) return;
        if (savedGroups != null) {
            refreshGroupRows();
            showGroups(true);
            return;
        }
        clearGroupWidgets();
        showGroups(true);
        int rowWidth = Math.max(120, detailPane.getWidth() - 18);
        IconButton createButton = new IconButton.Builder()
            .label("Create Group").imagePath("create.png").accentType(ThemeManager.getAccent("nice"))
            .size(112, 20).entranceAnimation(false).onClick(() -> showInventoryGroupPopup(null)).build();
        IconButton closeButton = new IconButton.Builder()
            .label("Back To World").imagePath("goback.png").size(120, 20).entranceAnimation(false)
            .onClick(this::showWorld).build();
        addDetailWidget(message("Inventory Groups", "Choose worlds and the player state they share", "resources.png"));
        addDetailWidget(row("Group Actions", rowWidth, createButton, closeButton));
        savedGroups = groupCard("Saved Groups");
        addCardRow(savedGroups, "empty", message("No Inventory Groups", "Create a group to share player state between worlds", "resources.png"));
        refreshGroupRows();
    }

    private void refreshGroupRows() {
        FlowManager manager = worldManager();
        if (savedGroups == null || manager == null) return;
        List<WorldInventoryGroup> groups = new ArrayList<>(manager.getWorldInventoryGroupsForServer(serverId));
        groups.removeIf(group -> group == null || safeText(group.getGroupId()).isBlank());
        groups.sort(Comparator.comparing(WorldInventoryGroup::getGroupId, String.CASE_INSENSITIVE_ORDER));
        Set<String> retained = new LinkedHashSet<>();
        for (WorldInventoryGroup group : groups) {
            String id = group.getGroupId();
            retained.add(id);
            MountableButtonWidget entry = groupRows.get(id);
            if (entry == null) {
                Runnable edit = () -> {
                    WorldInventoryGroup current = manager.getWorldInventoryGroup(serverId, id);
                    if (current != null) showInventoryGroupPopup(current);
                };
                SquareButtonWidget editButton = new SquareButtonWidget.Builder().imagePath("edit.png").hint("Edit Group").onClick(edit).build();
                SquareButtonWidget deleteButton = new SquareButtonWidget.Builder().imagePath("delete.png").hint("Delete Group")
                    .accentType(ThemeManager.getAccent("danger")).onClick(() -> manager.deleteInventoryGroup(serverId, id)).build();
                entry = new MountableButtonWidget.Builder(id).addWidget(editButton).addWidget(deleteButton)
                    .onClick(edit).entranceAnimation(false).build();
                groupRows.put(id, entry);
                addCardRow(savedGroups, "group:" + id, entry);
            }
            String summary = inventoryGroupSummary(group);
            entry.setDescription(summary);
            entry.setHint(summary);
        }
        for (String id : new ArrayList<>(groupRows.keySet())) {
            if (!retained.contains(id)) {
                savedGroups.removeRow("group:" + id);
                groupRows.remove(id);
            }
        }
        savedGroups.setRowVisibility("empty", groups.isEmpty());
        if (!savedGroups.isCollapsed) savedGroups.fitContentHeight();
        detailPane.updateWidgetPositions();
    }

    private String inventoryGroupSummary(WorldInventoryGroup group) {
        String display = safeText(group.getDisplayName()).isBlank() ? group.getGroupId() : group.getDisplayName();
        List<String> worlds = group.getWorlds() == null ? List.of() : group.getWorlds();
        return display + " | " + worlds.size() + " Worlds | " + summarizeInventoryGroupShares(group);
    }

    private String summarizeInventoryGroupShares(WorldInventoryGroup group) {
        List<String> parts = new ArrayList<>();
        if (group.isShareInventory()) parts.add("Inventory");
        if (group.isShareArmor()) parts.add("Armor");
        if (group.isShareOffhand()) parts.add("Offhand");
        if (group.isShareEnderChest()) parts.add("Ender Chest");
        if (group.isShareHealth()) parts.add("Health");
        if (group.isShareHunger()) parts.add("Hunger");
        if (group.isShareExperience()) parts.add("Experience");
        if (group.isShareGameMode()) parts.add("Game Mode");
        if (group.isSharePotionEffects()) parts.add("Potions");
        if (group.isShareLastLocation()) parts.add("Last Location");
        if (group.isShareBedSpawn()) parts.add("Bed Spawn");
        return parts.isEmpty() ? "No Shared State" : String.join(", ", parts);
    }

    private void showInventoryGroupPopup(WorldInventoryGroup existingGroup) {
        FlowManager manager = worldManager();
        if (manager == null) {
            return;
        }
        boolean editing = existingGroup != null;
        clearGroupWidgets();
        showGroups(true);
        int rowWidth = Math.max(120, detailPane.getWidth() - 18);
        TextInputWidget displayName = new TextInputWidget.Builder()
            .text(editing ? safeText(existingGroup.getDisplayName()) : "")
            .placeholder("Group Name")
            .forcePlaceholder(false)
            .size(Math.max(220, rowWidth - 12), 20)
            .build();
        displayName.entranceAnimationEnabled = false;
        Set<String> selectedWorlds = new LinkedHashSet<>(editing ? existingGroup.getWorlds() : defaultGroupWorldSelection());
        ToggleWidget inventory = detailToggle("Inventory", !editing || existingGroup.isShareInventory(), 92);
        ToggleWidget armor = detailToggle("Armor", !editing || existingGroup.isShareArmor(), 80);
        ToggleWidget offhand = detailToggle("Offhand", !editing || existingGroup.isShareOffhand(), 88);
        ToggleWidget enderChest = detailToggle("Ender Chest", !editing || existingGroup.isShareEnderChest(), 110);
        ToggleWidget health = detailToggle("Health", !editing || existingGroup.isShareHealth(), 82);
        ToggleWidget hunger = detailToggle("Hunger", !editing || existingGroup.isShareHunger(), 86);
        ToggleWidget experience = detailToggle("Experience", !editing || existingGroup.isShareExperience(), 105);
        ToggleWidget gameMode = detailToggle("Game Mode", !editing || existingGroup.isShareGameMode(), 105);
        ToggleWidget potions = detailToggle("Potions", !editing || existingGroup.isSharePotionEffects(), 90);
        ToggleWidget lastLocation = detailToggle("Last Location", !editing || existingGroup.isShareLastLocation(), 115);
        ToggleWidget bedSpawn = detailToggle("Bed Spawn", !editing || existingGroup.isShareBedSpawn(), 100);
        addDetailWidget(message(editing ? "Edit Inventory Group" : "Create Inventory Group", "Choose the worlds and player state this group shares", "resources.png"));
        Setting identity = groupCard("Group Details");
        addCardRow(identity, "name", fields().addField("Display Name", displayName).build());
        addInventoryGroupWorldRow(selectedWorlds);
        Setting items = groupCard("Inventory");
        addField(items, "inventory", "Inventory", "Share the main inventory", inventory);
        addField(items, "armor", "Armor", "Share equipped armor", armor);
        addField(items, "offhand", "Offhand", "Share the offhand item", offhand);
        addField(items, "ender", "Ender Chest", "Share ender chest contents", enderChest);
        Setting player = groupCard("Player State");
        addField(player, "health", "Health", "Share player health", health);
        addField(player, "hunger", "Hunger", "Share food and hunger state", hunger);
        addField(player, "experience", "Experience", "Share experience levels and progress", experience);
        addField(player, "mode", "Game Mode", "Share the player game mode", gameMode);
        Setting location = groupCard("Effects And Location");
        addField(location, "effects", "Potion Effects", "Share active potion effects", potions);
        addField(location, "last", "Last Location", "Share the last recorded player location", lastLocation);
        addField(location, "bed", "Bed Spawn", "Share the player bed spawn", bedSpawn);
        IconButton save = new IconButton.Builder()
            .label(editing ? "Save Group" : "Create Group")
            .imagePath("save.png")
            .accentType(ThemeManager.getAccent("nice"))
            .size(90, 18)
            .entranceAnimation(false)
            .onClick(() -> {
                String name = safeText(displayName.getText()).trim();
                String id = editing ? safeText(existingGroup.getGroupId()).trim() : inventoryGroupIdFromName(name);
                if (!editing && name.isBlank()) {
                    new Notification("World Action Failed", "Group Name Required", Notification.Type.ERROR);
                    return;
                }
                if (!WorldUiSupport.isValidSimpleId(id)) {
                    new Notification("World Action Failed", "Invalid Group Name", Notification.Type.ERROR);
                    return;
                }
                if (!editing && manager.getWorldInventoryGroup(serverId, id) != null) {
                    new Notification("World Action Failed", "Group Exists", Notification.Type.ERROR);
                    return;
                }
                WorldInventoryGroup group = new WorldInventoryGroup();
                group.setGroupId(id);
                group.setDisplayName(name);
                group.setWorlds(new ArrayList<>(selectedWorlds));
                group.setShareInventory(inventory.getValue());
                group.setShareArmor(armor.getValue());
                group.setShareOffhand(offhand.getValue());
                group.setShareEnderChest(enderChest.getValue());
                group.setShareHealth(health.getValue());
                group.setShareHunger(hunger.getValue());
                group.setShareExperience(experience.getValue());
                group.setShareGameMode(gameMode.getValue());
                group.setSharePotionEffects(potions.getValue());
                group.setShareLastLocation(lastLocation.getValue());
                group.setShareBedSpawn(bedSpawn.getValue());
                String action = editing ? "updateInventoryGroup" : "createInventoryGroup";
                manager.beginWorldOperationNotification(serverId, name.isBlank() ? id : name, 1, editing ? "Saving Group" : "Creating Group", editing ? "Group Saved" : "Group Created", editing ? "Group Save Failed" : "Group Create Failed");
                manager.suppressNextWorldSuccessNotification(serverId, action);
                if (editing) {
                    manager.updateInventoryGroup(serverId, group);
                } else {
                    manager.createInventoryGroup(serverId, group);
                }
                showInventoryGroupsPopup();
            })
            .build();
        IconButton cancel = new IconButton.Builder()
            .label("Back")
            .imagePath("close.png")
            .size(84, 18)
            .entranceAnimation(false)
            .onClick(this::showInventoryGroupsPopup)
            .build();
        addDetailWidget(row("Group Actions", rowWidth, save, cancel));
        detailPane.updateWidgetPositions();
    }

    private Setting groupCard(String title) {
        Setting card = new Setting.Builder(title).build();
        addDetailWidget(card);
        return card;
    }

    private void addInventoryGroupWorldRow(Set<String> selectedWorlds) {
        List<String> worlds = worldNameOptions();
        Setting membership = groupCard("Worlds");
        if (worlds.isEmpty()) {
            addCardRow(membership, "empty", message("No Worlds", "No worlds are available for this group", "earth.png"));
            return;
        }
        TitledRowWidget.Builder row = fields();
        int index = 0;
        for (String world : worlds) {
            ToggleWidget toggle = new ToggleWidget.Builder().toggled(containsIgnoreCase(selectedWorlds, world)).entranceAnimation(false)
                .onChange(value -> {
                    if (value) {
                        selectedWorlds.add(world);
                    } else {
                        selectedWorlds.removeIf(selected -> selected.equalsIgnoreCase(world));
                    }
                }).build();
            row.addField("", SettingsForm.field(world, "Include this world in the group", toggle));
            if (++index % 2 == 0) {
                addCardRow(membership, "worlds:" + index, row.build());
                row = fields();
            }
        }
        if (index % 2 != 0) addCardRow(membership, "worlds:" + index, row.build());
    }

    private String inventoryGroupIdFromName(String name) {
        String id = safeText(name).trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_").replaceAll("_+", "_").replaceAll("^_|_$", "");
        return id.isBlank() ? "group" : id;
    }

    private List<String> defaultGroupWorldSelection() {
        return safeText(worldName).isBlank() ? List.of() : List.of(worldName);
    }

    @Override
    public void handleWorldOperationResult(WorldOperationResult result) {
        refreshDetails();
    }

    private boolean containsIgnoreCase(Set<String> values, String value) {
        if (values == null || value == null) {
            return false;
        }
        for (String entry : values) {
            if (entry != null && entry.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    private List<String> onlinePlayerNames() {
        FlowManager manager = worldManager();
        return manager == null ? List.of() : WorldUiSupport.normalizeUniqueEntries(manager.getOnlinePlayerNamesForServer(serverId));
    }

    private List<String> worldNameOptions() {
        FlowManager manager = worldManager();
        if (manager == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>(manager.getWorldsForServer(serverId).keySet());
        names = WorldUiSupport.normalizeUniqueEntries(names);
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    private List<String> inventoryGroupOptions() {
        FlowManager manager = worldManager();
        if (manager == null) {
            return List.of("No Group");
        }
        List<String> groups = new ArrayList<>();
        groups.add("No Group");
        for (WorldInventoryGroup group : manager.getWorldInventoryGroupsForServer(serverId)) {
            if (group != null && !safeText(group.getGroupId()).isBlank()) {
                groups.add(group.getGroupId());
            }
        }
        return WorldUiSupport.normalizeUniqueEntries(groups);
    }

    private List<String> fallbackWorldOptions(String worldName) {
        List<String> options = new ArrayList<>(worldNameOptions());
        options.removeIf(option -> option != null && option.equalsIgnoreCase(worldName));
        return options;
    }

    private String selectDefaultFallbackWorld(String worldName, List<String> fallbackOptions) {
        if (fallbackOptions == null || fallbackOptions.isEmpty()) {
            return "";
        }
        WorldRegistryEntry world = worldManager() != null ? worldManager().getWorld(serverId, worldName) : null;
        WorldProfileSettings profile = world == null ? null : world.getProfileSettings();
        List<String> preferred = new ArrayList<>();
        if (profile != null) {
            preferred.add(profile.getRespawnWorld());
            preferred.add(profile.getLinkedOverworld());
        }
        preferred.add("world");
        preferred.add("overworld");
        for (String candidate : preferred) {
            for (String option : fallbackOptions) {
                if (option != null && option.equalsIgnoreCase(safeText(candidate))) {
                    return option;
                }
            }
        }
        return fallbackOptions.getFirst();
    }
    @Override
    public String getDesktopAppId() {
        return "world-designer";
    }

    @Override
    public String getDesktopAppTitle() {
        return "World Designer";
    }

    @Override
    public String getDesktopAppIconPath() {
        return "earth.png";
    }

    @Override
    public DesktopWindowBehavior getDesktopWindowBehavior() {
        return DesktopWindowBehavior.SINGLETON;
    }

    @Override
    public boolean shouldForceSuperScreen() {
        return desktopMode && !(parent instanceof Screen);
    }

    public String worldName() {
        return worldName;
    }

    public String serverId() {
        return serverId;
    }

    @Override
    public <T extends Widget> T addDrawableChild(T widget) {
        if (widget instanceof ContextMenuWidget) {
            return super.addDrawableChild(widget);
        }
        if (parent instanceof Screen screen && screen != this) {
            screen.addDrawableChild(widget);
            return widget;
        }
        return super.addDrawableChild(widget);
    }

    @Override
    public void remove(Widget widget) {
        if (widget instanceof ContextMenuWidget) {
            super.remove(widget);
            return;
        }
        if (parent instanceof Screen screen && screen != this) {
            screen.remove(widget);
            return;
        }
        super.remove(widget);
    }

    private WorldDashboardEntry findWorldDashboard(String worldName) {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null || worldName == null) {
            return null;
        }
        for (WorldDashboardEntry entry : manager.getWorldDashboardForServer(serverId)) {
            if (entry != null && entry.getWorldName() != null && entry.getWorldName().equalsIgnoreCase(worldName)) {
                return entry;
            }
        }
        return null;
    }

    private IconButton readOnlyButton(String text) {
        IconButton button = new IconButton.Builder()
            .label(text)
            .autoWidthOnTextChange(true)
            .entranceAnimation(false)
            .build();
        button.active = false;
        return button;
    }

    private String safeText(String value) {
        return value == null ? "" : value;
    }

    private Long parseNullableLong(String value) {
        String text = safeText(value).trim();
        if (text.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Double parseNullableDouble(String value) {
        String text = safeText(value).trim();
        if (text.isBlank()) {
            return 0.0;
        }
        try {
            return Double.parseDouble(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Float parseNullableFloat(String value) {
        String text = safeText(value).trim();
        if (text.isBlank()) {
            return 0.0F;
        }
        try {
            return Float.parseFloat(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private String formatDecimal(double value) {
        if (Math.abs(value - Math.rint(value)) < 0.00001) {
            return String.valueOf((long) Math.rint(value));
        }
        return String.format(Locale.ROOT, "%.2f", value);
    }
}
