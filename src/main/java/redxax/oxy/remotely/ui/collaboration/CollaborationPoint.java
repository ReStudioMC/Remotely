package redxax.oxy.remotely.ui.collaboration;

public class CollaborationPoint {
    private static final double SPEED = 22.0;
    public double x;
    public double y;
    private double targetX;
    private double targetY;
    private boolean initialized;

    public void target(double x, double y) {
        if (!initialized) {
            this.x = x;
            this.y = y;
            initialized = true;
        }
        targetX = x;
        targetY = y;
    }

    public void start(double x, double y) {
        this.x = x;
        this.y = y;
        targetX = x;
        targetY = y;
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
        double factor = 1.0 - Math.exp(-SPEED * Math.max(0.0F, delta));
        x += (targetX - x) * factor;
        y += (targetY - y) * factor;
        if (Math.abs(targetX - x) < 0.05 && Math.abs(targetY - y) < 0.05) {
            x = targetX;
            y = targetY;
        }
    }

    public boolean settled() { return x == targetX && y == targetY; }
    public boolean initialized() { return initialized; }
}
