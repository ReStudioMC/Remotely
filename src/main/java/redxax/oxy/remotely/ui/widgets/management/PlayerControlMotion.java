package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.ui.widgets.management.SceneActors.Position;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rescreen.debug.DiagnosticRecorder;
import restudio.rescreen.debug.DiagnosticRecorder.Row;
import restudio.resync.protocol.PlayerControl;

import static redxax.oxy.remotely.ui.widgets.management.SceneActors.CONTROL_TICK;

final class PlayerControlMotion {
    private static final double DRAG = .98;
    private static final double GRAVITY = .08;
    private static final double TERMINAL = GRAVITY * DRAG / (1 - DRAG);
    private static final int DIRECTIONS = PlayerControl.FORWARD | PlayerControl.BACK | PlayerControl.LEFT | PlayerControl.RIGHT;
    private final MinecraftScene scene;
    PlayerTerrain terrain;
    private long tick, received, changed, adapted;
    private double offset, interval, pace, drift;
    private float x, y, z, vx, vy, vz, leadX, leadZ;
    private float lastX, lastY, lastZ;
    private float verticalSpeed, takeoffX, takeoffY, takeoffZ;
    private boolean ballistic, cruising;
    private int keys;
    private boolean direct, blocked, grounded, repeated;

    PlayerControlMotion(MinecraftScene scene) { this.scene = scene; }

    void start(Position player, boolean grounded) {
        x = lastX = player.x;
        y = lastY = player.y;
        z = lastZ = player.z;
        this.grounded = grounded;
        tick = -1;
        offset = drift = 0;
        interval = pace = CONTROL_TICK;
        repeated = ballistic = cruising = false;
        verticalSpeed = 0;
        takeoffY = Float.NaN;
        changed = 0;
        vx = vy = vz = leadX = leadZ = 0;
        keys = 0;
        direct = blocked = false;
    }

    void input(int buttons, long now) {
        if (((buttons ^ keys) & DIRECTIONS) != 0) changed = now;
        keys = buttons;
    }

    void sample(long step, long now, float nx, float ny, float nz, boolean onGround, boolean collision, long input) {
        boolean immediate = input >= 0;
        if (step <= tick || direct && !immediate && now - received < 350_000_000L) return;
        long span = step - tick;
        var recording = DiagnosticRecorder.current();
        float dx = nx - x, dy = ny - y, dz = nz - z;
        boolean stride = grounded && onGround && (keys & DIRECTIONS) != 0 && vx * vx + vz * vz > .0001f;
        boolean airborne = !grounded && !onGround && ballistic && Math.abs(verticalSpeed) > .01f;
        if (span == 1 && tick >= 0 && direct == immediate && !collision && !blocked && dx == 0 && dy == 0 && dz == 0
                && (stride && now - received < 2 * interval || airborne && now - received < 4 * interval)) {
            if (recording != null) recording.count(Row.CAMERA, "repeatedPositions");
            repeated = true;
            return;
        }
        if (recording != null) {
            recording.count(Row.CAMERA, immediate ? "controlUpdates" : "sceneUpdates");
            if (tick >= 0) {
                recording.sample(Row.CAMERA, "positionGapMs", (now - received) / 1e6);
                recording.sample(Row.CAMERA, "positionTicks", span);
            }
            recording.sample(Row.CAMERA, "positionQueueMs", (System.nanoTime() - now) / 1e6);
        }
        repeated = false;
        boolean descent = ballistic && verticalSpeed < 0 && dy <= 0 && span <= 8 && dy >= -4 * span;
        cruising = ballistic && !onGround && Math.abs(vy - dy / span) < .005f;
        ballistic = false;
        if (grounded && !onGround && dy > 0) {
            takeoffX = x;
            takeoffY = y;
            takeoffZ = z;
        } else if (onGround || ny < takeoffY) takeoffY = Float.NaN;
        if (tick >= 0 && span <= 8 && now - received < 1_000_000_000L && dx * dx + dz * dz + (descent ? 0 : dy * dy) < 9) {
            vx = dx / span;
            vy = dy / span;
            verticalSpeed = vy;
            if (!onGround && dy != 0 && Math.abs(vy) < 4) {
                if (span > 1 && grounded && dy > 0) {
                    double rise = 0, speed = .42;
                    for (int i = 0; i < span; i++) {
                        rise += speed;
                        if (Math.abs(dy - rise) < .01) {
                            verticalSpeed = (float) speed;
                            break;
                        }
                        speed = (speed - GRAVITY) * DRAG;
                    }
                } else if (span > 1 && !grounded) {
                    double decay = Math.pow(DRAG, span);
                    verticalSpeed = (float) ((dy + TERMINAL * span) * (1 - DRAG) * decay / (DRAG * (1 - decay)) - TERMINAL);
                }
                ballistic = true;
            }
            vz = dz / span;
            offset += (now - received) / pace - span;
        } else {
            vx = vy = vz = 0;
            adapted = step;
            offset = drift = 0;
            interval = pace = CONTROL_TICK;
        }
        received = now;
        tick = step;
        direct = immediate;
        x = nx;
        y = ny;
        z = nz;
        grounded = onGround;
        blocked = collision;
    }

    boolean grounded() { return grounded; }

    private float sampleAge(long now) {
        if (tick < 0) return 0;
        if (tick > adapted) {
            offset = Math.clamp(offset, -1, 4);
            double error = Math.clamp(offset, -1, 1.5);
            long span = Math.min(tick - adapted, 3);
            drift += (error - drift) * (Math.abs(error) > .8 ? 1 : span * .25);
            interval = Math.clamp(interval + drift * span * .013 * CONTROL_TICK, CONTROL_TICK, 2 * CONTROL_TICK);
            pace = interval / (1 - .18 * drift);
            adapted = tick;
        }
        return (float) (offset + (now - received) / pace);
    }

    boolean advance(Position player, long now, float seconds, float yaw, boolean walking) {
        float px = player.x, py = player.y, pz = player.z;
        float age = sampleAge(now);
        boolean moving = walking && (keys & DIRECTIONS) != 0;
        float horizon = moving && !blocked ? 6 : Math.clamp((float) (offset + (changed - received) / pace), 1, 6);
        if (repeated) {
            double elapsed = (now - received) / interval;
            horizon = Math.min(horizon, (float) (offset + 2.25 * interval / pace));
            horizon *= (float) Math.clamp((5 - elapsed) / 2.75, 0, 1);
            if (elapsed >= 5) vx = vz = 0;
        }
        if (!moving && now - received > 500_000_000L) horizon *= Math.clamp((1_000_000_000L - (now - received)) / 500_000_000f, 0, 1);
        float ahead = Math.clamp(age, -1, horizon);
        float speed = Math.max(Math.abs(vx), Math.abs(vz));
        if (speed * ahead > 1.5f) ahead = 1.5f / speed;
        float tx = x + vx * ahead, tz = z + vz * ahead;
        float ty = vertical(age, walking, tx, tz);
        if (walking && ballistic && !Float.isNaN(takeoffY) && ty > lastY) {
            float rise = Math.max(.42f, verticalSpeed);
            ty = Math.min(ty, lastY + rise * (float) (seconds * 1e9 / pace));
        }
        float localX = 0, localZ = 0;
        if (moving && grounded && !blocked && (now - changed < 220_000_000L || vx * vx + vz * vz > .0001f)) {
            int forward = axis(PlayerControl.FORWARD, PlayerControl.BACK);
            int side = axis(PlayerControl.LEFT, PlayerControl.RIGHT);
            double angle = Math.toRadians(yaw);
            float lead = (keys & PlayerControl.SNEAK) != 0 ? .05f : .16f;
            if (forward != 0 && side != 0) lead *= .70710677f;
            localX = lead * (float) (side * Math.cos(angle) - forward * Math.sin(angle));
            localZ = lead * (float) (forward * Math.cos(angle) + side * Math.sin(angle));
        }
        float turn = 1 - (float) Math.exp(-10 * seconds);
        leadX = approach(leadX, localX, turn);
        leadZ = approach(leadZ, localZ, turn);
        tx += leadX;
        tz += leadZ;
        if (walking) {
            int bx = (int) Math.floor(x), by = (int) Math.floor(y + 1.5f), bz = (int) Math.floor(z);
            if (tx > bx + .7f && wall(bx + 1, by, bz)) tx = Math.min(tx, Math.max(x, bx + .7f));
            if (tx < bx + .3f && wall(bx - 1, by, bz)) tx = Math.max(tx, Math.min(x, bx + .3f));
            if (tz > bz + .7f && wall(bx, by, bz + 1)) tz = Math.min(tz, Math.max(z, bz + .7f));
            if (tz < bz + .3f && wall(bx, by, bz - 1)) tz = Math.max(tz, Math.min(z, bz + .3f));
        }
        if (Math.abs(px - x) + Math.abs(pz - z) + (ballistic ? 0 : Math.abs(py - y)) > 5) {
            player.x = tx = x;
            player.y = ty = y;
            player.z = tz = z;
        } else if (seconds > 0) {
            float rate = 32 * seconds;
            float follow = (float) -Math.expm1(-rate);
            float ramp = 1 - follow / rate;
            player.x = follow(px, lastX, tx, follow, ramp);
            player.z = follow(pz, lastZ, tz, follow, ramp);
            player.y = follow(py, lastY, ty, follow, ramp);
        }
        var recording = DiagnosticRecorder.current();
        if (recording != null && moving && seconds > 0) {
            float dx = player.x - px, dz = player.z - pz;
            recording.sample(Row.CAMERA, "walkBlocksPerSecond", Math.hypot(dx, dz) / seconds);
            recording.sample(Row.CAMERA, "motionAgeTicks", age);
            recording.sample(Row.CAMERA, "estimatedTickMs", interval / 1e6);
            if (blocked) recording.count(Row.CAMERA, "collisionFrames");
            else if (dx == 0 && dz == 0) recording.count(Row.CAMERA, "stillFrames");
            else if (dx * vx + dz * vz < 0) recording.count(Row.CAMERA, "opposingFrames");
        }
        lastX = tx;
        lastY = ty;
        lastZ = tz;
        return player.x != px || player.y != py || player.z != pz;
    }

    private float vertical(float age, boolean walking, float tx, float tz) {
        if (grounded) return y;
        if (!ballistic) return y;
        float time = Math.clamp(age, -1, walking || cruising ? 4 : 1.5f);
        if (!walking) return y + vy * time;
        float velocity = verticalSpeed;
        float predicted = y;
        if (time < 0) return y + velocity * time;
        while (time > 0) {
            velocity = (float) ((velocity - GRAVITY) * DRAG);
            predicted += velocity * Math.min(1, time);
            time--;
        }
        if (predicted < y) {
            if (predicted < takeoffY && Math.abs(tx - takeoffX) < .3f && Math.abs(tz - takeoffZ) < .3f) predicted = takeoffY;
            int bx = (int) Math.floor(tx), bz = (int) Math.floor(tz);
            for (int floor = (int) Math.floor(y); floor > predicted; floor--) {
                if (solid(bx, floor - 1, bz)) return floor;
            }
        } else if (predicted > y) {
            int bx = (int) Math.floor(tx), bz = (int) Math.floor(tz);
            for (int roof = (int) Math.ceil(y + 1.8f); roof < predicted + 1.8f; roof++) {
                if (solid(bx, roof, bz)) return roof - 1.8f;
            }
        }
        return predicted;
    }

    private boolean wall(int x, int head, int z) {
        return solid(x, head, z) || grounded && solid(x, (int) Math.floor(y + .6f), z);
    }

    private boolean solid(int x, int y, int z) {
        if (terrain != null && terrain.solid(x, y, z)) return true;
        var node = scene.terrainAt(x, y, z);
        return node != null && node.content() instanceof MinecraftScene.Block block && PlayerBlockPreview.cube(block.state());
    }

    private static float follow(float value, float previous, float target, float fraction, float ramp) {
        if (previous == target && Math.abs(value - target) < .0001f) return target;
        return value + (previous - value) * fraction + (target - previous) * ramp;
    }

    private static float approach(float value, float target, float fraction) {
        return Math.abs(value - target) < .0001f ? target : value + (target - value) * fraction;
    }

    private int axis(int positive, int negative) {
        return ((keys & positive) == 0 ? 0 : 1) - ((keys & negative) == 0 ? 0 : 1);
    }
}
