package redxax.oxy.remotely.data.player;

import redxax.oxy.remotely.data.managed.PlayerSession;

import java.util.List;
import java.util.UUID;
import restudio.rescreen.platform.Async;

public interface IPlayerHistoryProvider {
    void initialize();
    void shutdown();
    default void refresh() {}
    Async<List<PlayerSession>> getSessions(UUID uuid);
    default Async<Snapshot> snapshot(UUID uuid) { return getSessions(uuid).thenApply(sessions -> new Snapshot(null, sessions)); }
    record Snapshot(Object stamp, List<PlayerSession> sessions) {}
    default Async<Storage> storage() { return Async.completed(new Storage(-1, false)); }
    record Storage(long bytes, boolean complete) {}
    default void streaming(boolean value) {}
}
