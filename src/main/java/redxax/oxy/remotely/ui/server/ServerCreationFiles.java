package redxax.oxy.remotely.ui.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.network.config.PropertiesConfigurationAdapter;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class ServerCreationFiles {
    private ServerCreationFiles() {
    }

    static Map<String, String> initialFiles(ServerConfigurationTarget target, ServerSettingsDataController settings,
                                            String playerId, String playerName) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(settings, "settings");
        Map<String, String> files = new LinkedHashMap<>(settings.changedFileContents());
        files.put("server.properties", serverProperties(files.get("server.properties"), target.properties()));
        String operators = operatorFile(target, playerId, playerName);
        if (operators != null) files.put("ops.json", operators);
        return files;
    }

    static String serverProperties(String changed, Map<String, String> values) {
        return serverProperties(changed, values, false);
    }

    public static Map<String, String> controllerFiles(ServerConfigurationTarget target, ServerSettingsDataController settings,
                                                 String playerId, String playerName) {
        Map<String, String> values = target.properties();
        Map<String, String> files = new LinkedHashMap<>(settings.changedFileContents());
        files.put("server.properties", serverProperties(files.get("server.properties"), values, true));
        String operators = operatorFile(target, playerId, playerName);
        if (operators != null) files.put("ops.json", operators);
        if (values.containsKey("eula")) files.putIfAbsent("eula.txt", "eula=" + Boolean.parseBoolean(values.get("eula")) + "\n");
        return Map.copyOf(files);
    }

    private static String serverProperties(String changed, Map<String, String> values, boolean local) {
        PropertiesConfigurationAdapter adapter = new PropertiesConfigurationAdapter();
        String content = adapter.remove(changed == null ? "" : changed, "op-me");
        if (!local) content = adapter.remove(content, "server-port");
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = Objects.requireNonNull(entry.getKey(), "Server Property Name Is Required");
            if ("op-me".equals(key) || !local && "server-port".equals(key)) continue;
            String value = escape(Objects.requireNonNull(entry.getValue(), "Server Property Value Is Required"), false, local);
            content = adapter.apply(content, adapter.contains(content, key) ? key : escape(key, true, local), value);
        }
        if (!adapter.contains(content, "white-list")) content = adapter.apply(content, "white-list", "false");
        return content;
    }

    private static String escape(String value, boolean key, boolean local) {
        StringBuilder encoded = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '\\' -> encoded.append("\\\\");
                case '\n' -> encoded.append("\\n");
                case '\r' -> encoded.append("\\r");
                case '\t' -> encoded.append("\\t");
                case '\f' -> encoded.append("\\f");
                case ' ', '=', ':', '#', '!' -> {
                    if (key || index == 0) encoded.append('\\');
                    encoded.append(character);
                }
                default -> {
                    if (local && character > 127) encoded.append(String.format("\\u%04x", (int) character));
                    else encoded.append(character);
                }
            }
        }
        return encoded.toString();
    }

    static String operatorFile(ServerConfigurationTarget target, String playerId, String playerName) {
        if (!Boolean.parseBoolean(target.properties().getOrDefault("op-me", "false"))) return null;
        if (playerId == null || playerId.isBlank() || playerName == null || playerName.isBlank()) return null;
        JsonObject operator = new JsonObject();
        operator.addProperty("uuid", playerId);
        operator.addProperty("name", playerName);
        operator.addProperty("level", 4);
        operator.addProperty("bypassesPlayerLimit", false);
        JsonArray operators = new JsonArray();
        operators.add(operator);
        return operators.toString();
    }
}
