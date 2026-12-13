package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.management.PlayerContainerSnapshot;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation.Pose;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class PlayerControlPreview {
    private static final long TIMEOUT = 2_000_000_000L;
    private final Runnable changed;
    private PlayerData source, visible;
    private long revision, expected, itemsUntil, selectionUntil, useUntil;
    private int selection, selected, mutation, pendingSlots;
    private boolean acknowledged, returning;
    private List<PlayerItem> items, offhand;
    private Use use;

    private record Use(long start, boolean off, String action, int charge, int duration) {}

    PlayerControlPreview(Runnable changed) {
        this.changed = changed;
    }

    PlayerData data() { return visible; }

    PlayerContainerSnapshot inventory() {
        List<PlayerItem> slots = new ArrayList<>();
        if (visible != null) {
            for (PlayerItem item : visible.inventory()) {
                int slot = item.slot();
                if (slot >= 0 && slot < 36) slots.add(move(item, item.count(), slot < 9 ? slot + 36 : slot));
            }
            for (PlayerItem item : visible.armor()) {
                int slot = item.slot();
                if (slot >= 100 && slot <= 103) slots.add(move(item, item.count(), 108 - slot));
            }
            for (PlayerItem item : visible.offhand()) slots.add(move(item, item.count(), 45));
        }
        return new PlayerContainerSnapshot("minecraft:player", "player", "Inventory", "", 9, 46, slots, Map.of(), 0, 0, null, "");
    }

    int slot() {
        return selection != 0 ? selected : source == null ? 0 : Math.max(0, source.selectedSlot());
    }

    void update(PlayerData data, long revision) {
        if (data == null || revision < this.revision) clear();
        if (data != null && selection != 0 && data.selectedSlot() != selected) returning = false;
        if (mutation != 0 && revision < expected && source.inventory() != data.inventory()) {
            List<PlayerItem> rebased = new ArrayList<>(data.inventory());
            rebased.removeIf(this::pending);
            for (PlayerItem item : items) if (pending(item)) rebased.add(item);
            items = List.copyOf(rebased);
        }
        source = data;
        this.revision = revision;
        reconcile();
    }

    private boolean pending(PlayerItem item) {
        return item.slot() >= 0 && item.slot() < 9 && (pendingSlots & (1 << item.slot())) != 0;
    }

    void start(int slot) {
        returning = false;
        selected = slot;
        selection = -1;
        selectionUntil = System.nanoTime() + TIMEOUT;
        acknowledged = true;
        refresh();
    }

    void predict(int serial, int hotbar, String command, long now) {
        if (hotbar >= 0) {
            returning = source != null && hotbar == source.selectedSlot() && selection != 0;
            selected = hotbar;
            selection = serial;
            acknowledged = false;
            selectionUntil = now + TIMEOUT;
        } else {
            if (visible == null) return;
            boolean swap = "swapHands".equals(command);
            if (!swap && !"drop".equals(command) && !"dropStack".equals(command)) return;
            PlayerItem main = visible.mainHand();
            PlayerItem other = visible.offhand().isEmpty() ? null : visible.offhand().getFirst();
            if (main == null && (!swap || other == null)) return;
            List<PlayerItem> next = new ArrayList<>(visible.inventory());
            int slot = slot();
            pendingSlots |= 1 << slot;
            next.removeIf(item -> item.slot() == slot);
            if (swap) {
                if (other != null) next.add(move(other, other.count(), slot));
                offhand = main == null ? List.of() : List.of(move(main, main.count(), -106));
            } else if ("drop".equals(command) && main.count() > 1) next.add(move(main, main.count() - 1, slot));
            items = List.copyOf(next);
            mutation = serial;
            expected = Long.MAX_VALUE;
            itemsUntil = now + TIMEOUT;
        }
        stopUse(now);
        refresh();
    }

    private static PlayerItem move(PlayerItem item, int count, int slot) {
        return new PlayerItem(item.id(), count, slot, item.tag(), item.maxStackSize(), item.visual());
    }

    void acknowledge(int serial, int actual, long inventoryRevision) {
        if (serial != selection && serial != mutation) return;
        if (serial == selection) {
            acknowledged = true;
            if (actual >= 0 && actual <= 8 && selected != actual) {
                returning = false;
                selected = actual;
            }
        }
        if (serial == mutation) expected = inventoryRevision < 0 ? revision + 1 : inventoryRevision;
        refresh();
    }

    void use(boolean down, long now) {
        if (down && visible != null) {
            PlayerItem main = visible.mainHand();
            use = use(main, false, now);
            if (use == null && !visible.offhand().isEmpty()) use = use(visible.offhand().getFirst(), true, now);
            if (use == null) return;
            useUntil = now + 450_000_000L;
        } else stopUse(now);
        changed.run();
    }

    private void stopUse(long now) {
        use = null;
        useUntil = now + 300_000_000L;
    }

    private Use use(PlayerItem item, boolean off, long now) {
        if (item == null || !(item.visual().get("useAction") instanceof String action)) return null;
        int duration = item.visual().get("useTicks") instanceof Number ticks ? ticks.intValue() : 72000;
        int charge = switch (action) {
            case "BOW" -> 20;
            case "CROSSBOW_CHARGE" -> 25;
            case "THROW_TRIDENT" -> 10;
            default -> duration;
        };
        return new Use(now, off, action, charge, duration);
    }

    MinecraftPlayerAnimation animation(MinecraftPlayerAnimation animation) {
        if (animation == null || useUntil == 0) return animation;
        Pose p = animation.pose();
        if (p == null || p.sleeping() || p.dead() || p.spectator()) return animation;
        if (use == null && !p.usingItem()) return animation;
        if (use != null && p.usingItem() && use.off == p.useOffHand() && use.action.equals(p.useAction()) && p.receivedNanos() >= use.start) {
            useUntil = 0;
            use = null;
            return animation;
        }
        long time = use == null ? p.receivedNanos() : Math.max(p.receivedNanos(), use.start);
        Pose predicted = new Pose(time, p.walkPosition(), p.walkSpeed(), p.speedValue(), p.crouching(), p.swimming(), p.fallFlying(),
                use != null, use != null && use.off, use == null ? "ITEM" : use.action, use == null ? 0 : (int) ((time - use.start) / 50_000_000L),
                use == null ? 1 : use.charge, use == null ? 0 : use.duration, p.riding(), p.sleeping(), p.bedYaw(), p.bedYawPresent(), p.condition(), p.rowing());
        return new MinecraftPlayerAnimation(animation.startedNanos(), animation.durationTicks(), animation.offHand(), animation.leftHanded(),
                predicted, animation.look(), animation.view());
    }

    void expire(long now) {
        if (selectionUntil != 0 && now >= selectionUntil || itemsUntil != 0 && now >= itemsUntil || useUntil != 0 && now >= useUntil) {
            if (now >= selectionUntil) selection = 0;
            if (now >= itemsUntil) mutation = 0;
            if (now >= useUntil) {
                useUntil = 0;
                use = null;
            }
            refresh();
        }
    }

    void stop() {
        clear();
        changed.run();
    }

    private void clear() {
        selection = mutation = 0;
        useUntil = 0;
        use = null;
        reconcile();
    }

    private void refresh() {
        reconcile();
        changed.run();
    }

    private void reconcile() {
        if (selection != 0 && acknowledged && !returning && source != null && selected == source.selectedSlot()) selection = 0;
        if (selection == 0) selectionUntil = 0;
        if (mutation == 0 || revision >= expected) {
            mutation = pendingSlots = 0;
            itemsUntil = 0;
            items = offhand = null;
        }
        PlayerData d = source;
        if (d == null || mutation == 0 && (selection == 0 || selected == d.selectedSlot())) {
            visible = d;
            return;
        }
        visible = new PlayerData(d.health(), d.food(), d.saturation(), d.experienceLevel(), d.experienceProgress(), d.totalExperience(),
                d.location(), d.gameMode(), d.flying(), d.fallFlying(), items == null ? d.inventory() : items, d.armor(),
                offhand == null ? d.offhand() : offhand, d.enderChest(), d.effects(), d.attributes(), d.statistics(), d.flattenedStatistics(),
                d.lastModified(), d.onlineOnly(), slot(), d.absorption());
    }
}
