package redxax.oxy.remotely.agent.resync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.StringJoiner;

public final class ReSyncDiscoveryText {
    private ReSyncDiscoveryText() {
    }

    public static String format(String capabilityId, JsonElement data) {
        if (!(data instanceof JsonObject object)) return null;
        return switch (capabilityId) {
            case "resync.catalog.search" -> nodes(object);
            case "resync.resources.search" -> resources(object);
            default -> null;
        };
    }

    private static String nodes(JsonObject data) {
        if (!(data.get("definitions") instanceof JsonArray definitions)) return null;
        StringJoiner result = new StringJoiner("\n").setEmptyValue("No Nodes Found");
        for (JsonElement definition : definitions) {
            JsonObject row = definition.getAsJsonObject();
            String id = row.get("definition").getAsString();
            String name = oneLine(row.get("name").getAsString());
            result.add(name.isEmpty() || name.equals(id) ? id : name + " (" + id + ")");
        }
        String next = data.get("next").getAsString();
        if (!next.isEmpty()) result.add("Next: after=" + next);
        return result.toString();
    }

    private static String resources(JsonObject data) {
        if (!(data.get("resources") instanceof JsonArray resources)) return null;
        StringJoiner result = new StringJoiner("\n").setEmptyValue("No Resources Found");
        for (JsonElement resource : resources) {
            JsonObject row = resource.getAsJsonObject();
            String key = row.get("resourceKey").getAsString();
            String revision = row.get("revision").getAsString();
            boolean deleted = row.has("deleted") && row.get("deleted").getAsBoolean();
            result.add(key + " (revision " + revision + (deleted ? ", deleted)" : ")"));
        }
        String next = data.get("next").getAsString();
        if (!next.isEmpty()) result.add("Next: after=" + next + " viewRevision=" + data.get("viewRevision").getAsString());
        return result.toString();
    }

    private static String oneLine(String value) {
        return value.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]+", " ").strip();
    }
}
