package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import java.time.Duration;
import redxax.oxy.remotely.flow.data.FlowJson;

import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.world.WorldMapCoordinate;
import redxax.oxy.remotely.data.flow.world.WorldMapDrawing;
import redxax.oxy.remotely.data.flow.world.WorldMapSnapshot;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rescreen.platform.Async;
import restudio.rebase.ui.worldmap.WorldMapChunkSnapshot;
import restudio.rebase.ui.worldmap.WorldMapChunkPatch;
import restudio.rebase.ui.worldmap.WorldMapDataProvider;
import restudio.rebase.ui.worldmap.WorldMapOverlay;
import restudio.rebase.ui.worldmap.WorldMapPoint;
import restudio.rebase.ui.worldmap.WorldMapWorldSnapshot;
import restudio.rebase.worldmap.WorldMapModels.ChunkCoord;
import restudio.rebase.worldmap.WorldSurfaceChunk.Layer;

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
    private static final int COLUMN_COUNT = 16 * 16;
    private static final BrowserSafeState.LongValue REQUEST_IDS = new BrowserSafeState.LongValue();

    private final FlowManager manager;
    private final String serverId;
    private final Map<ChunkKey, WorldMapChunkSnapshot> chunkCache = BrowserSafeState.map();
    private final Map<ChunkKey, WorldMapChunkPatch> patches = BrowserSafeState.map();
    private final Map<Consumer<WorldMapChunkPatch>, String> chunkListeners = BrowserSafeState.map();
    private final long viewTicket = REQUEST_IDS.incrementAndGet();
    private final Map<ChunkKey, PendingChunk> pendingChunks = BrowserSafeState.map();
    private final Set<ChunkKey> queuedChunks = new LinkedHashSet<>();
    private final Map<ReSyncFlowClient, ReSyncFlowClient.PluginChannelListener> listeners = BrowserSafeState.map();
    private final Map<ReSyncFlowClient, Consumer<String>> protocolListeners = BrowserSafeState.map();
    private volatile boolean closed;
    private volatile boolean active = true;
    private volatile ReSyncFlowClient mapClient;
    private AutoCloseable mapWatch;
    private AutoCloseable channelWatch;
    private AutoCloseable terrainWatch;
    private long terrainGeneration;
    private volatile long epoch;
    private long playersRevision = -1;
    private String playersWorld = "";
    private List<MinecraftPlayerLocation> playerView = List.of();
    private TaskScheduler.ScheduledTask flushTask;
    private final Set<ChunkKey> sentChunks = BrowserSafeState.set();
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
    private Consumer<ChunkCoord> invalidated;
    private boolean landscapeAnnounced;
    private volatile Async<ReSyncFlowClient.ReadinessState> readinessWait;
    private volatile boolean readinessRetryUsed;

    public ReSyncWorldMapDataProvider(FlowManager manager, String serverId) {
        this.manager = manager;
        this.serverId = serverId == null ? "" : serverId.trim();
    }

    public static boolean available(ReSyncFlowClient client) {
        return client != null && client.isPluginChannelAvailable(CHUNK_CHANNEL);
    }

    @Override
    public synchronized Async<WorldMapChunkSnapshot> chunk(String worldName, int chunkX, int chunkZ, int priority) {
        return requestChunk(worldName, chunkX, chunkZ, priority, false);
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
        return requestChunk(worldName, chunkX, chunkZ, 2, true);
    }

    private Async<WorldMapChunkSnapshot> requestChunk(String worldName, int chunkX, int chunkZ, int priority, boolean loadedOnly) {
        if (closed || !active) {
            return Async.failed(new IllegalStateException("World Map Provider Is Inactive"));
        }
        if (manager == null || serverId.isBlank() || worldName == null || worldName.isBlank()) {
            return Async.failed(new IllegalArgumentException("ReSync World Map Configuration Is Incomplete"));
        }
        if (!loadedOnly || mapClient == null) bindClient();
        String normalizedWorld = worldName.trim();
        if (viewWorld != null && (!viewWorld.equals(normalizedWorld) || !loadedOnly && (chunkX < minX || chunkX > maxX || chunkZ < minZ || chunkZ > maxZ))) {
            return Async.failed(new IllegalStateException("Chunk Is Outside The Visible Map"));
        }
        ChunkKey key = new ChunkKey(normalizedWorld, chunkX, chunkZ, loadedOnly);
        WorldMapChunkSnapshot cached = loadedOnly ? null : chunkCache.get(key);
        if (cached != null) {
            return Async.completed(cached);
        }
        PendingChunk existing = pendingChunks.get(key);
        if (existing != null) {
            return existing.result;
        }
        PendingChunk pending = new PendingChunk(key, Math.max(0, Math.min(4, priority)), REQUEST_IDS.incrementAndGet(), Async.pending());
        PendingChunk previous = pendingChunks.putIfAbsent(key, pending);
        if (previous != null) {
            return previous.result;
        }
        if (pendingChunks.size() > 1024) {
            pendingChunks.remove(key, pending);
            return Async.failed(new IllegalStateException("World Map Is Loading Too Many Chunks"));
        }
        queuedChunks.add(key);
        TaskScheduler.ScheduledTask timeout = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().execute(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) {
                if (pendingChunks.remove(key, pending)) {
                    queuedChunks.remove(key);
                    sentChunks.remove(key);
                    scheduleFlush();
                    pending.result.fail(new IllegalStateException("World Map Chunk Request Timed Out"));
                }
            }
        }), Duration.ofSeconds(8));
        pending.result.whenComplete((value, failure) -> timeout.cancel());
        pending.result.onCancel(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) {
                if (pendingChunks.remove(key, pending)) {
                    queuedChunks.remove(key);
                    sentChunks.remove(key);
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

    @Override
    public synchronized Async<List<MinecraftPlayerLocation>> players(String worldName) {
        if (closed || !active || manager == null || serverId.isBlank()) return Async.completed(List.of());
        bindClient();
        long revision = manager.getPlayerTrackingRevision(serverId);
        if (revision != playersRevision || !Objects.equals(worldName, playersWorld)) {
            playersRevision = revision;
            playersWorld = worldName;
            playerView = playerLocations(worldName, manager.getOnlinePlayersForServer(serverId));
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
        for (ChunkKey key : pendingChunks.keySet()) if (!sentChunks.contains(key)) queuedChunks.add(key);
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
        chunkListeners.clear();
    }

    private synchronized void bindClient() {
        if (closed || !active || manager == null) {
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
            queuedChunks.addAll(pendingChunks.keySet());
            chunkCache.clear();
            patches.clear();
            viewAnnounced = landscapeAnnounced = false;
            epoch++;
            mapClient = client;
            playersRevision = -1;
            playerView = List.of();
        }
        if (active && mapWatch == null) mapWatch = client.watchMap();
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
        if (mapWatch != null) {
            try { mapWatch.close(); } catch (Exception ignored) { }
            mapWatch = null;
        }
        mapClient = null;
    }

    private void closeTerrainWatch() {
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
            if (mapWatch != null) {
                try { mapWatch.close(); } catch (Exception ignored) { }
                mapWatch = null;
            }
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
            if (!key.world.equals(world) || !key.loadedOnly && (key.chunkX < minX || key.chunkX > maxX || key.chunkZ < minZ || key.chunkZ > maxZ)) pending.result.cancel();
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

    @Override public synchronized void surfaceView(String world, List<ChunkCoord> visible, Consumer<ChunkCoord> invalidated) {
        this.invalidated = visible.isEmpty() ? null : invalidated;
        if (Objects.equals(world, landscapeWorld) && visible.size() == landscape.size() && landscape.containsAll(visible)) return;
        landscapeWorld = world;
        landscape = Set.copyOf(visible);
        landscapeAnnounced = false;
        bindClient();
    }

    private void announceLandscape() {
        if (landscapeWorld == null || !active || !available(mapClient) || landscapeVersion() < 2) return;
        byte[] world = landscapeWorld.getBytes(StandardCharsets.UTF_8);
        ByteBuffer data = ByteBuffer.allocate(18 + world.length + (landscape.isEmpty() ? 0 : 8 + landscape.size() * 2));
        data.putInt(LANDSCAPE_VIEW_MAGIC).putLong(viewTicket).putInt(world.length).put(world).putShort((short) 0);
        landscapeWithdrawal = landscape.isEmpty() ? null : Arrays.copyOf(data.array(), data.position());
        if (!landscape.isEmpty()) {
            ChunkCoord origin = landscape.iterator().next();
            data.putShort(data.position() - 2, (short) landscape.size());
            data.putInt(origin.chunkX()).putInt(origin.chunkZ());
            for (ChunkCoord pos : landscape) {
                data.put((byte) (pos.chunkX() - origin.chunkX())).put((byte) (pos.chunkZ() - origin.chunkZ()));
            }
        }
        landscapeAnnounced = mapClient.sendPluginControlData(CHUNK_CHANNEL, data.array());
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
                for (ChunkCoord pos : changed) if (landscape.contains(pos)) invalidated.accept(pos);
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
        if (closed || flushTask != null || queuedChunks.isEmpty() || sentChunks.size() >= 128) return;
        flushTask = TaskSchedulers.current().schedule(() -> {
            synchronized (ReSyncWorldMapDataProvider.this) { flushTask = null; }
            flushRequests();
        }, Duration.ofMillis(landscape.isEmpty() ? 16 : 2));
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
            List<PendingChunk> batch = new ArrayList<>(Math.min(queuedChunks.size(), limit));
            var entries = queuedChunks.iterator();
            while (entries.hasNext() && batch.size() < limit) {
                ChunkKey key = entries.next();
                PendingChunk pending = pendingChunks.get(key);
                if (pending == null) {
                    entries.remove();
                    continue;
                }
                if (!batch.isEmpty() && (key.loadedOnly != batch.getFirst().key.loadedOnly || !key.world.equals(batch.getFirst().key.world))) continue;
                batch.add(pending);
            }
            if (batch.isEmpty()) {
                return;
            }
            byte[] payload = encodeRequest(batch.getFirst().key.world, batch);
            if (!client.sendPluginData(CHUNK_CHANNEL, payload)) {
                return;
            }
            for (PendingChunk pending : batch) {
                queuedChunks.remove(pending.key);
                sentChunks.add(pending.key);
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
        ByteBuffer buffer = ByteBuffer.allocate(Integer.BYTES * 3 + worldBytes.length + requests.size() * (Integer.BYTES * 3 + Long.BYTES));
        int version = requests.getFirst().key.loadedOnly ? landscapeVersion() : 0;
        buffer.putInt(!requests.getFirst().key.loadedOnly ? REQUEST_BATCH_MAGIC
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
                ChunkKey key = new ChunkKey(world, x, z, true);
                PendingChunk pending = pendingChunks.get(key);
                if (pending == null || pending.ticket != ticket) {
                    key = new ChunkKey(world, x, z, false);
                    pending = pendingChunks.get(key);
                }
                if (pending == null || pending.ticket != ticket) {
                    buffer.position(buffer.position() + length);
                    continue;
                }
                ByteBuffer chunkBuffer = buffer.slice();
                chunkBuffer.limit(length);
                buffer.position(buffer.position() + length);
                if (length == Integer.BYTES * 2 + Short.BYTES && chunkBuffer.getShort(Integer.BYTES * 2) == 0) {
                    replies.add(new ChunkReply(key, ticket, null));
                    continue;
                }
                WorldMapChunkSnapshot chunk = decodeChunk(chunkBuffer);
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
                    ChunkKey key = new ChunkKey(world, update.chunkX(), update.chunkZ(), false);
                    WorldMapChunkPatch previous = patches.get(key);
                    if (previous != null && previous.revision() >= update.revision()) continue;
                    patches.put(key, previous == null ? update : previous.merge(update));
                    WorldMapChunkSnapshot cached = chunkCache.get(key);
                    if (cached != null && update.changes(cached)) chunkCache.put(key, update.apply(cached));
                    for (Map.Entry<Consumer<WorldMapChunkPatch>, String> entry : List.copyOf(chunkListeners.entrySet())) {
                        if (Objects.equals(world, entry.getValue())) entry.getKey().accept(update);
                    }
                }
            }
        });
    }

    public static WorldMapChunkSnapshot decodeChunk(ByteBuffer buffer) {
        if (buffer.remaining() < Integer.BYTES * 2 + Short.BYTES) {
            throw new IllegalArgumentException("Invalid ReSync Chunk Data");
        }
        int chunkX = buffer.getInt();
        int chunkZ = buffer.getInt();
        int paletteSize = Short.toUnsignedInt(buffer.getShort());
        if (paletteSize == 0 || paletteSize > 4096) {
            throw new IllegalArgumentException("Invalid ReSync Chunk Palette");
        }
        String[] palette = decodePalette(buffer, paletteSize);
        if (buffer.remaining() < COLUMN_COUNT * Short.BYTES * 2) {
            throw new IllegalArgumentException("Invalid ReSync Chunk Columns");
        }
        String[] blockIds = new String[COLUMN_COUNT];
        int[] heights = new int[COLUMN_COUNT];
        for (int index = 0; index < COLUMN_COUNT; index++) {
            heights[index] = buffer.getShort();
            int paletteIndex = Short.toUnsignedInt(buffer.getShort());
            if (paletteIndex >= palette.length) throw new IllegalArgumentException("Invalid ReSync Chunk Palette Index");
            blockIds[index] = palette[paletteIndex];
        }
        if (!buffer.hasRemaining()) return new WorldMapChunkSnapshot(chunkX, chunkZ, blockIds, heights, null, null, null);
        int floors = Short.toUnsignedInt(buffer.getShort());
        if (floors > COLUMN_COUNT || buffer.remaining() < floors * 5) throw new IllegalArgumentException("Invalid ReSync Chunk Floors");
        String[] floorIds = blockIds.clone();
        int[] floorHeights = heights.clone();
        for (int i = 0; i < floors; i++) {
            int index = Byte.toUnsignedInt(buffer.get());
            floorHeights[index] = buffer.getShort();
            int block = Short.toUnsignedInt(buffer.getShort());
            if (block >= palette.length) throw new IllegalArgumentException("Invalid ReSync Floor Block");
            floorIds[index] = palette[block];
        }
        String[] biomes = null;
        String[] sceneBlocks = null;
        int[] sceneLights = null;
        Map<Integer, List<Layer>> layers = null;
        if (buffer.hasRemaining()) {
            int count = Byte.toUnsignedInt(buffer.get());
            if (count < 1 || count > 16) throw new IllegalArgumentException("Invalid ReSync Biome Palette");
            String[] names = decodePalette(buffer, count);
            if (buffer.remaining() < 16) throw new IllegalArgumentException("Invalid ReSync Biome Samples");
            biomes = new String[COLUMN_COUNT];
            for (int sample = 0; sample < 16; sample++) {
                int biome = Byte.toUnsignedInt(buffer.get());
                if (biome >= names.length) throw new IllegalArgumentException("Invalid ReSync Biome Index");
                int start = (sample >> 2) * 64 + (sample & 3) * 4;
                for (int z = start; z < start + 64; z += 16) Arrays.fill(biomes, z, z + 4, names[biome]);
            }
            if (buffer.hasRemaining()) {
                decodeBiomes(buffer, names, biomes);
                layers = decodeLayers(buffer, palette, heights, floorHeights);
                if (buffer.hasRemaining()) {
                    int states = Short.toUnsignedInt(buffer.getShort());
                    if (states > COLUMN_COUNT) throw new IllegalArgumentException("Invalid Terrain State Count");
                    if (states > 0) sceneBlocks = new String[COLUMN_COUNT];
                    for (int i = 0; i < states; i++) {
                        int column = Byte.toUnsignedInt(buffer.get()), id = varInt(buffer);
                        if (id >= palette.length || sceneBlocks[column] != null || layers.containsKey(column))
                            throw new IllegalArgumentException("Invalid Terrain State");
                        sceneBlocks[column] = palette[id];
                    }
                    sceneLights = decodeLights(buffer, layers);
                }
                if (!layers.isEmpty()) layers.replaceAll((index, runs) -> List.copyOf(runs));
            }
        }
        return new WorldMapChunkSnapshot(chunkX, chunkZ, blockIds, heights, biomes, floorIds, floorHeights, null, layers, sceneBlocks, sceneLights);
    }

    private static void decodeBiomes(ByteBuffer buffer, String[] names, String[] biomes) {
        int added = Short.toUnsignedInt(buffer.getShort());
        if (names.length + added > COLUMN_COUNT + 16) throw new IllegalArgumentException("Invalid Terrain Biome Count");
        if (added > 0) {
            String[] more = decodePalette(buffer, added);
            names = Arrays.copyOf(names, names.length + added);
            System.arraycopy(more, 0, names, names.length - added, added);
        }
        int bits = Integer.SIZE - Integer.numberOfLeadingZeros(names.length - 1);
        if (bits == 0) return;
        int mask = (1 << bits) - 1;
        int packed = 0, filled = 0;
        for (int i = 0; i < biomes.length; i++) {
            while (filled < bits) {
                packed |= Byte.toUnsignedInt(buffer.get()) << filled;
                filled += 8;
            }
            int id = packed & mask;
            if (id >= names.length) throw new IllegalArgumentException("Invalid Terrain Biome");
            biomes[i] = names[id];
            packed >>>= bits;
            filled -= bits;
        }
    }

    private static Map<Integer, List<Layer>> decodeLayers(ByteBuffer buffer, String[] palette, int[] heights, int[] floors) {
        int count = Short.toUnsignedInt(buffer.getShort());
        if (count > COLUMN_COUNT) throw new IllegalArgumentException("Invalid Terrain Layers");
        if (count == 0) return Map.of();
        Map<Integer, List<Layer>> layers = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            int index = Byte.toUnsignedInt(buffer.get());
            int size = varInt(buffer);
            if (size <= 0 || size > 4096 || size * 3 > buffer.remaining() || layers.containsKey(index))
                throw new IllegalArgumentException("Invalid Terrain Layer Count");
            List<Layer> runs = new ArrayList<>(size);
            int y = floors[index];
            for (int j = 0; j < size; j++) {
                int bottom = y + 1 + varInt(buffer);
                y = bottom + varInt(buffer);
                int type = varInt(buffer);
                if (type >= palette.length || y > heights[index]) throw new IllegalArgumentException("Invalid Terrain Layer");
                runs.add(new Layer(palette[type], bottom, y));
            }
            if (y != heights[index]) throw new IllegalArgumentException("Incomplete Terrain Layers");
            layers.put(index, runs);
        }
        return layers;
    }

    private static int[] decodeLights(ByteBuffer buffer, Map<Integer, List<Layer>> layers) {
        int[] floor = new int[COLUMN_COUNT];
        int remaining = 0, light = 0;
        for (int index = 0; index < COLUMN_COUNT; index++) {
            List<Layer> runs = layers.getOrDefault(index, List.of());
            for (int i = -1; i < runs.size(); i++) {
                if (remaining == 0) {
                    light = Byte.toUnsignedInt(buffer.get());
                    remaining = varInt(buffer);
                    if (remaining == 0) throw new IllegalArgumentException("Empty Terrain Light Run");
                }
                remaining--;
                if (i < 0) floor[index] = light;
                else {
                    Layer run = runs.get(i);
                    runs.set(i, new Layer(run.blockId(), run.bottom(), run.top(), light));
                }
            }
        }
        if (remaining != 0) throw new IllegalArgumentException("Oversized Terrain Light Run");
        return floor;
    }

    private static int varInt(ByteBuffer buffer) {
        int value = Byte.toUnsignedInt(buffer.get());
        if (value < 128) return value;
        int high = Byte.toUnsignedInt(buffer.get());
        if (high >= 128) throw new IllegalArgumentException("Invalid Terrain Value");
        return (value & 127) | high << 7;
    }

    private static String[] decodePalette(ByteBuffer buffer, int size) {
        String[] palette = new String[size];
        for (int index = 0; index < size; index++) {
            int length = Short.toUnsignedInt(buffer.getShort());
            if (length <= 0 || length > buffer.remaining()) throw new IllegalArgumentException("Invalid ReSync Chunk Palette Entry");
            byte[] bytes = new byte[length];
            buffer.get(bytes);
            palette[index] = new String(bytes, StandardCharsets.UTF_8);
        }
        return palette;
    }

    private void completeChunk(ChunkReply reply) {
        ChunkKey key = reply.key();
        PendingChunk expected = pendingChunks.get(key);
        if (expected == null || expected.ticket() != reply.ticket()) return;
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
        sentChunks.remove(key);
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
                sentChunks.remove(pending.key);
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
        if (worldName == null || worldName.isBlank() || dossiers == null || dossiers.isEmpty()) {
            return List.of();
        }
        List<MinecraftPlayerLocation> result = new ArrayList<>();
        for (PlayerDossier dossier : dossiers) {
            if (dossier == null || !dossier.isOnline()) {
                continue;
            }
            Map<String, Object> data = locationData(dossier);
            String dimension = text(data, "world", text(data, "dimension", ""));
            if (!dimension.isBlank() && !dimension.equalsIgnoreCase(worldName)) {
                continue;
            }
            if (data.isEmpty()) {
                continue;
            }
            UUID uuid = parseUuid(dossier.getPlayerId());
            result.add(new MinecraftPlayerLocation(uuid, dossier.getPlayerName(), number(data, "x"), number(data, "y"), number(data, "z"),
                dimension.isBlank() ? worldName : dimension, true));
        }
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
            return value == null ? 0.0 : Double.parseDouble(FlowJson.text(value));
        } catch (NumberFormatException ignored) {
            return 0.0;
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

    private record ChunkKey(String world, int chunkX, int chunkZ, boolean loadedOnly) {
    }

    private record ChunkReply(ChunkKey key, long ticket, WorldMapChunkSnapshot chunk) {}

    private record PendingChunk(ChunkKey key, int priority, long ticket, Async<WorldMapChunkSnapshot> result) {
    }
}
