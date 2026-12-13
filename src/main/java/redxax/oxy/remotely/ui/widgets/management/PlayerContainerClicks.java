package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import restudio.rebase.minecraft.player.PlayerItem;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class PlayerContainerClicks {
    private static final long TIMEOUT = 2_000_000_000L;
    private final InventoryWidget inventory;
    private final int first, end, size;
    private final boolean personal, storage, shulker;
    private final List<Click> pending = new ArrayList<>();
    private Map<Integer, PlayerItem> confirmed, visible;
    private long revision;

    private record Edit(int slot, PlayerItem before, PlayerItem after) {}
    private record Click(int serial, long expires, long base, long revision, List<Edit> edits) {}

    PlayerContainerClicks(InventoryWidget inventory, String menu, PlayerContainerSnapshot snapshot, Map<Integer, PlayerItem> slots) {
        this.inventory = inventory;
        first = menu.equals("crafter_3x3") ? 9 : snapshot.topSize();
        end = first + 36;
        size = snapshot.slotCount();
        personal = menu.equals("player");
        shulker = menu.equals("shulker_box");
        storage = shulker || menu.startsWith("generic_9x") || menu.equals("generic_3x3") || menu.equals("hopper");
        update(snapshot.revision(), slots);
    }

    void update(long revision, Map<Integer, PlayerItem> slots) {
        this.revision = revision;
        confirmed = slots;
        reconcile();
    }

    Map<Integer, PlayerItem> visible() {
        if (!pending.isEmpty() && System.nanoTime() >= pending.getFirst().expires()) {
            pending.clear();
            visible = confirmed;
        }
        return visible;
    }

    boolean acknowledge(int serial, boolean success, long accepted) {
        for (int i = 0; i < pending.size(); i++) {
            Click click = pending.get(i);
            if (click.serial() != serial) continue;
            if (!success) pending.subList(i, pending.size()).clear();
            else pending.set(i, new Click(serial, click.expires(), click.base(), accepted < 0 ? click.base() + 1 : accepted, click.edits()));
            reconcile();
            return true;
        }
        return false;
    }

    private void reconcile() {
        for (int i = pending.size() - 1; i >= 0; i--) {
            if (pending.get(i).revision() > revision) continue;
            pending.subList(0, i + 1).clear();
            break;
        }
        visible = confirmed;
        if (pending.isEmpty()) return;
        Map<Integer, PlayerItem> next = new HashMap<>(confirmed);
        for (Click click : pending) {
            boolean before = true, after = true;
            for (Edit edit : click.edits()) {
                PlayerItem current = next.get(edit.slot());
                before &= same(current, edit.before());
                after &= same(current, edit.after());
                if (!before && !after) return;
            }
            if (before) apply(next, click.edits());
        }
        visible = next;
    }

    private boolean same(PlayerItem a, PlayerItem b) {
        return a == b || a != null && b != null && a.count() == b.count() && inventory.canStack(a, b);
    }

    private static void apply(Map<Integer, PlayerItem> slots, List<Edit> edits) {
        for (Edit edit : edits) {
            if (edit.after() == null) slots.remove(edit.slot());
            else slots.put(edit.slot(), edit.after());
        }
    }

    void predict(int serial, String command, int slot, int button) {
        PlayerItem cursor = visible().get(-1);
        if (pending.size() >= 32 || end > size || slot >= size) return;
        PlayerItem item = visible.get(slot);
        List<Edit> edits = new ArrayList<>(2);
        if (slot == -999 && command.equals("pickup") && cursor != null) {
            set(edits, -1, cursor, button == 0 ? 0 : cursor.count() - 1);
        } else if (ordinary(slot)) {
            switch (command) {
                case "pickup" -> pickup(edits, slot, item, cursor, button == 1);
                case "shift" -> {
                    if (item != null) transfer(edits, slot, item);
                }
                case "swap" -> {
                    int target = button == 40 ? 45 : first + 27 + button;
                    if ((button == 40 && personal || button >= 0 && button < 9) && target < size && target != slot
                            && accepts(slot, visible.get(target))) swap(edits, slot, target);
                }
                case "throw" -> {
                    if (cursor == null && item != null) set(edits, slot, item, button == 0 ? item.count() - 1 : 0);
                }
                case "double" -> {
                    if (cursor != null && item == null && (storage || personal)) gather(edits, cursor, button == 1);
                }
            }
        }
        if (edits.isEmpty()) return;
        pending.add(new Click(serial, System.nanoTime() + TIMEOUT, revision, Long.MAX_VALUE, edits));
        visible = new HashMap<>(visible);
        apply(visible, edits);
    }

    private boolean ordinary(int slot) {
        return slot >= first && slot < end || storage && slot >= 0 && slot < first || personal && slot == 45;
    }

    private boolean accepts(int slot, PlayerItem item) {
        return item == null || !shulker || slot >= first || !item.id().endsWith("shulker_box");
    }

    private void set(List<Edit> edits, int slot, PlayerItem item, int count) {
        PlayerItem next = count <= 0 ? null : new PlayerItem(item.id(), count, slot, item.tag(), item.maxStackSize(), item.visual());
        edits.add(new Edit(slot, visible.get(slot), next));
    }

    private void swap(List<Edit> edits, int slot, int target) {
        PlayerItem a = visible.get(slot), b = visible.get(target);
        if (same(a, b)) return;
        set(edits, slot, b, b == null ? 0 : b.count());
        set(edits, target, a, a == null ? 0 : a.count());
    }

    private void pickup(List<Edit> edits, int slot, PlayerItem item, PlayerItem cursor, boolean right) {
        if (right && (item != null && item.id().endsWith("bundle") || cursor != null && cursor.id().endsWith("bundle"))) return;
        if (cursor == null) {
            if (item == null) return;
            int take = right ? (item.count() + 1) / 2 : item.count();
            set(edits, slot, item, item.count() - take);
            set(edits, -1, item, take);
        } else if (accepts(slot, cursor)) {
            if (item != null && !inventory.canStack(item, cursor)) {
                swap(edits, slot, -1);
                return;
            }
            int count = item == null ? 0 : item.count();
            int place = Math.min(right ? 1 : cursor.count(), cursor.maxStackSize() - count);
            if (place <= 0) return;
            set(edits, slot, cursor, count + place);
            set(edits, -1, cursor, cursor.count() - place);
        }
    }

    private void transfer(List<Edit> edits, int slot, PlayerItem item) {
        int from, to;
        boolean reverse = slot < first;
        if (storage) {
            from = reverse ? first : 0;
            to = reverse ? end : first;
            if (!accepts(from, item)) return;
        } else if (personal) {
            String target = inventory.equipmentSlot(item);
            int equipment = target == null ? -1 : switch (target) {
                case "helmet" -> 5;
                case "chest" -> 6;
                case "legs" -> 7;
                case "boots" -> 8;
                case "offhand" -> 45;
                default -> -1;
            };
            if (equipment >= 0 && equipment < size && visible.get(equipment) == null) {
                if (item.count() == 1) swap(edits, slot, equipment);
                return;
            }
            from = slot < first + 27 ? first + 27 : first;
            to = slot >= first + 27 && slot < end ? first + 27 : end;
        } else return;
        int remaining = item.count();
        for (int pass = 0; pass < 2 && remaining > 0; pass++) {
            for (int index = from; index < to && remaining > 0; index++) {
                int target = reverse ? to - 1 - (index - from) : index;
                PlayerItem existing = visible.get(target);
                if (pass == 0 ? !inventory.canStack(existing, item) : existing != null) continue;
                int count = existing == null ? 0 : existing.count();
                int place = Math.min(remaining, item.maxStackSize() - count);
                if (place <= 0) continue;
                set(edits, target, item, count + place);
                remaining -= place;
            }
        }
        if (remaining < item.count()) set(edits, slot, item, remaining);
    }

    private void gather(List<Edit> edits, PlayerItem cursor, boolean reverse) {
        int count = cursor.count();
        for (int pass = 0; pass < 2 && count < cursor.maxStackSize(); pass++) {
            for (int index = 0; index < size && count < cursor.maxStackSize(); index++) {
                int slot = reverse ? size - 1 - index : index;
                PlayerItem item = visible.get(slot);
                if (!inventory.canStack(cursor, item) || (item.count() == item.maxStackSize()) != (pass == 1)) continue;
                if (!ordinary(slot)) {
                    edits.clear();
                    return;
                }
                int take = Math.min(item.count(), cursor.maxStackSize() - count);
                set(edits, slot, item, item.count() - take);
                count += take;
            }
        }
        if (count > cursor.count()) set(edits, -1, cursor, count);
    }
}
