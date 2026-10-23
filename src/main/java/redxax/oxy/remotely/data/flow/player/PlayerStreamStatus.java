package redxax.oxy.remotely.data.flow.player;

public record PlayerStreamStatus(boolean connected, long receivedAt, long serverTick, int batchVersion, boolean visuals,
                                 boolean containers, boolean inventoryEditing, Metrics metrics, boolean diagnostics, Freshness freshness) {
    public static final PlayerStreamStatus EMPTY = new PlayerStreamStatus(false, 0, -1, 0, false, false, false, Metrics.EMPTY);

    public PlayerStreamStatus(boolean connected, long receivedAt, long serverTick, int batchVersion, boolean visuals,
                              boolean containers, boolean inventoryEditing, Metrics metrics) {
        this(connected, receivedAt, serverTick, batchVersion, visuals, containers, inventoryEditing, metrics, false, Freshness.EMPTY);
    }

    public PlayerStreamStatus(boolean connected, long receivedAt, long serverTick, int batchVersion, boolean visuals,
                              boolean containers, boolean inventoryEditing, Metrics metrics, boolean diagnostics) {
        this(connected, receivedAt, serverTick, batchVersion, visuals, containers, inventoryEditing, metrics, diagnostics, Freshness.EMPTY);
    }

    public record Freshness(String streamId, String sequence, long sampledAt, long observedNanos, long ageAtObservation,
                            long clockNanos, long uncertainty, long rttMillis, long offsetMillis, long rejectedBatches,
                            int pendingResync, int queuedFrames, int queuedCallbacks) {
        public static final Freshness EMPTY = new Freshness("", "", 0, 0, -1, 0, -1, 0, 0, 0, 0, 0, 0);

        public boolean clockKnown(long now) {
            return clockNanos > 0 && now >= clockNanos && now - clockNanos < 30_000_000_000L && uncertainty >= 0;
        }

        public long sourceAge(long now) {
            return ageAtObservation < 0 || observedNanos <= 0 ? -1 : Math.max(0, ageAtObservation + Math.max(0, now - observedNanos) / 1_000_000L);
        }

        public long clockUncertainty(long now) {
            return clockKnown(now) ? uncertainty + Math.max(0, now - clockNanos) / 1_000_000_000L : -1;
        }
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
