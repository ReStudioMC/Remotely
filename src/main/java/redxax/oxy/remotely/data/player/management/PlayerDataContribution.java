package redxax.oxy.remotely.data.player.management;

import restudio.rebase.minecraft.player.PlayerData;

import java.util.Set;

public record PlayerDataContribution(PlayerData data, Set<PlayerSection> sections, String source, long updatedAt, long connectionGeneration, long revision, long inventoryRevision) {
    public PlayerDataContribution(PlayerData data, Set<PlayerSection> sections, String source, long updatedAt, long connectionGeneration, long revision) {
        this(data, sections, source, updatedAt, connectionGeneration, revision, -1L);
    }
}
