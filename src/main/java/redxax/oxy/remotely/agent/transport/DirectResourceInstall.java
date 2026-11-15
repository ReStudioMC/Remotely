package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.resource.ResourceType;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

final class DirectResourceInstall {
    private DirectResourceInstall() { }

    static Async<JsonObject> install(JsonObject args, BiFunction<String, JsonObject, Async<JsonObject>> read,
                                      BiFunction<String, JsonObject, Async<JsonObject>> write) {
        Async<JsonObject> prepared;
        try {
            prepared = prepare(args, read).exceptionally(SessionMcpBridge::directFailure);
        } catch (RuntimeException failure) {
            prepared = Async.completed(SessionMcpBridge.directFailure(failure));
        }
        return prepared.thenCompose(result -> result.has("status") ? Async.completed(preflight(result))
                : write.apply("controller.content-v1.install", result));
    }

    static Async<JsonObject> status(String requestId, String namespace, BiFunction<String, JsonObject, Async<JsonObject>> read) {
        JsonObject lookup = new JsonObject();
        lookup.addProperty("id", requestId);
        if (namespace != null) lookup.addProperty("namespace", namespace);
        return read.apply("controller.jobs.find-install", lookup).thenApply(reply -> {
            if (!succeeded(reply)) return reply;
            JsonObject receipt = AgentMcpEndpoint.object(reply, "data", true);
            String state = AgentMcpEndpoint.string(receipt, "state");
            String message = switch (state) {
                case "NOT_FOUND" -> "No Install Receipt For This Request In The Original Namespace";
                case "NOT_FOUND_IN_CURRENT_NAMESPACE" -> "No Install Receipt In The Current Namespace. The Original Namespace Is Unknown";
                case "EXPIRED" -> "The Original Install Receipt Is No Longer Available";
                default -> null;
            };
            if (message == null) return reply;
            JsonObject status = reply.deepCopy();
            status.addProperty("message", message);
            return status;
        });
    }

    private static Async<JsonObject> prepare(JsonObject args, BiFunction<String, JsonObject, Async<JsonObject>> read) {
        String name = AgentMcpEndpoint.optionalString(args, "name");
        String suppliedProject = AgentMcpEndpoint.optionalString(args, "projectId");
        if ((name == null) == (suppliedProject == null) || name != null && name.isBlank() || suppliedProject != null && suppliedProject.isBlank()) {
            return Async.completed(failure(AgentResult.Status.INVALID, "Supply Either The Exact Name Or The Project ID"));
        }
        String provider = AgentMcpEndpoint.optionalString(args, "provider");
        if (provider == null) provider = "Hangar";
        String kind = AgentMcpEndpoint.optionalString(args, "type");
        ResourceType type = kind == null ? ResourceType.PLUGIN : ResourceType.getTypeFromString(kind);
        if (type == null || type == ResourceType.WORLD || type == ResourceType.MODPACK) {
            return Async.completed(failure(AgentResult.Status.INVALID, "Choose An Installable Resource Type. Worlds And Modpacks Need Their Own Install Actions"));
        }
        String selectedProvider = provider;
        JsonObject lookup = new JsonObject();
        lookup.addProperty("provider", provider);
        lookup.addProperty("type", type.getModrinthProjectType());
        String tool;
        if (suppliedProject == null) {
            tool = "resources.search";
            lookup.addProperty("query", name.strip());
            lookup.addProperty("limit", 8);
            lookup.addProperty("resolveVersion", true);
        } else {
            tool = "resources.release";
            lookup.addProperty("projectId", suppliedProject);
        }
        JsonObject inventory = new JsonObject();
        inventory.add("knownRevision", JsonNull.INSTANCE);
        inventory.addProperty("refresh", false);
        inventory.addProperty("revisionOnly", true);
        Async<JsonObject> found = read.apply(tool, lookup);
        Async<JsonObject> revision = read.apply("controller.content-v1.inventory", inventory);
        return found.thenCompose(reply -> {
            if (!succeeded(reply)) return Async.completed(reply);
            JsonObject data = AgentMcpEndpoint.object(reply, "data", true);
            JsonObject match;
            String projectId;
            if (suppliedProject == null) {
                if (!(data.get("resources") instanceof JsonArray rows)) {
                    return Async.completed(failure(AgentResult.Status.FAILED, "The Marketplace Did Not Return A Resource List"));
                }
                List<JsonObject> matches = exactMatches(rows, name.strip());
                if (matches.size() != 1) return Async.completed(choose(matches, rows));
                match = matches.getFirst();
                projectId = AgentMcpEndpoint.string(match, "id");
            } else {
                match = data;
                projectId = suppliedProject;
            }
            String versionId = AgentMcpEndpoint.optionalString(match, "versionId");
            if (versionId == null || versionId.isBlank()) return Async.completed(failure(AgentResult.Status.UNAVAILABLE,
                    "The Exact Project Has No Resolved Compatible Release. Choose A Provider With A Compatible Release"));
            return revision.thenApply(current -> {
                if (!succeeded(current)) return current;
                JsonObject state = AgentMcpEndpoint.object(current, "data", true);
                String inventoryRevision = AgentMcpEndpoint.optionalString(state, "revision");
                if (inventoryRevision == null || inventoryRevision.isBlank() || new JsonPrimitive(true).equals(state.get("pending"))) {
                    return failure(AgentResult.Status.UNAVAILABLE, "The Installed Resource Inventory Is Still Loading. Retry After It Is Ready");
                }
                JsonObject selection = new JsonObject();
                selection.addProperty("provider", selectedProvider);
                selection.addProperty("projectId", projectId);
                selection.addProperty("versionId", versionId);
                selection.addProperty("type", type.name());
                JsonObject install = new JsonObject();
                install.addProperty("inventoryRevision", inventoryRevision);
                install.add("selection", selection);
                install.addProperty("allowIncompatible", false);
                return install;
            });
        });
    }

    private static List<JsonObject> exactMatches(JsonArray rows, String name) {
        List<JsonObject> matches = new ArrayList<>();
        for (JsonElement value : rows) {
            JsonObject row = value.getAsJsonObject();
            String id = AgentMcpEndpoint.string(row, "id");
            String title = AgentMcpEndpoint.optionalString(row, "title");
            if (name.equalsIgnoreCase(id) || name.equalsIgnoreCase(title)) matches.add(row);
        }
        return matches;
    }

    private static JsonObject choose(List<JsonObject> matches, JsonArray rows) {
        JsonObject reply = matches.isEmpty()
                ? failure(AgentResult.Status.UNAVAILABLE, "No Exact Project Match In Marketplace Search. Use The Exact Name Or Project ID")
                : failure(AgentResult.Status.CONFLICT, "Several Projects Match. Choose An Exact Project ID");
        JsonArray choices = new JsonArray();
        Iterable<? extends JsonElement> candidates = matches.isEmpty() ? rows : matches;
        for (JsonElement value : candidates) {
            JsonObject row = value.getAsJsonObject();
            JsonObject choice = new JsonObject();
            choice.add("id", row.get("id"));
            if (row.has("title")) choice.add("title", row.get("title"));
            choices.add(choice);
        }
        if (!choices.isEmpty()) {
            JsonObject data = new JsonObject();
            data.add("choices", choices);
            reply.add("data", data);
        }
        return reply;
    }

    private static boolean succeeded(JsonObject reply) {
        return "SUCCEEDED".equals(AgentMcpEndpoint.string(reply, "status"));
    }

    static JsonObject preflight(JsonObject reply) {
        JsonObject marked = reply.deepCopy();
        marked.addProperty("phase", "preflight");
        return marked;
    }

    private static JsonObject failure(AgentResult.Status status, String message) {
        JsonObject reply = new JsonObject();
        reply.addProperty("status", status.name());
        reply.addProperty("message", message);
        return reply;
    }
}
