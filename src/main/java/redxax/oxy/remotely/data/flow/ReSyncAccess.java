package redxax.oxy.remotely.data.flow;

import restudio.rescreen.platform.Async;

import java.util.function.BooleanSupplier;

public interface ReSyncAccess {
    ReSyncFlowClient current(String targetId);

    String unavailableReason(String targetId);

    Async<ReSyncFlowClient> acquire(String targetId, BooleanSupplier admission);

    final class AcquisitionFailure extends IllegalStateException {
        public enum Kind { AUTHORITY_CHANGED, UNAVAILABLE }

        private final Kind kind;

        public AcquisitionFailure(Kind kind, String message) {
            super(message);
            if (kind == null || message == null || message.isBlank() || message.length() > 512) {
                throw new IllegalArgumentException("A bounded ReSync acquisition reason is required");
            }
            this.kind = kind;
        }

        public Kind kind() { return kind; }
    }
}
