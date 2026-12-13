package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.PlayerSectionState;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerEffect;
import restudio.rebase.minecraft.player.PlayerItem;
import restudio.rebase.ui.widgets.EntityPreviewWidget;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.util.Identifier;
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
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.command.Keybinding;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.ScreenOverlayWidget;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayDeque;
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
    private final UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final Runnable expansionChanged;
    private volatile ReSyncFlowClient visualClient;
    private final Object visualDeliveryLock = new Object();
    private final ArrayDeque<VisualDelivery> visualDeliveries = new ArrayDeque<>();
    private boolean visualDeliveryQueued;
    private record VisualDelivery(ReSyncFlowClient source, long ticket, PlayerVisualEvent event) {}
    private AutoCloseable visualWatch;
    private boolean visualsActive;
    private long visualSequence;
    private volatile long visualGeneration;
    private long visualRetryAt;
    private long visualTick = -1;
    private long motionEpoch = -1;
    private final PlayerMotionClock motionClock = new PlayerMotionClock();
    private boolean orbiting;
    private boolean expanded;
    private int visualConnectionGeneration = -1;
    private String useItem = "";
    private MinecraftPlayerAnimation animation;
    private long localSwing;
    private record Swing(long start, int duration, boolean offHand) {}
    private Swing pendingSwing;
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
    private final IconButton perspective;
    private final IconButton history;
    private final IconButton control;
    private final PlayerImpersonation impersonation;
    private final PlayerControlPreview preview = new PlayerControlPreview(this::refreshPreview);
    private final PlayerRecordingPanel recordings;
    private WorldMapSession liveSurface;
    private boolean replaying;
    private boolean returnToLive;
    private PlayerReplay.Recording recordingIndicator;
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
        this.controller = Objects.requireNonNull(controller);
        this.expansionChanged = Objects.requireNonNull(expansionChanged);
        inventory = new InventoryWidget(0, 0, 176, 166, player, controller, null, InventoryWidget.Mode.INVENTORY,
                () -> false, () -> {}, delay -> {});
        inventory.setPlayerPreviewVisible(false);
        inventory.setPlayerPreviewMasked(true);
        scene = new PlayerPreviewScene(player.getUuid());
        inventory.setLiveRenderer((context, entity, x, y, width, height) ->
                scene.draw(context, entity, x, y, width, height, visualClient, motionEpoch));
        hud = new PlayerHudWidget(controller.getReSyncServerId(), inventory::gameAssets);
        chat = new PlayerChatOverlay(inventory::gameAssets);
        container = new PlayerContainerPreview(inventory::gameAssets, controller.getReSyncServerId());
        impersonation = new PlayerImpersonation(player.getUuid(), scene, container, preview, this::notice, this::swing);
        recordings = new PlayerRecordingPanel(player.getUuid(), new PlayerReplay.Listener() {
            @Override public void changed() { recordingChanged(); }
            @Override public void reset() { resetReplay(); }
            @Override public void visual(PlayerVisualEvent event) { playVisual(event); }
            @Override public void preview(PlayerVisualEvent event) { scene.preview(event.scene(), event.receivedNanos(), event.motionEpoch()); }
            @Override public void data(PlayerData data) { playData(data); }
            @Override public void error(String message) { recordings.error(message); }
        }, this::leaveLibrary);
        history = new IconButton.Builder().imagePath("history.png").size(18, 18).animateElevation(false).entranceAnimation(false)
                .hint("Recordings").onClick(() -> openRecordings(paintOwner())).build();
        control = new IconButton.Builder().label("Control").size(62, 18).animateElevation(false).entranceAnimation(false)
                .hint("Control Player\nWASD To Move  ·  E For Inventory  ·  Esc To Release\nT To Chat  ·  / For Commands\nPlayers With Release Permission Can Press F To End Control")
                .onClick(() -> impersonation.start(paintOwner(), visualClient, visualConnectionGeneration, swingSlot)).build();
        switchView = new IconButton.Builder().imagePath("armor.png").size(18, 18).animateElevation(false).hint("Show Inventory").onClick(this::switchView).build();
        expand = new IconButton.Builder().imagePath("fullscreen.png").size(18, 18).animateElevation(false).entranceAnimation(false)
                .hint("Expand Preview (Middle Click)").onClick(() -> setExpanded(!expanded)).build();
        perspective = new IconButton.Builder().label("First Person").size(86, 18).animateElevation(false).entranceAnimation(false)
                .hint("Switch Perspective (" + SWITCH_PERSPECTIVE.display() + ")").onClick(this::togglePerspective).build();
        children = List.of(switchView, expand, perspective, history, control, inventory, hud, inventoryState);
        animateElevation = false;
        entranceAnimationEnabled = false;
        enableHoverColors = false;
        roundedCorners = false;
        setClickableSurface(false);
        updateView();
    }

    public void setSurface(WorldMapSession session) {
        liveSurface = session;
        if (!replaying) scene.setSurface(session);
    }

    private void notice(String message) {
        notice = message;
        noticeUntil = System.nanoTime() + 4_000_000_000L;
        FrameSchedule.request();
    }

    public boolean recordingsAvailable() {
        return !closed && recordings.available(controller.playerRecordingClient());
    }

    public void openRecordings(Screen owner) {
        if (closed || impersonation.engaged()) return;
        returnToLive = expanded;
        recordings.open(controller.playerRecordingClient(), owner, player.getName(), playerOnline);
    }

    private void leaveLibrary() {
        if (!returnToLive || !playerOnline) setExpanded(false);
        else syncVisuals();
        updateLayers();
    }

    private void recordingChanged() {
        recordings.changed();
        if (replaying && !recordings.watching()) {
            replaying = false;
            clearPreview();
            scene.setSurface(liveSurface);
            PlayerManagementSnapshot snapshot = admitted;
            admitted = null;
            if (snapshot != null && !closed) update(snapshot);
            inventory.preview(preview.data());
        }
        updateLayers();
        FrameSchedule.request();
    }

    private void resetReplay() {
        if (!replaying) {
            replaying = true;
            recordings.playing();
            recordings.controls().mount(paintOwner(), this::dismissScreenOverlay);
            inventoryView = false;
            viewProgress = 0;
            setExpanded(true);
            detachVisuals();
        }
        clearPreview();
        scene.replay(recordings.replay().surface());
    }

    private void playVisual(PlayerVisualEvent event) {
        if (!replaying || !player.getUuid().equals(event.playerId())) return;
        if (event.scene() != null) {
            if (event.motionEpoch() >= motionEpoch) {
                motionEpoch = event.motionEpoch();
                scene.update(event.scene(), motionEpoch, event.receivedNanos(), -1);
            }
        } else {
            applyVisual(event);
        }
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
        playerOnline = snapshot.player().isOnline();
        recordings.online(playerOnline);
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
        inventory.setPlayerAnimation(preview.animation(animation));
        FrameSchedule.request();
    }

    private void present(PlayerData data) {
        PlayerItem mainHand = data == null ? null : data.mainHand();
        int selectedSlot = data == null ? -1 : data.selectedSlot();
        if (selectedSlot != swingSlot) pendingSwing = null;
        swingSlot = selectedSlot;
        if (swingItem != mainHand) {
            HeldKind kind = heldKind(mainHand);
            if (!Objects.equals(swingKind, kind)) pendingSwing = null;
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
        PlayerReplay.Recording activeRecording = playerOnline && recordings.recording() ? recordings.replay().active() : null;
        if (recordingIndicator != activeRecording) {
            recordingIndicator = activeRecording;
            history.setIcon(Identifier.icon(recordingIndicator != null ? "video.png" : "history.png"));
            history.setHint(recordingIndicator != null ? recordingIndicator.details() + " · Open Recordings" : "Recordings");
            history.setAccent(recordingIndicator != null ? ThemeManager.getAccent("danger") : ThemeManager.getDefaultAccent());
        }
        boolean showInventory = inventoryView || viewProgress > 0;
        if (showInventory) orbiting = false;
        switchView.setVisible(!expanded);
        expand.setVisible(!replaying && (expanded || !showInventory && visualsActive && scene.ready()));
        boolean live = !recordings.watching() && !recordings.library() && !impersonation.engaged();
        perspective.setVisible(expanded && live && scene.supportsFirstPerson());
        control.setVisible(expanded && live && impersonation.available(visualClient));
        history.setVisible(live && !showInventory && visualsActive && recordingsAvailable());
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
        if (expanded || recordings.library() || visualsActive && recordings.recording()) recordings.advance(controller.playerRecordingClient());
        if (expanded) impersonation.advance(visualClient, containerOpen ? containerSnapshot : null, inventory);
        advanceSwing();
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
        if (!selected) recordings.hide();
        if (!active && (!selected || !replaying && !recordings.library())) dismissScreenOverlay();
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
            recordings.hide();
            releaseVisuals();
        }
    }

    private void syncVisuals() {
        if (replaying) return;
        ReSyncFlowClient next = !closed && visible && visualsActive && playerOnline ? controller.playerVisualClient() : null;
        if (next == visualClient) return;
        releaseVisuals();
        if (next == null || System.currentTimeMillis() < visualRetryAt) return;
        visualClient = next;
        long ticket = visualGeneration;
        try {
            visualWatch = next.watchPlayerVisuals(player.getUuid(), event -> enqueueVisual(next, ticket, event));
        } catch (RuntimeException failure) {
            releaseVisuals();
            visualRetryAt = System.currentTimeMillis() + 2000;
        }
    }

    private void enqueueVisual(ReSyncFlowClient source, long ticket, PlayerVisualEvent event) {
        synchronized (visualDeliveryLock) {
            if (visualGeneration != ticket || visualClient != source) return;
            VisualDelivery tail = visualDeliveries.peekLast();
            if (event.replaceable() && tail != null && tail.event().replaceable()
                    && tail.ticket() == ticket && tail.event().connectionGeneration() == event.connectionGeneration()
                    && tail.event().motionEpoch() == event.motionEpoch()) visualDeliveries.removeLast();
            if (visualDeliveries.size() >= 256) {
                source.rejectPlayerStreamDelivery(event.connectionGeneration());
                throw new IllegalStateException("Player Preview Delivery Is Full");
            }
            visualDeliveries.addLast(new VisualDelivery(source, ticket, event));
            if (visualDeliveryQueued) return;
            visualDeliveryQueued = true;
        }
        scheduleVisualDrain();
    }

    private void scheduleVisualDrain() {
        try {
            ScreenManager.getInstance().execute(this::drainVisuals);
        } catch (RuntimeException | Error failure) {
            VisualDelivery rejected;
            synchronized (visualDeliveryLock) {
                rejected = visualDeliveries.peekFirst();
                visualDeliveries.clear();
                visualDeliveryQueued = false;
            }
            if (rejected != null) rejected.source().rejectPlayerStreamDelivery(rejected.event().connectionGeneration());
            throw failure;
        }
    }

    private void drainVisuals() {
        long started = System.nanoTime();
        for (int count = 0; count < 32; count++) {
            VisualDelivery delivery;
            synchronized (visualDeliveryLock) {
                delivery = visualDeliveries.pollFirst();
                if (delivery == null) {
                    visualDeliveryQueued = false;
                    return;
                }
            }
            PlayerVisualEvent event = delivery.event();
            ReSyncFlowClient source = delivery.source();
            if (!closed && visible && visualsActive && visualGeneration == delivery.ticket() && visualClient == source
                    && controller.playerVisualClient() == source && player.getUuid().equals(event.playerId())
                    && (event.connectionGeneration() < 0 || source.isPlayerStreamCurrent(event.connectionGeneration()))) {
                try {
                    if (event.connectionGeneration() >= 0 && event.connectionGeneration() != visualConnectionGeneration) {
                        resetVisualState();
                        visualConnectionGeneration = event.connectionGeneration();
                    }
                    if (event.scene() != null) {
                        if (event.motionEpoch() >= motionEpoch) scene.update(event.scene(), event.motionEpoch(), displayTime(event), event.connectionGeneration());
                    } else if (event.sequence() > visualSequence) {
                        visualSequence = event.sequence();
                        applyVisual(event);
                    }
                } catch (RuntimeException | Error failure) {
                    source.rejectPlayerStreamDelivery(event.connectionGeneration());
                }
            }
            if (System.nanoTime() - started >= 4_000_000L) break;
        }
        synchronized (visualDeliveryLock) {
            if (visualDeliveries.isEmpty()) {
                visualDeliveryQueued = false;
                return;
            }
        }
        scheduleVisualDrain();
    }

    private long displayTime(PlayerVisualEvent event) {
        return replaying ? event.receivedNanos() : motionClock.sample(event.serverTick(), event.receivedNanos(), event.scene() != null, impersonation.active());
    }

    private void applyVisual(PlayerVisualEvent event) {
        if (event.pose() != null && event.serverTick() >= 0 && event.serverTick() < visualTick) return;
        long at = event.pose() != null || event.look() != null || event.swing() ? displayTime(event) : 0;
        if (event.pose() != null) {
            visualTick = Math.max(visualTick, event.serverTick());
            if (motionEpoch >= 0 && event.motionEpoch() >= 0 && motionEpoch != event.motionEpoch()) {
                animation = null;
                pendingSwing = null;
                inventory.setPlayerAnimation(null);
                inventory.resetItemMoves();
            }
            if (event.motionEpoch() >= 0) motionEpoch = event.motionEpoch();
            scene.pose(motionEpoch, event.sprinting(), event.flying(), event.onGround(), at);
        }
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
        if ("breakStop".equals(event.action())) {
            pendingSwing = null;
            scene.stopBreaking();
            return;
        }
        long started = animation == null ? 0 : animation.startedNanos();
        int duration = animation == null ? 6 : animation.durationTicks();
        boolean offHand = animation != null && animation.offHand();
        MinecraftPlayerAnimation.Pose pose = event.pose() != null ? event.pose() : animation == null ? null : animation.pose();
        MinecraftPlayerAnimation.Look look = event.look() != null ? event.look() : animation == null ? null : animation.look();
        if (event.look() != null) look = new MinecraftPlayerAnimation.Look(look.receivedNanos(), look.yaw(), look.pitch(), look.bodyYaw(), at);
        MinecraftPlayerAnimation.Pose previous = animation == null ? null : animation.pose();
        if (event.pose() != null) {
            boolean changedUse = previous != null && (previous.usingItem() != pose.usingItem() || previous.useOffHand() != pose.useOffHand()
                    || !previous.useAction().equals(pose.useAction()) || !useItem.equals(event.useItem()) || pose.useTicks() < previous.useTicks());
            if (pose.sleeping() || pose.dead() || changedUse || animation != null && animation.leftHanded() != event.leftHanded()) {
                started = 0;
                pendingSwing = null;
            }
            useItem = event.useItem();
        }
        if (event.swing() && (pose == null || !pose.dead() && !pose.sleeping())) {
            boolean breaking = "breakSwing".equals(event.action());
            if (localSwing != 0 && impersonation.active() && !event.offHand() && event.receivedNanos() >= localSwing
                    && event.receivedNanos() - localSwing < 1_000_000_000L) {
                localSwing = 0;
                duration = event.durationTicks();
            } else if (started == 0 || (replaying ? animation.progressAt(at) : animation.progress()) >= 1) {
                started = at;
                duration = event.durationTicks();
                offHand = event.offHand();
                pendingSwing = null;
            } else if (animation.progressAt(at) >= .5f && pendingSwing == null) {
                long next = breaking ? Math.max(at, started + duration * 50_000_000L) : at;
                pendingSwing = new Swing(next, event.durationTicks(), event.offHand());
            }
        }
        animation = new MinecraftPlayerAnimation(started, duration, offHand, event.leftHanded(), pose, look);
        inventory.setPlayerAnimation(preview.animation(animation));
    }

    private void swing() {
        if (animation == null) return;
        var pose = animation.pose();
        if (pose != null && (pose.dead() || pose.sleeping() || pose.usingNow() || pose.spectator())) return;
        localSwing = System.nanoTime();
        if (animation.startedNanos() != 0 && animation.progressAt(localSwing) < .5f) return;
        pendingSwing = null;
        animation = new MinecraftPlayerAnimation(localSwing, animation.durationTicks(), false, animation.leftHanded(), pose, animation.look());
        inventory.setPlayerAnimation(preview.animation(animation));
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

    private void advanceSwing() {
        if (animation == null || pendingSwing == null) return;
        long now = replaying ? recordings.replay().nanos() : System.nanoTime();
        if (now < pendingSwing.start()) return;
        Swing pending = pendingSwing;
        pendingSwing = null;
        if (now - pending.start() >= pending.duration() * 50_000_000L) return;
        animation = new MinecraftPlayerAnimation(pending.start(), pending.duration(), pending.offHand(), animation.leftHanded(), animation.pose(), animation.look());
        inventory.setPlayerAnimation(preview.animation(animation));
    }

    private void releaseVisuals() {
        detachVisuals();
        resetVisualState();
    }

    private void detachVisuals() {
        impersonation.stop();
        synchronized (visualDeliveryLock) {
            visualGeneration++;
            visualClient = null;
            visualDeliveries.clear();
        }
        if (visualWatch != null) {
            try { visualWatch.close(); } catch (Exception ignored) {}
        }
        visualWatch = null;
        visualConnectionGeneration = -1;
    }

    private void resetVisualState() {
        if (!recordings.library()) dismissScreenOverlay();
        clearPreview();
    }

    private void clearPreview() {
        impersonation.stop();
        scene.stop();
        visualSequence = 0;
        visualTick = motionEpoch = -1;
        motionClock.reset();
        orbiting = false;
        useItem = "";
        animation = null;
        localSwing = 0;
        pendingSwing = null;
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
                        mouseX, mouseY + slide, 1.45f, playerOnline && visualClient != null && animation != null && animation.look() != null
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
            renderEffects(context, mouseX, mouseY, outgoing, getX(), getY(), getWidth() - (expand.isVisible() ? 40 : 20) - (history.isVisible() ? 20 : 0));
        } finally {
            context.popScissorState();
        }
        switchView.setPosition(getX() + getWidth() - 21, getY() + 3);
        switchView.render(context, mouseX, mouseY, 0f);
        if (expand.isVisible()) {
            expand.setPosition(getX() + getWidth() - 41, getY() + 3);
            expand.render(context, mouseX, mouseY, 0f);
        }
        if (history.isVisible()) drawHistory(context, mouseX, mouseY, getX() + getWidth() - (expand.isVisible() ? 61 : 41), getY() + 3);
    }

    private void drawHistory(IDrawContext context, int mouseX, int mouseY, int x, int y) {
        history.setPosition(x, y);
        history.render(context, mouseX, mouseY, 0f);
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
            List<Widget> next = new ArrayList<>(List.of(switchView, expand, perspective, history, control, inventory, hud, inventoryState));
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
        if (expanded == value || value && (closed || inventoryView || viewProgress != 0 || !scene.ready() && !recordings.watching())) return;
        expanded = value;
        hud.setExpanded(value);
        orbiting = false;
        if (!value) {
            impersonation.stop();
            if (!recordings.library()) recordings.hide();
            scene.firstPerson(false);
            updatePerspective();
        }
        expand.setIcon(value ? "close.png" : "fullscreen.png");
        expand.setHint(value ? "Close Preview (Esc)" : "Expand Preview (Middle Click)");
        updateLayers();
        invalidatePaint();
        expansionChanged.run();
        FrameSchedule.request();
    }

    private void togglePerspective() {
        if (!expanded || !scene.supportsFirstPerson()) return;
        orbiting = false;
        scene.firstPerson(!scene.firstPerson());
        updatePerspective();
        FrameSchedule.request();
    }

    private void updatePerspective() {
        perspective.setMessage(scene.firstPerson() ? "Third Person" : "First Person");
        String hint = "Switch Perspective (" + SWITCH_PERSPECTIVE.display() + ")";
        if (scene.firstPerson()) hint += "\nField Of View " + scene.fieldOfView() + "°\nScroll To Zoom\nRight Click To Reset";
        perspective.setHint(hint);
    }

    @Override public boolean hasScreenOverlay() { return expanded; }
    @Override public void dismissScreenOverlay() { setExpanded(false); }
    @Override public boolean isMouseOverScreenOverlay(double x, double y) { return expanded; }

    private boolean containerOverlay() { return impersonation.overlay(containerOpen) && scene.viewingEyes(); }

    @Override public void renderScreenOverlay(IDrawContext context, int mouseX, int mouseY, float delta) {
        Screen screen = paintOwner();
        if (!expanded || screen == null || screen.width < 1 || screen.height < 1) return;
        int width = Math.min(screen.width, (int) (screen.height * PlayerSceneView.MAX_ASPECT));
        int height = Math.min(screen.height, (int) (width / PlayerSceneView.MIN_ASPECT));
        int x = (screen.width - width) / 2, y = (screen.height - height) / 2;
        int right = x + width;
        context.pushScissorState();
        try {
            context.clearScissor();
            PaintFragment.drawNative(context, BEGIN_LAYER);
            context.fill(0, 0, screen.width, screen.height, 0xFF000000);
            context.enableScissor(x, y, right, y + height);
            Long previous = replaying ? MinecraftPlayerAnimation.playback(recordings.replay().nanos()) : null;
            try {
                inventory.renderPlayer(context, x, y, width, height, mouseX, mouseY, 1.45f, EntityPreviewWidget.Tracking.LIVE);
            } finally {
                if (replaying) MinecraftPlayerAnimation.playback(previous);
            }
            boolean menu = containerOverlay();
            int hudY = hud.placeExpanded(x, y, width, height, animation != null && animation.leftHanded());
            int top = replaying ? recordings.controls().height(width) + 2 : 25;
            chat.draw(context, x + 5, y + top, Math.clamp(width - 10, 1, 320), Math.max(0, hudY - y - top - 5), 1, impersonation.chat.active());
            hud.setTooltipsEnabled(!menu);
            hud.render(context, mouseX, mouseY, delta);
            if (menu) {
                context.fillGradient(x, y, right, y + height, 0xC0101010, 0xD0101010);
                container.draw(context, x, y, width, height, mouseX, mouseY, hud.expandedScale());
            } else if (scene.viewingEyes()) hud.crosshair(context, x, y, width, height);
            if (impersonation.engaged()) {
                impersonation.chat.draw(context, x, y, width, height);
                String label = impersonation.active() ? "Controlling  ·  Esc To Release" : "Requesting Control";
                context.fill(x + 3, y + 3, x + TextRenderer.tr.getWidth(label) + 15, y + 21, 0xD0201414);
                context.drawText(label, x + 9, y + 8, 0xFFFFAC98, true);
            } else if (!replaying) {
                expand.setPosition(right - 21, y + 3);
                expand.render(context, mouseX, mouseY, delta);
            }
            int controls = impersonation.engaged() || replaying ? 0 : 20;
            if (perspective.isVisible()) {
                controls += perspective.getWidth() + 2;
                perspective.setPosition(right - controls - 1, y + 3);
                perspective.render(context, mouseX, mouseY, delta);
            }
            if (history.isVisible()) {
                controls += 20;
                drawHistory(context, mouseX, mouseY, right - controls - 1, y + 3);
            }
            if (control.isVisible()) {
                controls += control.getWidth() + 2;
                control.setPosition(right - controls - 1, y + 3);
                control.render(context, mouseX, mouseY, delta);
            }
            renderEffects(context, mouseX, mouseY, 0, x, replaying ? y + top : y, width - controls);
            if (replaying) recordings.controls().draw(context, x, y, width, mouseX, mouseY);
            drawNotice(context, x, y, width);
            context.disableScissor();
            if (menu) container.drawTooltip(context, mouseX, mouseY);
            renderPlayerHints(context);
        } finally {
            context.popScissorState();
        }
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
        if (recordings.library()) return event.finish(true);
        if (impersonation.engaged()) impersonation.mouse(event, true);
        else if (event.button() == ReMouseButton.MIDDLE) dismissScreenOverlay();
        else if (!dispatchMouseClicked(expand, event) && !(replaying && recordings.controls().click(event)) && !dispatchMouseClicked(history, event)
                && !dispatchMouseClicked(control, event) && !dispatchMouseClicked(perspective, event) && !containerOverlay()) cameraClick(event);
        return event.finish(true);
    }

    @Override public boolean screenOverlayMouseDragged(ReMouseEvent event) {
        if (!expanded) return false;
        if (impersonation.engaged()) impersonation.drag(event);
        else if (replaying) recordings.controls().drag(event);
        else if (orbiting) mouseDragged(event);
        return event.finish(true);
    }

    @Override public boolean screenOverlayMouseReleased(ReMouseEvent event) {
        if (!expanded) return false;
        if (impersonation.engaged()) impersonation.mouse(event, false);
        else if (replaying) recordings.controls().release(event);
        if (event.button() == ReMouseButton.LEFT || event.action() == ReMouseEvent.Action.CANCELLED) orbiting = false;
        return event.finish(true);
    }

    @Override public boolean screenOverlayMouseScrolled(ReScrollEvent event) {
        if (!expanded) return false;
        if (impersonation.engaged()) impersonation.scroll(event);
        else if (!recordings.library() && !(replaying && recordings.controls().scroll(event)) && !containerOverlay()) zoom(event);
        return event.finish(true);
    }

    private boolean cameraClick(ReMouseEvent event) {
        if (event.button() == ReMouseButton.LEFT && !scene.firstPerson()) orbiting = true;
        else if (event.button() == ReMouseButton.RIGHT) {
            scene.resetCamera();
            if (scene.firstPerson()) updatePerspective();
            FrameSchedule.request();
        } else return false;
        return true;
    }

    @Override public boolean capturesMiddleDrag(ReMouseEvent event) {
        return expanded || visible && visualsActive && expand.isVisible() && isMouseOver(event.x(), event.y());
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!visible || closed) return false;
        if (recordings.library()) return event.finish(true);
        if (event.button() == ReMouseButton.MIDDLE && capturesMiddleDrag(event)) {
            setExpanded(true);
            return event.finish(true);
        }
        if (dispatchMouseClicked(switchView, event) || dispatchMouseClicked(expand, event) || dispatchMouseClicked(history, event)) return event.finish(true);
        if (previewAt(event.x(), event.y()) && cameraClick(event)) return event.finish(true);
        return event.finish(inventoryInteractive() && dispatchMouseClicked(inventory, event));
    }

    private boolean previewAt(double x, double y) {
        if (closed || !visible || !visualsActive || inventoryView || viewProgress != 0 || !scene.ready() || !isMouseOver(x, y)
                || y < getY() + 3 || y >= getY() + modelHeight(getWidth()) - 3 || switchView.isMouseOver(x, y) || expand.isMouseOver(x, y) || hud.isMouseOver(x, y)) return false;
        for (IconButton effect : effects.values()) if (effect.isVisible() && effect.isMouseOver(x, y)) return false;
        return true;
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        return !recordings.library() && previewAt(event.x(), event.y()) && zoom(event);
    }

    private boolean zoom(ReScrollEvent event) {
        if (!event.isPinch() && (event.isTouch() || event.verticalAmount() == 0)) return false;
        scene.zoom(event.isPinch() ? 1 / event.scaleFactor() : Math.exp(-event.verticalAmount() * (event.isDirect() ? .005 : .12)));
        if (scene.firstPerson()) updatePerspective();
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
            return event.finish(true);
        }
        return event.finish(dispatchMouseDragged(switchView, event) || inventoryInteractive() && dispatchMouseDragged(inventory, event));
    }

    @Override public boolean textInput(ReTextInputEvent event) {
        return expanded && impersonation.engaged() && event.finish(impersonation.textInput(event));
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        if (expanded) {
            if (recordings.library()) return event.finish(true);
            if (impersonation.engaged()) impersonation.key(event);
            else if (event.key() == ReKey.F5) return false;
            else if (replaying && recordings.controls().key(event)) return event.finish(true);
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
        if (perspective.isVisible()) perspective.renderHintOverlay(context);
        if (history.isVisible()) history.renderHintOverlay(context);
        if (control.isVisible()) control.renderHintOverlay(context);
        hud.renderHintOverlay(context);
        for (String id : effectIds) effects.get(id).renderHintOverlay(context);
    }

    @Override public void cleanup() { close(); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        admitted = null;
        recordings.close();
        releaseVisuals();
        inventory.cleanup();
    }
}
