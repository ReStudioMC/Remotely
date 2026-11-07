package redxax.oxy.remotely.rematrix.mc;

import redxax.restudio.Remodel.minecraft.MinecraftFont;
import net.minecraft.client.Minecraft;
import redxax.oxy.remotely.host.MinecraftNativeGameAssets;
import redxax.restudio.Remodel.graphics.CaptureException;
import redxax.restudio.Remodel.graphics.ModelAssets;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.minecraft.MinecraftAssetReference;
import redxax.restudio.Remodel.minecraft.MinecraftAssets;
import redxax.restudio.Remodel.minecraft.MinecraftRenderAccess;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.restudio.Remodel.minecraft.MinecraftRenderer;
import redxax.restudio.Remodel.model.CapeInfo;
import redxax.restudio.Remodel.util.CapeFetcher;
import redxax.restudio.Remodel.util.SkinFetcher;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.game.MinecraftRenderScope;
import restudio.rescreen.game.MinecraftSpriteLoader;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.lwjgl.DesktopMinecraftRenderAccess;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.ResourceManager;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class MinecraftModelAssets implements ModelAssets, MinecraftAssets, MinecraftRenderAccess, AutoCloseable {
    private static final int BYTE_LIMIT = 16 * 1024 * 1024;
    private static final int PIXEL_LIMIT = 4 * 1024 * 1024;
    private final Map<BufferedImage, ConvertedImage> images = new WeakHashMap<>();
    private static final AtomicLong IMAGE_IDENTITIES = new AtomicLong();
    private final Map<ModelImage, WeakReference<OwnedImage>> registered = new WeakHashMap<>();
    private final Map<BufferedImage, Long> imageRevisions = new WeakHashMap<>();
    private final Map<Identifier, Long> referenceRevisions = new LinkedHashMap<>();
    private final Set<Load> pendingSprites = new HashSet<>();
    private final Set<Sprite> sprites = new HashSet<>();
    private final Map<String, CompletableFuture<?>> requests = new LinkedHashMap<>(64, 0.75f, true);
    private final DesktopMinecraftRenderAccess values = new DesktopMinecraftRenderAccess();
    private final MinecraftRenderScope scope;
    private final MinecraftGameAssets nativeAssets = new MinecraftNativeGameAssets();
    private final MinecraftGameAssets source;
    private volatile boolean closed;

    MinecraftModelAssets(MinecraftRenderScope scope) {
        this.scope = scope;
        source = scope == null ? nativeAssets : scope.assets();
    }
    private record ConvertedImage(long revision, ModelImage image) {}
    private static final class OwnedImage implements Image {
        private final long identity = IMAGE_IDENTITIES.incrementAndGet();
        private final int width;
        private final int height;
        private final int[] pixels;
        private ModelImage model;
        private BufferedImage nativeImage;

        OwnedImage(ModelImage source) {
            width = source.getWidth();
            height = source.getHeight();
            pixels = source.getRGB(0, 0, width, height, null, 0, width);
        }
        synchronized ModelImage model() {
            if (model == null) {
                model = new ModelImage(width, height, ModelImage.TYPE_INT_ARGB);
                model.setRGB(0, 0, width, height, pixels, 0, width);
            }
            return model;
        }
        synchronized BufferedImage nativeImage() {
            if (nativeImage == null) {
                nativeImage = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
                nativeImage.setRGB(0, 0, width, height, pixels, 0, width);
            }
            return nativeImage;
        }
        @Override public String toString() { return "rematrix:image/" + identity; }
    }

    MinecraftGameAssets gameAssets() { return source; }
    @Override public String getMinecraftVersion() {
        String version = source.getMinecraftVersion();
        return version == null || version.isBlank() ? nativeAssets.getMinecraftVersion() : version;
    }
    @Override public MinecraftFont font() { return scope == null ? null : scope.font(); }
    @Override public long getRevision() { return scope == null ? nativeAssets.contentRevision() : scope.contentRevision(); }
    @Override public long getReadinessRevision() { return source.revision(); }
    MinecraftRenderItem resolve(MinecraftRenderItem item) { return scope == null ? item : scope.resolve(item); }

    static MinecraftAssetReference reference(String path) {
        if (path.startsWith("assets/")) path = path.substring(7);
        if (path.indexOf(':') >= 0) return MinecraftAssetReference.of(path);
        int slash = path.indexOf('/');
        return slash < 0 ? MinecraftAssetReference.of(path) : MinecraftAssetReference.of(path.substring(0, slash), path.substring(slash + 1));
    }

    @Override public byte[] readAsset(String path) throws IOException {
        if (path == null || path.isBlank()) return null;
        MinecraftAssetReference asset = reference(path);
        byte[] bytes;
        try { bytes = source.supportsWorkerReads() ? source.readWorkerBytes(asset) : source.readBytes(asset); }
        catch (FileNotFoundException missing) { bytes = null; }
        if (bytes != null && bytes.length > BYTE_LIMIT) throw new IOException("Model Asset Is Too Large");
        if (bytes != null && bytes.length > 0) return bytes;
        if (source.pending(asset)) throw new RenderPending();
        try (InputStream input = MinecraftRenderer.class.getClassLoader().getResourceAsStream(path)) {
            if (input != null) return read(input);
        }
        String bundled = asset.assetPath();
        if (bundled.equals(path) || !bundled.startsWith("minecraft/entities/")) return bytes;
        try (InputStream input = MinecraftRenderer.class.getClassLoader().getResourceAsStream(bundled)) {
            return input == null ? bytes : read(input);
        }
    }

    @Override public boolean supportsWorkerReads() { return source.supportsWorkerReads(); }
    @Override public boolean readsAsync() { return source.supportsWorkerReads(); }
    @Override public Load read(Bytes bytes, BooleanSupplier current, BiConsumer<byte[], Throwable> complete) { return values.read(bytes, current, complete); }

    @Override public List<String> listAssets(String prefix, String suffix) {
        if (prefix.startsWith("assets/")) prefix = prefix.substring(7);
        int slash = prefix.indexOf('/');
        String namespace = slash < 0 ? prefix : prefix.substring(0, slash);
        String path = slash < 0 ? "" : prefix.substring(slash + 1);
        return gameAssets().listAssets(namespace, path, suffix).stream().map(MinecraftAssetReference::assetPath).toList();
    }

    @Override public byte[] read(String path) throws IOException {
        byte[] bytes = readAsset(path);
        if (bytes != null && bytes.length > 0) return bytes;
        if (path == null || path.isBlank()) throw new IOException("Model Asset Is Unavailable: " + path);
        try {
            Path file = Path.of(path);
            if (Files.isRegularFile(file)) try (InputStream input = Files.newInputStream(file)) { return read(input); }
        } catch (InvalidPathException invalid) {
            throw new IOException("Model Asset Is Unavailable: " + path, invalid);
        }
        throw new IOException("Model Asset Is Unavailable: " + path);
    }

    private static byte[] read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(BYTE_LIMIT + 1);
        if (bytes.length > BYTE_LIMIT) throw new IOException("Model Asset Is Too Large");
        return bytes;
    }

    @Override public ModelImage decode(byte[] bytes) throws IOException {
        if (bytes == null || bytes.length == 0) return null;
        if (bytes.length > BYTE_LIMIT) throw new IOException("Model Image Is Too Large");
        try (MemoryCacheImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width < 1 || height < 1 || (long) width * height > PIXEL_LIMIT) throw new IOException("Model Image Is Too Large");
                return image(reader.read(0));
            } finally { reader.dispose(); }
        }
    }

    @Override public synchronized ModelImage image(Object value) {
        if (value instanceof ModelImage image) return image;
        if (value instanceof Image reference) return image(reference);
        if (!(value instanceof BufferedImage source)) return null;
        if ((long) source.getWidth() * source.getHeight() > PIXEL_LIMIT) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Image Is Too Large");
        long revision = ResourceManager.getInstance().imageRevision(source);
        imageRevisions.putIfAbsent(source, revision);
        ConvertedImage cached = images.get(source);
        if (cached != null && cached.revision() == revision) return cached.image();
        ModelImage result = new ModelImage(source.getWidth(), source.getHeight(), ModelImage.TYPE_INT_ARGB);
        int[] pixels = source.getRGB(0, 0, source.getWidth(), source.getHeight(), null, 0, source.getWidth());
        if (source.getColorModel().getColorSpace().getType() == ColorSpace.TYPE_GRAY) {
            int bits = source.getSampleModel().getSampleSize(0);
            int maximum = (1 << bits) - 1;
            for (int y = 0; y < source.getHeight(); y++) for (int x = 0; x < source.getWidth(); x++) {
                int sample = source.getRaster().getSample(x, y, 0);
                int gray = bits == 16 ? sample >>> 8 : sample * 255 / maximum;
                int index = y * source.getWidth() + x;
                pixels[index] = pixels[index] & 0xFF000000 | gray << 16 | gray << 8 | gray;
            }
        }
        result.setRGB(0, 0, source.getWidth(), source.getHeight(), pixels, 0, source.getWidth());
        images.put(source, new ConvertedImage(revision, result));
        return result;
    }

    @Override public ModelImage skin(String player) { return image(request("skin:" + player, () -> SkinFetcher.getSkin(player))); }
    @Override public List<CapeInfo> capes(String player) {
        List<CapeInfo> result = request("capes:" + player, () -> CapeFetcher.getCapes(player));
        return result == null ? List.of() : result;
    }

    @SuppressWarnings("unchecked")
    private <T> T request(String key, Supplier<T> supplier) {
        if (closed) return null;
        CompletableFuture<T> request = (CompletableFuture<T>) requests.get(key);
        if (request == null) {
            if (requests.size() >= 64) {
                var entries = requests.entrySet().iterator();
                while (entries.hasNext()) {
                    if (!entries.next().getValue().isDone()) continue;
                    entries.remove();
                    break;
                }
                if (requests.size() >= 64) throw new RenderPending();
            }
            request = CompletableFuture.supplyAsync(supplier);
            requests.put(key, request);
        }
        if (!request.isDone()) throw new RenderPending();
        return request.join();
    }

    @Override public MinecraftRenderItem item(Object value) { return values.item(value); }
    @Override public MinecraftRenderEntity entity(Object value) { return values.entity(value); }
    @Override public Image reference(Object value) { return value instanceof Image image ? image : values.reference(value); }
    @Override public synchronized ModelImage image(Image value) {
        if (value instanceof OwnedImage owned) return owned.model();
        if (!(value instanceof Identifier id)) return null;
        ResourceManager resources = ResourceManager.getInstance();
        ResourceManager.ImageSnapshot snapshot = imageSnapshot(id);
        BufferedImage source = snapshot.image();
        ModelImage result = source == resources.getMissingTexture() ? null : image(source);
        if (!resources.isImageCurrent(snapshot)) throw new RenderPending();
        return result;
    }

    private ResourceManager.ImageSnapshot imageSnapshot(Identifier id) {
        ResourceManager resources = ResourceManager.getInstance();
        ResourceManager.ImageSnapshot snapshot = resources.snapshotImage(id);
        if (!resources.imageReady(id) || !resources.isImageCurrent(snapshot)) throw new RenderPending();
        Long reference = referenceRevisions.putIfAbsent(id, snapshot.revision());
        Long content = imageRevisions.putIfAbsent(snapshot.image(), snapshot.contentRevision());
        if (reference != null && reference != snapshot.revision() || content != null && content != snapshot.contentRevision()) throw new RenderPending();
        return snapshot;
    }

    synchronized boolean imagesCurrent() {
        ResourceManager resources = ResourceManager.getInstance();
        for (var image : imageRevisions.entrySet()) if (resources.imageRevision(image.getKey()) != image.getValue()) return false;
        for (var reference : referenceRevisions.entrySet()) if (resources.imageRevision(reference.getKey()) != reference.getValue()) return false;
        return true;
    }

    synchronized BufferedImage nativeImage(Image value) {
        if (value instanceof OwnedImage owned) return owned.nativeImage();
        if (!(value instanceof Identifier id)) return null;
        ResourceManager resources = ResourceManager.getInstance();
        ResourceManager.ImageSnapshot snapshot = imageSnapshot(id);
        BufferedImage source = snapshot.image();
        if (!resources.isImageCurrent(snapshot)) throw new RenderPending();
        return source == resources.getMissingTexture() ? null : source;
    }

    @Override public synchronized Image register(ModelImage image) {
        WeakReference<OwnedImage> reference = registered.get(image);
        OwnedImage cached = reference == null ? null : reference.get();
        if (cached != null) return cached;
        OwnedImage owned = new OwnedImage(image);
        registered.put(image, new WeakReference<>(owned));
        return owned;
    }

    @Override public Load sprite(long revision, Bytes bytes, BooleanSupplier current, BiConsumer<Sprite, Throwable> complete) {
        Async<MinecraftGameAssets.SpriteImage> load = MinecraftSpriteLoader.load(revision, bytes::read, null, () -> !closed && current.getAsBoolean(), this::execute);
        Load cancel = load::cancel;
        pendingSprites.add(cancel);
        load.whenComplete((loaded, failure) -> {
            pendingSprites.remove(cancel);
            if (failure != null || loaded == null) { complete.accept(null, failure); return; }
            if (closed || !current.getAsBoolean()) { loaded.close(); complete.accept(null, null); return; }
            ModelImage content;
            try { content = image((Image) loaded.image()); }
            catch (RuntimeException problem) { loaded.close(); complete.accept(null, problem); return; }
            if (content == null) { loaded.close(); complete.accept(null, null); return; }
            Sprite sprite = new Sprite() {
                private boolean released;
                @Override public ModelImage image() { return content; }
                @Override public void close() {
                    if (released) return;
                    released = true;
                    sprites.remove(this);
                    loaded.close();
                }
            };
            sprites.add(sprite);
            complete.accept(sprite, null);
        });
        return cancel;
    }

    @Override public void execute(Runnable action) { Minecraft.getInstance().execute(action); }
    @Override public void close() {
        if (closed) return;
        closed = true;
        Throwable failure = null;
        for (Load load : List.copyOf(pendingSprites)) failure = MinecraftModels.release(failure, load::cancel);
        pendingSprites.clear();
        for (Sprite sprite : List.copyOf(sprites)) failure = MinecraftModels.release(failure, sprite::close);
        sprites.clear();
        for (CompletableFuture<?> request : requests.values()) failure = MinecraftModels.release(failure, () -> request.cancel(false));
        requests.clear();
        registered.clear(); images.clear(); imageRevisions.clear(); referenceRevisions.clear();
        MinecraftModels.throwFailure(failure);
    }
}
