package redxax.oxy.remotely.data.player;

import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.rebase.backend.player.PlayerSnapshot;
import java.util.HashMap;
import java.util.HashSet;

import redxax.oxy.remotely.data.player.action.IActionExecutor;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.source.IPlayerSource;
import restudio.rescreen.platform.Async;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;

import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Set;
import java.util.function.Consumer;

public class PlayerService {
    private final PlayerRegistry registry = new PlayerRegistry();
    private final List<IPlayerSource> sources = BrowserSafeState.list();
    private final List<IActionExecutor> executors = BrowserSafeState.list();
    private final List<Consumer<List<UnifiedPlayer>>> listeners = BrowserSafeState.list();
    private final Map<String, PendingOnline> pendingOnlineByName = BrowserSafeState.map();
    private final List<Runnable> changes = BrowserSafeState.list();
    private volatile long revision;
    private volatile int updating;
    private int notificationBatchDepth;
    private boolean notificationPending;
    private volatile PresenceObservation presenceObservation;
    private final Map<UUID, Boolean> reSyncPresence = new HashMap<>();
    private long reSyncUntil;
    private boolean reSyncComplete;

    public record PresencePlayer(String name, boolean online) {}

    private record PresenceObservation(PlayerSnapshot snapshot, Map<UUID, PlayerSnapshot.Presence> players) {
    }

    private record PendingOnline(String ip, long lastSeen, String source, int priority) {
    }

    public void registerSource(IPlayerSource source) {
        sources.add(source);
        source.init(this);
        source.enable();
    }
    
    public void registerExecutor(IActionExecutor executor) {
        executors.add(executor);
    }
    
    public void refreshSources() {
        for (IPlayerSource source : snapshot(sources)) {
            source.refresh();
        }
    }
    
    public void submitUpdate(PlayerUpdateBatch batch) {
        submitUpdate(batch, null);
    }

    public void submitUpdate(PlayerUpdateBatch batch, Map<UUID, Long> presenceRevisions) {
        beginUpdate();
        try {
            for (PlayerUpdateBatch.PlayerUpdate update : batch.getUpdates()) {
                boolean discovered = registry.get(update.getUuid()) == null;
                UnifiedPlayer player = registry.getOrCreate(update.getUuid(), update.getName());
                if (discovered) applyPresence(player);
                
                if (update.getName() != null && !update.getName().isEmpty()) {
                    player.setName(update.getName());
                }

                String src = batch.getSource();
                int prio = batch.getPriority();

                if (update.getOnline() != null) {
                    if (presenceRevisions == null) player.updateOnline(update.getOnline(), src, prio);
                    else player.updateOnline(update.getOnline(), src, prio, presenceRevisions.getOrDefault(player.getUuid(), 0L));
                }
                if (update.getPing() != null) player.updatePing(update.getPing(), src, prio);
                if (update.getOp() != null) player.updateOp(update.getOp(), src, prio);
                if (update.getLastSeen() != null && "world".equalsIgnoreCase(src)) {
                    player.updateLastSeen(update.getLastSeen(), src, prio);
                }
                
                if (update.shouldClearBan()) player.updateBan(null, src, prio);
                else if (update.getBan() != null) player.updateBan(update.getBan(), src, prio);
                
                if (update.shouldClearIp()) player.updateIp(null, src, prio);
                else if (update.getIp() != null) player.updateIp(update.getIp(), src, prio);

                String name = update.getName() != null ? update.getName() : player.getName();
                applyPendingOnline(player, name);
            }
        } finally { endUpdate(); }
        notifyListeners();
    }

    public synchronized void applySnapshot(PlayerSnapshot snapshot) {
        boolean fresh = snapshot.presenceCurrent(System.currentTimeMillis());
        Map<UUID, PlayerSnapshot.Presence> observed = BrowserSafeState.map();
        for (PlayerSnapshot.Player player : snapshot.players()) observed.put(player.uuid(), player.presence());
        presenceObservation = new PresenceObservation(snapshot, Map.copyOf(observed));
        Set<UUID> retained = new HashSet<>();
        Set<UUID> listed = new HashSet<>();
        PlayerUpdateBatch batch = new PlayerUpdateBatch("api", snapshot.availability().status() == PlayerSnapshot.Status.STOPPED ? 50 : 30);
        for (PlayerSnapshot.Player player : snapshot.players()) {
            listed.add(player.uuid());
            PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(player.uuid(), player.name());
            if (fresh && player.presence() != PlayerSnapshot.Presence.UNKNOWN) {
                update.setOnline(player.presence() == PlayerSnapshot.Presence.ONLINE);
                retained.add(player.uuid());
            }
            if (player.operator() != null) update.setOp(player.operator());
            if (player.ping() != null) update.setPing(player.ping());
            batch.add(update);
        }
        if (fresh && snapshot.complete()) for (UnifiedPlayer player : registry.getAll()) {
            if (listed.contains(player.getUuid())) continue;
            PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(player.getUuid(), player.getName());
            update.setOnline(false);
            retained.add(player.getUuid());
            batch.add(update);
        }
        beginNotificationBatch();
        try {
            releaseOnlineSource("api", retained);
            submitUpdate(batch);
        } finally { endNotificationBatch(); }
    }

    public synchronized void renewSnapshot(PlayerSnapshot snapshot) {
        PresenceObservation current = presenceObservation;
        if (current != null && current.snapshot().stamp().equals(snapshot.stamp())
                && (current.snapshot().capturedAt() != snapshot.capturedAt() || current.snapshot().freshUntil() != snapshot.freshUntil())) {
            presenceObservation = new PresenceObservation(snapshot, current.players());
        }
    }

    public synchronized void clearSnapshot() {
        presenceObservation = null;
        beginNotificationBatch();
        try {
            releaseOnlineSource("api", Set.of());
        } finally { endNotificationBatch(); }
    }

    public boolean snapshotOnline(UUID playerId) {
        PresenceObservation current = presenceObservation;
        return current != null && current.players().get(playerId) == PlayerSnapshot.Presence.ONLINE;
    }

    private synchronized void applyPresence(UnifiedPlayer player) {
        PresenceObservation current = presenceObservation;
        if (current != null && current.snapshot().presenceCurrent(System.currentTimeMillis())) {
            PlayerSnapshot.Presence presence = current.players().get(player.getUuid());
            if (presence == null && current.snapshot().complete()) presence = PlayerSnapshot.Presence.OFFLINE;
            if (presence != null && presence != PlayerSnapshot.Presence.UNKNOWN) {
                player.updateOnline(presence == PlayerSnapshot.Presence.ONLINE, "api",
                        current.snapshot().availability().status() == PlayerSnapshot.Status.STOPPED ? 50 : 30);
            }
        }
        if (reSyncComplete && System.currentTimeMillis() < reSyncUntil) {
            player.updateOnline(reSyncPresence.getOrDefault(player.getUuid(), false), "resync", 40);
        }
    }

    public synchronized void applyReSyncPresence(Map<UUID, PresencePlayer> updates, boolean baseline, long until) {
        if (!baseline && !reSyncComplete) return;
        reSyncUntil = until;
        PlayerUpdateBatch batch = new PlayerUpdateBatch("resync", 40);
        boolean wasComplete = reSyncComplete;
        if (baseline) {
            reSyncComplete = true;
            reSyncPresence.clear();
        }
        updates.forEach((id, value) -> {
            reSyncPresence.put(id, value.online());
            addPresenceUpdate(batch, id, value.name(), value.online());
        });
        if (baseline) {
            for (UnifiedPlayer player : registry.getAll()) {
                if (!updates.containsKey(player.getUuid())) addPresenceUpdate(batch, player.getUuid(), player.getName(), false);
            }
        }
        if (!wasComplete || !batch.getUpdates().isEmpty()) submitUpdate(batch);
    }

    private void addPresenceUpdate(PlayerUpdateBatch batch, UUID id, String name, boolean online) {
        UnifiedPlayer current = registry.get(id);
        if (current != null && current.onlineMatches("resync", online) && Objects.equals(current.getName(), name)) return;
        PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(id, name);
        update.setOnline(online);
        batch.add(update);
    }

    public synchronized void renewReSyncPresence(long until) {
        reSyncUntil = until;
    }

    public synchronized void clearReSyncPresence() {
        if (!reSyncComplete) return;
        reSyncComplete = false;
        reSyncPresence.clear();
        reSyncUntil = 0;
        beginNotificationBatch();
        try {
            releaseOnlineSource("resync", Set.of());
        } finally { endNotificationBatch(); }
    }

    public void releaseOnlineSource(String source, Set<UUID> retained) {
        boolean changed = false;
        beginUpdate();
        try {
            for (UnifiedPlayer player : registry.getAll()) {
                if (!retained.contains(player.getUuid())) changed |= player.releaseOnline(source);
            }
        } finally { endUpdate(); }
        if (changed) notifyListeners();
    }

    public void shutdown() {
        for (IPlayerSource source : snapshot(sources)) {
            source.disable();
        }
        sources.clear();
        executors.clear();
        listeners.clear();
        changes.clear();
        pendingOnlineByName.clear();
        presenceObservation = null;
    }

    public UUID resolveUuid(String name) {
        if (name == null || name.isBlank()) return null;
        for (UnifiedPlayer p : registry.getAll()) {
            String n = p.getName();
            if (n != null && n.equalsIgnoreCase(name)) return p.getUuid();
        }
        return null;
    }

    public void markOnlineByName(String name, String ip, long lastSeen, String source, int priority) {
        if (name == null || name.isBlank()) return;
        UUID uuid = resolveUuid(name);
        if (uuid != null) {
            PlayerUpdateBatch batch = new PlayerUpdateBatch(source, priority);
            PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(uuid, name);
            update.setOnline(true);
            if (ip != null && !ip.isBlank()) update.setIp(ip);
            if (lastSeen > 0 && "world".equalsIgnoreCase(source)) update.setLastSeen(lastSeen);
            batch.add(update);
            submitUpdate(batch);
            return;
        }
        pendingOnlineByName.put(name.toLowerCase(Locale.ROOT), new PendingOnline(ip, lastSeen, source, priority));
    }

    public void clearPendingOnline(String name) {
        if (name == null || name.isBlank()) return;
        pendingOnlineByName.remove(name.toLowerCase(Locale.ROOT));
    }

    private void applyPendingOnline(UnifiedPlayer player, String name) {
        if (name == null || name.isBlank()) return;
        PendingOnline pending = pendingOnlineByName.remove(name.toLowerCase(Locale.ROOT));
        if (pending == null) return;
        if (pending.lastSeen > 0 && "world".equalsIgnoreCase(pending.source)) {
            player.updateLastSeen(pending.lastSeen, pending.source, pending.priority);
        }
        if (pending.ip != null && !pending.ip.isBlank()) player.updateIp(pending.ip, pending.source, pending.priority);
        player.updateOnline(true, pending.source, pending.priority);
    }

    public void ensurePlayer(UUID uuid, String name, String source, int priority) {
        if (uuid == null) return;
        PlayerUpdateBatch batch = new PlayerUpdateBatch(source, priority);
        PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(uuid, name);
        batch.add(update);
        submitUpdate(batch);
    }

    public void applyBatch(PlayerUpdateBatch batch) {
        submitUpdate(batch);
    }

    public Async<Void> executeAction(UnifiedPlayer player, String actionType, Object... args) {
        ReLog.logger(LogTypes.MINECRAFT).source(LogSource.player(player.getUuid().toString(), player.getName() == null ? player.getUuid().toString() : player.getName())).component(PlayerService.class).operation("Run Player Action").with("action", actionType).info("Player action requested");
        List<IActionExecutor> candidates = snapshot(executors).stream()
                .filter(e -> {
                    boolean can = e.canExecute(actionType);
                    return can;
                })
                .sorted(Comparator.comparingInt(IActionExecutor::getPriority).reversed())
                .toList();

        if (candidates.isEmpty()) {
            ReLog.logger(LogTypes.MINECRAFT).source(LogSource.player(player.getUuid().toString(), player.getName() == null ? player.getUuid().toString() : player.getName())).component(PlayerService.class).operation("Run Player Action").with("action", actionType).error("No player action handler is available");
            return Async.failed(new IllegalStateException("No executor found for action: " + actionType));
        }

        IActionExecutor selected = candidates.getFirst();
        return selected.execute(player, actionType, args);
    }

    public boolean supportsAction(String actionType) {
        return actionType != null && snapshot(executors).stream().anyMatch(executor -> executor.canExecute(actionType));
    }
    
    public void addListener(Consumer<List<UnifiedPlayer>> listener) {
        listeners.add(listener);
    }

    public void onChange(Runnable listener) {
        changes.add(listener);
    }

    public synchronized void beginNotificationBatch() {
        notificationBatchDepth++;
    }

    public void endNotificationBatch() {
        boolean notify;
        synchronized (this) {
            if (notificationBatchDepth > 0) notificationBatchDepth--;
            notify = notificationBatchDepth == 0;
            if (notify) notificationPending = false;
        }
        if (notify) dispatchListeners();
    }

    private synchronized void beginUpdate() { updating++; }

    private synchronized void endUpdate() {
        revision++;
        updating--;
    }

    public long revision() { return updating == 0 ? revision : -1L; }

    private void notifyListeners() {
        synchronized (this) {
            if (notificationBatchDepth > 0) {
                notificationPending = true;
                return;
            }
        }
        dispatchListeners();
    }

    private void dispatchListeners() {
        for (Runnable listener : snapshot(changes)) listener.run();
        if (listeners.isEmpty()) return;
        List<UnifiedPlayer> allPlayers = registry.getAll();
        for (Consumer<List<UnifiedPlayer>> listener : snapshot(listeners)) {
            listener.accept(allPlayers);
        }
    }

    private static <T> List<T> snapshot(List<T> values) {
        synchronized (values) {
            return List.copyOf(values);
        }
    }
    
    public PlayerRegistry getRegistry() {
        return registry;
    }
}
