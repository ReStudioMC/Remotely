package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapPlayer;
import restudio.rescreen.render.FrameSchedule;

import java.util.function.Supplier;

public final class MapPlayerModel extends WorldMapPlayer {
    private final UnifiedPlayer player;
    private final Supplier<PlayerManagerController> owner;
    private PlayerManagerController controller;
    private PlayerManagerController.ProfilePrewarm equipment;
    private ReSyncFlowClient client;
    private AutoCloseable watch;
    private volatile long binding;
    private volatile int generation = -1;
    private boolean dirty;
    private long sequence = -1;
    private long epoch = -1;
    private long retryAt;
    private PlayerVisualEvent pose, swing;

    public MapPlayerModel(MinecraftPlayerLocation location, Supplier<PlayerManagerController> owner) {
        super(location);
        this.owner = owner;
        player = new UnifiedPlayer(location.uuid(), location.name());
        player.updateOnline(location.online(), "map", 1);
    }

    @Override protected void update() {
        if (equipment == null) {
            controller = owner.get();
            if (controller == null) return;
            equipment = controller.watchEquipment(player, this::equipment);
        } else equipment.sync();
        if (!player.isOnline()) return;
        syncClient();
        synchronized (this) {
            if (!dirty) return;
            dirty = false;
            if (generation >= 0 && !client.isPlayerStreamCurrent(generation)) return;
            animation(new MinecraftPlayerAnimation(swing == null ? 0 : swing.receivedNanos(), swing == null ? 6 : swing.durationTicks(),
                    swing != null && swing.offHand(), pose != null ? pose.leftHanded() : swing != null && swing.leftHanded(),
                    pose == null ? null : pose.pose(), pose == null ? null : pose.look()));
        }
    }

    private void syncClient() {
        long now = System.currentTimeMillis();
        if (now < retryAt) return;
        retryAt = now + 500;
        ReSyncFlowClient next = controller.playerVisualClient();
        if (next == client && (generation < 0 || next.isPlayerStreamCurrent(generation))) return;
        release();
        if (next == null) return;
        client = next;
        long ticket = binding;
        try {
            watch = next.watchPlayerVisuals(player.getUuid(), event -> accept(next, ticket, event));
        } catch (RuntimeException failure) {
            release();
            retryAt = now + 2000;
        }
    }

    private synchronized void accept(ReSyncFlowClient source, long ticket, PlayerVisualEvent event) {
        if (binding != ticket || event.pose() == null && !event.swing() || !player.getUuid().equals(event.playerId())) return;
        int connection = event.connectionGeneration();
        if (connection >= 0 && !source.isPlayerStreamCurrent(connection)) return;
        if (connection != generation) {
            generation = connection;
            sequence = epoch = -1;
            pose = swing = null;
        }
        if (event.sequence() <= sequence || event.motionEpoch() >= 0 && event.motionEpoch() < epoch) return;
        sequence = event.sequence();
        if (event.motionEpoch() > epoch) {
            epoch = event.motionEpoch();
            pose = swing = null;
        }
        if (event.pose() != null) pose = event;
        if (event.swing()) swing = event;
        dirty = true;
        FrameSchedule.request();
    }

    private void release() {
        synchronized (this) {
            binding++;
            dirty = false;
            pose = swing = null;
            generation = -1;
            sequence = epoch = -1;
        }
        if (watch != null) try { watch.close(); } catch (Exception ignored) {}
        watch = null;
        client = null;
        animation(null);
    }

    @Override public void close() {
        release();
        if (equipment != null) equipment.close();
        super.close();
    }
}
