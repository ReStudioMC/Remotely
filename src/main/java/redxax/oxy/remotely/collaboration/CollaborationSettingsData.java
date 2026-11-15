package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.CollaborationWire;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.backup.BackupInfo;
import restudio.rebase.java.JvmProcessorCount;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class CollaborationSettingsData {
    public static final Set<String> KEYS = Set.of("jvmArgs", "javaPath", "local.lifecycle.mode", "local.restart.on_crash",
            "local.restart.delay_seconds", "local.restart.max_attempts", "backup.auto.enabled", "backup.auto.allowRunning",
            "backup.auto.intervalMinutes", "backup.auto.retentionDays", "discordRpc.enabledMode", "discordRpc.detailsOverride", "discordRpc.stateOverride", "playerdata.refresh.intervalMs", "reproxy.autoStart");

    private CollaborationSettingsData() { }

    public static boolean launchChanged(JsonObject before, JsonObject after) {
        for (String key : List.of("version", "software", "build", "loader", "loaderVersion")) if (!Objects.equals(before.get(key), after.get(key))) return true;
        JsonObject previous = before.getAsJsonObject("settings");
        JsonObject current = after.getAsJsonObject("settings");
        return !JvmProcessorCount.withValue(previous.has("jvmArgs") ? CollaborationWire.string(previous, "jvmArgs") : null, 0)
                .equals(JvmProcessorCount.withValue(current.has("jvmArgs") ? CollaborationWire.string(current, "jvmArgs") : null, 0))
                || !Objects.equals(previous.get("javaPath"), current.get("javaPath"));
    }

    public static JsonObject values(RemoteServerConfigurationTarget target) {
        JsonObject result = new JsonObject();
        result.addProperty("name", target.name());
        result.addProperty("version", target.version());
        result.addProperty("software", target.software());
        result.addProperty("build", target.build());
        result.addProperty("loader", target.modLoader() == null ? "VANILLA" : target.modLoader().toString());
        result.addProperty("loaderVersion", target.modLoaderVersion());
        JsonObject settings = new JsonObject();
        target.settings().forEach((key, value) -> { if (KEYS.contains(key)) settings.addProperty(key, value); });
        result.add("settings", settings);
        return result;
    }

    public static void apply(RemoteServerConfigurationTarget target, JsonObject values) {
        target.name(CollaborationWire.string(values, "name"));
        target.versionValue(CollaborationWire.string(values, "version"));
        target.softwareValue(CollaborationWire.string(values, "software"));
        target.buildValue(CollaborationWire.string(values, "build"));
        target.modLoader(CollaborationWire.string(values, "loader"));
        target.modLoaderVersion(CollaborationWire.string(values, "loaderVersion"));
        if (!values.has("settings") || !values.get("settings").isJsonObject()) throw new IllegalArgumentException("Shared Settings Are Invalid");
        values.getAsJsonObject("settings").entrySet().forEach(entry -> {
            if (!KEYS.contains(entry.getKey()) || !entry.getValue().isJsonPrimitive()) throw new IllegalArgumentException("Shared Setting Is Invalid");
            target.setSetting(entry.getKey(), entry.getValue().getAsString());
        });
    }

    public static JsonObject backup(BackupInfo value) {
        JsonObject result = new JsonObject();
        result.addProperty("id", value.getBackupId());
        result.addProperty("name", value.getInstanceName());
        result.addProperty("description", value.getDescription());
        result.addProperty("created", Long.toString(value.getCreationTimestamp()));
        result.addProperty("expires", Long.toString(value.getExpiryTimestamp()));
        JsonArray files = new JsonArray();
        if (value.getBackedUpFiles() != null) {
            value.getBackedUpFiles().stream().limit(8).forEach(file -> files.add(file.length() > 256 ? file.substring(0, 253) + "..." : file));
            if (value.getBackedUpFiles().size() > 8) files.add("+" + (value.getBackedUpFiles().size() - 8) + " Files");
        }
        result.add("files", files);
        return result;
    }

    public static BackupInfo backup(String server, JsonObject value) {
        return new BackupInfo(CollaborationWire.string(value, "id"), server, CollaborationWire.string(value, "name"),
                value.has("description") && !value.get("description").isJsonNull() ? value.get("description").getAsString() : "",
                Long.parseLong(CollaborationWire.string(value, "created")), Long.parseLong(CollaborationWire.string(value, "expires")),
                "", strings(value.getAsJsonArray("files")), "COLLABORATION");
    }

    public static List<String> strings(JsonArray values) {
        if (values == null || values.size() > 512) throw new IllegalArgumentException("Shared List Is Invalid");
        List<String> result = new ArrayList<>();
        for (JsonElement value : values) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Shared List Is Invalid");
            result.add(value.getAsString());
        }
        return List.copyOf(result);
    }
}
