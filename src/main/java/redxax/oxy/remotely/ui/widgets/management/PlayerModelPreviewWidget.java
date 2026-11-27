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
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static restudio.rescreen.config.Config.animationsEnabled;
import static restudio.rescreen.config.Config.deltaTime;

public final class PlayerModelPreviewWidget extends AnimatedWidget implements AutoCloseable, WidgetCleanup, WidgetComposite {
    private static final float SWITCH_DURATION = 0.4f;
    private static final float SETTLE_DISTANCE = 0.5f;
    private final UnifiedPlayer player;
    private final PlayerManagerController controller;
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
    private int visualConnectionGeneration = -1;
    private String useItem = "";
    private MinecraftPlayerAnimation animation;
    private PlayerVisualEvent pendingSwing;
    private PlayerItem swingItem;
    private HeldKind swingKind;
    private int swingSlot = -1;
    private final InventoryWidget inventory;
    private final PlayerHudWidget hud;
    private final PlayerChatOverlay chat;
    private final PlayerContainerPreview container;
    private PlayerContainerSnapshot containerSnapshot;
    private boolean containerOpen;
    private boolean containerView;
    private final IconButton switchView;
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

    public PlayerModelPreviewWidget(UnifiedPlayer player, PlayerManagerController controller) {
        super(0, 0, 188, 250, "");
        this.player = Objects.requireNonNull(player);
        this.controller = Objects.requireNonNull(controller);
        inventory = new InventoryWidget(0, 0, 176, 166, player, controller, null, InventoryWidget.Mode.INVENTORY,
                () -> false, () -> {}, delay -> {});
        inventory.setPlayerPreviewVisible(false);
        inventory.setPlayerPreviewMasked(true);
        hud = new PlayerHudWidget(controller.getReSyncServerId(), inventory::gameAssets);
        chat = new PlayerChatOverlay(inventory::gameAssets);
        container = new PlayerContainerPreview(inventory::gameAssets, controller.getReSyncServerId());
        switchView = new IconButton.Builder().imagePath("armor.png").size(18, 18).animateElevation(false).hint("Show Inventory").onClick(this::switchView).build();
        children = List.of(switchView, inventory, hud, inventoryState);
        animateElevation = false;
        entranceAnimationEnabled = false;
        enableHoverColors = false;
        roundedCorners = false;
        setClickableSurface(false);
        updateView();
    }

    public void update(PlayerManagementSnapshot snapshot) {
        if (closed || snapshot == null || admitted == snapshot || !player.getUuid().equals(snapshot.player().getUuid())) return;
        admitted = snapshot;
        inventory.retarget(snapshot.player());
        PlayerData data = snapshot.playerData();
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
        playerOnline = snapshot.player().isOnline();
        PlayerSectionState<?> state = snapshot.section(PlayerSection.INVENTORY);
        hasInventory = data != null && state.supported() && state.status() != PlayerSectionState.Status.FAILED;
        inventoryState.setMessage(state.status() == PlayerSectionState.Status.LOADING ? "Loading Inventory" : "Inventory Unavailable");
        inventory.setData(data, state.revision(), snapshot.inventoryStreamId(PlayerSection.INVENTORY), playerOnline && visualClient != null);
        hud.update(data);
        updateEffects(data);
        updateView();
        syncVisuals();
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
        advanceSwing();
        float target = inventoryView ? 1 : 0;
        float speed = (float) (1d - Math.exp(-responseSpeed * Math.max(0f, deltaTime)));
        viewProgress = animationsEnabled ? viewProgress + (target - viewProgress) * speed : target;
        if (Math.abs(target - viewProgress) * Math.max(1, getHeight()) < SETTLE_DISTANCE) viewProgress = target;
        if (!inventoryView && viewProgress == 0 && !containerOpen && containerView) {
            containerView = false;
            containerSnapshot = null;
            container.clear();
            updateHeight(getWidth());
        }
        updateLayers();
    }

    public void setVisualsActive(boolean active) {
        visualsActive = active;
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
        if (!visible) releaseVisuals();
    }

    private void syncVisuals() {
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
                    if (event.sequence() > visualSequence) {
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

    private void applyVisual(PlayerVisualEvent event) {
        if (event.pose() != null) {
            if (event.serverTick() >= 0 && event.serverTick() < visualTick) return;
            visualTick = Math.max(visualTick, event.serverTick());
            if (motionEpoch >= 0 && event.motionEpoch() >= 0 && motionEpoch != event.motionEpoch()) {
                animation = null;
                pendingSwing = null;
                inventory.setPlayerAnimation(null);
                inventory.resetItemMoves();
            }
            if (event.motionEpoch() >= 0) motionEpoch = event.motionEpoch();
        }
        if (event.container() != null) {
            PlayerContainerSnapshot next = event.container().apply(containerSnapshot);
            if (next == null || next == containerSnapshot) return;
            boolean opening = "containerOpen".equals(event.action());
            containerSnapshot = next;
            container.update(next, !opening && containerOpen);
            containerOpen = true;
            if (opening) {
                containerView = true;
                inventoryView = true;
            }
            updateView();
            return;
        }
        if ("containerClose".equals(event.action())) {
            containerOpen = false;
            if (containerView) inventoryView = false;
            updateView();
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
            return;
        }
        long started = animation == null ? 0 : animation.startedNanos();
        int duration = animation == null ? 6 : animation.durationTicks();
        boolean offHand = animation != null && animation.offHand();
        MinecraftPlayerAnimation.Pose pose = event.pose() != null ? event.pose() : animation == null ? null : animation.pose();
        MinecraftPlayerAnimation.Look look = event.look() != null ? event.look() : animation == null ? null : animation.look();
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
            float progress = animation == null ? 1 : animation.progress();
            if (breaking && started != 0 && progress < 1) pendingSwing = event;
            else if (started == 0 || progress >= (breaking ? 1 : 0.5f)) {
                started = event.receivedNanos();
                duration = event.durationTicks();
                offHand = event.offHand();
                pendingSwing = null;
            }
        }
        animation = new MinecraftPlayerAnimation(started, duration, offHand, event.leftHanded(), pose, look);
        inventory.setPlayerAnimation(animation);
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
        if (animation == null || pendingSwing == null || animation.progress() < 1) return;
        PlayerVisualEvent pending = pendingSwing;
        pendingSwing = null;
        long end = animation.startedNanos() + animation.durationTicks() * 50_000_000L;
        long now = System.nanoTime();
        if (pending.receivedNanos() < end - animation.durationTicks() * 25_000_000L || now - end >= pending.durationTicks() * 50_000_000L) return;
        animation = new MinecraftPlayerAnimation(end, pending.durationTicks(), pending.offHand(), animation.leftHanded(), animation.pose(), animation.look());
        inventory.setPlayerAnimation(animation);
    }

    private void releaseVisuals() {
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
        resetVisualState();
    }

    private void resetVisualState() {
        visualSequence = 0;
        visualTick = motionEpoch = -1;
        useItem = "";
        animation = null;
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
        if (closed) return;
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
            renderEffects(context, mouseX, mouseY, outgoing);
        } finally {
            context.popScissorState();
        }
        switchView.setPosition(getX() + getWidth() - 21, getY() + 3);
        switchView.render(context, mouseX, mouseY, 0f);
    }

    private void updateEffects(PlayerData data) {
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
            List<Widget> next = new ArrayList<>(List.of(switchView, inventory, hud, inventoryState));
            next.addAll(ids.stream().map(effects::get).toList());
            children = List.copyOf(next);
            effectRevision = Long.MIN_VALUE;
        }
        for (PlayerEffect effect : shown) {
            effects.get(effect.id()).setHint(PlayerDetails.label(effect.id()) + " " + (effect.amplifier() + 1) + " · "
                    + (effect.duration() < 0 ? "Infinite" : PlayerDetails.duration(effect.duration() * 50L)));
        }
    }

    private void renderEffects(IDrawContext context, int mouseX, int mouseY, float outgoing) {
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
        int columns = Math.max(1, (getWidth() - 24) / 20);
        for (int index = 0; index < effectIds.size(); index++) {
            IconButton effect = effects.get(effectIds.get(index));
            effect.setVisible(hud.isVisible());
            effect.setPosition(getX() + getWidth() - 21 - (index % columns + 1) * 20, getY() + 3 + index / columns * 20);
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

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!visible || closed) return false;
        return event.finish(dispatchMouseClicked(switchView, event) || inventoryInteractive() && dispatchMouseClicked(inventory, event));
    }

    private boolean inventoryInteractive() { return !closed && visible && inventoryView && viewProgress == 1 && inventory.isVisible(); }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        return event.finish(dispatchMouseReleased(switchView, event) || inventoryInteractive() && dispatchMouseReleased(inventory, event));
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        return event.finish(dispatchMouseDragged(switchView, event) || inventoryInteractive() && dispatchMouseDragged(inventory, event));
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        return event.finish(inventoryInteractive() && inventory.keyPressed(event.retarget(inventory)) || super.keyPressed(event));
    }

    @Override public void renderHintOverlay(IDrawContext context) {
        if (closed) return;
        switchView.renderHintOverlay(context);
        if (visible && visualsActive && containerView && containerOpen && inventoryView && viewProgress == 1) container.drawTooltip(context, containerMouseX, containerMouseY);
        else if (inventoryView && hasInventory && (inventoryHovered || inventory.hasCursorItem())) inventory.renderHintOverlay(context);
        else if (!inventoryView && viewProgress == 0 && hud.isVisible()) {
            hud.renderHintOverlay(context);
            for (String id : effectIds) effects.get(id).renderHintOverlay(context);
        }
    }

    @Override public void cleanup() { close(); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        admitted = null;
        releaseVisuals();
        inventory.cleanup();
    }
}
