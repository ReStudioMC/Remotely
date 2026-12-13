package redxax.oxy.remotely.ui.widgets.management;

import redxax.restudio.Remodel.minecraft.MinecraftFluid;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation.Pose;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerParticles;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Node;

import java.util.Map;
import java.util.Random;

final class PlayerPreviewEffects implements MinecraftPlayerParticles.Emitter {
    private final MinecraftScene scene;
    private final Random random = new Random();
    private String ground;
    private float waterSurface;
    private boolean sprint, wet;
    private double tick = Double.NaN;
    private float lastX, lastY, lastZ;
    private int lastBite;

    PlayerPreviewEffects(MinecraftScene scene) {
        this.scene = scene;
    }

    @Override public void emit(String type, float x, float y, float z, int color) {
        scene.particles().emit(type, x, y, z, 0, 0, 0, 0, 0, color, null, scene.time());
    }

    void clear() {
        tick = Double.NaN;
        lastBite = 0;
    }

    void pose(boolean sprinting, boolean flying) {
        sprint = sprinting && !flying;
    }

    void advance(MinecraftRenderEntity entity, float x, float y, float z, boolean eyes) {
        double now = scene.time();
        if (Math.floor(now) == Math.floor(tick)) return;
        float elapsed = (float) (now - tick);
        float dx = x - lastX, dy = y - lastY, dz = z - lastZ;
        boolean continuous = elapsed > 0 && elapsed < 5 && dx * dx + dy * dy + dz * dz < 16;
        tick = now;
        lastX = x;
        lastY = y;
        lastZ = z;
        Pose pose = entity.animation().pose();
        if (entity.particles() != null) entity.particles().spawn(this, x, y, z, entity.baby(), pose);
        if (pose != null && (pose.spectator() || pose.dead() || pose.sleeping())) {
            lastBite = 0;
            return;
        }
        eat(entity, pose, x, y, z, eyes);
        sample(x, y, z);
        boolean wasWet = wet;
        wet = y < waterSurface || pose != null && pose.swimming() || eyes && scene.eyeFluid() == MinecraftScene.Fluid.WATER;
        if (!continuous || pose != null && (pose.riding() || pose.fallFlying())) return;
        float scale = 1 / Math.max(.5f, elapsed);
        dx *= scale;
        dy *= scale;
        dz *= scale;
        float speed = dx * dx + dz * dz;
        if (wet) {
            if (!wasWet && (speed > .0001f || dy < -.01f)) {
                float surface = Float.isFinite(waterSurface) ? waterSurface : y + .5f;
                for (int i = 0; i < 13; i++) {
                    scene.particles().emit("bubble", x + jitter(1.2f), surface - .08f, z + jitter(1.2f),
                            dx, dy - random.nextFloat() * .2f, dz, 1, 0, -1, null, now);
                    scene.particles().emit("splash", x + jitter(1.2f), surface, z + jitter(1.2f), dx, dy, dz, 1, 0, -1, null, now);
                }
            } else if (pose != null && pose.swimming() && speed > .0025f) {
                scene.particles().emit("bubble", x - dx + jitter(.5f), y + .2f, z - dz + jitter(.5f), dx, dy, dz, 1, 0, -1, null, now);
            }
        } else if (sprint && ground != null && Math.abs(dy) < .02f && speed > .0025f) {
            scene.particles().emit("block", x + jitter(.6f), y + .1f, z + jitter(.6f), -4 * dx, 1.5f, -4 * dz, 1, 0, -1, ground, now);
        }
    }

    private float jitter(float width) { return (random.nextFloat() - .5f) * width; }

    private void sample(float x, float y, float z) {
        int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
        Node feet = scene.terrainAt(bx, by, bz);
        waterSurface = Float.NEGATIVE_INFINITY;
        if (feet != null && feet.content() instanceof MinecraftScene.Block block && "minecraft:water".equals(MinecraftFluid.medium(block.state()))) {
            waterSurface = by + ((block.faces() & 2) == 0 ? 1 : MinecraftFluid.height(block.state()));
        }
        if (!sprint) return;
        ground = null;
        Node below = scene.terrainAt(bx, (int) Math.floor(y - .2f), bz);
        if (below != null && below.content() instanceof MinecraftScene.Block block && MinecraftFluid.medium(block.state()) == null) {
            String state = block.state();
            int properties = state.indexOf('[');
            ground = properties < 0 ? state : state.substring(0, properties);
        }
    }

    private void eat(MinecraftRenderEntity entity, Pose pose, float x, float y, float z, boolean eyes) {
        if (pose == null || !pose.usingNow() || !"EAT".equals(pose.useAction())) {
            lastBite = 0;
            return;
        }
        int duration = pose.useDurationTicks(), used = (int) pose.useTime();
        int bite = used - ((used - duration) & 3);
        if (bite <= (int) (duration * .21875f)) {
            lastBite = 0;
            return;
        }
        if (bite <= lastBite) return;
        lastBite = bite;
        if (eyes || !(entity.tag().get("equipment") instanceof Map<?, ?> equipment)
                || !(equipment.get(pose.useOffHand() ? "offhand" : "mainhand") instanceof MinecraftRenderItem item) || item.isEmpty()) return;
        var view = entity.animation().view();
        double yaw = Math.toRadians(view.eyeYaw()), pitch = Math.toRadians(view.eyePitch());
        float sy = (float) Math.sin(yaw), cy = (float) Math.cos(yaw), sp = (float) Math.sin(pitch), cp = (float) Math.cos(pitch);
        float eye = y + (pose.swimming() || pose.fallFlying() ? .4f : pose.crouching() ? 1.27f : 1.62f);
        for (int i = 0; i < 5; i++) {
            float side = jitter(.3f), down = -.3f - .6f * random.nextFloat(), forward = down * sp + .6f * cp;
            float vx = jitter(.1f), vy = .1f + .1f * random.nextFloat(), vz = vy * sp;
            scene.particles().emit("item", x + side * cy - forward * sy, eye + down * cp - .6f * sp, z + forward * cy + side * sy,
                    vx * cy - vz * sy, vy * cp + .05f, vz * cy + vx * sy, 1, 0, -1, item.id(), scene.time());
        }
    }
}
