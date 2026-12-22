package redxax.oxy.remotely.ui.widgets.management;

final class PlayerMotionClock {
    private static final long TICK = SceneActors.CONTROL_TICK;
    private static final long MAX_DRIFT = 1_500_000L;
    private long anchor = -1;
    private long time;
    private long correction;
    private long lastScene = -1, bufferUntil;
    private boolean control;

    void reset() {
        anchor = -1;
    }

    long sample(long tick, long received, boolean scene, boolean controlled) {
        long target = received + (controlled ? TICK + 18_000_000L : 2 * TICK + 35_000_000L);
        if (tick < 0) return target;
        if (anchor < 0 || controlled && scene && lastScene < 0 || control != controlled || tick > anchor + 8) {
            anchor = tick;
            control = controlled;
            correction = 0;
            lastScene = scene ? tick : -1;
            bufferUntil = 0;
            time = target;
            return time;
        }
        if (scene && tick > lastScene) {
            if (controlled && lastScene >= 0 && tick >= lastScene + 2 && tick <= lastScene + 4) bufferUntil = tick + 40;
            lastScene = tick;
        }
        boolean buffering = controlled && tick < bufferUntil;
        if (buffering) target += TICK;
        long delta = tick - anchor;
        long estimate = time + delta * TICK;
        if (delta <= 0) return estimate;
        estimate += correction;
        if (!scene && delta <= (controlled ? 5 : 2)) return estimate;
        long error = target - estimate;
        anchor = tick;
        if (Math.abs(error) > 5 * TICK) {
            time = Math.max(time + TICK / 2, target);
            correction = 0;
        } else {
            time = estimate;
            long limit = delta * (buffering ? 4_000_000L : MAX_DRIFT);
            correction = Math.clamp(error / 10, -limit, limit);
        }
        return time;
    }
}
