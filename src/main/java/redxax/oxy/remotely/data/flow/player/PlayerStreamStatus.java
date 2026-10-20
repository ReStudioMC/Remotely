package redxax.oxy.remotely.data.flow.player;

public record PlayerStreamStatus(boolean connected, long receivedAt, long serverTick, int batchVersion, boolean visuals,
                                 boolean containers, boolean inventoryEditing, Metrics metrics, boolean diagnostics) {
    public static final PlayerStreamStatus EMPTY = new PlayerStreamStatus(false, 0, -1, 0, false, false, false, Metrics.EMPTY);

    public PlayerStreamStatus(boolean connected, long receivedAt, long serverTick, int batchVersion, boolean visuals,
                              boolean containers, boolean inventoryEditing, Metrics metrics) {
        this(connected, receivedAt, serverTick, batchVersion, visuals, containers, inventoryEditing, metrics, false);
    }

    public record Metrics(boolean available, double captureMs, double capturePeakMs, double encodeMs, double encodePeakMs,
                          long bytesPerSecond, long framesPerSecond, int subscriptions, int pendingUpdates) {
        public static final Metrics EMPTY = new Metrics(false, 0, 0, 0, 0, 0, 0, 0, 0);

        public Metrics {
            if (!Double.isFinite(captureMs) || !Double.isFinite(capturePeakMs) || !Double.isFinite(encodeMs) || !Double.isFinite(encodePeakMs)
                    || captureMs < 0 || capturePeakMs < 0 || encodeMs < 0 || encodePeakMs < 0 || bytesPerSecond < 0 || framesPerSecond < 0
                    || subscriptions < 0 || pendingUpdates < 0) throw new IllegalArgumentException("Invalid Player Stream Metrics");
        }
    }
}
