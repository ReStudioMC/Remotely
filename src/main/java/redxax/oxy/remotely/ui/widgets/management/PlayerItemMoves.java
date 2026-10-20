package redxax.oxy.remotely.ui.widgets.management;

import restudio.rebase.minecraft.player.PlayerItem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class PlayerItemMoves {
    private static final long DURATION = 140_000_000L;
    private static final long LOSS_LIFETIME = 500_000_000L;
    private final boolean rememberLosses;
    private Map<Integer, Stack> slots = Map.of();
    private Map<Integer, PlayerItem> displayed = Map.of();
    private List<Move> moves = List.of();
    private List<Loss> retained = List.of();
    private long started;
    private boolean initialized;

    public record Point(float x, float y) {}
    @FunctionalInterface public interface SlotPoint { Point get(int slot); }
    @FunctionalInterface public interface ItemDraw { void draw(PlayerItem item, float x, float y); }
    private record Kind(String id, Map<String, Object> tag, int maximum) {}
    private record Stack(PlayerItem item, Kind kind) {}
    private record Move(int from, int to, PlayerItem item) {}
    private record Loss(int slot, Stack stack, int count, long expires) {}
    private static final class Portion {
        private final int slot;
        private final Stack stack;
        private final long expires;
        private int count;

        private Portion(int slot, Stack stack, int count, long expires) {
            this.slot = slot;
            this.stack = stack;
            this.count = count;
            this.expires = expires;
        }
    }

    public PlayerItemMoves() { this(true); }

    public PlayerItemMoves(boolean rememberLosses) { this.rememberLosses = rememberLosses; }

    public void admit(Map<Integer, PlayerItem> items, boolean animate) {
        if (!animate) retained = List.of();
        Map<Integer, Stack> next = new LinkedHashMap<>();
        for (Map.Entry<Integer, PlayerItem> entry : items.entrySet()) {
            PlayerItem item = entry.getValue();
            if (item == null || item.count() <= 0 || item.id() == null || item.id().isBlank() || "minecraft:air".equals(item.id())) continue;
            Stack previous = slots.get(entry.getKey());
            next.put(entry.getKey(), previous != null && previous.item().equals(item) ? previous : new Stack(item, kind(item)));
        }
        if (initialized && slots.equals(next)) {
            if (!animate) stop();
            return;
        }
        stop();
        if (animate && initialized) {
            long now = System.nanoTime();
            Map<Kind, List<Portion>> losses = new LinkedHashMap<>();
            List<Portion> gains = new ArrayList<>();
            for (Map.Entry<Integer, Stack> entry : slots.entrySet()) {
                Stack after = next.get(entry.getKey());
                int remaining = same(entry.getValue(), after) ? after.item().count() : 0;
                int lost = entry.getValue().item().count() - remaining;
                if (lost > 0) losses.computeIfAbsent(entry.getValue().kind(), key -> new ArrayList<>()).add(new Portion(entry.getKey(), entry.getValue(), lost, now + LOSS_LIFETIME));
            }
            for (Loss loss : retained) {
                if (loss.expires() > now) losses.computeIfAbsent(loss.stack().kind(), key -> new ArrayList<>()).add(new Portion(loss.slot(), loss.stack(), loss.count(), loss.expires()));
            }
            for (Map.Entry<Integer, Stack> entry : next.entrySet()) {
                Stack before = slots.get(entry.getKey());
                int original = same(entry.getValue(), before) ? before.item().count() : 0;
                int gained = entry.getValue().item().count() - original;
                if (gained > 0) gains.add(new Portion(entry.getKey(), entry.getValue(), gained, 0));
            }
            List<Move> flights = new ArrayList<>();
            Map<Integer, Integer> incoming = new HashMap<>();
            for (Portion gain : gains) {
                for (Portion loss : losses.getOrDefault(gain.stack.kind(), List.of())) {
                    if (loss.count == 0 || gain.count == 0) continue;
                    int count = Math.min(loss.count, gain.count);
                    if (loss.slot != gain.slot) {
                        flights.add(new Move(loss.slot, gain.slot, count(gain.stack.item(), count)));
                        incoming.merge(gain.slot, count, Integer::sum);
                    }
                    loss.count -= count;
                    gain.count -= count;
                }
            }
            List<Loss> remaining = new ArrayList<>();
            if (rememberLosses) {
                for (List<Portion> portions : losses.values()) {
                    for (Portion loss : portions) {
                        if (loss.count > 0 && remaining.size() < 128) remaining.add(new Loss(loss.slot, loss.stack, loss.count, loss.expires));
                    }
                }
            }
            retained = List.copyOf(remaining);
            if (!flights.isEmpty()) {
                Map<Integer, PlayerItem> visible = new HashMap<>();
                for (Map.Entry<Integer, Stack> entry : next.entrySet()) {
                    visible.put(entry.getKey(), count(entry.getValue().item(), entry.getValue().item().count() - incoming.getOrDefault(entry.getKey(), 0)));
                }
                moves = List.copyOf(flights);
                displayed = visible;
                started = System.nanoTime();
            }
        }
        slots = Map.copyOf(next);
        initialized = true;
    }

    public PlayerItem display(int slot, PlayerItem authoritative) {
        if (!moving()) return authoritative;
        return displayed.get(slot);
    }

    public void draw(SlotPoint positions, ItemDraw renderer) {
        if (!moving()) return;
        float progress = Math.min(1f, (System.nanoTime() - started) / (float) DURATION);
        float eased = progress * progress * (3f - 2f * progress);
        for (Move move : moves) {
            Point from = positions.get(move.from());
            Point to = positions.get(move.to());
            if (from != null && to != null) renderer.draw(move.item(), from.x() + (to.x() - from.x()) * eased, from.y() + (to.y() - from.y()) * eased);
        }
    }

    public void clear() {
        stop();
        slots = Map.of();
        retained = List.of();
        initialized = false;
    }

    private boolean moving() {
        if (moves.isEmpty()) return false;
        if (System.nanoTime() - started < DURATION) return true;
        stop();
        return false;
    }

    private void stop() {
        moves = List.of();
        displayed = Map.of();
    }

    private static boolean same(Stack first, Stack second) {
        return first != null && second != null && Objects.equals(first.kind(), second.kind());
    }

    private static Kind kind(PlayerItem item) {
        Map<String, Object> tag = new LinkedHashMap<>(item.tag());
        tag.remove("amount");
        tag.remove("count");
        tag.remove("Count");
        tag.remove("slot");
        tag.remove("Slot");
        return new Kind(item.id(), tag, item.maxStackSize());
    }

    private static PlayerItem count(PlayerItem item, int count) {
        return count <= 0 ? null : count == item.count() ? item : new PlayerItem(item.id(), count, item.slot(), item.tag(), item.maxStackSize(), item.visual());
    }
}
