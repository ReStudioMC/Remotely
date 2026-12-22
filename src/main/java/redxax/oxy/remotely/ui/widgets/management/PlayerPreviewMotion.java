package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerVisualEvent;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;

import java.util.function.Consumer;

final class PlayerPreviewMotion {
    private final PlayerPreviewScene scene;
    private final Consumer<MinecraftPlayerAnimation> publish;
    private final PlayerMotionClock clock = new PlayerMotionClock();
    private long visualTick = -1;
    private long epoch = -1;
    private String useItem = "";
    private MinecraftPlayerAnimation animation;
    private long localSwing;
    private record Swing(long start, int duration, boolean offHand) {}
    private Swing pendingSwing;

    PlayerPreviewMotion(PlayerPreviewScene scene, Consumer<MinecraftPlayerAnimation> publish) {
        this.scene = scene;
        this.publish = publish;
    }

    void face(float yaw, float pitch, float bodyYaw) {
        long now = System.nanoTime();
        var look = new MinecraftPlayerAnimation.Look(now, yaw, pitch, Float.isFinite(bodyYaw) ? bodyYaw : yaw, now);
        animation = new MinecraftPlayerAnimation(0, 6, false, false, null, look);
        publish.accept(animation);
    }

    void clear() {
        epoch = visualTick = -1;
        clock.reset();
        useItem = "";
        localSwing = 0;
        animation = null;
        pendingSwing = null;
    }

    long epoch() { return epoch; }
    MinecraftPlayerAnimation animation() { return animation; }
    void cancelSwing() { pendingSwing = null; }

    void accept(PlayerVisualEvent event, boolean replaying, boolean controlled) {
        if (event.motion() != null) {
            if (controlled && !replaying) scene.motion(event);
            return;
        }
        if (event.scene() != null) {
            if (event.motionEpoch() < epoch || !event.scene().viewId().equals(scene.viewId())) return;
            if (replaying || epoch < 0) epoch = event.motionEpoch();
            long time = replaying ? event.receivedNanos() : clock.sample(event.serverTick(), event.receivedNanos(), true, controlled);
            scene.update(event.scene(), event.motionEpoch(), time, replaying ? -1 : event.connectionGeneration(), event.receivedNanos());
            return;
        }
        if ("breakStop".equals(event.action())) {
            pendingSwing = null;
            scene.stopBreaking();
            return;
        }
        if (event.pose() == null && event.look() == null && !event.swing()) return;
        if (event.pose() != null && event.serverTick() >= 0 && event.serverTick() < visualTick) return;
        long at = replaying ? event.receivedNanos() : clock.sample(event.serverTick(), event.receivedNanos(), false, controlled);
        if (event.pose() != null) {
            visualTick = Math.max(visualTick, event.serverTick());
            if (epoch >= 0 && event.motionEpoch() >= 0 && epoch != event.motionEpoch()) {
                animation = null;
                pendingSwing = null;
                publish.accept(null);
            }
            if (event.motionEpoch() >= 0) epoch = event.motionEpoch();
            scene.pose(epoch, event.sprinting(), event.flying(), event.onGround(), at);
        }
        long started = animation == null ? 0 : animation.startedNanos();
        int duration = animation == null ? 6 : animation.durationTicks();
        boolean offHand = animation != null && animation.offHand();
        MinecraftPlayerAnimation.Pose pose = event.pose() != null ? event.pose() : animation == null ? null : animation.pose();
        MinecraftPlayerAnimation.Look look = event.look() != null ? event.look() : animation == null ? null : animation.look();
        if (event.look() != null) look = new MinecraftPlayerAnimation.Look(look.receivedNanos(), look.yaw(), look.pitch(), look.bodyYaw(), at);
        MinecraftPlayerAnimation.Pose previous = animation == null ? null : animation.pose();
        if (event.pose() != null) {
            boolean changedUse = previous != null && (previous.usingItem() != pose.usingItem() || previous.useOffHand() != pose.useOffHand()
                    || !previous.useAction().equals(pose.useAction()) || !useItem.equals(event.useItem()) || pose.useTicks() < previous.useTicks());
            if (pose.sleeping() || pose.dead() || changedUse || animation != null && animation.leftHanded() != event.leftHanded()) {
                started = 0;
                pendingSwing = null;
            }
            useItem = event.useItem();
        }
        if (event.swing() && (pose == null || !pose.dead() && !pose.sleeping())) {
            boolean breaking = "breakSwing".equals(event.action());
            if (localSwing != 0 && controlled && !event.offHand() && event.receivedNanos() >= localSwing
                    && event.receivedNanos() - localSwing < 1_000_000_000L) {
                localSwing = 0;
                duration = event.durationTicks();
            } else if (started == 0 || (replaying ? animation.progressAt(at) : animation.progress()) >= 1) {
                started = at;
                duration = event.durationTicks();
                offHand = event.offHand();
                pendingSwing = null;
            } else if (animation.progressAt(at) >= .5f && pendingSwing == null) {
                long next = breaking ? Math.max(at, started + duration * 50_000_000L) : at;
                pendingSwing = new Swing(next, event.durationTicks(), event.offHand());
            }
        }
        animation = new MinecraftPlayerAnimation(started, duration, offHand, event.leftHanded(), pose, look);
        publish.accept(animation);
    }

    void swing() {
        if (animation == null) return;
        var pose = animation.pose();
        if (pose != null && (pose.dead() || pose.sleeping() || pose.usingNow() || pose.spectator())) return;
        localSwing = System.nanoTime();
        if (animation.startedNanos() != 0 && animation.progressAt(localSwing) < .5f) return;
        pendingSwing = null;
        animation = new MinecraftPlayerAnimation(localSwing, animation.durationTicks(), false, animation.leftHanded(), pose, animation.look());
        publish.accept(animation);
    }

    void advance(long now) {
        if (animation == null || pendingSwing == null) return;
        if (now < pendingSwing.start()) return;
        Swing pending = pendingSwing;
        pendingSwing = null;
        if (now - pending.start() >= pending.duration() * 50_000_000L) return;
        animation = new MinecraftPlayerAnimation(pending.start(), pending.duration(), pending.offHand(), animation.leftHanded(), animation.pose(), animation.look());
        publish.accept(animation);
    }
}
