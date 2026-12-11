package redxax.oxy.remotely.data.player.management;

import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;

import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerEventRecord;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.player.PlayerFacetMetadata;
import redxax.oxy.remotely.data.flow.player.PlayerSessionRecord;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rebase.minecraft.player.PlayerData;
import redxax.oxy.remotely.data.playerdata.PlayerDataManager;
import redxax.oxy.remotely.data.playerdata.sources.PlayerDataFailure;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import restudio.rescreen.platform.Async;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.Set;
import java.util.EnumSet;

public final class PlayerManagementService {
    private final PlayerDataManager dataManager;
    private final IPlayerHistoryProvider historyProvider;
    private final Function<UUID, PlayerDossier> dossierGetter;
    private final Consumer<UUID> dossierRequester;
    private final Supplier<Boolean> reSyncReady;
    private final LocalPlayerManagementProvider localProvider;
    private final Map<UUID, Entry> entries = BrowserSafeState.map();
    private final TaskScheduler scheduler;
    private TaskScheduler.ScheduledTask pollingTask;
    private final BrowserSafeState.LongValue dataEpoch = new BrowserSafeState.LongValue();
    private volatile boolean closed;

    public PlayerManagementService(PlayerDataManager dataManager, IPlayerHistoryProvider historyProvider, Function<UUID, PlayerDossier> dossierGetter,
                                   Consumer<UUID> dossierRequester, Supplier<Boolean> reSyncReady) {
        this(dataManager, historyProvider, dossierGetter, dossierRequester, reSyncReady, TaskSchedulers.current());
    }

    public PlayerManagementService(PlayerDataManager dataManager, IPlayerHistoryProvider historyProvider, Function<UUID, PlayerDossier> dossierGetter,
                                   Consumer<UUID> dossierRequester, Supplier<Boolean> reSyncReady, TaskScheduler scheduler) {
        this.dataManager = dataManager;
        this.historyProvider = historyProvider;
        this.dossierGetter = dossierGetter;
        this.dossierRequester = dossierRequester;
        this.reSyncReady = reSyncReady;
        this.localProvider = new LocalPlayerManagementProvider();
        this.scheduler = scheduler == null ? TaskScheduler.unavailable() : scheduler;
    }

    public Subscription subscribe(UnifiedPlayer player, Consumer<PlayerManagementSnapshot> listener) {
        return subscribe(player, listener, false, true);
    }

    public Subscription prewarm(UnifiedPlayer player, Consumer<PlayerManagementSnapshot> listener, boolean requestDossier) {
        return subscribe(player, listener, true, requestDossier);
    }

    private Subscription subscribe(UnifiedPlayer player, Consumer<PlayerManagementSnapshot> listener, boolean warm, boolean requestDossier) {
        Entry attached;
        boolean reuse;
        while (true) {
            if (closed) throw new IllegalStateException("Player Management Is Closed");
            attached = entries.computeIfAbsent(player.getUuid(), ignored -> entry(player));
            synchronized (attached) {
                if (!current(attached)) continue;
                admitData(attached);
                reuse = (warm || attached.warmListeners != 0) && attached.lastDataRefreshAt != 0 && attached.player.isOnline() == player.isOnline()
                        && Objects.equals(attached.player.getName(), player.getName());
                attached.player = player;
                if (warm) attached.warmListeners++;
                attached.listeners.add(listener);
                break;
            }
        }
        Entry entry = attached;
        Subscription subscription = () -> {
            synchronized (entry) {
                if (!entry.listeners.remove(listener)) return;
                if (warm) entry.warmListeners--;
                entry.pending.remove(listener);
                if (entry.listeners.isEmpty()) {
                    entry.generation.incrementAndGet();
                    entry.refreshing.set(false);
                    entry.forceAfterRefresh.set(false);
                    entry.dataPending = false;
                    entry.dataLoading = false;
                    entry.pending.clear();
                    entries.remove(player.getUuid(), entry);
                }
            }
            stopPollingIfIdle();
        };
        try {
            ensurePolling();
            synchronized (entry) {
                if (entry.snapshot != null) dispatch(entry, listener, entry.snapshot);
            }
            if (!reuse) refresh(entry, player, false, true, requestDossier);
            return subscription;
        } catch (RuntimeException | Error failure) {
            try { subscription.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public PlayerManagementSnapshot getSnapshot(UnifiedPlayer player) {
        Entry entry = entries.get(player.getUuid());
        if (entry == null) return initial(player);
        synchronized (entry) {
            admitData(entry);
            if (syncLocal(entry)) rebuild(entry, entry.generation.get());
            syncDossier(entry, entry.generation.get());
            return entry.dataEpoch == dataEpoch.get() && entry.snapshot != null ? entry.snapshot : initial(player);
        }
    }

    public Async<PlayerDataContribution> statistics(UUID player, String name, boolean force) {
        if (closed) return Async.failed(new IllegalStateException("Player Management Is Closed"));
        return dataManager.statistics(player, name, force ? 0L : 60000L).thenApply(value -> {
            if (closed) throw new IllegalStateException("Player Management Is Closed");
            return value == null ? null : new PlayerDataContribution(value.data(), Set.of(PlayerSection.STATS), value.source(), value.readAt(), 0L, 0L);
        });
    }

    public void refresh(UnifiedPlayer player, boolean force) {
        if (closed) return;
        Entry entry = entries.computeIfAbsent(player.getUuid(), ignored -> entry(player));
        refresh(entry, player, force, false);
    }

    private boolean current(Entry entry) { return !closed && entries.get(entry.player.getUuid()) == entry; }

    private void refresh(Entry entry, UnifiedPlayer player, boolean force, boolean subscribed) {
        refresh(entry, player, force, subscribed, true);
    }

    private void refresh(Entry entry, UnifiedPlayer player, boolean force, boolean subscribed, boolean requestDossier) {
        long generation;
        synchronized (entry) {
            if (!current(entry) || subscribed && entry.listeners.isEmpty()) return;
            admitData(entry);
            entry.player = player;
            if (!entry.refreshing.compareAndSet(false, true)) {
                if (force) entry.forceAfterRefresh.set(true);
                return;
            }
            generation = entry.generation.incrementAndGet();
            entry.lastDataRefreshAt = System.currentTimeMillis();
            entry.dataPending = true;
            entry.dataLoading = false;
        }
        try {
            scheduler.schedule(() -> {
                synchronized (entry) {
                    if (!current(entry)) return;
                    admitData(entry);
                    if (!entry.refreshing.get() || generation != entry.generation.get()) return;
                    entry.dataLoading = entry.dataPending && entry.localData == null;
                    rebuild(entry, generation);
                }
            }, Duration.ofMillis(300));
        } catch (RuntimeException error) {
            entry.dataLoading = false;
        }
        if (requestDossier) {
            try { dossierRequester.accept(player.getUuid()); }
            catch (RuntimeException error) { entry.dataFailure = "Live Data Needs RCON Or ReSync"; }
        }

        long minInterval = force ? 0L : 2000L;
        Async<PlayerDataContribution> request;
        try { request = localProvider.refresh(player.getUuid(), player.getName(), player.isOnline(), minInterval); }
        catch (RuntimeException error) { request = Async.failed(PlayerDataFailure.from(error)); }
        Async<PlayerDataContribution> dataFuture = AsyncTools.withTimeout(request, scheduler, Duration.ofSeconds(4));
        dataFuture.whenComplete((contribution, error) -> {
            synchronized (entry) {
                if (!current(entry)) return;
                admitData(entry);
                if (generation != entry.generation.get()) return;
                entry.dataPending = false;
                entry.dataLoading = false;
                if (error == null && contribution != null && contribution.data() != null) {
                    entry.localData = contribution.data();
                    entry.localSource = contribution.source();
                    entry.localUpdatedAt = contribution.updatedAt();
                    entry.localSections = contribution.sections();
                    entry.dataFailure = dataManager.getFailure(player.getUuid());
                } else entry.dataFailure = dataManager.getFailure(player.getUuid()) != null ? dataManager.getFailure(player.getUuid())
                        : PlayerDataFailure.from(error).getMessage();
                rebuild(entry, generation);
            }
        });

        Async<List<PlayerSession>> historyRequest;
        try { historyRequest = historyProvider == null ? Async.completed(List.of()) : historyProvider.getSessions(player.getUuid()); }
        catch (RuntimeException error) { historyRequest = Async.failed(error); }
        if (historyRequest == null) historyRequest = Async.failed(new IllegalStateException("History Unavailable"));
        Async<List<PlayerSession>> boundedHistory = AsyncTools.withTimeout(historyRequest, scheduler, Duration.ofSeconds(5));
        Async<List<PlayerSession>> historyFuture = AsyncTools.withTimeout(boundedHistory, scheduler, Duration.ofSeconds(2));
        Consumer<Async<List<PlayerSession>>> receiveHistory = future -> future.whenComplete((sessions, error) -> {
            synchronized (entry) {
                if (!current(entry) || generation != entry.generation.get()) return;
                if (error == null && sessions != null) {
                    entry.sessions = List.copyOf(sessions);
                    entry.historyFailure = null;
                } else entry.historyFailure = "History Is Unavailable";
                rebuild(entry, generation);
            }
        });
        receiveHistory.accept(historyFuture);
        receiveHistory.accept(boundedHistory);

        Async.allOf(dataFuture.handle((value, error) -> null), historyFuture.handle((value, error) -> null)).whenComplete((ignored, error) -> {
            synchronized (entry) {
                if (!current(entry)) return;
                admitData(entry);
                if (generation != entry.generation.get()) return;
                entry.refreshing.set(false);
                if (entry.forceAfterRefresh.getAndSet(false)) refresh(entry, entry.player, true, true);
            }
        });
        syncDossier(entry, generation);
    }

    public void invalidateData() {
        dataEpoch.incrementAndGet();
        for (Entry entry : entries.values()) {
            synchronized (entry) {
                admitData(entry);
                rebuild(entry, entry.generation.get());
            }
        }
    }

    private void admitData(Entry entry) {
        long epoch = dataEpoch.get();
        if (entry.dataEpoch == epoch) return;
        entry.dataEpoch = epoch;
        entry.generation.incrementAndGet();
        entry.refreshing.set(false);
        entry.forceAfterRefresh.set(false);
        entry.dataPending = false;
        entry.dataLoading = false;
        entry.localData = null;
        entry.localSource = null;
        entry.localUpdatedAt = 0L;
        entry.localSections = Set.of();
        entry.dataFailure = null;
        entry.localFailure = null;
        entry.lastDataRefreshAt = 0L;
        entry.snapshot = null;
        entry.merged = null;
        blockReSync(entry);
    }

    private Entry entry(UnifiedPlayer player) {
        Entry entry = new Entry(player);
        synchronized (entry) { admitData(entry); }
        return entry;
    }

    private void blockReSync(Entry entry) {
        PlayerDossier cached = dossierGetter.apply(entry.player.getUuid());
        PlayerDossier dossier = cached == null ? entry.dossier : cached;
        entry.blockedFacet = dossier == null ? null : dossier.getFacets().get("playerData");
        entry.facetOwner = entry.blockedFacet == null ? null : entry.blockedFacet.getInventoryStreamId();
        entry.facetFloor = entry.blockedFacet == null ? 0L : Math.max(0L, entry.blockedFacet.getUpdatedAt());
        entry.reSyncBlocked = true;
        entry.projection = new Projection(null, null, null);
    }

    public boolean currentReSync(UnifiedPlayer player) {
        if (closed) return false;
        Entry entry = entries.computeIfAbsent(player.getUuid(), ignored -> entry(player));
        synchronized (entry) {
            admitData(entry);
            long generation = entry.generation.get();
            syncDossier(entry, generation);
            return reSyncReady.get() && entry.dossier != null && entry.dossier.isOnline() && reSyncData(entry, generation) != null
                    && entry.dataEpoch == dataEpoch.get();
        }
    }

    public void shutdown() {
        closed = true;
        if (pollingTask != null) pollingTask.cancel();
        for (Entry entry : entries.values()) {
            synchronized (entry) {
                entry.generation.incrementAndGet();
                entry.forceAfterRefresh.set(false);
                entry.listeners.clear();
                entry.pending.clear();
            }
        }
        entries.clear();
    }

    private synchronized void ensurePolling() {
        if (closed) return;
        if (pollingTask != null && !pollingTask.isCancelled()) return;
        try { pollingTask = scheduler.scheduleAtFixedRate(this::poll, Duration.ofMillis(250), Duration.ofMillis(250)); }
        catch (RuntimeException error) { pollingTask = null; }
    }

    private synchronized void stopPollingIfIdle() {
        if (entries.values().stream().anyMatch(entry -> !entry.listeners.isEmpty()) || pollingTask == null) return;
        pollingTask.cancel();
        pollingTask = null;
    }

    private void poll() {
        if (!Presentation.active()) return;
        long now = System.currentTimeMillis();
        for (Entry entry : entries.values()) {
            if (!current(entry) || entry.listeners.isEmpty()) continue;
            UnifiedPlayer retry = null;
            boolean warming;
            synchronized (entry) {
                admitData(entry);
                if (syncLocal(entry)) rebuild(entry, entry.generation.get());
                warming = entry.listeners.size() <= entry.warmListeners;
                if (warming) {
                    if (reSyncReady.get() != entry.lastTransportConnected) rebuild(entry, entry.generation.get());
                    syncDossier(entry, entry.generation.get());
                    boolean available = entry.snapshot != null && entry.snapshot.equipmentData() != null;
                    if (!available && !entry.refreshing.get() && now - entry.lastDataRefreshAt >= 5000L) retry = entry.player;
                }
            }
            if (warming) {
                if (retry != null) refresh(entry, retry, false, true, false);
                continue;
            }
            boolean online = entry.player.isOnline();
            if (entry.lastOnline && !online) {
                entry.lastOnline = false;
                if (entry.refreshing.get()) entry.forceAfterRefresh.set(true);
                else refresh(entry, entry.player, true, true);
                continue;
            }
            entry.lastOnline = online;
            boolean connected = reSyncReady.get();
            if (connected != entry.lastTransportConnected) rebuild(entry, entry.generation.get());
            syncDossier(entry, entry.generation.get());
            PlayerDataContribution reSync = reSyncData(entry, entry.generation.get());
            boolean needsFallback = !reSyncReady.get() || reSync == null || !reSync.sections().containsAll(EnumSet.of(PlayerSection.OVERVIEW, PlayerSection.INVENTORY, PlayerSection.ENDER_CHEST, PlayerSection.EFFECTS));
            boolean retrySaved = !online && (entry.localData == null || entry.dataFailure != null);
            if (!entry.refreshing.get() && (online && needsFallback || retrySaved) && now - entry.lastDataRefreshAt >= (online && entry.dataFailure == null ? 2000L : 5000L)) {
                entry.lastDataRefreshAt = now;
                refresh(entry, entry.player, false, true);
            }
        }
    }

    private boolean syncLocal(Entry entry) {
        UUID uuid = entry.player.getUuid();
        PlayerData data = dataManager.getCached(uuid);
        String reason = dataManager.getFailure(uuid);
        String source = dataManager.getSource(uuid);
        if (data == entry.localData && Objects.equals(reason, entry.localFailure) && Objects.equals(source, entry.localSource)) return false;
        entry.localFailure = reason;
        if (data != null) {
            entry.localData = data;
            entry.localSource = source;
            entry.localUpdatedAt = dataManager.getLastRefreshAt(uuid);
            entry.localSections = localProvider.sections(source, data);
            entry.dataLoading = false;
        }
        entry.dataFailure = reason;
        if (data == null && !entry.dataPending && reason == null) entry.dataFailure = "Player Data Is Unavailable";
        return true;
    }

    private void syncDossier(Entry entry, long generation) {
        synchronized (entry) {
            if (!current(entry) || generation != entry.generation.get()) return;
            PlayerDossier next = dossierGetter.apply(entry.player.getUuid());
            if (next == entry.observedDossier) return;
            entry.observedDossier = next;
            if (entry.dossierAtDisconnect == null && sameDossier(entry.dossier, next)) return;
            entry.dossier = next;
            rebuild(entry, generation);
        }
    }

    private static boolean sameDossier(PlayerDossier previous, PlayerDossier next) {
        if (previous == next) return true;
        if (previous == null || next == null || !Objects.equals(previous.getPlayerId(), next.getPlayerId())
                || !Objects.equals(previous.getPlayerName(), next.getPlayerName()) || previous.isOnline() != next.isOnline()
                || previous.getFirstSeenAt() != next.getFirstSeenAt() || previous.getLastSeenAt() != next.getLastSeenAt()
                || previous.getTotalPlayTimeMs() != next.getTotalPlayTimeMs() || !sameSession(previous.getActiveSession(), next.getActiveSession())
                || !sameSessions(previous.getSessions(), next.getSessions()) || !sameEvents(previous.getRecentEvents(), next.getRecentEvents())
                || !previous.getFacets().keySet().equals(next.getFacets().keySet())) return false;
        for (Map.Entry<String, PlayerFacetState> facet : previous.getFacets().entrySet()) {
            if (!sameFacet(facet.getValue(), next.getFacets().get(facet.getKey()))) return false;
        }
        return true;
    }

    private static boolean sameSession(PlayerSessionRecord previous, PlayerSessionRecord next) {
        return previous == next || previous != null && next != null && Objects.equals(previous.getSessionId(), next.getSessionId())
                && Objects.equals(previous.getSource(), next.getSource()) && previous.getStartedAt() == next.getStartedAt()
                && previous.getEndedAt() == next.getEndedAt() && previous.getDurationMs() == next.getDurationMs();
    }

    private static boolean sameSessions(List<PlayerSessionRecord> previous, List<PlayerSessionRecord> next) {
        if (previous == next) return true;
        if (previous.size() != next.size()) return false;
        for (int index = 0; index < previous.size(); index++) if (!sameSession(previous.get(index), next.get(index))) return false;
        return true;
    }

    private static boolean sameEvents(List<PlayerEventRecord> previous, List<PlayerEventRecord> next) {
        if (previous == next) return true;
        if (previous.size() != next.size()) return false;
        for (int index = 0; index < previous.size(); index++) {
            PlayerEventRecord before = previous.get(index);
            PlayerEventRecord after = next.get(index);
            if (before == after) continue;
            if (before == null || after == null || !Objects.equals(before.getEventId(), after.getEventId()) || before.getTimestamp() != after.getTimestamp()
                    || !Objects.equals(before.getModuleId(), after.getModuleId()) || !Objects.equals(before.getCategory(), after.getCategory())
                    || !Objects.equals(before.getType(), after.getType()) || !before.getData().equals(after.getData())) return false;
        }
        return true;
    }

    private static boolean sameFacet(PlayerFacetState previous, PlayerFacetState next) {
        if (previous == next) return true;
        if (previous == null || next == null || previous.getUpdatedAt() != next.getUpdatedAt()
                || !Objects.equals(previous.getFacetId(), next.getFacetId()) || !Objects.equals(previous.getModuleId(), next.getModuleId())
                || !Objects.equals(previous.getInventoryStreamId(), next.getInventoryStreamId()) || !previous.getData().equals(next.getData())) return false;
        PlayerFacetMetadata oldMetadata = previous.getMetadata();
        PlayerFacetMetadata metadata = next.getMetadata();
        return oldMetadata == metadata || oldMetadata != null && metadata != null && oldMetadata.getPriority() == metadata.getPriority()
                && oldMetadata.isTab() == metadata.isTab() && Objects.equals(oldMetadata.getTitle(), metadata.getTitle())
                && Objects.equals(oldMetadata.getTabName(), metadata.getTabName());
    }

    private PlayerDataContribution reSyncData(Entry entry, long generation) {
        synchronized (entry) {
            admitData(entry);
            PlayerDossier dossier = entry.dossier;
            PlayerFacetState facet = dossier == null ? null : dossier.getFacets().get("playerData");
            String owner = facet == null ? null : facet.getInventoryStreamId();
            boolean changedOwner = owner != null && !owner.equals(entry.facetOwner);
            if (entry.reSyncBlocked) {
                if (!reSyncReady.get() || facet == null || facet == entry.blockedFacet
                        || !changedOwner && facet.getUpdatedAt() <= entry.facetFloor) return null;
                entry.reSyncBlocked = false;
                entry.blockedFacet = null;
            }
            if (changedOwner) entry.facetFloor = 0L;
            if (facet != null && facet.getUpdatedAt() < entry.facetFloor) return null;
            if (facet != null) {
                entry.facetFloor = Math.max(entry.facetFloor, facet.getUpdatedAt());
                entry.facetOwner = owner;
            }
            PlayerFacetState location = dossier == null ? null : dossier.getFacets().get("worldLocation");
            Projection projection = entry.projection;
            if (projection.facet() != facet || projection.location() != location) {
                PlayerDataContribution contribution = sameFacet(projection.facet(), facet) && sameFacet(projection.location(), location)
                        ? projection.contribution() : ReSyncPlayerDataAdapter.adapt(dossier, generation, projection.contribution());
                projection = new Projection(facet, location, contribution);
            }
            PlayerDataContribution contribution = projection.contribution();
            if (contribution != null && contribution.connectionGeneration() != generation) {
                contribution = new PlayerDataContribution(contribution.data(), contribution.sections(), contribution.source(), contribution.updatedAt(), generation, contribution.revision(), contribution.inventoryRevision(), contribution.inventoryStreamId());
                projection = new Projection(facet, location, contribution);
            }
            entry.projection = projection;
            return contribution;
        }
    }

    private void rebuild(Entry entry, long generation) {
        synchronized (entry) {
            if (!current(entry)) return;
            admitData(entry);
            if (generation == entry.generation.get()) rebuildData(entry, generation);
        }
    }

    private void rebuildData(Entry entry, long generation) {
        PlayerDataContribution reSync = reSyncData(entry, generation);
        if (generation != entry.generation.get()) return;
        boolean transportConnected = reSyncReady.get();
        if (entry.lastTransportConnected && !transportConnected) entry.dossierAtDisconnect = entry.dossier;
        if (transportConnected && entry.dossier != entry.dossierAtDisconnect) entry.dossierAtDisconnect = null;
        entry.lastTransportConnected = transportConnected;
        boolean reSyncConnected = transportConnected && !entry.reSyncBlocked && entry.dossier != null && entry.dossier.isOnline()
                && (entry.dossierAtDisconnect == null || entry.dossier != entry.dossierAtDisconnect);
        String reSyncFailure = entry.reSyncBlocked ? "Waiting For Fresh Player Data" : "ReSync Disconnected";
        PlayerData live = reSync != null && reSyncConnected && entry.player.isOnline() ? reSync.data() : null;
        boolean liveInventory = live != null && reSync.sections().contains(PlayerSection.INVENTORY);
        boolean liveEnderChest = live != null && reSync.sections().contains(PlayerSection.ENDER_CHEST);
        boolean liveEffects = live != null && reSync.sections().contains(PlayerSection.EFFECTS);
        PlayerData saved = entry.localData;
        PlayerData inventory = liveInventory ? live : entry.localSections.contains(PlayerSection.INVENTORY) ? saved : null;
        PlayerData enderChest = liveEnderChest ? live : entry.localSections.contains(PlayerSection.ENDER_CHEST) ? saved : null;
        PlayerData effects = liveEffects ? live : entry.localSections.contains(PlayerSection.EFFECTS) ? saved : null;
        PlayerData merged = merge(entry, live, saved, inventory, enderChest, effects);
        if (merged == null && reSync != null) merged = reSync.data();
        String source = live != null ? "resync" : entry.localSource != null ? entry.localSource : reSync != null ? "resync" : null;
        long updatedAt = live != null ? reSync.updatedAt() : entry.localUpdatedAt > 0L ? entry.localUpdatedAt : reSync != null ? reSync.updatedAt() : 0L;
        long revision = live != null ? reSync.revision() : 0L;

        EnumMap<PlayerSection, PlayerSectionState<?>> states = new EnumMap<>(PlayerSection.class);
        String detailFailure = live == null ? entry.dataFailure : null;
        if (live == null && entry.player.isOnline() && (source == null || !source.startsWith("rcon")))
            detailFailure = (detailFailure == null ? "" : detailFailure + "\n") + "Live Data Needs RCON Or ReSync";
        states.put(PlayerSection.OVERVIEW, merged == null && entry.dataPending && entry.dataLoading
                ? PlayerSectionState.loading(merged, source)
                : dataState(merged, source, updatedAt, revision, true, false, false, detailFailure == null && merged == null ? "Player Data Is Unavailable" : detailFailure));
        boolean inventorySupported = inventory != null;
        boolean enderSupported = enderChest != null;
        boolean effectsSupported = effects != null;
        states.put(PlayerSection.INVENTORY, dataState(merged, liveInventory ? "resync" : entry.localSource, liveInventory ? reSync.updatedAt() : entry.localUpdatedAt,
                liveInventory ? reSync.inventoryRevision() : -1L, inventorySupported, merged == null || merged.inventory().isEmpty() && merged.armor().isEmpty() && merged.offhand().isEmpty(),
                liveInventory && reSync.inventoryRevision() >= 0L, liveInventory ? null : sectionFailure(inventorySupported, entry.dataFailure)));
        states.put(PlayerSection.ENDER_CHEST, dataState(merged, liveEnderChest ? "resync" : entry.localSource, liveEnderChest ? reSync.updatedAt() : entry.localUpdatedAt,
                liveEnderChest ? reSync.inventoryRevision() : -1L, enderSupported, merged == null || merged.enderChest() == null || merged.enderChest().items().isEmpty(), liveEnderChest && reSync.inventoryRevision() >= 0L, liveEnderChest ? null : sectionFailure(enderSupported, entry.dataFailure)));
        states.put(PlayerSection.EFFECTS, dataState(merged, liveEffects ? "resync" : entry.localSource, liveEffects ? reSync.updatedAt() : entry.localUpdatedAt,
                liveEffects ? reSync.revision() : 0L, effectsSupported, merged == null || merged.effects().isEmpty(), false, liveEffects ? null : sectionFailure(effectsSupported, entry.dataFailure)));
        boolean statsSupported = entry.localSections.contains(PlayerSection.STATS);
        states.put(PlayerSection.STATS, !statsSupported && entry.dataPending && entry.dataLoading
                ? PlayerSectionState.loading(null, entry.localSource)
                : dataState(merged, entry.localSource, entry.localUpdatedAt, 0L, statsSupported, merged == null || merged.flattenedStatistics().isEmpty(), false,
                        statsSupported ? entry.dataFailure : "Saved Statistics Are Unavailable"));
        boolean historySupported = historyProvider != null || entry.dossier != null;
        states.put(PlayerSection.HISTORY, historySupported ? historyState(entry, updatedAt) : PlayerSectionState.unsupported());
        boolean activitySupported = historyProvider != null || entry.dossier != null;
        boolean activityEmpty = entry.dossier == null || entry.dossier.getRecentEvents().isEmpty();
        states.put(PlayerSection.ACTIVITY, activitySupported ? activityState(entry, updatedAt, activityEmpty) : PlayerSectionState.unsupported());
        Map<String, PlayerFacetState> extensions = extensions(entry.dossier);
        states.put(PlayerSection.EXTENSIONS, extensions.isEmpty() ? PlayerSectionState.unsupported() : PlayerSectionState.ready(extensions, "resync", updatedAt, revision, false, false));
        if (!reSyncConnected && reSync != null && entry.localData == null) {
            states.put(PlayerSection.OVERVIEW, PlayerSectionState.stale(merged, "resync", reSync.updatedAt(), reSync.revision(), reSyncFailure));
            states.put(PlayerSection.INVENTORY, PlayerSectionState.stale(merged, "resync", reSync.updatedAt(), reSync.inventoryRevision(), reSyncFailure));
            states.put(PlayerSection.ENDER_CHEST, PlayerSectionState.stale(merged, "resync", reSync.updatedAt(), reSync.inventoryRevision(), reSyncFailure));
            states.put(PlayerSection.EFFECTS, PlayerSectionState.stale(merged, "resync", reSync.updatedAt(), reSync.revision(), reSyncFailure));
        }
        if (!reSyncConnected && entry.dossier != null) {
            states.put(PlayerSection.ACTIVITY, PlayerSectionState.stale(entry.dossier, "resync+local", updatedAt, revision, reSyncFailure));
            states.put(PlayerSection.HISTORY, PlayerSectionState.stale(entry.sessions, "resync+local", updatedAt, revision, reSyncFailure));
        }
        if (!reSyncConnected && !extensions.isEmpty()) states.put(PlayerSection.EXTENSIONS, PlayerSectionState.stale(extensions, "resync", updatedAt, revision, reSyncFailure));
        entry.snapshot = new PlayerManagementSnapshot(entry.player, merged, entry.dossier, entry.sessions, extensions, states, generation);
        notifyListeners(entry);
    }

    private PlayerSectionState<PlayerData> dataState(PlayerData data, String source, long updatedAt, long revision, boolean supported, boolean empty, boolean writable, String failure) {
        if (!supported) return failure == null ? PlayerSectionState.unsupported() : PlayerSectionState.failed(null, source, failure);
        if (failure != null) return PlayerSectionState.stale(data, source, updatedAt, revision, failure);
        if (data == null) return PlayerSectionState.failed(null, source, "Player Data Is Unavailable");
        return PlayerSectionState.ready(data, source, updatedAt, revision, writable, empty);
    }

    private String sectionFailure(boolean supported, String failure) {
        if (supported) return failure;
        return (failure == null ? "" : failure + "\n") + "Saved Data Or ReSync Is Needed";
    }

    private PlayerSectionState<List<PlayerSession>> historyState(Entry entry, long updatedAt) {
        if (entry.historyFailure != null) return PlayerSectionState.failed(entry.sessions, "local", entry.historyFailure);
        return PlayerSectionState.ready(entry.sessions, historyProvider != null ? "local+resync" : "resync", updatedAt, 0L, false,
                entry.sessions.isEmpty() && (entry.dossier == null || entry.dossier.getSessions().isEmpty()));
    }

    private PlayerSectionState<PlayerDossier> activityState(Entry entry, long updatedAt, boolean empty) {
        if (entry.historyFailure != null && entry.dossier == null) return PlayerSectionState.failed(null, "local", entry.historyFailure);
        return PlayerSectionState.ready(entry.dossier, entry.dossier != null ? "resync+local" : "local", updatedAt, 0L, false, empty && entry.sessions.isEmpty());
    }

    private PlayerData merge(Entry entry, PlayerData live, PlayerData saved, PlayerData inventory, PlayerData ender, PlayerData effects) {
        if (live == null || saved == null) return live == null ? saved : live;
        if (inventory != saved && ender != saved && effects != saved && saved.statistics().isEmpty()) return live;
        MergedData resident = entry.merged;
        if (resident != null && resident.live() == live && resident.saved() == saved && resident.inventory() == inventory
                && resident.ender() == ender && resident.effects() == effects) return resident.value();
        PlayerData equipped = inventory == null ? live : inventory;
        PlayerData value = new PlayerData(live.health(), live.food(), live.saturation(), live.experienceLevel(), live.experienceProgress(), live.totalExperience(), live.location(), live.gameMode(),
                live.flying(), live.fallFlying(), equipped.inventory(), equipped.armor(), equipped.offhand(), ender == null ? live.enderChest() : ender.enderChest(),
                effects == null ? live.effects() : effects.effects(), live.attributes(), saved.statistics(), saved.flattenedStatistics(),
                Math.max(live.lastModified(), saved.lastModified()), true, equipped.selectedSlot(), live.absorption());
        entry.merged = new MergedData(live, saved, inventory, ender, effects, value);
        return value;
    }

    private Map<String, PlayerFacetState> extensions(PlayerDossier dossier) {
        if (dossier == null) return Map.of();
        Map<String, PlayerFacetState> result = new LinkedHashMap<>();
        for (Map.Entry<String, PlayerFacetState> entry : dossier.getFacets().entrySet()) {
            if (!"playerData".equals(entry.getKey()) && entry.getValue() != null) result.put(entry.getKey(), entry.getValue());
        }
        return result;
    }

    private PlayerManagementSnapshot initial(UnifiedPlayer player) {
        EnumMap<PlayerSection, PlayerSectionState<?>> states = new EnumMap<>(PlayerSection.class);
        states.put(PlayerSection.OVERVIEW, PlayerSectionState.failed(null, null, "Player Data Is Unavailable"));
        return new PlayerManagementSnapshot(player, null, null, List.of(), Map.of(), states, 0L);
    }

    private void notifyListeners(Entry entry) {
        PlayerManagementSnapshot snapshot = entry.snapshot;
        if (snapshot == null) return;
        for (Consumer<PlayerManagementSnapshot> listener : entry.listeners) dispatch(entry, listener, snapshot);
    }

    private void dispatch(Entry entry, Consumer<PlayerManagementSnapshot> listener, PlayerManagementSnapshot snapshot) {
        synchronized (entry) {
            entry.pending.put(listener, snapshot);
            if (entry.deliveryQueued) return;
            entry.deliveryQueued = true;
        }
        try {
            ScreenManager.getInstance().execute(() -> {
                synchronized (entry) {
                    Map<Consumer<PlayerManagementSnapshot>, PlayerManagementSnapshot> pending = new LinkedHashMap<>(entry.pending);
                    entry.pending.clear();
                    entry.deliveryQueued = false;
                    Throwable firstFailure = null;
                    int failures = 0;
                    for (Map.Entry<Consumer<PlayerManagementSnapshot>, PlayerManagementSnapshot> delivery : pending.entrySet()) {
                        Consumer<PlayerManagementSnapshot> recipient = delivery.getKey();
                        PlayerManagementSnapshot value = delivery.getValue();
                        if (!entry.listeners.contains(recipient) || entry.dataEpoch != dataEpoch.get() || value.generation() != entry.generation.get()) continue;
                        try {
                            recipient.accept(value);
                        } catch (RuntimeException | Error failure) {
                            failures++;
                            if (firstFailure == null) firstFailure = failure;
                        }
                    }
                    if (firstFailure != null) ReLog.logger(LogTypes.USER_INTERFACE).source(LogSource.application("Remotely"))
                        .component(PlayerManagementService.class).operation("Deliver Player Snapshot").with("failures", failures).error("Player listener failed", firstFailure);
                }
            });
        } catch (RuntimeException | Error failure) {
            synchronized (entry) { entry.deliveryQueued = false; }
            throw failure;
        }
    }

    public interface Subscription extends AutoCloseable {
        @Override
        void close();
    }

    private record Projection(PlayerFacetState facet, PlayerFacetState location, PlayerDataContribution contribution) {}
    private record MergedData(PlayerData live, PlayerData saved, PlayerData inventory, PlayerData ender, PlayerData effects, PlayerData value) {}

    private static final class Entry {
        private volatile UnifiedPlayer player;
        private final BrowserSafeState.LongValue generation = new BrowserSafeState.LongValue();
        private final BrowserSafeState.BooleanValue refreshing = new BrowserSafeState.BooleanValue();
        private final BrowserSafeState.BooleanValue forceAfterRefresh = new BrowserSafeState.BooleanValue();
        private final List<Consumer<PlayerManagementSnapshot>> listeners = BrowserSafeState.list();
        private int warmListeners;
        private final Map<Consumer<PlayerManagementSnapshot>, PlayerManagementSnapshot> pending = new LinkedHashMap<>();
        private boolean deliveryQueued;
        private volatile PlayerManagementSnapshot snapshot;
        private volatile PlayerData localData;
        private volatile String localSource;
        private volatile long localUpdatedAt;
        private volatile PlayerDossier dossier;
        private PlayerDossier observedDossier;
        private Projection projection = new Projection(null, null, null);
        private MergedData merged;
        private PlayerFacetState blockedFacet;
        private boolean reSyncBlocked;
        private long dataEpoch;
        private long facetFloor;
        private String facetOwner;
        private volatile List<PlayerSession> sessions = new ArrayList<>();
        private volatile String dataFailure;
        private String localFailure;
        private boolean dataPending;
        private boolean dataLoading;
        private volatile String historyFailure;
        private volatile long lastDataRefreshAt;
        private volatile Set<PlayerSection> localSections = Set.of();
        private volatile boolean lastOnline;
        private volatile boolean lastTransportConnected;
        private volatile PlayerDossier dossierAtDisconnect;

        private Entry(UnifiedPlayer player) {
            this.player = player;
            this.lastOnline = player.isOnline();
        }
    }

    private final class LocalPlayerManagementProvider implements PlayerManagementProvider {
        @Override
        public String getId() {
            return "local";
        }

        @Override
        public PlayerProviderCapabilities capabilities(UUID playerId, boolean online) {
            return new PlayerProviderCapabilities(getId(), EnumSet.of(PlayerSection.OVERVIEW, PlayerSection.INVENTORY, PlayerSection.ENDER_CHEST, PlayerSection.EFFECTS, PlayerSection.STATS), Set.of());
        }

        @Override
        public Async<PlayerDataContribution> refresh(UUID playerId, String playerName, boolean online) {
            return refresh(playerId, playerName, online, 2000L);
        }

        private Async<PlayerDataContribution> refresh(UUID playerId, String playerName, boolean online, long minInterval) {
            return dataManager.refreshIfDue(playerId, playerName, online, minInterval).thenApply(data -> {
                PlayerData cached = dataManager.getCached(playerId);
                PlayerData value = cached == null ? data : cached;
                String source = dataManager.getSource(playerId);
                return new PlayerDataContribution(value, sections(source, value), source, dataManager.getLastRefreshAt(playerId), 0L, 0L);
            });
        }

        private Set<PlayerSection> sections(String source, PlayerData data) {
            EnumSet<PlayerSection> sections = EnumSet.of(PlayerSection.OVERVIEW);
            if (PlayerDataManager.hasInventory(source)) {
                sections.add(PlayerSection.INVENTORY);
                sections.add(PlayerSection.ENDER_CHEST);
                sections.add(PlayerSection.EFFECTS);
            }
            if (source != null && source.contains("world") || data != null && !data.statistics().isEmpty()) sections.add(PlayerSection.STATS);
            return sections;
        }

    }
}
