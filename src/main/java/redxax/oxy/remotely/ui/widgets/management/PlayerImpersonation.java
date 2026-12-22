package redxax.oxy.remotely.ui.widgets.management;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rescreen.debug.DiagnosticRecorder;
import restudio.rescreen.platform.CursorHandler;
import restudio.rescreen.platform.input.ReInputEvent;
import restudio.rescreen.platform.input.ReInputState;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.ScreenManager.TouchAction;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.resync.protocol.PlayerControl;

import java.util.EnumSet;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

final class PlayerImpersonation implements ScreenManager.TouchCapture {
    private final UUID player;
    private final PlayerPreviewScene scene;
    private final PlayerContainerPreview container;
    private final Consumer<String> message;
    private final Runnable swing;
    final PlayerControlChat chat = new PlayerControlChat(text -> send("chat", -1, 0, -1, false, text));
    private final PlayerControlPreview preview;
    private boolean chatEnabled, predictInventory, opening, closing;
    private long menuUntil, nextSelection;
    private int queuedSlot = -1;
    private InventoryWidget inventory;
    private ReSyncFlowClient client;
    private int generation;
    private String lease;
    private long ticket, nextInput, nextAck, lastJump;
    private int buttons, mouseButtons, sequence;
    private final PlayerHudWidget hud;
    private PlayerTouchControls touch;
    private IconButton controlButton, soundButton, pressedTool;
    private int toolPointer = -1;

    void toolbar(IconButton control, IconButton sound) {
        controlButton = control;
        soundButton = sound;
    }

    private IconButton toolAt(double x, double y) {
        if (controlButton.isVisible() && controlButton.isActive() && controlButton.isMouseOver(x, y)) return controlButton;
        if (soundButton.isVisible() && soundButton.isActive() && soundButton.isMouseOver(x, y)) return soundButton;
        return null;
    }
    private final EnumSet<ReKey> movementKeys = EnumSet.noneOf(ReKey.class);
    private float yaw, pitch;
    private double mouseX, mouseY;
    private CursorHandler captured;
    private boolean menu, aiming;
    private long menuId;
    private double scroll;

    PlayerImpersonation(UUID player, PlayerPreviewScene scene, PlayerContainerPreview container, PlayerControlPreview preview, PlayerHudWidget hud, Consumer<String> message, Runnable swing) {
        this.player = player;
        this.scene = scene;
        this.container = container;
        this.preview = preview;
        this.hud = hud;
        this.message = message;
        this.swing = swing;
    }

    boolean engaged() { return client != null; }
    boolean active() { return lease != null; }
    boolean available(ReSyncFlowClient source) {
        return unavailableReason(source).isEmpty();
    }

    String accessReason(ReSyncFlowClient source) {
        if (source == null) return "Connect To ReSync To Control This Player";
        var access = source.getPlayerControlOperationAvailability("impersonate");
        if (access == ReSyncFlowClient.PlayerControlAvailability.WAITING) return "Checking Player Control Access";
        if (access != ReSyncFlowClient.PlayerControlAvailability.AVAILABLE
                || FlowJson.integer(source.getPlayerControlCapabilities(), "playerImpersonationVersion", 0) != PlayerControl.VERSION) {
            return "Player Control Is Unavailable For This Server Or Session";
        }
        return "";
    }

    String unavailableReason(ReSyncFlowClient source) {
        String denied = accessReason(source);
        if (!denied.isEmpty()) return denied;
        if (!scene.firstPerson()) return "Switch To First Person To Control This Player";
        if (!scene.viewingEyes() || scene.viewId() == null) return "Waiting For First-Person View";
        return "";
    }

    void start(Screen owner, ReSyncFlowClient source, int connection, int selected) {
        if (engaged() || !available(source)) return;
        if (!source.isPlayerStreamCurrent(connection)) {
            message.accept("Waiting For The Live Player Feed");
            return;
        }
        if (!ScreenManager.getInstance().captureInput(owner, this)) {
            message.accept("Focus The Player Preview To Start Control");
            return;
        }
        if (ScreenManager.getInstance().inputState().touchControls() && touch == null) touch = new PlayerTouchControls(this, hud);
        long request = ++ticket;
        client = source;
        generation = connection;
        String view = scene.viewId();
        source.requestPlayerControl(PlayerControl.START, player, Map.of("viewId", view, "motion", request)).whenComplete((reply, failure) ->
                ScreenManager.getInstance().execute(() -> {
                    String token = failure == null && reply != null && FlowJson.bool(reply, "success", false) ? FlowJson.string(reply, "lease", "") : "";
                    if (ticket != request || !view.equals(scene.viewId()) || !source.isPlayerStreamCurrent(connection) || !scene.viewingEyes()) {
                        if (!token.isEmpty()) release(source, connection, token);
                        if (ticket == request) stop();
                        return;
                    }
                    if (token.isEmpty()) {
                        failed(reply, "Control Unavailable");
                        return;
                    }
                    lease = token;
                    chatEnabled = FlowJson.bool(reply, "chat", false);
                    predictInventory = FlowJson.bool(reply, "predictInventory", false);
                    preview.start(Math.clamp(FlowJson.integer(reply, "selectedSlot", selected), 0, 8));
                    yaw = (float) FlowJson.decimal(reply, "yaw", 0);
                    pitch = (float) FlowJson.decimal(reply, "pitch", 0);
                    scene.startControl(request, yaw, pitch);
                    FrameSchedule.request();
                }));
    }

    private void failed(JsonObject reply, String fallback) {
        String reason = reply == null ? "" : FlowJson.string(reply, "reason", "");
        if (active() && "ContainerChanged".equals(reason)) {
            opening = closing = false;
            message.accept("Container Changed");
            return;
        }
        if (active() && ("InvalidMessage".equals(reason) || "ChatRateLimit".equals(reason))) {
            message.accept("InvalidMessage".equals(reason) ? "Invalid Chat Message" : "Chatting Too Quickly");
            return;
        }
        stop();
        message.accept(switch (reason) {
            case "PlayerAlreadyControlled" -> "Someone Else Is Controlling This Player";
            case "AlreadyControlling" -> "Release Your Other Player First";
            case "PlayerOffline" -> "Player Unavailable";
            case "FirstPersonRequired" -> "Switch To First Person";
            case "Unauthorized" -> "Control Not Allowed";
            case "ControlUnavailable" -> "Control Unavailable";
            default -> fallback;
        });
    }

    private void release(ReSyncFlowClient source, int connection, String token) {
        if (source.isPlayerStreamCurrent(connection)) source.requestPlayerControl(PlayerControl.STOP, player, Map.of("lease", token));
    }

    void stop() {
        if (!engaged()) return;
        ticket++;
        ScreenManager.getInstance().releaseInput(this);
        movementKeys.clear();
        unlock();
        scene.control(false, 0, 0);
        container.control(null);
        if (active()) release(client, generation, lease);
        client = null;
        lease = null;
        chat.clear();
        chatEnabled = false;
        preview.stop();
        buttons = mouseButtons = sequence = 0;
        toolPointer = -1;
        pressedTool = null;
        if (touch != null) touch.reset();
        queuedSlot = -1;
        nextSelection = 0;
        nextInput = nextAck = lastJump = 0;
        scroll = 0;
        menu = aiming = opening = closing = false;
        inventory = null;
        FrameSchedule.request();
    }

    private void unlock() {
        if (captured != null) captured.capturePointer(false);
        captured = null;
    }

    void advance(ReSyncFlowClient source, PlayerContainerSnapshot open, InventoryWidget inventory) {
        if (!engaged()) return;
        ScreenManager manager = ScreenManager.getInstance();
        CursorHandler cursor = manager.cursorHandler();
        if (client != source || !source.isPlayerStreamCurrent(generation) || !cursor.windowActive() || !scene.viewingEyes() || !scene.firstPerson()) {
            stop();
            return;
        }
        FrameSchedule.animate();
        if (!active()) return;
        ReInputState input = manager.inputState();
        long now = System.nanoTime();
        preview.expire(now);
        if (queuedSlot >= 0 && now >= nextSelection) flushSelection();
        if (!active()) return;
        this.inventory = inventory;
        if (now >= menuUntil) opening = closing = false;
        if (open != null) {
            if (opening && !open.type().equals("player") || !opening && menuId != open.id()) closing = false;
            opening = false;
            menuId = open.id();
        } else if (!opening) {
            closing = false;
            menuId = 0;
        }
        boolean changed = menu != overlay(open != null);
        menu = overlay(open != null);
        if (changed) {
            chat.close();
            resetInput();
            container.control(menu ? inventory : null);
        }
        if (menu || chat.active()) unlock();
        else {
            if (touch == null && captured == null && cursor.capturePointer(true)) {
                captured = cursor;
                mouseX = input.mouseX();
                mouseY = input.mouseY();
            }
            aim(input);
            changed |= movement(input, null);
        }
        if (changed || now >= nextAck || aiming && now >= nextInput) send(null, -1, 0, -1);
    }

    void containerClosed() {
        closing = false;
        opening = false;
    }

    boolean overlay(boolean open) {
        return !closing && (open || opening);
    }

    void openInventory() {
        if (closing) return;
        resetInput();
        unlock();
        send("inventory", -1, 0, -1);
        if (!active() || !predictInventory || inventory == null) return;
        menuUntil = System.nanoTime() + 2_000_000_000L;
        opening = menu = true;
        menuId = -sequence;
        container.update(preview.inventory(), false);
        container.control(inventory);
        FrameSchedule.request();
    }

    private void closeInventory() {
        send("close", -1, 0, -1);
        if (!active()) return;
        menuUntil = System.nanoTime() + 2_000_000_000L;
        closing = true;
        menu = false;
        container.control(null);
        FrameSchedule.request();
    }

    private void resetInput() {
        if ((buttons & PlayerControl.USE) != 0) preview.use(false, System.nanoTime());
        buttons = mouseButtons = 0;
        toolPointer = -1;
        pressedTool = null;
        if (touch != null) touch.reset();
        movementKeys.clear();
        lastJump = 0;
        scene.stopBreaking();
        scene.movement(0);
    }

    private void aim(ReInputState input) {
        if (captured == null) return;
        double x = input.mouseX(), y = input.mouseY();
        look(x - mouseX, y - mouseY);
        mouseX = x;
        mouseY = y;
    }

    private boolean movement(ReInputState input, ReKeyEvent edge) {
        if (edge != null) {
            if (edge.action() == ReKeyEvent.Action.PRESSED) movementKeys.add(edge.key());
            else movementKeys.remove(edge.key());
        }
        int next = mouseButtons | (touch == null ? 0 : touch.buttons())
                | (down(input, edge, ReKey.W) ? PlayerControl.FORWARD : 0)
                | (down(input, edge, ReKey.S) ? PlayerControl.BACK : 0)
                | (down(input, edge, ReKey.A) ? PlayerControl.LEFT : 0)
                | (down(input, edge, ReKey.D) ? PlayerControl.RIGHT : 0)
                | (down(input, edge, ReKey.SPACE) ? PlayerControl.JUMP : 0)
                | (down(input, edge, ReKey.LEFT_SHIFT) || down(input, edge, ReKey.RIGHT_SHIFT) ? PlayerControl.SNEAK : 0)
                | (down(input, edge, ReKey.LEFT_CONTROL) || down(input, edge, ReKey.RIGHT_CONTROL) ? PlayerControl.SPRINT : 0);
        if (next == buttons) return false;
        buttons = next;
        scene.movement(next);
        return true;
    }

    private boolean down(ReInputState input, ReKeyEvent edge, ReKey key) {
        return movementKeys.contains(key) && (edge != null && edge.key() == key || input == ReInputState.NONE || input.isKeyDown(key));
    }

    PlayerTouchControls touchControls() { return active() ? touch : null; }

    @Override public boolean acceptsTouches() { return touch != null && !menu && !chat.active(); }

    @Override public void touch(TouchAction action, int pointer, double x, double y) {
        if (!active()) return;
        if (action == TouchAction.DOWN) {
            IconButton tool = toolAt(x, y);
            if (tool != null) {
                if (toolPointer < 0) {
                    pressedTool = tool;
                    toolPointer = pointer;
                }
                return;
            }
        } else if (pointer == toolPointer || pointer < 0) {
            IconButton tool = pressedTool;
            if (action != TouchAction.MOVE) {
                toolPointer = -1;
                pressedTool = null;
            }
            if (pointer >= 0) {
                if (action == TouchAction.UP && tool != null && tool == toolAt(x, y)) tool.onClick(x, y, 0);
                return;
            }
        }
        int previous = touch.buttons();
        touch.input(action, pointer, x, y);
        if (!active() || menu || chat.active()) return;
        if (action == TouchAction.CANCEL) lastJump = 0;
        if (previous != touch.buttons()) updateButtons(null, System.nanoTime());
    }

    void turn(double yawDelta, double pitchDelta) {
        if (yawDelta == 0 && pitchDelta == 0 || !Double.isFinite(yawDelta) || !Double.isFinite(pitchDelta)) return;
        yaw = (float) ((yaw + yawDelta) % 360);
        pitch = (float) Math.clamp(pitch + pitchDelta, -90, 90);
        aiming = true;
        scene.control(true, yaw, pitch);
    }

    private void look(double dx, double dy) {
        turn(dx * .15, dy * .15);
    }

    void drag(ReMouseEvent event) {
        if (active() && !menu && !chat.active() && captured == null && event.button() == ReMouseButton.MIDDLE) look(event.deltaX(), event.deltaY());
    }

    void mouse(ReMouseEvent event, boolean down) {
        if (event.action() == ReMouseEvent.Action.CANCELLED) {
            stop();
            return;
        }
        if (!active() || chat.active()) return;
        if (menu) {
            if (!down) return;
            IconButton tool = touch == null ? null : toolAt(event.x(), event.y());
            if (tool != null) {
                tool.onClick(event.x(), event.y(), 0);
                return;
            }
            if (touch != null && touch.closeAt(event.x(), event.y())) {
                closeInventory();
                return;
            }
            int raw = container.rawSlot(event.x(), event.y());
            if (raw == -1) return;
            if (event.button() == ReMouseButton.LEFT || event.button() == ReMouseButton.RIGHT) {
                String action = event.modifiers().shift() && raw >= 0 ? "shift" : event.button() == ReMouseButton.LEFT && event.clickCount() == 2 && raw >= 0 ? "double" : "pickup";
                send(action, raw, event.button() == ReMouseButton.RIGHT ? 1 : 0, -1);
            }
            return;
        }
        int mask = event.button() == ReMouseButton.LEFT ? PlayerControl.ATTACK : event.button() == ReMouseButton.RIGHT ? PlayerControl.USE : 0;
        if (mask == 0) return;
        mouseButtons = down ? mouseButtons | mask : mouseButtons & ~mask;
        updateButtons(null, event.timestampNanos());
    }

    private void updateButtons(ReKeyEvent edge, long timestamp) {
        ReInputState input = ScreenManager.getInstance().inputState();
        int previous = buttons;
        int actions = mouseButtons | (touch == null ? 0 : touch.buttons());
        if (((previous ^ actions) & (PlayerControl.ATTACK | PlayerControl.USE)) != 0) {
            flushSelection();
            if (!active()) return;
        }
        if (!movement(input, edge)) return;
        int changed = previous ^ buttons;
        int pressed = changed & buttons;
        boolean strike = (pressed & PlayerControl.ATTACK) != 0;
        boolean use = (pressed & PlayerControl.USE) != 0;
        if (!strike && (changed & PlayerControl.ATTACK) != 0) scene.stopBreaking();
        if ((changed & PlayerControl.USE) != 0) preview.use(use, System.nanoTime());
        aim(input);
        boolean fly = false;
        if ((pressed & PlayerControl.JUMP) != 0) {
            fly = lastJump != 0 && timestamp - lastJump <= 350_000_000L;
            lastJump = fly ? 0 : timestamp;
        }
        send(fly ? "fly" : null, -1, 0, -1, strike, null);
        if (active() && use && (buttons & PlayerControl.ATTACK) == 0 && preview.data() != null) {
            var item = preview.data().mainHand();
            if (item != null && item.count() > 0 && scene.place(sequence, item.id())) swing.run();
        }
    }

    void scroll(ReScrollEvent event) {
        if (!active() || menu || chat.active() || event.isPinch()) return;
        scroll += event.verticalAmount();
        int steps = (int) scroll;
        if (steps == 0) return;
        scroll -= steps;
        select(Math.floorMod(preview.slot() - steps, 9));
    }

    void select(int selected) {
        if (selected == preview.slot()) return;
        scene.stopBreaking();
        long now = System.nanoTime();
        queuedSlot = selected;
        preview.predict(sequence + 1, selected, null, now);
        if (now >= nextSelection) flushSelection();
    }

    private void flushSelection() {
        if (queuedSlot < 0) return;
        int selected = queuedSlot;
        queuedSlot = -1;
        nextSelection = System.nanoTime() + 25_000_000L;
        send(null, -1, 0, selected);
    }

    boolean textInput(ReTextInputEvent event) {
        return chat.textInput(event) || engaged();
    }

    @Override public void cancelInput() { stop(); }

    @Override public void handleInput(ReInputEvent event) {
        if (event instanceof ReKeyEvent key) key(key);
        else if (event instanceof ReTextInputEvent text) textInput(text);
        else if (event instanceof ReScrollEvent scroll) scroll(scroll);
        else if (event instanceof ReMouseEvent mouse) {
            if (mouse.action() == ReMouseEvent.Action.DRAGGED) drag(mouse);
            else mouse(mouse, mouse.action() == ReMouseEvent.Action.PRESSED);
        }
    }

    void key(ReKeyEvent event) {
        if (active() && !menu && chatEnabled) {
            boolean typing = chat.active();
            if (chat.key(event)) {
                if (!typing) {
                    resetInput();
                    unlock();
                    send(null, -1, 0, -1);
                }
                return;
            }
        }
        if (event.repeat()) return;
        ReKey key = event.key();
        if (active() && !menu) {
            switch (key) {
                case W, A, S, D, SPACE, LEFT_SHIFT, RIGHT_SHIFT, LEFT_CONTROL, RIGHT_CONTROL -> {
                    updateButtons(event, event.timestampNanos());
                    return;
                }
            }
        }
        if (event.action() != ReKeyEvent.Action.PRESSED) return;
        if (key == ReKey.X && !menu && !chat.active()) {
            scene.xray(!scene.xray());
            return;
        }
        if (key == ReKey.ESCAPE && !menu) {
            stop();
            return;
        }
        if (!active()) return;
        int digit = key.ordinal() - ReKey.DIGIT_1.ordinal();
        boolean hotbar = digit >= 0 && digit < 9;
        if (menu) {
            if (key == ReKey.E || key == ReKey.ESCAPE) closeInventory();
            else {
                ScreenManager manager = ScreenManager.getInstance();
                int raw = container.rawSlot(manager.capturedMouseX(), manager.capturedMouseY());
                if (raw < 0) return;
                if (key == ReKey.Q) send("throw", raw, event.modifiers().control() ? 1 : 0, -1);
                else if (hotbar || key == ReKey.F) send("swap", raw, hotbar ? digit : 40, -1);
            }
        } else if (hotbar) select(digit);
        else if (key == ReKey.E) openInventory();
        else if (key == ReKey.F) swapHands();
        else if (key == ReKey.Q) send(event.modifiers().control() ? "dropStack" : "drop", -1, 0, -1);
    }

    void swapHands() {
        scene.stopBreaking();
        send("swapHands", -1, 0, -1);
    }

    private void send(String command, int rawSlot, int button, int hotbar) {
        send(command, rawSlot, button, hotbar, false, null);
    }

    private void send(String command, int rawSlot, int button, int hotbar, boolean strike, String text) {
        if (hotbar < 0 && queuedSlot >= 0) flushSelection();
        if (!active()) return;
        long now = System.nanoTime();
        boolean ack = strike || hotbar >= 0 || now >= nextAck || command != null;
        boolean click = menu && rawSlot != -1;
        nextInput = now + 20_000_000L;
        aiming = false;
        JsonObject request = new JsonObject();
        request.addProperty("type", "player_control");
        request.addProperty("version", 2);
        request.addProperty("action", PlayerControl.INPUT);
        request.addProperty("playerId", player.toString());
        request.addProperty("lease", lease);
        int serial = ++sequence;
        request.addProperty("sequence", serial);
        if (strike) request.addProperty("aimTick", scene.aimTick());
        request.addProperty("yaw", yaw);
        request.addProperty("pitch", pitch);
        request.addProperty("buttons", buttons);
        if (hotbar >= 0) request.addProperty("hotbar", hotbar);
        if (command != null) request.addProperty("command", command);
        if (text != null) request.addProperty("message", text);
        if (click) container.predict(serial, Math.max(0, menuId), command, rawSlot, button);
        else if (command != null) preview.predict(serial, hotbar, command, now);
        if (menu) request.addProperty("containerId", menuId);
        if (rawSlot != -1) {
            request.addProperty("rawSlot", rawSlot);
            request.addProperty("button", button);
        }
        if (!ack) {
            if (!client.sendPlayerInput(request, generation)) failed(null, "Connection Changed");
            return;
        }
        long owner = ticket;
        nextAck = now + 500_000_000L;
        request.addProperty("requestId", UUID.randomUUID().toString());
        var recording = DiagnosticRecorder.current();
        var response = client.requestPlayerControl(request);
        if (recording != null) response.whenComplete((reply, failure) -> {
            if (failure == null) recording.sample(DiagnosticRecorder.Row.CAMERA, "controlReplyMs", (System.nanoTime() - now) / 1e6);
        });
        if (strike) {
            swing.run();
            scene.attack(serial, preview.data() != null && "creative".equalsIgnoreCase(preview.data().gameMode()));
        }
        response.whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (owner != ticket) return;
            boolean success = failure == null && reply != null && FlowJson.bool(reply, "success", false);
            if (click) container.acknowledge(serial, success, success ? FlowJson.longValue(reply, "containerRevision", -1L) : -1L);
            if (!success) failed(reply, "Control Ended");
            else if (strike) scene.hit(serial, FlowJson.string(reply, "hitEntity", ""), (float) FlowJson.decimal(reply, "breakSpeed", 0));
            else if (!click && (hotbar >= 0 || command != null)) {
                preview.acknowledge(serial, FlowJson.integer(reply, "selectedSlot", -1), FlowJson.longValue(reply, "inventoryRevision", -1L));
            }
        }));
    }
}
