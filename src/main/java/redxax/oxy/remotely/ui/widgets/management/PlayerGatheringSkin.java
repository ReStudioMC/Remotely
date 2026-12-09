package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.minecraft.MinecraftFigures;
import restudio.rescreen.game.PlayerSkins;
import restudio.rescreen.platform.assets.ImageAssetRegistry;
import restudio.rescreen.platform.assets.PixelImage;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Identifier;

import java.util.Map;
import java.util.WeakHashMap;

public final class PlayerGatheringSkin implements AutoCloseable {
    public record Sample(Identifier image, long revision, PixelImage pixels) {}
    private record Resident(long revision, MinecraftFigures.Skin skin) {}

    private static final Map<Identifier, Resident> resident = new WeakHashMap<>();
    private static ImageAssetRegistry assets;
    private String subject;
    private PlayerSkins.Entry lease;
    private boolean closed;

    public PlayerGatheringSkin(UnifiedPlayer player) { update(player); }

    public void update(UnifiedPlayer player) {
        if (closed) return;
        String next = PlayerSkins.identity(player.getName(), player.getUuid());
        if (next.equals(subject)) return;
        release();
        subject = next;
    }

    private Identifier image() {
        if (closed || subject.isBlank()) return null;
        if (lease == null) lease = PlayerSkins.acquire(subject);
        return lease.image();
    }

    public MinecraftFigures.Skin skin() {
        MinecraftFigures.Skin cached = cachedSkin();
        if (cached != null) return cached;
        Sample sample = sample();
        if (sample == null) return null;
        MinecraftFigures.Skin built = decode(sample, true);
        remember(sample.image(), sample.revision(), built);
        return built;
    }

    public MinecraftFigures.Skin cachedSkin() {
        Identifier image = image();
        if (closed || image == null) return null;
        ImageAssetRegistry current = currentAssets();
        long revision = current.imageRevision(image);
        Resident cached = resident.get(image);
        return cached != null && cached.revision() == revision ? cached.skin() : null;
    }

    public Sample sample() {
        Identifier image = image();
        if (closed || image == null) return null;
        ImageAssetRegistry current = currentAssets();
        long revision = current.imageRevision(image);
        PixelImage sample = current.sampleImage(image, 64);
        if (sample == null || current.imageRevision(image) != revision) return null;
        return new Sample(image, revision, sample);
    }

    public static MinecraftFigures.Skin decode(Sample sample, boolean detail) {
        if (sample == null || sample.pixels() == null) return null;
        PixelImage pixels = sample.pixels();
        int width = pixels.width(), height = pixels.height();
        ModelImage texture = new ModelImage(width, height, ModelImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) texture.setRGB(x, y, pixels.argb(y * width + x));
        MinecraftFigures.Skin skin = MinecraftFigures.Skin.fromSkin(texture);
        if (skin != null && !detail) skin.thumbnail();
        return skin;
    }

    public static void remember(Identifier image, long revision, MinecraftFigures.Skin skin) {
        if (image == null || skin == null) return;
        ImageAssetRegistry current = currentAssets();
        if (current.imageRevision(image) == revision) resident.put(image, new Resident(revision, skin));
    }

    private static ImageAssetRegistry currentAssets() {
        ImageAssetRegistry current = ScreenManager.getInstance().imageAssets();
        if (current != assets) {
            resident.clear();
            assets = current;
        }
        return current;
    }

    public boolean settled() { return closed || subject.isBlank() || lease != null && lease.settled(); }

    private void release() {
        if (lease == null) return;
        lease.close();
        lease = null;
    }

    @Override public void close() {
        closed = true;
        release();
    }
}
