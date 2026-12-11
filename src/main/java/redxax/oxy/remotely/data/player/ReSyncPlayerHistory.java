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
    private static final long INDEX_INTERVAL = 30_000;
    private final Function<String, Async<List<ServerModels.PteroFileObjectAttributes>>> list;
    private final Function<String, Async<String>> read;
    private final Map<UUID, Entry> resident = BrowserSafeState.map();
    private final Map<UUID, Fetch> pending = BrowserSafeState.map();
    private Map<UUID, FileStamp> files = Map.of();
    private Async<Void> listing;
    private PlayerService players;
    private long generation;
    private long checkedAt;
    private long refresh;
    private long forced;
    private long admittedRefresh;
    private long admittedForce;
    private boolean closed;
    private boolean streaming;
    private boolean archiveListed;
    private Storage storage = new Storage(-1, false);

    private record FileStamp(String modified, Long size, String hash, long unstamped) {}
    private record Stamp(FileStamp file, long refresh, long forced) {}
    private record Entry(Stamp stamp, String json, String name, List<PlayerSession> sessions) {}
    private record Fetch(Stamp stamp, Async<Snapshot> result) {}
    private record FileIndex(Map<UUID, FileStamp> files, Storage storage, boolean archiveListed) {}
    private enum Missing { ARCHIVE }

    public ReSyncPlayerHistory(Function<String, Async<List<ServerModels.PteroFileObjectAttributes>>> list, Function<String, Async<String>> read) {
        this.list = list;
        this.read = read;
    }

    @Override public void initialize() {}
    @Override public synchronized void init(PlayerService service) { players = service; }
    @Override public void enable() { refreshArchive(); }
    @Override public void disable() { shutdown(); }
    @Override public int getPriority() { return 0; }
    @Override public synchronized void refresh() {
        forced++;
        refreshArchive();
    }

    @Override public void refreshArchive() { index(true).exceptionally(failure -> null); }
    @Override public synchronized void streaming(boolean value) {
        if (streaming == value) return;
        streaming = value;
        if (!value) { refresh++; checkedAt = 0; }
    }

    @Override public synchronized boolean hasLiveArchive(UUID player) {
        if (closed || !streaming) return false;
        Entry entry = resident.get(player);
        if (entry == null) return archiveListed && listing == null && admittedRefresh == refresh && admittedForce == forced && !files.containsKey(player);
        return files.containsKey(player) && entry.stamp().refresh() == admittedRefresh && entry.stamp().forced() == admittedForce;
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
            if (entries.stream().noneMatch(entry -> !entry.isFile && name.equals(entry.name))) return Async.completed(new FileIndex(Map.of(), own, false));
            Async<FileIndex> child = name.equals("resync")
                    ? list.apply(DIRECTORY).thenCompose(values -> AsyncTools.supply(TaskSchedulers.current(), () -> new FileIndex(stamps(values), bytes(values, ""), true)))
                    : directory(parent.equals("/") ? "/" + name : parent + "/" + name, name.equals("Remotely") ? "player-history" : "resync");
            return child.thenApply(value -> new FileIndex(value.files(), new Storage(own.bytes() + value.storage().bytes(), own.complete() && value.storage().complete()), value.archiveListed()));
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

    private static Map<UUID, FileStamp> stamps(List<ServerModels.PteroFileObjectAttributes> entries) {
        if (entries.size() > 10000) throw new IllegalStateException("Too Many Archived Players");
        long now = System.currentTimeMillis();
        Map<UUID, FileStamp> result = new LinkedHashMap<>();
        for (ServerModels.PteroFileObjectAttributes file : entries) {
            if (!file.isFile || file.name == null || !file.name.endsWith(".json")) continue;
            try {
                String id = file.name.substring(0, file.name.length() - 5);
                UUID player = UUID.fromString(id);
                if (!player.toString().equals(id)) continue;
                boolean unstamped = (file.modifiedAt == null || file.modifiedAt.isBlank()) && (file.sha1 == null || file.sha1.isBlank());
                result.put(player, new FileStamp(file.modifiedAt, file.size, file.sha1, unstamped ? now : 0));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return Map.copyOf(result);
    }

    private synchronized Async<Void> index(boolean force) {
        if (closed) return Async.failed(new IllegalStateException("Player History Is Closed"));
        if (force) refresh++;
        if (listing != null) {
            long requested = refresh;
            return force ? listing.handle((ignored, failure) -> null).thenCompose(ignored -> ensureIndex(requested)) : listing;
        }
        long now = System.currentTimeMillis();
        if (!force && admittedRefresh == refresh && checkedAt > 0 && now - checkedAt < INDEX_INTERVAL) return Async.completed(null);
        long ticket = generation;
        long requestedRefresh = refresh;
        long requestedForce = forced;
        Async<Void> result = Async.pending();
        listing = result;
        Async<FileIndex> request = AsyncTools.supply(TaskSchedulers.current(), () -> directory("/", "Remotely")).thenCompose(work -> work);
        AsyncTools.withTimeout(request, TaskSchedulers.current(), Duration.ofSeconds(6)).whenComplete((values, failure) -> {
            Set<UUID> discovered;
            synchronized (this) {
                if (listing == result) listing = null;
                if (closed || ticket != generation) { result.fail(new IllegalStateException("Player History Source Changed")); return; }
                if (failure != null) { result.fail(failure); return; }
                checkedAt = System.currentTimeMillis();
                admittedRefresh = requestedRefresh;
                admittedForce = requestedForce;
                Set<UUID> additions = new HashSet<>(values.files().keySet());
                additions.removeAll(files.keySet());
                discovered = additions;
                files = values.files();
                storage = values.storage();
                archiveListed = values.archiveListed();
                resident.keySet().retainAll(files.keySet());
            }
            if (!discovered.isEmpty()) publish(ticket, discovered);
            result.complete(null);
        });
        return result;
    }

    private synchronized Async<Void> ensureIndex(long requested) {
        return admittedRefresh >= requested ? Async.completed(null) : index(false);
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
        return snapshot(player, null);
    }

    @Override public Async<Snapshot> snapshot(UUID player, Object knownStamp) {
        return residentSnapshot(player, knownStamp).thenCompose(value -> value.sessions().isEmpty() ? Async.completed(value)
                : AsyncTools.supply(TaskSchedulers.current(), () -> new Snapshot(value.stamp(), ControllerPlayerHistory.isolate(value.sessions()))));
    }

    Async<Snapshot> residentSnapshot(UUID player, Object knownStamp) {
        return index(false).thenCompose(ignored -> {
            synchronized (this) {
                if (closed) return Async.<Snapshot>failed(new IllegalStateException("Player History Is Closed"));
                FileStamp file = files.get(player);
                if (file == null) return Async.completed(new Snapshot(Missing.ARCHIVE, List.of()));
                Stamp stamp = new Stamp(file, admittedRefresh, admittedForce);
                Long size = file.size();
                if (size != null && (size < 0 || size > MAX_SIZE)) return Async.failed(new IllegalStateException("Archived Player History Is Too Large"));
                Entry entry = resident.get(player);
                if (entry != null) {
                    if (stamp.forced() == entry.stamp().forced() && stamp.file().equals(entry.stamp().file())) {
                        if (!stamp.equals(entry.stamp())) resident.put(player, new Entry(stamp, entry.json(), entry.name(), entry.sessions()));
                        return Async.completed(new Snapshot(entry.json(), entry.sessions()));
                    }
                    if (streaming && stamp.refresh() == entry.stamp().refresh()) return Async.completed(new Snapshot(entry.json(), entry.sessions()));
                }
                Fetch active = pending.get(player);
                if (active != null && stamp.equals(active.stamp())) return active.result();
                long ticket = generation;
                Async<Snapshot> result = Async.pending();
                Fetch fetch = new Fetch(stamp, result);
                pending.put(player, fetch);
                Async<String> content = AsyncTools.supply(TaskSchedulers.current(), () -> read.apply(DIRECTORY + "/" + player + ".json")).thenCompose(request -> request);
                AsyncTools.withTimeout(content, TaskSchedulers.current(), Duration.ofSeconds(6))
                        .thenCompose(json -> AsyncTools.supply(TaskSchedulers.current(), () -> decode(player, stamp, json, entry)))
                        .whenComplete((admitted, failure) -> {
                            boolean current;
                            synchronized (this) {
                                if (pending.get(player) == fetch) pending.remove(player);
                                current = !closed && ticket == generation && file.equals(files.get(player)) && stamp.forced() == admittedForce;
                                if (current && failure == null) resident.put(player, admitted);
                            }
                            if (!current) { result.fail(new IllegalStateException("Player History Source Changed")); return; }
                            if (failure != null) { result.fail(failure); return; }
                            if (entry == null || !entry.name().equals(admitted.name())) publish(ticket, Set.of(player));
                            result.complete(new Snapshot(admitted.json(), admitted.sessions()));
                        });
                return result;
            }
        }).thenApply(value -> value.stamp().equals(knownStamp) ? new Snapshot(value.stamp(), List.of(), true) : value);
    }

    private static Entry decode(UUID player, Stamp stamp, String content, Entry previous) {
        if (content == null || content.length() > MAX_SIZE) throw new IllegalArgumentException("Archived Player History Is Too Large");
        if (previous != null && previous.json().equals(content)) return new Entry(stamp, previous.json(), previous.name(), previous.sessions());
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
