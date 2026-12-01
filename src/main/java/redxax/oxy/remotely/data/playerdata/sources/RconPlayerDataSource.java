package redxax.oxy.remotely.data.playerdata.sources;

import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerDataParser;
import redxax.oxy.remotely.data.playerdata.PlayerDataSnapshot;
import redxax.oxy.remotely.data.playerdata.PlayerDataSource;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.minecraft.PlayerRead;
import restudio.rescreen.platform.Async;

import java.time.Duration;
import java.util.UUID;
import java.util.Set;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public final class RconPlayerDataSource implements PlayerDataSource {
    private static final Set<String> MODES = Set.of("survival", "creative", "adventure", "spectator");
    private final Function<PlayerRead.Request, Async<PlayerRead.Result>> reader;

    public RconPlayerDataSource(Function<PlayerRead.Request, Async<PlayerRead.Result>> reader) {
        this.reader = Objects.requireNonNull(reader);
    }

    @Override public String getId() { return "rcon"; }
    @Override public int getPriority() { return 30; }
    @Override public boolean isOnlineOnly() { return true; }

    @Override
    public Async<PlayerDataSnapshot> fetch(UUID uuid, String name) {
        return fetch(uuid, name, null, () -> true);
    }

    @Override
    public Async<PlayerDataSnapshot> fetch(UUID uuid, String name, BooleanSupplier valid) {
        return fetch(uuid, name, null, valid);
    }

    public Async<PlayerDataSnapshot> fetch(UUID uuid, String name, PlayerSnapshot.Stamp expected, BooleanSupplier valid) {
        if (uuid == null || name == null || !name.matches("[A-Za-z0-9_]{1,16}")) return Async.failed(PlayerDataFailure.from("Invalid Player Identity"));
        if (valid == null || !valid.getAsBoolean()) return Async.failed(PlayerDataFailure.from("Player Data Identity Changed"));
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        PlayerRead.Request request = new PlayerRead.Request(uuid, name, PlayerRead.Kind.FULL, expected);
        Async<PlayerDataSnapshot> fetch;
        try {
            fetch = reader.apply(request).thenCompose(result -> parse(uuid, name, result, expected, valid).handle((snapshot, error) -> {
                if (error == null) return Async.completed(snapshot);
                if (result == null || !result.available() || result.aggregate().isEmpty() || !valid.getAsBoolean()) return Async.<PlayerDataSnapshot>failed(PlayerDataFailure.from(error));
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) return Async.<PlayerDataSnapshot>failed(PlayerDataFailure.from("Request Timed Out"));
                PlayerRead.Request core = new PlayerRead.Request(uuid, name, PlayerRead.Kind.CORE, expected);
                return AsyncTools.withTimeout(reader.apply(core), TaskSchedulers.current(), Duration.ofNanos(remaining))
                        .thenCompose(next -> parse(uuid, name, next, expected, valid));
            }).thenCompose(value -> value));
        } catch (RuntimeException error) {
            fetch = Async.failed(PlayerDataFailure.from(error));
        }
        return AsyncTools.withTimeout(fetch, TaskSchedulers.current(), Duration.ofNanos(Math.max(1L, deadline - System.nanoTime())))
                .handle((snapshot, error) -> {
                    if (error != null) throw PlayerDataFailure.from(error);
                    if (!valid.getAsBoolean()) throw PlayerDataFailure.from("Player Data Identity Changed");
                    return snapshot;
                });
    }

    private boolean recognized(PlayerData data) {
        return data != null && (Double.isFinite(data.health()) && data.health() >= 0 || data.food() >= 0 || data.experienceLevel() >= 0 || data.totalExperience() >= 0
                || data.selectedSlot() >= 0 || data.location() != null && Double.isFinite(data.location().x()) && Double.isFinite(data.location().y()) && Double.isFinite(data.location().z())
                || data.gameMode() != null && MODES.contains(data.gameMode())
                || !data.inventory().isEmpty() || !data.armor().isEmpty() || !data.offhand().isEmpty() || !data.enderChest().items().isEmpty() || !data.effects().isEmpty() || !data.attributes().isEmpty());
    }

    private Async<PlayerDataSnapshot> parse(UUID uuid, String name, PlayerRead.Result result, PlayerSnapshot.Stamp expected, BooleanSupplier valid) {
        if (!valid.getAsBoolean()) return Async.failed(PlayerDataFailure.from("Player Data Identity Changed"));
        if (result == null) return Async.failed(PlayerDataFailure.from("RCON Is Unavailable"));
        if (!result.available()) return Async.failed(PlayerDataFailure.from(result));
        if (!uuid.equals(result.playerId()) || !name.equals(result.name())
                || expected != null && (!expected.epoch().equals(result.epoch()) || !expected.generation().equals(result.generation())))
            return Async.failed(PlayerDataFailure.from("Player Data Identity Changed"));
        return AsyncTools.supply(TaskSchedulers.current(), () -> {
            if (!valid.getAsBoolean()) throw PlayerDataFailure.from("Player Data Identity Changed");
            boolean aggregate = !result.aggregate().isEmpty();
            PlayerData data = aggregate ? PlayerDataParser.parsePlayerDataFromSnbt(result.aggregate()) : PlayerDataParser.parsePlayerDataFromFields(result.fields(), true);
            if (!recognized(data)) throw PlayerDataFailure.from("Player Data Parse Failed");
            data = new PlayerData(data.health(), data.food(), data.saturation(), data.experienceLevel(), data.experienceProgress(), data.totalExperience(), data.location(), data.gameMode(),
                    data.flying(), data.fallFlying(), data.inventory(), data.armor(), data.offhand(), data.enderChest(), data.effects(), data.attributes(), data.statistics(),
                    PlayerDataParser.flattenStats(data.statistics()), result.observedAt(), true, data.selectedSlot(), data.absorption());
            if (!valid.getAsBoolean()) throw PlayerDataFailure.from("Player Data Identity Changed");
            return new PlayerDataSnapshot(uuid, data, aggregate ? "rcon" : "rcon-core", getPriority());
        });
    }
}
