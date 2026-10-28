package redxax.oxy.remotely.data.flow;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class ReSyncSubscriptions implements AutoCloseable {
    public enum Resource { CONTROL_CHANNEL, CHANNEL, PLAYER_ROSTER, PLAYER_DETAIL, PLAYER_VISUALS, PLAYER_HISTORY, MAP_LOCATIONS, MAP_TERRAIN, SERVER_SETTINGS }

    public record Key(Resource resource, String id) {
        public Key {
            Objects.requireNonNull(resource);
            Objects.requireNonNull(id);
        }
    }

    private final Map<Key, Entry> entries = new LinkedHashMap<>();
    private int generation = -1;
    private int retiredGeneration = -1;
    private boolean connected;
    private boolean closed;

    public synchronized AutoCloseable acquire(Key key, Runnable activate, Runnable deactivate) {
        if (closed) return () -> {};
        Entry entry = entries.get(key);
        if (entry == null) {
            entry = new Entry(Objects.requireNonNull(activate), Objects.requireNonNull(deactivate));
            entries.put(key, entry);
        }
        entry.users++;
        try {
            if (connected && !entry.active) activate(entry);
        } catch (RuntimeException | Error failure) {
            if (--entry.users == 0) entries.remove(key);
            throw failure;
        }
        Entry owner = entry;
        return new AutoCloseable() {
            private boolean released;

            @Override
            public void close() {
                synchronized (ReSyncSubscriptions.this) {
                    if (released) return;
                    released = true;
                    if (entries.get(key) != owner || --owner.users > 0) return;
                    entries.remove(key);
                    if (owner.active && connected) {
                        owner.active = false;
                        owner.deactivate.run();
                    }
                }
            }
        };
    }

    public synchronized void connected(int generation) {
        if (closed || generation <= retiredGeneration || generation < this.generation || connected && this.generation == generation) return;
        this.generation = generation;
        connected = true;
        for (Entry entry : List.copyOf(entries.values())) entry.active = false;
        for (Map.Entry<Key, Entry> item : List.copyOf(entries.entrySet())) {
            if (item.getKey().resource() == Resource.CONTROL_CHANNEL) activate(item.getValue());
        }
        for (Entry entry : List.copyOf(entries.values())) if (!entry.active) activate(entry);
    }

    public synchronized void disconnected(int generation) {
        retiredGeneration = Math.max(retiredGeneration, generation);
        if (this.generation > retiredGeneration) return;
        connected = false;
        for (Entry entry : entries.values()) entry.active = false;
    }

    public synchronized int generation() {
        return connected && !closed ? generation : -1;
    }

    public synchronized void refresh(Key key) {
        if (!connected || closed) return;
        Entry entry = entries.get(key);
        if (entry != null) activate(entry);
    }

    private void activate(Entry entry) {
        entry.active = true;
        try {
            entry.activate.run();
        } catch (RuntimeException | Error failure) {
            entry.active = false;
            throw failure;
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        connected = false;
        entries.clear();
    }

    private static final class Entry {
        private final Runnable activate;
        private final Runnable deactivate;
        private int users;
        private boolean active;

        private Entry(Runnable activate, Runnable deactivate) {
            this.activate = activate;
            this.deactivate = deactivate;
        }
    }
}
