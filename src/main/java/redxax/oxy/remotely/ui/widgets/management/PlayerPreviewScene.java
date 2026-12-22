package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Block;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Target;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.ui.widgets.management.SceneActors.Neighbor;
import redxax.oxy.remotely.ui.widgets.management.SceneActors.Position;
import redxax.restudio.Remodel.math.Matrix4f;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rebase.ui.worldmap.WorldMapFeatures;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.config.Config;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.resync.protocol.PlayerControl;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import static redxax.oxy.remotely.ui.widgets.management.SceneActors.wrap;

final class PlayerPreviewScene {
    static final long CONTROL_TICK = SceneActors.CONTROL_TICK;
    private static final float WORLD_PITCH = 54f;
    private static final float WORLD_DISTANCE = 6.1f;
    private static final float MIN_FOCUS = .1f;
    private static final Matrix4f IDENTITY = new Matrix4f();
    private final UUID playerId;
    private final MinecraftScene scene = new MinecraftScene();
    private final PlayerBiomeBlend blend = new PlayerBiomeBlend();
    private final PlayerPreviewSurface surface = new PlayerPreviewSurface();
    private final PlayerLandscape landscape = new PlayerLandscape(scene, blend);
    private final Position player = new Position();
    private final PlayerPreviewEffects effects = new PlayerPreviewEffects(scene);
    private final SceneActors actors;
    private final SceneMedia media;
    private boolean sounds, sentSounds;
    private float skyTime;
    private long skySample;
    private List<Block> blocks = List.of();
    private List<Block> pendingBlocks;
    private int pendingGeneration;
    private MinecraftScene.Node subject;
    private ReSyncFlowClient client;
    private volatile String viewId;
    private long nextRequest;
    private long requestedAt;
    private float sentYaw;
    private float sentPitch;
    private float sentDistance;
    private float sentAspect;
    private float maxAspect = PlayerSceneView.MAX_ASPECT;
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
    private boolean worldView, arriving;
    private PlayerReplay replay;
    private final PlayerControlMotion movement = new PlayerControlMotion(scene);
    private long motionId;
    private boolean controlled;
    private float controlYaw, controlPitch;
    private long sceneTick, sceneTime;
    private int aimTick;
    private Target target, serverTarget;
    private PlayerTerrain terrain;
    private final PlayerBlockPreview edits = new PlayerBlockPreview();
    private Strike strike, pendingHit;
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

    PlayerPreviewScene(UUID playerId, Supplier<MinecraftGameAssets> assets) {
        actors = new SceneActors(playerId, scene);
        media = new SceneMedia(assets);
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

    static boolean supportsWorld(ReSyncFlowClient source) {
        return source != null && FlowJson.integer(source.getPlayerControlCapabilities(), "playerSceneVersion", 0) == PlayerSceneView.VERSION;
    }

    static boolean supportsFirstPerson(ReSyncFlowClient source) {
        return supportsWorld(source) && FlowJson.integer(source.getPlayerControlCapabilities(), "playerFirstPersonVersion", 0) >= 1;
    }

    String viewId() { return viewId; }

    void replay(PlayerReplay replay) {
        stop();
        setSurface(replay.surface());
        this.replay = replay;
        firstPerson = wideView = true;
        viewId = "1";
    }

    void control(boolean enabled, float yaw, float pitch) {
        if (enabled && !controlled) {
            while (!postures.isEmpty()) apply(postures.removeFirst());
            movement.start(player, posture.grounded);
        }
        if (!enabled) {
            if (controlled && epoch >= 0) player.move(player.x, player.y, player.z, null, System.nanoTime(), true);
            motionId = 0;
            pendingHit = null;
            edits.clear();
            stopBreaking();
            movementKeys = 0;
            eyeUntil = fovUntil = 0;
        }
        controlled = enabled;
        scene.interactiveTerrain(enabled);
        controlYaw = yaw;
        controlPitch = pitch;
    }

    void startControl(long id, float yaw, float pitch) {
        motionId = id;
        control(true, yaw, pitch);
    }

    void motion(PlayerVisualEvent event) {
        var sample = event.motion();
        if (!controlled || sample.control() != motionId || event.motionEpoch() != epoch || !sample.view().equals(viewId)) return;
        movement.sample(event.serverTick(), event.receivedNanos(), (float) (sample.x() - originX), (float) (sample.y() - originY),
                (float) (sample.z() - originZ), event.onGround(), sample.blocked(), sample.input());
    }

    void movement(int keys) {
        int changed = keys ^ movementKeys;
        movementKeys = keys;
        long now = MinecraftPlayerAnimation.now();
        movement.input(keys, now);
        long until = now + 350_000_000L;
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
    private WorldMapFeatures mapFeatures;

    void mapFeatures(WorldMapFeatures features) {
        mapFeatures = features;
        xray(features.xray);
        scene.xrayOutlines(features.xrayOutlines);
    }

    boolean xray() { return scene.xray(); }
    boolean xrayOutlines() { return scene.xrayOutlines(); }

    void xrayOutlines(boolean value) {
        if (mapFeatures != null) mapFeatures.xrayOutlines = value;
        scene.xrayOutlines(value);
        FrameSchedule.request();
    }

    void xray(boolean value) {
        if (mapFeatures != null) mapFeatures.xray = value;
        scene.xray(value);
        FrameSchedule.request();
    }

    boolean worldView() { return worldView; }
    boolean hasWorldFrame() { return epoch >= 0; }

    void worldView(boolean enabled) {
        if (worldView == enabled) return;
        worldView = enabled;
        targetYaw = yawOffset = targetPitch = pitchOffset = 0;
        distance = desired = targetDistance = enabled ? WORLD_DISTANCE : PlayerSceneView.DISTANCE;
        nextRequest = 0;
        if (!enabled) stop();
    }

    void arrive(float yaw) {
        if (!Config.animationsEnabled || !worldView) return;
        arriving = true;
        targetPitch = pitchOffset = PlayerSceneView.MAX_PITCH - WORLD_PITCH;
        targetYaw = yawOffset = Float.isFinite(yaw) ? Math.clamp(wrap(-yaw - 180), -18f, 18f) : 0;
        distance = desired = targetDistance = PlayerSceneView.MAX_DISTANCE;
    }

    int aimTick() { return aimTick; }

    void attack(int serial, boolean creative) {
        stopBreaking();
        if (!controlled || !viewingEyes()) return;
        if (terrain != null) aim(localTarget(controlYaw + 180, controlPitch));
        strike = new Strike(serial);
        pendingHit = strike;
        strike.start(creative);
    }

    boolean place(int serial, String state) {
        if (!controlled || !viewingEyes() || state == null || !PlayerBlockPreview.cube(state)) return false;
        if (terrain != null) aim(localTarget(controlYaw + 180, controlPitch));
        return new Strike(serial).place(state);
    }

    void hit(int serial, String entity, float speed) {
        if (!entity.isEmpty()) edits.cancel(serial);
        if (pendingHit != null && serial == pendingHit.serial) {
            if (entity.isEmpty() && Float.isFinite(speed) && speed >= 1 && pendingHit.block != null) pendingHit.remove();
            pendingHit = null;
        }
        if (strike == null || serial != strike.serial) return;
        if (!entity.isEmpty() && !strike.contact) {
            for (Neighbor neighbor : actors.active()) {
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

    void firstPerson(boolean enabled, ReSyncFlowClient source) {
        if (enabled == firstPerson || enabled && !supportsFirstPerson(source)) return;
        if (arriving) resetCamera();
        firstPerson = enabled;
        if (enabled) {
            wideView = FlowJson.integer(source.getPlayerControlCapabilities(), "playerFirstPersonVersion", 0) >= 2;
            if (!wideView) eyeFov = Math.min(eyeFov, PlayerSceneView.EYE_FOV);
        }
        nextRequest = 0;
    }

    void orbit(float dx, float dy) {
        if (firstPerson) return;
        targetYaw = wrap(yawOffset + Math.clamp(wrap(targetYaw - yawOffset) + dx, -175, 175));
        float base = worldView ? WORLD_PITCH : PlayerSceneView.PITCH;
        targetPitch = Math.clamp(targetPitch + dy, PlayerSceneView.MIN_PITCH - base, PlayerSceneView.MAX_PITCH - base);
    }

    static double zoomFactor(ReScrollEvent event) {
        if (!event.isPinch() && (event.isTouch() || event.verticalAmount() == 0)) return 0;
        return event.isPinch() ? 1 / event.scaleFactor() : Math.exp(-event.verticalAmount() * (event.isDirect() ? .005 : .12));
    }

    boolean zoom(double factor) {
        if (firstPerson) {
            double slope = Math.tan(Math.toRadians(eyeFov) * .5);
            float next = Math.clamp((float) Math.toDegrees(2 * Math.atan(slope * factor)), PlayerSceneView.MIN_EYE_FOV,
                    wideView ? PlayerSceneView.MAX_EYE_FOV : PlayerSceneView.EYE_FOV);
            if (next == eyeFov) return false;
            eyeFov = next;
            return true;
        }
        float next = Math.clamp((float) (targetDistance * factor), PlayerSceneView.MIN_DISTANCE, PlayerSceneView.MAX_DISTANCE);
        if (next == targetDistance) return false;
        targetDistance = next;
        return true;
    }

    void resetCamera() {
        arriving = false;
        if (firstPerson) {
            eyeFov = PlayerSceneView.EYE_FOV;
            return;
        }
        targetYaw = targetPitch = 0;
        targetDistance = worldView ? WORLD_DISTANCE : PlayerSceneView.DISTANCE;
    }

    boolean sounds() { return sounds; }

    void sounds(boolean enabled) {
        if (sounds == enabled || replay != null) return;
        sounds = enabled;
        if (!enabled) media.stop();
        nextRequest = 0;
    }

    void close() {
        stop();
        media.close();
    }

    void stop() {
        replay = null;
        controlled = firstPerson = false;
        scene.interactiveTerrain(false);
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
        edits.clear();
        pendingHit = null;
        target = serverTarget = null;
        if (terrain != null) {
            terrain.close();
            movement.terrain = terrain = null;
            scene.localLight(null);
            scene.highlights(null);
            scene.sky(true);
            scene.worldLighting(false);
        }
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
        actors.clear();
        media.stop();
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
        if (replay == null || epoch < 0 || motionEpoch != epoch || !next.world().equals(world)) return;
        actors.preview(next.actors(), time);
    }

    void update(PlayerSceneUpdate update, long motionEpoch, long displayTime, int generation, long received) {
        if (!update.viewId().equals(viewId) || motionEpoch < epoch) return;
        boolean reset = epoch != motionEpoch || !update.world().equals(world) || (terrain != null) != (update.sections() != null);
        if (reset) {
            if (update.blocks() == null || update.actors() == null) return;
            clear();
            epoch = motionEpoch;
            world = update.world();
            originX = (int) Math.floor(update.x());
            originY = (int) Math.floor(update.y());
            originZ = (int) Math.floor(update.z());
            scene.worldOrigin(originX, originY, originZ);
            actors.origin(originX, originY, originZ);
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
        serverTarget = update.target();
        if (update.sections() != null) {
            if (terrain == null) {
                movement.terrain = terrain = new PlayerTerrain(originX, originY, originZ);
                scene.localLight(terrain);
                scene.worldLighting(true);
                scene.highlights(List.of());
            }
            terrain.update(update.sections());
            pendingGeneration = generation;
        } else {
            aim(serverTarget);
            boolean enclosed = scene.enclosed();
            scene.caveRange(update.enclosed() && (replay != null || !update.firstPerson()) ? PlayerSceneView.CAVE_RANGE - 1 : 0);
            scene.eyeFluid(switch (update.eyeFluid()) {
                case PlayerSceneView.WATER -> MinecraftScene.Fluid.WATER;
                case PlayerSceneView.LAVA -> MinecraftScene.Fluid.LAVA;
                default -> MinecraftScene.Fluid.NONE;
            });
            enclosureChanged |= enclosed != scene.enclosed();
            clearance = update.clearance();
        }
        if (replay == null) {
            float px = (float) (update.x() - originX), py = (float) (update.y() - originY), pz = (float) (update.z() - originZ);
            if (controlled) {
                if (reset) {
                    player.x = px;
                    player.y = py;
                    player.z = pz;
                    movement.start(player, posture.grounded);
                }
                movement.sample(update.tick(), received, px, py, pz, posture.grounded, false, -1);
            } else player.move(px, py, pz, null, displayTime, reset);
        }
        if (terrain == null && update.blocks() != null) {
            pendingGeneration = generation;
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
        }
        long effectTime = controlled && replay == null ? received : displayTime;
        actors.update(update.actors(), update.damage(), displayTime, effectTime);
        media.emit(scene, update, originX, originY, originZ, effectTime, true, sounds, update.x(), update.y() + 1.6, update.z(), null);
    }

    private void aim(Target next) {
        if (Objects.equals(target, next)) return;
        if (strike != null) stopBreaking();
        target = next;
        outline();
    }

    private void outline() {
        if (target == null) {
            scene.clearTarget();
            return;
        }
        float x = (float) (target.x() - originX), y = (float) (target.y() - originY), z = (float) (target.z() - originZ);
        if (edits.removed(originX + (int) Math.floor(x + target.width() / 2), originY + (int) Math.floor(y + target.height() / 2),
                originZ + (int) Math.floor(z + target.depth() / 2))) scene.clearTarget();
        else scene.target(x, y, z, target.width(), target.height(), target.depth());
    }

    void prepare(ReSyncFlowClient source, float yaw, float aspect) {
        long now = MinecraftPlayerAnimation.now();
        if (epoch < 0 && now >= nextRequest) request(source, now, wrap(yaw + 180 + yawOffset), WORLD_PITCH + pitchOffset, aspect);
    }

    boolean draw(IDrawContext context, MinecraftRenderEntity entity, float x, float y, float width, float height, ReSyncFlowClient source, long motionEpoch) {
        if (replay == null && source == null) return false;
        int w = Math.round(width), h = Math.round(height);
        if (w < 1 || h < 1) return false;
        long now = MinecraftPlayerAnimation.now();
        MinecraftPlayerAnimation.View view = entity.animation().view();
        float aspect = (float) w / h;
        if (client != null && epoch < 0 && now - requestedAt >= 3_000_000_000L) {
            boolean eyes = firstPerson;
            stop();
            if (eyes) firstPerson(true, source);
        }
        float seconds = lastFrame == 0 ? 0 : Math.clamp((now - lastFrame) / 1_000_000_000f, 0, .1f);
        lastFrame = now;
        float response = 1 - (float) Math.exp(-14 * seconds);
        float yawStep = Math.clamp(wrap(targetYaw - yawOffset) * response, -180 * seconds, 180 * seconds);
        float pitchStep = Math.clamp((targetPitch - pitchOffset) * response, -100 * seconds, 100 * seconds);
        yawOffset = wrap(yawOffset + yawStep);
        pitchOffset += pitchStep;
        if (Math.abs(wrap(targetYaw - yawOffset)) < .01f) yawOffset = targetYaw;
        if (Math.abs(targetPitch - pitchOffset) < .01f) pitchOffset = targetPitch;
        float yaw = wrap((worldView ? view.eyeYaw() + 180 : view.anchorYaw()) + yawOffset);
        float pitch = Math.clamp((worldView ? WORLD_PITCH : PlayerSceneView.PITCH + view.cameraPitch()) + pitchOffset,
                PlayerSceneView.MIN_PITCH, PlayerSceneView.MAX_PITCH);
        if (replay == null && now >= nextRequest) request(source, now, yaw, pitch, aspect);
        if (motionEpoch < 0 || epoch != motionEpoch) return false;
        if (arriving) resetCamera();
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
        float oldX = player.x, oldY = player.y, oldZ = player.z;
        boolean moved;
        if (replay != null) {
            replay.camera(player, originX, originY, originZ);
            moved = oldX != player.x || oldY != player.y || oldZ != player.z;
        } else if (controlled) {
            boolean walking = !posture.flying && scene.eyeFluid() == MinecraftScene.Fluid.NONE
                    && (pose == null || !pose.sleeping() && !pose.dead() && !pose.riding() && !pose.fallFlying() && !pose.swimming());
            moved = movement.advance(player, now, seconds, controlYaw, walking);
        } else moved = player.advance(now, 2 * CONTROL_TICK, true);
        float travel = 0;
        if (eyes && moved && seconds > 0) {
            float dx = player.x - oldX, dz = player.z - oldZ;
            float squared = dx * dx + dz * dz;
            if (squared <= 25) travel = (float) Math.sqrt(squared) / (20 * seconds);
        }
        scene.firstPerson(eyes ? entity : null, PlayerSceneView.EYE_FOV * lens, travel, controlled ? movement.grounded() : posture.grounded, !controlled);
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
        bodiesDirty |= actors.advance(now, seconds, true);
        if (bodiesDirty) {
            scene.bodies(actors.bodies(eyes ? null : subject));
            bodiesDirty = false;
        }
        desired += (targetDistance - desired) * response;
        if (Math.abs(targetDistance - desired) < .001f) desired = targetDistance;
        float cx = player.x, cy = player.y + PlayerSceneView.CENTER_Y, cz = player.z;
        double eyeX = cx, eyeZ = cz;
        float focus, fov;
        if (eyes) {
            boolean recorded = replay != null && Float.isFinite(player.yaw);
            yaw = wrap((recorded ? player.yaw : controlled ? controlYaw : view.eyeYaw()) + 180);
            pitch = recorded ? player.pitch : controlled ? controlPitch : view.eyePitch();
            fov = Math.min(eyeFov * fovModifier * lens, wideView ? PlayerSceneView.MAX_VIEW_FOV : PlayerSceneView.EYE_FOV);
            focus = 0;
            cy = player.y + cameraEye;
        } else {
            if (terrain != null) clearance = terrain.clearance(cx, cy, cz, yaw, pitch, desired);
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
            double azimuth = Math.toRadians(yaw), elevation = Math.toRadians(pitch), run = Math.cos(elevation) * focus;
            eyeX -= Math.sin(azimuth) * run;
            eyeZ += Math.cos(azimuth) * run;
            if (worldView) {
                float lift = Math.min(headLift(pose), focus * .15f);
                cy += lift;
                double rise = Math.sin(elevation) * focus - lift;
                pitch = (float) Math.toDegrees(Math.atan2(rise, run));
                focus = (float) Math.hypot(run, rise);
            }
        }
        if (focus < MIN_FOCUS) {
            double azimuth = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
            float extension = MIN_FOCUS - focus;
            double run = extension * Math.cos(tilt);
            cx += (float) (run * Math.sin(azimuth));
            cy -= (float) (extension * Math.sin(tilt));
            cz -= (float) (run * Math.cos(azimuth));
            focus = MIN_FOCUS;
        }
        if (replay == null && aspect > maxAspect) {
            double slope = Math.tan(Math.toRadians(fov) * .5) * maxAspect / aspect;
            fov = (float) Math.toDegrees(2 * Math.atan(slope));
        }
        fov = Math.max(2f, fov);
        MinecraftScene.Camera camera = scene.camera();
        if (camera.yaw() != yaw || camera.pitch() != pitch || camera.x() != cx || camera.y() != cy || camera.z() != cz
                || camera.distance() != focus || camera.fov() != fov) {
            scene.camera(new MinecraftScene.Camera(yaw, pitch, focus, cx, cy, cz, fov));
        }
        if (terrain != null) {
            terrain.environment(scene, eyeX, cy + Math.sin(Math.toRadians(pitch)) * focus, eyeZ);
            aim(eyes ? localTarget(yaw, pitch) : null);
            List<Block> next = terrain.advance(player.x, player.y + 1, player.z);
            if (next != null && !blocks.equals(next)) pendingBlocks = next;
        }
        landscape.resources(scene.xray() && terrain != null && terrain.mesh() != null && replay == null);
        boolean tintChanged = blend.refresh(world);
        if (enclosureChanged) {
            if (scene.enclosed()) landscape.suspend();
            else surface.invalidate();
            enclosureChanged = false;
        }
        if (strike != null) strike.advance(now);
        List<Block> snapshot = pendingBlocks;
        boolean edited = edits.refresh(snapshot, now);
        if (snapshot != null || tintChanged || edited) {
            pendingBlocks = null;
            try {
                blend.terrain(scene, edits.display(snapshot == null ? blocks : snapshot, terrain), snapshot != null || edited, originX, originY, originZ);
                if (edited) outline();
            } catch (RuntimeException | Error failure) {
                if (snapshot == null || replay != null) throw failure;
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
            if (terrain != null) scene.particles().biome(fallback);
            float far = landscape.update(world, originX, originY, originZ, scene.camera(), aspect, surface, terrain == null ? null : terrain.mesh());
            float minimum = eyes && replay == null ? 32 : 0;
            far = Math.max(far, minimum);
            float previous = Math.max(scene.fogEnd(), minimum);
            if (Math.abs(far - previous) > .01f) far = previous + (far - previous) * response;
            scene.fog(far - Math.clamp(far / 10f, 4f, 64f), far);
        }
        if (skySample != 0) scene.skyTime(skyTime + Math.clamp((now - skySample) / 50_000_000f, 0, 204) / 24000f);
        scene.time(now / 50_000_000d);
        effects.advance(entity, player.x, player.y, player.z, eyes);
        context.drawMinecraftScene(scene, Math.round(x), Math.round(y), w, h);
        return true;
    }

    private static float headLift(MinecraftPlayerAnimation.Pose pose) {
        if (pose != null && (pose.sleeping() || pose.dead() || pose.swimming() || pose.fallFlying())) return 0;
        return (pose != null && pose.crouching() ? 1.27f : 1.55f) - PlayerSceneView.CENTER_Y;
    }

    private void request(ReSyncFlowClient source, long now, float yaw, float pitch, float aspect) {
        if (client == null) {
            int limit = FlowJson.integer(source.getPlayerControlCapabilities(), "playerSceneMaxAspect", (int) PlayerSceneView.MAX_ASPECT);
            maxAspect = Math.clamp(limit, PlayerSceneView.MAX_ASPECT, PlayerSceneView.MAX_LIVE_ASPECT);
        }
        aspect = Math.clamp((float) Math.ceil(aspect * 1000f) / 1000f, PlayerSceneView.MIN_ASPECT, maxAspect);
        float angle = firstPerson ? 0 : Math.round(wrap(yaw + Math.clamp(wrap(targetYaw - yawOffset), -9, 9)) * 2) * .5f;
        float tilt = firstPerson ? 0 : Math.round(Math.clamp(pitch + Math.clamp(targetPitch - pitchOffset, -5, 5), PlayerSceneView.MIN_PITCH, PlayerSceneView.MAX_PITCH) * 2) * .5f;
        float zoom = firstPerson ? 0 : Math.round(targetDistance * 100) / 100f;
        float fov = firstPerson && wideView ? Math.min(PlayerSceneView.MAX_VIEW_FOV, (float) Math.ceil(eyeFov * movementFov)) : PlayerSceneView.EYE_FOV;
        if (client != null && terrain != null && sentSounds == sounds && (sentDistance == 0) == firstPerson
                && Math.abs(wrap(sentYaw - angle)) < 10 && Math.abs(sentPitch - tilt) < 8 && Math.abs(sentDistance - zoom) < .5f
                && sentAspect == aspect && Math.abs(sentFov - fov) < 5) return;
        if (client != null && sentSounds == sounds && sentYaw == angle && sentPitch == tilt && sentDistance == zoom && sentAspect == aspect && sentFov == fov) return;
        if (viewId == null) viewId = ReSyncFlowClient.nextSceneId();
        var layers = sounds ? PlayerSceneUpdate.Layers.AUDIBLE : PlayerSceneUpdate.Layers.PREVIEW;
        if (!source.previewScene(playerId, viewId, angle, tilt, zoom, aspect, fov, true, layers)) {
            nextRequest = now + 2_000_000_000L;
            return;
        }
        if (client == null) requestedAt = now;
        client = source;
        sentSounds = sounds;
        sentYaw = angle;
        sentPitch = tilt;
        sentDistance = zoom;
        sentAspect = aspect;
        sentFov = fov;
        nextRequest = now + 50_000_000L;
    }

    private Target localTarget(float yaw, float pitch) {
        Target next = terrain.target(player.x, player.y + cameraEye, player.z, yaw, pitch, serverTarget, edits);
        if (next == null || !actors.active().iterator().hasNext()) return next;
        var ray = new Strike(0, yaw, pitch);
        ray.traceActors(ray.intersect((float) (next.x() - originX), (float) (next.y() - originY), (float) (next.z() - originZ),
                next.width(), next.height(), next.depth()));
        return ray.contact ? null : next;
    }

    private final class Strike {
        final int serial;
        final long started = MinecraftPlayerAnimation.now();
        final float x = player.x, y = player.y + eyes(started), z = player.z;
        final float dx, dy, dz;
        MinecraftScene.Node block;
        float speed = -1, distance;
        boolean contact;
        int tick;

        Strike(int serial) { this(serial, controlYaw + 180, controlPitch); }

        Strike(int serial, float yaw, float pitch) {
            this.serial = serial;
            double angle = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
            dx = (float) (Math.sin(angle) * Math.cos(tilt));
            dy = (float) -Math.sin(tilt);
            dz = (float) (-Math.cos(angle) * Math.cos(tilt));
        }

        private void trace(boolean attack) {
            float bx = 0, by = 0, bz = 0;
            distance = Float.POSITIVE_INFINITY;
            if (target != null) {
                bx = (float) (target.x() - originX);
                by = (float) (target.y() - originY);
                bz = (float) (target.z() - originZ);
                distance = intersect(bx, by, bz, target.width(), target.height(), target.depth());
            }
            float closest = traceActors(distance);
            if (contact) {
                float at = Math.max(.1f, closest - .15f);
                if (attack) contact(x + dx * at, y + dy * at, z + dz * at);
                return;
            }
            if (target == null || !Float.isFinite(distance) || distance > 5) return;
            block = scene.terrainAt((int) Math.floor(bx + target.width() / 2), (int) Math.floor(by + target.height() / 2), (int) Math.floor(bz + target.depth() / 2));
        }

        private float traceActors(float limit) {
            float closest = Math.min(limit, 3);
            for (Neighbor neighbor : actors.active()) {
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
            return closest;
        }

        void start(boolean creative) {
            trace(true);
            if (block == null || ((MinecraftScene.Block) block.content()).state().equals("minecraft:air")) {
                block = null;
                return;
            }
            if (creative) {
                if (!remove()) chip();
                block = null;
            } else {
                chip();
                scene.breaking(block, 0);
            }
        }

        private Block source() {
            Block source = PlayerBlockPreview.find(blocks, originX + (int) block.x(), originY + (int) block.y(), originZ + (int) block.z());
            return source != null && source.state().equals(((MinecraftScene.Block) block.content()).state()) ? source : null;
        }

        boolean remove() {
            Block source = source();
            long now = MinecraftPlayerAnimation.now();
            if (source == null || !edits.predict(serial, blocks, source.x(), source.y(), source.z(), null, source, now)) return false;
            media.breakBlock(scene, source.x(), source.y(), source.z(), source.state(), originX, originY, originZ, now);
            return true;
        }

        boolean place(String state) {
            trace(false);
            if (block == null || target.width() != 1 || target.height() != 1 || target.depth() != 1) return false;
            Block source = source();
            if (source == null || !PlayerBlockPreview.cube(source.state())) return false;
            float at = distance - .001f;
            int bx = (int) Math.floor(x + dx * at), by = (int) Math.floor(y + dy * at), bz = (int) Math.floor(z + dz * at);
            if (Math.abs(bx - block.x()) + Math.abs(by - block.y()) + Math.abs(bz - block.z()) != 1) return false;
            if (x + .3f > bx && x - .3f < bx + 1 && z + .3f > bz && z - .3f < bz + 1 && player.y < by + 1 && y + .18f > by) return false;
            return edits.predict(serial, blocks, originX + bx, originY + by, originZ + bz, state, source, started);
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
            if (speed > 0 && tick * speed >= 1) {
                remove();
                stopBreaking();
                return;
            }
            chip();
            scene.breaking(current, (int) (tick * Math.max(speed, 0) * 10));
        }
    }
}
