package redxax.oxy.remotely.packcontent;

import com.google.gson.JsonElement;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.flow.ui.ItemIconPreview;
import redxax.oxy.remotely.flow.ui.ItemOptionCatalog;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSink;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import redxax.restudio.Remodel.minecraft.MinecraftGameItems;
import redxax.restudio.Remodel.minecraft.MinecraftItemTexture;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.game.MinecraftRenderScope;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.assets.ImageAsset;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.JsonTreeParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.HashSet;
import java.util.function.Consumer;

public final class ServerPackContent implements MinecraftRenderScope {
    private static final int MAX_ASSETS = 2048;
    private static final int MAX_PENDING = 128;
    private static final int MAX_FILE_BYTES = 16 * 1024 * 1024;
    private static final long MAX_RESIDENT_BYTES = 64L * 1024 * 1024;
    private static final long MAX_IMAGE_COST = 256L * 1024 * 1024;
    private static long nextImageOwner;
    private final long imageOwner = ++nextImageOwner;
    private static final Map<Object, Map<String, ServerPackContent>> OWNERS = new IdentityHashMap<>();
    private final Object owner;
    private final String serverId;
    private final RemoteFileSystemProvider files;
    private final RemotePath workspace;
    private final ServerScreenHost host;
    private volatile MinecraftGameAssets base;
    private final FlowManager manager;
    private final PackAssets assets = new PackAssets();
    private final Map<String, Asset> admitted = new LinkedHashMap<>();
    private final Set<ImageLoad> imageLoads = new HashSet<>();
    private final Set<String> requested = new HashSet<>();
    private final ArrayDeque<String> pending = new ArrayDeque<>();
    private final Map<MinecraftRenderItem, MinecraftRenderItem> projections = new IdentityHashMap<>();
    private final Map<MinecraftRenderItem, Optional<MinecraftAssetReference>> textures = new IdentityHashMap<>();
    private List<RemotePath> roots = List.of();
    private PackArchive archive;
    private ArchiveIdentity archiveIdentity;
    private FlowManager.ServerConnectionToken connection;
    private long catalogRevision = Long.MIN_VALUE;
    private long baseRevision = Long.MIN_VALUE;
    private long revision = 1;
    private long generation = 1;
    private long residentBytes;
    private long residentImageCost;
    private long stagingImageCost;
    private int references;
    private int loading;
    private boolean discovering;
    private boolean closed;
    private String issue = "";

    private ServerPackContent(Object owner, ServerScreenHost host, Object target, String serverId) {
        this.owner = owner;
        this.host = host;
        this.serverId = serverId;
        ServerScreenHost.StorageFiles storage = host.storageFiles(target);
        files = storage.provider();
        workspace = storage.root();
        base = host.application().getGameAssets();
        manager = FlowManager.getInstance();
    }

    public static Lease acquire(ServerScreenHost host, Object target, String serverId) {
        if (host == null || target == null || serverId == null || serverId.isBlank()) return new Lease(null);
        Object owner = host.fileSourceOwner(target);
        if (owner == null) owner = host.application();
        ServerPackContent scope;
        synchronized (OWNERS) {
            Map<String, ServerPackContent> servers = OWNERS.computeIfAbsent(owner, ignored -> new LinkedHashMap<>());
            scope = servers.get(serverId);
            if (scope == null || scope.closed) {
                scope = new ServerPackContent(owner, host, target, serverId);
                servers.put(serverId, scope);
            }
            scope.references++;
        }
        scope.refresh();
        ItemOptionCatalog.ensureLoaded(serverId);
        return new Lease(scope);
    }

    public static final class Lease implements AutoCloseable {
        private ServerPackContent scope;
        private Lease(ServerPackContent scope) { this.scope = scope; }
        public MinecraftRenderScope scope() { return scope; }
        public void refresh() {
            ServerPackContent current;
            synchronized (this) { current = scope; }
            if (current == null) return;
            synchronized (current) { current.catalogRevision = Long.MIN_VALUE; }
            current.refresh();
        }
        @Override public void close() {
            ServerPackContent current;
            synchronized (this) { current = scope; scope = null; }
            if (current == null) return;
            synchronized (OWNERS) {
                if (--current.references > 0) return;
                Map<String, ServerPackContent> servers = OWNERS.get(current.owner);
                if (servers != null) {
                    servers.remove(current.serverId, current);
                    if (servers.isEmpty()) OWNERS.remove(current.owner);
                }
            }
            current.close();
        }
    }

    @Override public MinecraftGameAssets assets() { refresh(); return assets; }
    @Override public long revision() { refresh(); synchronized (this) { return revision; } }
    @Override public synchronized boolean active() { return !closed; }

    private void refresh() {
        FlowManager.ServerConnectionToken next = manager == null ? null : manager.currentServerConnectionToken(serverId);
        long catalog = OptionCatalogCache.getInstance().lookup(serverId, ItemOptionCatalog.SOURCE).revision();
        MinecraftGameAssets nextBase = host.application().getGameAssets();
        long vanilla = nextBase == null ? 0 : nextBase.revision();
        long ticket;
        List<Async<ImageAsset>> cancelled;
        synchronized (this) {
            if (closed) return;
            if (Objects.equals(connection, next) && catalogRevision == catalog && baseRevision == vanilla && base == nextBase) return;
            boolean packChanged = !Objects.equals(connection, next) || catalogRevision != catalog;
            connection = next;
            catalogRevision = catalog;
            baseRevision = vanilla;
            base = nextBase;
            projections.clear();
            textures.clear();
            revision++;
            if (!packChanged) return;
            generation++;
            ticket = generation;
            releaseImages();
            admitted.clear();
            requested.clear();
            pending.clear();
            roots = List.of();
            archive = null;
            archiveIdentity = null;
            residentBytes = 0;
            residentImageCost = 0;
            cancelled = retireImageLoads();
            loading = 0;
            discovering = true;
            issue = "";
        }
        cancelled.forEach(Async::cancel);
        dispatch(ticket, () -> discover(ticket));
    }

    private void discover(long ticket) {
        NexoGlyphLoader.Files source = new NexoGlyphLoader.Files() {
            @Override public Async<List<NexoGlyphLoader.Entry>> list(RemotePath path) {
                return files.ls(path).thenApply(entries -> entries == null ? List.of() : entries.stream()
                    .map(entry -> new NexoGlyphLoader.Entry(entry.path, entry.isDirectory)).toList());
            }
            @Override public Async<String> read(RemotePath path) { return files.read(path); }
            @Override public Async<Boolean> exists(RemotePath path) { return files.exists(path); }
        };
        NexoGlyphLoader.detectRoot(source, workspace).exceptionally(ignored -> Optional.empty()).thenCompose(root -> {
            RemotePath nexo = root.orElse(workspace.resolve("plugins").resolve("Nexo"));
            List<RemotePath> candidates = List.of(nexo.resolve("pack").resolve("assets"),
                nexo.resolve("pack").resolve("generated").resolve("assets"),
                workspace.resolve("plugins").resolve("ItemsAdder").resolve("output").resolve("generated").resolve("assets"));
            List<RemotePath> found = new ArrayList<>();
            Async<Void> scan = Async.completed(null);
            for (RemotePath candidate : candidates) {
                scan = scan.thenCompose(ignored -> files.exists(candidate).exceptionally(failure -> false)
                    .thenAccept(exists -> { if (exists) found.add(candidate); }));
            }
            return scan.thenCompose(ignored -> loadArchive(nexo, ticket)).thenApply(pack -> {
                synchronized (this) { if (!closed && generation == ticket) archive = pack; }
                return List.copyOf(found);
            });
        }).whenComplete((found, failure) -> {
            synchronized (this) {
                if (closed || generation != ticket) return;
                roots = failure == null && found != null ? found : List.of();
                discovering = false;
                revision++;
                textures.clear();
            }
            drain();
        });
    }

    private record ArchiveIdentity(RemotePath path, Map<String, String> metadata, String size) {}

    private Async<PackArchive> loadArchive(RemotePath nexo, long ticket) {
        RemotePath settings = nexo.resolve("settings.yml");
        Async<String> config = files.supportsBoundedRead()
            ? files.readBounded(settings, 256 * 1024).thenApply(value -> value.truncated() ? "" : value.text()).exceptionally(ignored -> "")
            : download(settings, 256 * 1024, ticket).thenApply(bytes -> new String(bytes, StandardCharsets.UTF_8)).exceptionally(ignored -> "");
        return config.thenCompose(text -> {
            List<RemotePath> candidates = new ArrayList<>();
            for (Object value : outputPaths(text)) {
                if (candidates.size() >= 8 || !(value instanceof String path) || path.isBlank()) continue;
                RemotePath candidate = workspace.resolve(path);
                if (candidate.startsWith(workspace) && candidate.fileName().endsWith(".zip")) candidates.add(candidate);
            }
            RemotePath fallback = nexo.resolve("pack").resolve("pack.zip");
            if (!candidates.contains(fallback)) candidates.add(fallback);
            return archive(candidates, ticket, 0);
        });
    }

    private static List<String> outputPaths(String text) {
        List<String> result = new ArrayList<>();
        String section = "";
        int packIndent = -1, packChildIndent = -1, generationIndent = -1, generationChildIndent = -1, outputIndent = -1;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.strip();
            if (trimmed.isBlank() || trimmed.startsWith("#")) continue;
            int indent = line.length() - line.stripLeading().length();
            if (trimmed.equals("Pack:") && indent == 0) { packIndent = indent; packChildIndent = -1; section = "Pack"; continue; }
            if (!section.equals("Pack")) continue;
            if (indent <= packIndent) { section = ""; continue; }
            if (packChildIndent < 0) packChildIndent = indent;
            if (trimmed.equals("generation:") && indent == packChildIndent) {
                generationIndent = indent;
                generationChildIndent = -1;
                outputIndent = -1;
                continue;
            }
            if (generationIndent < 0 || indent <= generationIndent) { generationIndent = -1; outputIndent = -1; continue; }
            if (generationChildIndent < 0) generationChildIndent = indent;
            if (trimmed.startsWith("output_path:") && indent == generationChildIndent) {
                outputIndent = indent;
                String value = trimmed.substring("output_path:".length()).strip();
                if (!value.isBlank()) {
                    Map<String, Map<String, Object>> parsed = NexoGlyphConfig.parse("output:\n  value: " + value);
                    Object paths = parsed.getOrDefault("output", Map.of()).get("value");
                    if (paths instanceof List<?> list) {
                        for (Object path : list) if (path instanceof String name && result.size() < 8) result.add(name);
                    } else if (paths instanceof String path) result.add(path);
                }
            } else if (outputIndent >= 0 && indent > outputIndent && trimmed.startsWith("-")) {
                String value = trimmed.substring(1).strip();
                Object path = NexoGlyphConfig.parse("output:\n  value: " + value).getOrDefault("output", Map.of()).get("value");
                if (path instanceof String name && result.size() < 8) result.add(name);
            } else if (outputIndent >= 0 && indent <= outputIndent) outputIndent = -1;
        }
        return List.copyOf(result);
    }

    private Async<PackArchive> archive(List<RemotePath> candidates, long ticket, int index) {
        if (index >= candidates.size() || !current(ticket)) return Async.completed(null);
        RemotePath path = candidates.get(index);
        return stamp(path).thenCompose(before -> {
            if (before == null) return archive(candidates, ticket, index + 1);
            return download(path, PackArchive.MAX_BYTES, ticket).thenCompose(bytes -> stamp(path).thenCompose(after -> {
                if (!before.equals(after) || !current(ticket)) return Async.completed(null);
                Async<PackArchive> result = Async.pending();
                dispatch(() -> {
                    if (!current(ticket)) { result.complete(null); return; }
                    try {
                        PackArchive pack = PackArchive.read(bytes);
                        synchronized (this) { if (!closed && generation == ticket) archiveIdentity = before; }
                        result.complete(pack);
                    } catch (IOException invalid) { result.complete(null); }
                }, failure -> { result.completeExceptionally(failure); fail(ticket, failure); });
                return result;
            })).exceptionally(ignored -> null);
        }).exceptionally(ignored -> null);
    }

    private Async<ArchiveIdentity> stamp(RemotePath path) {
        RemotePath parent = path.getParent();
        if (parent == null) return Async.completed(null);
        return files.ls(parent).thenApply(entries -> {
            if (entries == null) return null;
            for (var entry : entries) {
                if (!entry.isDirectory && path.equals(entry.path)) return new ArchiveIdentity(path, Map.copyOf(entry.metadata), entry.size);
            }
            return null;
        });
    }

    private synchronized boolean current(long ticket) { return !closed && generation == ticket; }

    private Async<byte[]> download(RemotePath path, int limit, long ticket) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        TransferSink sink = TransferSink.fromConsumer(path.fileName(), chunk -> {
            if (!current(ticket)) throw new IllegalStateException("Pack Asset Load Was Replaced");
            if (bytes.size() + chunk.size() > limit) throw new IllegalStateException("Pack Asset Is Too Large");
            byte[] content = chunk.bytes();
            bytes.write(content, 0, content.length);
        });
        return files.download(List.of(path), sink, null, () -> !current(ticket)).thenApply(ignored -> bytes.toByteArray());
    }

    @Override public MinecraftRenderItem resolve(MinecraftRenderItem item) {
        if (item == null) return null;
        refresh();
        synchronized (this) {
            if (closed) return item;
            MinecraftRenderItem cached = projections.get(item);
            if (cached != null) return cached;
        }
        MinecraftRenderItem result = item;
        if (item.id().startsWith("provider:") || item.id().startsWith("content:")) {
            MinecraftRenderItem projected = ItemIconPreview.project(serverId, item.id()).toRenderItem();
            Map<String, Object> tag = new LinkedHashMap<>(projected.tag());
            tag.putAll(item.tag());
            Map<String, Object> components = new LinkedHashMap<>(map(projected.tag().get("components")));
            components.putAll(map(item.tag().get("components")));
            if (!components.isEmpty()) tag.put("components", components);
            MinecraftRenderItem merged = MinecraftGameItems.fromTag(projected.id(), item.count(), tag);
            Map<String, Double> predicates = new LinkedHashMap<>(projected.predicates());
            predicates.putAll(item.predicates());
            result = new MinecraftRenderItem(merged.id(), item.count(), item.name() == null ? projected.name() : item.name(),
                item.lore().isEmpty() ? projected.lore() : item.lore(), merged.modelData(), tag, predicates);
        }
        synchronized (this) {
            if (projections.size() >= 1024) projections.clear();
            if (!closed) projections.put(item, result);
        }
        return result;
    }

    @Override public MinecraftAssetReference itemTexture(MinecraftRenderItem item) {
        if (item == null) return null;
        refresh();
        synchronized (this) {
            Optional<MinecraftAssetReference> cached = textures.get(item);
            if (cached != null) return cached.orElse(null);
        }
        MinecraftAssetReference result = MinecraftItemTexture.resolve(item, this::json);
        synchronized (this) {
            if (textures.size() >= 1024) textures.clear();
            if (!closed) textures.put(item, Optional.ofNullable(result));
        }
        return result;
    }

    private Map<String, Object> json(String path) {
        Asset asset;
        synchronized (this) { asset = admitted.get(path); }
        if (asset != null) return asset.json;
        request(path);
        return Map.of();
    }

    private void request(String path) {
        if (!validPath(path)) return;
        synchronized (this) {
            if (closed || !issue.isBlank() || requested.contains(path) || requested.size() >= MAX_ASSETS || pending.size() >= MAX_PENDING) return;
            requested.add(path);
            pending.addLast(path);
        }
        dispatch(this::drain);
    }

    private void drain() {
        List<String> work = new ArrayList<>();
        long ticket;
        synchronized (this) {
            if (closed || discovering) return;
            ticket = generation;
            while (loading < 4 && !pending.isEmpty()) { work.add(pending.removeFirst()); loading++; }
        }
        for (String path : work) load(path, ticket, 0);
    }

    private void load(String path, long ticket, int root) {
        List<RemotePath> sources;
        PackArchive pack;
        synchronized (this) {
            if (closed || generation != ticket) return;
            sources = roots;
            pack = archive;
        }
        if (root == 0 && pack != null) {
            try {
                byte[] bytes = pack.asset(path);
                if (bytes != null) { finish(path, ticket, prepare(path, bytes)); return; }
            } catch (IOException | RuntimeException invalid) { finish(path, ticket, null); return; }
        }
        if (root >= sources.size()) { finish(path, ticket, null); return; }
        RemotePath file = sources.get(root).resolve(path);
        files.exists(file).whenComplete((exists, failure) -> {
            if (failure != null || !Boolean.TRUE.equals(exists)) { load(path, ticket, root + 1); return; }
            download(file, MAX_FILE_BYTES, ticket).whenComplete((bytes, problem) -> dispatch(ticket, () -> {
                if (problem != null) { finish(path, ticket, null); return; }
                try { finish(path, ticket, prepare(path, bytes)); }
                catch (RuntimeException invalid) { finish(path, ticket, null); }
            }));
        });
    }

    private Asset prepare(String path, byte[] bytes) {
        if (bytes.length == 0) return null;
        if (path.endsWith(".json") || path.endsWith(".mcmeta")) {
            if (bytes.length > 1024 * 1024) return null;
            String text = new String(bytes, StandardCharsets.UTF_8);
            int depth = 0;
            boolean quoted = false, escaped = false;
            for (int index = 0; index < text.length(); index++) {
                char value = text.charAt(index);
                if (quoted) {
                    if (escaped) escaped = false;
                    else if (value == '\\') escaped = true;
                    else if (value == '"') quoted = false;
                } else if (value == '"') quoted = true;
                else if (value == '{' || value == '[') { if (++depth > 64) return null; }
                else if (value == '}' || value == ']') depth--;
            }
            Map<String, Object> json = map(jsonValue(JsonTreeParser.parseStrict(text)));
            return new Asset(bytes, json, null, null);
        }
        if (!path.endsWith(".png") || bytes.length < 24 || bytes[0] != (byte) 137 || bytes[1] != 'P' || bytes[2] != 'N' || bytes[3] != 'G') return null;
        int width = dimension(bytes, 16), height = dimension(bytes, 20);
        if (width < 1 || height < 1 || width > 4096 || height > 4096 || (long) width * height > 16L * 1024 * 1024) return null;
        String data = "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes);
        return new Asset(bytes, Map.of(), new MinecraftGameAssets.ImageDimensions(width, height), data);
    }

    private void finish(String path, long ticket, Asset asset) {
        if (asset == null || asset.source == null) { publish(path, ticket, asset, null, null); return; }
        ImageLoad load;
        synchronized (this) {
            if (closed || generation != ticket) return;
            if (residentImageCost + stagingImageCost + asset.imageCost() > MAX_IMAGE_COST) {
                publish(path, ticket, null, null, null);
                return;
            }
            stagingImageCost += asset.imageCost();
            load = new ImageLoad(asset);
            imageLoads.add(load);
        }
        try {
            Async<ImageAsset> work = ScreenManager.getInstance().imageAssets().prepareRemoteImage(asset.source);
            boolean cancelled;
            synchronized (this) {
                load.work = work;
                cancelled = load.retired || closed || generation != ticket;
            }
            work.whenComplete((image, failure) -> publish(path, ticket, asset, failure == null ? image : null, load));
            if (cancelled) work.cancel();
        } catch (RuntimeException failure) { publish(path, ticket, asset, null, load); }
    }

    private void publish(String path, long ticket, Asset asset, ImageAsset image, ImageLoad load) {
        ScreenManager.getInstance().execute(() -> {
            synchronized (this) {
                if (load != null) {
                    if (!imageLoads.remove(load)) return;
                    stagingImageCost -= load.asset.imageCost();
                    load.asset.source = null;
                    load.work = null;
                }
                if (closed || generation != ticket) return;
                loading--;
                if (asset != null && residentBytes + asset.bytes.length <= MAX_RESIDENT_BYTES) {
                    if (image != null) {
                        Identifier id = Identifier.generatedImage("server-pack", imageOwner + "/" + ticket + "/" + path);
                        try { asset.image = ScreenManager.getInstance().imageAssets().registerImage(id, image); }
                        catch (RuntimeException unavailable) { asset.image = null; }
                    }
                    admitted.put(path, asset);
                    residentBytes += asset.bytes.length;
                    residentImageCost += asset.imageCost();
                    asset.source = null;
                    textures.clear();
                    revision++;
                }
            }
            dispatch(this::drain);
        });
    }

    private List<Async<ImageAsset>> retireImageLoads() {
        List<Async<ImageAsset>> cancelled = new ArrayList<>();
        for (ImageLoad load : imageLoads) {
            load.retired = true;
            if (load.work != null) cancelled.add(load.work);
        }
        return cancelled;
    }

    @Override public void close() {
        List<Async<ImageAsset>> cancelled;
        synchronized (this) {
            if (closed) return;
            closed = true;
            generation++;
            releaseImages();
            admitted.clear();
            pending.clear();
            requested.clear();
            projections.clear();
            textures.clear();
            roots = List.of();
            archive = null;
            archiveIdentity = null;
            residentBytes = 0;
            residentImageCost = 0;
            cancelled = retireImageLoads();
            revision++;
        }
        cancelled.forEach(Async::cancel);
    }

    private void releaseImages() {
        List<Identifier> images = admitted.values().stream().map(asset -> asset.image).filter(Objects::nonNull).toList();
        if (!images.isEmpty()) ScreenManager.getInstance().execute(() -> images.forEach(ScreenManager.getInstance().imageAssets()::releaseImage));
    }

    public synchronized String issue() { return issue; }

    private void dispatch(Runnable task) {
        long ticket;
        synchronized (this) { ticket = generation; }
        dispatch(ticket, task);
    }

    private void dispatch(long ticket, Runnable task) {
        dispatch(() -> { if (current(ticket)) task.run(); }, failure -> fail(ticket, failure));
    }

    private void dispatch(Runnable task, Consumer<RuntimeException> rejected) {
        try {
            TaskSchedulers.current().execute(() -> {
                try { task.run(); }
                catch (RuntimeException failure) { rejected.accept(failure); }
            });
        } catch (RuntimeException failure) { rejected.accept(failure); }
    }

    private void fail(long ticket, RuntimeException failure) {
        List<Async<ImageAsset>> cancelled;
        synchronized (this) {
            if (closed || generation != ticket) return;
            generation++;
            discovering = false;
            loading = 0;
            cancelled = retireImageLoads();
            pending.clear();
            requested.clear();
            issue = "Pack Assets Could Not Load. Refresh To Retry.";
            revision++;
        }
        cancelled.forEach(Async::cancel);
        ScreenManager.getInstance().execute(() -> host.application().notify("Pack Assets", issue(), ReSyncNotificationLevel.WARN));
    }

    private static boolean validPath(String path) {
        return path != null && path.length() <= 512 && path.matches("[a-z0-9_.-]+/[a-z0-9_./-]+")
            && !path.contains("..") && (path.endsWith(".json") || path.endsWith(".png") || path.endsWith(".mcmeta"));
    }

    private static Object jsonValue(JsonElement value) {
        if (value == null || value.isJsonNull()) return null;
        if (value.isJsonObject()) {
            Map<String, Object> result = new LinkedHashMap<>();
            value.getAsJsonObject().entrySet().forEach(entry -> result.put(entry.getKey(), jsonValue(entry.getValue())));
            return result;
        }
        if (value.isJsonArray()) {
            List<Object> result = new ArrayList<>();
            value.getAsJsonArray().forEach(child -> result.add(jsonValue(child)));
            return result;
        }
        var primitive = value.getAsJsonPrimitive();
        return primitive.isBoolean() ? primitive.getAsBoolean() : primitive.isNumber() ? primitive.getAsNumber() : primitive.getAsString();
    }

    private static MinecraftAssetReference reference(String path) {
        int slash = path.indexOf('/');
        return slash < 0 ? MinecraftAssetReference.of(path) : MinecraftAssetReference.of(path.substring(0, slash), path.substring(slash + 1));
    }

    private static int dimension(byte[] bytes, int offset) {
        return (bytes[offset] & 255) << 24 | (bytes[offset + 1] & 255) << 16 | (bytes[offset + 2] & 255) << 8 | bytes[offset + 3] & 255;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object value) { return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of(); }

    private static final class ImageLoad {
        private final Asset asset;
        private Async<ImageAsset> work;
        private boolean retired;
        private ImageLoad(Asset asset) { this.asset = asset; }
    }

    private static final class Asset {
        private final byte[] bytes;
        private final Map<String, Object> json;
        private final MinecraftGameAssets.ImageDimensions dimensions;
        private String source;
        private Identifier image;
        private long imageCost() { return dimensions == null ? 0 : (long) dimensions.width() * dimensions.height() * 16; }
        private Asset(byte[] bytes, Map<String, Object> json, MinecraftGameAssets.ImageDimensions dimensions, String source) {
            this.bytes = bytes;
            this.json = json;
            this.dimensions = dimensions;
            this.source = source;
        }
    }

    private final class PackAssets implements MinecraftGameAssets {
        @Override public boolean supportsWorkerReads() {
            MinecraftGameAssets current = base;
            return current != null && current.supportsWorkerReads();
        }
        @Override public byte[] readWorkerBytes(MinecraftAssetReference reference) throws IOException {
            if (reference == null) return null;
            synchronized (ServerPackContent.this) {
                Asset asset = admitted.get(reference.assetPath());
                if (asset != null) return asset.bytes.clone();
            }
            request(reference.assetPath());
            MinecraftGameAssets current = base;
            return current == null ? null : current.readWorkerBytes(reference);
        }
        @Override public long revision() { return ServerPackContent.this.revision(); }
        @Override public byte[] readBytes(MinecraftAssetReference reference) throws IOException {
            if (reference == null) return null;
            String path = reference.assetPath();
            synchronized (ServerPackContent.this) {
                Asset asset = admitted.get(path);
                if (asset != null) return asset.bytes.clone();
            }
            request(path);
            return base == null ? null : base.readBytes(reference);
        }
        @Override public boolean exists(MinecraftAssetReference reference) {
            try { return readBytes(reference) != null; } catch (IOException ignored) { return false; }
        }
        @Override public ImageDimensions getImageDimensions(MinecraftAssetReference reference) {
            if (reference == null) return null;
            synchronized (ServerPackContent.this) {
                Asset asset = admitted.get(reference.assetPath());
                if (asset != null) return asset.dimensions;
            }
            request(reference.assetPath());
            return base == null ? null : base.getImageDimensions(reference);
        }
        @Override public Identifier getImageId(MinecraftAssetReference reference) {
            if (reference == null) return null;
            synchronized (ServerPackContent.this) {
                Asset asset = admitted.get(reference.assetPath());
                if (asset != null) return asset.image;
            }
            request(reference.assetPath());
            return base == null ? null : base.getImageId(reference);
        }
        @Override public Object getNativeIdentifier(MinecraftAssetReference reference) {
            return getImageId(reference);
        }
        @Override public List<MinecraftAssetReference> listAssets(String namespace, String prefix, String suffix) {
            List<MinecraftAssetReference> result = new ArrayList<>(base == null ? List.of() : base.listAssets(namespace, prefix, suffix));
            synchronized (ServerPackContent.this) {
                for (String path : admitted.keySet()) {
                    MinecraftAssetReference asset = reference(path);
                    if (asset.namespace().equals(namespace) && asset.path().startsWith(prefix) && asset.path().endsWith(suffix) && !result.contains(asset)) result.add(asset);
                }
            }
            return List.copyOf(result);
        }
    }
}
