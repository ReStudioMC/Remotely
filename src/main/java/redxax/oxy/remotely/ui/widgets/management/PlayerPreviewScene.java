package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Actor;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Block;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Target;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.restudio.Remodel.math.Matrix4f;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.game.PlayerSkins;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.util.Identifier;
import restudio.resync.protocol.PlayerControl;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

final class PlayerPreviewScene {
    static final long CONTROL_TICK = 50_000_000L;
    private static final Matrix4f IDENTITY = new Matrix4f();
    private static long nextViewId;
    private final UUID playerId;
    private final MinecraftScene scene = new MinecraftScene();
    private final PlayerBiomeBlend blend = new PlayerBiomeBlend();
    private final PlayerPreviewSurface surface = new PlayerPreviewSurface();
    private final PlayerLandscape landscape = new PlayerLandscape(scene, blend);
    private final Position player = new Position();
    private final PlayerPreviewEffects effects = new PlayerPreviewEffects(scene);
    private final List<Neighbor> departing = new ArrayList<>();
    private float skyTime;
    private long skySample;
    private List<Block> blocks = List.of();
    private List<Block> pendingBlocks;
    private int pendingGeneration;
    private Map<UUID, Neighbor> neighbors = Map.of();
    private MinecraftScene.Node subject;
    private ReSyncFlowClient client;
    private String viewId;
    private long nextRequest;
    private long requestedAt;
    private float sentYaw;
    private float sentPitch;
    private float sentDistance;
    private float sentAspect;
    private float sentFov;
    private float eyeFov = PlayerSceneView.EYE_FOV;
    private float movementFov = 1;
    private int movementKeys;
    private record Posture(long time, boolean sprinting, boolean flying, boolean grounded) {}
    private final ArrayDeque<Posture> postures = new ArrayDeque<>();
    private Posture posture = new Posture(0, false, false, false);
    private float cameraEye;
    private float localEye, localFov;
    private long eyeUntil, fovUntil;
    private float fovModifier = 1;
    private boolean wideView;
    private long lastFrame;
    private float yawOffset;
    private float pitchOffset;
    private float targetYaw;
    private float targetPitch;
    private float targetDistance = PlayerSceneView.DISTANCE;
    private float distance = PlayerSceneView.DISTANCE;
    private float desired = PlayerSceneView.DISTANCE;
    private float clearance = PlayerSceneView.MAX_DISTANCE;
    private long releaseAt;
    private boolean firstPerson;
    private boolean playback;
    private boolean controlled;
    private float controlYaw, controlPitch;
    private long sceneTick, sceneTime;
    private int aimTick;
    private Target target;
    private Strike strike;
    private float eyeHeight;
    private long epoch = -1;
    private String world;
    private int originX;
    private int originY;
    private int originZ;
    private boolean bodiesDirty;
    private boolean enclosureChanged;
    private int skyBlockX = Integer.MIN_VALUE;
    private int skyBlockZ = Integer.MIN_VALUE;
    private long skyBlendRevision = Long.MIN_VALUE;
    private long skySurfaceRevision = Long.MIN_VALUE;
    private String skyFallback;

    PlayerPreviewScene(UUID playerId) {
        this.playerId = playerId;
        scene.particles().biomes((x, z) -> blend.at(originX + x, originZ + z, surface.biome()));
        scene.grid(false);
        scene.sky(true);
        scene.fog(6f, PlayerSceneView.FAR);
    }

    void setSurface(WorldMapSession session) {
        blend.session(session);
        surface.session(session);
        landscape.session(session);
    }

    boolean ready() { return epoch >= 0 && (eyeHeight > 0 || subject != null); }

    boolean supportsFirstPerson() {
        return client != null && FlowJson.integer(client.getPlayerControlCapabilities(), "playerFirstPersonVersion", 0) >= 1;
    }

    String viewId() { return viewId; }

    void replay(WorldMapSession session) {
        stop();
        setSurface(session);
        playback = firstPerson = wideView = true;
        viewId = "1";
    }

    void control(boolean enabled, float yaw, float pitch) {
        if (enabled && !controlled) {
            player.takeControl(System.nanoTime());
            while (!postures.isEmpty()) apply(postures.removeFirst());
        }
        if (!enabled) {
            stopBreaking();
            movementKeys = 0;
            eyeUntil = fovUntil = 0;
        }
        controlled = enabled;
        controlYaw = yaw;
        controlPitch = pitch;
    }

    void movement(int keys) {
        int changed = keys ^ movementKeys;
        movementKeys = keys;
        long until = System.nanoTime() + 350_000_000L;
        boolean sneak = (keys & PlayerControl.SNEAK) != 0;
        if ((changed & PlayerControl.SNEAK) != 0 && !posture.flying && (Math.abs(eyeHeight - 1.62f) < .01f || Math.abs(eyeHeight - 1.27f) < .01f)) {
            localEye = sneak ? 1.27f : 1.62f;
            eyeUntil = until;
        }
        if ((changed & (PlayerControl.SPRINT | PlayerControl.SNEAK | PlayerControl.FORWARD | PlayerControl.BACK)) != 0) {
            boolean forward = (keys & (PlayerControl.FORWARD | PlayerControl.BACK)) == PlayerControl.FORWARD;
            boolean sprint = forward && (!sneak || posture.flying) && ((keys & PlayerControl.SPRINT) != 0 || movementFov >= 1.15f);
            localFov = (sprint ? 1.15f : 1) * (posture.flying ? 1.1f : 1);
            fovUntil = until;
        }
    }

    private float eyes(long now) {
        return controlled && eyeUntil != 0 && now < eyeUntil ? localEye : eyeHeight;
    }

    boolean firstPerson() { return firstPerson; }
    int aimTick() { return aimTick; }

    void attack(int serial, boolean creative) {
        stopBreaking();
        if (!controlled || !viewingEyes()) return;
        strike = new Strike(serial);
        strike.start(creative);
    }

    void hit(int serial, String entity, float speed) {
        if (strike == null || serial != strike.serial) return;
        if (!entity.isEmpty() && !strike.contact) {
            for (Neighbor neighbor : neighbors.values()) {
                if (!neighbor.source.id().toString().equals(entity)) continue;
                Position p = neighbor.position;
                strike.contact(p.x, p.y + (neighbor.source.baby() ? .35f : .7f), p.z);
                break;
            }
        }
        if (!Float.isFinite(speed) || speed <= 0 || speed >= 1 || strike.block == null) stopBreaking();
        else strike.speed = speed;
    }

    void stopBreaking() {
        strike = null;
        scene.breaking(null, -1);
    }

    boolean viewingEyes() { return eyeHeight > 0; }
    int fieldOfView() { return Math.round(eyeFov); }

    void firstPerson(boolean enabled) {
        if (enabled == firstPerson || enabled && !supportsFirstPerson()) return;
        firstPerson = enabled;
        if (enabled) {
            wideView = FlowJson.integer(client.getPlayerControlCapabilities(), "playerFirstPersonVersion", 0) >= 2;
            if (!wideView) eyeFov = Math.min(eyeFov, PlayerSceneView.EYE_FOV);
        }
        nextRequest = 0;
    }

    void orbit(float dx, float dy) {
        if (firstPerson) return;
        targetYaw = wrap(yawOffset + Math.clamp(wrap(targetYaw - yawOffset) + dx, -175, 175));
        targetPitch = Math.clamp(targetPitch + dy, PlayerSceneView.MIN_PITCH - PlayerSceneView.PITCH, PlayerSceneView.MAX_PITCH - PlayerSceneView.PITCH);
    }

    void zoom(double factor) {
        if (!Double.isFinite(factor) || factor <= 0) return;
        if (firstPerson) {
            double slope = Math.tan(Math.toRadians(eyeFov) * .5);
            eyeFov = Math.clamp((float) Math.toDegrees(2 * Math.atan(slope * factor)), PlayerSceneView.MIN_EYE_FOV,
                    wideView ? PlayerSceneView.MAX_EYE_FOV : PlayerSceneView.EYE_FOV);
            return;
        }
        targetDistance = Math.clamp((float) (targetDistance * factor), PlayerSceneView.MIN_DISTANCE, PlayerSceneView.MAX_DISTANCE);
    }

    void resetCamera() {
        if (firstPerson) {
            eyeFov = PlayerSceneView.EYE_FOV;
            return;
        }
        targetYaw = targetPitch = 0;
        targetDistance = PlayerSceneView.DISTANCE;
    }

    void stop() {
        playback = controlled = firstPerson = false;
        if (viewId == null) return;
        if (client != null) client.previewScene(playerId, viewId, sentYaw, sentPitch, sentDistance, sentAspect, sentFov, false);
        client = null;
        viewId = null;
        nextRequest = 0;
        clear();
    }

    void pose(long motionEpoch, boolean sprinting, boolean flying, boolean onGround, long time) {
        if (epoch >= 0 && epoch < motionEpoch) clear();
        boolean grounded = onGround && !flying;
        Posture last = postures.isEmpty() ? posture : postures.getLast();
        if (last.sprinting == sprinting && last.flying == flying && last.grounded == grounded) return;
        Posture next = new Posture(time, sprinting, flying, grounded);
        if (epoch < 0 || time <= lastFrame) {
            postures.clear();
            apply(next);
        } else {
            if (postures.size() == 5) apply(postures.removeFirst());
            postures.addLast(next);
        }
    }

    private void apply(Posture next) {
        if (posture.flying != next.flying) eyeUntil = fovUntil = 0;
        posture = next;
        effects.pose(next.sprinting, next.flying);
        movementFov = (next.sprinting ? 1.15f : 1) * (next.flying ? 1.1f : 1);
        if (movementFov == localFov) fovUntil = 0;
    }

    private void clear() {
        stopBreaking();
        target = null;
        epoch = -1;
        lastFrame = 0;
        releaseAt = 0;
        postures.clear();
        eyeHeight = cameraEye = 0;
        eyeUntil = fovUntil = 0;
        fovModifier = 1;
        scene.eyeFluid(MinecraftScene.Fluid.NONE);
        scene.clearTarget();
        scene.caveRange(0);
        enclosureChanged = false;
        distance = desired = targetDistance;
        scene.fog(6f, PlayerSceneView.FAR);
        requestedAt = System.nanoTime();
        effects.clear();
        scene.particles().clear();
        departing.forEach(Neighbor::close);
        departing.clear();
        neighbors.values().forEach(Neighbor::close);
        neighbors = Map.of();
        blocks = List.of();
        pendingBlocks = null;
        subject = null;
        bodiesDirty = false;
        blend.clear();
        surface.clear();
        landscape.clear();
        scene.nodes(List.of());
        scene.firstPerson(null, PlayerSceneView.EYE_FOV);
    }

    void preview(PlayerSceneUpdate next, long time, long motionEpoch) {
        if (!playback || epoch < 0 || motionEpoch != epoch || !next.world().equals(world)) return;
        player.preview(next.x() - originX, next.y() - originY, next.z() - originZ, null, time);
        if (next.actors() == null) return;
        for (Actor actor : next.actors()) {
            Neighbor neighbor = neighbors.get(actor.id());
            if (neighbor != null && neighbor.matches(actor)) {
                neighbor.position.preview(actor.x() - originX, actor.y() - originY, actor.z() - originZ, actor, time);
            }
        }
    }

    void update(PlayerSceneUpdate update, long motionEpoch, long displayTime, int generation) {
        if (!update.viewId().equals(viewId) || motionEpoch < epoch) return;
        boolean reset = epoch != motionEpoch;
        if (reset) {
            if (update.blocks() == null || update.actors() == null) return;
            clear();
            epoch = motionEpoch;
            world = update.world();
            originX = (int) Math.floor(update.x());
            originY = (int) Math.floor(update.y());
            originZ = (int) Math.floor(update.z());
            scene.worldOrigin(originX, originY, originZ);
        }
        scene.cloudTime(update.cloudTime(), displayTime);
        scene.moonPhase(update.moonPhase());
        if (reset || skyTime != update.skyTime() || update.advancing() != (skySample != 0)) {
            skyTime = update.skyTime();
            skySample = update.advancing() ? displayTime : 0;
            scene.skyTime(skyTime);
        }
        if (update.firstPerson() != (eyeHeight > 0)) {
            releaseAt = 0;
            distance = desired;
            cameraEye = update.eyeHeight();
        }
        eyeHeight = update.eyeHeight();
        if (Math.abs(eyeHeight - localEye) < .01f || eyeHeight < 1.25f) eyeUntil = 0;
        sceneTime = displayTime;
        sceneTick = update.tick();
        if (strike != null && !Objects.equals(target, update.target())) stopBreaking();
        target = update.target();
        if (target == null) scene.clearTarget();
        else scene.target((float) (target.x() - originX), (float) (target.y() - originY), (float) (target.z() - originZ),
                target.width(), target.height(), target.depth());
        boolean enclosed = scene.enclosed();
        scene.caveRange(update.enclosed() ? PlayerSceneView.CAVE_RANGE - 1 : 0);
        scene.eyeFluid(switch (update.eyeFluid()) {
            case PlayerSceneView.WATER -> MinecraftScene.Fluid.WATER;
            case PlayerSceneView.LAVA -> MinecraftScene.Fluid.LAVA;
            default -> MinecraftScene.Fluid.NONE;
        });
        enclosureChanged |= enclosed != scene.enclosed();
        clearance = update.clearance();
        player.move(update.x() - originX, update.y() - originY, update.z() - originZ, null, displayTime, reset);
        if (update.blocks() != null) {
            pendingBlocks = update.blocks();
            double closest = Double.POSITIVE_INFINITY;
            String biome = null;
            for (Block block : pendingBlocks) {
                if (block.biome() == null) continue;
                double dx = block.x() + .5 - update.x(), dy = block.y() + .5 - update.y() - 1, dz = block.z() + .5 - update.z();
                double distance = dx * dx + dy * dy + dz * dz;
                if (distance < closest) {
                    closest = distance;
                    biome = block.biome();
                    if (distance <= .25) break;
                }
            }
            scene.particles().biome(biome == null ? surface.biome() : biome);
            pendingGeneration = generation;
        }
        for (PlayerSceneUpdate.Damage damage : update.damage()) {
            Neighbor neighbor = neighbors.get(damage.id());
            if (neighbor == null) continue;
            neighbor.hit = displayTime;
            if (damage.lethal()) neighbor.death = displayTime;
        }
        if (update.actors() != null) updateNeighbors(update.actors(), displayTime);
        for (PlayerSceneUpdate.Particle particle : update.particles()) {
            scene.particles().emit(particle.type(), (float) (particle.x() - originX), (float) (particle.y() - originY), (float) (particle.z() - originZ),
                    particle.dx(), particle.dy(), particle.dz(), particle.speed(), particle.count(), particle.color(), particle.material(), displayTime / 50_000_000d, particle.scale());
        }
    }

    private void updateNeighbors(List<Actor> actors, long displayTime) {
        if (actors.size() == neighbors.size()) {
            int index = 0;
            for (Neighbor neighbor : neighbors.values()) {
                Actor actor = actors.get(index);
                if (!neighbor.source.id().equals(actor.id()) || !neighbor.matches(actor)) break;
                index++;
            }
            if (index == actors.size()) {
                for (Actor actor : actors) neighbors.get(actor.id()).move(actor, displayTime);
                return;
            }
        }
        Map<UUID, Neighbor> next = new LinkedHashMap<>();
        for (Actor actor : actors) {
            if (playerId.equals(actor.id()) || next.containsKey(actor.id())) continue;
            Neighbor neighbor = neighbors.get(actor.id());
            if (neighbor == null || !neighbor.matches(actor)) neighbor = new Neighbor(actor, displayTime);
            neighbor.move(actor, displayTime);
            next.put(actor.id(), neighbor);
        }
        neighbors.forEach((id, previous) -> {
            if (next.get(id) == previous) return;
            if (previous.death == 0 && !previous.object || next.containsKey(id)) previous.close();
            else {
                if (departing.size() == PlayerSceneView.MAX_ACTORS) departing.removeFirst().close();
                previous.until = previous.death != 0 ? previous.death + 1_000_000_000L : displayTime;
                departing.add(previous);
            }
        });
        bodiesDirty = true;
        neighbors = next;
    }

    boolean draw(IDrawContext context, MinecraftRenderEntity entity, float x, float y, float width, float height, ReSyncFlowClient source, long motionEpoch) {
        if (!playback && source == null || motionEpoch < 0) return false;
        int w = Math.round(width), h = Math.round(height);
        if (w < 1 || h < 1) return false;
        long now = MinecraftPlayerAnimation.now();
        MinecraftPlayerAnimation.View view = entity.animation().view();
        float aspect = Math.clamp((float) Math.ceil(1000d * w / h) / 1000f, PlayerSceneView.MIN_ASPECT, PlayerSceneView.MAX_ASPECT);
        if (client != null && epoch < 0 && now - requestedAt >= 3_000_000_000L) stop();
        float seconds = lastFrame == 0 ? 0 : Math.clamp((now - lastFrame) / 1_000_000_000f, 0, .1f);
        lastFrame = now;
        float response = 1 - (float) Math.exp(-14 * seconds);
        float yawStep = Math.clamp(wrap(targetYaw - yawOffset) * response, -180 * seconds, 180 * seconds);
        float pitchStep = Math.clamp((targetPitch - pitchOffset) * response, -100 * seconds, 100 * seconds);
        yawOffset = wrap(yawOffset + yawStep);
        pitchOffset += pitchStep;
        if (Math.abs(wrap(targetYaw - yawOffset)) < .01f) yawOffset = targetYaw;
        if (Math.abs(targetPitch - pitchOffset) < .01f) pitchOffset = targetPitch;
        float yaw = wrap(view.anchorYaw() + yawOffset);
        float pitch = Math.clamp(PlayerSceneView.PITCH + view.cameraPitch() + pitchOffset, PlayerSceneView.MIN_PITCH, PlayerSceneView.MAX_PITCH);
        if (!playback && now >= nextRequest) request(source, now, yaw, pitch, aspect);
        if (epoch != motionEpoch) return false;
        while (!postures.isEmpty() && postures.getFirst().time <= now) apply(postures.removeFirst());
        boolean eyes = viewingEyes();
        MinecraftPlayerAnimation.Pose pose = entity.animation().pose();
        float lens = 1;
        if (eyes) {
            float targetEye = eyes(now);
            if (cameraEye <= 0 || Math.abs(targetEye - cameraEye) < .0001f) cameraEye = targetEye;
            else cameraEye += (targetEye - cameraEye) * (1 - (float) Math.pow(.5, seconds * 20));
            float target = controlled && fovUntil != 0 && now < fovUntil ? localFov : movementFov;
            if (pose != null && pose.usingNow()) {
                if ("BOW".equals(pose.useAction())) {
                    float charge = Math.min(1, pose.useTime() / 20);
                    target *= 1 - .15f * charge * charge;
                } else if ("SPYGLASS".equals(pose.useAction())) target = .1f;
            }
            if (target != fovModifier) {
                fovModifier += (target - fovModifier) * (1 - (float) Math.pow(.5, seconds * 20));
                if (Math.abs(target - fovModifier) < .0001f) fovModifier = target;
            }
            if (pose != null && pose.dead()) lens /= 1 + 2 * (1 - 500 / (500 + pose.deathTime()));
            if (scene.eyeFluid() != MinecraftScene.Fluid.NONE) lens *= 6f / 7f;
        } else fovModifier = movementFov;
        float oldX = player.x, oldZ = player.z;
        boolean moved = player.advance(now, controlled || playback ? CONTROL_TICK : 2 * CONTROL_TICK, !playback);
        float travel = 0;
        if (eyes && moved && seconds > 0) {
            float dx = player.x - oldX, dz = player.z - oldZ;
            float squared = dx * dx + dz * dz;
            if (squared <= 25) travel = (float) Math.sqrt(squared) / (20 * seconds);
        }
        scene.firstPerson(eyes ? entity : null, PlayerSceneView.EYE_FOV * lens, travel, posture.grounded);
        if (controlled) aimTick = (int) (sceneTick - Math.max(0, Math.round((sceneTime - now) / (double) CONTROL_TICK)));
        if (eyes) {
            if (subject != null) {
                subject = null;
                bodiesDirty = true;
            }
        } else {
            MinecraftScene.Body body = subject == null ? null : (MinecraftScene.Body) subject.content();
            boolean changed = body == null || body.entity() != entity;
            if (moved || changed) {
                if (changed) body = new MinecraftScene.Body(entity);
                subject = new MinecraftScene.Node("$player", body, IDENTITY, "fixed", false, 0, player.x, player.y, player.z);
                bodiesDirty = true;
            }
        }
        for (Neighbor neighbor : neighbors.values()) bodiesDirty |= neighbor.prepare(now, seconds);
        for (int i = departing.size() - 1; i >= 0; i--) {
            Neighbor neighbor = departing.get(i);
            boolean returned = neighbors.containsKey(neighbor.source.id());
            if (returned || now >= neighbor.until) {
                if (!returned && neighbor.death != 0) neighbor.poof(now);
                departing.remove(i).close();
                bodiesDirty = true;
            } else bodiesDirty |= neighbor.prepare(now, seconds);
        }
        if (bodiesDirty) {
            if (neighbors.isEmpty() && departing.isEmpty()) scene.bodies(eyes ? List.of() : List.of(subject));
            else {
                List<MinecraftScene.Node> bodies = new ArrayList<>(neighbors.size() + departing.size() + 1);
                if (!eyes) bodies.add(subject);
                for (Neighbor neighbor : neighbors.values()) if (neighbor.node != null) bodies.add(neighbor.node);
                for (Neighbor neighbor : departing) if (neighbor.node != null) bodies.add(neighbor.node);
                scene.bodies(bodies);
            }
            bodiesDirty = false;
        }
        desired += (targetDistance - desired) * response;
        if (Math.abs(targetDistance - desired) < .001f) desired = targetDistance;
        float cx = player.x, cy = player.y + PlayerSceneView.CENTER_Y, cz = player.z;
        double eyeX = cx, eyeZ = cz;
        float focus, fov;
        if (eyes) {
            yaw = wrap((controlled ? controlYaw : view.eyeYaw()) + 180);
            pitch = controlled ? controlPitch : view.eyePitch();
            fov = Math.min(eyeFov * fovModifier * lens, wideView ? PlayerSceneView.MAX_VIEW_FOV : PlayerSceneView.EYE_FOV);
            focus = .1f;
            double azimuth = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
            cx += (float) (focus * Math.sin(azimuth) * Math.cos(tilt));
            cy = player.y + cameraEye - (float) (focus * Math.sin(tilt));
            cz -= (float) (focus * Math.cos(azimuth) * Math.cos(tilt));
        } else {
            if (clearance < distance) {
                distance = clearance;
                releaseAt = now + 100_000_000L;
            } else if (distance > desired) {
                distance = desired;
            } else if (now >= releaseAt) {
                float target = Math.min(clearance, desired);
                distance += (target - distance) * (1 - (float) Math.exp(-7 * seconds));
                if (Math.abs(distance - target) < .005f) distance = target;
            }
            focus = distance;
            fov = PlayerSceneView.fov(distance, desired);
            double azimuth = Math.toRadians(yaw), run = Math.cos(Math.toRadians(pitch)) * focus;
            eyeX -= Math.sin(azimuth) * run;
            eyeZ += Math.cos(azimuth) * run;
        }
        MinecraftScene.Camera camera = scene.camera();
        if (camera.yaw() != yaw || camera.pitch() != pitch || camera.x() != cx || camera.y() != cy || camera.z() != cz
                || camera.distance() != focus || camera.fov() != fov) {
            scene.camera(new MinecraftScene.Camera(yaw, pitch, focus, cx, cy, cz, fov));
        }
        boolean tintChanged = blend.refresh(world);
        if (enclosureChanged) {
            if (scene.enclosed()) landscape.suspend();
            else surface.invalidate();
            enclosureChanged = false;
        }
        List<Block> snapshot = pendingBlocks;
        if (snapshot != null || tintChanged) {
            pendingBlocks = null;
            try {
                blend.terrain(scene, snapshot == null ? blocks : snapshot, snapshot != null, originX, originY, originZ);
            } catch (RuntimeException | Error failure) {
                if (snapshot == null || playback) throw failure;
                source.rejectPlayerStreamDelivery(pendingGeneration);
                return false;
            }
            if (snapshot != null) {
                blocks = snapshot;
                surface.invalidate();
            }
        }
        if (!scene.enclosed()) {
            surface.update(world, originX, originY, originZ, scene.camera(), blocks);
            int bx = originX + (int) Math.floor(eyeX), bz = originZ + (int) Math.floor(eyeZ);
            long blendRev = blend.revision(), surfRev = blend.surfaceRevision();
            String fallback = surface.biome();
            if (bx != skyBlockX || bz != skyBlockZ || blendRev != skyBlendRevision || surfRev != skySurfaceRevision || !Objects.equals(fallback, skyFallback)) {
                skyBlockX = bx;
                skyBlockZ = bz;
                skyBlendRevision = blendRev;
                skySurfaceRevision = surfRev;
                skyFallback = fallback;
                scene.skyBiome(blend.at(bx, bz, fallback));
            }
            float far = landscape.update(world, originX, originY, originZ, scene.camera(), aspect, surface);
            if (Math.abs(far - scene.fogEnd()) > .01f) far = scene.fogEnd() + (far - scene.fogEnd()) * response;
            scene.fog(far - Math.clamp(far / 10f, 4f, 64f), far);
        }
        if (skySample != 0) scene.skyTime(skyTime + Math.clamp((now - skySample) / 50_000_000f, 0, 204) / 24000f);
        scene.time(now / 50_000_000d);
        if (strike != null) strike.advance(now);
        effects.advance(entity, player.x, player.y, player.z, eyes);
        context.drawMinecraftScene(scene, Math.round(x), Math.round(y), w, h);
        return true;
    }

    private void request(ReSyncFlowClient source, long now, float yaw, float pitch, float aspect) {
        float angle = firstPerson ? 0 : Math.round(wrap(yaw + Math.clamp(wrap(targetYaw - yawOffset), -9, 9)) * 2) * .5f;
        float tilt = firstPerson ? 0 : Math.round(Math.clamp(pitch + Math.clamp(targetPitch - pitchOffset, -5, 5), PlayerSceneView.MIN_PITCH, PlayerSceneView.MAX_PITCH) * 2) * .5f;
        float zoom = firstPerson ? 0 : Math.round(targetDistance * 100) / 100f;
        float fov = firstPerson && wideView ? Math.min(PlayerSceneView.MAX_VIEW_FOV, (float) Math.ceil(eyeFov * movementFov)) : PlayerSceneView.EYE_FOV;
        if (client != null && sentYaw == angle && sentPitch == tilt && sentDistance == zoom && sentAspect == aspect && sentFov == fov) return;
        if (viewId == null) viewId = Long.toString(++nextViewId, 36);
        if (!source.previewScene(playerId, viewId, angle, tilt, zoom, aspect, fov, true)) {
            nextRequest = now + 2_000_000_000L;
            return;
        }
        if (client == null) requestedAt = now;
        client = source;
        sentYaw = angle;
        sentPitch = tilt;
        sentDistance = zoom;
        sentAspect = aspect;
        sentFov = fov;
        nextRequest = now + 50_000_000L;
    }

    private static float wrap(float angle) {
        return angle - 360 * (float) Math.floor((angle + 180) / 360);
    }

    private final class Strike {
        final int serial;
        final long started = System.nanoTime();
        final float x = player.x, y = player.y + eyes(started), z = player.z;
        final double yaw = Math.toRadians(controlYaw), tilt = Math.toRadians(controlPitch);
        final float dx = (float) (-Math.sin(yaw) * Math.cos(tilt)), dy = (float) -Math.sin(tilt), dz = (float) (Math.cos(yaw) * Math.cos(tilt));
        MinecraftScene.Node block;
        float speed = -1, distance;
        boolean contact;
        int tick;

        Strike(int serial) { this.serial = serial; }

        void start(boolean creative) {
            float bx = 0, by = 0, bz = 0;
            distance = Float.POSITIVE_INFINITY;
            if (target != null) {
                bx = (float) (target.x() - originX);
                by = (float) (target.y() - originY);
                bz = (float) (target.z() - originZ);
                distance = intersect(bx, by, bz, target.width(), target.height(), target.depth());
            }
            float closest = Math.min(distance, 3);
            for (Neighbor neighbor : neighbors.values()) {
                if (neighbor.object || neighbor.death != 0 || neighbor.node == null) continue;
                Position p = neighbor.position;
                float radius = neighbor.source.baby() ? .12f : .24f;
                float height = switch (neighbor.source.type()) {
                    case "minecraft:player", "minecraft:zombie", "minecraft:skeleton", "minecraft:villager" -> 1.65f;
                    case "minecraft:chicken", "minecraft:rabbit", "minecraft:cat", "minecraft:wolf" -> .5f;
                    default -> .9f;
                };
                float hit = intersect(p.x - radius, p.y, p.z - radius, radius * 2, neighbor.source.baby() ? height / 2 : height, radius * 2);
                if (hit < closest) {
                    closest = hit;
                    contact = true;
                }
            }
            if (contact) {
                float at = Math.max(.1f, closest - .15f);
                contact(x + dx * at, y + dy * at, z + dz * at);
                return;
            }
            if (creative || target == null || !Float.isFinite(distance)) return;
            block = scene.terrainAt((int) Math.floor(bx + target.width() / 2), (int) Math.floor(by + target.height() / 2), (int) Math.floor(bz + target.depth() / 2));
            if (block != null) {
                chip();
                scene.breaking(block, 0);
            }
        }

        private float intersect(float bx, float by, float bz, float w, float h, float d) {
            float near = 0, far = Float.POSITIVE_INFINITY;
            for (int axis = 0; axis < 3; axis++) {
                float start = axis == 0 ? bx - x : axis == 1 ? by - y : bz - z;
                float end = start + (axis == 0 ? w : axis == 1 ? h : d);
                float direction = axis == 0 ? dx : axis == 1 ? dy : dz;
                if (Math.abs(direction) < 1e-6f) {
                    if (start > 0 || end < 0) return Float.POSITIVE_INFINITY;
                } else {
                    near = Math.max(near, (direction > 0 ? start : end) / direction);
                    far = Math.min(far, (direction > 0 ? end : start) / direction);
                    if (near > far) return Float.POSITIVE_INFINITY;
                }
            }
            return near;
        }

        void contact(float px, float py, float pz) {
            scene.particles().emit("sweep_attack", px, py, pz, 0, 0, 0, 0, 0, -1, null, scene.time(), .25f);
        }

        void chip() {
            float at = distance - .08f;
            String state = ((MinecraftScene.Block) block.content()).state();
            scene.particles().emit("block", x + dx * at, y + dy * at, z + dz * at, -dx, -dy, -dz, .15f, 0, -1, state, scene.time(), .6f);
        }

        void advance(long now) {
            int elapsed = (int) ((now - started) / CONTROL_TICK);
            if (block == null || elapsed <= tick) return;
            tick = elapsed;
            MinecraftScene.Node current = scene.terrainAt((int) block.x(), (int) block.y(), (int) block.z());
            if (current == null || !((MinecraftScene.Block) block.content()).state().equals(((MinecraftScene.Block) current.content()).state())
                    || (speed < 0 ? tick > 10 : tick > Math.ceil(1 / speed) + 3)) {
                stopBreaking();
                return;
            }
            if (speed < 1) chip();
            scene.breaking(current, (int) (tick * Math.max(speed, 0) * 10));
        }
    }

    private static final class Position {
        private record Sample(float x, float y, float z, float yaw, float headYaw, float pitch, long start, long time) {}
        private final ArrayDeque<Sample> samples = new ArrayDeque<>();
        private Sample previous;
        private float velocityX, velocityZ;
        private boolean steady, projected;
        private long observed, presented;
        private float x, y, z, yaw, headYaw, pitch;

        void preview(double x, double y, double z, Actor actor, long time) {
            Sample last = samples.isEmpty() ? previous : samples.getLast();
            if (last == null || time <= last.time || Math.abs(x - last.x) + Math.abs(y - last.y) + Math.abs(z - last.z) > 5) return;
            move(x, y, z, actor, time, false);
        }

        void move(double x, double y, double z, Actor actor, long time, boolean reset) {
            Sample last = samples.isEmpty() ? previous : samples.getLast();
            float yaw = actor == null ? 0 : actor.yaw(), head = actor == null ? 0 : actor.headYaw(), pitch = actor == null ? 0 : actor.pitch();
            if (!reset && last != null) {
                if (time < observed) return;
                if (!projected && last.x == (float) x && last.y == (float) y && last.z == (float) z && last.yaw == yaw && last.headYaw == head && last.pitch == pitch) {
                    observed = time;
                    return;
                }
            }
            long start = last != null && time == last.time ? last.start : observed;
            if (!reset && samples.isEmpty() && start < presented && time > presented && (projected || time - start <= 2 * CONTROL_TICK + CONTROL_TICK / 2)) {
                if (projected) previous = new Sample(this.x, this.y, this.z, 0, 0, 0, presented, presented);
                start = presented;
            }
            projected = false;
            Sample next = new Sample((float) x, (float) y, (float) z, yaw, head, pitch, start, time);
            observed = time;
            if (reset || last == null || Math.abs(next.x - last.x) + Math.abs(next.y - last.y) + Math.abs(next.z - last.z) > (actor != null && actor.tag().containsKey("age") ? 16 : 5)) {
                samples.clear();
                presented = time;
                previous = next;
                steady = false;
                velocityX = velocityZ = 0;
            } else {
                if (time == last.time && !samples.isEmpty()) samples.removeLast();
                if (samples.size() == 5) previous = samples.removeFirst();
                samples.addLast(next);
            }
        }

        void takeControl(long now) {
            steady = projected = false;
            velocityX = velocityZ = 0;
            observed = now;
            if (samples.isEmpty()) return;
            Sample latest = samples.getLast();
            samples.clear();
            previous = new Sample(x, y, z, 0, 0, 0, now, now);
            observed = now + CONTROL_TICK;
            samples.add(new Sample(latest.x, latest.y, latest.z, 0, 0, 0, now, observed));
        }

        boolean advance(long now) { return advance(now, 2 * CONTROL_TICK, false); }

        private void velocity(Sample next, long cadence) {
            long span = next.time - previous.time;
            if (span < cadence / 2 || span > cadence * 5 / 2 || next.start > previous.time || next.y != previous.y) {
                steady = false;
                velocityX = velocityZ = 0;
                return;
            }
            float scale = (float) CONTROL_TICK / span;
            float dx = (next.x - previous.x) * scale, dz = (next.z - previous.z) * scale;
            float speed = dx * dx + dz * dz;
            steady = speed > .001f && speed < 1 && Math.abs(velocityX - dx) + Math.abs(velocityZ - dz) < .025f;
            velocityX = dx;
            velocityZ = dz;
        }

        boolean advance(long now, long cadence, boolean live) {
            presented = now;
            while (!samples.isEmpty() && samples.getFirst().time <= now) {
                Sample sample = samples.removeFirst();
                if (live) velocity(sample, cadence);
                previous = sample;
            }
            Sample next = samples.peekFirst();
            float nx = previous.x, ny = previous.y, nz = previous.z, angle = previous.yaw;
            headYaw = previous.headYaw;
            pitch = previous.pitch;
            if (next != null) {
                long span = next.time - next.start;
                if (span > 2 * cadence + CONTROL_TICK / 2) span = cadence;
                float t = span <= 0 ? 1 : Math.clamp(1f - (float) (next.time - now) / span, 0, 1);
                nx += (next.x - nx) * t;
                ny += (next.y - ny) * t;
                nz += (next.z - nz) * t;
                angle += wrap(next.yaw - angle) * t;
                headYaw += wrap(next.headYaw - headYaw) * t;
                pitch += (next.pitch - pitch) * t;
            } else if (live && steady && observed == previous.time && now > observed) {
                float lead = Math.min(.5f, (float) (now - observed) / CONTROL_TICK);
                nx += velocityX * lead;
                nz += velocityZ * lead;
                projected = true;
            }
            if (x == nx && y == ny && z == nz && yaw == angle) return false;
            x = nx;
            y = ny;
            z = nz;
            yaw = angle;
            return true;
        }
    }

    private final class Neighbor {
        private Actor source;
        private final boolean object;
        private final long appeared;
        private final int initialAge;
        private long hit, death, until, landed;
        private final Position position = new Position();
        private final MinecraftPlayerAnimation.View view = new MinecraftPlayerAnimation.View();
        private final MinecraftPlayerAnimation animation = new MinecraftPlayerAnimation(0, 6, false, false, null, null, view);
        private float walk;
        private float speed;
        private final PlayerSkins.Entry skin;
        private final Matrix4f rotation = new Matrix4f();
        private float yaw = Float.NaN;
        private MinecraftScene.Body body;
        private MinecraftScene.Node node;

        Neighbor(Actor source, long time) {
            this.source = source;
            appeared = time;
            object = source.tag().containsKey("age");
            initialAge = source.tag().get("age") instanceof Number age ? age.intValue() : 0;
            skin = "minecraft:player".equals(source.type()) ? PlayerSkins.acquire(PlayerSkins.identity(source.name(), source.id())) : null;
        }

        boolean matches(Actor actor) {
            return source.type().equals(actor.type()) && source.name().equals(actor.name());
        }

        void move(Actor actor, long time) {
            if (source.baby() != actor.baby() || !source.tag().equals(actor.tag())) {
                if (object && !Objects.equals(source.tag().get("inGround"), actor.tag().get("inGround")))
                    landed = Boolean.TRUE.equals(actor.tag().get("inGround")) ? time : 0;
                body = null;
            }
            source = actor;
            position.move(actor.x() - originX, actor.y() - originY, actor.z() - originZ, actor, time, false);
        }

        boolean prepare(long now, float seconds) {
            float x = position.x, z = position.z;
            if (object && now < appeared) return false;
            boolean moved = position.advance(now);
            if (object) {
                float shake = landed == 0 || now < landed ? 0 : Math.max(0, 7 - (now - landed) / 50_000_000f);
                view.setObject(position.yaw, position.pitch, initialAge + (now - appeared) / 50_000_000f, shake);
            } else animate(now, seconds, x, z, moved);
            Identifier image = skin == null ? null : skin.image();
            if (body == null || !Objects.equals(body.entity().skin(), image)) {
                body = new MinecraftScene.Body(new MinecraftRenderEntity(source.type(), source.name(), null, image, false, source.baby(), source.tag(), animation));
                node = null;
            }
            if (!moved && node != null) return false;
            if (!object && yaw != position.yaw) {
                yaw = position.yaw;
                rotation.identity().rotateY((float) Math.toRadians(180 - yaw));
            }
            node = new MinecraftScene.Node("$neighbor", body, rotation, "fixed", false, 0, position.x, position.y, position.z);
            return true;
        }

        private void animate(long now, float seconds, float x, float z, boolean moved) {
            if (node != null && seconds > 0 && (moved || speed > 0)) {
                float distance = (float) Math.hypot(position.x - x, position.z - z);
                float target = distance > 5 ? 0 : Math.min(1, distance / (seconds * 5));
                speed += (target - speed) * (1 - (float) Math.exp(-10 * seconds));
                if (speed < .0001f) speed = 0;
                walk += speed * 20 * seconds;
            }
            view.set(0, position.pitch, position.headYaw, 180);
            view.setMotion(walk, speed, 0, 0);
            if (hit != 0 || death != 0) {
                float hurt = hit == 0 || now < hit ? 0 : Math.max(0, 10 - (now - hit) / 50_000_000f);
                float elapsed = death == 0 || now < death ? 0 : Math.min(20, (now - death) / 50_000_000f);
                view.setDamage(hurt, elapsed);
                if (now - hit >= 500_000_000L) hit = 0;
            }
        }

        void poof(long now) {
            position.advance(now);
            float scale = source.baby() ? .5f : 1;
            scene.particles().emit("poof", position.x, position.y + .5f * scale, position.z, .35f * scale, .3f * scale, .35f * scale,
                    .02f, 20, -1, null, (death + 1_000_000_000L) / 50_000_000d);
        }

        void close() {
            if (skin != null) skin.close();
        }
    }
}
