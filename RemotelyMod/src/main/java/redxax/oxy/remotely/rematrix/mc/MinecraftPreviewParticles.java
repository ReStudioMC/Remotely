package redxax.oxy.remotely.rematrix.mc;

import net.minecraft.client.Minecraft;
import redxax.oxy.remotely.host.MinecraftNativeGameAssets;
import restudio.rescreen.game.MinecraftGameAssets;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerAnimation;
import redxax.restudio.Remodel.minecraft.MinecraftPlayerParticles;
import redxax.restudio.Remodel.minecraft.MinecraftRenderEntity;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.ResourceManager;

import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

final class MinecraftPreviewParticles implements AutoCloseable {
    private final MinecraftNativeGameAssets assets = new MinecraftNativeGameAssets();
    private final Minecraft minecraft = Minecraft.getInstance();
    private final BufferedImage[] sprites = new BufferedImage[10];
    private final MinecraftGameAssets.SpriteImage[] loadedSprites = new MinecraftGameAssets.SpriteImage[10];
    private final Async<?>[] pending = new Async<?>[10];
    private final boolean[] lookedUp = new boolean[10];
    private final long[] retryAt = new long[10];
    private final Map<Tint, BufferedImage> tints = new LinkedHashMap<>(32, 0.75f, true);
    private final Consumer<BufferedImage> release;
    private long revision = Long.MIN_VALUE;

    MinecraftPreviewParticles(Consumer<BufferedImage> release) {
        this.release = release;
    }

    void draw(RematrixContext context, MinecraftRenderEntity entity, float x, float y, int size, float pitch, boolean behind) {
        MinecraftPlayerParticles particles = entity.particles();
        if (particles == null || particles.count() == 0) return;
        long next = assets.revision();
        if (revision != next) {
            revision = next;
            Async<?>[] cancelled = pending.clone();
            Arrays.fill(pending, null);
            Arrays.fill(sprites, null);
            Arrays.fill(lookedUp, false);
            Arrays.fill(retryAt, 0);
            for (Async<?> request : cancelled) if (request != null) request.cancel();
            for (MinecraftGameAssets.SpriteImage sprite : loadedSprites) if (sprite != null) sprite.close();
            Arrays.fill(loadedSprites, null);
            tints.values().forEach(release);
            tints.clear();
        }
        float unit = size / 2f;
        MinecraftPlayerAnimation animation = entity.animation();
        MinecraftPlayerAnimation.View view = animation == null ? null : animation.view();
        float yawRadians = view == null ? 0 : (float) Math.toRadians(-view.anchorYaw());
        float pitchRadians = (float) Math.toRadians(view == null ? pitch : view.cameraPitch());
        MinecraftPlayerAnimation.Pose pose = animation == null ? null : animation.pose();
        float height = entity.baby() ? 0.9f : 1.8f;
        float feet = y + size / 2f + height * unit / 2f;
        if (pose != null && pose.sleeping()) feet = y + size / 2f;
        for (int index = 0; index < particles.count(); index++) {
            float px = -particles.x(index), py = particles.y(index), pz = particles.z(index);
            float depth = pz * (float) Math.cos(yawRadians) - px * (float) Math.sin(yawRadians);
            if ((depth > 0) != behind) continue;
            int sprite = switch (particles.kind(index)) {
                case EFFECT -> Math.max(0, Math.min(7, particles.frame(index)));
                case TRIAL_OMEN -> 8;
                case RAID_OMEN -> 9;
            };
            BufferedImage image = image(sprite, particles.kind(index), particles.frame(index), particles.color(index));
            if (image == null) continue;
            float screenX = px * (float) Math.cos(yawRadians) + pz * (float) Math.sin(yawRadians);
            float screenY = -py * (float) Math.cos(pitchRadians) - depth * (float) Math.sin(pitchRadians);
            float half = particles.size(index) * unit;
            context.matrices().push();
            try {
                context.matrices().translate(x + size / 2f + screenX * unit - half, feet + screenY * unit - half, 0);
                context.matrices().scale(half * 2 / image.getWidth(), half * 2 / image.getHeight(), 1);
                context.drawBufferedImage(image, 0, 0, image.getWidth(), image.getHeight());
            } finally {
                context.matrices().pop();
            }
        }
    }

    private BufferedImage image(int sprite, MinecraftPlayerParticles.Kind kind, int frame, int color) {
        Tint key = new Tint(sprite, color);
        BufferedImage image = tints.get(key);
        if (image != null) return image;
        if (!lookedUp[sprite] && System.nanoTime() >= retryAt[sprite]) {
            lookedUp[sprite] = true;
            load(sprite, kind, frame);
        }
        BufferedImage source = sprites[sprite];
        if (source == null) return null;
        int width = Math.min(256, source.getWidth());
        int height = Math.min(256, source.getHeight());
        image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int pixel = source.getRGB(x * source.getWidth() / width, y * source.getHeight() / height);
                int alpha = (pixel >>> 24) * (color >>> 24) / 255;
                int red = (pixel >> 16 & 255) * (color >> 16 & 255) / 255;
                int green = (pixel >> 8 & 255) * (color >> 8 & 255) / 255;
                int blue = (pixel & 255) * (color & 255) / 255;
                image.setRGB(x, y, alpha << 24 | red << 16 | green << 8 | blue);
            }
        }
        tints.put(key, image);
        if (tints.size() > 256) {
            var iterator = tints.values().iterator();
            BufferedImage evicted = iterator.next();
            iterator.remove();
            release.accept(evicted);
        }
        return image;
    }

    private void load(int sprite, MinecraftPlayerParticles.Kind kind, int frame) {
        long expected = revision;
        String location = MinecraftPlayerParticles.texture(kind, frame);
        Async<MinecraftGameAssets.SpriteImage> request;
        try {
            request = assets.loadSprite(assets.texture("minecraft", location.substring(10) + ".png"), expected);
        } catch (RuntimeException failure) {
            retry(sprite);
            return;
        }
        pending[sprite] = request;
        request.whenComplete((loaded, failure) -> {
            try {
                minecraft.execute(() -> {
                    if (revision != expected || assets.revision() != expected || pending[sprite] != request) {
                        if (pending[sprite] == request) pending[sprite] = null;
                        if (loaded != null) loaded.close();
                        return;
                    }
                    pending[sprite] = null;
                    if (failure != null || loaded == null) {
                        if (loaded != null) loaded.close();
                        if (failure != null) retry(sprite);
                        return;
                    }
                    BufferedImage image = loaded.revision() == expected && loaded.image() != null
                            ? ResourceManager.getInstance().resolveCachedImage(loaded.image()) : null;
                    if (image == null || image == ResourceManager.getInstance().getMissingTexture()) {
                        loaded.close();
                        return;
                    }
                    loadedSprites[sprite] = loaded;
                    sprites[sprite] = image;
                });
            } catch (RuntimeException rejected) {
                if (loaded != null) loaded.close();
            }
        });
    }

    private void retry(int sprite) {
        lookedUp[sprite] = false;
        retryAt[sprite] = System.nanoTime() + 5_000_000_000L;
    }

    @Override public void close() {
        revision = Long.MIN_VALUE;
        Async<?>[] cancelled = pending.clone();
        Arrays.fill(pending, null);
        Throwable failure = null;
        for (Async<?> request : cancelled) if (request != null) failure = MinecraftModels.release(failure, request::cancel);
        for (MinecraftGameAssets.SpriteImage sprite : loadedSprites) if (sprite != null) failure = MinecraftModels.release(failure, sprite::close);
        Arrays.fill(loadedSprites, null);
        Arrays.fill(sprites, null);
        Arrays.fill(lookedUp, false);
        Arrays.fill(retryAt, 0);
        for (BufferedImage image : tints.values()) failure = MinecraftModels.release(failure, () -> release.accept(image));
        tints.clear();
        MinecraftModels.throwFailure(failure);
    }

    private record Tint(int sprite, int color) {}
}
