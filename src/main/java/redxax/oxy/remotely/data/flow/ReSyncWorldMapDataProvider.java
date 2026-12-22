package redxax.oxy.remotely.data.flow;

import com.google.gson.JsonArray;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.debug.DiagnosticRecorder;
import restudio.rescreen.debug.DiagnosticRecorder.Row;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import java.time.Duration;
import redxax.oxy.remotely.flow.data.FlowJson;

import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate;
import redxax.oxy.remotely.data.flow.world.WorldMapCoordinate;
import redxax.oxy.remotely.data.flow.world.WorldMapDrawing;
import redxax.oxy.remotely.data.flow.world.WorldMapSnapshot;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rebase.ui.worldmap.WorldMapBlockEdit;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rebase.ui.worldmap.WorldMapChunkPatch;
import restudio.rebase.ui.worldmap.WorldMapDataProvider;
import restudio.rebase.ui.worldmap.WorldMapObject;
import restudio.rebase.ui.worldmap.WorldMapOverlay;
import restudio.rebase.ui.worldmap.WorldMapPoint;
import restudio.rebase.ui.worldmap.WorldMapWorldSnapshot;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rebase.worldmap.WorldSurfaceChunk.Layer;
import restudio.resync.protocol.SurfaceDecoder;
import restudio.resync.protocol.MapObjects;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

public final class ReSyncWorldMapDataProvider implements WorldMapDataProvider, AutoCloseable {
    private static final String CHUNK_CHANNEL = "chunks";
    private static final int REQUEST_BATCH_MAGIC = 0x52435132;
    private static final int LOADED_BATCH_MAGIC = 0x52435133;
    private static final int LAYERS_BATCH_MAGIC = 0x52435134;
    private static final int LIGHT_BATCH_MAGIC = 0x52435135;
    private static final int LANDSCAPE_VIEW_MAGIC = 0x52435634;
    private static final int LANDSCAPE_DIRTY_MAGIC = 0x52434434;
    private static final int RESPONSE_BATCH_MAGIC = 0x52435032;
    private static final int VIEW_MAGIC = 0x52435632;
    private static final int COLUMN_MAGIC = 0x52434432;
    private static final int MAX_BATCH_SIZE = 96;
    private static final BrowserSafeState.LongValue REQUEST_IDS = new BrowserSafeState.LongValue();

    private final FlowManager manager;
    private volatile String serverId;
    private final Map<ChunkKey, WorldMapChunkSnapshot> chunkCache = BrowserSafeState.map();
    private final Map<ChunkKey, WorldMapChunkPatch> patches = BrowserSafeState.map();
    private final Map<Consumer<WorldMapChunkPatch>, String> chunkListeners = BrowserSafeState.map();
    private final Map<Consumer<List<WorldMapBlockEdit>>, String> blockListeners = BrowserSafeState.map();
    private final long viewTicket = REQUEST_IDS.incrementAndGet();
    private final Map<ChunkKey, PendingChunk> pendingChunks = BrowserSafeState.map();
    private final Set<ChunkKey> queuedChunks = new LinkedHashSet<>();
    private final Map<ReSyncFlowClient, ReSyncFlowClient.PluginChannelListener> listeners = BrowserSafeState.map();
    private final Map<ReSyncFlowClient, Consumer<String>> protocolListeners = BrowserSafeState.map();
    private volatile boolean closed;
    private volatile boolean active = true;
    private volatile ReSyncFlowClient mapClient;
    private AutoCloseable mapWatch;
    private MapSceneFeed.Movement movementWatch;
    private int movementTicks = 1;
    private AutoCloseable blockWatch;
    private boolean playerDemand;
    private final BrowserSafeState.LongValue movement = new BrowserSafeState.LongValue();
    private volatile long playerBinding;
    private Set<UUID> onlinePlayers = Set.of();
    private AutoCloseable settingsWatch;
    private AutoCloseable channelWatch;
    private AutoCloseable terrainWatch;
    private long terrainGeneration;
    private volatile long epoch;
    private long playersRevision = -1;
    private String playersWorld = "";
    private List<MinecraftPlayerLocation> playerView = List.of();
    private TaskScheduler.ScheduledTask flushTask;
    private int sendRetryMillis;
    private final Map<Long, PendingChunk> sentChunks = BrowserSafeState.map();
    private String viewWorld;
    private int minX;
    private int minZ;
    private int maxX;
    private int maxZ;
    private boolean viewAnnounced;
    private volatile byte[] viewWithdrawal;
    private volatile byte[] landscapeWithdrawal;
    private String landscapeWorld;
    private Set<ChunkCoord> landscape = Set.of();
    private boolean mapObjects;
    private Consumer<ChunkCoord> invalidated;
    private boolean landscapeAnnounced;
    private volatile Async<ReSyncFlowClient.ReadinessState> readinessWait;
    private volatile boolean readinessRetryUsed;

    public ReSyncWorldMapDataProvider(FlowManager manager, String serverId) {
        this.manager = manager;
        this.serverId = serverId == null ? "" : serverId.trim();
    }

    public synchronized boolean connect(String id) {
        if (closed || !serverId.isBlank() || id == null || id.isBlank()) return false;
        serverId = id.trim();
        bindClient();
        return true;
    }

    public static boolean available(ReSyncFlowClient client) {
        return client != null && client.isPluginChannelAvailable(CHUNK_CHANNEL);
    }

    @Override
    public synchronized Async<WorldMapChunkSnapshot> chunk(String worldName, int chunkX, int chunkZ, int priority) {
        return requestChunk(worldName, chunkX, chunkZ, priority, false, null);
    }

    @Override public synchronized boolean supportsLoadedChunks() {
        ReSyncFlowClient client = mapClient;
        if (closed || !active || !available(client)) return false;
        int version = landscapeVersion();
        if (!landscapeAnnounced && version >= 2 && landscapeWorld != null) announceLandscape();
        return version >= 1;
    }

    @Override public boolean supportsSurfaceLighting() {
        return landscapeVersion() >= 3;
    }

    private int landscapeVersion() {
        ReSyncFlowClient client = mapClient;
        return client == null ? 0 : FlowJson.integer(client.getPlayerControlCapabilities(), "playerLandscapeVersion", 0);
    }

    @Override public synchronized Async<WorldMapChunkSnapshot> loadedChunk(String worldName, int chunkX, int chunkZ) {
        return requestChunk(worldName, chunkX, chunkZ, 2, true, null);
    }

    @Override public boolean supportsLiveSlices() {
        return landscapeVersion() >= MapObjects.SLICE_VERSION;
    }

    @Override public synchronized Async<WorldMapChunkSnapshot> loadedSlice(String worldName, int x, int z, int ceiling) {
        if (!supportsLiveSlices() || ceiling < -2048 || ceiling > 2047 || !landscape.contains(new ChunkCoord(x, z))) return Async.completed(null);
        return requestChunk(worldName, x, z, 2, true, ceiling);
    }

    private Async<WorldMapChunkSnapshot> requestChunk(String worldName, int chunkX, int chunkZ, int priority, boolean loadedOnly, Integer ceiling) {
        if (closed || !active) {
            return Async.failed(new IllegalStateException("World Map Provider Is Inactive"));
        }
        if (manager == null || serverId.isBlank() || worldName == null || worldName.isBlank()) {
            return Async.failed(new IllegalArgumentException("ReSync World Map Configuration Is Incomplete"));
        }
        if (mapClient == null || !loadedOnly && mapClient != manager.ensureReSyncFlowClient(serverId)) bindClient();
        String normalizedWorld = worldName.trim();
        String scope = loadedOnly ? landscapeWorld : viewWorld;
        if (scope != null && (!scope.equals(normalizedWorld)
                || !loadedOnly && (chunkX < minX || chunkX > maxX || chunkZ < minZ || chunkZ > maxZ))) {
            return Async.failed(new IllegalStateException("Chunk Is Outside The Visible Map"));
        }
        ChunkKey key = new ChunkKey(normalizedWorld, chunkX, chunkZ, loadedOnly, ceiling);
        WorldMapChunkSnapshot cached = loadedOnly ? null : chunkCache.get(key);
        if (cached != null) {
            DiagnosticRecorder.count(Row.PROVIDER_REPLY, "residentHits");
            return Async.completed(cached);
        }
        PendingChunk existing = pendingChunks.get(key);
        if (existing != null) {
            DiagnosticRecorder.count(Row.PROVIDER_QUEUE, "joined");
            return existing.result;
        }
        boolean objects = loadedOnly && ceiling == null && mapObjects && landscapeVersion() >= MapObjects.VERSION;
        PendingChunk pending = new PendingChunk(key, Math.max(0, Math.min(4, priority)), REQUEST_IDS.incrementAndGet(), objects, Async.pending());
        PendingChunk previous = pendingChunks.putIfAbsent(key, pending);
        if (previous != null) {
            return previous.result;
        }
        if (pendingChunks.size() > 1024) {
            pendingChunks.remove(key, pending);
            return Async.failed(new IllegalStateException("World Map Is Loading Too Many Chunks"));
        }
        queuedChunks.add(key);
        var recording = DiagnosticRecorder.current();
        if (recording != null) recording.priority(Row.PROVIDER_QUEUE, pending.priority);
        TaskScheduler.ScheduledTask timeout = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().execute(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) {
                if (pendingChunks.remove(key, pending)) {
                    queuedChunks.remove(key);
                    sentChunks.remove(pending.ticket);
                    scheduleFlush();
                    DiagnosticRecorder.count(Row.PROVIDER_REPLY, "timeouts");
                    pending.result.fail(new IllegalStateException("World Map Chunk Request Timed Out"));
                }
            }
        }), Duration.ofSeconds(8));
        pending.result.whenComplete((value, failure) -> timeout.cancel());
        pending.result.onCancel(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) {
                if (pendingChunks.remove(key, pending)) {
                    DiagnosticRecorder.count(Row.PROVIDER_REPLY, "cancelled");
                    queuedChunks.remove(key);
                    sentChunks.remove(pending.ticket);
                    scheduleFlush();
                }
            }
        });
        scheduleFlush();
        return pending.result;
    }

    @Override
    public Async<WorldMapWorldSnapshot> world(String worldName) {
        if (closed || !active || manager == null || serverId.isBlank() || worldName == null || worldName.isBlank()) {
            return Async.completed(WorldMapWorldSnapshot.empty(worldName));
        }
        String requestedWorld = worldName.trim();
        return manager.requestWorldMapSnapshotAsync(serverId, requestedWorld, 0.0, 0.0, 2)
            .thenApply(snapshot -> convertWorldSnapshot(requestedWorld, snapshot));
    }

    @Override public synchronized void movementTicks(int ticks) {
        movementTicks = Math.clamp(ticks, 1, 1200);
        if (movementWatch != null) movementWatch.ticks(movementTicks);
    }

    @Override public long movementRevision() { return movement.get(); }

    private void movementChanged(long ticket) {
        if (ticket != playerBinding) return;
        movement.incrementAndGet();
        FrameSchedule.request();
    }

    private AutoCloseable watchMovement(ReSyncFlowClient client) {
        long ticket = ++playerBinding;
        AutoCloseable listener = manager.addLivePlayerTrackingListener(serverId, (update, generation) -> {
            String type = update.getType();
            if ("location".equals(type) || "locations".equals(type) || "presence".equals(type)
                    || "snapshot".equals(type) || "roster".equals(type)) movementChanged(ticket);
        }, () -> movementChanged(ticket));
        try {
            movementWatch = client.mapScenes().movement(movementTicks);
            return listener;
        } catch (RuntimeException | Error failure) {
            try { listener.close(); } catch (Exception ignored) {}
            throw failure;
        }
    }

    @Override public synchronized AutoCloseable watchBlocks(String worldName, Consumer<List<WorldMapBlockEdit>> listener) {
        blockListeners.put(listener, worldName);
        return () -> {
            synchronized (ReSyncWorldMapDataProvider.this) { blockListeners.remove(listener); }
        };
    }

    private synchronized void acceptBlocks(ReSyncFlowClient client, long ticket, long generation, JsonArray rows) {
        if (closed || !active || mapClient != client || ticket != terrainGeneration || generation != epoch || landscape.isEmpty()) return;
        List<WorldMapBlockEdit> edits = new ArrayList<>(rows.size());
        for (var value : rows) {
            if (!value.isJsonObject()) continue;
            var row = value.getAsJsonObject();
            if (!Objects.equals(landscapeWorld, FlowJson.string(row, "world", ""))) continue;
            int x = FlowJson.integer(row, "x", Integer.MIN_VALUE), z = FlowJson.integer(row, "z", Integer.MIN_VALUE);
            if (!landscape.contains(new ChunkCoord(x >> 4, z >> 4))) continue;
            int y = FlowJson.integer(row, "y", Integer.MIN_VALUE), top = FlowJson.integer(row, "top", Integer.MIN_VALUE);
            int light = FlowJson.integer(row, "light", -1);
            int surfaceLight = FlowJson.integer(row, "surfaceLight", -1);
            String state = FlowJson.string(row, "state", ""), surface = FlowJson.string(row, "surface", "");
            if (y < -2048 || y > 2047 || top < -2048 || top > 2047 || light < 0 || light > 255
                    || surfaceLight < -1 || surfaceLight > 255
                    || state.isBlank() || state.length() > 1024 || surface.isBlank() || surface.length() > 1024) continue;
            edits.add(new WorldMapBlockEdit(x, y, z, state, top, surface, light, surfaceLight));
        }
        if (edits.isEmpty()) return;
        DiagnosticRecorder.add(Row.PROVIDER_WATCH, "blockEdits", edits.size());
        for (var entry : List.copyOf(blockListeners.entrySet())) {
            if (Objects.equals(entry.getValue(), landscapeWorld)) entry.getKey().accept(edits);
        }
    }

    @Override public boolean playersConnected() {
        return !closed && active && manager != null && !serverId.isBlank() && manager.isPlayerTrackingConnected(serverId);
    }

    @Override public synchronized Set<UUID> onlinePlayers() { return onlinePlayers; }

    public synchronized void suspendPlayers() {
        playerDemand = false;
        releaseMovement();
    }

    private void releaseMovement() {
        playerBinding++;
        if (movementWatch != null) {
            movementWatch.close();
            movementWatch = null;
        }
        if (mapWatch != null) {
            try { mapWatch.close(); } catch (Exception ignored) {}
            mapWatch = null;
        }
    }

    @Override
    public synchronized Async<List<MinecraftPlayerLocation>> players(String worldName) {
        if (closed || !active || manager == null || serverId.isBlank()) return Async.completed(List.of());
        playerDemand = true;
        bindClient();
        if (!playersConnected()) return Async.completed(List.of());
        long revision = manager.getPlayerTrackingRevision(serverId);
        if (revision != playersRevision || !Objects.equals(worldName, playersWorld)) {
            playersRevision = revision;
            playersWorld = worldName;
            List<PlayerDossier> online = manager.getOnlinePlayersForServer(serverId);
            playerView = playerLocations(worldName, online);
        }
        return Async.completed(playerView);
    }

    @Override public long revision() { return epoch; }

    @Override
    public synchronized void retry() {
        if (closed || !active) {
            return;
        }
        Async<ReSyncFlowClient.ReadinessState> wait = readinessWait;
        for (PendingChunk pending : pendingChunks.values()) if (!sentChunks.containsKey(pending.ticket)) queuedChunks.add(pending.key);
        if (wait != null && !wait.isDone()) {
            return;
        }
        readinessRetryUsed = false;
        bindClient();
        flushRequests();
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (flushTask != null) flushTask.cancel();
        flushTask = null;
        closeMapWatch();
        Async<ReSyncFlowClient.ReadinessState> wait = readinessWait;
        readinessWait = null;
        if (wait != null && !wait.isDone()) {
            wait.cancel();
        }
        for (Map.Entry<ReSyncFlowClient, ReSyncFlowClient.PluginChannelListener> entry : listeners.entrySet()) {
            entry.getKey().removePluginChannelListener(CHUNK_CHANNEL, entry.getValue());
            Consumer<String> protocolListener = protocolListeners.remove(entry.getKey());
            entry.getKey().removeProtocolErrorListener(protocolListener);
        }
        listeners.clear();
        for (PendingChunk pending : List.copyOf(pendingChunks.values())) {
            pending.result.fail(new IllegalStateException("World Map Provider Closed"));
        }
        pendingChunks.clear();
        queuedChunks.clear();
        sentChunks.clear();
        chunkCache.clear();
        patches.clear();
        blockListeners.clear();
        chunkListeners.clear();
    }

    private synchronized void bindClient() {
        if (closed || !active || manager == null || serverId.isBlank()) {
            return;
        }
        ReSyncFlowClient client = manager.ensureReSyncFlowClient(serverId);
        if (client == null) {
            if (readinessRetryUsed) {
                failPending(new IllegalStateException("ReSync Unavailable"));
            } else {
                awaitReadiness();
            }
            return;
        }
        if (client != mapClient) {
            ReSyncFlowClient previous = mapClient;
            if (previous != null) {
                previous.removePluginChannelListener(CHUNK_CHANNEL, listeners.remove(previous));
                previous.removeProtocolErrorListener(protocolListeners.remove(previous));
            }
            closeMapWatch();
            sentChunks.clear();
            sendRetryMillis = 0;
            queuedChunks.addAll(pendingChunks.keySet());
            chunkCache.clear();
            patches.clear();
            viewAnnounced = landscapeAnnounced = false;
            epoch++;
            mapClient = client;
            playersRevision = -1;
            playerView = List.of();
        }
        if (active && playerDemand && mapWatch == null) mapWatch = watchMovement(client);
        if (active && settingsWatch == null) settingsWatch = client.watchServerSettings();
        listeners.computeIfAbsent(client, current -> {
            ReSyncFlowClient.PluginChannelListener listener = new ReSyncFlowClient.PluginChannelListener() {
                @Override
                public void onData(String channelId, byte[] payload) {
                    if (current == mapClient) decodeChunkBatch(payload, current, epoch);
                }

                @Override
                public void onAvailable(String channelId) {
                    if (current == mapClient) {
                        synchronized (ReSyncWorldMapDataProvider.this) { announceView(active); announceLandscape(); }
                        scheduleFlush();
                        FrameSchedule.request();
                    }
                }

                @Override
                public void onRemoved(String channelId) {
                    ScreenManager.getInstance().execute(() -> {
                        synchronized (ReSyncWorldMapDataProvider.this) {
                            if (current != mapClient) return;
                            chunkCache.clear();
                            patches.clear();
                            viewAnnounced = landscapeAnnounced = false;
                            epoch++;
                            sentChunks.clear();
                            queuedChunks.addAll(pendingChunks.keySet());
                        }
                        FrameSchedule.request();
                    });
                }
            };
            current.addPluginChannelListener(CHUNK_CHANNEL, listener);
            Consumer<String> protocolListener = message -> {
                if (current == mapClient) failPending(new IllegalStateException(message == null || message.isBlank() ? "ReSync Chunk Request Failed" : message), current, epoch);
            };
            current.addProtocolErrorListener(protocolListener);
            protocolListeners.put(current, protocolListener);
            return listener;
        });
        if (active && channelWatch == null) channelWatch = client.watchPluginChannel(CHUNK_CHANNEL);
        if (active && terrainWatch == null) {
            long token = ++terrainGeneration;
            blockWatch = client.watchMapBlocks(edits -> {
                long generation = epoch;
                ScreenManager.getInstance().execute(() -> acceptBlocks(client, token, generation, edits));
            });
            terrainWatch = client.subscriptions().acquire(new ReSyncSubscriptions.Key(ReSyncSubscriptions.Resource.MAP_TERRAIN, Long.toString(viewTicket)),
                    () -> ScreenManager.getInstance().execute(() -> {
                        synchronized (ReSyncWorldMapDataProvider.this) {
                            if (!closed && active && mapClient == client && terrainGeneration == token) {
                                viewAnnounced = landscapeAnnounced = false;
                                announceView(true);
                                announceLandscape();
                            }
                        }
                    }), () -> {
                        byte[] withdrawal = viewWithdrawal;
                        if (withdrawal != null) client.sendPluginControlData(CHUNK_CHANNEL, withdrawal);
                        byte[] clear = landscapeWithdrawal;
                        if (clear != null) client.sendPluginControlData(CHUNK_CHANNEL, clear);
                    });
        }
        if (!viewAnnounced) announceView(active);
        if (!landscapeAnnounced) announceLandscape();
    }

    private void closeMapWatch() {
        closeTerrainWatch();
        releaseMovement();
        mapClient = null;
    }

    private void closeTerrainWatch() {
        if (blockWatch != null) {
            try { blockWatch.close(); } catch (Exception ignored) {}
            blockWatch = null;
        }
        if (settingsWatch != null) {
            try { settingsWatch.close(); } catch (Exception ignored) { }
            settingsWatch = null;
        }
        if (terrainWatch != null) {
            try { terrainWatch.close(); } catch (Exception ignored) { }
            terrainWatch = null;
        }
        if (channelWatch != null) {
            try { channelWatch.close(); } catch (Exception ignored) { }
            channelWatch = null;
        }
        viewAnnounced = landscapeAnnounced = false;
    }

    public synchronized void setActive(boolean value) {
        if (active == value || closed) return;
        active = value;
        if (!value) {
            closeTerrainWatch();
            suspendPlayers();
            for (PendingChunk pending : List.copyOf(pendingChunks.values())) pending.result.cancel();
        } else {
            bindClient();
            scheduleFlush();
        }
    }

    @Override
    public synchronized void view(String world, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        if (Objects.equals(viewWorld, world) && minX == minChunkX && minZ == minChunkZ && maxX == maxChunkX && maxZ == maxChunkZ) return;
        viewWorld = world;
        minX = minChunkX;
        minZ = minChunkZ;
        maxX = maxChunkX;
        maxZ = maxChunkZ;
        viewAnnounced = false;
        patches.keySet().removeIf(key -> !key.world.equals(world) || key.chunkX < minX || key.chunkX > maxX || key.chunkZ < minZ || key.chunkZ > maxZ);
        bindClient();
        for (PendingChunk pending : List.copyOf(pendingChunks.values())) {
            ChunkKey key = pending.key;
            if (!key.loadedOnly && (!key.world.equals(world) || key.chunkX < minX || key.chunkX > maxX || key.chunkZ < minZ || key.chunkZ > maxZ)) pending.result.cancel();
        }
    }

    @Override
    public synchronized AutoCloseable watchChunks(String world, Consumer<WorldMapChunkPatch> listener) {
        chunkListeners.put(listener, world);
        bindClient();
        return () -> {
            synchronized (ReSyncWorldMapDataProvider.this) { chunkListeners.remove(listener); }
        };
    }

    @Override public void surfaceView(String world, List<ChunkCoord> visible, Consumer<ChunkCoord> invalidated) {
        surfaceView(world, visible, invalidated, false);
    }

    @Override public synchronized void surfaceView(String world, List<ChunkCoord> visible, Consumer<ChunkCoord> invalidated, boolean objects) {
        this.invalidated = visible.isEmpty() ? null : invalidated;
        if (Objects.equals(world, landscapeWorld) && mapObjects == objects && visible.size() == landscape.size() && landscape.containsAll(visible)) return;
        Set<ChunkCoord> previous = Objects.equals(world, landscapeWorld) ? landscape : Set.of();
        landscapeWorld = world;
        landscape = Set.copyOf(visible);
        mapObjects = objects;
        landscapeAnnounced = false;
        bindClient();
        if (this.invalidated == null || playerView.isEmpty() || !Objects.equals(world, playersWorld) || !playersConnected()) return;
        for (var player : playerView) {
            var pos = new ChunkCoord((int) Math.floor(player.x()) >> 4, (int) Math.floor(player.z()) >> 4);
            if (!previous.contains(pos) && landscape.contains(pos)) this.invalidated.accept(pos);
        }
    }

    private void announceLandscape() {
        if (landscapeWorld == null || !active || !available(mapClient) || landscapeVersion() < 2) return;
        byte[] world = landscapeWorld.getBytes(StandardCharsets.UTF_8);
        int marker = mapObjects && landscapeVersion() >= MapObjects.VERSION ? MapObjects.VIEW : LANDSCAPE_VIEW_MAGIC;
        if (landscape.isEmpty()) {
            DiagnosticRecorder.count(Row.PROVIDER_WATCH, "withdrawals");
            ByteBuffer data = ByteBuffer.allocate(18 + world.length);
            data.putInt(marker).putLong(viewTicket).putInt(world.length).put(world).putShort((short) 0);
            landscapeWithdrawal = null;
            landscapeAnnounced = mapClient.sendPluginControlData(CHUNK_CHANNEL, data.array());
            return;
        }
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        for (ChunkCoord pos : landscape) {
            minX = Math.min(minX, pos.chunkX());
            maxX = Math.max(maxX, pos.chunkX());
            minZ = Math.min(minZ, pos.chunkZ());
            maxZ = Math.max(maxZ, pos.chunkZ());
        }
        int originX = (minX + maxX) >> 1;
        int originZ = (minZ + maxZ) >> 1;
        List<ChunkCoord> fitted = new ArrayList<>(landscape.size());
        for (ChunkCoord pos : landscape) {
            int dx = pos.chunkX() - originX;
            int dz = pos.chunkZ() - originZ;
            if (dx >= Byte.MIN_VALUE && dx <= Byte.MAX_VALUE && dz >= Byte.MIN_VALUE && dz <= Byte.MAX_VALUE) fitted.add(pos);
        }
        var recording = DiagnosticRecorder.current();
        if (recording != null) {
            recording.sample(Row.PROVIDER_WATCH, "watchSize", fitted.size());
            recording.add(Row.PROVIDER_WATCH, "clampedChunks", landscape.size() - fitted.size());
        }
        ByteBuffer data = ByteBuffer.allocate(18 + world.length + (fitted.isEmpty() ? 0 : 8 + fitted.size() * 2));
        data.putInt(marker).putLong(viewTicket).putInt(world.length).put(world).putShort((short) 0);
        landscapeWithdrawal = fitted.isEmpty() ? null : Arrays.copyOf(data.array(), data.position());
        if (!fitted.isEmpty()) {
            data.putShort(data.position() - 2, (short) fitted.size());
            data.putInt(originX).putInt(originZ);
            for (ChunkCoord pos : fitted) {
                data.put((byte) (pos.chunkX() - originX)).put((byte) (pos.chunkZ() - originZ));
            }
        }
        landscapeAnnounced = mapClient.sendPluginControlData(CHUNK_CHANNEL, data.array());
        DiagnosticRecorder.count(Row.PROVIDER_WATCH, landscapeAnnounced ? "announced" : "announceFailed");
    }

    private void decodeLandscape(ByteBuffer buffer, ReSyncFlowClient source, long generation) {
        if (buffer.remaining() < 10 || buffer.getLong() != viewTicket) return;
        int count = Short.toUnsignedInt(buffer.getShort());
        if (count > 1024 || buffer.remaining() != count * 8) throw new IllegalArgumentException("Invalid Terrain Changes");
        List<ChunkCoord> changed = new ArrayList<>(count);
        for (int i = 0; i < count; i++) changed.add(new ChunkCoord(buffer.getInt(), buffer.getInt()));
        ScreenManager.getInstance().execute(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) {
                if (closed || !active || source != mapClient || generation != epoch || invalidated == null) return;
                for (ChunkCoord pos : changed) {
                    if (!landscape.contains(pos)) continue;
                    DiagnosticRecorder.count(Row.PROVIDER_WATCH, "invalidations");
                    invalidated.accept(pos);
                }
            }
        });
    }

    private void announceView(boolean enabled) {
        ReSyncFlowClient client = mapClient;
        if (client == null || viewWorld == null || !client.isPluginChannelAvailable(CHUNK_CHANNEL)) return;
        viewAnnounced = client.sendPluginControlData(CHUNK_CHANNEL, encodeView(enabled));
        if (viewAnnounced && enabled) viewWithdrawal = encodeView(false);
    }

    private byte[] encodeView(boolean enabled) {
        byte[] world = viewWorld.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * 6 + Long.BYTES + world.length);
        buffer.putInt(VIEW_MAGIC).putLong(viewTicket).putInt(world.length).put(world);
        buffer.putInt(minX).putInt(minZ).putInt(enabled ? maxX : minX - 1).putInt(enabled ? maxZ : minZ - 1);
        return buffer.array();
    }

    private synchronized void scheduleFlush() {
        if (closed || !active || flushTask != null || queuedChunks.isEmpty() || sentChunks.size() >= 128) return;
        flushTask = TaskSchedulers.current().schedule(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) { flushTask = null; }
            flushRequests();
        }, Duration.ofMillis(Math.max(2, sendRetryMillis)));
    }

    private synchronized void flushRequests() {
        if (closed || !active || pendingChunks.isEmpty()) {
            return;
        }
        bindClient();
        ReSyncFlowClient client = mapClient;
        if (client == null || !client.isPluginChannelAvailable(CHUNK_CHANNEL)) {
            return;
        }
        while (!queuedChunks.isEmpty() && sentChunks.size() < 128) {
            int limit = Math.min(MAX_BATCH_SIZE, 128 - sentChunks.size());
            PendingChunk leader = null;
            var entries = queuedChunks.iterator();
            while (entries.hasNext()) {
                ChunkKey key = entries.next();
                PendingChunk pending = pendingChunks.get(key);
                if (pending == null) {
                    entries.remove();
                    continue;
                }
                if (leader == null || pending.priority < leader.priority) {
                    leader = pending;
                    if (leader.priority == 0) break;
                }
            }
            if (leader == null) return;
            List<PendingChunk> batch = new ArrayList<>(Math.min(queuedChunks.size(), limit));
            for (int priority = leader.priority; priority <= 4 && batch.size() < limit; priority++) {
                for (ChunkKey key : queuedChunks) {
                    if (batch.size() >= limit) break;
                    PendingChunk pending = pendingChunks.get(key);
                    if (pending == null || pending.priority != priority) continue;
                    if (key.loadedOnly != leader.key.loadedOnly || pending.objects != leader.objects
                            || !Objects.equals(key.ceiling, leader.key.ceiling) || !key.world.equals(leader.key.world)) continue;
                    batch.add(pending);
                }
            }
            if (batch.isEmpty()) {
                return;
            }
            byte[] payload = encodeRequest(leader.key.world, batch);
            for (PendingChunk pending : batch) sentChunks.put(pending.ticket, pending);
            if (!client.sendPluginData(CHUNK_CHANNEL, payload)) {
                DiagnosticRecorder.count(Row.PROVIDER_FLUSH, "batchSendFailed");
                for (PendingChunk pending : batch) sentChunks.remove(pending.ticket);
                sendRetryMillis = Math.min(250, Math.max(16, sendRetryMillis * 2));
                scheduleFlush();
                return;
            }
            sendRetryMillis = 0;
            var recording = DiagnosticRecorder.current();
            if (recording != null) recording.count(Row.PROVIDER_FLUSH, "batches");
            for (PendingChunk pending : batch) {
                queuedChunks.remove(pending.key);
                if (recording != null) recording.priority(Row.PROVIDER_FLUSH, pending.priority);
            }
        }
    }

    private void awaitReadiness() {
        Async<ReSyncFlowClient.ReadinessState> existing = readinessWait;
        if (existing != null && !existing.isDone()) {
            return;
        }
        readinessRetryUsed = true;
        Async<ReSyncFlowClient.ReadinessState> wait;
        try {
            wait = manager.awaitFlowClientConnected(serverId, false);
        } catch (RuntimeException failure) {
            failPending(new IllegalStateException("ReSync Unavailable", failure));
            return;
        }
        if (wait == null) {
            failPending(new IllegalStateException("ReSync Unavailable"));
            return;
        }
        readinessWait = wait;
        wait.whenComplete((state, failure) -> {
            if (closed || readinessWait != wait) {
                return;
            }
            readinessWait = null;
            if (failure != null || state != ReSyncFlowClient.ReadinessState.READY) {
                failPending(new IllegalStateException("ReSync Unavailable"));
                return;
            }
            bindClient();
            flushRequests();
        });
    }

    private byte[] encodeRequest(String worldName, List<PendingChunk> requests) {
        byte[] worldBytes = worldName.getBytes(StandardCharsets.UTF_8);
        Integer ceiling = requests.getFirst().key.ceiling;
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * 3 + (ceiling == null ? 0 : 3) + worldBytes.length + requests.size() * (Integer.BYTES * 3 + Long.BYTES));
        int version = requests.getFirst().key.loadedOnly ? landscapeVersion() : 0;
        if (ceiling != null) buffer.putInt(MapObjects.SLICE_REQUEST).putShort(ceiling.shortValue()).put((byte) 0);
        else buffer.putInt(requests.getFirst().objects ? MapObjects.REQUEST : !requests.getFirst().key.loadedOnly ? REQUEST_BATCH_MAGIC
                : version >= 3 ? LIGHT_BATCH_MAGIC : version >= 2 ? LAYERS_BATCH_MAGIC : LOADED_BATCH_MAGIC);
        buffer.putInt(worldBytes.length);
        buffer.put(worldBytes);
        buffer.putInt(requests.size());
        for (PendingChunk pending : requests) {
            buffer.putInt(pending.key.chunkX);
            buffer.putInt(pending.key.chunkZ);
            buffer.putInt(pending.priority);
            buffer.putLong(pending.ticket);
        }
        return buffer.array();
    }

    private void decodeChunkBatch(byte[] payload, ReSyncFlowClient source, long generation) {
        if (payload == null || payload.length < Integer.BYTES * 2) {
            failPending(new IllegalStateException("Invalid ReSync Chunk Response"), source, generation);
            return;
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            int marker = buffer.getInt();
            if (marker == LANDSCAPE_DIRTY_MAGIC) {
                decodeLandscape(buffer, source, generation);
                return;
            }
            if (marker == COLUMN_MAGIC) {
                decodeColumns(buffer, source, generation);
                return;
            }
            if (marker == 0x52435031) return;
            if (marker != RESPONSE_BATCH_MAGIC) {
                failPending(new IllegalStateException("Invalid ReSync Chunk Response Marker"), source, generation);
                return;
            }
            int count = buffer.getInt();
            if (count < 0 || count > MAX_BATCH_SIZE || buffer.remaining() < count * Integer.BYTES) {
                failPending(new IllegalStateException("Invalid ReSync Chunk Response Count"), source, generation);
                return;
            }
            List<ChunkReply> replies = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                if (buffer.remaining() < Long.BYTES + Integer.BYTES) throw new IllegalArgumentException("Invalid ReSync Chunk Ticket");
                long ticket = buffer.getLong();
                if (buffer.remaining() < Integer.BYTES) throw new IllegalArgumentException("Invalid ReSync Chunk World");
                int worldLength = buffer.getInt();
                if (worldLength <= 0 || worldLength > 256 || buffer.remaining() < worldLength + Integer.BYTES) throw new IllegalArgumentException("Invalid ReSync Chunk World");
                byte[] worldBytes = new byte[worldLength];
                buffer.get(worldBytes);
                String world = new String(worldBytes, StandardCharsets.UTF_8);
                int length = buffer.getInt();
                if (length < Integer.BYTES * 2 + Short.BYTES || length > buffer.remaining()) {
                    failPending(new IllegalStateException("Invalid ReSync Chunk Response Length"), source, generation);
                    return;
                }
                int x = buffer.getInt(buffer.position()), z = buffer.getInt(buffer.position() + Integer.BYTES);
                PendingChunk pending = sentChunks.get(ticket);
                if (pending == null || !pending.key.world.equals(world) || pending.key.chunkX != x || pending.key.chunkZ != z) {
                    buffer.position(buffer.position() + length);
                    continue;
                }
                ChunkKey key = pending.key;
                ByteBuffer chunkBuffer = buffer.slice();
                chunkBuffer.limit(length);
                buffer.position(buffer.position() + length);
                if (length == Integer.BYTES * 2 + Short.BYTES && chunkBuffer.getShort(Integer.BYTES * 2) == 0) {
                    replies.add(new ChunkReply(key, ticket, null));
                    continue;
                }
                List<WorldMapObject> objects = pending.objects ? decodeObjects(chunkBuffer, x, z) : List.of();
                WorldMapChunkSnapshot chunk = decodeChunk(chunkBuffer).withObjects(objects);
                replies.add(new ChunkReply(key, ticket, chunk));
                if (chunkBuffer.hasRemaining()) throw new IllegalArgumentException("Unexpected ReSync Chunk Data");
            }
            if (buffer.hasRemaining()) throw new IllegalArgumentException("Unexpected ReSync Chunk Response Data");
            if (replies.isEmpty()) return;
            ScreenManager.getInstance().execute(() -> {
                synchronized (ReSyncWorldMapDataProvider.this) {
                    if (closed || source != mapClient || generation != epoch) return;
                    for (ChunkReply reply : replies) completeChunk(reply);
                }
            });
        } catch (RuntimeException failure) {
            if (source == mapClient && generation == epoch) failPending(failure, source, generation);
        }
    }

    private void decodeColumns(ByteBuffer buffer, ReSyncFlowClient source, long generation) {
        if (buffer.remaining() < Long.BYTES + Integer.BYTES) throw new IllegalArgumentException("Invalid Map Columns");
        long ticket = buffer.getLong();
        if (ticket != viewTicket) return;
        int worldLength = buffer.getInt();
        if (worldLength <= 0 || worldLength > 256 || buffer.remaining() < worldLength + Long.BYTES + Integer.BYTES) throw new IllegalArgumentException("Invalid Map World");
        byte[] worldBytes = new byte[worldLength];
        buffer.get(worldBytes);
        String world = new String(worldBytes, StandardCharsets.UTF_8);
        long revision = buffer.getLong();
        int count = buffer.getInt();
        if (count < 0 || count > 256) throw new IllegalArgumentException("Invalid Map Column Count");
        List<WorldMapChunkPatch> updates = new ArrayList<>(count);
        int total = 0;
        for (int index = 0; index < count; index++) {
            if (buffer.remaining() < Integer.BYTES * 3) throw new IllegalArgumentException("Invalid Map Chunk Columns");
            int x = buffer.getInt();
            int z = buffer.getInt();
            int columns = buffer.getInt();
            total += columns;
            if (columns <= 0 || columns > 256 || total > 512) throw new IllegalArgumentException("Invalid Map Column Count");
            List<WorldMapChunkPatch.Column> values = new ArrayList<>(columns);
            for (int column = 0; column < columns; column++) {
                if (buffer.remaining() < Short.BYTES * 3) throw new IllegalArgumentException("Invalid Map Column");
                int position = Short.toUnsignedInt(buffer.getShort());
                int height = buffer.getShort();
                int length = Short.toUnsignedInt(buffer.getShort());
                if (length <= 0 || length > 512 || buffer.remaining() < length) throw new IllegalArgumentException("Invalid Map Block");
                byte[] block = new byte[length];
                buffer.get(block);
                values.add(new WorldMapChunkPatch.Column(position, new String(block, StandardCharsets.UTF_8), height));
            }
            updates.add(new WorldMapChunkPatch(x, z, revision, values));
        }
        if (buffer.hasRemaining()) throw new IllegalArgumentException("Unexpected Map Columns");
        ScreenManager.getInstance().execute(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) {
                if (closed || !active || source != mapClient || generation != epoch || ticket != viewTicket || !Objects.equals(world, viewWorld)) return;
                for (WorldMapChunkPatch update : updates) {
                    if (update.chunkX() < minX || update.chunkX() > maxX || update.chunkZ() < minZ || update.chunkZ() > maxZ) continue;
                    ChunkKey key = new ChunkKey(world, update.chunkX(), update.chunkZ(), false, null);
                    WorldMapChunkPatch previous = patches.get(key);
                    if (previous != null && previous.revision() >= update.revision()) continue;
                    patches.put(key, previous == null ? update : previous.merge(update));
                    DiagnosticRecorder.count(Row.PROVIDER_WATCH, "chunkPatches");
                    DiagnosticRecorder.add(Row.PROVIDER_WATCH, "patchedColumns", update.columns().size());
                    WorldMapChunkSnapshot cached = chunkCache.get(key);
                    if (cached != null && update.changes(cached)) chunkCache.put(key, update.apply(cached));
                    for (Map.Entry<Consumer<WorldMapChunkPatch>, String> entry : List.copyOf(chunkListeners.entrySet())) {
                        if (Objects.equals(world, entry.getValue())) entry.getKey().accept(update);
                    }
                }
            }
        });
    }

    private static final SurfaceDecoder<WorldMapChunkSnapshot, Layer> SURFACE = new SurfaceDecoder<>() {
        @Override protected Layer layer(String material, int bottom, int top) { return new Layer(material, bottom, top); }
        @Override protected Layer lit(Layer layer, int light) { return new Layer(layer.blockId(), layer.bottom(), layer.top(), light); }
        @Override protected WorldMapChunkSnapshot surface(int x, int z, String[] blocks, int[] heights, String[] biomes, String[] floors, int[] floorHeights,
                                                          Map<Integer, List<Layer>> layers, String[] sceneBlocks, int[] sceneLights) {
            return new WorldMapChunkSnapshot(x, z, blocks, heights, biomes, floors, floorHeights, null, layers, sceneBlocks, sceneLights);
        }
    };

    public static WorldMapChunkSnapshot decodeChunk(ByteBuffer buffer) { return SURFACE.decode(buffer); }

    private static List<WorldMapObject> decodeObjects(ByteBuffer input, int chunkX, int chunkZ) {
        int footer = input.limit() - Integer.BYTES;
        int size = input.getInt(footer);
        int start = footer - size;
        if (size < 0 || size > MapObjects.MAX_BYTES || start < Integer.BYTES * 2 + Short.BYTES)
            throw new IllegalArgumentException("Invalid Map Object Length");
        input.limit(start);
        if (size == 0) return List.of();
        byte[] bytes = new byte[size];
        ByteBuffer objects = input.duplicate();
        objects.limit(footer);
        objects.position(start);
        objects.get(bytes);
        try {
            var rows = FlowJson.parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonArray();
            if (rows.size() > MapObjects.MAX_ENTITIES) return List.of();
            var result = new ArrayList<WorldMapObject>(rows.size());
            for (var entry : rows) {
                var row = entry.getAsJsonArray();
                if (row.size() != 8) continue;
                UUID id = UUID.fromString(row.get(0).getAsString());
                String type = row.get(1).getAsString();
                if (!type.equals("minecraft:item_display") && !type.equals("minecraft:item")) continue;
                double x = row.get(2).getAsDouble(), y = row.get(3).getAsDouble(), z = row.get(4).getAsDouble();
                float yaw = row.get(5).getAsFloat(), pitch = row.get(6).getAsFloat();
                if (!(x >= chunkX * 16.0 && x < (chunkX + 1) * 16.0 && z >= chunkZ * 16.0 && z < (chunkZ + 1) * 16.0)
                        || !Double.isFinite(y) || !Float.isFinite(yaw) || !Float.isFinite(pitch)) continue;
                var traits = PlayerSceneUpdate.objectTraits(id, row.get(7).getAsJsonArray());
                if (traits.containsKey("item")) result.add(new WorldMapObject(id, type, x, y, z, yaw, pitch, traits));
            }
            return List.copyOf(result);
        } catch (RuntimeException invalid) {
            return List.of();
        }
    }

    private void completeChunk(ChunkReply reply) {
        ChunkKey key = reply.key();
        PendingChunk expected = pendingChunks.get(key);
        if (expected == null || expected.ticket() != reply.ticket()) {
            DiagnosticRecorder.count(Row.PROVIDER_REPLY, "lateReplies");
            return;
        }
        DiagnosticRecorder.count(Row.PROVIDER_REPLY, reply.chunk() == null ? "emptyReplies" : "replies");
        WorldMapChunkSnapshot chunk = reply.chunk();
        if (chunk == null && !key.loadedOnly) chunk = WorldMapChunkSnapshot.empty(key.chunkX, key.chunkZ);
        if (chunk != null && !key.loadedOnly) {
            WorldMapChunkPatch patch = patches.get(key);
            if (patch != null && patch.changes(chunk)) chunk = patch.apply(chunk);
            if (chunkCache.size() >= 2048) chunkCache.remove(chunkCache.keySet().iterator().next());
            chunkCache.put(key, chunk);
        }
        PendingChunk pending = pendingChunks.remove(key);
        queuedChunks.remove(key);
        sentChunks.remove(reply.ticket());
        scheduleFlush();
        if (pending != null) {
            pending.result.complete(chunk);
        }
    }

    private void failPending(Throwable failure) {
        failPending(failure, mapClient, epoch);
    }

    private synchronized void failPending(Throwable failure, ReSyncFlowClient source, long generation) {
        if (source != mapClient || generation != epoch) return;
        List<PendingChunk> failed = List.copyOf(pendingChunks.values());
        ScreenManager.getInstance().execute(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) {
                if (source == mapClient && generation == epoch) failPendingOnUi(failure, failed);
            }
        });
    }

    private synchronized void failPendingOnUi(Throwable failure, List<PendingChunk> failed) {
        for (PendingChunk pending : failed) {
            if (pendingChunks.remove(pending.key, pending)) {
                queuedChunks.remove(pending.key);
                sentChunks.remove(pending.ticket);
                DiagnosticRecorder.count(Row.PROVIDER_REPLY, "errors");
                pending.result.fail(failure);
            }
        }
    }

    private WorldMapWorldSnapshot convertWorldSnapshot(String worldName, WorldMapSnapshot snapshot) {
        if (snapshot == null) {
            return WorldMapWorldSnapshot.empty(worldName);
        }
        List<WorldMapOverlay> overlays = new ArrayList<>();
        for (WorldMapDrawing drawing : snapshot.getDrawings()) {
            if (drawing == null) {
                continue;
            }
            List<WorldMapPoint> points = new ArrayList<>();
            for (WorldMapCoordinate coordinate : drawing.getCoordinates()) {
                if (coordinate != null) {
                    points.add(new WorldMapPoint(coordinate.getX(), coordinate.getY(), coordinate.getZ()));
                }
            }
            Map<String, String> data = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : drawing.getData().entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    data.put(entry.getKey(), FlowJson.text(entry.getValue()));
                }
            }
            overlays.add(new WorldMapOverlay(drawing.getDrawingId(), drawing.getLabel(), drawing.getKind(), drawing.getWorldName(), points, data));
        }
        return new WorldMapWorldSnapshot(worldName, overlays, snapshot.getGeneratedAt());
    }

    private List<MinecraftPlayerLocation> playerLocations(String worldName, List<PlayerDossier> dossiers) {
        Set<UUID> ids = new LinkedHashSet<>();
        List<MinecraftPlayerLocation> result = new ArrayList<>();
        for (PlayerDossier dossier : dossiers) {
            if (dossier == null || !dossier.isOnline()) {
                continue;
            }
            UUID uuid = parseUuid(dossier.getPlayerId());
            if (uuid != null) ids.add(uuid);
            Map<String, Object> data = locationData(dossier);
            String dimension = text(data, "world", text(data, "dimension", ""));
            if (!dimension.isBlank() && !dimension.equalsIgnoreCase(worldName)) {
                continue;
            }
            double x = number(data, "x"), y = number(data, "y"), z = number(data, "z");
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) continue;
            PlayerFacetState location = dossier.getFacets().get("worldLocation");
            result.add(new MinecraftPlayerLocation(uuid, dossier.getPlayerName(), x, y, z,
                dimension.isBlank() ? worldName : dimension, true, (float) number(data, "yaw"), (float) number(data, "pitch"),
                (float) number(data, "bodyYaw"), location == null ? 0 : location.getUpdatedAt()));
        }
        if (!onlinePlayers.equals(ids)) onlinePlayers = Set.copyOf(ids);
        return List.copyOf(result);
    }

    private Map<String, Object> locationData(PlayerDossier dossier) {
        PlayerFacetState worldLocation = dossier.getFacets().get("worldLocation");
        if (worldLocation != null && !worldLocation.getData().isEmpty()) {
            return worldLocation.getData();
        }
        PlayerFacetState playerData = dossier.getFacets().get("playerData");
        if (playerData == null || playerData.getData().isEmpty()) {
            return Map.of();
        }
        Object location = playerData.getData().get("location");
        if (location instanceof Map<?, ?> values) {
            Map<String, Object> result = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : values.entrySet()) {
                if (entry.getKey() != null) {
                    result.put(FlowJson.text(entry.getKey()), entry.getValue());
                }
            }
            return result;
        }
        return Map.of();
    }

    private String text(Map<String, Object> values, String key, String fallback) {
        Object value = values.get(key);
        return value == null ? fallback : FlowJson.text(value);
    }

    private double number(Map<String, Object> values, String key) {
        Object value = values.get(key);
        if (value instanceof Number number && Double.isFinite(number.doubleValue())) {
            return number.doubleValue();
        }
        try {
            return value == null ? Double.NaN : Double.parseDouble(FlowJson.text(value));
        } catch (NumberFormatException ignored) {
            return Double.NaN;
        }
    }

    private UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private record ChunkKey(String world, int chunkX, int chunkZ, boolean loadedOnly, Integer ceiling) {
    }

    private record ChunkReply(ChunkKey key, long ticket, WorldMapChunkSnapshot chunk) {}

    private record PendingChunk(ChunkKey key, int priority, long ticket, boolean objects, Async<WorldMapChunkSnapshot> result) {
    }
}
