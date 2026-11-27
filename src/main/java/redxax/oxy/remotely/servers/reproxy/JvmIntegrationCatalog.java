package redxax.oxy.remotely.servers.reproxy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rebase.util.Executors;
import restudio.rescreen.util.JsonTreeParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

public final class JvmIntegrationCatalog {
    private static final int MAX_BYTES = 256 * 1024;
    private static final Map<String, List<String>> LEGACY_RELOADS = Map.of(
            "voicechat", List.of(), "geyser", List.of("geyser reload"), "dynmap", List.of(),
            "squaremap", List.of("map reload"), "bluemap", List.of("bluemap reload"), "plasmovoice", List.of("vreload"));
    private static CompletableFuture<Void> ready;

    record Update(String catalog, boolean replaceFile) { }

    private JvmIntegrationCatalog() {
    }

    public static Path path() {
        return DesktopRemotelyPaths.dataDir(DesktopRemotelyPaths.appDir()).resolve("reproxy/integrations.json");
    }

    public static synchronized Async<Void> initialize() {
        if (ready == null) ready = CompletableFuture.runAsync(JvmIntegrationCatalog::load, Executors.IO);
        Async<Void> result = Async.pending();
        ready.whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return result;
    }

    private static void load() {
        String defaults;
        try {
            defaults = bundled("integrations.json");
        } catch (IOException failure) {
            throw new IllegalStateException("Could Not Load Plugin Integration Defaults", failure);
        }
        Path file = path();
        try {
            Files.createDirectories(file.getParent());
            if (!Files.exists(file)) {
                try {
                    Files.writeString(file, defaults, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                } catch (FileAlreadyExistsException ignored) {
                }
            }
            String source = read(file);
            if (source.equals(defaults)) {
                ReProxyIntegrations.load(source);
                return;
            }
            Update update = update(source, defaults, bundled("integrations-v1.json"), bundled("integrations-v2.json"));
            if (update.replaceFile()) {
                Path temporary = Files.createTempFile(file.getParent(), "integrations-", ".json");
                try {
                    Files.writeString(temporary, update.catalog(), StandardCharsets.UTF_8);
                    String latest = read(file);
                    if (latest.equals(source)) {
                        try { Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
                        catch (AtomicMoveNotSupportedException failure) { Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING); }
                        source = update.catalog();
                    } else source = latest;
                } finally { Files.deleteIfExists(temporary); }
            } else if (!source.equals(update.catalog())) {
                try {
                    ReProxyIntegrations.load(update.catalog());
                    return;
                } catch (IllegalArgumentException conflict) {
                    ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.resource(file.toString(), "Plugin Integrations"))
                            .component(JvmIntegrationCatalog.class).warn("Bundled Plugin Updates Conflict With The Saved Catalog", conflict);
                }
            }
            ReProxyIntegrations.load(source);
        } catch (IOException | RuntimeException failure) {
            ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.resource(file.toString(), "Plugin Integrations"))
                    .component(JvmIntegrationCatalog.class).warn("Could Not Load Plugin Integrations. Using Bundled Defaults; The Custom File Was Preserved", failure);
            ReProxyIntegrations.load(defaults);
        }
    }

    private static String bundled(String file) throws IOException {
        try (InputStream input = JvmIntegrationCatalog.class.getResourceAsStream("/assets/remotely/reproxy/" + file)) {
            if (input == null) throw new IOException("Plugin Integration Catalog Is Missing");
            return read(input);
        }
    }

    private static String read(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return read(input);
        }
    }

    private static String read(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IOException("Plugin Integration Catalog Is Too Large");
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static Update update(String source, String defaults, String first, String second) {
        JsonObject saved = JsonTreeParser.parse(source).getAsJsonObject();
        JsonObject current = JsonTreeParser.parse(defaults).getAsJsonObject();
        if (current.equals(saved) || !current.get("version").equals(saved.get("version"))) return new Update(source, false);
        JsonObject legacy = JsonTreeParser.parse(first).getAsJsonObject();
        JsonObject previous = JsonTreeParser.parse(second).getAsJsonObject();
        JsonObject withReloads = legacy.deepCopy();

        for (JsonElement value : withReloads.getAsJsonArray("integrations")) {
            JsonObject integration = value.getAsJsonObject();
            List<String> commands = LEGACY_RELOADS.get(integration.get("id").getAsString());
            if (commands == null) continue;
            JsonArray reloads = new JsonArray();
            commands.forEach(reloads::add);
            integration.add("reloadCommands", reloads);
        }
        if (saved.equals(legacy) || saved.equals(withReloads) || saved.equals(previous)) return new Update(defaults, true);

        Set<JsonElement> known = new HashSet<>();
        for (JsonObject baseline : List.of(legacy, withReloads, previous)) baseline.getAsJsonArray("integrations").forEach(known::add);
        Map<String, JsonObject> bundled = new HashMap<>();
        for (JsonElement value : current.getAsJsonArray("integrations")) {
            JsonObject integration = value.getAsJsonObject();
            bundled.put(integration.get("id").getAsString(), integration);
        }
        JsonArray integrations = saved.getAsJsonArray("integrations");
        boolean changed = false;
        for (int index = 0; index < integrations.size(); index++) {
            JsonElement value = integrations.get(index);
            if (!known.contains(value)) continue;
            JsonObject next = bundled.get(value.getAsJsonObject().get("id").getAsString());
            if (next == null || next.equals(value)) continue;
            integrations.set(index, next);
            changed = true;
        }
        return new Update(changed ? JsonTreeParser.write(saved) : source, false);
    }

}
