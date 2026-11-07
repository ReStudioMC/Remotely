package redxax.oxy.remotely.flow.ui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.data.flow.OptionCatalogItem;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.flow.data.FlowDataType;
import redxax.oxy.remotely.flow.data.FlowGraph;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.studio.ReSyncStudioPanelState;
import redxax.oxy.remotely.flow.ui.studio.StudioScreen;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.restudio.Remodel.math.Matrix4f;
import redxax.restudio.Remodel.minecraft.MinecraftGameEntities;
import redxax.restudio.Remodel.minecraft.MinecraftGizmo;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftTransform;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import restudio.rebase.ui.widgets.MinecraftViewportWidget;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.text.rich.GameAssetSprites;
import restudio.rescreen.text.rich.RichSprites;
import restudio.rescreen.text.rich.RichStyle;
import restudio.rescreen.text.rich.RichText;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.collaboration.CollaborationAnchor;
import restudio.rescreen.ui.collaboration.CollaborationParticipantState;
import restudio.rescreen.ui.collaboration.CollaborationPresentation;
import restudio.rescreen.ui.rescreen.ScreenSelection;
import restudio.rescreen.ui.text.EditableTarget;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ColorPickerWidget;
import restudio.rescreen.ui.widgets.CompactBindingWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TabSwitchWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.hologram.HologramAnimation;
import restudio.resync.hologram.HologramDefinition.Line;
import restudio.resync.hologram.HologramDefinition.Section;
import restudio.resync.hologram.HologramDefinition;
import restudio.resync.hologram.HologramExample;
import restudio.resync.hologram.HologramGlyphMotion;
import restudio.resync.hologram.HologramPages;
import restudio.resync.hologram.HologramPose;
import restudio.resync.hologram.HologramText;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class HologramDesignerScreen extends FocusedJsonResourceDesignerScreen implements CollaborationParticipantState, CollaborationAnchor {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final List<String> CLICK_MODES = List.of("None", "Run Flow", "Run Function", "Run Command", "Open Menu", "Open Trade", "Open Dialog", "Custom Event");
    private static final Pattern TEXT_RESOURCE = Pattern.compile("%resync_(animation|text)[:_]([^%]+)%", Pattern.CASE_INSENSITIVE);
    private final EntityPreviewWidget subject = new EntityPreviewWidget();
    private final MinecraftScene scene = new MinecraftScene();
    private final MinecraftViewportWidget viewport = new MinecraftViewportWidget(scene);
    private record ClickDraft(String owner, String button) { }
    private final Map<ClickDraft, JsonObject> clickDrafts = new HashMap<>();
    private final HologramGlyphPreview glyphPreview = new HologramGlyphPreview();
    private Set<String> spatialKeys = Set.of();
    private Map<String, Set<Integer>> glyphRequest = Map.of();
    private MinecraftScene.FontMetrics glyphMetrics;
    private long contentVersion, glyphContentVersion = Long.MIN_VALUE;
    private Set<String> gizmoIds = Set.of();
    private final Map<String, MinecraftScene.Content> contents = new HashMap<>();
    private final Map<String, MinecraftScene.Node> nodes = new HashMap<>();
    private final Map<String, Long> nodeVersions = new HashMap<>();
    private final Map<String, String> liveText = new HashMap<>();
    private final Map<String, String> renderedTexts = new HashMap<>();
    private final Map<String, AnimatedWidget> viewportButtons = new LinkedHashMap<>();
    private final List<AnimatedWidget> visibleButtons = new ArrayList<>();
    private final List<AnimatedWidget> selectionButtons = new ArrayList<>();
    private final Map<String, TextAreaWidget> textInputs = new LinkedHashMap<>();
    private final Map<String, DropDownWidget<String>> navigationInputs = new LinkedHashMap<>();
    private final Map<String, TextInputWidget> vectorInputs = new LinkedHashMap<>();
    private final MinecraftGizmo gizmo = viewport.gizmo();
    private final TabSwitchWidget propertyTabs;
    private final HologramTimeline timeline;
    private HologramDefinition.Transform dragPose;
    private HologramDefinition.Transform poseValue = HologramDefinition.Transform.IDENTITY;
    private HologramDefinition.TextAnimation textAnimationValue = HologramDefinition.TextAnimation.NONE;
    private long poseStamp = Long.MIN_VALUE, textAnimationStamp = Long.MIN_VALUE, gizmoStamp = Long.MIN_VALUE, gizmoPoseVersion = Long.MIN_VALUE;
    private String posePath = "", textAnimationPath = "", gizmoSelection = "", gizmoTool = "";
    private MinecraftScene.Camera gizmoCamera;
    private HologramDefinition.Transform dragCurrent;
    private long dragVersion;
    private boolean frameCamera = true;
    private AnimatedButton textResourceButton;
    private boolean syncingFields;
    private HologramPose poses;
    private HologramPages pages;
    private final Map<String, HologramPages.State> pageStates = new HashMap<>();
    private String gizmoError = "";
    private Set<String> selectedIds = Set.of();
    private final Map<String, HologramDefinition.Transform> dragStarts = new LinkedHashMap<>();
    private final Map<String, HologramDefinition.Transform> dragValues = new LinkedHashMap<>();
    private final Map<String, MinecraftTransform.Edit> dragEdits = new LinkedHashMap<>();
    private boolean pageEditor;
    private String pageChoice = "";
    private final DropDownWidget<String> previewPages;
    private ToggleWidget automaticPages;
    private TextInputWidget pageHoldInput;
    private TextInputWidget pageTransitionInput;
    private DropDownWidget<String> pageTransitionSelector;
    private boolean syncingPagePreview;
    private List<HologramDefinition.Page> previewPageDefinitions = List.of();
    private String previewPageMode = "";
    private List<String> previewPageOptions = List.of();
    private List<String> pagePreviewItems = List.of();
    private String pagePreviewSelected = "";
    private String pagePreviewRestore = "";
    private int placementIndex = -1;
    private String placementChoice = "";
    private boolean saveFonts;
    private long saveFontVersion;
    private String fontCaptureError = "";
    private final Map<String, AnimatedButton> colorButtons = new LinkedHashMap<>();
    private String inspectorKey = "";
    private String selection = "global";
    private String propertyGroup = "content";
    private String transformKind = "translation";
    private HologramDefinition.Animation animationValue = HologramDefinition.Animation.NONE;
    private HologramAnimation animationPreset = HologramAnimation.NONE;
    private long animationStamp = Long.MIN_VALUE;
    private String animationPath = "";
    private boolean showPlayer = true;
    private boolean playing;
    private boolean startPlayback = true;
    private double clock;
    private double pageClock;
    private long lastTime;
    private long spriteVersion = Long.MIN_VALUE;
    private record TextLine(String key, String text, HologramDefinition.TextAnimation animation) {}
    private List<TextLine> previewTextLines = List.of();
    private String previewReference = "";
    private long textPreviewVersion;
    private List<String> previewTextKeys = List.of();
    private String previewText = "";
    private String previewSeparator = "";
    private String previewOptions = "";
    private long previewRequest;
    private boolean previewPending;
    private Runnable previewCancel = () -> { };
    private long previewRequestedAt;
    private long textVersion;
    private long appliedTextVersion = Long.MIN_VALUE;
    private boolean disposed;
    private MinecraftScene.Node body;
    private MinecraftRenderEntity bodyEntity;
    private int viewportX, viewportY, viewportWidth, viewportHeight;
    private int timelineY;
    private String sectionId = "";
    private String lineId = "";
    private long previewVersion = Long.MIN_VALUE;
    private long itemVersion = Long.MIN_VALUE;
    private long packVersion = Long.MIN_VALUE;
    private HologramDefinition preview;
    private String error = "";
    private final String playerName;
    private record ViewState(Set<String> selected, String primary, boolean pageEditor, String page, String placement,
                             String group, String tool, boolean player, boolean threeDimensions, MinecraftScene.Camera camera,
                             boolean playing, long revision, long tick, long pageTick, HologramPages.Playback pages,
                             Map<String, HologramDefinition.Transform> starts, Map<String, HologramDefinition.Transform> poses) { }
    private record Peer(JsonObject source, int color, Set<String> selected, Map<String, HologramDefinition.Transform> starts,
                        Map<String, HologramDefinition.Transform> poses, HologramPages.Playback pages) { }
    private final Map<String, Peer> peers = new LinkedHashMap<>();
    private ViewState publishedView;
    private JsonObject publishedState;
    private HologramPages.Playback publishedPages;
    private JsonObject publishedPageState;
    private JsonObject followedState;
    private String followedSession = "";
    private long followedVersion = Long.MIN_VALUE;
    private long peerVersion;
    private long previewPeerVersion = Long.MIN_VALUE;
    private long previewPoseVersion = Long.MIN_VALUE;
    private Map<String, HologramDefinition.Transform> previewDrag = Map.of();
    private Map<String, HologramDefinition.Transform> previewPoses = Map.of();

    public HologramDesignerScreen(StudioScreen owner, String resourceId, JsonObject resource, String serverId, Object parent) {
        super(owner, ReSyncResourceDragPayload.HOLOGRAM_DEFINITION, resourceId, resource, serverId, parent);
        playerName = "Steve";
        subject.setSkinName("");
        subject.setEntity(MinecraftGameEntities.of("minecraft:player", "Steve", "minecraft:entity/player/wide/steve", false));
        scene.orthographic(true);
        scene.gizmo(gizmo);
        viewport.onSelection(this::applySelection);
        viewport.setDelegate(new MinecraftViewportWidget.Delegate() {
            @Override public boolean begin(MinecraftGizmo.Tool tool) {
                if (disposed || preview == null || resourceDraft.isFrozen()) return false;
                beginDrag();
                return !dragEdits.isEmpty();
            }
            @Override public void drag(MinecraftGizmo.Delta delta, boolean snap) { applyGizmo(delta, snap); }
            @Override public void finish(boolean commit) { finishDrag(commit); refreshResourcePanelFields(); }
            @Override public boolean shortcut(ReKeyEvent event) { return viewportShortcut(event); }
        });
        propertyTabs = new TabSwitchWidget.Builder().options(List.of("Properties", "Animation", "Interaction")).size(240, 18).entranceAnimation(false)
            .onChange((Integer index) -> { propertyGroup = List.of("content", "animation", "interaction").get(index); reloadFields(); }).build();
        for (String name : List.of("move", "rotate", "scale")) {
            String tool = name.equals("move") ? "translation" : name.equals("rotate") ? "rotation" : "scale";
            String hint = Character.toUpperCase(name.charAt(0)) + name.substring(1) + " (" + Character.toUpperCase(name.charAt(0)) + ")";
            viewportButtons.put(name, new IconButton.Builder().imagePath(name + ".png").hint(hint).centered(true).iconSize(16).size(18, 18).entranceAnimation(false)
                .onClick(() -> { finishDrag(true); transformKind = tool; FrameSchedule.request(); }).build());
        }
        timeline = new HologramTimeline(new HologramTimeline.Listener() {
            @Override public void seek(int tick) {
                clock = tick; pageClock = tick; playing = false;
                if (pages != null && !preview.pages().isEmpty()) {
                    if (pages.automatic()) { pages.restore(preview.pages().getFirst().id(), true, 0); pages.update(pageClock); }
                    else pages.restore(pages.targetPageId(), false, pageClock);
                }
            }
            @Override public void togglePlayback() { playing = !playing; }
        });
        subject.setPlayerEffects(List.of());
        subject.setPreviewPadding(0);
        ItemOptionCatalog.ensureLoaded(serverId);
        headerButtons().add(headerButton("text.png", "Add Text", () -> action("text")));
        headerButtons().add(headerButton("item.png", "Add Item", () -> action("item")));
        headerButtons().add(headerButton("block.png", "Add Block", () -> action("block")));
        headerButtons().add(headerButton("folder.png", "Add Section", () -> action("section")));
        headerButtons().add(headerButton("copy.png", "Examples", this::showExamples));
        headerButtons().add(headerButton("layout.png", "Pages", this::openPages));
        headerButtons().add(headerButton("map.png", "World Placements", () -> { pageEditor = false; select("", ""); }));
        headerButtons().add(headerButton("settings.png", "Hologram Settings", () -> action("settings")));
        previewPages = new DropDownWidget.Builder<String>(List.of()).displayFunction(value -> value).hint("Preview Page").size(120, 18).entranceAnimation(false)
            .onSelectionChanged(value -> { if (!syncingPagePreview && value != null && !value.isBlank()) previewPage(value); }).build();
        viewportButtons.put("pagePrevious", new IconButton.Builder().imagePath("goback.png").hint("Preview Previous Page").centered(true).iconSize(16).size(18, 18).entranceAnimation(false).onClick(() -> previewStep(-1)).build());
        viewportButtons.put("pageNext", new IconButton.Builder().imagePath("goforward.png").hint("Preview Next Page").centered(true).iconSize(16).size(18, 18).entranceAnimation(false).onClick(() -> previewStep(1)).build());
        viewportButtons.put("play", new IconButton.Builder().imagePath("start.png").hint("Play Or Pause").iconSize(16).size(18, 18).entranceAnimation(false).onClick(() -> action("play")).build());
        viewportButtons.put("anchor", new IconButton.Builder().imagePath("steve.png").hint("Switch Steve And World").iconSize(16).size(18, 18).entranceAnimation(false).onClick(() -> action("anchor")).build());
        viewportButtons.put("view", new AnimatedButton.Builder().label("2D").hint("Switch 2D And 3D").size(28, 18).entranceAnimation(false).onClick(() -> action("view")).build());
        viewportButtons.put("pageAdd", new IconButton.Builder().imagePath("add.png").hint("Add Page").centered(true).iconSize(16).size(18, 18).entranceAnimation(false).onClick(() -> editPage(false)).build());
        viewportButtons.put("pageRemove", new IconButton.Builder().imagePath("delete.png").hint("Remove Page").centered(true).iconSize(16).size(18, 18).entranceAnimation(false).onClick(() -> editPage(true)).build());
        for (String id : List.of("up", "down", "delete", "reset")) {
            String icon = id.equals("reset") ? "refresh.png" : id + ".png";
            String hint = id.equals("reset") ? "Reset View" : Character.toUpperCase(id.charAt(0)) + id.substring(1);
            viewportButtons.put(id, new IconButton.Builder().imagePath(icon).hint(hint).centered(true).iconSize(16).size(18, 18).entranceAnimation(false)
                .onClick(() -> action(id)).build());
        }
        if (!sections().isEmpty()) {
            sectionId = sections().get(0).getAsJsonObject().get("id").getAsString();
            lineId = lines().get(0).getAsJsonObject().get("id").getAsString();
            selection = "line";
            updateSelection(Set.of(sectionId + '/' + lineId));
        }
        viewport.setCollaborationKey("hologram:viewport");
        timeline.setCollaborationKey("hologram:timeline");
        previewPages.setCollaborationKey("hologram:previewPages");
        viewportButtons.forEach((key, button) -> button.setCollaborationKey("hologram:" + key));
    }

    @Override
    public String collaborationScope() {
        String target = pageEditor ? "pages:" + pageChoice : selection.equals("global") ? "settings:" + placementIdentity() : String.join(",", selectedIds.stream().sorted().toList());
        return "hologram:" + target + ':' + propertyGroup;
    }

    @Override
    public String collaborationScopeKey() {
        return "hologram:objectPick";
    }

    @Override
    public Map<String, Widget> collaborationContainers() {
        Map<String, Widget> result = new LinkedHashMap<>(super.collaborationContainers());
        result.put("hologram:viewport", viewport);
        result.put("hologram:timeline", timeline);
        for (AnimatedWidget button : visibleButtons) result.put(button.getCollaborationKey(), button);
        return Map.copyOf(result);
    }

    private String placementIdentity() {
        return placementChoice;
    }

    private void selectPlacement(int index) {
        JsonArray placements = placementArray();
        placementIndex = index >= 0 && index < placements.size() ? index : -1;
        placementChoice = placementIndex < 0 ? "" : FlowJson.string(placements.get(placementIndex).getAsJsonObject(), "id", "");
    }

    private void restorePlacement() {
        placementIndex = -1;
        for (int index = 0; index < placementArray().size(); index++) {
            if (placementChoice.equals(FlowJson.string(placementArray().get(index).getAsJsonObject(), "id", ""))) placementIndex = index;
        }
        if (placementIndex < 0) placementChoice = "";
    }

    @Override
    public JsonObject collaborationParticipantState() {
        if (disposed || !followedSession.isEmpty()) return null;
        ViewState value = new ViewState(Set.copyOf(selectedIds), viewport.primarySelection(), pageEditor, pageChoice, placementIdentity(),
            propertyGroup, transformKind, showPlayer, viewport.threeDimensions(), viewport.targetCamera(), playing, collaborationEditVersion(),
            playing ? 0 : Math.round(clock), playing ? 0 : Math.round(pageClock), pages == null ? null : pages.playback(),
            Map.copyOf(dragStarts), Map.copyOf(dragValues));
        if (value.equals(publishedView)) return publishedState;
        JsonObject state = new JsonObject();
        state.addProperty("kind", "hologram");
        JsonArray selected = new JsonArray();
        value.selected().stream().sorted().forEach(selected::add);
        state.add("selected", selected);
        state.addProperty("primary", value.primary());
        state.addProperty("pageEditor", value.pageEditor());
        state.addProperty("page", value.page());
        state.addProperty("placement", value.placement());
        state.addProperty("group", value.group());
        state.addProperty("tool", value.tool());
        state.addProperty("player", value.player());
        state.addProperty("threeDimensions", value.threeDimensions());
        MinecraftScene.Camera view = value.camera();
        JsonArray camera = new JsonArray();
        for (float part : new float[]{view.yaw(), view.pitch(), view.distance(), view.x(), view.y(), view.z(), view.fov()}) camera.add(part);
        state.add("camera", camera);
        state.addProperty("playing", value.playing());
        state.addProperty("tick", Math.round(clock));
        state.addProperty("pageTick", Math.round(pageClock));
        state.addProperty("sampledAt", System.currentTimeMillis());
        if (value.pages() != null) state.add("pagePlayback", pagePlayback(value.pages()));
        JsonObject starts = new JsonObject(), poses = new JsonObject();
        value.starts().forEach((id, pose) -> starts.add(id, poseJson(pose)));
        value.poses().forEach((id, pose) -> poses.add(id, poseJson(pose)));
        state.add("starts", starts);
        state.add("poses", poses);
        publishedView = value;
        publishedState = state;
        return state;
    }

    @Override
    public void applyParticipantStates(List<CollaborationPresentation.Participant> remotes) {
        if (disposed) return;
        Set<String> active = new LinkedHashSet<>();
        for (CollaborationPresentation.Participant remote : remotes) {
            if (!remote.available() || remote.state() == null || !"hologram".equals(FlowJson.string(remote.state(), "kind", ""))) continue;
            active.add(remote.id());
            Peer previous = peers.get(remote.id());
            if (previous != null && previous.color() == remote.color() && previous.source().equals(remote.state())) continue;
            try {
                Set<String> selected = new LinkedHashSet<>(FlowJson.stringList(remote.state(), "selected"));
                if (selected.size() > 80) { peers.remove(remote.id()); peerVersion++; continue; }
                Map<String, HologramDefinition.Transform> starts = previous != null && Objects.equals(previous.source().get("starts"), remote.state().get("starts"))
                    ? previous.starts() : remotePoses(remote.state(), "starts");
                Map<String, HologramDefinition.Transform> poses = previous != null && Objects.equals(previous.source().get("poses"), remote.state().get("poses"))
                    ? previous.poses() : remotePoses(remote.state(), "poses");
                HologramPages.Playback pagePlayback = previous != null && Objects.equals(previous.source().get("pagePlayback"), remote.state().get("pagePlayback"))
                    ? previous.pages() : readPagePlayback(remote.state());
                peers.put(remote.id(), new Peer(remote.state(), remote.color(), Set.copyOf(selected), starts, poses, pagePlayback));
                if (previous == null || !previous.starts().equals(starts) || !previous.poses().equals(poses)) peerVersion++;
            } catch (RuntimeException invalid) { if (peers.remove(remote.id()) != null) peerVersion++; }
        }
        if (peers.keySet().retainAll(active)) peerVersion++;
    }

    private Map<String, HologramDefinition.Transform> remotePoses(JsonObject state, String field) {
        JsonObject values = FlowJson.object(state, field);
        if (values == null) return Map.of();
        if (values.size() > 80) throw new IllegalArgumentException("Too Many Object Previews");
        Map<String, HologramDefinition.Transform> result = new LinkedHashMap<>();
        values.entrySet().forEach(entry -> result.put(entry.getKey(), readPose(entry.getValue().getAsJsonObject())));
        return Map.copyOf(result);
    }

    private JsonObject pagePlayback(HologramPages.Playback value) {
        if (value.equals(publishedPages)) return publishedPageState;
        JsonObject result = new JsonObject();
        JsonArray ids = new JsonArray();
        value.pages().forEach(ids::add);
        result.add("pages", ids);
        result.addProperty("automatic", value.automatic());
        result.addProperty("page", value.page());
        result.addProperty("next", value.next());
        result.addProperty("cyclePage", value.cyclePage());
        result.addProperty("cycleStart", value.cycleStart());
        result.addProperty("switchStart", value.switchStart());
        result.addProperty("switchDuration", value.switchDuration());
        result.addProperty("switchStyle", value.switchStyle());
        for (String field : List.of("departing", "destinations")) {
            JsonArray states = new JsonArray();
            for (HologramPages.State state : field.equals("departing") ? value.departing() : value.destinations()) {
                JsonObject entry = new JsonObject();
                entry.addProperty("opacity", state.opacity());
                entry.addProperty("active", state.active());
                entry.add("transform", poseJson(state.transform()));
                states.add(entry);
            }
            result.add(field, states);
        }
        publishedPages = value;
        publishedPageState = result;
        return result;
    }

    private HologramPages.Playback readPagePlayback(JsonObject state) {
        JsonObject value = FlowJson.object(state, "pagePlayback");
        if (value == null) return null;
        List<String> ids = FlowJson.stringList(value, "pages");
        if (ids.size() > 16) throw new IllegalArgumentException("Too Many Preview Pages");
        List<List<HologramPages.State>> states = new ArrayList<>();
        for (String field : List.of("departing", "destinations")) {
            JsonArray entries = FlowJson.array(value, field);
            if (entries.size() > 16) throw new IllegalArgumentException("Too Many Page Previews");
            List<HologramPages.State> decoded = new ArrayList<>();
            for (JsonElement entry : entries) {
                JsonObject item = entry.getAsJsonObject();
                decoded.add(new HologramPages.State(FlowJson.decimal(item, "opacity", 0), readPose(item.getAsJsonObject("transform")), FlowJson.bool(item, "active", false)));
            }
            states.add(decoded);
        }
        return new HologramPages.Playback(ids, FlowJson.bool(value, "automatic", false), FlowJson.integer(value, "page", -1),
            FlowJson.integer(value, "next", -1), FlowJson.integer(value, "cyclePage", 0), FlowJson.decimal(value, "cycleStart", 0),
            FlowJson.decimal(value, "switchStart", 0), FlowJson.decimal(value, "switchDuration", 0), FlowJson.string(value, "switchStyle", "none"), states.get(0), states.get(1));
    }

    private void followPeer() {
        FlowManager manager = FlowManager.getInstance();
        ReSyncFlowClient source = manager == null ? null : manager.existingFlowClient(serverId);
        String session = manager == null || manager.getClient() == null || manager.getClient().collaboration() == null ? ""
            : manager.getClient().collaboration().followingReSyncSession(source);
        Peer peer = peers.get(session);
        if (peer == null) { followedSession = ""; followedState = null; return; }
        if (session.equals(followedSession) && peer.source().equals(followedState) && followedVersion == collaborationEditVersion()) return;
        refreshPreview();
        if (preview == null) return;
        JsonObject state = peer.source();
        followedSession = session;
        followedState = state;
        followedVersion = collaborationEditVersion();
        if (peer.pages() != null && !peer.pages().pages().equals(previewPageOptions)) return;
        try {
            JsonArray camera = state.getAsJsonArray("camera");
            if (camera == null || camera.size() != 7) return;
            MinecraftScene.Camera view = new MinecraftScene.Camera(camera.get(0).getAsFloat(), camera.get(1).getAsFloat(), camera.get(2).getAsFloat(),
                camera.get(3).getAsFloat(), camera.get(4).getAsFloat(), camera.get(5).getAsFloat(), camera.get(6).getAsFloat());
            applySelection(peer.selected(), FlowJson.string(state, "primary", ""), false);
            pageEditor = FlowJson.bool(state, "pageEditor", false);
            pageChoice = FlowJson.string(state, "page", "");
            propertyGroup = FlowJson.string(state, "group", "content");
            if (!List.of("content", "animation", "interaction").contains(propertyGroup)) propertyGroup = "content";
            String tool = FlowJson.string(state, "tool", "translation");
            if (List.of("translation", "rotation", "scale").contains(tool)) transformKind = tool;
            placementChoice = FlowJson.string(state, "placement", "");
            restorePlacement();
            boolean player = FlowJson.bool(state, "player", true);
            if (showPlayer != player) { showPlayer = player; previewVersion = Long.MIN_VALUE; }
            viewport.setThreeDimensions(FlowJson.bool(state, "threeDimensions", false));
            viewport.setCamera(view);
            frameCamera = false;
            long now = System.currentTimeMillis();
            boolean playback = FlowJson.bool(state, "playing", false);
            double elapsed = playback ? Math.clamp(now - FlowJson.longValue(state, "sampledAt", now), 0L, 86_400_000L) / 50.0 : 0;
            clock = Math.clamp(FlowJson.longValue(state, "tick", 0), 0L, 1_000_000_000L) + elapsed;
            pageClock = Math.clamp(FlowJson.longValue(state, "pageTick", 0), 0L, 1_000_000_000L) + elapsed;
            lastTime = now;
            refreshPreview();
            playing = playback;
            if (pages != null && peer.pages() != null) pages.restore(peer.pages(), pageClock);
            reloadFields();
            followedSession = session;
            followedState = state;
            followedVersion = collaborationEditVersion();
        } catch (RuntimeException invalid) { }
    }

    @Override
    public JsonObject collaborationAnchor(int mouseX, int mouseY) {
        if (!inside(mouseX, mouseY, viewportX, viewportY, viewportWidth, viewportHeight)) return null;
        JsonObject anchor = new JsonObject();
        anchor.addProperty("space", "hologram");
        anchor.addProperty("x", (mouseX - viewportX) / (double) viewportWidth);
        anchor.addProperty("y", (mouseY - viewportY) / (double) viewportHeight);
        return anchor;
    }

    @Override
    public CollaborationPresentation.Pointer collaborationAnchorPosition(JsonObject anchor) {
        if (!"hologram".equals(FlowJson.string(anchor, "space", "")) || viewportWidth <= 0 || viewportHeight <= 0) return null;
        double x = FlowJson.decimal(anchor, "x", Double.NaN), y = FlowJson.decimal(anchor, "y", Double.NaN);
        return Double.isFinite(x) && Double.isFinite(y) && x >= 0 && x <= 1 && y >= 0 && y <= 1
            ? new CollaborationPresentation.Pointer(viewportX + (int) Math.round(x * viewportWidth), viewportY + (int) Math.round(y * viewportHeight)) : null;
    }

    @Override
    protected AnimatedWidget fieldRow(String field, int width) {
        AnimatedWidget row = super.fieldRow(field, width);
        ReSyncStudioPanelState.identify(row, "hologram:" + field);
        return row;
    }

    private Map<String, HologramDefinition.Transform> previewPoses() {
        long version = collaborationEditVersion();
        if (previewPeerVersion == peerVersion && previewPoseVersion == version && previewDrag.equals(dragValues)) return previewPoses;
        Map<String, HologramDefinition.Transform> values = new LinkedHashMap<>();
        for (Peer peer : peers.values()) peer.poses().forEach((id, pose) -> {
            String path = pathFor(id);
            if (path.isEmpty()) return;
            JsonElement current = jsonPathElement(path + ".transform");
            if (current != null && current.isJsonObject() && readPose(current.getAsJsonObject()).equals(peer.starts().get(id))) values.put(id, pose);
        });
        values.putAll(dragValues);
        previewPoses = Map.copyOf(values);
        previewDrag = Map.copyOf(dragValues);
        previewPeerVersion = peerVersion;
        previewPoseVersion = version;
        return previewPoses;
    }

    private void drawPeerSelections(IDrawContext context) {
        if (peers.isEmpty()) return;
        context.pushScissorState();
        try {
            context.enableScissor(viewportX, viewportY, viewportX + viewportWidth, viewportY + viewportHeight);
            for (MinecraftScene.Pick pick : scene.picks()) {
                if (!Float.isFinite(pick.left()) || !Float.isFinite(pick.top()) || !Float.isFinite(pick.right()) || !Float.isFinite(pick.bottom())) continue;
                int split = pick.id().indexOf('/');
                String section = split < 0 ? "" : pick.id().substring(0, split + 1);
                int offset = 1;
                for (Peer peer : peers.values()) {
                    if (!peer.selected().contains(pick.id()) && !peer.selected().contains(section)) continue;
                    int color = 0xFF000000 | peer.color() & 0xFFFFFF;
                    ScreenSelection.drawBox(context, viewportX + pick.left() - offset, viewportY + pick.top() - offset,
                        viewportX + pick.right() + offset, viewportY + pick.bottom() + offset, color & 0xFFFFFF | 0x18000000, color);
                    offset += 2;
                }
            }
        } finally { context.popScissorState(); }
    }

    private void showExamples() {
        PopupWidget.Builder builder = new PopupWidget.Builder("Hologram Examples").width(280).setResizable(false);
        PopupWidget[] popup = new PopupWidget[1];
        for (HologramExample example : HologramExample.values()) {
            builder.addRow("", new AnimatedButton.Builder().label(example.label()).size(240, 18).entranceAnimation(false)
                .onClick(() -> { popup[0].hide(); addExample(example); }).build());
        }
        popup[0] = builder.build();
        hostScreen().addDrawableChild(popup[0]);
        popup[0].show();
    }

    private void addExample(HologramExample example) {
        if (disposed || deferResourceMutation(() -> addExample(example))) return;
        int total = sections().asList().stream().mapToInt(value -> value.getAsJsonObject().getAsJsonArray("lines").size()).sum();
        String name = example.name().toLowerCase(Locale.ROOT);
        String unique = name;
        int suffix = 2;
        while (containsId(sections(), unique)) unique = name + '_' + suffix++;
        Section section = example.section(unique);
        if (sections().size() >= 16 || total + section.lines().size() > 64) {
            new Notification("Hologram Full", "Use Up To 16 Sections And 64 Objects", Notification.Type.WARN);
            return;
        }
        captureResourceSnapshot();
        JsonArray next = sections().deepCopy();
        next.add(JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(section))));
        putJsonPathElement("sections", next);
        String target = addPage();
        if (!target.isEmpty()) assignSectionPage(unique, target);
        previewVersion = Long.MIN_VALUE;
        propertyGroup = "content";
        frameCamera = true;
        select(unique, section.lines().getFirst().id());
    }

    private String linkedTextResource() {
        if (!selection.equals("line")) return "";
        var match = TEXT_RESOURCE.matcher(jsonPathText(linePath() + ".text"));
        return match.matches() ? match.group(2) : "";
    }

    private String textResourceLabel() {
        String target = linkedTextResource();
        FlowManager manager = FlowManager.getInstance();
        return target.isBlank() || manager == null ? "Link Existing Text" : manager.projectResourceName(serverId, ReSyncResourceType.TEXT_TEMPLATE, target).orElse(target);
    }

    private void showTextResources() {
        if (!selection.equals("line")) return;
        String section = sectionId;
        String line = lineId;
        long lifecycle = collaborationLifecycle();
        PopupWidget.Builder builder = new PopupWidget.Builder("Text Resources").width(320).setResizable(true);
        PopupWidget[] popup = new PopupWidget[1];
        FlowManager manager = FlowManager.getInstance();
        if (manager != null) for (var entry : manager.getProjectResources(serverId)) {
            if (!ReSyncResourceDragPayload.TEXT_TEMPLATE.equals(entry.getType())) continue;
            String target = entry.getId();
            builder.addRow("", new AnimatedButton.Builder().label(entry.getDisplayName()).size(280, 18).entranceAnimation(false)
                .onClick(() -> {
                    JsonObject value = manager.getJsonResource(serverId, ReSyncResourceType.TEXT_TEMPLATE, target);
                    if (value == null) { new Notification("Text Unavailable", "Reconnect To Load This Text Resource", Notification.Type.WARN); return; }
                    boolean animated = value.has("kind") && "animation".equals(value.get("kind").getAsString());
                    popup[0].hide();
                    bindTextResource(section, line, target, animated, lifecycle);
                }).build());
        }
        popup[0] = builder.build();
        hostScreen().addDrawableChild(popup[0]);
        popup[0].show();
    }

    private void bindTextResource(String section, String line, String target, boolean animated, long lifecycle) {
        if (disposed || lifecycle != collaborationLifecycle() || deferResourceMutation(() -> bindTextResource(section, line, target, animated, lifecycle))) return;
        for (int sectionIndex = 0; sectionIndex < sections().size(); sectionIndex++) {
            JsonObject value = sections().get(sectionIndex).getAsJsonObject();
            if (!section.equals(value.get("id").getAsString())) continue;
            JsonArray lines = value.getAsJsonArray("lines");
            for (int lineIndex = 0; lineIndex < lines.size(); lineIndex++) {
                JsonObject object = lines.get(lineIndex).getAsJsonObject();
                if (!line.equals(object.get("id").getAsString())) continue;
                String projection = object.get("projection").getAsString();
                if (!projection.equals("text_display") && !projection.equals("entity_name")) return;
                putJsonText("sections." + sectionIndex + ".lines." + lineIndex + ".text", "%resync_" + (animated ? "animation:" : "text:") + target + '%');
                if (animated) { playing = true; clock = 0; }
                reloadFields();
                return;
            }
        }
    }

    private JsonArray sections() {
        return resource.has("sections") && resource.get("sections").isJsonArray() ? resource.getAsJsonArray("sections") : new JsonArray();
    }

    private JsonArray pageArray() {
        return resource.has("pages") && resource.get("pages").isJsonArray() ? resource.getAsJsonArray("pages") : new JsonArray();
    }

    private JsonElement pageSetting(String key) {
        JsonElement shared = null;
        for (JsonElement value : pageArray()) {
            JsonObject page = value.getAsJsonObject();
            JsonElement setting = page.has(key) ? page.get(key) : pageDefault(key);
            if (shared != null && !shared.equals(setting)) return null;
            shared = setting;
        }
        return shared == null ? pageDefault(key) : shared;
    }

    private JsonElement pageDefault(String key) {
        return key.equals("transition") ? new JsonPrimitive("depth") : new JsonPrimitive(key.equals("holdTicks") ? 100 : 16);
    }

    private void setPageSetting(String key, JsonElement setting) {
        JsonArray next = pageArray().deepCopy();
        for (JsonElement page : next) page.getAsJsonObject().add(key, setting.deepCopy());
        putJsonPathElement("pages", next);
    }

    private JsonArray placementArray() {
        return resource.has("placements") && resource.get("placements").isJsonArray() ? resource.getAsJsonArray("placements") : new JsonArray();
    }

    private int pageIndex() {
        for (int index = 0; index < pageArray().size(); index++) if (pageChoice.equals(pageArray().get(index).getAsJsonObject().get("id").getAsString())) return index;
        return -1;
    }

    private String sectionPage(String id) {
        for (JsonElement value : pageArray()) for (JsonElement member : value.getAsJsonObject().getAsJsonArray("sections")) {
            if (id.equals(member.getAsString())) return value.getAsJsonObject().get("id").getAsString();
        }
        return "$all";
    }

    private RowWidget actionsRow(int width, String first, Runnable add, String second, Runnable remove) {
        RowWidget row = new RowWidget.Builder().size(width, 18).padding(2).build();
        row.addWidget(new AnimatedButton.Builder().label(first).size((width - 4) / 2, 18).entranceAnimation(false).onClick(add).build());
        AnimatedButton button = new AnimatedButton.Builder().label(second).size((width - 4) / 2, 18).entranceAnimation(false).onClick(remove).build();
        button.active = placementIndex >= 0;
        row.addWidget(button);
        return row;
    }

    private void editPage(boolean remove) {
        if (deferResourceMutation(() -> editPage(remove))) return;
        if (remove && pageIndex() < 0 || !remove && pageArray().size() >= 16) return;
        finishDrag(true);
        captureResourceSnapshot();
        JsonArray next = pageArray().deepCopy();
        if (remove) {
            String removed = pageChoice;
            next.remove(pageIndex());
            rewritePageLinks(removed, "", next.isEmpty());
            pageChoice = next.isEmpty() ? "" : next.get(0).getAsJsonObject().get("id").getAsString();
        }
        else {
            String id = "page_1";
            for (int suffix = 2; containsId(next, id); suffix++) id = "page_" + suffix;
            List<String> members = next.isEmpty() ? sections().asList().stream().map(value -> value.getAsJsonObject().get("id").getAsString()).toList() : List.of();
            JsonElement interval = pageSetting("holdTicks"), duration = pageSetting("transitionTicks"), transition = pageSetting("transition");
            next.add(JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(new HologramDefinition.Page(id, members,
                interval == null ? 100 : interval.getAsInt(), duration == null ? 16 : duration.getAsInt(), transition == null ? "depth" : transition.getAsString())))));
            pageChoice = id;
        }
        putJsonPathElement("pages", next);
        pagePreviewRestore = pageChoice;
        reloadFields();
        FrameSchedule.request();
    }

    private void assignSectionPage(String section, String page) {
        JsonArray next = pageArray().deepCopy();
        for (JsonElement value : next) {
            JsonObject object = value.getAsJsonObject();
            JsonArray members = object.getAsJsonArray("sections");
            for (int index = members.size() - 1; index >= 0; index--) if (section.equals(members.get(index).getAsString())) members.remove(index);
            if (page.equals(object.get("id").getAsString())) members.add(section);
        }
        putJsonPathElement("pages", next);
    }

    private void openPages() {
        finishDrag(true);
        pageEditor = true;
        pageChoice = pages == null ? "" : pages.targetPageId();
        if (pageIndex() < 0) pageChoice = pageArray().isEmpty() ? "" : pageArray().get(0).getAsJsonObject().get("id").getAsString();
        reloadFields();
    }

    private String addPage() {
        if (pageArray().isEmpty()) return "";
        if (pageEditor && pageIndex() >= 0) return pageChoice;
        if (!selection.equals("global")) return sectionPage(sectionId);
        return pages == null ? "" : pages.targetPageId();
    }

    private void previewPage(String id) {
        if (pages == null || preview.pages().stream().noneMatch(page -> page.id().equals(id))) return;
        finishDrag(true);
        pages.switchTo(id, pageClock);
        if (pageEditor && !pageChoice.equals(id)) { pageChoice = id; reloadFields(); }
        playing = true;
        FrameSchedule.request();
    }

    private void previewStep(int direction) {
        if (pages == null || preview.pages().isEmpty()) return;
        int index = previewPageOptions.indexOf(pages.targetPageId());
        previewPage(previewPageOptions.get(Math.floorMod(index + direction, previewPageOptions.size())));
    }

    private void rewritePageLinks(String oldId, String replacement, boolean clear) {
        for (JsonElement value : sections()) {
            JsonObject section = value.getAsJsonObject();
            rewritePageLinks(section.getAsJsonObject("interaction"), oldId, replacement, clear);
            for (JsonElement line : section.getAsJsonArray("lines")) rewritePageLinks(line.getAsJsonObject().getAsJsonObject("interaction"), oldId, replacement, clear);
        }
    }

    private void rewritePageLinks(JsonObject interaction, String oldId, String replacement, boolean clear) {
        if (interaction == null) return;
        for (String key : List.of("leftPage", "rightPage")) if (interaction.has(key) && (clear || interaction.get(key).getAsString().equals(oldId))) {
            if (replacement.isEmpty()) interaction.remove(key); else interaction.addProperty(key, replacement);
        }
    }

    private boolean pageLinkField(String field) { return field.endsWith(".leftPage") || field.endsWith(".rightPage"); }

    private void editPlacement(boolean remove) {
        if (deferResourceMutation(() -> editPlacement(remove))) return;
        if (remove && placementIndex < 0 || !remove && placementArray().size() >= 128) return;
        captureResourceSnapshot();
        JsonArray next = placementArray().deepCopy();
        int selected = placementIndex;
        if (remove) { next.remove(placementIndex); selected = Math.min(placementIndex, next.size() - 1); }
        else {
            String id = "placement_1";
            for (int suffix = 2; containsId(next, id); suffix++) id = "placement_" + suffix;
            List<String> worlds = catalogOptions("server:minecraft:world").stream().filter(this::isRealOption).toList();
            JsonObject value = new JsonObject();
            value.addProperty("id", id); value.addProperty("world", worlds.isEmpty() ? "world" : worlds.getFirst());
            value.addProperty("x", 0); value.addProperty("y", 64); value.addProperty("z", 0); value.addProperty("yaw", 0); value.addProperty("pitch", 0);
            next.add(value); selected = next.size() - 1;
        }
        putJsonPathElement("placements", next);
        selectPlacement(selected);
        reloadFields();
    }

    private void showColor(String field) {
        String value = jsonPathText(field);
        boolean alpha = field.endsWith(".backgroundColor");
        int color;
        try { color = (int) Long.parseLong(value.substring(1), 16); if (!alpha) color |= 0xFF000000; }
        catch (RuntimeException invalid) { color = alpha ? 0x40000000 : 0xFFFFFFFF; }
        long lifecycle = collaborationLifecycle();
        ColorPickerWidget picker = new ColorPickerWidget(color, chosen -> {
            if (!disposed && lifecycle == collaborationLifecycle()) {
                putJsonText(field, String.format(Locale.ROOT, alpha ? "#%08X" : "#%06X", alpha ? chosen : chosen & 0xFFFFFF));
                refreshResourcePanelFields();
            }
        });
        hostScreen().addDrawableChild(picker);
        picker.show();
    }

    private int sectionIndex() {
        JsonArray sections = sections();
        for (int index = 0; index < sections.size(); index++) if (sections.get(index).getAsJsonObject().get("id").getAsString().equals(sectionId)) return index;
        return 0;
    }

    private JsonArray lines() {
        return sections().isEmpty() ? new JsonArray() : sections().get(sectionIndex()).getAsJsonObject().getAsJsonArray("lines");
    }

    private int lineIndex() {
        JsonArray lines = lines();
        for (int index = 0; index < lines.size(); index++) if (lines.get(index).getAsJsonObject().get("id").getAsString().equals(lineId)) return index;
        return 0;
    }

    private String sectionPath() {
        return "sections." + sectionIndex();
    }

    private String linePath() {
        return sectionPath() + ".lines." + lineIndex();
    }

    @Override
    protected List<String> editorFields() {
        repairSelection();
        List<String> fields = new ArrayList<>();
        fields.add("objectPick");
        if (pageEditor) {
            fields.add("pageMode");
            if (!pageArray().isEmpty()) fields.addAll(List.of("pageHold", "pageTransition", "pageTransitionTime"));
            int index = pageIndex();
            if (index >= 0) fields.add("pages." + index + ".id");
            return fields;
        }
        if (selection.equals("global") || sections().isEmpty()) {
            fields.addAll(List.of("permission", "priority", "offsetY", "viewRange", "refreshTicks", "placementPick", "placementActions"));
            JsonArray placements = placementArray();
            if (placementIndex >= placements.size()) restorePlacement();
            if (placementIndex >= 0) {
                String path = "placements." + placementIndex;
                fields.addAll(List.of(path + ".id", path + ".world", "placementPosition", path + ".yaw", path + ".pitch"));
            }
            return fields;
        }
        fields.add("propertyGroup");
        if (selectedIds.size() > 1) { fields.add("selectionSummary"); addPoseFields(fields); return fields; }
        String base = selectedPath();
        String projection = selection.equals("line") ? jsonPathText(base + ".projection") : "";
        switch (propertyGroup) {
            case "content" -> {
                fields.add(base + ".id");
                if (selection.equals("section") && !pageArray().isEmpty()) fields.add("sectionPage");
                if (selection.equals("line")) {
                    fields.add(base + ".projection");
                    if (projection.endsWith("display")) fields.add(base + ".style.billboard");
                    if (projection.equals("text_display") || projection.equals("entity_name")) {
                        fields.add(base + ".text");
                        fields.add("textPreset");
                        if (textAnimation().active()) fields.add(base + ".textAnimation.frameMillis");
                        if (textAnimation().mode().equals("scroll")) fields.add(base + ".textAnimation.width");
                        fields.add("textResource");
                    }
                    if (projection.startsWith("item_")) fields.add(base + ".item");
                    if (projection.equals("block_display")) fields.add(base + ".block");
                    if (projection.equals("item_display")) fields.add(base + ".style.itemTransform");
                }
                addPoseFields(fields);
                if (selection.equals("line")) {
                    if (!projection.equals("text_display") && !projection.equals("entity_name")) for (String field : List.of("glow", "glowColor")) fields.add(base + ".style." + field);
                    if (projection.equals("text_display")) for (String field : List.of("lineWidth", "alignment", "backgroundColor", "textShadow", "seeThrough")) fields.add(base + ".style." + field);
                }
            }
            case "animation" -> {
                fields.add("animationPreset");
                HologramAnimation preset = selectedPreset();
                if (preset != null && preset != HologramAnimation.NONE) fields.add("animationCycle");
            }
            case "interaction" -> {
                fields.add("clickContext");
                for (String field : List.of("permission", "playerOnly", "leftPage", "leftClick", "rightPage", "rightClick", "width", "height", "cooldownTicks")) fields.add(base + ".interaction." + field);
            }
            default -> throw new IllegalArgumentException("Unknown Hologram Properties");
        }
        return fields;
    }

    private void addPoseFields(List<String> fields) {
        fields.add("pose.translation");
        List<String> allowed = customSelectorOptions("transformKind");
        if (allowed.contains("rotation")) fields.add("pose.rotation");
        if (allowed.contains("scale")) fields.add("pose.scale");
    }

    private HologramDefinition.TextAnimation textAnimation() {
        String path = selectedPath();
        long stamp = collaborationEditVersion();
        if (textAnimationStamp != stamp || !path.equals(textAnimationPath)) {
            JsonElement value = jsonPathElement(path + ".textAnimation");
            textAnimationValue = HologramDefinition.textAnimation(value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject());
            textAnimationStamp = stamp; textAnimationPath = path;
        }
        return textAnimationValue;
    }

    private void applyTextPreset(String label) {
        if (deferResourceMutation(() -> applyTextPreset(label))) return;
        HologramText preset = Arrays.stream(HologramText.values()).filter(value -> value.label().equals(label)).findFirst().orElse(HologramText.NONE);
        captureResourceSnapshot();
        putJsonPathElement(selectedPath() + ".textAnimation", JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(preset.create()))));
        if (preset != HologramText.NONE) { playing = true; clock = 0; }
        reloadFields();
    }

    private HologramDefinition.Transform editedPose() {
        if (gizmo.active() && dragCurrent != null) return dragCurrent;
        String path = selectedPath();
        long stamp = collaborationEditVersion();
        if (poseStamp != stamp || !posePath.equals(path)) {
            poseValue = readPose(jsonPathElement(path + ".transform").getAsJsonObject());
            poseStamp = stamp; posePath = path;
        }
        return poseValue;
    }

    private String number(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private HologramDefinition.Transform readPose(JsonObject value) {
        List<HologramDefinition.Vector> parts = new ArrayList<>();
        for (String part : List.of("translation", "rotation", "scale")) {
            JsonObject vector = value.getAsJsonObject(part);
            parts.add(new HologramDefinition.Vector(vector.get("x").getAsDouble(), vector.get("y").getAsDouble(), vector.get("z").getAsDouble()));
        }
        return new HologramDefinition.Transform(parts.get(0), parts.get(1), parts.get(2));
    }

    private JsonObject poseJson(HologramDefinition.Transform value) {
        JsonObject result = new JsonObject();
        List<HologramDefinition.Vector> parts = List.of(value.translation(), value.rotation(), value.scale());
        int index = 0;
        for (String part : List.of("translation", "rotation", "scale")) {
            HologramDefinition.Vector vector = parts.get(index++);
            JsonObject object = new JsonObject();
            object.addProperty("x", vector.x()); object.addProperty("y", vector.y()); object.addProperty("z", vector.z());
            result.add(part, object);
        }
        return result;
    }

    private String poseFieldText(String field) {
        HologramDefinition.Transform pose = editedPose();
        String[] parts = field.split("\\.");
        HologramDefinition.Vector vector = switch (parts[1]) { case "translation" -> pose.translation(); case "rotation" -> pose.rotation(); default -> pose.scale(); };
        return number(switch (parts[2]) { case "x" -> vector.x(); case "y" -> vector.y(); default -> vector.z(); });
    }

    private void editPoseField(String field, String text) {
        try {
            double number = Double.parseDouble(text);
            if (!Double.isFinite(number)) return;
            String[] parts = field.split("\\.");
            HologramDefinition.Transform pose = editedPose();
            JsonObject value = poseJson(pose);
            value.getAsJsonObject(parts[1]).addProperty(parts[2], number);
            HologramDefinition.Transform next = readPose(value);
            writePose(next);
        } catch (IllegalArgumentException invalid) { }
    }

    private void writePose(HologramDefinition.Transform value) {
        if (deferResourceMutation(() -> writePose(value))) return;
        if (selectedIds.size() <= 1) {
            captureResourceSnapshot();
            putJsonPathElement(selectedPath() + ".transform", poseJson(value));
            return;
        }
        HologramDefinition.Transform original = editedPose();
        Map<String, HologramDefinition.Transform> values = new LinkedHashMap<>();
        try {
            for (String id : selectedIds) {
                String path = pathFor(id);
                if (path.isEmpty()) continue;
                JsonObject next = poseJson(readPose(jsonPathElement(path + ".transform").getAsJsonObject()));
                JsonObject from = poseJson(original), to = poseJson(value);
                for (String part : List.of("translation", "rotation", "scale")) for (String axis : List.of("x", "y", "z")) {
                    double before = from.getAsJsonObject(part).get(axis).getAsDouble(), after = to.getAsJsonObject(part).get(axis).getAsDouble();
                    double current = next.getAsJsonObject(part).get(axis).getAsDouble();
                    next.getAsJsonObject(part).addProperty(axis, part.equals("scale") ? current * after / before : current + after - before);
                }
                values.put(id, readPose(next));
            }
        } catch (IllegalArgumentException invalid) { return; }
        writePoses(Map.copyOf(values), collaborationEditVersion());
    }

    private void resetPose(String part) {
        JsonObject value = poseJson(editedPose());
        JsonObject reset = new JsonObject();
        for (String axis : List.of("x", "y", "z")) reset.addProperty(axis, part.equals("scale") ? 1 : 0);
        value.add(part, reset);
        writePose(readPose(value));
        refreshResourcePanelFields();
    }

    private void stackAddedLine(JsonObject added) {
        double height = lineHeight(added);
        double bottom = 0;
        boolean first = true;
        for (JsonElement entry : lines()) {
            JsonObject line = entry.getAsJsonObject();
            if (line == added) continue;
            double y = line.getAsJsonObject("transform").getAsJsonObject("translation").get("y").getAsDouble();
            if (line.get("projection").getAsString().startsWith("item_")) y -= lineHeight(line) / 2;
            bottom = first ? y : Math.min(bottom, y); first = false;
        }
        for (JsonElement entry : lines()) {
            JsonObject line = entry.getAsJsonObject();
            if (line == added) continue;
            JsonObject translation = line.getAsJsonObject("transform").getAsJsonObject("translation");
            translation.addProperty("y", Math.clamp(translation.get("y").getAsDouble() + height + 0.15, -64, 64));
        }
        added.getAsJsonObject("transform").getAsJsonObject("translation").addProperty("y", bottom + (added.get("projection").getAsString().startsWith("item_") ? height / 2 : 0));
    }

    private double lineHeight(JsonObject line) {
        String projection = line.get("projection").getAsString();
        double height = projection.equals("text_display") ? 0.25 * Math.max(1, line.get("text").getAsString().split("\\n", -1).length)
            : projection.equals("entity_name") ? 0.3 : 1;
        return height * line.getAsJsonObject("transform").getAsJsonObject("scale").get("y").getAsDouble();
    }

    private HologramAnimation selectedPreset() {
        long stamp = collaborationEditVersion();
        String path = selectedPath();
        if (stamp != animationStamp || !path.equals(animationPath)) {
            animationStamp = stamp; animationPath = path;
            JsonElement value = jsonPathElement(path + ".animation");
            try {
                animationValue = HologramDefinition.animation(value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject());
                animationPreset = HologramAnimation.match(animationValue);
            } catch (RuntimeException invalid) {
                animationValue = HologramDefinition.Animation.NONE; animationPreset = null;
            }
        }
        return animationPreset;
    }

    private void applyPreset(String label) {
        if ("Saved Animation".equals(label)) return;
        if (deferResourceMutation(() -> applyPreset(label))) return;
        HologramAnimation preset = HologramAnimation.valueOf(label.toUpperCase(Locale.ROOT));
        selectedPreset();
        int ticks = animationValue.frames().isEmpty() ? preset.duration() : Math.max(2, animationValue.durationTicks());
        captureResourceSnapshot();
        putJsonPathElement(selectedPath() + ".animation", JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(preset.create(ticks)))));
        clock = 0; if (preset != HologramAnimation.NONE) playing = true;
        reloadFields();
    }

    private String selectedPath() {
        return selection.equals("section") ? sectionPath() : linePath();
    }

    @Override
    protected List<ResourcePanelSection> editorSections(List<String> fields) {
        List<ResourcePanelSection> result = new ArrayList<>();
        result.add(new ResourcePanelSection("", List.of("objectPick")));
        if (pageEditor) {
            result.add(new ResourcePanelSection("Playback", fields.stream().filter(field -> field.equals("pageMode") || field.equals("pageHold")).toList()));
            if (!pageArray().isEmpty()) {
                result.add(new ResourcePanelSection("Transition", List.of("pageTransition", "pageTransitionTime")));
                result.add(new ResourcePanelSection("Current Page", fields.stream().filter(field -> field.startsWith("pages.")).toList()));
            }
            return result;
        }
        if (selection.equals("global") || sections().isEmpty()) {
            Set<String> placement = Set.of("placementPick", "placementActions", "placementPosition");
            result.add(new ResourcePanelSection("Hologram", fields.stream().filter(field -> !field.equals("objectPick") && !placement.contains(field) && !field.startsWith("placements.")).toList()));
            result.add(new ResourcePanelSection("World Placements", fields.stream().filter(field -> placement.contains(field) || field.startsWith("placements.")).toList()));
            return result;
        }
        result.add(new ResourcePanelSection("", List.of("propertyGroup")));
        List<String> content = fields.stream().filter(field -> !field.equals("objectPick") && !field.equals("propertyGroup")).toList();
        if (propertyGroup.equals("content") || selectedIds.size() > 1) {
            result.add(new ResourcePanelSection(selectedIds.size() > 1 ? "Objects" : selection.equals("section") ? "Section" : "Object", content.stream().filter(field -> !field.startsWith("pose.")).toList()));
            result.add(new ResourcePanelSection("Transform", content.stream().filter(field -> field.startsWith("pose.")).toList()));
        } else if (propertyGroup.equals("interaction")) {
            result.add(new ResourcePanelSection("Access", content.stream().filter(field -> field.endsWith(".permission") || field.endsWith(".playerOnly")).toList()));
            result.add(new ResourcePanelSection("Actions", content.stream().filter(field -> field.equals("clickContext") || pageLinkField(field) || runtimeFunctionBindingField(field)).toList()));
            result.add(new ResourcePanelSection("Click Area", content.stream().filter(field -> field.endsWith(".width") || field.endsWith(".height") || field.endsWith(".cooldownTicks")).toList()));
        } else result.add(new ResourcePanelSection("", content));
        return result;
    }

    @Override
    protected void buildResourcePanel() {
        textInputs.clear();
        colorButtons.clear();
        vectorInputs.clear();
        navigationInputs.clear();
        textResourceButton = null;
        super.buildResourcePanel();
        inspectorKey = inspectorIdentity();
        refreshResourcePanelFields();
    }

    private String inspectorIdentity() {
        JsonElement projection = selection.equals("line") ? jsonPathElement(linePath() + ".projection") : null;
        return pageEditor + "/" + pageChoice + '/' + pageIndex() + '/' + placementIndex + '/' + (selectedIds.size() > 1) + '/' + selection + '/' + sectionId + '/' + lineId + '/' + projection + '/' + propertyGroup
            + '/' + (selection.equals("global") ? "" : selectedPath())
            + (selection.equals("line") && propertyGroup.equals("content") ? '/' + textAnimation().mode() + '/' + textAnimation().motion() : "");
    }

    @Override
    protected void refreshResourcePanelFields() {
        super.refreshResourcePanelFields();
        syncingFields = true;
        try {
            textInputs.forEach((field, input) -> {
                String value = jsonPathText(field);
                if (!input.isFocused() && !input.getText().equals(value)) input.setText(value);
            });
            navigationInputs.forEach((field, input) -> {
                List<String> options = customSelectorOptions(field);
                String value = jsonPathText(field);
                if (!input.getItems().equals(options)) input.setItems(options, value);
                if (value == null && input.getSelectedItem() != null) input.clearSelection();
                else if (!Objects.equals(input.getSelectedItem(), value)) input.setSelectedItem(value);
            });
            vectorInputs.forEach((field, input) -> { if (!input.isFocused()) input.setText(jsonPathText(field)); });
            propertyTabs.setCurrentIndex(Math.max(0, List.of("content", "animation", "interaction").indexOf(propertyGroup)));
            if (textResourceButton != null) textResourceButton.setMessage(textResourceLabel());
            colorButtons.forEach((field, button) -> button.setMessage(jsonPathText(field)));
            boolean automatic = jsonPathText("pageMode").equals("automatic");
            if (automaticPages != null) automaticPages.setValue(automatic);
            if (pageHoldInput != null) {
                pageHoldInput.active = automatic;
                if (!automatic && pageHoldInput.isFocused()) pageHoldInput.setFocused(false);
                if (!pageHoldInput.isFocused()) pageHoldInput.setText(jsonPathText("pageHold"));
            }
            if (pageTransitionInput != null && !pageTransitionInput.isFocused()) pageTransitionInput.setText(jsonPathText("pageTransitionTime"));
        } finally { syncingFields = false; }
    }

    @Override
    protected AnimatedWidget customFieldRow(String field, String label, int width) {
        if (field.equals("clickContext")) return studioPanelState.hint("Nametags Require Sneaking", width);
        if (field.equals("selectionSummary")) return studioPanelState.hint(selectedIds.size() + " Objects Selected", width);
        if (field.equals("pageMode")) {
            if (automaticPages == null) automaticPages = new ToggleWidget.Builder().toggled(jsonPathText(field).equals("automatic")).size(46, 18).entranceAnimation(false)
                .onChange(value -> {
                    if (syncingFields) return;
                    putJsonText("pageMode", value ? "automatic" : "manual");
                    if (value) playing = true;
                    refreshResourcePanelFields();
                }).build();
            return studioPanelState.row("Automatic Pages", automaticPages, width, jsonResourceDescription(field, label));
        }
        if (field.equals("pageHold") || field.equals("pageTransitionTime")) {
            TextInputWidget input = field.equals("pageHold") ? pageHoldInput : pageTransitionInput;
            if (input == null) input = new TextInputWidget.Builder().text(jsonPathText(field)).placeholder("Mixed").numericOnly(true).size(width, 18).entranceAnimation(false)
                .onChange(value -> { if (!syncingFields) putJsonText(field, value); }).build();
            input.setWidth(width);
            input.active = !field.equals("pageHold") || jsonPathText("pageMode").equals("automatic");
            if (field.equals("pageHold")) pageHoldInput = input; else pageTransitionInput = input;
            return studioPanelState.row(label, input, width, jsonResourceDescription(field, label));
        }
        if (field.equals("placementActions")) return actionsRow(width, "Add Placement", () -> editPlacement(false), "Remove Placement", () -> editPlacement(true));
        if (field.endsWith(".backgroundColor") || field.endsWith(".glowColor")) {
            AnimatedButton button = new AnimatedButton.Builder().label(jsonPathText(field)).hint("Choose Color").size(width, 18).entranceAnimation(false)
                .onClick(() -> showColor(field)).build();
            colorButtons.put(field, button);
            return studioPanelState.row(label, button, width, jsonResourceDescription(field, label));
        }
        if (field.equals("placementPosition")) {
            RowWidget row = new RowWidget.Builder().size(width, 18).padding(2).build();
            for (String axis : List.of("x", "y", "z")) {
                String path = "placements." + placementIndex + '.' + axis;
                TextInputWidget input = new TextInputWidget.Builder().text(jsonPathText(path)).numericOnly(true).hint(axis.toUpperCase(Locale.ROOT))
                    .size(Math.max(18, (width - 8) / 3), 18).entranceAnimation(false).onChange(value -> { if (!syncingFields) putJsonText(path, value); }).build();
                vectorInputs.put(path, input); row.addWidget(input);
            }
            return studioPanelState.row("Position (X, Y, Z)", row, width);
        }
        if (field.equals("propertyGroup")) {
            propertyTabs.setSize(width, 18);
            propertyTabs.active = selectedIds.size() <= 1;
            propertyTabs.setHint(propertyTabs.active ? "" : "Select One Object To Edit Animation Or Interaction");
            propertyTabs.setCurrentIndex(Math.max(0, List.of("content", "animation", "interaction").indexOf(propertyGroup)));
            return propertyTabs;
        }
        if (field.startsWith("pose.")) {
            RowWidget row = new RowWidget.Builder().size(width, 18).padding(2).build();
            int cell = Math.max(18, (width - 28) / 3);
            for (String axis : List.of("x", "y", "z")) {
                String path = field + '.' + axis;
                TextInputWidget input = new TextInputWidget.Builder().text(jsonPathText(path)).placeholder(axis.toUpperCase(Locale.ROOT))
                    .hint(axis.toUpperCase(Locale.ROOT) + " " + label).numericOnly(true).size(cell, 18).entranceAnimation(false)
                    .onChange(value -> { if (!syncingFields) editPoseField(path, value); }).build();
                vectorInputs.put(path, input);
                row.addWidget(input);
            }
            row.addWidget(new SquareButtonWidget.Builder().identifier(Identifier.icon("refresh.png")).hint("Reset " + label).size(18, 18).entranceAnimation(false)
                .onClick(() -> resetPose(field.substring(5))).build());
            return studioPanelState.row(label + " (X, Y, Z)", row, width);
        }
        if (Set.of("objectPick", "animationPreset", "textPreset", "pageTransition", "sectionPage", "placementPick").contains(field) || pageLinkField(field)) {
            if (field.equals("pageTransition") && pageTransitionSelector != null) {
                pageTransitionSelector.setSize(width, 18);
                navigationInputs.put(field, pageTransitionSelector);
                return studioPanelState.row(label, pageTransitionSelector, width, jsonResourceDescription(field, label));
            }
            DropDownWidget<String> input = new DropDownWidget.Builder<>(customSelectorOptions(field)).selectedItem(jsonPathText(field))
                .displayFunction(value -> selectorLabel(field, value)).emptyText(field.equals("objectPick") ? "Settings" : "Select...").size(width, 18).entranceAnimation(false)
                .onSelectionChanged(value -> {
                    if (syncingFields || value == null) return;
                    if (field.equals("objectPick")) {
                        finishDrag(true);
                        if (value.equals("$pages")) openPages();
                        else if (value.equals("$settings")) { pageEditor = false; select("", ""); }
                        else {
                            pageEditor = false;
                            int split = value.indexOf('/');
                            if (split >= 0) select(value.substring(0, split), value.substring(split + 1));
                        }
                    }
                    else if (field.equals("pageTransition")) { if (!value.equals("$mixed")) putJsonText(field, value); refreshResourcePanelFields(); }
                    else if (pageLinkField(field)) { putJsonText(field, value); refreshResourcePanelFields(); }
                    else if (field.equals("sectionPage")) { putJsonText(field, value); reloadFields(); }
                    else if (field.equals("placementPick")) { selectPlacement(value.equals("none") ? -1 : Integer.parseInt(value)); reloadFields(); }
                    else if (field.equals("propertyGroup")) { propertyGroup = value; reloadFields(); }
                    else if (field.equals("transformKind")) { transformKind = value; reloadFields(); }
                    else if (field.equals("textPreset")) applyTextPreset(value);
                    else applyPreset(value);
                }).build();
            if (jsonPathText(field) == null) input.clearSelection();
            if (field.equals("pageTransition")) pageTransitionSelector = input;
            navigationInputs.put(field, input);
            if (field.equals("objectPick")) return input;
            return studioPanelState.row(label, input, width, jsonResourceDescription(field, label));
        }
        if (field.equals("textResource")) {
            textResourceButton = new AnimatedButton.Builder().label(textResourceLabel()).size(width - 22, 18).entranceAnimation(false)
                .onClick(this::showTextResources).build();
            IconButton open = new IconButton.Builder().imagePath("folder.png").hint("Open Text Resource").size(18, 18).entranceAnimation(false)
                .onClick(() -> {
                    String target = linkedTextResource();
                    if (host != null && !target.isBlank()) host.openWorkspaceResource(ReSyncResourceDragPayload.TEXT_TEMPLATE, target);
                }).build();
            RowWidget row = new RowWidget.Builder().size(width, 18).addWidget(textResourceButton, open).build();
            return studioPanelState.row(label, row, width, jsonResourceDescription(field, label));
        }
        if (field.endsWith(".text")) {
            TextAreaWidget input = new TextAreaWidget.Builder().text(jsonPathText(field)).placeholder("Text")
                .size(width, 64).onChange(value -> { if (!syncingFields) putJsonText(field, value); }).build();
            textInputs.put(field, input);
            return new TitledRowWidget.Builder().title(label).description(jsonResourceDescription(field, label))
                .size(width, 82).gap(4).addWidget(input).build();
        }
        return null;
    }

    @Override
    protected boolean runtimeFunctionBindingField(String field) {
        return field.endsWith(".interaction.leftClick") || field.endsWith(".interaction.rightClick");
    }

    @Override
    protected AnimatedWidget runtimeFunctionBindingRow(String field, String label, int width) {
        CompactBindingWidget binding = new CompactBindingWidget.Builder(hostScreen(), CLICK_MODES,
            () -> clickMode(field), mode -> selectClickMode(field, mode), () -> clickTargets(field),
            () -> clickTarget(field), value -> writeClickValue(field, clickKind(field).equals("function") ? "functionId" : "target", value.equals("none") ? "" : value),
            () -> clickInputs(field), () -> openClickTarget(field))
            .createAction("Create New", () -> clickResourceType(field) != null, () -> createClickTarget(field))
            .animationKey("json." + type + "." + field).size(width, 18).entranceAnimation(false).build();
        resourceBindingWidgets.add(binding);
        return studioPanelState.row(label, binding, width, jsonResourceDescription(field, label));
    }

    private String clickKind(String field) {
        JsonObject action = jsonPathObject(field);
        if (action == null) return "none";
        String kind = action.has("type") ? action.get("type").getAsString() : "function";
        kind = kind.equals("functionRef") ? "function" : kind;
        String target = jsonPathTextRaw(field + (kind.equals("function") ? ".functionId" : ".target"));
        if (target.isBlank()) target = jsonPathTextRaw(field + ".target");
        return target.isBlank() && clickDrafts.get(clickDraftKey(field)) != action ? "none" : kind;
    }

    private ClickDraft clickDraftKey(String field) {
        int interaction = field.indexOf(".interaction.");
        String owner = field.substring(0, interaction);
        int line = owner.indexOf(".lines.");
        String section = line < 0 ? owner : owner.substring(0, line);
        return new ClickDraft(jsonPathTextRaw(section + ".id") + '/' + (line < 0 ? "" : jsonPathTextRaw(owner + ".id")),
            field.substring(interaction + ".interaction.".length()));
    }

    private String clickMode(String field) {
        return switch (clickKind(field)) {
            case "flow" -> "Run Flow";
            case "function" -> "Run Function";
            case "command" -> "Run Command";
            case "menu" -> "Open Menu";
            case "trade" -> "Open Trade";
            case "dialog" -> "Open Dialog";
            case "event" -> "Custom Event";
            default -> "None";
        };
    }

    private void selectClickMode(String field, String mode) {
        if (deferResourceMutation(() -> selectClickMode(field, mode))) return;
        captureResourceSnapshot();
        if (mode.equals("None")) { clickDrafts.remove(clickDraftKey(field)); removeJsonPath(field); }
        else {
            String kind = switch (mode) {
                case "Run Flow" -> "flow";
                case "Run Function" -> "function";
                case "Run Command" -> "command";
                case "Open Menu" -> "menu";
                case "Open Trade" -> "trade";
                case "Open Dialog" -> "dialog";
                case "Custom Event" -> "event";
                default -> throw new IllegalArgumentException("Unknown Click Action");
            };
            JsonObject action = new JsonObject();
            if (kind.equals("function")) action.addProperty("functionId", "");
            else { action.addProperty("type", kind); action.addProperty("target", ""); }
            putJsonPathElement(field, action);
            clickDrafts.put(clickDraftKey(field), action);
        }
        refreshResourcePanelFields();
    }

    private String clickTarget(String field) {
        String target = jsonPathTextRaw(field + (clickKind(field).equals("function") ? ".functionId" : ".target"));
        return target.isBlank() ? jsonPathTextRaw(field + ".target") : target;
    }

    private List<String> clickTargets(String field) {
        return switch (clickKind(field)) {
            case "function" -> functionOptions();
            case "flow" -> flowOptions();
            case "menu" -> typedResourceOptions(ReSyncResourceDragPayload.GUI);
            case "trade" -> jsonResourceOptions(ReSyncResourceType.TRADE_PROFILE);
            case "dialog" -> jsonResourceOptions(ReSyncResourceType.DIALOG);
            default -> List.of("none");
        };
    }

    private List<CompactBindingWidget.BindingInput> clickInputs(String field) {
        String kind = clickKind(field);
        if (kind.equals("function")) return compactFunctionBindingInputs(field, runtimeFunctionShape(field));
        if (kind.equals("command")) return List.of(
            new CompactBindingWidget.BindingInput("command", "Command", clickTarget(field), FlowDataType.STRING.getColor(), null,
                value -> writeClickValue(field, "target", value), CompactBindingWidget.InputKind.COMMAND),
            new CompactBindingWidget.BindingInput("console", "Run As Console", jsonPathTextRaw(field + ".console"), FlowDataType.BOOLEAN.getColor(), null,
                value -> writeClickValue(field, "console", value), CompactBindingWidget.InputKind.BOOLEAN));
        if (kind.equals("event")) return List.of(new CompactBindingWidget.BindingInput("event", "Event", clickTarget(field), FlowDataType.STRING.getColor(), null,
            value -> writeClickValue(field, "target", value)));
        return List.of();
    }

    private void writeClickValue(String field, String key, String value) {
        if (deferResourceMutation(() -> writeClickValue(field, key, value))) return;
        captureResourceSnapshot();
        if (key.equals("functionId")) removeJsonPath(field + ".target");
        putJsonPathElement(field + '.' + key, key.equals("console") ? new JsonPrimitive(Boolean.parseBoolean(value)) : new JsonPrimitive(value));
        refreshResourcePanelFields();
    }

    private String clickResourceType(String field) {
        return switch (clickKind(field)) {
            case "function" -> ReSyncResourceDragPayload.FUNCTION;
            case "flow" -> ReSyncResourceDragPayload.FLOW;
            case "menu" -> ReSyncResourceDragPayload.GUI;
            case "trade" -> ReSyncResourceType.TRADE_PROFILE.typeId();
            case "dialog" -> ReSyncResourceDragPayload.DIALOG;
            default -> null;
        };
    }

    private void openClickTarget(String field) {
        String type = clickResourceType(field), target = clickTarget(field);
        if (host != null && type != null && !target.isBlank() && !target.equals("none")) host.openWorkspaceResource(type, target);
    }

    private void createClickTarget(String field) {
        if (clickKind(field).equals("function")) createFunctionBindingTarget(field, runtimeFunctionShape(field));
        else {
            String type = clickResourceType(field);
            if (type != null) createBindingResource(type, result -> writeClickValue(field, "target", result));
        }
    }

    @Override
    protected CompactBindingSupport.FunctionShape runtimeFunctionShape(String field) {
        return new CompactBindingSupport.FunctionShape(List.of(new FlowGraph.FunctionParameter("hologram", FlowDataType.UUID),
            new FlowGraph.FunctionParameter("left_click", FlowDataType.BOOLEAN), new FlowGraph.FunctionParameter("player", FlowDataType.PLAYER),
            new FlowGraph.FunctionParameter("location", FlowDataType.LOCATION)), List.of());
    }

    @Override
    protected List<CompactBindingWidget.BindingInput> compactFunctionBindingInputs(String field, CompactBindingSupport.FunctionShape shape) {
        Set<String> context = Set.of("hologram", "left_click", "player", "location");
        return super.compactFunctionBindingInputs(field, shape).stream()
            .filter(input -> !context.contains(input.name()) || jsonPathElement(field + ".inputs." + input.name()) != null).toList();
    }

    @Override
    protected boolean customRecipeItemSelectorField(String field) {
        return field.endsWith(".item");
    }

    @Override
    protected String selectorLabel(String field, String value) {
        if (value == null) return "None";
        if (field.equals("objectPick")) {
            if (value.equals("$settings")) return "Hologram Settings";
            if (value.equals("$pages")) return "Pages";
            return "Settings";
        }
        if (field.equals("pageTransition")) return value.equals("$mixed") ? "Mixed" : Character.toUpperCase(value.charAt(0)) + value.substring(1);
        if (field.equals("propertyGroup")) return Character.toUpperCase(value.charAt(0)) + value.substring(1);
        if (field.equals("transformKind")) return switch (value) { case "translation" -> "Position"; case "rotation" -> "Rotation"; default -> "Scale"; };
        if (pageLinkField(field)) return switch (value) { case "$none" -> "No Page Change"; case "$next" -> "Next Page"; case "$previous" -> "Previous Page"; default -> value; };
        if (field.equals("sectionPage")) return value.equals("$all") ? "All Pages" : value;
        if (field.equals("placementPick")) return value.equals("none") ? "No Placement" : placementArray().get(Integer.parseInt(value)).getAsJsonObject().get("id").getAsString();
        if (field.equals("animationPreset") || field.equals("textPreset")) return value;
        return super.selectorLabel(field, value);
    }

    private boolean containsId(JsonArray values, String id) {
        return values.asList().stream().anyMatch(value -> value.getAsJsonObject().get("id").getAsString().equals(id));
    }

    private void editStructure(String operation) {
        if (deferResourceMutation(() -> editStructure(operation))) return;
        captureResourceSnapshot();
        JsonObject defaults = HologramDefinition.defaults(resource.get("id").getAsString());
        JsonObject section = defaults.getAsJsonArray("sections").get(0).getAsJsonObject().deepCopy();
        if (operation.equals("addSection")) {
            if (sections().size() >= 16) return;
            sectionId = "section_" + (sections().size() + 1);
            while (containsId(sections(), sectionId)) sectionId = "section_" + (Integer.parseInt(sectionId.substring(8)) + 1);
            section.addProperty("id", sectionId);
            JsonArray sections = sections();
            sections.add(section);
            resource.add("sections", sections);
            lineId = "";
        } else if (operation.equals("removeSection")) {
            if (sections().size() <= 1) return;
            assignSectionPage(sectionId, "$all");
            sections().remove(sectionIndex());
            sectionId = "";
            lineId = "";
        } else if (operation.equals("addLine")) {
            int total = 0;
            for (JsonElement value : sections()) total += value.getAsJsonObject().getAsJsonArray("lines").size();
            if (total >= 64) return;
            JsonObject line = section.getAsJsonArray("lines").get(0).getAsJsonObject().deepCopy();
            lineId = "line_" + (lines().size() + 1);
            while (containsId(lines(), lineId)) lineId = "line_" + (Integer.parseInt(lineId.substring(5)) + 1);
            line.addProperty("id", lineId);
            line.addProperty("text", "New Line");
            line.getAsJsonObject("transform").getAsJsonObject("translation").addProperty("y", 0);
            lines().add(line);
        } else if (operation.equals("removeLine")) {
            if (lines().size() <= 1) return;
            lines().remove(lineIndex());
            lineId = "";
        } else {
            boolean sectionMove = operation.startsWith("moveSection");
            JsonArray array = sectionMove ? sections() : lines();
            int index = sectionMove ? sectionIndex() : lineIndex();
            int next = index + (operation.endsWith("Up") ? -1 : 1);
            if (next < 0 || next >= array.size()) return;
            JsonElement value = array.get(index);
            array.set(index, array.get(next));
            array.set(next, value);
            if (sectionMove) sectionId = value.getAsJsonObject().get("id").getAsString();
            else lineId = value.getAsJsonObject().get("id").getAsString();
        }
        previewVersion = Long.MIN_VALUE;
        reloadFields();
    }

    @Override
    protected boolean remountPanelOnFieldReload() {
        return !inspectorKey.equals(inspectorIdentity());
    }

    @Override
    protected List<String> customSelectorOptions(String field) {
        if (field.equals("objectPick")) {
            return List.of("$settings", "$pages");
        }
        if (field.equals("pageTransition")) return pageSetting("transition") == null ? List.of("$mixed", "none", "fade", "depth", "slide") : List.of("none", "fade", "depth", "slide");
        if (pageLinkField(field)) {
            List<String> values = new ArrayList<>(List.of("$none"));
            if (!pageArray().isEmpty()) { values.add("$previous"); values.add("$next"); }
            for (JsonElement page : pageArray()) values.add(page.getAsJsonObject().get("id").getAsString());
            return values;
        }
        if (field.equals("sectionPage")) { List<String> values = new ArrayList<>(List.of("$all")); for (JsonElement page : pageArray()) values.add(page.getAsJsonObject().get("id").getAsString()); return values; }
        if (field.equals("placementPick")) { List<String> values = new ArrayList<>(List.of("none")); for (int index = 0; index < placementArray().size(); index++) values.add(Integer.toString(index)); return values; }
        if (field.startsWith("pages.") && field.endsWith(".transition")) return List.of("none", "fade", "depth", "slide");
        if (field.equals("textPreset")) return Arrays.stream(HologramText.values()).filter(value -> !value.create().spatial() || !selection.equals("line") || jsonPathText(linePath() + ".projection").equals("text_display")).map(HologramText::label).toList();
        if (field.equals("propertyGroup")) return List.of("content", "animation", "interaction");
        if (field.equals("transformKind") || field.equals("animationPreset")) {
            boolean physical = selection.equals("line") ? !lines().get(lineIndex()).getAsJsonObject().get("projection").getAsString().endsWith("display")
                : lines().asList().stream().anyMatch(line -> !line.getAsJsonObject().get("projection").getAsString().endsWith("display"));
            if (selectedIds.size() > 1) {
                for (String id : selectedIds) {
                    String path = pathFor(id);
                    if (path.isEmpty()) continue;
                    JsonElement object = jsonPathElement(path);
                    if (id.endsWith("/")) {
                        for (JsonElement line : object.getAsJsonObject().getAsJsonArray("lines")) physical |= !line.getAsJsonObject().get("projection").getAsString().endsWith("display");
                    } else physical |= !object.getAsJsonObject().get("projection").getAsString().endsWith("display");
                }
                if (field.equals("transformKind") && physical) return List.of("translation");
            }
            if (field.equals("transformKind")) return physical ? selection.equals("section") ? List.of("translation", "rotation") : List.of("translation")
                : List.of("translation", "rotation", "scale");
            List<String> choices = new ArrayList<>(physical ? selection.equals("section") ? List.of("None", "Float", "Spin", "Sway", "Bounce") : List.of("None", "Float", "Bounce")
                : List.of("None", "Float", "Spin", "Pulse", "Sway", "Bounce"));
            if (selectedPreset() == null) choices.add("Saved Animation");
            return choices;
        }

        if (field.endsWith(".projection")) return List.of("text_display", "entity_name", "item_entity", "item_display", "block_display");
        if (field.endsWith(".billboard")) return List.of("center", "vertical", "horizontal", "fixed");
        if (field.endsWith(".alignment")) return List.of("left", "center", "right");
        if (field.endsWith(".itemTransform")) return List.of("none", "thirdperson_lefthand", "thirdperson_righthand", "firstperson_lefthand", "firstperson_righthand", "head", "gui", "ground", "fixed");
        if (field.endsWith(".mode")) return List.of("once", "loop", "ping_pong");
        if (field.endsWith(".easing")) return List.of("linear", "smooth", "step");
        if (field.endsWith(".functionId")) return functionOptions();
        if (field.endsWith(".item")) return ItemOptionCatalog.mergedValues(serverId);
        return null;
    }

    @Override
    protected String customSelectorCatalogSource(String field) {
        return field.endsWith(".item") ? ItemOptionCatalog.SOURCE : field.startsWith("placements.") && field.endsWith(".world") ? "server:minecraft:world" : null;
    }

    @Override
    protected boolean customRebuildOnSelection(String field) {
        return field.endsWith(".projection");
    }

    @Override
    protected boolean toggleField(String field) {
        return field.endsWith(".playerOnly") || field.endsWith(".textShadow") || field.endsWith(".seeThrough") || field.endsWith(".glow") || super.toggleField(field);
    }

    @Override
    protected boolean customCodeField(String field) {
        return field.equals("placements") || field.endsWith(".frames") || field.endsWith(".inputs") || field.endsWith(".text");
    }

    @Override
    protected int customCodeFieldHeight(String field) {
        return field.endsWith(".text") ? 90 : 150;
    }

    @Override
    protected String jsonPathText(String field) {
        if (field.equals("objectPick")) return pageEditor ? "$pages" : selection.equals("global") ? "$settings" : null;
        if (field.equals("pageMode")) return resource.has(field) ? resource.get(field).getAsString() : "manual";
        if (pageLinkField(field)) { JsonElement value = jsonPathElement(field); return value == null || value.getAsString().isBlank() ? "$none" : value.getAsString(); }
        if (field.equals("sectionPage")) return sectionPage(sectionId);
        if (field.equals("placementPick")) return placementIndex < 0 ? "none" : Integer.toString(placementIndex);
        if (field.equals("pageHold") || field.equals("pageTransitionTime")) {
            JsonElement value = pageSetting(field.equals("pageHold") ? "holdTicks" : "transitionTicks");
            return value == null ? "" : number(value.getAsDouble() / 20);
        }
        if (field.equals("pageTransition")) { JsonElement value = pageSetting("transition"); return value == null ? "$mixed" : value.getAsString(); }
        if (field.startsWith("pose.")) return poseFieldText(field);
        if (field.equals("textPreset")) return HologramText.match(textAnimation()).label();
        if (field.equals("propertyGroup")) return propertyGroup;
        if (field.equals("transformKind")) return transformKind;
        if (field.equals("animationPreset")) { HologramAnimation preset = selectedPreset(); return preset == null ? "Saved Animation" : preset.label(); }
        if (field.equals("animationCycle")) { selectedPreset(); return number((animationValue.equals(HologramDefinition.Animation.NONE) ? 80 : animationValue.durationTicks()) / 20.0); }

        JsonElement element = jsonPathElement(field);
        if (element != null && (element.isJsonArray() || element.isJsonObject())) return JSON.toJson(element);
        if (element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) return number(element.getAsDouble());
        return super.jsonPathText(field);
    }

    @Override
    protected boolean handleSpecialJsonTextWrite(String field, String value) {
        if (field.endsWith(".interaction.permission")) { putJsonPathElement(field, new JsonPrimitive(value)); return true; }
        if (pageLinkField(field)) { putJsonPathElement(field, new JsonPrimitive(value.equals("$none") ? "" : value)); return true; }
        if (field.equals("sectionPage")) { assignSectionPage(sectionId, value); return true; }
        if (field.equals("pageTransition")) {
            if (List.of("none", "fade", "depth", "slide").contains(value)) setPageSetting("transition", new JsonPrimitive(value));
            return true;
        }
        if (field.equals("pageHold") || field.equals("pageTransitionTime")) {
            try {
                double seconds = Double.parseDouble(value);
                int ticks = (int) Math.round(seconds * 20);
                if (Double.isFinite(seconds) && ticks >= (field.equals("pageHold") ? 1 : 0) && ticks <= (field.equals("pageHold") ? 72000 : 1200)) {
                    setPageSetting(field.equals("pageHold") ? "holdTicks" : "transitionTicks", new JsonPrimitive(ticks));
                }
            } catch (NumberFormatException invalid) { }
            return true;
        }
        if (field.equals("animationCycle")) {
            selectedPreset();
            try {
                double seconds = Double.parseDouble(value);
                if (!Double.isFinite(seconds) || seconds < 0.1 || seconds > 3600) return true;
                int ticks = (int) Math.round(seconds * 20);
                if (animationPreset != null && animationPreset != HologramAnimation.NONE) {
                    putJsonPathElement(selectedPath() + ".animation", JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(animationPreset.create(ticks)))));
                } else {
                    List<HologramDefinition.Frame> frames = new ArrayList<>();
                    for (HologramDefinition.Frame frame : animationValue.frames()) {
                        int tick = (int) Math.round(frame.tick() * ticks / (double) animationValue.durationTicks());
                        if (!frames.isEmpty() && frames.getLast().tick() >= tick) return true;
                        frames.add(new HologramDefinition.Frame(tick, frame.transform()));
                    }
                    HologramDefinition.Animation resized = new HologramDefinition.Animation(ticks, animationValue.mode(), animationValue.easing(), frames);
                    putJsonPathElement(selectedPath() + ".animation", JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(resized))));
                }
                clock = 0;
            } catch (NumberFormatException invalid) { }
            return true;
        }

        JsonElement element;
        if (field.equals("placements") || field.endsWith(".frames") || field.endsWith(".inputs")) {
            try {
                element = JsonParser.parseString(value);
            } catch (RuntimeException failure) {
                element = new JsonPrimitive(value);
            }
        } else if (field.contains(".transform.") || field.matches("placements\\.\\d+\\.(x|y|z|yaw|pitch)") || field.endsWith(".width") || field.endsWith(".height") || Set.of("offsetY", "viewRange").contains(field)) {
            try {
                double number = Double.parseDouble(value);
                element = Double.isFinite(number) ? new JsonPrimitive(number) : new JsonPrimitive(value);
            } catch (NumberFormatException failure) {
                element = new JsonPrimitive(value);
            }
        } else if (field.endsWith(".text") || field.endsWith(".item") || field.endsWith(".block") || field.endsWith(".id")) {
            element = new JsonPrimitive(value);
        } else if (field.endsWith(".functionId")) {
            element = new JsonPrimitive("none".equalsIgnoreCase(value) ? "" : value);
        } else {
            return false;
        }
        boolean pageName = field.startsWith("pages.") && field.endsWith(".id");
        boolean sectionName = field.equals(sectionPath() + ".id");
        boolean lineName = field.equals(linePath() + ".id");
        boolean placementName = field.equals("placements." + placementIndex + ".id");
        String oldSection = sectionId, oldLine = lineId;
        putJsonPathElement(field, element);
        if (placementName) placementChoice = value;
        if (pageName) {
            if (pages != null && (pages.targetPageId().equals(pageChoice) || pagePreviewRestore.equals(pageChoice))) pagePreviewRestore = value;
            rewritePageLinks(pageChoice, value, false); pageChoice = value;
        }
        if (field.endsWith(".projection") && !value.equals("text_display")) {
            HologramDefinition.TextAnimation animation = textAnimation();
            if (animation.spatial()) {
                HologramDefinition.TextAnimation flat = new HologramDefinition.TextAnimation(animation.mode(), animation.frameMillis(), animation.width(), animation.colors());
                putJsonPathElement(linePath() + ".textAnimation", JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(flat))));
            }
        }
        if (sectionName) {
            for (JsonElement page : pageArray()) {
                JsonArray members = page.getAsJsonObject().getAsJsonArray("sections");
                for (int index = 0; index < members.size(); index++) if (oldSection.equals(members.get(index).getAsString())) members.set(index, new JsonPrimitive(value));
            }
            sectionId = value;
        }
        if (sectionName || lineName) {
            Set<String> next = new LinkedHashSet<>();
            for (String id : selectedIds) {
                if (sectionName && id.startsWith(oldSection + '/')) id = value + id.substring(oldSection.length());
                if (lineName && id.equals(oldSection + '/' + oldLine)) id = oldSection + '/' + value;
                next.add(id);
            }
            updateSelection(next);
        }
        if (lineName) lineId = value;
        return true;
    }

    @Override
    protected String fieldLabel(String field) {
        if (field.equals("objectPick")) return "Settings";
        if (field.equals("pageMode")) return "Automatic Pages";
        if (field.endsWith(".leftPage")) return "Left Click Page";
        if (field.endsWith(".rightPage")) return "Right Click Page";
        if (field.endsWith(".interaction.permission")) return "Permission";
        if (field.endsWith(".interaction.playerOnly")) return "Player Only";
        if (field.equals("pageHold")) return "Interval (Seconds)";
        if (field.equals("pageTransitionTime")) return "Duration (Seconds)";
        if (field.equals("pageTransition")) return "Style";
        if (field.equals("sectionPage")) return "Section Page";
        if (field.equals("placementPick")) return "World Placement";
        if (field.endsWith(".world")) return "World";
        if (field.endsWith(".textAnimation.frameMillis")) return "Step Time (Milliseconds)";
        if (field.endsWith(".textAnimation.width")) return "Visible Characters";
        if (field.equals("textResource")) return "Shared Text";
        if (field.startsWith("pose.")) return switch (field.substring(5)) { case "translation" -> "Position"; case "rotation" -> "Rotation"; default -> "Scale"; };
        if (field.equals("textPreset")) return "Text Animation";
        if (field.equals("propertyGroup")) return "Properties";
        if (field.equals("transformKind")) return "Transform";
        if (field.equals("animationPreset")) return "Animation";
        if (field.equals("animationCycle")) return "Cycle (Seconds)";

        if (field.endsWith(".id")) return "Name";
        if (field.endsWith(".projection")) return "Type";
        if (field.endsWith(".leftClick")) return "Left Click";
        if (field.endsWith(".rightClick")) return "Right Click";
        if (field.endsWith(".durationTicks")) return "Duration In Ticks";
        if (field.endsWith(".translation")) return "Position";
        if (field.endsWith(".rotation")) return "Rotation";
        if (field.endsWith(".scale")) return "Scale";
        if (field.contains(".transform.")) {
            String[] parts = field.split("\\.");
            String part = parts[parts.length - 2];
            String unit = part.equals("translation") ? "Blocks" : part.equals("rotation") ? "Degrees" : "Multiplier";
            return parts[parts.length - 1].toUpperCase() + " (" + unit + ')';
        }
        if (field.endsWith(".functionId")) return field.contains(".leftClick.") ? "Left Click Function" : "Right Click Function";
        if (field.endsWith(".inputs")) return field.contains(".leftClick.") ? "Left Click Inputs" : "Right Click Inputs";
        return super.fieldLabel(field.substring(field.lastIndexOf('.') + 1));
    }

    @Override
    protected String jsonResourceDescription(String field, String label) {
        if (field.equals("objectPick")) return "Open Hologram Or Page Settings. Select Objects Directly In The Preview.";
        if (field.equals("pageMode")) return "Off Keeps The Current Page Until A Click Or Flow Changes It. On Rotates Pages After The Interval. Save Applies This Setting To Player And World Holograms.";
        if (pageLinkField(field)) return "Switch The Clicked Hologram To A Page Before Running Its Action. Navigation Keeps That Page Until The Next Change.";
        if (runtimeFunctionBindingField(field)) return "Actions Use The Clicking Player. Functions Also Receive Hologram, Left Click And Location. Sneak To Click Nametags. World Holograms Use Normal Clicks.";
        if (field.equals("sectionPage")) return "All Pages Keeps This Section Visible While Other Pages Change. Choose A Specific Page To Show It Only There.";
        if (field.equals("pageHold")) return "Automatic Interval For Every Page. Changing This Value Updates All Pages. Mixed Keeps Existing Intervals Until Edited.";
        if (field.equals("pageTransitionTime")) return "Transition Time For Every Page. Changing This Value Updates All Pages. Mixed Keeps Existing Durations Until Edited.";
        if (field.equals("pageTransition")) return "Transition For Every Page. Changing This Choice Updates All Pages. Mixed Keeps Existing Transitions Until Edited.";
        if (field.endsWith(".transition")) return "Fade Changes Text Opacity. Depth Also Moves And Scales Both Pages. Items Fade Through Scale.";
        if (field.equals("placementPick")) return "Edit A Saved World Position. Save Applies Changes To The Server.";
        if (field.startsWith("placements.") && field.endsWith(".world")) return "World Containing This Saved Hologram.";
        if (field.equals("placements")) return "Saved World Positions. Each Placement Returns After A Server Restart.";
        if (field.equals("permission")) return "Automatically Attach To Players With This Permission. Leave Empty For Manual Use.";
        if (field.endsWith(".interaction.permission")) return "The Clicking Player Needs This Permission. Leave Empty To Allow Everyone.";
        if (field.endsWith(".interaction.playerOnly")) return "Only The Player Wearing This Nametag Can Click It. World Holograms Are Unaffected.";
        if (field.equals("priority")) return "Higher Values Win When A Player Matches Multiple Holograms.";
        if (field.equals("offsetY")) return "Height Above The Attachment In Blocks.";
        if (field.equals("viewRange")) return "Maximum Viewing Distance In Blocks.";
        if (field.equals("refreshTicks")) return "How Often Player Values Refresh. Twenty Ticks Equal One Second.";
        if (field.equals("animationPreset")) return "Choose A Motion Preset. Existing Saved Animations Keep Playing Until Replaced.";
        if (field.equals("animationCycle")) return "Seconds For One Full Motion Cycle.";
        if (field.equals("textPreset")) return "Animate This Text Directly. No Shared Text Resource Is Required.";
        if (field.equals("textResource")) return "Optionally Link Text That Is Reused Elsewhere.";
        if (field.endsWith(".text")) return "Supports Colors, Formatting And Values Such As {entity_name} And {player_name}.";
        if (field.endsWith(".projection")) return "Choose Text, An Entity Name, A Dropped Item, An Item Display Or A Block Display.";
        if (field.endsWith(".billboard")) return "Center Follows The Camera. Vertical Turns Sideways. Horizontal Tilts. Fixed Keeps Its Rotation.";
        if (field.endsWith(".item")) return "Use A Vanilla Item, ReSync Item Or Provider Item.";
        if (field.endsWith(".block")) return "Block States Are Supported, Such As minecraft:oak_log[axis=x].";
        if (field.endsWith(".itemTransform")) return "Choose The Item Pose Used By Minecraft.";
        if (field.endsWith(".textAnimation.frameMillis")) return "Time Between Text Steps. Smaller Values Animate Faster.";
        if (field.endsWith(".textAnimation.width")) return "Number Of Visible Characters In The Scrolling Window.";
        if (field.endsWith(".interaction.width")) return "Click Area Width In Blocks.";
        if (field.endsWith(".interaction.height")) return "Click Area Height In Blocks.";
        if (field.endsWith(".cooldownTicks")) return "Wait Between Click Actions. Twenty Ticks Equal One Second.";
        if (field.endsWith(".lineWidth")) return "Text Wraps After This Width In Minecraft Pixels.";
        if (field.endsWith(".backgroundColor")) return "Use #AARRGGBB. Set Alpha To 00 For A Transparent Background.";
        if (field.endsWith(".seeThrough")) return "Keep Text Visible Through Blocks.";
        return "";
    }

    @Override
    protected String resourceDisplayName() {
        FlowManager manager = FlowManager.getInstance();
        String id = resource.get("id").getAsString();
        return manager == null ? "Hologram" : manager.projectResourceName(serverId, ReSyncResourceType.HOLOGRAM_DEFINITION, id)
            .filter(name -> !name.equals(id)).orElse("Hologram");
    }

    @Override
    protected boolean resourcePanelSummaryVisible() {
        return false;
    }

    @Override
    protected boolean resourcePanelSaveButtonVisible() {
        return false;
    }

    @Override
    protected boolean hasResourceHistory() {
        return true;
    }

    @Override
    protected int previewLeftReserve() {
        return host != null ? host.studioContentBrowserWidth() : 0;
    }

    @Override
    protected void onResourceSnapshotRestored() {
        finishDrag(false);
        clickDrafts.entrySet().removeIf(entry -> {
            String owner = pathFor(entry.getKey().owner());
            JsonObject action = owner.isEmpty() ? null : jsonPathObject(owner + ".interaction." + entry.getKey().button());
            if (!entry.getValue().equals(action)) return true;
            entry.setValue(action);
            return false;
        });
        restorePlacement();
        repairSelection();
        previewVersion = Long.MIN_VALUE;
    }

    private void repairSelection() {
        Set<String> retained = selectedIds.stream().filter(id -> !pathFor(id).isEmpty()).collect(Collectors.toCollection(LinkedHashSet::new));
        updateSelection(retained);
        if (selection.equals("global")) return;
        JsonObject selected = null;
        for (JsonElement value : sections()) {
            if (value.isJsonObject() && value.getAsJsonObject().has("id")
                && sectionId.equals(value.getAsJsonObject().get("id").getAsString())) selected = value.getAsJsonObject();
        }
        if (selected == null) { selection = "global"; sectionId = ""; lineId = ""; updateSelection(Set.of()); return; }
        if (selection.equals("line")) {
            boolean found = false;
            for (JsonElement value : selected.getAsJsonArray("lines")) if (value.isJsonObject() && value.getAsJsonObject().has("id")
                && lineId.equals(value.getAsJsonObject().get("id").getAsString())) found = true;
            if (!found) { selection = "section"; lineId = ""; Set<String> next = new LinkedHashSet<>(selectedIds); next.add(sectionId + '/'); updateSelection(next); }
        }
        if (!List.of("content", "animation", "interaction").contains(propertyGroup)) propertyGroup = "content";
    }

    private void refreshPreview() {
        long version = collaborationEditVersion();
        OptionCatalogCache cache = OptionCatalogCache.getInstance();
        long itemRevision = 31 * cache.legacyRevision(serverId, ItemOptionCatalog.SOURCE)
            + cache.legacyRevision(serverId, "server:minecraft:material") + cache.lookupAcrossContexts(serverId, "server:custom_content:asset").revision();
        RichSprites sprites = GameAssetSprites.of(getGameAssets());
        long spritesNow = sprites.revision();
        long packNow = minecraftRenderScope() == null ? 0 : minecraftRenderScope().revision();
        if (previewVersion == version && itemVersion == itemRevision && spriteVersion == spritesNow && packVersion == packNow && appliedTextVersion == textVersion) return;
        boolean definitionChanged = previewVersion != version;
        boolean itemsChanged = itemVersion != itemRevision;
        boolean spritesChanged = spriteVersion != spritesNow;
        boolean packChanged = packVersion != packNow;
        packVersion = packNow;
        previewVersion = version;
        itemVersion = itemRevision;
        spriteVersion = spritesNow;
        appliedTextVersion = textVersion;
        try {
            if (definitionChanged) {
                preview = HologramDefinition.from(resource);
                boolean active = preview.pages().size() > 1 && (preview.pageMode().equals("automatic") || pages != null && (pages.automatic() || pages.transitioning())) || preview.sections().stream().anyMatch(section -> !section.animation().frames().isEmpty()
                    || section.lines().stream().anyMatch(line -> !line.animation().frames().isEmpty() || line.textAnimation().active()
                        || line.text().toLowerCase(Locale.ROOT).contains("%resync_animation")));
                if (startPlayback) { playing = active; startPlayback = false; }
                else if (!active) playing = false;
                poses = new HologramPose(preview);
                if (pages == null || !preview.pages().equals(previewPageDefinitions)) {
                    String shown = !pagePreviewRestore.isEmpty() ? pagePreviewRestore : pages == null ? "" : pages.targetPageId();
                    pagePreviewRestore = "";
                    boolean automatic = pages == null || !preview.pageMode().equals(previewPageMode) ? preview.pageMode().equals("automatic") : pages.automatic();
                    pages = new HologramPages(preview);
                    previewPageDefinitions = preview.pages(); previewPageMode = preview.pageMode();
                    previewPageOptions = preview.pages().stream().map(HologramDefinition.Page::id).toList();
                    if (!preview.pages().isEmpty()) pages.restore(previewPageOptions.contains(shown) ? shown : previewPageOptions.getFirst(), automatic, pageClock);
                    if (pageIndex() < 0) pageChoice = previewPageOptions.isEmpty() ? "" : previewPageOptions.getFirst();
                } else if (!preview.pageMode().equals(previewPageMode)) {
                    pages.automatic(preview.pageMode().equals("automatic"), pageClock);
                    previewPageMode = preview.pageMode();
                }
                pageStates.clear();
                contents.clear(); nodes.clear(); nodeVersions.clear(); renderedTexts.clear();
                prepareTextPreview();
            }
            if (preview == null) return;
            for (Section section : preview.sections()) for (Line line : section.lines()) {
                String key = section.id() + '/' + line.id();
                boolean textLine = line.projection().equals("text_display") || line.projection().equals("entity_name");
                if (!textLine && !definitionChanged && !itemsChanged) continue;
                if (textLine && !definitionChanged && !spritesChanged && !packChanged && liveText.getOrDefault(key, line.text()).equals(renderedTexts.get(key))) continue;
                MinecraftScene.Content content = switch (line.projection()) {
                    case "item_display", "item_entity" -> new MinecraftScene.Item(MinecraftRenderItem.of(line.item(), 1),
                        line.projection().equals("item_entity") ? "ground" : line.style().itemTransform(), line.projection().equals("item_entity"));
                    case "block_display" -> new MinecraftScene.Block(blockState(line.block()), 42);
                    default -> {
                        renderedTexts.put(key, liveText.getOrDefault(key, line.text()));
                        String value = liveText.getOrDefault(key, line.text()).replace("{entity_name}", showPlayer ? playerName : "").replace("{player_name}", showPlayer ? playerName : "")
                            .replace("{entity_uuid}", "00000000-0000-0000-0000-000000000000").replace("{health}", showPlayer ? "20" : "").replace("{max_health}", showPlayer ? "20" : "");
                        if (minecraftRenderScope() != null) value = minecraftRenderScope().text(value);
                        List<MinecraftScene.Span> spans = new ArrayList<>();
                        for (RichText.Glyph glyph : RichText.parse(value).glyphs()) {
                            RichStyle style = glyph.style();
                            RichSprites.Image image = glyph.sprite() == null ? null : sprites.resolve(glyph.sprite());
                            if (glyph.sprite() != null && image == null) continue;
                            spans.add(new MinecraftScene.Span(glyph.text(), style.font(), 0xFF000000 | (style.color() == null ? 0xFFFFFF : style.color()),
                                Boolean.TRUE.equals(style.bold()), Boolean.TRUE.equals(style.italic()), Boolean.TRUE.equals(style.underlined()),
                                Boolean.TRUE.equals(style.strikethrough()), Boolean.TRUE.equals(style.obfuscated()), image == null ? null : image.modelGlyph(), style.shadow()));
                        }
                        yield new MinecraftScene.Text(spans, line.style().lineWidth(), line.style().alignment(),
                            line.projection().equals("entity_name") ? 0x40000000 : (int) Long.parseLong(line.style().backgroundColor().substring(1), 16),
                            line.style().textShadow(), line.style().seeThrough(), line.projection().equals("entity_name"));
                    }
                };
                contents.put(key, content); contentVersion++;
                nodes.remove(key);
            }
            error = "";
        } catch (RenderPending pending) {
            packVersion = Long.MIN_VALUE;
            FrameSchedule.animate();
        } catch (RuntimeException failure) {
            preview = null;
            error = failure.getMessage() == null ? "Check Hologram Values" : failure.getMessage();
        }
    }

    private String blockState(String value) {
        String id = value.contains("[") ? value.substring(0, value.indexOf('[')) : value;
        OptionCatalogCache.CatalogLookup catalog = OptionCatalogCache.getInstance().lookup(serverId, "server:minecraft:material");
        OptionCatalogItem item = catalog.get(id);
        if (item == null) item = catalog.get(id.replace("minecraft:", ""));
        if (item == null) item = catalog.get(id.replace("minecraft:", "").toUpperCase());
        if (item == null || !(item.getMetadata().get("defaultState") instanceof String defaults)) return value;
        Map<String, String> properties = new TreeMap<>();
        for (String state : List.of(defaults, value)) {
            int start = state.indexOf('[');
            if (start < 0 || !state.endsWith("]")) continue;
            for (String entry : state.substring(start + 1, state.length() - 1).split(",")) {
                String[] pair = entry.split("=", 2);
                if (pair.length == 2) properties.put(pair[0].trim(), pair[1].trim());
            }
        }
        String material = defaults.contains("[") ? defaults.substring(0, defaults.indexOf('[')) : defaults;
        return properties.isEmpty() ? material : material + '[' + properties.entrySet().stream().map(entry -> entry.getKey() + '=' + entry.getValue()).collect(Collectors.joining(",")) + ']';
    }

    private void prepareTextPreview() {
        List<TextLine> lines = new ArrayList<>();
        for (Section section : preview.sections()) for (Line line : section.lines()) {
            if (!line.projection().equals("text_display") && !line.projection().equals("entity_name")) continue;
            lines.add(new TextLine(section.id() + '/' + line.id(), line.text(), line.textAnimation()));
        }
        String reference = showPlayer ? "steve" : "world";
        if (previewTextLines.equals(lines) && previewReference.equals(reference)) return;
        previewTextLines = List.copyOf(lines); previewReference = reference; textPreviewVersion++;
        previewRequest++; previewCancel.run(); previewPending = false; previewRequestedAt = 0;
        liveText.clear(); textVersion++;
        List<String> keys = new ArrayList<>(), values = new ArrayList<>();
        JsonArray descriptors = new JsonArray();
        for (TextLine line : lines) {
            keys.add(line.key()); values.add(line.text());
            JsonObject descriptor = new JsonObject();
            descriptor.addProperty("text", line.text());
            descriptor.add("textAnimation", JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(line.animation()))));
            descriptors.add(descriptor);
        }
        previewTextKeys = List.copyOf(keys);
        previewSeparator = "\uE010" + UUID.randomUUID() + "\uE011";
        previewText = String.join(previewSeparator, values);
        JsonObject options = new JsonObject();
        options.addProperty("separator", previewSeparator);
        options.addProperty("reference", reference);
        options.add("lines", descriptors);
        previewOptions = options.toString();
    }

    private void requestLiveText(long now) {
        if (previewPending && now - previewRequestedAt > 5000) {
            previewRequest++;
            previewCancel.run(); previewPending = false; previewRequestedAt = now;
        }
        if (preview == null || disposed || previewTextKeys.isEmpty()) return;
        if (previewPending) { FrameSchedule.deadline(previewRequestedAt + 5000); return; }
        if (now - previewRequestedAt < 50) { FrameSchedule.deadline(previewRequestedAt + 50); return; }
        FlowManager manager = FlowManager.getInstance();
        ReSyncFlowClient client = manager == null ? null : manager.ensureReSyncFlowClient(serverId);
        if (client == null || !client.isConnectedState()) return;
        long edit = textPreviewVersion, lifecycle = collaborationLifecycle(), request = ++previewRequest;
        long timeMillis = Math.max(0, (long) (clock * 50));
        previewPending = true; previewRequestedAt = now;
        previewCancel = client.requestPlaceholderPreviewTask(previewText, true, timeMillis, showPlayer, previewOptions, rendered -> {
            if (request != previewRequest) return;
            previewPending = false;
            FrameSchedule.request();
            if (disposed || lifecycle != collaborationLifecycle() || edit != textPreviewVersion
                || manager.ensureReSyncFlowClient(serverId) != client || !playing && timeMillis != Math.max(0, (long) (clock * 50))) return;
            String[] lines = rendered.split(Pattern.quote(previewSeparator), -1);
            if (lines.length != previewTextKeys.size()) return;
            boolean changed = false;
            for (int index = 0; index < lines.length; index++) if (!lines[index].equals(liveText.put(previewTextKeys.get(index), lines[index]))) changed = true;
            if (changed) textVersion++;
        });
    }

    private void prepareGlyphs() {
        MinecraftScene.FontMetrics metrics = scene.fontMetrics();
        if (glyphContentVersion == contentVersion && glyphMetrics == metrics) return;
        glyphContentVersion = contentVersion;
        Set<String> keys = new LinkedHashSet<>();
        for (Section section : preview.sections()) for (Line line : section.lines()) {
            String key = section.id() + '/' + line.id();
            if (line.textAnimation().spatial() && contents.get(key) instanceof MinecraftScene.Text text) {
                keys.add(key); glyphPreview.prepare(key, text, metrics);
            }
        }
        spatialKeys = Set.copyOf(keys);
        glyphPreview.retain(spatialKeys);
        Map<String, Set<Integer>> request = glyphPreview.request();
        if (request != glyphRequest) { glyphRequest = request; scene.fontMetrics(request); }
        metrics = scene.fontMetrics();
        glyphMetrics = metrics;
        for (String key : spatialKeys) glyphPreview.prepare(key, (MinecraftScene.Text) contents.get(key), metrics);
        fontCaptureError = "";
        for (String key : spatialKeys) {
            String diagnostic = glyphPreview.diagnostic(key);
            if (!diagnostic.isBlank()) { fontCaptureError = diagnostic; break; }
        }
        if (!spatialKeys.isEmpty() && !metrics.ready() && !metrics.failed()) FrameSchedule.animate();
    }

    private boolean captureFonts() {
        if (spatialKeys.isEmpty()) {
            if (resource.has("fonts")) removeJsonPath("fonts");
            saveFonts = false;
            return true;
        }
        MinecraftScene.FontMetrics metrics = scene.fontMetrics();
        if (!metrics.ready()) {
            if (metrics.failed()) { saveFonts = false; new Notification("Font Metrics Unavailable", metrics.diagnostic(), Notification.Type.ERROR); }
            else { saveFonts = true; saveFontVersion = collaborationEditVersion(); FrameSchedule.animate(); }
            return false;
        }
        JsonArray fonts = new JsonArray();
        metrics.fonts().forEach((name, glyphs) -> {
            Map<Integer, HologramDefinition.GlyphAdvance> advances = new LinkedHashMap<>();
            glyphs.forEach((point, advance) -> advances.put(point, new HologramDefinition.GlyphAdvance(advance.advance(), advance.boldOffset())));
            fonts.add(JsonParser.parseString(CanonicalJson.canonicalize(HologramDefinition.value(new HologramDefinition.FontMetrics(name, Long.toString(metrics.revision()), advances)))));
        });
        if (!fonts.equals(resource.get("fonts"))) {
            putJsonPathElement("fonts", fonts);
        }
        saveFonts = false;
        return true;
    }

    private void completeFontSave() {
        if (!saveFonts) return;
        saveFonts = false;
        if (saveFontVersion == collaborationEditVersion()) save();
        else new Notification("Hologram Changed", "Font Loading Finished. Save Again To Include Your Latest Changes.", Notification.Type.INFO);
    }

    @Override
    protected void save() {
        if (deferResourceMutation(this::save)) return;
        finishDrag(true);
        refreshPreview();
        if (!error.isEmpty()) { new Notification("Check Hologram", error, Notification.Type.ERROR); return; }
        prepareGlyphs();
        if (!captureFonts()) return;
        super.save();
    }

    private void select(String section, String line) {
        applySelection(section.isBlank() ? Set.of() : Set.of(section + '/' + line), section + '/' + line);
    }

    private void updateSelection(Set<String> values) {
        viewport.setSelection(values);
        viewport.setPrimarySelection(sectionId.isEmpty() ? "" : sectionId + '/' + lineId);
        selectedIds = viewport.selection();
    }

    private void applySelection(Set<String> values, String preferred) {
        applySelection(values, preferred, true);
    }

    private void applySelection(Set<String> values, String preferred, boolean refresh) {
        finishDrag(false);
        Set<String> next = new LinkedHashSet<>();
        for (String id : values) if (!pathFor(id).isEmpty() && (id.endsWith("/") || !values.contains(id.substring(0, id.indexOf('/') + 1)))) next.add(id);
        String primary = next.contains(preferred) ? preferred : next.isEmpty() ? "" : next.iterator().next();
        int split = primary.indexOf('/');
        sectionId = split < 0 ? "" : primary.substring(0, split);
        lineId = split < 0 ? "" : primary.substring(split + 1);
        selection = sectionId.isBlank() ? "global" : lineId.isBlank() ? "section" : "line";
        pageEditor = false;
        if (!List.of("content", "animation", "interaction").contains(propertyGroup)) propertyGroup = "content";
        updateSelection(next);
        if (refresh) reloadFields();
    }

    private void deleteSelection() {
        if (deferResourceMutation(this::deleteSelection)) return;
        JsonArray next = sections().deepCopy();
        Set<String> removed = new LinkedHashSet<>();
        for (int sectionIndex = next.size() - 1; sectionIndex >= 0; sectionIndex--) {
            JsonObject section = next.get(sectionIndex).getAsJsonObject();
            String id = section.get("id").getAsString();
            JsonArray lines = section.getAsJsonArray("lines");
            if (!selectedIds.contains(id + '/')) {
                for (int index = lines.size() - 1; index >= 0; index--) if (selectedIds.contains(id + '/' + lines.get(index).getAsJsonObject().get("id").getAsString())) lines.remove(index);
            }
            if (selectedIds.contains(id + '/') || lines.isEmpty()) { next.remove(sectionIndex); removed.add(id); }
        }
        if (next.isEmpty()) { new Notification("Keep One Object", "A Hologram Needs At Least One Object", Notification.Type.WARN); return; }
        captureResourceSnapshot();
        for (String section : removed) assignSectionPage(section, "$all");
        putJsonPathElement("sections", next);
        previewVersion = Long.MIN_VALUE;
        select("", "");
    }

    private void action(String id) {
        if (gizmo.active()) finishDrag(true);
        if (Set.of("section", "text", "item", "block", "delete", "up", "down").contains(id) && deferResourceMutation(() -> action(id))) return;
        if (Set.of("delete", "up", "down").contains(id) && selection.equals("global")) return;
        switch (id) {
            case "settings" -> { pageEditor = false; select("", ""); }
            case "section" -> {
                String page = addPage();
                int count = sections().size();
                editStructure("addSection");
                if (sections().size() > count) { if (!page.isEmpty()) assignSectionPage(sectionId, page); select(sectionId, ""); }
            }
            case "text", "item", "block" -> {
                String page = addPage();
                boolean newSection = sections().isEmpty() || selection.equals("global") || pageEditor && !sectionPage(sectionId).equals(page);
                pageEditor = false;
                if (newSection) {
                    int count = sections().size();
                    editStructure("addSection");
                    if (sections().size() == count) return;
                    lineId = lines().get(0).getAsJsonObject().get("id").getAsString();
                    if (!page.isEmpty()) assignSectionPage(sectionId, page);
                } else {
                    int count = lines().size();
                    editStructure("addLine");
                    if (lines().size() == count) return;
                }
                JsonObject value = lines().get(lineIndex()).getAsJsonObject();
                if (newSection && id.equals("text")) value.addProperty("text", "New Line");
                if (id.equals("item")) { value.addProperty("projection", "item_display"); value.addProperty("item", "minecraft:diamond"); }
                if (id.equals("block")) { value.addProperty("projection", "block_display"); value.addProperty("block", "minecraft:stone"); }
                if (!newSection) stackAddedLine(value);
                previewVersion = Long.MIN_VALUE;
                frameCamera = true;
                select(sections().get(sectionIndex()).getAsJsonObject().get("id").getAsString(), lineId);
            }
            case "delete" -> deleteSelection();
            case "up" -> editStructure(selection.equals("section") ? "moveSectionUp" : "moveLineUp");
            case "down" -> editStructure(selection.equals("section") ? "moveSectionDown" : "moveLineDown");
            case "play" -> playing = !playing;
            case "anchor" -> {
                showPlayer = !showPlayer; nodeVersions.clear();
                previewRequest++; previewCancel.run(); previewPending = false; previewRequestedAt = 0;
                renderedTexts.clear(); appliedTextVersion = Long.MIN_VALUE;
                prepareTextPreview(); frameCamera = true;
            }
            case "reset" -> {
                frameCamera = true; clock = 0; pageClock = 0; playing = false;
                if (pages != null && !preview.pages().isEmpty()) pages.restore(preview.pages().getFirst().id(), preview.pageMode().equals("automatic"), 0);
            }
            case "view" -> {
                viewport.setThreeDimensions(!viewport.threeDimensions());
                frameCamera = true;
            }
            default -> throw new IllegalArgumentException("Unknown Viewport Action");
        }
    }

    private HologramPages.State pageState(String section) {
        return pages.section(section);
    }

    private void prepareScene(long now) {
        if (!viewport.selecting()) viewport.setSelection(selectedIds);
        if (lastTime == 0) lastTime = now;
        if (playing) { double elapsed = Math.min(200, now - lastTime) / 50.0; clock += elapsed; pageClock += elapsed; }
        lastTime = now;
        scene.time(clock);
        if (gizmo.active() && dragVersion != collaborationEditVersion()) finishDrag(false);
        poses.updateBases(clock, 0, 0, previewPoses());
        pages.update(pageClock);
        List<MinecraftScene.Node> current = new ArrayList<>();
        if (showPlayer) {
            var entity = subject.previewEntity();
            if (entity != null) {
                if (!entity.equals(bodyEntity)) { bodyEntity = entity; body = new MinecraftScene.Node("$player", new MinecraftScene.Body(entity), new Matrix4f().rotateY((float) Math.PI), "fixed", false, 0); }
                current.add(body);
            }
        }
        for (Section section : preview.sections()) {
            HologramPages.State page = pageState(section.id());
            boolean pageChanged = !page.equals(pageStates.put(section.id(), page));
            for (Line line : section.lines()) {
                String key = section.id() + '/' + line.id();
                boolean display = line.projection().endsWith("display");
                HologramPose.Projection projected = poses.project(section.id(), line.id(), page, !showPlayer && display);
                HologramPose.Frame frame = projected.content();
                MinecraftScene.Node node = nodes.get(key);
                if (node == null || pageChanged || nodeVersions.getOrDefault(key, Long.MIN_VALUE) != frame.version()) {
                    Matrix4f pose = new Matrix4f().set(frame.matrix());
                    if (display) {
                        if (!line.projection().equals("text_display")) pose.scale((float) page.opacity());
                        if (showPlayer) pose = new Matrix4f().translate(0, (float) preview.offsetY(), 0).mul(pose);
                        node = new MinecraftScene.Node(key, contents.get(key), pose, line.style().billboard(), !line.projection().equals("text_display") && line.style().glow(),
                            Integer.parseInt(line.style().glowColor().substring(1), 16), (float) projected.anchor().x(),
                            (showPlayer ? 1.8f : (float) preview.offsetY()) + (float) projected.anchor().y(), (float) projected.anchor().z(), (float) page.opacity());
                    } else {
                        float anchor = (showPlayer ? 1.8f : 0) + (float) preview.offsetY();
                        node = new MinecraftScene.Node(key, contents.get(key), new Matrix4f(), line.projection().equals("entity_name") ? "center" : "fixed",
                            line.projection().equals("item_entity") && line.style().glow(), 0xFFFFFF, pose.get(12), anchor + pose.get(13) + (line.projection().equals("entity_name") ? 0.5f : 0), pose.get(14), page.opacity() >= 0.5 ? 1 : 0);
                    }
                    nodes.put(key, node); nodeVersions.put(key, frame.version());
                }
                if (page.active() && node.opacity() > 0) current.addAll(glyphPreview.nodes(key, node, line.textAnimation(), clock));
            }
        }
        if (!current.equals(scene.nodes())) scene.nodes(current);
    }

    private MinecraftTransform.Vector vector(HologramDefinition.Vector value) {
        return new MinecraftTransform.Vector(value.x(), value.y(), value.z());
    }

    private MinecraftTransform.Pose pose(HologramDefinition.Transform value) {
        return new MinecraftTransform.Pose(vector(value.translation()), vector(value.rotation()), vector(value.scale()));
    }

    private Matrix4f matrix(HologramDefinition.Transform value) { return pose(value).matrix(); }

    private HologramDefinition.Transform transform(MinecraftTransform.Pose value) {
        return new HologramDefinition.Transform(new HologramDefinition.Vector(value.translation().x(), value.translation().y(), value.translation().z()),
            new HologramDefinition.Vector(value.rotation().x(), value.rotation().y(), value.rotation().z()),
            new HologramDefinition.Vector(value.scale().x(), value.scale().y(), value.scale().z()));
    }

    private record ObjectPose(String id, HologramDefinition.Transform base, Matrix4f parent, Matrix4f facing, Matrix4f animation, MinecraftTransform.Vector origin) { }

    private List<ObjectPose> selectedPoses() {
        List<ObjectPose> result = new ArrayList<>();
        if (preview == null) return result;
        for (Section section : preview.sections()) {
            if (!pageState(section.id()).active()) continue;
            boolean whole = selectedIds.contains(section.id() + '/');
            for (Line line : section.lines()) {
                String id = section.id() + '/' + line.id();
                if (!whole && !selectedIds.contains(id)) continue;
                MinecraftScene.Node node = nodes.get(id);
                if (node == null) continue;
                boolean display = line.projection().endsWith("display");
                HologramPages.State page = pageState(section.id());
                HologramDefinition.Transform base = dragValues.getOrDefault(whole ? section.id() + '/' : id, whole ? section.transform() : line.transform());
                Matrix4f animation = matrix((whole ? section.animation() : line.animation()).at(clock));
                Matrix4f sectionPose = new Matrix4f().set(poses.section(section.id()).matrix());
                Matrix4f transition = matrix(page.transform());
                Matrix4f previous = new Matrix4f(transition).mul(sectionPose);
                HologramPose.Frame centered = poses.project(section.id(), "", page, false).content();
                float[] around = transition.values();
                around[12] += centered.x() - previous.get(12);
                around[13] += centered.y() - previous.get(13);
                around[14] += centered.z() - previous.get(14);
                Matrix4f parent = new Matrix4f().translate(0, showPlayer ? 1.8f : (float) preview.offsetY(), 0);
                if (display) {
                    parent.mul(scene.billboard(node));
                    if (showPlayer) parent.translate(0, (float) preview.offsetY(), 0);
                } else {
                    if (showPlayer) parent.translate(0, (float) preview.offsetY(), 0);
                    if (line.projection().equals("entity_name")) parent.translate(0, 0.5f, 0);
                }
                parent.mul(new Matrix4f().set(around));
                if (!whole) parent.mul(sectionPose);
                Matrix4f facing = parent;
                if (!showPlayer && display) {
                    HologramPose.Projection projected = poses.project(section.id(), whole ? "" : line.id(), page, true);
                    Matrix4f rendered = new Matrix4f().translate((float) projected.anchor().x(), (float) (preview.offsetY() + projected.anchor().y()), (float) projected.anchor().z())
                        .mul(scene.billboard(node)).mul(new Matrix4f().set(projected.content().matrix()));
                    MinecraftTransform.Vector origin = new MinecraftTransform.Vector(rendered.get(12), rendered.get(13), rendered.get(14));
                    Matrix4f local = matrix(base).mul(animation);
                    Matrix4f basis = new Matrix4f().scale((float) page.transform().scale().x(), (float) page.transform().scale().y(), (float) page.transform().scale().z());
                    if (!whole) basis.mul(sectionPose);
                    parent = atOrigin(basis, local, origin);
                    facing = atOrigin(new Matrix4f(scene.billboard(node)).mul(basis), local, origin);
                }
                Matrix4f world = new Matrix4f(parent).mul(matrix(base)).mul(animation);
                result.add(new ObjectPose(whole ? section.id() + '/' : id, base, parent, facing, animation,
                    new MinecraftTransform.Vector(world.get(12), world.get(13), world.get(14))));
                if (whole) break;
            }
        }
        return result;
    }

    private Matrix4f atOrigin(Matrix4f basis, Matrix4f local, MinecraftTransform.Vector origin) {
        float[] values = basis.values();
        values[12] = (float) origin.x() - values[0] * local.get(12) - values[4] * local.get(13) - values[8] * local.get(14);
        values[13] = (float) origin.y() - values[1] * local.get(12) - values[5] * local.get(13) - values[9] * local.get(14);
        values[14] = (float) origin.z() - values[2] * local.get(12) - values[6] * local.get(13) - values[10] * local.get(14);
        return new Matrix4f().set(values);
    }

    private MinecraftTransform.Vector pivot(List<ObjectPose> values) {
        double x = 0, y = 0, z = 0;
        for (ObjectPose value : values) { x += value.origin().x(); y += value.origin().y(); z += value.origin().z(); }
        return new MinecraftTransform.Vector(x / values.size(), y / values.size(), z / values.size());
    }

    private MinecraftGizmo.Tool tool() {
        return switch (transformKind) { case "rotation" -> MinecraftGizmo.Tool.ROTATE; case "scale" -> MinecraftGizmo.Tool.SCALE; default -> MinecraftGizmo.Tool.MOVE; };
    }

    private void prepareGizmo() {
        if (selection.equals("global") || preview == null || pageEditor || viewport.selecting()) { scene.gizmo(null); return; }
        scene.gizmo(gizmo);
        List<String> allowed = customSelectorOptions("transformKind");
        if (!allowed.contains(transformKind)) transformKind = "translation";
        long version = 1;
        for (Section section : preview.sections()) {
            if (selectedIds.contains(section.id() + '/')) version = 31 * version + poses.section(section.id()).version();
            for (Line line : section.lines()) if (selectedIds.contains(section.id() + '/' + line.id())) version = 31 * version + poses.line(section.id(), line.id()).version();
            version = 31 * version + pageState(section.id()).hashCode();
        }
        if (gizmoStamp == collaborationEditVersion() && gizmoPoseVersion == version && gizmoIds.equals(selectedIds)
            && gizmoTool.equals(transformKind) && gizmoSelection.equals(Boolean.toString(showPlayer)) && scene.camera().equals(gizmoCamera)) return;
        gizmoStamp = collaborationEditVersion(); gizmoPoseVersion = version; gizmoIds = Set.copyOf(selectedIds);
        gizmoTool = transformKind; gizmoSelection = Boolean.toString(showPlayer); gizmoCamera = scene.camera();
        List<ObjectPose> values = selectedPoses();
        if (values.isEmpty()) { scene.gizmo(null); return; }
        MinecraftTransform.Vector origin = pivot(values);
        gizmo.configure(new Matrix4f().translate((float) origin.x(), (float) origin.y(), (float) origin.z()), tool());
    }

    private void beginDrag() {
        playing = false;
        dragVersion = collaborationEditVersion();
        dragPose = editedPose(); dragCurrent = dragPose;
        dragStarts.clear(); dragValues.clear(); dragEdits.clear(); gizmoError = "";
        List<ObjectPose> values = selectedPoses();
        if (values.isEmpty()) { gizmo.end(); return; }
        MinecraftTransform.Vector center = pivot(values);
        for (ObjectPose value : values) {
            dragStarts.put(value.id(), value.base()); dragValues.put(value.id(), value.base());
            dragEdits.put(value.id(), new MinecraftTransform.Edit(pose(value.base()), value.parent(), value.facing(), value.animation(), center));
        }
    }

    private void applyGizmo(MinecraftGizmo.Delta delta, boolean snap) {
        if (delta == null || dragEdits.isEmpty()) return;
        if (collaborationEditVersion() != dragVersion) { finishDrag(false); return; }
        if (snap) {
            double step = tool() == MinecraftGizmo.Tool.ROTATE ? 15 : 0.1;
            delta = new MinecraftGizmo.Delta((float) (Math.round(delta.x() / step) * step), (float) (Math.round(delta.y() / step) * step), (float) (Math.round(delta.z() / step) * step));
        }
        Map<String, HologramDefinition.Transform> next = new LinkedHashMap<>();
        try {
            for (var entry : dragEdits.entrySet()) {
                MinecraftTransform.Result result = entry.getValue().apply(tool(), delta);
                if (!result.exact()) { gizmoError = tool() == MinecraftGizmo.Tool.ROTATE ? "This Parent Scale Cannot Preserve A World Rotation. Adjust Rotation Values Instead." : "This Parent Has A Zero Scale. Restore Its Scale Before Moving Or Resizing."; return; }
                next.put(entry.getKey(), transform(result.pose()));
            }
        } catch (IllegalArgumentException invalid) { gizmoError = "Keep Position Within 64 Blocks And Scale Between 0.01 And 16"; return; }
        gizmoError = "";
        dragValues.clear(); dragValues.putAll(next);
        dragCurrent = dragValues.get(sectionId + '/' + (selection.equals("section") ? "" : lineId));
        FrameSchedule.request();
    }

    private String pathFor(String id) {
        int split = id.indexOf('/');
        if (split < 0) return "";
        for (int sectionIndex = 0; sectionIndex < sections().size(); sectionIndex++) {
            JsonObject section = sections().get(sectionIndex).getAsJsonObject();
            if (!id.substring(0, split).equals(section.get("id").getAsString())) continue;
            if (split == id.length() - 1) return "sections." + sectionIndex;
            JsonArray lines = section.getAsJsonArray("lines");
            for (int lineIndex = 0; lineIndex < lines.size(); lineIndex++) if (id.substring(split + 1).equals(lines.get(lineIndex).getAsJsonObject().get("id").getAsString())) {
                return "sections." + sectionIndex + ".lines." + lineIndex;
            }
        }
        return "";
    }

    private void writePoses(Map<String, HologramDefinition.Transform> values, long version) {
        if (version != collaborationEditVersion()) return;
        if (deferResourceMutation(() -> writePoses(values, version))) return;
        captureResourceSnapshot();
        values.forEach((id, value) -> { String path = pathFor(id); if (!path.isEmpty()) putJsonPathElement(path + ".transform", poseJson(value)); });
    }

    private void finishDrag(boolean commit) {
        boolean changed = commit && !dragValues.equals(dragStarts) && collaborationEditVersion() == dragVersion;
        Map<String, HologramDefinition.Transform> values = changed ? Map.copyOf(dragValues) : Map.of();
        long version = dragVersion;
        gizmo.end(); dragPose = null; dragCurrent = null;
        dragStarts.clear(); dragValues.clear(); dragEdits.clear();
        if (changed) writePoses(values, version);
    }

    private void fitCamera() {
        double bottom = showPlayer ? 0 : Double.POSITIVE_INFINITY, top = showPlayer ? 1.8 : Double.NEGATIVE_INFINITY;
        double left = showPlayer ? -0.4 : Double.POSITIVE_INFINITY, right = showPlayer ? 0.4 : Double.NEGATIVE_INFINITY;
        double near = showPlayer ? -0.3 : Double.POSITIVE_INFINITY, far = showPlayer ? 0.3 : Double.NEGATIVE_INFINITY;
        double anchor = (showPlayer ? 1.8 : 0) + preview.offsetY();
        for (Section section : preview.sections()) for (Line line : section.lines()) {
            HologramPose.Frame frame = poses.line(section.id(), line.id());
            double height = line.projection().equals("text_display") ? 0.25 * Math.max(1, line.text().split("\\n", -1).length) * line.transform().scale().y() : line.transform().scale().y();
            bottom = Math.min(bottom, anchor + frame.y() - (line.projection().startsWith("item_") ? height / 2 : 0));
            top = Math.max(top, anchor + frame.y() + height);
            double width = line.projection().equals("text_display") ? Math.min(line.style().lineWidth() * 0.025, line.text().replaceAll("<[^>]+>", "").length() * 0.15) * line.transform().scale().x() : line.transform().scale().x();
            left = Math.min(left, frame.x() - width / 2); right = Math.max(right, frame.x() + width / 2);
            near = Math.min(near, frame.z() - 0.5); far = Math.max(far, frame.z() + 0.5);
        }
        viewport.frame(left, bottom, near, right, top, far);
        frameCamera = false;
    }

    private void refreshVectorInputs() {
        syncingFields = true;
        try { vectorInputs.forEach((field, input) -> { if (!input.isFocused()) input.setText(jsonPathText(field)); }); }
        finally { syncingFields = false; }
    }

    private void drawButton(IDrawContext context, String id, int x, int y, int mouseX, int mouseY) {
        AnimatedWidget button = viewportButtons.get(id);
        button.setPosition(x, y);
        button.render(context, mouseX, mouseY, 0);
        visibleButtons.add(button);
    }

    @Override
    protected void renderResourcePreview(IDrawContext context, int x, int y, int width, int height, int mouseX, int mouseY, int text, int muted) {
        x -= 10; y -= 8; width += 20; height += 16;
        long now = System.currentTimeMillis();
        followPeer();
        if (playing) FrameSchedule.animate();
        refreshPreview();
        syncPreviewControls();
        visibleButtons.clear();
        selectionButtons.clear();
        boolean pageControls = !previewPageOptions.isEmpty();
        int headerHeight = (pageControls || pageEditor) && width < (pageEditor ? 320 : 280) ? 42 : 20;
        viewportX = x; viewportY = y + headerHeight + 4; viewportWidth = Math.max(1, width); viewportHeight = Math.max(1, height - headerHeight - 32);
        drawViewportHeader(context, x, y, width, mouseX, mouseY, muted);
        if (preview == null) { context.drawText(error, x + 8, y + 8, text, false); return; }
        viewport.setBounds(viewportX, viewportY, viewportWidth, viewportHeight);
        prepareGlyphs();
        prepareScene(now);
        if (frameCamera) fitCamera();
        if (gizmo.active()) refreshVectorInputs();
        prepareGizmo();
        requestLiveText(now);
        viewport.render(context, mouseX, mouseY, 0);
        drawPeerSelections(context);
        drawSelectionControls(context, mouseX, mouseY);
        String status = !gizmoError.isBlank() ? gizmoError : !fontCaptureError.isBlank() ? fontCaptureError : scene.diagnostic();
        if (status.isBlank() && !preview.pages().isEmpty() && preview.pages().get(pages.page()).sections().isEmpty()) status = "This Page Has No Exclusive Objects. Assign A Section To This Page To Add Them.";
        if (!status.isBlank()) context.drawText(status, viewportX + 6, viewportY + 6, muted, false);
        timelineY = viewportY + viewportHeight + 4;
        viewportButtons.get("play").setSelected(playing);
        viewportButtons.get("play").setHint(playing ? "Pause" : "Play");
        ((IconButton) viewportButtons.get("anchor")).setIcon(showPlayer ? "steve.png" : "world.png");
        viewportButtons.get("view").setMessage(viewport.threeDimensions() ? "3D" : "2D");
        drawButton(context, "play", viewportX, timelineY, mouseX, mouseY);
        drawButton(context, "anchor", viewportX + 22, timelineY, mouseX, mouseY);
        drawButton(context, "view", viewportX + 44, timelineY, mouseX, mouseY);
        drawButton(context, "reset", viewportX + viewportWidth - 18, timelineY, mouseX, mouseY);
        selectedPreset();
        boolean pageTimeline = pages.automatic() && !preview.pages().isEmpty();
        int cycle = pageTimeline ? pages.cycleTicks() : 0;
        if (cycle == 0 && selection.equals("line") && animationValue.frames().isEmpty() && textAnimation().active()) {
            cycle = textAnimation().spatial() ? (int) Math.ceil(HologramGlyphMotion.cycleTicks(textAnimation())) : 80;
        }
        timeline.setState(selection.equals("global") ? "global" : selectedPath(), animationValue, pageTimeline ? pages.cycleTick() : clock, playing, cycle);
        timeline.setBounds(viewportX + 78, timelineY, Math.max(30, viewportWidth - 100), 18);
        timeline.render(context, mouseX, mouseY, 0);
        if (saveFonts && (scene.fontMetrics().ready() || scene.fontMetrics().failed())) completeFontSave();
    }

    private void syncPreviewControls() {
        boolean available = pages != null && !previewPageOptions.isEmpty();
        previewPages.active = available;
        viewportButtons.get("pagePrevious").active = available && previewPageOptions.size() > 1;
        viewportButtons.get("pageNext").active = available && previewPageOptions.size() > 1;
        if (available) {
            String shown = pages.targetPageId();
            if (pageEditor && !pageChoice.equals(shown)) { pageChoice = shown; reloadFields(); }
            if (pagePreviewItems != previewPageOptions || !pagePreviewSelected.equals(shown)) {
                syncingPagePreview = true;
                try { previewPages.setItems(previewPageOptions, shown); }
                finally { syncingPagePreview = false; }
                pagePreviewItems = previewPageOptions;
                pagePreviewSelected = shown;
            }
        } else if (!pagePreviewItems.isEmpty()) {
            syncingPagePreview = true;
            try { previewPages.setItems(List.of(), null); }
            finally { syncingPagePreview = false; }
            pagePreviewItems = List.of();
            pagePreviewSelected = "";
        }
        boolean selected = !selection.equals("global") && !pageEditor;
        List<String> tools = selected ? customSelectorOptions("transformKind") : List.of();
        for (String name : List.of("move", "rotate", "scale")) {
            String tool = name.equals("move") ? "translation" : name.equals("rotate") ? "rotation" : "scale";
            AnimatedWidget button = viewportButtons.get(name);
            button.active = selected && tools.contains(tool);
            button.setSelected(transformKind.equals(tool));
        }
        int index = selection.equals("section") ? sectionIndex() : lineIndex();
        int count = selection.equals("section") ? sections().size() : lines().size();
        viewportButtons.get("up").active = selected && selectedIds.size() == 1 && index > 0;
        viewportButtons.get("down").active = selected && selectedIds.size() == 1 && index + 1 < count;
        viewportButtons.get("delete").active = selected && (selectedIds.size() > 1 || sections().size() > 1 || lines().size() > 1);
        viewportButtons.get("pageAdd").active = pageArray().size() < 16;
        viewportButtons.get("pageRemove").active = pageIndex() >= 0;
    }

    private void drawSelectionControls(IDrawContext context, int mouseX, int mouseY) {
        if (pageEditor || selectedIds.isEmpty() || viewport.dragging() || viewportWidth < 26 || viewportHeight < 26) return;
        float left = Float.POSITIVE_INFINITY, top = Float.POSITIVE_INFINITY;
        float right = Float.NEGATIVE_INFINITY, bottom = Float.NEGATIVE_INFINITY;
        for (MinecraftScene.Pick pick : scene.picks()) {
            if (!Float.isFinite(pick.left()) || !Float.isFinite(pick.top()) || !Float.isFinite(pick.right()) || !Float.isFinite(pick.bottom())) continue;
            if (!scene.isSelected(pick.id()) || pick.right() < 0 || pick.bottom() < 0 || pick.left() > viewportWidth || pick.top() > viewportHeight) continue;
            left = Math.min(left, pick.left()); top = Math.min(top, pick.top());
            right = Math.max(right, pick.right()); bottom = Math.max(bottom, pick.bottom());
        }
        if (!Float.isFinite(left) || !Float.isFinite(top) || !Float.isFinite(right) || !Float.isFinite(bottom)) return;
        List<String> controls = selectedIds.size() > 1 ? List.of("delete") : List.of("up", "down", "delete");
        int extent = controls.size() * 22 - 4;
        boolean horizontal = viewportHeight < extent + 8;
        int width = horizontal ? extent : 18, height = horizontal ? 18 : extent;
        if (width > viewportWidth - 8 || height > viewportHeight - 8) return;
        int x = (int) Math.ceil(Math.min(viewportWidth - 4, right)) + 8;
        int y = (int) Math.floor(Math.max(4, top) + Math.max(0, Math.min(viewportHeight - 4, bottom) - Math.max(4, top) - height) / 2);
        if (horizontal) {
            x = (int) Math.floor(left + (right - left - width) / 2);
            y = (int) Math.ceil(bottom) + 8;
            if (y + height > viewportHeight - 4) y = (int) Math.floor(top) - height - 8;
        } else if (x + width > viewportWidth - 4) x = (int) Math.floor(left) - width - 8;
        x = Math.clamp(x, 4, viewportWidth - width - 4);
        y = Math.clamp(y, 4, viewportHeight - height - 4);
        context.pushScissorState();
        try {
            context.enableScissor(viewportX, viewportY, viewportX + viewportWidth, viewportY + viewportHeight);
            for (String id : controls) {
                drawButton(context, id, viewportX + x, viewportY + y, mouseX, mouseY);
                selectionButtons.add(viewportButtons.get(id));
                if (horizontal) x += 22; else y += 22;
            }
        } finally { context.popScissorState(); }
    }

    private void drawViewportHeader(IDrawContext context, int x, int y, int width, int mouseX, int mouseY, int muted) {
        int left = x + 4;
        for (String name : List.of("move", "rotate", "scale")) {
            drawButton(context, name, left, y, mouseX, mouseY);
            left += 22;
        }
        if (previewPageOptions.isEmpty() && !pageEditor) return;
        int rowY = width < (pageEditor ? 320 : 280) ? y + 22 : y;
        int pageX = rowY != y ? x + 4 : left + 8;
        int available = Math.max(0, x + width - 4 - pageX);
        int pageWidth = Math.max(36, Math.min(100, available - (pageEditor ? 86 : 42)));
        drawButton(context, "pagePrevious", pageX, rowY, mouseX, mouseY);
        previewPages.setPosition(pageX + 20, rowY);
        previewPages.setSize(pageWidth, 18);
        previewPages.render(context, mouseX, mouseY, 0);
        visibleButtons.add(previewPages);
        int nextX = pageX + 22 + pageWidth;
        drawButton(context, "pageNext", nextX, rowY, mouseX, mouseY);
        if (pageEditor) {
            drawButton(context, "pageAdd", nextX + 22, rowY, mouseX, mouseY);
            drawButton(context, "pageRemove", nextX + 44, rowY, mouseX, mouseY);
        }
    }

    @Override
    public void renderStudioOverlay(IDrawContext context, int mouseX, int mouseY, float delta) {
        super.renderStudioOverlay(context, mouseX, mouseY, delta);
        if (!previewPages.hasScreenOverlay() && inside(mouseX, mouseY, viewportX, viewportY, viewportWidth, viewportHeight)) {
            for (AnimatedWidget button : selectionButtons) button.renderHintOverlay(context);
        }
        if (previewPages.hasScreenOverlay()) previewPages.renderScreenOverlay(context, mouseX, mouseY, delta);
    }

    @Override
    protected boolean handleResourceMouseClicked(ReMouseEvent event) {
        if (previewPages.hasScreenOverlay()) {
            if (previewPages.screenOverlayMouseClicked(event)) return true;
            if (!previewPages.ownsScreenOverlayInteraction(event.x(), event.y())) previewPages.dismissScreenOverlay();
        }
        boolean inside = inside((int) event.x(), (int) event.y(), viewportX, viewportY, viewportWidth, viewportHeight);
        viewport.setViewportFocused(inside);
        if (inside) hostScreen().setFocusedWidget(null);
        if (timeline.mouseClicked(event)) return true;
        for (AnimatedWidget button : selectionButtons) if (inside && button.isMouseOver(event.x(), event.y())) {
            button.mouseClicked(event);
            return true;
        }
        for (AnimatedWidget button : visibleButtons) if (button.mouseClicked(event)) return true;
        return preview != null && viewport.mouseClicked(event);
    }

    @Override
    protected boolean handleResourceMouseDragged(ReMouseEvent event) {
        if (previewPages.mouseDragged(event)) return true;
        if (timeline.mouseDragged(event)) return true;
        return viewport.mouseDragged(event);
    }

    @Override
    protected boolean handleResourceMouseReleased(ReMouseEvent event) {
        boolean handled = previewPages.mouseReleased(event);
        handled = timeline.mouseReleased(event) || handled;
        return viewport.mouseReleased(event) || handled;
    }

    @Override
    protected boolean handleResourceKeyPressed(ReKeyEvent event) {
        if (previewPages.isFocused() && previewPages.keyPressed(event)) return true;
        if (timeline.keyPressed(event)) return true;
        Widget focused = hostScreen().getFocusedDescendant();
        if (focused instanceof EditableTarget && !viewport.dragging()) return false;
        return viewport.keyPressed(event);
    }

    private boolean viewportShortcut(ReKeyEvent event) {
        String tool = switch (event.key()) { case M -> "translation"; case R -> "rotation"; case S -> "scale"; default -> null; };
        if (tool != null && !selection.equals("global") && customSelectorOptions("transformKind").contains(tool)) {
            finishDrag(true); transformKind = tool; FrameSchedule.request(); return true;
        }
        if (event.key() == ReKey.DELETE && !selectedIds.isEmpty()) { action("delete"); return true; }
        if (event.key() == ReKey.SPACE && !event.repeat()) { playing = !playing; return true; }
        if (event.key() == ReKey.F) { frameCamera = true; FrameSchedule.request(); return true; }
        return false;
    }

    @Override
    protected boolean handleResourceMouseScrolled(ReScrollEvent event) {
        if (previewPages.mouseScrolled(event)) return true;
        return viewport.mouseScrolled(event);
    }

    private void disposePreview() {
        disposed = true;
        viewport.cleanup();
        finishDrag(false);
        previewRequest++;
        previewCancel.run();
        subject.close();
        contents.clear();
        nodes.clear();
        liveText.clear();
        renderedTexts.clear();
        glyphPreview.clear();
        clickDrafts.clear();
        peers.clear();
        previewPoses = Map.of();
        previewDrag = Map.of();
        publishedView = null;
        publishedState = null;
        publishedPages = null;
        publishedPageState = null;
        followedState = null;
        followedSession = "";
        saveFonts = false;
    }
    @Override public void close() { disposePreview(); super.close(); }
    @Override public void closed() { disposePreview(); super.closed(); }
    @Override public void removed() { disposePreview(); super.removed(); }
}
