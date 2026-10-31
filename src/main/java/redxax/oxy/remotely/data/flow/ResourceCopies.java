package redxax.oxy.remotely.data.flow;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.ReSyncProjectMetadata;

import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class ResourceCopies {
    private static final Map<String, String> REFERENCES = Map.ofEntries(
        Map.entry("flowId", "flow"), Map.entry("flow_id", "flow"), Map.entry("functionId", "function"),
        Map.entry("function_id", "function"), Map.entry("guiId", "gui"), Map.entry("scoreboardId", "scoreboard"),
        Map.entry("tabId", "tab"), Map.entry("dialogId", "dialog"), Map.entry("contentId", "custom_content"),
        Map.entry("content_id", "custom_content"), Map.entry("npcId", "npc_definition"), Map.entry("lootTableId", "loot_table"));

    private ResourceCopies() {
    }

    public static JsonObject copy(JsonObject source, String type, String id, Map<String, String> identities) {
        return copy(source, type, id, "", identities);
    }

    public static JsonObject copy(JsonObject source, String type, String id, String serverId, Map<String, String> identities) {
        JsonObject copy = source.deepCopy();
        for (String field : List.of("assetId", "resourceType", "assetFormatVersion", "assetRevision", "assetHash", "assetMutationId",
            "resourceRevision", "resourceHash", "resourceMutationId", "revision", "mutationId")) {
            copy.remove(field);
        }
        rewrite(copy, serverId, identities, 0);
        copy.addProperty("id", id);
        return copy;
    }

    private static void rewrite(JsonElement value, String serverId, Map<String, String> identities, int depth) {
        if (depth > 64) {
            throw new IllegalArgumentException("Copied Resource Exceeds Maximum Depth");
        }
        if (value == null || value.isJsonNull()) {
            return;
        }
        if (value.isJsonArray()) {
            value.getAsJsonArray().forEach(child -> rewrite(child, serverId, identities, depth + 1));
            return;
        }
        if (!value.isJsonObject()) {
            return;
        }
        JsonObject object = value.getAsJsonObject();
        if (object.has("serverId") && object.has("type") && object.get("type").isJsonObject()) {
            JsonObject reference = object.getAsJsonObject("type");
            String type = text(reference, "localId");
            if (type.isBlank()) {
                type = text(reference, "id");
            }
            if (!serverId.isBlank() && identities.containsKey(ReSyncProjectMetadata.resourceKey(type, text(object, "id")))) {
                object.addProperty("serverId", serverId);
            }
            replace(object, "id", type, identities);
            if (object.has("key") && object.get("key").isJsonObject()) {
                replace(object.getAsJsonObject("key"), "id", type, identities);
            }
        }
        String nodeType = text(object, "type");
        if (nodeType.startsWith(FunctionReferenceAnalyzer.NODE_PREFIX)) {
            String id = nodeType.substring(FunctionReferenceAnalyzer.NODE_PREFIX.length());
            String replacement = identities.get(ReSyncProjectMetadata.resourceKey("function", id));
            if (replacement != null) {
                object.addProperty("type", FunctionReferenceAnalyzer.NODE_PREFIX + replacement);
            }
        }
        REFERENCES.forEach((field, type) -> replace(object, field, type, identities));
        for (Map.Entry<String, JsonElement> field : object.entrySet()) {
            rewrite(field.getValue(), serverId, identities, depth + 1);
        }
    }

    private static void replace(JsonObject object, String field, String type, Map<String, String> identities) {
        String value = text(object, field);
        String replacement = identities.get(ReSyncProjectMetadata.resourceKey(type.toLowerCase(Locale.ROOT), value));
        if (!value.isBlank() && replacement != null) {
            object.addProperty(field, replacement);
        }
    }

    private static String text(JsonObject object, String field) {
        JsonElement value = object.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }
}
