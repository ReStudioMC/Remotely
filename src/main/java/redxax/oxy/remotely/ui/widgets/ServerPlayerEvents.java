package redxax.oxy.remotely.ui.widgets;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.resync.network.NetworkEvent;
import restudio.resync.network.NetworkPlayerLifecycle;
import restudio.resync.network.NetworkPlayerLifecycleType;

import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

public final class ServerPlayerEvents {
    public record Event(UUID playerId, String name, boolean joined, String scope, boolean authoritative, long createdAt) { }
    private record ScopedPlayer(String scope, UUID playerId) { }
    private record PendingPlayerLeave(UnifiedPlayer player, long createdAt) { }
    private record RecentNetworkLifecycle(boolean joined, long occurredAt) { }

    private static final long PLAYER_STABILITY_MS = 750L;
    private static final long NETWORK_TRANSFER_GRACE_MS = 5_000L;
    private static final long AUTHORITATIVE_EVENT_WINDOW_MS = 30_000L;
    private static final long EVENT_DURATION_MS = 4_200L;
    private final Function<String, String> scopeOf;
    private final Predicate<String> usesNetworkEvents;
    private final BiConsumer<String, List<UnifiedPlayer>> playersChanged;
    private final Consumer<Event> emitted;
    private final Map<String, Map<UUID, UnifiedPlayer>> knownPlayers = new HashMap<>();
    private final Map<String, Map<UUID, UnifiedPlayer>> observedPlayers = new HashMap<>();
    private final Map<String, Long> observedPlayersSince = new HashMap<>();
    private final Set<String> initializedPlayers = new HashSet<>();
    private final Map<ScopedPlayer, PendingPlayerLeave> pendingPlayerLeaves = new LinkedHashMap<>();
    private final Map<ScopedPlayer, RecentNetworkLifecycle> recentNetworkLifecycles = new HashMap<>();
    private final Deque<Event> events = BrowserSafeState.deque();
    private final NetworkPlayerNotificationSource networkEvents = new NetworkPlayerNotificationSource();

    public ServerPlayerEvents(Function<String, String> scope, Predicate<String> usesNetworkEvents,
                              BiConsumer<String, List<UnifiedPlayer>> playersChanged, Consumer<Event> emitted) {
        this.scopeOf = Objects.requireNonNull(scope);
        this.usesNetworkEvents = Objects.requireNonNull(usesNetworkEvents);
        this.playersChanged = Objects.requireNonNull(playersChanged);
        this.emitted = Objects.requireNonNull(emitted);
    }

    public void accept(String target, PlayerManagerController.PlayerListSnapshot snapshot, long now) {
        String id = Objects.requireNonNull(target);
        Objects.requireNonNull(snapshot);
        if (!snapshot.presenceKnown()) {
            knownPlayers.remove(id);
            publishPlayers(id, Map.of());
            observedPlayers.remove(id);
            observedPlayersSince.remove(id);
            initializedPlayers.remove(id);
            String scope = scopeOf.apply(id);
            pendingPlayerLeaves.keySet().removeIf(player -> player.scope().equals(scope));
            return;
        }
        Map<UUID, UnifiedPlayer> current = new LinkedHashMap<>();
        for (UnifiedPlayer player : snapshot.players()) {
            if (player != null && player.getUuid() != null && snapshot.onlinePlayers().contains(player.getUuid())) {
                current.put(player.getUuid(), player);
            }
        }
        if (snapshot.baseline() || !initializedPlayers.contains(id)) {
            observedPlayers.remove(id);
            observedPlayersSince.remove(id);
            knownPlayers.put(id, current);
            initializedPlayers.add(id);
            String scope = scopeOf.apply(id);
            pendingPlayerLeaves.keySet().removeIf(player -> player.scope().equals(scope));
            publishPlayers(id, current);
            return;
        }
        if (knownPlayers.getOrDefault(id, Map.of()).keySet().equals(current.keySet())) {
            observedPlayers.remove(id);
            observedPlayersSince.remove(id);
            knownPlayers.put(id, current);
            publishPlayers(id, current);
            return;
        }
        Map<UUID, UnifiedPlayer> observed = observedPlayers.get(id);
        if (observed == null || !observed.keySet().equals(current.keySet())) observedPlayersSince.put(id, now);
        observedPlayers.put(id, current);
    }

    public void tick(long now) {
        recentNetworkLifecycles.entrySet().removeIf(entry -> now - entry.getValue().occurredAt() > AUTHORITATIVE_EVENT_WINDOW_MS);
        Set<String> settledScopes = new HashSet<>();
        for (Map.Entry<String, Map<UUID, UnifiedPlayer>> entry : new ArrayList<>(observedPlayers.entrySet())) {
            String id = entry.getKey();
            long observedSince = observedPlayersSince.getOrDefault(id, now);
            if (now - observedSince < PLAYER_STABILITY_MS) continue;
            String scope = scopeOf.apply(id);
            if (!settledScopes.add(scope)) continue;
            Set<String> scopeIds = playerScopeIds(scope);
            long scopeObservedSince = scopeIds.stream().filter(observedPlayers::containsKey).mapToLong(scopeId -> observedPlayersSince.getOrDefault(scopeId, now)).max().orElse(now);
            if (now - scopeObservedSince < PLAYER_STABILITY_MS) continue;
            Map<UUID, UnifiedPlayer> previous = scopedPlayers(scopeIds, knownPlayers);
            Map<UUID, UnifiedPlayer> observed = scopedPlayers(scopeIds, observedPlayers);
            reconcilePlayerEvents(scope, previous, observed, now);
            for (String scopeId : scopeIds) {
                Map<UUID, UnifiedPlayer> scopePlayers = observedPlayers.get(scopeId);
                if (scopePlayers == null || !initializedPlayers.contains(scopeId)) continue;
                knownPlayers.put(scopeId, scopePlayers);
                observedPlayers.remove(scopeId);
                observedPlayersSince.remove(scopeId);
                publishPlayers(scopeId, scopePlayers);
            }
        }
        flushPendingPlayerLeaves(now);
    }

    public long nextWorkAt() {
        long next = Long.MAX_VALUE;
        if (!observedPlayersSince.isEmpty()) {
            Map<String, Long> due = new HashMap<>();
            observedPlayersSince.forEach((id, since) -> due.merge(scopeOf.apply(id), since + PLAYER_STABILITY_MS, Math::max));
            for (long deadline : due.values()) next = Math.min(next, deadline);
        }
        for (PendingPlayerLeave leave : pendingPlayerLeaves.values()) next = Math.min(next, leave.createdAt() + NETWORK_TRANSFER_GRACE_MS);
        Event event = events.peekFirst();
        if (event != null) next = Math.min(next, event.createdAt() + EVENT_DURATION_MS + 1);
        return next;
    }

    private Set<String> playerScopeIds(String scope) {
        Set<String> ids = new HashSet<>(knownPlayers.keySet());
        ids.addAll(observedPlayers.keySet());
        return ids.stream().filter(id -> scopeOf.apply(id).equals(scope)).collect(Collectors.toSet());
    }

    private Map<UUID, UnifiedPlayer> scopedPlayers(Set<String> scopeIds, Map<String, Map<UUID, UnifiedPlayer>> source) {
        Map<UUID, UnifiedPlayer> players = new LinkedHashMap<>();
        for (String scopeId : scopeIds) {
            players.putAll(source.getOrDefault(scopeId, knownPlayers.getOrDefault(scopeId, Map.of())));
        }
        return players;
    }

    private void reconcilePlayerEvents(String scope, Map<UUID, UnifiedPlayer> previous, Map<UUID, UnifiedPlayer> observed, long now) {
        if (usesNetworkEvents.test(scope)) {
            for (UUID playerId : observed.keySet()) pendingPlayerLeaves.remove(new ScopedPlayer(scope, playerId));
            return;
        }
        for (UnifiedPlayer player : observed.values()) {
            if (previous.containsKey(player.getUuid())) continue;
            PendingPlayerLeave pending = pendingPlayerLeaves.remove(new ScopedPlayer(scope, player.getUuid()));
            if (pending == null && !matchesRecentNetworkLifecycle(scope, player.getUuid(), true)) enqueuePlayerEvent(scope, player, true, now);
        }
        for (UnifiedPlayer player : previous.values()) {
            if (observed.containsKey(player.getUuid())) continue;
            if (matchesRecentNetworkLifecycle(scope, player.getUuid(), false)) continue;
            if (scope.startsWith("network:")) {
                pendingPlayerLeaves.putIfAbsent(new ScopedPlayer(scope, player.getUuid()), new PendingPlayerLeave(player, now));
            } else {
                enqueuePlayerEvent(scope, player, false, now);
            }
        }
    }

    private void flushPendingPlayerLeaves(long now) {
        List<ScopedPlayer> expired = pendingPlayerLeaves.entrySet().stream()
                .filter(entry -> now - entry.getValue().createdAt() >= NETWORK_TRANSFER_GRACE_MS).map(Map.Entry::getKey).toList();
        for (ScopedPlayer player : expired) {
            if (usesNetworkEvents.test(player.scope())) {
                pendingPlayerLeaves.remove(player);
                continue;
            }
            PendingPlayerLeave pending = pendingPlayerLeaves.remove(player);
            if (pending == null) continue;
            Map<UUID, UnifiedPlayer> observed = scopedPlayers(playerScopeIds(player.scope()), observedPlayers);
            if (!observed.containsKey(player.playerId()) && !matchesRecentNetworkLifecycle(player.scope(), player.playerId(), false)) {
                enqueuePlayerEvent(player.scope(), pending.player(), false, now);
            }
        }
    }

    private boolean matchesRecentNetworkLifecycle(String scope, UUID playerId, boolean joined) {
        RecentNetworkLifecycle recent = recentNetworkLifecycles.get(new ScopedPlayer(scope, playerId));
        return recent != null && recent.joined() == joined;
    }

    public void acceptNetwork(NetworkEvent event, long now) {
        networkEvents.accept(event, now).ifPresent(lifecycle -> applyNetworkLifecycle(event.networkId(), lifecycle, now));
    }

    private void applyNetworkLifecycle(String networkId, NetworkPlayerLifecycle lifecycle, long now) {
        boolean joined = lifecycle.type() == NetworkPlayerLifecycleType.JOINED;
        String scope = "network:" + networkId;
        ScopedPlayer player = new ScopedPlayer(scope, lifecycle.playerId());
        recentNetworkLifecycles.entrySet().removeIf(entry -> lifecycle.occurredAt() - entry.getValue().occurredAt() > AUTHORITATIVE_EVENT_WINDOW_MS);
        pendingPlayerLeaves.remove(player);
        recentNetworkLifecycles.put(player, new RecentNetworkLifecycle(joined, lifecycle.occurredAt()));
        events.removeIf(event -> !event.authoritative() && event.scope().equals(scope) && event.playerId().equals(lifecycle.playerId()));
        enqueuePlayerEvent(scope, lifecycle.playerId(), lifecycle.playerName(), joined, true, now);
    }

    private void publishPlayers(String target, Map<UUID, UnifiedPlayer> players) {
        playersChanged.accept(target, List.copyOf(players.values()));
    }

    private void enqueuePlayerEvent(String scope, UnifiedPlayer player, boolean joined, long now) {
        enqueuePlayerEvent(scope, player.getUuid(), player.getName(), joined, false, now);
    }

    private void enqueuePlayerEvent(String scope, UUID playerId, String playerName, boolean joined, boolean authoritative, long now) {
        String name = playerName == null || playerName.isBlank() ? "Unknown" : playerName;
        while (events.size() >= 2) events.pollFirst();
        Event event = new Event(playerId, name, joined, scope, authoritative, now);
        events.add(event);
        emitted.accept(event);
    }

    public List<Event> currentEvents(long now) {
        Event event = events.peekFirst();
        while (event != null && now - event.createdAt() > EVENT_DURATION_MS) {
            events.pollFirst();
            event = events.peekFirst();
        }
        return List.copyOf(events);
    }

    public List<UnifiedPlayer> players(String target) {
        return List.copyOf(knownPlayers.getOrDefault(target, Map.of()).values());
    }

    public boolean hasPresence(String target) {
        return initializedPlayers.contains(target);
    }

    public void forget(String target) {
        String selectedScope = scopeOf.apply(target);
        pendingPlayerLeaves.keySet().removeIf(player -> player.scope().equals(selectedScope));
        knownPlayers.remove(target);
        observedPlayers.remove(target);
        observedPlayersSince.remove(target);
        initializedPlayers.remove(target);
    }

    public void clear() {
        knownPlayers.clear();
        observedPlayers.clear();
        observedPlayersSince.clear();
        initializedPlayers.clear();
        pendingPlayerLeaves.clear();
        recentNetworkLifecycles.clear();
        events.clear();
        networkEvents.clear();
    }
}
