package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import restudio.rescreen.ui.core.ScreenManager;

import java.util.ArrayDeque;
import java.util.UUID;
import java.util.function.Consumer;

final class PlayerPreviewStream implements AutoCloseable {
    private final ReSyncFlowClient source;
    private final PlayerManagerController controller;
    private final PlayerPreviewScene scene;
    private final UUID player;
    private final Runnable reset;
    private final Consumer<PlayerVisualEvent> receiver;
    private final ArrayDeque<PlayerVisualEvent> pending = new ArrayDeque<>();
    private final AutoCloseable watch;
    private boolean scheduled;
    private volatile boolean closed;
    private int generation = -1;
    private long sequence;

    PlayerPreviewStream(ReSyncFlowClient source, PlayerManagerController controller, PlayerPreviewScene scene, UUID player,
                        Runnable reset, Consumer<PlayerVisualEvent> receiver) {
        this.source = source;
        this.controller = controller;
        this.scene = scene;
        this.player = player;
        this.reset = reset;
        this.receiver = receiver;
        watch = source.watchPlayerVisuals(player, this::enqueue);
    }

    private void enqueue(PlayerVisualEvent event) {
        if (event.scene() != null && !event.scene().viewId().equals(scene.viewId())) return;
        if (event.motion() != null && !event.motion().view().equals(scene.viewId())) return;
        synchronized (pending) {
            if (closed) return;
            PlayerVisualEvent tail = pending.peekLast();
            if (tail != null && tail.connectionGeneration() == event.connectionGeneration() && tail.motionEpoch() == event.motionEpoch()
                    && (event.replaceable() && tail.replaceable()
                    || event.motion() != null && tail.motion() != null && event.motion().control() == tail.motion().control()
                    && event.serverTick() >= tail.serverTick())) {
                pending.removeLast();
            }
            if (pending.size() >= 256) {
                source.rejectPlayerStreamDelivery(event.connectionGeneration());
                throw new IllegalStateException("Player Preview Delivery Is Full");
            }
            pending.addLast(event);
            if (scheduled) return;
            scheduled = true;
        }
        schedule();
    }

    private void schedule() {
        try {
            ScreenManager.getInstance().execute(this::drain);
        } catch (RuntimeException | Error failure) {
            PlayerVisualEvent rejected;
            synchronized (pending) {
                rejected = pending.peekFirst();
                pending.clear();
                scheduled = false;
            }
            if (rejected != null) source.rejectPlayerStreamDelivery(rejected.connectionGeneration());
            throw failure;
        }
    }

    private void drain() {
        long started = System.nanoTime();
        for (int count = 0; count < 32; count++) {
            PlayerVisualEvent event;
            synchronized (pending) {
                event = pending.pollFirst();
                if (event == null) {
                    scheduled = false;
                    return;
                }
            }
            if (!closed && controller.playerVisualClient() == source && player.equals(event.playerId())
                    && (event.connectionGeneration() < 0 || source.isPlayerStreamCurrent(event.connectionGeneration()))) {
                try {
                    deliver(event);
                } catch (RuntimeException | Error failure) {
                    source.rejectPlayerStreamDelivery(event.connectionGeneration());
                }
            }
            if (System.nanoTime() - started >= 4_000_000L) break;
        }
        synchronized (pending) {
            if (pending.isEmpty()) {
                scheduled = false;
                return;
            }
        }
        schedule();
    }

    private void deliver(PlayerVisualEvent event) {
        if (event.connectionGeneration() >= 0 && generation != event.connectionGeneration()) {
            boolean firstPerson = scene.firstPerson();
            reset.run();
            if (closed) return;
            if (firstPerson) scene.firstPerson(true, source);
            generation = event.connectionGeneration();
            sequence = 0;
        }
        if (event.scene() == null && event.motion() == null) {
            if (event.sequence() <= sequence) return;
            sequence = event.sequence();
        }
        receiver.accept(event);
    }

    int generation() { return generation; }

    @Override public void close() {
        synchronized (pending) {
            if (closed) return;
            closed = true;
            pending.clear();
        }
        try { watch.close(); } catch (Exception ignored) {}
    }
}
