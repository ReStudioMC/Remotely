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

    public MinecraftFigures.Skin skin() { return skin(image()); }

    private MinecraftFigures.Skin skin(Identifier image) {
        if (closed || image == null) return null;
        ImageAssetRegistry current = ScreenManager.getInstance().imageAssets();
        if (current != assets) {
            resident.clear();
            assets = current;
        }
        long revision = current.imageRevision(image);
        Resident cached = resident.get(image);
        if (cached != null && cached.revision() == revision) return cached.skin();
        PixelImage sample = current.sampleImage(image, 64);
        if (sample == null || current.imageRevision(image) != revision) return null;
        int width = sample.width(), height = sample.height();
        ModelImage texture = new ModelImage(width, height, ModelImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) texture.setRGB(x, y, sample.argb(y * width + x));
        MinecraftFigures.Skin skin = MinecraftFigures.Skin.fromSkin(texture);
        resident.put(image, new Resident(revision, skin));
        return skin;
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
