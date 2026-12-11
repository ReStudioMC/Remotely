package redxax.oxy.remotely.data.playerdata;

import restudio.rebase.minecraft.player.PlayerData;

import java.util.UUID;

public record PlayerDataSnapshot(UUID uuid, PlayerData data, String source, int priority, String statisticsRevision) {
    public PlayerDataSnapshot {
        statisticsRevision = statisticsRevision == null ? "" : statisticsRevision;
    }

    public PlayerDataSnapshot(UUID uuid, PlayerData data, String source, int priority) {
        this(uuid, data, source, priority, "");
    }
}
