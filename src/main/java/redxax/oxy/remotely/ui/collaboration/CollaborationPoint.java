package redxax.oxy.remotely.ui.collaboration;

public class CollaborationPoint {
    private static final double RESPONSE = 38;
    public double x;
    public double y;
    private double targetX;
    private double targetY;
    private double velocityX;
    private double velocityY;
    private double motionX;
    private double motionY;
    private double age;
    private double interval = 0.035;
    private double lead;
    private long sampledAt;
    private boolean initialized;

    public void target(double x, double y) {
        target(x, y, 0);
    }

    public void target(double x, double y, long sampledAt) {
        if (!Double.isFinite(x) || !Double.isFinite(y)) return;
        if (!initialized) {
            start(x, y);
            this.sampledAt = sampledAt;
            return;
        }
        if (targetX == x && targetY == y) {
            if (sampledAt > this.sampledAt) {
                this.sampledAt = sampledAt;
                motionX = 0;
                motionY = 0;
            }
            return;
        }
        double seconds = sampledAt > this.sampledAt && this.sampledAt > 0 ? (sampledAt - this.sampledAt) / 1000.0 : age;
        double dx = x - targetX;
        double dy = y - targetY;
        double distance = Math.hypot(dx, dy);
        if (seconds >= 0.008 && seconds <= 0.25) {
            interval += (Math.clamp(seconds, 0.016, 0.1) - interval) * 0.25;
            double speed = Math.hypot(dx / seconds, dy / seconds);
            double scale = speed > 2500 ? 2500 / speed : 1;
            double nextX = dx / seconds * scale;
            double nextY = dy / seconds * scale;
            if (nextX * motionX + nextY * motionY <= 0) { motionX = 0; motionY = 0; }
            motionX += (nextX - motionX) * 0.5;
            motionY += (nextY - motionY) * 0.5;
            double motion = Math.hypot(motionX, motionY);
            lead = motion > 0 ? Math.min(Math.min(interval * 0.5, 0.035), Math.min(18, distance * 0.25) / motion) : 0;
        } else if (seconds > 0.25) {
            motionX = 0;
            motionY = 0;
            lead = 0;
        }
        age = 0;
        this.sampledAt = Math.max(this.sampledAt, sampledAt);
        targetX = x;
        targetY = y;
    }

    public void start(double x, double y) {
        if (!Double.isFinite(x) || !Double.isFinite(y)) return;
        this.x = x;
        this.y = y;
        targetX = x;
        targetY = y;
        velocityX = 0;
        velocityY = 0;
        motionX = 0;
        motionY = 0;
        age = 1;
        interval = 0.035;
        lead = 0;
        sampledAt = 0;
        initialized = true;
    }

    public void translate(double dx, double dy) {
        if (!initialized || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(x) || !Double.isFinite(y)
                || !Double.isFinite(targetX) || !Double.isFinite(targetY) || !Double.isFinite(x + dx) || !Double.isFinite(y + dy)
                || !Double.isFinite(targetX + dx) || !Double.isFinite(targetY + dy)) return;
        x += dx;
        y += dy;
        targetX += dx;
        targetY += dy;
    }

    public void update(float delta) {
        if (!Float.isFinite(delta)) return;
        double seconds = Math.max(0.0F, delta);
        age = Math.min(1, age + seconds);
        seconds = Math.min(0.25, seconds);
        double prediction = lead * Math.clamp((0.1 - age) / 0.1, 0, 1);
        double goalX = targetX + motionX * prediction;
        double goalY = targetY + motionY * prediction;
        double dx = x - goalX;
        double dy = y - goalY;
        double bendX = velocityX + RESPONSE * dx;
        double bendY = velocityY + RESPONSE * dy;
        double decay = Math.exp(-RESPONSE * seconds);
        x = goalX + (dx + bendX * seconds) * decay;
        y = goalY + (dy + bendY * seconds) * decay;
        velocityX = (velocityX - RESPONSE * bendX * seconds) * decay;
        velocityY = (velocityY - RESPONSE * bendY * seconds) * decay;
        if (age >= 0.1 && Math.hypot(targetX - x, targetY - y) < 0.05 && Math.hypot(velocityX, velocityY) < 0.5) {
            x = targetX;
            y = targetY;
            velocityX = 0;
            velocityY = 0;
        }
    }

    public boolean settled() { return x == targetX && y == targetY && velocityX == 0 && velocityY == 0 && (motionX == 0 && motionY == 0 || age >= 0.1); }
    public boolean initialized() { return initialized; }
}
