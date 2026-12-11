package redxax.oxy.remotely.data.flow;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import restudio.resync.contract.canonical.JsonValue;
import restudio.resync.flow.canonical.CanonicalJson;
import restudio.resync.flow.protocol.ProtocolEditability;
import restudio.resync.flow.workspace.CoreWorkspaceDocument;
import restudio.resync.flow.workspace.WorkspacePatch;
import restudio.resync.flow.workspace.LiveDocumentChannel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

public final class CoreGraphLiveWorkspace implements ReSyncWorkspaceClient.Listener {
    private static final String SNAPSHOT_TIMEOUT = "Workspace Snapshot Timed Out";
    private static final long DISCARD_TIMEOUT = 15_000L;
    private final ReSyncFlowClient client;
    private final CoreGraphEditorSession session;
    private final String type;
    private final String resourceId;
    private final CoreWorkspaceDocument initial;
    private final ArrayDeque<Input> inputs = new ArrayDeque<>();
    private volatile boolean closed;
    private Prepared prepared;
    private boolean awaitingSnapshot;
    private boolean snapshotTimedOut;
    private int retries;
    private long retryAt;
    private final Consumer<ReSyncWorkspaceClient.Awareness> awareness;
    private final Consumer<List<ReSyncWorkspaceClient.Awareness>> awarenessReplacement;
    private final Runnable changed;
    private final Object awarenessGate = new Object();
    private volatile long inputGeneration;
    private CoreWorkspaceDocument confirmed;
    private long sequence = -1;
    private LiveDocumentChannel.PublicationStamp stamp;
    private String pending = "";
    private CoreWorkspaceDocument sent;
    private CoreGraphUiProjection.EditorSnapshot observed;
    private volatile Prepared conflict;
    private Resolution resolution;
    private CoreGraphUiProjection.EditorSnapshot resolutionDraft;
    private Discard discard;

    private static final class Discard {
        private final CoreGraphUiProjection.EditorSnapshot expected;
        private final CoreWorkspaceDocument baseline;
        private final Consumer<DiscardResult> completion;
        private final long deadline;
        private String operation = "";

        private Discard(CoreGraphUiProjection.EditorSnapshot expected, CoreWorkspaceDocument baseline,
                        Consumer<DiscardResult> completion) {
            this.expected = expected;
            this.baseline = baseline;
            this.completion = completion;
            deadline = System.currentTimeMillis() + DISCARD_TIMEOUT;
        }
    }

    public CoreGraphLiveWorkspace(ReSyncFlowClient client, CoreGraphEditorSession session, Consumer<ReSyncWorkspaceClient.Awareness> awareness) {
        this(client, session, awareness, ignored -> { });
    }

    public CoreGraphLiveWorkspace(ReSyncFlowClient client, CoreGraphEditorSession session,
                                  Consumer<ReSyncWorkspaceClient.Awareness> awareness,
                                  Consumer<List<ReSyncWorkspaceClient.Awareness>> awarenessReplacement) {
        this(client, session, awareness, awarenessReplacement, () -> { });
    }

    public CoreGraphLiveWorkspace(ReSyncFlowClient client, CoreGraphEditorSession session,
                                  Consumer<ReSyncWorkspaceClient.Awareness> awareness,
                                  Consumer<List<ReSyncWorkspaceClient.Awareness>> awarenessReplacement, Runnable changed) {
        this.client = client;
        this.awareness = awareness;
        this.awarenessReplacement = awarenessReplacement;
        this.changed = Objects.requireNonNull(changed);
        this.session = session;
        this.type = session.resource().resourceType().value();
        this.resourceId = session.resource().id();
        this.initial = new CoreWorkspaceDocument(session.baselineGraphDocument(), session.baselineFunctionSourceDocument());
    }

    public CoreGraphEditorSession session() {
        return session;
    }

    public ReSyncFlowClient client() {
        return client;
    }

    public String type() {
        return type;
    }

    public String resourceId() {
        return resourceId;
    }

    public void join() {
        synchronized (this) {
            if (closed) {
                return;
            }
            awaitingSnapshot = true;
            retryAt = System.currentTimeMillis() + 3000L;
        }
        client.joinWorkspace(type, resourceId, this);
        boolean retire;
        synchronized (this) {
            retire = closed;
        }
        if (retire) {
            client.leaveWorkspace(type, resourceId, this);
        } else {
            changed.run();
        }
    }

    public enum Resolution {
        RETRY, KEEP_LOCAL, USE_REMOTE
    }

    public Prepared conflict() {
        return conflict;
    }

    public boolean resolve(Prepared expected, Resolution choice) {
        synchronized (this) {
            if (closed || expected == null || conflict != expected || choice == null) return false;
            if (choice == Resolution.RETRY) {
                inputs.clear();
                inputGeneration++;
                inputs.add(new Input(null, null, "Refresh Workspace"));
                retries = 0;
            } else {
                if (expected.latest() == null || !current(expected) || !expected.request().snapshot().currentFor(session)) return false;
                resolution = choice;
                resolutionDraft = expected.request().snapshot();
            }
            conflict = null;
            snapshotTimedOut = false;
            retryAt = 0L;
            observed = null;
        }
        changed.run();
        return true;
    }

    public synchronized long retryAt() {
        if (closed || conflict != null) return 0L;
        return discard == null ? retryAt : retryAt == 0L ? discard.deadline : Math.min(retryAt, discard.deadline);
    }

    public boolean discard(CoreGraphUiProjection.EditorSnapshot expected, CoreWorkspaceDocument baseline,
                           Consumer<DiscardResult> completion) {
        Objects.requireNonNull(expected, "Discard snapshot is required");
        Objects.requireNonNull(baseline, "Discard baseline is required");
        Objects.requireNonNull(completion, "Discard completion is required");
        synchronized (this) {
            if (closed || discard != null || conflict != null || expected.owner() != session
                || !expected.currentFor(session) || session.baselineGraphDocument() != baseline.graph()
                || session.baselineFunctionSourceDocument() != baseline.source()) return false;
            discard = new Discard(expected, baseline, completion);
            inputGeneration++;
            observed = null;
        }
        changed.run();
        return true;
    }

    public synchronized boolean discarding() {
        return discard != null;
    }

    public void close() {
        Prepared abandoned;
        String operation;
        Discard cancelled;
        synchronized (awarenessGate) {
            synchronized (this) {
                abandoned = prepared;
                conflict = null;
                resolutionDraft = null;
                operation = pending;
                pending = "";
                cancelled = discard;
                discard = null;
                closed = true;
                inputs.clear();
                prepared = null;
                inputGeneration++;
            }
        }
        if (abandoned != null) {
            discard(abandoned);
        }
        if (!operation.isEmpty()) {
            client.workspaces().discard(operation);
        }
        client.leaveWorkspace(type, resourceId, this);
        if (cancelled != null) cancelled.completion.accept(new DiscardResult(false,
            "Discard Was Not Confirmed Before The Editor Closed", null));
    }

    @Override
    public void onSnapshot(ReSyncWorkspaceClient.Snapshot snapshot) {
        synchronized (awarenessGate) {
            if (closed) {
                return;
            }
            offer(new Input(snapshot, null, ""), true);
            awarenessReplacement.accept(snapshot.awareness() != null ? List.copyOf(snapshot.awareness()) : List.of());
        }
    }

    @Override
    public void onOperation(ReSyncWorkspaceClient.Operation operation, boolean own) {
        offer(new Input(null, operation, ""), false);
    }

    @Override
    public void onAwareness(ReSyncWorkspaceClient.Awareness value) {
        synchronized (awarenessGate) {
            if (!closed) {
                awareness.accept(value);
            }
        }
    }

    @Override
    public void onResync(String reason) {
        synchronized (awarenessGate) {
            if (closed) {
                return;
            }
            offer(new Input(null, null, reason == null ? "Workspace Changed" : reason), true);
            awarenessReplacement.accept(List.of());
        }
    }

    private void offer(Input input, boolean reset) {
        synchronized (this) {
            if (closed) {
                return;
            }
            if (reset || inputs.size() >= 128) {
                resolutionDraft = null;
                inputs.clear();
                inputGeneration++;
                if (!reset) {
                    input = new Input(null, null, "Workspace Queue Full");
                }
            }
            inputs.add(input);
            if (input.snapshot() != null) {
                awaitingSnapshot = false;
                retryAt = 0L;
                if (snapshotTimedOut) {
                    snapshotTimedOut = false;
                    conflict = null;
                }
            }
        }
        changed.run();
    }

    public synchronized Request capture(CoreGraphUiProjection.EditorSnapshot snapshot) {
        long now = System.currentTimeMillis();
        boolean expired = discard != null && now >= discard.deadline;
        if (closed || conflict != null || !expired && now < retryAt) {
            return null;
        }
        Input input = inputs.peek();
        if (input == null && awaitingSnapshot) {
            input = new Input(null, null, SNAPSHOT_TIMEOUT);
            inputs.add(input);
        }
        if (!expired && input == null && (confirmed == null || !pending.isEmpty()
            || discard == null && observed != null && observed.currentFor(session))) {
            return null;
        }
        CoreWorkspaceDocument base = confirmed != null ? confirmed : initial;
        boolean authorityChanged = base.document().revision() != snapshot.document().revision()
            || !base.document().catalogBinding().equals(snapshot.document().catalogBinding());
        if (authorityChanged) {
            if (input == null || input.snapshot() == null) {
                if (input == null || input.reason().isEmpty()) {
                    inputs.clear();
                    inputGeneration++;
                    input = new Input(null, null, "Resource Updated");
                    inputs.add(input);
                }
                return new Request(snapshot, base, input, inputGeneration, sequence, stamp, pending, sent, null);
            }
            base = new CoreWorkspaceDocument(session.baselineGraphDocument(), session.baselineFunctionSourceDocument());
        }
        Resolution choice = resolutionDraft != null && resolutionDraft.currentFor(session) ? resolution : null;
        resolutionDraft = null;
        return new Request(snapshot, base, input, inputGeneration, sequence, stamp, pending, authorityChanged ? null : sent, choice);
    }

    public void prepareNext(Request request) {
        Prepared result = prepare(request);
        boolean retire;
        synchronized (this) {
            retire = closed;
            if (!retire) {
                prepared = result;
            }
        }
        if (retire) {
            discard(result);
        } else {
            changed.run();
        }
    }

    public synchronized Prepared takePrepared() {
        Prepared result = prepared;
        prepared = null;
        return result;
    }

    public void discard(Prepared result) {
        if (result.request().input() == null && result.operationId() != null && !result.operationId().isEmpty()) {
            synchronized (this) {
                if (!closed) {
                    pending = result.operationId();
                    sent = result.latest() != null ? result.latest() : document(result.request().snapshot());
                    if (discard != null && result.latest() != null) discard.operation = result.operationId();
                    observed = null;
                }
            }
            client.workspaces().discard(result.operationId());
        }
    }

    public Prepared prepare(Request request) {
        CoreWorkspaceDocument remote = null;
        try {
            Discard discarding;
            String discardOperation;
            synchronized (this) {
                discarding = discard;
                discardOperation = discarding != null ? discarding.operation : "";
                if (discarding != null) {
                    if (System.currentTimeMillis() >= discarding.deadline) {
                        throw new IllegalStateException("Discard Was Not Confirmed. Refresh Before Trying Again");
                    }
                    if (!discardCurrent(discarding)) {
                        throw new IllegalStateException("The Resource Changed While Discarding. Reload Before Trying Again");
                    }
                }
            }
            Input input = request.input();
            if (input != null && !input.reason().isEmpty()) {
                if (retries >= 3) {
                    throw new IllegalStateException(input.reason() + ". Reopen The Resource To Retry Live Updates");
                }
                if (client.isConnectedState()) {
                    client.resyncWorkspace(type, resourceId);
                }
                return new Prepared(request, null, null, null, -1, "", "");
            }
            CoreWorkspaceDocument current = document(request.snapshot());
            if (input == null) {
                CoreWorkspaceDocument desired = discarding == null ? current
                    : document(discarding.expected).rebase(discarding.baseline, request.base());
                List<WorkspacePatch<JsonElement>> patches = request.base().diff(desired).stream()
                    .map(patch -> new WorkspacePatch<JsonElement>(patch.op(), patch.path(),
                        patch.value() != null ? gsonValue(patch.value()) : null)).toList();
                String operationId = "";
                if (!patches.isEmpty()) {
                    synchronized (this) {
                        if (closed || inputGeneration != request.generation() || discard != discarding) {
                            return new Prepared(request, null, null, null, request.sequence(), null, "");
                        }
                    }
                    operationId = client.workspaces().publishOperation(type, resourceId, request.stamp(), patches,
                        () -> publicationCurrent(request, discarding));
                    if (operationId == null || operationId.isEmpty()) {
                        operationId = null;
                    }
                }
                return new Prepared(request, null, null, discarding != null ? desired : null,
                    request.sequence(), operationId, "");
            }
            long nextSequence;
            CoreWorkspaceDocument latest;
            if (input.snapshot() != null) {
                if (input.snapshot().editability() != ProtocolEditability.EDITABLE) {
                    throw new IllegalStateException("This workspace is read only. Reconnect after updating ReSync");
                }
                latest = CoreWorkspaceDocument.decode(JsonValue.parse(input.snapshot().document().toString()));
                nextSequence = input.snapshot().sequence();
            } else {
                if (input.operation().sequence() != request.sequence() + 1L) {
                    throw new IllegalStateException("Workspace sequence changed. Reopen the resource to reconnect");
                }
                latest = request.base().apply(input.operation().patches().stream()
                    .map(patch -> new WorkspacePatch<>(patch.op(), patch.path(),
                        patch.value() != null ? JsonValue.parse(patch.value().toString()) : null)).toList());
                nextSequence = input.operation().sequence();
            }
            if (latest.document().revision() != current.document().revision()) {
                if (discarding != null) throw new IllegalStateException("The Saved Resource Changed While Discarding. Reload Before Trying Again");
                return new Prepared(request, null, null, latest, nextSequence, "", "");
            }
            if (discarding != null) {
                String confirmedOperation = "";
                if (input.snapshot() != null && !discardOperation.isEmpty()) {
                    CoreWorkspaceDocument desired = document(discarding.expected).rebase(discarding.baseline, latest);
                    if (latest.diff(desired).isEmpty()) confirmedOperation = discardOperation;
                }
                return new Prepared(request, null, null, latest, nextSequence, confirmedOperation, "");
            }
            remote = latest;
            CoreWorkspaceDocument mergeBase = request.base();
            CoreWorkspaceDocument mergeTarget = latest;
            if (request.resolution() != null) {
                mergeBase = current;
                if (request.resolution() == Resolution.KEEP_LOCAL) {
                    mergeTarget = latest.apply(request.base().diff(current));
                }
            } else if (request.sent() != null && input.snapshot() != null) {
                mergeTarget = request.base().rebase(request.sent(), latest);
                mergeBase = request.sent();
            } else if (request.sent() != null && input.operation() != null
                && request.pending().equals(input.operation().operationId())) {
                mergeBase = request.sent();
            }
            CoreGraphEditorSession.WorkspaceEdit edit = CoreGraphEditorSession.prepareWorkspaceEdit(current, mergeBase, mergeTarget);
            CoreWorkspaceDocument desired = edit.desired();
            CoreGraphUiProjection.ProjectionResult projection = edit.changed()
                ? new CoreGraphUiProjection().projectEditorSnapshot(new CoreGraphUiProjection.EditorSnapshot(session,
                    desired.graph(), desired.source())) : null;
            return new Prepared(request, edit, projection, latest, nextSequence, "", "");
        } catch (RuntimeException exception) {
            return new Prepared(request, null, null, remote, request.sequence(), "",
                exception.getMessage() != null ? exception.getMessage() : "Workspace update failed");
        }
    }

    static JsonElement gsonValue(JsonValue value) {
        if (value instanceof JsonValue.JsonNull) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof JsonValue.JsonBoolean booleanValue) {
            return new JsonPrimitive(booleanValue.value());
        }
        if (value instanceof JsonValue.JsonNumber number) {
            return JsonParser.parseString(number.canonicalText());
        }
        if (value instanceof JsonValue.JsonString string) {
            return new JsonPrimitive(string.value());
        }
        if (value instanceof JsonValue.JsonArray array) {
            JsonArray converted = new JsonArray();
            for (JsonValue element : array.values()) {
                converted.add(gsonValue(element));
            }
            return converted;
        }
        if (value instanceof JsonValue.JsonObject object) {
            JsonObject converted = new JsonObject();
            List<String> keys = new ArrayList<>(object.values().keySet());
            keys.sort(CanonicalJson::compareCodePoints);
            for (String key : keys) {
                converted.add(key, gsonValue(object.value(key)));
            }
            return converted;
        }
        throw new IllegalArgumentException("Unsupported canonical JSON value");
    }

    public synchronized boolean current(Prepared result) {
        return !closed && result.request().generation() == inputGeneration
            && (result.request().input() == null || inputs.peek() == result.request().input());
    }

    public synchronized void defer(Prepared result) {
        if (current(result)) {
            retryAt = System.currentTimeMillis() + 250L;
        }
    }

    public void accept(Prepared result) {
        Discard discarding;
        synchronized (this) {
            discarding = discard;
        }
        if (discarding != null) {
            acceptDiscard(result, discarding);
            return;
        }
        String retired = "";
        synchronized (this) {
            if (!current(result)) {
                return;
            }
            if (!result.failure().isEmpty()) {
                conflict = result;
                snapshotTimedOut = result.request().input() != null
                    && SNAPSHOT_TIMEOUT.equals(result.request().input().reason());
                return;
            }
            Input input = result.request().input();
            if (input != null) {
                inputs.removeFirst();
                if (!input.reason().isEmpty()) {
                    observed = null;
                    retries++;
                    awaitingSnapshot = true;
                    retryAt = System.currentTimeMillis() + 3000L;
                    return;
                }
                confirmed = result.latest();
                retries = 0;
                retryAt = 0L;
                sequence = result.sequence();
                stamp = input.snapshot() != null ? input.snapshot().stamp() : input.operation().stamp();
                if (input.snapshot() != null || input.operation() != null && pending.equals(input.operation().operationId())) {
                    retired = pending;
                    pending = "";
                    sent = null;
                }
                observed = null;
            } else {
                pending = result.operationId() != null ? result.operationId() : "";
                sent = pending.isEmpty() ? null : document(result.request().snapshot());
                observed = result.operationId() != null ? result.request().snapshot() : null;
                if (result.operationId() == null) {
                    retryAt = System.currentTimeMillis() + 250L;
                }
            }
        }
        if (!retired.isEmpty()) {
            client.workspaces().discard(retired);
        }
    }

    private synchronized boolean publicationCurrent(Request request, Discard discarding) {
        return !closed && inputGeneration == request.generation() && discard == discarding
            && (discarding == null || discardCurrent(discarding));
    }

    private boolean discardCurrent(Discard discarding) {
        return discarding.expected.currentFor(session) && session.baselineGraphDocument() == discarding.baseline.graph()
            && session.baselineFunctionSourceDocument() == discarding.baseline.source();
    }

    private void acceptDiscard(Prepared result, Discard discarding) {
        String retired = "";
        DiscardResult outcome = null;
        synchronized (this) {
            if (discard != discarding || !current(result)) return;
            if (!discardCurrent(discarding)) {
                outcome = new DiscardResult(false, "The Resource Changed While Discarding. Reload Before Trying Again", null);
            } else if (!result.failure().isEmpty()) {
                outcome = new DiscardResult(false, result.failure(), null);
            } else {
                Input input = result.request().input();
                if (input != null) {
                    inputs.removeFirst();
                    if (!input.reason().isEmpty()) {
                        observed = null;
                        retries++;
                        awaitingSnapshot = true;
                        retryAt = System.currentTimeMillis() + 3000L;
                    } else {
                        confirmed = result.latest();
                        sequence = result.sequence();
                        stamp = input.snapshot() != null ? input.snapshot().stamp() : input.operation().stamp();
                        retries = 0;
                        retryAt = 0L;
                        boolean echoed = !discarding.operation.isEmpty() && (input.operation() != null
                            && discarding.operation.equals(input.operation().operationId())
                            || discarding.operation.equals(result.operationId()));
                        if (input.snapshot() != null || input.operation() != null && pending.equals(input.operation().operationId())) {
                            retired = pending;
                            pending = "";
                            sent = null;
                        }
                        if (echoed) outcome = new DiscardResult(true, "", confirmed);
                        else if (input.snapshot() != null) discarding.operation = "";
                        observed = null;
                    }
                } else if (result.operationId() == null) {
                    retryAt = System.currentTimeMillis() + 250L;
                } else if (result.operationId().isEmpty()) {
                    outcome = new DiscardResult(true, "", result.latest());
                } else {
                    discarding.operation = result.operationId();
                    pending = result.operationId();
                    sent = result.latest();
                    observed = result.request().snapshot();
                }
            }
            if (outcome != null) {
                discard = null;
                observed = null;
                retryAt = 0L;
                if (!outcome.discarded()) {
                    conflict = new Prepared(result.request(), null, null, null, sequence, "", outcome.message());
                }
            }
        }
        if (!retired.isEmpty()) client.workspaces().discard(retired);
        if (outcome != null) discarding.completion.accept(outcome);
    }

    private static CoreWorkspaceDocument document(CoreGraphUiProjection.EditorSnapshot snapshot) {
        return new CoreWorkspaceDocument(snapshot.graphDocument(), snapshot.functionSourceDocument());
    }

    public record Input(ReSyncWorkspaceClient.Snapshot snapshot, ReSyncWorkspaceClient.Operation operation, String reason) {
    }

    public record Request(CoreGraphUiProjection.EditorSnapshot snapshot, CoreWorkspaceDocument base, Input input,
                          long generation, long sequence, LiveDocumentChannel.PublicationStamp stamp,
                          String pending, CoreWorkspaceDocument sent, Resolution resolution) {
    }

    public record Prepared(Request request, CoreGraphEditorSession.WorkspaceEdit edit,
                           CoreGraphUiProjection.ProjectionResult projection, CoreWorkspaceDocument latest,
                           long sequence, String operationId, String failure) {
    }

    public record DiscardResult(boolean discarded, String message, CoreWorkspaceDocument document) {
    }
}
