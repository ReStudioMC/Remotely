package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.settings.MinecraftPropertySettings;
import restudio.rescreen.platform.Async;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class MinecraftProperties {
    private static final int LIMIT = 1024 * 1024;
    private static final int CHUNK = 24576;
    private final ServerFiles files;
    private final RemotePath root;
    private volatile Resident resident;

    private record Resident(String revision, MinecraftPropertyDocument document) {
        JsonObject snapshot() {
            JsonObject result = new JsonObject();
            result.addProperty("revision", revision);
            JsonObject fields = new JsonObject();
            JsonObject additional = new JsonObject();
            document.values().forEach((key, value) -> {
                JsonObject target = MinecraftPropertySettings.defaults().containsKey(key) ? fields : additional;
                target.addProperty(key, value);
            });
            result.add("values", fields);
            if (!additional.isEmpty()) result.add("additionalValues", additional);
            return result;
        }
    }

    MinecraftProperties(ServerFiles files, Path root) {
        this.files = files;
        this.root = RemotePath.of(root.toString());
    }

    Async<JsonObject> read(ExecutionAdmission proof) {
        return current(proof).thenApply(state -> {
            proof.check();
            return state.snapshot();
        });
    }

    Async<JsonObject> save(JsonObject input, ExecutionAdmission proof) {
        try {
            if (!MinecraftPropertySettings.SAVE.equals(proof.stamp().action())) throw new SecurityException("Server Properties Editing Is Unavailable");
            if (!input.keySet().equals(Set.of("revision", "changes")) || !input.get("changes").isJsonObject()) {
                throw new IllegalArgumentException("Invalid Server Properties Update");
            }
            String revision = string(input.get("revision"));
            Map<String, String> changes = new LinkedHashMap<>();
            input.getAsJsonObject("changes").asMap().forEach((key, value) -> changes.put(key, MinecraftPropertySettings.normalize(key, string(value))));
            return current(proof).thenCompose(state -> {
                proof.check();
                if (!state.revision().equals(revision)) throw new IllegalStateException("Server Properties Changed. Reopen Settings");
                if (!state.document().values().keySet().containsAll(changes.keySet())) throw new IllegalArgumentException("Minecraft Setting Is Unavailable On This Server");
                changes.entrySet().removeIf(entry -> entry.getValue().equals(state.document().values().get(entry.getKey())));
                if (changes.isEmpty()) return Async.completed(state.snapshot());
                MinecraftPropertyDocument replacement = state.document().edit(changes);
                byte[] bytes = replacement.bytes();
                if (bytes.length > LIMIT) throw new IllegalArgumentException("Server Properties File Is Too Large");
                JsonObject args = path();
                args.addProperty("identity", revision);
                return files.properties(root, "replace", args, proof, bytes).thenApply(result -> {
                    proof.check();
                    Resident updated = new Resident(result.get("identity").getAsString(), replacement);
                    resident = updated;
                    return updated.snapshot();
                });
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<Resident> current(ExecutionAdmission proof) {
        JsonObject args = path();
        args.addProperty("allowMissing", false);
        return files.properties(root, "resolve", args, proof, null).thenCompose(resolved -> {
            proof.check();
            if (resolved.get("directory").getAsBoolean()) throw new IllegalStateException("Server Properties File Is Unavailable");
            String revision = resolved.get("identity").getAsString();
            Resident known = resident;
            if (known != null && known.revision().equals(revision)) return Async.completed(known);
            return readChunk(proof, revision, new ByteArrayOutputStream());
        });
    }

    private Async<Resident> readChunk(ExecutionAdmission proof, String revision, ByteArrayOutputStream out) {
        JsonObject args = path();
        args.addProperty("identity", revision);
        args.addProperty("offset", Integer.toString(out.size()));
        args.addProperty("maxBytes", Math.min(CHUNK, LIMIT - out.size()));
        return files.properties(root, "read", args, proof, null).thenCompose(part -> {
            proof.check();
            out.writeBytes(Base64.getDecoder().decode(part.get("content").getAsString()));
            if (!part.get("finalChunk").getAsBoolean()) {
                if (out.size() >= LIMIT) throw new IllegalArgumentException("Server Properties File Is Too Large");
                return readChunk(proof, revision, out);
            }
            Resident loaded = new Resident(revision, MinecraftPropertyDocument.parse(out.toByteArray()));
            resident = loaded;
            return Async.completed(loaded);
        });
    }

    private static JsonObject path() {
        JsonObject args = new JsonObject();
        args.addProperty("path", "/server.properties");
        return args;
    }

    private static String string(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Invalid Server Property");
        return value.getAsString();
    }
}
