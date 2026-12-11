package redxax.oxy.remotely.flow.ui;

import redxax.oxy.remotely.util.BrowserSafeState;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.DesignerSaveNotifications;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.data.flow.OptionCatalogItem;
import redxax.oxy.remotely.data.flow.OptionCatalogLoader;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.flow.data.FlowDataType;
import redxax.oxy.remotely.flow.data.FlowGraph;
import redxax.oxy.remotely.flow.data.FlowWorkspaceDocument;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.studio.ReSyncCollaborativeView;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioPanelState;
import redxax.oxy.remotely.flow.ui.studio.ReSyncResourceCreator;
import redxax.oxy.remotely.flow.ui.studio.StudioPanel;
import redxax.oxy.remotely.flow.ui.studio.StudioResourceRenameAware;
import redxax.oxy.remotely.flow.ui.studio.StudioSaveProvider;
import redxax.oxy.remotely.flow.ui.studio.ReSyncNaming;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.desktop.DesktopWindowBehaviorProvider;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.CompactBindingWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.resync.flow.workspace.WorkspacePatch;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static restudio.rescreen.config.Config.desktopMode;

public class AdvancementDesignerScreen extends StudioScreen implements DesktopWindowBehaviorProvider, StudioCloseHandledScreen, StudioResourceRenameAware, ReSyncCollaborativeView, StudioSaveProvider {
    private static final Set<AdvancementDesignerScreen> OPEN_SCREENS = BrowserSafeState.set();
    private static final String BLOCK_CATALOG = "server:minecraft:block";
    private static final String BIOME_CATALOG = "server:minecraft:biome";
    private static final String ENTITY_CATALOG = "server:minecraft:entity_type";
    private static final String POTION_EFFECT_CATALOG = "server:minecraft:potion_effect";
    private static final String RECIPE_CATALOG = "server:minecraft:recipe";
    private static final String WORLD_CATALOG = "server:minecraft:world";
    private static final OptionCatalogLoader.Profile CATALOGS = OptionCatalogLoader.profile(
        BLOCK_CATALOG, BIOME_CATALOG, ENTITY_CATALOG, POTION_EFFECT_CATALOG, RECIPE_CATALOG, WORLD_CATALOG);
    private static final int WINDOW_WIDTH = 252;
    private static final int WINDOW_HEIGHT = 140;
    private static final int VIEWPORT_X = 9;
    private static final int VIEWPORT_Y = 18;
    private static final int VIEWPORT_WIDTH = 234;
    private static final int VIEWPORT_HEIGHT = 113;
    private static final int ADVANCEMENT_X_SCALE = 28;
    private static final int ADVANCEMENT_Y_SCALE = 27;
    private static final int NODE_WIDTH = 26;
    private static final int NODE_HEIGHT = 26;
    private static final int FRAME_X = 3;
    private static final int ICON_X = 8;
    private static final int ICON_Y = 5;
    private static final int TITLE_BOX_MIN_WIDTH = 109;
    private static final int TITLE_TEXT_MAX_WIDTH = 163;
    private static final int TITLE_TEXT_X = 32;
    private static final int DESCRIPTION_TEXT_X = 5;
    private static final int TEXT_LINE_HEIGHT = 9;
    private static final int TITLE_BOX_EXTRA_HEIGHT = 17;
    private static final int DESCRIPTION_BOX_EXTRA_HEIGHT = 6;
    private static final int DESCRIPTION_TEXT_Y_OFFSET = -1;
    private static final int TOOLTIP_SLICE_WIDTH = 200;
    private static final int TOOLTIP_SLICE_HEIGHT = 26;
    private static final int TOOLTIP_SLICE_BORDER = 10;
    private static final int BACKGROUND_TILE_SIZE = 16;
    private static final int DRAG_AUTO_PAN_EDGE = 18;
    private static final double DRAG_AUTO_PAN_SPEED = 4.0;
    private static final int[] DESCRIPTION_SPLIT_OFFSETS = {0, 10, -10, 25, -25};
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private JsonObject tree;
    private final VersionedEditorDraft<JsonObject> treeDraft;
    private final String serverId;
    private final Object parent;
    private final boolean forceSuperScreen;
    private final boolean animateTopHeader;
    private final ReSyncStudioPanelState panelState = new ReSyncStudioPanelState();
    private final History<JsonObject> history = documentHistory(() -> tree.deepCopy(), this::restore, this::collaborationEditVersion);
    private final HistoryRebaseCoordinator<JsonObject> historyRebase;
    private volatile long collaborationLifecycle = 1L;

    @Override
    public void resourceRenamed(String type, String oldId, String newId) {
        if (treeDraft.defer(() -> resourceRenamed(type, oldId, newId))) {
            return;
        }
        treeDraft.markMutation();
        if (oldId.equals(ReSyncResourceType.ADVANCEMENT_TREE.extractId(tree))) {
            ReSyncResourceType.ADVANCEMENT_TREE.applyRename(tree, newId);
            refreshInspectorTitle();
        }
    }

    private StudioPanel inspectorPanel;
    private SidePanel inspector;
    private ItemSelectorWidget activeSearchSelector;
    private Supplier<List<String>> activeSelectorOptions;
    private Supplier<String> activeSelectorSelected;
    private Consumer<String> activeSelectorOnSelected;
    private String activeSelectorCatalogSource;
    private boolean activeSelectorUsesRecipeCatalog;
    private String lastInspectorNode = "";
    private InspectorLayout inspectorLayout;
    private List<PanelContent.Entry> treeEntries = List.of();
    private PanelContent.Category displayOptions;
    private List<PanelContent.Entry> advancementEntries;
    private PanelContent.Entry nodeIdEntry;
    private PanelContent.Entry completionEntry;
    private PanelContent.Entry predicateEntry;
    private PanelContent.Entry onCompleteEntry;
    private List<RewardInput> rewardInputs;
    private List<PanelContent.Entry> rewardEntries;
    private CompactBindingWidget completionBinding;
    private CompactBindingWidget predicateBinding;
    private CompactBindingWidget runBinding;
    private AnimatedButton backgroundButton;
    private ToggleWidget enabledToggle;
    private TextInputWidget nodeIdInput;
    private TextInputWidget titleInput;
    private TextInputWidget descriptionInput;
    private String inspectorEditNodeId = "root";
    private boolean syncingInspector;
    private IconButton iconButton;
    private String iconButtonValue;
    private DropDownWidget<String> frameDropdown;
    private ToggleWidget showToastToggle;
    private ToggleWidget announceChatToggle;
    private ToggleWidget hiddenToggle;
    private String selectedNode = "root";
    private String draggedNode;
    private String dragTargetNode;
    private double panX;
    private double panY;
    private double dragOffsetX;
    private double dragOffsetY;
    private double dragViewPanX;
    private double dragViewPanY;
    private boolean nodeDragMoved;
    private boolean customPan;
    private boolean closingRequested;
    private boolean closeCompleted;
    private boolean studioCloseNotified;
    private Runnable studioCloseHandler;

    @Override
    public JsonObject collaborationDocument() {
        commitNodeId(inspectorEditNodeId);
        return tree.deepCopy();
    }

    @Override
    public JsonObject collaborationBaseline() {
        return history.savedSnapshot();
    }

    @Override
    public boolean hasUnsavedChanges() {
        return pendingNodeId(inspectorEditNodeId) != null || super.hasUnsavedChanges();
    }

    @Override
    public long collaborationLifecycle() {
        return collaborationLifecycle;
    }

    @Override
    public long collaborationEditVersion() {
        return treeDraft.editVersion();
    }

    @Override
    public boolean requestCollaborationDocument(Consumer<CollaborationDocumentSnapshot> completion) {
        if (completion == null) {
            return false;
        }
        long lifecycle = collaborationLifecycle;
        return treeDraft.requestProjection(ReSyncResourceType.ADVANCEMENT_TREE.typeId(),
            ReSyncResourceType.ADVANCEMENT_TREE.extractId(tree), this::collaborationDocument,
            projection -> completion.accept(collaborationSnapshot(lifecycle, projection)));
    }

    private CollaborationDocumentSnapshot collaborationSnapshot(long lifecycle,
                                                                 VersionedEditorDraft.ProjectionSnapshot projection) {
        RuntimeException failure = projection.failure();
        JsonObject document = null;
        if (failure == null) {
            try {
                document = gson.fromJson(projection.payload(), JsonObject.class);
                if (document == null) {
                    failure = new IllegalStateException("Collaboration Snapshot Is Empty");
                }
            } catch (RuntimeException | Error exception) {
                failure = exception instanceof RuntimeException runtime ? runtime : new IllegalStateException(exception);
            }
        }
        if (failure == null && lifecycle != collaborationLifecycle) {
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
        return treeDraft.runMutation(() -> {
            if (expectedEditVersion >= 0L && treeDraft.editVersion() != expectedEditVersion) {
                throw new IllegalStateException("Collaboration Edit Changed");
            }
            if (document == null) {
                throw new IllegalArgumentException("Collaboration Document Is Required");
            }
            if (tree == null) {
                throw new IllegalStateException("Advancement Tree Is Unavailable");
            }
            applyCollaborationDocument(document, patches);
        }, result ->
            completion.accept(new CollaborationDocumentApplyResult(this, lifecycle, result.beforeEditVersion(),
                result.afterEditVersion(), result.successful(), result.failure())));
    }

    @Override
    public void applyCollaborationDocument(JsonObject document, List<WorkspacePatch<JsonElement>> patches) {
        if (treeDraft.defer(() -> applyCollaborationDocument(document, patches))) {
            return;
        }
        treeDraft.markMutation();
        restore(document);
    }

    @Override
    public void rebaseCollaborationHistory(List<WorkspacePatch<JsonElement>> patches) {
        if (patches == null || patches.isEmpty()) {
            return;
        }
        historyRebase.request(patches, copiedPatches -> snapshot -> {
            JsonObject historic = snapshot.deepCopy();
            FlowWorkspaceDocument.apply(historic, copiedPatches);
            return historic;
        });
    }

    private TooltipLayout previewTooltip;

    private record TooltipLayout(String id, JsonObject node, int nodeX, int nodeY, int boxX, int titleY, int boxWidth, int titleHeight, int descriptionY, int descriptionTextY, int descriptionHeight, boolean flippedLeft, List<String> titleLines, List<String> descriptionLines) {
    }

    private record InspectorLayout(boolean root, boolean child, boolean predicate) {
    }

    private record RewardInput(PanelContent.Entry entry, TextInputWidget input, Function<JsonObject, String> read) {
    }

    private record LayoutNode(String id, JsonObject node, String parentId, List<LayoutNode> children, int depth, int x, float y, int childIndex, LayoutNode parent, LayoutNode previousSibling) {
    }

    private record AdvancementLayout(Map<String, LayoutNode> nodes, int minX, int minY, int maxX, int maxY) {
        LayoutNode node(String id) {
            return id != null ? nodes.get(id) : null;
        }
    }

    private static final class LayoutWorkNode {
        private final String id;
        private final JsonObject node;
        private final LayoutWorkNode parent;
        private final LayoutWorkNode previousSibling;
        private final int childIndex;
        private final List<LayoutWorkNode> children = new ArrayList<>();
        private LayoutWorkNode ancestor;
        private LayoutWorkNode thread;
        private int x;
        private float y = -1.0f;
        private float mod;
        private float change;
        private float shift;

        private LayoutWorkNode(String id, JsonObject node, LayoutWorkNode parent, LayoutWorkNode previousSibling, int childIndex, int x) {
            this.id = id;
            this.node = node;
            this.parent = parent;
            this.previousSibling = previousSibling;
            this.childIndex = childIndex;
            this.x = x;
            this.ancestor = this;
        }
    }

    @Override
    protected String studioServerId() { return serverId; }

    public AdvancementDesignerScreen(JsonObject tree, String serverId, Object parent) {
        this(tree, serverId, parent, !(parent instanceof Screen));
    }

    public AdvancementDesignerScreen(JsonObject tree, String serverId, Object parent, boolean forceSuperScreen) {
        this(tree, serverId, parent, forceSuperScreen, false);
    }

    public AdvancementDesignerScreen(JsonObject tree, String serverId, Object parent, boolean forceSuperScreen, boolean animateTopHeader) {
        this.tree = tree != null ? tree : new JsonObject();
        this.serverId = serverId;
        this.parent = parent;
        this.forceSuperScreen = forceSuperScreen;
        this.animateTopHeader = animateTopHeader;
        autoResizeContainers = false;
        preserveStateOnDisplay = true;
        OPEN_SCREENS.add(this);
        treeDraft = new VersionedEditorDraft<>(this.tree, JsonObject::toString,
            payload -> JsonParser.parseString(payload).getAsJsonObject(), this::rebindTree, this::failSnapshot,
            () -> new Notification("Editor Busy", "Try Again", Notification.Type.WARN), JsonObject::deepCopy);
        historyRebase = new HistoryRebaseCoordinator<>(history,
            () -> serverId + ":" + ReSyncResourceType.ADVANCEMENT_TREE.extractId(tree), () -> collaborationLifecycle,
            () -> new Notification("Editor Busy", "Try Again", Notification.Type.WARN));
    }

    public String getDesktopAppId() {
        return "advancement-designer";
    }

    public String getDesktopAppTitle() {
        return "Advancement Designer";
    }

    public String getDesktopAppIconPath() {
        return "advancement.png";
    }

    @Override
    public DesktopWindowBehavior getDesktopWindowBehavior() {
        return DesktopWindowBehavior.SINGLETON;
    }

    @Override
    public boolean shouldForceSuperScreen() {
        return desktopMode && forceSuperScreen;
    }

    public static void refreshCatalogForServer(String serverId) {
        for (AdvancementDesignerScreen screen : OPEN_SCREENS) {
            if (screen != null && serverId != null && serverId.equals(screen.serverId)) {
                screen.onOptionCatalogRefreshed();
            }
        }
    }

    public static void refreshFlowBindingsForServer(String serverId) {
        refreshFlowBindingsForServer(serverId, null);
    }

    public static boolean hasOpenScreenForServer(String serverId) {
        for (AdvancementDesignerScreen screen : OPEN_SCREENS) {
            if (screen != null && serverId != null && serverId.equals(screen.serverId)) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasFlowBindingForServer(String serverId, String flowId) {
        for (AdvancementDesignerScreen screen : OPEN_SCREENS) {
            if (screen != null && serverId != null && serverId.equals(screen.serverId) && screen.hasFlowBinding(flowId)) {
                return true;
            }
        }
        return false;
    }

    public static void refreshFlowBindingsForServer(String serverId, String flowId) {
        for (AdvancementDesignerScreen screen : OPEN_SCREENS) {
            if (screen != null && serverId != null && serverId.equals(screen.serverId)) {
                screen.refreshDynamicBindings(flowId);
            }
        }
    }

    private boolean hasFlowBinding(String flowId) {
        return completionBinding != null && completionBinding.referencesTarget(flowId)
            || predicateBinding != null && predicateBinding.referencesTarget(flowId)
            || runBinding != null && runBinding.referencesTarget(flowId);
    }

    @Override
    public void init() {
        super.init();
        closingRequested = false;
        closeCompleted = false;
        studioCloseNotified = false;
        header().reset();
        if (shouldShowBackButton()) {
            header().addRight("close.png", this::requestClose, "Back");
        }
        header().addRight("save.png", this::save, "Save");
        header().addRight("delete.png", this::deleteSelected, "Delete Node");
        header().addRight("add.png", this::addNode, "Add Node");
        header().build();
        if (animateTopHeader) {
            startTopHeaderOpeningAnimation();
        }
        preloadCatalogs();
        ensureInspectorPanel();
        applyInspectorSelection();
    }

    private boolean shouldShowBackButton() {
        return !desktopMode || shouldForceSuperScreen();
    }

    private void onOptionCatalogRefreshed() {
        if (inspector != null) {
            applyInspectorSelection();
        }
        if (activeSearchSelector != null && activeSearchSelector.visible && !activeSelectorUsesRecipeCatalog && activeSelectorCatalogSource == null
            && activeSelectorSelected != null && activeSelectorOnSelected != null) {
            int selectorX = activeSearchSelector.getX();
            int selectorY = activeSearchSelector.getY();
            Supplier<List<String>> options = activeSelectorOptions;
            Supplier<String> selected = activeSelectorSelected;
            Consumer<String> onSelected = activeSelectorOnSelected;
            String catalogSource = activeSelectorCatalogSource;
            closeActiveSearchSelector();
            if (catalogSource != null && !catalogSource.isBlank()) {
                openCatalogSearchSelector(options, catalogSource, selected, onSelected, selectorX, selectorY);
            } else if (options != null) {
                openSearchSelector(options, selected, onSelected, selectorX, selectorY);
            }
        }
    }

    private void refreshDynamicBindings(String flowId) {
        if (inspectorLayout == null || !inspectorLayout.child()) {
            return;
        }
        if (completionBinding != null) {
            if (flowId == null || completionBinding.referencesTarget(flowId)) {
                completionBinding.refresh();
            }
        }
        if (inspectorLayout.predicate() && predicateBinding != null) {
            if (flowId == null || predicateBinding.referencesTarget(flowId)) {
                predicateBinding.refresh();
            }
        }
        if (runBinding != null) {
            if (flowId == null || runBinding.referencesTarget(flowId)) {
                runBinding.refresh();
            }
        }
    }

    private void preloadCatalogs() {
        ItemOptionCatalog.ensureLoaded(serverId);
        CATALOGS.preload(serverId);
    }

    private void requestCatalog(String source) {
        requestCatalog(source, false);
    }

    private void requestCatalog(String source, boolean forceRefresh) {
        if (forceRefresh) {
            OptionCatalogLoader.refresh(serverId, source);
        } else {
            OptionCatalogLoader.preload(serverId, source);
        }
    }

    @Override
    protected void prepareOwnerPaint(IDrawContext context, int mouseX, int mouseY, float delta) {
        historyRebase.drain();
        treeDraft.drain();
        previewTooltip = null;
        super.prepareOwnerPaint(context, mouseX, mouseY, delta);
        if (inspectorPanel != null && inspector != null && (inspector.isVisible() || inspector.getAnimatedWidth() > 1f)) {
            prepareStudioPanel(inspectorPanel, context, mouseX, mouseY, delta);
        }
    }

    @Override
    protected boolean cachesScenePaint() { return false; }

    @Override
    protected void paintScene(IDrawContext context, float delta) {
        super.paintScene(context, delta);
        if (inspectorPanel != null && inspector != null && (inspector.isVisible() || inspector.getAnimatedWidth() > 1f)) {
            paintStudioPanel(inspectorPanel, context, mouseX, mouseY, delta);
        }
    }

    @Override
    protected void paintHints(IDrawContext context) {
        super.paintHints(context);
        if (previewTooltip != null) {
            context.pushScissorState();
            context.clearScissor();
            try {
                drawTooltip(context, getGameAssets(), previewTooltip);
            } finally {
                context.popScissorState();
            }
        }
        if (inspectorPanel != null && inspector != null && (inspector.isVisible() || inspector.getAnimatedWidth() > 1f)) {
            renderStudioPanelHints(inspectorPanel, context);
        }
    }

    @Override
    public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        updateTopHeaderAnimation();
        updateInspectorLayout();
        updateCloseAnimation();
        super.render(context, mouseX, mouseY, delta);
    }

    @Override
    public void updatePositions() {
        super.updatePositions();
        updateInspectorLayout();
    }

    @Override
    public Kind minecraftPreviewBackground() {
        return forceSuperScreen ? Kind.ADVANCEMENTS : null;
    }

    @Override
    public void renderBackground(IDrawContext context, int mouseX, int mouseY, float delta) {
        if (!forceSuperScreen) {
            super.renderBackground(context, mouseX, mouseY, delta);
        } else if (!client.runtime().hasMinecraftPanoramaBackground()) {
            MinecraftScreenDarkening.renderLight(context, width, height);
        }
        int windowX = advancementWindowX();
        int windowY = advancementWindowY();
        int contentX = windowX + VIEWPORT_X + 1;
        int contentY = windowY + VIEWPORT_Y - 1;
        MinecraftGameAssets gameAssets = getGameAssets();
        JsonObject nodes = nodes();
        AdvancementLayout layout = layout(nodes);
        double viewPanX = viewPanX(layout);
        double viewPanY = viewPanY(layout);
        drawAdvancementBackground(context, gameAssets, windowX, windowY);
        context.pushScissorState();
        context.enableScissor(contentX, contentY, contentX + VIEWPORT_WIDTH, contentY + VIEWPORT_HEIGHT);
        drawTiledBackground(context, gameAssets, contentX, contentY, viewPanX, viewPanY);
        drawViewportDepth(context, contentX, contentY);
        for (Map.Entry<String, JsonElement> entry : nodes.entrySet()) {
            JsonObject node = entry.getValue().getAsJsonObject();
            drawConnection(context, layout, entry.getKey(), node, contentX, contentY, viewPanX, viewPanY, true);
        }
        for (Map.Entry<String, JsonElement> entry : nodes.entrySet()) {
            JsonObject node = entry.getValue().getAsJsonObject();
            drawConnection(context, layout, entry.getKey(), node, contentX, contentY, viewPanX, viewPanY, false);
        }
        if (isDraggingNode() && dragTargetNode != null) {
            drawDragTargetConnection(context, layout, contentX, contentY, viewPanX, viewPanY);
        }
        previewTooltip = null;
        boolean mouseInViewport = mouseX > contentX && mouseX < contentX + VIEWPORT_WIDTH && mouseY > contentY && mouseY < contentY + VIEWPORT_HEIGHT;
        for (Map.Entry<String, JsonElement> entry : nodes.entrySet()) {
            JsonObject node = entry.getValue().getAsJsonObject();
            boolean hidden = hidden(node);
            int x = nodeX(layout, entry.getKey(), contentX, viewPanX);
            int y = nodeY(layout, entry.getKey(), contentY, viewPanY);
            int frameX = x + FRAME_X;
            if (mouseInViewport && mouseX >= frameX && mouseX <= frameX + NODE_WIDTH && mouseY >= y && mouseY <= y + NODE_HEIGHT) {
                previewTooltip = tooltipLayout(layout, entry.getKey(), node, contentX, contentY, viewPanX, viewPanY);
            }
            drawSprite(context, gameAssets, frameSprite(node, entry.getKey().equals(selectedNode)), frameX, y, NODE_WIDTH, NODE_HEIGHT);
            if (entry.getKey().equals(dragTargetNode)) {
                context.fill(frameX - 2, y - 2, frameX + NODE_WIDTH + 2, y + NODE_HEIGHT + 2, 0x66FFFFFF);
            }
            MinecraftRenderItem icon = icon(node);
            if (icon != null) {
                context.drawItem(icon, x + ICON_X, y + ICON_Y, 0);
            }
            if (hidden) {
                drawHiddenNodeMarker(context, x + FRAME_X, y);
            }
        }
        context.popScissorState();
    }


    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (dispatchSidePanelMouseClicked(event)) {
            return true;
        }
        if (event.button() == ReMouseButton.LEFT && mouseClickedViewport(event.x(), event.y())) {
            setFocusedWidget(null);
            return true;
        }
        return super.mouseClicked(event);
    }

    private boolean mouseClickedViewport(double mouseX, double mouseY) {
        int contentX = advancementWindowX() + VIEWPORT_X;
        int contentY = advancementWindowY() + VIEWPORT_Y;
        if (mouseX < contentX || mouseX > contentX + VIEWPORT_WIDTH || mouseY < contentY || mouseY > contentY + VIEWPORT_HEIGHT) {
            return false;
        }
        JsonObject nodes = nodes();
        AdvancementLayout layout = layout(nodes);
        double viewPanX = viewPanX(layout);
        double viewPanY = viewPanY(layout);
        for (Map.Entry<String, JsonElement> entry : nodes.entrySet()) {
            JsonObject node = entry.getValue().getAsJsonObject();
            int x = nodeX(layout, entry.getKey(), contentX, viewPanX);
            int y = nodeY(layout, entry.getKey(), contentY, viewPanY);
            int frameX = x + FRAME_X;
            if (mouseX >= frameX && mouseX <= frameX + NODE_WIDTH && mouseY >= y && mouseY <= y + NODE_HEIGHT) {
                selectNode(entry.getKey());
                draggedNode = entry.getKey();
                dragOffsetX = mouseX - x;
                dragOffsetY = mouseY - y;
                dragViewPanX = viewPanX;
                dragViewPanY = viewPanY;
                dragTargetNode = null;
                nodeDragMoved = false;
                return true;
            }
        }
        draggedNode = "";
        return true;
    }


    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        if (dispatchSidePanelMouseDragged(event)) {
            return true;
        }
        if (event.button() != ReMouseButton.LEFT || draggedNode == null) {
            return super.mouseDragged(event);
        }
        if (draggedNode.isBlank()) {
            JsonObject nodes = nodes();
            AdvancementLayout layout = layout(nodes);
            if (!canPanViewport(layout)) {
                return true;
            }
            beginCustomPan(layout);
            panX += event.deltaX();
            panY += event.deltaY();
            clampPan(layout);
            return true;
        }
        JsonObject nodes = nodes();
        AdvancementLayout layout = layout(nodes);
        nodeDragMoved = true;
        updateDragBranchTarget(layout, event.x(), event.y());
        autoPanDraggedNode(layout, event.x(), event.y());
        refreshJson();
        return true;
    }


    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        if (dispatchSidePanelMouseReleased(event)) {
            return true;
        }
        if (event.button() == ReMouseButton.LEFT && isDraggingNode()) {
            commitDragBranchChange();
            draggedNode = null;
            dragTargetNode = null;
            nodeDragMoved = false;
            return true;
        }
        draggedNode = null;
        dragTargetNode = null;
        nodeDragMoved = false;
        return super.mouseReleased(event);
    }


    @Override
    public boolean mouseScrolled(ReScrollEvent event) {
        if (activeSearchSelector != null && activeSearchSelector.visible) {
            if (activeSearchSelector.mouseScrolled(event.retarget(activeSearchSelector, event.x(), event.y()))
                || activeSearchSelector.isMouseOver(event.x(), event.y())) {
                return true;
            }
        }
        if (inspector != null && (dispatchSidePanelMouseScrolled(event, inspector)
            || isSidePanelShown(inspector) && inspector.isMouseOver(event.x(), event.y()))) {
            return true;
        }
        if (super.mouseScrolled(event)) {
            return true;
        }
        int contentX = advancementWindowX() + VIEWPORT_X;
        int contentY = advancementWindowY() + VIEWPORT_Y;
        if (event.x() < contentX || event.x() > contentX + VIEWPORT_WIDTH || event.y() < contentY || event.y() > contentY + VIEWPORT_HEIGHT) {
            return false;
        }
        JsonObject nodes = nodes();
        AdvancementLayout layout = layout(nodes);
        if (!canPanViewport(layout)) {
            return false;
        }
        beginCustomPan(layout);
        panX += event.horizontalAmount() * 16;
        panY += event.verticalAmount() * 16;
        clampPan(layout);
        return true;
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (handleStudioSaveShortcut(event)) {
            return true;
        }
        if (activeSearchSelector != null && activeSearchSelector.visible && activeSearchSelector.keyPressed(event.retarget(activeSearchSelector))) {
            return true;
        }
        if (super.keyPressed(event)) {
            return true;
        }
        if (event.key() == ReKey.ESCAPE) {
            requestClose();
            return true;
        }
        if ((event.key() == ReKey.DELETE || event.key() == ReKey.BACKSPACE) && !isStudioKeyboardInputFocused()) {
            deleteSelected();
            return true;
        }
        return false;
    }

    @Override
    public boolean textInput(ReTextInputEvent event) {
        if (activeSearchSelector != null && activeSearchSelector.visible && activeSearchSelector.textInput(event.retarget(activeSearchSelector))) {
            return true;
        }
        return super.textInput(event);
    }

    @Override
    public void close() {
        requestClose();
    }

    @Override
    public void setStudioCloseHandler(Runnable closeHandler) {
        this.studioCloseHandler = closeHandler;
    }

    @Override
    public boolean isStudioCloseAnimationFinished() {
        return closeCompleted;
    }

    private void requestClose() {
        if (closeCompleted) {
            return;
        }
        if (desktopMode && isDesktopWindow()) {
            var overlay = ScreenManager.getInstance().getDesktopWindowsOverlay();
            if (overlay != null) {
                overlay.requestCloseWindowForScreen(this);
                return;
            }
        }
        if (!closingRequested) {
            closingRequested = true;
            if (animateTopHeader) {
                startTopHeaderClosingAnimation();
            }
            notifyStudioCloseStarted();
            closeActiveSearchSelector();
            if (inspector != null) {
                inspector.hide();
            }
        }
        updateCloseAnimation();
    }

    private void updateCloseAnimation() {
        if (!closingRequested || closeCompleted) {
            return;
        }
        if ((inspector == null || inspector.getAnimatedWidth() <= 1f) && (!animateTopHeader || isTopHeaderAnimationFinished())) {
            finishClose();
        }
    }

    private void notifyStudioCloseStarted() {
        if (studioCloseHandler != null && !studioCloseNotified) {
            studioCloseNotified = true;
            studioCloseHandler.run();
        }
    }

    private void finishClose() {
        if (closeCompleted) {
            return;
        }
        closeCompleted = true;
        collaborationLifecycle++;
        historyRebase.close();
        treeDraft.close();
        OPEN_SCREENS.remove(this);
        closeActiveSearchSelector();
        super.close();
        if (studioCloseHandler != null) {
            if (!studioCloseNotified) {
                studioCloseNotified = true;
                studioCloseHandler.run();
            }
            return;
        }
        if (parent != null) {
            if (RemotelyClient.INSTANCE != null && RemotelyClient.INSTANCE.getHost() != null) {
                RemotelyClient.INSTANCE.getHost().openParentScreen(this, parent);
            } else if (parent instanceof Screen screen) {
                ScreenManager.getInstance().setScreen(screen);
            }
        }
    }

    @Override
    public void removed() {
        collaborationLifecycle++;
        historyRebase.close();
        treeDraft.close();
        OPEN_SCREENS.remove(this);
        closeActiveSearchSelector();
        super.removed();
    }

    private void updateInspectorLayout() {
        if (inspectorPanel != null) {
            inspectorPanel.layout();
        }
    }

    private void ensureInspectorPanel() {
        if (inspector == null) {
            inspectorPanel = rightStudioPanel("advancement_inspector")
                .show();
            inspector = inspectorPanel.sidePanel();
            inspectorPanel.padding(panelState.padding());
        }
        if (titleInput == null) {
            buildInspectorWidgets(inspectorPanel.rowWidth());
        }
    }

    private void refreshInspectorTitle() {
        if (inspectorPanel != null) {
            String name = ReSyncResourceType.ADVANCEMENT_TREE.extractName(tree);
            titleStudioInspector(inspectorPanel, name.isBlank() ? text(tree, "id") : name, ResourceIcons.forType(ReSyncResourceType.ADVANCEMENT_TREE.typeId()));
        }
    }

    private void selectNode(String nodeId) {
        if (nodeId == null || nodeId.isBlank() || nodeId.equals(selectedNode)) {
            return;
        }
        selectedNode = nodeId;
        applyInspectorSelection();
    }

    private void applyInspectorSelection() {
        if (inspector == null) {
            return;
        }
        String previousNode = lastInspectorNode;
        if (previousNode != null && !previousNode.isBlank() && !previousNode.equals(selectedNode)) {
            commitNodeId(previousNode);
        }
        inspectorEditNodeId = selectedNode;
        boolean nodeChanged = !selectedNode.equals(previousNode);
        syncingInspector = true;
        try {
            refreshInspectorTitle();
            syncInspectorValues(nodeChanged);
            refreshInspectorLogic(nodeChanged);
        } finally {
            syncingInspector = false;
        }
        lastInspectorNode = selectedNode;
    }

    private String pendingNodeId(String nodeId) {
        if (nodeIdInput == null || nodeId == null || "root".equals(nodeId)
            || nodeId.equals(nodeIdInput.getText()) || nodeById(nodeId) == null) {
            return null;
        }
        String nextId = sanitizeNodeId(nodeIdInput.getText());
        return nextId.isBlank() || nodeId.equals(nextId) || nodes().has(nextId) ? null : nextId;
    }

    private void commitNodeId(String nodeId) {
        String nextId = pendingNodeId(nodeId);
        if (nextId == null || treeDraft.defer(() -> renameNodeId(nodeId, nextId))) {
            return;
        }
        renameNodeId(nodeId, nextId);
    }

    private void buildInspectorWidgets(int rowWidth) {
        if (nodeById("root") != null) {
            backgroundButton = searchableButton(this::backgroundOptions, () -> backgroundMaterial(optionalObject(nodeById("root"), "display")), BLOCK_CATALOG, rowWidth - 8, value -> {
                if (nodeById("root") != null && isRealOption(value)) {
                    updateNodeProperty("root", true, "background", new JsonPrimitive(materialToBackgroundTexture(value)),
                        new JsonPrimitive(normalizeBackgroundValue("")));
                }
            });
            treeEntries = List.of(inspectorEntry("Background", backgroundButton, rowWidth));
        }

        enabledToggle = toggleWidget(true, value -> updateNodeProperty(inspectorEditNodeId, false, "enabled",
            new JsonPrimitive(value), new JsonPrimitive(true)));
        nodeIdInput = panelState.input("Node ID", selectedNode, value -> {
            if (!syncingInspector) {
                treeDraft.markMutation();
            }
        });
        nodeIdEntry = inspectorEntry("Node ID", nodeIdInput, rowWidth);

        titleInput = panelState.input("Title", "", value ->
            updateNodeProperty(inspectorEditNodeId, true, "title", new JsonPrimitive(value), new JsonPrimitive("")));
        descriptionInput = panelState.input("Description", "", value ->
            updateNodeProperty(inspectorEditNodeId, true, "description", new JsonPrimitive(value), new JsonPrimitive("")));
        iconButton = searchableRecipeItemButton(() -> text(optionalObject(nodeById(inspectorEditNodeId), "display"), "icon"),
            rowWidth - 8, value -> updateNodeProperty(inspectorEditNodeId, true, "icon",
                new JsonPrimitive(value), new JsonPrimitive("minecraft:stone")));
        advancementEntries = List.of(
            inspectorEntry("Enabled", enabledToggle, rowWidth),
            inspectorEntry("Title", titleInput, rowWidth),
            inspectorEntry("Description", descriptionInput, rowWidth),
            inspectorEntry("Icon", iconButton, rowWidth)
        );

        frameDropdown = inspectorDropdown(List.of("task", "goal", "challenge"), "task", rowWidth - 8, value ->
            updateNodeProperty(inspectorEditNodeId, true, "frame", new JsonPrimitive(value), new JsonPrimitive("task")));
        showToastToggle = toggleWidget(true, value -> updateNodeProperty(inspectorEditNodeId, true, "showToast",
            new JsonPrimitive(value), new JsonPrimitive(true)));
        announceChatToggle = toggleWidget(false, value -> updateNodeProperty(inspectorEditNodeId, true, "announceToChat",
            new JsonPrimitive(value), new JsonPrimitive(false)));
        hiddenToggle = toggleWidget(false, value -> updateNodeProperty(inspectorEditNodeId, true, "hidden",
            new JsonPrimitive(value), new JsonPrimitive(false)));
        displayOptions = new PanelContent.Category("Display Options", List.of(
            inspectorEntry("Frame", frameDropdown, rowWidth),
            inspectorEntry("Show Toast", showToastToggle, rowWidth),
            inspectorEntry("Announce Chat", announceChatToggle, rowWidth),
            inspectorEntry("Hidden", hiddenToggle, rowWidth)
        ));

        completionBinding = buildCompletionBinding(rowWidth);
        predicateBinding = buildPredicateBinding(rowWidth);
        runBinding = buildRunBinding(rowWidth);
        completionEntry = inspectorEntry("Trigger", completionBinding, rowWidth);
        ReSyncStudioPanelState.identify(completionBinding, "field:completion");
        predicateEntry = inspectorEntry("Predicate", predicateBinding, rowWidth);
        onCompleteEntry = inspectorEntry("On Complete", runBinding, rowWidth);

        rewardInputs = List.of(
            rewardInput("Experience Points", rowWidth, node -> rewardValue(node, "experience"),
                (node, value) -> updateRewardNumber(node, "experience", value)),
            rewardInput("Loot Tables", rowWidth, node -> rewardArray(node, "loot"),
                (node, value) -> updateRewardArray(node, "loot", value)),
            rewardInput("Recipes", rowWidth, node -> rewardArray(node, "recipes"),
                (node, value) -> updateRewardArray(node, "recipes", value))
        );
        rewardEntries = rewardInputs.stream().map(RewardInput::entry).toList();
    }

    private PanelContent.Entry inspectorEntry(String label, Widget widget, int width) {
        return new PanelContent.Entry(panelState.row(label, widget, width, advancementPanelDescription(label)));
    }

    private void syncInspectorValues(boolean nodeChanged) {
        JsonObject node = nodeById(inspectorEditNodeId);
        if (node == null) {
            return;
        }
        JsonObject display = optionalObject(node, "display");
        if (enabledToggle != null) {
            enabledToggle.setValue(bool(node, "enabled", true));
        }
        if (nodeIdInput != null && (nodeChanged || !nodeIdInput.isFocused())) {
            nodeIdInput.setText(inspectorEditNodeId);
        }
        if (titleInput != null && (nodeChanged || !titleInput.isFocused())) {
            titleInput.setText(text(display, "title"));
        }
        if (descriptionInput != null && (nodeChanged || !descriptionInput.isFocused())) {
            descriptionInput.setText(text(display, "description"));
        }
        if (iconButton != null) {
            String value = text(display, "icon");
            if (!Objects.equals(iconButtonValue, value)) {
                iconButton.setMessage(recipeItemButtonLabel(value));
                iconButton.setMinecraftItem(ItemIconPreview.project(serverId, value).toRenderItem());
                iconButtonValue = value;
            }
        }
        if (frameDropdown != null) {
            frameDropdown.setSelectedItem(frameValue(display));
        }
        if (showToastToggle != null) {
            showToastToggle.setValue(bool(display, "showToast", true));
        }
        if (announceChatToggle != null) {
            announceChatToggle.setValue(bool(display, "announceToChat", false));
        }
        if (hiddenToggle != null) {
            hiddenToggle.setValue(bool(display, "hidden", false));
        }
        if ("root".equals(inspectorEditNodeId)) {
            if (backgroundButton != null) {
                String background = backgroundMaterial(display);
                backgroundButton.setMessage(resolveSelectedOption(normalizedOptions(backgroundOptions(), background), background));
            }
        } else {
            for (RewardInput reward : rewardInputs) {
                if (nodeChanged || !reward.input().isFocused()) {
                    reward.input().setText(reward.read().apply(node));
                }
            }
        }
    }

    private String advancementPanelDescription(String label) {
        return switch (label) {
            case "Background" -> "Background of the advancement screen.\nJust a cool cosmetic.";
            case "Enabled" -> "Export state for this node.\nOn: included in generated advancement data.\nOff: kept in the designer only.";
            case "Node ID" -> "Minecraft advancement ID used in grant and revoke commands.\nUse lowercase letters, numbers, dots, dashes, or underscores.";
            case "Title" -> "Advancement display title.\nShown in the advancement screen, tooltip, and completion toast.";
            case "Description" -> "Advancement display description.\nShown below the title in the tooltip.\nDescribe the exact player objective.";
            case "Icon" -> "Item icon for this advancement.";
            case "Frame" -> "Visual frame style.\nTask: normal advancement.\nGoal: milestone frame.\nChallenge: challenge frame with stronger completion styling.";
            case "Show Toast" -> "Completion toast flag.\nOn: show the top-right Minecraft toast.\nOff: complete silently unless another action sends feedback.";
            case "Announce Chat" -> "Chat announcement flag.\nOn: announce completion to players.\nOff: keep completion out of chat.";
            case "Hidden" -> "Hidden advancement flag.\nHidden nodes stay invisible until completed.\nThey can still be granted normally.";
            case "Trigger" -> "Completion driver.\nManual: external grant only.\nFlow: selected flow grants or validates it.\nCommand: command hook grants it.\nEvent: event criterion plus optional predicate.";
            case "On Complete" -> "Extra ReSync action after completion.\nSeparate from vanilla advancement rewards.";
            case "Predicate" -> "Optional event filter function.\nUse declared inputs and a boolean output.";
            case "Experience Points" -> "Experience Granted On Completion.";
            case "Loot Tables" -> "Vanilla loot table rewards.\nComma-separated ids.\nFormat: namespace:path/to/table.";
            case "Recipes" -> "Vanilla recipe unlock rewards.\nComma-separated recipe ids.\nFormat: namespace:path/to/recipe.";
            default -> "";
        };
    }

    private void refreshInspectorLogic() {
        refreshInspectorLogic(false);
    }

    private void refreshInspectorLogic(boolean nodeChanged) {
        if (inspectorPanel == null) {
            return;
        }
        JsonObject node = currentNode();
        boolean root = "root".equals(inspectorEditNodeId);
        boolean hasLogic = !root && node != null;
        boolean predicate = hasLogic && "Event".equals(completionSource(node));
        if (nodeChanged) {
            completionBinding.refreshContext();
            predicateBinding.refreshContext();
            runBinding.refreshContext();
        } else if (hasLogic) {
            completionBinding.refresh();
            if (predicate) {
                predicateBinding.refresh();
            }
            runBinding.refresh();
        }
        InspectorLayout next = new InspectorLayout(root, hasLogic, predicate);
        if (!next.equals(inspectorLayout)) {
            publishInspector(next);
            inspectorLayout = next;
        }
    }

    private void publishInspector(InspectorLayout layout) {
        List<PanelContent.Item> content = new ArrayList<>();
        content.add(new PanelContent.Category("Tree", treeEntries, true, layout.root() && !treeEntries.isEmpty()));
        List<PanelContent.Entry> entries = new ArrayList<>();
        if (layout.child()) {
            entries.add(nodeIdEntry);
        }
        entries.addAll(advancementEntries);
        content.add(new PanelContent.Category("Advancement", entries, true));
        content.add(displayOptions);
        List<PanelContent.Entry> completion = layout.predicate()
            ? List.of(completionEntry, predicateEntry, onCompleteEntry)
            : List.of(completionEntry, onCompleteEntry);
        content.add(new PanelContent.Category("Completion", completion, false, layout.child()));
        content.add(new PanelContent.Category("Rewards", rewardEntries, false, layout.child()));
        inspectorPanel.setContent(content);
    }

    private RewardInput rewardInput(String label, int width, Function<JsonObject, String> read, BiConsumer<JsonObject, String> write) {
        TextInputWidget input = panelState.input(label, "", value -> {
            JsonObject node = currentNode();
            if (!syncingInspector && node != null) {
                snapshot();
                write.accept(node, value);
            }
        });
        return new RewardInput(inspectorEntry(label, input, width), input, read);
    }

    private CompactBindingWidget buildCompletionBinding(int width) {
        return new CompactBindingWidget.Builder(
            this,
            List.of("Manual", "Flow", "Function", "Command", "Event"),
            () -> completionSource(currentNode()),
            mode -> {
                JsonObject current = currentNode();
                if (current != null) {
                    snapshot();
                    updateCompletionSource(current, mode);
                    refreshInspectorLogic();
                }
            },
            () -> {
                JsonObject current = currentNode();
                String mode = current != null ? completionSource(current) : "Manual";
                return switch (mode) {
                    case "Function" -> functionOptions();
                    case "Flow" -> flowOptions();
                    case "Event" -> eventTriggerOptions();
                    default -> List.of("none");
                };
            },
            () -> {
                JsonObject current = currentNode();
                String mode = current != null ? completionSource(current) : "Manual";
                if ("Function".equals(mode)) {
                    return questCompletionPredicateFunction(current);
                }
                if ("Flow".equals(mode)) {
                    return questCompletionValue(current, "flowId");
                }
                if ("Command".equals(mode)) {
                    return "Command";
                }
                if ("Event".equals(mode)) {
                    return firstCriterionTrigger(current);
                }
                return "";
            },
            value -> {
                JsonObject current = currentNode();
                if (current == null) {
                    return;
                }
                String mode = completionSource(current);
                snapshot();
                if ("Function".equals(mode)) {
                    updateQuestCompletionPredicateFunction(current, value);
                    refreshInspectorLogic();
                } else if ("Flow".equals(mode)) {
                    updateQuestCompletionString(current, "flowId", value);
                    refreshInspectorLogic();
                } else if ("Event".equals(mode)) {
                    updateFirstCriterionTrigger(current, value);
                    refreshInspectorLogic();
                }
            },
            this::completionBindingInputs,
            () -> openCompletionBinding()
        )
            .createAction("Create New", () -> {
                JsonObject current = currentNode();
                String mode = current != null ? completionSource(current) : "Manual";
                return "Function".equals(mode) || "Flow".equals(mode);
            }, this::createCompletionBindingTarget)
            .size(width, 18)
            .entranceAnimation(false)
            .build();
    }

    private CompactBindingWidget buildPredicateBinding(int width) {
        return new CompactBindingWidget.Builder(
            this,
            CompactBindingSupport.PREDICATE_MODES,
            () -> predicateMode(currentNode()),
            mode -> {
                JsonObject current = currentNode();
                if (current == null) {
                    return;
                }
                snapshot();
                if ("None".equals(mode)) {
                    updateFirstCriterionString(current, "predicateFlowId", "");
                    updateFirstCriterionPredicateFunction(current, "");
                } else if ("Function".equals(mode)) {
                    updateFirstCriterionString(current, "predicateFlowId", "");
                    JsonObject predicate = new JsonObject();
                    predicate.addProperty("type", "functionRef");
                    predicate.addProperty("functionId", "");
                    firstCriterion(current).add("predicate", predicate);
                }
                refreshInspectorLogic();
            },
            () -> "Function".equals(predicateMode(currentNode())) ? functionOptions() : List.of("none"),
            () -> {
                JsonObject current = currentNode();
                if (current == null) {
                    return "";
                }
                return "Function".equals(predicateMode(current)) ? firstCriterionPredicateFunction(current) : "";
            },
            value -> {
                JsonObject current = currentNode();
                if (current == null) {
                    return;
                }
                snapshot();
                if ("Function".equals(predicateMode(current))) {
                    updateFirstCriterionPredicateFunction(current, value);
                    refreshInspectorLogic();
                }
            },
            () -> functionBindingInputs(currentCriterionPredicateCall(), CompactBindingSupport.playerPredicateShape()),
            () -> openPredicateBinding()
        )
            .createAction("Create New", () -> "Function".equals(predicateMode(currentNode())), this::createPredicateBindingTarget)
            .size(width, 18)
            .entranceAnimation(false)
            .build();
    }

    private CompactBindingWidget buildRunBinding(int width) {
        return new CompactBindingWidget.Builder(
            this,
            List.of("None", "Run Flow", "Run Function", "Run Command"),
            () -> onCompleteType(currentNode()),
            mode -> {
                JsonObject current = currentNode();
                if (current != null) {
                    snapshot();
                    updateOnCompleteType(current, mode);
                    refreshInspectorLogic();
                }
            },
            () -> {
                String mode = onCompleteType(currentNode());
                return "Run Function".equals(mode) ? functionOptions() : "Run Flow".equals(mode) ? flowOptions() : List.of("none");
            },
            () -> {
                JsonObject current = currentNode();
                String mode = current != null ? onCompleteType(current) : "None";
                return switch (mode) {
                    case "Run Function" -> completionFunction(current);
                    case "Run Flow" -> completionValue(current, "flowId");
                    case "Run Command" -> "Command";
                    default -> "";
                };
            },
            value -> {
                JsonObject current = currentNode();
                if (current == null) {
                    return;
                }
                String mode = onCompleteType(current);
                snapshot();
                if ("Run Function".equals(mode)) {
                    updateCompletionFunction(current, value);
                    refreshInspectorLogic();
                } else if ("Run Flow".equals(mode)) {
                    updateCompletionString(current, "flowId", value);
                    refreshInspectorLogic();
                }
            },
            this::runBindingInputs, this::openRunBinding
        )
            .createAction("Create New", () -> "Run Function".equals(onCompleteType(currentNode())) || "Run Flow".equals(onCompleteType(currentNode())), this::createRunBindingTarget)
            .size(width, 18)
            .entranceAnimation(false)
            .build();
    }

    private String predicateMode(JsonObject node) {
        if (node == null) {
            return "None";
        }
        JsonObject criterion = readFirstCriterion(node);
        if (optionalObject(criterion, "predicate") != null) {
            return "Function";
        }
        return "None";
    }

    private List<CompactBindingWidget.BindingInput> completionBindingInputs() {
        JsonObject node = currentNode();
        if (node == null) {
            return List.of();
        }
        if ("Command".equals(completionSource(node))) {
            return List.of(new CompactBindingWidget.BindingInput(
                "command",
                "Command",
                questCompletionValue(node, "command"),
                FlowDataType.STRING.getColor(),
                null,
                value -> {
                    JsonObject current = currentNode();
                    if (current != null) {
                        updateQuestCompletionString(current, "command", value);
                    }
                },
                CompactBindingWidget.InputKind.COMMAND
            ));
        }
        if ("Event".equals(completionSource(node))) {
            return eventBindingInputs(node);
        }
        return functionBindingInputs(optionalObject(optionalObject(node, "questCompletion"), "predicate"), CompactBindingSupport.playerPredicateShape());
    }

    private List<CompactBindingWidget.BindingInput> eventBindingInputs(JsonObject node) {
        String trigger = firstCriterionTrigger(node);
        String key = conditionKey(trigger);
        if (key.isBlank()) {
            clearFirstCondition(node);
            return List.of();
        }
        return List.of(new CompactBindingWidget.BindingInput(
            "target",
            eventTargetLabel(key),
            firstConditionValue(node),
            eventTargetColor(key),
            () -> eventTargetOptions(currentTrigger()),
            value -> {
                JsonObject current = currentNode();
                if (current != null) {
                    updateFirstCondition(current, value);
                }
            },
            CompactBindingWidget.InputKind.TEXT
        ));
    }

    private String eventTargetLabel(String key) {
        return switch (key) {
            case "item" -> "Item";
            case "block" -> "Block";
            case "entity" -> "Entity";
            case "recipe" -> "Recipe";
            case "biome" -> "Biome";
            case "dimension" -> "World";
            case "changedEffect" -> "Effect";
            case "permission" -> "Permission";
            default -> "Target";
        };
    }

    private int eventTargetColor(String key) {
        return switch (key) {
            case "item" -> FlowDataType.ITEM.getColor();
            case "block", "dimension" -> FlowDataType.MATERIAL.getColor();
            case "entity" -> FlowDataType.ENTITY_TYPE.getColor();
            case "permission", "recipe", "biome", "changedEffect" -> FlowDataType.STRING.getColor();
            default -> FlowDataType.ANY.getColor();
        };
    }

    private List<String> eventTargetOptions(String trigger) {
        if ("item".equals(conditionKey(trigger))) {
            return recipeItemOptions();
        }
        return conditionOptions(trigger);
    }

    private List<CompactBindingWidget.BindingInput> runBindingInputs() {
        JsonObject node = currentNode();
        if (node == null) {
            return List.of();
        }
        if ("Run Command".equals(onCompleteType(node))) {
            return List.of(new CompactBindingWidget.BindingInput(
                "command",
                "Command",
                completionArray(node, "commands"),
                FlowDataType.STRING.getColor(),
                null,
                value -> {
                    JsonObject current = currentNode();
                    if (current != null) {
                        updateCompletionArray(current, "commands", value);
                    }
                },
                CompactBindingWidget.InputKind.COMMAND
            ));
        }
        return functionBindingInputs(optionalObject(optionalObject(node, "onComplete"), "action"), CompactBindingSupport.playerActionShape());
    }

    private List<CompactBindingWidget.BindingInput> functionBindingInputs(JsonObject call, CompactBindingSupport.FunctionShape shape) {
        FlowGraph function = selectedFunction(text(call, "functionId"), shape);
        if (function == null || function.getFunctionInputs() == null || function.getFunctionInputs().isEmpty()) {
            return List.of();
        }
        List<CompactBindingWidget.BindingInput> inputs = new ArrayList<>();
        for (FlowGraph.FunctionParameter input : function.getFunctionInputs()) {
            if (input == null || input.getName() == null || input.getName().isBlank()) {
                continue;
            }
            String name = input.getName();
            inputs.add(new CompactBindingWidget.BindingInput(
                name,
                functionInputLabel(name),
                functionInputValue(call, input),
                input.getType() != null ? input.getType().getColor() : FlowDataType.ANY.getColor(),
                () -> functionInputOptions(input),
                value -> {
                    updateFunctionInput(call, input, value);
                },
                input.getType() != null && FlowDataType.BOOLEAN.isAssignableFrom(input.getType()) ? CompactBindingWidget.InputKind.BOOLEAN : CompactBindingWidget.InputKind.TEXT,
                () -> CompactBindingSupport.functionInputChoices(serverId, input, functionInputOptions(input))
            ));
        }
        return inputs;
    }

    private void openCompletionBinding() {
        JsonObject node = currentNode();
        if (node == null) {
            return;
        }
        String mode = completionSource(node);
        if ("Function".equals(mode)) {
            snapshot();
            String functionId = ensureOwnedFunction(questCompletionPredicateFunction(node), "completion");
            if (functionId.isBlank()) {
                return;
            }
            updateQuestCompletionPredicateFunction(node, functionId);
            openGraphResource(functionId, ReSyncResourceType.FUNCTION);
        } else if ("Flow".equals(mode)) {
            openGraphResource(questCompletionValue(node, "flowId"), ReSyncResourceType.FLOW);
        }
    }

    private void openPredicateBinding() {
        JsonObject node = currentNode();
        if (node == null) {
            return;
        }
        String mode = predicateMode(node);
        if ("Function".equals(mode)) {
            snapshot();
            String functionId = ensureOwnedFunction(firstCriterionPredicateFunction(node), "predicate");
            if (functionId.isBlank()) {
                return;
            }
            updateFirstCriterionPredicateFunction(node, functionId);
            openGraphResource(functionId, ReSyncResourceType.FUNCTION);
        }
    }

    private void openRunBinding() {
        JsonObject node = currentNode();
        if (node == null) {
            return;
        }
        String mode = onCompleteType(node);
        if ("Run Function".equals(mode)) {
            snapshot();
            String functionId = ensureOwnedFunction(completionFunction(node), "complete");
            if (functionId.isBlank()) {
                return;
            }
            updateCompletionFunction(node, functionId);
            openGraphResource(functionId, ReSyncResourceType.FUNCTION);
        } else if ("Run Flow".equals(mode)) {
            openGraphResource(completionValue(node, "flowId"), ReSyncResourceType.FLOW);
        }
    }

    private void createCompletionBindingTarget() {
        JsonObject node = currentNode();
        if (node == null) {
            return;
        }
        String mode = completionSource(node);
        if ("Function".equals(mode)) {
            showCreateBindingFlow(true, id -> {
                JsonObject current = currentNode();
                if (current != null) {
                    snapshot();
                    normalizeBindingFunction(id, CompactBindingSupport.playerPredicateShape());
                    updateQuestCompletionPredicateFunction(current, id);
                    refreshInspectorLogic();
                    openGraphResource(id, ReSyncResourceType.FUNCTION);
                }
            });
        } else if ("Flow".equals(mode)) {
            showCreateBindingFlow(false, id -> {
                JsonObject current = currentNode();
                if (current != null) {
                    snapshot();
                    updateQuestCompletionString(current, "flowId", id);
                    refreshInspectorLogic();
                    openGraphResource(id, ReSyncResourceType.FLOW);
                }
            });
        }
    }

    private void createPredicateBindingTarget() {
        JsonObject node = currentNode();
        if (node == null) {
            return;
        }
        String mode = predicateMode(node);
        if ("Function".equals(mode)) {
            showCreateBindingFlow(true, id -> {
                JsonObject current = currentNode();
                if (current != null) {
                    snapshot();
                    normalizeBindingFunction(id, CompactBindingSupport.playerPredicateShape());
                    updateFirstCriterionPredicateFunction(current, id);
                    refreshInspectorLogic();
                    openGraphResource(id, ReSyncResourceType.FUNCTION);
                }
            });
        }
    }

    private void createRunBindingTarget() {
        JsonObject node = currentNode();
        if (node == null) {
            return;
        }
        String mode = onCompleteType(node);
        if ("Run Function".equals(mode)) {
            showCreateBindingFlow(true, id -> {
                JsonObject current = currentNode();
                if (current != null) {
                    snapshot();
                    normalizeBindingFunction(id, CompactBindingSupport.playerActionShape());
                    updateCompletionFunction(current, id);
                    refreshInspectorLogic();
                    openGraphResource(id, ReSyncResourceType.FUNCTION);
                }
            });
        } else if ("Run Flow".equals(mode)) {
            showCreateBindingFlow(false, id -> {
                JsonObject current = currentNode();
                if (current != null) {
                    snapshot();
                    updateCompletionString(current, "flowId", id);
                    refreshInspectorLogic();
                    openGraphResource(id, ReSyncResourceType.FLOW);
                }
            });
        }
    }

    private void showCreateBindingFlow(boolean function, Consumer<String> onCreated) {
        ReSyncResourceCreator.showCreatePopup(this, serverId, function ? ReSyncResourceDragPayload.FUNCTION : ReSyncResourceDragPayload.FLOW, "", null, result -> {
            if (onCreated != null) {
                onCreated.accept(result.id());
            }
        });
    }

    private String ensureOwnedFunction(String currentId, String purpose) {
        if (currentId != null && !currentId.isBlank() && !"none".equalsIgnoreCase(currentId) && !"No Function".equals(currentId)) {
            return currentId;
        }
        return "";
    }

    private void normalizeBindingFunction(String functionId, CompactBindingSupport.FunctionShape shape) {
        CompactBindingSupport.initializeFunction(serverId, functionId, shape);
    }

    private String ownedFunctionId(String purpose) {
        String treeId = text(tree, "id");
        String raw = ReSyncNaming.camelCase("advancement " + treeId + " " + selectedNode + " " + purpose);
        return raw.isBlank() ? "advancementFunction" : raw;
    }

    private void openGraphResource(String flowId, ReSyncResourceType type) {
        if (flowId == null || flowId.isBlank() || "none".equalsIgnoreCase(flowId) || "No Flow".equals(flowId) || "No Function".equals(flowId)) {
            return;
        }
        FlowManager manager = FlowManager.getInstance();
        if (manager != null && serverId != null) {
            manager.openGraphEditor(serverId, null, type, flowId);
        }
    }

    private List<String> functionInputOptions(FlowGraph.FunctionParameter input) {
        List<String> options = new ArrayList<>(CompactBindingSupport.functionInputOptions(input, "advancement"));
        String optionsSource = input.getOptionsSource();
        if (optionsSource != null && !optionsSource.isBlank()) {
            for (String option : catalogOptions(optionsSource, List.of())) {
                if (option != null && !option.isBlank() && !options.contains(option)) {
                    options.add(option);
                }
            }
        }
        return options;
    }

    private String functionInputValue(JsonObject call, FlowGraph.FunctionParameter input) {
        if (call == null || input == null || input.getName() == null || input.getName().isBlank()) {
            return "";
        }
        JsonObject inputs = optionalObject(call, "inputs");
        if (inputs != null && inputs.has(input.getName()) && !inputs.get(input.getName()).isJsonNull()) {
            return inputs.get(input.getName()).getAsString();
        }
        if (input.getDefaultValue() != null && !input.getDefaultValue().isBlank()) {
            return input.getDefaultValue();
        }
        return functionInputContextDefault(input);
    }

    private String functionInputContextDefault(FlowGraph.FunctionParameter input) {
        return CompactBindingSupport.functionInputContextDefault(input, "advancement");
    }

    private void updateFunctionInput(JsonObject call, FlowGraph.FunctionParameter input, String value) {
        if (call == null || input == null || input.getName() == null || input.getName().isBlank()) {
            return;
        }
        JsonObject inputs = object(call, "inputs");
        if (value == null || value.isBlank() || "none".equalsIgnoreCase(value) || "No Options".equals(value) || "Loading".equals(value)) {
            inputs.remove(input.getName());
            removeIfEmpty(call, "inputs");
            return;
        }
        String trimmed = value.trim();
        if ("true".equalsIgnoreCase(trimmed) || "false".equalsIgnoreCase(trimmed)) {
            inputs.addProperty(input.getName(), Boolean.parseBoolean(trimmed));
            return;
        }
        try {
            inputs.addProperty(input.getName(), Integer.parseInt(trimmed));
        } catch (NumberFormatException ignored) {
            inputs.addProperty(input.getName(), trimmed);
        }
    }

    private String functionInputLabel(String name) {
        String cleaned = name == null ? "" : name.replace('_', ' ').trim();
        return cleaned.isBlank() ? "Input" : Character.toUpperCase(cleaned.charAt(0)) + cleaned.substring(1);
    }

    private JsonObject nodeById(String nodeId) {
        return nodeId != null && nodes().has(nodeId) ? nodes().getAsJsonObject(nodeId) : null;
    }

    private String renameNodeId(String currentId, String requestedId) {
        String nextId = sanitizeNodeId(requestedId);
        if (nextId.isBlank() || "root".equals(currentId) || currentId.equals(nextId)
            || !nodes().has(currentId) || nodes().has(nextId)) {
            return currentId;
        }
        snapshot();
        JsonObject source = nodes();
        JsonObject reordered = new JsonObject();
        JsonElement renamedNode = source.get(currentId);
        for (Map.Entry<String, JsonElement> entry : source.entrySet()) {
            if (entry.getKey().equals(currentId)) {
                reordered.add(nextId, renamedNode);
            } else {
                reordered.add(entry.getKey(), entry.getValue());
            }
        }
        source.keySet().clear();
        for (Map.Entry<String, JsonElement> entry : reordered.entrySet()) {
            source.add(entry.getKey(), entry.getValue());
        }
        rewriteNodeReferences(currentId, nextId);
        if (selectedNode.equals(currentId)) {
            selectedNode = nextId;
        }
        if (inspectorEditNodeId.equals(currentId)) {
            inspectorEditNodeId = nextId;
        }
        if (lastInspectorNode.equals(currentId)) {
            lastInspectorNode = nextId;
        }
        if (nodeIdInput != null && inspectorEditNodeId.equals(nextId) && !nextId.equals(nodeIdInput.getText())) {
            nodeIdInput.setText(nextId);
        }
        refreshJson();
        return nextId;
    }

    private void rewriteNodeReferences(String oldId, String newId) {
        String treeId = text(tree, "id");
        String oldFull = treeId.isBlank() ? oldId : treeId + "/" + oldId;
        String newFull = treeId.isBlank() ? newId : treeId + "/" + newId;
        for (Map.Entry<String, JsonElement> entry : nodes().entrySet()) {
            if (!entry.getValue().isJsonObject()) {
                continue;
            }
            JsonObject node = entry.getValue().getAsJsonObject();
            String parent = text(node, "parent");
            if (oldId.equals(parent)) {
                node.addProperty("parent", newId);
            } else if (oldFull.equals(parent)) {
                node.addProperty("parent", newFull);
            }
        }
    }

    private String uniqueNodeId(String value, String currentId) {
        String base = sanitizeNodeId(value);
        if (base.isBlank()) {
            base = "new_advancement";
        }
        String candidate = base;
        int suffix = 2;
        while (nodes().has(candidate) && !candidate.equals(currentId)) {
            candidate = base + "_" + suffix;
            suffix++;
        }
        return candidate;
    }

    private String sanitizeNodeId(String value) {
        String raw = value == null ? "" : value.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
        StringBuilder result = new StringBuilder();
        boolean previousUnderscore = false;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean allowed = c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '-' || c == '_';
            if (allowed) {
                result.append(c);
                previousUnderscore = c == '_';
            } else if (!previousUnderscore) {
                result.append('_');
                previousUnderscore = true;
            }
        }
        while (!result.isEmpty() && result.charAt(0) == '_') {
            result.deleteCharAt(0);
        }
        while (!result.isEmpty() && result.charAt(result.length() - 1) == '_') {
            result.deleteCharAt(result.length() - 1);
        }
        return result.toString();
    }

    private JsonObject currentNode() {
        return nodeById(selectedNode);
    }

    private IconButton searchableRecipeItemButton(Supplier<String> selectedSupplier, int width, Consumer<String> onChange) {
        String selected = selectedSupplier.get();
        iconButtonValue = selected;
        IconButton button = new IconButton.Builder()
            .label(recipeItemButtonLabel(selected))
            .minecraftItem(ItemIconPreview.project(serverId, selected).toRenderItem())
            .richText(true)
            .size(width, ReSyncStudioPanelState.FIELD_HEIGHT)
            .entranceAnimation(false)
            .build();
        ReSyncStudioPanelState.disableEntrance(button);
        button.setOnClick(() -> {
            String current = selectedSupplier.get();
            button.setMessage(recipeItemButtonLabel(current));
            openRecipeItemSearchSelector(selectedSupplier, value -> {
                if (isRealOption(value)) {
                    button.setMessage(recipeItemButtonLabel(value));
                    button.setMinecraftItem(ItemIconPreview.project(serverId, value).toRenderItem());
                    iconButtonValue = value;
                    onChange.accept(value);
                }
            }, button.getX(), button.getY() + button.getHeight());
        });
        return button;
    }

    private String recipeItemButtonLabel(String value) {
        if (value == null || value.isBlank()) {
            return "none";
        }
        return ItemOptionCatalog.label(serverId, value);
    }

    private List<String> recipeItemOptions() {
        return ItemOptionCatalog.mergedValues(serverId);
    }

    private AnimatedButton searchableButton(Supplier<List<String>> choicesSupplier, Supplier<String> selectedSupplier, String catalogSource, int width, Consumer<String> onChange) {
        AnimatedButton button = new AnimatedButton.Builder()
            .label("")
            .size(width, ReSyncStudioPanelState.FIELD_HEIGHT)
            .entranceAnimation(false)
            .build();
        ReSyncStudioPanelState.disableEntrance(button);
        button.setAction(() -> {
            String selected = selectedSupplier.get();
            List<String> options = normalizedOptions(choicesSupplier.get(), selected);
            button.setMessage(searchButtonLabel(options, selected, catalogSource));
            if ((catalogSource == null || catalogSource.isBlank()) && options.size() == 1 && "Loading".equals(options.getFirst())) {
                return;
            }
            Consumer<String> selection = value -> {
                if (isRealOption(value)) {
                    button.setMessage(catalogLabel(catalogSource, value));
                    onChange.accept(value);
                }
            };
            if (catalogSource != null && !catalogSource.isBlank()) {
                openCatalogSearchSelector(choicesSupplier, catalogSource, selectedSupplier, selection, button.getX(), button.getY() + button.getHeight());
            } else {
                openSearchSelector(choicesSupplier, selectedSupplier, selection, button.getX(), button.getY() + button.getHeight());
            }
        });
        refreshSearchButtonLabel(button, choicesSupplier, selectedSupplier, catalogSource);
        return button;
    }

    private void refreshSearchButtonLabel(AnimatedButton button, Supplier<List<String>> choicesSupplier, Supplier<String> selectedSupplier, String catalogSource) {
        if (button == null || choicesSupplier == null || selectedSupplier == null) {
            return;
        }
        String selected = selectedSupplier.get();
        List<String> options = normalizedOptions(choicesSupplier.get(), selected);
        button.setMessage(searchButtonLabel(options, selected, catalogSource));
    }

    private String searchButtonLabel(List<String> options, String selected, String catalogSource) {
        String resolved = resolveSelectedOption(options, selected);
        if (catalogSource != null && !catalogSource.isBlank() && !isRealOption(resolved)) {
            return isRealOption(selected) ? catalogLabel(catalogSource, selected) : "Select";
        }
        return catalogLabel(catalogSource, resolved);
    }

    private String catalogLabel(String source, String value) {
        if (source == null || source.isBlank() || value == null || value.isBlank()) {
            return value != null ? value : "";
        }
        return OptionCatalogCache.getInstance().getItems(serverId, source).stream()
            .filter(item -> item != null && value.equals(item.getValue()))
            .map(OptionCatalogItem::getLabel)
            .filter(label -> label != null && !label.isBlank())
            .findFirst()
            .orElse(value);
    }

    private DropDownWidget<String> inspectorDropdown(List<String> options, String selected, int width, Consumer<String> onChange) {
        return new DropDownWidget.Builder<>(options)
            .selectedItem(selected)
            .size(width, ReSyncStudioPanelState.FIELD_HEIGHT)
            .maxVisibleItems(8)
            .entranceAnimation(false)
            .onSelectionChanged(value -> {
                if (!syncingInspector) {
                    onChange.accept(value);
                }
            })
            .build();
    }

    private ToggleWidget toggleWidget(boolean value, Consumer<Boolean> onChange) {
        ToggleWidget toggle = new ToggleWidget.Builder()
            .toggled(value)
            .size(42, ReSyncStudioPanelState.FIELD_HEIGHT)
            .onChange(next -> {
                if (syncingInspector) {
                    return;
                }
                onChange.accept(next);
            })
            .entranceAnimation(false)
            .build();
        ReSyncStudioPanelState.disableEntrance(toggle);
        return toggle;
    }

    private List<String> normalizedOptions(List<String> choices, String selected) {
        List<String> options = new ArrayList<>();
        if (choices != null) {
            for (String choice : choices) {
                if (choice != null && !choice.isBlank() && !options.contains(choice)) {
                    options.add(choice);
                }
            }
        }
        if (options.isEmpty()) {
            options.add("No Options");
        }
        if (selected != null && !selected.isBlank() && !"Loading".equals(selected) && !options.contains(selected)) {
            options.addFirst(selected);
        }
        return options;
    }

    private String resolveSelectedOption(List<String> options, String selected) {
        if (selected != null && options.contains(selected)) {
            return selected;
        }
        return options.isEmpty() ? "" : options.getFirst();
    }

    private void openRecipeItemSearchSelector(Supplier<String> selectedSupplier, Consumer<String> onSelected, int x, int y) {
        if (selectedSupplier == null || onSelected == null || serverId == null) {
            return;
        }
        String selected = selectedSupplier.get();
        closeActiveSearchSelector();
        activeSelectorUsesRecipeCatalog = true;
        activeSelectorOptions = null;
        activeSelectorSelected = selectedSupplier;
        activeSelectorOnSelected = onSelected;
        ItemSelectorWidget[] selectorRef = new ItemSelectorWidget[1];
        ItemSelectorWidget.Builder builder = new ItemSelectorWidget.Builder(this)
            .size(220, 240)
            .dismissOnSelect(true)
            .emptyMessage("No Items")
            .asyncItems(() -> ItemOptionCatalog.refresh(serverId),
                ItemOptionCatalog.selectorSource(serverId, selectedSupplier, onSelected, false))
            .onClose(() -> closeActiveSearchSelector(selectorRef[0]));
        ItemSelectorWidget selector = builder.build();
        selectorRef[0] = selector;
        selector.setSelectedItem(ItemOptionCatalog.label(serverId, selected));
        activeSearchSelector = selector;
        int selectorX = Math.clamp(x, 8, Math.max(8, width - selector.getWidth() - 8));
        int selectorY = Math.clamp(y, 32, Math.max(32, height - selector.getHeight() - 20));
        activeSearchSelector.show(selectorX, selectorY);
    }

    private void openSearchSelector(Supplier<List<String>> optionsSupplier, Supplier<String> selectedSupplier, Consumer<String> onSelected, int x, int y) {
        if (optionsSupplier == null || selectedSupplier == null || onSelected == null) {
            return;
        }
        List<String> options = normalizedOptions(optionsSupplier.get(), selectedSupplier.get());
        if (options.isEmpty()) {
            return;
        }
        closeActiveSearchSelector();
        activeSelectorUsesRecipeCatalog = false;
        activeSelectorCatalogSource = null;
        activeSelectorOptions = optionsSupplier;
        activeSelectorSelected = selectedSupplier;
        activeSelectorOnSelected = onSelected;
        ItemSelectorWidget[] selectorRef = new ItemSelectorWidget[1];
        ItemSelectorWidget selector = new ItemSelectorWidget.Builder(this)
            .size(220, 240)
            .dismissOnSelect(true)
            .onClose(() -> closeActiveSearchSelector(selectorRef[0]))
            .build();
        selectorRef[0] = selector;
        for (String option : options.stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList()) {
            if (!isRealOption(option)) {
                continue;
            }
            selector.addItem(option, () -> onSelected.accept(option));
        }
        selector.setSelectedItem(selectedSupplier.get());
        activeSearchSelector = selector;
        int selectorX = Math.clamp(x, 8, Math.max(8, width - selector.getWidth() - 8));
        int selectorY = Math.clamp(y, 32, Math.max(32, height - selector.getHeight() - 20));
        activeSearchSelector.show(selectorX, selectorY);
    }

    private void openCatalogSearchSelector(Supplier<List<String>> optionsSupplier, String catalogSource, Supplier<String> selectedSupplier,
                                           Consumer<String> onSelected, int x, int y) {
        if (optionsSupplier == null || catalogSource == null || catalogSource.isBlank() || selectedSupplier == null || onSelected == null) {
            return;
        }
        closeActiveSearchSelector();
        activeSelectorUsesRecipeCatalog = false;
        activeSelectorCatalogSource = catalogSource;
        activeSelectorOptions = optionsSupplier;
        activeSelectorSelected = selectedSupplier;
        activeSelectorOnSelected = onSelected;
        ItemSelectorWidget[] selectorRef = new ItemSelectorWidget[1];
        ItemSelectorWidget.Builder builder = new ItemSelectorWidget.Builder(this)
            .size(220, 240)
            .dismissOnSelect(true)
            .emptyMessage("No Options")
            .asyncItems(() -> requestCatalog(catalogSource, true),
                () -> catalogSelectorSnapshot(optionsSupplier, catalogSource, selectedSupplier, onSelected))
            .onClose(() -> closeActiveSearchSelector(selectorRef[0]));
        String selected = selectedSupplier.get();
        ItemSelectorWidget selector = builder.build();
        selectorRef[0] = selector;
        selector.setSelectedItem(catalogLabel(catalogSource, selected));
        activeSearchSelector = selector;
        int selectorX = Math.clamp(x, 8, Math.max(8, width - selector.getWidth() - 8));
        int selectorY = Math.clamp(y, 32, Math.max(32, height - selector.getHeight() - 20));
        activeSearchSelector.show(selectorX, selectorY);
    }

    private ItemSelectorWidget.AsyncItemSnapshot catalogSelectorSnapshot(Supplier<List<String>> optionsSupplier, String catalogSource,
        Supplier<String> selectedSupplier, Consumer<String> onSelected) {
        return OptionCatalogSelector.snapshot(serverId, catalogSource, Map.of(),
            () -> normalizedOptions(optionsSupplier.get(), selectedSupplier.get()), selectedSupplier, onSelected, "No Options");
    }

    private void closeActiveSearchSelector() {
        closeActiveSearchSelector(activeSearchSelector);
    }

    private void closeActiveSearchSelector(ItemSelectorWidget selector) {
        if (selector != null) {
            selector.onClose = null;
            selector.hide();
            remove(selector);
        }
        if (selector == activeSearchSelector) {
            activeSearchSelector = null;
            activeSelectorOptions = null;
            activeSelectorSelected = null;
            activeSelectorOnSelected = null;
            activeSelectorCatalogSource = null;
            activeSelectorUsesRecipeCatalog = false;
        }
        setFocusedWidget(null);
    }

    private void addNode() {
        String parentId = selectedNode != null && nodes().has(selectedNode) ? selectedNode : "root";
        if (treeDraft.defer(() -> addNode(parentId))) {
            return;
        }
        addNode(parentId);
    }

    private void addNode(String parentId) {
        snapshot();
        String id = nextNodeId();
        JsonObject node = new JsonObject();
        node.addProperty("enabled", true);
        node.addProperty("parent", parentId);
        JsonObject display = new JsonObject();
        display.addProperty("title", id);
        display.addProperty("description", "Server Progress");
        display.addProperty("icon", "minecraft:stone");
        display.addProperty("frame", "task");
        display.addProperty("showToast", true);
        display.addProperty("announceToChat", false);
        display.addProperty("hidden", false);
        node.add("display", display);
        JsonObject criterion = new JsonObject();
        criterion.addProperty("trigger", "impossible");
        JsonObject criteria = new JsonObject();
        criteria.add("requirement", criterion);
        node.add("criteria", criteria);
        ensureRequirements(node, "requirement");
        nodes().add(id, node);
        lastInspectorNode = "";
        refreshJson();
        selectNode(id);
    }

    private void deleteSelected() {
        String removedId = selectedNode;
        if (removedId == null || "root".equals(removedId)) {
            return;
        }
        if (treeDraft.defer(() -> deleteNode(removedId))) {
            return;
        }
        deleteNode(removedId);
    }

    private void deleteNode(String removedId) {
        if (!nodes().has(removedId) || "root".equals(removedId)) {
            return;
        }
        snapshot();
        nodes().remove(removedId);
        for (Map.Entry<String, JsonElement> entry : nodes().entrySet()) {
            JsonObject node = entry.getValue().getAsJsonObject();
            if (removedId.equals(text(node, "parent"))) {
                node.addProperty("parent", "root");
            }
        }
        lastInspectorNode = "";
        refreshJson();
        selectNode("root");
    }

    private void save() {
        if (treeDraft.defer(this::save)) {
            return;
        }
        commitNodeId(inspectorEditNodeId);
        ensureTreeIdentity();
        FlowManager manager = FlowManager.getInstance();
        String id = text(tree, "id");
        String name = text(tree, "displayName");
        DesignerSaveNotifications.SaveTicket ticket = DesignerSaveNotifications.startExact(serverId,
            ReSyncResourceType.ADVANCEMENT_TREE, id, name.isBlank() ? id : name);
        observeSave(ticket);
        if (manager != null && serverId != null) {
            if (!treeDraft.capture(ReSyncResourceType.ADVANCEMENT_TREE.typeId(), id, ticket,
                snapshot -> manager.saveJsonResource(serverId, ReSyncResourceType.ADVANCEMENT_TREE,
                    snapshot.serialize(payload -> sanitizeTree(JsonParser.parseString(payload).getAsJsonObject())), ticket))) {
                DesignerSaveNotifications.failExact(ticket, "Save Snapshot Rejected");
            }
        } else {
            DesignerSaveNotifications.failExact(ticket, "ReSync Offline");
        }
    }

    @Override
    public boolean requestStudioSave() {
        save();
        return true;
    }

    private void rebindTree(JsonObject previous, JsonObject replacement) {
        JsonObject currentTree = tree;
        String currentInspectorNode = inspectorEditNodeId;
        String currentNodeIdText = pendingNodeIdText();
        String currentLastInspectorNode = lastInspectorNode;
        try {
            tree = replacement;
            lastInspectorNode = "";
            applyInspectorSelection();
            restorePendingNodeIdText(currentInspectorNode, currentNodeIdText);
        } catch (RuntimeException | Error exception) {
            tree = currentTree;
            lastInspectorNode = currentLastInspectorNode;
            throw exception;
        }
    }

    private void failSnapshot(VersionedEditorDraft.Failure failure) {
        if (failure.stage() == VersionedEditorDraft.Stage.REBASE) {
            new Notification("Save Refresh Failed", "Save Paused", Notification.Type.ERROR);
            return;
        }
        if (failure.request() instanceof DesignerSaveNotifications.SaveTicket ticket) {
            DesignerSaveNotifications.failExact(ticket, "Save Snapshot Failed");
        }
    }

    private void observeSave(DesignerSaveNotifications.SaveTicket ticket) {
        if (ticket == null) {
            return;
        }
        ticket.whenFinished((saved, current) -> ScreenManager.getInstance().execute(() -> {
            if (!saved || !current) {
                treeDraft.discard(ticket);
                return;
            }
            FlowManager manager = FlowManager.getInstance();
            FlowManager.ResourceReadLease lease = manager != null
                ? manager.snapshotResource(serverId, ReSyncResourceType.ADVANCEMENT_TREE.typeId(), ticket.id()) : null;
            if (lease == null || !treeDraft.acknowledge(ticket, lease::materialize,
                accepted -> history.acceptSaved(accepted, ticket.sequence()))) {
                treeDraft.discard(ticket);
            }
        }));
    }

    private JsonObject sanitizeTree(JsonObject detached) {
        ensureTreeIdentity(detached);
        for (Map.Entry<String, JsonElement> entry : nodes(detached).entrySet()) {
            if (!entry.getValue().isJsonObject()) {
                continue;
            }
            JsonObject node = entry.getValue().getAsJsonObject();
            JsonObject display = object(node, "display");
            if (text(display, "icon").isBlank()) {
                display.addProperty("icon", "minecraft:stone");
            }
            if (text(display, "frame").isBlank()) {
                display.addProperty("frame", "task");
            }
            if (display.has("background")) {
                display.addProperty("background", normalizeBackgroundValue(text(display, "background")));
            }
            JsonObject criteria = object(node, "criteria");
            if ("root".equals(entry.getKey()) && criteria.entrySet().size() == 1 && criteria.has("requirement") && autoImpossibleCriterion(criteria.get("requirement"))) {
                criteria.remove("requirement");
                node.add("requirements", new JsonArray());
            }
            if (criteria.size() == 0) {
                if ("root".equals(entry.getKey())) {
                    node.add("requirements", new JsonArray());
                } else {
                    JsonObject criterion = new JsonObject();
                    criterion.addProperty("trigger", "impossible");
                    criteria.add("requirement", criterion);
                }
            }
            if (criteria.size() > 0) {
                String criterion = criteria.keySet().stream().findFirst().orElse("requirement");
                ensureRequirements(node, criterion);
            }
            removeEmptyArrays(node, "rewards", "loot", "recipes");
            removeEmptyArrays(node, "onComplete", "commands");
            removeIfEmpty(node, "rewards");
            removeIfEmpty(node, "onComplete");
            removeIfEmpty(node, "questCompletion");
        }
        reorderTreeNodesParentFirst(detached);
        return detached;
    }

    private void reorderTreeNodesParentFirst(JsonObject detached) {
        JsonObject source = nodes(detached);
        List<String> ordered = new ArrayList<>();
        for (String nodeId : new ArrayList<>(source.keySet())) {
            appendNodeWithParents(source, nodeId, text(detached, "id"), ordered, new HashSet<>());
        }
        JsonObject reordered = new JsonObject();
        for (String nodeId : ordered) {
            if (source.has(nodeId)) {
                reordered.add(nodeId, source.get(nodeId));
            }
        }
        source.keySet().clear();
        for (Map.Entry<String, JsonElement> entry : reordered.entrySet()) {
            source.add(entry.getKey(), entry.getValue());
        }
    }

    private void appendNodeWithParents(JsonObject nodes, String nodeId, String treeId, List<String> ordered, Set<String> visiting) {
        if (nodeId == null || nodeId.isBlank() || ordered.contains(nodeId) || !nodes.has(nodeId) || !nodes.get(nodeId).isJsonObject() || !visiting.add(nodeId)) {
            return;
        }
        String parent = localParentId(text(nodes.getAsJsonObject(nodeId), "parent"), treeId);
        if (!parent.isBlank()) {
            appendNodeWithParents(nodes, parent, treeId, ordered, visiting);
        }
        ordered.add(nodeId);
        visiting.remove(nodeId);
    }

    private boolean autoImpossibleCriterion(JsonElement value) {
        if (value == null || !value.isJsonObject()) {
            return false;
        }
        JsonObject criterion = value.getAsJsonObject();
        return "impossible".equals(text(criterion, "trigger")) && !criterion.has("conditions") && !criterion.has("predicateFlowId");
    }

    private void removeEmptyArrays(JsonObject node, String objectKey, String... arrayKeys) {
        JsonObject object = optionalObject(node, objectKey);
        if (object == null) {
            return;
        }
        for (String arrayKey : arrayKeys) {
            if (object.has(arrayKey) && object.get(arrayKey).isJsonArray() && object.getAsJsonArray(arrayKey).isEmpty()) {
                object.remove(arrayKey);
            }
        }
    }

    private void snapshot() {
        treeDraft.markMutation();
        history.capture();
    }

    private void restore(JsonObject restored) {
        boolean restoringHistory = history.isRestoring();
        String currentInspectorNode = inspectorEditNodeId;
        String currentNodeIdText = restoringHistory ? null : pendingNodeIdText();
        if (restoringHistory) {
            treeDraft.markMutation();
        }
        tree.keySet().clear();
        for (Map.Entry<String, JsonElement> entry : restored.entrySet()) {
            tree.add(entry.getKey(), entry.getValue().deepCopy());
        }
        if (!nodes().has(selectedNode)) {
            selectedNode = nodes().has("root") || nodes().isEmpty() ? "root" : nodes().keySet().iterator().next();
        }
        lastInspectorNode = "";
        refreshJson();
        applyInspectorSelection();
        restorePendingNodeIdText(currentInspectorNode, currentNodeIdText);
    }

    private String pendingNodeIdText() {
        if (nodeIdInput == null || inspectorEditNodeId == null || "root".equals(inspectorEditNodeId)) {
            return null;
        }
        String text = nodeIdInput.getText();
        return inspectorEditNodeId.equals(text) ? null : text;
    }

    private void restorePendingNodeIdText(String nodeId, String text) {
        if (text != null && nodeId.equals(inspectorEditNodeId) && nodeById(nodeId) != null) {
            nodeIdInput.setText(text);
        }
    }

    private void refreshJson() {
    }

    private void ensureTreeIdentity() {
        ensureTreeIdentity(tree);
    }

    private void ensureTreeIdentity(JsonObject target) {
        String id = text(target, "id");
        if (id.isBlank()) {
            id = "advancement";
            target.addProperty("id", id);
        }
        if (text(target, "displayName").isBlank()) {
            target.addProperty("displayName", id);
        }
    }

    private JsonObject nodes() {
        return nodes(tree);
    }

    private JsonObject nodes(JsonObject target) {
        if (!target.has("nodes") || !target.get("nodes").isJsonObject()) {
            target.add("nodes", new JsonObject());
        }
        return target.getAsJsonObject("nodes");
    }

    private String parentValue(JsonObject node) {
        String parent = text(node, "parent");
        return parent.isBlank() ? "root" : parent;
    }

    private List<String> backgroundOptions() {
        return catalogOptions(BLOCK_CATALOG, List.of("stone", "dirt", "sand", "netherrack", "end_stone", "deepslate"));
    }

    private List<String> catalogOptions(String source, List<String> fallback) {
        if (serverId == null || source == null) {
            return fallback.stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        }
        List<String> values = new ArrayList<>(OptionCatalogCache.getInstance().getValues(serverId, source));
        if (!values.isEmpty()) {
            return values.stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        }
        if (!OptionCatalogCache.getInstance().hasCatalog(serverId, source)) {
            requestCatalog(source);
            return List.of("Loading");
        }
        return fallback.stream().distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private List<String> eventTriggerOptions() {
        return List.of(
            "bee_nest_destroyed",
            "break_block",
            "break_furniture",
            "bred_animals",
            "changed_dimension",
            "consume_item",
            "craft_recipe",
            "effects_changed",
            "enchanted_item",
            "entity_hurt_player",
            "entity_killed_player",
            "fall_from_height",
            "filled_bucket",
            "fishing_rod_hooked",
            "held_item",
            "impossible",
            "in_biome",
            "interact_furniture",
            "item_durability_changed",
            "item_used_on_block",
            "kill_entity_with_item",
            "killed_by_arrow",
            "obtain_item",
            "permission",
            "place_block",
            "place_furniture",
            "player_hurt_entity",
            "player_interacted_with_entity",
            "player_killed_entity",
            "player_sheared_equipment",
            "recipe_crafted",
            "recipe_unlocked",
            "shoot_bow",
            "shot_crossbow",
            "slept_in_bed",
            "started_riding",
            "tame_animal",
            "used_ender_eye",
            "used_totem",
            "using_item",
            "villager_trade"
        );
    }

    private List<String> flowOptions() {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null || serverId == null) {
            return List.of("none");
        }
        return CompactBindingSupport.flowOptions(serverId);
    }

    private List<String> functionOptions() {
        FlowManager manager = FlowManager.getInstance();
        if (manager == null || serverId == null) {
            return List.of("none");
        }
        return CompactBindingSupport.functionOptions(serverId);
    }

    private FlowGraph selectedFunction(String functionId) {
        return selectedFunction(functionId, null);
    }

    private FlowGraph selectedFunction(String functionId, CompactBindingSupport.FunctionShape shape) {
        if (functionId == null || functionId.isBlank() || "none".equalsIgnoreCase(functionId)) {
            return null;
        }
        return CompactBindingSupport.selectedFunction(serverId, functionId, shape);
    }

    private void updateNodeProperty(String nodeId, boolean displayField, String key, JsonElement value, JsonElement implicit) {
        if (syncingInspector || treeDraft.defer(() -> updateNodeProperty(nodeId, displayField, key, value, implicit))) {
            return;
        }
        JsonObject node = nodeById(nodeId);
        if (node == null) {
            return;
        }
        JsonObject target = displayField ? optionalObject(node, "display") : node;
        JsonElement current = target != null ? target.get(key) : null;
        if (Objects.equals(current != null ? current : implicit, value)) {
            return;
        }
        snapshot();
        JsonObject savedNode = optionalObject(optionalObject(history.savedSnapshot(), "nodes"), nodeId);
        JsonObject savedTarget = displayField ? optionalObject(savedNode, "display") : savedNode;
        if (value.equals(implicit) && (savedTarget == null || !savedTarget.has(key))) {
            target.remove(key);
            if (displayField && savedTarget == null && target.isEmpty()) {
                node.remove("display");
            }
        } else {
            (displayField ? object(node, "display") : node).add(key, value);
        }
    }

    private boolean isRealOption(String value) {
        return value != null && !"Loading".equals(value) && !"No Options".equals(value) && !"No Function".equals(value);
    }

    private String frameValue(JsonObject display) {
        String frame = text(display, "frame").toLowerCase(Locale.ROOT);
        return List.of("task", "goal", "challenge").contains(frame) ? frame : "task";
    }

    private boolean bool(JsonObject value, String key, boolean fallback) {
        if (value == null || !value.has(key) || value.get(key).isJsonNull()) {
            return fallback;
        }
        try {
            return value.get(key).getAsBoolean();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private String firstCriterionKey(JsonObject node) {
        JsonObject criteria = optionalObject(node, "criteria");
        return criteria == null || criteria.isEmpty() ? "requirement" : criteria.keySet().iterator().next();
    }

    private JsonObject readFirstCriterion(JsonObject node) {
        return optionalObject(optionalObject(node, "criteria"), firstCriterionKey(node));
    }

    private String firstCriterionTrigger(JsonObject node) {
        String trigger = firstCriterionValue(node, "trigger");
        return trigger.isBlank() ? "impossible" : trigger;
    }

    private String firstCriterionValue(JsonObject node, String key) {
        return text(readFirstCriterion(node), key);
    }

    private JsonObject firstCriterion(JsonObject node) {
        JsonObject criteria = object(node, "criteria");
        String key = firstCriterionKey(node);
        if (!criteria.has(key) || !criteria.get(key).isJsonObject()) {
            JsonObject criterion = new JsonObject();
            criterion.addProperty("trigger", "impossible");
            criteria.add(key, criterion);
        }
        ensureRequirements(node, key);
        return criteria.getAsJsonObject(key);
    }

    private void renameFirstCriterion(JsonObject node, String value) {
        String next = value == null || value.isBlank() ? "requirement" : value.trim();
        JsonObject criteria = object(node, "criteria");
        String current = firstCriterionKey(node);
        if (next.equals(current)) {
            ensureRequirements(node, next);
            return;
        }
        JsonElement existing = criteria.has(current) ? criteria.remove(current) : null;
        if (existing == null || !existing.isJsonObject()) {
            JsonObject criterion = new JsonObject();
            criterion.addProperty("trigger", "impossible");
            existing = criterion;
        }
        criteria.add(next, existing);
        ensureRequirements(node, next);
    }

    private void updateFirstCriterionTrigger(JsonObject node, String value) {
        String key = firstCriterionKey(node);
        JsonObject criterion = firstCriterion(node);
        JsonObject conditions = optionalObject(criterion, "conditions");
        if (conditions != null) {
            conditions.keySet().clear();
            criterion.remove("conditions");
        }
        criterion.addProperty("trigger", value == null || value.isBlank() ? "impossible" : value.trim());
        ensureRequirements(node, key);
    }

    private void updateFirstCriterionString(JsonObject node, String key, String value) {
        JsonObject criterion = firstCriterion(node);
        if (value == null || value.isBlank() || "No Flow".equals(value)) {
            criterion.remove(key);
            return;
        }
        criterion.addProperty(key, value.trim());
    }

    private String firstCriterionPredicateFunction(JsonObject node) {
        return text(optionalObject(readFirstCriterion(node), "predicate"), "functionId");
    }

    private void updateFirstCriterionPredicateFunction(JsonObject node, String value) {
        updateFunctionCall(firstCriterion(node), "predicate", value);
    }

    private String currentTrigger() {
        JsonObject node = currentNode();
        return node != null ? firstCriterionTrigger(node) : "impossible";
    }

    private JsonObject currentCriterionPredicateCall() {
        JsonObject node = currentNode();
        return node != null ? optionalObject(readFirstCriterion(node), "predicate") : null;
    }

    private String firstConditionValue(JsonObject node) {
        JsonObject criterion = readFirstCriterion(node);
        String conditionKey = conditionKey(text(criterion, "trigger"));
        JsonObject conditions = optionalObject(criterion, "conditions");
        if (conditions == null || conditionKey.isBlank() || !conditions.has(conditionKey) || conditions.get(conditionKey).isJsonNull()) {
            return "";
        }
        JsonElement value = conditions.get(conditionKey);
        if (value.isJsonPrimitive()) {
            return value.getAsString();
        }
        if (value.isJsonArray() && !value.getAsJsonArray().isEmpty()) {
            return value.getAsJsonArray().get(0).getAsString();
        }
        if (value.isJsonObject()) {
            JsonObject object = value.getAsJsonObject();
            for (String key : List.of("reference", "item", "block", "entity", "value")) {
                if (object.has(key) && !object.get(key).isJsonNull()) {
                    return object.get(key).getAsString();
                }
            }
        }
        return "";
    }

    private void updateFirstCondition(JsonObject node, String value) {
        JsonObject criterion = firstCriterion(node);
        String conditionKey = conditionKey(text(criterion, "trigger"));
        if (conditionKey.isBlank() || value == null || value.isBlank() || !isRealOption(value)) {
            clearFirstCondition(node);
            return;
        }
        JsonObject conditions = object(criterion, "conditions");
        conditions.keySet().clear();
        if ("permission".equals(conditionKey)) {
            JsonArray permissions = new JsonArray();
            for (String part : value.split("[,\\r\\n]+")) {
                String trimmed = part.trim();
                if (!trimmed.isBlank()) {
                    permissions.add(trimmed);
                }
            }
            if (permissions.isEmpty()) {
                clearFirstCondition(node);
            } else {
                conditions.add(conditionKey, permissions);
            }
            return;
        }
        conditions.addProperty(conditionKey, value.trim());
    }

    private void clearFirstCondition(JsonObject node) {
        JsonObject criterion = firstCriterion(node);
        String conditionKey = conditionKey(text(criterion, "trigger"));
        JsonObject conditions = optionalObject(criterion, "conditions");
        if (conditions == null) {
            return;
        }
        if (conditionKey.isBlank()) {
            conditions.keySet().clear();
        } else {
            conditions.remove(conditionKey);
        }
        if (conditions.size() == 0) {
            criterion.remove("conditions");
        }
    }

    private String conditionKey(String trigger) {
        return switch (trigger) {
            case "obtain_item", "consume_item", "using_item", "craft_recipe", "item_used_on_block", "kill_entity_with_item", "shoot_bow", "shot_crossbow", "filled_bucket", "item_durability_changed" -> "item";
            case "place_block", "break_block", "place_furniture", "break_furniture", "interact_furniture", "bee_nest_destroyed" -> "block";
            case "player_hurt_entity", "entity_hurt_player", "player_killed_entity", "entity_killed_player", "killed_by_arrow", "tame_animal", "bred_animals", "villager_trade", "player_interacted_with_entity", "player_sheared_equipment", "started_riding" -> "entity";
            case "recipe_crafted", "recipe_unlocked" -> "recipe";
            case "permission" -> "permission";
            case "in_biome" -> "biome";
            case "changed_dimension" -> "dimension";
            case "effects_changed" -> "changedEffect";
            default -> "";
        };
    }

    private String conditionCatalog(String trigger) {
        return switch (conditionKey(trigger)) {
            case "block" -> BLOCK_CATALOG;
            case "entity" -> ENTITY_CATALOG;
            case "recipe" -> RECIPE_CATALOG;
            case "biome" -> BIOME_CATALOG;
            case "dimension" -> WORLD_CATALOG;
            case "changedEffect" -> POTION_EFFECT_CATALOG;
            default -> "";
        };
    }

    private List<String> conditionOptions(String trigger) {
        String catalog = conditionCatalog(trigger);
        if (catalog.isBlank()) {
            return List.of("No Options");
        }
        return catalogOptions(catalog, conditionFallback(conditionKey(trigger)));
    }

    private List<String> conditionFallback(String conditionKey) {
        return switch (conditionKey) {
            case "block" -> List.of("stone", "dirt", "oak_log", "diamond_ore");
            case "entity" -> List.of("zombie", "skeleton", "creeper", "villager");
            case "recipe" -> List.of("minecraft:stone", "minecraft:stick");
            case "biome" -> List.of("minecraft:plains", "minecraft:forest", "minecraft:desert");
            case "dimension" -> List.of("world", "world_nether", "world_the_end");
            case "changedEffect" -> List.of("minecraft:speed", "minecraft:strength", "minecraft:regeneration");
            default -> List.of();
        };
    }

    private String completionSource(JsonObject node) {
        JsonObject source = optionalObject(node, "questCompletion");
        String type = text(source, "type");
        if (List.of("Manual", "Flow", "Function", "Command", "Event").contains(type)) {
            return type;
        }
        return "Manual";
    }

    private void updateCompletionSource(JsonObject node, String value) {
        String type = value == null || value.isBlank() ? "Manual" : value;
        JsonObject source = object(node, "questCompletion");
        source.addProperty("type", type);
        if (!"Flow".equals(type)) {
            source.remove("flowId");
        }
        if (!"Command".equals(type)) {
            source.remove("command");
        }
        if (!"Function".equals(type)) {
            source.remove("predicate");
        }
        if (!"Event".equals(type)) {
            updateFirstCriterionTrigger(node, "impossible");
            updateFirstCriterionString(node, "predicateFlowId", "");
            updateFirstCriterionPredicateFunction(node, "");
        } else if ("impossible".equals(firstCriterionTrigger(node))) {
            updateFirstCriterionTrigger(node, "obtain_item");
        }
        removeIfEmpty(node, "questCompletion");
    }

    private String questCompletionValue(JsonObject node, String key) {
        return text(optionalObject(node, "questCompletion"), key);
    }

    private String questCompletionPredicateFunction(JsonObject node) {
        return text(optionalObject(optionalObject(node, "questCompletion"), "predicate"), "functionId");
    }

    private void updateQuestCompletionPredicateFunction(JsonObject node, String value) {
        updateFunctionCall(object(node, "questCompletion"), "predicate", value);
    }

    private void updateQuestCompletionString(JsonObject node, String key, String value) {
        JsonObject source = object(node, "questCompletion");
        if (value == null || value.isBlank() || "No Flow".equals(value)) {
            source.remove(key);
            removeIfEmpty(node, "questCompletion");
            return;
        }
        source.addProperty(key, value.trim());
    }

    private void updateFunctionCall(JsonObject owner, String key, String functionId) {
        if (functionId == null || functionId.isBlank() || "No Function".equals(functionId) || "none".equals(functionId)) {
            owner.remove(key);
            return;
        }
        JsonObject call = object(owner, key);
        call.addProperty("type", "functionRef");
        call.addProperty("functionId", functionId.trim());
        pruneFunctionInputs(call, functionId.trim());
    }

    private void pruneFunctionInputs(JsonObject call, String functionId) {
        JsonObject inputs = optionalObject(call, "inputs");
        FlowGraph function = selectedFunction(functionId);
        if (inputs == null || function == null || function.getFunctionInputs() == null) {
            return;
        }
        List<String> allowed = new ArrayList<>();
        for (FlowGraph.FunctionParameter input : function.getFunctionInputs()) {
            if (input != null && input.getName() != null && !input.getName().isBlank()) {
                allowed.add(input.getName());
            }
        }
        for (String key : new ArrayList<>(inputs.keySet())) {
            if (!allowed.contains(key)) {
                inputs.remove(key);
            }
        }
        removeIfEmpty(call, "inputs");
    }

    private void ensureRequirements(JsonObject node, String key) {
        JsonArray group = new JsonArray();
        group.add(key);
        JsonArray requirements = new JsonArray();
        requirements.add(group);
        node.add("requirements", requirements);
    }

    private String rewardValue(JsonObject node, String key) {
        JsonObject rewards = optionalObject(node, "rewards");
        return text(rewards, key);
    }

    private String rewardArray(JsonObject node, String key) {
        return joinedArray(optionalObject(node, "rewards"), key);
    }

    private void updateRewardArray(JsonObject node, String key, String value) {
        updateStringArray(object(node, "rewards"), key, value);
        removeIfEmpty(node, "rewards");
    }

    private void updateRewardNumber(JsonObject node, String key, String value) {
        JsonObject rewards = object(node, "rewards");
        if (value == null || value.isBlank()) {
            rewards.remove(key);
            removeIfEmpty(node, "rewards");
            return;
        }
        try {
            rewards.addProperty(key, Integer.parseInt(value.trim()));
        } catch (NumberFormatException ignored) {
        }
    }

    private String completionValue(JsonObject node, String key) {
        return text(optionalObject(node, "onComplete"), key);
    }

    private String completionFunction(JsonObject node) {
        return text(optionalObject(optionalObject(node, "onComplete"), "action"), "functionId");
    }

    private void updateCompletionFunction(JsonObject node, String value) {
        updateFunctionCall(object(node, "onComplete"), "action", value);
    }

    private String completionArray(JsonObject node, String key) {
        return joinedArray(optionalObject(node, "onComplete"), key);
    }

    private void updateCompletionString(JsonObject node, String key, String value) {
        JsonObject onComplete = object(node, "onComplete");
        if (value == null || value.isBlank() || "No Flow".equals(value)) {
            onComplete.remove(key);
            removeIfEmpty(node, "onComplete");
            return;
        }
        onComplete.addProperty(key, value.trim());
    }

    private void updateCompletionArray(JsonObject node, String key, String value) {
        JsonObject onComplete = object(node, "onComplete");
        updateStringArray(onComplete, key, value);
        if (!onComplete.has(key)) {
            onComplete.add(key, new JsonArray());
        }
    }

    private String onCompleteType(JsonObject node) {
        JsonObject onComplete = optionalObject(node, "onComplete");
        if (onComplete != null && onComplete.has("flowId")) {
            return "Run Flow";
        }
        if (optionalObject(onComplete, "action") != null || optionalObject(onComplete, "function") != null) {
            return "Run Function";
        }
        if (onComplete != null && onComplete.has("commands")) {
            return "Run Command";
        }
        return "None";
    }

    private void updateOnCompleteType(JsonObject node, String value) {
        if ("None".equals(value)) {
            node.remove("onComplete");
            return;
        }
        JsonObject onComplete = object(node, "onComplete");
        onComplete.remove("flowId");
        onComplete.remove("commands");
        onComplete.remove("action");
        onComplete.remove("function");
        if ("Run Flow".equals(value)) {
            onComplete.addProperty("flowId", "");
        } else if ("Run Function".equals(value)) {
            JsonObject action = new JsonObject();
            action.addProperty("type", "functionRef");
            action.addProperty("functionId", "");
            onComplete.add("action", action);
        } else if ("Run Command".equals(value)) {
            onComplete.add("commands", new JsonArray());
        }
    }

    private String joinedArray(JsonObject object, String key) {
        if (object == null || !object.has(key) || !object.get(key).isJsonArray()) {
            return "";
        }
        List<String> values = new ArrayList<>();
        for (JsonElement element : object.getAsJsonArray(key)) {
            if (element != null && !element.isJsonNull()) {
                values.add(element.getAsString());
            }
        }
        return String.join(", ", values);
    }

    private void updateStringArray(JsonObject object, String key, String value) {
        if (value == null || value.isBlank()) {
            object.remove(key);
            return;
        }
        JsonArray array = new JsonArray();
        for (String part : value.split("[,\\r\\n]+")) {
            String trimmed = part.trim();
            if (!trimmed.isBlank()) {
                array.add(trimmed);
            }
        }
        if (array.isEmpty()) {
            object.remove(key);
            return;
        }
        object.add(key, array);
    }

    private MinecraftRenderItem icon(JsonObject node) {
        String iconRef = text(optionalObject(node, "display"), "icon");
        ItemIconPreview.Preview preview = ItemIconPreview.resolve(serverId, iconRef);
        return preview.toRenderItem(title("", node));
    }

    private String nextNodeId() {
        return uniqueNodeId("new_advancement", "");
    }

    private int advancementWindowX() {
        float leftWidth = studioPreviewLeftInset(parent);
        float rightWidth = studioPreviewRightInset(parent, inspector);
        return studioPreviewX(leftWidth, rightWidth, WINDOW_WIDTH, 6);
    }

    private int advancementWindowY() {
        return Math.max(6, (height - WINDOW_HEIGHT) / 2);
    }

    private int nodeX(AdvancementLayout layout, String nodeId, int contentX, double viewPanX) {
        LayoutNode node = layout.node(nodeId);
        return (int) Math.floor(contentX + viewPanX + (node != null ? node.x() * ADVANCEMENT_X_SCALE : 0));
    }

    private int nodeY(AdvancementLayout layout, String nodeId, int contentY, double viewPanY) {
        LayoutNode node = layout.node(nodeId);
        return (int) Math.floor(contentY + viewPanY + (node != null ? node.y() * ADVANCEMENT_Y_SCALE : 0));
    }

    private double viewPanX(AdvancementLayout layout) {
        if (isDraggingNode()) {
            return dragViewPanX;
        }
        int[] bounds = contentBounds(layout);
        if (bounds[2] - bounds[0] <= VIEWPORT_WIDTH) {
            if (customPan) {
                return panX;
            }
            return VIEWPORT_WIDTH / 2.0 - (bounds[0] + bounds[2]) / 2.0;
        }
        return Math.clamp(panX, VIEWPORT_WIDTH - bounds[2], -bounds[0]);
    }

    private double viewPanY(AdvancementLayout layout) {
        if (isDraggingNode()) {
            return dragViewPanY;
        }
        int[] bounds = contentBounds(layout);
        if (bounds[3] - bounds[1] <= VIEWPORT_HEIGHT) {
            if (customPan) {
                return panY;
            }
            return VIEWPORT_HEIGHT / 2.0 - (bounds[1] + bounds[3]) / 2.0;
        }
        return Math.clamp(panY, VIEWPORT_HEIGHT - bounds[3], -bounds[1]);
    }

    private void beginCustomPan(AdvancementLayout layout) {
        if (customPan) {
            return;
        }
        panX = viewPanX(layout);
        panY = viewPanY(layout);
        customPan = true;
    }

    private boolean canScrollX(AdvancementLayout layout) {
        int[] bounds = contentBounds(layout);
        return bounds[2] - bounds[0] > VIEWPORT_WIDTH;
    }

    private boolean canScrollY(AdvancementLayout layout) {
        int[] bounds = contentBounds(layout);
        return bounds[3] - bounds[1] > VIEWPORT_HEIGHT;
    }

    private boolean canPanViewport(AdvancementLayout layout) {
        return customPan || canScrollX(layout) || canScrollY(layout);
    }

    private void autoPanDraggedNode(AdvancementLayout layout, double mouseX, double mouseY) {
        int contentX = advancementWindowX() + VIEWPORT_X;
        int contentY = advancementWindowY() + VIEWPORT_Y;
        double nextPanX = dragViewPanX;
        double nextPanY = dragViewPanY;
        if (mouseX < contentX + DRAG_AUTO_PAN_EDGE) {
            nextPanX += DRAG_AUTO_PAN_SPEED;
        } else if (mouseX > contentX + VIEWPORT_WIDTH - DRAG_AUTO_PAN_EDGE) {
            nextPanX -= DRAG_AUTO_PAN_SPEED;
        }
        if (mouseY < contentY + DRAG_AUTO_PAN_EDGE) {
            nextPanY += DRAG_AUTO_PAN_SPEED;
        } else if (mouseY > contentY + VIEWPORT_HEIGHT - DRAG_AUTO_PAN_EDGE) {
            nextPanY -= DRAG_AUTO_PAN_SPEED;
        }
        if (nextPanX == dragViewPanX && nextPanY == dragViewPanY) {
            return;
        }
        dragViewPanX = nextPanX;
        dragViewPanY = nextPanY;
        panX = dragViewPanX;
        panY = dragViewPanY;
        customPan = true;
        clampPan(layout);
        dragViewPanX = panX;
        dragViewPanY = panY;
    }

    private void clampPan(AdvancementLayout layout) {
        int[] bounds = contentBounds(layout);
        if (bounds[2] - bounds[0] > VIEWPORT_WIDTH) {
            panX = Math.clamp(panX, VIEWPORT_WIDTH - bounds[2], -bounds[0]);
        } else {
            panX = clampVisiblePan(panX, bounds[0], bounds[2], VIEWPORT_WIDTH);
        }
        if (bounds[3] - bounds[1] > VIEWPORT_HEIGHT) {
            panY = Math.clamp(panY, VIEWPORT_HEIGHT - bounds[3], -bounds[1]);
        } else {
            panY = clampVisiblePan(panY, bounds[1], bounds[3], VIEWPORT_HEIGHT);
        }
    }

    private double clampVisiblePan(double value, int min, int max, int viewportSize) {
        int visibleMargin = 8;
        double lower = -max + visibleMargin;
        double upper = viewportSize - min - visibleMargin;
        return Math.clamp(value, lower, upper);
    }

    private boolean isDraggingNode() {
        return draggedNode != null && !draggedNode.isBlank();
    }

    private void updateDragBranchTarget(AdvancementLayout layout, double mouseX, double mouseY) {
        dragTargetNode = null;
        if (draggedNode == null || "root".equals(draggedNode)) {
            return;
        }
        String hovered = hoveredNode(layout, mouseX, mouseY, draggedNode);
        if (hovered == null || hovered.isBlank()) {
            return;
        }
        if (canDropOnNode(draggedNode, hovered)) {
            dragTargetNode = hovered;
        }
    }

    private String hoveredNode(AdvancementLayout layout, double mouseX, double mouseY, String excludedNode) {
        int contentX = advancementWindowX() + VIEWPORT_X;
        int contentY = advancementWindowY() + VIEWPORT_Y;
        if (mouseX < contentX || mouseX > contentX + VIEWPORT_WIDTH || mouseY < contentY || mouseY > contentY + VIEWPORT_HEIGHT) {
            return "";
        }
        List<LayoutNode> ordered = new ArrayList<>(layout.nodes().values());
        ordered.sort(Comparator.comparingInt(LayoutNode::depth).reversed());
        for (LayoutNode layoutNode : ordered) {
            if (layoutNode.id().equals(excludedNode)) {
                continue;
            }
            int x = nodeX(layout, layoutNode.id(), contentX, dragViewPanX);
            int y = nodeY(layout, layoutNode.id(), contentY, dragViewPanY);
            int frameX = x + FRAME_X;
            if (mouseX >= frameX && mouseX <= frameX + NODE_WIDTH && mouseY >= y && mouseY <= y + NODE_HEIGHT) {
                return layoutNode.id();
            }
        }
        return "";
    }

    private void commitDragBranchChange() {
        String movedNode = draggedNode;
        String targetNode = dragTargetNode;
        if (!nodeDragMoved || movedNode == null || movedNode.isBlank() || "root".equals(movedNode)) {
            return;
        }
        commitDragBranchChange(movedNode, targetNode);
    }

    private void commitDragBranchChange(String movedNode, String targetNode) {
        if (treeDraft.defer(() -> commitDragBranchChange(movedNode, targetNode))) {
            return;
        }
        JsonObject node = nodeById(movedNode);
        if (node == null) {
            return;
        }
        String nextParent = targetNode != null && !targetNode.isBlank() ? targetNode : parentValue(node);
        if (isDescendant(nextParent, movedNode)) {
            commitDescendantSwap(movedNode, nextParent);
            return;
        }
        if (!canReparent(movedNode, nextParent)) {
            return;
        }
        String previousParent = parentValue(node);
        boolean parentChanged = !nextParent.equals(previousParent);
        if (!parentChanged) {
            return;
        }
        snapshot();
        node.addProperty("parent", nextParent);
        reorderNodeEntries(movedNode, nextParent);
        lastInspectorNode = "";
        applyInspectorSelection();
        refreshJson();
    }

    private void commitDescendantSwap(String movedNode, String targetNode) {
        if ("root".equals(movedNode) || movedNode.equals(targetNode) || !nodes().has(movedNode) || !nodes().has(targetNode)) {
            return;
        }
        JsonObject moved = nodes().getAsJsonObject(movedNode);
        JsonObject target = nodes().getAsJsonObject(targetNode);
        String movedParent = parentValue(moved);
        if (movedParent.equals(targetNode)) {
            return;
        }
        snapshot();
        target.addProperty("parent", movedParent);
        moved.addProperty("parent", targetNode);
        reorderNodeEntries(targetNode, movedParent);
        reorderNodeEntries(movedNode, targetNode);
        lastInspectorNode = "";
        applyInspectorSelection();
        refreshJson();
    }

    private boolean canDropOnNode(String childId, String parentId) {
        return childId != null && parentId != null && !childId.isBlank() && !parentId.isBlank() && !childId.equals(parentId) && nodes().has(childId) && nodes().has(parentId);
    }

    private boolean canReparent(String childId, String parentId) {
        if (childId == null || parentId == null || childId.isBlank() || parentId.isBlank() || childId.equals(parentId) || !nodes().has(childId) || !nodes().has(parentId)) {
            return false;
        }
        return !isDescendant(parentId, childId);
    }

    private boolean isDescendant(String possibleDescendant, String ancestor) {
        String treeId = text(tree, "id");
        String current = possibleDescendant;
        Set<String> visited = new HashSet<>();
        while (current != null && !current.isBlank() && nodes().has(current) && visited.add(current)) {
            if (current.equals(ancestor)) {
                return true;
            }
            current = localParentId(text(nodes().getAsJsonObject(current), "parent"), treeId);
        }
        return false;
    }

    private void reorderNodeEntries(String movedNode, String parentId) {
        JsonObject source = nodes();
        List<String> order = new ArrayList<>(source.keySet());
        order.remove(movedNode);
        int insertIndex = insertionIndexForNodeOrder(source, order, parentId);
        order.add(insertIndex, movedNode);
        JsonObject reordered = new JsonObject();
        for (String id : order) {
            if (source.has(id)) {
                reordered.add(id, source.get(id));
            }
        }
        source.keySet().clear();
        for (Map.Entry<String, JsonElement> entry : reordered.entrySet()) {
            source.add(entry.getKey(), entry.getValue());
        }
    }

    private int insertionIndexForNodeOrder(JsonObject source, List<String> order, String parentId) {
        int insertIndex = order.indexOf(parentId);
        if (insertIndex < 0) {
            insertIndex = 0;
        }
        String treeId = text(tree, "id");
        for (int i = 0; i < order.size(); i++) {
            String id = order.get(i);
            if (source.has(id) && source.get(id).isJsonObject() && parentId.equals(localParentId(text(source.getAsJsonObject(id), "parent"), treeId))) {
                insertIndex = i + 1;
            }
        }
        return Math.clamp(insertIndex, 0, order.size());
    }

    private int[] contentBounds(AdvancementLayout layout) {
        return new int[] {layout.minX(), layout.minY(), layout.maxX(), layout.maxY()};
    }

    private AdvancementLayout layout(JsonObject nodes) {
        Map<String, LayoutWorkNode> workNodes = new HashMap<>();
        LayoutWorkNode root = buildLayoutWorkNode(nodes, "root", null, null, 1, 0, workNodes, new HashSet<>());
        if (root == null) {
            return fallbackLayout(nodes);
        }
        firstWalk(root);
        float minimumY = secondWalk(root, 0.0f, 0, root.y);
        if (minimumY < 0.0f) {
            thirdWalk(root, -minimumY);
        }
        Map<String, LayoutNode> result = new HashMap<>();
        copyLayout(root, null, result);
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (LayoutNode node : result.values()) {
            int x = node.x() * ADVANCEMENT_X_SCALE;
            int y = (int) Math.floor(node.y() * ADVANCEMENT_Y_SCALE);
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x + 30);
            maxY = Math.max(maxY, y + NODE_HEIGHT);
        }
        if (minX == Integer.MAX_VALUE) {
            return fallbackLayout(nodes);
        }
        return new AdvancementLayout(result, minX, minY, maxX, maxY);
    }

    private AdvancementLayout fallbackLayout(JsonObject nodes) {
        Map<String, LayoutNode> result = new HashMap<>();
        int index = 0;
        for (Map.Entry<String, JsonElement> entry : nodes.entrySet()) {
            if (!entry.getValue().isJsonObject()) {
                continue;
            }
            JsonObject node = entry.getValue().getAsJsonObject();
            LayoutNode layoutNode = new LayoutNode(entry.getKey(), node, text(node, "parent"), List.of(), index, index, 0, index + 1, null, null);
            result.put(entry.getKey(), layoutNode);
            index++;
        }
        int maxX = Math.max(VIEWPORT_WIDTH, index * ADVANCEMENT_X_SCALE + 30);
        return new AdvancementLayout(result, 0, 0, maxX, VIEWPORT_HEIGHT);
    }

    private LayoutWorkNode buildLayoutWorkNode(JsonObject nodes, String id, LayoutWorkNode parent, LayoutWorkNode previousSibling, int childIndex, int depth, Map<String, LayoutWorkNode> workNodes, Set<String> visiting) {
        if (id == null || id.isBlank() || workNodes.containsKey(id) || visiting.contains(id) || !nodes.has(id) || !nodes.get(id).isJsonObject()) {
            return null;
        }
        visiting.add(id);
        JsonObject node = nodes.getAsJsonObject(id);
        LayoutWorkNode workNode = new LayoutWorkNode(id, node, parent, previousSibling, childIndex, depth);
        workNodes.put(id, workNode);
        LayoutWorkNode previous = null;
        int index = 1;
        for (String childId : childIds(nodes, id)) {
            LayoutWorkNode child = buildLayoutWorkNode(nodes, childId, workNode, previous, index, depth + 1, workNodes, visiting);
            if (child != null) {
                workNode.children.add(child);
                previous = child;
                index++;
            }
        }
        visiting.remove(id);
        return workNode;
    }

    private List<String> childIds(JsonObject nodes, String parentId) {
        List<String> children = new ArrayList<>();
        String treeId = text(tree, "id");
        for (Map.Entry<String, JsonElement> entry : nodes.entrySet()) {
            if (!entry.getValue().isJsonObject()) {
                continue;
            }
            String nodeParent = text(entry.getValue().getAsJsonObject(), "parent");
            if (parentId.equals(localParentId(nodeParent, treeId))) {
                children.add(entry.getKey());
            }
        }
        return children;
    }

    private String localParentId(String parentId, String treeId) {
        if (parentId == null || parentId.isBlank() || parentId.contains(":")) {
            return "";
        }
        if (!parentId.contains("/")) {
            return parentId;
        }
        String[] parts = parentId.split("/", 2);
        return parts.length == 2 && parts[0].equals(treeId) ? parts[1] : "";
    }

    private void firstWalk(LayoutWorkNode node) {
        if (node.children.isEmpty()) {
            node.y = node.previousSibling != null ? node.previousSibling.y + 1.0f : 0.0f;
            return;
        }
        LayoutWorkNode defaultAncestor = null;
        for (LayoutWorkNode child : node.children) {
            firstWalk(child);
            defaultAncestor = apportion(child, defaultAncestor == null ? child : defaultAncestor);
        }
        executeShifts(node);
        float midpoint = (node.children.getFirst().y + node.children.getLast().y) / 2.0f;
        if (node.previousSibling != null) {
            node.y = node.previousSibling.y + 1.0f;
            node.mod = node.y - midpoint;
        } else {
            node.y = midpoint;
        }
    }

    private float secondWalk(LayoutWorkNode node, float modifier, int depth, float minimumY) {
        node.y += modifier;
        node.x = depth;
        if (node.y < minimumY) {
            minimumY = node.y;
        }
        for (LayoutWorkNode child : node.children) {
            minimumY = secondWalk(child, modifier + node.mod, depth + 1, minimumY);
        }
        return minimumY;
    }

    private void thirdWalk(LayoutWorkNode node, float shift) {
        node.y += shift;
        for (LayoutWorkNode child : node.children) {
            thirdWalk(child, shift);
        }
    }

    private void executeShifts(LayoutWorkNode node) {
        float shift = 0.0f;
        float change = 0.0f;
        for (int i = node.children.size() - 1; i >= 0; i--) {
            LayoutWorkNode child = node.children.get(i);
            child.y += shift;
            child.mod += shift;
            change += child.change;
            shift += child.shift + change;
        }
    }

    private LayoutWorkNode apportion(LayoutWorkNode node, LayoutWorkNode defaultAncestor) {
        if (node.previousSibling == null) {
            return defaultAncestor;
        }
        LayoutWorkNode innerRight = node;
        LayoutWorkNode outerRight = node;
        LayoutWorkNode innerLeft = node.previousSibling;
        LayoutWorkNode outerLeft = node.parent.children.getFirst();
        float innerRightMod = node.mod;
        float outerRightMod = node.mod;
        float innerLeftMod = innerLeft.mod;
        float outerLeftMod = outerLeft.mod;
        while (nextOrThread(innerLeft) != null && previousOrThread(innerRight) != null) {
            innerLeft = nextOrThread(innerLeft);
            innerRight = previousOrThread(innerRight);
            outerLeft = previousOrThread(outerLeft);
            outerRight = nextOrThread(outerRight);
            outerRight.ancestor = node;
            float move = innerLeft.y + innerLeftMod - (innerRight.y + innerRightMod) + 1.0f;
            if (move > 0.0f) {
                moveSubtree(getAncestor(innerLeft, node, defaultAncestor), node, move);
                innerRightMod += move;
                outerRightMod += move;
            }
            innerLeftMod += innerLeft.mod;
            innerRightMod += innerRight.mod;
            outerLeftMod += outerLeft.mod;
            outerRightMod += outerRight.mod;
        }
        if (nextOrThread(innerLeft) != null && nextOrThread(outerRight) == null) {
            outerRight.thread = nextOrThread(innerLeft);
            outerRight.mod += innerLeftMod - outerRightMod;
        } else {
            if (previousOrThread(innerRight) != null && previousOrThread(outerLeft) == null) {
                outerLeft.thread = previousOrThread(innerRight);
                outerLeft.mod += innerRightMod - outerLeftMod;
            }
            defaultAncestor = node;
        }
        return defaultAncestor;
    }

    private LayoutWorkNode previousOrThread(LayoutWorkNode node) {
        return node.thread != null ? node.thread : (!node.children.isEmpty() ? node.children.getFirst() : null);
    }

    private LayoutWorkNode nextOrThread(LayoutWorkNode node) {
        return node.thread != null ? node.thread : (!node.children.isEmpty() ? node.children.getLast() : null);
    }

    private void moveSubtree(LayoutWorkNode left, LayoutWorkNode right, float move) {
        float subtreeCount = right.childIndex - left.childIndex;
        if (subtreeCount != 0.0f) {
            right.change -= move / subtreeCount;
            left.change += move / subtreeCount;
        }
        right.shift += move;
        right.y += move;
        right.mod += move;
    }

    private LayoutWorkNode getAncestor(LayoutWorkNode node, LayoutWorkNode sibling, LayoutWorkNode defaultAncestor) {
        return node.ancestor != null && sibling.parent.children.contains(node.ancestor) ? node.ancestor : defaultAncestor;
    }

    private void copyLayout(LayoutWorkNode workNode, LayoutNode parent, Map<String, LayoutNode> result) {
        List<LayoutNode> children = new ArrayList<>();
        LayoutNode layoutNode = new LayoutNode(workNode.id, workNode.node, parent != null ? parent.id() : "", children, workNode.x, workNode.x, workNode.y, workNode.childIndex, parent, workNode.previousSibling != null ? result.get(workNode.previousSibling.id) : null);
        result.put(workNode.id, layoutNode);
        for (LayoutWorkNode child : workNode.children) {
            copyLayout(child, layoutNode, result);
            LayoutNode copied = result.get(child.id);
            children.add(copied);
        }
    }

    private void drawAdvancementBackground(IDrawContext context, MinecraftGameAssets gameAssets, int x, int y) {
        MinecraftAssetReference window = gameAssets.asset("minecraft", "textures/gui/advancements/window.png");
        drawAssetRegion(context, gameAssets, window, x, y, WINDOW_WIDTH, WINDOW_HEIGHT, 0, 0, WINDOW_WIDTH, WINDOW_HEIGHT, 256, 256);
        context.drawText(windowTitle(), x + 8, y + 6, 0xFF404040, false);
    }

    private String tabId(JsonObject value) {
        String id = text(value, "id");
        return id.isBlank() ? "advancement" : id;
    }

    private JsonObject rootNode(JsonObject value) {
        if (value == null || !value.has("nodes") || !value.get("nodes").isJsonObject()) {
            return null;
        }
        JsonObject resourceNodes = value.getAsJsonObject("nodes");
        return resourceNodes.has("root") && resourceNodes.get("root").isJsonObject() ? resourceNodes.getAsJsonObject("root") : null;
    }

    private void drawTiledBackground(IDrawContext context, MinecraftGameAssets gameAssets, int x, int y, double viewPanX, double viewPanY) {
        String background = rootBackground();
        MinecraftAssetReference reference = assetReference(background, "textures/gui/advancements/backgrounds/stone.png");
        if (!gameAssets.exists(reference) && !gameAssets.pending(reference)) return;
        int offsetX = (int) Math.floor(viewPanX) % BACKGROUND_TILE_SIZE;
        int offsetY = (int) Math.floor(viewPanY) % BACKGROUND_TILE_SIZE;
        for (int tileX = -1; tileX <= 15; tileX++) {
            for (int tileY = -1; tileY <= 8; tileY++) {
                drawAssetRegion(context, gameAssets, reference, x + offsetX + BACKGROUND_TILE_SIZE * tileX, y + offsetY + BACKGROUND_TILE_SIZE * tileY, BACKGROUND_TILE_SIZE, BACKGROUND_TILE_SIZE, 0, 0, BACKGROUND_TILE_SIZE, BACKGROUND_TILE_SIZE, BACKGROUND_TILE_SIZE, BACKGROUND_TILE_SIZE);
            }
        }
    }

    private void drawViewportDepth(IDrawContext context, int x, int y) {
        int[] colors = {0x88000000, 0x66000000, 0x44000000, 0x22000000, 0x11000000};
        for (int i = 0; i < colors.length; i++) {
            context.fill(x, y + i, x + VIEWPORT_WIDTH, y + i + 1, colors[i]);
            context.fill(x + i, y, x + i + 1, y + VIEWPORT_HEIGHT, colors[i]);
            context.fill(x, y + VIEWPORT_HEIGHT - i - 1, x + VIEWPORT_WIDTH, y + VIEWPORT_HEIGHT - i, colors[i]);
            context.fill(x + VIEWPORT_WIDTH - i - 1, y, x + VIEWPORT_WIDTH - i, y + VIEWPORT_HEIGHT, colors[i]);
        }
    }

    private void drawConnection(IDrawContext context, AdvancementLayout layout, String nodeId, JsonObject node, int contentX, int contentY, double viewPanX, double viewPanY, boolean shadow) {
        LayoutNode layoutNode = layout.node(nodeId);
        LayoutNode parentNode = layoutNode != null ? layoutNode.parent() : null;
        if (layoutNode == null || parentNode == null) {
            return;
        }
        int parentX = nodeX(layout, parentNode.id(), contentX, viewPanX);
        int parentY = nodeY(layout, parentNode.id(), contentY, viewPanY);
        int childX = nodeX(layout, nodeId, contentX, viewPanX);
        int childY = nodeY(layout, nodeId, contentY, viewPanY);
        drawConnectionLines(context, parentX, parentY, childX, childY, shadow ? 0xFF000000 : 0xFFFFFFFF, shadow);
    }

    private void drawDragTargetConnection(IDrawContext context, AdvancementLayout layout, int contentX, int contentY, double viewPanX, double viewPanY) {
        LayoutNode parentNode = layout.node(dragTargetNode);
        LayoutNode childNode = layout.node(draggedNode);
        if (parentNode == null || childNode == null) {
            return;
        }
        int parentX = nodeX(layout, parentNode.id(), contentX, viewPanX);
        int parentY = nodeY(layout, parentNode.id(), contentY, viewPanY);
        int childX = nodeX(layout, childNode.id(), contentX, viewPanX);
        int childY = nodeY(layout, childNode.id(), contentY, viewPanY);
        drawConnectionLines(context, parentX, parentY, childX, childY, 0xAAFFFFFF, false);
    }

    private void drawConnectionLines(IDrawContext context, int parentX, int parentY, int childX, int childY, int color, boolean shadow) {
        int parentCenterX = parentX + 13;
        int parentExitX = parentX + 30;
        int parentCenterY = parentY + 13;
        int childCenterX = childX + 13;
        int childCenterY = childY + 13;
        if (shadow) {
            hLine(context, parentExitX, parentCenterX, parentCenterY - 1, color);
            hLine(context, parentExitX + 1, parentCenterX, parentCenterY, color);
            hLine(context, parentExitX, parentCenterX, parentCenterY + 1, color);
            hLine(context, childCenterX, parentExitX - 1, childCenterY - 1, color);
            hLine(context, childCenterX, parentExitX - 1, childCenterY, color);
            hLine(context, childCenterX, parentExitX - 1, childCenterY + 1, color);
            vLine(context, parentExitX - 1, childCenterY, parentCenterY, color);
            vLine(context, parentExitX + 1, childCenterY, parentCenterY, color);
            return;
        }
        hLine(context, parentExitX, parentCenterX, parentCenterY, color);
        hLine(context, childCenterX, parentExitX, childCenterY, color);
        vLine(context, parentExitX, childCenterY, parentCenterY, color);
    }

    private void hLine(IDrawContext context, int x1, int x2, int y, int color) {
        context.fill(Math.min(x1, x2), y, Math.max(x1, x2) + 1, y + 1, color);
    }

    private void vLine(IDrawContext context, int x, int y1, int y2, int color) {
        context.fill(x, Math.min(y1, y2), x + 1, Math.max(y1, y2) + 1, color);
    }

    private void drawHiddenNodeMarker(IDrawContext context, int x, int y) {
        for (int offset = 0; offset < 16; offset++) {
            context.fill(x + 6 + offset, y + 6 + offset, x + 7 + offset, y + 7 + offset, 0xCC000000);
            context.fill(x + 6 + offset, y + 7 + offset, x + 7 + offset, y + 8 + offset, 0x66000000);
        }
    }

    private TooltipLayout tooltipLayout(AdvancementLayout layout, String id, JsonObject node, int contentX, int contentY, double viewPanX, double viewPanY) {
        int nodeX = nodeX(layout, id, contentX, viewPanX);
        int nodeY = nodeY(layout, id, contentY, viewPanY);
        JsonObject display = optionalObject(node, "display");
        String title = title(id, node);
        String description = text(display, "description");
        List<String> titleLines = wrapText(title, TITLE_TEXT_MAX_WIDTH, Integer.MAX_VALUE);
        int titleTextWidth = Math.max(widestLine(titleLines), 80);
        int targetDescriptionWidth = 29 + titleTextWidth;
        List<String> descriptionLines = findOptimalLines(description, targetDescriptionWidth);
        int boxWidth = Math.max(targetDescriptionWidth, widestLine(descriptionLines)) + 8;
        int titleHeight = Math.max(26, titleLines.size() * TEXT_LINE_HEIGHT + TITLE_BOX_EXTRA_HEIGHT);
        int descriptionTextHeight = descriptionLines.size() * TEXT_LINE_HEIGHT;
        int descriptionHeight = descriptionLines.isEmpty() ? 0 : descriptionTextHeight + DESCRIPTION_BOX_EXTRA_HEIGHT;
        int titleY = nodeY + (NODE_HEIGHT - titleHeight) / 2;
        int titleBottom = titleY + titleHeight;
        boolean flippedLeft = nodeX + boxWidth + 26 >= width;
        boolean flippedDescription = titleBottom + descriptionHeight >= contentY + VIEWPORT_HEIGHT;
        int boxX = flippedLeft ? nodeX - boxWidth + 26 + 6 : nodeX;
        int descriptionY = flippedDescription ? titleBottom - titleHeight - descriptionHeight : titleY;
        int descriptionTextY = (flippedDescription ? titleY - descriptionTextHeight + 1 : titleBottom) + DESCRIPTION_TEXT_Y_OFFSET;
        return new TooltipLayout(id, node, nodeX, nodeY, boxX, titleY, boxWidth, titleHeight, descriptionY, descriptionTextY, descriptionHeight, flippedLeft, titleLines, descriptionLines);
    }

    private void drawTooltip(IDrawContext context, MinecraftGameAssets gameAssets, TooltipLayout layout) {
        drawTooltipBoxTextures(context, gameAssets, layout);
        drawSprite(context, gameAssets, frameSprite(layout.node(), layout.id().equals(selectedNode)), layout.nodeX() + FRAME_X, layout.nodeY(), NODE_WIDTH, NODE_HEIGHT);
        drawTooltipBoxText(context, layout);
        MinecraftRenderItem icon = icon(layout.node());
        if (icon != null) {
            context.drawItem(icon, layout.nodeX() + ICON_X, layout.nodeY() + ICON_Y, 0);
        }
    }

    private void drawTooltipBoxTextures(IDrawContext context, MinecraftGameAssets gameAssets, TooltipLayout layout) {
        if (layout.descriptionHeight() > 0) {
            drawSpriteSlice(context, gameAssets, "advancements/title_box", layout.boxX(), layout.descriptionY(), layout.boxWidth(), layout.titleHeight() + layout.descriptionHeight());
        }
        drawSpriteSlice(context, gameAssets, layout.id().equals(selectedNode) ? "advancements/box_obtained" : "advancements/box_unobtained", layout.boxX(), layout.titleY(), layout.boxWidth(), layout.titleHeight());
    }

    private void drawTooltipBoxText(IDrawContext context, TooltipLayout layout) {
        int titleTextX = layout.flippedLeft() ? layout.boxX() + 5 : layout.nodeX() + TITLE_TEXT_X;
        int titleTextY = layout.titleY() + 9;
        for (String line : layout.titleLines()) {
            context.drawText(line, titleTextX, titleTextY, 0xFFFFFFFF, true);
            titleTextY += TEXT_LINE_HEIGHT;
        }
        int descriptionTextY = layout.descriptionTextY();
        for (String line : layout.descriptionLines()) {
            context.drawText(line, layout.boxX() + DESCRIPTION_TEXT_X, descriptionTextY, descriptionColor(text(optionalObject(layout.node(), "display"), "frame")), true);
            descriptionTextY += TEXT_LINE_HEIGHT;
        }
    }

    private void drawSprite(IDrawContext context, MinecraftGameAssets gameAssets, String sprite, int x, int y, int width, int height) {
        MinecraftAssetReference reference = gameAssets.asset("minecraft", "textures/gui/sprites/" + sprite + ".png");
        drawAssetRegion(context, gameAssets, reference, x, y, width, height, 0, 0, width, height, width, height);
    }

    private void drawSpriteSlice(IDrawContext context, MinecraftGameAssets gameAssets, String sprite, int x, int y, int width, int height) {
        MinecraftAssetReference reference = gameAssets.asset("minecraft", "textures/gui/sprites/" + sprite + ".png");
        drawNineSlice(context, gameAssets, reference, x, y, width, height);
    }

    private void drawNineSlice(IDrawContext context, MinecraftGameAssets gameAssets, MinecraftAssetReference reference, int x, int y, int width, int height) {
        Object nativeIdentifier = gameAssets.getNativeIdentifier(reference);
        if (!gameAssets.exists(reference) && nativeIdentifier == null) {
            return;
        }
        int border = Math.min(TOOLTIP_SLICE_BORDER, Math.min(width, height) / 2);
        int centerWidth = Math.max(0, width - border * 2);
        int centerHeight = Math.max(0, height - border * 2);
        int sourceCenterWidth = TOOLTIP_SLICE_WIDTH - TOOLTIP_SLICE_BORDER * 2;
        int sourceCenterHeight = TOOLTIP_SLICE_HEIGHT - TOOLTIP_SLICE_BORDER * 2;
        drawAssetRegion(context, gameAssets, reference, x, y, border, border, 0, 0, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x + border, y, centerWidth, border, TOOLTIP_SLICE_BORDER, 0, sourceCenterWidth, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x + border + centerWidth, y, border, border, TOOLTIP_SLICE_WIDTH - TOOLTIP_SLICE_BORDER, 0, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x, y + border, border, centerHeight, 0, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, sourceCenterHeight, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x + border, y + border, centerWidth, centerHeight, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, sourceCenterWidth, sourceCenterHeight, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x + border + centerWidth, y + border, border, centerHeight, TOOLTIP_SLICE_WIDTH - TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, sourceCenterHeight, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x, y + border + centerHeight, border, border, 0, TOOLTIP_SLICE_HEIGHT - TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x + border, y + border + centerHeight, centerWidth, border, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_HEIGHT - TOOLTIP_SLICE_BORDER, sourceCenterWidth, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
        drawAssetRegion(context, gameAssets, reference, x + border + centerWidth, y + border + centerHeight, border, border, TOOLTIP_SLICE_WIDTH - TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_HEIGHT - TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_BORDER, TOOLTIP_SLICE_WIDTH, TOOLTIP_SLICE_HEIGHT);
    }

    private void drawAssetRegion(IDrawContext context, MinecraftGameAssets gameAssets, MinecraftAssetReference reference, int x, int y, int width, int height, int u, int v, int regionWidth, int regionHeight, int textureWidth, int textureHeight) {
        MinecraftUiPreviewRenderer.drawAssetRegion(context, gameAssets, reference, x, y, width, height, u, v, regionWidth, regionHeight, textureWidth, textureHeight);
    }

    private String frameSprite(JsonObject node, boolean selected) {
        JsonObject display = optionalObject(node, "display");
        String frame = text(display, "frame").toLowerCase(Locale.ROOT);
        if (!List.of("task", "challenge", "goal").contains(frame)) {
            frame = "task";
        }
        return "advancements/" + frame + "_frame_" + (selected ? "obtained" : "unobtained");
    }

    private int descriptionColor(String frame) {
        return "challenge".equalsIgnoreCase(frame) ? 0xFFAA00AA : 0xFF55FF55;
    }

    private int textWidth(String value) {
        return value == null || value.isBlank() ? 0 : TextRenderer.getWidth(value);
    }

    private int widestLine(List<String> lines) {
        int width = 0;
        for (String line : lines) {
            width = Math.max(width, textWidth(line));
        }
        return width;
    }

    private List<String> findOptimalLines(String value, int targetWidth) {
        List<String> closest = List.of();
        int closestDistance = Integer.MAX_VALUE;
        for (int offset : DESCRIPTION_SPLIT_OFFSETS) {
            List<String> lines = wrapText(value, Math.max(1, targetWidth - offset), Integer.MAX_VALUE);
            int distance = Math.abs(widestLine(lines) - targetWidth);
            if (distance <= 10) {
                return lines;
            }
            if (distance < closestDistance) {
                closest = lines;
                closestDistance = distance;
            }
        }
        return closest;
    }

    private List<String> wrapText(String value, int maxWidth, int maxLines) {
        if (value == null || value.isBlank() || maxLines <= 0) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (String paragraph : value.replace('\r', '\n').split("\\n")) {
            wrapParagraph(paragraph.trim(), maxWidth, maxLines, lines);
            if (lines.size() >= maxLines) {
                break;
            }
        }
        if (lines.isEmpty()) {
            lines.add("");
        }
        return lines;
    }

    private void wrapParagraph(String paragraph, int maxWidth, int maxLines, List<String> lines) {
        if (paragraph.isBlank()) {
            return;
        }
        StringBuilder current = new StringBuilder();
        for (String word : paragraph.split("\\s+")) {
            String next = current.length() == 0 ? word : current + " " + word;
            if (textWidth(next) <= maxWidth) {
                current.setLength(0);
                current.append(next);
                continue;
            }
            if (current.length() > 0) {
                lines.add(current.toString());
                current.setLength(0);
                if (lines.size() >= maxLines) {
                    return;
                }
            }
            if (textWidth(word) <= maxWidth) {
                current.append(word);
                continue;
            }
            for (String part : splitLongWord(word, maxWidth)) {
                if (lines.size() >= maxLines) {
                    return;
                }
                if (textWidth(part) <= maxWidth && current.length() == 0) {
                    current.append(part);
                } else {
                    lines.add(part);
                }
            }
        }
        if (current.length() > 0 && lines.size() < maxLines) {
            lines.add(current.toString());
        }
    }

    private List<String> splitLongWord(String word, int maxWidth) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < word.length(); i++) {
            String next = current.toString() + word.charAt(i);
            if (textWidth(next) <= maxWidth || current.length() == 0) {
                current.append(word.charAt(i));
                continue;
            }
            parts.add(current.toString());
            current.setLength(0);
            current.append(word.charAt(i));
        }
        if (current.length() > 0) {
            parts.add(current.toString());
        }
        return parts;
    }

    private String windowTitle() {
        JsonObject root = nodes().has("root") ? nodes().getAsJsonObject("root") : null;
        String title = root != null ? text(optionalObject(root, "display"), "title") : "";
        if (title.isBlank()) {
            title = text(tree, "id");
        }
        return title.isBlank() ? "Advancements" : title;
    }

    private String rootBackground() {
        JsonObject root = nodes().has("root") ? nodes().getAsJsonObject("root") : null;
        String background = root != null ? backgroundPath(optionalObject(root, "display")) : "";
        if (background.isBlank()) {
            background = text(optionalObject(tree, "display"), "background");
        }
        if (background.isBlank()) {
            background = text(tree, "background");
        }
        return background.isBlank() ? "minecraft:textures/gui/advancements/backgrounds/stone.png" : background;
    }

    private String backgroundPath(JsonObject display) {
        return normalizeBackgroundValue(text(display, "background"));
    }

    private String backgroundMaterial(JsonObject display) {
        String background = backgroundPath(display);
        String path = background.contains(":") ? background.split(":", 2)[1] : background;
        if (path.startsWith("textures/block/") && path.endsWith(".png")) {
            return path.substring("textures/block/".length(), path.length() - ".png".length());
        }
        return "stone";
    }

    private String materialToBackgroundTexture(String value) {
        String material = value == null ? "" : value.trim();
        if (material.isBlank() || "Loading".equals(material)) {
            material = "STONE";
        }
        if (material.contains(":")) {
            material = material.split(":", 2)[1];
        }
        String path = material.toLowerCase(Locale.ROOT).replace(' ', '_');
        if (path.startsWith("textures/")) {
            return "minecraft:" + normalizeAssetPath(path, "textures/block/stone.png");
        }
        if (path.endsWith(".png")) {
            return "minecraft:" + normalizeAssetPath(path, "textures/block/stone.png");
        }
        return "minecraft:textures/block/" + path + ".png";
    }

    private String normalizeBackgroundValue(String value) {
        String background = value == null ? "" : value.trim();
        if (background.isBlank()) {
            return "minecraft:textures/gui/advancements/backgrounds/stone.png";
        }
        if (!background.contains(":") && !background.contains("/") && !background.endsWith(".png")) {
            return materialToBackgroundTexture(background);
        }
        if (background.startsWith("minecraft:") && !background.substring("minecraft:".length()).contains("/") && !background.endsWith(".png")) {
            return materialToBackgroundTexture(background);
        }
        if (background.contains(":")) {
            String[] parts = background.split(":", 2);
            return parts[0] + ":" + normalizeAssetPath(parts[1], "textures/gui/advancements/backgrounds/stone.png");
        }
        return "minecraft:" + normalizeAssetPath(background, "textures/gui/advancements/backgrounds/stone.png");
    }

    private MinecraftAssetReference assetReference(String value, String fallbackPath) {
        String asset = value == null ? "" : value.trim();
        if (asset.isBlank()) {
            return MinecraftAssetReference.of("minecraft", fallbackPath);
        }
        if (asset.contains(":")) {
            String[] parts = asset.split(":", 2);
            return MinecraftAssetReference.of(parts[0], normalizeAssetPath(parts[1], fallbackPath));
        }
        return MinecraftAssetReference.of("minecraft", normalizeAssetPath(asset, fallbackPath));
    }

    private String normalizeAssetPath(String path, String fallbackPath) {
        if (path == null || path.isBlank()) {
            return fallbackPath;
        }
        String clean = path.replace('\\', '/');
        if (clean.startsWith("gui/") || clean.startsWith("block/")) {
            clean = "textures/" + clean;
        } else if (!clean.startsWith("textures/")) {
            clean = "textures/gui/advancements/backgrounds/" + clean;
        }
        if (!clean.endsWith(".png")) {
            clean += ".png";
        }
        return clean;
    }

    private boolean hidden(JsonObject node) {
        JsonObject display = optionalObject(node, "display");
        return bool(display, "hidden", false);
    }

    private String title(String id, JsonObject node) {
        JsonObject display = optionalObject(node, "display");
        String title = text(display, "title");
        return title.isBlank() ? id : title;
    }

    private JsonObject object(JsonObject value, String key) {
        if (!value.has(key) || !value.get(key).isJsonObject()) {
            value.add(key, new JsonObject());
        }
        return value.getAsJsonObject(key);
    }

    private JsonObject optionalObject(JsonObject value, String key) {
        return value != null && value.has(key) && value.get(key).isJsonObject() ? value.getAsJsonObject(key) : null;
    }

    private void removeIfEmpty(JsonObject value, String key) {
        JsonObject object = optionalObject(value, key);
        if (object != null && object.size() == 0) {
            value.remove(key);
        }
    }

    private String text(JsonObject value, String key) {
        return value != null && value.has(key) && !value.get(key).isJsonNull() ? value.get(key).getAsString() : "";
    }

}
