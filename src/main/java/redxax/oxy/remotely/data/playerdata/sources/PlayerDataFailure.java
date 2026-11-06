package redxax.oxy.remotely.data.playerdata.sources;

import restudio.rebase.minecraft.PlayerRead;
import java.util.Locale;

public final class PlayerDataFailure extends IllegalStateException {
    public enum Reason { DISABLED, PASSWORD, STALE, TIMEOUT, OFFLINE, INVALID, UNAVAILABLE }

    private final Reason reason;

    public PlayerDataFailure(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() { return reason; }

    public static PlayerDataFailure from(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof PlayerDataFailure failure) return failure;
        }
        return from(error == null ? null : error.getMessage());
    }

    public static PlayerDataFailure from(PlayerRead.Result result) {
        return switch (result.reason()) {
            case RCON_DISABLED -> new PlayerDataFailure(Reason.DISABLED, "RCON Is Disabled");
            case RCON_PASSWORD_MISSING -> new PlayerDataFailure(Reason.PASSWORD, "RCON Password Is Missing");
            case OWNER_CHANGED, EPOCH_CHANGED, GENERATION_CHANGED, PROCESS_CHANGED, PLAYER_CHANGED, STAMP_REQUIRED ->
                    new PlayerDataFailure(Reason.STALE, "Player List Changed Or Is Out Of Date");
            case DATA_UNCONFIRMED -> new PlayerDataFailure(Reason.INVALID, result.reason().message());
            default -> from(result.failure());
        };
    }

    public static PlayerDataFailure from(String message) {
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (text.contains("password")) return new PlayerDataFailure(Reason.PASSWORD, "RCON Password Is Missing");
        if (text.contains("disabled")) return new PlayerDataFailure(Reason.DISABLED, "RCON Is Disabled");
        if (text.contains("stamp") || text.contains("generation") || text.contains("identity") || text.contains("owner") || text.contains("process") || text.contains("state is unavailable"))
            return new PlayerDataFailure(Reason.STALE, "Player List Changed Or Is Out Of Date");
        if (text.contains("timed out") || text.contains("timeout")) return new PlayerDataFailure(Reason.TIMEOUT, "Request Timed Out");
        if (text.contains("not online") || text.contains("offline")) return new PlayerDataFailure(Reason.OFFLINE, "Player Is Offline");
        if (text.contains("parse") || text.contains("invalid") || text.contains("confirmed")) return new PlayerDataFailure(Reason.INVALID, "Player Data Could Not Be Read");
        return new PlayerDataFailure(Reason.UNAVAILABLE, "Player Data Is Unavailable");
    }
}
