package redxax.oxy.remotely.ui.widgets.management;

import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.config.Config;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.ui.core.ScreenManager.TouchAction;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.util.IconCatalog.Icon;
import restudio.rescreen.util.Identifier;
import restudio.resync.protocol.PlayerControl;

import java.util.Objects;

final class PlayerTouchControls {
    private static final int GAP = 5;
    private static final int EDGE = 10;
    private static final int TOOL_SIZE = 26;
    private static final int ACTION_SIZE = 22;
    static final int TOOL_WIDTH = TOOL_SIZE + 2 * GAP;
    static final int TOOL_HEIGHT = TOOL_SIZE + 2 * GAP;
    private static final double DIAGONAL = Math.sin(Math.PI / 8);
    private final PlayerImpersonation control;
    private final PlayerHudWidget hud;
    private final AnimatedButton pad = new AnimatedButton.Builder().active(false).clickableSurface(false)
            .roundedCorners(false).animateElevation(false).entranceAnimation(false).build();
    private final AnimatedButton stick = new AnimatedButton.Builder().roundedCorners(false)
            .animateElevation(false).entranceAnimation(false).build();
    private final IconButton close = icon(Icon.CLOSE, "Close Inventory");
    private final IconButton inventory = icon(Icon.ARMOR, "Inventory");
    private final Action attack = new Action(PlayerControl.ATTACK, item("Attack", "iron_sword"));
    private final Action use = new Action(PlayerControl.USE, item("Use Item", "shield"));
    private final Action jump = new Action(PlayerControl.JUMP, icon(Icon.UP, "Jump"));
    private final Action sneak = new Action(PlayerControl.SNEAK, icon(Icon.DOWN, "Sneak"));
    private final Action[] actions = {attack, jump, use, sneak};
    private MinecraftGameAssets assets;
    private long revision;
    private int left, top, width, height, radius;
    private int walking = -1, looking = -1, movement;
    private double centerX, centerY, lastX, lastY, stickX, stickY, drift;
    private long released;
    private boolean menu, aimingFromButton;

    private static final class Action {
        final int mask;
        final IconButton button;
        int pointer = -1;
        int x, y, size;

        boolean contains(double px, double py) {
            return px >= x && py >= y && px < x + size && py < y + size;
        }

        Action(int mask, IconButton button) {
            this.mask = mask;
            this.button = button;
        }
    }

    PlayerTouchControls(PlayerImpersonation control, PlayerHudWidget hud) {
        this.control = control;
        this.hud = hud;
        pad.setOpacity(.52f);
    }

    private static IconButton icon(Icon icon, String hint) {
        IconButton button = new IconButton.Builder().identifier(Identifier.icon(icon)).iconSize(icon == Icon.ARMOR || icon == Icon.CLOSE ? 22 : 16).roundedCorners(false).hint(hint)
                .animateElevation(false).entranceAnimation(false).build();
        button.setCompact(true);
        button.setSize(ACTION_SIZE, ACTION_SIZE);
        return button;
    }

    private static IconButton item(String hint, String id) {
        IconButton button = new IconButton.Builder().itemIcon(MinecraftRenderItem.of("minecraft:" + id, 1))
                .roundedCorners(false).hint(hint).animateElevation(false).entranceAnimation(false).build();
        button.setCompact(true);
        button.setSize(ACTION_SIZE, ACTION_SIZE);
        return button;
    }

    private void refreshIcons() {
        MinecraftGameAssets next = hud.gameAssets();
        if (next == null || assets == next && revision == next.revision()) return;
        assets = next;
        revision = next.revision();
        slot(attack.button, "sword", "iron_sword");
        slot(use.button, "shield", "shield");
    }

    private void slot(IconButton button, String slot, String fallback) {
        Identifier icon = assets.getImageId(assets.asset("minecraft", "textures/gui/sprites/container/slot/" + slot + ".png"));
        if (Objects.equals(button.getIconId(), icon)) return;
        button.setIcon(icon);
        button.setItemIcon(icon == null ? MinecraftRenderItem.of("minecraft:" + fallback, 1) : null);
    }

    void reset() {
        walking = looking = -1;
        aimingFromButton = false;
        for (Action action : actions) action.pointer = -1;
        movement = 0;
        stickX = stickY = 0;
        released = 0;
    }

    int buttons() {
        int buttons = movement;
        for (Action action : actions) if (action.pointer >= 0) buttons |= action.mask;
        return buttons;
    }

    boolean closeAt(double x, double y) { return menu && close.isMouseOver(x, y); }

    void input(TouchAction action, int pointer, double x, double y) {
        if (action == TouchAction.CANCEL) {
            if (pointer < 0) reset();
            else release(pointer);
        } else if (action == TouchAction.DOWN) {
            if (menu || x < left || y < top || x >= left + width || y >= top + height) return;
            if (inventory.isMouseOver(x, y)) control.openInventory();
            else {
                for (Action key : actions) {
                    if (!key.contains(x, y)) continue;
                    if (key.pointer < 0) {
                        key.pointer = pointer;
                        if ((key == attack || key == use) && looking < 0) startLook(pointer, x, y, true);
                    }
                    return;
                }
                int slot = hud.slotAt(x, y);
                if (slot == 9) control.swapHands();
                else if (slot >= 0) control.select(slot);
                else if (x < left + width * .5) {
                    if (walking >= 0) return;
                    walking = pointer;
                    released = 0;
                    centerX = x;
                    centerY = y;
                    moveStick(x, y);
                } else if (looking < 0 || aimingFromButton) startLook(pointer, x, y, false);
            }
        } else {
            if (pointer == looking && (!aimingFromButton || Math.hypot(x - lastX, y - lastY) >= 3)) {
                aimingFromButton = false;
                double sensitivity = 135.0 / Math.min(width, height);
                control.turn((x - lastX) * sensitivity, (y - lastY) * sensitivity);
                lastX = x;
                lastY = y;
            }
            if (action == TouchAction.UP) {
                release(pointer);
            } else if (pointer == walking) moveStick(x, y);
        }
    }

    private void startLook(int pointer, double x, double y, boolean button) {
        looking = pointer;
        lastX = x;
        lastY = y;
        aimingFromButton = button;
    }

    private void release(int pointer) {
        if (pointer == walking) {
            walking = -1;
            movement = 0;
            released = System.nanoTime();
        }
        if (pointer == looking) looking = -1;
        for (Action action : actions) if (action.pointer == pointer) action.pointer = -1;
    }

    private void moveStick(double x, double y) {
        double dx = x - centerX;
        double dy = y - centerY;
        double distance = Math.hypot(dx, dy);
        double scale = radius / Math.max(distance, radius);
        stickX = dx * scale;
        stickY = dy * scale;
        movement = 0;
        if (distance < radius * .2) return;
        double threshold = distance * DIAGONAL;
        if (Math.abs(dx) > threshold) movement |= dx < 0 ? PlayerControl.LEFT : PlayerControl.RIGHT;
        if (Math.abs(dy) > threshold) movement |= dy < 0 ? PlayerControl.FORWARD : PlayerControl.BACK;
        if ((movement & PlayerControl.FORWARD) != 0 && dy < -radius * .92) movement |= PlayerControl.SPRINT;
    }

    private double spring() {
        if (released == 0) {
            drift = walking < 0 ? 1 : 0;
            return 1;
        }
        double t = (System.nanoTime() - released) / 210_000_000.0;
        if (t >= 1 || !Config.animationsEnabled) {
            released = 0;
            stickX = stickY = 0;
            drift = 1;
            return 0;
        }
        drift = t * t * (3 - 2 * t);
        return (1 - t) * (1 - t) * (1 - 2.4 * t);
    }

    void draw(IDrawContext context, int x, int y, int width, int height, int hudY, boolean menu, float delta) {
        this.menu = menu;
        left = x;
        top = y;
        this.width = width;
        this.height = height;
        IconButton tool = menu ? close : inventory;
        tool.setSize(TOOL_SIZE, TOOL_SIZE);
        tool.setPosition(x + GAP, y + GAP);
        draw(context, tool, false, delta);
        if (menu) return;
        refreshIcons();
        int inset = Math.max(EDGE, Math.min(width / 11, height / 5));
        int size = Math.clamp(Math.min(width, height) / 7, 24, 42);
        size = Math.min(size, Math.max(16, (width / 2 - inset - 2 * GAP) / 2));
        int room = hudY - y - TOOL_HEIGHT - 2 * GAP;
        size = Math.min(size, Math.max(16, room / 2));
        int diameter = size * 2 + GAP;
        int actionX = x + width - inset - diameter;
        int limit = actionX >= x + (width + hud.getWidth() * hud.expandedScale()) / 2 + GAP ? y + height : hudY;
        int actionY = Math.max(y + TOOL_HEIGHT, Math.min(limit - diameter - GAP, y + height * 2 / 3 - diameter / 2));
        int thumb = size - 2;
        radius = (diameter - thumb) / 2;
        double homeX = x + inset + diameter * .5, homeY = actionY + diameter * .5;
        double spring = spring();
        double padX = centerX + (homeX - centerX) * drift, padY = centerY + (homeY - centerY) * drift;
        pad.setSize(diameter, diameter);
        pad.setPosition((int) Math.round(padX - diameter * .5), (int) Math.round(padY - diameter * .5));
        pad.render(context, -1, -1, delta);
        stick.setSize(thumb, thumb);
        stick.setPosition((int) Math.round(padX + stickX * spring - thumb * .5), (int) Math.round(padY + stickY * spring - thumb * .5));
        draw(context, stick, walking >= 0, delta);
        for (int i = 0; i < actions.length; i++) {
            Action action = actions[i];
            action.size = size;
            action.x = actionX + (i % 2) * (size + GAP);
            action.y = actionY + (i / 2) * (size + GAP);
            action.button.setPosition(action.x, action.y);
            var matrices = context.getMatrices();
            matrices.push();
            try {
                matrices.translate(action.x, action.y, 0);
                float scale = size / (float) ACTION_SIZE;
                matrices.scale(scale, scale, 1);
                matrices.translate(-action.x, -action.y, 0);
                draw(context, action.button, action.pointer >= 0, delta);
            } finally {
                matrices.pop();
            }
        }
    }

    private static void draw(IDrawContext context, AnimatedWidget button, boolean held, float delta) {
        button.setSelected(held);
        button.setOpacity(held ? 1f : .8f);
        button.setInteractionTransform(held ? .9f : 1f, 0, 0, false);
        button.render(context, -1, -1, delta);
    }
}
