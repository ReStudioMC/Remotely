package redxax.oxy.remotely.sunscreen;

import redxax.oxy.remotely.sunscreen.api.TextureAtlas;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.graphics.ModelCommand;
import redxax.restudio.Remodel.minecraft.MinecraftFont;
import restudio.rescreen.platform.assets.ImageAsset;
import restudio.rescreen.platform.assets.PixelImage;
import restudio.rescreen.platform.desktop.DesktopImageAsset;
import restudio.rescreen.platform.desktop.DesktopImageAssetRegistry;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.ResourceManager;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

public final class SunscreenAssets implements TextureAtlas {
    public static final int SIZE = 1024;
    private final ResourceManager resources = ResourceManager.getInstance();
    private final SunscreenImages images = new SunscreenImages(resources);
    private final Map<Object, Entry> entries = new LinkedHashMap<>(128, 0.75f, true);
    private final TreeMap<Long, Upload> uploads = new TreeMap<>();
    private final Slot atlas = new Slot(0, 0, SIZE, SIZE, null);
    private SunscreenModels models;
    private long revision;
    private long frame;

    public record Region(int page, int x, int y, int width, int height, int sourceWidth, int sourceHeight) {}
    private static final class Entry {
        final Slot slot;
        final Region region;
        long content, upload, frame;

        Entry(Slot slot, Region region) {
            this.slot = slot;
            this.region = region;
        }
    }

    private static final class Slot {
        private static final int SHEET_WIDTH = 64;
        private static final int SHEET_HEIGHT = 32;
        final int x, y, width, height;
        final Slot parent;
        Slot first, second;
        boolean occupied;

        Slot(int x, int y, int width, int height, Slot parent) {
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
            this.parent = parent;
        }

        Slot allocate(int w, int h) {
            if (occupied || w > width || h > height) return null;
            if (first != null) {
                Slot slot = first.allocate(w, h);
                return slot != null ? slot : second.allocate(w, h);
            }
            if (width == w && height == h) {
                occupied = true;
                return this;
            }
            int columns = x % SHEET_WIDTH == 0 ? width / SHEET_WIDTH : 0;
            int rows = y % SHEET_HEIGHT == 0 ? height / SHEET_HEIGHT : 0;
            if (w <= SHEET_WIDTH && h <= SHEET_HEIGHT && (columns >= 2 || rows >= 2)) {
                if (columns >= rows) splitWidth(columns / 2 * SHEET_WIDTH);
                else splitHeight(rows / 2 * SHEET_HEIGHT);
            } else if (width - w > height - h) splitWidth(w);
            else splitHeight(h);
            return first.allocate(w, h);
        }

        private void splitWidth(int left) {
            first = new Slot(x, y, left, height, this);
            second = new Slot(x + left, y, width - left, height, this);
        }

        private void splitHeight(int top) {
            first = new Slot(x, y, width, top, this);
            second = new Slot(x, y + top, width, height - top, this);
        }

        void release() {
            occupied = false;
            for (Slot branch = parent; branch != null; branch = branch.parent) {
                if (branch.first.occupied || branch.second.occupied || branch.first.first != null || branch.second.first != null) break;
                branch.first = null;
                branch.second = null;
            }
        }
    }

    private interface Pixels { int argb(int x, int y); }

    SunscreenModels models() {
        if (models == null) models = new SunscreenModels(this);
        return models;
    }

    void closeModels() {
        if (models != null) models.close();
        models = null;
    }

    SunscreenImages images() { return images; }
    public synchronized long revision() { return revision; }
    public synchronized void beginFrame() { frame++; }

    public void changesSince(long since, Consumer<Upload> consumer) {
        List<Upload> changed;
        synchronized (this) { changed = new ArrayList<>(uploads.tailMap(since, false).values()); }
        changed.forEach(consumer);
    }

    public boolean ready(Identifier id) { return id != null && resources.imageReady(id); }

    public boolean ready(ImageAsset image) {
        if (image instanceof DesktopImageAssetRegistry.ImageReference reference) return reference.ready();
        return image != null && image.width() > 0 && image.height() > 0;
    }

    public Region image(Identifier id) {
        if (!ready(id)) return null;
        ResourceManager.ImageSnapshot snapshot = resources.snapshotImage(id);
        return buffered(snapshot.image(), snapshot.contentRevision());
    }

    private record ImageRegion(Identifier id, int x, int y, int width, int height, int sampleSide) {}

    Region imageRegion(Identifier id, int x, int y, int width, int height, int visibleRegions) {
        if (!ready(id)) return null;
        ResourceManager.ImageSnapshot snapshot = resources.snapshotImage(id);
        BufferedImage image = snapshot.image();
        if (image == null || x < 0 || y < 0 || width <= 0 || height <= 0 || width > image.getWidth() - x || height > image.getHeight() - y) return null;
        int sampleSide = Integer.highestOneBit(Math.max(1, (int) (SIZE / (2 * Math.sqrt(Math.max(1, visibleRegions))))));
        sampleSide = Math.min(sampleSide, Math.max(width, height));
        return place(new ImageRegion(id, x, y, width, height, sampleSide), snapshot.contentRevision(), width, height, sampleSide,
                (u, v) -> image.getRGB(x + u, y + v));
    }

    public Region image(ImageAsset image) {
        if (image instanceof DesktopImageAssetRegistry.ImageReference reference) return image(reference.id());
        if (image instanceof DesktopImageAsset desktop) return buffered(desktop.image(), resources.imageRevision(desktop.image()));
        if (image instanceof PixelImage pixels) {
            return place(pixels, 0, pixels.width(), pixels.height(), (x, y) -> pixels.argb(y * pixels.width() + x));
        }
        return null;
    }

    private record Tile(long identity, int x, int y, int width, int height) {}

    public Region texture(ModelCommand.Texture texture, int x, int y, int width, int height) {
        if (width <= 0 || height <= 0 || x < 0 || y < 0 || x > texture.width() - width || y > texture.height() - height) {
            throw new IllegalArgumentException("Texture Region Is Out Of Bounds");
        }
        Tile tile = new Tile(texture.identity(), x, y, width, height);
        ByteBuffer bytes = texture.pixels();
        return place(tile, texture.revision(), width, height, (u, v) -> {
            int rgba = bytes.getInt(((y + v) * texture.width() + x + u) * 4);
            return Integer.rotateRight(rgba, 8);
        });
    }

    private Region buffered(BufferedImage image, long content) {
        return image == null ? null : place(image, content, image.getWidth(), image.getHeight(), image::getRGB);
    }

    Region glyph(MinecraftFont.Glyph glyph) {
        ModelImage image = glyph.image();
        if (image == null) return null;
        int x = Math.round(glyph.u0() * image.getWidth()), y = Math.round(glyph.v0() * image.getHeight());
        int width = Math.round(glyph.u1() * image.getWidth()) - x, height = Math.round(glyph.v1() * image.getHeight()) - y;
        return place(glyph, 0, width, height, (u, v) -> image.getRGB(x + u, y + v));
    }

    private Region place(Object key, long content, int sourceWidth, int sourceHeight, Pixels pixels) {
        return place(key, content, sourceWidth, sourceHeight, SIZE, pixels);
    }

    private synchronized Region place(Object key, long content, int sourceWidth, int sourceHeight, int sampleSide, Pixels pixels) {
        Entry entry = entries.get(key);
        if (entry != null && entry.content == content) {
            entry.frame = frame;
            return entry.region;
        }
        if (entry == null) {
            double scale = Math.min(1, Math.min(sampleSide / (double) Math.max(sourceWidth, sourceHeight),
                    Math.sqrt((SIZE * SIZE / 4.0) / ((double) sourceWidth * sourceHeight))));
            int width = Math.max(1, (int) Math.round(sourceWidth * scale));
            int height = Math.max(1, (int) Math.round(sourceHeight * scale));
            Slot slot = atlas.allocate(width, height);
            var cold = entries.entrySet().iterator();
            while (slot == null && cold.hasNext()) {
                Entry oldest = cold.next().getValue();
                if (oldest.frame == frame) continue;
                oldest.slot.release();
                uploads.remove(oldest.upload);
                cold.remove();
                slot = atlas.allocate(width, height);
            }
            if (slot == null) throw new IllegalStateException("Visible Textures Exceed The Sunscreen Atlas");
            entry = new Entry(slot, new Region(0, slot.x, slot.y, width, height, sourceWidth, sourceHeight));
            entries.put(key, entry);
        }
        Region region = entry.region;
        int[] words = new int[region.width * region.height];
        for (int y = 0; y < region.height; y++) {
            int sourceY = (int) (((long) y * 2 + 1) * sourceHeight / (region.height * 2));
            for (int x = 0; x < region.width; x++) {
                int sourceX = (int) (((long) x * 2 + 1) * sourceWidth / (region.width * 2));
                int argb = pixels.argb(sourceX, sourceY);
                words[y * region.width + x] = argb & 0xff00ff00 | (argb & 0xff) << 16 | (argb >>> 16) & 0xff;
            }
        }
        uploads.remove(entry.upload);
        entry.content = content;
        entry.frame = frame;
        entry.upload = ++revision;
        uploads.put(revision, new Upload(revision, region.x, region.y, region.width, region.height, words));
        return region;
    }
}
