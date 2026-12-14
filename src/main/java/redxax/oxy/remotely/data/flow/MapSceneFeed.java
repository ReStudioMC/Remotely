package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Actor;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Layers;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class MapSceneFeed {
    public static final int LIMIT = 4;
    private static final int WINDOW = 32;
    private final ReSyncFlowClient client;
    private final Map<UUID, Track> tracks = new HashMap<>();

    MapSceneFeed(ReSyncFlowClient client) { this.client = client; }

    private final List<Movement> movement = new ArrayList<>();
    private volatile int movementTicks = 1;

    int movementTicks() { return movementTicks; }

    public synchronized Movement movement(int ticks) {
        Movement watch = new Movement(ticks);
        movement.add(watch);
        try {
            updateMovement();
            watch.lease = client.watchMovement();
            return watch;
        } catch (RuntimeException | Error failure) {
            movement.remove(watch);
            updateMovement();
            throw failure;
        }
    }

    private void updateMovement() {
        int interval = movement.isEmpty() ? 1 : 1200;
        for (Movement watch : movement) interval = Math.min(interval, watch.interval);
        if (interval == movementTicks) return;
        movementTicks = interval;
        if (!movement.isEmpty()) client.updateMovement();
    }

    public final class Movement implements AutoCloseable {
        private AutoCloseable lease;
        private int interval;

        private Movement(int ticks) { interval = Math.clamp(ticks, 1, 1200); }

        public void ticks(int ticks) {
            synchronized (MapSceneFeed.this) {
                if (lease == null) return;
                interval = Math.clamp(ticks, 1, 1200);
                updateMovement();
            }
        }

        @Override public void close() {
            synchronized (MapSceneFeed.this) {
                if (lease == null) return;
                try { lease.close(); } catch (Exception ignored) {}
                lease = null;
                movement.remove(this);
                updateMovement();
            }
        }
    }

    public Lease acquire(UUID player, Layers layers) {
        Track track = tracks.get(player);
        if (track == null) {
            if (tracks.size() >= LIMIT) return null;
            track = new Track(player);
            tracks.put(player, track);
        }
        Lease lease = new Lease(track, layers);
        track.leases.add(lease);
        track.configure();
        return lease;
    }

    public final class Lease implements AutoCloseable {
        private final Track track;
        private Layers layers;
        private long cursor;
        private boolean closed;

        private Lease(Track track, Layers layers) {
            this.track = track;
            this.layers = layers;
            synchronized (track) { cursor = track.serial; }
        }

        public void layers(Layers layers) {
            if (closed) return;
            if (!this.layers.equals(layers)) {
                this.layers = layers;
                track.configure();
            } else track.sync();
        }

        public PlayerVisualEvent poll() {
            synchronized (track) {
                if (closed || cursor == track.serial) return null;
                cursor = Math.max(cursor, track.serial - WINDOW);
                return track.window[(int) (cursor++ % WINDOW)];
            }
        }

        public float skyTime(String world, long now) {
            synchronized (track) {
                if (closed || !world.equals(track.world)) return Float.NaN;
                float elapsed = track.skySample == 0 ? 0 : Math.clamp((now - track.skySample) / 50_000_000f, 0, 204);
                return track.skyTime + elapsed / 24000f;
            }
        }

        public List<Actor> actors(String world) {
            synchronized (track) {
                return !closed && world.equals(track.world) ? track.actors : List.of();
            }
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            track.leases.remove(this);
            if (track.leases.isEmpty()) {
                tracks.remove(track.player);
                track.stop();
                try { track.watch.close(); } catch (Exception ignored) {}
                FrameSchedule.request();
            } else track.configure();
        }
    }

    private final class Track {
        private final UUID player;
        private final AutoCloseable watch;
        private final List<Lease> leases = new ArrayList<>();
        private final PlayerVisualEvent[] window = new PlayerVisualEvent[WINDOW];
        private long serial;
        private String world;
        private float skyTime;
        private long skySample;
        private List<Actor> actors = List.of();
        private int generation = -1;
        private volatile String view;
        private Layers layers;
        private volatile long retry;

        Track(UUID player) {
            this.player = player;
            watch = client.watchPlayerVisuals(player, this::accept);
        }

        void configure() {
            boolean entities = false, particles = false, sounds = false;
            int ticks = 1200;
            for (Lease lease : leases) {
                entities |= lease.layers.entities();
                if (lease.layers.entities()) ticks = Math.min(ticks, lease.layers.entityTicks());
                particles |= lease.layers.particles();
                sounds |= lease.layers.sounds();
            }
            Layers next = new Layers(true, entities, particles, sounds, ticks);
            if (!next.equals(layers)) {
                boolean keepActors = layers != null && entities == layers.entities();
                layers = next;
                if (!keepActors) stop();
                else if (view != null && generation == client.sceneGeneration() && !subscribe()) stop();
            }
            sync();
        }

        void sync() {
            int connection = client.sceneGeneration();
            if (connection != generation) {
                stop();
                generation = connection;
            }
            if (connection < 0 || retry != 0 && System.nanoTime() < retry) return;
            stop();
            view = ReSyncFlowClient.nextSceneId();
            retry = System.nanoTime() + 5_000_000_000L;
            if (!subscribe()) view = null;
        }

        boolean subscribe() {
            return client.previewScene(player, view, 0, 0, PlayerSceneView.DISTANCE, 1, PlayerSceneView.EYE_FOV, true, layers);
        }

        void accept(PlayerVisualEvent event) {
            PlayerSceneUpdate update = event.scene();
            if (update == null || !update.viewId().equals(view) || !client.isPlayerStreamCurrent(event.connectionGeneration())) return;
            synchronized (this) {
                if (!update.viewId().equals(view)) return;
                retry = Long.MAX_VALUE;
                if (update.actors() != null) actors = update.actors();
                if (!update.world().equals(world) || skyTime != update.skyTime() || update.advancing() != (skySample != 0)) {
                    skyTime = update.skyTime();
                    skySample = update.advancing() ? event.receivedNanos() : 0;
                }
                world = update.world();
                window[(int) (serial++ % WINDOW)] = event;
            }
            FrameSchedule.request();
        }

        void stop() {
            String id = view;
            if (id == null && retry == 0) return;
            synchronized (this) {
                view = null;
                actors = List.of();
                world = null;
                retry = 0;
                for (Lease lease : leases) lease.cursor = serial;
                for (int i = 0; i < WINDOW; i++) window[i] = null;
            }
            if (id != null) client.previewScene(player, id, 0, 0, 0, 1, PlayerSceneView.EYE_FOV, false);
        }
    }
}
