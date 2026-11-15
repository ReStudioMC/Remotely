package redxax.oxy.remotely.agent.resync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.Gson;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.data.flow.ReSyncResourceRevisionReconciler;
import redxax.oxy.remotely.data.flow.ReSyncResourceRevisionReconciler.ResourceIdentity;
import redxax.oxy.remotely.data.flow.CoreGraphDocumentAuthoringAdapter;
import redxax.oxy.remotely.data.flow.CoreGraphAuthoringAdapter;
import redxax.oxy.remotely.data.flow.CoreGraphEditorSession;
import redxax.oxy.remotely.data.flow.CoreGraphUiProjection;
import redxax.oxy.remotely.data.flow.CustomContentCoreEditor;
import redxax.oxy.remotely.data.flow.ReSyncGenericDescriptorProjection;
import redxax.oxy.remotely.data.flow.ReSyncTypedInteractionProjection;
import redxax.oxy.remotely.flow.data.FlowNode;
import redxax.oxy.remotely.flow.data.CustomContentGraphAdapter;
import redxax.oxy.remotely.flow.data.FlowSerializer;
import redxax.oxy.remotely.util.TaskSchedulers;
import java.time.Duration;
import java.math.BigDecimal;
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
import restudio.resync.flow.graph.FunctionBoundaryPins;
import restudio.resync.flow.catalog.CatalogNodeDescriptor;
import restudio.resync.flow.graph.GraphDocument;
import restudio.resync.flow.graph.GraphNode;
import restudio.resync.flow.graph.GraphDocumentCodec;
import restudio.resync.flow.graph.GraphConnection;
import restudio.resync.flow.graph.GraphEndpoint;
import restudio.resync.flow.graph.GraphPassthrough;
import restudio.resync.flow.graph.PinValue;
import restudio.resync.flow.command.CommandGraphContract;
import restudio.resync.flow.function.FunctionSourceDocument;
import restudio.resync.flow.function.FunctionParameterContract;
import restudio.resync.flow.function.FunctionSignature;
import restudio.resync.flow.function.FunctionSourceDocumentCodec;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.BranchId;
import restudio.resync.flow.identity.ConnectionId;
import restudio.resync.flow.identity.FunctionParameterId;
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
import restudio.resync.flow.protocol.ResourceOperationKind;
import restudio.resync.flow.protocol.ResourcePresentationIntent;
import restudio.resync.flow.protocol.ResourceSaveRequest;
import restudio.resync.flow.protocol.ResourceActivateRequest;
import restudio.resync.flow.protocol.ResourceDeleteRequest;
import restudio.resync.flow.protocol.ResourceDuplicateRequest;
import restudio.resync.flow.protocol.ResourceMoveRequest;
import restudio.resync.flow.protocol.ResourceRenameRequest;
import restudio.resync.flow.resource.ResourcePayloadCodecs;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ResourceKey;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.type.TypedValue;
import restudio.resync.flow.type.TypeExpr;
import restudio.resync.flow.type.TypeReference;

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
    private static final BigDecimal MAX_SAFE_JSON_NUMBER = new BigDecimal("9007199254740991");
    private static final CanonicalLimits READ_LIMITS = new CanonicalLimits(MAX_PAYLOAD, MAX_PAYLOAD, 32, 8192,
        MAX_PAYLOAD, MAX_PAYLOAD, 128, 128, 4096, 38, 18, true);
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
            "Create, edit and inspect ReSync resources through their authoritative server.", AgentPack.Policy.ENABLED)), handlers);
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
                return context.authority().current() && !closed && clients.apply(target.id()) == client
                    && (tool.writes() ? connectionCurrent(target, client, before) : before.equals(fence(target, client)));
            } catch (RuntimeException failure) { return false; }
        };
        Lane lane = lane(target, client);
        JsonObject args = invocation.arguments();
        if (tool == Tool.MUTATE) return mutate(before, target, client, invocation, admitted);
        if (tool == Tool.SEARCH) {
            Async<Void> hydration = Async.completed(null);
            List<String> types = new ArrayList<>();
            String selected = text(args, "type", "");
            for (ReSyncResourceType type : ReSyncResourceType.values()) {
                if (supported(type) && (selected.isEmpty() || selected.equals(type.typeId()))
                    && client.resourceOperationAvailable(type, ResourceOperationKind.LIST)) types.add(type.typeId());
            }
            if (!selected.isEmpty() && types.isEmpty()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The selected resource type does not advertise typed discovery");
            for (String type : types) {
                if (lane.hydrated(before, type)) continue;
                ResourceListRequest request = new ResourceListRequest(ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(type)), null, 100, null);
                hydration = hydration.thenCompose(ignored -> client.requestResource(request, admitted).thenAccept(response -> lane.hydrate(before, type)));
            }
            return hydration.thenApplyAsync(ignored -> perform(tool, context, target, invocation));
        }
        if (Set.of(Tool.READ, Tool.SCHEMA, Tool.REFERENCES).contains(tool)) {
            ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
            ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
            if (!supported(type)) throw new IllegalArgumentException("A registered ReSync resource type is required");
            if (tool == Tool.READ && args.has("draftId")) {
                String id = args.get("draftId").getAsString();
                Draft draft = lane.draft(id, context, target, before, resource);
                if (!invocation.expectedRevision().isEmpty() && !Long.toString(draft.revision()).equals(invocation.expectedRevision())) {
                    return Async.completed(new AgentResult(AgentResult.Status.CONFLICT, resourceState(draft.revision(), false),
                        "The draft uses a different resource revision", ""));
                }
                JsonObject result = resourceState(draft.revision(), false);
                if (flag(args, "includePayload", true)) {
                    if (draft.document().length() > integer(args, "maxChars", MAX_PAYLOAD)) throw new IllegalArgumentException("The draft exceeds the requested read limit");
                    draft.document().write(result, "payload");
                }
                result.addProperty("format", draft.format());
                return Async.completed(checked(target, client, before, result));
            }
            if (tool == Tool.SCHEMA && !type.isGraph()) {
                return resourceSchema(lane, before, target, client, invocation, resource, admitted);
            }
            if (tool == Tool.SCHEMA && !args.has("nodeId")) throw new IllegalArgumentException("A graph node schema requires nodeId from the resource document");
            if (tool == Tool.REFERENCES && !type.isGraph()) throw new IllegalArgumentException("Function references apply to graph resources. Use resync.resource.schema for this resource's authoring contract");
            if (readable(client, resource)) return Async.supplyAsync(() -> perform(tool, context, target, invocation));
            return client.requestResource(new ResourceLoadRequest(resource), admitted).thenApplyAsync(response -> perform(tool, context, target, invocation));
        }
        if (tool == Tool.CATALOG || tool == Tool.DEFINITION) {
            return Async.supplyAsync(() -> checked(target, client, before,
                tool == Tool.DEFINITION ? definition(lane, before, args) : catalog(lane, before, args)));
        }
        if (tool == Tool.TEMPLATE) return template(lane, before, context, target, client, args, admitted);
        if (tool == Tool.EDIT) {
            ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
            Async<Void> loaded = Async.completed(null);
            if ((!hasDraft(args) || !"0".equals(args.get("expectedRevision").getAsString()))
                && !readable(client, resource)) {
                loaded = client.requestResource(new ResourceLoadRequest(resource), admitted).thenAccept(ignored -> {});
            }
            return loaded.thenApplyAsync(ignored -> {
                if (!admitted.getAsBoolean()) throw new Rejected(AgentResult.Status.STALE, "The draft authority changed.");
                JsonObject result = edit(lane, before, context, target, args);
                if (!admitted.getAsBoolean()) throw new Rejected(AgentResult.Status.STALE, "The draft authority changed.");
                return checked(target, client, before, result);
            });
        }
        if (tool == Tool.PLAN) {
            Async<?> loaded = Async.completed(null);
            if (args.has("changes") && !hasDraft(args) && "save".equals(args.get("operation").getAsString())) {
                var locator = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
                if (!readable(client, locator)) loaded = client.requestResource(new ResourceLoadRequest(locator), admitted);
            }
            return loaded.thenApplyAsync(ignored -> preparePlan(lane, before, context, target, args)).thenCompose(result -> {
                if (!args.has("validate") || !args.get("validate").getAsBoolean()) return Async.completed(checked(target, client, before, result));
                Plan prepared = lane.plan(result.get("planId").getAsString());
                requirePlan(prepared, before, context, target, lane);
                UUID validation = lane.beginValidation(prepared);
                ResourceAuthoringQuery query = new ResourceAuthoringQuery(prepared.create ? ResourceAuthoringQuery.Kind.CREATE : ResourceAuthoringQuery.Kind.SAVE,
                        prepared.resource, prepared.expectedRevision, prepared.mutationId, prepared.payload, null, prepared.presentation);
                return client.requestResourceAuthoring(query, admitted).thenApplyAsync(response -> {
                    requirePlan(prepared, before, context, target, lane);
                    JsonObject outcome = queryResult(response);
                    boolean valid = valid(outcome);
                    if (valid) lane.validated(prepared, validation);
                    result.addProperty("validated", valid);
                    if (!valid) {
                        result.add("validationStatus", outcome.get("status"));
                        copy(result, outcome, "revision");
                    }
                    addValidation(result, outcome);
                    return checked(target, client, before, result);
                });
            });
        }
        if (tool == Tool.STATUS) {
            ResourceAuthoringQuery query = new ResourceAuthoringQuery(ResourceAuthoringQuery.Kind.STATUS,
                new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString())),
                0L, UUID.fromString(args.get("mutationId").getAsString()), null);
            return client.requestResourceAuthoring(query, admitted).thenApplyAsync(response -> {
                JsonObject outcome = queryResult(response);
                String status = outcome.get("status").getAsString();
                JsonObject result = new JsonObject();
                copy(result, outcome, "status", "settled", "revision", "deleted", "reason");
                if ("applied".equals(status) && result.get("settled").getAsBoolean()) result.remove("reason");
                if (result.has("deleted") && !result.get("deleted").getAsBoolean()) result.remove("deleted");
                return checked(target, client, before, result);
            });
        }
        if (tool == Tool.DIAGNOSTICS) {
            ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
            Async<?> loaded = readable(client, resource) ? Async.completed(null)
                : client.requestResource(new ResourceLoadRequest(resource), admitted);
            return loaded.thenCompose(ignored -> Async.supplyAsync(() -> {
                ResourceStamp state = ResourceStamp.current(client, resource);
                if (state == null) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The resource has no acknowledged server state");
                requireCurrent(lane, before, state);
                if (state.deleted() || !Long.toString(state.revision()).equals(invocation.expectedRevision())) {
                    throw new Rejected(AgentResult.Status.CONFLICT, "Read the current live resource revision before requesting diagnostics.");
                }
                UUID mutation = UUID.randomUUID();
                ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
                Map<String, Object> prepared;
                if (type.isGraph()) {
                    GraphResourceState graph = client.coreGraphResourceCache().state(resource).orElseThrow();
                    Object document = graph.functionSourceDocument() == null ? graph.graphDocument() : graph.functionSourceDocument();
                    prepared = client.prepareCoreGraphPayload(type, document, state.revision(), mutation, graph.activationState());
                } else prepared = document(lane.payload(before, state));
                var payload = ResourcePayloadCodecs.json().canonicalize(prepared);
                return new ResourceAuthoringQuery(ResourceAuthoringQuery.Kind.SAVE, resource, state.revision(), mutation, payload);
            }).thenCompose(query -> client.requestResourceAuthoring(query, admitted))
                .thenApplyAsync(response -> checked(target, client, before, validation(queryResult(response)))));
        }
        Plan plan = lane.plan(args.get("planId").getAsString());
        requirePlan(plan, before, context, target, lane);
        if (tool == Tool.VALIDATE) {
            ResourceAuthoringQuery query = new ResourceAuthoringQuery(plan.create ? ResourceAuthoringQuery.Kind.CREATE : ResourceAuthoringQuery.Kind.SAVE,
                plan.resource, plan.expectedRevision, plan.mutationId, plan.payload, null, plan.presentation);
            UUID validation = lane.beginValidation(plan);
            return client.requestResourceAuthoring(query, admitted).thenApplyAsync(response -> {
                requirePlan(plan, before, context, target, lane);
                JsonObject result = queryResult(response);
                if (valid(result)) lane.validated(plan, validation);
                return checked(target, client, before, validation(result));
            });
        }
        if (!lane.isValidated(plan) || !plan.mutationId.toString().equals(invocation.mutationId())
            || !Long.toString(plan.expectedRevision).equals(invocation.expectedRevision())
            || !matches(args, "resourceKey", plan.resource.key().canonicalText())
            || !matches(args, "payloadHash", plan.payload.checksum().canonicalText())
            || !matches(args, "operation", plan.operation())
            || !matches(args, "activationState", plan.activation.wireName())
            || !matches(args, "displayName", plan.displayName())
            || !matches(args, "path", plan.path())) {
            throw new Rejected(AgentResult.Status.STALE, "Apply requires the exact validated plan, mutation identity, revision and effects.");
        }
        ResourceOperation operation = plan.create ? new ResourceCreateRequest<>(plan.resource, plan.payload, plan.mutationId, plan.presentation)
            : new ResourceSaveRequest<>(plan.resource, plan.expectedRevision, plan.payload, plan.mutationId);
        return client.requestResource(operation, plan.expectedRevision, admitted).thenApplyAsync(response -> {
            JsonObject result = mutationResult(response);
            if (response.kind() == ProtocolEnvelope.Kind.CONFLICT) return new AgentResult(AgentResult.Status.CONFLICT, result,
                "The authoritative head changed. Read it and prepare a new plan.", "");
            if (result.has("status")) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The server did not confirm the apply outcome");
            return checked(target, client, before, result, true);
        }).exceptionallyCompose(failure -> recoverApply(before, target, client, plan, admitted));
    }

    private Async<AgentResult> mutate(Fence before, AgentTarget target, ReSyncFlowClient client,
                                       AgentInvocation invocation, BooleanSupplier admitted) {
        JsonObject args = invocation.arguments();
        ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(),
            ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
        ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
        if (!supported(type) || !OwnerId.of("restudio.resync").equals(resource.owner())) {
            throw new IllegalArgumentException("A registered ReSync resource key is required");
        }
        long expected = Long.parseLong(invocation.expectedRevision());
        ResourceStamp baseline = ResourceStamp.current(client, resource);
        if (baseline == null || baseline.deleted() || baseline.revision() != expected) {
            throw new Rejected(AgentResult.Status.CONFLICT, "Read the current resource and use its exact revision before changing it");
        }
        UUID mutation = UUID.fromString(invocation.mutationId());
        ResourceOperation operation = switch (args.get("action").getAsString()) {
            case "delete" -> new ResourceDeleteRequest(resource, expected, mutation);
            case "rename" -> new ResourceRenameRequest(resource, expected, args.get("displayName").getAsString(), mutation);
            case "move" -> new ResourceMoveRequest(resource, expected, args.get("path").getAsString(), mutation);
            case "activate" -> new ResourceActivateRequest(resource, expected,
                ResourceActivationState.valueOf(args.get("activationState").getAsString().toUpperCase(Locale.ROOT)), mutation);
            case "duplicate" -> new ResourceDuplicateRequest(resource, new ServerResourceLocator(before.catalog().serverId(),
                ResourceKey.parseCanonicalText(args.get("targetKey").getAsString())), expected, mutation,
                new ResourcePresentationIntent(args.get("displayName").getAsString(), args.get("path").getAsString(), 0), Map.of());
            default -> throw new IllegalArgumentException("Unknown resource action");
        };
        if (!client.resourceOperationAvailable(type, operation.kind())) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The selected resource owner does not advertise this action");
        }
        ServerResourceLocator receiptResource = operation instanceof ResourceDuplicateRequest duplicate ? duplicate.target() : resource;
        return client.requestResource(operation, expected, admitted).thenApplyAsync(response -> {
            JsonObject result = mutationResult(response);
            if (response.kind() == ProtocolEnvelope.Kind.CONFLICT) return new AgentResult(AgentResult.Status.CONFLICT, result,
                "The authoritative resource changed. Read its current revision before retrying", "");
            if (result.has("status")) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The server did not confirm the mutation outcome");
            return checked(target, client, before, result, true);
        }).exceptionally(failure -> AgentResult.failure(AgentResult.Status.UNAVAILABLE,
            "The resource action outcome needs recovery. Query resync.mutation.status with resourceKey "
                + receiptResource.key().canonicalText() + " and original mutationId " + mutation + " before retrying"));
    }

    private Async<AgentResult> recoverApply(Fence before, AgentTarget target, ReSyncFlowClient client,
                                             Plan plan, BooleanSupplier admitted) {
        String uncertain = "The apply outcome is uncertain. Query resync.mutation.status with resourceKey "
                + plan.resource.key().canonicalText() + " and original mutationId " + plan.mutationId + " before retrying";
        if (!admitted.getAsBoolean()) return Async.failed(new Rejected(AgentResult.Status.UNAVAILABLE, uncertain));
        ResourceAuthoringQuery query = new ResourceAuthoringQuery(ResourceAuthoringQuery.Kind.STATUS, plan.resource, 0L, plan.mutationId, null);
        return client.requestResourceAuthoring(query, admitted).thenApplyAsync(response -> {
            JsonObject receipt = queryResult(response);
            if (!plan.resource.canonicalText().equals(receipt.get("resource").getAsString())
                    || !plan.mutationId.toString().equals(receipt.get("mutationId").getAsString())) {
                throw new Rejected(AgentResult.Status.STALE, "The recovery receipt does not identify the original resource mutation");
            }
            String status = receipt.get("status").getAsString();
            boolean settled = receipt.get("settled").getAsBoolean();
            if (!settled || !Set.of("applied", "rejected").contains(status)) throw new Rejected(AgentResult.Status.UNAVAILABLE,
                    uncertain + ". Receipt status: " + status);
            JsonObject result = new JsonObject();
            copy(result, receipt, "revision");
            if (!"applied".equals(status)) result.addProperty("status", status);
            result.addProperty("recovered", true);
            AgentResult checked = checked(target, client, before, result, true);
            return "applied".equals(status) ? checked : new AgentResult(AgentResult.Status.INVALID, result, receipt.get("reason").getAsString(), "");
        }).exceptionally(failure -> failure(new Rejected(AgentResult.Status.UNAVAILABLE, uncertain)));
    }

    private static JsonObject mutationResult(ProtocolEnvelope<Map<String, Object>> response) {
        JsonObject result = new JsonObject();
        result.addProperty("revision", Long.toString(response.revision()));
        if (response.kind() != ProtocolEnvelope.Kind.ACK
                || response.status() != ProtocolEnvelope.Status.OK && response.status() != ProtocolEnvelope.Status.ACCEPTED) {
            result.addProperty("status", response.status().name().toLowerCase(Locale.ROOT));
        }
        return result;
    }

    private static boolean matches(JsonObject arguments, String name, String expected) {
        return !arguments.has(name) || expected.equals(arguments.get(name).getAsString());
    }

    private static void copy(JsonObject result, JsonObject source, String... fields) {
        for (String field : fields) if (source.has(field) && !source.get(field).isJsonNull()) result.add(field, source.get(field));
    }

    private static JsonObject validation(JsonObject outcome) {
        JsonObject result = new JsonObject();
        boolean valid = valid(outcome);
        result.addProperty("valid", valid);
        if (!valid) copy(result, outcome, "status", "revision");
        addValidation(result, outcome);
        return result;
    }

    private static boolean valid(JsonObject outcome) {
        return "valid".equals(outcome.get("status").getAsString()) && outcome.get("valid").getAsBoolean();
    }

    private static void addValidation(JsonObject result, JsonObject outcome) {
        if (outcome.get("diagnostics") instanceof JsonArray diagnostics && !diagnostics.isEmpty()) result.add("diagnostics", diagnostics);
        if (outcome.get("validation") instanceof JsonObject detail) {
            JsonObject summary = new JsonObject();
            copy(summary, detail, "structurallyValid", "evaluationSupported", "worldGenerationVerified", "supportScope", "omittedDiagnostics", "reason");
            if (detail.get("diagnostics") instanceof JsonArray diagnostics && !diagnostics.isEmpty()
                    && !diagnostics.equals(result.get("diagnostics"))) summary.add("diagnostics", diagnostics);
            if (!summary.isEmpty()) result.add("validation", summary);
        }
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
        return checked(target, client, before, result, false);
    }

    private boolean connectionCurrent(AgentTarget target, ReSyncFlowClient client, Fence before) {
        var connection = client.handshakeObservation();
        return !closed && clients.apply(target.id()) == client && target.connectionGeneration().equals(before.targetGeneration())
            && client.isConnectedState() && connection.authenticated() && connection.activeGeneration() == before.transportGeneration()
            && client.resourceRevisionReconciler().authorityEpoch(before.catalog().serverId().canonicalText()) == before.authorityEpoch();
    }

    private AgentResult checked(AgentTarget target, ReSyncFlowClient client, Fence before, JsonObject result, boolean receipt) {
        if (!(receipt ? connectionCurrent(target, client, before) : before.equals(fence(target, client)))) {
            throw new Rejected(AgentResult.Status.STALE, "The ReSync authority or catalog changed during the request.");
        }
        if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_BYTES) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The result exceeds the bounded output size. Request a smaller page.");
        }
        return AgentResult.success(result);
    }

    private static JsonObject queryResult(ProtocolEnvelope<Map<String, Object>> response) {
        if (!(response.body() instanceof ProtocolBody.ControlResponse control)) throw new Rejected(AgentResult.Status.FAILED, "The server returned no authoring result.");
        return JSON.toJsonTree(control.values()).getAsJsonObject();
    }

    private Async<AgentResult> resourceSchema(Lane lane, Fence before, AgentTarget target, ReSyncFlowClient client,
                                               AgentInvocation invocation, ServerResourceLocator resource, BooleanSupplier admitted) {
        if (!client.resourceSchemasAvailable()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "This ReSync server needs an update to expose resource authoring schemas");
        ResourceStamp baseline = ResourceStamp.current(client, resource);
        long expected = invocation.expectedRevision().isEmpty() ? baseline == null ? 0L : baseline.revision()
                : Long.parseLong(invocation.expectedRevision());
        return documentSchema(before, client, resource, expected, admitted).thenApplyAsync(schema -> {
            if (!Objects.equals(baseline, ResourceStamp.current(client, resource))) throw new Rejected(AgentResult.Status.STALE,
                    "The resource changed during schema inspection");
            JsonObject result = new JsonObject();
            result.add("revision", schema.get("revision"));
            result.addProperty("exists", !schema.has("exists") || schema.get("exists").getAsBoolean());
            result.add("definition", schema.get("definition"));
            result.add("definitionRevision", schema.get("definitionRevision"));
            lane.documentDescriptor(before, schema).read(invocation.arguments()).write(result);
            return checked(target, client, before, result);
        });
    }

    private Async<JsonObject> documentSchema(Fence before, ReSyncFlowClient client, ServerResourceLocator resource,
                                             long revision, BooleanSupplier admitted) {
        if (!client.resourceSchemasAvailable()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "This ReSync server needs an update to expose resource authoring schemas");
        ResourceAuthoringQuery query = new ResourceAuthoringQuery(ResourceAuthoringQuery.Kind.SCHEMA, resource,
                revision, UUID.randomUUID(), null);
        return client.requestResourceAuthoring(query, admitted).thenApplyAsync(response -> {
            if (!admitted.getAsBoolean()) throw new Rejected(AgentResult.Status.STALE, "The schema authority changed");
            JsonObject schema = queryResult(response);
            String status = schema.get("status").getAsString();
            if (!"available".equals(status)) throw new Rejected("conflict".equals(status) ? AgentResult.Status.CONFLICT : AgentResult.Status.UNAVAILABLE,
                    schema.get("reason").getAsString());
            if (!Long.toString(revision).equals(schema.get("revision").getAsString())
                    || !resource.type().canonicalText().equals(schema.get("definition").getAsString())) {
                throw new Rejected(AgentResult.Status.STALE, "The server schema did not match the requested resource type and revision");
            }
            return schema;
        });
    }

    private JsonObject catalog(Lane lane, Fence before, JsonObject args) {
        String query = text(args, "query", "").toLowerCase(Locale.ROOT);
        if (query.equals("*")) query = "";
        List<CatalogRow> definitions = lane.catalog(before);
        JsonObject result = new JsonObject();
        JsonArray rows = new JsonArray();
        int limit = integer(args, "limit", 20);
        String after = text(args, "after", "");
        String next = "";
        boolean complete = true;
        for (CatalogRow row : definitions) {
            if (row.hidden || row.key.compareTo(after) <= 0 || !row.search.contains(query)) continue;
            if (rows.size() == limit) { complete = false; break; }
            JsonObject value = new JsonObject();
            value.addProperty("definition", row.key);
            value.addProperty("name", row.name);
            rows.add(value);
            next = row.key;
        }
        result.add("definitions", rows);
        result.addProperty("complete", complete);
        result.addProperty("next", complete ? "" : next);
        return result;
    }

    private static JsonObject definition(Lane lane, Fence before, JsonObject args) {
        ContractRef<NodeId> id = ContractRef.parseCanonicalText(args.get("definition").getAsString(), NodeId::of);
        CatalogCachePublication.Entry entry = lane.client.catalogPublicationProjection().active().orElseThrow().entries().get(id);
        if (entry == null || entry.opaque() || entry.tombstone()) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "No readable definition with this exact identity is in the acknowledged catalog");
        }
        JsonObject result = new JsonObject();
        result.addProperty("definition", id.canonicalText());
        lane.descriptor(before, entry).node(args, result);
        return result;
    }

    private Async<AgentResult> template(Lane lane, Fence before, AgentContext context, AgentTarget target, ReSyncFlowClient client,
                                        JsonObject args, BooleanSupplier admission) {
        ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
        ReSyncResourceType resourceType = ReSyncResourceType.byTypeId(resource.resourceType().value());
        if (!supported(resourceType)) throw new IllegalArgumentException("A registered ReSync resource key is required");
        if (!resourceType.isGraph()) {
            ResourceStamp baseline = ResourceStamp.current(client, resource);
            long revision = baseline == null ? 0L : baseline.revision();
            return documentSchema(before, client, resource, revision, admission).thenApplyAsync(schema -> {
                if (!Objects.equals(baseline, ResourceStamp.current(client, resource))) throw new Rejected(AgentResult.Status.STALE, "The resource changed during template preparation");
                if (schema.has("exists") && schema.get("exists").getAsBoolean()) throw new Rejected(AgentResult.Status.CONFLICT, "This resource already exists. Read and edit its current document");
                Descriptor descriptor = lane.documentDescriptor(before, schema);
                JsonObject contract = descriptor.root().getAsJsonObject();
                if (!contract.has("template") || !contract.get("template").isJsonObject()) throw new Rejected(AgentResult.Status.UNAVAILABLE,
                        "This resource schema has no create template. Update ReSync or construct the document from its declared fields");
                JsonObject draft = contract.getAsJsonObject("template").deepCopy();
                draft.addProperty("id", resource.id());
                JsonObject result = new JsonObject();
                result.addProperty("defaultFolder", resourceType.defaultFolder());
                result.addProperty("createPath", FlowManager.canonicalResourcePath(resourceType, resource.id(), resourceType.defaultFolder()));
                JsonBody document = new JsonBody(CanonicalJson.canonicalize(document(draft.toString()), READ_LIMITS));
                result.addProperty("draftId", lane.storeDraft(context, target, before, resource, revision, baseline, document, "resource-document"));
                if (flag(args, "includeDocument", false)) document.write(result, "document");
                result.addProperty("format", "resource-document");
                result.addProperty("expectedRevision", Long.toString(revision));
                return checked(target, client, before, result);
            });
        }
        Async<AgentResult> result = Async.pending();
        CoreGraphDocumentAuthoringAdapter[] holder = new CoreGraphDocumentAuthoringAdapter[1];
        holder[0] = new CoreGraphDocumentAuthoringAdapter((id, request, consumer) -> client.requestAuthoringTemplate(id, request, response -> {
            consumer.accept(response);
            try {
                if (!admission.getAsBoolean()) throw new Rejected(AgentResult.Status.STALE, "The draft authority changed.");
                CoreGraphDocumentAuthoringAdapter.DraftResult accepted = holder[0].completed(id).orElseThrow();
                if (!accepted.accepted()) throw new Rejected(AgentResult.Status.INVALID, accepted.reason());
                JsonObject value = new JsonObject();
                ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
                if (type == null || !type.isGraph()) throw new Rejected(AgentResult.Status.INVALID, "A Flow, Function Or Command Key Is Required");
                value.addProperty("defaultFolder", type.defaultFolder());
                value.addProperty("createPath", FlowManager.canonicalResourcePath(type, resource.id(), type.defaultFolder()));
                JsonBody document = new JsonBody(accepted.editorSession().canonicalPayloadJson());
                String format = accepted.draft().functionSourceDocument() == null ? "graph-document" : "function-source";
                value.addProperty("draftId", lane.storeDraft(context, target, before, resource, 0L, null, document, format));
                if (flag(args, "includeDocument", false)) document.write(value, "document");
                value.addProperty("format", format);
                value.addProperty("expectedRevision", "0");
                result.complete(checked(target, client, before, value));
            } catch (RuntimeException failure) { result.complete(failure(failure)); }
        }), ignored -> client.activeCatalogAuthoringPublication());
        var request = holder[0].requestTemplate(resource, client.activeCatalogAuthoringPublication().orElseThrow());
        if (request.status() != CoreGraphDocumentAuthoringAdapter.RequestStatus.REQUESTED) {
            result.complete(AgentResult.failure(AgentResult.Status.UNAVAILABLE, request.reason()));
        }
        return Async.withTimeout(result, TaskSchedulers.current(), Duration.ofSeconds(35L));
    }

    private JsonObject edit(Lane lane, Fence before, AgentContext context, AgentTarget target, JsonObject args) {
        ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
        ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
        boolean embedded = type == ReSyncResourceType.CUSTOM_CONTENT;
        if (type == null || !type.isGraph() && !embedded) throw new IllegalArgumentException("A Flow, Function, Command or custom content key is required");
        long expected = Long.parseLong(args.get("expectedRevision").getAsString());
        if (expected < 0L || expected == Long.MAX_VALUE) throw new IllegalArgumentException("The resource revision is outside the supported range");
        GraphResourceState state = embedded ? null : lane.client.coreGraphResourceCache().state(resource).orElse(null);
        ResourceStamp baseline = ResourceStamp.current(lane.client, resource);
        if (baseline != null) {
            requireCurrent(lane, before, baseline);
            if (baseline.deleted() || baseline.revision() != expected) throw new Rejected(AgentResult.Status.CONFLICT, "Read the current resource revision before editing its draft.");
        } else if (expected != 0L || !hasDraft(args)) {
            throw new Rejected(AgentResult.Status.UNAVAILABLE, "Read the saved resource first, or supply an authoritative new template with expectedRevision 0.");
        }
        DraftCatalog catalog = lane.draftCatalog(before);
        Object document;
        JsonObject enclosing = null;
        CoreGraphEditorSession contentSession = null;
        String supplied = draftDocument(lane, context, target, before, resource, expected, args);
        if (embedded) {
            String payload = supplied != null ? supplied : lane.payload(before, baseline);
            enclosing = JsonParser.parseString(CanonicalJson.canonicalize(document(payload), READ_LIMITS)).getAsJsonObject();
            contentSession = CustomContentCoreEditor.prepare(FlowSerializer.deserializeCustomContent(enclosing.toString()), resource,
                expected, catalog.publication(), catalog.entries().values());
            document = contentSession.graphDocument();
        } else if (supplied != null) {
            JsonValue input = CanonicalJson.parseTree(supplied, READ_LIMITS);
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
        CoreGraphEditorSession session = contentSession != null ? contentSession : document instanceof FunctionSourceDocument source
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
                    if (descriptor.descriptor().get("metadata") instanceof Map<?, ?> metadata && Boolean.TRUE.equals(metadata.get("hidden"))) {
                        Object canonical = metadata.get("canonicalId");
                        throw new IllegalArgumentException(canonical instanceof String id && !id.isBlank()
                            ? "This compatibility node cannot be added. Use its canonical definition: " + id
                            : "This hidden definition is unavailable for new nodes");
                    }
                    if (protectedNode(type, catalog, definition)) throw new IllegalArgumentException("Resource entry and boundary nodes are managed by their resource template");
                    Map<String, Object> values = new LinkedHashMap<>();
                    JsonValue parsed = inlineJson(op, "values", "valuesJson");
                    if (parsed != null) {
                        if (!(parsed instanceof JsonValue.JsonObject object)) throw new IllegalArgumentException("Supply an object keyed by input pin IDs");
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
                    added.add(row);
                }
                case "setInput" -> {
                    GraphNode node = draftNode(session, aliases, op.get("node").getAsString());
                    if (embedded && protectedNode(type, catalog, node.definition())) throw new IllegalArgumentException("Edit custom content properties and trigger rules in the enclosing resource document");
                    var descriptor = catalog.definition(node.definition());
                    requireVersion(node, descriptor);
                    String pin = op.get("pin").getAsString();
                    FunctionParameterContract parameter = parameter(session, catalog, node, pin, true);
                    JsonValue value = inlineJson(op, "value", "valueJson");
                    if (value == null) throw new IllegalArgumentException("Supply a value for the pin");
                    Object input = value.toJava();
                    PinId identity = PinId.of(pin);
                    if (parameter == null) {
                        requirePin(descriptor, pin, true);
                        boolean linkedProperty = draftGraph(session).connections().stream().anyMatch(connection ->
                            connection.target().nodeId().equals(node.instanceId()) && connection.target().pinId().canonicalText().equals("property"));
                        GraphNode material = adapter.updateNodeValue(node, pin, input, authoring, linkedProperty);
                        session.setNodeValues(node.instanceId(), material.values());
                    } else {
                        TypedValue typed = literal(parameter.type(), input);
                        PinValue previous = node.values().get(identity);
                        if (previous != null) typed = new TypedValue(typed.type(), typed.state(), typed.variantId(), typed.value(), typed.locator(), previous.value().unknown());
                        session.setNodeValue(node.instanceId(), identity, typed);
                    }
                }
                case "connect" -> {
                    GraphEndpoint source = draftEndpoint(session, aliases, catalog, op.getAsJsonObject("source"), false);
                    GraphEndpoint destination = draftEndpoint(session, aliases, catalog, op.getAsJsonObject("target"), true);
                    if (draftGraph(session).connections().stream().anyMatch(value -> value.source().equals(source) && value.target().equals(destination))) throw new IllegalArgumentException("This exact connection already exists");
                    session.addConnection(new GraphConnection(ConnectionId.interactive(), source, destination));
                }
                case "removeNode" -> {
                    GraphNode node = draftNode(session, aliases, op.get("node").getAsString());
                    catalog.definition(node.definition(), false);
                    if (protectedNode(type, catalog, node.definition())) throw new IllegalArgumentException("Resource entry and boundary nodes cannot be removed from this draft");
                    session.removeNode(node.instanceId());
                }
                case "disconnect" -> {
                    ConnectionId identity = ConnectionId.parseCanonicalText(op.get("connectionId").getAsString());
                    if (draftGraph(session).connections().stream().noneMatch(value -> value.connectionId().equals(identity))) throw new IllegalArgumentException("This connection is absent from the draft");
                    session.setPassthroughs(draftGraph(session).passthroughs().stream().map(value -> new GraphPassthrough(value.nodeId(), value.inputPin(),
                        value.connectionIds().stream().filter(connection -> !connection.equals(identity)).toList(), value.unknown())).toList());
                    session.removeConnection(identity);
                }
                case "addParameter", "setParameter", "removeParameter" -> editParameter(session, catalog, op);
                default -> throw new IllegalArgumentException("Unknown semantic draft operation");
            }
            if (session.canonicalPayloadBytes().length > MAX_PAYLOAD) throw new IllegalArgumentException("The edited draft exceeds 32768 bytes. Use a smaller graph");
        }
        if (!Objects.equals(baseline, ResourceStamp.current(lane.client, resource))
            || !catalog.checksum().equals(lane.client.activeCatalogAuthoringChecksum().orElse(null))) {
            throw new Rejected(AgentResult.Status.STALE, "The resource or authoring catalog changed while editing. Start from the current draft baseline.");
        }
        JsonObject result = new JsonObject();
        String edited = embedded ? CanonicalJson.canonicalize(document(CustomContentCoreEditor.materializeDocument(session, enclosing,
            catalog.publication(), catalog.entries().values()).toString()), READ_LIMITS) : session.canonicalPayloadJson();
        if (edited.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD) throw new IllegalArgumentException("The edited resource document exceeds 32768 bytes");
        String format = embedded ? "resource-document" : session.isFunction() ? "function-source" : "graph-document";
        JsonBody body = new JsonBody(edited);
        result.addProperty("draftId", lane.storeDraft(context, target, before, resource, expected, baseline, body, format));
        if (flag(args, "includeDocument", false)) body.write(result, "document");
        if (!added.isEmpty()) result.add("addedNodes", added);
        if (session.isFunction()) result.add("parameters", parameters(session, catalog));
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
            || type == ReSyncResourceType.FUNCTION && catalog.projection().functionBoundary(definition).isPresent()
            || type == ReSyncResourceType.CUSTOM_CONTENT && CustomContentGraphAdapter.typeFromNode(flowType(definition)) != null;
    }

    private static FunctionParameterContract parameter(CoreGraphEditorSession session, DraftCatalog catalog, GraphNode node,
                                                        String pin, boolean input) {
        if (!session.isFunction()) return null;
        var boundary = catalog.projection().functionBoundary(node.definition()).orElse(null);
        if (boundary == null) return null;
        boolean outputs = boundary.role() == ReSyncTypedInteractionProjection.FunctionBoundaryRole.OUTPUTS;
        if (outputs != input) return null;
        FunctionSignature signature = session.functionSourceDocument().signature();
        return (outputs ? signature.outputs() : signature.inputs()).stream()
            .filter(value -> parameterPin(value.id(), input).canonicalText().equals(pin)).findFirst().orElse(null);
    }

    private static PinId parameterPin(FunctionParameterId parameter, boolean input) {
        return FunctionBoundaryPins.parameterPin(parameter, input ? CatalogNodeDescriptor.Direction.INPUT : CatalogNodeDescriptor.Direction.OUTPUT);
    }

    private static TypedValue literal(TypeExpr type, Object value) {
        return value == null ? TypedValue.nullValue(type) : TypedValue.value(type, value);
    }

    private static void editParameter(CoreGraphEditorSession session, DraftCatalog catalog, JsonObject op) {
        if (!session.isFunction()) throw new IllegalArgumentException("Parameter operations require a function draft");
        FunctionSignature signature = session.functionSourceDocument().signature();
        boolean add = "addParameter".equals(op.get("op").getAsString());
        boolean remove = "removeParameter".equals(op.get("op").getAsString());
        FunctionParameterId id = add ? FunctionParameterId.interactive() : FunctionParameterId.parseCanonicalText(op.get("parameterId").getAsString());
        FunctionParameterContract previous = signature.parameters().get(id);
        if (!add && previous == null) throw new IllegalArgumentException("The function parameter is absent from this draft");
        boolean input = add ? "input".equals(op.get("direction").getAsString()) : signature.inputs().stream().anyMatch(value -> value.id().equals(id));
        List<FunctionParameterContract> parameters = new ArrayList<>(input ? signature.inputs() : signature.outputs());
        if (remove) {
            for (GraphNode node : draftGraph(session).nodes()) {
                String pin = parameterPin(id, !input).canonicalText();
                if (parameter(session, catalog, node, pin, !input) == null) continue;
                if (draftGraph(session).connections().stream().anyMatch(connection ->
                    connection.source().nodeId().equals(node.instanceId()) && connection.source().pinId().canonicalText().equals(pin)
                        || connection.target().nodeId().equals(node.instanceId()) && connection.target().pinId().canonicalText().equals(pin))) {
                    throw new IllegalArgumentException("Disconnect the parameter's connections before removing it");
                }
                if (node.values().containsKey(PinId.of(pin))) session.removeNodeValue(node.instanceId(), PinId.of(pin));
            }
            parameters.removeIf(value -> value.id().equals(id));
        } else {
            if (signature.parameters().size() >= 128 && add) throw new IllegalArgumentException("A function draft supports at most 128 parameters");
            String name = op.get("name").getAsString();
            if (!name.equals(name.strip()) || name.chars().anyMatch(Character::isISOControl)
                || signature.parameters().values().stream().anyMatch(value -> !value.id().equals(id)
                    && name.equalsIgnoreCase(String.valueOf(value.unknown().getOrDefault("name", value.id().canonicalText()))))) {
                throw new IllegalArgumentException("Parameter names must be unique and contain no surrounding whitespace or control characters");
            }
            TypeExpr type = CoreGraphUiProjection.descriptorType(op.get("type").getAsString());
            catalog.requireType(type);
            boolean clear = op.has("clearDefault") && op.get("clearDefault").getAsBoolean();
            JsonValue supplied = inlineJson(op, "default", "defaultJson");
            if (clear && supplied != null) throw new IllegalArgumentException("Choose a default value or clearDefault");
            TypedValue value = clear || previous == null ? null : previous.defaultValue();
            if (supplied != null) value = literal(type, supplied.toJava());
            boolean required = op.has("required") ? op.get("required").getAsBoolean() : previous != null ? previous.required() : value == null;
            Map<String, Object> unknown = new LinkedHashMap<>(previous == null ? Map.of() : previous.unknown());
            unknown.put("name", name);
            FunctionParameterContract replacement = new FunctionParameterContract(id, type, required, value, unknown);
            if (add) parameters.add(replacement);
            else parameters.replaceAll(parameter -> parameter.id().equals(id) ? replacement : parameter);
        }
        if (input) session.setFunctionInputs(parameters);
        else session.setFunctionOutputs(parameters);
    }

    private static JsonArray parameters(CoreGraphEditorSession session, DraftCatalog catalog) {
        JsonArray result = new JsonArray();
        if (!session.isFunction()) return result;
        FunctionSignature signature = session.functionSourceDocument().signature();
        for (GraphNode node : draftGraph(session).nodes()) {
            var boundary = catalog.projection().functionBoundary(node.definition()).orElse(null);
            if (boundary == null) continue;
            boolean input = boundary.role() == ReSyncTypedInteractionProjection.FunctionBoundaryRole.INPUTS;
            for (FunctionParameterContract parameter : input ? signature.inputs() : signature.outputs()) {
                JsonObject value = new JsonObject();
                value.addProperty("parameterId", parameter.id().canonicalText());
                value.addProperty("name", String.valueOf(parameter.unknown().getOrDefault("name", parameter.id().canonicalText())));
                value.addProperty("direction", input ? "input" : "output");
                value.addProperty("typeJson", parameter.type().canonicalJson());
                value.addProperty("nodeId", node.instanceId().canonicalText());
                value.addProperty("pin", parameterPin(parameter.id(), !input).canonicalText());
                result.add(value);
            }
        }
        return result;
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
        var descriptor = catalog.definition(node.definition(), false);
        requireVersion(node, descriptor);
        PinId pin = PinId.of(args.get("pin").getAsString());
        if (parameter(session, catalog, node, pin.canonicalText(), input) == null) requirePin(descriptor, pin.canonicalText(), input);
        RepeatableElementId element = args.has("elementId") ? RepeatableElementId.parseCanonicalText(args.get("elementId").getAsString()) : null;
        BranchId branch = args.has("branchId") ? BranchId.of(args.get("branchId").getAsString()) : null;
        if (element != null && node.repeatables().stream().flatMap(value -> value.elements().stream()).noneMatch(value -> value.elementId().equals(element))) throw new IllegalArgumentException("The repeatable element is absent from this node");
        if (branch != null && node.branches().stream().noneMatch(value -> value.branchId().equals(branch))) throw new IllegalArgumentException("The branch is absent from this node");
        return new GraphEndpoint(node.instanceId(), pin, element, branch);
    }

    private JsonObject preparePlan(Lane lane, Fence before, AgentContext context, AgentTarget target, JsonObject args) {
        if (!lane.client.resourceAuthoringAvailable()) throw new Rejected(AgentResult.Status.UNAVAILABLE, "This ReSync server does not advertise typed resource validation and durable mutation lookup.");
        ServerResourceLocator resource = new ServerResourceLocator(before.catalog().serverId(), ResourceKey.parseCanonicalText(args.get("resourceKey").getAsString()));
        ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
        if (!supported(type)) throw new IllegalArgumentException("A registered ReSync resource key is required");
        boolean create = args.get("operation").getAsString().equals("create");
        String name = text(args, "displayName", "");
        String path = text(args, "path", "");
        if (!create && (!name.isEmpty() || !path.isEmpty())) {
            throw new IllegalArgumentException("Saving a document requires empty displayName and path. Creation owns presentation intent");
        }
        long expected = Long.parseLong(args.get("expectedRevision").getAsString());
        if (expected < 0L || expected == Long.MAX_VALUE) throw new IllegalArgumentException("The resource revision is outside the supported range");
        UUID mutation = args.has("mutationId") ? UUID.fromString(args.get("mutationId").getAsString()) : UUID.randomUUID();
        ResourceActivationState activation = ResourceActivationState.valueOf(args.get("activationState").getAsString().toUpperCase(Locale.ROOT));
        ResourcePresentationIntent presentation = create ? new ResourcePresentationIntent(name,
                path.isEmpty() ? FlowManager.canonicalResourcePath(type, resource.id(), type.defaultFolder()) : path, 0) : null;
        if (presentation != null && !presentation.path().equals(FlowManager.canonicalResourcePath(type, resource.id(), presentation.path()))) {
            throw new IllegalArgumentException("Creation path must be beneath the resource's default folder and end with its exact ID and .json");
        }
        ResourceStamp baseline = ResourceStamp.current(lane.client, resource);
        String supplied = draftDocument(lane, context, target, before, resource, expected, args);
        JsonArray changes = args.getAsJsonArray("changes");
        if (changes != null && changes.isEmpty()) throw new IllegalArgumentException("Supply at least one document change");
        if (changes != null && type.isGraph()) throw new IllegalArgumentException("Use resync.graph.edit to change graphs");
        if (changes != null && supplied == null && !create && baseline != null && !baseline.deleted() && baseline.revision() == expected) {
            supplied = lane.payload(before, baseline);
        }
        if (supplied == null) throw new IllegalArgumentException("Supply a document, a draftId, or changes to the current saved document");
        Map<String, Object> prepared;
        if (type.isGraph()) {
            JsonValue input = CanonicalJson.parseTree(supplied);
            Object document = type == ReSyncResourceType.FUNCTION ? FunctionSourceDocumentCodec.INSTANCE.decode(input) : GraphDocumentCodec.INSTANCE.decode(input);
            GraphDocument graph = document instanceof GraphDocument value ? value : ((FunctionSourceDocument) document).graph();
            if (!resource.equals(graph.resource()) || !before.catalog().catalogBinding().equals(graph.catalogBinding())
                || graph.revision() != expected) throw new Rejected(AgentResult.Status.CONFLICT, "Document identity, revision and catalog must match the exact proposed baseline.");
            prepared = lane.client.prepareCoreGraphPayload(type, document, expected, mutation, activation);
        } else {
            if (changes != null) {
                JsonObject draft = JsonParser.parseString(supplied).getAsJsonObject();
                for (JsonElement change : changes) change(draft, change.getAsJsonObject());
                supplied = draft.toString();
            }
            prepared = document(supplied);
            Object enabled = prepared.get("enabled");
            if (enabled == null ? activation != ResourceActivationState.ACTIVE
                : !(enabled instanceof Boolean state) || state != (activation == ResourceActivationState.ACTIVE)) {
                throw new IllegalArgumentException("Activation intent must match the resource document's enabled value");
            }
            Object document = type.deserialize(CanonicalJson.canonicalize(prepared));
            if (document == null || !resource.id().equals(type.extractId(document))) throw new IllegalArgumentException("Resource document identity must match the typed resource key");
        }
        CanonicalPayload<Map<String, Object>> payload = ResourcePayloadCodecs.json().canonicalize(prepared);
        if (CanonicalJson.canonicalBytes(payload.value()).length > ResourceAuthoringQuery.MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("The prepared resource exceeds the payload limit");
        String authoring = lane.client.activeCatalogAuthoringChecksum().orElseThrow().canonicalText();
        if (!create && (baseline == null || baseline.deleted() || baseline.revision != expected)) throw new Rejected(AgentResult.Status.CONFLICT, "Load the exact authoritative resource revision before preparing an edit.");
        if (create && (baseline == null ? expected != 0L : !baseline.deleted() || baseline.revision() != expected)) {
            throw new Rejected(AgentResult.Status.CONFLICT, "Creation requires revision 0 for an absent resource or its exact acknowledged tombstone revision");
        }
        String id = CanonicalJson.sha256("agent.resync.plan", List.of(context.userId(), context.sessionId(), target.id(),
            target.connectionGeneration(), before.catalog().canonicalText(), Long.toString(before.catalogRevision()), authoring,
            Long.toString(before.authorityEpoch()), resource.canonicalText(), Long.toString(expected), mutation.toString(),
            context.stamp().grantRevision(), context.stamp().policyRevision(),
            payload.checksum().canonicalText(), create ? List.of(presentation.displayName(), presentation.path(), presentation.sortOrder()) : List.of()));
        Plan plan = new Plan(id, before, context.userId(), context.sessionId(), target.id(), resource, expected, mutation,
            payload, create, presentation, activation, authoring, baseline, context.authority());
        lane.store(plan);
        JsonObject result = new JsonObject();
        result.addProperty("planId", id);
        if (!args.has("mutationId")) result.addProperty("mutationId", mutation.toString());
        result.addProperty("validated", false);
        return result;
    }

    private static void requirePlan(Plan plan, Fence before, AgentContext context, AgentTarget target, Lane lane) {
        if (!context.authority().current() || !plan.authority.current() || !plan.fence.equals(before) || !plan.user.equals(context.userId())
            || !plan.session.equals(context.sessionId()) || !plan.target.equals(target.id())
            || !lane.client.activeCatalogAuthoringChecksum().map(ContentHash::canonicalText).filter(plan.authoring::equals).isPresent()
            || !Objects.equals(plan.baseline, ResourceStamp.current(lane.client, plan.resource))) {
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

    private record Draft(AgentContext owner, Fence fence, AgentTarget target, ServerResourceLocator resource,
                         long revision, ResourceStamp baseline, JsonBody document, String format) { }

    private static boolean hasDraft(JsonObject args) {
        return args.has("document") || args.has("draftId");
    }

    private static boolean flag(JsonObject args, String key, boolean fallback) {
        return args.has(key) ? args.get(key).getAsBoolean() : fallback;
    }

    private static JsonValue inlineJson(JsonObject input, String field, String legacy) {
        if (!input.has(field) && !input.has(legacy)) return null;
        if (input.has(field) && input.has(legacy)) throw new IllegalArgumentException("Supply only " + field);
        String json = input.has(field) ? input.get(field).toString() : input.get(legacy).getAsString();
        if (json.getBytes(StandardCharsets.UTF_8).length > 8192) throw new IllegalArgumentException("The JSON value exceeds 8192 bytes");
        return CanonicalJson.parseTree(json, READ_LIMITS);
    }

    private static String draftDocument(Lane lane, AgentContext context, AgentTarget target, Fence before,
                                        ServerResourceLocator resource, long revision, JsonObject args) {
        if (args.has("draftId")) {
            if (args.has("document")) throw new IllegalArgumentException("Supply either draftId or document");
            Draft draft = lane.draft(args.get("draftId").getAsString(), context, target, before, resource);
            if (revision != draft.revision()) throw new Rejected(AgentResult.Status.CONFLICT, "Use the revision the draft was based on");
            return draft.document().text;
        }
        JsonElement document = args.get("document");
        return document == null ? null : document.isJsonObject() ? document.toString() : document.getAsString();
    }

    private static void change(JsonObject draft, JsonObject change) {
        String path = change.get("path").getAsString();
        if (!path.startsWith("/")) throw new IllegalArgumentException("Document change paths must use JSON pointers");
        String[] parts = path.substring(1).split("/", -1);
        if (parts.length > 24) throw new IllegalArgumentException("The document change path is too deep");
        JsonElement parent = draft;
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].matches(".*~([^01]|$).*")) throw new IllegalArgumentException("Invalid JSON pointer escape");
            String key = parts[i].replace("~1", "/").replace("~0", "~");
            if (i == 0 && key.equals("id")) throw new IllegalArgumentException("Resource identity cannot be changed");
            boolean last = i == parts.length - 1;
            boolean remove = change.get("op").getAsString().equals("remove");
            if (parent instanceof JsonObject object) {
                if (!last) parent = object.get(key);
                else if (!remove) object.add(key, change.get("value").deepCopy());
                else if (object.remove(key) == null) throw new IllegalArgumentException("Document field is absent at " + path);
            } else if (parent instanceof JsonArray array) {
                if (!key.matches("0|[1-9][0-9]{0,8}")) throw new IllegalArgumentException("Use a zero-based array index at " + path);
                int index = Integer.parseInt(key);
                if (index >= array.size()) throw new IllegalArgumentException("Array index is outside the document at " + path);
                if (!last) parent = array.get(index);
                else if (remove) array.remove(index);
                else array.set(index, change.get("value").deepCopy());
            } else throw new IllegalArgumentException("No editable document field at " + path);
        }
    }

    private record CatalogRow(String key, String search, String name, boolean hidden) {
        private static CatalogRow of(CatalogCachePublication.Entry entry) {
            JsonObject descriptor = JsonParser.parseString(entry.data().canonicalText()).getAsJsonObject();
            String key = entry.definitionKey().canonicalText();
            String name = text(descriptor, "displayName", key);
            String description = text(descriptor, "description", "");
            JsonObject metadata = descriptor.getAsJsonObject("metadata");
            boolean hidden = metadata != null && metadata.has("hidden") && metadata.get("hidden").getAsBoolean();
            return new CatalogRow(key, (key + " " + name + " " + description).toLowerCase(Locale.ROOT), name, hidden);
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
                ReSyncResourceType type = ReSyncResourceType.byTypeId(locator.resourceType().value());
                if (tool == Tool.READ && supported(type) && !type.isGraph()) {
                    ResourceStamp current = ResourceStamp.current(client, locator);
                    if (current == null) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The typed resource has no acknowledged server state");
                    requireCurrent(lane, before, current);
                    if (!invocation.expectedRevision().isEmpty() && !Long.toString(current.revision()).equals(invocation.expectedRevision())) {
                        return new AgentResult(AgentResult.Status.CONFLICT, resourceState(current.revision(), current.deleted()), "The acknowledged resource revision differs from the expected revision", "");
                    }
                    result = resourceState(current.revision(), current.deleted());
                    if (!current.deleted() && flag(args, "includePayload", true)) {
                        JsonBody payload = lane.payloadBody(before, current);
                        if (payload.length() > integer(args, "maxChars", MAX_PAYLOAD)) {
                            throw new Rejected(AgentResult.Status.UNAVAILABLE, "The resource document exceeds the requested read limit");
                        }
                        payload.write(result, "payload");
                    }
                    result.addProperty("format", current.deleted() ? "tombstone" : "resource-document");
                    if (result.toString().getBytes(StandardCharsets.UTF_8).length > MAX_OUTPUT_BYTES) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The typed resource exceeds the requested output limit");
                    if (!before.equals(fence(target, client))) throw new Rejected(AgentResult.Status.STALE, "The ReSync authority changed during the read");
                    requireCurrent(lane, before, current);
                    return AgentResult.success(result);
                }
                resource = lane.client.coreGraphResourceCache().state(locator).orElseThrow(() ->
                    new Rejected(AgentResult.Status.UNAVAILABLE, "The typed resource is not in the loaded acknowledged graph view. Open or refresh it in ReSync first."));
                requireCurrent(lane, before, resource);
                if (!invocation.expectedRevision().isEmpty() && !Long.toString(resource.revision()).equals(invocation.expectedRevision())) {
                    return new AgentResult(AgentResult.Status.CONFLICT, resourceState(resource.revision(), resource.tombstone()),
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
            return failure(failure);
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
        if (tool.writes()) {
            UUID.fromString(invocation.mutationId());
            if (!invocation.expectedRevision().matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Expected revision is required");
        }
    }

    private static JsonObject search(Lane lane, Fence fence, JsonObject args) {
        String query = text(args, "query", "").toLowerCase(Locale.ROOT);
        if (query.equals("*")) query = "";
        String type = text(args, "type", "");
        String after = text(args, "after", "");
        int limit = integer(args, "limit", 8);
        Index index = lane.index(fence);
        String expected = text(args, "viewRevision", "");
        if (!expected.isEmpty() && !expected.equals(index.revision()) || !after.isEmpty() && expected.isEmpty()) {
            throw new Rejected(AgentResult.Status.STALE, "The discovery cursor requires the same acknowledged view revision. Restart the search.");
        }
        JsonArray rows = new JsonArray();
        boolean more = false;
        String cursor = "";
        for (ResourceStamp resource : index.resources()) {
            String key = resource.resource().key().canonicalText();
            if (key.compareTo(after) <= 0 || !type.isEmpty() && !resource.resource().resourceType().value().equals(type)
                || !key.toLowerCase(Locale.ROOT).contains(query)) continue;
            requireCurrent(lane, fence, resource);
            if (rows.size() == limit) {
                more = true;
                break;
            }
            rows.add(row(resource));
            cursor = key;
        }
        JsonObject result = new JsonObject();
        result.addProperty("viewRevision", index.revision());
        result.addProperty("viewComplete", !more);
        result.addProperty("next", more ? cursor : "");
        result.add("resources", rows);
        return result;
    }

    private static JsonObject read(Lane lane, Fence fence, GraphResourceState resource, JsonObject args) {
        JsonObject result = resourceState(resource.revision(), resource.tombstone());
        if (!resource.tombstone() && flag(args, "includePayload", true)) {
            JsonBody payload = lane.payloadBody(fence, resource);
            if (payload.length() > integer(args, "maxChars", MAX_PAYLOAD)) {
                throw new Rejected(AgentResult.Status.UNAVAILABLE, "The acknowledged graph exceeds the requested read limit. Use its bounded node schema or declared references projection.");
            }
            payload.write(result, "payload");
        }
        result.addProperty("format", resource.tombstone() ? "tombstone" : "asset-envelope");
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
        JsonObject result = new JsonObject();
        result.addProperty("revision", Long.toString(resource.revision()));
        result.addProperty("nodeId", selected.instanceId().canonicalText());
        result.addProperty("definition", definition.definitionKey().canonicalText());
        result.addProperty("definitionRevision", Long.toString(definition.revision()));
        result.addProperty("exists", true);
        lane.descriptor(fence, definition).node(args, result);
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
        JsonObject result = new JsonObject();
        result.addProperty("revision", Long.toString(resource.revision()));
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

    private static JsonObject row(ResourceStamp resource) {
        JsonObject result = resourceState(resource.revision(), resource.deleted());
        result.addProperty("resourceKey", resource.resource().key().canonicalText());
        return result;
    }

    private static JsonObject resourceState(long revision, boolean deleted) {
        JsonObject result = new JsonObject();
        result.addProperty("revision", Long.toString(revision));
        if (deleted) result.addProperty("deleted", true);
        return result;
    }

    private static boolean supported(ReSyncResourceType type) {
        return type != null && type.enabled() && type != ReSyncResourceType.PROJECT_METADATA;
    }

    private static boolean readable(ReSyncFlowClient client, ServerResourceLocator resource) {
        if (ResourceStamp.current(client, resource) == null) return false;
        ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
        if (!type.isGraph()) return true;
        GraphResourceState state = client.coreGraphResourceCache().state(resource).orElse(null);
        return state != null && (state.tombstone()
                || client.coreGraphResourceCache().projection(resource, state.revision(), state.mutationId(), state.protocolHash()).isPresent());
    }

    private static Map<String, Object> document(String text) {
        Object parsed = CanonicalJson.parse(text);
        if (!(parsed instanceof Map<?, ?> values)) throw new IllegalArgumentException("The typed resource document must be a JSON object");
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException("Resource document keys must be text");
            result.put(key, entry.getValue());
        }
        return result;
    }

    private static void requireCurrent(Lane lane, Fence fence, ResourceStamp resource) {
        if (!resource.equals(ResourceStamp.current(lane.client, resource.resource()))
            || lane.client.resourceRevisionReconciler().authorityEpoch(resource.resource().serverId().canonicalText()) != fence.authorityEpoch()) {
            throw new Rejected(AgentResult.Status.STALE, "The acknowledged typed resource changed during the operation");
        }
        ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resource().resourceType().value());
        if (type.isGraph()) requireCurrent(lane, fence, lane.client.coreGraphResourceCache().state(resource.resource()).orElseThrow());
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
            Set<String> tags = new HashSet<>(Set.of("resync", "graph", "resource", tool.name().toLowerCase(Locale.ROOT)));
            if (!Set.of(Tool.EDIT, Tool.REFERENCES).contains(tool)) {
                for (ReSyncResourceType type : ReSyncResourceType.values()) if (supported(type)) tags.add(type.typeId());
            }
            if (tool == Tool.EDIT) tags.add("custom_content");
            String revision = switch (tool) {
                case DEFINITION, SCHEMA -> "8";
                case CATALOG, READ, TEMPLATE, EDIT -> "7";
                default -> "6";
            };
            capability = new AgentCapability(tool.id, revision, "resync", tool.title, tool.summary,
                Set.copyOf(tags), Set.of("server"),
                tool.writes() ? AgentCapability.Effect.WRITE : AgentCapability.Effect.READ,
                tool.writes() ? AgentCapability.Risk.MODERATE : AgentCapability.Risk.LOW,
                tool.writes() ? Set.of("resync.read", "resync.write") : Set.of("resync.read"), "resync.typed-catalog",
                ReSyncToolSchemas.input(tool.name()), ReSyncToolSchemas.output(tool.name()),
                tool.writes() ? AgentCapability.Idempotency.REQUIRED : AgentCapability.Idempotency.READ_ONLY,
                tool == Tool.DIAGNOSTICS || tool.writes()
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
        private final Map<String, Draft> drafts = new LinkedHashMap<>();
        private final Set<String> validated = new HashSet<>();
        private final Map<String, UUID> validations = new LinkedHashMap<>();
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
            validations.clear();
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
            if (plans.size() >= 16) { String first = plans.keySet().iterator().next(); plans.remove(first); validated.remove(first); validations.remove(first); }
            plans.put(plan.id, plan);
            validated.remove(plan.id);
            validations.remove(plan.id);
        }

        private String storeDraft(AgentContext context, AgentTarget target, Fence fence, ServerResourceLocator resource,
                                  long revision, ResourceStamp baseline, JsonBody document, String format) {
            if (document.text.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD) {
                throw new IllegalArgumentException("The draft exceeds the resource document size limit");
            }
            String id = UUID.randomUUID().toString();
            synchronized (this) {
                if (closed || !context.authority().current()) throw new Rejected(AgentResult.Status.STALE, "The draft authority changed");
                if (drafts.size() >= 16) drafts.remove(drafts.keySet().iterator().next());
                drafts.put(id, new Draft(context, fence, target, resource, revision, baseline, document, format));
            }
            return id;
        }

        private Draft draft(String id, AgentContext context, AgentTarget target, Fence fence, ServerResourceLocator resource) {
            Draft draft;
            synchronized (this) { draft = drafts.get(id); }
            if (draft == null || !context.sameAccess(draft.owner()) || !target.equals(draft.target())
                    || !fence.equals(draft.fence()) || !resource.equals(draft.resource())
                    || !Objects.equals(draft.baseline(), ResourceStamp.current(client, resource))) {
                throw new Rejected(AgentResult.Status.STALE, "The draft expired or its resource revision changed. Start from the current resource or template.");
            }
            return draft;
        }

        private synchronized Plan plan(String id) {
            Plan plan = plans.get(id);
            if (closed || plan == null) throw new Rejected(AgentResult.Status.STALE, "The prepared plan expired or its baseline changed. Prepare a fresh plan.");
            return plan;
        }

        private synchronized void validated(Plan plan, UUID validation) {
            if (plans.get(plan.id) != plan || !validation.equals(validations.get(plan.id))) {
                throw new Rejected(AgentResult.Status.STALE, "The plan or validation request changed during validation.");
            }
            validated.add(plan.id);
        }

        private synchronized UUID beginValidation(Plan plan) {
            if (plans.get(plan.id) != plan) throw new Rejected(AgentResult.Status.STALE, "The plan changed before validation.");
            UUID validation = UUID.randomUUID();
            validated.remove(plan.id);
            validations.put(plan.id, validation);
            return validation;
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
            Set<TypeReference> types = new HashSet<>();
            if (publication.types().size() > MAX_RESOURCES) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The type catalog exceeds the draft limit");
            for (var entry : publication.types()) if (entry.selectable() && !entry.opaque()) {
                types.add(TypeReference.of(entry.reference().owner().canonicalText(), entry.reference().id().value()));
            }
            DraftCatalog prepared = new DraftCatalog(fence, checksum, publication, projection, snapshot.entries(), Set.copyOf(capabilities), Set.copyOf(types));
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
            List<ResourceIdentity> identities = client.resourceRevisionReconciler().identities(fence.catalog().serverId().canonicalText());
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                if (index != null && index.fence().equals(fence) && index.identities() == identities) return index;
                generation = change;
            }
            Map<ServerResourceLocator, GraphResourceState> states = client.coreGraphResourceCache().states();
            if (states.size() > MAX_RESOURCES) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The loaded ReSync graph view exceeds the discovery limit.");
            List<ResourceStamp> resources = new ArrayList<>(states.values().stream()
                .filter(state -> state.resource().serverId().equals(fence.catalog().serverId()))
                .map(ResourceStamp::of).toList());
            for (ResourceIdentity identity : identities) {
                ReSyncResourceType type = ReSyncResourceType.byTypeId(identity.typeId());
                if (!supported(type) || type.isGraph() || identity.stamp().authorityEpoch() != fence.authorityEpoch()) continue;
                ServerResourceLocator resource = new ServerResourceLocator(fence.catalog().serverId(),
                    new ResourceKey(ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(type.typeId())), identity.resourceId()));
                resources.add(new ResourceStamp(resource, identity.stamp().revision(), UUID.fromString(identity.stamp().mutationId()),
                    new ContentHash(identity.stamp().payloadHash()), identity.stamp().deleted()));
            }
            if (resources.size() > MAX_RESOURCES) throw new Rejected(AgentResult.Status.UNAVAILABLE, "The typed resource view exceeds the discovery limit");
            resources.sort(Comparator.comparing(resource -> resource.resource().key().canonicalText()));
            List<Object> stamps = new ArrayList<>();
            stamps.add(List.of(fence.targetGeneration(), Integer.toString(fence.transportGeneration()),
                Long.toString(fence.authorityEpoch()), fence.catalog().canonicalText(), Long.toString(fence.catalogRevision())));
            for (ResourceStamp resource : resources) {
                stamps.add(List.of(resource.resource().canonicalText(), Long.toString(resource.revision()),
                    resource.mutation().toString(), resource.hash().canonicalText(), resource.deleted()));
            }
            Index prepared = new Index(fence, List.copyOf(resources), CanonicalJson.sha256("agent.resync.view", stamps), identities);
            synchronized (this) {
                if (closed || generation != change || client.resourceRevisionReconciler().identities(fence.catalog().serverId().canonicalText()) != identities) {
                    throw new Rejected(AgentResult.Status.STALE, "The acknowledged resource view changed during discovery.");
                }
                if (index == null || !index.fence().equals(fence) || index.identities() != identities) index = prepared;
                return index;
            }
        }

        private JsonBody payloadBody(Fence fence, GraphResourceState state) {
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
            Payload prepared = new Payload(stamp, fence, text == null ? null : new JsonBody(text));
            requireCurrent(this, fence, state);
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                if (payloads.size() >= 16) payloads.remove(payloads.keySet().iterator().next());
                payloads.put(state.resource(), prepared);
            }
            return prepared.read();
        }

        private String payload(Fence fence, ResourceStamp stamp) {
            return payloadBody(fence, stamp).text;
        }

        private JsonBody payloadBody(Fence fence, ResourceStamp stamp) {
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected resource view was disposed");
                Payload existing = payloads.get(stamp.resource());
                if (existing != null && existing.fence().equals(fence) && existing.stamp().equals(stamp)) return existing.read();
            }
            ReSyncResourceRevisionReconciler.ResourceResult accepted = client.resourceRevisionReconciler().get(
                stamp.resource().serverId().canonicalText(), stamp.resource().resourceType().value(), stamp.resource().id());
            if (accepted == null || accepted.payload() == null || accepted.authorityEpoch() != fence.authorityEpoch()) {
                throw new Rejected(AgentResult.Status.UNAVAILABLE, "The typed resource has no verified payload in the current authority epoch");
            }
            if (accepted.revision() != stamp.revision() || !accepted.mutationId().equals(stamp.mutation().toString())
                || !accepted.payloadHash().equals(stamp.hash().canonicalText()) || accepted.deleted() != stamp.deleted()) {
                throw new Rejected(AgentResult.Status.STALE, "The typed resource changed before its payload was admitted");
            }
            String text;
            try {
                Object value = CanonicalJson.parse(accepted.payload().toString());
                boundPayload(value, 0, new int[]{8192, MAX_PAYLOAD});
                text = CanonicalJson.canonicalize(value, READ_LIMITS);
            } catch (IllegalArgumentException failure) { text = null; }
            Payload prepared = new Payload(stamp, fence, text == null ? null : new JsonBody(text));
            requireCurrent(this, fence, stamp);
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected resource view was disposed");
                if (payloads.size() >= 16) payloads.remove(payloads.keySet().iterator().next());
                payloads.put(stamp.resource(), prepared);
            }
            return prepared.read();
        }

        private Descriptor documentDescriptor(Fence fence, JsonObject schema) {
            return descriptor(fence, "resource:" + schema.get("definition").getAsString(),
                    Long.parseLong(schema.get("definitionRevision").getAsString()), schema.get("descriptor").getAsString());
        }

        private Descriptor descriptor(Fence fence, CatalogCachePublication.Entry definition) {
            return descriptor(fence, definition.definitionKey().canonicalText(), definition.revision(), definition.data().canonicalText());
        }

        private Descriptor descriptor(Fence fence, String key, long revision, String text) {
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                Descriptor resident = descriptors.get(key);
                if (resident != null && resident.fence().equals(fence) && resident.revision() == revision) return resident;
            }
            Descriptor prepared = new Descriptor(fence, revision, text, JsonParser.parseString(text));
            synchronized (this) {
                if (closed) throw new Rejected(AgentResult.Status.STALE, "The selected ReSync view was disposed.");
                if (descriptors.size() >= 32) descriptors.remove(descriptors.keySet().iterator().next());
                descriptors.put(key, prepared);
            }
            return prepared;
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
            drafts.clear();
            validated.clear();
            validations.clear();
            hydrated.clear();
            catalogRows = List.of();
            draftCatalog = null;
        }
    }

    private record DraftCatalog(Fence fence, ContentHash checksum, CatalogAuthoringPublication publication,
                                ReSyncTypedInteractionProjection projection,
                                Map<ContractRef<NodeId>, CatalogCachePublication.Entry> entries,
                                Set<ContractRef<CapabilityId>> capabilities, Set<TypeReference> types) {
        private void requireType(TypeExpr type) {
            switch (type) {
                case TypeExpr.Named named -> {
                    if (!types.contains(named.reference())) throw new IllegalArgumentException("The parameter type is absent from the acknowledged catalog: " + named.reference());
                    named.arguments().forEach(this::requireType);
                }
                case TypeExpr.OptionalType optional -> requireType(optional.element());
                case TypeExpr.ListType list -> requireType(list.element());
                case TypeExpr.MapType map -> { requireType(map.key()); requireType(map.value()); }
                case TypeExpr.TupleType tuple -> tuple.elements().forEach(this::requireType);
                case TypeExpr.ResultType result -> { requireType(result.success()); requireType(result.failure()); }
                case TypeExpr.UnionType union -> union.variants().forEach(variant -> requireType(variant.type()));
                case TypeExpr.ResourceType resource -> {}
                case TypeExpr.OpaqueType opaque -> throw new IllegalArgumentException("Opaque parameter types cannot be edited");
            }
        }

        private ReSyncGenericDescriptorProjection.Projection definition(ContractRef<NodeId> identity) {
            return definition(identity, true);
        }

        private ReSyncGenericDescriptorProjection.Projection definition(ContractRef<NodeId> identity, boolean fields) {
            CatalogCachePublication.Entry entry = entries.get(identity);
            var descriptor = projection.descriptor(identity).orElse(null);
            if (entry == null || !entry.present() || entry.opaque() || entry.state() != CatalogCacheState.ACTIVE
                || descriptor == null || descriptor.status() != ReSyncGenericDescriptorProjection.Status.ACTIVE
                    && (fields || descriptor.status() != ReSyncGenericDescriptorProjection.Status.READ_ONLY)
                || fields && descriptor.readOnly() || descriptor.revision() != entry.revision()
                || !capabilities.containsAll(entry.requiredCapabilities())) {
                throw new Rejected(AgentResult.Status.UNAVAILABLE, "This definition cannot be authored from the acknowledged catalog: " + identity.canonicalText());
            }
            return descriptor;
        }
    }

    private record Fence(String targetGeneration, int transportGeneration, long authorityEpoch,
                         CatalogCacheKey catalog, long catalogRevision) {
    }

    private record ResourceStamp(ServerResourceLocator resource, long revision, UUID mutation, ContentHash hash, boolean deleted) {
        private static ResourceStamp of(GraphResourceState state) {
            return new ResourceStamp(state.resource(), state.revision(), state.mutationId(), state.protocolHash(), state.tombstone());
        }

        private static ResourceStamp current(ReSyncFlowClient client, ServerResourceLocator resource) {
            ReSyncResourceType type = ReSyncResourceType.byTypeId(resource.resourceType().value());
            if (!supported(type) || !OwnerId.of("restudio.resync").equals(resource.owner())) return null;
            if (type.isGraph()) return client.coreGraphResourceCache().state(resource).map(ResourceStamp::of).orElse(null);
            ReSyncResourceRevisionReconciler.Stamp stamp = client.resourceRevisionReconciler().stamp(resource.serverId().canonicalText(), type.typeId(), resource.id());
            return stamp == null || stamp.authorityEpoch() != client.resourceRevisionReconciler().authorityEpoch(resource.serverId().canonicalText())
                ? null : new ResourceStamp(resource, stamp.revision(), UUID.fromString(stamp.mutationId()), new ContentHash(stamp.payloadHash()), stamp.deleted());
        }
    }

    private record Payload(ResourceStamp stamp, Fence fence, JsonBody body) {
        private JsonBody read() {
            if (body == null) throw new Rejected(AgentResult.Status.UNAVAILABLE,
                "The acknowledged payload exceeds the read budget of 32768 bytes, 8192 tokens, and 32 levels");
            return body;
        }
    }

    private record Index(Fence fence, List<ResourceStamp> resources, String revision, List<ResourceIdentity> identities) {
    }

    private static final class JsonBody {
        private final String text;
        private JsonElement nativeValue;

        private JsonBody(String text) {
            this.text = text;
        }

        private int length() {
            return text.length();
        }

        private void write(JsonObject result, String field) {
            JsonElement value;
            synchronized (this) {
                if (nativeValue == null) {
                    JsonElement parsed = JsonParser.parseString(text);
                    nativeValue = nativeJson(parsed, 0) ? parsed : new JsonPrimitive(text);
                }
                value = nativeValue;
            }
            result.add(field, value.deepCopy());
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) result.addProperty("encoding", "json-text");
        }
    }

    private static void addJson(JsonObject result, String field, JsonElement value, String source) {
        if (nativeJson(value, 0)) result.add(field, value.deepCopy());
        else {
            result.addProperty(field, source);
            result.addProperty("encoding", "json-text");
        }
    }

    private static boolean nativeJson(JsonElement value, int depth) {
        if (depth >= 31) return false;
        if (value.isJsonObject()) return value.getAsJsonObject().entrySet().stream().allMatch(field -> nativeJson(field.getValue(), depth + 1));
        if (value.isJsonArray()) {
            for (JsonElement child : value.getAsJsonArray()) if (!nativeJson(child, depth + 1)) return false;
        }
        return !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
            || value.getAsBigDecimal().abs().compareTo(MAX_SAFE_JSON_NUMBER) <= 0;
    }

    private record SchemaPage(JsonElement descriptor, String pointer, boolean index, boolean complete, int nextOffset, int total) {
        private void write(JsonObject result) {
            addJson(result, "descriptor", descriptor, descriptor.toString());
            result.addProperty("pointer", pointer);
            result.addProperty("view", index ? "field-index" : "value");
            result.addProperty("complete", complete);
            result.addProperty("nextOffset", nextOffset);
            result.addProperty("total", total);
        }
    }

    private record Descriptor(Fence fence, long revision, String text, JsonElement root) {
        private void node(JsonObject args, JsonObject result) {
            JsonObject descriptor = root.getAsJsonObject();
            result.addProperty("name", ReSyncAgentTools.text(descriptor, "displayName", result.get("definition").getAsString()));
            String pointer = ReSyncAgentTools.text(args, "pointer", "");
            String view = ReSyncAgentTools.text(args, "view", pointer.equals("/pins") ? "pins" : pointer.isEmpty() ? "summary" : "schema");
            switch (view) {
                case "summary" -> {
                    if (!pointer.isEmpty()) throw new IllegalArgumentException("Use view schema to inspect a pointer");
                    result.addProperty("description", ReSyncAgentTools.text(descriptor, "description", ""));
                    pins(args, result);
                }
                case "pins" -> {
                    if (!pointer.isEmpty() && !pointer.equals("/pins")) throw new IllegalArgumentException("Use view schema to inspect a single pin");
                    pins(args, result);
                }
                case "schema" -> read(args).write(result);
                default -> throw new IllegalArgumentException("Unknown node inspection view");
            }
        }

        private void pins(JsonObject args, JsonObject result) {
            JsonArray definitions = root.getAsJsonObject().getAsJsonArray("pins");
            if (definitions == null) definitions = new JsonArray();
            int maximum = integer(args, "maxChars", 4096);
            int offset = integer(args, "offset", 0);
            int limit = integer(args, "limit", 50);
            if (offset > definitions.size()) throw new IllegalArgumentException("Pin offset exceeds the definition");
            JsonArray pins = new JsonArray();
            int position = offset;
            int chars = 2;
            for (; position < definitions.size() && pins.size() < limit; position++) {
                JsonObject source = definitions.get(position).getAsJsonObject();
                JsonObject pin = new JsonObject();
                copy(pin, source, "id", "direction", "type", "requirement");
                if (source.has("displayName") && !source.get("displayName").getAsString().isBlank()) pin.add("name", source.get("displayName"));
                if (source.get("repeatable") instanceof JsonObject repeatable && flag(repeatable, "enabled", false)) pin.addProperty("repeatable", true);
                chars += pin.toString().length() + (pins.isEmpty() ? 0 : 1);
                if (chars > maximum) break;
                pins.add(pin);
            }
            if (position == offset && offset < definitions.size()) throw new IllegalArgumentException("The pin summary exceeds maxChars. Request a larger page or inspect the exact pin pointer");
            result.add("pins", pins);
            result.addProperty("complete", position == definitions.size());
            if (position < definitions.size()) result.addProperty("nextOffset", position);
        }

        private SchemaPage read(JsonObject args) {
            String pointer = ReSyncAgentTools.text(args, "pointer", "");
            JsonElement value = root;
            if (!pointer.isEmpty()) {
                if (!pointer.startsWith("/")) throw new IllegalArgumentException("Schema pointer must be a JSON pointer, such as /pins/0");
                String[] parts = pointer.substring(1).split("/", -1);
                if (parts.length > 32) throw new IllegalArgumentException("Schema pointer exceeds the nesting limit");
                for (String part : parts) {
                    if (part.matches(".*~(?:[^01]|$).*")) throw new IllegalArgumentException("Schema pointer has an invalid escape");
                    String key = part.replace("~1", "/").replace("~0", "~");
                    if (value.isJsonObject()) value = value.getAsJsonObject().get(key);
                    else if (value.isJsonArray() && key.matches("0|[1-9][0-9]{0,8}")) {
                        int position = Integer.parseInt(key);
                        value = position < value.getAsJsonArray().size() ? value.getAsJsonArray().get(position) : null;
                    } else value = null;
                    if (value == null) throw new IllegalArgumentException("Schema pointer does not identify a field in this acknowledged definition");
                }
            }
            int maximum = integer(args, "maxChars", MAX_PAYLOAD);
            int offset = integer(args, "offset", 0);
            int limit = integer(args, "limit", 20);
            String selected = pointer.isEmpty() ? text : value.toString();
            if (!value.isJsonArray() && offset == 0 && selected.length() <= maximum) {
                return new SchemaPage(value, pointer, false, true, 0, value.isJsonObject() ? value.getAsJsonObject().size() : 1);
            }
            JsonArray page = new JsonArray();
            boolean index = value.isJsonObject();
            if (!index && !value.isJsonArray()) throw new IllegalArgumentException("This schema value exceeds maxChars. Inspect its parent and select another field");
            int total = index ? value.getAsJsonObject().size() : value.getAsJsonArray().size();
            if (offset > total) throw new IllegalArgumentException("Schema offset exceeds the selected definition section");
            int position = offset;
            for (int i = 0; i < total && position < offset + limit; i++) {
                if (i < offset) continue;
                JsonElement entry;
                if (index) {
                    String key = value.getAsJsonObject().keySet().stream().skip(i).findFirst().orElseThrow();
                    JsonElement child = value.getAsJsonObject().get(key);
                    JsonObject field = new JsonObject();
                    field.addProperty("name", key);
                    field.addProperty("pointer", pointer + "/" + key.replace("~", "~0").replace("/", "~1"));
                    field.addProperty("kind", child.isJsonArray() ? "array" : child.isJsonObject() ? "object" : "value");
                    field.addProperty("size", child.isJsonArray() ? child.getAsJsonArray().size() : child.isJsonObject() ? child.getAsJsonObject().size() : 1);
                    entry = field;
                } else entry = value.getAsJsonArray().get(i);
                page.add(entry);
                if (page.toString().length() > maximum) { page.remove(page.size() - 1); break; }
                position++;
            }
            if (position == offset && offset < total) throw new IllegalArgumentException("This schema entry exceeds maxChars. Select it by appending its index to the pointer, then inspect its fields");
            return new SchemaPage(page, pointer, index, position == total, position, total);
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
        SEARCH("resync.resources.search", "Find ReSync Resources", "Find typed resource keys and revisions. Filter by type when known. Empty query or * lists resources."),
        CATALOG("resync.catalog.search", "Find ReSync Nodes", "Find node names and IDs. Match by ID, name or description."),
        DEFINITION("resync.catalog.schema", "Inspect ReSync Node", "Read the selected node's name, ID, description and compact pins. Use view schema or an exact pointer for more detail."),
        TEMPLATE("resync.graph.template", "Create ReSync Draft", "Create an unsaved draft for any registered resource key. Use its draftId to edit or plan. Set includeDocument true for the complete template. Replace any template placeholders before planning."),
        EDIT("resync.graph.edit", "Edit ReSync Draft", "Edit graphs with typed operations against a draftId or the current saved revision. Custom content uses its enclosing resource key. Use exact acknowledged definitions and pins. Reuse the returned draftId for more edits or planning. Parameter operations apply only to functions."),
        PLAN("resync.graph.plan", "Plan ReSync Change", "Plan a create or save using draftId or a complete document. For non-graph resources, send changes with JSON pointers against a draft or exact saved revision. Set validate true to validate in the same call. Supply displayName for create. Omit path for the canonical create path. Activation must match enabled."),
        VALIDATE("resync.graph.validate", "Validate ReSync Change", "Validate an exact prepared plan using the server's actual resource validator without saving."),
        APPLY("resync.graph.apply", "Apply ReSync Change", "Apply a validated planId with the original mutationId and expectedRevision in invocation. Returns the committed revision. Recover uncertain outcomes with resync.mutation.status."),
        MUTATE("resync.resource.mutate", "Manage ReSync Resource", "Delete, duplicate, rename, move or activate a typed resource through its authoritative owner when supported. Read the resource first. Supply its numeric revision as invocation.expectedRevision and one original UUID as invocation.mutationId. Rename needs displayName. Move needs path. Duplicate needs targetKey, displayName and path, and uses the source revision. Activate needs activationState. Recover with resync.mutation.status using the original mutation ID and resourceKey, or targetKey for duplicate. WorldGen documents use restudio.resync/worldgen/<id>."),
        STATUS("resync.mutation.status", "Read ReSync Mutation", "Recover the original durable receipt for an exact resource and mutation identity under the authenticated actor."),
        READ("resync.resource.read", "Read ReSync Resource", "Read a saved resource or a draftId. Use includePayload:false when only the revision or existence matters. Omit invocation.expectedRevision for the first read. Keys use owner/type/id."),
        SCHEMA("resync.resource.schema", "Read ReSync Schema", "Read a resource authoring contract. For graph nodes, supply nodeId to get the name, IDs, description and compact pins. Use view schema for details or a pointer for one field."),
        DIAGNOSTICS("resync.resource.diagnostics", "Read ReSync Diagnostics", "Read Revision Bound Resource Diagnostics. Copy resourceKey And Its Numeric revision From Find ReSync Resources Or Read ReSync Resource. Put That Resource Revision In invocation.expectedRevision. Keys Use owner/type/id, For Example restudio.resync/flow/<id>."),
        REFERENCES("resync.resource.references", "Read ReSync References", "Page Declared Outbound Function Bindings. Copy resourceKey From Find ReSync Resources Or Screen Facts. Optionally Pin invocation.expectedRevision To Its Numeric Resource revision. Omit It For A Current Read. Keys Use owner/type/id, For Example restudio.resync/flow/<id>.");

        private boolean authoring() {
            return Set.of(PLAN, VALIDATE, APPLY, MUTATE, STATUS, DIAGNOSTICS).contains(this);
        }

        private boolean writes() {
            return this == APPLY || this == MUTATE;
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
