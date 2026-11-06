package redxax.oxy.remotely.hosted;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rescreen.util.JsonTreeParser;

import java.util.List;
import java.util.ArrayList;

final class HostedJson {
    private HostedJson() { }
    static JsonObject object(String text) {
        JsonElement value = JsonTreeParser.parse(text);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }
    static String string(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || !value.isJsonPrimitive() ? "" : value.getAsString();
    }
    static List<String> strings(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonArray()) return List.of();
        List<String> values = new ArrayList<>();
        for (JsonElement entry : value.getAsJsonArray()) if (entry != null && entry.isJsonPrimitive()) values.add(entry.getAsString());
        return values;
    }
    static List<JsonObject> objects(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonArray()) return List.of();
        List<JsonObject> values = new ArrayList<>();
        for (JsonElement entry : value.getAsJsonArray()) if (entry != null && entry.isJsonObject()) values.add(entry.getAsJsonObject());
        return values;
    }
    static void put(JsonObject object, String key, String value) { object.addProperty(key, value); }
}
