package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.resource.ResourceType;
import restudio.rescreen.logging.LogRedaction;
import restudio.rescreen.platform.Async;

import java.util.Locale;
import java.util.function.BiFunction;

final class DirectServerReads {
    private static final int DEFAULT_LIMIT = 25;

    private DirectServerReads() {
    }

    static Async<JsonObject> players(JsonObject args, BiFunction<String, JsonObject, Async<JsonObject>> read) {
        int limit = integer(args, "limit", 100);
        return read.apply("controller.players.snapshot", new JsonObject()).thenApply(reply -> {
            if (!succeeded(reply)) return reply;
            JsonObject snapshot = data(reply);
            JsonObject availability = snapshot.getAsJsonObject("availability");
            String state = AgentMcpEndpoint.string(availability, "status");
            long now = System.currentTimeMillis();
            if (!("AVAILABLE".equals(state) || "STOPPED".equals(state))
                    || text(snapshot, "owner").isBlank() || text(snapshot, "epoch").isBlank()
                    || snapshot.get("capturedAt").getAsLong() > now || snapshot.get("freshUntil").getAsLong() < now) {
                String reason = AgentMcpEndpoint.optionalString(availability, "reason");
                return failure("UNAVAILABLE", reason == null || reason.isBlank() ? "The Player Roster Is Stale Or Unavailable" : reason);
            }
            JsonArray players = new JsonArray();
            int online = 0;
            for (JsonElement element : snapshot.getAsJsonArray("players")) {
                JsonObject row = element.getAsJsonObject();
                if (!"ONLINE".equals(row.get("presence").getAsString())) continue;
                online++;
                if (players.size() >= limit) continue;
                String name = row.get("name").getAsString();
                players.add(name.isBlank() ? row.get("uuid") : new JsonPrimitive(name));
            }
            JsonObject result = new JsonObject();
            result.add("players", players);
            if (flag(snapshot, "complete")) result.addProperty("onlineCount", online);
            else result.addProperty("partial", true);
            if (online > players.size()) result.addProperty("truncated", true);
            return success(result);
        });
    }

    static Async<JsonObject> console(JsonObject args, BiFunction<String, JsonObject, Async<JsonObject>> read) {
        long from = sequence(args, "from", 1);
        long to = sequence(args, "to", Long.MAX_VALUE);
        if (to < from) throw new IllegalArgumentException("Console To Must Be At Or After From");
        int limit = integer(args, "limit", DEFAULT_LIMIT);
        int events = (int) Math.min(limit, to - from + 1);
        String epoch = AgentMcpEndpoint.optionalString(args, "epoch");
        String generation = AgentMcpEndpoint.optionalString(args, "generation");
        if ((epoch == null) != (generation == null)) throw new IllegalArgumentException("Supply Both Console Epoch And Generation To Continue");
        if (generation != null) ServerExecutionRequests.number(generation);
        return read.apply("controller.server-execution.scope", new JsonObject()).thenCompose(reply -> {
            if (!succeeded(reply)) return Async.completed(reply);
            JsonObject scope = data(reply);
            if (epoch != null && (!epoch.equals(AgentMcpEndpoint.string(scope, "epoch"))
                    || !generation.equals(AgentMcpEndpoint.string(scope, "generation")))) {
                return Async.completed(failure("CONFLICT", "The Server Process Changed. Start A New Console Read"));
            }
            JsonObject request = new JsonObject();
            request.add("scope", scope);
            request.addProperty("afterSequence", Long.toString(from - 1));
            request.addProperty("waitMillis", 0);
            request.addProperty("maxBytes", 32768);
            request.addProperty("maxEvents", events);
            return read.apply("controller.server-execution.output", request)
                    .thenApply(output -> consolePage(output, scope, from, to));
        });
    }

    private static JsonObject consolePage(JsonObject reply, JsonObject scope, long from, long to) {
        if (!succeeded(reply)) return reply;
        JsonObject page = data(reply);
        if (!scope.equals(page.get("scope"))) return failure("CONFLICT", "The Server Process Changed. Start A New Console Read");
        String generation = AgentMcpEndpoint.string(scope, "generation");
        long oldest = sequence(page, "oldestSequence", 0);
        JsonArray events = new JsonArray();
        for (JsonElement element : page.getAsJsonArray("events")) {
            JsonObject row = element.getAsJsonObject();
            long sequence = sequence(row, "sequence", 0);
            if (sequence < from || sequence > to || !generation.equals(AgentMcpEndpoint.string(row, "generation"))) continue;
            JsonObject event = new JsonObject();
            event.add("sequence", row.get("sequence"));
            event.addProperty("text", LogRedaction.block(row.get("text").getAsString()));
            events.add(event);
        }
        JsonObject result = new JsonObject();
        result.add("events", events);
        if (oldest > from) result.addProperty("oldestAvailable", Long.toString(oldest));
        if (flag(page, "truncated")) result.addProperty("truncated", true);
        if (flag(page, "textTruncated")) result.addProperty("textTruncated", true);
        long after = sequence(page, "resumeAfter", 0);
        if (flag(page, "hasMore") && after >= from && after < to) {
            result.addProperty("nextFrom", Long.toString(after + 1));
            result.add("epoch", scope.get("epoch"));
            result.add("generation", scope.get("generation"));
        }
        return success(result);
    }

    static Async<JsonObject> resources(JsonObject args, BiFunction<String, JsonObject, Async<JsonObject>> read) {
        int offset = integer(args, "offset", 0);
        int limit = integer(args, "limit", DEFAULT_LIMIT);
        String expected = AgentMcpEndpoint.optionalString(args, "revision");
        if (offset != 0 && (expected == null || expected.isBlank())) throw new IllegalArgumentException("Use The Returned Inventory Revision To Continue");
        String kind = AgentMcpEndpoint.optionalString(args, "type");
        ResourceType type = kind == null ? null : ResourceType.getTypeFromString(kind);
        if (kind != null && type == null) throw new IllegalArgumentException("The Resource Type Is Unknown");
        String query = AgentMcpEndpoint.optionalString(args, "query");
        String filter = query == null ? "" : query.toLowerCase(Locale.ROOT).strip();
        JsonObject request = new JsonObject();
        request.add("knownRevision", JsonNull.INSTANCE);
        request.addProperty("refresh", false);
        return read.apply("controller.content-v1.inventory", request).thenApply(reply -> {
            if (!succeeded(reply)) return reply;
            JsonObject inventory = data(reply);
            String revision = AgentMcpEndpoint.string(inventory, "revision");
            if (expected != null && !expected.equals(revision)) return failure("CONFLICT", "The Installed Inventory Changed. Start A New Resource Read");
            ResourcePage matching = new ResourcePage(offset, limit);
            collect(inventory.getAsJsonArray("resources"), type, filter, matching);
            if (offset > matching.count) return failure("INVALID", "The Resource Offset Exceeds The Filtered Inventory");
            JsonObject result = new JsonObject();
            result.add("resources", matching.rows);
            if (flag(inventory, "pending")) result.addProperty("pending", true);
            if (inventory.get("failures") instanceof JsonObject failures && !failures.isEmpty()) result.add("failures", failures);
            if (matching.more) {
                result.addProperty("nextOffset", offset + matching.rows.size());
                result.addProperty("revision", revision);
            }
            return success(result);
        });
    }

    private static void collect(JsonArray resources, ResourceType type, String filter, ResourcePage page) {
        for (JsonElement element : resources) {
            JsonObject source = element.getAsJsonObject();
            String name = text(source, "name");
            String file = text(source, "fileName");
            String id = text(source, "id");
            String kind = text(source, "type");
            if ((type == null || type.name().equals(kind)) && (contains(name, filter) || contains(file, filter) || contains(id, filter))
                    && page.count++ >= page.offset) {
                if (page.rows.size() == page.limit) {
                    page.more = true;
                    return;
                }
                JsonObject row = new JsonObject();
                row.addProperty("name", name.isBlank() ? file.isBlank() ? id : file : name);
                if (!id.isEmpty()) row.addProperty("id", id);
                if (!kind.isEmpty()) row.addProperty("type", kind);
                String version = text(source, "version");
                if (!version.isEmpty()) row.addProperty("version", version);
                if (new JsonPrimitive(false).equals(source.get("enabled"))) row.addProperty("enabled", false);
                page.rows.add(row);
            }
            if (source.get("children") instanceof JsonArray children) collect(children, type, filter, page);
            if (page.more) return;
        }
    }

    private static final class ResourcePage {
        private final int offset;
        private final int limit;
        private final JsonArray rows = new JsonArray();
        private int count;
        private boolean more;

        private ResourcePage(int offset, int limit) {
            this.offset = offset;
            this.limit = limit;
        }
    }

    private static boolean contains(String value, String filter) {
        return value.toLowerCase(Locale.ROOT).contains(filter);
    }

    private static String text(JsonObject value, String key) {
        String text = AgentMcpEndpoint.optionalString(value, key);
        return text == null ? "" : text;
    }

    private static boolean flag(JsonObject value, String key) {
        return new JsonPrimitive(true).equals(value.get(key));
    }

    private static int integer(JsonObject value, String key, int fallback) {
        return value.has(key) ? value.get(key).getAsInt() : fallback;
    }

    private static long sequence(JsonObject value, String key, long fallback) {
        String number = AgentMcpEndpoint.optionalString(value, key);
        if (number == null) return fallback;
        long parsed = ServerExecutionRequests.number(number);
        if (("from".equals(key) || "to".equals(key)) && parsed == 0) throw new IllegalArgumentException("Console Sequences Start At 1");
        return parsed;
    }

    private static JsonObject data(JsonObject reply) {
        return AgentMcpEndpoint.object(reply, "data", true);
    }

    private static boolean succeeded(JsonObject reply) {
        return "SUCCEEDED".equals(AgentMcpEndpoint.string(reply, "status"));
    }

    private static JsonObject success(JsonObject value) {
        JsonObject result = new JsonObject();
        result.addProperty("status", "SUCCEEDED");
        result.add("data", value);
        return result;
    }

    private static JsonObject failure(String status, String message) {
        JsonObject result = new JsonObject();
        result.addProperty("status", status);
        result.addProperty("message", message);
        return result;
    }
}
