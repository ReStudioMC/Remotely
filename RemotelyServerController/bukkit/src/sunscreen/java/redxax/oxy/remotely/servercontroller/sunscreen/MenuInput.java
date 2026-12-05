package redxax.oxy.remotely.servercontroller.sunscreen;

import me.combimagnetron.passport.event.Result;
import me.combimagnetron.passport.util.data.Identifier;
import me.combimagnetron.passport.util.math.Vec2f;
import me.combimagnetron.passport.util.math.Vec2i;
import me.combimagnetron.shaded.packetevents.api.util.Vector3i;
import me.combimagnetron.sunscreen.SunscreenLibrary;
import me.combimagnetron.sunscreen.neo.ActiveMenu;
import me.combimagnetron.sunscreen.neo.event.UserKeyStateChangeEvent;
import me.combimagnetron.sunscreen.neo.event.UserScrollStateChangeEvent;
import me.combimagnetron.sunscreen.neo.event.UserTextStateChangeEvent;
import me.combimagnetron.sunscreen.neo.input.InputHandler;
import me.combimagnetron.sunscreen.neo.input.context.KeyInputContext;
import me.combimagnetron.sunscreen.neo.input.context.TextInputContext;
import me.combimagnetron.sunscreen.neo.input.keybind.Keybind.NamedKey;
import me.combimagnetron.sunscreen.neo.input.keybind.Keybind.NamedModifier;
import redxax.oxy.remotely.sunscreen.api.Presentation;

import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

final class MenuInput {
    static final int WIDTH = 800;
    static final int HEIGHT = 450;
    private static final Identifier ID = Identifier.of("remotely", "presentation");
    private static final int LIMIT = 256;
    private static final long WHEEL_BURST = 150_000_000L;
    private final ActiveMenu menu;
    private final Vec2f reference;
    private final Presentation app;
    private final ArrayDeque<Runnable> events = new ArrayDeque<>();
    private final EnumMap<NamedKey, Integer> held = new EnumMap<>(NamedKey.class);
    private Runnable lastMove;
    private Runnable lastText;
    private int viewWidth;
    private int viewHeight;
    private float lastYaw;
    private float lastPitch;
    private int pointerX = WIDTH / 2;
    private int pointerY = HEIGHT / 2;
    private int x = pointerX;
    private int y = pointerY;
    private int modifiers;
    private boolean left;
    private boolean swing;
    private int swingX;
    private int swingY;
    private final ArrayDeque<PrimaryEdge> primaryEdges = new ArrayDeque<>();
    private final ArrayDeque<Wheel> wheelSteps = new ArrayDeque<>();
    private boolean used;
    private boolean picked;
    private boolean jump;
    private volatile Editor editor;
    private final AtomicReference<Editor> editorRequest = new AtomicReference<>();
    private boolean overflow;
    private int buttonSerial;
    private int wheelEvents;
    private int wheelSlot;
    private int observedWheelSlot;
    private int wheelDirection;
    private int clientTick;
    private int wheelTick;
    private long lastWheelMove;
    private long lastClientTick;
    private long burstGap;
    private long lastBurst;
    private long pacingUntil;
    private int burstTicks;
    private int previousBurstPace;
    private int presentationTicks = 2;

    private static final class Editor {
        private final String seed;
        private int committed;
        private String doubled;

        private Editor(String seed) { this.seed = seed; }

        private synchronized String stream(TextInputContext context) {
            String value = context.stream().value();
            String prefix = context.additional().value();
            if (context.active()) {
                boolean rolled = prefix.length() > committed;
                committed = prefix.length();
                doubled = rolled && !value.equals(prefix) ? value : null;
            }
            return value.equals(doubled) ? prefix : value;
        }
    }

    private record Wheel(int slot, int steps) {}
    private record PrimaryEdge(boolean pressed, Vector3i aborted, int x, int y) {}

    MenuInput(ActiveMenu menu, Presentation app, int initialSlot) {
        wheelSlot = initialSlot;
        observedWheelSlot = initialSlot;
        this.menu = menu;
        this.app = app;
        Vec2f origin = SunscreenLibrary.library().intermediate().outline().origin(menu.user());
        reference = Vec2f.of(origin.x(), Math.clamp(origin.y(), -45f, 45f));
        rotate(origin.x(), origin.y());
        InputHandler handler = menu.inputHandler();
        handler.capture(ID, event -> {
            if (event instanceof UserScrollStateChangeEvent wheel && wheel.context().active()) {
                wheel(wheel.context().lastSlot());
            } else if (event instanceof UserKeyStateChangeEvent keys) enqueue(() -> keys(keys.context()));
            else if (event instanceof UserTextStateChangeEvent text) {
                Editor current = editor;
                if (current != null) {
                    String value = current.stream(text.context());
                    if (text.context().active()) preview(current, value);
                    else enqueue(() -> finish(current, value));
                }
            }
            return Result.CANCEL;
        });
    }

    int buttonSerial() { return buttonSerial; }

    int wheelEvents() { return wheelEvents; }

    int wheelSlot() { return wheelSlot; }

    void openEditor() {
        Editor requested = editorRequest.getAndSet(null);
        if (requested != null && editor == requested) ClientMenuApi.editText(menu.inputHandler(), requested.seed);
    }

    void closeEditor() {
        editor = null;
        editorRequest.set(null);
    }

    synchronized void rotate(float yaw, float pitch) {
        if (!Float.isFinite(yaw) || !Float.isFinite(pitch)) return;
        var info = menu.user().screenInfo();
        Vec2i viewport = info.viewport().currentView();
        if (yaw == lastYaw && pitch == lastPitch && viewWidth == viewport.x() && viewHeight == viewport.y()) return;
        lastYaw = yaw;
        lastPitch = pitch;
        Vec2i point = menu.root().renderBackend().cursorType().position(yaw, pitch, info, reference);
        viewWidth = viewport.x();
        viewHeight = viewport.y();
        double scale = Math.min((double) viewport.x() / WIDTH, (double) viewport.y() / HEIGHT);
        if (scale <= 0) return;
        int nextX = Math.clamp((int) Math.floor((point.x() - (viewport.x() - WIDTH * scale) / 2) / scale), 0, WIDTH - 1);
        int nextY = Math.clamp((int) Math.floor((point.y() - (viewport.y() - HEIGHT * scale) / 2) / scale), 0, HEIGHT - 1);
        if (nextX != pointerX || nextY != pointerY) {
            pointerX = nextX;
            pointerY = nextY;
            if (lastMove != null && events.peekLast() == lastMove) events.removeLast();
            lastMove = () -> {
                x = nextX;
                y = nextY;
                if (!typing()) app.move(x, y);
            };
            enqueue(lastMove);
        }
    }

    boolean typing() { return editor != null; }

    private synchronized void enqueue(Runnable action) {
        if (events.size() == LIMIT) overflow = true;
        else events.addLast(action);
    }

    private synchronized void preview(Editor expected, String value) {
        if (lastText != null && events.peekLast() == lastText) events.removeLast();
        lastText = () -> {
            if (editor == expected) app.updateText(value);
        };
        enqueue(lastText);
    }

    void drain() {
        List<Runnable> batch;
        synchronized (this) {
            if (overflow) throw new IllegalStateException("Remotely input queue full");
            batch = List.copyOf(events);
            events.clear();
        }
        for (Runnable action : batch) {
            if (!app.active()) break;
            action.run();
        }
        if (!typing() && app.beginRequestedText()) requestEditor();
    }

    private void keys(KeyInputContext keys) {
        int previous = modifiers;
        modifiers = (keys.modifiersPressed().contains(NamedModifier.CTRL) ? 2 : 0) | (keys.modifiersPressed().contains(NamedModifier.SHIFT) ? 1 : 0);
        int changed = previous ^ modifiers;
        if ((changed & 1) != 0) app.key(340, modifiers, (modifiers & 1) != 0);
        if ((changed & 2) != 0) app.key(341, modifiers, (modifiers & 2) != 0);
        for (NamedKey key : NamedKey.values()) {
            boolean down = keys.keysPressed().contains(key);
            if (down && !typing() && !held.containsKey(key)) {
                int code = code(key);
                if (code > 0) {
                    held.put(key, code);
                    app.key(code, modifiers, true);
                }
            } else if (!down) {
                Integer released = held.remove(key);
                if (released != null) app.key(released, modifiers, false);
            }
        }
        boolean jumping = keys.modifiersPressed().contains(NamedModifier.SPACE);
        if (!typing() && jumping && !jump) tap(257);
        jump = jumping;
    }

    private int code(NamedKey key) {
        return switch (key) {
            case W -> (modifiers & 2) == 0 ? 265 : 'W';
            case A -> (modifiers & 2) == 0 ? 263 : 'A';
            case S -> (modifiers & 2) == 0 ? 264 : 'S';
            case D -> (modifiers & 2) == 0 ? 262 : 'D';
            case C, V, X, Y, Z -> key.name().charAt(0);
            default -> 0;
        };
    }

    synchronized void swing() {
        if (swing) return;
        swing = true;
        swingX = pointerX;
        swingY = pointerY;
    }

    synchronized void primary(boolean pressed, Vector3i block) {
        if (left == pressed) return;
        left = pressed;
        PrimaryEdge previous = primaryEdges.peekLast();
        if (pressed && previous != null && previous.aborted() != null && !previous.aborted().equals(block)) {
            primaryEdges.removeLast();
            return;
        }
        if (primaryEdges.size() == LIMIT) overflow = true;
        else primaryEdges.addLast(new PrimaryEdge(pressed, pressed ? null : block, pointerX, pointerY));
    }

    synchronized void use() { used = true; }
    synchronized void pick() { picked = true; }

    private synchronized void wheel(int slot) {
        int steps = Math.floorMod(slot - observedWheelSlot + 4, 9) - 4;
        if (steps == 0) return;
        long now = System.nanoTime();
        boolean burst = clientTick - wheelTick <= 3 && now - lastWheelMove <= WHEEL_BURST;
        if (burst && Math.abs(steps) >= 2 && steps * wheelDirection < 0) steps += 9 * wheelDirection;
        observedWheelSlot = slot;
        wheelDirection = Integer.signum(steps);
        wheelTick = clientTick;
        lastWheelMove = now;
        if (wheelSteps.size() == LIMIT) overflow = true;
        else wheelSteps.addLast(new Wheel(slot, steps));
    }

    synchronized void tickEnd() {
        clientTick++;
        sampleClientTick(System.nanoTime());
        Vec2i viewport = menu.user().screenInfo().viewport().currentView();
        if (viewWidth != viewport.x() || viewHeight != viewport.y()) rotate(lastYaw, lastPitch);
        int clickX = pointerX;
        int clickY = pointerY;
        while (!wheelSteps.isEmpty()) {
            Wheel wheel = wheelSteps.removeFirst();
            double amount = -Integer.signum(wheel.steps());
            for (int step = 0; step < Math.abs(wheel.steps()); step++) {
                enqueue(() -> {
                    wheelEvents++;
                    wheelSlot = wheel.slot();
                    if (!typing()) app.scroll(clickX, clickY, amount);
                });
            }
        }
        PrimaryEdge lastPrimary = primaryEdges.peekLast();
        boolean tapped = lastPrimary == null && swing && !left;
        if (tapped) tapButton(swingX, swingY, 0);
        while (!primaryEdges.isEmpty()) {
            PrimaryEdge edge = primaryEdges.removeFirst();
            enqueue(() -> {
                buttonSerial++;
                if (!typing()) app.button(edge.pressed() ? edge.x() : clickX, edge.pressed() ? edge.y() : clickY, 0, edge.pressed());
            });
        }
        if (lastPrimary != null && lastPrimary.pressed() && (lastPrimary.x() != clickX || lastPrimary.y() != clickY)
                || tapped && (swingX != clickX || swingY != clickY)) {
            enqueue(() -> {
                if (!typing()) app.move(clickX, clickY);
            });
        }
        if (used) tapButton(clickX, clickY, 1);
        if (picked) tapButton(clickX, clickY, 2);
        swing = false;
        used = false;
        picked = false;
    }

    private void sampleClientTick(long now) {
        long gap = lastClientTick == 0 ? 0 : now - lastClientTick;
        lastClientTick = now;
        if (gap >= 90_000_000L) {
            burstGap = gap;
            burstTicks = 0;
        } else if (gap > 15_000_000L) {
            burstGap = 0;
        } else if (burstGap != 0 && ++burstTicks == 2) {
            int pace = (int) Math.min(8, (burstGap + 49_999_999L) / 50_000_000L + 1);
            burstGap = 0;
            if (lastBurst != 0 && now - lastBurst < 1_000_000_000L) {
                presentationTicks = Math.min(previousBurstPace, pace);
                pacingUntil = now + 2_000_000_000L;
            }
            lastBurst = now;
            previousBurstPace = pace;
        }
    }

    synchronized int presentationTicks() {
        return pacingUntil != 0 && System.nanoTime() < pacingUntil ? presentationTicks : 2;
    }

    private void tapButton(int clickX, int clickY, int button) {
        enqueue(() -> {
            if (button == 0) buttonSerial += 2;
            if (typing()) return;
            app.button(clickX, clickY, button, true);
            app.button(clickX, clickY, button, false);
        });
    }

    void erase() {
        enqueue(() -> {
            if (typing()) return;
            if ((modifiers & 1) != 0) tap(256);
            else tap((modifiers & 2) == 0 ? 259 : 261);
        });
    }

    void edit() {
        enqueue(() -> {
            if (typing()) return;
            if ((modifiers & 1) != 0) tap(258);
            else if (app.beginText()) requestEditor();
            else tap(258);
        });
    }

    private void requestEditor() {
        Editor next = new Editor(app.textSeed());
        editor = next;
        editorRequest.set(next);
    }

    private void finish(Editor expected, String value) {
        if (editor != expected) return;
        editor = null;
        app.text(value);
        app.move(x, y);
    }

    private void tap(int key) {
        app.key(key, modifiers, true);
        app.key(key, modifiers, false);
    }
}
