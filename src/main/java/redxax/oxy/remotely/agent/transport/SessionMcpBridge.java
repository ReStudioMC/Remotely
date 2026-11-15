package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import redxax.oxy.remotely.agent.AgentApproval;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.resync.ReSyncDiscoveryText;
import redxax.oxy.remotely.util.TaskSchedulers;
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
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiFunction;

public final class SessionMcpBridge implements AgentMcpEndpoint.Bridge, AgentTransport.Authority {
    private static final String INVOCATION_META = "dev.restudio/invocation";
    private static final String ROUTERS = routers().toString();
    private static final Map<String, AgentSchema> ROUTER_INPUTS = routerInputs();
    private static final int SEARCH_NODES = 1024;
    private static final int SEARCH_CHARACTERS = 6144;
    private static final int SEARCH_PAGE_SIZE = 4;
    private static final int PAGE_SIZE = 8;
    private static final int MAX_PAGE_SIZE = 32;
    private static final int DESCRIPTION_CHARACTERS = 16384;
    private static final int MAX_BATCH_CALLS = 8;
    private static final int MAX_BATCH_BYTES = 24576;
    private static final List<String> FLAGS = List.of("includeTools", "includeSchemas", "includeOutputSchema");
    private static final List<String> BATCH_ROUTERS = List.of("capabilities.search", "capabilities.describe", "capabilities.context",
            "actions.status", "actions.players", "actions.console", "actions.resources", "actions.restartStatus", "actions.installStatus");
    private final AgentSession session;
    private String projectedRevision;
    private String projectedGeneration;
    private AgentContext.Stamp projectedContextStamp;
    private final Map<String, JsonObject> projectedTools = new HashMap<>();
    private final Map<String, List<String>> projectedToolTargets = new HashMap<>();
    private final Map<SearchQuery, JsonObject> projectedSearches = new LinkedHashMap<>();
    private List<ContextTarget> projectedTargets;
    private final Map<String, SafeResult> safeResults = new LinkedHashMap<>();
    private String selectionRevision;
    private String selectionGeneration;
    private Map<String, List<String>> selections = Map.of();
    private record SafeResult(AgentResult source, AgentResult value) { }
    private record ContextTarget(JsonObject value, List<JsonObject> tools) { }
    private record SearchQuery(String query, String targetId, int limit, boolean schemas) { }
    private record ToolResult(JsonObject body, boolean error, String text) {
        private ToolResult(JsonObject body, boolean error) { this(body, error, null); }
    }

    public SessionMcpBridge(AgentSession session) { this.session = Objects.requireNonNull(session, "session"); }

    @Override
    public AuthorityFence.Stamp dispatchAuthority() { return session.connectionAuthority(); }

    @Override
    public boolean fullAccess() { return session.fullAccess(); }

    @Override
    public AgentMcpEndpoint.Catalog catalog() {
        EffectiveCapabilityCatalog catalog = session.catalog();
        return new AgentMcpEndpoint.Catalog("routers:14", ROUTERS, catalog.context().authority());
    }

    @Override
    public Async<AgentMcpEndpoint.Reply> call(String name, JsonObject arguments, JsonObject request) {
        try {
            boolean observation = "capabilities.request".equals(name) && arguments.has("taskId") && arguments.has("action")
                    && arguments.get("action").isJsonPrimitive() && "get".equals(arguments.get("action").getAsString());
            boolean cancellation = "capabilities.request".equals(name) && arguments.has("taskId") && arguments.has("action")
                    && arguments.get("action").isJsonPrimitive() && "cancel".equals(arguments.get("action").getAsString());
            AgentContext captured = observation || AgentSession.RENAME_TOOL.equals(name) ? session.responseContext() : cancellation ? session.cancellationContext() : session.context();
            return dispatch(name, arguments, request, captured).thenApply(value -> new AgentMcpEndpoint.Reply(wire(value), captured.authority()));
        } catch (RuntimeException unavailable) {
            return Async.failed(unavailable);
        }
    }

    private Async<ToolResult> dispatch(String name, JsonObject arguments, JsonObject request, AgentContext captured) {
        try {
            for (String flag : FLAGS) {
                JsonElement value = arguments.get(flag);
                if (value != null && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())) {
                    throw new IllegalArgumentException(flag + " Must Be Boolean");
                }
            }
            AgentSchema schema = ROUTER_INPUTS.get(name);
            if (schema != null) arguments = schema.restore(arguments).getAsJsonObject();
            if (schema != null && name.startsWith("actions.")) {
                schema.validate(arguments);
                return direct(name, arguments, request, captured);
            }
            if (AgentSession.RENAME_TOOL.equals(name)) {
                JsonObject renamed = new JsonObject();
                renamed.addProperty("title", session.renameThread(AgentMcpEndpoint.string(arguments, "title"), captured));
                return Async.completed(result(AgentResult.success(renamed), null));
            }
            if ("capabilities.search".equals(name)) return Async.completed(search(arguments));
            if ("capabilities.describe".equals(name)) return Async.completed(describe(arguments));
            if ("capabilities.request".equals(name)) return request(arguments, captured);
            if ("capabilities.context".equals(name)) return Async.completed(context(arguments));
            if ("capabilities.call".equals(name)) return callCapability(arguments, request, captured, false);
            if ("capabilities.batch".equals(name)) return batch(arguments, request, captured);
            throw new AgentMcpEndpoint.Failure(-32602, "Unknown MCP Tool", null);
        } catch (AgentException failure) {
            ToolResult error = result(new AgentResult(failure.status(), JsonNull.INSTANCE, failure.getMessage(), ""), null);
            return Async.completed("actions.install".equals(name) ? new ToolResult(DirectResourceInstall.preflight(error.body()), true) : error);
        } catch (IllegalArgumentException | IllegalStateException failure) {
            ToolResult error = result(AgentResult.failure(AgentResult.Status.INVALID, invalid(failure)), null);
            return Async.completed("actions.install".equals(name) ? new ToolResult(DirectResourceInstall.preflight(error.body()), true) : error);
        } catch (AgentMcpEndpoint.Failure failure) {
            if (!"actions.install".equals(name)) throw failure;
            return Async.completed(new ToolResult(DirectResourceInstall.preflight(directFailure(failure)), true));
        }
    }

    private static String invalid(RuntimeException failure) {
        String message = failure.getMessage() == null ? "" : failure.getMessage().strip();
        if (message.isEmpty() || message.length() > 1024) return "Agent Request Is Invalid Or No Longer Available";
        return "Agent Request Is Invalid Or No Longer Available. " + AgentRedaction.text(message);
    }

    private synchronized ToolResult search(JsonObject args) {
        only(args, "query", "targetId", "limit", "includeSchemas");
        boolean includeSchemas = false;
        if (args.has("includeSchemas")) {
            JsonElement value = args.get("includeSchemas");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Schema Selection Is Invalid");
            includeSchemas = value.getAsBoolean();
        }
        String query = AgentMcpEndpoint.optionalString(args, "query");
        if (query == null) throw new IllegalArgumentException("Search Query Is Required");
        String targetId = AgentMcpEndpoint.optionalString(args, "targetId");
        int limit = number(args, "limit", SEARCH_PAGE_SIZE, 1, MAX_PAGE_SIZE);
        includeSchemas = includeSchemas && limit == 1;
        EffectiveCapabilityCatalog catalog = session.catalog();
        if (targetId != null && catalog.context().target(targetId) == null) throw new IllegalArgumentException("Target Is Not In This Session");
        if (targetId == null && catalog.context().targets().size() == 1) targetId = catalog.context().targets().getFirst().id();
        projection(catalog);
        SearchQuery lookup = new SearchQuery(query, targetId, limit, includeSchemas);
        JsonObject resident = projectedSearches.get(lookup);
        if (resident != null) return searchResult(resident, includeSchemas);
        JsonArray cards = new JsonArray();
        List<EffectiveCapabilityCatalog.Match> matches = catalog.searchCapabilities(query, limit, targetId);
        int budget = SEARCH_NODES;
        int characters = SEARCH_CHARACTERS;
        JsonObject targets = new JsonObject();
        for (EffectiveCapabilityCatalog.Match match : matches) {
            AgentCapability capability = match.capability();
            boolean enabled = session.toolEnabled(capability.id());
            JsonObject item = new JsonObject();
            item.addProperty("id", capability.id());
            item.addProperty("name", capability.title());
            boolean callable = false;
            JsonObject referenced = new JsonObject();
            if (capability.targetKinds().isEmpty()) {
                String reason = match.targets().isEmpty() ? "Tool Is Unavailable" : blocked(match.targets().getFirst(), enabled);
                item.addProperty("ready", reason.isEmpty());
                callable = reason.isEmpty();
                if (!reason.isEmpty()) item.addProperty("reason", reason);
            } else if (targetId != null) {
                EffectiveCapabilityCatalog.Entry entry = catalog.entry(capability.id(), targetId);
                String reason = entry == null ? "Tool Is Unavailable" : blocked(match.targets().getFirst(), enabled);
                callable = reason.isEmpty();
                item.addProperty("ready", callable);
                if (!callable) item.addProperty("reason", reason);
                if (includeSchemas && capability.revision() == AgentCapability.Revision.REQUIRED) note(referenced, catalog.context(), targetId);
            } else {
                JsonArray ready = new JsonArray();
                for (EffectiveCapabilityCatalog.Card card : match.targets()) {
                    String reason = blocked(card, enabled);
                    if (reason.isEmpty()) {
                        callable = true;
                        if (includeSchemas) {
                            ready.add(card.targetId());
                            if (!targets.has(card.targetId())) note(referenced, catalog.context(), card.targetId());
                        }
                    }
                }
                if (includeSchemas) item.add("readyTargets", ready);
                if (callable || match.targetCount() <= match.targets().size()) item.addProperty("ready", callable);
            }
            if (includeSchemas && callable) {
                item.addProperty("summary", capability.summary());
                item.addProperty("effect", capability.effect().name());
                if (capability.risk() != AgentCapability.Risk.LOW) item.addProperty("risk", capability.risk().name());
                if (!capability.targetKinds().isEmpty()) item.addProperty("targetRequired", true);
                if (capability.idempotency() == AgentCapability.Idempotency.REQUIRED) item.addProperty("mutationRequired", true);
                if (capability.revision() == AgentCapability.Revision.REQUIRED) item.addProperty("revisionRequired", true);
                item.add("inputSchema", capability.inputSchema().json());
                if (nodes(item) + nodes(referenced) > budget || item.toString().length() + referenced.toString().length() > characters) {
                    item.remove("inputSchema");
                    item.addProperty("schemaOmitted", true);
                }
            }
            budget -= nodes(item) + nodes(referenced);
            characters -= item.toString().length() + referenced.toString().length();
            if (budget < 0 || characters < 0) break;
            cards.add(item);
            referenced.entrySet().forEach(entry -> targets.add(entry.getKey(), entry.getValue()));
        }
        JsonObject data = new JsonObject();
        data.add("capabilities", cards);
        if (!targets.isEmpty()) data.add("targets", targets);
        if (cards.size() < matches.size()) {
            data.addProperty("resultsTruncated", true);
            data.addProperty("next", "Narrow The Query Or Set targetId");
        }
        if (projectedSearches.size() >= MAX_PAGE_SIZE) projectedSearches.remove(projectedSearches.keySet().iterator().next());
        projectedSearches.put(lookup, data);
        return searchResult(data, includeSchemas);
    }

    private static ToolResult searchResult(JsonObject data, boolean includeSchemas) {
        ToolResult result = result(AgentResult.success(data), null);
        if (includeSchemas) return result;
        StringBuilder lines = new StringBuilder();
        for (JsonElement element : data.getAsJsonArray("capabilities")) {
            JsonObject card = element.getAsJsonObject();
            if (!lines.isEmpty()) lines.append('\n');
            lines.append(card.get("name").getAsString().replaceAll("\\p{Cntrl}", " ")).append(" | ").append(card.get("id").getAsString());
            if (card.has("ready")) lines.append(card.get("ready").getAsBoolean() ? " | ready" : " | unavailable");
            if (card.has("reason")) lines.append(" | ").append(card.get("reason").getAsString().replaceAll("\\p{Cntrl}", " "));
        }
        if (lines.isEmpty()) lines.append("No matching tools.");
        if (data.has("resultsTruncated")) lines.append("\nNarrow the query or set targetId.");
        return new ToolResult(result.body(), false, lines.toString());
    }

    private ToolResult context(JsonObject args) {
        only(args, "targetId", "includeTools", "limit", "offset", "catalogRevision", "catalogGeneration");
        String selected = AgentMcpEndpoint.optionalString(args, "targetId");
        boolean includeTools = false;
        if (args.has("includeTools")) {
            JsonElement value = args.get("includeTools");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("includeTools Must Be Boolean");
            includeTools = value.getAsBoolean();
        }
        if (includeTools && selected == null) throw new IllegalArgumentException("Select A targetId To List Ready Tools");
        EffectiveCapabilityCatalog catalog = session.catalog();
        int offset = offset(args, catalog);
        int limit = number(args, "limit", PAGE_SIZE, 1, MAX_PAGE_SIZE);
        JsonArray targets = new JsonArray();
        List<ContextTarget> available = projectContext(catalog).stream()
                .filter(target -> selected == null || selected.equals(target.value().get("targetId").getAsString())).toList();
        if (selected != null && available.isEmpty()) throw new IllegalArgumentException("Target Is Not In This Session");
        int total = includeTools ? available.getFirst().tools().size() : available.size();
        if (offset > total) throw new IllegalArgumentException("Context Offset Exceeds Available Results");
        int end = Math.min(total, offset + limit);
        if (includeTools) {
            ContextTarget target = available.getFirst();
            JsonObject item = target.value().deepCopy();
            JsonArray tools = new JsonArray();
            for (int i = offset; i < end; i++) tools.add(target.tools().get(i).deepCopy());
            item.add("tools", tools);
            targets.add(item);
        } else {
            for (int i = offset; i < end; i++) targets.add(available.get(i).value().deepCopy());
        }
        JsonObject data = new JsonObject();
        data.add("targets", targets);
        data.addProperty("catalogRevision", catalog.revision());
        data.addProperty("catalogGeneration", catalog.generation());
        data.addProperty("total", total);
        if (end < total) {
            JsonObject next = args.deepCopy();
            next.addProperty("offset", end);
            next.addProperty("catalogRevision", catalog.revision());
            next.addProperty("catalogGeneration", catalog.generation());
            data.add("next", next);
        }
        try {
            data.addProperty("turnExpiresInMillis", session.responseContext().authority().remainingNanos() / 1_000_000L);
        } catch (AgentException | IllegalStateException unavailable) {
            data.add("turnExpiresInMillis", JsonNull.INSTANCE);
        }
        return result(AgentResult.success(data), null);
    }

    private synchronized List<ContextTarget> projectContext(EffectiveCapabilityCatalog catalog) {
        projection(catalog);
        if (projectedTargets != null) return projectedTargets;
        List<ContextTarget> targets = new ArrayList<>();
        for (AgentTarget target : catalog.context().targets()) {
            int ready = 0;
            int unavailable = 0;
            Map<String, Integer> packs = new TreeMap<>();
            Map<String, Integer> blockers = new TreeMap<>();
            List<JsonObject> tools = new ArrayList<>();
            for (EffectiveCapabilityCatalog.Entry entry : catalog.entries()) {
                if (!entry.targetId().equals(target.id())) continue;
                if (entry.ready() && session.toolEnabled(entry.capability().id())) {
                    ready++;
                    packs.merge(entry.capability().pack(), 1, Integer::sum);
                    JsonObject tool = new JsonObject();
                    tool.addProperty("key", key(entry.capability().id()));
                    tool.addProperty("title", entry.capability().title());
                    tools.add(tool);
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
            targets.add(new ContextTarget(item, List.copyOf(tools)));
        }
        projectedTargets = List.copyOf(targets);
        return projectedTargets;
    }

    private ToolResult describe(JsonObject args) {
        only(args, "ids", "targetId", "includeOutputSchema", "catalogRevision", "catalogGeneration");
        boolean includeOutputSchema = false;
        if (args.has("includeOutputSchema")) {
            JsonElement value = args.get("includeOutputSchema");
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Output Schema Selection Is Invalid");
            includeOutputSchema = value.getAsBoolean();
        }
        JsonArray tools = new JsonArray();
        JsonObject targets = new JsonObject();
        EffectiveCapabilityCatalog catalog = session.catalog();
        pageCatalog(args, catalog);
        String selectedTarget = AgentMcpEndpoint.optionalString(args, "targetId");
        if (selectedTarget != null && catalog.context().target(selectedTarget) == null) throw new IllegalArgumentException("Target Is Not In The Current Context");
        List<String> selected = select(ids(args), catalog);
        int characters = DESCRIPTION_CHARACTERS;
        for (String capabilityId : selected) {
            AgentCapability capability = catalog.capabilities().get(capabilityId);
            JsonObject tool = project(catalog, capability, includeOutputSchema, selectedTarget);
            JsonObject referenced = new JsonObject();
            for (JsonElement id : tool.getAsJsonObject("_meta").getAsJsonArray("dev.restudio/targets")) {
                if (!targets.has(id.getAsString())) note(referenced, catalog.context(), id.getAsString());
            }
            int size = tool.toString().length() + referenced.toString().length();
            if (!tools.isEmpty() && size > characters) break;
            tools.add(tool);
            referenced.entrySet().forEach(entry -> targets.add(entry.getKey(), entry.getValue()));
            characters -= size;
        }
        JsonObject data = new JsonObject();
        data.add("tools", tools);
        data.add("targets", targets);
        data.addProperty("catalogRevision", catalog.revision());
        data.addProperty("catalogGeneration", catalog.generation());
        if (tools.size() < selected.size()) {
            JsonObject next = args.deepCopy();
            next.add("ids", strings(selected.subList(tools.size(), selected.size())));
            next.addProperty("catalogRevision", catalog.revision());
            next.addProperty("catalogGeneration", catalog.generation());
            data.add("next", next);
        }
        return result(AgentResult.success(data), null);
    }

    private Async<ToolResult> request(JsonObject args, AgentContext captured) {
        if (args.has("taskId")) {
            only(args, "taskId", "action");
            String id = AgentMcpEndpoint.string(args, "taskId");
            String action = AgentMcpEndpoint.string(args, "action");
            if ("cancel".equals(action)) return session.cancel(id).thenApply(cancelled -> {
                JsonObject data = new JsonObject();
                data.addProperty("cancelled", cancelled);
                return taskResult(captured, id, AgentResult.success(data), true);
            });
            if ("release".equals(action)) {
                JsonObject data = new JsonObject();
                data.addProperty("released", session.releaseTask(id));
                return Async.completed(result(AgentResult.success(data), null));
            }
            if (!"get".equals(action)) throw new IllegalArgumentException("Task Action Is Invalid");
            return Async.completed(taskResult(captured, id, null, true));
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
        data.add("selected", strings(capabilities.stream().map(AgentCapability::id).toList()));
        return Async.completed(result(AgentResult.success(data), null));
    }

    private synchronized JsonObject project(EffectiveCapabilityCatalog catalog, AgentCapability capability, boolean includeOutputSchema, String selectedTarget) {
        if (!capability.equals(catalog.capabilities().get(capability.id()))) throw new IllegalStateException("Capability Catalog Changed");
        projection(catalog);
        String key = capability.id() + (includeOutputSchema ? ":output" : ":input");
        JsonObject projected = projectedTools.computeIfAbsent(key, ignored -> tool(capability, includeOutputSchema)).deepCopy();
        JsonArray targets = new JsonArray();
        int count = 0;
        List<String> available = projectedToolTargets.computeIfAbsent(capability.id(), ignored -> catalog.entries().stream()
                .filter(entry -> entry.capability().id().equals(capability.id()) && entry.target() != null)
                .map(EffectiveCapabilityCatalog.Entry::targetId).toList());
        for (String targetId : available) {
            if (selectedTarget != null && !selectedTarget.equals(targetId)) continue;
            count++;
            if (targets.size() < PAGE_SIZE) targets.add(targetId);
        }
        JsonObject meta = projected.getAsJsonObject("_meta");
        meta.add("dev.restudio/targets", targets);
        if (count > targets.size()) meta.addProperty("dev.restudio/moreTargets", count - targets.size());
        return projected;
    }

    private void projection(EffectiveCapabilityCatalog catalog) {
        if (!catalog.revision().equals(projectedRevision) || !catalog.generation().equals(projectedGeneration)
                || !catalog.context().stamp().equals(projectedContextStamp)) {
            projectedTools.clear();
            projectedToolTargets.clear();
            projectedSearches.clear();
            projectedTargets = null;
            projectedRevision = catalog.revision();
            projectedGeneration = catalog.generation();
            projectedContextStamp = catalog.context().stamp();
        }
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

    private Async<ToolResult> batch(JsonObject arguments, JsonObject request, AgentContext captured) {
        only(arguments, "calls");
        JsonElement supplied = arguments.get("calls");
        if (!(supplied instanceof JsonArray calls) || calls.size() < 2 || calls.size() > MAX_BATCH_CALLS) {
            throw new IllegalArgumentException("Provide 2 To " + MAX_BATCH_CALLS + " Independent Calls");
        }
        if (declined(request)) return Async.completed(result(AgentResult.failure(AgentResult.Status.CANCELLED, "Agent Request Was Cancelled"), null));
        List<Async<ToolResult>> operations = new ArrayList<>(calls.size());
        for (JsonElement call : calls) operations.add(batchCall(call, captured));
        return Async.allOf(operations.toArray(Async<?>[]::new)).thenApply(ignored -> {
            if (!captured.sameAccess(session.context())) throw new AgentException(AgentResult.Status.STALE, "Agent Context Changed During Batch");
            JsonArray results = new JsonArray();
            List<ToolResult> completed = operations.stream().map(Async::value).toList();
            for (ToolResult operation : completed) results.add(batchItem(operation, MAX_BATCH_BYTES / calls.size()));
            JsonObject data = new JsonObject();
            data.add("results", results);
            JsonObject body = new JsonObject();
            body.addProperty("status", AgentResult.Status.SUCCEEDED.name());
            body.add("data", data);
            String text = null;
            if (completed.stream().allMatch(item -> !item.error() && item.text() != null)) {
                StringBuilder lines = new StringBuilder();
                for (int index = 0; index < results.size(); index++) {
                    if (!lines.isEmpty()) lines.append("\n\n");
                    JsonObject item = results.get(index).getAsJsonObject();
                    lines.append(index + 1).append(". ").append(item.has("text") ? item.get("text").getAsString() : "Output omitted. Narrow this read.");
                }
                text = lines.toString();
            }
            return new ToolResult(body, false, text);
        });
    }

    private Async<ToolResult> batchCall(JsonElement entry, AgentContext captured) {
        try {
            captured.authority().requireCurrent();
            if (!(entry instanceof JsonObject call)) throw new IllegalArgumentException("Batch Call Must Be An Object");
            only(call, "name", "arguments", "invocation", "approvalId");
            String name = AgentMcpEndpoint.string(call, "name");
            Async<ToolResult> operation;
            if (BATCH_ROUTERS.contains(name)) {
                only(call, "name", "arguments");
                operation = dispatch(name, AgentMcpEndpoint.object(call, "arguments", true), new JsonObject(), captured);
            } else {
                operation = callCapability(call, new JsonObject(), captured, true);
            }
            return operation.handle((value, failure) -> failure == null ? value : batchFailure(failure));
        } catch (RuntimeException failure) {
            return Async.completed(batchFailure(failure));
        }
    }

    private static ToolResult batchFailure(Throwable failure) {
        if (failure instanceof AgentException known) return result(AgentResult.failure(known.status(), AgentRedaction.text(known.getMessage())), null);
        if (failure instanceof AgentMcpEndpoint.Failure known) return result(AgentResult.failure(AgentResult.Status.INVALID, invalid(known)), null);
        if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException) {
            return result(AgentResult.failure(AgentResult.Status.INVALID, invalid((RuntimeException) failure)), null);
        }
        JsonObject error = AgentMcpEndpoint.error(JsonNull.INSTANCE, failure).getAsJsonObject("error");
        String incident = error.getAsJsonObject("data").get("incident").getAsString();
        return result(AgentResult.failure(AgentResult.Status.FAILED, "Tool Call Failed. Incident " + incident), null);
    }

    private static JsonObject batchItem(ToolResult value, int limit) {
        JsonObject body = value.body().deepCopy();
        if (value.text() != null) {
            body.remove("data");
            body.addProperty("text", value.text());
        }
        if (value.error()) body.addProperty("isError", true);
        if (AgentMcpEndpoint.fits(body, limit)) return body;
        body.remove("data");
        body.remove("text");
        body.addProperty("outputOmitted", true);
        if (AgentMcpEndpoint.fits(body, limit)) return body;
        body.remove("message");
        if (body.has("task")) {
            JsonObject task = body.getAsJsonObject("task");
            task.remove("checkpoint");
            task.remove("message");
        }
        return body;
    }

    private static void requireBatchRead(AgentCapability capability) {
        if (capability.effect() != AgentCapability.Effect.READ || capability.idempotency() != AgentCapability.Idempotency.READ_ONLY) {
            throw new IllegalArgumentException("Batch Calls Require Read-Only Capabilities. Use capabilities.call For This Tool");
        }
    }

    private Async<ToolResult> callCapability(JsonObject arguments, JsonObject request, AgentContext captured, boolean batchRead) {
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
        return invoke(AgentMcpEndpoint.string(arguments, "name"), AgentMcpEndpoint.object(arguments, "arguments", true), adapted, captured, batchRead);
    }

    private static boolean declined(JsonObject request) {
        JsonObject responses = AgentMcpEndpoint.object(request, "inputResponses", false);
        if (!responses.has("review")) return false;
        String action = AgentMcpEndpoint.string(AgentMcpEndpoint.object(responses, "review", true), "action");
        if ("decline".equals(action) || "cancel".equals(action)) return true;
        if (!"accept".equals(action)) throw new IllegalArgumentException("Input Response Is Invalid");
        return false;
    }

    private Async<ToolResult> direct(String name, JsonObject args, JsonObject request, AgentContext captured) {
        if (declined(request)) return Async.completed(result(AgentResult.failure(AgentResult.Status.CANCELLED, "Action Was Declined"), null));
        String selected = optional(args, "targetId");
        List<AgentTarget> servers = captured.targets().stream().filter(target -> "server".equals(target.kind())).toList();
        if (servers.isEmpty()) throw new AgentException(AgentResult.Status.UNAVAILABLE, "Select A Server In Regen To Use This Action");
        if (selected.isEmpty() && servers.size() > 1) throw new IllegalArgumentException("Multiple Servers Are Selected. Pass The Intended targetId From selectedServers");
        AgentTarget target = selected.isEmpty() ? servers.getFirst() : captured.target(selected);
        if (target == null || !"server".equals(target.kind())) throw new IllegalArgumentException("targetId Must Identify A Server In The Current Selection");
        String mutation = optional(args, "requestId");
        if (!mutation.isEmpty() && !UUID.fromString(mutation).toString().equals(mutation)) throw new IllegalArgumentException("requestId Must Be A Canonical UUID");
        BiFunction<String, JsonObject, Async<JsonObject>> read = (key, input) -> directCall(key, input, captured, target, "", true, false);
        Async<JsonObject> outcome = switch (name) {
            case "actions.install" -> DirectResourceInstall.install(args, read,
                    (key, input) -> directCall(key, input, captured, target, mutation, false, true));
            case "actions.installStatus" -> DirectResourceInstall.status(mutation, AgentMcpEndpoint.optionalString(args, "namespace"), read);
            case "actions.restart" -> DirectServerExecution.restart(mutation, (key, input) -> "controller.server-execution.submit".equals(key)
                    ? directCall(key, input, captured, target, mutation, false, false) : read.apply(key, input));
            case "actions.restartStatus" -> DirectServerExecution.restartStatus(mutation, AgentMcpEndpoint.string(args, "epoch"), read);
            case "actions.status" -> DirectServerExecution.status(read);
            case "actions.players" -> DirectServerReads.players(args, read);
            case "actions.console" -> DirectServerReads.console(args, read);
            case "actions.resources" -> DirectServerReads.resources(args, read);
            default -> throw new IllegalArgumentException("Unknown Direct Action");
        };
        return outcome.exceptionally(SessionMcpBridge::directFailure).thenApply(body -> {
            String status = AgentMcpEndpoint.string(body, "status");
            JsonObject safe = AgentRedaction.json(body).getAsJsonObject();
            String text = "SUCCEEDED".equals(status) ? directText(name, safe.get("data")) : null;
            return new ToolResult(safe, !"SUCCEEDED".equals(status) && !"RUNNING".equals(status), text);
        });
    }

    private static String directText(String name, JsonElement value) {
        if (!(value instanceof JsonObject data)) return null;
        return switch (name) {
            case "actions.resources" -> {
                StringBuilder text = new StringBuilder();
                for (JsonElement resource : data.getAsJsonArray("resources")) {
                    JsonObject row = resource.getAsJsonObject();
                    if (!text.isEmpty()) text.append('\n');
                    text.append(row.get("name").getAsString().replaceAll("\\p{Cntrl}", " "));
                    for (String field : List.of("id", "type", "version")) {
                        if (row.has(field)) text.append(" | ").append(row.get(field).getAsString().replaceAll("\\p{Cntrl}", " "));
                    }
                    if (row.has("enabled") && !row.get("enabled").getAsBoolean()) text.append(" | disabled");
                }
                if (text.isEmpty()) text.append(data.has("pending") ? "Inventory is loading." : "No matching installed resources.");
                else if (data.has("pending")) text.append("\nInventory is loading.");
                if (data.get("failures") instanceof JsonObject failures) failures.entrySet().forEach(entry -> text.append('\n')
                        .append(entry.getKey()).append(" | ").append(entry.getValue().getAsString().replaceAll("\\p{Cntrl}", " ")));
                if (data.has("nextOffset")) text.append("\nNext offset: ").append(data.get("nextOffset").getAsInt())
                        .append(" | revision: ").append(data.get("revision").getAsString());
                yield text.toString();
            }
            case "actions.players" -> {
                List<String> names = new ArrayList<>();
                data.getAsJsonArray("players").forEach(player -> names.add(player.getAsString().replaceAll("\\p{Cntrl}", " ")));
                String players = names.isEmpty() ? "No online players in this roster." : String.join("\n", names);
                if (data.has("onlineCount")) players += "\nOnline: " + data.get("onlineCount").getAsInt();
                if (data.has("partial")) players += "\nRoster is partial.";
                if (data.has("truncated")) players += "\nList limited.";
                yield players;
            }
            default -> null;
        };
    }

    static JsonObject directFailure(Throwable failure) {
        if (failure instanceof Async.Cancellation) return result(AgentResult.failure(AgentResult.Status.CANCELLED, "The Action Was Cancelled"), null).body();
        return batchFailure(failure).body();
    }

    private Async<JsonObject> directCall(String key, JsonObject input, AgentContext captured, AgentTarget target,
                                         String mutation, boolean read, boolean wait) {
        try {
            session.taskContext(captured);
            EffectiveCapabilityCatalog catalog = session.catalog();
            AgentContext live = catalog.context();
            AgentTarget current = live.target(target.id());
            if (!target.sameOwner(current) || !read && !captured.sameAccess(live)) {
                throw new AgentException(AgentResult.Status.STALE, "The Selected Target Changed During The Action");
            }
            List<AgentCapability> candidates = catalog.capabilities().values().stream()
                    .filter(capability -> key.equals(key(capability.id())) && catalog.entry(capability.id(), target.id()) != null).limit(2).toList();
            if (candidates.size() != 1) throw new AgentException(AgentResult.Status.UNAVAILABLE, "The Required Controller Action Is Unavailable: " + key);
            AgentCapability capability = candidates.getFirst();
            if (read) requireBatchRead(capability);
            else if (mutation.isEmpty() || capability.effect() == AgentCapability.Effect.READ
                    || capability.idempotency() != AgentCapability.Idempotency.REQUIRED) {
                throw new AgentException(AgentResult.Status.INVALID, "The Action Requires An Exact Mutation Identity");
            }
            JsonObject identity = new JsonObject();
            identity.addProperty("targetId", target.id());
            if (!read) identity.addProperty("mutationId", mutation);
            if (capability.revision() == AgentCapability.Revision.REQUIRED) identity.addProperty("expectedRevision", current.revision());
            JsonObject meta = new JsonObject();
            meta.add(INVOCATION_META, identity);
            JsonObject request = new JsonObject();
            request.add("_meta", meta);
            boolean raw = !wait;
            return invoke(capability.id(), input, request, live, read, wait, raw)
                    .handle((value, failure) -> failure == null ? value.body() : batchFailure(failure).body());
        } catch (RuntimeException failure) {
            return Async.completed(batchFailure(failure).body());
        }
    }

    private Async<ToolResult> invoke(String name, JsonObject arguments, JsonObject request, AgentContext captured, boolean batchRead) {
        return invoke(name, arguments, request, captured, batchRead, false, false);
    }

    private Async<ToolResult> invoke(String name, JsonObject arguments, JsonObject request, AgentContext captured,
                                      boolean batchRead, boolean wait, boolean raw) {
        if (declined(request)) return Async.completed(result(AgentResult.failure(AgentResult.Status.CANCELLED, "Agent Request Was Cancelled"), null));
        JsonObject meta = AgentMcpEndpoint.object(request, "_meta", false);
        JsonObject identity = AgentMcpEndpoint.object(meta, INVOCATION_META, false);
        only(identity, "targetId", "mutationId", "expectedRevision");
        AgentCapability declared = session.catalog().capabilities().get(name);
        if (batchRead) {
            if (declared == null) throw new AgentException(AgentResult.Status.UNAVAILABLE, "Tool Is Not In The Current Catalog");
            requireBatchRead(declared);
        }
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
            if (batchRead) requireBatchRead(prepared, captured);
            if (approval.state() != AgentApproval.State.APPROVED) return await(approval, captured, wait, raw);
        } else {
            prepared = session.prepare(invocation);
            if (batchRead) requireBatchRead(prepared, captured);
            if (prepared.approvalRequired()) return await(session.requestApproval(prepared), captured, wait, raw);
        }
        return execute(prepared, approvalId == null ? "" : approvalId, captured, wait, raw);
    }

    private static void requireBatchRead(PreparedInvocation prepared, AgentContext captured) {
        requireBatchRead(prepared.capability());
        if (!captured.sameAccess(prepared.context())) throw new AgentException(AgentResult.Status.STALE, "Agent Context Changed During Batch");
    }

    private Async<ToolResult> await(AgentApproval approval, AgentContext captured, boolean wait, boolean raw) {
        return session.awaitApproval(approval).thenApplyAsync(answered -> answered).thenCompose(answered -> {
            if (answered.state() != AgentApproval.State.APPROVED) return Async.completed(result(AgentResult.failure(AgentResult.Status.DENIED, "Action Was Declined In Remotely"), null));
            return execute(answered.invocation(), answered.id(), captured, wait, raw);
        });
    }

    private Async<ToolResult> execute(PreparedInvocation prepared, String approvalId, AgentContext captured, boolean wait, boolean raw) {
        AgentTask task = session.invoke(prepared, approvalId);
        if (!wait && prepared.capability().taskSupport() && task.state() == AgentTask.State.RUNNING) {
            return Async.completed(taskResult(captured, task.id(), null, false, raw));
        }
        Async<ToolResult> response = Async.pending();
        TaskScheduler.ScheduledTask timer;
        if (wait && prepared.capability().taskSupport() && task.state() == AgentTask.State.RUNNING) {
            try {
                timer = TaskSchedulers.current().schedule(() -> {
                    try { response.complete(taskResult(captured, task.id(), null, false, raw)); }
                    catch (RuntimeException failure) { response.fail(failure); }
                }, Duration.ofSeconds(12));
                response.onCancel(timer::cancel);
            } catch (RuntimeException unavailable) {
                return Async.completed(taskResult(captured, task.id(), null, false, raw));
            }
        } else timer = null;
        task.completion().whenComplete((value, failure) -> {
            if (timer != null) timer.cancel();
            if (response.isDone()) return;
            if (failure instanceof AgentException known) response.complete(result(AgentResult.failure(known.status(), known.getMessage()), null));
            else if (failure != null) response.fail(failure);
            else {
                try { response.complete(taskResult(captured, task.id(), null, false, raw)); }
                catch (AgentException known) { response.complete(result(AgentResult.failure(known.status(), known.getMessage()), null)); }
                catch (IllegalStateException stale) { response.complete(result(AgentResult.failure(AgentResult.Status.STALE, stale.getMessage()), null)); }
            }
        });
        return response;
    }

    private ToolResult taskResult(AgentContext captured, String id, AgentResult value, boolean knownId) {
        return taskResult(captured, id, value, knownId, false);
    }

    private ToolResult taskResult(AgentContext captured, String id, AgentResult value, boolean knownId, boolean raw) {
        AgentTask.Snapshot task = session.taskSnapshot(captured, id);
        if (task == null) throw new IllegalArgumentException("Task Is Unavailable");
        if (captured.authority().fence() != task.authority().fence() || captured.authority().epoch() != task.authority().epoch()
                || !captured.authority().current() || !task.authority().current()) throw new IllegalStateException("Task Authority Changed");
        if (value == null) value = task.result() == null ? AgentResult.success(new JsonObject()) : task.result();
        if (raw) return result(value, task, knownId);
        ToolResult result = result(safeResult(task, value), task, knownId);
        String text = !result.error() && value.status() == AgentResult.Status.SUCCEEDED
                ? ReSyncDiscoveryText.format(task.capabilityId(), result.body().get("data")) : null;
        if (text == null && !result.error() && "resources.search".equals(task.capabilityId())
                && !new JsonPrimitive(true).equals(task.invocation().arguments().get("resolveVersion"))
                && result.body().get("data") instanceof JsonObject data && data.get("resources") instanceof JsonArray resources) {
            StringBuilder lines = new StringBuilder();
            for (JsonElement element : resources) {
                JsonObject row = element.getAsJsonObject();
                if (!lines.isEmpty()) lines.append('\n');
                if (row.has("title")) lines.append(row.get("title").getAsString().replaceAll("\\p{Cntrl}", " ")).append(" | ");
                lines.append(row.get("id").getAsString());
                if (row.has("installed") && row.get("installed").getAsBoolean()) lines.append(" | installed");
            }
            if (lines.isEmpty()) lines.append("No matching resources.");
            if (data.get("hasMore") instanceof JsonPrimitive more && more.getAsBoolean()) lines.append("\nNext offset: ").append(data.get("nextOffset").getAsInt());
            text = lines.toString();
        }
        return text == null ? result : new ToolResult(result.body(), false, text);
    }

    private synchronized AgentResult safeResult(AgentTask.Snapshot task, AgentResult value) {
        String id = task.id();
        SafeResult resident = safeResults.get(id);
        if (resident != null && resident.source() == value) return resident.value();
        JsonElement payload = value.data();
        String message = value.message();
        if (value.status() == AgentResult.Status.SUCCEEDED && task.checkpoint() != null && task.checkpoint().receipt() != null) {
            JsonObject receipt = task.checkpoint().json().getAsJsonObject("receipt");
            if (receipt != null && receipt.equals(payload)) payload = JsonNull.INSTANCE;
            if (message.equals("SUCCEEDED")) message = "";
        }
        AgentResult safe = new AgentResult(value.status(), AgentRedaction.json(withoutEcho(payload, task.invocation())),
                AgentRedaction.text(message), value.recoveryId());
        if (safeResults.size() >= 64 && !safeResults.containsKey(id)) safeResults.remove(safeResults.keySet().iterator().next());
        safeResults.put(id, new SafeResult(value, safe));
        return safe;
    }

    private static ToolResult result(AgentResult value, AgentTask.Snapshot task) {
        return result(value, task, false);
    }

    private static ToolResult result(AgentResult value, AgentTask.Snapshot task, boolean knownId) {
        JsonObject data = new JsonObject();
        boolean running = task != null && task.state() == AgentTask.State.RUNNING;
        data.addProperty("status", running ? "RUNNING" : value.status().name());
        JsonElement payload = value.data();
        if (!payload.isJsonNull() && !(payload instanceof JsonObject object && object.isEmpty())) data.add("data", payload);
        if (!value.message().isEmpty()) data.addProperty("message", value.message());
        if (!value.recoveryId().isEmpty()) data.addProperty("recoveryId", value.recoveryId());
        if (task != null) {
            JsonObject item = new JsonObject();
            if (running && !knownId) item.addProperty("id", task.id());
            if (running && task.progress() > 0) item.addProperty("progress", task.progress());
            String message = AgentRedaction.text(task.message());
            if (!message.isEmpty() && !message.equals(value.message()) && (running || value.status() != AgentResult.Status.SUCCEEDED)) {
                item.addProperty("message", message);
            }
            if (running && !knownId && task.cancellationSupported()) item.addProperty("cancellationSupported", true);
            if (task.checkpoint() != null && !running && value.status() != AgentResult.Status.SUCCEEDED) {
                if (!knownId) item.addProperty("id", task.id());
                item.add("checkpoint", task.checkpoint().json());
            }
            if (!item.isEmpty()) data.add("task", item);
        }
        return new ToolResult(data, value.status() != AgentResult.Status.SUCCEEDED);
    }

    private static JsonElement withoutEcho(JsonElement value, AgentInvocation invocation) {
        if (!(value instanceof JsonObject object)) return value;
        if (object.size() == 0) return object;
        JsonObject arguments = invocation.arguments();
        String capability = key(invocation.capabilityId());
        if ("controller.content-v1.inventory".equals(capability)
                && new JsonPrimitive(true).equals(arguments.get("revisionOnly"))) {
            object.remove("target");
            object.remove("resources");
            if (new JsonPrimitive(false).equals(object.get("pending"))) object.remove("pending");
            if (new JsonPrimitive(false).equals(object.get("unchanged"))) object.remove("unchanged");
            if (object.get("failures") instanceof JsonObject failures && failures.isEmpty()) object.remove("failures");
        }
        for (String field : List.copyOf(object.keySet())) {
            if ("definition".equals(field) && "resync.catalog.schema".equals(capability)
                    || "nodeId".equals(field) && "resync.resource.schema".equals(capability)) continue;
            JsonElement input = arguments.get(field);
            if (input != null && !input.isJsonNull() && input.equals(object.get(field)) && !"revision".equals(field)
                    && !"status".equals(field) && !"state".equals(field)) object.remove(field);
        }
        removeEqual(object, "targetId", invocation.targetId());
        removeEqual(object, "serverId", invocation.targetId());
        removeEqual(object, "mutationId", invocation.mutationId());
        removeEqual(object, "capabilityId", invocation.capabilityId());
        removeEqual(object, "expectedRevision", invocation.expectedRevision());
        return object;
    }

    private static void removeEqual(JsonObject object, String field, String known) {
        if (!known.isEmpty() && new JsonPrimitive(known).equals(object.get(field))) object.remove(field);
    }

    private static JsonObject wire(ToolResult value) {
        JsonObject result = AgentMcpEndpoint.base();
        result.addProperty("isError", value.error());
        JsonObject data = value.body();
        result.add("content", content(value.text() == null ? data.toString() : value.text()));
        if (!AgentMcpEndpoint.fits(result, AgentMcpEndpoint.MAX_RESPONSE_BYTES - 1024)) {
            data.remove("data");
            data.addProperty("outputOmitted", true);
            data.addProperty("outputLimitBytes", AgentMcpEndpoint.MAX_RESPONSE_BYTES);
            data.addProperty("outputError", "Result Exceeds Byte Budget. Inspect The Owned Task In Remotely Or Request A Smaller Read. Do Not Replay Accepted Mutations");
            result.addProperty("isError", true);
            result.add("content", content(data.toString()));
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

    private static JsonArray content(String data) {
        JsonArray content = new JsonArray();
        JsonObject text = new JsonObject();
        text.addProperty("type", "text");
        text.addProperty("text", data);
        content.add(text);
        return content;
    }

    private static JsonObject tool(AgentCapability capability, boolean includeOutputSchema) {
        JsonObject tool = new JsonObject();
        tool.addProperty("name", capability.id());
        if (!key(capability.id()).equals(capability.id())) tool.addProperty("key", key(capability.id()));
        tool.addProperty("title", capability.title());
        tool.addProperty("description", capability.summary());
        tool.add("inputSchema", capability.inputSchema().json());
        JsonObject meta = new JsonObject();
        meta.addProperty("dev.restudio/pack", capability.pack());
        meta.addProperty("dev.restudio/risk", capability.risk().name());
        meta.addProperty("dev.restudio/mutationRequired", capability.idempotency() == AgentCapability.Idempotency.REQUIRED);
        meta.addProperty("dev.restudio/revisionRequired", capability.revision() == AgentCapability.Revision.REQUIRED);
        meta.addProperty("dev.restudio/targetRequired", !capability.targetKinds().isEmpty());
        if (includeOutputSchema) meta.add("dev.restudio/domainOutputSchema", capability.outputSchema().json());
        tool.add("_meta", meta);
        return tool;
    }

    private static JsonArray routers() {
        JsonArray tools = new JsonArray();
        JsonObject title = new JsonObject();
        title.add("title", textSchema(96));
        JsonObject rename = router(AgentSession.RENAME_TOOL, "Rename Thread", "Set A Short Title Based On The First User Message, Or Rename At The User's Request", schema(title, "title"));
        JsonObject annotations = new JsonObject();
        annotations.addProperty("readOnlyHint", false);
        annotations.addProperty("destructiveHint", false);
        annotations.addProperty("idempotentHint", true);
        annotations.addProperty("openWorldHint", false);
        rename.add("annotations", annotations);
        tools.add(rename);
        JsonObject search = new JsonObject();
        JsonObject query = textSchema(2048);
        query.addProperty("minLength", 0);
        search.add("query", query);
        JsonObject limit = new JsonObject();
        limit.addProperty("type", "integer");
        limit.addProperty("minimum", 1);
        limit.addProperty("maximum", MAX_PAGE_SIZE);
        limit.addProperty("default", SEARCH_PAGE_SIZE);
        search.add("limit", limit);
        search.add("targetId", textSchema(512));
        JsonObject schemas = new JsonObject();
        schemas.addProperty("type", "boolean");
        search.add("includeSchemas", schemas);
        tools.add(router("capabilities.search", "Find Capabilities", "Find Tool Names, IDs And Availability. Use describe For Selected IDs. includeSchemas:true Adds Inputs Only When limit Is 1", schema(search, "query")));
        JsonObject selection = new JsonObject();
        JsonObject ids = new JsonObject();
        ids.addProperty("type", "array");
        ids.addProperty("minItems", 1);
        ids.addProperty("maxItems", MAX_PAGE_SIZE);
        ids.addProperty("uniqueItems", true);
        ids.add("items", textSchema(160));
        selection.add("ids", ids);
        JsonObject description = selection.deepCopy();
        description.add("targetId", textSchema(512));
        description.add("catalogRevision", textSchema(2048));
        description.add("catalogGeneration", textSchema(2048));
        JsonObject output = new JsonObject();
        output.addProperty("type", "boolean");
        description.add("includeOutputSchema", output);
        tools.add(router("capabilities.describe", "Describe Capabilities", "Read Exact Schemas By Tool Key Or ID. Set targetId When Known. Pass next For More Results. Use The Returned name To Call A Tool", schema(description, "ids")));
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
        JsonObject contextLimit = limit.deepCopy();
        contextLimit.addProperty("default", PAGE_SIZE);
        scope.add("limit", contextLimit);
        JsonObject offset = new JsonObject();
        offset.addProperty("type", "integer");
        offset.addProperty("minimum", 0);
        offset.addProperty("maximum", 65536);
        scope.add("offset", offset);
        scope.add("catalogRevision", textSchema(2048));
        scope.add("catalogGeneration", textSchema(2048));
        tools.add(router("capabilities.context", "Read Agent Context", "List Targets Or Their Ready Tools. Set targetId For One Target And Pass next For More Results. expectedRevision Is A Workspace Revision", schema(scope)));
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
        JsonObject invocation = schema(call, "name", "arguments");
        JsonObject compatibility = router("capabilities.call", "Call A Capability", "Call The Exact Tool ID With Domain arguments And Separate invocation Metadata. Preserve Task And Recovery IDs", invocation);
        JsonObject metadata = new JsonObject();
        metadata.addProperty("dev.restudio/compatibilityCall", true);
        metadata.addProperty("dev.restudio/dynamicTools", false);
        compatibility.add("_meta", metadata);
        tools.add(compatibility);
        JsonObject calls = new JsonObject();
        calls.addProperty("type", "array");
        calls.addProperty("minItems", 2);
        calls.addProperty("maxItems", MAX_BATCH_CALLS);
        calls.add("items", invocation.deepCopy());
        JsonObject batch = new JsonObject();
        batch.add("calls", calls);
        tools.add(router("capabilities.batch", "Batch Independent Reads", "Group 2 To 8 Discovery Or Read-Only Calls. Results Keep Input Order. If Output Is Omitted, Narrow That Read Or Run It Alone", schema(batch, "calls")));
        JsonObject server = new JsonObject();
        server.add("targetId", textSchema(512));
        tools.add(router("actions.status", "Read Server Status", "Read Server State And Readiness. Omit targetId With One Selected Server", schema(server)));
        JsonObject players = server.deepCopy();
        players.add("limit", integerSchema(1, 100));
        tools.add(router("actions.players", "List Players", "List Players On The Selected Server", schema(players)));
        JsonObject console = players.deepCopy();
        console.add("from", textSchema(19));
        console.add("to", textSchema(19));
        console.add("epoch", textSchema(128));
        console.add("generation", textSchema(19));
        tools.add(router("actions.console", "Read Server Console", "Read An Inclusive Console Sequence Range. Use The Returned Epoch And Generation For The Next Page", schema(console)));
        JsonObject resources = players.deepCopy();
        resources.add("query", textSchema(256));
        resources.add("type", textSchema(64));
        resources.add("offset", integerSchema(0, 100000));
        resources.add("revision", textSchema(128));
        tools.add(router("actions.resources", "List Installed Resources", "List Installed Resources By Name Or Type. Use The Returned Revision And Offset For The Next Page", schema(resources)));
        server.add("requestId", textSchema(36));
        tools.add(router("actions.restart", "Restart Server", "Restart The Selected Server And Wait Briefly For Readiness. Supply A New UUID As requestId. If Still Running, Use actions.restartStatus", schema(server, "requestId")));
        JsonObject installStatus = server.deepCopy();
        installStatus.add("namespace", textSchema(36));
        tools.add(router("actions.installStatus", "Check Installation", "Check The Exact Install Receipt By Its Original requestId And Its namespace When Available", schema(installStatus, "requestId")));
        JsonObject restartStatus = server.deepCopy();
        restartStatus.add("epoch", textSchema(128));
        tools.add(router("actions.restartStatus", "Check Restart", "Check An Existing Restart By Its Original requestId And Returned epoch", schema(restartStatus, "requestId", "epoch")));
        server.add("name", textSchema(256));
        server.add("projectId", textSchema(256));
        server.add("provider", textSchema(128));
        server.add("type", textSchema(64));
        tools.add(router("actions.install", "Install Resource", "Install One Compatible Release By Exact name Or projectId. Defaults To A Hangar Plugin. Supply A New UUID As requestId. phase:preflight Means No Install Was Submitted", schema(server, "requestId")));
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

    private static JsonObject integerSchema(int min, int max) {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "integer");
        schema.addProperty("minimum", min);
        schema.addProperty("maximum", max);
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
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() < 1 || value.getAsJsonArray().size() > MAX_PAGE_SIZE) throw new IllegalArgumentException("Tool Selection Is Invalid");
        List<String> ids = new ArrayList<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString() || item.getAsString().length() > 160 || ids.contains(item.getAsString())) throw new IllegalArgumentException("Tool Selection Is Invalid");
            ids.add(item.getAsString());
        }
        return List.copyOf(ids);
    }

    private static int number(JsonObject args, String name, int fallback, int minimum, int maximum) {
        JsonElement value = args.get(name);
        if (value == null) return fallback;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || value.getAsDouble() != value.getAsInt() || value.getAsInt() < minimum || value.getAsInt() > maximum) {
            throw new IllegalArgumentException(name + " Must Be An Integer From " + minimum + " To " + maximum);
        }
        return value.getAsInt();
    }

    private static int offset(JsonObject args, EffectiveCapabilityCatalog catalog) {
        int offset = number(args, "offset", 0, 0, 65536);
        if (offset > 0 && (!args.has("catalogRevision") || !args.has("catalogGeneration"))) {
            throw new IllegalArgumentException("Continue With The Exact next Arguments From capabilities.context");
        }
        pageCatalog(args, catalog);
        return offset;
    }

    private static void pageCatalog(JsonObject args, EffectiveCapabilityCatalog catalog) {
        String revision = AgentMcpEndpoint.optionalString(args, "catalogRevision");
        String generation = AgentMcpEndpoint.optionalString(args, "catalogGeneration");
        if (revision == null && generation == null) return;
        if (!catalog.revision().equals(revision) || !catalog.generation().equals(generation)) {
            throw new AgentException(AgentResult.Status.STALE, "Capability Catalog Changed. Restart Discovery Without Continuation Fields");
        }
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
        if (!result.has("arguments") || result.get("arguments") instanceof JsonObject || domain.size() > 0) result.add("arguments", domain);
        if (identity.size() > 0) result.add("invocation", identity);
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

}
