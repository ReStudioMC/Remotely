package redxax.oxy.remotely.data.player.model;

import restudio.rescreen.platform.assets.ImageAssetRegistry;
import restudio.rescreen.util.Identifier;

import java.util.Objects;
import java.util.UUID;

public final class PlayerHead implements AutoCloseable {
    private static final Identifier DEFAULT = Identifier.icon("steve.png");
    private static final int MAX_ATTEMPTS = 3;
    private static final long TIMEOUT = 30000L;
    private static final long RETRY_DELAY = 15000L;

    private final ImageAssetRegistry assets;
    private final int size;
    private String name;
    private UUID playerId;
    private String source = "";
    private Identifier image;
    private boolean ready;
    private boolean closed;
    private int attempts;
    private long requestedAt;
    private long retryAt;

    public PlayerHead(ImageAssetRegistry assets, int size) {
        this.assets = Objects.requireNonNull(assets);
        if (size != 32 && size != 64) throw new IllegalArgumentException("Player Head Size Must Be 32 Or 64");
        this.size = size;
    }

    public void update(String name, UUID playerId) {
        if (closed || Objects.equals(this.name, name) && Objects.equals(this.playerId, playerId)) return;
        release();
        this.name = name;
        this.playerId = playerId;
        source = PlayerAvatarUrl.resolve(name, playerId, size);
        attempts = 0;
        retryAt = 0L;
    }

    public Identifier image() {
        if (closed || source.isBlank()) return DEFAULT;
        if (ready) return image;
        long now = System.currentTimeMillis();
        if (image == null && attempts < MAX_ATTEMPTS && now >= retryAt) request(now);
        if (image == null) return DEFAULT;
        if (assets.hasImage(image)) {
            ImageAssetRegistry.ImageSize dimensions = assets.imageSize(image);
            if (dimensions != null && dimensions.width() == size && dimensions.height() == size) {
                ready = true;
                return image;
            }
        }
        if (now - requestedAt >= TIMEOUT) {
            release();
            retryAt = now + RETRY_DELAY * attempts;
        }
        return DEFAULT;
    }

    private void request(long now) {
        attempts++;
        requestedAt = now;
        retryAt = now + RETRY_DELAY * attempts;
        String url = attempts == 1 ? source : source + "?headRetry=" + attempts;
        Identifier requested = null;
        try {
            requested = assets.registerRemoteImage(url);
            if (requested != null) assets.retainImage(requested);
            image = requested;
        } catch (RuntimeException ignored) {
            if (requested != null) assets.releaseImage(requested);
        }
    }

    private void release() {
        if (image != null) assets.releaseImage(image);
        image = null;
        ready = false;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        release();
    }
}
