package redxax.oxy.remotely.data.player.model;

import restudio.rebase.ui.widgets.EntityPreviewSkins;
import restudio.rescreen.util.Identifier;

import java.util.Objects;
import java.util.UUID;

public final class PlayerHead implements AutoCloseable {
    private static final Identifier DEFAULT = Identifier.icon("steve.png");

    private String name;
    private UUID playerId;
    private String subject = "";
    private EntityPreviewSkins.Entry skin;
    private boolean closed;

    public void update(String name, UUID playerId) {
        if (closed || Objects.equals(this.name, name) && Objects.equals(this.playerId, playerId)) return;
        this.name = name;
        this.playerId = playerId;
        String next = EntityPreviewSkins.normalize(PlayerAvatarUrl.identity(name, playerId));
        if (!subject.equals(next)) {
            release();
            subject = next;
        }
    }

    public Identifier image() {
        if (closed || subject.isBlank()) return DEFAULT;
        if (skin == null) skin = EntityPreviewSkins.acquire(subject);
        return Objects.requireNonNullElse(skin.face(), DEFAULT);
    }

    private void release() {
        if (skin != null) skin.close();
        skin = null;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        release();
    }
}
