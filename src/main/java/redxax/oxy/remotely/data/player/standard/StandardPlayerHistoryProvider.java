package redxax.oxy.remotely.data.player.standard;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.managed.SessionEvent;
import redxax.oxy.remotely.data.managed.SessionEventType;
import redxax.oxy.remotely.data.player.IPlayerHistoryCollector;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.api.RebaseAPI;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.impl.ControllerTrashFileSystem;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmFileAccess;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class StandardPlayerHistoryProvider implements IPlayerHistoryProvider, IPlayerHistoryCollector {
    private static final Type SESSIONS = new TypeToken<List<PlayerSession>>() {}.getType();
    private static final int INVENTORY_MIN_PLAYERS = 16;
    private static final int DOWNLOAD_MAX_FILES = 1024;
    private static final long DOWNLOAD_MAX_BYTES = 4L * 1024 * 1024;
    private final Gson gson = new GsonBuilder().disableHtmlEscaping().create();
    private final RebaseAPI api;
    private final Instance instance;
    private final TerminalWidget terminalWidget;
    private final Path historyDir;
    private final Path metaFile;
    private final Map<UUID, List<PlayerSession>> sessionsCache = new ConcurrentHashMap<>();
    private final Map<UUID, Async<List<PlayerSession>>> pendingSessions = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerSession> activeSessions = new HashMap<>();
    private final List<PatternHandler> patternHandlers = new ArrayList<>();
    private final BiConsumer<Integer, String> logListener = this::onLogLine;
    private final TerminalWidget.OutputListener terminalListener = line -> onLogLine(-1, line);
    private final Function<String, UUID> nameResolver;
    private final Map<UUID, Map<String, Long>> lastCommandSeen = new HashMap<>();
    private final Map<UUID, Map<String, Long>> lastAccessSeen = new HashMap<>();
    private final String instanceId;
    private volatile int maxProcessedLine = -1;
    private Async<Void> metaWrites = Async.completed(null);
    private long lifecycle;
    private volatile boolean active;
    private boolean patternsRegistered;
    private boolean baselineMode;

    private static final Pattern ANSI_PATTERN = Pattern.compile("\u001B\\[[0-9;]*[A-Za-z]");
    private static final String BASELINE_START_MARKER = "[REMOTELY_PLAYER_BASELINE_START]";
    private static final String BASELINE_END_MARKER = "[REMOTELY_PLAYER_BASELINE_END]";

    private static final Pattern COMMAND_ISSUED_PATTERN_1 = Pattern.compile("(?:.*\\[INFO]: )?.*?(\\w+) issued server command: (.+)");
    private static final Pattern COMMAND_ISSUED_PATTERN_2 = Pattern.compile("(?:.*\\[INFO]: )?.*?(\\w+) executed command: (.+)");

    private record PatternHandler(Pattern pattern, PatternConsumer consumer, String marker) { }

    public interface PatternConsumer {
        void accept(Matcher matcher, String line, long timestamp, int lineNum);
    }

    private static class HistoryMeta {
        int lastProcessedLine = -1;
    }

    private record MetaValue(int lastProcessedLine) { }
    private record HistoryFile(String name, String size, boolean directory) { }
    private record Inventory(Set<UUID> files, Set<UUID> selected, Async<Map<UUID, List<PlayerSession>>> download) { }

    public StandardPlayerHistoryProvider(Instance instance, RebaseAPI api, TerminalWidget terminalWidget, Path instancePath, Function<String, UUID> nameResolver) {
        this.instance = instance;
        this.api = api;
        this.terminalWidget = terminalWidget;
        this.historyDir = instancePath.resolve("Remotely").resolve("player-history");
        this.metaFile = instancePath.resolve("Remotely").resolve("history-meta.json");
        this.nameResolver = nameResolver;
        this.instanceId = instance.getInstanceId();
    }

    public StandardPlayerHistoryProvider(RebaseAPI api, TerminalWidget terminalWidget, Path instancePath, Function<String, UUID> nameResolver) {
        this.instance = null;
        this.api = api;
        this.terminalWidget = terminalWidget;
        this.historyDir = instancePath.resolve("Remotely").resolve("player-history");
        this.metaFile = instancePath.resolve("Remotely").resolve("history-meta.json");
        this.nameResolver = nameResolver;
        this.instanceId = "unknown";
    }

    @Override
    public void initialize() {
        long ticket;
        synchronized (this) {
            if (active) return;
            active = true;
            ticket = ++lifecycle;
            if (!patternsRegistered) {
                registerDefaultPatterns();
                patternsRegistered = true;
            }
            metaWrites = metaWrites.handle((ignored, failure) -> null).thenCompose(ignored -> loadMeta())
                    .handle((line, failure) -> {
                        if (failure == null && line != null) ScreenManager.getInstance().execute(() -> {
                            synchronized (StandardPlayerHistoryProvider.this) {
                                if (ticket == lifecycle) maxProcessedLine = Math.max(maxProcessedLine, line);
                            }
                        });
                        return null;
                    });
        }
        AsyncTools.supply(TaskSchedulers.current(), () -> JvmAsyncBridge.fromFuture(api.fileExists(historyDir)))
                .thenCompose(request -> request).thenCompose(exists -> exists ? Async.completed(null)
                        : AsyncTools.supply(TaskSchedulers.current(), () -> JvmAsyncBridge.fromFuture(api.createDirectory(historyDir))).thenCompose(request -> request));
        if (instance != null) instance.addLogListener(logListener);
        else if (terminalWidget != null) terminalWidget.addOutputListener(terminalListener);
    }

    @Override
    public void shutdown() {
        if (instance != null) instance.removeLogListener(logListener);
        else if (terminalWidget != null) terminalWidget.removeOutputListener(terminalListener);
        synchronized (this) {
            if (!active) return;
            active = false;
            lifecycle++;
            saveMeta(new MetaValue(maxProcessedLine));
        }
    }

    public void onLogLine(int lineNum, String line) {
        if (!active || line == null || line.isEmpty()) return;
        String trimmed = line.trim();
        if (BASELINE_START_MARKER.equals(trimmed)) {
            baselineMode = true;
            return;
        }
        if (BASELINE_END_MARKER.equals(trimmed)) {
            baselineMode = false;
            return;
        }
        if (baselineMode) return;

        if (lineNum != -1) {
            if (lineNum <= maxProcessedLine) return;
            maxProcessedLine = lineNum;
        }

        if (line.indexOf('\u001B') >= 0) line = ANSI_PATTERN.matcher(line).replaceAll("");
        long now = System.currentTimeMillis();
        for (PatternHandler ph : patternHandlers) {
            if (ph.marker() != null && !line.contains(ph.marker())) continue;
            Matcher m = ph.pattern().matcher(line);
            if (m.matches()) ph.consumer().accept(m, line, now, lineNum);
        }
    }

    public void registerPattern(Pattern pattern, PatternConsumer consumer) {
        registerPattern(pattern, consumer, null);
    }

    private void registerPattern(Pattern pattern, PatternConsumer consumer, String marker) {
        patternHandlers.add(new PatternHandler(pattern, consumer, marker));
    }

    @Override
    public void startSession(UUID uuid, String name, String ip, long startTime) {
        PlayerSession session = new PlayerSession(uuid, name, ip, startTime);
        activeSessions.put(uuid, session);
        List<PlayerSession> list = sessionsCache.computeIfAbsent(uuid, u -> new ArrayList<>());
        list.add(session);
        save(uuid);
        ReLog.logger(LogTypes.MINECRAFT).source(LogSource.instance(instanceId, instanceId)).component(StandardPlayerHistoryProvider.class).operation("Player Session").with("player", name).info("Player session started");
    }

    @Override
    public void endSession(UUID uuid, long endTime) {
        PlayerSession s = activeSessions.get(uuid);
        if (s != null) {
            s.endTime = endTime;
            save(uuid);
            ReLog.logger(LogTypes.MINECRAFT).source(LogSource.instance(instanceId, instanceId)).component(StandardPlayerHistoryProvider.class).operation("Player Session").with("player", s.name).info("Player session ended");
        }
    }

    @Override
    public void recordCommand(UUID uuid, String name, String command, long timestamp) {
        recordCommand(uuid, name, command, timestamp, -1);
    }

    public void recordCommand(UUID uuid, String name, String command, long timestamp, int lineNum) {
        if (lineNum != -1 && lineNum <= maxProcessedLine && maxProcessedLine > 0) return;

        Map<String, Long> seen = lastCommandSeen.computeIfAbsent(uuid, u -> new HashMap<>());
        Long lastTs = seen.get(command);
        if (lastTs != null && (timestamp - lastTs) < 500) return;
        seen.put(command, timestamp);
        PlayerSession s = ensureActiveOrEphemeral(uuid, name, timestamp);
        s.events.add(new SessionEvent(timestamp, SessionEventType.COMMAND, command));
        save(uuid);
        ReLog.logger(LogTypes.SECURITY).source(LogSource.instance(instanceId, instanceId)).component(StandardPlayerHistoryProvider.class).operation("Player Command").with("player", name).with("command", command).info("Player command recorded");
    }

    @Override
    public void recordAccessChange(UUID uuid, String name, SessionEventType type, String details, long timestamp) {
        recordAccessChange(uuid, name, type, details, timestamp, -1);
    }

    public void recordAccessChange(UUID uuid, String name, SessionEventType type, String details, long timestamp, int lineNum) {
        if (lineNum != -1 && lineNum <= maxProcessedLine && maxProcessedLine > 0) return;

        if(uuid == null) return;
        String key = (type == SessionEventType.BAN || type == SessionEventType.UNBAN || type == SessionEventType.KICK) ? type.name() : type.name() + "|" + String.valueOf(details);
        Map<String, Long> seen = lastAccessSeen.computeIfAbsent(uuid, u -> new HashMap<>());
        Long lastTs = seen.get(key);
        if (lastTs != null && (timestamp - lastTs) < 1000) return;
        seen.put(key, timestamp);
        PlayerSession s = ensureActiveOrEphemeral(uuid, name, timestamp);
        s.events.add(new SessionEvent(timestamp, type, details));
        save(uuid);
        ReLog.logger(LogTypes.SECURITY).source(LogSource.instance(instanceId, instanceId)).component(StandardPlayerHistoryProvider.class).operation("Player Access Change").with("player", name).with("change", type).with("details", details).info("Player access changed");
    }

    public void recordCommandByName(String name, String command, long timestamp, int lineNum) {
        UUID uuid = resolve(name);
        if (uuid == null) return;
        recordCommand(uuid, name, command, timestamp, lineNum);
    }

    @Override
    public Async<List<PlayerSession>> getSessions(UUID uuid) {
        return getSessions(uuid, null);
    }

    @Override
    public AnalyticsReader analyticsReader(int playerCount) {
        if (playerCount < INVENTORY_MIN_PLAYERS) return IPlayerHistoryProvider.super.analyticsReader(playerCount);
        Async<Inventory> inventory = AsyncTools.supply(TaskSchedulers.current(), this::inventory).thenCompose(request -> request).exceptionally(failure -> null);
        return (player, known) -> getSessions(player, inventory).thenApply(sessions -> new Snapshot(null, sessions));
    }

    private Async<Inventory> inventory() {
        ServerBackend backend = instance == null ? null : instance.currentBackend();
        if (backend != null && backend.getFileSystem() instanceof ControllerTrashFileSystem controller && controller.serviceOwnsFiles()) {
            JvmFileAccess.Check current = () -> {
                if (instance.currentBackend() != backend || backend.getFileSystem() != controller) throw new IOException("Player History Source Changed");
            };
            return JvmAsyncBridge.fromFuture(controller.listDownloads(historyDir, current)).thenApply(listing ->
                    inventory(listing.entries().stream().map(entry -> new HistoryFile(entry.displayName, entry.size, entry.isDirectory)).toList(), listing));
        }
        return JvmAsyncBridge.fromFuture(api.listDirectory(historyDir)).thenApply(entries ->
                inventory(entries.stream().map(entry -> new HistoryFile(entry.displayName, entry.size, entry.isDirectory)).toList(), null));
    }

    private Inventory inventory(List<HistoryFile> entries, ControllerTrashFileSystem.DownloadListing listing) {
        Set<UUID> players = new HashSet<>();
        Set<UUID> selected = new LinkedHashSet<>();
        long remaining = DOWNLOAD_MAX_BYTES;
        for (HistoryFile entry : entries) {
            UUID player = entry.directory() ? null : playerFile(entry.name());
            if (player == null || !players.add(player) || listing == null || selected.size() >= DOWNLOAD_MAX_FILES || sessionsCache.containsKey(player)) continue;
            try {
                long bytes = Long.parseLong(entry.size());
                if (bytes >= 0 && bytes <= remaining) {
                    remaining -= bytes;
                    selected.add(player);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        if (selected.size() < INVENTORY_MIN_PLAYERS) return new Inventory(players, Set.of(), Async.completed(Map.of()));
        AtomicBoolean expired = new AtomicBoolean();
        Async<Map<UUID, List<PlayerSession>>> transfer = JvmAsyncBridge.fromFuture(JvmFileAccess.work(() -> download(listing, selected, expired)));
        Async<Map<UUID, List<PlayerSession>>> bounded = AsyncTools.withTimeout(transfer, TaskSchedulers.current(), Duration.ofSeconds(4))
                .exceptionally(failure -> {
                    expired.set(true);
                    return Map.of();
                });
        return new Inventory(players, selected, bounded);
    }

    private static UUID playerFile(String filename) {
        if (filename == null || filename.length() != 41 || !filename.endsWith(".json")) return null;
        String name = filename.substring(0, 36);
        try {
            UUID player = UUID.fromString(name);
            return player.toString().equals(name) ? player : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private Map<UUID, List<PlayerSession>> download(ControllerTrashFileSystem.DownloadListing listing, Set<UUID> selected, AtomicBoolean expired) throws IOException {
        List<Path> paths = selected.stream().map(this::fileFor).toList();
        try (JvmFileAccess.Selection selection = listing.select(paths, DOWNLOAD_MAX_BYTES);
             JvmFileAccess.Export export = selection.export(null, expired::get)) {
            Map<UUID, List<PlayerSession>> sessions = new HashMap<>();
            export.check();
            for (Path path : export.paths()) {
                if (expired.get()) throw new IOException("Player History Download Expired");
                UUID player = playerFile(path.getFileName().toString());
                if (player == null || !selected.contains(player)) throw new IOException("The Player History Download Changed");
                try { sessions.put(player, decode(Files.readString(path))); }
                catch (RuntimeException | IOException ignored) {
                }
            }
            export.check();
            return sessions;
        }
    }

    private Async<List<PlayerSession>> getSessions(UUID uuid, Async<Inventory> inventory) {
        List<PlayerSession> cached = sessionsCache.get(uuid);
        if (cached != null) return Async.completed(cached);
        Async<List<PlayerSession>> result = Async.pending();
        Async<List<PlayerSession>> active = pendingSessions.putIfAbsent(uuid, result);
        if (active != null) return observe(active);
        List<PlayerSession> loaded = sessionsCache.get(uuid);
        if (loaded != null) {
            pendingSessions.remove(uuid, result);
            result.complete(loaded);
            return observe(result);
        }
        Async<List<PlayerSession>> source;
        try {
            source = inventory == null ? load(uuid) : inventory.thenCompose(value -> {
                if (value == null) return load(uuid);
                if (!value.files().contains(uuid)) return Async.completed(List.of());
                if (!value.selected().contains(uuid)) return read(fileFor(uuid));
                return value.download().thenCompose(sessions -> {
                    List<PlayerSession> available = sessions.get(uuid);
                    return available == null ? read(fileFor(uuid)) : Async.completed(available);
                });
            });
        } catch (RuntimeException failure) {
            source = Async.failed(failure);
        }
        source.whenComplete((sessions, failure) -> {
            List<PlayerSession> value = sessions;
            if (failure == null) {
                List<PlayerSession> admitted = sessions.isEmpty() ? new ArrayList<>() : sessions;
                List<PlayerSession> previous = sessionsCache.putIfAbsent(uuid, admitted);
                value = previous == null ? admitted : previous;
            }
            pendingSessions.remove(uuid, result);
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return observe(result);
    }

    private static Async<List<PlayerSession>> observe(Async<List<PlayerSession>> source) {
        Async<List<PlayerSession>> observed = Async.pending();
        source.whenComplete((sessions, failure) -> {
            if (failure == null) observed.complete(sessions);
            else observed.fail(failure);
        });
        return observed;
    }

    private PlayerSession ensureActiveOrEphemeral(UUID uuid, String name, long timestamp) {
        PlayerSession s = activeSessions.get(uuid);
        if (s == null) {
            s = new PlayerSession(uuid, name, null, timestamp);
            s.endTime = timestamp;
            List<PlayerSession> list = sessionsCache.computeIfAbsent(uuid, u -> new ArrayList<>());
            list.add(s);
        }
        return s;
    }

    private UUID resolve(String name) {
        if (nameResolver == null) return null;
        return nameResolver.apply(name);
    }

    private void registerDefaultPatterns() {
        registerPattern(COMMAND_ISSUED_PATTERN_1, (m, line, ts, ln) -> recordCommandByName(m.group(1), m.group(2), ts, ln), " issued server command: ");
        registerPattern(COMMAND_ISSUED_PATTERN_2, (m, line, ts, ln) -> recordCommandByName(m.group(1), m.group(2), ts, ln), " executed command: ");
    }

    private Async<Integer> loadMeta() {
        return AsyncTools.supply(TaskSchedulers.current(), () -> JvmAsyncBridge.fromFuture(api.readFile(metaFile)))
                .thenCompose(request -> request).thenCompose(content -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                    if (content == null || content.isEmpty()) return -1;
                    try {
                        HistoryMeta meta = gson.fromJson(content, HistoryMeta.class);
                        return meta == null ? -1 : meta.lastProcessedLine;
                    } catch (RuntimeException failure) {
                        return -1;
                    }
                }));
    }

    private synchronized void saveMeta() {
        saveMeta(new MetaValue(maxProcessedLine));
    }

    private void saveMeta(MetaValue snapshot) {
        if (snapshot.lastProcessedLine() <= 0) return;
        metaWrites = metaWrites.handle((ignored, failure) -> null).thenCompose(ignored ->
                AsyncTools.supply(TaskSchedulers.current(), () -> JvmAsyncBridge.fromFuture(api.writeFile(metaFile, gson.toJson(snapshot))))
                        .thenCompose(request -> request));
    }

    private Path fileFor(UUID uuid) {
        return historyDir.resolve(uuid.toString() + ".json");
    }

    private Async<List<PlayerSession>> load(UUID uuid) {
        Path f = fileFor(uuid);
        return JvmAsyncBridge.fromFuture(api.fileExists(f)).thenCompose(exists -> exists ? read(f) : Async.completed(List.of()));
    }

    private Async<List<PlayerSession>> read(Path path) {
        return JvmAsyncBridge.fromFuture(api.readFile(path)).thenApply(this::decode);
    }

    private List<PlayerSession> decode(String content) {
        if (content == null || content.isEmpty()) return List.of();
        List<PlayerSession> result = gson.fromJson(content, SESSIONS);
        return result == null ? List.of() : result;
    }

    private void save(UUID uuid) {
        List<PlayerSession> list = sessionsCache.getOrDefault(uuid, new ArrayList<>());
        String json = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create().toJson(list);
        api.writeFile(fileFor(uuid), json);
        saveMeta();
    }
}
