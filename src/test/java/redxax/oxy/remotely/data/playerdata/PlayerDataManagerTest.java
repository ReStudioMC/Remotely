package redxax.oxy.remotely.data.playerdata;

import restudio.rebase.minecraft.player.PlayerData;

import org.junit.jupiter.api.Test;
import restudio.rescreen.platform.Async;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.platform.jvm.JvmAsyncBridge;

import java.util.UUID;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;

class PlayerDataManagerTest {
    @Test
    void concurrentRefreshesShareOneFlightAndAtomicProvenance() {
        PlayerDataManager manager = new PlayerDataManager();
        AtomicInteger fetches = new AtomicInteger();
        CompletableFuture<PlayerDataSnapshot> sourceFuture = new CompletableFuture<>();
        manager.registerSource(new PlayerDataSource() {
            @Override
            public String getId() {
                return "test";
            }

            @Override
            public int getPriority() {
                return 100;
            }

            @Override
            public boolean isOnlineOnly() {
                return false;
            }

            @Override
            public Async<PlayerDataSnapshot> fetch(UUID uuid, String name) {
                fetches.incrementAndGet();
                return JvmAsyncBridge.fromFuture(sourceFuture);
            }
        });
        UUID playerId = UUID.randomUUID();

        Async<PlayerData> first = manager.refreshIfDue(playerId, "Player", false, 0L);
        Async<PlayerData> second = manager.refreshIfDue(playerId, "Player", false, 0L);

        assertSame(first, second);
        PlayerData data = PlayerData.empty();
        data = new PlayerData(20, data.food(), data.saturation(), data.experienceLevel(), data.experienceProgress(), data.totalExperience(), data.location(), data.gameMode(), data.flying(),
                data.fallFlying(), data.inventory(), data.armor(), data.offhand(), data.enderChest(), data.effects(), data.attributes(), data.statistics(), data.flattenedStatistics(), data.lastModified(), data.onlineOnly());
        sourceFuture.complete(new PlayerDataSnapshot(playerId, data, "test", 100));
        first.join();
        assertEquals(1, fetches.get());
        assertEquals("test", manager.getSource(playerId));
    }
    @Test
    void oldReadsCannotRepopulateAfterIdentityChangeOrClear() {
        PlayerDataManager manager = new PlayerDataManager();
        UUID player = UUID.randomUUID();
        AtomicInteger fetches = new AtomicInteger();
        List<CompletableFuture<PlayerDataSnapshot>> reads = List.of(new CompletableFuture<>(), new CompletableFuture<>(), new CompletableFuture<>());
        manager.registerSource(new PlayerDataSource() {
            @Override public String getId() { return "test"; }
            @Override public int getPriority() { return 100; }
            @Override public boolean isOnlineOnly() { return false; }
            @Override public Async<PlayerDataSnapshot> fetch(UUID uuid, String name) { return JvmAsyncBridge.fromFuture(reads.get(fetches.getAndIncrement())); }
        });
        manager.admit(new PlayerSnapshot("server", "epoch", "1", "0", 0, 0, new PlayerSnapshot.Availability(PlayerSnapshot.Status.UNAVAILABLE, ""), false, List.of(), PlayerHistory.Coverage.unknown(), Set.of()));
        manager.refreshIfDue(player, "Player", false, 0L);
        manager.admit(new PlayerSnapshot("server", "epoch", "2", "0", 0, 0, new PlayerSnapshot.Availability(PlayerSnapshot.Status.UNAVAILABLE, ""), false, List.of(), PlayerHistory.Coverage.unknown(), Set.of()));
        manager.refreshIfDue(player, "Player", false, 0L);
        manager.clear(player);
        Async<PlayerData> current = manager.refreshIfDue(player, "Player", false, 0L);
        PlayerData empty = PlayerData.empty();
        PlayerData data = new PlayerData(20, empty.food(), empty.saturation(), empty.experienceLevel(), empty.experienceProgress(), empty.totalExperience(), empty.location(), empty.gameMode(), empty.flying(),
                empty.fallFlying(), empty.inventory(), empty.armor(), empty.offhand(), empty.enderChest(), empty.effects(), empty.attributes(), empty.statistics(), empty.flattenedStatistics(), empty.lastModified(), empty.onlineOnly());
        reads.get(0).complete(new PlayerDataSnapshot(player, data, "old-generation", 100));
        reads.get(1).complete(new PlayerDataSnapshot(player, data, "before-clear", 100));
        assertNull(manager.getSource(player));
        assertSame(current, manager.refreshIfDue(player, "Player", false, 0L));
        reads.get(2).complete(new PlayerDataSnapshot(player, data, "current", 100));
        current.join();
        assertEquals("current", manager.getSource(player));
        assertSame(data, manager.get(player, "Player", false).join());
        assertEquals(3, fetches.get());
    }

}
