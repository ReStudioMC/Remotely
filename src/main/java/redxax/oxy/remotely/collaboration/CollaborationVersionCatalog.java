package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonObject;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

final class CollaborationVersionCatalog implements VersionSettingsCatalog {
    private final Function<JsonObject, Async<JsonObject>> request;
    private final Map<String, Async<List<JsonObject>>> resident = new LinkedHashMap<>();

    CollaborationVersionCatalog(Function<JsonObject, Async<JsonObject>> request) { this.request = request; }

    private Async<List<JsonObject>> request(String catalog, String software, String version, String loader) {
        String key = catalog + ':' + software + ':' + version + ':' + loader;
        synchronized (resident) {
            Async<List<JsonObject>> existing = resident.get(key);
            if (existing != null) return existing;
            JsonObject arguments = new JsonObject();
            arguments.addProperty("catalog", catalog);
            arguments.addProperty("software", software);
            arguments.addProperty("version", version);
            arguments.addProperty("loader", loader);
            Async<List<JsonObject>> result = page(arguments, 0, new ArrayList<>());
            resident.put(key, result);
            result.whenComplete((ignored, failure) -> { if (failure != null) synchronized (resident) { resident.remove(key, result); } });
            return result;
        }
    }

    private Async<List<JsonObject>> page(JsonObject arguments, int offset, List<JsonObject> values) {
        arguments.addProperty("offset", offset);
        return request.apply(arguments).thenCompose(result -> {
            result.getAsJsonArray("items").forEach(value -> values.add(value.getAsJsonObject()));
            int next = result.get("next").getAsInt();
            if (next < 0) return Async.completed(List.copyOf(values));
            if (next <= offset || values.size() > 10000) return Async.failed(new IllegalArgumentException("Version Catalog Is Too Large"));
            return page(arguments, next, values);
        });
    }

    private static String text(JsonObject value, String name) { return value.has(name) && !value.get(name).isJsonNull() ? value.get(name).getAsString() : ""; }

    @Override public Async<List<GameVersion>> gameVersions() {
        return request("game", "", "", "").thenApply(values -> values.stream().map(value -> new GameVersion(text(value, "id"), text(value, "type"), text(value, "baseVersion"), text(value, "releaseTime"))).toList());
    }
    @Override public Async<List<ModLoaderVersion>> modLoaderVersions(ModLoader loader, String version) {
        return request("loader", "", version, loader.name()).thenApply(values -> values.stream().map(value -> new ModLoaderVersion(loader, text(value, "version"), text(value, "displayName"))).toList());
    }
    @Override public Async<Map<String, Software>> software() {
        return request("software", "", "", "").thenApply(values -> {
            Map<String, Software> result = new LinkedHashMap<>();
            values.forEach(value -> result.put(text(value, "key"), new Software(text(value, "type"), CollaborationSettingsData.strings(value.getAsJsonArray("categories")), CollaborationSettingsData.strings(value.getAsJsonArray("compatibility")))));
            return Map.copyOf(result);
        });
    }
    @Override public Async<Map<String, Version>> versions(String software) {
        return request("versions", software, "", "").thenApply(values -> {
            Map<String, Version> result = new LinkedHashMap<>();
            values.forEach(value -> result.put(text(value, "key"), new Version(text(value, "version"), value.get("supported").getAsBoolean(), value.get("builds").getAsInt(), text(value, "latestBuild"), text(value, "latestBuildDisplayName"), text(value, "created"))));
            return Map.copyOf(result);
        });
    }
    @Override public Async<List<Build>> builds(String software, String version) {
        return request("builds", software, version, "").thenApply(values -> values.stream().map(value -> new Build(text(value, "buildNumber"), text(value, "displayName"))).toList());
    }
}
