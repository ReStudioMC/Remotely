package redxax.oxy.remotely.data.player;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerEventRecord;
import redxax.oxy.remotely.data.flow.player.PlayerSessionRecord;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingJson;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.managed.SessionEvent;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.source.IPlayerSource;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public final class ReSyncPlayerHistory implements IPlayerHistoryProvider, IPlayerSource {
    private static final String DIRECTORY = "/Remotely/player-history/resync";
    private static final int MAX_SIZE = 16 * 1024 * 1024;
    private final Function<String, Async<List<ServerModels.PteroFileObjectAttributes>>> list;
    private final Function<String, Async<String>> read;
    private final Map<UUID, Entry> resident = BrowserSafeState.map();
    private final Map<UUID, Async<Snapshot>> pending = BrowserSafeState.map();
    private Map<UUID, Stamp> files = Map.of();
    private Async<Map<UUID, Stamp>> listing;
    private PlayerService players;
    private long generation;
    private long checkedAt;
    private long refresh;
    private boolean closed;
    private boolean streaming;
    private Storage storage = new Storage(-1, false);

    private record Stamp(String modified, Long size, String hash, long refresh, long unstamped) {}
    private record Entry(Stamp stamp, String json, String name, List<PlayerSession> sessions) {}
    private record FileIndex(Map<UUID, Stamp> files, Storage storage) {}

    public ReSyncPlayerHistory(Function<String, Async<List<ServerModels.PteroFileObjectAttributes>>> list, Function<String, Async<String>> read) {
        this.list = list;
        this.read = read;
    }

    @Override public void initialize() {}
    @Override public synchronized void init(PlayerService service) { players = service; }
    @Override public void enable() { refresh(); }
    @Override public void disable() { shutdown(); }
    @Override public int getPriority() { return 0; }
    @Override public void refresh() { index(true).exceptionally(failure -> Map.of()); }
    @Override public synchronized void streaming(boolean value) {
        if (streaming == value) return;
        streaming = value;
        if (!value) { refresh++; checkedAt = 0; }
    }
    @Override public Async<Storage> storage() {
        return AsyncTools.supply(TaskSchedulers.current(), () -> index(false)).thenCompose(request -> request).thenApply(ignored -> {
            synchronized (this) { return storage; }
        });
    }

    @Override public synchronized void shutdown() {
        closed = true;
        generation++;
        resident.clear();
        pending.clear();
        files = Map.of();
        storage = new Storage(-1, false);
        players = null;
    }

    private Async<FileIndex> directory(String parent, String name) {
        return list.apply(parent).thenCompose(entries -> {
            Storage own = name.equals("player-history") ? bytes(entries.stream().filter(entry -> "history-meta.json".equals(entry.name)).toList(), "")
                    : name.equals("resync") ? bytes(entries, "resync") : new Storage(0, true);
            if (entries.stream().noneMatch(entry -> !entry.isFile && name.equals(entry.name))) return Async.completed(new FileIndex(Map.of(), own));
            Async<FileIndex> child = name.equals("resync")
                    ? list.apply(DIRECTORY).thenCompose(values -> AsyncTools.supply(TaskSchedulers.current(), () -> new FileIndex(stamps(values), bytes(values, ""))))
                    : directory(parent.equals("/") ? "/" + name : parent + "/" + name, name.equals("Remotely") ? "player-history" : "resync");
            return child.thenApply(value -> new FileIndex(value.files(), new Storage(own.bytes() + value.storage().bytes(), own.complete() && value.storage().complete())));
        });
    }

    private static Storage bytes(List<ServerModels.PteroFileObjectAttributes> entries, String ignoredDirectory) {
        long bytes = 0;
        boolean complete = true;
        for (ServerModels.PteroFileObjectAttributes entry : entries) {
            if (!entry.isFile) {
                if (!ignoredDirectory.equals(entry.name)) complete = false;
            } else if (entry.size == null || entry.size < 0) complete = false;
            else bytes = Math.addExact(bytes, entry.size);
        }
        return new Storage(bytes, complete);
    }

    private synchronized Map<UUID, Stamp> stamps(List<ServerModels.PteroFileObjectAttributes> entries) {
        if (entries.size() > 10000) throw new IllegalStateException("Too Many Archived Players");
        Map<UUID, Stamp> result = new LinkedHashMap<>();
        for (ServerModels.PteroFileObjectAttributes file : entries) {
            if (!file.isFile || file.name == null || !file.name.endsWith(".json")) continue;
            try {
                String id = file.name.substring(0, file.name.length() - 5);
                UUID player = UUID.fromString(id);
                if (!player.toString().equals(id)) continue;
                boolean unstamped = file.modifiedAt == null && file.sha1 == null;
                result.put(player, new Stamp(file.modifiedAt, file.size, file.sha1, refresh, unstamped ? System.currentTimeMillis() : 0));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return Map.copyOf(result);
    }

    private synchronized Async<Map<UUID, Stamp>> index(boolean force) {
        if (closed) return Async.failed(new IllegalStateException("Player History Is Closed"));
        if (force) refresh++;
        if (listing != null) return listing;
        long now = System.currentTimeMillis();
        if (!force && checkedAt > 0 && now - checkedAt < 2000) return Async.completed(files);
        long ticket = generation;
        Async<Map<UUID, Stamp>> result = Async.pending();
        listing = result;
        Async<FileIndex> request = AsyncTools.supply(TaskSchedulers.current(), () -> directory("/", "Remotely")).thenCompose(work -> work);
        AsyncTools.withTimeout(request, TaskSchedulers.current(), Duration.ofSeconds(6)).whenComplete((values, failure) -> {
            synchronized (this) {
                if (listing == result) listing = null;
                if (closed || ticket != generation) { result.fail(new IllegalStateException("Player History Source Changed")); return; }
                if (failure != null) { result.fail(failure); return; }
                checkedAt = System.currentTimeMillis();
                files = values.files();
                storage = values.storage();
                resident.keySet().retainAll(files.keySet());
            }
            publish(ticket, values.files().keySet());
            result.complete(values.files());
        });
        return result;
    }

    private void publish(long ticket, Set<UUID> ids) {
        ScreenManager.getInstance().execute(() -> {
            synchronized (this) {
                if (closed || ticket != generation || players == null) return;
                PlayerUpdateBatch batch = new PlayerUpdateBatch("history", getPriority());
                for (UUID id : ids) {
                    UnifiedPlayer player = players.getRegistry().get(id);
                    Entry entry = resident.get(id);
                    if (player != null && (entry == null || player.getName() != null && !player.getName().isBlank() && !player.getName().equals(id.toString()))) continue;
                    batch.add(new PlayerUpdateBatch.PlayerUpdate(id, entry == null ? null : entry.name()));
                }
                if (!batch.getUpdates().isEmpty()) players.submitUpdate(batch);
            }
        });
    }

    @Override public Async<List<PlayerSession>> getSessions(UUID player) {
        return snapshot(player).thenApply(Snapshot::sessions);
    }

    @Override public Async<Snapshot> snapshot(UUID player) {
        return AsyncTools.supply(TaskSchedulers.current(), () -> index(false)).thenCompose(request -> request).thenCompose(index -> {
            synchronized (this) {
                Stamp stamp = index.get(player);
                if (stamp == null) return Async.completed(new Snapshot(null, List.of()));
                if (stamp.size() != null && (stamp.size() < 0 || stamp.size() > MAX_SIZE)) return Async.failed(new IllegalStateException("Archived Player History Is Too Large"));
                Entry entry = resident.get(player);
                if (entry != null && (stamp.equals(entry.stamp()) || streaming && stamp.refresh() == entry.stamp().refresh())) {
                    return Async.completed(new Snapshot(entry.json(), ControllerPlayerHistory.isolate(entry.sessions())));
                }
                Async<Snapshot> active = pending.get(player);
                if (active != null) return active.thenApply(ReSyncPlayerHistory::isolate);
                long ticket = generation;
                Async<Snapshot> result = Async.pending();
                pending.put(player, result);
                Async<String> content = AsyncTools.supply(TaskSchedulers.current(), () -> read.apply(DIRECTORY + "/" + player + ".json")).thenCompose(request -> request);
                AsyncTools.withTimeout(content, TaskSchedulers.current(), Duration.ofSeconds(6))
                        .thenCompose(json -> AsyncTools.supply(TaskSchedulers.current(), () -> decode(player, stamp, json, entry)))
                        .whenComplete((admitted, failure) -> {
                            synchronized (this) {
                                if (pending.get(player) == result) pending.remove(player);
                                if (closed || ticket != generation || !stamp.equals(files.get(player))) { result.fail(new IllegalStateException("Player History Source Changed")); return; }
                                if (failure != null) { result.fail(failure); return; }
                                resident.put(player, admitted);
                            }
                            publish(ticket, Set.of(player));
                            result.complete(new Snapshot(admitted.json(), admitted.sessions()));
                        });
                return result.thenApply(ReSyncPlayerHistory::isolate);
            }
        });
    }

    private static Snapshot isolate(Snapshot snapshot) {
        return new Snapshot(snapshot.stamp(), ControllerPlayerHistory.isolate(snapshot.sessions()));
    }

    private static Entry decode(UUID player, Stamp stamp, String content, Entry previous) {
        if (content == null || content.length() > MAX_SIZE) throw new IllegalArgumentException("Archived Player History Is Too Large");
        if (previous != null && previous.json().equals(content)) return new Entry(stamp, content, previous.name(), previous.sessions());
        JsonObject document = JsonParser.parseString(content).getAsJsonObject();
        if (!document.has("version") || !document.get("version").isJsonPrimitive() || !document.getAsJsonPrimitive("version").isNumber()
                || document.get("version").getAsBigDecimal().intValueExact() != 1 || document.has("facets") || document.has("online")
                || !document.has("sessions") || !document.get("sessions").isJsonArray()
                || !document.has("recentEvents") || !document.get("recentEvents").isJsonArray()) {
            throw new IllegalArgumentException("Unsupported Player History Archive");
        }
        if (document.getAsJsonArray("sessions").size() + document.getAsJsonArray("recentEvents").size()
                + (document.has("activeSession") && !document.get("activeSession").isJsonNull() ? 1 : 0) > 10000) {
            throw new IllegalArgumentException("Player History Archive Exceeds The Record Limit");
        }
        UUID.fromString(document.get("revision").getAsString());
        JsonObject update = new JsonObject();
        update.add("dossier", document);
        PlayerDossier dossier = PlayerTrackingJson.read(update).getDossier();
        if (!player.toString().equals(dossier.getPlayerId()) || dossier.getSessions().size() + dossier.getRecentEvents().size() > 10000) {
            throw new IllegalArgumentException("Invalid Player History Archive");
        }
        List<PlayerSession> sessions = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        List<PlayerSessionRecord> visits = new ArrayList<>(dossier.getSessions());
        if (dossier.getActiveSession() != null) visits.add(dossier.getActiveSession());
        for (PlayerSessionRecord visit : visits) {
            if (visit.getSessionId().isBlank() || visit.getSessionId().length() > 256 || visit.getStartedAt() <= 0
                    || visit.getEndedAt() < 0 || !ids.add(visit.getSessionId())) continue;
            long endedAt = visit.getEndedAt() > 0 ? visit.getEndedAt() : dossier.getLastSeenAt();
            if (endedAt <= visit.getStartedAt()) continue;
            PlayerSession session = new PlayerSession(player, dossier.getPlayerName(), null, visit.getStartedAt());
            session.id = "resync:" + player + ":" + visit.getSessionId();
            session.source = "ReSync";
            session.endTime = endedAt;
            session.firstObservedAt = visit.getStartedAt();
            session.lastObservedAt = endedAt;
            session.exactEnd = visit.getEndedAt() > 0 && !Set.of("startupRecovery", "shutdown").contains(visit.getSource());
            session.endReason = session.exactEnd ? "LEFT" : "INTERRUPTED";
            sessions.add(session);
        }
        PlayerSession evidence = new PlayerSession(player, dossier.getPlayerName(), null, 0);
        evidence.id = "resync:" + player + ":events";
        evidence.source = "ReSync";
        evidence.exactJoin = false;
        evidence.exactEnd = false;
        evidence.endReason = "GAP";
        ids.clear();
        for (PlayerEventRecord event : dossier.getRecentEvents()) {
            if (event.getEventId().isBlank() || event.getTimestamp() <= 0 || !ids.add(event.getEventId())) continue;
            SessionEvent value = new SessionEvent(event.getTimestamp(), PlayerEvents.type(event), PlayerEvents.detail(event));
            value.id = "resync:" + player + "|" + event.getEventId();
            value.source = "ReSync";
            value.title = PlayerEvents.title(event);
            value.category = event.getCategory();
            evidence.events.add(value);
        }
        if (!evidence.events.isEmpty()) sessions.add(evidence);
        return new Entry(stamp, content, dossier.getPlayerName(), List.copyOf(sessions));
    }
}
