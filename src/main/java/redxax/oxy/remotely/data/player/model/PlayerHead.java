package redxax.oxy.remotely.data.player.model;

import restudio.rescreen.game.PlayerSkins;
import restudio.rescreen.util.Identifier;

import java.util.Objects;
import java.util.UUID;

public final class PlayerHead implements AutoCloseable {
    private static final Identifier DEFAULT = Identifier.icon("steve.png");

    private String name;
    private UUID playerId;
    private String subject = "";
    private PlayerSkins.Entry skin;
    private boolean closed;

    public boolean update(String name, UUID playerId) {
        if (closed || Objects.equals(this.name, name) && Objects.equals(this.playerId, playerId)) return false;
        this.name = name;
        this.playerId = playerId;
        String next = PlayerSkins.identity(name, playerId);
        if (subject.equals(next)) return false;
        release();
        subject = next;
        return true;
    }

    public Identifier image() {
        if (closed || subject.isBlank()) return DEFAULT;
        if (skin == null) skin = PlayerSkins.acquire(subject);
        return Objects.requireNonNullElse(skin.face(), DEFAULT);
    }

    public void release() {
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
