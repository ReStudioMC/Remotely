package redxax.oxy.remotely.data.player.source;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import redxax.oxy.remotely.data.managed.BanEntry;
import redxax.oxy.remotely.data.managed.IpBanEntry;
import redxax.oxy.remotely.data.managed.OpEntry;
import redxax.oxy.remotely.data.managed.UserCacheEntry;
import redxax.oxy.remotely.data.managed.WhitelistEntry;
import redxax.oxy.remotely.data.player.PlayerService;
import redxax.oxy.remotely.data.player.PlayerUpdateBatch;
import redxax.oxy.remotely.data.player.model.BanInfo;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.api.RebaseAPI;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;

import java.io.StringReader;
import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

public class StandardFileSource implements IPlayerSource {
    private static final Duration RETRY_DELAY = Duration.ofMillis(250L);

    private final RebaseAPI api;
    private final Path instancePath;
    private final Gson gson = new GsonBuilder().setLenient().create();
    private final WatchedFile<OpEntry> opsFile;
    private final WatchedFile<BanEntry> bannedPlayersFile;
    private final WatchedFile<IpBanEntry> bannedIpsFile;
    private final WatchedFile<WhitelistEntry> whitelistFile;
    private final WatchedFile<UserCacheEntry> usercacheFile;
    private final List<WatchedFile<?>> watchedFiles;
    private PlayerService service;
    private volatile boolean enabled;
    private boolean enabling;
    private long listingGeneration;
    private volatile BiConsumer<String, String> contentListener;

    public void onContent(BiConsumer<String, String> listener) {
        contentListener = listener;
    }

    public StandardFileSource(Instance instance, RebaseAPI api) {
        this.api = api;
        instancePath = Path.of(instance.getPath());
        opsFile = new WatchedFile<>("ops.json", instancePath.resolve("ops.json"), new TypeToken<List<OpEntry>>() { }.getType(), this::processOps);
        bannedPlayersFile = new WatchedFile<>("banned-players.json", instancePath.resolve("banned-players.json"),
                new TypeToken<List<BanEntry>>() { }.getType(), this::processBans);
        bannedIpsFile = new WatchedFile<>("banned-ips.json", instancePath.resolve("banned-ips.json"),
                new TypeToken<List<IpBanEntry>>() { }.getType(), this::processIpBans);
        whitelistFile = new WatchedFile<>("whitelist.json", instancePath.resolve("whitelist.json"),
                new TypeToken<List<WhitelistEntry>>() { }.getType(), this::processWhitelist);
        usercacheFile = new WatchedFile<>("usercache.json", instancePath.resolve("usercache.json"),
                new TypeToken<List<UserCacheEntry>>() { }.getType(), this::processUsercache);
        watchedFiles = List.of(opsFile, bannedPlayersFile, bannedIpsFile, whitelistFile, usercacheFile);
    }

    @Override
    public synchronized void init(PlayerService context) {
        if (service != context) {
            enabled = false;
            enabling = false;
            listingGeneration++;
            watchedFiles.forEach(WatchedFile::stop);
        }
        this.service = context;
    }

    @Override
    public synchronized void enable() {
        if (!enabled) {
            enabled = true;
            refreshAll();
        }
    }

    @Override
    public synchronized void disable() {
        enabled = false;
        enabling = false;
        listingGeneration++;
        watchedFiles.forEach(WatchedFile::stop);
    }

    public synchronized boolean isEnabling() {
        return enabling;
    }

    @Override
    public void refresh() {
        refreshAll();
    }

    @Override
    public int getPriority() {
        return 20;
    }

    public synchronized void refreshAll() {
        if (!enabled) return;
        enabling = true;
        long ticket = ++listingGeneration;
        List<Long> generations = new ArrayList<>(watchedFiles.size());
        for (WatchedFile<?> file : watchedFiles) generations.add(file.refresh());
        AsyncTools.supply(TaskSchedulers.current(), () -> JvmAsyncBridge.fromFuture(api.listDirectory(instancePath)))
                .thenCompose(request -> request).thenCompose(entries -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                    if (entries == null) throw new IllegalStateException("Player Data Directory Is Unavailable");
                    Set<String> names = new HashSet<>();
                    for (RebaseAPI.FileEntry entry : entries) {
                        if (entry != null && !entry.isDirectory && entry.displayName != null) names.add(entry.displayName);
                    }
                    return Set.copyOf(names);
                })).whenComplete((names, failure) -> ScreenManager.getInstance().execute(() -> {
                    synchronized (StandardFileSource.this) {
                        if (!enabled || ticket != listingGeneration) return;
                        enabling = false;
                        if (failure != null) {
                            watchedFiles.getFirst().reject(generations.getFirst(), PlayerFileSnapshotState.MAX_RETRY_ATTEMPT, failure);
                            return;
                        }
                        for (int i = 0; i < watchedFiles.size(); i++) {
                            WatchedFile<?> file = watchedFiles.get(i);
                            long generation = generations.get(i);
                            if (!file.state.current(generation)) continue;
                            if (names.contains(file.name)) file.read(generation, 0);
                            else file.parse("[]", generation, 0);
                        }
                    }
                }));
    }

    public synchronized void updateFromContent(String fileName, String content) {
        if (!enabled || fileName == null || content == null) return;
        watchedFiles.stream().filter(file -> fileName.endsWith(file.name)).findFirst().ifPresent(file -> file.observe(content));
    }

    private PlayerUpdateBatch processOps(List<OpEntry> ops, List<UnifiedPlayer> players) {
        if (ops == null) return new PlayerUpdateBatch("files", getPriority());
        PlayerUpdateBatch batch = new PlayerUpdateBatch("files", getPriority());
        for (OpEntry op : ops) {
            UUID uuid = safeUuid(op.uuid);
            if (uuid == null) continue;
            PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(uuid, op.name);
            update.setOp(true);
            batch.add(update);
        }

        Set<String> opUuids = ops.stream()
            .map(o -> o.uuid)
            .filter(u -> u != null && !u.isBlank())
            .map(String::toLowerCase)
            .collect(Collectors.toSet());

        players.stream()
            .filter(UnifiedPlayer::isOp)
            .filter(p -> !opUuids.contains(p.getUuid().toString().toLowerCase()))
            .forEach(p -> {
                PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(p.getUuid(), p.getName());
                update.setOp(false);
                batch.add(update);
            });

        return batch;
    }

    private PlayerUpdateBatch processBans(List<BanEntry> bans, List<UnifiedPlayer> players) {
        if (bans == null) return new PlayerUpdateBatch("files", getPriority());
        PlayerUpdateBatch batch = new PlayerUpdateBatch("files", getPriority());
        for (BanEntry ban : bans) {
            UUID uuid = safeUuid(ban.uuid);
            if (uuid == null) continue;
            PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(uuid, ban.name);
            BanInfo banInfo = new BanInfo(ban.uuid, ban.name, ban.created, ban.source, ban.expires, ban.reason);
            update.setBan(banInfo);
            batch.add(update);
        }

        Set<String> bannedUuids = bans.stream()
            .map(b -> b.uuid)
            .filter(u -> u != null && !u.isBlank())
            .map(String::toLowerCase)
            .collect(Collectors.toSet());

        players.stream()
            .filter(p -> p.getBan().getValue() != null)
            .filter(p -> !bannedUuids.contains(p.getUuid().toString().toLowerCase()))
            .forEach(p -> {
                PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(p.getUuid(), p.getName());
                update.clearBan();
                batch.add(update);
            });

        return batch;
    }

    private PlayerUpdateBatch processIpBans(List<IpBanEntry> ipBans, List<UnifiedPlayer> players) {
        if (ipBans == null) return new PlayerUpdateBatch("files", getPriority());
        PlayerUpdateBatch batch = new PlayerUpdateBatch("files", getPriority());

        Set<String> bannedIps = ipBans.stream()
            .map(b -> b.ip)
            .filter(ip -> ip != null && !ip.isBlank())
            .collect(Collectors.toSet());

        players.stream()
            .filter(p -> p.getIp().getValue() != null)
            .forEach(p -> {
                String ip = p.getIp().getValue();
                if (ip == null || ip.isBlank()) return;
                boolean isBanned = bannedIps.contains(ip);
                if (isBanned) {
                    PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(p.getUuid(), p.getName());
                    BanInfo banInfo = new BanInfo(p.getUuid().toString(), p.getName(), "", "IP Ban", "", "IP banned");
                    update.setBan(banInfo);
                    batch.add(update);
                }
            });

        return batch;
    }

    private PlayerUpdateBatch processWhitelist(List<WhitelistEntry> whitelist, List<UnifiedPlayer> players) {
        if (whitelist == null) return new PlayerUpdateBatch("files", getPriority());
        PlayerUpdateBatch batch = new PlayerUpdateBatch("files", getPriority());
        for (WhitelistEntry entry : whitelist) {
            UUID uuid = safeUuid(entry.uuid);
            if (uuid != null) {
                batch.add(new PlayerUpdateBatch.PlayerUpdate(uuid, entry.name));
            }
        }
        return batch;
    }

    private PlayerUpdateBatch processUsercache(List<UserCacheEntry> cache, List<UnifiedPlayer> players) {
        if (cache == null) return new PlayerUpdateBatch("files", getPriority());
        PlayerUpdateBatch batch = new PlayerUpdateBatch("files", getPriority());
        Set<UUID> seen = new HashSet<>();
        for (UserCacheEntry entry : cache) {
            UUID uuid = safeUuid(entry.uuid);
            if (uuid == null) continue;
            if (!seen.add(uuid)) continue;
            PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(uuid, entry.name);
            batch.add(update);
        }
        return batch;
    }

    private UUID safeUuid(String uuid) {
        if (uuid == null || uuid.isBlank()) return null;
        try {
            return UUID.fromString(uuid);
        } catch (Exception ignored) {
            return null;
        }
    }

    private final class WatchedFile<T> {
        private final String name;
        private final Path path;
        private final Type type;
        private final BiFunction<List<T>, List<UnifiedPlayer>, PlayerUpdateBatch> consumer;
        private final PlayerFileSnapshotState state = new PlayerFileSnapshotState();
        private TaskScheduler.ScheduledTask pendingRetry;
        private boolean projected;

        private WatchedFile(String name, Path path, Type type, BiFunction<List<T>, List<UnifiedPlayer>, PlayerUpdateBatch> consumer) {
            this.name = name;
            this.path = path;
            this.type = type;
            this.consumer = consumer;
        }

        private long refresh() {
            long generation = state.observe();
            cancelRetry();
            return generation;
        }

        private void observe(String content) {
            long generation = state.observe();
            cancelRetry();
            parse(content, generation, 0);
        }

        private record Parsed(boolean unchanged, List<PlayerUpdateBatch> batches) { }

        private void read(long generation, int attempt) {
            if (!enabled || !state.current(generation)) return;
            AsyncTools.supply(TaskSchedulers.current(), () -> JvmAsyncBridge.fromFuture(api.readFile(path)))
                    .thenCompose(request -> request).whenComplete((content, failure) -> ScreenManager.getInstance().execute(() -> {
                        synchronized (StandardFileSource.this) {
                            if (!enabled || !state.current(generation)) return;
                            if (failure != null) reject(generation, PlayerFileSnapshotState.MAX_RETRY_ATTEMPT, failure);
                            else if (content != null) parse(content, generation, attempt);
                        }
                    }));
        }

        private void parse(String content, long generation, int attempt) {
            if (!enabled || !state.current(generation)) return;
            PlayerService source = service;
            boolean wasProjected = projected;
            String accepted = state.acceptedContent();
            AsyncTools.supply(TaskSchedulers.current(), () -> {
                if (wasProjected && content.equals(accepted)) return new Parsed(true, List.of());
                JsonReader reader = new JsonReader(new StringReader(content));
                reader.setLenient(true);
                List<T> values = gson.fromJson(reader, type);
                try {
                    if (values == null || reader.peek() != JsonToken.END_DOCUMENT) throw new JsonSyntaxException("Expected one complete player data array");
                } catch (IOException failure) {
                    throw new JsonSyntaxException("Could Not Read Player Data", failure);
                }
                List<UnifiedPlayer> players = source.getRegistry().getAll().stream().map(UnifiedPlayer::snapshot).toList();
                PlayerUpdateBatch batch = consumer.apply(List.copyOf(values), players);
                List<PlayerUpdateBatch> batches = new ArrayList<>();
                PlayerUpdateBatch chunk = new PlayerUpdateBatch(batch.getSource(), batch.getPriority());
                for (PlayerUpdateBatch.PlayerUpdate update : batch.getUpdates()) {
                    chunk.add(update);
                    if (chunk.getUpdates().size() == 64) {
                        batches.add(chunk);
                        chunk = new PlayerUpdateBatch(batch.getSource(), batch.getPriority());
                    }
                }
                if (!chunk.getUpdates().isEmpty()) batches.add(chunk);
                return new Parsed(false, List.copyOf(batches));
            }).whenComplete((parsed, failure) -> ScreenManager.getInstance().execute(() -> {
                synchronized (StandardFileSource.this) {
                    if (!enabled || source != service || !state.current(generation)) return;
                    if (failure != null) {
                        reject(generation, attempt, failure);
                        return;
                    }
                    PlayerFileSnapshotState.Accepted result = state.accept(generation, content, !parsed.unchanged());
                    if (result.current() && !parsed.unchanged() && (result.changed() || !projected)) {
                        projected = false;
                        apply(source, parsed.batches(), 0, content, generation);
                    }
                }
            }));
        }

        private void apply(PlayerService source, List<PlayerUpdateBatch> batches, int index, String content, long generation) {
            if (!enabled || source != service || !state.current(generation)) return;
            if (index < batches.size()) source.submitUpdate(batches.get(index));
            if (index + 1 < batches.size()) {
                ScreenManager.getInstance().execute(() -> {
                    synchronized (StandardFileSource.this) { apply(source, batches, index + 1, content, generation); }
                });
                return;
            }
            projected = true;
            BiConsumer<String, String> listener = contentListener;
            if (listener != null) listener.accept(name, content);
        }

        private void reject(long generation, int attempt, Throwable failure) {
            PlayerFileSnapshotState.Rejected rejected = state.reject(generation, attempt, System.currentTimeMillis());
            if (!rejected.current()) return;
            if (rejected.report()) {
                report(failure);
            }
            if (rejected.retry()) {
                scheduleRetry(generation, attempt + 1, failure);
            }
        }

        private void scheduleRetry(long generation, int attempt, Throwable parseFailure) {
            cancelRetry();
            if (!enabled || !state.current(generation)) return;
            try {
                Duration delay = RETRY_DELAY.multipliedBy(attempt);
                TaskScheduler.ScheduledTask scheduled = AsyncTools.schedule(TaskSchedulers.current(), delay, () -> {
                    synchronized (this) {
                        pendingRetry = null;
                    }
                    read(generation, attempt);
                });
                synchronized (this) {
                    if (enabled && state.current(generation)) {
                        pendingRetry = scheduled;
                    } else {
                        scheduled.cancel();
                    }
                }
            } catch (Throwable schedulingFailure) {
                if (state.reportNow(generation, System.currentTimeMillis())) {
                    report(parseFailure);
                }
            }
        }

        private void report(Throwable failure) {
            ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.resource(path.toString(), name)).component(StandardFileSource.class)
                    .operation("Read Player Data").error("Could not parse player data after retries", failure);
        }

        private synchronized void cancelRetry() {
            if (pendingRetry == null) return;
            pendingRetry.cancel();
            pendingRetry = null;
        }

        private void stop() {
            state.accept(state.observe(), "");
            projected = false;
            cancelRetry();
        }
    }
}
