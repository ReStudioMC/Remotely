package redxax.oxy.remotely.sunscreen;

import redxax.restudio.Remodel.util.SkinDiskCache;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.GalleryMediaProvider;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.MarkdownImage;
import restudio.rescreen.platform.MarkdownMedia;
import restudio.rescreen.platform.assets.ImageAsset;
import restudio.rescreen.platform.assets.ImageAssetRegistry;
import restudio.rescreen.platform.assets.PixelImage;
import restudio.rescreen.platform.desktop.DesktopImageAsset;
import restudio.rescreen.platform.desktop.DesktopImageAssetRegistry;
import restudio.rescreen.util.HttpUtils;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.ResourceManager;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.net.ssl.HttpsURLConnection;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class SunscreenImages implements ImageAssetRegistry, GalleryMediaProvider, MarkdownMedia {
    private static final String PNG = "data:image/png;base64,";
    private static final Pattern SKIN = Pattern.compile("https://(?:minotar\\.net/skin/([a-z0-9_][a-z0-9._-]{0,35})|textures\\.minecraft\\.net/texture/([0-9a-f]{33,64}))(?:\\?(?:skinRevision=[0-9]{1,19}(?:&previewRetry=[0-9]+)?|previewRetry=[0-9]+))?");
    private static final int PNG_LIMIT = 16 * 1024 * 1024;
    private static final int ARTWORK_LIMIT = 4 * 1024 * 1024;
    private static final int ARTWORK_SIZE = 512;
    private static final int POSTER_CACHE_SIZE = 48;
    private static final Set<String> ARTWORK_HOSTS = Set.of("cdn.modrinth.com", "media.forgecdn.net", "mediafilez.forgecdn.net",
            "hangar.papermc.io", "cdn.hangar.papermc.io", "www.spigotmc.org", "static.spigotmc.org", "avatars.githubusercontent.com");
    private final ResourceManager resources;
    private final DesktopImageAssetRegistry images;
    private final LinkedHashMap<PosterKey, Async<Poster>> posters = new LinkedHashMap<>(16, 0.75f, true);

    private record PosterKey(URI address, int width, int height) { }

    private record Poster(Identifier id, DesktopImageAsset image) implements MarkdownImage {
        @Override public int width() { return image.width(); }
        @Override public int height() { return image.height(); }
        @Override public void draw(IDrawContext context, float x, float y, float width, float height) {
            context.drawBufferedImage(id, x, y, width, height);
        }
    }

    SunscreenImages(ResourceManager resources) {
        this.resources = resources;
        images = new DesktopImageAssetRegistry(resources);
    }

    @Override public Async<ImageAsset> prepareRemoteImage(String source) {
        if (source == null || source.length() > (PNG_LIMIT + 2) / 3 * 4 + PNG.length() || !source.regionMatches(true, 0, PNG, 0, PNG.length())) return Async.completed(null);
        return Async.supplyAsync(() -> {
            byte[] data = Base64.getDecoder().decode(source.substring(PNG.length()));
            if (data.length > PNG_LIMIT) throw new IllegalArgumentException("Image Is Too Large");
            try { return png(data, false); }
            catch (IOException failure) { throw new IllegalArgumentException("Invalid PNG Image", failure); }
        });
    }

    @Override public boolean supportsRemoteImages() { return true; }

    @Override public void load(String source, int maxWidth, int maxHeight, Consumer<MarkdownImage> completed) {
        URI address = artworkAddress(source);
        if (address == null || maxWidth <= 0 || maxHeight <= 0) {
            completed.accept(null);
            return;
        }
        poster(new PosterKey(address, Math.min(ARTWORK_SIZE, maxWidth), Math.min(ARTWORK_SIZE, maxHeight)))
                .whenComplete((image, failure) -> completed.accept(image));
    }

    @Override public synchronized MarkdownImage resolve(String source) {
        URI address = artworkAddress(source);
        if (address == null) return null;
        Async<Poster> poster = posters.get(new PosterKey(address, ARTWORK_SIZE, ARTWORK_SIZE));
        return poster == null ? null : poster.getNow(null);
    }

    @Override public void retain(MarkdownImage image) {
        if (image instanceof Poster poster && !resources.referenceRetainedImage(poster.id(), true)) {
            images.registerImage(poster.id(), poster.image());
        }
    }

    @Override public void release(MarkdownImage image) {
        if (image instanceof Poster poster) images.releaseImage(poster.id());
    }

    @Override public synchronized void clearCaches() {
        posters.values().forEach(this::releasePoster);
        posters.clear();
    }

    private synchronized Async<Poster> poster(PosterKey key) {
        Async<Poster> existing = posters.get(key);
        if (existing != null) return existing;
        Async<Poster> loaded = HttpUtils.imageWork(() -> {
            byte[] bytes = readArtwork(key.address());
            if (bytes == null) return null;
            var image = HttpUtils.readFittedImage(new ByteArrayInputStream(bytes), key.width(), key.height());
            if (image == null) return null;
            var asset = new DesktopImageAsset(image);
            return new Poster(images.registerImage(asset), asset);
        });
        posters.put(key, loaded);
        if (posters.size() > POSTER_CACHE_SIZE) releasePoster(posters.pollFirstEntry().getValue());
        loaded.whenComplete((image, failure) -> {
            if (image == null) synchronized (this) { posters.remove(key, loaded); }
        });
        return loaded;
    }

    private void releasePoster(Async<Poster> request) {
        request.whenComplete((poster, failure) -> release(poster));
    }

    @Override public void load(String source, Object origin, int maxWidth, int maxHeight, Consumer<Media> completed) {
        URI address = artworkAddress(source);
        if (address == null) {
            completed.accept(null);
            return;
        }
        HttpUtils.imageWork(() -> artwork(readArtwork(address), maxWidth, maxHeight)).whenComplete((image, failure) -> completed.accept(image));
    }

    @Override public void loadBytes(byte[] bytes, String contentType, int maxWidth, int maxHeight, Consumer<Media> completed) {
        if (!GalleryMediaProvider.validBytes(bytes, contentType, maxWidth, maxHeight)) {
            completed.accept(null);
            return;
        }
        HttpUtils.imageWork(() -> artwork(bytes, maxWidth, maxHeight)).whenComplete((image, failure) -> completed.accept(image));
    }

    private Media artwork(byte[] bytes, int maxWidth, int maxHeight) {
        if (maxWidth <= 0 || maxHeight <= 0) return null;
        var image = HttpUtils.decodeImageContent(bytes, Math.min(ARTWORK_SIZE, maxWidth), Math.min(ARTWORK_SIZE, maxHeight));
        if (image == null || image.preview() == null) return null;
        return new Media(images.registerImage(new DesktopImageAsset(image.preview())), image.animated() ? image.gif() : null);
    }

    private static byte[] readArtwork(URI address) {
        for (int attempt = 0; attempt < 3 && artworkHost(address); attempt++) {
            try {
                HttpsURLConnection connection = (HttpsURLConnection) address.toURL().openConnection();
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(4000);
                    connection.setReadTimeout(6000);
                    connection.setRequestProperty("Accept", "image/*");
                    int status = connection.getResponseCode();
                    if (status >= 300 && status < 400) {
                        String next = connection.getHeaderField("Location");
                        if (next == null) return null;
                        address = address.resolve(next);
                        continue;
                    }
                    if (status != 200 || connection.getContentLengthLong() > ARTWORK_LIMIT) return null;
                    try (InputStream input = connection.getInputStream()) {
                        byte[] bytes = input.readNBytes(ARTWORK_LIMIT + 1);
                        return bytes.length <= ARTWORK_LIMIT ? bytes : null;
                    }
                } finally { connection.disconnect(); }
            } catch (IOException | IllegalArgumentException unavailable) { return null; }
        }
        return null;
    }

    private static boolean artworkHost(URI address) {
        return address != null && "https".equalsIgnoreCase(address.getScheme()) && address.getHost() != null
                && ARTWORK_HOSTS.contains(address.getHost().toLowerCase(Locale.ROOT)) && address.getRawUserInfo() == null
                && (address.getPort() == -1 || address.getPort() == 443);
    }

    private static URI artworkAddress(String source) {
        if (source == null || source.length() > 4096) return null;
        try {
            URI address = URI.create(source);
            return artworkHost(address) ? address : null;
        } catch (IllegalArgumentException invalid) { return null; }
    }

    @Override public Identifier acquirePlayerSkin(String subject, String source) {
        if (subject == null || source == null || source.length() > 200) return null;
        Matcher match = SKIN.matcher(source);
        if (!match.matches() || !subject.equals(match.group(1) != null ? match.group(1) : match.group(2))) return null;
        URI address = URI.create(source);
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                HttpsURLConnection connection = (HttpsURLConnection) address.toURL().openConnection();
                try {
                    connection.setInstanceFollowRedirects(false);
                    connection.setUseCaches(false);
                    connection.setConnectTimeout(4000);
                    connection.setReadTimeout(6000);
                    int status = connection.getResponseCode();
                    if (status >= 300 && status < 400) {
                        String next = connection.getHeaderField("Location");
                        if (next == null) return null;
                        address = address.resolve(next);
                        if (!SKIN.matcher(address.toString()).matches()) return null;
                        continue;
                    }
                    if (status != 200 || connection.getContentLengthLong() > SkinDiskCache.MAX_PNG_BYTES) return null;
                    try (InputStream input = connection.getInputStream()) {
                        byte[] bytes = input.readNBytes(SkinDiskCache.MAX_PNG_BYTES + 1);
                        if (bytes.length > SkinDiskCache.MAX_PNG_BYTES) return null;
                        return images.registerImage(png(bytes, true));
                    }
                } finally { connection.disconnect(); }
            } catch (IOException | IllegalArgumentException unavailable) { return null; }
        }
        return null;
    }

    private static ImageAsset png(byte[] data, boolean skin) throws IOException {
        try (MemoryCacheImageInputStream input = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
            ImageReader reader = ImageIO.getImageReadersByFormatName("PNG").next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > 4096 || height > 4096) throw new IOException("Invalid Image Dimensions");
                if (skin && (width < 64 || width > 512 || width % 64 != 0 || height != width && height != width / 2)) return null;
                return new DesktopImageAsset(reader.read(0));
            } finally { reader.dispose(); }
        }
    }

    @Override public Identifier registerImage(ImageAsset image) { return images.registerImage(image); }
    @Override public Identifier registerImage(Identifier id, ImageAsset image) { return images.registerImage(id, image); }
    @Override public Identifier updateImage(Identifier id, ImageAsset image) { return images.updateImage(id, image); }
    @Override public Identifier registerSolidColor(int color) { return images.registerSolidColor(color); }
    @Override public Identifier registerPlatformImage(Object image) { return images.registerPlatformImage(image); }
    @Override public Identifier rotateImage(Identifier id, int degrees) { return images.rotateImage(id, degrees); }
    @Override public Identifier customizeImage(Identifier id, int tint, boolean background) { return images.customizeImage(id, tint, background); }
    @Override public ImageAsset resolveImage(Identifier id) { return images.resolveImage(id); }
    @Override public PixelImage sampleImage(Identifier id, int size) { return images.sampleImage(id, size); }
    @Override public ImageAsset missingImage() { return images.missingImage(); }
    @Override public boolean hasImage(Identifier id) { return images.hasImage(id); }
    @Override public long imageRevision(Identifier id) { return images.imageRevision(id); }
    @Override public ImageSize imageSize(Identifier id) { return images.imageSize(id); }
    @Override public ImageAnimation imageAnimation(Identifier id) { return images.imageAnimation(id); }
    @Override public void retainImage(Identifier id) { images.retainImage(id); }
    @Override public void releaseImage(Identifier id) { images.releaseImage(id); }
}
