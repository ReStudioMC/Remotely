package redxax.oxy.remotely.ui.server.containers;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.restudio.Remodel.minecraft.MinecraftFigures;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.MouseCursor;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

public final class PlayerGatheringWidget extends AnimatedWidget implements WidgetCleanup, WidgetComposite {
    private static final int BAR_HEIGHT = 28;
    private static final int TAG_HEIGHT = 24;
    private static final int BUTTON_SIZE = 18;
    private static final int OPENING_ROSTER = 32;
    private static final long FOCUS_LINGER = 420_000_000L;
    private static final float PLAYER_HEIGHT = 1.8f;
    private static final float ZOOM_RATE = 0.12f;
    private static final int HIGHLIGHT = 0xFFE1F5FF;
    private static final String INPUT_HINT = "Click To Focus · Scroll To Zoom · Drag To Pan · Right Drag To Orbit";
    private static final String PROFILE_HINT = "Click Focused Player Again To Open Profile";

    private final PlayerManagerController controller;
    private final Consumer<UnifiedPlayer> onOpen;
    private final RemotelyConfigStore config;
    private final PlayerGatheringStage stage = new PlayerGatheringStage();
    private final IconButton fit = button("fullscreen.png", "Fit All Players", this::fit);
    private final IconButton formation = button("layout.png", "Player Formation", this::toggleFormation);
    private final IconButton equipment = button("armor.png", "Hide Player Equipment", this::toggleEquipment);
    private final NameTag firstTag = new NameTag();
    private final NameTag secondTag = new NameTag();
    private final MountableButtonWidget header;
    private final List<AnimatedWidget> children;
    private String headerDescription = INPUT_HINT;
    private List<UnifiedPlayer> players = List.of();
    private final PlayerCrowdSkins crowdSkins = new PlayerCrowdSkins();
    private final PlayerCrowdEquipment crowdEquipment;
    private PlayerCrowdLayout layout;
    private Async<PlayerCrowdLayout> pendingLayout;
    private List<MinecraftFigures> figures = List.of();
    private boolean resetOnNextSet = true;
    private boolean startOnAdmission;
    private boolean startPending;
    private boolean fitPending;
    private boolean boundsPending;
    private boolean showEquipment = true;
    private boolean clustered = true;
    private ReMouseButton dragButton = ReMouseButton.UNKNOWN;
    private boolean dragged;
    private double dragX;
    private double dragY;
    private UUID focusPlayer;
    private PlayerManagerController.ProfilePrewarm profilePrewarm;
    private EquipmentFade focusedGear;
    private EquipmentFade outgoingGear;
    private long focusTagUntil;
    private long focusEquipmentUntil;
    private boolean focusPending;
    private boolean closed;

    public PlayerGatheringWidget(PlayerManagerController controller, Consumer<UnifiedPlayer> onOpen) {
        super(0, 0, 1, 1, "Player Gathering");
        this.controller = Objects.requireNonNull(controller);
        crowdEquipment = new PlayerCrowdEquipment(controller, this::invalidatePaint);
        this.onOpen = Objects.requireNonNull(onOpen);
        RemotelyClient client = RemotelyClient.INSTANCE;
        RemotelyConfigStore store = client == null ? null : client.getComposition().configManager();
        config = store instanceof RemotelyConfigStore.RemotelyDefaults ? null : store;
        selectable = false;
        autoSetHovered = false;
        entranceAnimationEnabled = false;
        setCursorHoverReactive(true);
        setAnimateElevation(false);
        setEnableHoverColors(false);
        setTopShadowIntensity(0);
        if (config != null) {
            showEquipment = config.getPlayerGatheringEquipment();
            clustered = config.getPlayerGatheringClusters();
        }
        header = new MountableButtonWidget.Builder("Loading Players").iconPath("steve.png").description(INPUT_HINT)
                .addWidget(fit)
                .addWidget(formation).addWidget(equipment).mountedGap(2).headerPadding(4).entranceAnimation(false).build();
        header.autoSetHovered = false;
        header.setEnableHoverColors(false);
        header.setCursorHoverReactive(false);
        header.setClickableSurface(false);
        children = List.of(header, firstTag.widget, secondTag.widget);
        updateFormation();
        updateEquipment();
    }

    private static IconButton button(String icon, String hint, Runnable action) {
        return new IconButton.Builder().size(BUTTON_SIZE, BUTTON_SIZE).imagePath(icon).hint(hint).onClick(action)
                .animateElevation(false).entranceAnimation(false).collaboration(false).build();
    }

    public void setPlayers(List<UnifiedPlayer> players) {
        if (closed || this.players == players && !resetOnNextSet) return;
        this.players = players;
        header.setName(formatCount(players.size()) + (players.size() == 1 ? " Player" : " Players"));
        if (resetOnNextSet) {
            startOnAdmission = true;
            resetOnNextSet = false;
        }
        requestLayout();
    }

    public void resetViewOnNextRoster() {
        resetOnNextSet = true;
    }

    private void requestLayout() {
        if (pendingLayout != null) return;
        List<UnifiedPlayer> roster = players;
        boolean clusters = clustered;
        PlayerCrowdLayout previous = layout;
        boolean reset = startOnAdmission;
        crowdSkins.building();
        pendingLayout = AsyncTools.supply(TaskSchedulers.current(), () -> PlayerCrowdLayout.build(roster, clusters, reset ? null : previous, crowdSkins::material));
        pendingLayout.whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed) return;
            pendingLayout = null;
            if (players != roster || clustered != clusters) {
                requestLayout();
                return;
            }
            if (failure == null) {
                int previousFocus = focusedIndex();
                result.retainEquipment(previous);
                layout = result;
                crowdSkins.admitted(result);
                firstTag.retarget(result);
                secondTag.retarget(result);
                if (outgoingGear != null) {
                    int outgoing = layout.index(outgoingGear.player);
                    if (outgoing < 0 || !outgoingGear.matches(layout.player(outgoing))) outgoingGear = null;
                }
                boundsPending = true;
                if (startOnAdmission) {
                    startPending = true;
                    startOnAdmission = false;
                    clearFocusedPlayer();
                } else if (focusPlayer != null) {
                    int focus = focusedIndex();
                    if (focus < 0) clearFocusedPlayer();
                    else {
                        UnifiedPlayer player = layout.player(focus);
                        if (focusedGear != null) focusedGear.retarget(player);
                        if (profilePrewarm != null) profilePrewarm.retarget(player);
                        if (previousFocus >= 0 && (layout.x(focus) != previous.x(previousFocus)
                                || layout.z(focus) != previous.z(previousFocus))) focusPending = true;
                    }
                }
            } else if (layout == null) header.setName("Player Gathering Is Unavailable");
            invalidatePaint();
        }));
    }

    private void fit() {
        fitPending = true;
        clearFocusedPlayer();
        invalidatePaint();
    }

    private void toggleFormation() {
        clustered = !clustered;
        if (config != null) config.setPlayerGatheringClusters(clustered);
        updateFormation();
        startOnAdmission = true;
        requestLayout();
    }

    private void updateFormation() {
        formation.setHint(clustered ? "Formation · Conversation Groups" : "Formation · Rows");
        formation.setSelected(!clustered);
    }

    private void toggleEquipment() {
        showEquipment = !showEquipment;
        if (showEquipment) outgoingGear = null;
        else {
            crowdEquipment.suspend();
            if (focusedGear != null) {
                if (focusedGear.items == null) focusedGear.items = crowdEquipment.known(focusedGear.source);
                if (focusedGear.items != null && !focusedGear.items.isEmpty()) focusedGear.progress = 1;
            }
        }
        if (config != null) config.setPlayerGatheringEquipment(showEquipment);
        updateEquipment();
        invalidatePaint();
    }

    private void updateEquipment() {
        equipment.setSelected(showEquipment);
        equipment.setHint(showEquipment ? "Hide Player Equipment" : "Show Player Equipment");
    }

    @Override
    public boolean updatesWhenHidden() {
        return false;
    }

    @Override
    protected boolean livePaint() {
        return !closed;
    }

    @Override
    protected void preparePaint(IDrawContext draw, int mouseX, int mouseY, float delta) {
        super.preparePaint(draw, mouseX, mouseY, delta);
        if (closed || layout == null || sceneWidth() <= 0 || sceneHeight() <= 0) return;
        stage.viewport(sceneWidth(), sceneHeight());
        if (boundsPending) {
            boundsPending = false;
            stage.bounds(layout);
        }
        if (fitPending) {
            fitPending = false;
            startPending = false;
            stage.fit();
        } else if (startPending) {
            startPending = false;
            if (layout.size() > OPENING_ROSTER) stage.start(layout.x(layout.entrance()), layout.z(layout.entrance()));
            else stage.fit();
        }
        int focus = focusedIndex();
        if (focusPending) {
            focusPending = false;
            if (focus >= 0) focus(focus);
        }
        float x = (float) contentPointerX(mouseX) - sceneLeft();
        float y = (float) contentPointerY(mouseY) - sceneTop();
        boolean pointing = isActive() && dragButton == ReMouseButton.UNKNOWN && ScreenManager.getInstance().isRenderingPointerAvailable() && draw.scissorsContains(mouseX, mouseY)
                && isMouseOver(mouseX, mouseY) && inScene(x, y);
        boolean cameraHover = pointing && focus < 0;
        float pointerX = cameraHover ? 2 * x / sceneWidth() - 1 : 0;
        float pointerY = cameraHover ? 2 * y / sceneHeight() - 1 : 0;
        stage.advance(Config.animationsEnabled ? Config.deltaTime : 0, pointerX, pointerY);
        if (focus >= 0 && !stage.focusing() && !focusFramed(focus)) {
            clearFocusedPlayer();
            focus = -1;
        }
        int hovered = pointing ? pick(x, y) : -1;
        if (hovered >= 0) MouseCursor.reportInteractiveHover(this);
        long now = System.nanoTime();
        if (focus >= 0 && stage.focusing()) focusTagUntil = now + FOCUS_LINGER;
        boolean focusTag = focus >= 0 && now - focusTagUntil < 0;
        if (focusTag && !stage.focusing()) FrameSchedule.deadline(System.currentTimeMillis() + Math.max(1, (focusTagUntil - now) / 1_000_000));
        advanceTags(focusTag || hovered < 0 ? focus : hovered);
        updateFigures();
    }

    private void advanceTags(int index) {
        NameTag active = null;
        if (index >= 0) {
            UnifiedPlayer player = layout.player(index);
            UUID id = player.getUuid();
            if (firstTag.matches(id)) active = firstTag;
            else if (secondTag.matches(id)) active = secondTag;
            else {
                active = firstTag.progress <= secondTag.progress ? firstTag : secondTag;
                active.reset();
            }
            active.track(player, index, layout.x(index), layout.z(index));
        }
        float step = Config.animationsEnabled ? Math.clamp(Config.deltaTime, 0f, .1f) * 8 : 1;
        firstTag.advance(firstTag == active, step);
        secondTag.advance(secondTag == active, step);
    }

    private void updateFigures() {
        PlayerGatheringStage.FloorBounds floor = stage.visibleFloor();
        PlayerGatheringStage.FloorPoint center = stage.floor(sceneWidth() / 2f, sceneHeight() / 2f);
        crowdSkins.hydrate(layout, stage, floor, center, sceneWidth(), sceneHeight());
        if (showEquipment) {
            long deferUntil = focusedGear != null && focusedGear.items == null ? focusEquipmentUntil : 0;
            crowdEquipment.hydrate(layout, stage, floor, center, sceneWidth(), sceneHeight(), focusPlayer, deferUntil);
        }

        float step = Config.animationsEnabled ? Math.clamp(Config.deltaTime, 0f, .1f) * 6 : 1;
        if (focusedGear != null) focusedGear.advance(true, step);
        if (outgoingGear != null && !outgoingGear.advance(false, step)) outgoingGear = null;
        layout.equipment(showEquipment, focusedGear == null ? null : focusedGear.outfit(layout, showEquipment),
                outgoingGear == null ? null : outgoingGear.outfit(layout, false));
        figures = layout.crowd(floor.minX(), floor.minZ(), floor.maxX(), floor.maxZ());

        int first = firstTag.visibleIndex(layout), second = secondTag.visibleIndex(layout);
        int focus = focusedIndex();
        int retiring = outgoingGear == null ? -1 : layout.index(outgoingGear.player);
        stage.figureStyles(!showEquipment, style(first, firstTag.strength()), style(second, secondTag.strength()),
                focus == first || focus == second ? null : style(focus, 0),
                retiring == first || retiring == second || retiring == focus ? null : style(retiring, 0));
        String description = focus < 0 ? INPUT_HINT : PROFILE_HINT;
        if (layout.size() > 0 && !crowdSkins.hasLoaded()) description = crowdSkins.loading() ? "Loading Player Skins" : "Player Skins Unavailable";
        if (description != headerDescription) {
            headerDescription = description;
            header.setDescription(description);
        }
    }

    private MinecraftFigures.Style style(int index, float highlight) {
        if (index < 0) return null;
        if (showEquipment) return highlight > 0 ? layout.figureStyle(index, HIGHLIGHT, highlight, 1) : null;
        UUID id = layout.player(index).getUuid();
        EquipmentFade gear = focusedGear != null && focusedGear.player.equals(id) ? focusedGear : outgoingGear;
        float armor = gear != null && gear.player.equals(id) ? gear.strength() : 0;
        return layout.figureStyle(index, HIGHLIGHT, highlight, armor);
    }

    private int focusedIndex() {
        return layout == null || focusPlayer == null ? -1 : layout.index(focusPlayer);
    }

    private boolean focusFramed(int index) {
        float x = layout.x(index), z = layout.z(index);
        MinecraftScene.Point center = stage.project(x, PLAYER_HEIGHT * .5f, z);
        MinecraftScene.Point head = stage.project(x, PLAYER_HEIGHT, z);
        return center.visible() && head.visible() && inScene(center.x(), center.y()) && inScene(head.x(), head.y());
    }

    private void setFocusedPlayer(int index) {
        UnifiedPlayer player = layout.player(index);
        clearFocusedPlayer();
        focusPlayer = player.getUuid();
        focusTagUntil = System.nanoTime() + FOCUS_LINGER;
        focusEquipmentUntil = System.currentTimeMillis() + 2_000;
        EquipmentFade gear = outgoingGear != null && outgoingGear.matches(player) ? outgoingGear : new EquipmentFade(player);
        if (gear == outgoingGear) outgoingGear = null;
        if (gear.items == null) gear.items = crowdEquipment.known(player);
        focusedGear = gear;
        profilePrewarm = controller.prewarmPlayerProfile(player, items -> {
            if (gear != focusedGear || Objects.equals(gear.items, items)) return;
            gear.items = items;
            invalidatePaint();
        });
        focus(index);
    }

    private void clearFocusedPlayer() {
        stage.releaseFocus();
        focusPlayer = null;
        focusTagUntil = 0;
        focusEquipmentUntil = 0;
        focusPending = false;
        if (profilePrewarm != null) {
            profilePrewarm.close();
            profilePrewarm = null;
        }
        if (!showEquipment && focusedGear != null && focusedGear.progress > 0) outgoingGear = focusedGear;
        focusedGear = null;
    }

    private static String formatCount(int count) {
        String digits = Integer.toString(count);
        if (digits.length() <= 3) return digits;
        StringBuilder formatted = new StringBuilder(digits.length() + (digits.length() - 1) / 3);
        for (int index = 0; index < digits.length(); index++) {
            if (index > 0 && (digits.length() - index) % 3 == 0) formatted.append(',');
            formatted.append(digits.charAt(index));
        }
        return formatted.toString();
    }

    @Override
    public List<AnimatedWidget> getChildWidgets() {
        return children;
    }

    @Override
    public Widget getFocusedDescendant() {
        return header.isFocused() ? header.getFocusedDescendant() : this;
    }

    @Override
    public void clearFocus() {
        header.clearFocus();
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        return event.finish(!closed && (dispatchKeyPressed(header, event) || super.keyPressed(event)));
    }

    @Override
    protected void prepareChildren(IDrawContext draw, int mouseX, int mouseY, float delta) {
        if (closed) return;
        header.setPosition(getX() + 1, getY() + 1);
        if (header.getWidth() != sceneWidth() || header.getHeight() != BAR_HEIGHT) header.setSize(Math.max(1, sceneWidth()), BAR_HEIGHT);
        header.advanceOwner(paintOwner(), this, draw, mouseX, mouseY, delta);
        prepareTag(firstTag, draw, mouseX, mouseY, delta);
        prepareTag(secondTag, draw, mouseX, mouseY, delta);
    }

    private void prepareTag(NameTag tag, IDrawContext draw, int mouseX, int mouseY, float delta) {
        if (tag.player == null) return;
        MinecraftScene.Point head = stage.project(tag.x, PLAYER_HEIGHT + .14f, tag.z);
        if (!head.visible() || sceneHeight() < TAG_HEIGHT + 4 || sceneWidth() < 18) {
            tag.widget.setVisible(false);
            return;
        }
        int width = Math.min(sceneWidth() - 4, tag.width());
        float x = Math.clamp(sceneLeft() + head.x() - width * .5f, sceneLeft() + 2, sceneLeft() + sceneWidth() - width - 2);
        float y = Math.clamp(sceneTop() + head.y() - TAG_HEIGHT - 4, sceneTop() + 2, sceneTop() + sceneHeight() - TAG_HEIGHT - 2);
        int left = Math.round(x), top = Math.round(y);
        tag.widget.setPosition(left, top);
        tag.widget.setRenderPositionAdjustment(x - left, y - top);
        if (tag.widget.getWidth() != width || tag.widget.getHeight() != TAG_HEIGHT) tag.widget.setSize(width, TAG_HEIGHT);
        tag.widget.setOpacity(tag.strength());
        tag.widget.setVisible(true);
        tag.widget.advanceOwner(paintOwner(), this, draw, mouseX, mouseY, delta);
    }

    @Override
    protected void drawContent(IDrawContext draw, int mouseX, int mouseY) {
        if (closed || getWidth() < 3 || getHeight() < 3) return;
        draw.pushScissorState();
        try {
            draw.enableLocalScissor(getX() + 1, getY() + 1, getX() + getWidth() - 1, getY() + getHeight() - 1);
            if (layout != null && sceneWidth() > 0 && sceneHeight() > 0) {
                drawScene(draw);
                firstTag.widget.submitPrepared(draw, mouseX, mouseY, 0f);
                secondTag.widget.submitPrepared(draw, mouseX, mouseY, 0f);
            }
            header.submitPrepared(draw, mouseX, mouseY, 0f);
        } finally {
            draw.popScissorState();
        }
    }

    private void drawScene(IDrawContext draw) {
        stage.render(draw, sceneLeft(), sceneTop(), sceneWidth(), sceneHeight(), figures, System.nanoTime());
    }

    private int sceneLeft() { return getX() + 1; }
    private int sceneTop() { return getY() + BAR_HEIGHT + 1; }
    private int sceneWidth() { return getWidth() - 2; }
    private int sceneHeight() { return getHeight() - BAR_HEIGHT - 2; }

    private boolean inScene(float x, float y) {
        return x >= 0 && x < sceneWidth() && y >= 0 && y < sceneHeight();
    }

    private int pick(float panelX, float panelY) {
        return layout.pick(stage.ray(panelX, panelY));
    }

    @Override
    public boolean capturesMiddleDrag(ReMouseEvent event) {
        float x = (float) contentPointerX(event.x()) - sceneLeft();
        float y = (float) contentPointerY(event.y()) - sceneTop();
        return event.button() == ReMouseButton.MIDDLE && !closed && layout != null && isVisible() && isActive()
                && isMouseOver(event.x(), event.y()) && inScene(x, y);
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (closed || dragButton != ReMouseButton.UNKNOWN || !isVisible() || !isActive() || !isMouseOver(event.x(), event.y())) return false;
        ReMouseButton button = event.button();
        if (button != ReMouseButton.LEFT && button != ReMouseButton.MIDDLE && button != ReMouseButton.RIGHT) return false;
        double x = contentPointerX(event.x());
        double y = contentPointerY(event.y());
        if (button == ReMouseButton.LEFT) {
            ReMouseEvent local = event.retarget(this, x, y);
            if (dispatchMouseClicked(header, local)) return event.finish(true);
        }
        if (layout == null || !inScene((float) x - sceneLeft(), (float) y - sceneTop())) return false;
        dragButton = button;
        dragged = button != ReMouseButton.LEFT;
        dragX = x;
        dragY = y;
        invalidatePaint();
        return event.finish(true);
    }

    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        if (dragButton == ReMouseButton.UNKNOWN || event.button() != dragButton) return false;
        double x = contentPointerX(event.x());
        double y = contentPointerY(event.y());
        if (dragged || Math.hypot(x - dragX, y - dragY) >= 3) {
            dragged = true;
            float dx = (float) (x - dragX), dy = (float) (y - dragY);
            if (dragButton == ReMouseButton.RIGHT) {
                int focus = focusedIndex();
                PlayerGatheringStage.FloorPoint pivot = focus < 0 ? null : new PlayerGatheringStage.FloorPoint(layout.x(focus), layout.z(focus));
                stage.orbit(dx, dy, pivot);
            } else stage.pan(dx, dy);
            dragX = x;
            dragY = y;
            invalidatePaint();
        }
        return event.finish(true);
    }

    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        if (dragButton == ReMouseButton.UNKNOWN || event.button() != dragButton) {
            return event.button() == ReMouseButton.LEFT && event.finish(dispatchMouseReleased(header, event.retarget(this,
                    contentPointerX(event.x()), contentPointerY(event.y()))));
        }
        if (dragButton == ReMouseButton.RIGHT) stage.endOrbit();
        dragButton = ReMouseButton.UNKNOWN;
        float x = (float) contentPointerX(event.x()) - sceneLeft();
        float y = (float) contentPointerY(event.y()) - sceneTop();
        boolean select = !dragged && layout != null && isActive() && isMouseOver(event.x(), event.y()) && inScene(x, y);
        dragged = false;
        if (select) {
            int index = pick(x, y);
            if (index < 0) clearFocusedPlayer();
            else if (index != focusedIndex()) setFocusedPlayer(index);
            else {
                if (profilePrewarm != null) profilePrewarm.opening();
                onOpen.accept(layout.player(index));
            }
        }
        invalidatePaint();
        return event.finish(true);
    }

    private void focus(int index) {
        stage.focus(layout, index, PlayerCrowdLayout.bodyTurn(layout.player(index).getUuid()));
    }

    @Override
    public boolean mouseScrolled(ReScrollEvent event) {
        if (closed || layout == null || !isVisible() || !isActive() || !isMouseOver(event.x(), event.y())) return false;
        if (dispatchMouseScrolled(header, event.retarget(this, contentPointerX(event.x()), contentPointerY(event.y())))) return event.finish(true);
        float x = (float) contentPointerX(event.x()) - sceneLeft();
        float y = (float) contentPointerY(event.y()) - sceneTop();
        if (!inScene(x, y)) return false;
        if (event.isDirect() && !event.isPinch()) {
            if (event.horizontalAmount() == 0 && event.verticalAmount() == 0) return false;
            stage.pan((float) event.horizontalAmount(), (float) event.verticalAmount());
        } else {
            float steps = event.isPinch() ? (float) (Math.log(event.scaleFactor()) / ZOOM_RATE) : (float) event.verticalAmount();
            if (!Float.isFinite(steps) || steps == 0) return false;
            if (steps < 0) clearFocusedPlayer();
            stage.zoom(steps, x, y);
        }
        if (dragButton != ReMouseButton.UNKNOWN) dragged = true;
        invalidatePaint();
        return event.finish(true);
    }

    @Override
    public void renderHintOverlay(IDrawContext draw) {
        if (!closed) header.renderHintOverlay(draw);
    }

    @Override
    public void onViewportExit() {
        crowdSkins.suspend();
        crowdEquipment.suspend();
        stage.endOrbit();
        clearFocusedPlayer();
        dragButton = ReMouseButton.UNKNOWN;
        dragged = false;
        firstTag.reset();
        secondTag.reset();
        outgoingGear = null;
        if (layout != null) layout.equipment(false, null, null);
        figures = List.of();
        stage.clear();
    }

    @Override
    public void cleanup() {
        closed = true;
        if (pendingLayout != null) pendingLayout.cancel();
        pendingLayout = null;
        players = List.of();
        onViewportExit();
        layout = null;
        crowdSkins.close();
        crowdEquipment.close();
    }

    private static final class NameTag {
        private final MountableButtonWidget widget = new MountableButtonWidget.Builder("")
                .entranceAnimation(false).headerPadding(4).build();
        private UnifiedPlayer player;
        private int index;
        private float x;
        private float z;
        private float progress;
        private String name;
        private String status;
        private long metrics = -1;
        private int width;

        private NameTag() {
            widget.autoSetHovered = false;
            widget.setEnableHoverColors(false);
            widget.setClickableSurface(false);
            widget.setCursorHoverReactive(false);
            widget.selectable = false;
            widget.setVisible(false);
        }

        private boolean matches(UUID id) {
            return player != null && player.getUuid().equals(id);
        }

        private void retarget(PlayerCrowdLayout layout) {
            if (player == null) return;
            int current = layout.index(player.getUuid());
            if (current < 0) reset();
            else track(layout.player(current), current, layout.x(current), layout.z(current));
        }

        private void track(UnifiedPlayer player, int index, float x, float z) {
            this.index = index;
            this.x = x;
            this.z = z;
            if (this.player == player) return;
            this.player = player;
            name = player.getName();
            if (name == null || name.isBlank()) name = "Unknown Player";
            status = switch (player.presence()) {
                case ONLINE -> "Online";
                case OFFLINE -> "Offline";
                case UNKNOWN -> "Presence Unknown";
            };
            if (player.isOp()) status += " · Operator";
            boolean banned = player.getBan().getValue() != null;
            if (banned) status += " · Banned";
            widget.setName(name);
            widget.setDescription(status);
            widget.setAccent(ThemeManager.getAccent(banned ? "danger" : player.isOnline() ? "nice" : "neutral"));
            metrics = -1;
        }

        private void advance(boolean hovered, float step) {
            if (player == null) return;
            progress = Math.clamp(progress + (hovered ? step : -step), 0f, 1f);
            if (!hovered && progress == 0) reset();
            else if (progress < 1) FrameSchedule.animate();
        }

        private float strength() { return progress * progress * (3 - 2 * progress); }

        private int visibleIndex(PlayerCrowdLayout layout) {
            return player != null && progress > 0 && index >= 0 && index < layout.size()
                    && matches(layout.player(index).getUuid()) ? index : -1;
        }

        private int width() {
            long current = TextRenderer.metricsRevision();
            if (metrics != current) {
                width = Math.max(TextRenderer.cachedWidth(name), TextRenderer.cachedWidth(status)) + 13;
                metrics = current;
            }
            return width;
        }

        private void reset() {
            player = null;
            progress = 0;
            widget.setVisible(false);
        }
    }

    private static final class EquipmentFade {
        private final UUID player;
        private UnifiedPlayer source;
        private Map<String, MinecraftRenderItem> items;
        private PlayerCrowdLayout.Outfit outfit;
        private float progress;

        private EquipmentFade(UnifiedPlayer player) {
            this.player = player.getUuid();
            source = player;
        }

        private boolean matches(UnifiedPlayer target) {
            return player.equals(target.getUuid()) && source.presence() == target.presence() && Objects.equals(source.getName(), target.getName());
        }

        private void retarget(UnifiedPlayer target) {
            if (matches(target)) return;
            source = target;
            items = null;
            outfit = null;
            progress = 0;
        }

        private boolean advance(boolean shown, float step) {
            boolean visible = shown && items != null && !items.isEmpty();
            progress = Math.clamp(progress + (visible ? step : -step), 0f, 1f);
            if (progress > 0 && progress < 1) FrameSchedule.animate();
            return progress > 0;
        }

        private float strength() {
            return progress * progress * (3 - 2 * progress);
        }

        private PlayerCrowdLayout.Outfit outfit(PlayerCrowdLayout layout, boolean showAll) {
            if (items == null || !showAll && (progress == 0 || items.isEmpty())) return null;
            int index = layout.index(player);
            if (index < 0) return null;
            if (outfit == null || outfit.index() != index || outfit.items() != items) outfit = new PlayerCrowdLayout.Outfit(index, items);
            return outfit;
        }
    }
}
