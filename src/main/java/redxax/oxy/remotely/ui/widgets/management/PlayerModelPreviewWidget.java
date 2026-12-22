package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.PlayerSectionState;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.resync.protocol.ReplayBundle;
import restudio.rebase.minecraft.player.PlayerEffect;
import restudio.rebase.minecraft.player.PlayerItem;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.util.IconCatalog;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.PaintFragment;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.command.Keybinding;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.ScreenOverlayWidget;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static restudio.rescreen.config.Config.animationsEnabled;
import static restudio.rescreen.config.Config.deltaTime;

public final class PlayerModelPreviewWidget extends AnimatedWidget implements AutoCloseable, WidgetCleanup, WidgetComposite, ScreenOverlayWidget {
    private static final PaintFragment.NativeDraw BEGIN_LAYER = new PaintFragment.NativeDraw.Layer(false, null, null);
    private static final Keybinding SWITCH_PERSPECTIVE = Keybinding.of(ReKey.V);
    private static final float SWITCH_DURATION = 0.4f;
    private static final float SETTLE_DISTANCE = 0.5f;
    private static final float MODEL_SCALE = 1.45f;
    private final UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final Runnable expansionChanged;
    private volatile ReSyncFlowClient visualClient;
    private PlayerPreviewStream visualWatch;
    private final PlayerPreviewMotion motion;
    private boolean visualsActive;
    private long visualRetryAt;
    private boolean orbiting;
    private boolean expanded, drawn;
    private MinecraftPlayerLocation hosted;
    private long controlUntil;
    private float modelScale = MODEL_SCALE;
    private PlayerItem swingItem;
    private HeldKind swingKind;
    private int swingSlot = -1;
    private final InventoryWidget inventory;
    private final PlayerPreviewScene scene;
    private final PlayerHudWidget hud;
    private final PlayerChatOverlay chat;
    private final PlayerContainerPreview container;
    private PlayerContainerSnapshot containerSnapshot;
    private boolean containerOpen;
    private boolean containerView;
    private final IconButton switchView;
    private final IconButton expand;
    private final IconButton worldView, audio;
    private final IconButton perspective;
    private final IconButton control;
    private final PlayerImpersonation impersonation;
    private final PlayerControlPreview preview = new PlayerControlPreview(this::refreshPreview);
    private PlayerReplay replay;
    private PlayerReplayControls replayControls;
    private ReSyncFlowClient replaySource;
    private int replayGeneration;
    private boolean replaying;
    private String notice;
    private long noticeUntil;
    private final AnimatedWidget inventoryState = new AnimatedButton.Builder().label("Loading Inventory").size(176, 18)
            .active(false).entranceAnimation(false).build();
    private List<Widget> children;
    private final Map<String, IconButton> effects = new LinkedHashMap<>();
    private List<String> effectIds = List.of();
    private MinecraftGameAssets effectAssets;
    private long effectRevision = Long.MIN_VALUE;
    private boolean hasInventory;
    private boolean playerOnline;
    private boolean inventoryView;
    private float viewProgress;
    private int responseHeight;
    private float responseSpeed;
    private boolean inventoryHovered;
    private int containerMouseX;
    private int containerMouseY;
    private boolean closed;
    private PlayerManagementSnapshot admitted;

    public PlayerModelPreviewWidget(UnifiedPlayer player, PlayerManagerController controller, Runnable expansionChanged) {
        super(0, 0, 188, 250, "");
        this.player = Objects.requireNonNull(player);
        this.controller = controller;
        this.expansionChanged = Objects.requireNonNull(expansionChanged);
        inventory = new InventoryWidget(0, 0, 176, 166, player, controller, null, InventoryWidget.Mode.INVENTORY,
                () -> false, () -> {}, delay -> {});
        inventory.setPlayerPreviewVisible(false);
        inventory.setPlayerPreviewMasked(true);
        scene = new PlayerPreviewScene(player.getUuid(), inventory::gameAssets);
        motion = new PlayerPreviewMotion(scene, this::applyAnimation);
        inventory.setLiveRenderer((context, entity, x, y, width, height) -> {
            drawn = (replaying || scene.worldView()) && scene.draw(context, entity, x, y, width, height, visualClient, motion.epoch());
            return drawn || hosted != null;
        });
        hud = new PlayerHudWidget(controller == null ? "" : controller.getReSyncServerId(), inventory::gameAssets);
        chat = new PlayerChatOverlay(inventory::gameAssets);
        container = new PlayerContainerPreview(inventory::gameAssets, controller == null ? "" : controller.getReSyncServerId());
        impersonation = new PlayerImpersonation(player.getUuid(), scene, container, preview, hud, this::notice, this::swing);
        control = new IconButton.Builder().size(18, 18).imagePath("brain.png").autoWidthOnTextChange(true).animateElevation(false).entranceAnimation(false)
                .hint("Control Player")
                .onClick(this::controlPlayer).build();
        switchView = new IconButton.Builder().imagePath("armor.png").size(18, 18).animateElevation(false).hint("Show Inventory").onClick(this::switchView).build();
        expand = new IconButton.Builder().imagePath("fullscreen.png").size(18, 18).animateElevation(false).entranceAnimation(false)
                .hint("Expand Preview (Middle Click)").onClick(() -> setExpanded(!expanded)).build();
        audio = new IconButton.Builder().size(18, 18).autoWidthOnTextChange(true).animateElevation(false).entranceAnimation(false)
                .onClick(() -> { scene.sounds(!scene.sounds()); updateLayers(); }).build();
        worldView = new IconButton.Builder().imagePath("map.png").size(18, 18).autoWidthOnTextChange(true).animateElevation(false).entranceAnimation(false)
                .hint("Show 3D World").onClick(this::toggleWorldView).build();
        perspective = new IconButton.Builder().imagePath("person.png").size(18, 18).autoWidthOnTextChange(true).animateElevation(false).entranceAnimation(false)
                .hint("Switch To First Person (" + SWITCH_PERSPECTIVE.display() + ")").onClick(this::togglePerspective).build();
        worldView.setOnRightClick(this::viewOptions);
        perspective.setOnRightClick(this::viewOptions);
        impersonation.toolbar(control, audio);
        children = List.of(switchView, expand, worldView, audio, perspective, control, inventory, hud, inventoryState);
        animateElevation = false;
        entranceAnimationEnabled = false;
        enableHoverColors = false;
        roundedCorners = false;
        setClickableSurface(false);
        updateView();
    }

    void host(Screen owner, MinecraftPlayerLocation location) {
        hosted = location;
        playerOnline = true;
        attachPaint(owner, null);
        inventory.attachPaint(owner, this);
        hud.attachPaint(owner, this);
        scene.worldView(true);
        setExpanded(true);
    }

    PlayerPreviewScene world() { return scene; }
    ReSyncFlowClient source() { return visualClient; }

    String controlReason() {
        String reason = impersonation.accessReason(visualClient);
        if (!reason.isEmpty()) return reason;
        if (!PlayerPreviewScene.supportsFirstPerson(visualClient)) return "First Person Is Unavailable";
        if (visualWatch == null || visualWatch.generation() < 0 || !drawn && scene.worldView()) return "Waiting For Player View";
        return "";
    }

    void toolbar(IconButton control, IconButton sound) { impersonation.toolbar(control, sound); }

    boolean controlling() { return controlUntil != 0 || impersonation.engaged(); }

    void controlPlayer() {
        if (controlling()) {
            controlUntil = 0;
            impersonation.stop();
        } else if (controlReason().isEmpty()) {
            scene.worldView(true);
            if (scene.firstPerson() && scene.viewingEyes()) startControl();
            else {
                scene.firstPerson(true, visualClient);
                controlUntil = System.nanoTime() + 3_000_000_000L;
            }
        }
        FrameSchedule.request();
    }

    private void startControl() {
        impersonation.start(paintOwner(), visualClient, visualWatch == null ? -1 : visualWatch.generation(), swingSlot);
    }

    private void advanceControl() {
        if (controlUntil != 0) {
            if (System.nanoTime() >= controlUntil || !scene.firstPerson() || !impersonation.accessReason(visualClient).isEmpty()) {
                controlUntil = 0;
                notice("Unable To Start Player Control");
            } else if (scene.viewingEyes()) {
                controlUntil = 0;
                startControl();
            }
        }
        impersonation.advance(visualClient, containerOpen ? containerSnapshot : null, inventory);
    }

    boolean prepareWorld(int width, int height) {
        if (visualClient == null) return false;
        var animation = motion.animation();
        var look = animation == null ? null : animation.look();
        scene.prepare(visualClient, look == null ? hosted.yaw() : look.yaw(), (float) width / height);
        return scene.hasWorldFrame();
    }

    boolean renderWorld(IDrawContext context, int x, int y, int width, int height, int mouseX, int mouseY, float delta) {
        drawn = false;
        if (visualClient == null) return false;
        advanceControl();
        motion.advance(System.nanoTime());
        inventory.renderPlayer(context, x, y, width, height, mouseX, mouseY, modelScale, EntityPreviewWidget.Tracking.LIVE);
        if (drawn) {
            if (scene.viewingEyes() || controlling()) drawHud(context, x, y, width, height, mouseX, mouseY, delta, 25);
            drawNotice(context, x, y, width);
            if (containerOverlay()) container.drawTooltip(context, mouseX, mouseY);
        }
        return drawn;
    }

    void open(ReSyncFlowClient source, ReplayScreen.Target incident) {
        beginReplay(source);
        replay.open(incident);
    }

    void open(ReplayBundle.Reader reader) {
        beginReplay(null);
        replay.open(reader);
    }

    private void beginReplay(ReSyncFlowClient source) {
        replaySource = source;
        replayGeneration = source == null ? -1 : source.collaborationGeneration();
        replayControls = new PlayerReplayControls(() -> replay, this::dismissScreenOverlay);
        replay = new PlayerReplay(player.getUuid(), source, new PlayerReplay.Listener() {
            @Override public void changed() { FrameSchedule.request(); }
            @Override public void reset() { resetReplay(); }
            @Override public void visual(PlayerVisualEvent event) { playVisual(event); }
            @Override public void preview(PlayerVisualEvent event) { scene.preview(event.scene(), event.receivedNanos(), event.motionEpoch()); }
            @Override public void data(PlayerData data) { playData(data); }
            @Override public void error(String message) {
                new Notification.Builder().message("Recording Unavailable").description(message).type(Notification.Type.ERROR).build();
                if (replay != null && replay.current() == null) leaveReplay();
            }
        });
    }

    private void leaveReplay() {
        if (expanded) setExpanded(false);
        else {
            releaseReplay();
            expansionChanged.run();
        }
    }

    void pauseReplay() {
        if (replay != null) replay.pause(true);
    }

    private void releaseReplay() {
        if (replay == null) return;
        replayControls.reset();
        if (replaying) scene.stop();
        replay.close();
        replay = null;
        replayControls = null;
        replaySource = null;
        replaying = false;
    }

    public boolean needsSurface() { return !replaying && scene.worldView() && viewProgress < .66f; }

    public void setSurface(WorldMapSession session) {
        if (!replaying) scene.setSurface(session);
    }

    private void notice(String message) {
        notice = message;
        noticeUntil = System.nanoTime() + 4_000_000_000L;
        FrameSchedule.request();
    }

    private void resetReplay() {
        if (!replaying) {
            replaying = true;
            replayControls.mount(paintOwner(), this::dismissScreenOverlay);
            inventoryView = false;
            viewProgress = 0;
            setExpanded(true);
            detachVisuals();
        }
        clearPreview();
        scene.replay(replay);
    }

    private void playVisual(PlayerVisualEvent event) {
        if (!replaying || !player.getUuid().equals(event.playerId())) return;
        applyVisual(event);
    }

    private void playData(PlayerData data) {
        inventory.preview(data);
        swingSlot = data == null ? -1 : data.selectedSlot();
        hud.update(data);
        updateEffects(data);
    }

    public void update(PlayerManagementSnapshot snapshot) {
        if (closed || snapshot == null || admitted == snapshot || !player.getUuid().equals(snapshot.player().getUuid())) return;
        PlayerData previous = admitted == null ? null : admitted.playerData();
        admitted = snapshot;
        playerOnline = hosted != null || snapshot.player().isOnline();
        if (replaying) return;
        inventory.retarget(snapshot.player());
        PlayerData data = snapshot.playerData();
        PlayerSectionState<?> state = snapshot.section(PlayerSection.INVENTORY);
        hasInventory = data != null && state.supported() && state.status() != PlayerSectionState.Status.FAILED;
        inventoryState.setMessage(state.status() == PlayerSectionState.Status.LOADING ? "Loading Inventory" : "Inventory Unavailable");
        preview.update(data, state.revision());
        inventory.setData(data, state.revision(), snapshot.inventoryStreamId(PlayerSection.INVENTORY), playerOnline && visualClient != null, preview.data());
        present(preview.data());
        if (data == null || previous == null || previous.effects() != data.effects()) updateEffects(data);
        updateView();
        syncVisuals();
    }

    private void refreshPreview() {
        if (replaying || closed || admitted == null) return;
        PlayerData data = preview.data();
        inventory.preview(data);
        present(data);
        inventory.setPlayerAnimation(preview.animation(motion.animation()));
        FrameSchedule.request();
    }

    private void present(PlayerData data) {
        PlayerItem mainHand = data == null ? null : data.mainHand();
        int selectedSlot = data == null ? -1 : data.selectedSlot();
        if (selectedSlot != swingSlot) motion.cancelSwing();
        swingSlot = selectedSlot;
        if (swingItem != mainHand) {
            HeldKind kind = heldKind(mainHand);
            if (!Objects.equals(swingKind, kind)) motion.cancelSwing();
            swingItem = mainHand;
            swingKind = kind;
        }
        hud.update(data);
    }

    private void switchView() {
        if (!inventoryView && !hasInventory && !containerOpen) return;
        if (!inventoryView) containerView = containerOpen;
        inventoryView = !inventoryView;
        updateView();
    }

    private void updateView() {
        switchView.setIcon(inventoryView ? "steve.png" : "armor.png");
        switchView.setHint(inventoryView ? "Show Player" : containerOpen ? "Show Container" : hasInventory ? "Show Inventory" : "Inventory Unavailable");
        switchView.setActive(hasInventory || inventoryView || containerOpen);
        updateLayers();
        updateHeight(getWidth());
    }

    private void updateLayers() {
        boolean showInventory = inventoryView || viewProgress > 0;
        if (showInventory) orbiting = false;
        switchView.setVisible(!expanded);
        expand.setVisible(!replaying && (expanded || !showInventory));
        boolean live = !replaying && !controlling();
        boolean worldAvailable = PlayerPreviewScene.supportsWorld(visualClient);
        worldView.setVisible(live && !showInventory);
        worldView.setActive(worldAvailable || scene.worldView());
        worldView.setHint(scene.worldView() ? "Show Player Model\nRight Click For View Options" : worldAvailable ? "Show 3D World" : worldUnavailable());
        boolean touchControl = impersonation.touchControls() != null;
        audio.setVisible(expanded && (live || touchControl) && scene.worldView() && visualClient != null && visualClient.supportsSceneLayers());
        audio.setMessage(scene.sounds() ? "Mute" : "Sound");
        audio.setHint(scene.sounds() ? "Mute World Sounds" : "Play World Sounds");
        perspective.setVisible(expanded && live);
        perspective.setActive(PlayerPreviewScene.supportsFirstPerson(visualClient));
        perspective.setHint(perspectiveHint());
        control.setVisible(expanded && (live || touchControl));
        if (control.isVisible()) {
            String unavailable = touchControl ? "" : controlReason();
            control.setActive(unavailable.isEmpty());
            control.setHint(touchControl ? "Release Control" : !unavailable.isEmpty() ? unavailable : ScreenManager.getInstance().inputState().touchControls()
                    ? "Control Player\nDrag Left Side To Move  ·  Drag Right Side To Look"
                    : "Control Player\nWASD To Move  ·  E For Inventory  ·  Esc To Release\nT To Chat  ·  / For Commands");
        }
        hud.setTooltipsEnabled(!inventoryView && viewProgress == 0);
        inventory.setVisible(showInventory && hasInventory && !containerView);
        inventoryState.setVisible(showInventory && !hasInventory && !containerView);
        hud.setVisible(!inventoryView || viewProgress < 1);
    }

    @Override public List<Widget> getChildWidgets() { return children; }

    @Override public void setWidth(int width) {
        super.setWidth(width);
        updateHeight(width);
    }

    public int heightForWidth(int width) {
        return Math.max(Math.max(modelHeight(width), hud.preferredHeight() + 100), containerView ? container.preferredHeight(width) + 22 : 0);
    }

    private int modelHeight(int width) { return Math.clamp(width + 12, 194, 230); }

    private void updateHeight(int width) {
        int height = heightForWidth(width);
        setHeight(height);
        if (responseHeight == height) return;
        responseHeight = height;
        responseSpeed = (float) (-Math.log(SETTLE_DISTANCE / height) / SWITCH_DURATION);
    }

    @Override public void tick() {
        super.tick();
        syncVisuals();
        if (replay != null) {
            if (replaySource != null && (replayGeneration != replaySource.collaborationGeneration() || !replay.authorized())) leaveReplay();
            else if (replaying) {
                replay.advance();
                if (replay != null && !replay.paused() && !replay.loading()) FrameSchedule.animate();
            }
        }
        if (expanded) advanceControl();
        motion.advance(replaying ? replay.nanos() : System.nanoTime());
        float target = inventoryView ? 1 : 0;
        float speed = (float) (1d - Math.exp(-responseSpeed * Math.max(0f, deltaTime)));
        viewProgress = animationsEnabled ? viewProgress + (target - viewProgress) * speed : target;
        if (Math.abs(target - viewProgress) * Math.max(1, getHeight()) < SETTLE_DISTANCE) viewProgress = target;
        if (viewProgress >= 0.66f) scene.stop();
        if (!inventoryView && viewProgress == 0 && !containerOpen && !impersonation.overlay(false) && (containerView || containerSnapshot != null)) {
            containerView = false;
            containerSnapshot = null;
            container.clear();
            updateHeight(getWidth());
        }
        updateLayers();
    }

    public void setVisualsActive(boolean active, boolean selected) {
        visualsActive = active;
        if (!selected) dismissScreenOverlay();
        syncVisuals();
    }

    public void suspendAppearance() {
        admitted = null;
        inventory.suspendAppearance();
        if (!containerOpen && containerSnapshot != null) {
            container.clear();
            containerSnapshot = null;
        }
    }

    @Override public void setVisible(boolean visible) {
        super.setVisible(visible);
        if (!visible) {
            dismissScreenOverlay();
            releaseVisuals();
        }
    }

    private void syncVisuals() {
        if (replaying || controller == null) return;
        ReSyncFlowClient next = !closed && visible && visualsActive && playerOnline ? controller.playerVisualClient() : null;
        if (hosted != null && !PlayerPreviewScene.supportsWorld(next)) next = null;
        if (next == visualClient) return;
        releaseVisuals();
        if (next == null || System.currentTimeMillis() < visualRetryAt) return;
        visualClient = next;
        try {
            visualWatch = new PlayerPreviewStream(next, controller, scene, player.getUuid(), () -> {
                if (hosted == null || visualWatch != null && visualWatch.generation() >= 0) clearPreview();
            }, this::applyVisual);
        } catch (RuntimeException failure) {
            releaseVisuals();
            visualRetryAt = System.currentTimeMillis() + 2000;
        }
    }

    private void applyAnimation(MinecraftPlayerAnimation animation) {
        if (animation == null) {
            inventory.setPlayerAnimation(null);
            inventory.resetItemMoves();
        } else inventory.setPlayerAnimation(preview.animation(animation));
    }

    private void applyVisual(PlayerVisualEvent event) {
        if (event.container() != null) {
            if (!containerOpen && event.container().partial()) return;
            PlayerContainerSnapshot next = event.container().apply(containerSnapshot);
            if (next == null || next == containerSnapshot) return;
            boolean opening = "containerOpen".equals(event.action());
            containerSnapshot = next;
            container.update(next, !opening && containerOpen);
            containerOpen = true;
            if (opening && !expanded) {
                containerView = true;
                inventoryView = true;
            }
            updateView();
            FrameSchedule.request();
            return;
        }
        if ("containerClose".equals(event.action())) {
            impersonation.containerClosed();
            containerOpen = false;
            if (containerView) inventoryView = false;
            updateView();
            FrameSchedule.request();
            return;
        }
        if ("chat".equals(event.action())) {
            chat.accept(event.component(), event.message());
            return;
        }
        if ("command".equals(event.action())) {
            chat.acceptCommand(event.message());
            return;
        }
        motion.accept(event, replaying, impersonation.active());
        if (hosted != null) FrameSchedule.request();
    }

    private void swing() {
        motion.swing();
        FrameSchedule.request();
    }

    private HeldKind heldKind(PlayerItem item) {
        if (item == null) return null;
        Map<String, Object> tag = new LinkedHashMap<>(item.tag());
        tag.remove("amount");
        tag.remove("count");
        tag.remove("Count");
        tag.remove("slot");
        tag.remove("Slot");
        return new HeldKind(item.id(), Collections.unmodifiableMap(tag), item.visual());
    }

    private record HeldKind(String id, Map<String, Object> tag, Map<String, Object> visual) {}

    private void releaseVisuals() {
        detachVisuals();
        clearPreview();
    }

    private void detachVisuals() {
        impersonation.stop();
        visualClient = null;
        if (visualWatch != null) visualWatch.close();
        visualWatch = null;
    }

    private void clearPreview() {
        controlUntil = 0;
        impersonation.stop();
        scene.stop();
        motion.clear();
        orbiting = false;
        swingItem = null;
        swingKind = null;
        swingSlot = -1;
        if (chat != null) chat.clear();
        containerOpen = false;
        if (containerView) inventoryView = false;
        if (container != null && viewProgress == 0) {
            container.clear();
            containerSnapshot = null;
            containerView = false;
        }
        updateView();
        if (inventory != null) {
            inventory.setPlayerAnimation(null);
            inventory.resetItemMoves();
        }
        if (hosted != null && !closed) motion.face(hosted.yaw(), hosted.pitch(), hosted.bodyYaw());
    }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        container.clearHover();
        if (closed || expanded) return;
        inventoryHovered = false;
        inventory.setPosition(getX(), getY() + 22);
        inventory.setSize(getWidth(), 166);
        float frameHeight = getHeight();
        float inventoryPhase = phase(viewProgress, 0.08f, 0.84f);
        float outgoing = phase(viewProgress, 0f, 0.66f);
        float incoming = phase(viewProgress, 0.20f, 1f);
        float hudPhase = phase(viewProgress, 0f, 0.68f);
        float inventorySlide = (frameHeight - 22) * (1 - inventoryPhase);
        inventory.setRenderPositionAdjustment(0, inventorySlide);
        context.pushScissorState();
        try {
            context.enableScissor(getX() + 1, getY() + 1, getX() + getWidth() - 1, getY() + getHeight() - 1);
            if (inventory.isVisible()) {
                inventory.renderPlayerBackdrop(context);
                if (incoming > 0) renderInventoryPlayer(context, mouseX, mouseY, inventorySlide, incoming);
            }
            if (containerView && (inventoryView || viewProgress > 0)) {
                boolean hover = containerOpen && inventoryView && viewProgress == 1 && context.scissorsContains(mouseX, mouseY);
                float localX = hover ? getX() + (mouseX - renderX()) * getWidth() / renderWidth() : Float.NaN;
                float localY = hover ? getY() + (mouseY - renderY()) * getHeight() / renderHeight() : Float.NaN;
                containerMouseX = mouseX;
                containerMouseY = mouseY;
                container.draw(context, getX(), getY() + 22 + inventorySlide, getWidth(), getHeight() - 22, localX, localY);
            } else renderInventoryLayer(context, mouseX, mouseY, inventorySlide);
            if (outgoing < 1) {
                float slide = (modelHeight(getWidth()) + 4f) * outgoing;
                inventory.renderPlayer(context, getX(), getY() + 3 + slide, getWidth(), modelHeight(getWidth()) - 6,
                        mouseX, mouseY + slide, modelScale, playerOnline && visualClient != null && motion.animation() != null && motion.animation().look() != null
                                ? EntityPreviewWidget.Tracking.LIVE : mouseTracking(context, mouseX, mouseY));
                int chatHeight = Math.max(0, getHeight() - hud.preferredHeight() - 34);
                int chatSlide = Math.round(slide);
                context.getMatrices().push();
                try {
                    context.getMatrices().translate(0, slide - chatSlide, 0);
                    chat.draw(context, getX() + 5, getY() + 25 + chatSlide, Math.max(1, getWidth() - 10), chatHeight, 1 - outgoing);
                } finally {
                    context.getMatrices().pop();
                }
            }
            if (hud.isVisible()) {
                hud.setPosition(getX(), getY() + getHeight() - hud.preferredHeight() - 4);
                hud.setWidth(getWidth());
                hud.setRenderPositionAdjustment(0, frameHeight - getHeight() + (hud.preferredHeight() + 4f) * hudPhase);
                hud.render(context, mouseX, mouseY, 0f);
            }
            worldView.setMessage(getWidth() >= 136 ? scene.worldView() ? "Model" : "World View" : "");
            int controls = 20 + (expand.isVisible() ? 20 : 0) + (worldView.isVisible() ? worldView.getWidth() + 2 : 0);
            renderEffects(context, mouseX, mouseY, outgoing, getX(), getY(), getWidth() - controls);
        } finally {
            context.popScissorState();
        }
        switchView.setPosition(getX() + getWidth() - 21, getY() + 3);
        switchView.render(context, mouseX, mouseY, 0f);
        if (expand.isVisible()) {
            expand.setPosition(getX() + getWidth() - 41, getY() + 3);
            expand.render(context, mouseX, mouseY, 0f);
        }
        if (worldView.isVisible()) placeButton(worldView, getX() + getWidth() - (expand.isVisible() ? 42 : 22),
                getY() + 3, context, mouseX, mouseY, 0f);
    }

    private void updateEffects(PlayerData data) {
        if ((data == null || data.effects().isEmpty()) && effectIds.isEmpty()) return;
        List<PlayerEffect> shown = data == null ? List.of() : data.effects().stream().filter(PlayerEffect::showIcon).toList();
        List<String> ids = shown.stream().map(PlayerEffect::id).toList();
        if (!ids.equals(effectIds)) {
            effectIds = ids;
            effects.keySet().retainAll(ids);
            for (String id : ids) effects.computeIfAbsent(id, key -> {
                IconButton effect = new IconButton.Builder().size(18, 18).active(false).animateElevation(false).enableHoverColors(false).build();
                effect.setRestartHintOnChange(false);
                effect.setCursorHoverReactive(false);
                return effect;
            });
            List<Widget> next = new ArrayList<>(List.of(switchView, expand, worldView, audio, perspective, control, inventory, hud, inventoryState));
            next.addAll(ids.stream().map(effects::get).toList());
            children = List.copyOf(next);
            effectRevision = Long.MIN_VALUE;
        }
        for (PlayerEffect effect : shown) {
            effects.get(effect.id()).setHint(PlayerDetails.label(effect.id()) + " " + (effect.amplifier() + 1) + " · "
                    + (effect.duration() < 0 ? "Infinite" : PlayerDetails.duration(effect.duration() * 50L)));
        }
    }

    private void renderEffects(IDrawContext context, int mouseX, int mouseY, float outgoing, int x, int y, int width) {
        if (effectIds.isEmpty()) return;
        MinecraftGameAssets assets = inventory.gameAssets();
        if (assets == null) assets = MinecraftGameAssets.EMPTY;
        if (effectAssets != assets || effectRevision != assets.revision()) {
            effectAssets = assets;
            effectRevision = assets.revision();
            for (String id : effectIds) {
                String[] key = id.contains(":") ? id.split(":", 2) : new String[]{"minecraft", id};
                String path = "textures/mob_effect/" + key[1] + ".png";
                Identifier icon = assets.getImageId(assets.asset(key[0], path));
                effects.get(id).setIcon(icon == null ? Identifier.image(key[0], path) : icon);
            }
        }
        int columns = Math.max(1, (width - 4) / 20);
        for (int index = 0; index < effectIds.size(); index++) {
            IconButton effect = effects.get(effectIds.get(index));
            effect.setVisible(hud.isVisible());
            effect.setPosition(x + width - 21 - index % columns * 20, y + 3 + index / columns * 20);
            effect.setRenderPositionAdjustment(0, (modelHeight(getWidth()) + 4f) * outgoing);
            if (effect.isVisible()) effect.render(context, mouseX, mouseY, 0f);
        }
    }

    private void renderInventoryLayer(IDrawContext context, int mouseX, int mouseY, float slide) {
        if (inventory.isVisible()) {
            inventory.render(context, mouseX, mouseY, 0f);
            inventoryHovered = inventoryView && viewProgress == 1 && inventory.isMouseOver(mouseX, mouseY) && context.scissorsContains(mouseX, mouseY);
        } else if (inventoryState.isVisible()) {
            inventoryState.setPosition(getX(), getY() + (getHeight() - 18) / 2);
            inventoryState.setWidth(getWidth());
            inventoryState.setRenderPositionAdjustment(0, slide);
            inventoryState.render(context, mouseX, mouseY, 0f);
        }
    }

    private void renderInventoryPlayer(IDrawContext context, int mouseX, int mouseY, float slide, float progress) {
        InventoryWidget.PlayerPreview preview = inventory.playerPreview();
        float width = preview.width() - 1f;
        float top = preview.y() + slide;
        float y = top + preview.height() * (1 - progress);
        float lookX = preview.x() + width / 2 + mouseX - (getX() + getWidth() / 2f);
        float lookY = y + preview.height() / 2f + mouseY - (getY() + modelHeight(getWidth()) / 2f);
        context.pushScissorState();
        try {
            context.enableScissor(preview.x(), top, preview.x() + width, top + preview.height());
            inventory.renderPlayer(context, preview.x(), y, width, preview.height(), lookX, lookY, preview.scale(), mouseTracking(context, mouseX, mouseY));
        } finally {
            context.popScissorState();
        }
    }

    private EntityPreviewWidget.Tracking mouseTracking(IDrawContext context, int mouseX, int mouseY) {
        if (playerOnline || isVisuallyFocused()) return EntityPreviewWidget.Tracking.MOUSE;
        boolean pointing = ScreenManager.getInstance().isRenderingPointerAvailable() && isMouseOver(mouseX, mouseY) && context.scissorsContains(mouseX, mouseY);
        return pointing ? EntityPreviewWidget.Tracking.MOUSE : EntityPreviewWidget.Tracking.ON_DEMAND_MOUSE;
    }

    private static float phase(float progress, float start, float end) {
        float value = Math.clamp((progress - start) / (end - start), 0f, 1f);
        return value * value * (3 - 2 * value);
    }

    private void setExpanded(boolean value) {
        if (expanded == value || value && (closed || inventoryView || viewProgress != 0)) return;
        expanded = value;
        hud.setExpanded(value);
        orbiting = false;
        if (value) {
            if (!replaying && PlayerPreviewScene.supportsWorld(visualClient)) scene.worldView(true);
        } else {
            controlUntil = 0;
            impersonation.stop();
            releaseReplay();
            scene.firstPerson(false, visualClient);
        }
        expand.setIcon(value ? "close.png" : "fullscreen.png");
        expand.setHint(value ? "Close Preview (Esc)" : "Expand Preview (Middle Click)");
        updateLayers();
        invalidatePaint();
        expansionChanged.run();
        FrameSchedule.request();
    }

    private void togglePerspective() {
        if (!expanded || !PlayerPreviewScene.supportsFirstPerson(visualClient)) return;
        orbiting = false;
        scene.worldView(true);
        scene.firstPerson(!scene.firstPerson(), visualClient);
        updateLayers();
        invalidatePaint();
        FrameSchedule.request();
    }

    private void toggleWorldView() {
        if (!scene.worldView() && !PlayerPreviewScene.supportsWorld(visualClient)) return;
        orbiting = false;
        scene.worldView(!scene.worldView());
        updateLayers();
        invalidatePaint();
        FrameSchedule.request();
    }

    private String worldUnavailable() {
        if (!playerOnline) return "World View Requires An Online Player";
        if (visualClient == null) return "Connect To ReSync To Show The 3D World";
        if (visualClient.getPlayerControlCapabilities() == null) return "Checking ReSync World View Access";
        return "This ReSync Server Does Not Support World View";
    }

    private String perspectiveHint() {
        if (!PlayerPreviewScene.supportsFirstPerson(visualClient)) {
            return PlayerPreviewScene.supportsWorld(visualClient) ? "This ReSync Server Does Not Support First Person" : worldUnavailable();
        }
        return "Switch To " + (scene.firstPerson() ? "Third Person" : "First Person") + " (" + SWITCH_PERSPECTIVE.display() + ")"
                + (scene.firstPerson() ? "\nField Of View " + scene.fieldOfView() + "°\nScroll To Zoom" : "") + "\nRight Click For View Options";
    }

    @Override public boolean hasScreenOverlay() { return expanded; }
    @Override public void dismissScreenOverlay() { setExpanded(false); }
    @Override public boolean isMouseOverScreenOverlay(double x, double y) { return expanded; }

    private boolean containerOverlay() { return impersonation.overlay(containerOpen) && scene.viewingEyes(); }

    @Override public void renderScreenOverlay(IDrawContext context, int mouseX, int mouseY, float delta) {
        Screen screen = paintOwner();
        if (!expanded || screen == null || screen.width < 1 || screen.height < 1) return;
        int width = replaying ? Math.min(screen.width, (int) (screen.height * PlayerSceneView.MAX_ASPECT)) : screen.width;
        int height = replaying ? Math.min(screen.height, (int) (width / PlayerSceneView.MIN_ASPECT)) : screen.height;
        int x = (screen.width - width) / 2, y = (screen.height - height) / 2;
        int right = x + width;
        context.pushScissorState();
        try {
            context.clearScissor();
            PaintFragment.drawNative(context, BEGIN_LAYER);
            context.fill(0, 0, screen.width, screen.height, 0xFF000000);
            context.enableScissor(x, y, right, y + height);
            Long previous = replaying ? MinecraftPlayerAnimation.playback(replay.nanos()) : null;
            try {
                inventory.renderPlayer(context, x, y, width, height, mouseX, mouseY, replaying ? MODEL_SCALE : modelScale, EntityPreviewWidget.Tracking.LIVE);
            } finally {
                if (replaying) MinecraftPlayerAnimation.playback(previous);
            }
            int top = replaying ? replayControls.height(width) + 2 : 25;
            boolean menu = drawHud(context, x, y, width, height, mouseX, mouseY, delta, top);
            if (!impersonation.engaged() && !replaying) {
                expand.setPosition(right - 21, y + 3);
                expand.render(context, mouseX, mouseY, delta);
            }
            int buttonRight = right - (impersonation.engaged() || replaying ? 1 : 22);
            if (!replaying && !impersonation.engaged()) {
                boolean labels = width >= (audio.isVisible() ? 324 : 252);
                worldView.setMessage(labels ? scene.worldView() ? "Model" : "World View" : "");
                perspective.setMessage(labels ? scene.firstPerson() ? "Third Person" : "First Person" : "");
                control.setMessage(width >= (audio.isVisible() ? 208 : 136) ? "Control" : "");
                buttonRight = placeButton(worldView, buttonRight, y + 3, context, mouseX, mouseY, delta);
                buttonRight = placeButton(perspective, buttonRight, y + 3, context, mouseX, mouseY, delta);
            } else if (impersonation.touchControls() != null) {
                control.setMessage(width >= 208 ? "Control" : "");
            }
            if (!replaying && (!impersonation.engaged() || impersonation.touchControls() != null)) {
                control.setSelected(impersonation.engaged());
                buttonRight = placeButton(audio, buttonRight, y + 3, context, mouseX, mouseY, delta);
                buttonRight = placeButton(control, buttonRight, y + 3, context, mouseX, mouseY, delta);
            }
            int effectsX = x + (impersonation.touchControls() == null ? 0 : PlayerTouchControls.TOOL_WIDTH);
            renderEffects(context, mouseX, mouseY, 0, effectsX, replaying ? y + top : y, Math.max(0, buttonRight - effectsX));
            if (replaying) replayControls.draw(context, x, y, width, mouseX, mouseY);
            drawNotice(context, x, y, width);
            context.disableScissor();
            if (menu) container.drawTooltip(context, mouseX, mouseY);
            renderPlayerHints(context);
        } finally {
            context.popScissorState();
        }
    }

    private boolean drawHud(IDrawContext context, int x, int y, int width, int height, int mouseX, int mouseY, float delta, int top) {
        int right = x + width;
        boolean menu = containerOverlay();
        PlayerTouchControls touch = impersonation.touchControls();
        int hudY = hud.placeExpanded(x, y, width, height, motion.animation() != null && motion.animation().leftHanded(), touch != null);
        if (touch != null) top = Math.max(top, PlayerTouchControls.TOOL_HEIGHT);
        chat.draw(context, x + 5, y + top, Math.clamp(width - 10, 1, 320), Math.max(0, hudY - y - top - 5), 1, impersonation.chat.active());
        hud.setTooltipsEnabled(!menu && touch == null);
        hud.render(context, mouseX, mouseY, delta);
        if (menu) {
            context.fillGradient(x, y, right, y + height, 0xC0101010, 0xD0101010);
            int inset = touch == null ? 0 : top;
            container.draw(context, x, y + inset, width, height - inset, mouseX, mouseY, hud.expandedScale());
        } else if (scene.viewingEyes()) hud.crosshair(context, x, y, width, height);
        if (controlling()) {
            impersonation.chat.draw(context, x, y, width, height);
            if (touch != null && !impersonation.chat.active()) {
                touch.draw(context, x, y, width, height, hudY, menu, delta);
                return menu;
            }
            String label = impersonation.active() ? "Controlling  ·  Esc To Release" : "Requesting Control";
            context.fill(x + 3, y + 3, x + TextRenderer.tr.getWidth(label) + 15, y + 21, 0xD0201414);
            context.drawText(label, x + 9, y + 8, 0xFFFFAC98, true);
        }
        return menu;
    }

    private static int placeButton(IconButton button, int right, int y, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (!button.isVisible()) return right;
        int left = right - button.getWidth();
        button.setPosition(left, y);
        button.render(context, mouseX, mouseY, delta);
        return left - 2;
    }

    private void drawNotice(IDrawContext context, int x, int y, int width) {
        if (notice == null || System.nanoTime() >= noticeUntil) return;
        int w = TextRenderer.tr.getWidth(notice);
        int start = x + Math.max(6, (width - w) / 2);
        context.fill(start - 4, y + 31, start + w + 4, y + 47, 0xE0201010);
        context.drawText(notice, start, y + 35, 0xFFFFBBAA, true);
        FrameSchedule.animate();
    }

    @Override public boolean screenOverlayMouseClicked(ReMouseEvent event) {
        if (!expanded) return false;
        if (impersonation.engaged()) impersonation.mouse(event, true);
        else if (event.button() == ReMouseButton.MIDDLE) dismissScreenOverlay();
        else if (!dispatchMouseClicked(expand, event) && !(replaying && replayControls.click(event))
                && !dispatchMouseClicked(worldView, event) && !dispatchMouseClicked(audio, event) && !dispatchMouseClicked(control, event)
                && !dispatchMouseClicked(perspective, event) && !containerOverlay()) cameraClick(event);
        return event.finish(true);
    }

    @Override public boolean screenOverlayMouseDragged(ReMouseEvent event) {
        if (!expanded) return false;
        if (impersonation.engaged()) impersonation.drag(event);
        else if (replaying) replayControls.drag(event);
        else if (orbiting) mouseDragged(event);
        return event.finish(true);
    }

    @Override public boolean screenOverlayMouseReleased(ReMouseEvent event) {
        if (!expanded) return false;
        if (impersonation.engaged()) impersonation.mouse(event, false);
        else if (replaying) replayControls.release(event);
        if (event.button() == ReMouseButton.LEFT || event.action() == ReMouseEvent.Action.CANCELLED) orbiting = false;
        return event.finish(true);
    }

    @Override public boolean screenOverlayMouseScrolled(ReScrollEvent event) {
        if (!expanded) return false;
        if (impersonation.engaged()) impersonation.scroll(event);
        else if (!(replaying && replayControls.scroll(event)) && !containerOverlay()) zoom(event);
        return event.finish(true);
    }

    void viewOptions(ReMouseEvent event) {
        var owner = paintOwner();
        if (owner == null || impersonation.engaged()) return;
        var menu = new ContextMenuWidget[1];
        menu[0] = new ContextMenuWidget.Builder(owner)
                .onClose(() -> owner.remove(menu[0]))
                .addToggle("X-Ray", Identifier.icon(IconCatalog.Icon.XRAY), scene.xray(), enabled -> {
                    if (enabled && !scene.worldView() && !replaying) toggleWorldView();
                    scene.xray(enabled);
                    invalidatePaint();
                })
                .addToggle("X-Ray Outlines", scene.xrayOutlines(), enabled -> {
                    scene.xrayOutlines(enabled);
                    invalidatePaint();
                })
                .addItem("Reset Camera", this::resetCamera, "Reset View And Zoom")
                .build();
        owner.addDrawableChild(menu[0]);
        if (expanded) owner.registerTransientWidget(menu[0]);
        menu[0].show(event.x(), event.y());
    }

    private void resetCamera() {
        scene.resetCamera();
        modelScale = MODEL_SCALE;
        updateLayers();
        invalidatePaint();
        FrameSchedule.request();
    }

    private boolean cameraClick(ReMouseEvent event) {
        if (event.button() == ReMouseButton.LEFT && scene.worldView() && !scene.firstPerson()) orbiting = true;
        else if (event.button() == ReMouseButton.RIGHT) {
            if (scene.worldView() || replaying) viewOptions(event);
            else resetCamera();
        } else return false;
        return true;
    }

    @Override public boolean capturesMiddleDrag(ReMouseEvent event) {
        return expanded || visible && expand.isVisible() && isMouseOver(event.x(), event.y());
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!visible || closed) return false;
        if (event.button() == ReMouseButton.MIDDLE && capturesMiddleDrag(event)) {
            setExpanded(true);
            return event.finish(true);
        }
        if (dispatchMouseClicked(switchView, event) || dispatchMouseClicked(expand, event)
                || dispatchMouseClicked(worldView, event)) return event.finish(true);
        if (previewAt(event.x(), event.y()) && cameraClick(event)) return event.finish(true);
        return event.finish(inventoryInteractive() && dispatchMouseClicked(inventory, event));
    }

    private boolean previewAt(double x, double y) {
        if (closed || !visible || inventoryView || viewProgress != 0 || !isMouseOver(x, y)
                || y < getY() + 3 || y >= getY() + modelHeight(getWidth()) - 3 || switchView.isMouseOver(x, y)
                || expand.isMouseOver(x, y) || worldView.isVisible() && worldView.isMouseOver(x, y) || hud.isMouseOver(x, y)) return false;
        for (IconButton effect : effects.values()) if (effect.isVisible() && effect.isMouseOver(x, y)) return false;
        return true;
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        return !event.isDirect() && previewAt(event.x(), event.y()) && zoom(event);
    }

    private boolean zoom(ReScrollEvent event) {
        double factor = PlayerPreviewScene.zoomFactor(event);
        if (!Double.isFinite(factor) || factor <= 0) return false;
        boolean world = scene.worldView() || replaying;
        boolean changed = world && scene.zoom(factor);
        if (!world || !replaying && !scene.hasWorldFrame()) {
            float next = Math.clamp((float) (modelScale / factor), .65f, 3f);
            changed |= next != modelScale;
            modelScale = next;
        }
        if (!changed) return false;
        if (scene.firstPerson()) updateLayers();
        invalidatePaint();
        FrameSchedule.request();
        return event.finish(true);
    }

    private boolean inventoryInteractive() { return !closed && visible && inventoryView && viewProgress == 1 && inventory.isVisible(); }

    @Override public void onRelease(double mouseX, double mouseY) {
        orbiting = false;
        super.onRelease(mouseX, mouseY);
    }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        if (orbiting && (event.button() == ReMouseButton.LEFT || event.action() == ReMouseEvent.Action.CANCELLED)) {
            orbiting = false;
            return event.finish(true);
        }
        return event.finish(dispatchMouseReleased(switchView, event) || inventoryInteractive() && dispatchMouseReleased(inventory, event));
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        if (orbiting && event.button() == ReMouseButton.LEFT) {
            scene.orbit((float) event.deltaX() * .75f, (float) event.deltaY() * .5f);
            invalidatePaint();
            return event.finish(true);
        }
        return event.finish(dispatchMouseDragged(switchView, event) || inventoryInteractive() && dispatchMouseDragged(inventory, event));
    }

    @Override public boolean textInput(ReTextInputEvent event) {
        return expanded && impersonation.engaged() && event.finish(impersonation.textInput(event));
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        if (expanded) {
            if (impersonation.engaged()) impersonation.key(event);
            else if (event.key() == ReKey.F5) return false;
            else if (replaying && replayControls.key(event)) return event.finish(true);
            else if (event.key() == ReKey.ESCAPE) dismissScreenOverlay();
            else if (SWITCH_PERSPECTIVE.matches(event) && !event.repeat()) togglePerspective();
            return event.finish(true);
        }
        return event.finish(inventoryInteractive() && inventory.keyPressed(event.retarget(inventory)) || super.keyPressed(event));
    }

    @Override public boolean keyReleased(ReKeyEvent event) {
        if (!expanded || !impersonation.engaged()) return false;
        impersonation.key(event);
        return event.finish(true);
    }

    @Override public void renderHintOverlay(IDrawContext context) {
        if (closed || expanded) return;
        switchView.renderHintOverlay(context);
        if (visible && visualsActive && containerView && containerOpen && inventoryView && viewProgress == 1) container.drawTooltip(context, containerMouseX, containerMouseY);
        else if (inventoryView && hasInventory && (inventoryHovered || inventory.hasCursorItem())) inventory.renderHintOverlay(context);
        else if (!inventoryView && viewProgress == 0 && hud.isVisible()) renderPlayerHints(context);
    }

    private void renderPlayerHints(IDrawContext context) {
        if (expand.isVisible()) expand.renderHintOverlay(context);
        if (worldView.isVisible()) worldView.renderHintOverlay(context);
        if (audio.isVisible()) audio.renderHintOverlay(context);
        if (perspective.isVisible()) perspective.renderHintOverlay(context);
        if (control.isVisible()) control.renderHintOverlay(context);
        hud.renderHintOverlay(context);
        for (String id : effectIds) effects.get(id).renderHintOverlay(context);
    }

    @Override public void cleanup() { close(); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        admitted = null;
        releaseReplay();
        releaseVisuals();
        scene.close();
        inventory.cleanup();
        if (hosted != null) attachPaint(null, null);
    }
}
