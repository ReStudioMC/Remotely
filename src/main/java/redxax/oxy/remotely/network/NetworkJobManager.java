package redxax.oxy.remotely.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonSerializer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.rescreen.platform.Sha256;
import restudio.rebase.instance.Instance;
import restudio.rescreen.platform.Async;
import restudio.rescreen.debug.Profiler;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.Set;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class NetworkJobManager extends NetworkJobHistory<NetworkJob> {
    private static final Gson GSON = new GsonBuilder().registerTypeHierarchyAdapter(Set.class, (JsonSerializer<Set<?>>) (values, type, context) -> {
        JsonArray result = new JsonArray();
        values.stream().map(context::serialize).map(NetworkJobManager::ordered).sorted(Comparator.comparing(JsonElement::toString)).forEach(result::add);
        return result;
    }).create();
    private static final Gson NULLABLE_GSON = GSON.newBuilder().serializeNulls().create();
    private static final String FINALIZATION = "metadataFinalizationV1";
    private static final Pattern COMPLETED_FINALIZATION = Pattern.compile("1:[0-9a-f]{64}");
    private final Map<String, FinalizationStamp> finalizations = new LinkedHashMap<>();
    private long epoch;
    private volatile boolean loaded;
    private final NetworkConfigurationTransaction transaction;
    private final List<Consumer<List<NetworkJob>>> listeners = BrowserSafeState.list();
    private volatile String loadError = "";

    public NetworkJobManager(Path applicationDirectory, NetworkConfigurationTransaction transaction) {
        this(applicationDirectory, transaction, false);
    }

    public NetworkJobManager(Path applicationDirectory, NetworkConfigurationTransaction transaction, boolean lazyLoad) {
        this(applicationDirectory, transaction, lazyLoad, null);
    }

    NetworkJobManager(Path applicationDirectory, NetworkConfigurationTransaction transaction, boolean lazyLoad, NetworkJobOwnership ownership) {
        super(applicationDirectory, ownership, new NetworkJobRepository(applicationDirectory), NetworkJob::jobId, NetworkJob::networkId);
        this.transaction = Objects.requireNonNull(transaction, "Configuration transaction is required");
        if (!lazyLoad) {
            reload();
        }
    }

    private synchronized void ensureLoaded() {
        if (!loaded) {
            reload();
        }
    }

    public synchronized void reload() {
        epoch++;
        loaded = false;
        finalizations.clear();
        try {
            loadHistory();
            this.loaded = true;
            loadError = "";
            notifyListeners();
        } catch (NetworkPersistenceException exception) {
            this.loaded = true;
            loadError = exception.getMessage() == null ? "Failed to load network jobs" : exception.getMessage();
        }
    }

    @Override
    boolean unfinished(NetworkJob job) {
        return job.status().requiresRecovery() && job.status() != NetworkJobStatus.INTERRUPTED;
    }

    @Override
    boolean pendingMetadata(NetworkJob job) {
        return canFinalize(job) && !completedFinalization(job);
    }

    @Override
    NetworkJob interrupted(NetworkJob job) {
        return job.withStatus(NetworkJobStatus.INTERRUPTED, "Remotely Closed Before This Job Finished");
    }

    @Override
    void invalidateReceipt(String id) {
        finalizations.remove(id);
    }

    @Override
    synchronized boolean refreshOwned(String networkId) {
        ensureLoaded();
        if (!loadError.isBlank()) throw new NetworkPersistenceException(loadError);
        boolean changed = refreshHistory(networkId);
        if (changed) notifyListeners();
        return changed;
    }

    synchronized boolean observe(Path path) {
        if (!loaded) return false;
        boolean changed = observeHistory(path, !loadError.isBlank());
        loadError = "";
        if (changed) notifyListeners();
        return changed;
    }

    public synchronized List<NetworkJob> getJobs() {
        ensureLoaded();
        refreshWaiting(null);
        return jobs.values().stream().sorted(Comparator.comparingLong(NetworkJob::updatedAt).reversed()).toList();
    }

    public synchronized List<NetworkJob> getJobs(String networkId) {
        ensureLoaded();
        refreshWaiting(networkId);
        return jobs.values().stream().filter(job -> job.networkId().equals(networkId)).sorted(Comparator.comparingLong(NetworkJob::updatedAt).reversed()).toList();
    }

    synchronized List<NetworkJob> recoveryJobs(String networkId, Predicate<NetworkJob> recovery) {
        ensureLoaded();
        return jobs.values().stream().filter(job -> networkId == null || job.networkId().equals(networkId))
                .filter(NetworkJobManager::canFinalize).filter(recovery).sorted(Comparator.comparingLong(NetworkJob::updatedAt).reversed()).toList();
    }

    private static boolean canFinalize(NetworkJob job) {
        if ("renew-enrollment".equals(job.context().get("operation")) && "true".equals(job.context().get("enrollmentMetadataPending"))) {
            return job.status() == NetworkJobStatus.SUCCEEDED || job.status() == NetworkJobStatus.ROLLED_BACK;
        }
        if (job.status() != NetworkJobStatus.SUCCEEDED) return false;
        if (job.type() == NetworkJobType.QUICK_CREATE) return "true".equals(job.context().get("creationMetadataPending"));
        return switch (job.type()) {
            case ATTACH, DETACH, ROUTING, REALMS, ADOPT, ROTATE_SECRET -> true;
            case DELETE -> "dissolve".equals(job.context().get("operation"));
            default -> false;
        };
    }

    static boolean completedFinalization(NetworkJob job) {
        return completedFinalization(job.context().get(FINALIZATION));
    }

    static boolean completedFinalization(String receipt) {
        return receipt != null && COMPLETED_FINALIZATION.matcher(receipt).matches();
    }

    public synchronized Optional<NetworkJob> getJob(String jobId) {
        ensureLoaded();
        refreshWaiting(null);
        return Optional.ofNullable(jobs.get(jobId));
    }

    public record FinalizationMember(String instanceId, String path, String storage, String backend, Map<String, String> credentials,
                                     String networkId, String nodeId, long revision, boolean temporary, boolean available) {
        public FinalizationMember {
            credentials = credentials == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(credentials));
        }
    }

    public record FinalizationState(NetworkDefinition network, List<FinalizationMember> members) {
        public FinalizationState {
            members = List.copyOf(members);
        }
    }

    public record FinalizationTicket(NetworkJob job, long epoch, FinalizationState state, String stamp, boolean completed) {
    }

    private record FinalizationStamp(NetworkJob job, FinalizationState state, String stamp) {
    }

    public synchronized FinalizationTicket prepareFinalization(NetworkJob expected, FinalizationState state) {
        ensureLoaded();
        try (var ignored = Profiler.scope("remotely.network.finalization.receipt-prepare")) {
            requireFinalizationJob(expected);
            NetworkJob current = requireJob(expected.jobId());
            NetworkJob identity = finalizationIdentity(current);
            FinalizationStamp admitted = finalizations.get(current.jobId());
            if (admitted == null || !admitted.job().equals(identity) || !admitted.state().equals(state)) {
                String stamp = finalizationStamp(identity, state);
                admitted = new FinalizationStamp(identity, state, stamp);
                finalizations.put(current.jobId(), admitted);
            }
            String receipt = current.context().getOrDefault(FINALIZATION, "");
            boolean completed = admitted.stamp().equals(receipt);
            Profiler.record(completed ? "remotely.network.finalization.receipt-hit"
                    : receipt.isBlank() ? "remotely.network.finalization.receipt-missing" : "remotely.network.finalization.receipt-changed", 0);
            return new FinalizationTicket(identity, epoch, state, admitted.stamp(), completed);
        }
    }

    public synchronized void requireFinalizationJob(NetworkJob expected) {
        ensureLoaded();
        NetworkJob current = requireJob(expected.jobId());
        if (!loadError.isBlank() || current.status() != NetworkJobStatus.SUCCEEDED || !finalizationIdentity(current).equals(finalizationIdentity(expected))) {
            throw new IllegalStateException("Network Job Changed Before Metadata Completion");
        }
    }

    public synchronized void checkFinalization(FinalizationTicket ticket) {
        ensureLoaded();
        requireFinalization(ticket);
    }

    public synchronized void invalidateFinalization(FinalizationTicket ticket) {
        ensureLoaded();
        try (var ignored = Profiler.scope("remotely.network.finalization.receipt-invalidate")) {
            NetworkJob current = requireFinalization(ticket);
            if (!current.context().containsKey(FINALIZATION)) return;
            Map<String, String> context = new LinkedHashMap<>(current.context());
            context.remove(FINALIZATION);
            persist(withContext(current, context));
        }
    }

    public synchronized void completeFinalization(FinalizationTicket ticket) {
        ensureLoaded();
        try (var ignored = Profiler.scope("remotely.network.finalization.receipt-persist")) {
            NetworkJob current = requireFinalization(ticket);
            if (ticket.stamp().equals(current.context().get(FINALIZATION))) return;
            Map<String, String> context = new LinkedHashMap<>(current.context());
            context.put(FINALIZATION, ticket.stamp());
            persist(withContext(current, context));
            Profiler.record("remotely.network.finalization.receipt-saved", 0);
        }
    }

    private NetworkJob requireFinalization(FinalizationTicket ticket) {
        NetworkJob current = requireJob(ticket.job().jobId());
        FinalizationStamp admitted = finalizations.get(current.jobId());
        if (!loadError.isBlank() || epoch != ticket.epoch() || current.status() != NetworkJobStatus.SUCCEEDED || !finalizationIdentity(current).equals(ticket.job())
                || admitted == null || !admitted.job().equals(ticket.job()) || !admitted.state().equals(ticket.state()) || !admitted.stamp().equals(ticket.stamp())) {
            throw new IllegalStateException("Network Job Changed During Metadata Completion");
        }
        return current;
    }

    private NetworkJob finalizationIdentity(NetworkJob job) {
        if (!job.context().containsKey(FINALIZATION)) return job;
        Map<String, String> context = new LinkedHashMap<>(job.context());
        context.remove(FINALIZATION);
        return withContext(job, context);
    }

    private NetworkJob withContext(NetworkJob job, Map<String, String> context) {
        return new NetworkJob(job.schemaVersion(), job.jobId(), job.networkId(), job.networkRevision(), job.type(), job.status(),
                job.initiator(), job.createdAt(), job.updatedAt(), job.attempt(), job.message(), context, job.documents(), job.issues());
    }

    static String finalizationStamp(Object identity, FinalizationState state) {
        Gson gson = state.members().stream().anyMatch(member -> member.credentials().values().stream().anyMatch(Objects::isNull)) ? NULLABLE_GSON : GSON;
        JsonElement value = gson.toJsonTree(List.of(identity, state));
        return "1:" + HexFormat.of().formatHex(Sha256.digest(gson.toJson(ordered(value)).getBytes(StandardCharsets.UTF_8)));
    }

    private static JsonElement ordered(JsonElement value) {
        if (value.isJsonObject()) {
            JsonObject result = new JsonObject();
            new TreeMap<>(value.getAsJsonObject().asMap()).forEach((key, child) -> result.add(key, ordered(child)));
            return result;
        }
        if (value.isJsonArray()) {
            for (int index = 0; index < value.getAsJsonArray().size(); index++) {
                value.getAsJsonArray().set(index, ordered(value.getAsJsonArray().get(index)));
            }
        }
        return value;
    }

    public synchronized void completeCreationMetadata(String jobId) {
        NetworkJob current = requireJob(jobId);
        boolean address = !current.context().getOrDefault("reproxyCreation", "").isBlank();
        if (current.type() != NetworkJobType.QUICK_CREATE || current.status() != NetworkJobStatus.SUCCEEDED
                && (!address || current.status() != NetworkJobStatus.RUNNING || !"true".equals(current.context().get("creationConfigurationCommitted")))) {
            throw new IllegalStateException("Network Creation Has Not Succeeded");
        }
        if (!"true".equals(current.context().get("creationMetadataPending"))) return;
        Map<String, String> context = new LinkedHashMap<>(current.context());
        context.put("creationMetadataPending", "false");
        persist(new NetworkJob(current.schemaVersion(), current.jobId(), current.networkId(), current.networkRevision(),
                current.type(), NetworkJobStatus.SUCCEEDED, current.initiator(), current.createdAt(), current.updatedAt(), current.attempt(),
                address ? "Network Created" : current.message(), context, current.documents(), current.issues()));
    }

    public synchronized NetworkJob beginCreationAddress(String jobId) {
        NetworkJob current = requireJob(jobId);
        if (current.type() != NetworkJobType.QUICK_CREATE || current.context().getOrDefault("reproxyCreation", "").isBlank()
                || !"true".equals(current.context().get("creationConfigurationApplied"))
                || !"true".equals(current.context().get("creationMetadataPending"))
                || current.status() != NetworkJobStatus.RUNNING && current.status() != NetworkJobStatus.INTERRUPTED
                && current.status() != NetworkJobStatus.FAILED) throw new IllegalStateException("Network Address Creation Is Unavailable");
        Map<String, String> context = new LinkedHashMap<>(current.context());
        context.put("creationConfigurationCommitted", "true");
        NetworkJob pending = new NetworkJob(current.schemaVersion(), current.jobId(), current.networkId(), current.networkRevision(),
                current.type(), NetworkJobStatus.RUNNING, current.initiator(), current.createdAt(), current.updatedAt(), current.attempt(),
                "Saving Network Address", context, current.documents(), current.issues());
        persist(pending);
        return pending;
    }

    public Async<NetworkJob> execute(NetworkDefinition network, NetworkReconciliationPlan plan, Collection<Instance> instances, NetworkJobType type, String initiator) {
        return execute(network, plan, instances, type, initiator, Map.of());
    }

    public synchronized NetworkJob completeEnrollmentMetadata(String jobId) {
        NetworkJob current = requireJob(jobId);
        if (!"renew-enrollment".equals(current.context().get("operation"))
                || current.status() != NetworkJobStatus.SUCCEEDED && current.status() != NetworkJobStatus.ROLLED_BACK) {
            throw new IllegalStateException("Server Enrollment Renewal Has Not Settled");
        }
        if (!"true".equals(current.context().get("enrollmentMetadataPending"))) return current;
        Map<String, String> context = new LinkedHashMap<>(current.context());
        context.put("enrollmentMetadataPending", "false");
        NetworkJob settled = new NetworkJob(current.schemaVersion(), current.jobId(), current.networkId(), current.networkRevision(),
                current.type(), current.status(), current.initiator(), current.createdAt(), current.updatedAt(), current.attempt(),
                current.message(), context, current.documents(), current.issues());
        persist(settled);
        return settled;
    }

    public Async<NetworkJob> execute(NetworkDefinition network, NetworkReconciliationPlan plan, Collection<Instance> instances, NetworkJobType type, String initiator, Map<String, String> context) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(plan, "Network plan is required");
        NetworkJob job = NetworkJob.create(plan, type, initiator, jobContext(plan, context));
        return executeNew(network, job, plan, () -> prepareAndApply(job, network, plan, instances, false));
    }

    public Async<NetworkJob> executePrepared(NetworkDefinition network, NetworkPreparedPlan prepared, Collection<Instance> instances, NetworkJobType type, String initiator) {
        return executePrepared(network, prepared, instances, type, initiator, Map.of());
    }

    public Async<NetworkJob> executePrepared(NetworkDefinition network, NetworkPreparedPlan prepared, Collection<Instance> instances, NetworkJobType type, String initiator, Map<String, String> context) {
        Objects.requireNonNull(network, "Network is required");
        Objects.requireNonNull(prepared, "Prepared network plan is required");
        NetworkJob job = NetworkJob.create(prepared.plan(), type, initiator, jobContext(prepared.plan(), context));
        return executeNew(network, job, prepared.plan(), () -> applyPrepared(job, network, prepared, instances, false));
    }

    private Async<NetworkJob> executeNew(NetworkDefinition network, NetworkJob job, NetworkReconciliationPlan plan, Supplier<Async<NetworkJob>> operation) {
        if (!job.networkId().equals(network.networkId())) return Async.failed(new IllegalArgumentException("Network Plan Owner Changed"));
        return runOwned(job.networkId(), () -> {
            synchronized (this) {
                ensureLoaded();
                if (jobs.containsKey(job.jobId())) return Async.failed(new IllegalArgumentException("Network job already exists: " + job.jobId()));
                persist(job);
            }
            if (!plan.canApply()) return Async.completed(job);
            return finishFailures(job.jobId(), Async.supply(operation).thenCompose(task -> task));
        });
    }

    public Async<NetworkJob> resume(String jobId, NetworkDefinition network, NetworkReconciliationPlan currentPlan, Collection<Instance> instances) {
        NetworkJob expected = requireJob(jobId);
        return runOwned(network.networkId(), () -> resumeOwned(expected, network, currentPlan, instances));
    }

    private Async<NetworkJob> resumeOwned(NetworkJob job, NetworkDefinition network, NetworkReconciliationPlan currentPlan, Collection<Instance> instances) {
        String jobId = job.jobId();
        synchronized (this) {
            if (!job.equals(jobs.get(jobId))) return Async.failed(new IllegalStateException("Network Job Changed. Refresh The Network"));
            if (!job.canResume()) {
                return Async.failed(new IllegalStateException("Network job cannot be resumed from " + job.status()));
            }
            if (!job.networkId().equals(network.networkId()) || !job.networkId().equals(currentPlan.networkId()) || job.networkRevision() != network.revision()) {
                return Async.failed(new IllegalStateException("Network changed after this job was created"));
            }
        }
        NetworkReconciliationPlan resumedPlan = new NetworkReconciliationPlan(job.jobId(), currentPlan.networkId(), currentPlan.networkRevision(), job.createdAt(), currentPlan.mutations(), currentPlan.issues(), currentPlan.strategy());
        if (!resumedPlan.canApply()) {
            return finishFailures(jobId, Async.failed(new IllegalStateException(resumedPlan.issues().stream().filter(NetworkValidationIssue::blocksPersistence).map(NetworkValidationIssue::message).findFirst().orElse("Network recovery is blocked"))));
        }
        return finishFailures(jobId, Async.supply(() -> prepareAndApply(job, network, resumedPlan, instances, true)).thenCompose(task -> task));
    }

    public Async<NetworkJob> rollback(String jobId, Collection<Instance> instances) {
        return rollback(jobId, instances, () -> Async.completed(null));
    }

    public Async<NetworkJob> rollback(String jobId, Collection<Instance> instances, Supplier<Async<Void>> completion) {
        Objects.requireNonNull(completion, "Network Rollback Completion Is Required");
        NetworkJob expected = requireJob(jobId);
        return runOwned(expected.networkId(), () -> rollbackOwned(expected, instances, completion));
    }

    private Async<NetworkJob> rollbackOwned(NetworkJob job, Collection<Instance> instances, Supplier<Async<Void>> completion) {
        String jobId = job.jobId();
        synchronized (this) {
            if (!job.equals(jobs.get(jobId))) return Async.failed(new IllegalStateException("Network Job Changed. Refresh The Network"));
            if (!job.canRollback()) {
                return Async.failed(new IllegalStateException("Network job has nothing to roll back"));
            }
            persist(job.withStatus(NetworkJobStatus.ROLLING_BACK, "Restoring configuration backups"));
        }
        NetworkTransactionListener listener = listener(jobId);
        Async<NetworkJob> rollback = Async.supply(() -> transaction.rollback(jobId, job.documents(), instances, listener)).thenCompose(task -> task)
                .thenCompose(unused -> Objects.requireNonNull(completion.get(), "Network Rollback Completion Result Is Required")).thenApply(unused -> {
            synchronized (this) {
                NetworkJob rolledBack = requireJob(jobId).withStatus(NetworkJobStatus.ROLLED_BACK, "Network changes rolled back");
                persist(rolledBack);
                return rolledBack;
            }
        });
        return finishFailures(jobId, rollback);
    }

    public String getLoadError() {
        return loadError;
    }

    public synchronized NetworkJob completeBestEffort(String jobId, String message) {
        return completeBestEffort(requireJob(jobId), message);
    }

    public synchronized NetworkJob completeBestEffort(NetworkJob expected, String message) {
        NetworkJob current = requireJob(expected.jobId());
        if (!current.equals(expected) || current.type() != NetworkJobType.DELETE || !"dissolve".equals(current.context().get("operation"))
                || current.status() != NetworkJobStatus.SUCCEEDED && current.status() != NetworkJobStatus.FAILED
                && current.status() != NetworkJobStatus.BLOCKED && current.status() != NetworkJobStatus.ROLLED_BACK) {
            throw new IllegalStateException("Network Dissolve Changed Before Completion");
        }
        NetworkJob completed = current.withStatus(NetworkJobStatus.SUCCEEDED, message);
        persist(completed);
        return completed;
    }

    public synchronized NetworkJob failCompletion(String jobId, String message, Throwable throwable) {
        String detail = throwable == null ? message : message + ": " + rootMessage(throwable);
        NetworkJob failed = requireJob(jobId).withStatus(NetworkJobStatus.FAILED, detail);
        persist(failed);
        return failed;
    }

    public void addListener(Consumer<List<NetworkJob>> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Consumer<List<NetworkJob>> listener) {
        listeners.remove(listener);
    }

    private Async<NetworkJob> prepareAndApply(NetworkJob job, NetworkDefinition network, NetworkReconciliationPlan plan, Collection<Instance> instances, boolean recovery) {
        return transaction.prepare(plan, instances).thenCompose(prepared -> applyPrepared(job, network, prepared, instances, recovery));
    }

    private Async<NetworkJob> applyPrepared(NetworkJob job, NetworkDefinition network, NetworkPreparedPlan prepared, Collection<Instance> instances, boolean recovery) {
        List<NetworkJobDocument> described = transaction.describe(prepared, network, instances);
        NetworkJob ready;
        synchronized (this) {
            NetworkJob current = requireJob(job.jobId());
            List<NetworkJobDocument> documents = recovery && !current.documents().isEmpty()
                    ? NetworkExecutionPlan.recover(current.documents(), described) : described;
            ready = current.prepared(documents);
            persist(ready);
            ready = ready.startingAttempt();
            persist(ready);
        }
        NetworkTransactionListener listener = listener(job.jobId());
        return transaction.apply(prepared, network, instances, listener, recovery ? ready.documents() : List.of()).thenApply(result -> finishApply(job.jobId(), result));
    }

    private synchronized NetworkJob finishApply(String jobId, NetworkApplyResult result) {
        NetworkJob current = requireJob(jobId);
        NetworkJob completed;
        if (result.applied()) {
            if (current.type() == NetworkJobType.QUICK_CREATE && !current.context().getOrDefault("reproxyCreation", "").isBlank()
                    && "true".equals(current.context().get("creationMetadataPending"))) {
                Map<String, String> context = new LinkedHashMap<>(current.context());
                context.put("creationConfigurationApplied", "true");
                completed = new NetworkJob(current.schemaVersion(), current.jobId(), current.networkId(), current.networkRevision(),
                        current.type(), NetworkJobStatus.RUNNING, current.initiator(), current.createdAt(), current.updatedAt(), current.attempt(),
                        "Saving Network Address", context, current.documents(), current.issues());
            } else completed = current.withStatus(NetworkJobStatus.SUCCEEDED, current.restartRequired() ? "Restart Affected Servers To Apply Changes" : result.message());
        } else {
            boolean partialChangesRemain = current.documents().stream().anyMatch(document -> document.state() == NetworkJobDocumentState.APPLIED);
            NetworkJobStatus status = result.rolledBack() && !partialChangesRemain ? NetworkJobStatus.ROLLED_BACK : NetworkJobStatus.FAILED;
            String message = partialChangesRemain ? result.message() + "; partial changes remain available for resume or rollback" : result.message();
            completed = current.withStatus(status, message);
        }
        persist(completed);
        return completed;
    }

    private Map<String, String> jobContext(NetworkReconciliationPlan plan, Map<String, String> context) {
        Map<String, String> updated = new LinkedHashMap<>(context == null ? Map.of() : context);
        updated.put("restartRequired", Boolean.toString(plan.restartRequired()));
        String restartInstanceIds = plan.changes().stream().filter(NetworkConfigMutation::restartRequired).map(NetworkConfigMutation::instanceId).distinct().sorted().collect(Collectors.joining(","));
        if (!restartInstanceIds.isBlank()) {
            updated.put("restartInstanceIds", restartInstanceIds);
        }
        return updated;
    }

    private NetworkTransactionListener listener(String jobId) {
        return new NetworkTransactionListener() {
            @Override
            public void onDocumentApplied(NetworkConfigDocumentKey key) {
                updateDocument(jobId, key, NetworkJobDocumentState.APPLIED);
            }

            @Override
            public void onRollbackStarted() {
                updateStatus(jobId, NetworkJobStatus.ROLLING_BACK, "Restoring configuration backups");
            }

            @Override
            public void onDocumentRolledBack(NetworkConfigDocumentKey key) {
                updateDocument(jobId, key, NetworkJobDocumentState.ROLLED_BACK);
            }
        };
    }

    private synchronized void updateDocument(String jobId, NetworkConfigDocumentKey key, NetworkJobDocumentState state) {
        NetworkJob current = requireJob(jobId);
        persist(current.withDocumentState(key, state));
    }

    private synchronized void updateStatus(String jobId, NetworkJobStatus status, String message) {
        NetworkJob current = requireJob(jobId);
        persist(current.withStatus(status, message));
    }

    private Async<NetworkJob> finishFailures(String jobId, Async<NetworkJob> future) {
        return future.handle((job, throwable) -> {
            if (throwable == null) {
                return Async.completed(job);
            }
            synchronized (this) {
                NetworkJob failed = requireJob(jobId).withStatus(NetworkJobStatus.FAILED, rootMessage(throwable));
                persist(failed);
                return Async.completed(failed);
            }
        }).thenCompose(result -> result);
    }

    private synchronized NetworkJob requireJob(String jobId) {
        ensureLoaded();
        NetworkJob job = jobs.get(jobId);
        if (job == null) {
            throw new IllegalArgumentException("Network job does not exist: " + jobId);
        }
        return job;
    }

    private synchronized void persist(NetworkJob job) {
        save(job);
        notifyListeners();
    }

    private void notifyListeners() {
        if (listeners.isEmpty()) return;
        List<NetworkJob> snapshot = jobs.values().stream().sorted(Comparator.comparingLong(NetworkJob::updatedAt).reversed()).toList();
        listeners.forEach(listener -> listener.accept(snapshot));
    }

    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }
}
