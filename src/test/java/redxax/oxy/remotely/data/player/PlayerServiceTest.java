package redxax.oxy.remotely.data.player;

import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.data.player.source.IPlayerSource;
import restudio.rebase.backend.player.PlayerSnapshot;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerServiceTest {
    @Test
    void refreshUsesStableSourceSnapshotWhenSourcesChange() {
        PlayerService service = new PlayerService();
        AtomicInteger addedRefreshes = new AtomicInteger();
        IPlayerSource added = source(addedRefreshes::incrementAndGet);
        boolean[] registered = {false};
        service.registerSource(new IPlayerSource() {
            @Override
            public void init(PlayerService context) {
            }

            @Override
            public void enable() {
            }

            @Override
            public void disable() {
            }

            @Override
            public int getPriority() {
                return 0;
            }

            @Override
            public void refresh() {
                if (!registered[0]) {
                    registered[0] = true;
                    service.registerSource(added);
                }
            }
        });

        assertDoesNotThrow(service::refreshSources);
        assertEquals(0, addedRefreshes.get());

        service.refreshSources();
        assertEquals(1, addedRefreshes.get());
        service.shutdown();
    }

    @Test
    void liveQuitOverridesStalePollUntilTheRosterDisconnects() {
        PlayerService service = new PlayerService();
        UUID id = UUID.randomUUID();
        service.applySnapshot(snapshot(id, PlayerSnapshot.Status.AVAILABLE, PlayerSnapshot.Presence.ONLINE, "1"));
        service.applyReSyncPresence(Map.of(id, new PlayerService.PresencePlayer("Player", true)), true, System.currentTimeMillis() + 15000);
        service.applyReSyncPresence(Map.of(id, new PlayerService.PresencePlayer("Player", false)), false, System.currentTimeMillis() + 15000);
        assertFalse(service.getRegistry().get(id).isOnline());

        service.applySnapshot(snapshot(id, PlayerSnapshot.Status.AVAILABLE, PlayerSnapshot.Presence.ONLINE, "2"));
        assertFalse(service.getRegistry().get(id).isOnline());

        service.applyReSyncPresence(Map.of(id, new PlayerService.PresencePlayer("Player", true)), false, System.currentTimeMillis() + 15000);
        assertTrue(service.getRegistry().get(id).isOnline());

        service.applySnapshot(snapshot(id, PlayerSnapshot.Status.STOPPED, PlayerSnapshot.Presence.OFFLINE, "3"));
        assertFalse(service.getRegistry().get(id).isOnline());

        service.applySnapshot(snapshot(id, PlayerSnapshot.Status.AVAILABLE, PlayerSnapshot.Presence.ONLINE, "4"));
        service.applyReSyncPresence(Map.of(id, new PlayerService.PresencePlayer("Player", false)), false, System.currentTimeMillis() + 15000);
        service.clearReSyncPresence();
        assertTrue(service.getRegistry().get(id).isOnline());
    }

    private static PlayerSnapshot snapshot(UUID id, PlayerSnapshot.Status status, PlayerSnapshot.Presence presence, String revision) {
        long now = System.currentTimeMillis();
        return new PlayerSnapshot("test", "test", "1", revision, now, now + 15000, new PlayerSnapshot.Availability(status, ""), true,
                List.of(new PlayerSnapshot.Player(id, "Player", presence, null, null, null, null, null)), null, Set.of());
    }

    private static IPlayerSource source(Runnable refresh) {
        return new IPlayerSource() {
            @Override
            public void init(PlayerService context) {
            }

            @Override
            public void enable() {
            }

            @Override
            public void disable() {
            }

            @Override
            public int getPriority() {
                return 0;
            }

            @Override
            public void refresh() {
                refresh.run();
            }
        };
    }
}
