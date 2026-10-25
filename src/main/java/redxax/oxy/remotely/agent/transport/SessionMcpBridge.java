package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import redxax.oxy.remotely.agent.AgentApproval;
import redxax.oxy.remotely.agent.AgentSession;
import restudio.rebase.agent.AgentAvailability;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentException;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentRequest;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentSchema;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.AgentRedaction;
import restudio.rebase.agent.AgentTask;
import restudio.rebase.agent.EffectiveCapabilityCatalog;
import restudio.rebase.agent.PreparedInvocation;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public final class SessionMcpBridge implements AgentMcpEndpoint.Bridge, AgentTransport.Authority {
    private static final String INVOCATION_META = "dev.restudio/invocation";
    private static final String ROUTERS = routers().toString();
    private static final Map<String, AgentSchema> ROUTER_INPUTS = routerInputs();
    private static final int SEARCH_NODES = 2048;
    private static final int SEARCH_CHARACTERS = 32768;
    private static final List<String> FLAGS = List.of("includeTools", "includeSchemas", "includeOutputSchema");
    private final AgentSession session;
    private String projectedRevision;
    private String projectedGeneration;
    private AgentContext.Stamp projectedContextStamp;
    private final Map<String, JsonObject> projectedTools = new HashMap<>();
    private final Map<String, SafeResult> safeResults = new LinkedHashMap<>();
    private String selectionRevision;
    private String selectionGeneration;
    private Map<String, List<String>> selections = Map.of();
    private record SafeResult(AgentResult source, AgentResult value) { }

    public SessionMcpBridge(AgentSession session) { this.session = Objects.requireNonNull(session, "session"); }

    @Override
    public AuthorityFence.Stamp dispatchAuthority() { return session.connectionAuthority(); }

    @Override
    public boolean fullAccess() { return session.fullAccess(); }

    @Override
    public AgentMcpEndpoint.Catalog catalog() {
        EffectiveCapabilityCatalog catalog = session.catalog();
        return new AgentMcpEndpoint.Catalog("routers:6", ROUTERS, catalog.context().authority());
    }

    @Override
    public Async<AgentMcpEndpoint.Reply> call(String name, JsonObject arguments, JsonObject request) {
        try {
            boolean observation = "capabilities.request".equals(name) && arguments.has("taskId") && arguments.has("action")
                    && arguments.get("action").isJsonPrimitive() && "get".equals(arguments.get("action").getAsString());
            boolean cancellation = "capabilities.request".equals(name) && arguments.has("taskId") && arguments.has("action")
                    && arguments.get("action").isJsonPrimitive() && "cancel".equals(arguments.get("action").getAsString());
            AgentContext captured = observation ? session.responseContext() : cancellation ? session.cancellationContext() : session.context();
            return dispatch(name, arguments, request, captured).thenApply(value -> new AgentMcpEndpoint.Reply(value, captured.authority()));
        } catch (RuntimeException unavailable) {
            return Async.failed(unavailable);
        }
    }

    private Async<JsonObject> dispatch(String name, JsonObject arguments, JsonObject request, AgentContext captured) {
        try {
            for (String flag : FLAGS) {
                JsonElement value = arguments.get(flag);
                if (value != null && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())) {
                    throw new IllegalArgumentException(flag + " Must Be Boolean");
                }
            }
            AgentSchema schema = ROUTER_INPUTS.get(name);
            if (schema != null) arguments = schema.restore(arguments).getAsJsonObject();
            if ("capabilities.search".equals(name)) return Async.completed(search(arguments));
            if ("capabilities.describe".equals(name)) return Async.completed(describe(arguments));
            if ("capabilities.request".equals(name)) return request(arguments, captured);
            if ("capabilities.context".equals(name)) return Async.completed(context(arguments));
            if ("capabilities.call".equals(name)) {
                arguments = envelope(arguments);
                JsonObject adapted = request.deepCopy();
                if (arguments.has("invocation")) {
                    JsonObject meta = AgentMcpEndpoint.object(adapted, "_meta", false);
                    JsonObject identity = AgentMcpEndpoint.object(arguments, "invocation", true);
                    if (meta.has(INVOCATION_META) && !meta.get(INVOCATION_META).equals(identity)) throw new IllegalArgumentException("Invocation Metadata Conflicts");
                    meta.add(INVOCATION_META, identity.deepCopy());
                    adapted.add("_meta", meta);
                }
                if (arguments.has("approvalId")) {
                    String approval = AgentMcpEndpoint.string(arguments, "approvalId");
                    if (adapted.has("requestState") && !approval.equals(AgentMcpEndpoint.string(adapted, "requestState"))) throw new IllegalArgumentException("Approval Metadata Conflicts");
                    adapted.addProperty("requestState", approval);
                }
                return invoke(AgentMcpEndpoint.string(arguments, "name"), AgentMcpEndpoint.object(arguments, "arguments", true), adapted, captured);
            }
            throw new AgentMcpEndpoint.Failure(-32602, "Unknown MCP Tool", null);
        } catch (AgentException failure) {
            return Async.completed(result(new AgentResult(failure.status(), JsonNull.INSTANCE, failure.getMessage(), ""), null));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return Async.completed(result(AgentResult.failure(AgentResult.Status.INVALID, invalid(failure)), null));
        }
    }

    private static String invalid(RuntimeException failure) {
        String message = failure.getMessage() == null ? "" : failure.getMessage().strip();
        if (message.isEmpty() || message.length() > 1024) return "Agent Request Is Invalid Or No Longer Available";
        return "Agent Request Is Invalid Or No Longer Available. " + AgentRedaction.text(message);
    }

    private JsonObject search(JsonObject args) {
        only(args, "query", "limit", "includeSchemas");
        boolean includeSchemas = false;
        if (args.has("includeSchemas")) {
            JsonElement value = args.get("includeSchemas");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Schema Selection Is Invalid");
            includeSchemas = value.getAsBoolean();
        }
        String query = AgentMcpEndpoint.optionalString(args, "query");
        if (query == null) throw new IllegalArgumentException("Search Query Is Required");
        int limit = 8;
        if (args.has("limit")) {
            JsonElement value = args.get("limit");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber() || value.getAsDouble() != value.getAsInt()) throw new IllegalArgumentException("Search Limit Is Invalid");
            limit = value.getAsInt();
        }
        EffectiveCapabilityCatalog catalog = session.catalog();
        JsonArray cards = new JsonArray();
        List<EffectiveCapabilityCatalog.Match> matches = catalog.searchCapabilities(query, limit);
        int budget = SEARCH_NODES;
        int characters = SEARCH_CHARACTERS;
        JsonObject targets = new JsonObject();
        for (EffectiveCapabilityCatalog.Match match : matches) {
            AgentCapability capability = match.capability();
            boolean enabled = session.toolEnabled(capability.id());
            JsonObject item = new JsonObject();
            item.addProperty("id", capability.id());
            item.addProperty("key", key(capability.id()));
            item.addProperty("match", match.exact() ? "exact" : "related");
            item.addProperty("title", capability.title());
            item.addProperty("summary", capability.summary());
            item.addProperty("effect", capability.effect().name());
            item.addProperty("risk", capability.risk().name());
            item.addProperty("targetRequired", !capability.targetKinds().isEmpty());
            item.addProperty("mutationRequired", capability.idempotency() == AgentCapability.Idempotency.REQUIRED);
            item.addProperty("revisionRequired", capability.revision() == AgentCapability.Revision.REQUIRED);
            boolean callable = false;
            JsonObject referenced = new JsonObject();
            if (capability.targetKinds().isEmpty()) {
                String reason = match.targets().isEmpty() ? "Tool Is Unavailable" : blocked(match.targets().getFirst(), enabled);
                item.addProperty("ready", reason.isEmpty());
                callable = reason.isEmpty();
                if (!reason.isEmpty()) item.addProperty("reason", reason);
            } else {
                JsonArray ready = new JsonArray();
                JsonArray unavailable = new JsonArray();
                for (EffectiveCapabilityCatalog.Card card : match.targets()) {
                    if (!targets.has(card.targetId())) note(referenced, catalog.context(), card.targetId());
                    String reason = blocked(card, enabled);
                    if (reason.isEmpty()) {
                        ready.add(card.targetId());
                        callable = true;
                    }
                    else {
                        JsonObject target = new JsonObject();
                        target.addProperty("targetId", card.targetId());
                        target.addProperty("reason", reason);
                        unavailable.add(target);
                    }
                }
                item.add("ready", ready);
                if (!unavailable.isEmpty()) item.add("unavailable", unavailable);
                if (match.targetCount() > match.targets().size()) item.addProperty("moreTargets", match.targetCount() - match.targets().size());
            }
            if (includeSchemas && callable) {
                item.add("inputSchema", capability.inputSchema().json());
                if (nodes(item) + nodes(referenced) > budget || item.toString().length() + referenced.toString().length() > characters) {
                    item.remove("inputSchema");
                    item.addProperty("schemaOmitted", "Schema Exceeds Search Budget. Use capabilities.describe For This Exact Tool");
                }
            } else if (includeSchemas) item.addProperty("schemaOmitted", "Tool Is Unavailable. capabilities.describe Can Read Its Schema If Needed");
            budget -= nodes(item) + nodes(referenced);
            characters -= item.toString().length() + referenced.toString().length();
            if (budget < 0 || characters < 0) break;
            cards.add(item);
            referenced.entrySet().forEach(entry -> targets.add(entry.getKey(), entry.getValue()));
        }
        JsonObject data = new JsonObject();
        data.add("capabilities", cards);
        data.add("targets", targets);
        if (cards.size() < matches.size()) {
            data.addProperty("resultsTruncated", true);
            data.addProperty("next", "Narrow The Query Or Lower limit To See More Capabilities");
        }
        data.addProperty("catalogRevision", catalog.revision());
        data.addProperty("catalogGeneration", catalog.generation());
        return result(AgentResult.success(data), null);
    }

    private JsonObject context(JsonObject args) {
        only(args, "targetId", "includeTools");
        String selected = AgentMcpEndpoint.optionalString(args, "targetId");
        boolean includeTools = false;
        if (args.has("includeTools")) {
            JsonElement value = args.get("includeTools");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("includeTools Must Be Boolean");
            includeTools = value.getAsBoolean();
        }
        if (includeTools && selected == null) throw new IllegalArgumentException("Select A targetId To List Ready Tools");
        EffectiveCapabilityCatalog catalog = session.catalog();
        JsonArray targets = new JsonArray();
        for (AgentTarget target : catalog.context().targets()) {
            if (selected != null && !selected.equals(target.id())) continue;
            int ready = 0;
            int unavailable = 0;
            Map<String, Integer> packs = new TreeMap<>();
            Map<String, Integer> blockers = new TreeMap<>();
            JsonArray tools = new JsonArray();
            for (EffectiveCapabilityCatalog.Entry entry : catalog.entries()) {
                if (!entry.targetId().equals(target.id())) continue;
                if (entry.ready() && session.toolEnabled(entry.capability().id())) {
                    ready++;
                    packs.merge(entry.capability().pack(), 1, Integer::sum);
                    if (selected != null && includeTools) {
                        JsonObject tool = new JsonObject();
                        tool.addProperty("key", key(entry.capability().id()));
                        tool.addProperty("title", entry.capability().title());
                        tools.add(tool);
                    }
                } else {
                    unavailable++;
                    String reason = !session.toolEnabled(entry.capability().id()) ? "disabledTools"
                            : !entry.visible() ? "disabledPacks" : !entry.granted() ? "missingGrants" : "unavailableServices";
                    blockers.merge(reason, 1, Integer::sum);
                }
            }
            JsonObject item = new JsonObject();
            item.addProperty("targetId", target.id());
            item.addProperty("name", target.name());
            item.addProperty("kind", target.kind());
            item.addProperty("expectedRevision", target.revision());
            item.addProperty("readyTools", ready);
            item.addProperty("unavailableTools", unavailable);
            JsonObject counts = new JsonObject();
            packs.forEach(counts::addProperty);
            item.add("packs", counts);
            if (!blockers.isEmpty()) {
                JsonObject blocked = new JsonObject();
                blockers.forEach(blocked::addProperty);
                item.add("blocked", blocked);
            }
            if (selected != null && includeTools) item.add("tools", tools);
            targets.add(item);
        }
        if (selected != null && targets.isEmpty()) throw new IllegalArgumentException("Target Is Not In This Session");
        JsonObject data = new JsonObject();
        data.add("targets", targets);
        data.addProperty("catalogRevision", catalog.revision());
        data.addProperty("catalogGeneration", catalog.generation());
        try {
            data.addProperty("turnExpiresInMillis", session.responseContext().authority().remainingNanos() / 1_000_000L);
        } catch (AgentException | IllegalStateException unavailable) {
            data.add("turnExpiresInMillis", JsonNull.INSTANCE);
        }
        data.addProperty("next", "Use capabilities.search With A Narrow Query And includeSchemas For The Needed Action. Set targetId And includeTools:true Only When A Full Ready Tool List Is Needed");
        return result(AgentResult.success(data), null);
    }

    private JsonObject describe(JsonObject args) {
        only(args, "ids", "includeOutputSchema");
        boolean includeOutputSchema = false;
        if (args.has("includeOutputSchema")) {
            JsonElement value = args.get("includeOutputSchema");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Output Schema Selection Is Invalid");
            includeOutputSchema = value.getAsBoolean();
        }
        JsonArray tools = new JsonArray();
        JsonObject targets = new JsonObject();
        EffectiveCapabilityCatalog catalog = session.catalog();
        for (String capabilityId : select(ids(args), catalog)) {
            AgentCapability capability = catalog.capabilities().get(capabilityId);
            JsonObject tool = project(capability, includeOutputSchema);
            for (JsonElement id : tool.getAsJsonObject("_meta").getAsJsonArray("dev.restudio/targets")) note(targets, catalog.context(), id.getAsString());
            tools.add(tool);
        }
        JsonObject data = new JsonObject();
        data.add("tools", tools);
        data.add("targets", targets);
        data.addProperty("catalogRevision", catalog.revision());
        data.addProperty("catalogGeneration", catalog.generation());
        data.addProperty("invocationMetadata", INVOCATION_META);
        data.addProperty("outputSchemasIncluded", includeOutputSchema);
        data.addProperty("instructions", "Call Enabled, Granted And Available Tools Directly With capabilities.call. Reuse These Exact Inputs Until The Catalog Changes. Keep Domain arguments Unchanged And Put targetId, mutationId And expectedRevision In invocation. Each Tool Lists Its Target IDs. The targets Map Holds Workspace Revisions. Follow The Tool Summary For The Revision Source. File And ReSync Tools Use The Object Revision Returned By Their Reads. Initial ReSync Resource Reads Need No expectedRevision. Use capabilities.request For Access Diagnostics Or Owned Tasks. Search The Current Catalog For Server Metrics To Read RAM And CPU, And Use server.workspace For Folders And Scratch Files. Avoid Process Enumeration, Command Lines And Environment Scans.");
        return result(AgentResult.success(data), null);
    }

    private Async<JsonObject> request(JsonObject args, AgentContext captured) {
        if (args.has("taskId")) {
            only(args, "taskId", "action");
            String id = AgentMcpEndpoint.string(args, "taskId");
            String action = AgentMcpEndpoint.string(args, "action");
            if ("cancel".equals(action)) return session.cancel(id).thenApply(cancelled -> {
                JsonObject data = new JsonObject();
                data.addProperty("cancelled", cancelled);
                return taskResult(captured, id, AgentResult.success(data));
            });
            if ("release".equals(action)) {
                JsonObject data = new JsonObject();
                data.addProperty("released", session.releaseTask(id));
                return Async.completed(result(AgentResult.success(data), null));
            }
            if (!"get".equals(action)) throw new IllegalArgumentException("Task Action Is Invalid");
            return Async.completed(taskResult(captured, id, null));
        }
        only(args, "ids");
        List<String> selected = select(ids(args), session.catalog());
        List<AgentCapability> capabilities;
        try { capabilities = session.activate(selected); }
        catch (AgentException failure) {
            if (failure.status() != AgentResult.Status.DENIED && failure.status() != AgentResult.Status.UNAVAILABLE) throw failure;
            JsonArray permissions = new JsonArray();
            String denied = "";
            for (String id : selected) {
                AgentRequest permission = session.request(id);
                boolean enabled = session.toolEnabled(id);
                JsonObject item = new JsonObject();
                item.addProperty("id", permission.capabilityId());
                item.addProperty("pack", permission.pack());
                item.addProperty("enabled", permission.enabled());
                item.addProperty("toolEnabled", enabled);
                item.add("missingGrants", strings(permission.missingGrants().stream().sorted().toList()));
                item.addProperty("message", enabled ? permission.message() : "Enable This Tool In Remotely");
                permissions.add(item);
                if (enabled && denied.isEmpty()) {
                    if (!permission.enabled()) denied = "Feature Pack Is Disabled";
                    else if (!permission.missingGrants().isEmpty()) denied = "Required Grants Are Missing";
                }
            }
            JsonObject data = new JsonObject();
            data.add("requests", permissions);
            return Async.completed(result(new AgentResult(denied.isEmpty() ? failure.status() : AgentResult.Status.DENIED, data,
                    denied.isEmpty() ? failure.getMessage() : denied, ""), null));
        }
        EffectiveCapabilityCatalog catalog = session.catalog();
        JsonObject data = new JsonObject();
        data.addProperty("catalogRevision", catalog.revision());
        data.addProperty("catalogGeneration", catalog.generation());
        data.addProperty("callTool", "capabilities.call");
        data.addProperty("dynamicTools", false);
        data.add("selected", strings(capabilities.stream().map(AgentCapability::id).toList()));
        data.addProperty("describeTool", "capabilities.describe");
        data.addProperty("instructions", "Ready Tools Can Be Called Directly Without This Request Step. Reuse Current Exact Inputs From capabilities.describe. Actions In Ask Mode Wait For Your Decision In Remotely.");
        return Async.completed(result(AgentResult.success(data), null));
    }

    private synchronized JsonObject project(AgentCapability capability, boolean includeOutputSchema) {
        EffectiveCapabilityCatalog catalog = session.catalog();
        if (!capability.equals(catalog.capabilities().get(capability.id()))) throw new IllegalStateException("Capability Catalog Changed");
        if (!catalog.revision().equals(projectedRevision) || !catalog.generation().equals(projectedGeneration)
                || !catalog.context().stamp().equals(projectedContextStamp)) {
            projectedTools.clear();
            projectedRevision = catalog.revision();
            projectedGeneration = catalog.generation();
            projectedContextStamp = catalog.context().stamp();
        }
        String key = capability.id() + (includeOutputSchema ? ":output" : ":input");
        return projectedTools.computeIfAbsent(key, ignored -> {
            JsonObject projected = tool(capability, includeOutputSchema);
            JsonArray targets = new JsonArray();
            for (EffectiveCapabilityCatalog.Entry entry : catalog.entries()) {
                if (entry.capability().id().equals(capability.id()) && entry.target() != null) targets.add(entry.targetId());
            }
            projected.getAsJsonObject("_meta").add("dev.restudio/targets", targets);
            return projected;
        }).deepCopy();
    }

    private static String key(String id) {
        return AgentCapability.key(id);
    }

    private synchronized List<String> select(List<String> requested, EffectiveCapabilityCatalog catalog) {
        if (!catalog.revision().equals(selectionRevision) || !catalog.generation().equals(selectionGeneration)) {
            Map<String, List<String>> next = new HashMap<>();
            for (String id : catalog.capabilities().keySet()) {
                String key = key(id);
                next.computeIfAbsent(key, ignored -> new ArrayList<>()).add(id);
                if (id.startsWith("controller.")) next.computeIfAbsent(key.substring("controller.".length()), ignored -> new ArrayList<>()).add(id);
            }
            Map<String, List<String>> admitted = new HashMap<>();
            next.forEach((key, ids) -> admitted.put(key, List.copyOf(ids)));
            selections = Map.copyOf(admitted);
            selectionRevision = catalog.revision();
            selectionGeneration = catalog.generation();
        }
        List<String> selected = new ArrayList<>();
        for (String requestedId : requested) {
            String id = requestedId;
            if (!catalog.capabilities().containsKey(id)) {
                List<String> matches = selections.getOrDefault(id, List.of());
                if (matches.size() > 1) throw new IllegalArgumentException("Several Tool Versions Match " + id + ". Search With includeSchemas And Use An Exact ID");
                if (matches.size() == 1) id = matches.getFirst();
            }
            if (!catalog.capabilities().containsKey(id)) throw new IllegalArgumentException("Tool " + requestedId + " Is Not In The Current Catalog. Read capabilities.context Or Search Again For The Current Tool Key");
            if (!selected.contains(id)) selected.add(id);
        }
        return List.copyOf(selected);
    }

    private Async<JsonObject> invoke(String name, JsonObject arguments, JsonObject request, AgentContext captured) {
        JsonObject responses = AgentMcpEndpoint.object(request, "inputResponses", false);
        if (responses.has("review")) {
            String action = AgentMcpEndpoint.string(AgentMcpEndpoint.object(responses, "review", true), "action");
            if ("decline".equals(action) || "cancel".equals(action)) {
                return Async.completed(result(AgentResult.failure(AgentResult.Status.CANCELLED, "Agent Request Was Cancelled"), null));
            }
            if (!"accept".equals(action)) throw new IllegalArgumentException("Input Response Is Invalid");
        }
        JsonObject meta = AgentMcpEndpoint.object(request, "_meta", false);
        JsonObject identity = AgentMcpEndpoint.object(meta, INVOCATION_META, false);
        only(identity, "targetId", "mutationId", "expectedRevision");
        AgentCapability declared = session.catalog().capabilities().get(name);
        if (declared != null && declared.inputSchema().restore(arguments) instanceof JsonObject restored) arguments = restored;
        AgentInvocation invocation = new AgentInvocation(name, optional(identity, "targetId"), arguments,
                optional(identity, "mutationId"), optional(identity, "expectedRevision"));
        String approvalId = AgentMcpEndpoint.optionalString(request, "requestState");
        PreparedInvocation prepared;
        if (approvalId != null) {
            AgentApproval approval = session.approvals().stream().filter(value -> value.id().equals(approvalId)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Approval Is Unavailable"));
            if (!approval.invocation().invocation().equals(invocation)) throw new IllegalArgumentException("Approval Does Not Match This Action");
            if (approval.state() == AgentApproval.State.DENIED) return Async.completed(result(AgentResult.failure(AgentResult.Status.DENIED, "Action Was Declined In Remotely"), null));
            prepared = approval.invocation();
            if (approval.state() != AgentApproval.State.APPROVED) return await(approval, captured);
        } else {
            try { prepared = session.prepare(invocation); }
            catch (AgentException failure) {
                if (failure.status() != AgentResult.Status.INVALID) throw failure;
                throw new AgentException(failure.status(), failure.getMessage() + ". Tool " + key(name) + ". Received arguments " + received(arguments));
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException(failure.getMessage() + ". Tool " + key(name) + ". Received arguments " + received(arguments), failure);
            }
            if (prepared.approvalRequired()) return await(session.requestApproval(prepared), captured);
        }
        return execute(prepared, approvalId == null ? "" : approvalId, captured);
    }

    private Async<JsonObject> await(AgentApproval approval, AgentContext captured) {
        return session.awaitApproval(approval).thenApplyAsync(answered -> answered).thenCompose(answered -> {
            if (answered.state() != AgentApproval.State.APPROVED) return Async.completed(result(AgentResult.failure(AgentResult.Status.DENIED, "Action Was Declined In Remotely"), null));
            return execute(answered.invocation(), answered.id(), captured);
        });
    }

    private Async<JsonObject> execute(PreparedInvocation prepared, String approvalId, AgentContext captured) {
        AgentTask task = session.invoke(prepared, approvalId);
        if (prepared.capability().taskSupport() && task.state() == AgentTask.State.RUNNING) {
            return Async.completed(taskResult(captured, task.id(), null));
        }
        Async<JsonObject> response = Async.pending();
        task.completion().whenComplete((value, failure) -> {
            if (response.isCancelled()) return;
            if (failure instanceof AgentException known) response.complete(result(AgentResult.failure(known.status(), known.getMessage()), null));
            else if (failure != null) response.fail(failure);
            else {
                try { response.complete(taskResult(captured, task.id(), null)); }
                catch (AgentException known) { response.complete(result(AgentResult.failure(known.status(), known.getMessage()), null)); }
                catch (IllegalStateException stale) { response.complete(result(AgentResult.failure(AgentResult.Status.STALE, stale.getMessage()), null)); }
            }
        });
        return response;
    }

    private JsonObject taskResult(AgentContext captured, String id, AgentResult value) {
        AgentTask.Snapshot task = session.taskSnapshot(captured, id);
        if (task == null) throw new IllegalArgumentException("Task Is Unavailable");
        if (captured.authority().fence() != task.authority().fence() || captured.authority().epoch() != task.authority().epoch()
                || !captured.authority().current() || !task.authority().current()) throw new IllegalStateException("Task Authority Changed");
        if (value == null) value = task.result() == null ? AgentResult.success(new JsonObject()) : task.result();
        return result(safeResult(task.id(), value), task);
    }

    private synchronized AgentResult safeResult(String id, AgentResult value) {
        SafeResult resident = safeResults.get(id);
        if (resident != null && resident.source() == value) return resident.value();
        AgentResult safe = new AgentResult(value.status(), AgentRedaction.json(value.data()), AgentRedaction.text(value.message()), value.recoveryId());
        if (safeResults.size() >= 64 && !safeResults.containsKey(id)) safeResults.remove(safeResults.keySet().iterator().next());
        safeResults.put(id, new SafeResult(value, safe));
        return safe;
    }

    private static JsonObject result(AgentResult value, AgentTask.Snapshot task) {
        JsonObject result = AgentMcpEndpoint.base();
        result.addProperty("isError", value.status() != AgentResult.Status.SUCCEEDED);
        JsonObject data = new JsonObject();
        data.addProperty("status", task != null && task.state() == AgentTask.State.RUNNING ? "RUNNING" : value.status().name());
        data.add("data", value.data());
        if (!value.message().isEmpty()) data.addProperty("message", value.message());
        if (!value.recoveryId().isEmpty()) data.addProperty("recoveryId", value.recoveryId());
        if (task != null) {
            JsonObject item = new JsonObject();
            item.addProperty("id", task.id());
            item.addProperty("state", task.state().name());
            item.addProperty("capabilityId", task.capabilityId());
            item.addProperty("targetId", task.targetId());
            item.addProperty("mutationId", task.mutationId());
            item.addProperty("progress", task.progress());
            item.addProperty("message", AgentRedaction.text(task.message()));
            item.addProperty("cancellationSupported", task.cancellationSupported());
            if (task.checkpoint() != null) item.add("checkpoint", task.checkpoint().json());
            data.add("task", item);
        }
        result.add("content", content(data));
        if (!AgentMcpEndpoint.fits(result, AgentMcpEndpoint.MAX_RESPONSE_BYTES - 1024)) {
            data.remove("data");
            data.addProperty("outputOmitted", true);
            data.addProperty("outputLimitBytes", AgentMcpEndpoint.MAX_RESPONSE_BYTES);
            data.addProperty("outputError", "Result Exceeds Byte Budget. Inspect The Owned Task In Remotely Or Request A Smaller Read. Do Not Replay Accepted Mutations");
            result.addProperty("isError", true);
            result.add("content", content(data));
        }
        return result;
    }

    private String blocked(EffectiveCapabilityCatalog.Card card, boolean enabled) {
        if (!enabled) return "Tool Is Disabled In Remotely";
        if (!card.visible()) return "Feature Pack Is Disabled";
        if (!card.granted()) return "Required Grants Are Missing";
        if (card.availability().state() != AgentAvailability.State.READY) return card.availability().reason().isBlank() ? "Tool Is Not Ready" : card.availability().reason();
        return "";
    }

    private static void note(JsonObject targets, AgentContext context, String id) {
        if (id.isEmpty() || targets.has(id)) return;
        AgentTarget target = context.target(id);
        if (target == null) return;
        JsonObject value = new JsonObject();
        value.addProperty("name", target.name());
        value.addProperty("expectedRevision", target.revision());
        targets.add(id, value);
    }

    private static int nodes(JsonElement value) {
        int count = 1;
        if (value.isJsonObject()) for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) count += nodes(entry.getValue());
        else if (value.isJsonArray()) for (JsonElement item : value.getAsJsonArray()) count += nodes(item);
        return count;
    }

    private static JsonArray content(JsonObject data) {
        JsonArray content = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        text.addProperty("text", data.toString());
        content.add(text);
        return content;
    }

    private static JsonObject tool(AgentCapability capability, boolean includeOutputSchema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", capability.id());
        tool.addProperty("key", key(capability.id()));
        tool.addProperty("title", capability.title());
        tool.addProperty("description", capability.summary());
        tool.add("inputSchema", capability.inputSchema().json());
        JsonObject meta = new JsonObject();
        meta.addProperty("dev.restudio/pack", capability.pack());
        meta.addProperty("dev.restudio/risk", capability.risk().name());
        meta.addProperty("dev.restudio/invocationMetadata", INVOCATION_META);
        meta.addProperty("dev.restudio/mutationRequired", capability.idempotency() == AgentCapability.Idempotency.REQUIRED);
        meta.addProperty("dev.restudio/revisionRequired", capability.revision() == AgentCapability.Revision.REQUIRED);
        meta.addProperty("dev.restudio/targetRequired", !capability.targetKinds().isEmpty());
        if (includeOutputSchema) meta.add("dev.restudio/domainOutputSchema", capability.outputSchema().json());
        tool.add("_meta", meta);
        return tool;
    }

    private static JsonArray routers() {
        JsonArray tools = new JsonArray();
        JsonObject search = new JsonObject();
        JsonObject query = textSchema(2048);
        query.addProperty("minLength", 0);
        search.add("query", query);
        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("minimum", 1);
        limit.addProperty("maximum", 1024);
        search.add("limit", limit);
        JsonObject schemas = new JsonObject();
        schemas.addProperty("type", "boolean");
        search.add("includeSchemas", schemas);
        tools.add(router("capabilities.search", "Find Capabilities", "Find Capabilities With Their Ready Target IDs. Use A Narrow Query For The Needed Action. The targets Map Holds Target Names And Workspace Revisions. Set includeSchemas To Call Ready Matches Without A Describe Step. Unavailable Or Oversized Schemas Are Omitted With A Reason And Remain Available Through capabilities.describe", schema(search, "query")));
        JsonObject selection = new JsonObject();
        JsonObject ids = new JsonObject();
        ids.addProperty("type", "array");
        ids.addProperty("minItems", 1);
        ids.addProperty("maxItems", 1024);
        ids.addProperty("uniqueItems", true);
        ids.add("items", textSchema(160));
        selection.add("ids", ids);
        JsonObject description = selection.deepCopy();
        JsonObject output = new JsonObject();
        output.addProperty("type", "boolean");
        description.add("includeOutputSchema", output);
        tools.add(router("capabilities.describe", "Describe Capabilities", "Read Input Schemas For Tool Keys From Context Or Exact IDs From Search. Use The Returned Exact name For Execution. Output Schemas Require includeOutputSchema:true", schema(description, "ids")));
        JsonObject task = new JsonObject();
        task.add("taskId", textSchema(512));
        JsonObject action = textSchema(16);
        action.add("enum", strings(List.of("get", "cancel", "release")));
        task.add("action", action);
        JsonArray choices = new JsonArray();
        choices.add(schema(selection, "ids"));
        choices.add(schema(task, "taskId", "action"));
        JsonObject request = new JsonObject();
        request.addProperty("type", "object");
        request.add("oneOf", choices);
        JsonObject scope = new JsonObject();
        scope.add("targetId", textSchema(512));
        scope.add("includeTools", schemas.deepCopy());
        tools.add(router("capabilities.context", "Read Agent Context", "Read Target Names, Workspace expectedRevision, Ready Tool Counts, Blocked Categories And turnExpiresInMillis. The Remaining Turn Lifetime Is A Snapshot And Does Not Renew Authority. Null Means Unavailable. Use Narrow capabilities.search Queries For Actions. File And ReSync Resources Have Separate Revisions From Their Own Reads. Set targetId And includeTools:true Only When A Full Ready Tool List Is Needed", schema(scope)));
        tools.add(router("capabilities.request", "Capability Access And Tasks", "Diagnose Exact Tool Access Or Inspect, Cancel And Release Owned Tasks. Ready Tools Do Not Require This Step", request));
        JsonObject call = new JsonObject();
        call.add("name", textSchema(160));
        JsonObject arguments = new JsonObject();
        arguments.addProperty("type", "object");
        arguments.addProperty("description", "Exact Domain Fields From The Tool Input Schema. Keep Arrays As JSON Arrays And Objects As JSON Objects");
        arguments.addProperty("additionalProperties", true);
        call.add("arguments", arguments);
        JsonObject identity = new JsonObject();
        identity.add("targetId", textSchema(512));
        identity.add("mutationId", textSchema(512));
        identity.add("expectedRevision", textSchema(512));
        call.add("invocation", schema(identity));
        call.add("approvalId", textSchema(512));
        JsonObject compatibility = router("capabilities.call", "Call A Capability", "Invoke An Enabled, Granted And Available Exact Tool Directly With Unchanged Domain arguments And Separate invocation Metadata For targetId, mutationId And expectedRevision. Ask Mode Keeps This Call Pending Until You Approve Or Decline In Remotely", schema(call, "name", "arguments"));
        JsonObject metadata = new JsonObject();
        metadata.addProperty("dev.restudio/compatibilityCall", true);
        metadata.addProperty("dev.restudio/dynamicTools", false);
        compatibility.add("_meta", metadata);
        tools.add(compatibility);
        return tools;
    }

    private static Map<String, AgentSchema> routerInputs() {
        Map<String, AgentSchema> inputs = new LinkedHashMap<>();
        for (JsonElement value : routers()) {
            JsonObject tool = value.getAsJsonObject();
            inputs.put(tool.get("name").getAsString(), new AgentSchema(tool.getAsJsonObject("inputSchema")));
        }
        return Map.copyOf(inputs);
    }

    private static JsonObject router(String id, String title, String description, JsonObject schema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", id);
        tool.addProperty("title", title);
        tool.addProperty("description", description);
        tool.add("inputSchema", schema);
        return tool;
    }

    private static JsonObject textSchema(int max) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "string");
        schema.addProperty("minLength", 1);
        schema.addProperty("maxLength", max);
        return schema;
    }

    private static JsonObject schema(JsonObject properties, String... required) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        schema.add("properties", properties.deepCopy());
        schema.add("required", strings(List.of(required)));
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    private static JsonArray strings(List<String> values) {
        JsonArray result = new JsonArray();
        values.forEach(result::add);
        return result;
    }

    private static List<String> ids(JsonObject args) {
        JsonElement value = args.get("ids");
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() < 1 || value.getAsJsonArray().size() > 1024) throw new IllegalArgumentException("Tool Selection Is Invalid");
        List<String> ids = new ArrayList<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString() || item.getAsString().length() > 160 || ids.contains(item.getAsString())) throw new IllegalArgumentException("Tool Selection Is Invalid");
            ids.add(item.getAsString());
        }
        return List.copyOf(ids);
    }

    private static String optional(JsonObject value, String name) {
        String text = AgentMcpEndpoint.optionalString(value, name);
        return text == null ? "" : text;
    }

    private static void only(JsonObject value, String... allowed) {
        for (String key : value.keySet()) if (!List.of(allowed).contains(key)) throw new IllegalArgumentException("Unknown Request Field " + key + ". Allowed Fields Are " + String.join(", ", allowed));
    }

    private JsonObject envelope(JsonObject call) {
        JsonObject result = call.deepCopy();
        String name = result.get("name") instanceof JsonPrimitive primitive && primitive.isString() ? primitive.getAsString() : "";
        if (result.get("arguments") instanceof JsonObject nested && nested.get("name") instanceof JsonPrimitive inner && inner.isString()
                && inner.getAsString().equals(name) && (nested.get("arguments") instanceof JsonObject || nested.has("invocation"))
                && nested.keySet().stream().allMatch(key -> List.of("name", "arguments", "invocation", "approvalId", "targetId", "mutationId", "expectedRevision").contains(key))
                && !domain(name, nested)) {
            result.remove("arguments");
            for (String key : List.copyOf(nested.keySet())) if (!key.equals("name")) merge(result, key, nested.get(key));
            if (!(nested.get("arguments") instanceof JsonObject)) result.add("arguments", new JsonObject());
            else result.add("arguments", nested.get("arguments"));
        }
        JsonObject domain = result.get("arguments") instanceof JsonObject value ? value : new JsonObject();
        JsonObject identity = result.get("invocation") instanceof JsonObject value ? value : new JsonObject();
        for (String key : List.copyOf(result.keySet())) {
            if (List.of("name", "arguments", "invocation", "approvalId").contains(key)) continue;
            JsonElement value = result.remove(key);
            merge(List.of("targetId", "mutationId", "expectedRevision").contains(key) ? identity : domain, key, value);
        }
        if (!result.has("arguments") || result.get("arguments") instanceof JsonObject || !domain.isEmpty()) result.add("arguments", domain);
        if (!identity.isEmpty()) result.add("invocation", identity);
        return result;
    }

    private boolean domain(String name, JsonObject arguments) {
        AgentCapability capability = session.catalog().capabilities().get(name);
        if (capability == null) return false;
        try {
            capability.inputSchema().validate(arguments);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static void merge(JsonObject target, String key, JsonElement value) {
        if (target.has(key) && !target.get(key).equals(value)) throw new IllegalArgumentException("Field " + key + " Was Given Twice With Different Values. Put Domain Fields Only Inside arguments");
        target.add(key, value);
    }

    private static String received(JsonObject arguments) {
        String shape = AgentRedaction.json(arguments).toString();
        return shape.length() > 320 ? shape.substring(0, 319) + "…" : shape;
    }
}
