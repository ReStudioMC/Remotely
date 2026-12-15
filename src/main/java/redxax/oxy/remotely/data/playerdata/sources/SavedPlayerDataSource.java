package redxax.oxy.remotely.data.playerdata.sources;

import redxax.oxy.remotely.data.playerdata.PlayerDataSnapshot;
import redxax.oxy.remotely.data.playerdata.PlayerDataSource;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.player.PlayerDetails;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rescreen.platform.Async;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

public final class SavedPlayerDataSource implements PlayerDataSource {
    private final Supplier<PlayerSnapshot> current;
    private final Function<PlayerDetails.Request, Async<PlayerDetails.Result>> read;
    private final Map<UUID, Read> pending = new HashMap<>();

    private record Read(PlayerDetails.Request request, Async<PlayerDataSnapshot> result) {}

    public SavedPlayerDataSource(Supplier<PlayerSnapshot> current, Function<PlayerDetails.Request, Async<PlayerDetails.Result>> read) {
        this.current = current;
        this.read = read;
    }

    @Override public String getId() { return "controller-saved"; }
    @Override public int getPriority() { return 20; }
    @Override public boolean available(PlayerSnapshot roster) { return roster != null && !roster.owner().isBlank() && !roster.epoch().isBlank(); }
    @Override public boolean isOnlineOnly() { return false; }
    @Override public Async<PlayerDataSnapshot> fetch(UUID player, String name) { return fetch(player, name, () -> true); }

    @Override public void invalidate(UUID player) {
        synchronized (pending) {
            if (player == null) pending.clear();
            else pending.remove(player);
        }
    }

    @Override public Async<PlayerDataSnapshot> fetch(UUID player, String name, BooleanSupplier valid) {
        PlayerSnapshot captured = current.get();
        if (captured == null || !valid.getAsBoolean()) return Async.completed(null);
        PlayerSnapshot.Stamp expected = captured.stamp();
        if (expected.owner().isBlank() || expected.epoch().isBlank()) return Async.completed(null);
        PlayerDetails.Request request = new PlayerDetails.Request(player, name, PlayerDetails.Mode.SAVED, expected);
        return shared(request).thenApply(result -> {
            PlayerSnapshot latest = current.get();
            return valid.getAsBoolean() && latest != null && sameOwner(latest.stamp(), expected) ? result : null;
        });
    }

    private Async<PlayerDataSnapshot> shared(PlayerDetails.Request request) {
        UUID player = request.playerId();
        Read load;
        synchronized (pending) {
            Read active = pending.get(player);
            if (active != null && sameOwner(request.expected(), active.request().expected()) && request.name().equals(active.request().name())) {
                return active.result();
            }
            load = new Read(request, Async.pending());
            pending.put(player, load);
        }
        Async<PlayerDetails.Result> work = Async.supply(() -> read.apply(request)).thenCompose(value -> value);
        Async.withTimeout(work, TaskSchedulers.current(), Duration.ofSeconds(5)).whenComplete((result, failure) -> {
            if (failure != null) work.cancel();
            synchronized (pending) { pending.remove(player, load); }
            if (failure != null) load.result().fail(failure);
            else if (result == null || !player.equals(result.playerId()) || !sameOwner(result.stamp(), request.expected()) || !result.available()) load.result().complete(null);
            else load.result().complete(new PlayerDataSnapshot(player, result.data(), result.source(), getPriority(), result.statsRevision()));
        });
        return load.result();
    }

    private static boolean sameOwner(PlayerSnapshot.Stamp actual, PlayerSnapshot.Stamp expected) {
        return actual.owner().equals(expected.owner()) && actual.epoch().equals(expected.epoch()) && actual.generation().equals(expected.generation());
    }
}
