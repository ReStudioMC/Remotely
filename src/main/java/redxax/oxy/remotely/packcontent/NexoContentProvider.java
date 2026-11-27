package redxax.oxy.remotely.packcontent;

import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class NexoContentProvider extends AbstractPackContentProvider implements GlyphContentProvider, PackAssetProvider {
    private static final long MAX_GIF_BYTES = 16L * 1024 * 1024;
    private static final int MAX_GIF_FRAMES = 512;
    private static final int MAX_GIF_DIMENSION = 2048;
    private static final long MAX_GIF_PIXELS = 64L * 1024 * 1024;
    private final NexoGlyphCatalog catalog = new NexoGlyphCatalog();
    private final Map<FrameKey, List<GlyphPreviewFrame>> frameVariants = new HashMap<>();
    private final Map<FrameKey, Load> frameLoads = new HashMap<>();
    private final Set<FrameKey> failedFrames = new HashSet<>();
    private volatile Path root;
    private volatile long generation;
    private volatile int statusFrames;
    private boolean closed;

    @Override
    public String id() {
        return "nexo";
    }

    @Override
    public String displayName() {
        return "Nexo";
    }

    @Override
    public Async<Optional<Path>> detectRoot(PackContentContext context) {
        NexoGlyphLoader.Files files = files(context.fileSystem());
        return NexoGlyphLoader.detectRoot(files, RemotePath.of(context.workspaceRoot().toString()))
                .thenApply(path -> path.map(value -> Path.of(value.asString())));
    }

    @Override
    public synchronized Async<Void> refresh(PackContentContext context) {
        if (closed) return Async.completed(null);
        retireFrames();
        long owner = generation;
        root = context.providerRoot();
        return NexoGlyphLoader.loadRoot(files(context.fileSystem()), RemotePath.of(context.providerRoot().toString()))
                .thenAccept(result -> commit(context, owner, result));
    }

    private void commit(PackContentContext context, long owner, NexoGlyphLoader.Result result) {
        Map<String, GlyphDefinition> next = new LinkedHashMap<>();
        Map<String, Integer> gifCounts = new HashMap<>();
        int frames = 0;
        boolean remote = isRemoteProvider(context.fileSystem());
        for (GlyphDefinition glyph : result.glyphs().values()) {
            if (owner != generation) return;
            if (glyph.isReference()) {
                next.put(glyph.id(), glyph);
                continue;
            }
            GlyphAssetRef asset = glyph.assetRef();
            List<GlyphPreviewFrame> preview = List.of();
            int count;
            if (remote) {
                count = Math.max(1, glyph.rows() * glyph.columns());
            } else if (asset != null && asset.gif()) {
                count = gifCounts.computeIfAbsent(asset.logicalPath(), ignored -> countGif(context, asset, owner));
                frames += count;
            } else {
                preview = framesFor(context, glyph, null, true, owner);
                count = preview.size();
                frames += count;
            }
            int frameCount = glyph.frameCount() > 0 ? glyph.frameCount() : count;
            next.put(glyph.id(), new GlyphDefinition(glyph.providerId(), glyph.id(), glyph.sourceFile(), asset, glyph.ascent(), glyph.height(), glyph.font(),
                    glyph.rows(), glyph.columns(), glyph.reference(), glyph.index(), glyph.offset(), frameCount, glyph.raw(), preview));
        }
        synchronized (this) {
            if (owner != generation) return;
            if (result.root() != null) root = Path.of(result.root().asString());
            diagnostics.addAll(result.diagnostics());
            catalog.replace(next);
            statusFrames = frames;
        }
    }

    int statusFrames() {
        return statusFrames;
    }

    @Override
    public synchronized List<PackContentDiagnostic> diagnostics() {
        return super.diagnostics();
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        retireFrames();
    }

    private void retireFrames() {
        generation++;
        List<List<GlyphPreviewFrame>> retired = new ArrayList<>(frameVariants.values());
        List<Load> stale = new ArrayList<>(frameLoads.values());
        frameVariants.clear();
        frameLoads.clear();
        failedFrames.clear();
        catalog.clear();
        diagnostics.clear();
        statusFrames = 0;
        if (!retired.isEmpty()) ScreenManager.getInstance().execute(() -> retired.forEach(DesktopGlyphFrameLoader::release));
        for (Load load : stale) load.result.complete(List.of());
    }

    @Override
    public Map<String, GlyphDefinition> glyphs() {
        return catalog.glyphs();
    }

    @Override
    public List<GlyphTagMatch> parseGlyphTags(String text) {
        return catalog.parse(text);
    }

    GlyphDefinition materialized(GlyphDefinition glyph) {
        return catalog.materialized(glyph);
    }

    List<GlyphTagMatch> parseRawGlyphChars(String text, Iterable<GlyphDefinition> definitions, List<GlyphTagMatch> excluded) {
        return NexoGlyphText.parseRaw(id(), text, definitions, excluded);
    }

    @Override
    public Async<Optional<Path>> resolvePackAsset(PackContentContext context, String asset, boolean gif) {
        if (root == null || asset == null || asset.isBlank()) {
            return Async.completed(Optional.empty());
        }
        return NexoGlyphLoader.resolveAsset(files(context.fileSystem()), RemotePath.of(root.toString()), asset, gif)
                .thenApply(path -> path.map(value -> Path.of(value.asString())));
    }

    boolean isRemoteProvider(FileSystemProvider provider) {
        String type = provider != null ? provider.getMetadata("type") : null;
        return type != null && !"LOCAL".equalsIgnoreCase(type);
    }

    public List<GlyphPreviewFrame> framesFor(PackContentContext context, GlyphDefinition glyph, Integer requestedIndex) {
        return framesFor(context, glyph, requestedIndex, true);
    }

    public List<GlyphPreviewFrame> framesFor(PackContentContext context, GlyphDefinition glyph, Integer requestedIndex, boolean allowLoad) {
        long owner = generation;
        Integer index = glyph != null && glyph.isReference() && glyph.index() != null ? glyph.index() : requestedIndex;
        return framesFor(context, catalog.resolved(glyph), index, allowLoad, owner);
    }

    private List<GlyphPreviewFrame> framesFor(PackContentContext context, GlyphDefinition glyph, Integer index, boolean allowLoad, long owner) {
        GlyphAssetRef asset = glyph == null ? null : glyph.assetRef();
        if (asset == null || asset.logicalPath().isBlank()) return List.of();
        NexoGlyphCatalog.Grid grid = asset.gif() ? new NexoGlyphCatalog.Grid(1, 1) : NexoGlyphCatalog.grid(glyph, index);
        int cell = Math.clamp(index == null ? 0 : index, 0, Math.max(1, grid.rows() * grid.columns()) - 1);
        FrameKey key = new FrameKey(asset.logicalPath(), asset.gif(), grid.rows(), grid.columns(), cell);
        Load load;
        boolean created;
        synchronized (this) {
            if (closed || generation != owner) return List.of();
            List<GlyphPreviewFrame> cached = frameVariants.get(key);
            if (cached != null) return cached;
            if (!allowLoad && (failedFrames.contains(key) || context == null || isRemoteProvider(context.fileSystem()))) return List.of();
            load = frameLoads.get(key);
            created = load == null;
            if (created) {
                load = new Load();
                frameLoads.put(key, load);
            }
        }
        Load request = load;
        if (allowLoad) {
            decode(context, asset, key, request, owner);
            return request.result.join();
        }
        if (created) {
            AsyncTools.run(TaskSchedulers.current(), () -> decode(context, asset, key, request, owner))
                    .whenComplete((ignored, failure) -> {
                        if (failure != null) finishLoad(key, request, List.of(), failure, owner);
                    });
        }
        return List.of();
    }

    private void decode(PackContentContext context, GlyphAssetRef asset, FrameKey key, Load request, long owner) {
        synchronized (this) {
            if (generation != owner || frameLoads.get(key) != request || request.started) return;
            request.started = true;
        }
        try {
            DesktopGlyphFrameLoader loader = new DesktopGlyphFrameLoader(context);
            List<DesktopGlyphFrameLoader.Frame> frames = key.gif() ? decodeGif(context, asset, loader)
                    : loader.decode(asset, key.rows(), key.columns(), key.index());
            finishLoad(key, request, frames, null, owner);
        } catch (Exception | Error failure) {
            finishLoad(key, request, List.of(), failure, owner);
        }
    }

    private List<DesktopGlyphFrameLoader.Frame> decodeGif(PackContentContext context, GlyphAssetRef asset, DesktopGlyphFrameLoader loader) throws Exception {
        PackContentAssetCache cache = PackContentAssetCache.get();
        Path source = Path.of(asset.resolvedPath());
        try (PackContentAssetCache.FreshAsset fresh = cache.freshAsset(context.fileSystem())) {
            if (fresh != null) return fresh.read(context, source, local -> decodeGif(local, loader));
            return decodeGif(cache.localPath(context, source), loader);
        }
    }

    private List<DesktopGlyphFrameLoader.Frame> decodeGif(Path local, DesktopGlyphFrameLoader loader) throws Exception {
        return local == null || countGif(local) == 0 ? List.of() : loader.decodeLocal(local, true, 1, 1, 0);
    }

    private void finishLoad(FrameKey key, Load request, List<DesktopGlyphFrameLoader.Frame> decoded, Throwable failure, long owner) {
        Async.Delivery delivery;
        synchronized (this) {
            if (generation != owner || !frameLoads.remove(key, request)) return;
            List<GlyphPreviewFrame> frames = List.of();
            try {
                if (failure != null) diagnose(key.path(), failure);
                else frames = DesktopGlyphFrameLoader.register(decoded);
            } catch (RuntimeException | Error registrationFailure) {
                diagnose(key.path(), registrationFailure);
            }
            if (frames.isEmpty()) failedFrames.add(key);
            else {
                failedFrames.remove(key);
                frameVariants.put(key, frames);
            }
            delivery = request.result.completeLater(frames);
        }
        delivery.run();
    }

    private int countGif(PackContentContext context, GlyphAssetRef asset, long owner) {
        if (asset.logicalPath().isBlank()) return 0;
        try {
            Path path = PackContentAssetCache.get().localPath(context, Path.of(asset.resolvedPath()));
            return path == null ? 0 : countGif(path);
        } catch (Exception failure) {
            synchronized (this) {
                if (generation == owner) diagnose(asset.resolvedPath(), failure);
            }
            return 0;
        }
    }

    private void diagnose(String path, Throwable failure) {
        String message = failure.getMessage();
        diagnostics.add(new PackContentDiagnostic(id(), path, message == null || message.isBlank() ? "Glyph Preview Could Not Load" : message));
    }

    private int countGif(Path path) throws IOException {
        if (Files.size(path) > MAX_GIF_BYTES) throw new IOException("GIF File Exceeds Preview Limit");
        var readers = ImageIO.getImageReadersByFormatName("gif");
        if (!readers.hasNext()) throw new IOException("GIF Preview Reader Is Unavailable");
        ImageReader reader = readers.next();
        try (ImageInputStream stream = ImageIO.createImageInputStream(path.toFile())) {
            stream.seek(6);
            int canvasWidth = stream.readUnsignedByte() | stream.readUnsignedByte() << 8;
            int canvasHeight = stream.readUnsignedByte() | stream.readUnsignedByte() << 8;
            if (canvasWidth > MAX_GIF_DIMENSION || canvasHeight > MAX_GIF_DIMENSION) {
                throw new IOException("GIF Canvas Exceeds Preview Limit");
            }
            stream.seek(0);
            reader.setInput(stream, false, true);
            long pixels = 0;
            for (int count = 0; count <= MAX_GIF_FRAMES; count++) {
                int width;
                int height;
                try {
                    width = reader.getWidth(count);
                    height = reader.getHeight(count);
                } catch (IndexOutOfBoundsException end) {
                    return count;
                }
                pixels += (long) width * height;
                if (count == MAX_GIF_FRAMES || width > MAX_GIF_DIMENSION || height > MAX_GIF_DIMENSION || pixels > MAX_GIF_PIXELS) {
                    throw new IOException("GIF Frames Exceed Preview Limit");
                }
            }
            return 0;
        } finally {
            reader.dispose();
        }
    }

    private record FrameKey(String path, boolean gif, int rows, int columns, int index) {
    }

    private static final class Load {
        final Async<List<GlyphPreviewFrame>> result = Async.pending();
        boolean started;
    }

    private NexoGlyphLoader.Files files(FileSystemProvider provider) {
        return new NexoGlyphLoader.Files() {
            @Override
            public Async<List<NexoGlyphLoader.Entry>> list(RemotePath path) {
                return JvmAsyncBridge.fromFuture(provider.ls(Path.of(path.asString()))).thenApply(entries -> entries == null
                        ? List.of()
                        : entries.stream().map(entry -> new NexoGlyphLoader.Entry(RemotePath.of(entry.path.toString()), entry.isDirectory)).toList());
            }

            @Override
            public Async<String> read(RemotePath path) {
                return JvmAsyncBridge.fromFuture(provider.read(Path.of(path.asString())));
            }

            @Override
            public Async<Boolean> exists(RemotePath path) {
                return JvmAsyncBridge.fromFuture(provider.exists(Path.of(path.asString())));
            }
        };
    }

}
