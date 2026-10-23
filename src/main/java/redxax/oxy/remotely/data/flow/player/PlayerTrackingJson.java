package redxax.oxy.remotely.data.flow.player;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class PlayerTrackingJson {
    public static PlayerTrackingUpdate read(JsonObject json) {
        List<PlayerDossier> dossiers = new ArrayList<>(); FlowJson.array(json, "dossiers").forEach(value -> { if (value.isJsonObject()) dossiers.add(dossier(value.getAsJsonObject())); });
        JsonObject encodedDossier = FlowJson.object(json, "dossier");
        return new PlayerTrackingUpdate(FlowJson.string(json, "type", ""), FlowJson.string(json, "reason", ""), FlowJson.string(json, "playerId", ""), encodedDossier == null ? null : dossier(encodedDossier), dossiers);
    }

    private static PlayerDossier dossier(JsonObject json) {
        JsonObject active = FlowJson.object(json, "activeSession"); List<PlayerSessionRecord> sessions = new ArrayList<>(); FlowJson.array(json, "sessions").forEach(value -> { if (value.isJsonObject()) sessions.add(session(value.getAsJsonObject())); });
        List<PlayerEventRecord> events = new ArrayList<>(); FlowJson.array(json, "recentEvents").forEach(value -> { if (value.isJsonObject()) events.add(event(value.getAsJsonObject())); });
        Map<String, PlayerFacetState> facets = new LinkedHashMap<>(); JsonObject encodedFacets = FlowJson.object(json, "facets"); if (encodedFacets != null) encodedFacets.entrySet().forEach(entry -> { if (entry.getValue().isJsonObject()) facets.put(entry.getKey(), facet(entry.getValue().getAsJsonObject())); });
        return new PlayerDossier(FlowJson.string(json, "playerId", ""), FlowJson.string(json, "playerName", ""), FlowJson.bool(json, "online", false), FlowJson.longValue(json, "firstSeenAt", 0), FlowJson.longValue(json, "lastSeenAt", 0), FlowJson.longValue(json, "totalPlayTimeMs", 0), active == null ? null : session(active), sessions, events, facets);
    }

    private static PlayerSessionRecord session(JsonObject json) { return new PlayerSessionRecord(FlowJson.string(json, "sessionId", ""), FlowJson.string(json, "source", ""), FlowJson.longValue(json, "startedAt", 0), FlowJson.longValue(json, "endedAt", 0), FlowJson.longValue(json, "durationMs", 0)); }
    private static PlayerEventRecord event(JsonObject json) { return new PlayerEventRecord(FlowJson.string(json, "eventId", ""), FlowJson.longValue(json, "timestamp", 0), FlowJson.string(json, "moduleId", ""), FlowJson.string(json, "category", ""), FlowJson.string(json, "type", ""), map(json.get("data"))); }
    private static PlayerFacetState facet(JsonObject json) { JsonObject metadata = FlowJson.object(json, "metadata"); return new PlayerFacetState(FlowJson.string(json, "facetId", ""), FlowJson.string(json, "moduleId", ""), FlowJson.longValue(json, "updatedAt", 0), metadata == null ? null : new PlayerFacetMetadata(FlowJson.string(metadata, "title", ""), FlowJson.string(metadata, "tabName", ""), FlowJson.integer(metadata, "priority", 0), FlowJson.bool(metadata, "tab", false)), map(json.get("data"))); }
    private static Map<String, Object> map(JsonElement value) {
        return readData(value);
    }

    public static Map<String, Object> readData(JsonElement value) {
        if (value == null || !value.isJsonObject()) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        value.getAsJsonObject().entrySet().forEach(entry -> {
            JsonElement item = entry.getValue();
            boolean revision = "inventoryRevision".equals(entry.getKey()) || "stateRevision".equals(entry.getKey());
            if (revision) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("Invalid Player Revision");
                result.put(entry.getKey(), exactRevision(item.getAsBigDecimal()));
            } else result.put(entry.getKey(), FlowJson.value(item));
        });
        return result;
    }

    public static long revision(Map<String, Object> data, String key, long fallback) {
        if (!data.containsKey(key)) return fallback;
        if (!(data.get(key) instanceof Number number)) throw new IllegalArgumentException("Invalid Player Revision");
        if (number instanceof Long || number instanceof Integer || number instanceof Short || number instanceof Byte) {
            long value = number.longValue();
            if (value < 0) throw new IllegalArgumentException("Invalid Player Revision");
            return value;
        }
        try {
            return exactRevision(new BigDecimal(number.toString()));
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("Invalid Player Revision", failure);
        }
    }

    private static long exactRevision(BigDecimal number) {
        try {
            long value = number.longValueExact();
            if (value < 0) throw new IllegalArgumentException("Invalid Player Revision");
            return value;
        } catch (ArithmeticException failure) {
            throw new IllegalArgumentException("Invalid Player Revision", failure);
        }
    }

    private PlayerTrackingJson() {
    }
}
