package redxax.oxy.remotely.data.playerdata;

import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rescreen.platform.Async;

import java.util.UUID;
import java.util.function.BooleanSupplier;

public interface PlayerDataSource {
    String getId();
    int getPriority();
    boolean isOnlineOnly();
    default boolean available(PlayerSnapshot roster) { return true; }
    Async<PlayerDataSnapshot> fetch(UUID uuid, String name);
    default Async<PlayerDataSnapshot> fetch(UUID uuid, String name, BooleanSupplier valid) {
        return valid.getAsBoolean() ? fetch(uuid, name) : Async.completed(null);
    }

    default Async<PlayerDataSnapshot> fetchStatistics(UUID uuid, String name, BooleanSupplier valid) {
        return isOnlineOnly() ? Async.completed(null) : fetch(uuid, name, valid);
    }

    default void invalidate(UUID player) {}
}
