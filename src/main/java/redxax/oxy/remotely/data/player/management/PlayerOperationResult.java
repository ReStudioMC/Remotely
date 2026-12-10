package redxax.oxy.remotely.data.player.management;

import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.backend.player.PlayerActionResult;

public record PlayerOperationResult(String operationId, boolean success, String reason, long revision, PlayerData authoritativeData, PlayerActionResult.Outcome outcome) {
    public PlayerOperationResult(String operationId, boolean success, String reason, long revision, PlayerData authoritativeData) {
        this(operationId, success, reason, revision, authoritativeData, success ? PlayerActionResult.Outcome.CONFIRMED : PlayerActionResult.Outcome.FAILED);
    }
    public static PlayerOperationResult failed(String operationId, String reason) {
        return new PlayerOperationResult(operationId, false, reason, 0L, null);
    }

    public static PlayerOperationResult unavailable(String operationId, String reason) {
        return new PlayerOperationResult(operationId, false, reason, 0L, null, PlayerActionResult.Outcome.UNAVAILABLE);
    }

    public static PlayerOperationResult unknown(String operationId, String reason) {
        return new PlayerOperationResult(operationId, false, reason, 0L, null, PlayerActionResult.Outcome.UNKNOWN);
    }
}
