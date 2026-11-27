package redxax.oxy.remotely.data.player.model;

import java.util.UUID;
import restudio.rebase.backend.player.PlayerSnapshot;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public class UnifiedPlayer {
    private boolean frozen;
    private UnifiedPlayer snapshot;
    private final UUID uuid;
    private volatile String name;

    private volatile PlayerAttribute<Boolean> online = new PlayerAttribute<>(null, "default", -1);
    private final Map<String, Presence> presence = new HashMap<>();
    private long onlineRevision;
    private record Presence(PlayerAttribute<Boolean> value, long order) {}
    private volatile PlayerAttribute<Integer> ping = new PlayerAttribute<>(-1, "default", -1);
    private volatile PlayerAttribute<Boolean> op = new PlayerAttribute<>(false, "default", -1);
    private volatile PlayerAttribute<BanInfo> ban = new PlayerAttribute<>(null, "default", -1);
    private volatile PlayerAttribute<String> ip = new PlayerAttribute<>(null, "default", -1);
    private volatile PlayerAttribute<Long> lastSeen = new PlayerAttribute<>(0L, "default", -1);

    public UnifiedPlayer(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name;
    }

    public synchronized UnifiedPlayer snapshot() {
        if (frozen) return this;
        UnifiedPlayer current = snapshot;
        if (current != null && current.onlineRevision == onlineRevision && Objects.equals(current.name, name)
                && current.ping == ping && current.op == op && current.ban == ban && current.ip == ip && current.lastSeen == lastSeen) return current;
        UnifiedPlayer copy = copy();
        copy.frozen = true;
        snapshot = copy;
        return copy;
    }

    public synchronized UnifiedPlayer copy() {
        UnifiedPlayer copy = new UnifiedPlayer(uuid, name);
        copy.online = online;
        copy.ping = ping;
        copy.op = op;
        copy.ban = ban;
        copy.ip = ip;
        copy.lastSeen = lastSeen;
        copy.onlineRevision = onlineRevision;
        copy.presence.putAll(presence);
        return copy;
    }

    private void requireMutable() {
        if (frozen) throw new IllegalStateException("Player Snapshot Is Immutable");
    }

    public UUID getUuid() {
        return uuid;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        requireMutable();
        this.name = name;
    }

    public PlayerAttribute<Boolean> getOnline() { return online; }
    public PlayerAttribute<Integer> getPing() { return ping; }
    public PlayerAttribute<Boolean> getOp() { return op; }
    public PlayerAttribute<BanInfo> getBan() { return ban; }
    public PlayerAttribute<String> getIp() { return ip; }
    public PlayerAttribute<Long> getLastSeen() { return lastSeen; }

    public PlayerSnapshot.Presence presence() { return online.getValue() == null ? PlayerSnapshot.Presence.UNKNOWN : online.getValue() ? PlayerSnapshot.Presence.ONLINE : PlayerSnapshot.Presence.OFFLINE; }

    public boolean isOnline() { return online.getValue() != null && online.getValue(); }
    public int getPingValue() { return ping.getValue() == null ? -1 : ping.getValue(); }
    public boolean isOp() { return op.getValue() != null && op.getValue(); }
    public long getLastSeenValue() { return lastSeen.getValue() == null ? 0L : lastSeen.getValue(); }

    private <T> PlayerAttribute<T> resolve(PlayerAttribute<T> current, T newValue, String source, int priority) {
        if (priority >= current.getPriority() || source.equals(current.getSource())) {
            return priority == current.getPriority() && source.equals(current.getSource()) && Objects.equals(newValue, current.getValue())
                    ? current : new PlayerAttribute<>(newValue, source, priority);
        }
        return current;
    }

    public synchronized long onlineRevision() { return onlineRevision; }

    public synchronized boolean hasOnlineSource(String source) { return presence.containsKey(source); }

    public synchronized boolean onlineMatches(String source, boolean value) {
        Presence current = presence.get(source);
        return current != null && current.value().getValue() == value;
    }

    public synchronized void updateOnline(boolean value, String source, int priority) {
        requireMutable();
        Presence previous = presence.get(source);
        if (previous != null && previous.value().getPriority() == priority && previous.value().getValue() == value
                && (online == previous.value() || online.getPriority() > priority)) return;
        presence.put(source, new Presence(new PlayerAttribute<>(value, source, priority), ++onlineRevision));
        resolveOnline();
    }

    public synchronized void updateOnline(boolean value, String source, int priority, long expectedRevision) {
        requireMutable();
        if (onlineRevision == expectedRevision) updateOnline(value, source, priority);
    }

    public synchronized boolean releaseOnline(String source) {
        requireMutable();
        if (presence.remove(source) == null) return false;
        onlineRevision++;
        resolveOnline();
        return true;
    }

    private void resolveOnline() {
        Presence selected = null;
        for (Presence candidate : presence.values()) {
            if (selected == null || candidate.value().getPriority() > selected.value().getPriority()
                    || candidate.value().getPriority() == selected.value().getPriority() && candidate.order() > selected.order()) selected = candidate;
        }
        online = selected == null ? new PlayerAttribute<>(null, "default", -1) : selected.value();
    }

    public void updatePing(int value, String source, int priority) {
        requireMutable();
        this.ping = resolve(this.ping, value, source, priority);
    }

    public void updateOp(boolean value, String source, int priority) {
        requireMutable();
        this.op = resolve(this.op, value, source, priority);
    }

    public void updateBan(BanInfo value, String source, int priority) {
        requireMutable();
        this.ban = resolve(this.ban, value, source, priority);
    }

    public void updateIp(String value, String source, int priority) {
        requireMutable();
        this.ip = resolve(this.ip, value, source, priority);
    }

    public void updateLastSeen(long value, String source, int priority) {
        requireMutable();
        this.lastSeen = resolve(this.lastSeen, value, source, priority);
    }
}
