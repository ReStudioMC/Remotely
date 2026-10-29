package redxax.oxy.remotely.agent.resync;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.rebase.agent.AgentAvailability;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentContribution;
import restudio.rebase.agent.AgentHandler;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentPack;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentSchema;
import restudio.rebase.agent.AgentTarget;
import restudio.rescreen.platform.Async;
import restudio.resync.flow.identity.ResourceKey;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.protocol.ProtocolBody;
import restudio.resync.flow.protocol.QaQuery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

public final class ReSyncQaAgentTools implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private final ReSyncAccess access;
    private final AgentContribution contribution;
    private volatile boolean closed;
    private int active;

    public ReSyncQaAgentTools(ReSyncAccess access) {
        this.access = Objects.requireNonNull(access, "ReSync access is required");
        List<AgentHandler> handlers = new ArrayList<>();
        for (Tool tool : Tool.values()) handlers.add(new Handler(tool));
        contribution = new AgentContribution(List.of(new AgentPack("resync.qa", "ReSync QA",
            "Inspect ReSync runtime state and explicitly test game actions with process-scoped receipts.", AgentPack.Policy.ENABLED)), handlers);
    }

    public AgentContribution contribution() { return contribution; }
    @Override public void close() { closed = true; }

    private enum Tool {
        OPERATIONS("resync.qa.operations", "Describe ReSync QA", "List existing QA operations, typed inputs, limits and effects. Supply operation to inspect one contract. Receipt retention lasts for this server process. Completed runs can contain failed node operations. Direct graph tests do not verify command registration or player interactions.", false),
        INSPECT("resync.qa.inspect", "Inspect ReSync Runtime", "Run a read-only QA inspection such as execution.discover, game.inspect, custom.inspect, npc.inspect or advancement.inspect. Discover the exact operation and typed input first. Returns the original run receipt. Use QA Poll with its exact runId and processId if pending.", false),
        RUN("resync.qa.run", "Run ReSync QA", "Execute an existing QA operation with its typed input. This can execute graphs, inject events or change game state. Discover its exact contract first. invocation.mutationId is the original QA run UUID and must be reused for recovery. Returns the original process-scoped receipt. Completed means execution ended, inspect node operationStatus and diagnostics for failures.", true),
        POLL("resync.qa.poll", "Read ReSync QA Run", "Read the original QA run using its exact runId and processId. Large results return resultDeferred and a bounded page. Follow entry pointers with pointer, offset and limit to inspect exact nested outputs. Never replace the run identity after an ambiguous response. Receipts live only for that server process. Resource mutations retain their separate durable receipts.", false),
        TEST("resync.qa.test", "Test ReSync Resource", "Execute the current committed Flow, Function or Command with an online player. The server gathers revision, checksum and a unique event entry. Uses invocation.mutationId as the original QA run UUID. Game actions can occur. This tests graph execution, not command registration or a player's end-to-end interaction. Poll the original receipt and inspect operation failures.", true);

        private final String id;
        private final String title;
        private final String summary;
        private final boolean executes;
        Tool(String id, String title, String summary, boolean executes) { this.id = id; this.title = title; this.summary = summary; this.executes = executes; }
    }

    private final class Handler implements AgentHandler {
        private final Tool tool;
        private final AgentCapability capability;
        private Handler(Tool tool) {
            this.tool = tool;
            capability = new AgentCapability(tool.id, "1", "resync.qa", tool.title, tool.summary,
                Set.of("resync", "qa", "test", "runtime", "players", "inventory", "npc", "advancement", "graph", "receipt"), Set.of("server"),
                tool.executes ? AgentCapability.Effect.EXECUTE : AgentCapability.Effect.READ,
                tool.executes ? AgentCapability.Risk.MODERATE : AgentCapability.Risk.LOW,
                tool.executes ? Set.of("resync.read", "resync.qa.execute") : Set.of("resync.read", "resync.qa.read"), "resync.qa",
                input(tool), output(), tool.executes ? AgentCapability.Idempotency.REQUIRED : AgentCapability.Idempotency.READ_ONLY,
                AgentCapability.Revision.NONE, false, false, Set.of(AgentContext.Runtime.DESKTOP, AgentContext.Runtime.BROWSER, AgentContext.Runtime.HOSTED));
        }
        @Override public AgentCapability capability() { return capability; }
        @Override public AgentAvailability availability(AgentContext context, AgentTarget target) {
            if (closed || target == null || !target.equals(context.target(target.id()))) return AgentAvailability.unavailable("Select a ReSync server");
            String reason = access.unavailableReason(target.id());
            if (!reason.isEmpty()) return AgentAvailability.unavailable(reason);
            ReSyncFlowClient client = access.current(target.id());
            return client != null && client.isConnectedState() && !client.qaAvailable()
                ? AgentAvailability.unavailable("This ReSync server needs typed QA support") : AgentAvailability.ready();
        }
        @Override public void validate(AgentContext context, AgentTarget target, AgentInvocation invocation) {
            capability.inputSchema().validate(invocation.arguments());
            if (target == null || !target.equals(context.target(target.id())) || !target.id().equals(invocation.targetId())) throw new IllegalArgumentException("Select the current ReSync target");
            if (tool.executes && !UUID.fromString(invocation.mutationId()).toString().equals(invocation.mutationId())) throw new IllegalArgumentException("Use a canonical UUID for invocation.mutationId");
        }
        @Override public Async<AgentResult> invoke(AgentContext context, AgentTarget target, AgentInvocation invocation) {
            QaQuery query;
            try { validate(context, target, invocation); query = query(tool, invocation); }
            catch (RuntimeException invalid) { return Async.completed(AgentResult.failure(AgentResult.Status.INVALID, message(invalid))); }
            synchronized (ReSyncQaAgentTools.this) {
                if (closed || active >= 8) return Async.completed(AgentResult.failure(AgentResult.Status.UNAVAILABLE, "QA request capacity is full"));
                active++;
            }
            Async<AgentResult> result;
            try {
                result = access.acquire(target.id(), context.authority()::current).thenCompose(client -> {
                    if (client == null || !client.qaAvailable()) return Async.completed(AgentResult.failure(AgentResult.Status.UNAVAILABLE, "Typed QA is unavailable on this server"));
                    int generation = client.handshakeObservation().activeGeneration();
                    BooleanSupplier admitted = () -> !closed && context.authority().current() && access.current(target.id()) == client
                        && client.isConnectedState() && client.handshakeObservation().authenticated() && client.handshakeObservation().activeGeneration() == generation;
                    return client.requestQa(query, admitted).thenApply(response -> {
                        if (!admitted.getAsBoolean()) throw new IllegalStateException("QA response authority changed. Inspect the original run receipt");
                        if (!(response.body() instanceof ProtocolBody.ControlResponse control)) throw new IllegalStateException("QA result is missing");
                        JsonObject data = JSON.toJsonTree(control.values()).getAsJsonObject();
                        JsonObject receipt = data.getAsJsonObject("result");
                        String status = receipt.has("status") ? receipt.get("status").getAsString() : "described";
                        String recovery = receipt.has("runId") && receipt.has("processId")
                            ? "qa:" + receipt.get("processId").getAsString() + ":" + receipt.get("runId").getAsString() : "";
                        boolean failedOperation = receipt.has("operationSucceeded") && !receipt.get("operationSucceeded").getAsBoolean()
                            || receipt.has("result") && receipt.get("result").isJsonObject()
                            && receipt.getAsJsonObject("result").has("operationSucceeded") && !receipt.getAsJsonObject("result").get("operationSucceeded").getAsBoolean();
                        boolean failed = status.equals("error") || status.equals("failed") || failedOperation;
                        return new AgentResult(failed ? AgentResult.Status.FAILED : AgentResult.Status.SUCCEEDED, data,
                            failed && receipt.has("message") ? receipt.get("message").getAsString() : failedOperation ? "QA execution completed with failed node operations. Inspect the original result diagnostics" : "", recovery);
                    });
                }).exceptionally(failure -> uncertain(tool, invocation, failure));
            } catch (RuntimeException invalid) { result = Async.completed(uncertain(tool, invocation, invalid)); }
            return result.whenComplete((value, failure) -> { synchronized (ReSyncQaAgentTools.this) { active--; } });
        }
    }

    @SuppressWarnings("unchecked")
    private static QaQuery query(Tool tool, AgentInvocation invocation) {
        JsonObject arguments = invocation.arguments();
        String operation = arguments.has("operation") ? arguments.get("operation").getAsString() : "";
        Map<String, Object> input = arguments.has("input") ? JSON.fromJson(arguments.get("input"), Map.class) : Map.of();
        if (tool == Tool.OPERATIONS) return new QaQuery(QaQuery.Action.DESCRIBE, operation, Map.of(), null, null);
        if (tool == Tool.POLL) {
            Map<String, Object> selection = new LinkedHashMap<>();
            if (arguments.has("pointer")) selection.put("pointer", arguments.get("pointer").getAsString());
            if (arguments.has("offset")) selection.put("offset", arguments.get("offset").getAsInt());
            if (arguments.has("limit")) selection.put("limit", arguments.get("limit").getAsInt());
            return new QaQuery(QaQuery.Action.POLL, "", selection, UUID.fromString(arguments.get("runId").getAsString()), UUID.fromString(arguments.get("processId").getAsString()));
        }
        if (tool == Tool.TEST) {
            ResourceKey key = ResourceKey.parseCanonicalText(arguments.get("resourceKey").getAsString());
            if (!OwnerId.of("restudio.resync").equals(key.type().owner()) || !Set.of("flow", "function", "command").contains(key.type().id().value())) throw new IllegalArgumentException("Test requires a ReSync Flow, Function or Command key");
            input = new LinkedHashMap<>(input);
            input.put("resourceType", key.type().id().value());
            input.put("resourceId", key.id());
            input.put("playerId", arguments.get("playerId").getAsString());
            operation = "resource.test";
        }
        return new QaQuery(tool == Tool.INSPECT ? QaQuery.Action.INSPECT : QaQuery.Action.RUN, operation, input,
            tool.executes ? UUID.fromString(invocation.mutationId()) : UUID.randomUUID(),
            tool.executes ? UUID.fromString(arguments.get("processId").getAsString()) : null);
    }

    private static AgentResult uncertain(Tool tool, AgentInvocation invocation, Throwable failure) {
        JsonObject data = new JsonObject();
        if (tool.executes) data.addProperty("runId", invocation.mutationId());
        if (tool.executes && invocation.arguments().has("processId")) data.add("processId", invocation.arguments().get("processId"));
        return new AgentResult(tool.executes ? AgentResult.Status.RECOVERY_REQUIRED : AgentResult.Status.UNAVAILABLE, data,
            message(failure) + (tool.executes ? ". Inspect this original run ID and the server process ID before retrying" : ""), tool.executes ? invocation.mutationId() : "");
    }

    private static String message(Throwable failure) { String value = failure.getMessage(); return value == null || value.isBlank() ? "QA request failed" : value.substring(0, Math.min(3000, value.length())); }

    private static AgentSchema input(Tool tool) {
        JsonObject properties = new JsonObject();
        List<String> required = new ArrayList<>();
        if (tool == Tool.OPERATIONS || tool == Tool.INSPECT || tool == Tool.RUN) properties.add("operation", text(0, 128));
        if (tool == Tool.INSPECT || tool == Tool.RUN) required.add("operation");
        if (tool == Tool.INSPECT || tool == Tool.RUN || tool == Tool.TEST) properties.add("input", anyObject());
        if (tool.executes) { properties.add("processId", text(36, 36)); required.add("processId"); }
        if (tool == Tool.POLL) {
            properties.add("runId", text(36, 36)); properties.add("processId", text(36, 36)); required.addAll(List.of("runId", "processId"));
            properties.add("pointer", text(0, 2048)); properties.add("offset", integer(0, Integer.MAX_VALUE)); properties.add("limit", integer(1, 50));
        }
        if (tool == Tool.TEST) {
            properties.add("resourceKey", text(3, 1024)); properties.add("playerId", text(36, 36)); required.addAll(List.of("resourceKey", "playerId"));
        }
        return schema(properties, required);
    }

    private static AgentSchema output() {
        JsonObject properties = new JsonObject();
        properties.add("serverId", text(36, 36)); properties.add("authorityEpoch", text(1, 20)); properties.add("processId", text(36, 36)); properties.add("result", anyObject());
        return schema(properties, List.of("serverId", "authorityEpoch", "processId", "result"));
    }

    private static AgentSchema schema(JsonObject properties, List<String> required) {
        JsonObject schema = new JsonObject(); schema.addProperty("type", "object"); schema.add("properties", properties); schema.addProperty("additionalProperties", false);
        JsonArray names = new JsonArray(); required.forEach(names::add); schema.add("required", names); return new AgentSchema(schema);
    }

    private static JsonObject text(int min, int max) { JsonObject value = new JsonObject(); value.addProperty("type", "string"); value.addProperty("minLength", min); value.addProperty("maxLength", max); return value; }
    private static JsonObject integer(int min, int max) { JsonObject value = new JsonObject(); value.addProperty("type", "integer"); value.addProperty("minimum", min); value.addProperty("maximum", max); return value; }
    private static JsonObject anyObject() { JsonObject value = new JsonObject(); value.addProperty("type", "object"); value.addProperty("additionalProperties", true); return value; }
}
