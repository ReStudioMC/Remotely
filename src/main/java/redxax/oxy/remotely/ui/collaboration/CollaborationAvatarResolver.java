package redxax.oxy.remotely.ui.collaboration;

import restudio.rebase.collaboration.CollaborationService;
import restudio.rescreen.game.PlayerSkins;
import restudio.rescreen.platform.assets.ImageAssetRegistry;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Identifier;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class CollaborationAvatarResolver implements CollaborationOverlay.AvatarProvider {
    private static final int MAX_AVATARS = 128;
    private static final int MAX_ATTEMPTS = 3;
    private static final long TIMEOUT = 15000L;
    private static final Map<Source, Avatar> AVATARS = new LinkedHashMap<>(16, 0.75f, true);
    private static ImageAssetRegistry registry;
    private static long revision;

    public Identifier resolve(CollaborationService.Presence presence) {
        return resolve(presence != null ? presence.identity() : null);
    }

    @Override
    public Identifier resolve(CollaborationService.Identity identity) {
        if (identity == null) return null;
        Source source = avatarSource(identity);
        if (source == null) return null;
        ImageAssetRegistry assets = ScreenManager.getInstance().imageAssets();
        synchronized (AVATARS) {
            attach(assets);
            Avatar avatar = AVATARS.get(source);
            if (avatar == null) {
                avatar = new Avatar(source);
                AVATARS.put(source, avatar);
                trim(assets);
            }
            return avatar.image(assets, System.currentTimeMillis());
        }
    }

    public static long revision() {
        ImageAssetRegistry assets = ScreenManager.getInstance().imageAssets();
        long now = System.currentTimeMillis();
        synchronized (AVATARS) {
            attach(assets);
            for (Avatar avatar : AVATARS.values()) if (!avatar.ready) avatar.image(assets, now);
            return revision + PlayerSkins.revision();
        }
    }

    private static void attach(ImageAssetRegistry assets) {
        if (registry == assets) return;
        if (registry != null) for (Avatar avatar : AVATARS.values()) avatar.release(registry);
        AVATARS.clear();
        registry = assets;
        revision++;
    }

    private static void trim(ImageAssetRegistry assets) {
        var iterator = AVATARS.values().iterator();
        while (AVATARS.size() > MAX_AVATARS && iterator.hasNext()) {
            iterator.next().release(assets);
            iterator.remove();
            revision++;
        }
    }

    private record Source(String value, boolean player) { }

    private static Source avatarSource(CollaborationService.Identity identity) {
        String avatar = identity.avatar().trim();
        if (avatar.startsWith("https://") || avatar.startsWith("http://") || avatar.startsWith("data:") || avatar.startsWith("blob:")) {
            return new Source(avatar, false);
        }
        if (!"minecraft".equalsIgnoreCase(identity.source())) return null;
        String subject = PlayerSkins.normalize(avatar.isBlank() ? identity.displayName() : avatar);
        return subject.isBlank() ? null : new Source(subject, true);
    }

    private static final class Avatar {
        private final Source source;
        private final PlayerSkins.Entry skin;
        private Identifier image;
        private boolean ready;
        private int attempts;
        private long requestedAt;
        private long retryAt;

        private Avatar(Source source) {
            this.source = source;
            skin = source.player() ? PlayerSkins.acquire(source.value()) : null;
        }

        private Identifier image(ImageAssetRegistry assets, long now) {
            if (skin != null) {
                Identifier face = skin.face();
                if (!Objects.equals(image, face)) {
                    image = face;
                    revision++;
                    FrameSchedule.request();
                }
                ready = image != null;
                return image;
            }
            if (ready) return image;
            if (image == null && attempts < MAX_ATTEMPTS && now >= retryAt) request(assets, now);
            if (image == null) {
                if (attempts < MAX_ATTEMPTS && retryAt > now) FrameSchedule.deadline(retryAt);
                return null;
            }
            if (assets.hasImage(image)) {
                ready = true;
                revision++;
                FrameSchedule.request();
                return image;
            }
            if (now - requestedAt >= TIMEOUT) {
                release(assets);
                retryAt = now + TIMEOUT * attempts;
                if (attempts < MAX_ATTEMPTS) FrameSchedule.deadline(retryAt);
            } else FrameSchedule.deadline(Math.min(requestedAt + TIMEOUT, now + 250));
            return null;
        }

        private void request(ImageAssetRegistry assets, long now) {
            attempts++;
            requestedAt = now;
            String value = source.value();
            String url = attempts == 1 || value.startsWith("data:") || value.startsWith("blob:") ? value
                    : value + (value.contains("?") ? "&" : "?") + "avatarRetry=" + attempts;
            try {
                image = assets.acquireRemoteImage(url);
            } catch (RuntimeException unavailable) {
                image = null;
                retryAt = now + TIMEOUT * attempts;
            }
        }

        private void release(ImageAssetRegistry assets) {
            if (skin != null) skin.close();
            else if (image != null) assets.releaseImage(image);
            image = null;
            ready = false;
        }
    }
}
