package redxax.oxy.remotely.data.flow.player;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;

public class PlayerDossier {
    private String playerId;
    private String playerName;
    private boolean online;
    private long firstSeenAt;
    private long lastSeenAt;
    private long totalPlayTimeMs;
    private PlayerSessionRecord activeSession;
    private List<PlayerSessionRecord> sessions = List.of();
    private List<PlayerEventRecord> recentEvents = List.of();
    private Map<String, PlayerFacetState> facets = Map.of();

    public PlayerDossier() {
    }

    public PlayerDossier(String playerId, String playerName, boolean online, long firstSeenAt, long lastSeenAt, long totalPlayTimeMs,
                         PlayerSessionRecord activeSession, List<PlayerSessionRecord> sessions, List<PlayerEventRecord> recentEvents,
                         Map<String, PlayerFacetState> facets) {
        this.playerId = playerId; this.playerName = playerName; this.online = online; this.firstSeenAt = firstSeenAt; this.lastSeenAt = lastSeenAt;
        this.totalPlayTimeMs = totalPlayTimeMs; this.activeSession = activeSession;
        this.sessions = freeze(sessions);
        this.recentEvents = freeze(recentEvents);
        this.facets = facets == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(facets));
    }

    private static <T> List<T> freeze(List<T> values) {
        return values == null ? List.of() : values instanceof ResidentList<?> ? values : new ResidentList<>(values);
    }

    private static final class ResidentList<T> extends AbstractList<T> implements RandomAccess {
        private final List<T> values;

        private ResidentList(List<T> source) { values = Collections.unmodifiableList(new ArrayList<>(source)); }
        @Override public T get(int index) { return values.get(index); }
        @Override public int size() { return values.size(); }
    }

    public String getPlayerId() {
        return playerId;
    }

    public String getPlayerName() {
        return playerName;
    }

    public boolean isOnline() {
        return online;
    }

    public long getFirstSeenAt() {
        return firstSeenAt;
    }

    public long getLastSeenAt() {
        return lastSeenAt;
    }

    public long getTotalPlayTimeMs() {
        return totalPlayTimeMs;
    }

    public PlayerSessionRecord getActiveSession() {
        return activeSession;
    }

    public List<PlayerSessionRecord> getSessions() {
        return sessions == null ? List.of() : sessions;
    }

    public List<PlayerEventRecord> getRecentEvents() {
        return recentEvents == null ? List.of() : recentEvents;
    }

    public Map<String, PlayerFacetState> getFacets() {
        return facets == null ? Map.of() : facets;
    }
}
