package redxax.oxy.remotely.data.playerdata.sources;

import redxax.oxy.remotely.util.TaskSchedulers;

import redxax.oxy.remotely.util.AsyncTools;

import redxax.oxy.remotely.DesktopRemotelyPaths;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerDataParser;
import redxax.oxy.remotely.data.playerdata.PlayerDataSnapshot;
import redxax.oxy.remotely.data.playerdata.PlayerDataSource;
import restudio.rebase.api.RebaseAPI;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.instance.Instance;
import restudio.rebase.minecraft.MinecraftWorldPaths;


import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import restudio.rescreen.platform.Async;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import java.util.stream.Stream;

public class WorldPlayerDataSource implements PlayerDataSource {
    private static final String ID = "world";

    private final Instance instance;
    private final RebaseAPI api;
    private final boolean hosted;
    private final Map<StatisticsKey, Async<PlayerData>> statisticsReads = new HashMap<>();
    private record StatisticsKey(Path world, UUID player) {}

    public WorldPlayerDataSource(Instance instance, RebaseAPI api, boolean hosted) {
        this.instance = instance;
        this.api = api;
        this.hosted = hosted;
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public int getPriority() {
        return hosted ? 10 : 40;
    }

    @Override
    public boolean available(PlayerSnapshot roster) {
        return !hosted || roster != null && roster.epoch().isBlank() && roster.availability().status() == PlayerSnapshot.Status.UNAVAILABLE;
    }

    @Override
    public boolean isOnlineOnly() {
        return false;
    }

    @Override
    public Async<PlayerDataSnapshot> fetch(UUID uuid, String name) {
        if (uuid == null || instance == null) {
            return Async.completed(null);
        }
        Path worldRoot = worldRoot();
        return loadOfflinePlayer(worldRoot, uuid.toString()).thenCompose(data -> {
            if (data == null) return Async.completed(null);
            return loadStatistics(worldRoot, uuid).thenApply(stats -> new PlayerDataSnapshot(uuid,
                    new PlayerData(data.health(), data.food(), data.saturation(), data.experienceLevel(), data.experienceProgress(),
                            data.totalExperience(), data.location(), data.gameMode(), data.flying(), data.fallFlying(), data.inventory(),
                            data.armor(), data.offhand(), data.enderChest(), data.effects(), data.attributes(), stats.statistics(), stats.flattenedStatistics(),
                            stats.lastModified(), data.onlineOnly(), data.selectedSlot(), data.absorption()), ID, getPriority()));
        });
    }

    @Override public Async<PlayerDataSnapshot> fetchStatistics(UUID uuid, String name, BooleanSupplier valid) {
        if (uuid == null || instance == null || !valid.getAsBoolean()) return Async.completed(null);
        return loadStatistics(worldRoot(), uuid).thenApply(stats -> valid.getAsBoolean() ? new PlayerDataSnapshot(uuid, stats, ID, getPriority()) : null);
    }

    @Override public void invalidate(UUID player) {
        synchronized (statisticsReads) {
            if (player == null) statisticsReads.clear();
            else statisticsReads.keySet().removeIf(key -> key.player().equals(player));
        }
    }

    private Path worldRoot() {
        return MinecraftWorldPaths.worldRoot(Path.of(instance.getPath()), instance.getServerProperties());
    }

    private Async<PlayerData> loadOfflinePlayer(Path worldRoot, String uuid) {
        return AsyncTools.supply(TaskSchedulers.current(), () -> {
            List<Path> dataDirectories = MinecraftWorldPaths.playerDataDirs(worldRoot);
            return Stream.concat(dataDirectories.stream().map(dir -> dir.resolve(uuid + ".dat")), dataDirectories.stream().map(dir -> dir.resolve(uuid + ".dat_old"))).toList();
        }).thenCompose(paths -> loadFirstPlayerData(paths, 0));
    }

    private Async<PlayerData> loadStatistics(Path world, UUID player) {
        StatisticsKey key = new StatisticsKey(world, player);
        Async<PlayerData> result;
        synchronized (statisticsReads) {
            Async<PlayerData> running = statisticsReads.get(key);
            if (running != null) return running;
            result = Async.pending();
            statisticsReads.put(key, result);
        }
        Async<PlayerData> read = AsyncTools.supply(TaskSchedulers.current(), () -> MinecraftWorldPaths.statsDirs(world).stream().map(dir -> dir.resolve(player + ".json")).toList())
                .thenCompose(this::readFirstText).thenCompose(text -> AsyncTools.supply(TaskSchedulers.current(), () ->
                        PlayerDataParser.withStatistics(PlayerData.empty(), PlayerDataParser.parseStats(text), System.currentTimeMillis())));
        Async.withTimeout(read, TaskSchedulers.current(), Duration.ofSeconds(5)).whenComplete((data, failure) -> {
            synchronized (statisticsReads) { statisticsReads.remove(key, result); }
            if (failure == null) result.complete(data);
            else result.fail(failure);
        });
        return result;
    }

    private Async<PlayerData> loadFirstPlayerData(List<Path> paths, int index) {
        if (index >= paths.size()) return Async.completed(null);
        return readBytes(paths.get(index)).exceptionally(failure -> null).thenCompose(raw -> {
            if (raw == null || raw.length == 0) return loadFirstPlayerData(paths, index + 1);
            return PlayerDataParser.parsePlayerData(raw).thenCompose(data -> data != null ? Async.completed(data) : loadFirstPlayerData(paths, index + 1));
        });
    }

    private Async<String> readFirstText(List<Path> paths) {
        Async<String> result = Async.completed(null);
        for (Path path : paths) {
            result = result.thenCompose(text -> text != null && !text.isBlank() ? Async.completed(text) : JvmAsyncBridge.fromFuture(api.readFile(path)).exceptionally(e -> null));
        }
        return result;
    }

    private Async<byte[]> readBytes(Path path) {
        ServerBackend backend = instance != null ? instance.getBackend() : null;
        String type = backend != null ? backend.getFileSystem().getMetadata("type") : null;
        if (type == null || "LOCAL".equalsIgnoreCase(type)) {
            return readLocalBytes(path);
        }
        Path cacheDir = DesktopRemotelyPaths.appDir().resolve("cache").resolve("playerdata");
        if (instance.getInstanceId() != null) {
            cacheDir = cacheDir.resolve(instance.getInstanceId());
        }
        Path finalDir = cacheDir;
        return AsyncTools.supply(TaskSchedulers.current(), () -> {
            try {
                Files.createDirectories(finalDir);
                return finalDir;
            } catch (IOException e) {
                return null;
            }
        }).thenCompose(dir -> {
            if (dir == null) return Async.completed(null);
            return JvmAsyncBridge.fromFuture(api.download(List.of(path), dir)).thenApply(v -> dir);
        }).thenCompose(dir -> {
            if (dir == null || path == null || path.getFileName() == null) return Async.completed(null);
            Path fileName = path.getFileName();
            Path localFile = dir.resolve(fileName);
            return readLocalBytes(localFile);
        }).exceptionallyCompose(ex -> JvmAsyncBridge.fromFuture(api.readFile(path)).thenApply(PlayerDataParser::decodeBinary));
    }

    private Async<byte[]> readLocalBytes(Path path) {
        return AsyncTools.supply(TaskSchedulers.current(), () -> {
            try {
                if (path == null || !Files.exists(path)) return null;
                for (int attempt = 0; attempt < 3; attempt++) {
                    long modified = Files.getLastModifiedTime(path).toMillis();
                    long size = Files.size(path);
                    if (size > PlayerDataParser.MAX_SAVED_BYTES) return null;
                    byte[] data = Files.readAllBytes(path);
                    if (modified == Files.getLastModifiedTime(path).toMillis() && size == Files.size(path)) return data;
                }
                return null;
            } catch (Exception e) {
                return null;
            }
        });
    }
}
