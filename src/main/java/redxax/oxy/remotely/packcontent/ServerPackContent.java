package redxax.oxy.remotely.packcontent;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.flow.ui.ItemIconPreview;
import redxax.oxy.remotely.flow.ui.ItemOptionCatalog;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.minecraft.MinecraftPackAsset;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.graphics.RenderPlatform;
import redxax.restudio.Remodel.minecraft.MinecraftFont;
import redxax.restudio.Remodel.minecraft.MinecraftRenderAccess;
import redxax.restudio.Remodel.minecraft.MinecraftRenderPlatform;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSink;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import restudio.rescreen.game.MinecraftGameAssets;
import redxax.restudio.Remodel.minecraft.MinecraftGameItems;
import redxax.restudio.Remodel.minecraft.MinecraftItemTexture;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rescreen.game.MinecraftRenderScope;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.assets.ImageAsset;
import restudio.rescreen.platform.assets.ImageAssetRegistry;
import restudio.rescreen.platform.assets.PixelImage;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.JsonTreeParser;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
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
    private static final int MAX_FILE_BYTES = MinecraftPackAsset.MAX_BYTES;
    private static final long MAX_RESIDENT_BYTES = 64L * 1024 * 1024;
    private static final long MAX_IMAGE_COST = 256L * 1024 * 1024;
    private static long nextImageOwner;
    private final long imageOwner = ++nextImageOwner;
    private static final Map<Object, Map<ScopeKey, ServerPackContent>> OWNERS = new IdentityHashMap<>();
    private static final Map<ServerPackContent, Boolean> IDLE = new LinkedHashMap<>();
    private final Object owner;
    private final String serverId;
    private final Object target;
    private RemoteFileSystemProvider files;
    private final RemotePath workspace;
    private final ServerScreenHost host;
    private volatile MinecraftGameAssets base;
    private final FlowManager manager;
    private final PackAssets assets = new PackAssets();
    private final Map<String, Asset> admitted = new LinkedHashMap<>();
    private final Map<String, byte[]> fonts = new LinkedHashMap<>();
    private final Map<String, ModelImage> fontTextures = new LinkedHashMap<>();
    private final Map<String, byte[]> fontData = new LinkedHashMap<>();
    private long fontDataBytes;
    private final Map<ModelImage, Identifier> fontImages = new IdentityHashMap<>();
    private final Map<String, PackSources.Text> textSources = new LinkedHashMap<>();
    private final Map<String, String> texts = new LinkedHashMap<>();
    private List<PackSources.Text> textProviders = List.of();
    private long fontPixels;
    private long fontRevision;
    private List<String> fontNames;
    private long nextFontImage;
    private final MinecraftFont font = new MinecraftFont(new MinecraftFont.Source() {
        @Override public long revision() { synchronized (ServerPackContent.this) { return fontRevision; } }
        @Override public JsonObject json(String path) {
            try {
                byte[] bytes = read(path);
                return bytes == null || bytes.length == 0 ? null : JsonTreeParser.parseStrict(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            } catch (IOException unavailable) { return null; }
        }
        @Override public ModelImage texture(String id) { return fontTexture(id); }
        @Override public byte[] read(String path) throws IOException { return assets.readBytes(reference(path)); }
        @Override public List<String> fonts() { return fontNames(); }
    });
    private final List<PackContentDiagnostic> diagnostics = new ArrayList<>();
    private final Set<ImageLoad> imageLoads = new HashSet<>();
    private final Set<String> requested = new HashSet<>();
    private final Set<String> settled = new HashSet<>();
    private final ArrayDeque<String> pending = new ArrayDeque<>();
    private final Map<MinecraftRenderItem, Projection> projections = new LinkedHashMap<>();
    private final Map<TextureKey, Optional<MinecraftAssetReference>> textures = new LinkedHashMap<>();
    private List<Source> sources = List.of();
    private FlowManager.ServerConnectionToken connection;
    private long catalogRevision = Long.MIN_VALUE;
    private ItemIconPreview.Stamp projectionStamp;
    private long providerRevision = Long.MIN_VALUE;
    private long baseRevision = Long.MIN_VALUE;
    private long revision = 1;
    private long assetRevision = 1;
    private long contentRevision = 1;
    private long generation = 1;
    private long residentBytes;
    private long fontBytes;
    private long residentImageCost;
    private long stagingImageCost;
    private int references;
    private int loading;
    private boolean discovering;
    private boolean closed;
    private String issue = "";

    private record ScopeKey(String serverId, RemotePath root) {}
    private record Projection(ItemIconPreview.Stamp stamp, MinecraftRenderItem item) {}
    private record TextureKey(MinecraftRenderItem item, ItemIconPreview.Stamp stamp) {}
    private record Source(String provider, List<RemotePath> folders, PackArchive archive) {}

    private ServerPackContent(Object owner, ServerScreenHost host, Object target, ServerScreenHost.StorageFiles storage, String serverId) {
        this.owner = owner;
        this.host = host;
        this.target = target;
        this.serverId = serverId;
        files = storage.provider();
        workspace = storage.root();
        base = host.application().getBaseGameAssets();
        manager = FlowManager.getInstance();
    }

    public static Lease acquire(ServerScreenHost host, Object target, String serverId) {
        if (host == null || target == null || serverId == null || serverId.isBlank()) return new Lease(null);
        Object owner = host.fileSourceOwner(target);
        if (owner == null) owner = host.application();
        ServerScreenHost.StorageFiles storage = host.storageFiles(target);
        ScopeKey key = new ScopeKey(serverId, storage.root());
        ServerPackContent scope;
        synchronized (OWNERS) {
            Map<ScopeKey, ServerPackContent> servers = OWNERS.computeIfAbsent(owner, ignored -> new LinkedHashMap<>());
            scope = servers.get(key);
            if (scope == null || scope.closed) {
                scope = new ServerPackContent(owner, host, target, storage, serverId);
                servers.put(key, scope);
            }
            IDLE.remove(scope);
            scope.references++;
        }
        scope.refresh();
        ItemOptionCatalog.ensureLoaded(serverId);
        return new Lease(scope);
    }

    static void refreshAll() {
        List<ServerPackContent> scopes;
        synchronized (OWNERS) {
            scopes = OWNERS.values().stream().flatMap(servers -> servers.values().stream()).toList();
        }
        scopes.forEach(ServerPackContent::requestRefresh);
        FrameSchedule.request();
    }

    private synchronized void requestRefresh() {
        providerRevision = Long.MIN_VALUE;
    }

    public static final class Lease implements AutoCloseable {
        private ServerPackContent scope;
        private Lease(ServerPackContent scope) { this.scope = scope; }
        public MinecraftRenderScope scope() { return scope; }
        @Override public void close() {
            ServerPackContent current;
            synchronized (this) { current = scope; scope = null; }
            if (current == null) return;
            ServerPackContent retired = null;
            synchronized (OWNERS) {
                if (--current.references > 0) return;
                IDLE.put(current, Boolean.TRUE);
                if (IDLE.size() > 2) {
                    retired = IDLE.keySet().iterator().next();
                    IDLE.remove(retired);
                    Map<ScopeKey, ServerPackContent> servers = OWNERS.get(retired.owner);
                    if (servers != null) {
                        servers.remove(new ScopeKey(retired.serverId, retired.workspace), retired);
                        if (servers.isEmpty()) OWNERS.remove(retired.owner);
                    }
                }
            }
            if (retired != null) retired.close();
        }
    }

    @Override public MinecraftGameAssets assets() { refresh(); return assets; }
    @Override public long revision() { refresh(); synchronized (this) { return revision; } }
    @Override public long contentRevision() { refresh(); synchronized (this) { return contentRevision; } }
    @Override public synchronized boolean active() { return !closed; }
    @Override public MinecraftFont font() { refresh(); return font; }

    @Override public String text(String value) {
        if (value == null || value.isEmpty()) return value;
        refresh();
        String resident;
        List<PackSources.Text> providers;
        synchronized (this) { resident = texts.get(value); providers = textProviders; }
        if (resident != null) return resident;
        String result = value;
        for (PackSources.Text provider : providers) result = provider.resolve(result, font);
        synchronized (this) {
            if (!closed && providers == textProviders && value.length() <= 32768) {
                if (texts.size() >= 256) texts.clear();
                texts.put(value, result);
            }
        }
        return result;
    }

    private List<String> fontNames() {
        synchronized (this) {
            if (fontNames != null) return fontNames;
            if (discovering) throw new RenderPending();
            Set<String> names = new LinkedHashSet<>();
            names.add("minecraft:default");
            for (Source source : sources) if (source.archive() != null) for (String path : source.archive().paths().stream().sorted().toList()) {
                int slash = path.indexOf('/');
                if (slash > 0 && path.startsWith("font/", slash + 1) && path.endsWith(".json")) names.add(path.substring(0, slash) + ':' + path.substring(slash + 6, path.length() - 5));
            }
            fontNames = List.copyOf(names);
            return fontNames;
        }
    }

    private ModelImage fontTexture(String id) {
        MinecraftAssetReference value = MinecraftAssetReference.of(id);
        String path = value.path();
        if (!path.startsWith("textures/")) path = "textures/" + path;
        if (!path.endsWith(".png")) path += ".png";
        String key = value.namespace() + '/' + path;
        long stamp;
        synchronized (this) {
            ModelImage resident = fontTextures.get(key);
            if (resident != null) return resident;
            stamp = contentRevision;
        }
        ModelImage image;
        try {
            byte[] bytes;
            synchronized (this) { bytes = fontData.get(key); }
            if (bytes == null) {
                bytes = assets.readBytes(reference(key));
                if (bytes != null) synchronized (this) {
                    if (closed || contentRevision != stamp) throw new RenderPending();
                    byte[] resident = fontData.get(key);
                    if (resident != null) bytes = resident;
                    else {
                        if (fontDataBytes + bytes.length > MAX_RESIDENT_BYTES) throw new IllegalArgumentException("Font Data Exceeded The Preview Budget");
                        fontData.put(key, bytes);
                        fontDataBytes += bytes.length;
                    }
                }
            }
            if (bytes == null) return null;
            image = RenderPlatform.assets().decode(bytes);
        } catch (IOException unavailable) { return null; }
        if (image == null) return null;
        synchronized (this) {
            if (closed || contentRevision != stamp) throw new RenderPending();
            ModelImage resident = fontTextures.get(key);
            if (resident != null) return resident;
            long cost = (long) image.getWidth() * image.getHeight() * 4;
            if (fontPixels + cost > MAX_RESIDENT_BYTES) throw new IllegalArgumentException("Font Textures Exceeded The Preview Budget");
            fontPixels += cost;
            fontTextures.put(key, image);
            byte[] bytes = fontData.remove(key);
            if (bytes != null) fontDataBytes -= bytes.length;
        }
        return image;
    }

    @Override public synchronized Identifier fontImage(ModelImage image) {
        if (closed || image == null) return null;
        Identifier resident = fontImages.get(image);
        if (resident != null) return resident;
        long cost = (long) image.getWidth() * image.getHeight() * 16;
        if (residentImageCost + stagingImageCost + cost > MAX_IMAGE_COST) throw new IllegalArgumentException("Font Images Exceeded The Preview Budget");
        Identifier key = Identifier.generatedImage("server-font", imageOwner + "/" + generation + "/" + ++nextFontImage);
        Identifier result = ScreenManager.getInstance().imageAssets().registerImage(key,
            new PixelImage(image.getWidth(), image.getHeight(), image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth())));
        if (result != null) { fontImages.put(image, result); residentImageCost += cost; }
        return result;
    }

    private void refresh() {
        FlowManager.ServerConnectionToken next = manager == null ? null : manager.currentServerConnectionToken(serverId);
        long catalog = OptionCatalogCache.getInstance().lookup(serverId, ItemOptionCatalog.SOURCE).revision();
        ItemIconPreview.Stamp projected = ItemIconPreview.stamp(serverId, "");
        long providers = PackSources.revision();
        MinecraftGameAssets nextBase = host.application().getBaseGameAssets();
        long vanilla = nextBase == null ? 0 : nextBase.contentRevision();
        long ticket;
        List<Async<ImageAsset>> cancelled;
        synchronized (this) {
            if (closed) return;
            if (Objects.equals(connection, next) && catalogRevision == catalog && Objects.equals(projectionStamp, projected)
                && providerRevision == providers && baseRevision == vanilla && base == nextBase) return;
            boolean packChanged = !Objects.equals(connection, next) || providerRevision != providers;
            boolean assetsChanged = packChanged || baseRevision != vanilla || base != nextBase;
            if (assetsChanged) {
                fonts.clear();
                fontBytes = 0;
                releaseFontImages();
                fontTextures.clear();
                fontData.clear();
                fontDataBytes = 0;
                fontPixels = 0;
                fontRevision++;
                fontNames = null;
                contentRevision++;
                assetRevision++;
            }
            connection = next;
            catalogRevision = catalog;
            projectionStamp = projected;
            providerRevision = providers;
            baseRevision = vanilla;
            base = nextBase;
            projections.clear();
            textures.clear();
            texts.clear();
            revision++;
            if (!packChanged) return;
            generation++;
            ticket = generation;
            releaseImages();
            admitted.clear();
            requested.clear();
            settled.clear();
            pending.clear();
            sources = List.of();
            textSources.clear();
            textProviders = List.of();
            texts.clear();
            residentBytes = 0;
            residentImageCost = 0;
            cancelled = retireImageLoads();
            loading = 0;
            discovering = true;
            issue = "";
            diagnostics.clear();
        }
        cancelled.forEach(Async::cancel);
        ServerScreenHost.StorageFiles storage;
        try { storage = host.storageFiles(target); }
        catch (RuntimeException unavailable) { fail(ticket, unavailable); return; }
        if (!workspace.equals(storage.root())) {
            fail(ticket, new IllegalStateException("Server Folder Changed"), "Server Folder Changed. Reopen This Screen.");
            return;
        }
        synchronized (this) {
            if (closed || generation != ticket) return;
            files = storage.provider();
        }
        dispatch(ticket, () -> discover(ticket));
    }

    private void discover(long ticket) {
        PackSources.Snapshot providers = PackSources.snapshot();
        PackSources.Files access = new PackSources.Files() {
            @Override public Async<Boolean> exists(RemotePath path) {
                if (!path.startsWith(workspace) || !current(ticket)) return Async.completed(false);
                return timed(files(ticket).exists(path));
            }
            @Override public Async<String> read(RemotePath path) {
                if (!path.startsWith(workspace) || !current(ticket)) return Async.completed("");
                RemoteFileSystemProvider source = files(ticket);
                if (source.supportsBoundedRead()) return timed(source.readBounded(path, 256 * 1024)).thenApply(value -> {
                    if (!current(ticket)) throw new IllegalStateException("Pack Asset Load Was Replaced");
                    if (value.truncated()) throw new IllegalStateException("Pack Definition Is Too Large");
                    return value.text();
                });
                return download(path, 256 * 1024, ticket).thenApply(bytes -> new String(bytes, StandardCharsets.UTF_8));
            }
            @Override public Async<List<PackSources.File>> list(RemotePath path) {
                if (!path.startsWith(workspace) || !current(ticket)) return Async.completed(List.of());
                return timed(files(ticket).ls(path)).thenApply(entries -> entries.stream().map(entry -> new PackSources.File(entry.path, entry.isDirectory)).toList());
            }
        };
        List<Source> found = new ArrayList<>();
        Async<Void> scan = Async.completed(null);
        for (PackSources.Entry entry : providers.providers()) {
            scan = scan.thenCompose(ignored -> {
                if (!current(ticket)) return Async.completed(null);
                Async<PackSources.Source> discovery;
                try { discovery = timed(entry.provider().discover(access, workspace)); }
                catch (RuntimeException unavailable) {
                    diagnose(ticket, entry.id(), workspace.asString(), unavailable);
                    return Async.completed(null);
                }
                return discovery.thenCompose(value -> {
                    if (value == null || !current(ticket)) return Async.completed(null);
                    PackSources.Source source = value.within(workspace);
                    long retained = found.stream().filter(part -> part.archive() != null).mapToLong(part -> part.archive().size()).sum();
                    int budget = (int) Math.max(0, PackArchive.MAX_BYTES - retained);
                    return archive(entry.id(), source.archives(), ticket, 0, budget).thenCompose(pack -> {
                        if (!current(ticket)) return Async.completed(null);
                        if (pack != null) {
                            found.addFirst(new Source(entry.id(), List.of(), pack));
                            return Async.completed(null);
                        }
                        if (source.folders().isEmpty() && source.archives().isEmpty()) return Async.completed(null);
                        List<Source> fallback = new ArrayList<>();
                        if (!source.folders().isEmpty()) fallback.add(new Source(entry.id(), source.folders(), null));
                        return Async.supply(() -> entry.provider().fallback(access, workspace))
                            .thenCompose(this::timed)
                            .thenCompose(candidates -> loadFallback(entry.id(), candidates, fallback, ticket, budget))
                            .<Void>handle((ignoredFallback, failure) -> {
                                found.addAll(0, fallback);
                                if (failure != null) diagnose(ticket, entry.id(), workspace.asString(), failure);
                                return null;
                            });
                    });
                }).exceptionally(problem -> {
                    diagnose(ticket, entry.id(), workspace.asString(), problem);
                    return null;
                });
            });
        }
        scan.whenComplete((ignored, failure) -> {
            synchronized (this) {
                if (closed || generation != ticket) return;
                sources = List.copyOf(found);
                discovering = false;
                advanceAssetReadiness();
            }
            drain();
            for (PackSources.Entry entry : providers.providers()) dispatch(() -> {
                if (!current(ticket)) return;
                timed(entry.provider().text(access, workspace)).whenComplete((provider, problem) -> {
                    if (problem != null) { diagnose(ticket, entry.id(), workspace.asString(), problem); return; }
                    if (provider == null) return;
                    for (PackContentDiagnostic diagnostic : provider.diagnostics()) {
                        diagnose(ticket, entry.id(), diagnostic.sourceFile(), new IOException(diagnostic.message()));
                    }
                    synchronized (this) {
                        if (closed || generation != ticket) return;
                        textSources.put(entry.id(), provider);
                        List<PackSources.Text> available = new ArrayList<>(providers.providers().stream().map(part -> textSources.get(part.id())).filter(Objects::nonNull).toList());
                        Collections.reverse(available);
                        textProviders = List.copyOf(available);
                        texts.clear();
                        revision++;
                    }
                    FrameSchedule.request();
                });
            }, problem -> diagnose(ticket, entry.id(), workspace.asString(), problem));
        });
    }

    private Async<Void> loadFallback(String provider, List<PackSources.Source> candidates, List<Source> found, long ticket, int budget) {
        Async<Integer> remaining = Async.completed(budget);
        for (PackSources.Source candidate : candidates) {
            remaining = remaining.thenCompose(available -> {
                if (!current(ticket)) return Async.completed(available);
                PackSources.Source source = candidate.within(workspace);
                return archive(provider, source.archives(), ticket, 0, available).thenApply(pack -> {
                    if (pack != null) {
                        found.add(new Source(provider, List.of(), pack));
                        return available - pack.size();
                    }
                    if (!source.folders().isEmpty()) found.add(new Source(provider, source.folders(), null));
                    return available;
                });
            });
        }
        return remaining.thenApply(ignored -> null);
    }

    private record ArchiveIdentity(RemotePath path, Map<String, String> metadata, String size) {}

    private Async<PackArchive> archive(String provider, List<RemotePath> candidates, long ticket, int index, int budget) {
        if (index >= candidates.size() || budget < 22 || !current(ticket)) return Async.completed(null);
        RemotePath path = candidates.get(index);
        return timed(stamp(path, ticket)).thenCompose(before -> {
            if (before == null) return Async.completed(null);
            return download(path, budget, ticket).thenCompose(bytes -> timed(stamp(path, ticket)).thenCompose(after -> {
                if (!current(ticket)) return Async.completed(null);
                if (!before.equals(after)) return Async.failed(new IOException("Pack Archive Changed While Loading"));
                Async<PackArchive> result = Async.pending();
                dispatch(() -> {
                    if (!current(ticket)) { result.complete(null); return; }
                    try {
                        PackArchive pack = PackArchive.read(bytes, assets.getMinecraftVersion());
                        result.complete(pack.paths().isEmpty() ? null : pack);
                    }
                    catch (IOException invalid) { result.completeExceptionally(invalid); }
                }, result::completeExceptionally);
                return result;
            }));
        }).exceptionally(problem -> {
            diagnose(ticket, provider, path.asString(), problem);
            return null;
        }).thenCompose(pack -> pack == null ? archive(provider, candidates, ticket, index + 1, budget) : Async.completed(pack));
    }

    private <T> Async<T> timed(Async<T> work) {
        return Async.withTimeout(work, TaskSchedulers.current(), Duration.ofSeconds(20))
            .whenComplete((value, failure) -> { if (failure != null) work.cancel(); });
    }

    private Async<ArchiveIdentity> stamp(RemotePath path, long ticket) {
        RemotePath parent = path.getParent();
        if (parent == null) return Async.completed(null);
        return files(ticket).ls(parent).thenApply(entries -> {
            if (entries == null) return null;
            for (var entry : entries) {
                if (!entry.isDirectory && path.equals(entry.path)) return new ArchiveIdentity(path, Map.copyOf(entry.metadata), entry.size);
            }
            return null;
        });
    }

    private synchronized boolean current(long ticket) { return !closed && generation == ticket; }

    private synchronized RemoteFileSystemProvider files(long ticket) {
        return !closed && generation == ticket ? files : RemoteFileSystemProvider.unavailable();
    }

    private Async<byte[]> download(RemotePath path, int limit, long ticket) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        TransferSink sink = TransferSink.fromConsumer(path.fileName(), chunk -> {
            if (!current(ticket)) throw new IllegalStateException("Pack Asset Load Was Replaced");
            if (bytes.size() + chunk.size() > limit) throw new IllegalStateException("Pack Asset Is Too Large");
            byte[] content = chunk.bytes();
            bytes.write(content, 0, content.length);
        });
        return timed(files(ticket).download(List.of(path), sink, null, () -> !current(ticket))).thenApply(ignored -> bytes.toByteArray());
    }

    @Override public MinecraftRenderItem resolve(MinecraftRenderItem item) {
        if (item == null) return null;
        refresh();
        if (!item.id().startsWith("provider:") && !item.id().startsWith("content:")) return item;
        ItemIconPreview.Stamp stamp = ItemIconPreview.stamp(serverId, item.id());
        synchronized (this) {
            if (closed) return item;
            Projection cached = projections.get(item);
            if (cached != null && cached.stamp().equals(stamp)) return cached.item();
        }
        MinecraftRenderItem projected = ItemIconPreview.project(serverId, item.id()).toRenderItem();
        Map<String, Object> tag = new LinkedHashMap<>(projected.tag());
        tag.putAll(item.tag());
        Map<String, Object> components = new LinkedHashMap<>(map(projected.tag().get("components")));
        components.putAll(map(item.tag().get("components")));
        if (!components.isEmpty()) tag.put("components", components);
        MinecraftRenderItem merged = MinecraftGameItems.fromTag(projected.id(), item.count(), tag);
        Map<String, Double> predicates = new LinkedHashMap<>(projected.predicates());
        predicates.putAll(item.predicates());
        MinecraftRenderItem result = new MinecraftRenderItem(merged.id(), item.count(), item.name() == null ? projected.name() : item.name(),
            item.lore().isEmpty() ? projected.lore() : item.lore(), item.modelData() != null ? item.modelData()
                : merged.modelData() != null ? merged.modelData() : projected.modelData(), tag, predicates);
        synchronized (this) {
            if (projections.size() >= 1024) projections.clear();
            if (!closed) projections.put(item, new Projection(stamp, result));
        }
        return result;
    }

    @Override public MinecraftAssetReference itemTexture(MinecraftRenderItem item) {
        if (item == null) return null;
        refresh();
        TextureKey key = new TextureKey(item, ItemIconPreview.stamp(serverId, item.id()));
        synchronized (this) {
            Optional<MinecraftAssetReference> cached = textures.get(key);
            if (cached != null) return cached.orElse(null);
        }
        MinecraftAssetReference result;
        try { result = MinecraftItemTexture.resolve(resolve(item), this::json); }
        catch (RenderPending pendingAsset) { return null; }
        synchronized (this) {
            if (textures.size() >= 1024) textures.clear();
            if (!closed) textures.put(key, Optional.ofNullable(result));
        }
        return result;
    }

    private Map<String, Object> json(String path) {
        Asset asset;
        synchronized (this) { asset = admitted.get(path); }
        if (asset != null) return asset.value.json();
        if (request(path)) throw new RenderPending();
        return Map.of();
    }

    private boolean request(String path) {
        synchronized (this) {
            if (closed || !issue.isBlank() || settled.contains(path)) return false;
            if (requested.contains(path)) return true;
            if (!validPath(path)) return false;
            if (!discovering && sources.stream().noneMatch(source -> source.archive() != null ? source.archive().contains(path) : !source.folders().isEmpty())) {
                if (settled.size() < MAX_ASSETS) settled.add(path);
                return false;
            }
            if (requested.size() >= MAX_ASSETS) return false;
            if (pending.size() >= MAX_PENDING) return true;
            requested.add(path);
            pending.addLast(path);
        }
        dispatch(this::drain);
        return true;
    }

    private void drain() {
        List<String> work = new ArrayList<>();
        long ticket;
        synchronized (this) {
            if (closed || discovering) return;
            ticket = generation;
            while (loading < 4 && !pending.isEmpty()) { work.add(pending.removeFirst()); loading++; }
        }
        for (String path : work) load(path, ticket, 0, -1, fontPath(path) || path.endsWith("/sounds.json") ? List.of() : null);
    }

    private void load(String path, long ticket, int index, int folder, List<Map<String, Object>> providers) {
        Source source;
        synchronized (this) {
            if (closed || generation != ticket) return;
            source = index < sources.size() ? sources.get(index) : null;
        }
        if (source == null) {
            Asset asset = null;
            try { if (providers != null && !providers.isEmpty()) asset = new Asset(fontPath(path)
                    ? MinecraftPackAsset.font(providers) : MinecraftPackAsset.sounds(providers)); }
            catch (RuntimeException invalid) { diagnose(ticket, "", path, invalid); }
            finish(path, ticket, asset);
            return;
        }
        if (folder < 0 && source.archive() != null) {
            Asset asset = null;
            try {
                byte[] bytes = source.archive().asset(path);
                if (bytes != null) asset = prepare(path, bytes);
            } catch (IOException | RuntimeException invalid) {
                diagnose(ticket, source.provider(), path, invalid);
                if (providers == null) finish(path, ticket, null); else load(path, ticket, index + 1, -1, providers);
                return;
            }
            if (asset != null) { loaded(path, ticket, index, source.provider(), asset, providers); return; }
            load(path, ticket, index + 1, -1, providers);
            return;
        }
        int next = Math.max(0, folder);
        if (next >= source.folders().size()) { load(path, ticket, index + 1, -1, providers); return; }
        RemotePath file = source.folders().get(next).resolve(path);
        timed(files(ticket).exists(file)).whenComplete((exists, failure) -> dispatch(ticket, () -> {
            if (failure != null) diagnose(ticket, source.provider(), file.asString(), failure);
            if (failure != null || !Boolean.TRUE.equals(exists)) { load(path, ticket, index, next + 1, providers); return; }
            download(file, MAX_FILE_BYTES, ticket).whenComplete((bytes, problem) -> dispatch(ticket, () -> {
                if (problem != null) {
                    diagnose(ticket, source.provider(), file.asString(), problem);
                    if (providers == null) finish(path, ticket, null); else load(path, ticket, index + 1, -1, providers);
                    return;
                }
                Asset asset;
                try { asset = prepare(path, bytes); }
                catch (RuntimeException invalid) {
                    diagnose(ticket, source.provider(), file.asString(), invalid);
                    if (providers == null) finish(path, ticket, null); else load(path, ticket, index + 1, -1, providers);
                    return;
                }
                loaded(path, ticket, index, source.provider(), asset, providers);
            }));
        }));
    }

    private void loaded(String path, long ticket, int index, String provider, Asset asset, List<Map<String, Object>> providers) {
        if (providers == null) { finish(path, ticket, asset); return; }
        try {
            if (fontPath(path)) providers = MinecraftPackAsset.addFont(providers, asset.value);
            else {
                if (providers.size() >= 16) throw new IllegalArgumentException("Too Many Sound Definitions");
                providers = new ArrayList<>(providers);
                providers.add(asset.value.json());
            }
        }
        catch (RuntimeException invalid) { diagnose(ticket, provider, path, invalid); }
        load(path, ticket, index + 1, -1, providers);
    }

    private byte[] font(String path, Asset asset, MinecraftGameAssets fallback, boolean worker) throws IOException {
        long ticket;
        long vanilla;
        synchronized (this) {
            if (closed || admitted.get(path) != asset || base != fallback) throw new RenderPending();
            byte[] retained = fonts.get(path);
            if (retained != null) return retained.clone();
            ticket = generation;
            vanilla = baseRevision;
        }
        List<Map<String, Object>> providers = MinecraftPackAsset.addFont(List.of(), asset.value);
        if (fallback != null) {
            byte[] bytes = null;
            try { bytes = worker ? fallback.readWorkerBytes(reference(path)) : fallback.readBytes(reference(path)); }
            catch (FileNotFoundException unavailable) { }
            if (bytes != null && bytes.length != 0) providers = MinecraftPackAsset.addFont(providers, prepare(path, bytes).value);
        }
        byte[] bytes = MinecraftPackAsset.font(providers).bytes();
        synchronized (this) {
            if (closed || generation != ticket || admitted.get(path) != asset || base != fallback || baseRevision != vanilla) throw new RenderPending();
            byte[] retained = fonts.get(path);
            if (retained != null) return retained.clone();
            if (fontBytes + bytes.length > MAX_RESIDENT_BYTES) throw new IOException("Pack Fonts Exceeded The Preview Budget");
            fonts.put(path, bytes);
            fontBytes += bytes.length;
            return bytes.clone();
        }
    }

    private static boolean fontPath(String path) {
        return MinecraftPackAsset.fontPath(path);
    }

    private static Asset prepare(String path, byte[] bytes) {
        return new Asset(MinecraftPackAsset.prepare(path, bytes, JsonTreeParser::parseStrict));
    }

    private void finish(String path, long ticket, Asset asset) {
        ScreenManager.getInstance().execute(() -> {
            synchronized (this) {
                if (closed || generation != ticket) return;
                loading--;
                settled.add(path);
                advanceAssetReadiness();
                if (asset != null && residentBytes + asset.value.size() <= MAX_RESIDENT_BYTES) {
                    admitted.put(path, asset);
                    residentBytes += asset.value.size();
                } else if (asset != null) {
                    diagnose(ticket, "", path, new IllegalStateException("Pack Assets Exceeded The Preview Budget"));
                }
            }
            dispatch(this::drain);
        });
    }

    private void prepareImage(String path, long ticket, Asset asset) {
        ImageLoad load;
        synchronized (this) {
            if (closed || generation != ticket || admitted.get(path) != asset || asset.dimensions == null || asset.imageRequested || imageLoads.size() >= 4) return;
            asset.imageRequested = true;
            if (residentImageCost + stagingImageCost + asset.imageCost() > MAX_IMAGE_COST) {
                asset.imageSettled = true;
                advanceAssetReadiness();
                diagnose(ticket, "", path, new IllegalStateException("Pack Images Exceeded The Preview Budget"));
                return;
            }
            stagingImageCost += asset.imageCost();
            load = new ImageLoad(asset);
            imageLoads.add(load);
        }
        dispatch(() -> {
            if (!current(ticket)) { publishImage(path, ticket, null, load); return; }
            String source = "data:image/png;base64," + Base64.getEncoder().encodeToString(asset.value.bytes());
            Async<ImageAsset> work = timed(ScreenManager.getInstance().imageAssets().prepareRemoteImage(source));
            boolean cancelled;
            synchronized (this) {
                load.work = work;
                cancelled = load.retired || closed || generation != ticket;
            }
            work.whenComplete((image, failure) -> {
                if (failure != null) diagnose(ticket, "", path, failure);
                publishImage(path, ticket, failure == null ? image : null, load);
            });
            if (cancelled) work.cancel();
        }, failure -> {
            diagnose(ticket, "", path, failure);
            publishImage(path, ticket, null, load);
        });
    }

    private void publishImage(String path, long ticket, ImageAsset image, ImageLoad load) {
        ScreenManager.getInstance().execute(() -> {
            synchronized (this) {
                if (!imageLoads.remove(load)) return;
                stagingImageCost -= load.asset.imageCost();
                load.work = null;
                Asset asset = load.asset;
                if (closed || generation != ticket || admitted.get(path) != asset) return;
                asset.imageSettled = true;
                advanceAssetReadiness();
                if (image != null) {
                    Identifier id = Identifier.generatedImage("server-pack", imageOwner + "/" + ticket + "/" + path);
                    try {
                        asset.image = ScreenManager.getInstance().imageAssets().registerImage(id, image);
                        residentImageCost += asset.imageCost();
                    } catch (RuntimeException unavailable) { diagnose(ticket, "", path, unavailable); }
                }
            }
            FrameSchedule.request();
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
            contentRevision++;
            generation++;
            releaseImages();
            admitted.clear();
            fonts.clear();
            font.close();
            fontNames = null;
            releaseFontImages();
            fontTextures.clear();
            fontData.clear();
            fontDataBytes = 0;
            fontPixels = 0;
            texts.clear();
            textSources.clear();
            textProviders = List.of();
            pending.clear();
            requested.clear();
            settled.clear();
            projections.clear();
            textures.clear();
            sources = List.of();
            residentBytes = 0;
            fontBytes = 0;
            residentImageCost = 0;
            cancelled = retireImageLoads();
            advanceAssetReadiness();
        }
        cancelled.forEach(Async::cancel);
    }

    private void releaseImages() {
        List<Identifier> images = admitted.values().stream().map(asset -> asset.image).filter(Objects::nonNull).toList();
        if (!images.isEmpty()) ScreenManager.getInstance().execute(() -> images.forEach(ScreenManager.getInstance().imageAssets()::releaseImage));
    }

    private void releaseFontImages() {
        List<Identifier> images = List.copyOf(fontImages.values());
        residentImageCost -= fontImages.keySet().stream().mapToLong(image -> (long) image.getWidth() * image.getHeight() * 16).sum();
        fontImages.clear();
        if (!images.isEmpty()) ScreenManager.getInstance().execute(() -> images.forEach(ScreenManager.getInstance().imageAssets()::releaseImage));
    }

    public synchronized String issue() { return issue.isBlank() && !diagnostics.isEmpty() ? "Some Pack Assets Could Not Load. Refresh To Retry." : issue; }

    public synchronized List<PackContentDiagnostic> diagnostics() { return List.copyOf(diagnostics); }

    private void diagnose(long ticket, String provider, String path, Throwable failure) {
        boolean first;
        PackContentDiagnostic diagnostic = new PackContentDiagnostic(provider, path, failureMessage(failure));
        synchronized (this) {
            if (closed || generation != ticket || diagnostics.size() >= 32 || diagnostics.contains(diagnostic)) return;
            first = diagnostics.isEmpty();
            diagnostics.add(diagnostic);
        }
        ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.server(serverId, serverId)).component(ServerPackContent.class)
            .with("provider", provider).with("path", path).warn("Pack Asset Could Not Load", failure);
        if (first) ScreenManager.getInstance().execute(() -> {
            if (current(ticket)) host.application().notify("Pack Assets Unavailable", "Some Pack Assets Could Not Load. Refresh To Retry.", ReSyncNotificationLevel.WARN);
        });
    }

    private static String failureMessage(Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; depth < 8 && cause.getCause() != null && cause.getCause() != cause; depth++) cause = cause.getCause();
        String message = cause.getMessage();
        if (message != null && !message.isBlank()) return message;
        if (cause instanceof SecurityException) return "Pack Asset Access Was Denied";
        if (cause instanceof IOException) return "Pack Asset Could Not Be Read";
        if (cause instanceof IllegalArgumentException) return "Pack Asset Is Invalid";
        if (cause instanceof IllegalStateException) return "Pack Asset Is Unavailable";
        return "Pack Asset Could Not Load";
    }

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
        fail(ticket, failure, "Pack Assets Could Not Load. Refresh To Retry.");
    }

    private void fail(long ticket, RuntimeException failure, String message) {
        List<Async<ImageAsset>> cancelled;
        synchronized (this) {
            if (closed || generation != ticket) return;
            generation++;
            discovering = false;
            loading = 0;
            cancelled = retireImageLoads();
            pending.clear();
            requested.clear();
            issue = message;
            if (diagnostics.size() < 32) diagnostics.add(new PackContentDiagnostic("", workspace.asString(), failureMessage(failure)));
            advanceAssetReadiness();
        }
        ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.server(serverId, serverId)).component(ServerPackContent.class)
            .with("path", workspace.asString()).warn("Pack Assets Could Not Load", failure);
        cancelled.forEach(Async::cancel);
        ScreenManager.getInstance().execute(() -> host.application().notify("Pack Assets Unavailable", issue(), ReSyncNotificationLevel.WARN));
    }

    private void advanceAssetReadiness() {
        assetRevision++;
        revision++;
    }

    private static boolean validPath(String path) {
        return MinecraftPackAsset.validPath(path);
    }

    private static MinecraftAssetReference reference(String path) {
        int slash = path.indexOf('/');
        return slash < 0 ? MinecraftAssetReference.of(path) : MinecraftAssetReference.of(path.substring(0, slash), path.substring(slash + 1));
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
        private final MinecraftPackAsset value;
        private final MinecraftGameAssets.ImageDimensions dimensions;
        private boolean imageRequested;
        private boolean imageSettled;
        private Identifier image;
        private long imageCost() { return dimensions == null ? 0 : (long) dimensions.width() * dimensions.height() * 16; }
        private Asset(MinecraftPackAsset value) {
            this.value = value;
            dimensions = value.width() == 0 ? null : new MinecraftGameAssets.ImageDimensions(value.width(), value.height());
        }
    }

    private final class PackAssets implements MinecraftGameAssets {
        @Override public String getMinecraftVersion() { MinecraftGameAssets current = base; return current == null ? "" : current.getMinecraftVersion(); }
        @Override public boolean pending(MinecraftAssetReference reference) {
            if (reference == null) return false;
            synchronized (ServerPackContent.this) {
                if (closed || !issue.isBlank()) return false;
                Asset asset = admitted.get(reference.assetPath());
                if (asset != null) return asset.dimensions != null && !asset.imageSettled;
                String path = reference.assetPath();
                if (!validPath(path) || settled.contains(path)) return false;
                return discovering || requested.contains(path) || requested.size() < MAX_ASSETS
                    && sources.stream().anyMatch(source -> source.archive() != null ? source.archive().contains(path) : !source.folders().isEmpty());
            }
        }
        @Override public boolean supportsSprites() { return active(); }
        @Override public Async<SpriteImage> loadSprite(MinecraftAssetReference reference, long expectedRevision) {
            if (reference == null || contentRevision() != expectedRevision) return Async.completed(null);
            MinecraftGameAssets fallback;
            boolean packed;
            synchronized (ServerPackContent.this) {
                if (closed || contentRevision != expectedRevision) return Async.completed(null);
                Asset asset = admitted.get(reference.assetPath());
                if (asset != null && asset.image != null) {
                    ImageAssetRegistry registry = ScreenManager.getInstance().imageAssets();
                    Identifier image = asset.image;
                    registry.retainImage(image);
                    int width = asset.dimensions.width();
                    int height = asset.dimensions.height();
                    return Async.completed(new SpriteImage(expectedRevision, image, image, width, Math.min(width, height), width, height,
                        () -> registry.releaseImage(image)));
                }
                packed = asset != null;
                fallback = base;
            }
            if (!packed && !request(reference.assetPath()) && fallback != null && fallback.supportsSprites()) {
                return loadBaseSprite(fallback, reference, expectedRevision);
            }
            Async<SpriteImage> result = Async.pending();
            MinecraftRenderAccess access = MinecraftRenderPlatform.access();
            MinecraftRenderAccess.Load load = access.sprite(expectedRevision, () -> supportsWorkerReads() ? readWorkerBytes(reference) : readBytes(reference),
                () -> active() && contentRevision() == expectedRevision && !result.isDone(), (sprite, failure) -> {
                    if (failure != null) { result.completeExceptionally(failure); return; }
                    if (sprite == null) { result.complete(null); return; }
                    if (!active() || contentRevision() != expectedRevision || result.isDone()) { sprite.close(); result.complete(null); return; }
                    ModelImage image = sprite.image();
                    Identifier key = Identifier.generatedImage("server-sprite", imageOwner + "/" + generation + "/" + ++nextFontImage);
                    ImageAssetRegistry registry = ScreenManager.getInstance().imageAssets();
                    Identifier id;
                    try {
                        id = registry.registerImage(key, new PixelImage(image.getWidth(), image.getHeight(), image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth())));
                    } catch (RuntimeException unavailable) { sprite.close(); result.completeExceptionally(unavailable); return; }
                    if (id == null) { sprite.close(); result.complete(null); return; }
                    SpriteImage ready = new SpriteImage(expectedRevision, id, id, image.getWidth(), image.getHeight(), image.getWidth(), image.getHeight(),
                        () -> { registry.releaseImage(id); sprite.close(); });
                    if (!result.complete(ready)) ready.close();
                });
            result.onCancel(load::cancel);
            return result;
        }
        private Async<SpriteImage> loadBaseSprite(MinecraftGameAssets fallback, MinecraftAssetReference reference, long expectedRevision) {
            long vanilla = fallback.contentRevision();
            Async<SpriteImage> result = Async.pending();
            Async<SpriteImage> load = fallback.loadSprite(reference, vanilla);
            result.onCancel(load::cancel);
            load.whenComplete((image, failure) -> {
                if (failure != null) { result.completeExceptionally(failure); return; }
                if (image == null) { result.complete(null); return; }
                if (result.isDone() || !active() || contentRevision() != expectedRevision || base != fallback
                    || fallback.contentRevision() != vanilla || image.revision() != vanilla) {
                    image.close();
                    result.complete(null);
                    return;
                }
                SpriteImage ready = new SpriteImage(expectedRevision, image.nativeId(), image.image(), image.frameWidth(), image.frameHeight(),
                    image.textureWidth(), image.textureHeight(), image::close);
                if (!result.complete(ready)) ready.close();
            });
            return result;
        }
        @Override public List<Map<String, Object>> soundDefinitions(String namespace) {
            String path = namespace + "/sounds.json";
            MinecraftGameAssets fallback;
            Asset packed;
            synchronized (ServerPackContent.this) {
                packed = admitted.get(path);
                fallback = base;
            }
            if (packed == null && request(path)) throw new RenderPending();
            List<Map<String, Object>> layers = new ArrayList<>(fallback == null ? List.of() : fallback.soundDefinitions(namespace));
            if (packed != null) layers.add(packed.value.json());
            return layers;
        }
        @Override public boolean supportsWorkerReads() {
            MinecraftGameAssets current = base;
            return current != null && current.supportsWorkerReads();
        }
        @Override public byte[] readWorkerBytes(MinecraftAssetReference reference) throws IOException {
            return read(reference, true);
        }
        @Override public long contentRevision() { return ServerPackContent.this.contentRevision(); }
        @Override public long revision() {
            refresh();
            long readiness;
            MinecraftGameAssets fallback;
            synchronized (ServerPackContent.this) {
                readiness = assetRevision;
                fallback = base;
            }
            return readiness * 31 + (fallback == null ? 0 : fallback.revision());
        }
        @Override public byte[] readBytes(MinecraftAssetReference reference) throws IOException {
            return read(reference, false);
        }
        private byte[] read(MinecraftAssetReference reference, boolean worker) throws IOException {
            if (reference == null) return null;
            String path = reference.assetPath();
            Asset asset;
            MinecraftGameAssets current;
            synchronized (ServerPackContent.this) {
                asset = admitted.get(path);
                current = base;
            }
            if (asset != null) return fontPath(path) ? font(path, asset, current, worker) : asset.value.bytes();
            if (request(path)) throw new RenderPending();
            return current == null ? null : worker ? current.readWorkerBytes(reference) : current.readBytes(reference);
        }
        @Override public boolean exists(MinecraftAssetReference reference) {
            if (reference == null) return false;
            synchronized (ServerPackContent.this) {
                if (admitted.containsKey(reference.assetPath())) return true;
            }
            if (request(reference.assetPath())) return false;
            MinecraftGameAssets current = base;
            return current != null && current.exists(reference);
        }
        @Override public ImageDimensions getImageDimensions(MinecraftAssetReference reference) {
            if (reference == null) return null;
            synchronized (ServerPackContent.this) {
                Asset asset = admitted.get(reference.assetPath());
                if (asset != null) return asset.dimensions;
            }
            if (request(reference.assetPath())) return null;
            return base == null ? null : base.getImageDimensions(reference);
        }
        @Override public Identifier getImageId(MinecraftAssetReference reference) {
            if (reference == null) return null;
            Asset asset;
            long ticket;
            synchronized (ServerPackContent.this) {
                asset = admitted.get(reference.assetPath());
                ticket = generation;
                if (asset != null && asset.image != null) return asset.image;
            }
            if (asset != null) {
                prepareImage(reference.assetPath(), ticket, asset);
                return null;
            }
            if (request(reference.assetPath())) return null;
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
