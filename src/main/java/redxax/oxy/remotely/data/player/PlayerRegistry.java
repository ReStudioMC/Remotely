package redxax.oxy.remotely.data.player;

import redxax.oxy.remotely.util.BrowserSafeState;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class PlayerRegistry {
    private final Map<UUID, UnifiedPlayer> players = BrowserSafeState.map();
    private volatile Page head;
    private volatile Snapshot resident = new Snapshot(null, List.of());

    private record Page(List<UnifiedPlayer> players, Page previous) { }
    private record Snapshot(Page stamp, List<UnifiedPlayer> players) { }

    public synchronized UnifiedPlayer getOrCreate(UUID uuid, String name) {
        UnifiedPlayer player = players.get(uuid);
        if (player != null) return player;
        player = new UnifiedPlayer(uuid, name);
        players.put(uuid, player);
        if (head == null || head.players().size() == 64) head = new Page(List.of(player), head);
        else {
            List<UnifiedPlayer> next = new ArrayList<>(head.players());
            next.add(player);
            head = new Page(List.copyOf(next), head.previous());
        }
        return player;
    }

    public UnifiedPlayer getOrCreate(UUID uuid) {
        return getOrCreate(uuid, null);
    }

    public UnifiedPlayer get(UUID uuid) {
        return players.get(uuid);
    }

    public List<UnifiedPlayer> getAll() {
        Page stamp = head;
        Snapshot current = resident;
        if (current.stamp() == stamp) return current.players();
        List<UnifiedPlayer> values = new ArrayList<>();
        for (Page page = stamp; page != null; page = page.previous()) values.addAll(page.players());
        Snapshot next = new Snapshot(stamp, List.copyOf(values));
        if (head == stamp) resident = next;
        return next.players();
    }

    public void cleanup() {

    }
}
