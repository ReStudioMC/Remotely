package redxax.oxy.remotely.agent.resync;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Gson;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.data.flow.CoreGraphDocumentAuthoringAdapter;
import redxax.oxy.remotely.data.flow.CoreGraphAuthoringAdapter;
import redxax.oxy.remotely.data.flow.CoreGraphEditorSession;
import redxax.oxy.remotely.data.flow.ReSyncGenericDescriptorProjection;
import redxax.oxy.remotely.data.flow.ReSyncTypedInteractionProjection;
import redxax.oxy.remotely.flow.data.FlowNode;
import redxax.oxy.remotely.util.TaskSchedulers;
import java.time.Duration;
import redxax.oxy.remotely.data.flow.ReSyncCatalogPublicationProjection;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.rebase.agent.AgentAvailability;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentContribution;
import restudio.rebase.agent.AgentHandler;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentPack;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentTarget;
import restudio.rescreen.platform.Async;
import restudio.resync.contract.canonical.JsonValue;
import restudio.resync.flow.cache.CatalogCacheKey;
import restudio.resync.flow.cache.CatalogCachePublication;
import restudio.resync.flow.cache.CatalogAuthoringPublication;
import restudio.resync.flow.cache.CatalogCacheState;
import restudio.resync.flow.cache.GraphResourceState;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.canonical.CanonicalLimits;
import restudio.resync.flow.graph.FunctionBinding;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.GraphDocumentCodec;
import restudio.resync.flow.graph.GraphConnection;
import restudio.resync.flow.graph.GraphEndpoint;
import restudio.resync.flow.graph.GraphPassthrough;
import restudio.resync.flow.graph.PinValue;
import restudio.resync.flow.command.CommandGraphContract;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.function.FunctionSourceDocumentCodec;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.BranchId;
import restudio.resync.flow.identity.ConnectionId;
import restudio.resync.flow.identity.NodeInstanceId;
import restudio.resync.flow.identity.PinId;
import restudio.resync.flow.identity.RepeatableElementId;
import restudio.resync.flow.identity.NodeId;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceTypeId;
import restudio.resync.flow.protocol.CanonicalPayload;
import restudio.resync.flow.protocol.ProtocolBody;
import restudio.resync.flow.protocol.ProtocolEnvelope;
import restudio.resync.flow.protocol.ResourceActivationState;
import restudio.resync.flow.protocol.ResourceAuthoringQuery;
import restudio.resync.flow.protocol.ResourceCreateRequest;
import restudio.resync.flow.protocol.ResourceListRequest;
import restudio.resync.flow.protocol.ResourceLoadRequest;
import restudio.resync.flow.protocol.ResourceOperation;
import restudio.resync.flow.protocol.ResourcePresentationIntent;
import restudio.resync.flow.protocol.ResourceSaveRequest;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ResourceKey;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.type.TypedValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.function.BooleanSupplier;
import java.util.UUID;
import java.util.function.Function;

public final class ReSyncAgentTools implements AutoCloseable {
    private static final int MAX_TARGETS = 8;
    private static final int MAX_RESOURCES = 4096;
    private static final int MAX_PAYLOAD = 32768;
    private static final int MAX_OUTPUT_BYTES = 65536;
    private static final CanonicalLimits READ_LIMITS = new CanonicalLimits(MAX_PAYLOAD, MAX_PAYLOAD, 32, 8192,
        MAX_PAYLOAD, MAX_PAYLOAD, 128, 128, 4096, 38, 18, true);
    private static final String SCOPE = "Authoritative Graph Resources";
    private static final Gson JSON = new Gson();
    private final Function<String, ReSyncFlowClient> clients;
    private final ReSyncAccess access;
    private final Map<String, Lane> lanes = new LinkedHashMap<>();
    private final AgentContribution contribution;
    private volatile boolean closed;
    private int active;

    public ReSyncAgentTools(Function<String, ReSyncFlowClient> clients) {
        this(new ReSyncAccess() {
            @Override public ReSyncFlowClient current(String id) { return clients.apply(id); }
            @Override public String unavailableReason(String id) { return current(id) == null ? "No ReSync connection is available" : ""; }
            @Override public Async<ReSyncFlowClient> acquire(String id, BooleanSupplier admission) {
                return Async.completed(admission.getAsBoolean() ? current(id) : null);
            }
        });
    }

    public ReSyncAgentTools(ReSyncAccess access) {
        this.access = Objects.requireNonNull(access, "access");
        this.clients = access::current;
        List<AgentHandler> handlers = new ArrayList<>();
        for (Tool tool : Tool.values()) handlers.add(new Handler(tool));
        contribution = new AgentContribution(List.of(new AgentPack("resync", "ReSync",
            "Create, edit and inspect ReSync graphs through their authoritative server.", AgentPack.Policy.ENABLED)), handlers);
    }

    public AgentContribution contribution() {
        return contribution;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        lanes.values().forEach(Lane::close);
        lanes.clear();
    }

    private synchronized Lane lane(AgentTarget target, ReSyncFlowClient client) {
        if (closed) throw new Rejected(AgentResult.Status.UNAVAILABLE, "ReSync agent tools are closed.");
        Lane lane = lanes.get(target.id());
        if (lane != null && lane.client != client) {
            lane.close();
            lanes.remove(target.id());
            lane = null;
        }
        if (lane == null) {
            if (lanes.size() == MAX_TARGETS) {
                String first = lanes.keySet().iterator().next();
                lanes.remove(first).close();
            }
            lane = new Lane(client);
            lanes.put(target.id(), lane);
        }
        return lane;
    }

    private Fence fence(AgentTarget target, ReSyncFlowClient client) {
        synchronized (this) {
            if (closed) throw new Rejected(AgentResult.Status.UNAVAILABLE, "ReSync agent tools are closed.");
        }
        if (target == null) throw new Rejected(AgentResult.Status.UNAVAILABLE, "Select a ReSync server first.");
        if (client == null) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The selected server has no current ReSync client. Retry the request to acquire its connection.");
        if (clients.apply(target.id()) != client) {
            throw new Rejected(AgentResult.Status.STALE, "The selected ReSync client changed.");
        }
        if (target.connectionGeneration().length() > 512) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The ReSync connection identity exceeds the supported size.");
        ReSyncFlowClient.HandshakeObservation connection = client.handshakeObservation();
        if (!client.isConnectedState() || !connection.authenticated() || connection.activeGeneration() < 0) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The selected ReSync connection is not authenticated and ready.");
        }
        if (!ReSyncFlowClient.catalogAuthorityAllowsTypedDescriptorResolution(client.catalogAuthority())) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE,
                client.catalogAuthorityDiagnostic().orElse("An acknowledged typed ReSync catalog is required."));
        }
        ReSyncCatalogPublicationProjection.Snapshot catalog = client.catalogPublicationProjection().active()
            .orElseThrow(() -> new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged ReSync catalog is unavailable."));
        CatalogCacheKey key = catalog.publication().key();
        if (!client.catalogPublicationProjection().acknowledgedKey().filter(key::equals).isPresent()) {
            throw new Rejected(AgentResult.Status.STALE, "The ReSync catalog acknowledgement changed.");
        }
        long epoch = client.resourceRevisionReconciler().authorityEpoch(key.serverId().canonicalText());
        if (epoch < 1) throw new Rejected(AgentResult.Status.UNAVAILABLE, "No authoritative ReSync resource epoch has been acknowledged.");
        return new Fence(target.connectionGeneration(), connection.activeGeneration(), epoch, key, catalog.publication().revision());
    }

    private Async<AgentResult> execute(Tool tool, AgentContext context, AgentTarget target, AgentInvocation invocation,
                                       ReSyncFlowClient client, Fence before) {
        BooleanSupplier admitted = () -> {
            try {
                return context.authority().current() && !closed && clients.apply(target.id()) == client && before.equals(fence(target, client));
            } catch (RuntimeException failure) { return false; }
        };
        Lane lane = lane(target, client);
        JsonObject args = invocation.arguments();
        if (tool == Tool.SEARCH) {
            Async<Void> hydration = Async.completed(null);
            for (String type : text(args, "type", "").isEmpty() ? List.of("flow", "function", "command") : List.of(args.get("type").getAsString())) {
                if (lane.hydrated(before, type)) continue;
                ResourceListRequest request = new ResourceListRequest(ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(type)), null, 100, null);
                hydration = hydration.thenCompose(ignored -> client.requestCoreResource(request, admitted).thenAccept(response -> lane.hydrate(before, type)));
            }
            return hydration.thenApplyAsync(ignored -> perform(tool, context, target, invocation));
        }
        if (Set.of(Tool.READ, Tool.SCHEMA, Tool.REFERENCES).contains(tool)) {
            ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
            if (client.coreGraphResourceCache().state(resource).isPresent()) return Async.supplyAsync(() -> perform(tool, context, target, invocation));
            return client.requestCoreResource(new ResourceLoadRequest(resource), admitted).thenApplyAsync(response -> perform(tool, context, target, invocation));
        }
        if (tool == Tool.CATALOG || tool == Tool.DEFINITION) {
            return Async.supplyAsync(() -> checked(target, client, before, catalog(lane, before, args, tool == Tool.DEFINITION)));
        }
        if (tool == Tool.TEMPLATE) return template(lane, before, target, client, args, admitted);
        if (tool == Tool.EDIT) {
            ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
            Async<Void> loaded = Async.completed(null);
            if ((!args.has("document") || !"0".equals(args.get("expectedRevision").getAsString()))
                && client.coreGraphResourceCache().state(resource).isEmpty()) {
                loaded = client.requestCoreResource(new ResourceLoadRequest(resource), admitted).thenAccept(ignored -> {});
            }
            return loaded.thenApplyAsync(ignored -> {
                if (!admitted.getAsBoolean()) throw new Rejected(AgentResult.Status.STALE, "The draft authority changed.");
                JsonObject result = edit(lane, before, args);
                if (!admitted.getAsBoolean()) throw new Rejected(AgentResult.Status.STALE, "The draft authority changed.");
                return checked(target, client, before, result);
            });
        }
        if (tool == Tool.PLAN) {
            return Async.supplyAsync(() -> checked(target, client, before, preparePlan(lane, before, context, target, args)));
        }
        if (tool == Tool.STATUS) {
            ResourceAuthoringQuery query = new ResourceAuthoringQuery(ResourceAuthoringQuery.Kind.STATUS,
                new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString())),
                0L, UUID.fromString(args.get("mutationId").getAsString()), null);
            return client.requestResourceAuthoring(query, admitted).thenApplyAsync(response -> checked(target, client, before, queryResult(response)));
        }
        if (tool == Tool.DIAGNOSTICS) {
            ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
            Async<?> loaded = client.coreGraphResourceCache().state(resource).isPresent() ? Async.completed(null)
                : client.requestCoreResource(new ResourceLoadRequest(resource), admitted);
            return loaded.thenCompose(ignored -> Async.supplyAsync(() -> {
                GraphResourceState state = client.coreGraphResourceCache().state(resource).orElseThrow();
                requireCurrent(lane, before, state);
                if (state.tombstone() || !Long.toString(state.revision()).equals(invocation.expectedRevision())) {
                    throw new Rejected(AgentResult.Status.CONFLICT, "Read the current live resource revision before requesting diagnostics.");
                }
                Object document = state.functionSourceDocument() == null ? state.graphDocument() : state.functionSourceDocument();
                UUID mutation = UUID.randomUUID();
                var payload = ResourcePayloadCodecs.json().canonicalize(client.prepareCoreGraphPayload(
                    ReSyncResourceType.byTypeId(resource.resourceType().value()), document, state.revision(), mutation, state.activationState()));
                return new ResourceAuthoringQuery(ResourceAuthoringQuery.Kind.SAVE, resource, state.revision(), mutation, payload);
            }).thenCompose(query -> client.requestResourceAuthoring(query, admitted))
                .thenApplyAsync(response -> checked(target, client, before, queryResult(response))));
        }
        Plan plan = lane.plan(args.get("planId").getAsString());
        requirePlan(plan, before, context, target, lane);
        if (tool == Tool.VALIDATE) {
            ResourceAuthoringQuery query = new ResourceAuthoringQuery(plan.create ? ResourceAuthoringQuery.Kind.CREATE : ResourceAuthoringQuery.Kind.SAVE,
                plan.resource, plan.expectedRevision, plan.mutationId, plan.payload);
            return client.requestResourceAuthoring(query, admitted).thenApplyAsync(response -> {
                requirePlan(plan, before, context, target, lane);
                JsonObject result = queryResult(response);
                if (result.has("valid") && result.get("valid").getAsBoolean()) lane.validated(plan);
                result.addProperty("planId", plan.id);
                return checked(target, client, before, result);
            });
        }
        if (!lane.isValidated(plan) || !plan.mutationId.toString().equals(invocation.mutationId())
            || !Long.toString(plan.expectedRevision).equals(invocation.expectedRevision())
            || !plan.resource.key().canonicalText().equals(args.get("resourceKey").getAsString())
            || !plan.payload.checksum().canonicalText().equals(args.get("payloadHash").getAsString())
            || !plan.operation().equals(args.get("operation").getAsString())
            || !plan.activation.wireName().equals(args.get("activationState").getAsString())
            || !plan.displayName().equals(args.get("displayName").getAsString())
            || !plan.path().equals(args.get("path").getAsString())) {
            throw new Rejected(AgentResult.Status.STALE, "Apply requires the exact validated plan, mutation identity, revision and effects.");
        }
        ResourceOperation operation = plan.create ? new ResourceCreateRequest<>(plan.resource, plan.payload, plan.mutationId, plan.presentation)
            : new ResourceSaveRequest<>(plan.resource, plan.expectedRevision, plan.payload, plan.mutationId);
        return client.requestCoreResource(operation, plan.expectedRevision, admitted).thenApplyAsync(response -> {
            JsonObject result = stamp(before);
            result.addProperty("planId", plan.id);
            result.addProperty("resourceKey", plan.resource.key().canonicalText());
            result.addProperty("mutationId", plan.mutationId.toString());
            result.addProperty("revision", Long.toString(response.revision()));
            result.addProperty("payloadHash", response.payloadHash() == null ? "" : response.payloadHash().canonicalText());
            result.addProperty("status", response.status().name().toLowerCase(Locale.ROOT));
            result.addProperty("durable", response.kind() == ProtocolEnvelope.Kind.ACK
                && (response.status() == ProtocolEnvelope.Status.OK || response.status() == ProtocolEnvelope.Status.ACCEPTED));
            if (response.kind() == ProtocolEnvelope.Kind.CONFLICT) return new AgentResult(AgentResult.Status.CONFLICT, result,
                "The authoritative head changed. Read it and prepare a new plan.", "");
            return checked(target, client, before, result);
        });
    }

    private static AgentResult failure(AgentContext context, Throwable failure) {
        if (!context.authority().current()) return AgentResult.failure(AgentResult.Status.STALE,
            "The original ReSync target authority changed. Start a new request for the current target.");
        return failure(failure);
    }

    private static AgentResult failure(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        if (cause instanceof Rejected rejected) return AgentResult.failure(rejected.status, rejected.getMessage());
        if (cause instanceof ReSyncAccess.AcquisitionFailure rejected) {
            return AgentResult.failure(rejected.kind() == ReSyncAccess.AcquisitionFailure.Kind.AUTHORITY_CHANGED
                ? AgentResult.Status.STALE : AgentResult.Status.UNAVAILABLE, rejected.getMessage());
        }
        return AgentResult.failure(cause instanceof IllegalArgumentException ? AgentResult.Status.INVALID : AgentResult.Status.UNAVAILABLE,
            cause.getMessage() == null ? "ReSync did not confirm a terminal result. Query the same mutation identity before retrying." : cause.getMessage());
    }

    private AgentResult checked(AgentTarget target, ReSyncFlowClient client, Fence before, JsonObject result) {
        if (!before.equals(fence(target, client))) throw new Rejected(AgentResult.Status.STALE, "The ReSync authority or catalog changed during the request.");
        if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_BYTES) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The result exceeds the bounded output size. Request a smaller page.");
        }
        return AgentResult.success(result);
    }

    private static JsonObject queryResult(ProtocolEnvelope<Map<String, Object>> response) {
        if (!(response.body() instanceof ProtocolBody.ControlResponse control)) throw new Rejected(AgentResult.Status.FAILED, "The server returned no authoring result.");
        return JSON.toJsonTree(control.values()).getAsJsonObject();
    }

    private JsonObject catalog(Lane lane, Fence before, JsonObject args, boolean exact) {
        String query = text(args, exact ? "definition" : "query", "").toLowerCase(Locale.ROOT);
        if (!exact && query.equals("*")) query = "";
        List<CatalogRow> definitions = lane.catalog(before);
        JsonObject result = stamp(before);
        JsonArray rows = new JsonArray();
        int limit = integer(args, "limit", 20);
        String after = text(args, "after", "");
        String next = "";
        boolean complete = true;
        for (CatalogRow row : definitions) {
            if (exact ? !row.key.equals(text(args, "definition", "")) : row.key.compareTo(after) <= 0 || !row.search.contains(query)) continue;
            if (rows.size() == limit) { complete = false; break; }
            JsonObject value = new JsonObject();
            value.addProperty("definition", row.key);
            value.addProperty("revision", Long.toString(row.entry.revision()));
            if (exact) value.addProperty("descriptor", lane.descriptor(before, row.entry));
            else {
                value.addProperty("name", row.name);
                value.addProperty("description", row.description);
            }
            rows.add(value);
            next = row.key;
        }
        if (exact && rows.isEmpty()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "No readable definition with this exact identity is in the acknowledged catalog.");
        result.add("definitions", rows);
        result.addProperty("complete", complete);
        result.addProperty("next", complete ? "" : next);
        return result;
    }

    private Async<AgentResult> template(Lane lane, Fence before, AgentTarget target, ReSyncFlowClient client,
                                        JsonObject args, BooleanSupplier admission) {
        ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
        Async<AgentResult> result = Async.pending();
        CoreGraphDocumentAuthoringAdapter[] holder = new CoreGraphDocumentAuthoringAdapter[1];
        holder[0] = new CoreGraphDocumentAuthoringAdapter((id, request, consumer) -> client.requestAuthoringTemplate(id, request, response -> {
            consumer.accept(response);
            try {
                if (!admission.getAsBoolean()) throw new Rejected(AgentResult.Status.STALE, "The draft authority changed.");
                CoreGraphDocumentAuthoringAdapter.DraftResult accepted = holder[0].completed(id).orElseThrow();
                if (!accepted.accepted()) throw new Rejected(AgentResult.Status.INVALID, accepted.reason());
                JsonObject value = stamp(before);
                value.addProperty("resourceKey", resource.key().canonicalText());
                ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
                if (type == null || !type.isGraph()) throw new Rejected(AgentResult.Status.INVALID, "A Flow, Function Or Command Key Is Required");
                value.addProperty("defaultFolder", type.defaultFolder());
                value.addProperty("createPath", FlowManager.canonicalResourcePath(type, resource.id(), type.defaultFolder()));
                value.addProperty("authoringChecksum", accepted.authoringPublicationChecksum().canonicalText());
                value.addProperty("document", accepted.editorSession().canonicalPayloadJson());
                value.addProperty("format", accepted.draft().functionSourceDocument() == null ? "graph-document" : "function-source");
                value.addProperty("next", "Use resync.catalog.search and resync.catalog.schema to choose exact definitions and pins. Pass this document to resync.graph.edit with expectedRevision 0 and semantic operations, then use its returned document in resync.graph.plan. Do not invent canonical node JSON.");
                result.complete(checked(target, client, before, value));
            } catch (RuntimeException failure) { result.complete(failure(failure)); }
        }), ignored -> client.activeCatalogAuthoringPublication());
        var request = holder[0].requestTemplate(resource, client.activeCatalogAuthoringPublication().orElseThrow());
        if (request.status() != CoreGraphDocumentAuthoringAdapter.RequestStatus.REQUESTED) {
            result.complete(AgentResult.failure(AgentResult.Status.UNAVAILABLE, request.reason()));
        }
        return Async.withTimeout(result, TaskSchedulers.current(), Duration.ofSeconds(35L));
    }

    private JsonObject edit(Lane lane, Fence before, JsonObject args) {
        ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
        ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
        if (type == null || !type.isGraph()) throw new IllegalArgumentException("A Flow, Function or Command key is required");
        long expected = Long.parseLong(args.get("expectedRevision").getAsString());
        GraphResourceState state = lane.client.coreGraphResourceCache().state(resource).orElse(null);
        ResourceStamp baseline = state == null ? null : ResourceStamp.of(state);
        if (state != null) {
            requireCurrent(lane, before, state);
            if (state.tombstone() || state.revision() != expected) throw new Rejected(AgentResult.Status.CONFLICT, "Read the current resource revision before editing its draft.");
        } else if (expected != 0L || !args.has("document")) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "Read the saved resource first, or supply an authoritative new template with expectedRevision 0.");
        }
        DraftCatalog catalog = lane.draftCatalog(before);
        Object document;
        if (args.has("document")) {
            JsonValue input = CanonicalJson.parseTree(args.get("document").getAsString(), READ_LIMITS);
            document = type == ReSyncResourceType.FUNCTION ? FunctionSourceDocumentCodec.INSTANCE.decode(input) : GraphDocumentCodec.INSTANCE.decode(input);
        } else {
            document = type == ReSyncResourceType.FUNCTION ? state.functionSourceDocument() : state.graphDocument();
        }
        GraphDocument graph = document instanceof GraphDocument value ? value : document instanceof FunctionSourceDocument source ? source.graph() : null;
        if (graph == null || !graph.resource().equals(resource) || graph.revision() != expected
            || !graph.catalogBinding().equals(before.catalog().catalogBinding())) {
            throw new Rejected(AgentResult.Status.CONFLICT, "Draft identity, revision and catalog must match the exact selected resource.");
        }
        if (!catalog.capabilities().containsAll(graph.requiredCapabilities())) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The draft requires capabilities unavailable in the acknowledged authoring catalog.");
        }
        CoreGraphEditorSession session = document instanceof FunctionSourceDocument source
            ? new CoreGraphEditorSession(source, graph.catalogBinding(), catalog.checksum(), catalog.capabilities(), catalog.publication().editCapabilities())
            : new CoreGraphEditorSession(graph, graph.catalogBinding(), catalog.checksum(), catalog.capabilities(), catalog.publication().editCapabilities());
        CoreGraphAuthoringAdapter adapter = new CoreGraphAuthoringAdapter();
        CoreGraphAuthoringAdapter.Context authoring = CoreGraphAuthoringAdapter.Context.strict(type, resource, graph.catalogBinding(), graph.schemaVersion(), catalog.entries().values(), expected);
        Map<String, NodeInstanceId> aliases = new LinkedHashMap<>();
        JsonArray added = new JsonArray();
        for (var operation : args.getAsJsonArray("operations")) {
            JsonObject op = operation.getAsJsonObject();
            switch (op.get("op").getAsString()) {
                case "addNode" -> {
                    String ref = op.get("ref").getAsString();
                    if (aliases.containsKey(ref)) throw new IllegalArgumentException("Node refs must be unique within the edit request");
                    ContractRef<NodeId> definition = ContractRef.parseCanonicalText(op.get("definition").getAsString(), NodeId::of);
                    var descriptor = catalog.definition(definition);
                    if (protectedNode(type, catalog, definition)) throw new IllegalArgumentException("Command start and function boundary nodes are managed by their resource template");
                    Map<String, Object> values = new LinkedHashMap<>();
                    if (op.has("valuesJson")) {
                        JsonValue parsed = CanonicalJson.parseTree(op.get("valuesJson").getAsString(), READ_LIMITS);
                        if (!(parsed instanceof JsonValue.JsonObject object)) throw new IllegalArgumentException("valuesJson must be a JSON object keyed by input pin IDs");
                        for (var value : object.values().entrySet()) {
                            requirePin(descriptor, value.getKey(), true);
                            values.put(value.getKey(), value.getValue().toJava());
                        }
                    }
                    NodeInstanceId identity = NodeInstanceId.interactive();
                    GraphNode node = adapter.createNode(identity, new FlowNode(flowType(definition), op.has("x") ? op.get("x").getAsDouble() : 0, op.has("y") ? op.get("y").getAsDouble() : 0, values), authoring);
                    session.addNode(node, catalog.entries().get(definition).requiredCapabilities());
                    aliases.put(ref, identity);
                    JsonObject row = new JsonObject();
                    row.addProperty("ref", ref);
                    row.addProperty("nodeId", identity.canonicalText());
                    row.addProperty("definition", definition.canonicalText());
                    added.add(row);
                }
                case "setInput" -> {
                    GraphNode node = draftNode(session, aliases, op.get("node").getAsString());
                    var descriptor = catalog.definition(node.definition());
                    requireVersion(node, descriptor);
                    String pin = op.get("pin").getAsString();
                    requirePin(descriptor, pin, true);
                    Map<String, Object> values = new LinkedHashMap<>();
                    values.put(pin, CanonicalJson.parseTree(op.get("valueJson").getAsString(), READ_LIMITS).toJava());
                    GraphNode material = adapter.createNode(node.instanceId(), new FlowNode(flowType(node.definition()), node.x(), node.y(), values), authoring);
                    PinId identity = PinId.of(pin);
                    PinValue value = material.values().get(identity);
                    if (value == null) throw new IllegalArgumentException("The catalog could not author this input value");
                    PinValue previous = node.values().get(identity);
                    TypedValue typed = value.value();
                    if (previous != null) {
                        if (!previous.value().type().equals(typed.type())) throw new Rejected(AgentResult.Status.STALE, "The input type changed. Refresh the graph before editing it.");
                        typed = new TypedValue(typed.type(), typed.state(), typed.variantId(), typed.value(), typed.locator(), previous.value().unknown());
                    }
                    session.setNodeValue(node.instanceId(), identity, typed);
                }
                case "connect" -> {
                    GraphEndpoint source = draftEndpoint(session, aliases, catalog, op.getAsJsonObject("source"), false);
                    GraphEndpoint target = draftEndpoint(session, aliases, catalog, op.getAsJsonObject("target"), true);
                    if (draftGraph(session).connections().stream().anyMatch(value -> value.source().equals(source) && value.target().equals(target))) throw new IllegalArgumentException("This exact connection already exists");
                    session.addConnection(new GraphConnection(ConnectionId.interactive(), source, target));
                }
                case "removeNode" -> {
                    GraphNode node = draftNode(session, aliases, op.get("node").getAsString());
                    catalog.definition(node.definition());
                    if (protectedNode(type, catalog, node.definition())) throw new IllegalArgumentException("Command start and function boundary nodes cannot be removed from this draft");
                    session.removeNode(node.instanceId());
                }
                case "disconnect" -> {
                    ConnectionId identity = ConnectionId.parseCanonicalText(op.get("connectionId").getAsString());
                    if (draftGraph(session).connections().stream().noneMatch(value -> value.connectionId().equals(identity))) throw new IllegalArgumentException("This connection is absent from the draft");
                    session.setPassthroughs(draftGraph(session).passthroughs().stream().map(value -> new GraphPassthrough(value.nodeId(), value.inputPin(),
                        value.connectionIds().stream().filter(connection -> !connection.equals(identity)).toList(), value.unknown())).toList());
                    session.removeConnection(identity);
                }
                default -> throw new IllegalArgumentException("Unknown semantic draft operation");
            }
            if (session.canonicalPayloadBytes().length > MAX_PAYLOAD) throw new IllegalArgumentException("The edited draft exceeds 32768 bytes. Use a smaller graph");
        }
        if (!Objects.equals(baseline, lane.client.coreGraphResourceCache().state(resource).map(ResourceStamp::of).orElse(null))
            || !catalog.checksum().equals(lane.client.activeCatalogAuthoringChecksum().orElse(null))) {
            throw new Rejected(AgentResult.Status.STALE, "The resource or authoring catalog changed while editing. Start from the current draft baseline.");
        }
        JsonObject result = stamp(before);
        result.addProperty("resourceKey", resource.key().canonicalText());
        result.addProperty("expectedRevision", Long.toString(expected));
        result.addProperty("authoringChecksum", catalog.checksum().canonicalText());
        result.addProperty("document", session.canonicalPayloadJson());
        result.addProperty("format", session.isFunction() ? "function-source" : "graph-document");
        result.add("addedNodes", added);
        result.addProperty("next", "This edits only a draft. Keep this exact document for further resync.graph.edit calls or resync.graph.plan with the same expectedRevision. Then validate and apply the plan. Server validation remains required for connection types and runtime behavior.");
        return result;
    }

    private static GraphDocument draftGraph(CoreGraphEditorSession session) {
        return session.isFunction() ? session.functionSourceDocument().graph() : session.graphDocument();
    }

    private static String flowType(ContractRef<NodeId> definition) {
        return definition.owner().canonicalText() + ":" + definition.id().canonicalText();
    }

    private static GraphNode draftNode(CoreGraphEditorSession session, Map<String, NodeInstanceId> aliases, String ref) {
        NodeInstanceId identity = aliases.get(ref);
        if (identity == null) identity = NodeInstanceId.parseCanonicalText(ref);
        for (GraphNode node : draftGraph(session).nodes()) if (node.instanceId().equals(identity)) return node;
        throw new IllegalArgumentException("The node is absent from this draft: " + ref);
    }

    private static boolean protectedNode(ReSyncResourceType type, DraftCatalog catalog, ContractRef<NodeId> definition) {
        return type == ReSyncResourceType.COMMAND && CommandGraphContract.isAnyStart(definition)
            || type == ReSyncResourceType.FUNCTION && catalog.projection().functionBoundary(definition).isPresent();
    }

    private static void requireVersion(GraphNode node, ReSyncGenericDescriptorProjection.Projection definition) {
        Object version = definition.descriptor().get("schemaVersion");
        if (!(version instanceof Number value) || value.intValue() != node.definitionVersion()) throw new Rejected(AgentResult.Status.STALE, "The node definition version changed. Refresh the graph before editing it.");
    }

    private static void requirePin(ReSyncGenericDescriptorProjection.Projection definition, String pin, boolean input) {
        if (definition.pin(pin, input).isEmpty()) throw new IllegalArgumentException("No acknowledged " + (input ? "input" : "output") + " pin named " + pin + " exists on " + definition.definitionKey().canonicalText());
    }

    private static GraphEndpoint draftEndpoint(CoreGraphEditorSession session, Map<String, NodeInstanceId> aliases,
                                                DraftCatalog catalog, JsonObject args, boolean input) {
        GraphNode node = draftNode(session, aliases, args.get("node").getAsString());
        var descriptor = catalog.definition(node.definition());
        requireVersion(node, descriptor);
        PinId pin = PinId.of(args.get("pin").getAsString());
        requirePin(descriptor, pin.canonicalText(), input);
        RepeatableElementId element = args.has("elementId") ? RepeatableElementId.parseCanonicalText(args.get("elementId").getAsString()) : null;
        BranchId branch = args.has("branchId") ? BranchId.of(args.get("branchId").getAsString()) : null;
        if (element != null && node.repeatables().stream().flatMap(value -> value.elements().stream()).noneMatch(value -> value.elementId().equals(element))) throw new IllegalArgumentException("The repeatable element is absent from this node");
        if (branch != null && node.branches().stream().noneMatch(value -> value.branchId().equals(branch))) throw new IllegalArgumentException("The branch is absent from this node");
        return new GraphEndpoint(node.instanceId(), pin, element, branch);
    }

    private JsonObject preparePlan(Lane lane, Fence before, AgentContext context, AgentTarget target, JsonObject args) {
        if (!lane.client.resourceAuthoringAvailable()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "This ReSync server does not advertise graph validation and durable mutation lookup.");
        ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
        ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
        if (type == null || !type.isGraph()) throw new IllegalArgumentException("A Flow, Function or Command key is required");
        boolean create = args.get("operation").getAsString().equals("create");
        if (!create && (!args.get("displayName").getAsString().isEmpty() || !args.get("path").getAsString().isEmpty())) {
            throw new IllegalArgumentException("Saving a document requires empty displayName and path. Creation owns presentation intent");
        }
        long expected = Long.parseLong(args.get("expectedRevision").getAsString());
        UUID mutation = args.has("mutationId") ? UUID.fromString(args.get("mutationId").getAsString()) : UUID.randomUUID();
        JsonValue input = CanonicalJson.parseTree(args.get("document").getAsString());
        Object document = type == ReSyncResourceType.FUNCTION ? FunctionSourceDocumentCodec.INSTANCE.decode(input) : GraphDocumentCodec.INSTANCE.decode(input);
        GraphDocument graph = document instanceof GraphDocument value ? value : ((FunctionSourceDocument) document).graph();
        if (!resource.equals(graph.resource()) || !before.catalog().catalogBinding().equals(graph.catalogBinding())
            || graph.revision() != expected) throw new Rejected(AgentResult.Status.CONFLICT, "Document identity, revision and catalog must match the exact proposed baseline.");
        ResourceActivationState activation = ResourceActivationState.valueOf(args.get("activationState").getAsString().toUpperCase(Locale.ROOT));
        ResourcePresentationIntent presentation = create ? new ResourcePresentationIntent(args.get("displayName").getAsString(), args.get("path").getAsString(), 0) : null;
        CanonicalPayload<Map<String, Object>> payload = ResourcePayloadCodecs.json().canonicalize(lane.client.prepareCoreGraphPayload(type, document, expected, mutation, activation));
        if (CanonicalJson.canonicalBytes(payload.value()).length > ResourceAuthoringQuery.MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("The prepared graph exceeds the payload limit");
        String authoring = lane.client.activeCatalogAuthoringChecksum().orElseThrow().canonicalText();
        ResourceStamp baseline = lane.client.coreGraphResourceCache().state(resource).map(ResourceStamp::of).orElse(null);
        if (!create && (baseline == null || baseline.revision != expected)) throw new Rejected(AgentResult.Status.CONFLICT, "Load the exact authoritative resource revision before preparing an edit.");
        String id = CanonicalJson.sha256("agent.resync.plan", List.of(context.userId(), context.sessionId(), target.id(),
            target.connectionGeneration(), before.catalog().canonicalText(), Long.toString(before.catalogRevision()), authoring,
            Long.toString(before.authorityEpoch()), resource.canonicalText(), Long.toString(expected), mutation.toString(),
            context.stamp().grantRevision(), context.stamp().policyRevision(),
            payload.checksum().canonicalText(), create ? List.of(presentation.displayName(), presentation.path(), presentation.sortOrder()) : List.of()));
        Plan plan = new Plan(id, before, context.userId(), context.sessionId(), target.id(), resource, expected, mutation,
            payload, create, presentation, activation, authoring, baseline, context.authority());
        lane.store(plan);
        JsonObject result = stamp(before);
        result.addProperty("planId", id);
        result.addProperty("resourceKey", resource.key().canonicalText());
        result.addProperty("operation", plan.operation());
        result.addProperty("expectedRevision", Long.toString(expected));
        result.addProperty("mutationId", mutation.toString());
        result.addProperty("payloadHash", payload.checksum().canonicalText());
        result.addProperty("activationState", activation.wireName());
        result.addProperty("displayName", plan.displayName());
        result.addProperty("path", plan.path());
        result.addProperty("validated", false);
        result.addProperty("next", "Validate this plan, then apply the exact returned plan identity and effects with the same mutation identity and expected revision.");
        return result;
    }

    private static void requirePlan(Plan plan, Fence before, AgentContext context, AgentTarget target, Lane lane) {
        if (!context.authority().current() || !plan.authority.current() || !plan.fence.equals(before) || !plan.user.equals(context.userId())
            || !plan.session.equals(context.sessionId()) || !plan.target.equals(target.id())
            || !lane.client.activeCatalogAuthoringChecksum().map(ContentHash::canonicalText).filter(plan.authoring::equals).isPresent()
            || !Objects.equals(plan.baseline, lane.client.coreGraphResourceCache().state(plan.resource).map(ResourceStamp::of).orElse(null))) {
            throw new Rejected(AgentResult.Status.STALE, "The plan baseline, authoring catalog or original authority changed. Prepare and validate a fresh plan.");
        }
    }

    private record Plan(String id, Fence fence, String user, String session, String target, ServerResourceLocator resource,
                        long expectedRevision, UUID mutationId, CanonicalPayload<Map<String, Object>> payload, boolean create,
                        ResourcePresentationIntent presentation, ResourceActivationState activation, String authoring, ResourceStamp baseline,
                        AuthorityFence.Stamp authority) {
        private String operation() { return create ? "create" : "save"; }
        private String displayName() { return presentation == null ? "" : presentation.displayName(); }
        private String path() { return presentation == null ? "" : presentation.path(); }
    }

    private record CatalogRow(String key, String search, String name, String description, CatalogCachePublication.Entry entry) {
        private static CatalogRow of(CatalogCachePublication.Entry entry) {
            JsonObject descriptor = JsonParser.parseString(entry.data().canonicalText()).getAsJsonObject();
            String key = entry.definitionKey().canonicalText();
            String name = text(descriptor, "displayName", key);
            String description = text(descriptor, "description", "");
            return new CatalogRow(key, (key + " " + name + " " + description).toLowerCase(Locale.ROOT), name, description, entry);
        }
    }

    private AgentResult perform(Tool tool, AgentContext context, AgentTarget target, AgentInvocation invocation) {
        try {
            validate(tool, context, target, invocation);
            ReSyncFlowClient client = clients.apply(target.id());
            Fence before = fence(target, client);
            Lane lane = lane(target, client);
            JsonObject args = invocation.arguments();
            JsonObject result;
            GraphResourceState resource = null;
            if (tool == Tool.SEARCH) {
                result = search(lane, before, args);
            } else {
                ResourceKey key = ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString());
                ServerResourceLocator locator = new ServerResourceLocator(before.catalog().serverId(), key);
                resource = lane.client.coreGraphResourceCache().state(locator).orElseThrow(() ->
                    new Rejected(AgentResult.Status.UNAVAILABLE, "The typed resource is not in the loaded acknowledged graph view. Open or refresh it in ReSync first."));
                requireCurrent(lane, before, resource);
                if (!invocation.expectedRevision().isEmpty() && !Long.toString(resource.revision()).equals(invocation.expectedRevision())) {
                    return new AgentResult(AgentResult.Status.CONFLICT, row(before, resource),
                        "The acknowledged resource revision differs from the expected revision. Read the current identity before retrying.", "");
                }
                result = switch (tool) {
                    case READ -> read(lane, before, resource, args);
                    case SCHEMA -> schema(lane, before, resource, args);
                    case REFERENCES -> references(before, resource, args);
                    default -> throw new IllegalStateException("Unsupported ReSync projection");
                };
            }
            if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_BYTES) {
                throw new Rejected(AgentResult.Status.UNAVAILABLE, "The escaped ReSync result exceeds the 65536 byte output limit. Reduce the requested page or payload size.");
            }
            if (!before.equals(fence(target, client))) {
                throw new Rejected(AgentResult.Status.STALE, "The ReSync connection, authority epoch, or catalog changed during the read.");
            }
            if (resource != null) requireCurrent(lane, before, resource);
            return AgentResult.success(result);
        } catch (Rejected failure) {
            return AgentResult.failure(failure.status, failure.getMessage());
        } catch (IllegalArgumentException failure) {
            return AgentResult.failure(AgentResult.Status.INVALID, "The ReSync projection arguments or result exceed the supported bounds.");
        } catch (RuntimeException failure) {
            return AgentResult.failure(AgentResult.Status.FAILED, "The ReSync projection could not be read. Refresh the selected resource and retry.");
        }
    }

    private static void validate(Tool tool, AgentContext context, AgentTarget target, AgentInvocation invocation) {
        if (target == null || !target.equals(context.target(target.id())) || !target.id().equals(invocation.targetId())) {
            throw new IllegalArgumentException("Selected ReSync target is required");
        }
        if (tool == Tool.EDIT) {
            ResourceKey.parseCanonicalText(invocation.arguments().get("resourceKey").getAsString());
            if (invocation.arguments().toString().getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD) throw new IllegalArgumentException("A draft edit request must fit within 32768 bytes");
            if (!invocation.expectedRevision().isEmpty() && !invocation.expectedRevision().equals(invocation.arguments().get("expectedRevision").getAsString())) {
                throw new IllegalArgumentException("Invocation revision must match the draft expectedRevision");
            }
        }
        if (Set.of(Tool.READ, Tool.SCHEMA, Tool.REFERENCES, Tool.DIAGNOSTICS).contains(tool)) {
            try { ResourceKey.parseCanonicalText(invocation.arguments().get("resourceKey").getAsString()); }
            catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("resourceKey Must Use owner/type/id. Copy It From Find ReSync Resources. A Flow Key Is restudio.resync/flow/<id>");
            }
            String revision = invocation.expectedRevision();
            if (revision.isEmpty() && tool != Tool.DIAGNOSTICS) return;
            if (!revision.matches("[1-9][0-9]{0,18}")) {
                throw new IllegalArgumentException("Use The Resource revision From Find ReSync Resources Or Read ReSync Resource In invocation.expectedRevision. The Server Header Revision Identifies The Workspace. Omit expectedRevision For An Initial Resource Read");
            }
            try { Long.parseLong(revision); }
            catch (NumberFormatException invalid) { throw new IllegalArgumentException("The ReSync Resource Revision Exceeds The Supported Range"); }
        }
        if (tool == Tool.APPLY) {
            UUID.fromString(invocation.mutationId());
            if (!invocation.expectedRevision().matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Expected revision is required");
        }
    }

    private static JsonObject search(Lane lane, Fence fence, JsonObject args) {
        String query = text(args, "query", "").toLowerCase(Locale.ROOT);
        if (query.equals("*")) query = "";
        String type = text(args, "type", "");
        String after = text(args, "after", "");
        int limit = integer(args, "limit", 20);
        Index index = lane.index(fence);
        String expected = text(args, "viewRevision", "");
        if (!expected.isEmpty() && !expected.equals(index.revision()) || !after.isEmpty() && expected.isEmpty()) {
            throw new Rejected(AgentResult.Status.STALE, "The discovery cursor requires the same acknowledged view revision. Restart the search.");
        }
        JsonArray rows = new JsonArray();
        boolean more = false;
        String cursor = "";
        for (GraphResourceState resource : index.resources()) {
            String key = resource.resource().key().canonicalText();
            if (key.compareTo(after) <= 0 || !type.isEmpty() && !resource.resource().resourceType().value().equals(type)
                || !key.toLowerCase(Locale.ROOT).contains(query)) continue;
            requireCurrent(lane, fence, resource);
            if (rows.size() == limit) {
                more = true;
                break;
            }
            rows.add(row(fence, resource));
            cursor = key;
        }
        JsonObject result = stamp(fence);
        result.addProperty("scope", SCOPE);
        result.addProperty("viewRevision", index.revision());
        result.addProperty("serverComplete", true);
        result.addProperty("viewComplete", !more);
        result.addProperty("next", more ? cursor : "");
        result.add("resources", rows);
        return result;
    }

    private static JsonObject read(Lane lane, Fence fence, GraphResourceState resource, JsonObject args) {
        JsonObject result = row(fence, resource);
        result.addProperty("scope", SCOPE);
        String payload = resource.tombstone() ? "" : lane.payload(fence, resource);
        if (payload.length() > integer(args, "maxChars", MAX_PAYLOAD)) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged graph exceeds the requested read limit. Use its bounded node schema or declared references projection.");
        }
        result.addProperty("payload", payload);
        result.addProperty("format", resource.tombstone() ? "tombstone" : "asset-envelope");
        result.addProperty("payloadKind", resource.tombstone() ? "" : resource.corePayloadKind());
        return result;
    }

    private static JsonObject schema(Lane lane, Fence fence, GraphResourceState resource, JsonObject args) {
        GraphDocument graph = graph(resource);
        String nodeId = args.get("nodeId").getAsString();
        GraphNode selected = null;
        for (GraphNode node : graph.nodes()) {
            if (node.instanceId().canonicalText().equals(nodeId)) {
                selected = node;
                break;
            }
        }
        if (selected == null) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The selected node is absent from the acknowledged graph revision.");
        if (!graph.catalogBinding().equals(fence.catalog().catalogBinding())) {
            throw new Rejected(AgentResult.Status.STALE, "The graph uses a different catalog binding. Refresh it before inspecting its node schema.");
        }
        ReSyncCatalogPublicationProjection.Snapshot catalog = lane.client.catalogPublicationProjection().active()
            .orElseThrow(() -> new Rejected(AgentResult.Status.STALE, "The ReSync catalog changed."));
        CatalogCachePublication.Entry definition = catalog.entries().get(selected.definition());
        if (definition == null || definition.tombstone() || definition.opaque()) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The selected node definition has no readable acknowledged schema in this catalog.");
        }
        if (!(definition.data().canonicalValue() instanceof JsonValue.JsonObject value)
            || !(value.values().get("schemaVersion") instanceof JsonValue.JsonNumber version)
            || version.value().intValueExact() != selected.definitionVersion()) {
            throw new Rejected(AgentResult.Status.STALE, "The selected node definition version differs from the acknowledged schema. Refresh the graph first.");
        }
        String descriptor = lane.descriptor(fence, definition);
        if (descriptor.length() > integer(args, "maxChars", MAX_PAYLOAD)) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The selected node descriptor exceeds the requested schema limit.");
        }
        JsonObject result = row(fence, resource);
        result.addProperty("scope", "Selected Node Definition");
        result.addProperty("nodeId", nodeId);
        result.addProperty("definition", definition.definitionKey().canonicalText());
        result.addProperty("definitionRevision", Long.toString(definition.revision()));
        result.addProperty("state", definition.state().name());
        result.addProperty("descriptor", descriptor);
        return result;
    }

    private static JsonObject references(Fence fence, GraphResourceState resource, JsonObject args) {
        GraphDocument graph = graph(resource);
        int offset = integer(args, "offset", 0);
        int limit = integer(args, "limit", 20);
        if (offset > graph.functions().size()) throw new IllegalArgumentException("Reference offset exceeds the acknowledged view");
        JsonArray references = new JsonArray();
        int end = Math.min(graph.functions().size(), offset + limit);
        for (int index = offset; index < end; index++) {
            FunctionBinding binding = graph.functions().get(index);
            JsonObject reference = new JsonObject();
            reference.addProperty("serverId", binding.function().serverId().canonicalText());
            reference.addProperty("resourceKey", binding.function().key().canonicalText());
            reference.addProperty("revision", Long.toString(binding.revision()));
            references.add(reference);
        }
        JsonObject result = row(fence, resource);
        result.addProperty("scope", "Declared Function Bindings");
        result.addProperty("direction", "outbound");
        result.addProperty("complete", end == graph.functions().size());
        result.addProperty("nextOffset", end);
        result.add("references", references);
        return result;
    }

    private static GraphDocument graph(GraphResourceState resource) {
        if (resource.tombstone()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged resource is deleted.");
        GraphDocument graph = resource.graphDocument() != null ? resource.graphDocument()
            : resource.functionSourceDocument() == null ? null : resource.functionSourceDocument().graph();
        if (graph == null) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged resource has no readable Core graph.");
        if (graph.nodes().size() > MAX_RESOURCES || graph.connections().size() > MAX_RESOURCES
            || graph.functions().size() > MAX_RESOURCES || graph.variables().size() > MAX_RESOURCES
            || graph.passthroughs().size() > MAX_RESOURCES) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged graph exceeds the bounded projection size.");
        }
        return graph;
    }

    private static void requireCurrent(Lane lane, Fence fence, GraphResourceState resource) {
        GraphResourceState current = lane.client.coreGraphResourceCache().state(resource.resource()).orElse(null);
        if (current == null || !ResourceStamp.of(resource).equals(ResourceStamp.of(current))) {
            throw new Rejected(AgentResult.Status.STALE, "The acknowledged resource changed during the read.");
        }
        if (!resource.tombstone()) {
            var projection = lane.client.coreGraphResourceCache().projection(resource.resource(), resource.revision(),
                resource.mutationId(), resource.protocolHash()).orElseThrow(() ->
                new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged resource has no verified protocol projection."));
            if (projection.envelope().authorityEpoch() != fence.authorityEpoch()) {
                throw new Rejected(AgentResult.Status.STALE, "The resource belongs to an older ReSync authority epoch.");
            }
        }
    }

    private static JsonObject row(Fence fence, GraphResourceState resource) {
        JsonObject result = stamp(fence);
        result.addProperty("resourceKey", resource.resource().key().canonicalText());
        result.addProperty("revision", Long.toString(resource.revision()));
        result.addProperty("mutationId", resource.mutationId().toString());
        result.addProperty("payloadHash", resource.protocolHash().canonicalText());
        result.addProperty("deleted", resource.tombstone());
        return result;
    }

    private static JsonObject stamp(Fence fence) {
        JsonObject result = new JsonObject();
        result.addProperty("serverId", fence.catalog().serverId().canonicalText());
        result.addProperty("connectionGeneration", fence.targetGeneration());
        result.addProperty("transportGeneration", Integer.toString(fence.transportGeneration()));
        result.addProperty("authorityEpoch", Long.toString(fence.authorityEpoch()));
        result.addProperty("catalogKey", fence.catalog().canonicalText());
        result.addProperty("catalogRevision", Long.toString(fence.catalogRevision()));
        return result;
    }

    private static String text(JsonObject args, String key, String fallback) {
        return args.has(key) ? args.get(key).getAsString() : fallback;
    }

    private static int integer(JsonObject args, String key, int fallback) {
        return args.has(key) ? args.get(key).getAsInt() : fallback;
    }

    private static void boundPayload(Object value, int depth, int[] budget) {
        if (depth > 32 || --budget[0] < 0) throw new IllegalArgumentException("Payload structure exceeds the read budget");
        if (value instanceof Map<?, ?> map) {
            if (map.size() > budget[0]) throw new IllegalArgumentException("Payload object exceeds the read budget");
            for (var entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("Payload key is not text");
                budget[1] -= key.length();
                if (budget[1] < 0) throw new IllegalArgumentException("Payload text exceeds the read budget");
                boundPayload(entry.getValue(), depth + 1, budget);
            }
        } else if (value instanceof Collection<?> collection) {
            if (collection.size() > budget[0]) throw new IllegalArgumentException("Payload array exceeds the read budget");
            for (Object item : collection) boundPayload(item, depth + 1, budget);
        } else if (value instanceof String text) {
            budget[1] -= text.length();
        } else if (value instanceof Character || value instanceof UUID) {
            budget[1] -= value.toString().length();
        } else if (value != null && !(value instanceof Number) && !(value instanceof Boolean)) {
            throw new IllegalArgumentException("Unsupported canonical payload value");
        }
        if (budget[1] < 0) throw new IllegalArgumentException("Payload text exceeds the read budget");
    }

    private final class Handler implements AgentHandler {
        private final Tool tool;
        private final AgentCapability capability;

        private Handler(Tool tool) {
            this.tool = tool;
            capability = new AgentCapability(tool.id, "2", "resync", tool.title, tool.summary,
                Set.of("resync", "graph", "resource", tool.name().toLowerCase(Locale.ROOT)), Set.of("server"),
                tool == Tool.APPLY ? AgentCapability.Effect.WRITE : AgentCapability.Effect.READ,
                tool == Tool.APPLY ? AgentCapability.Risk.MODERATE : AgentCapability.Risk.LOW,
                tool == Tool.APPLY ? Set.of("resync.read", "resync.write") : Set.of("resync.read"), "resync.typed-catalog",
                ReSyncToolSchemas.input(tool.name()), ReSyncToolSchemas.output(tool.name()),
                tool == Tool.APPLY ? AgentCapability.Idempotency.REQUIRED : AgentCapability.Idempotency.READ_ONLY,
                Set.of(Tool.DIAGNOSTICS, Tool.APPLY).contains(tool)
                    ? AgentCapability.Revision.REQUIRED : AgentCapability.Revision.NONE,
                false, false, Set.of(AgentContext.Runtime.DESKTOP, AgentContext.Runtime.BROWSER, AgentContext.Runtime.HOSTED));
        }

        @Override
        public AgentCapability capability() {
            return capability;
        }

        @Override
        public AgentAvailability availability(AgentContext context, AgentTarget target) {
            try {
                if (target == null || !target.equals(context.target(target.id()))) return AgentAvailability.unavailable("Select a ReSync server first.");
                String reason = access.unavailableReason(target.id());
                if (!reason.isEmpty()) return AgentAvailability.unavailable(reason);
                ReSyncFlowClient client = access.current(target.id());
                if (client != null && client.isConnectedState() && tool.authoring() && !client.resourceAuthoringAvailable()) {
                    return AgentAvailability.unavailable("This server needs ReSync resource authoring support for validation and durable mutation lookup.");
                }
                return AgentAvailability.ready();
            } catch (RuntimeException failure) {
                return AgentAvailability.unavailable("The selected ReSync connection is unavailable.");
            }
        }

        @Override
        public void validate(AgentContext context, AgentTarget target, AgentInvocation invocation) {
            capability.inputSchema().validate(invocation.arguments());
            ReSyncAgentTools.validate(tool, context, target, invocation);
        }

        @Override
        public Async<AgentResult> invoke(AgentContext context, AgentTarget target, AgentInvocation invocation) {
            try {
                validate(context, target, invocation);
            } catch (IllegalArgumentException failure) {
                return Async.completed(AgentResult.failure(AgentResult.Status.INVALID, failure.getMessage()));
            }
            synchronized (ReSyncAgentTools.this) {
                if (closed || active >= 8) return Async.completed(AgentResult.failure(AgentResult.Status.UNAVAILABLE, "The ReSync request queue is unavailable."));
                active++;
            }
            Async<AgentResult> result;
            try {
                result = access.acquire(target.id(), context.authority()::current).thenCompose(client -> {
                    if (!context.authority().current()) return Async.completed(AgentResult.failure(AgentResult.Status.STALE,
                        "The original ReSync target authority changed. Start a new request for the current target."));
                    if (client == null) return Async.completed(AgentResult.failure(AgentResult.Status.UNAVAILABLE,
                        "The ReSync connection is not ready. Check that the server and ReSync are running, then retry."));
                    return Async.supplyAsync(() -> fence(target, client)).thenCompose(before ->
                        execute(tool, context, target, invocation, client, before));
                }).exceptionally(failure -> failure(context, failure));
            } catch (RuntimeException failure) {
                result = Async.completed(failure(context, failure));
            }
            return result.whenComplete((value, failure) -> {
                synchronized (ReSyncAgentTools.this) { active--; }
            });
        }
    }

    private static final class Lane implements AutoCloseable {
        private final ReSyncFlowClient client;
        private final ReSyncFlowClient.CoreGraphResourceSubscription resources;
        private final ReSyncFlowClient.CoreGraphListSubscription lists;
        private final Map<ServerResourceLocator, Payload> payloads = new LinkedHashMap<>();
        private final Map<String, Descriptor> descriptors = new LinkedHashMap<>();
        private Index index;
        private Fence catalogFence;
        private List<CatalogRow> catalogRows = List.of();
        private DraftCatalog draftCatalog;
        private Fence hydrationFence;
        private final Set<String> hydrated = new HashSet<>();
        private final Map<String, Plan> plans = new LinkedHashMap<>();
        private final Set<String> validated = new HashSet<>();
        private long change;
        private boolean closed;

        private Lane(ReSyncFlowClient client) {
            this.client = client;
            resources = client.subscribeCoreGraphResource(transition -> invalidate());
            try {
                lists = client.subscribeCoreGraphList(snapshot -> invalidate());
            } catch (RuntimeException failure) {
                resources.close();
                throw failure;
            }
        }

        private synchronized void invalidate() {
            index = null;
            plans.clear();
            validated.clear();
            change++;
        }

        private synchronized boolean hydrated(Fence fence, String type) {
            return fence.equals(hydrationFence) && hydrated.contains(type);
        }

        private synchronized void hydrate(Fence fence, String type) {
            if (!fence.equals(hydrationFence)) { hydrationFence = fence; hydrated.clear(); }
            hydrated.add(type);
        }

        private synchronized void store(Plan plan) {
            if (closed) throw new Rejected(AgentResult.Status.STALE, "The ReSync plan owner closed.");
            if (plans.size() >= 16) { String first = plans.keySet().iterator().next(); plans.remove(first); validated.remove(first); }
            plans.put(plan.id, plan);
            validated.remove(plan.id);
        }

        private synchronized Plan plan(String id) {
            Plan plan = plans.get(id);
            if (closed || plan == null) throw new Rejected(AgentResult.Status.STALE, "The prepared plan expired or its baseline changed. Prepare a fresh plan.");
            return plan;
        }

        private synchronized void validated(Plan plan) {
            if (plans.get(plan.id) != plan) throw new Rejected(AgentResult.Status.STALE, "The plan changed during validation.");
            validated.add(plan.id);
        }

        private synchronized boolean isValidated(Plan plan) {
            return plans.get(plan.id) == plan && validated.contains(plan.id);
        }

        private List<CatalogRow> catalog(Fence fence) {
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The ReSync catalog owner closed.");
                if (fence.equals(catalogFence)) return catalogRows;
            }
            var snapshot = client.catalogPublicationProjection().active().orElseThrow();
            if (!snapshot.publication().key().equals(fence.catalog()) || snapshot.publication().revision() != fence.catalogRevision()) {
                throw new Rejected(AgentResult.Status.STALE, "The node catalog changed before search preparation.");
            }
            if (snapshot.entries().size() > MAX_RESOURCES) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The node catalog exceeds the bounded search size.");
            List<CatalogRow> prepared = snapshot.entries().values().stream().filter(entry -> !entry.opaque() && !entry.tombstone())
                .map(CatalogRow::of).sorted(Comparator.comparing(CatalogRow::key)).toList();
            synchronized (this) {
                if (closed || client.catalogPublicationProjection().active().orElse(null) != snapshot) {
                    throw new Rejected(AgentResult.Status.STALE, "The node catalog changed during search preparation.");
                }
                if (!fence.equals(catalogFence)) { catalogRows = prepared; catalogFence = fence; }
                return catalogRows;
            }
        }

        private DraftCatalog draftCatalog(Fence fence) {
            var snapshot = client.catalogPublicationProjection().active().orElseThrow();
            var authoring = client.catalogAuthoringProjection().active().orElseThrow(() ->
                new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged authoring catalog is unavailable."));
            CatalogAuthoringPublication publication = authoring.publication();
            ContentHash checksum = authoring.checksum();
            ReSyncTypedInteractionProjection projection = client.typedInteractionProjection().orElseThrow(() ->
                new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged node authoring projection is unavailable."));
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The ReSync draft owner closed.");
                if (draftCatalog != null && draftCatalog.fence().equals(fence) && draftCatalog.checksum().equals(checksum)) return draftCatalog;
            }
            if (!snapshot.publication().key().equals(fence.catalog()) || snapshot.publication().revision() != fence.catalogRevision()
                || !projection.key().equals(fence.catalog()) || projection.revision() != fence.catalogRevision()
                || !authoring.key().equals(fence.catalog()) || !publication.compatible()
                || !publication.binding().equals(fence.catalog().catalogBinding())) {
                throw new Rejected(AgentResult.Status.STALE, "The acknowledged draft catalog changed.");
            }
            if (snapshot.entries().size() > MAX_RESOURCES) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The node catalog exceeds the draft limit.");
            for (var section : List.of(CatalogAuthoringPublication.Section.TYPES, CatalogAuthoringPublication.Section.EDITORS, CatalogAuthoringPublication.Section.CAPABILITIES)) {
                if (!publication.section(section).editable()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The catalog does not acknowledge the required authoring section: " + section.wireName());
            }
            Set<ContractRef<CapabilityId>> capabilities = new HashSet<>();
            for (var entry : publication.capabilities()) if (entry.editable()) capabilities.add(entry.reference());
            DraftCatalog prepared = new DraftCatalog(fence, checksum, publication, projection, snapshot.entries(), Set.copyOf(capabilities));
            synchronized (this) {
                if (closed || client.catalogPublicationProjection().active().orElse(null) != snapshot
                    || client.catalogAuthoringProjection().active().orElse(null) != authoring
                    || client.typedInteractionProjection().orElse(null) != projection) {
                    throw new Rejected(AgentResult.Status.STALE, "The draft catalog changed during preparation.");
                }
                draftCatalog = prepared;
                return prepared;
            }
        }

        private Index index(Fence fence) {
            long generation;
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                if (index != null && index.fence().equals(fence)) return index;
                generation = change;
            }
            Map<ServerResourceLocator, GraphResourceState> states = client.coreGraphResourceCache().states();
            if (states.size() > MAX_RESOURCES) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The loaded ReSync graph view exceeds the discovery limit.");
            List<GraphResourceState> resources = states.values().stream()
                .filter(state -> state.resource().serverId().equals(fence.catalog().serverId()))
                .sorted(Comparator.comparing(state -> state.resource().key().canonicalText())).toList();
            List<Object> stamps = new ArrayList<>();
            stamps.add(List.of(fence.targetGeneration(), Integer.toString(fence.transportGeneration()),
                Long.toString(fence.authorityEpoch()), fence.catalog().canonicalText(), Long.toString(fence.catalogRevision())));
            for (GraphResourceState resource : resources) {
                stamps.add(List.of(resource.resource().canonicalText(), Long.toString(resource.revision()),
                    resource.mutationId().toString(), resource.protocolHash().canonicalText(), resource.tombstone()));
            }
            Index prepared = new Index(fence, resources, CanonicalJson.sha256("agent.resync.view", stamps));
            synchronized (this) {
                if (closed || generation != change) throw new Rejected(AgentResult.Status.STALE, "The acknowledged resource view changed during discovery.");
                if (index == null || !index.fence().equals(fence)) index = prepared;
                return index;
            }
        }

        private String payload(Fence fence, GraphResourceState state) {
            ResourceStamp stamp = ResourceStamp.of(state);
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                Payload existing = payloads.get(state.resource());
                if (existing != null && existing.fence().equals(fence) && existing.stamp().equals(stamp)) return existing.read();
            }
            var projection = client.coreGraphResourceCache().projection(state.resource(), state.revision(),
                state.mutationId(), state.protocolHash()).orElseThrow(() ->
                new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged resource has no verified protocol payload."));
            String text;
            try {
                boundPayload(projection.resourceDocument().payload(), 0, new int[]{8192, MAX_PAYLOAD});
                text = CanonicalJson.canonicalize(projection.resourceDocument().payload(), READ_LIMITS);
            } catch (IllegalArgumentException failure) {
                text = null;
            }
            Payload prepared = new Payload(stamp, fence, text);
            requireCurrent(this, fence, state);
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                if (payloads.size() >= 16) payloads.remove(payloads.keySet().iterator().next());
                payloads.put(state.resource(), prepared);
            }
            return prepared.read();
        }

        private String descriptor(Fence fence, CatalogCachePublication.Entry definition) {
            String key = definition.definitionKey().canonicalText();
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                Descriptor resident = descriptors.get(key);
                if (resident != null && resident.fence().equals(fence) && resident.revision() == definition.revision()) return resident.read();
            }
            String text = definition.data().canonicalText();
            Descriptor prepared = new Descriptor(fence, definition.revision(), text.length() > MAX_PAYLOAD ? null : text);
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                if (descriptors.size() >= 32) descriptors.remove(descriptors.keySet().iterator().next());
                descriptors.put(key, prepared);
            }
            return prepared.read();
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            resources.close();
            lists.close();
            index = null;
            payloads.clear();
            descriptors.clear();
            plans.clear();
            validated.clear();
            hydrated.clear();
            catalogRows = List.of();
            draftCatalog = null;
        }
    }

    private record DraftCatalog(Fence fence, ContentHash checksum, CatalogAuthoringPublication publication,
                                ReSyncTypedInteractionProjection projection,
                                Map<ContractRef<NodeId>, CatalogCachePublication.Entry> entries,
                                Set<ContractRef<CapabilityId>> capabilities) {
        private ReSyncGenericDescriptorProjection.Projection definition(ContractRef<NodeId> identity) {
            CatalogCachePublication.Entry entry = entries.get(identity);
            var descriptor = projection.descriptor(identity).orElse(null);
            if (entry == null || !entry.present() || entry.opaque() || entry.state() != CatalogCacheState.ACTIVE
                || descriptor == null || descriptor.status() != ReSyncGenericDescriptorProjection.Status.ACTIVE
                || descriptor.readOnly() || descriptor.revision() != entry.revision()
                || !capabilities.containsAll(entry.requiredCapabilities())) {
                throw new Rejected(AgentResult.Status.UNAVAILABLE, "This definition cannot be authored from the acknowledged catalog: " + identity.canonicalText());
            }
            return descriptor;
        }
    }

    private record Fence(String targetGeneration, int transportGeneration, long authorityEpoch,
                         CatalogCacheKey catalog, long catalogRevision) {
    }

    private record ResourceStamp(ServerResourceLocator resource, long revision, UUID mutation, ContentHash hash) {
        private static ResourceStamp of(GraphResourceState state) {
            return new ResourceStamp(state.resource(), state.revision(), state.mutationId(), state.protocolHash());
        }
    }

    private record Payload(ResourceStamp stamp, Fence fence, String text) {
        private String read() {
            if (text == null) throw new Rejected(AgentResult.Status.UNAVAILABLE,
                "The acknowledged payload exceeds the bounded read budget of 32768 bytes, 8192 tokens, and 32 levels. Use its bounded node schema or declared references projection.");
            return text;
        }
    }

    private record Index(Fence fence, List<GraphResourceState> resources, String revision) {
    }

    private record Descriptor(Fence fence, long revision, String text) {
        private String read() {
            if (text == null) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged node descriptor exceeds the maximum schema size.");
            return text;
        }
    }

    private static final class Rejected extends RuntimeException {
        private final AgentResult.Status status;

        private Rejected(AgentResult.Status status, String message) {
            super(message);
            this.status = status;
        }
    }

    private enum Tool {
        SEARCH("resync.resources.search", "Find ReSync Resources", "Find Authoritative Flow, Function And Command Resources. Copy resourceKey Into A Resource Read. Its Numeric revision Can Pin invocation.expectedRevision. The Server Header Revision Identifies The Workspace. Keys Use owner/type/id, Such As restudio.resync/flow/<id>. An Empty Query Or * Lists Resources. The First Query Loads The Server View."),
        CATALOG("resync.catalog.search", "Find ReSync Nodes", "Search acknowledged node definitions by identity, name and description before creating a graph."),
        DEFINITION("resync.catalog.schema", "Read ReSync Definition", "Read the exact acknowledged node definition, pin types and editor contract."),
        TEMPLATE("resync.graph.template", "Create ReSync Draft", "Request an authoritative empty Flow, Function or Command document. This does not persist a resource."),
        EDIT("resync.graph.edit", "Edit ReSync Draft", "Edit a draft with catalog-backed addNode, setInput, connect, removeNode and disconnect operations. Supply resourceKey and expectedRevision. Omit document to edit a saved resource copy, or pass the exact template/previous edit document. addNode ref aliases work within this request. Use acknowledged definition and pin IDs with ordinary JSON input values. The returned canonical document preserves signatures and unknown fields. This does not save or run anything. Send it through plan, validate and apply."),
        PLAN("resync.graph.plan", "Plan ReSync Change", "Prepare an immutable typed document for create or save. Optional arguments.mutationId selects the plan UUID. Otherwise one is generated and returned. Apply uses the returned mutationId in invocation metadata."),
        VALIDATE("resync.graph.validate", "Validate ReSync Change", "Validate an exact prepared plan using the server's actual resource validator without saving."),
        APPLY("resync.graph.apply", "Apply ReSync Change", "Commit the exact validated plan and return the authoritative durable receipt. Use its mutation identity for recovery."),
        STATUS("resync.mutation.status", "Read ReSync Mutation", "Recover the original durable receipt for an exact resource and mutation identity under the authenticated actor."),
        READ("resync.resource.read", "Read ReSync Resource", "Read The Current Authoritative Resource And Return Its Numeric revision For Editing. Omit invocation.expectedRevision For The First Read. To Pin A Read, Use The Resource revision From A Previous Search Or Read. Keys Use owner/type/id, Such As restudio.resync/flow/<id>."),
        SCHEMA("resync.resource.schema", "Read ReSync Node Schema", "Inspect One Selected Node Definition. Copy resourceKey From Find ReSync Resources Or Screen Facts. Optionally Pin invocation.expectedRevision To Its Numeric Resource revision. Omit It For A Current Read. Keys Use owner/type/id, For Example restudio.resync/flow/<id>."),
        DIAGNOSTICS("resync.resource.diagnostics", "Read ReSync Diagnostics", "Read Revision Bound Resource Diagnostics. Copy resourceKey And Its Numeric revision From Find ReSync Resources Or Read ReSync Resource. Put That Resource Revision In invocation.expectedRevision. Keys Use owner/type/id, For Example restudio.resync/flow/<id>."),
        REFERENCES("resync.resource.references", "Read ReSync References", "Page Declared Outbound Function Bindings. Copy resourceKey From Find ReSync Resources Or Screen Facts. Optionally Pin invocation.expectedRevision To Its Numeric Resource revision. Omit It For A Current Read. Keys Use owner/type/id, For Example restudio.resync/flow/<id>.");

        private boolean authoring() {
            return Set.of(PLAN, VALIDATE, APPLY, STATUS, DIAGNOSTICS).contains(this);
        }

        private final String id;
        private final String title;
        private final String summary;

        Tool(String id, String title, String summary) {
            this.id = id;
            this.title = title;
            this.summary = summary;
        }
    }
}
