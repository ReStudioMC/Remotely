package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.MapSceneFeed;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Actor;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Layers;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Node;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapViewport;
import restudio.rebase.ui.worldmap.WorldMapViewport.Frame;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.game.MinecraftRenderScope;
import restudio.rescreen.render.FrameSchedule;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

public final class LiveMapScene implements WorldMapViewport.Overlay {
    private final Supplier<PlayerManagerController> controller;
    private final Supplier<UUID> selected;
    private final SceneMedia media;
    private final Map<UUID, Anchor> anchors = new LinkedHashMap<>();
    private final List<UUID> wanted = new ArrayList<>(MapSceneFeed.LIMIT);
    private final Map<UUID, Actor> visible = new LinkedHashMap<>();
    private final List<PlayerSceneUpdate.Damage> hits = new ArrayList<>();
    private MinecraftScene scene;
    private SceneActors actors;
    private List<Node> nodes = List.of();
    private ReSyncFlowClient client;
    private PlayerManagerController owner;
    private long checkAt;
    private Layers layers;
    private long nextSelection, last, animateUntil;
    private int originX, originZ;
    private Integer slice;
    private boolean objects, dirty;

    public LiveMapScene(Supplier<PlayerManagerController> controller, Supplier<UUID> selected, Supplier<MinecraftRenderScope> scope) {
        this.controller = controller;
        this.selected = selected;
        media = new SceneMedia(() -> {
            var current = scope.get();
            if (current != null && current.active()) return current.assets();
            var app = RemotelyClient.INSTANCE;
            return app == null || app.getHost() == null ? MinecraftGameAssets.EMPTY : app.getHost().getGameAssets();
        });
    }

    @Override public boolean enabled() {
        var current = controller.get();
        long now = System.currentTimeMillis();
        if (owner != current || now >= checkAt) {
            var next = current == null ? null : current.playerVisualClient();
            if (next != client) release();
            owner = current;
            client = next;
            checkAt = now + 500;
        }
        return client != null && client.supportsSceneLayers();
    }

    @Override public List<Node> actors(Frame frame) {
        if (client == null || frame.players().isEmpty()) {
            if (scene != null) release();
            return List.of();
        }
        long now = System.nanoTime();
        if (scene != frame.scene()) {
            release();
            scene = frame.scene();
            actors = new SceneActors(null, scene);
            actors.origin(frame.originX(), 0, frame.originZ());
            dirty = true;
        }
        var flags = frame.features();
        int entityTicks = Math.clamp(flags.entityTicks, 1, 1200);
        if (layers == null || layers.entityTicks() != entityTicks || layers.entities() != flags.entities || layers.particles() != flags.particles || layers.sounds() != flags.sounds) {
            if (layers != null && layers.sounds() && !flags.sounds) media.stop();
            layers = new Layers(true, flags.entities, flags.particles, flags.sounds, entityTicks);
            dirty = true;
        }
        if (originX != frame.originX() || originZ != frame.originZ() || !Objects.equals(slice, frame.slice()) || objects != flags.objects || !flags.entities && !nodes.isEmpty()) {
            originX = frame.originX();
            originZ = frame.originZ();
            objects = flags.objects;
            slice = frame.slice();
            actors.clear();
            actors.origin(originX, 0, originZ);
            scene.particles().clear();
            dirty = true;
        }
        UUID focus = selected.get();
        if (wanted.isEmpty() || now >= nextSelection || !frame.players().keySet().containsAll(wanted) || focus != null && frame.players().containsKey(focus) && !wanted.contains(focus)) {
            select(frame, focus);
            nextSelection = now + 250_000_000L;
        }
        MinecraftPlayerLocation listener = frame.players().get(wanted.getFirst());
        long display = now;
        boolean lighting = flags.realisticLighting;
        long cadence = Math.min(20, entityTicks) * SceneActors.CONTROL_TICK;
        for (UUID id : wanted) {
            Anchor anchor = anchors.get(id);
            if (anchor == null) {
                var lease = client.mapScenes().acquire(id, layers);
                if (lease == null) continue;
                anchors.put(id, anchor = new Anchor(lease));
                dirty = true;
            } else anchor.lease.layers(layers);
            if (lighting) {
                float time = anchor.lease.skyTime(frame.world(), now);
                if (Float.isFinite(time)) {
                    scene.skyTime(time);
                    lighting = false;
                }
            }
            PlayerVisualEvent event;
            while ((event = anchor.lease.poll()) != null) {
                var update = event.scene();
                if (!frame.world().equals(update.world()) || !client.isPlayerStreamCurrent(event.connectionGeneration())) continue;
                long sample = event.receivedNanos() + 80_000_000L;
                if (update.actors() != null) display = Math.max(display, event.receivedNanos() + cadence + 30_000_000L);
                if (flags.entities) hits.addAll(update.damage());
                if (now - sample < 500_000_000L) {
                    media.emit(scene, update, originX, 0, originZ, sample, flags.particles, flags.sounds, listener.x(), listener.y() + 1.6, listener.z(), slice);
                }
            }
            List<Actor> snapshot = anchor.lease.actors(frame.world());
            if (anchor.snapshot != snapshot) {
                anchor.snapshot = snapshot;
                dirty = true;
            }
        }
        if (dirty || !hits.isEmpty()) {
            visible.clear();
            if (flags.entities) for (UUID id : wanted) {
                Anchor anchor = anchors.get(id);
                if (anchor == null) continue;
                for (Actor actor : anchor.snapshot) {
                    if (slice != null && actor.y() > slice + 1 || !objects && actor.type().endsWith("_display")) continue;
                    visible.putIfAbsent(actor.id(), actor);
                }
            }
            actors.cadence(cadence);
            actors.update(List.copyOf(visible.values()), hits, display);
            animateUntil = Math.max(animateUntil, display + (hits.isEmpty() ? 200_000_000L : 1_050_000_000L));
            hits.clear();
            dirty = false;
        }
        if (actors.advance(now, last == 0 ? 0 : Math.clamp((now - last) * 1e-9f, 0, .1f), flags.particles)) nodes = actors.bodies(null);
        last = now;
        if (now < animateUntil) FrameSchedule.animate();
        else if (actors.primed()) FrameSchedule.deadline(System.currentTimeMillis() + 50);
        return nodes;
    }

    private void select(Frame frame, UUID focus) {
        wanted.clear();
        if (focus != null && frame.players().containsKey(focus)) wanted.add(focus);
        while (wanted.size() < MapSceneFeed.LIMIT) {
            MinecraftPlayerLocation best = null;
            double distance = Double.MAX_VALUE;
            for (var player : frame.players().values()) {
                double dx = player.x() - frame.centerX(), dz = player.z() - frame.centerZ();
                double score = (dx * dx + dz * dz) * (anchors.containsKey(player.uuid()) ? .8 : 1);
                if (score >= distance || covered(frame, player)) continue;
                distance = score;
                best = player;
            }
            if (best == null) break;
            wanted.add(best.uuid());
        }
        var previous = anchors.entrySet().iterator();
        while (previous.hasNext()) {
            var entry = previous.next();
            if (wanted.contains(entry.getKey())) continue;
            entry.getValue().lease.close();
            previous.remove();
            dirty = true;
        }
    }

    private boolean covered(Frame frame, MinecraftPlayerLocation player) {
        for (UUID id : wanted) {
            var other = frame.players().get(id);
            double dx = player.x() - other.x(), dy = player.y() - other.y(), dz = player.z() - other.z();
            if (dx * dx + dy * dy + dz * dz < PlayerSceneView.PARTICLE_RANGE * PlayerSceneView.PARTICLE_RANGE * .5625) return true;
        }
        return false;
    }

    private void release() {
        for (Anchor anchor : anchors.values()) anchor.lease.close();
        anchors.clear();
        wanted.clear();
        visible.clear();
        hits.clear();
        if (actors != null) actors.clear();
        actors = null;
        if (scene != null) scene.particles().clear();
        scene = null;
        nodes = List.of();
        last = nextSelection = animateUntil = 0;
        media.stop();
    }

    @Override public void suspend() {
        release();
        client = null;
        owner = null;
        checkAt = 0;
    }

    @Override public void close() {
        suspend();
        media.close();
    }

    private static final class Anchor {
        private final MapSceneFeed.Lease lease;
        private List<Actor> snapshot = List.of();

        Anchor(MapSceneFeed.Lease lease) { this.lease = lease; }
    }
}
