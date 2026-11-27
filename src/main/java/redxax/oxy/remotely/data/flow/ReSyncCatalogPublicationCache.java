package redxax.oxy.remotely.data.flow;

import restudio.rescreen.platform.Async;
import restudio.rescreen.util.JsonTreeParser;
import redxax.oxy.remotely.util.BrowserWork;
import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.resync.contract.cache.CatalogProjectionVersion;
import restudio.resync.contract.canonical.CanonicalCodec;
import restudio.resync.contract.canonical.JsonValue;
import restudio.resync.flow.canonical.CanonicalLimits;
import restudio.resync.flow.cache.CatalogCacheKey;
import restudio.resync.flow.cache.CatalogAuthoringPublication;
import restudio.resync.flow.cache.CatalogAuthoringPublicationCodec;
import restudio.resync.flow.cache.CatalogCachePublication;
import restudio.resync.flow.cache.CatalogCachePublicationCodec;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.NodeId;
import restudio.resync.flow.identity.ServerId;
import restudio.resync.flow.identity.ServerResourceLocator;
import restudio.resync.flow.protocol.ResourceOperationKind;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowJson;

import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;


public final class ReSyncCatalogPublicationCache {
    public static final int SCHEMA_VERSION = 1;
    private static final int DEFAULT_MAX_SNAPSHOTS = 1;
    private static final int MAX_PENDING_STORES = 4;
    private static final int MAX_SERVERS = 8;
    private static final int LEGACY_MAX_SERVERS = 64;
    private static final int LEGACY_MAX_SNAPSHOTS = 4;
    private static final int MAX_CACHE_BYTES = CanonicalLimits.catalog().inputBytes();
    private static final int MAX_MUTATION_BYTES = 16 * 1024 * 1024;
    private static final int MAX_INLINE_ENVELOPE_BYTES = 8 * 1024;
    private static final int MAX_INLINE_MUTATION_BYTES = 64 * 1024;
    private static final String MUTATION_JOURNAL_PREFIX = "{\"version\":4,\"mutations\":[";
    private static final String STORE_REJECTED = "CATALOG_PUBLICATION.CACHE_STORE_REJECTED";
    private static final String STORE_QUEUE_FULL = "CATALOG_PUBLICATION.CACHE_STORE_QUEUE_FULL";
    private static final Map<ReSyncStorage, StoreState> PATH_STATES = Collections.synchronizedMap(new WeakHashMap<>());
    private static final BrowserWork.Executor CACHE_IO = BrowserWork.executor();
    private static final BrowserWork.Executor CACHE_CONTINUATIONS = BrowserWork.executor();

    private final ReSyncStorage storage;
    private final StoreState pathState;
    private final Object pathLock;
    private final int maxSnapshots;
    private static final CatalogCachePublicationCodec codec = new CatalogCachePublicationCodec();
    private static final CatalogAuthoringPublicationCodec authoringCodec = new CatalogAuthoringPublicationCodec();
    private final ArrayDeque<PendingStore> pendingStores = new ArrayDeque<>();
    private volatile Map<String, Map<String, CachedPublication>> snapshots = Map.of();
    private volatile boolean loaded;
    private final Map<String, CachedPublication> attached = new LinkedHashMap<>();
    private volatile Map<String, AttachmentState> attachments = Map.of();
    private long attachmentGeneration;
    private boolean storeDrainScheduled;
    private boolean residentOnly;
    private long accessGeneration = Long.MIN_VALUE;
    private final BrowserSafeState.LongValue exactReplayStores = new BrowserSafeState.LongValue();
    private final BrowserSafeState.LongValue validatedStores = new BrowserSafeState.LongValue();
    private final BrowserSafeState.LongValue durableWrites = new BrowserSafeState.LongValue();

    public ReSyncCatalogPublicationCache() {
        this(ReSyncStorage.legacy("remotely.catalog-publication"));
    }

    public ReSyncCatalogPublicationCache(ReSyncStorage storage) {
        this(storage, DEFAULT_MAX_SNAPSHOTS);
    }

    public ReSyncCatalogPublicationCache(ReSyncStorage storage, int maxSnapshots) {
        this(storage, maxSnapshots, true);
    }

    private ReSyncCatalogPublicationCache(ReSyncStorage storage, int maxSnapshots, boolean loadImmediately) {
        this.storage = storage != null ? storage : ReSyncStorage.memory("remotely.catalog-publication");
        if (maxSnapshots < 1) {
            throw new IllegalArgumentException("Maximum catalog publication snapshots must be positive");
        }
        this.maxSnapshots = maxSnapshots;
        this.pathState = pathState(this.storage, maxSnapshots);
        this.pathLock = this.storage.transactionLock();
        synchronized (pathLock) {
            pathState.owners.put(this, Boolean.TRUE);
        }
        if (loadImmediately) {
            load();
        }
    }

    static ReSyncCatalogPublicationCache deferred() {
        return new ReSyncCatalogPublicationCache(ReSyncStorage.legacy("remotely.catalog-publication"),
            DEFAULT_MAX_SNAPSHOTS, false);
    }

    static ReSyncCatalogPublicationCache deferred(ReSyncStorage storage, int maxSnapshots) {
        return new ReSyncCatalogPublicationCache(storage, maxSnapshots, false);
    }

    public static ReSyncCatalogPublicationCache deferred(ReSyncStorage storage) {
        return new ReSyncCatalogPublicationCache(Objects.requireNonNull(storage), DEFAULT_MAX_SNAPSHOTS, false);
    }

    public enum MutationPhase { LEGACY, PREPARED, DISPATCHING }

    public record RetainedMutation(UUID requestId, UUID mutationId, ServerResourceLocator resource,
                                   long expectedRevision, ResourceOperationKind operation, String envelope, String clientId, String catalogKey, MutationPhase phase) {
        public RetainedMutation {
            Objects.requireNonNull(requestId);
            Objects.requireNonNull(mutationId);
            Objects.requireNonNull(resource);
            Objects.requireNonNull(operation);
            Objects.requireNonNull(phase);
            if (phase != MutationPhase.LEGACY && (envelope == null || envelope.isBlank() || envelope.length() > 1048576
                    || clientId == null || clientId.isBlank() || clientId.length() > 2048 || catalogKey == null || catalogKey.length() > 2048)) throw new IllegalArgumentException("Retained Mutation Request Is Invalid");
            if (resource.canonicalText().length() > 2048 || expectedRevision < 0 || expectedRevision == Long.MAX_VALUE
                || !Set.of(ResourceOperationKind.CREATE, ResourceOperationKind.SAVE, ResourceOperationKind.DELETE,
                    ResourceOperationKind.DUPLICATE, ResourceOperationKind.ACTIVATE, ResourceOperationKind.RENAME,
                    ResourceOperationKind.MOVE).contains(operation)) throw new IllegalArgumentException("Retained Mutation Is Invalid");
        }
        public RetainedMutation withPhase(MutationPhase next) {
            return new RetainedMutation(requestId, mutationId, resource, expectedRevision, operation, envelope, clientId, catalogKey, next);
        }
        public boolean sameRequest(RetainedMutation other) {
            return other != null && withPhase(other.phase()).equals(other);
        }
    }

    public Async<Optional<RetainedMutation>> retainedMutation(UUID mutationId) {
        return mutationWork(() -> Optional.ofNullable(retained().get(mutationId)));
    }

    public Async<List<RetainedMutation>> retainedMutations(ServerId server) {
        return storage.ready().thenCompose(ignored -> mutationWork(() -> retained().values().stream()
            .filter(value -> value.resource().serverId().equals(server)).toList()));
    }

    public Async<Void> retainMutation(RetainedMutation mutation) {
        return mutationWork(() -> {
            Map<UUID, RetainedMutation> current = retained();
            RetainedMutation previous = current.get(mutation.mutationId());
            if (mutation.sameRequest(previous)) return null;
            if (previous != null) throw new IllegalStateException("Retained Mutation Identity Changed");
            if (current.size() >= 256) throw new IllegalStateException("Too Many Unfinished Resource Changes. Reconnect To Recover Them");
            Map<UUID, RetainedMutation> next = new LinkedHashMap<>(current);
            next.put(mutation.mutationId(), mutation);
            writeRetained(next);
            return null;
        });
    }

    public Async<Void> dispatchMutation(RetainedMutation mutation) {
        return mutationWork(() -> {
            Map<UUID, RetainedMutation> current = retained();
            RetainedMutation original = current.get(mutation.mutationId());
            if (mutation.phase() == MutationPhase.LEGACY) throw new IllegalStateException("Original Resource Change Request Was Not Retained By This Version");
            RetainedMutation dispatching = mutation.withPhase(MutationPhase.DISPATCHING);
            if (dispatching.equals(original)) return null;
            if (mutation.phase() != MutationPhase.PREPARED || original != null && !mutation.equals(original)) {
                throw new IllegalStateException("Retained Mutation Identity Changed");
            }
            if (original == null && current.size() >= 256) {
                throw new IllegalStateException("Too Many Unfinished Resource Changes. Reconnect To Recover Them");
            }
            Map<UUID, RetainedMutation> next = new LinkedHashMap<>(current);
            next.put(mutation.mutationId(), dispatching);
            writeRetained(next);
            return null;
        });
    }

    public Async<Void> settleMutation(RetainedMutation mutation) {
        return mutationWork(() -> {
            Map<UUID, RetainedMutation> current = retained();
            RetainedMutation original = current.get(mutation.mutationId());
            if (original == null) return null;
            if (!mutation.sameRequest(original)) throw new IllegalStateException("Retained Mutation Identity Changed");
            Map<UUID, RetainedMutation> next = new LinkedHashMap<>(current);
            next.remove(mutation.mutationId());
            writeRetained(next);
            return null;
        });
    }

    private <T> Async<T> mutationWork(Supplier<T> work) {
        Async<T> result = Async.pending();
        MutationState state = pathState.mutations();
        long generation = storage.generation();
        Async<Void> previous;
        Async<Void> next = Async.pending();
        synchronized (state.admission) {
            if (state.pending >= 32) return Async.failed(new IllegalStateException("Resource Recovery Storage Is Busy"));
            state.pending++;
            previous = state.tail;
            state.tail = next;
        }
        previous.whenComplete((ignored, previousFailure) -> {
            try {
                CACHE_IO.execute(() -> storage.transactionAsync(() -> {
                    synchronized (pathLock) {
                        requireAccess();
                        if (generation != storage.generation()) throw new IllegalStateException("Resource Storage Ownership Changed");
                        return work.get();
                    }
                }).whenComplete((value, failure) -> {
                    if (failure != null) {
                        synchronized (pathLock) {
                            state.values = null;
                            state.stamp = null;
                            state.entries = Map.of();
                        }
                    }
                    synchronized (state.admission) { state.pending--; }
                    if (failure == null) result.complete(value);
                    else result.fail(failure);
                    next.complete(null);
                }));
            } catch (RuntimeException failure) {
                synchronized (state.admission) { state.pending--; }
                result.fail(failure);
                next.complete(null);
            }
        });
        return result;
    }

    private Map<UUID, RetainedMutation> retained() {
        return retained(true);
    }

    private Map<UUID, RetainedMutation> retained(boolean migrate) {
        MutationState state = pathState.mutations();
        Object observed = storage.mutationStamp(state.bodies);
        if (state.values != null && Objects.equals(state.stamp, observed)) return state.values;
        state.values = null;
        state.stamp = null;
        state.entries = Map.of();
        Object sourceStamp = storage.mutationStamp(Set.of());
        String legacy = storage.readLegacyMutationJournal();
        String saved = storage.read(ReSyncStorage.MUTATION_RECOVERY_KEY);
        MutationJournal journal = readRetained(saved == null ? legacy : saved);
        if (legacy != null) {
            if (!migrate) throw new IllegalStateException("Original Resource Recovery Storage Changed");
            MutationJournal original = readRetained(legacy);
            if (original.version() != 1 && original.version() != 2) throw new IllegalStateException("Legacy Resource Recovery Storage Is Invalid");
            if (!original.values().equals(journal.values())) throw new IllegalStateException("Original Resource Recovery Storage Changed");
        }
        storage.requireMutationStamp(sourceStamp, Set.of());
        storage.requireMutationStamp(journal.stamp(), journal.bodies());
        state.stamp = journal.stamp();
        state.readVersion = journal.version();
        state.bodies = journal.bodies();
        state.entries = journal.entries();
        state.values = journal.values();
        if (legacy != null) {
            try {
                writeRetained(state.values);
                storage.retireLegacyMutationJournal(legacy, state.stamp, state.bodies);
                state.values = null;
                state.stamp = null;
                state.entries = Map.of();
                return retained(false);
            } catch (RuntimeException failure) {
                state.values = null;
                state.entries = Map.of();
                throw failure;
            }
        }
        storage.compactMutationBodies(state.bodies, state.stamp, state.bodies);
        storage.requireMutationStamp(state.stamp, state.bodies);
        return state.values;
    }

    private record MutationJournal(int version, Map<UUID, RetainedMutation> values,
                                   Map<UUID, EncodedMutation> entries, Set<String> bodies, Object stamp) { }

    private record EncodedMutation(RetainedMutation mutation, boolean external, int envelopeBytes,
                                   String encoded, int encodedBytes) { }

    private MutationJournal readRetained(String saved) {
        Map<UUID, RetainedMutation> values = new LinkedHashMap<>();
        Map<UUID, EncodedMutation> encoded = new LinkedHashMap<>();
        int version = 0;
        Set<String> bodies = new LinkedHashSet<>();
        Object observed = storage.mutationStamp(bodies);
        if (saved != null) {
            if (saved.length() > MAX_MUTATION_BYTES) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
            long totalSize = utf8Size(saved);
            if (totalSize > MAX_MUTATION_BYTES) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
            int inlineBytes = 0;
            checkJournalDepth(saved);
            JsonObject root = JsonTreeParser.parseStrict(saved).getAsJsonObject();
            if (!root.keySet().equals(Set.of("version", "mutations"))) throw new IllegalStateException("Resource Recovery Storage Is Invalid");
            JsonElement encodedVersion = root.get("version");
            if (!encodedVersion.isJsonPrimitive() || !encodedVersion.getAsJsonPrimitive().isNumber()
                    || !Set.of("1", "2", "3", "4").contains(encodedVersion.getAsString())) throw new IllegalStateException("Resource Recovery Storage Version Is Unavailable");
            version = encodedVersion.getAsInt();
            JsonArray entries = root.getAsJsonArray("mutations");
            if (entries == null || entries.size() > 256) throw new IllegalStateException("Resource Recovery Storage Is Invalid");
            if (version >= 3) {
                for (JsonElement item : entries) {
                    JsonObject value = item.getAsJsonObject();
                    if (version == 4) requireHybridMutationForm(value);
                    String body = retainedBodyKey(value);
                    if (body != null) bodies.add(body);
                }
            }
            observed = storage.mutationStamp(bodies);
            for (JsonElement item : entries) {
                RetainedMutation mutation;
                String body;
                try {
                    JsonObject value = item.getAsJsonObject();
                    if (version == 4) requireHybridMutationForm(value);
                    boolean referenced = version == 3 || version == 4 && value.has("envelopeRef");
                    Set<String> fields = version == 1 ? Set.of("requestId", "mutationId", "resource", "expectedRevision", "operation")
                        : Set.of("requestId", "mutationId", "resource", "expectedRevision", "operation", referenced ? "envelopeRef" : "envelope", "clientId", "catalogKey", "phase");
                    if (!value.keySet().equals(fields)) throw new IllegalStateException("Retained Mutation Request Is Invalid");
                    body = referenced ? retainedBodyKey(value) : null;
                    mutation = new RetainedMutation(journalId(value, "requestId"), journalId(value, "mutationId"),
                        ServerResourceLocator.parseCanonicalText(journalString(value, "resource", false)),
                        Long.parseLong(journalString(value, "expectedRevision", false)), ResourceOperationKind.valueOf(journalString(value, "operation", false)),
                        version == 1 ? null : referenced ? retainedEnvelope(value)
                            : journalString(value, "envelope", true),
                        version == 1 ? null : journalString(value, "clientId", true),
                        version == 1 ? null : journalString(value, "catalogKey", true),
                        version == 1 ? MutationPhase.LEGACY : MutationPhase.valueOf(journalString(value, "phase", false)));
                    if (version == 4 && mutation.phase() == MutationPhase.LEGACY
                        && (body != null || mutation.envelope() != null || mutation.clientId() != null
                            || mutation.catalogKey() != null)) throw new IllegalStateException("Legacy Resource Change Request Is Invalid");
                } catch (RuntimeException malformed) {
                    throw new IllegalStateException("Retained Mutation Request Is Invalid", malformed);
                }
                if (values.putIfAbsent(mutation.mutationId(), mutation) != null) throw new IllegalStateException("Retained Mutation Is Duplicated");
                EncodedMutation entry = encodeMutation(mutation, body != null, utf8Size(mutation.envelope()));
                if (body != null) totalSize += entry.envelopeBytes();
                else if (version == 4) {
                    inlineBytes += entry.envelopeBytes();
                    if (entry.envelopeBytes() > MAX_INLINE_ENVELOPE_BYTES || inlineBytes > MAX_INLINE_MUTATION_BYTES) {
                        throw new IllegalStateException("Inline Resource Recovery Storage Is Too Large");
                    }
                }
                if (totalSize > MAX_MUTATION_BYTES) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
                encoded.put(mutation.mutationId(), entry);
            }
        }
        storage.requireMutationStamp(observed, bodies);
        return new MutationJournal(version, Map.copyOf(values), Map.copyOf(encoded), Set.copyOf(bodies), observed);
    }

    private static void requireHybridMutationForm(JsonObject value) {
        if (value.has("envelope") == value.has("envelopeRef")
            || value.has("envelopeRef") && value.get("envelopeRef").isJsonNull()) {
            throw new IllegalStateException("Retained Mutation Envelope Form Is Invalid");
        }
    }

    private static String journalString(JsonObject value, String key, boolean nullable) {
        JsonElement field = value.get(key);
        if (field != null && field.isJsonNull() && nullable) return null;
        if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) throw new IllegalStateException("Retained Mutation Request Is Invalid");
        return field.getAsString();
    }

    private static UUID journalId(JsonObject value, String key) {
        String text = journalString(value, key, false);
        UUID id = UUID.fromString(text);
        if (!id.toString().equals(text)) throw new IllegalStateException("Retained Mutation Identity Is Invalid");
        return id;
    }

    private static void checkJournalDepth(String text) {
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int index = 0; index < text.length(); index++) {
            char value = text.charAt(index);
            if (quoted) {
                if (escaped) escaped = false;
                else if (value == '\\') escaped = true;
                else if (value == '"') quoted = false;
            } else if (value == '"') quoted = true;
            else if (value == '{' || value == '[') {
                if (++depth > 3) throw new IllegalStateException("Resource Recovery Storage Is Invalid");
            } else if (value == '}' || value == ']') depth--;
        }
    }

    private void requireAccess() {
        storage.requireAccess();
        long generation = storage.generation();
        if (accessGeneration != generation) {
            accessGeneration = generation;
            snapshots = Map.of();
            attached.clear();
            loaded = false;
        }
        MutationState state = pathState.mutations();
        if (state.generation != generation) {
            state.generation = generation;
            state.values = null;
            state.stamp = null;
            state.bodies = Set.of();
            state.entries = Map.of();
            state.readVersion = 0;
            pathState.residents.values().forEach(value -> value.encoded().clearResident());
            pathState.residents.clear();
            pathState.unscoped = null;
            clearUnpinned(pathState.snapshots);
            pathState.snapshots = null;
            pathState.durableSnapshots = null;
            for (ReSyncCatalogPublicationCache owner : pathState.owners.keySet()) {
                owner.attached.clear();
                owner.snapshots = Map.of();
                owner.loaded = false;
            }
        }
    }

    private static String retainedBodyKey(JsonObject value) {
        JsonElement reference = value.get("envelopeRef");
        if (reference == null || reference.isJsonNull()) return null;
        String key = journalString(value, "envelopeRef", false);
        if (!key.equals(ReSyncStorage.MUTATION_BODY_PREFIX + journalId(value, "mutationId"))) {
            throw new IllegalStateException("Retained Mutation Identity Changed");
        }
        return key;
    }

    private String retainedEnvelope(JsonObject value) {
        String key = retainedBodyKey(value);
        if (key == null) return null;
        String body = storage.read(key);
        if (body == null) throw new IllegalStateException("Original Resource Change Request Is Missing");
        return body;
    }

    private static int utf8Size(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    private static EncodedMutation encodeMutation(RetainedMutation mutation, boolean external, int envelopeBytes) {
        JsonObject value = new JsonObject();
        value.addProperty("requestId", mutation.requestId().toString());
        value.addProperty("mutationId", mutation.mutationId().toString());
        value.addProperty("resource", mutation.resource().canonicalText());
        value.addProperty("expectedRevision", Long.toString(mutation.expectedRevision()));
        value.addProperty("operation", mutation.operation().name());
        if (external) value.addProperty("envelopeRef", ReSyncStorage.MUTATION_BODY_PREFIX + mutation.mutationId());
        else value.addProperty("envelope", mutation.envelope());
        value.addProperty("clientId", mutation.clientId());
        value.addProperty("catalogKey", mutation.catalogKey());
        value.addProperty("phase", mutation.phase().name());
        String encoded = FlowJson.write(value);
        return new EncodedMutation(mutation, external, envelopeBytes, encoded, utf8Size(encoded));
    }

    private void writeRetained(Map<UUID, RetainedMutation> values) {
        MutationState state = pathState.mutations();
        storage.requireMutationStamp(state.stamp, state.bodies);
        if (values.size() > 256) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
        List<RetainedMutation> ordered = values.values().stream()
            .sorted(Comparator.comparing(mutation -> mutation.mutationId().toString())).toList();
        Map<UUID, Integer> sizes = new LinkedHashMap<>();
        Set<UUID> inline = new LinkedHashSet<>();
        int inlineBytes = 0;
        for (RetainedMutation mutation : ordered) {
            EncodedMutation previous = state.entries.get(mutation.mutationId());
            boolean resident = previous != null && mutation.sameRequest(previous.mutation());
            int size = resident ? previous.envelopeBytes() : utf8Size(mutation.envelope());
            sizes.put(mutation.mutationId(), size);
            if (mutation.phase() == MutationPhase.LEGACY && (mutation.envelope() != null
                || mutation.clientId() != null || mutation.catalogKey() != null)) {
                throw new IllegalStateException("Legacy Resource Change Request Is Invalid");
            }
            if (resident && !previous.external() && size <= MAX_INLINE_ENVELOPE_BYTES
                && inlineBytes + size <= MAX_INLINE_MUTATION_BYTES) {
                inline.add(mutation.mutationId());
                inlineBytes += size;
            }
        }
        for (RetainedMutation mutation : ordered) {
            if (inline.contains(mutation.mutationId())) continue;
            EncodedMutation previous = state.entries.get(mutation.mutationId());
            if (previous != null && previous.external() && mutation.sameRequest(previous.mutation())) continue;
            int size = sizes.get(mutation.mutationId());
            if (size <= MAX_INLINE_ENVELOPE_BYTES && inlineBytes + size <= MAX_INLINE_MUTATION_BYTES) {
                inline.add(mutation.mutationId());
                inlineBytes += size;
            }
        }
        Map<UUID, EncodedMutation> entries = new LinkedHashMap<>();
        Set<String> bodies = new LinkedHashSet<>();
        long bodySize = 0;
        long journalSize = MUTATION_JOURNAL_PREFIX.length() + 2L + Math.max(0, ordered.size() - 1);
        for (RetainedMutation mutation : ordered) {
            EncodedMutation previous = state.entries.get(mutation.mutationId());
            boolean external = mutation.envelope() != null && !inline.contains(mutation.mutationId());
            EncodedMutation entry = previous != null && mutation.equals(previous.mutation())
                && external == previous.external() ? previous : encodeMutation(mutation, external, sizes.get(mutation.mutationId()));
            entries.put(mutation.mutationId(), entry);
            journalSize += entry.encodedBytes();
            if (external) {
                bodies.add(ReSyncStorage.MUTATION_BODY_PREFIX + mutation.mutationId());
                bodySize += entry.envelopeBytes();
            }
        }
        if (journalSize + bodySize > MAX_MUTATION_BYTES) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
        StringBuilder journal = new StringBuilder((int) journalSize).append(MUTATION_JOURNAL_PREFIX);
        for (EncodedMutation entry : entries.values()) {
            if (journal.length() > MUTATION_JOURNAL_PREFIX.length()) journal.append(',');
            journal.append(entry.encoded());
        }
        String saved = journal.append("]}").toString();
        boolean removedBodies = !bodies.containsAll(state.bodies);
        for (RetainedMutation mutation : ordered) {
            String body = ReSyncStorage.MUTATION_BODY_PREFIX + mutation.mutationId();
            if (!bodies.contains(body) || state.bodies.contains(body)) continue;
            String original = storage.read(body);
            if (original != null && !original.equals(mutation.envelope())) throw new IllegalStateException("Retained Mutation Identity Changed");
            if (original == null) storage.write(body, mutation.envelope());
            if (!mutation.envelope().equals(storage.read(body))) throw new IllegalStateException("Original Resource Change Request Could Not Be Confirmed");
        }
        Set<String> observedBodies = new LinkedHashSet<>(state.bodies);
        observedBodies.addAll(bodies);
        Object preparedStamp = storage.mutationStamp(observedBodies);
        for (RetainedMutation mutation : ordered) {
            String body = ReSyncStorage.MUTATION_BODY_PREFIX + mutation.mutationId();
            if (bodies.contains(body) && !state.bodies.contains(body)
                    && !mutation.envelope().equals(storage.read(body))) {
                throw new IllegalStateException("Original Resource Change Request Could Not Be Confirmed");
            }
        }
        storage.requireMutationStamp(state.stamp, state.bodies);
        Object committedStamp = storage.replaceMutationJournal(saved, preparedStamp, observedBodies, bodies);
        if (!saved.equals(storage.read(ReSyncStorage.MUTATION_RECOVERY_KEY))) throw new IllegalStateException("Resource Recovery Storage Could Not Be Confirmed");
        storage.requireMutationStamp(committedStamp, bodies);
        Map<UUID, RetainedMutation> committed = Map.copyOf(values);
        Set<String> committedBodies = Set.copyOf(bodies);
        if (removedBodies) storage.compactMutationBodies(committedBodies, committedStamp, committedBodies);
        Map<UUID, EncodedMutation> committedEntries = Map.copyOf(entries);
        long generation = storage.generation();
        storage.afterCommit(() -> {
            synchronized (pathLock) {
                storage.requireAccess();
                if (generation != storage.generation()) return;
                storage.requireMutationStamp(committedStamp, committedBodies);
                state.stamp = committedStamp;
                state.values = committed;
                state.bodies = committedBodies;
                state.entries = committedEntries;
                state.readVersion = 4;
            }
        });
    }

    private static StoreState pathState(ReSyncStorage storage, int maxSnapshots) {
        synchronized (PATH_STATES) {
            StoreState state = PATH_STATES.get(storage);
            if (state == null) {
                state = new StoreState(maxSnapshots);
                PATH_STATES.put(storage, state);
            } else if (state.maxSnapshots() != maxSnapshots) {
                throw new IllegalArgumentException("Catalog cache path already uses a different retention policy");
            }
            return state;
        }
    }

    synchronized boolean loaded() {
        return loaded;
    }

    Attachment attach(ServerId serverId) {
        String server = Objects.requireNonNull(serverId, "Server ID is required").canonicalText();
        synchronized (pathLock) {
            storage.retainReadResidency();
            AttachmentState state = attachments.get(server);
            Map<String, AttachmentState> next = new LinkedHashMap<>(attachments);
            next.put(server, state == null ? new AttachmentState(1, ++attachmentGeneration)
                : new AttachmentState(state.count() + 1, state.generation()));
            attachments = Map.copyOf(next);
        }
        return new Attachment(this, server);
    }

    private void release(String server) {
        synchronized (pathLock) {
            AttachmentState state = attachments.get(server);
            if (state == null) {
                return;
            }
            Map<String, AttachmentState> next = new LinkedHashMap<>(attachments);
            if (state.count() > 1) {
                next.put(server, new AttachmentState(state.count() - 1, state.generation()));
            } else {
                next.remove(server);
                attached.remove(server);
            }
            attachments = Map.copyOf(next);
            try {
                refreshResidency();
            } finally {
                storage.releaseReadResidency();
            }
        }
    }

    private long loadGeneration(ServerId serverId) {
        AttachmentState state = attachments.get(serverId.canonicalText());
        return state == null ? 0L : state.generation();
    }

    public synchronized Optional<CachedPublication> latest(ServerId serverId) {
        Objects.requireNonNull(serverId, "Server ID is required");
        synchronized (pathLock) {
            requireAccess();
            installSnapshots(currentSnapshots());
            return latestLoaded(serverId);
        }
    }

    Async<Optional<CachedPublication>> latestAsync(ServerId serverId) {
        Objects.requireNonNull(serverId, "Server ID is required");
        long generation = loadGeneration(serverId);
        long storageGeneration = storage.generation();
        Async<Optional<CachedPublication>> result = Async.pending();
        storage.ready().whenComplete((ignored, readinessFailure) -> {
            try {
                CACHE_IO.execute(() -> {
                    Optional<CachedPublication> value = Optional.empty();
                    try {
                        synchronized (this) {
                            synchronized (pathLock) {
                                if (!result.isCancelled() && generation == loadGeneration(serverId)
                                    && storageGeneration == storage.generation()) {
                                    if (readinessFailure != null && pathState.snapshots == null) {
                                        throw new IllegalStateException("Resource Storage Could Not Be Read", readinessFailure);
                                    }
                                    value = latest(serverId);
                                }
                            }
                        }
                        result.complete(value);
                    } catch (RuntimeException failure) {
                        result.fail(failure);
                    }
                });
            } catch (RuntimeException failure) {
                result.fail(failure);
            }
        });
        return result;
    }

    <T> void continueAsync(Async<T> source, BooleanSupplier admission,
                           BiConsumer<? super T, ? super Throwable> continuation) {
        Objects.requireNonNull(source, "Cache continuation source is required");
        Objects.requireNonNull(admission, "Cache continuation admission is required");
        Objects.requireNonNull(continuation, "Cache continuation is required");
        try {
            source.whenComplete((value, failure) -> {
                if (!admission.getAsBoolean()) {
                    return;
                }
                try {
                    CACHE_CONTINUATIONS.execute(() -> {
                        if (admission.getAsBoolean()) {
                            continuation.accept(value, failure);
                        }
                    });
                } catch (RuntimeException ignored) {
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    synchronized Optional<CachedPublication> latestLoaded(ServerId serverId) {
        Objects.requireNonNull(serverId, "Server ID is required");
        synchronized (pathLock) {
            requireAccess();
            String server = serverId.canonicalText();
            CachedPublication encoded = latestSnapshot(currentSnapshots().get(server));
            if (encoded == null) return Optional.empty();
            try {
                boolean scoped = attachments.containsKey(server);
                CachedPublication admitted = scoped ? attached.get(server) : null;
                if (admitted != null && sameEncoded(encoded, admitted)) return Optional.of(admitted);
                CachedPublication resolved = resolveCurrent(encoded);
                if (scoped) {
                    attached.put(server, resolved);
                    if (matches(pathState.unscoped, encoded)) pathState.unscoped = null;
                    refreshResidency();
                    return Optional.of(attached.get(server));
                }
                if (!matches(pathState.residents.get(encoded.key()), encoded) && !matches(pathState.unscoped, encoded)) {
                    pathState.unscoped = new ResidentPublication(encoded, resolved);
                }
                return Optional.of(resolved);
            } catch (RuntimeException failure) {
                return Optional.empty();
            }
        }
    }

    private static CachedPublication latestSnapshot(Map<String, CachedPublication> values) {
        if (values == null || values.isEmpty()) return null;
        if (values.size() == 1) return values.values().iterator().next();
        return values.values().stream().max(Comparator
            .comparingLong((CachedPublication value) -> value.key().catalogGeneration())
            .thenComparingLong(CachedPublication::revision)
            .thenComparing(value -> value.key().canonicalText())).orElseThrow();
    }

    public boolean store(ServerId serverId, CatalogCachePublication publication, byte[] canonicalBytes,
                         CatalogCachePublication hydrationProjection) {
        Objects.requireNonNull(serverId, "Server ID is required");
        return storePrepared(serverId, publication, canonicalBytes, hydrationProjection);
    }

    private boolean storePrepared(ServerId serverId, CatalogCachePublication publication, byte[] canonicalBytes,
                                   CatalogCachePublication hydrationProjection) {
        return storePrepared(serverId, publication, canonicalBytes, hydrationProjection, null, List.of());
    }

    private boolean storePrepared(ServerId serverId, CatalogCachePublication publication, byte[] canonicalBytes,
                                  CatalogCachePublication hydrationProjection,
                                  CatalogAuthoringPublication authoringPublication,
                                  List<String> authoringCapabilities) {
        validatedStores.incrementAndGet();
        CachedPublication candidate = validate(serverId, publication, canonicalBytes, hydrationProjection,
            authoringPublication, authoringCapabilities);
        if (candidate == null) {
            return false;
        }
        return store(candidate);
    }

    private boolean store(CachedPublication candidate) {
        synchronized (pathLock) {
            requireAccess();
            Map<String, Map<String, CachedPublication>> current = currentSnapshots();
            String serverKey = candidate.serverId().canonicalText();
            String cacheKey = candidate.key().canonicalText();
            Map<String, Map<String, CachedPublication>> next = copySnapshots(current);
            Map<String, CachedPublication> serverSnapshots = new LinkedHashMap<>(next.getOrDefault(serverKey, Map.of()));
            for (CachedPublication existing : serverSnapshots.values()) {
                if (!sameAuthority(existing.key(), candidate.key())) {
                    continue;
                }
                if (existing.key().catalogGeneration() > candidate.key().catalogGeneration()
                    || existing.key().catalogGeneration() == candidate.key().catalogGeneration()
                        && !existing.key().equals(candidate.key())) {
                    return false;
                }
                if (existing.key().catalogGeneration() < candidate.key().catalogGeneration()
                    && candidate.publication().kind() != CatalogCachePublication.Kind.FULL) {
                    return false;
                }
            }
            CachedPublication previous = serverSnapshots.get(cacheKey);
            if (previous != null) {
                try {
                    previous = resolveCurrent(previous);
                } catch (RuntimeException failure) {
                    return false;
                }
                if (candidate.publication().revision() < previous.publication().revision()) {
                    return false;
                }
                if (candidate.publication().revision() == previous.publication().revision()) {
                    if (sameCachedPublication(previous, candidate)) {
                        snapshots = current;
                        return durable(candidate) || replaceSnapshots(current);
                    }
                    if (!sameNodePublication(previous, candidate)
                        || previous.authoringPublication() != null && candidate.authoringPublication() == null
                        || previous.authoringPublication() != null && candidate.authoringPublication() != null
                            && Objects.equals(previous.authoringCapabilities(), candidate.authoringCapabilities())) {
                        return false;
                    }
                }
                if (candidate.publication().kind() == CatalogCachePublication.Kind.DELTA
                    && (!deltaAdvances(previous, candidate.publication())
                        || !appliesDelta(previous, candidate))) {
                    return false;
                }
            } else if (candidate.publication().kind() == CatalogCachePublication.Kind.DELTA) {
                return false;
            }
            serverSnapshots.put(cacheKey, candidate);
            while (serverSnapshots.size() > maxSnapshots) {
                String oldest = serverSnapshots.entrySet().stream()
                    .filter(entry -> !entry.getKey().equals(cacheKey))
                    .min(Comparator.comparingLong((Map.Entry<String, CachedPublication> entry) -> entry.getValue().revision())
                        .thenComparing(Map.Entry::getKey))
                    .map(Map.Entry::getKey)
                    .orElseThrow();
                serverSnapshots.remove(oldest);
            }
            next.put(serverKey, serverSnapshots);
            trimServers(next, serverKey);
            PreparedReplacement replacement = fitSnapshots(next, serverKey, cacheKey);
            if (replacement == null) {
                return false;
            }
            if (!replaceSnapshots(replacement.snapshots(), replacement.encoded())) return false;
            CachedPublication committed = currentEntry(candidate);
            if (committed != null && sameEncoded(candidate, committed) && !matches(pathState.residents.get(candidate.key()), committed)) {
                pathState.unscoped = new ResidentPublication(committed, candidate);
            }
            return true;
        }
    }

    public synchronized Async<Persistence> storeAsync(ServerId serverId,
                                                                   CatalogCachePublication publication,
                                                                   byte[] canonicalBytes,
                                                                   CatalogCachePublication hydrationProjection) {
        Objects.requireNonNull(serverId, "Server ID is required");
        Objects.requireNonNull(publication, "Catalog publication is required");
        Objects.requireNonNull(canonicalBytes, "Catalog publication bytes are required");
        Objects.requireNonNull(hydrationProjection, "Catalog hydration projection is required");
        if (pendingStores.size() >= MAX_PENDING_STORES) {
            return Async.completed(Persistence.rejected(publication.key(), publication.revision(),
                STORE_QUEUE_FULL));
        }
        byte[] stableCanonicalBytes = canonicalBytes.clone();
        return enqueueStore(publication.key(), publication.revision(), () -> storePrepared(serverId, publication,
            stableCanonicalBytes, hydrationProjection));
    }

    synchronized Async<Persistence> storeAsync(ServerId serverId,
                                                            ReSyncCatalogPublicationProjection.Snapshot snapshot) {
        return storeAsync(serverId, snapshot, null, List.of());
    }

    synchronized Async<Persistence> storeAsync(ServerId serverId,
                                                ReSyncCatalogPublicationProjection.Prepared prepared,
                                                ReSyncCatalogAuthoringProjection.Snapshot authoring,
                                                List<String> authoringCapabilities) {
        Objects.requireNonNull(prepared, "Prepared catalog projection is required");
        ReSyncCatalogPublicationProjection.Snapshot snapshot = prepared.candidate();
        CatalogCachePublication publication = snapshot.publication();
        return enqueueStore(publication.key(), publication.revision(), () -> storeProjectionSnapshot(serverId,
            snapshot, authoring, authoringCapabilities, true));
    }

    synchronized Async<Persistence> storeAsync(ServerId serverId,
                                                ReSyncCatalogPublicationProjection.Snapshot snapshot,
                                                ReSyncCatalogAuthoringProjection.Snapshot authoring,
                                                List<String> authoringCapabilities) {
        Objects.requireNonNull(serverId, "Server ID is required");
        Objects.requireNonNull(snapshot, "Catalog publication snapshot is required");
        CatalogCachePublication publication = snapshot.publication();
        return enqueueStore(publication.key(), publication.revision(), () -> storeProjectionSnapshot(serverId,
            snapshot, authoring, authoringCapabilities, false));
    }

    private boolean storeProjectionSnapshot(ServerId serverId, ReSyncCatalogPublicationProjection.Snapshot snapshot,
                                            ReSyncCatalogAuthoringProjection.Snapshot authoring,
                                            List<String> authoringCapabilities, boolean prepared) {
        CatalogCachePublication publication = snapshot.publication();
        synchronized (pathLock) {
            requireAccess();
            Map<String, CachedPublication> serverSnapshots = currentSnapshots().get(serverId.canonicalText());
            CachedPublication existing = serverSnapshots == null ? null
                : serverSnapshots.get(publication.key().canonicalText());
            if (existing != null && existing.revision() == publication.revision()) {
                existing = resolveCurrent(existing);
                boolean exact = existing.matches(snapshot, authoring, authoringCapabilities);
                if (exact) {
                    if (durable(existing)) {
                        exactReplayStores.incrementAndGet();
                        ReSyncFlowClient.traceLifecycle(serverId.canonicalText(), "catalog_cache_persistence_skipped",
                            "catalogKey", publication.key().canonicalText(), "revision", publication.revision());
                        return true;
                    }
                    return replaceSnapshots(currentSnapshots());
                }
            }
            byte[] canonicalBytes = prepared ? null : snapshot.canonicalBytes();
            long started = System.nanoTime();
            ReSyncFlowClient.traceLifecycle(serverId.canonicalText(), "catalog_cache_persistence_started",
                "catalogKey", publication.key().canonicalText(), "revision", publication.revision(),
                "bytes", snapshot.byteValue().length());
            CatalogAuthoringPublication authoringPublication = authoring == null ? null : authoring.publication();
            boolean stored;
            if (prepared) {
                validatedStores.incrementAndGet();
                CachedPublication candidate = validatePrepared(serverId, snapshot,
                    authoring, authoringCapabilities);
                stored = candidate != null && store(candidate);
            } else {
                stored = storePrepared(serverId, publication, canonicalBytes, snapshot.hydrationPublication(),
                    authoringPublication, authoringCapabilities);
            }
            ReSyncFlowClient.traceLifecycle(serverId.canonicalText(), stored
                    ? "catalog_cache_persistence_prepared" : "catalog_cache_persistence_rejected",
                "catalogKey", publication.key().canonicalText(), "revision", publication.revision(),
                "bytes", snapshot.byteValue().length(), "elapsedMs", ((System.nanoTime() - started) / 1_000_000L));
            return stored;
        }
    }

    private synchronized Async<Persistence> enqueueStore(CatalogCacheKey key, long revision,
                                                                     BooleanSupplier transaction) {
        Async<Persistence> completion = Async.pending();
        if (pendingStores.size() >= MAX_PENDING_STORES) {
            completion.complete(Persistence.rejected(key, revision, STORE_QUEUE_FULL));
            return completion;
        }
        PendingStore pending;
        synchronized (pathLock) {
            pending = new PendingStore(key, revision, transaction, completion, loadGeneration(key.serverId()), storage.generation());
        }
        pendingStores.addLast(pending);
        if (!storeDrainScheduled) {
            storeDrainScheduled = true;
            try {
                CACHE_IO.execute(this::drainStores);
            } catch (RuntimeException exception) {
                storeDrainScheduled = false;
                pendingStores.removeLastOccurrence(pending);
                completion.complete(Persistence.rejected(key, revision, STORE_QUEUE_FULL));
            }
        }
        return completion;
    }

    private void drainStores() {
        PendingStore pending;
        synchronized (this) {
            pending = pendingStores.pollFirst();
            if (pending == null) {
                storeDrainScheduled = false;
                return;
            }
        }
        boolean[] invoked = {false};
        Async<Boolean> operation;
        try {
            operation = storage.transactionAsync(() -> {
                synchronized (pathLock) {
                    requireAccess();
                    if (pending.loadGeneration() != loadGeneration(pending.key().serverId())
                        || pending.storageGeneration() != storage.generation()) return false;
                    invoked[0] = true;
                    return pending.transaction().getAsBoolean();
                }
            });
        } catch (RuntimeException failure) {
            operation = Async.failed(failure);
        }
        operation.whenComplete((stored, failure) -> {
            if (failure != null && !invoked[0]) {
                synchronized (pathLock) {
                    try {
                        requireAccess();
                        if (pending.loadGeneration() == loadGeneration(pending.key().serverId())
                            && pending.storageGeneration() == storage.generation()) {
                            residentOnly = true;
                            pending.transaction().getAsBoolean();
                        }
                    } catch (RuntimeException ignored) {
                    } finally {
                        residentOnly = false;
                    }
                }
            }
            ReSyncFlowClient.traceLifecycle(pending.key().serverId().canonicalText(),
                failure == null && Boolean.TRUE.equals(stored) ? "catalog_cache_persistence_stored" : "catalog_cache_persistence_rejected",
                "catalogKey", pending.key().canonicalText(), "revision", pending.revision());
            pending.completion().complete(failure == null && Boolean.TRUE.equals(stored)
                ? Persistence.stored(pending.key(), pending.revision())
                : Persistence.rejected(pending.key(), pending.revision(), STORE_REJECTED));
            try {
                CACHE_IO.execute(this::drainStores);
            } catch (RuntimeException rejected) {
                synchronized (this) {
                    storeDrainScheduled = false;
                    PendingStore waiting;
                    while ((waiting = pendingStores.pollFirst()) != null) {
                        waiting.completion().complete(Persistence.rejected(waiting.key(), waiting.revision(), STORE_QUEUE_FULL));
                    }
                }
            }
        });
    }

    public ReSyncStorage storage() {
        return storage;
    }

    CacheMetrics metrics() {
        return new CacheMetrics(exactReplayStores.get(), validatedStores.get(), durableWrites.get());
    }

    public synchronized State snapshotState() {
        synchronized (pathLock) {
            installSnapshots(currentSnapshots());
            Map<String, Map<String, CachedPublication>> decoded = new LinkedHashMap<>();
            snapshots.forEach((server, values) -> {
                Map<String, CachedPublication> entries = new LinkedHashMap<>();
                values.forEach((key, value) -> entries.put(key, value.resolve()));
                decoded.put(server, entries);
            });
            return new State(decoded);
        }
    }

    public synchronized boolean restore(State state) {
        Objects.requireNonNull(state, "Catalog publication cache state is required");
        Map<String, Map<String, CachedPublication>> requested;
        try {
            requested = validateSnapshots(state.snapshots());
        } catch (RuntimeException exception) {
            return false;
        }
        synchronized (pathLock) {
            Map<String, Map<String, CachedPublication>> current = currentSnapshots();
            Map<String, Map<String, CachedPublication>> restored = mergeRestore(current, snapshots, requested);
            try {
                restored = validateSnapshots(restored);
            } catch (RuntimeException exception) {
                return false;
            }
            if (sameSnapshots(current, restored)) {
                installSnapshots(restored);
                publishShared(restored);
                return durable(restored) || replaceSnapshots(restored);
            }
            return replaceSnapshots(restored);
        }
    }

    private CachedPublication validate(ServerId serverId, CatalogCachePublication publication, byte[] canonicalBytes,
                                       CatalogCachePublication hydrationProjection,
                                       CatalogAuthoringPublication authoringPublication,
                                       List<String> authoringCapabilities) {
        if (publication == null || canonicalBytes == null || canonicalBytes.length == 0 || hydrationProjection == null) {
            return null;
        }
        try {
            if (!serverId.canonicalText().equals(ServerId.parseCanonicalText(serverId.canonicalText()).canonicalText())
                || !serverId.equals(publication.serverId())
                || !serverId.equals(hydrationProjection.serverId())
                || !publication.projectionVersion().equals(hydrationProjection.projectionVersion())
                || !CatalogProjectionVersion.isSupported(publication.projectionVersion())
                || !publication.key().equals(hydrationProjection.key())
                || publication.revision() != hydrationProjection.revision()
                || hydrationProjection.kind() != CatalogCachePublication.Kind.FULL) {
                return null;
            }
            byte[] encodedPublication = codec.encodeBytes(publication);
            if (!Arrays.equals(canonicalBytes, encodedPublication)) {
                return null;
            }
            CatalogCachePublication nodePublication = nodePublication(publication);
            CatalogCachePublication nodeHydrationProjection = hydrationProjection == publication ? nodePublication : nodePublication(hydrationProjection);
            List<String> capabilities = canonicalCapabilities(authoringCapabilities);
            if (authoringPublication != null && (!nodePublication.key().hasCatalogBinding()
                || !nodePublication.key().catalogBinding().equals(authoringPublication.binding())
                || !nodePublication.projectionVersion().equals(authoringPublication.projectionVersion())
                || !canonicalAuthoring(authoringPublication))) {
                return null;
            }
            byte[] nodeCanonicalBytes = nodePublication == publication ? encodedPublication : codec.encodeBytes(nodePublication);
            if (!sameProjectionEntries(nodePublication, nodeHydrationProjection)) {
                return null;
            }
            if (nodePublication.kind() != CatalogCachePublication.Kind.FULL) {
                byte[] hydrationBytes = codec.encodeBytes(nodeHydrationProjection);
                CatalogCachePublication decodedHydration = codec.decodeBytes(hydrationBytes);
                if (!decodedHydration.equals(nodeHydrationProjection)
                    || !Arrays.equals(hydrationBytes, codec.encodeBytes(decodedHydration))) {
                    return null;
                }
            }
            return new CachedPublication(serverId, nodePublication.key(), nodePublication, nodeHydrationProjection,
                new CatalogPublicationBytes(nodeCanonicalBytes), authoringPublication, capabilities, true);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private CachedPublication validatePrepared(ServerId serverId, ReSyncCatalogPublicationProjection.Snapshot snapshot,
                                               ReSyncCatalogAuthoringProjection.Snapshot authoring,
                                               List<String> authoringCapabilities) {
        try {
            CatalogCachePublication publication = snapshot.publication();
            CatalogCachePublication hydrationProjection = snapshot.hydrationPublication();
            CatalogAuthoringPublication authoringPublication = authoring == null ? null : authoring.publication();
            if (serverId == null || !serverId.equals(publication.serverId())
                || !serverId.equals(hydrationProjection.serverId())
                || !CatalogProjectionVersion.isSupported(publication.projectionVersion())
                || !publication.key().equals(hydrationProjection.key())
                || publication.revision() != hydrationProjection.revision()
                || hydrationProjection.kind() != CatalogCachePublication.Kind.FULL
                || !sameProjectionEntries(publication, hydrationProjection)
                || authoring != null && (!publication.key().equals(authoring.key())
                    || publication.revision() != authoring.revision()
                    || !publication.key().hasCatalogBinding()
                    || !publication.key().catalogBinding().equals(authoringPublication.binding())
                    || !publication.projectionVersion().equals(authoringPublication.projectionVersion())
                    || !authoring.validatedWitness() && !canonicalAuthoring(authoringPublication))) {
                return null;
            }
            return new CachedPublication(serverId, publication.key(), publication, hydrationProjection,
                snapshot.byteValue(), authoringPublication, canonicalCapabilities(authoringCapabilities), true);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private boolean canonicalPublication(CatalogCachePublication publication, byte[] canonicalBytes) {
        try {
            return Arrays.equals(canonicalBytes, codec.encodeBytes(publication));
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean canonicalAuthoring(CatalogAuthoringPublication publication) {
        try {
            byte[] bytes = authoringCodec.encodeBytes(publication);
            CatalogAuthoringPublication decoded = authoringCodec.decodeBytes(bytes);
            return publication.equals(decoded) && Arrays.equals(bytes, authoringCodec.encodeBytes(decoded));
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static List<String> canonicalCapabilities(List<String> capabilities) {
        if (capabilities == null || capabilities.isEmpty()) {
            return List.of();
        }
        List<String> validated = new ArrayList<>(capabilities.size());
        for (String capability : capabilities) {
            if (capability == null || capability.isBlank() || !capability.equals(capability.strip())) {
                throw new IllegalArgumentException("Authoring capability is invalid");
            }
            validated.add(capability);
        }
        return validated.stream().distinct().sorted().toList();
    }

    private static CatalogCachePublication nodePublication(CatalogCachePublication publication) {
        return publication.authoringPublication() == null ? publication : publication.withAuthoringPublication(null);
    }

    private static boolean sameProjectionEntries(CatalogCachePublication publication, CatalogCachePublication hydrationProjection) {
        if (publication == hydrationProjection) return true;
        if (!Objects.equals(publication.authoringPublication(), hydrationProjection.authoringPublication())
            || !publication.unknown().equals(hydrationProjection.unknown())) {
            return false;
        }
        if (publication.kind() == CatalogCachePublication.Kind.FULL) {
            return publication.entries().equals(hydrationProjection.entries());
        }
        Map<ContractRef<NodeId>, CatalogCachePublication.Entry> projected = new LinkedHashMap<>();
        for (CatalogCachePublication.Entry entry : hydrationProjection.entries()) {
            if (projected.put(entry.definitionKey(), entry) != null) {
                return false;
            }
        }
        Set<ContractRef<NodeId>> publicationKeys = publication.entries().stream()
            .map(CatalogCachePublication.Entry::definitionKey).collect(Collectors.toSet());
        for (CatalogCachePublication.Entry entry : publication.entries()) {
            if (!entry.equals(projected.get(entry.definitionKey()))) {
                return false;
            }
        }
        return projected.entrySet().stream()
            .filter(entry -> !publicationKeys.contains(entry.getKey()))
            .allMatch(entry -> entry.getValue().revision() < publication.revision());
    }

    private void load() {
        synchronized (pathLock) {
            requireAccess();
            installSnapshots(currentSnapshots());
        }
    }

    private Map<String, Map<String, CachedPublication>> currentSnapshots() {
        requireAccess();
        if (pathState.snapshots == null) {
            Map<String, Map<String, CachedPublication>> values = readDisk();
            pathState.snapshots = values == null ? Map.of() : encodedSnapshots(values);
            pathState.durableSnapshots = residentOnly ? null : durableSnapshots(pathState.snapshots);
            if (values != null) {
                for (ReSyncCatalogPublicationCache owner : pathState.owners.keySet()) {
                    for (String server : owner.attachments.keySet()) {
                        CachedPublication admitted = latestSnapshot(values.get(server));
                        if (admitted != null) owner.attached.put(server, admitted);
                    }
                }
                refreshResidency();
            }
        }
        return pathState.snapshots;
    }

    private void installSnapshots(Map<String, Map<String, CachedPublication>> values) {
        if (snapshots != values) {
            snapshots = values == pathState.snapshots ? values : encodedSnapshots(values);
            invalidateAttachments(snapshots);
        }
        loaded = true;
    }

    private void invalidateAttachments(Map<String, Map<String, CachedPublication>> values) {
        for (String server : List.copyOf(attached.keySet())) {
            Map<String, CachedPublication> entries = values.get(server);
            CachedPublication previous = attached.get(server);
            CachedPublication replacement = entries == null ? null : entries.get(previous.key().canonicalText());
            if (replacement == null || !sameEncoded(replacement, previous)) {
                attached.remove(server);
            }
        }
    }

    private static boolean sameEncoded(CachedPublication first, CachedPublication second) {
        CachedPublication left = first.encoded();
        CachedPublication right = second.encoded();
        return left == right || left.key().equals(right.key()) && left.revision() == right.revision()
            && left.encodedEntry.equals(right.encodedEntry);
    }

    private CachedPublication currentEntry(CachedPublication value) {
        if (pathState.snapshots == null) return null;
        Map<String, CachedPublication> entries = pathState.snapshots.get(value.serverId().canonicalText());
        return entries == null ? null : entries.get(value.key().canonicalText());
    }

    private void publishShared(Map<String, Map<String, CachedPublication>> values) {
        pathState.snapshots = encodedSnapshots(values);
        for (ReSyncCatalogPublicationCache owner : pathState.owners.keySet()) {
            owner.invalidateAttachments(pathState.snapshots);
        }
        if (pathState.unscoped != null) {
            CachedPublication current = currentEntry(pathState.unscoped.encoded());
            if (current == null || !matches(pathState.unscoped, current)) pathState.unscoped = null;
        }
        refreshResidency();
    }

    private static boolean matches(ResidentPublication resident, CachedPublication encoded) {
        return resident != null && sameEncoded(resident.encoded(), encoded);
    }

    private CachedPublication resolveCurrent(CachedPublication encoded) {
        ResidentPublication active = pathState.residents.get(encoded.key());
        if (matches(active, encoded)) return active.decoded();
        if (matches(pathState.unscoped, encoded)) return pathState.unscoped.decoded();
        return encoded.resolve();
    }

    private void refreshResidency() {
        Map<CatalogCacheKey, ResidentPublication> pinned = new LinkedHashMap<>();
        for (ReSyncCatalogPublicationCache owner : pathState.owners.keySet()) {
            for (String server : List.copyOf(owner.attached.keySet())) {
                CachedPublication selected = owner.attached.get(server);
                CachedPublication current = currentEntry(selected);
                if (!owner.attachments.containsKey(server) || current == null || !sameEncoded(current, selected)) {
                    owner.attached.remove(server);
                    continue;
                }
                ResidentPublication shared = pinned.get(current.key());
                if (shared == null) {
                    ResidentPublication previous = pathState.residents.get(current.key());
                    shared = matches(previous, current) ? previous : new ResidentPublication(current, selected);
                    pinned.put(current.key(), shared);
                }
                current.remember(shared.decoded());
                owner.attached.put(server, shared.decoded());
            }
        }
        pathState.residents.forEach((key, value) -> {
            ResidentPublication current = pinned.get(key);
            if ((current == null || current.encoded() != value.encoded()) && !matches(pathState.unscoped, value.encoded())) {
                value.encoded().clearResident();
            }
        });
        pathState.residents.clear();
        pathState.residents.putAll(pinned);
    }

    private void clearUnpinned(Map<String, Map<String, CachedPublication>> values) {
        if (values == null) return;
        values.values().forEach(entries -> entries.values().forEach(value -> {
            ResidentPublication pinned = pathState.residents.get(value.key());
            if (pinned == null || pinned.encoded() != value) value.clearResident();
        }));
    }

    private Map<String, Map<String, CachedPublication>> readDisk() {
        try {
            byte[] encoded = storage.readBytes("payload");
            if (encoded == null || encoded.length == 0) return Map.of();
            boolean blank = true;
            for (byte value : encoded) {
                if (!Character.isWhitespace((char) (value & 255))) { blank = false; break; }
            }
            if (blank) return Map.of();
            return encoded.length <= MAX_CACHE_BYTES ? decode(encoded) : null;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private Map<String, Map<String, CachedPublication>> decode(byte[] encoded) {
        CanonicalCodec.ValidatedJson validated = CanonicalCodec.decodeValidated(encoded, CanonicalLimits.catalog());
        JsonValue.JsonObject root = object(validated.value(), "Catalog publication cache");
        requireFields(root, Set.of("schemaVersion", "servers"));
        if (integer(root.value("schemaVersion"), "schemaVersion") != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported catalog publication cache schema");
        }
        JsonValue.JsonObject serverValues = object(root.value("servers"), "Catalog publication cache servers");
        if (serverValues.fields().size() > LEGACY_MAX_SERVERS) {
            throw new IllegalArgumentException("Catalog publication cache server retention is invalid");
        }
        Map<String, Map<String, CachedPublication>> loaded = new LinkedHashMap<>();
        for (Map.Entry<String, JsonValue> serverEntry : serverValues.fields().entrySet()) {
            ServerId serverId = ServerId.parseCanonicalText(serverEntry.getKey());
            if (!serverId.canonicalText().equals(serverEntry.getKey())) {
                throw new IllegalArgumentException("Catalog publication cache server key is not canonical");
            }
            JsonValue.JsonObject cacheValues = object(serverEntry.getValue(), "Catalog publication cache snapshots");
            if (cacheValues.fields().size() > Math.max(maxSnapshots, LEGACY_MAX_SNAPSHOTS)) {
                throw new IllegalArgumentException("Catalog publication cache retention is invalid");
            }
            Map<String, CachedPublication> serverSnapshots = new LinkedHashMap<>();
            for (Map.Entry<String, JsonValue> cacheEntry : cacheValues.fields().entrySet()) {
                try {
                    CatalogCacheKey key = CatalogCacheKey.parseCanonicalText(cacheEntry.getKey());
                    if (!key.canonicalText().equals(cacheEntry.getKey()) || !serverId.equals(key.serverId())) {
                        throw new IllegalArgumentException("Catalog publication cache key is not bound to its server");
                    }
                    CachedPublication admitted = decodeSnapshot(serverId, key, validated, cacheEntry.getValue());
                    admitted.encoded();
                    serverSnapshots.put(cacheEntry.getKey(), admitted);
                } catch (RuntimeException invalid) {
                    continue;
                }
            }
            rejectConflictingGenerations(serverSnapshots);
            loaded.put(serverEntry.getKey(), Map.copyOf(trimSnapshots(serverSnapshots, maxSnapshots)));
        }
        return immutableSnapshots(loaded);
    }

    private static CachedPublication decodeSnapshot(ServerId serverId, CatalogCacheKey key, byte[] encoded) {
        CanonicalCodec.ValidatedJson validated = CanonicalCodec.decodeValidated(encoded, CanonicalLimits.catalog());
        return decodeSnapshot(serverId, key, validated, validated.value());
    }

    private static CachedPublication decodeSnapshot(ServerId serverId, CatalogCacheKey key,
                                                     CanonicalCodec.ValidatedJson validated, JsonValue subtree) {
        validated.requireSubtree(subtree);
        JsonValue.JsonObject value = object(subtree, "Catalog publication cache snapshot");
        requireFields(value, Set.of("publication", "projection"), "authoring");
        JsonValue publicationValue = value.value("publication");
        JsonValue projectionValue = value.value("projection");
        CatalogCachePublicationCodec.ValidatedPublication decoded = codec.decodeValidatedPublication(validated, publicationValue);
        CatalogCachePublication publication = decoded.publication();
        CatalogCachePublication hydrationProjection;
        if (projectionValue instanceof JsonValue.JsonString projectionReference) {
            if (!"publication".equals(projectionReference.value())
                || publication.kind() != CatalogCachePublication.Kind.FULL) {
                throw new IllegalArgumentException("Catalog publication cache projection reference is invalid");
            }
            hydrationProjection = publication;
        } else {
            hydrationProjection = codec.decodeValidatedPublication(validated, projectionValue).publication();
        }
        if (!key.equals(publication.key()) || !key.equals(hydrationProjection.key())) {
            throw new IllegalArgumentException("Catalog publication cache snapshot key mismatch");
        }
        CatalogAuthoringPublication authoringPublication = null;
        List<String> authoringCapabilities = List.of();
        JsonValue authoringValue = value.value("authoring");
        if (value.fields().containsKey("authoring")) {
            JsonValue.JsonObject authoringObject = object(authoringValue, "Catalog authoring publication");
            requireFields(authoringObject, Set.of("publication", "capabilities"));
            authoringPublication = authoringCodec.decodeValidated(validated, authoringObject.value("publication"));
            authoringCapabilities = stringList(authoringObject.value("capabilities"), "Catalog authoring capabilities");
        }
        CachedPublication checked = validateDecoded(serverId, decoded,
            hydrationProjection, authoringPublication, authoringCapabilities);
        if (checked == null) {
            throw new IllegalArgumentException("Catalog publication cache snapshot is invalid");
        }
        return checked;
    }

    private static Map<String, CachedPublication> trimSnapshots(Map<String, CachedPublication> values, int limit) {
        Map<String, CachedPublication> retained = new LinkedHashMap<>(values);
        while (retained.size() > limit) {
            String oldest = retained.entrySet().stream().min(Comparator
                .comparingLong((Map.Entry<String, CachedPublication> entry) ->
                    entry.getValue().key().catalogGeneration())
                .thenComparingLong(entry -> entry.getValue().revision())
                .thenComparing(Map.Entry::getKey)).map(Map.Entry::getKey).orElseThrow();
            retained.remove(oldest);
        }
        return retained;
    }

    private static void trimServers(Map<String, Map<String, CachedPublication>> values, String protectedServer) {
        while (values.size() > MAX_SERVERS) {
            String oldest = values.entrySet().stream()
                .filter(entry -> !entry.getKey().equals(protectedServer))
                .min(Comparator.comparingLong((Map.Entry<String, Map<String, CachedPublication>> entry) ->
                        latestGeneration(entry.getValue()))
                    .thenComparingLong(entry -> latestRevision(entry.getValue()))
                    .thenComparing(Map.Entry::getKey))
                .map(Map.Entry::getKey).orElseThrow();
            values.remove(oldest);
        }
    }

    private static long latestGeneration(Map<String, CachedPublication> values) {
        return values.values().stream().mapToLong(value -> value.key().catalogGeneration()).max().orElse(-1L);
    }

    private static long latestRevision(Map<String, CachedPublication> values) {
        return values.values().stream().mapToLong(value -> value.revision()).max().orElse(-1L);
    }

    private static CachedPublication validateDecoded(ServerId serverId, CatalogCachePublicationCodec.ValidatedPublication decoded,
                                              CatalogCachePublication hydrationProjection,
                                              CatalogAuthoringPublication authoringPublication,
                                              List<String> authoringCapabilities) {
        try {
            CatalogCachePublication publication = decoded.publication();
            if (hydrationProjection == null
                || !serverId.equals(publication.serverId()) || !serverId.equals(hydrationProjection.serverId())
                || !publication.projectionVersion().equals(hydrationProjection.projectionVersion())
                || !CatalogProjectionVersion.isSupported(publication.projectionVersion())
                || !publication.key().equals(hydrationProjection.key())
                || publication.revision() != hydrationProjection.revision()
                || hydrationProjection.kind() != CatalogCachePublication.Kind.FULL) {
                return null;
            }
            CatalogCachePublication nodePublication = nodePublication(publication);
            CatalogCachePublication nodeHydration = hydrationProjection == publication ? nodePublication : nodePublication(hydrationProjection);
            if (!sameProjectionEntries(nodePublication, nodeHydration)
                || authoringPublication != null && (!nodePublication.key().hasCatalogBinding()
                    || !nodePublication.key().catalogBinding().equals(authoringPublication.binding())
                    || !nodePublication.projectionVersion().equals(authoringPublication.projectionVersion()))) {
                return null;
            }
            if (nodePublication.kind() == CatalogCachePublication.Kind.FULL) {
                nodeHydration = nodePublication;
            }
            byte[] canonicalBytes = nodePublication == publication ? decoded.canonicalBytes() : codec.encodeBytes(nodePublication);
            return new CachedPublication(serverId, nodePublication.key(), nodePublication, nodeHydration,
                new CatalogPublicationBytes(canonicalBytes), authoringPublication, canonicalCapabilities(authoringCapabilities), true);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static void rejectConflictingGenerations(Map<String, CachedPublication> values) {
        List<CatalogCacheKey> keys = new ArrayList<>();
        values.values().forEach(value -> keys.add(value.key()));
        for (int first = 0; first < keys.size(); first++) {
            for (int second = first + 1; second < keys.size(); second++) {
                CatalogCacheKey left = keys.get(first);
                CatalogCacheKey right = keys.get(second);
                if (sameAuthorityGeneration(left, right) && !left.equals(right)) {
                    throw new IllegalArgumentException("Catalog publication cache has conflicting catalog keys");
                }
            }
        }
    }

    private static boolean sameAuthorityGeneration(CatalogCacheKey left, CatalogCacheKey right) {
        return left.serverId().equals(right.serverId())
            && left.projectionVersion().equals(right.projectionVersion())
            && left.catalogGeneration() == right.catalogGeneration();
    }

    private static boolean sameAuthority(CatalogCacheKey left, CatalogCacheKey right) {
        return left.serverId().equals(right.serverId())
            && left.projectionVersion().equals(right.projectionVersion());
    }

    private static boolean deltaAdvances(CachedPublication previous, CatalogCachePublication candidate) {
        Map<ContractRef<NodeId>, CatalogCachePublication.Entry> existing = new LinkedHashMap<>();
        for (CatalogCachePublication.Entry entry : previous.hydrationProjection().entries()) {
            existing.put(entry.definitionKey(), entry);
        }
        for (CatalogCachePublication.Entry entry : candidate.entries()) {
            CatalogCachePublication.Entry prior = existing.get(entry.definitionKey());
            if (prior != null && entry.revision() <= prior.revision()) {
                return false;
            }
        }
        return true;
    }

    private static boolean appliesDelta(CachedPublication previous, CachedPublication candidate) {
        Map<ContractRef<NodeId>, CatalogCachePublication.Entry> expected = new LinkedHashMap<>();
        for (CatalogCachePublication.Entry entry : previous.hydrationProjection().entries()) {
            expected.put(entry.definitionKey(), entry);
        }
        for (CatalogCachePublication.Entry entry : candidate.publication().entries()) {
            expected.put(entry.definitionKey(), entry);
        }
        return expected.equals(entries(candidate.hydrationProjection()));
    }

    private static Map<ContractRef<NodeId>, CatalogCachePublication.Entry> entries(
        CatalogCachePublication publication) {
        Map<ContractRef<NodeId>, CatalogCachePublication.Entry> entries = new LinkedHashMap<>();
        for (CatalogCachePublication.Entry entry : publication.entries()) {
            entries.put(entry.definitionKey(), entry);
        }
        return entries;
    }

    private byte[] encode(Map<String, Map<String, CachedPublication>> values) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        append(output, "{\"schemaVersion\":1,\"servers\":{".getBytes(StandardCharsets.UTF_8));
        boolean firstServer = true;
        for (String server : values.keySet().stream().sorted().toList()) {
            if (!firstServer) output.write(',');
            firstServer = false;
            append(output, JsonValue.of(server).canonicalBytes());
            output.write(':');
            output.write('{');
            boolean firstSnapshot = true;
            for (String key : values.get(server).keySet().stream().sorted().toList()) {
                if (!firstSnapshot) output.write(',');
                firstSnapshot = false;
                append(output, JsonValue.of(key).canonicalBytes());
                output.write(':');
                CatalogPublicationBytes entry = values.get(server).get(key).encoded().encodedEntry;
                if (entry.length() > MAX_CACHE_BYTES - output.size()) throw new IllegalArgumentException("Catalog publication cache exceeds its retention limit");
                entry.appendTo(output);
                if (output.size() > MAX_CACHE_BYTES) {
                    throw new IllegalArgumentException("Catalog publication cache exceeds its retention limit");
                }
            }
            output.write('}');
        }
        append(output, "}}".getBytes(StandardCharsets.UTF_8));
        if (output.size() > MAX_CACHE_BYTES) {
            throw new IllegalArgumentException("Catalog publication cache exceeds its retention limit");
        }
        return output.toByteArray();
    }

    private static void append(ByteArrayOutputStream output, byte[] bytes) {
        if (bytes.length > MAX_CACHE_BYTES - output.size()) {
            throw new IllegalArgumentException("Catalog publication cache exceeds its retention limit");
        }
        output.write(bytes, 0, bytes.length);
    }

    private PreparedReplacement fitSnapshots(Map<String, Map<String, CachedPublication>> values,
                                             String protectedServer, String protectedKey) {
        Map<String, Map<String, CachedPublication>> fitted = copySnapshots(values);
        ArrayDeque<SnapshotIdentity> evictions = new ArrayDeque<>(evictionOrder(fitted, protectedServer,
            protectedKey));
        while (true) {
            try {
                Map<String, Map<String, CachedPublication>> immutable = immutableSnapshots(fitted);
                return new PreparedReplacement(immutable, encode(immutable));
            } catch (RuntimeException exception) {
                if (evictions.isEmpty()) {
                    return null;
                }
            }
            SnapshotIdentity eviction = evictions.removeFirst();
            Map<String, CachedPublication> serverSnapshots = fitted.get(eviction.server());
            if (serverSnapshots == null || serverSnapshots.remove(eviction.key()) == null) {
                continue;
            }
            if (serverSnapshots.isEmpty()) {
                fitted.remove(eviction.server());
            }
        }
    }

    private List<SnapshotIdentity> evictionOrder(Map<String, Map<String, CachedPublication>> values,
                                                  String protectedServer, String protectedKey) {
        Map<String, String> newestByServer = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, CachedPublication>> server : values.entrySet()) {
            server.getValue().entrySet().stream().max(Comparator
                .comparingLong((Map.Entry<String, CachedPublication> entry) ->
                    entry.getValue().key().catalogGeneration())
                .thenComparingLong(entry -> entry.getValue().revision())
                .thenComparing(Map.Entry::getKey)).ifPresent(entry -> newestByServer.put(server.getKey(),
                    entry.getKey()));
        }
        Comparator<SnapshotIdentity> oldestFirst = Comparator
            .comparingLong((SnapshotIdentity value) -> value.publication().key().catalogGeneration())
            .thenComparingLong(value -> value.publication().revision())
            .thenComparing(SnapshotIdentity::server)
            .thenComparing(SnapshotIdentity::key);
        List<SnapshotIdentity> older = new ArrayList<>();
        List<SnapshotIdentity> newest = new ArrayList<>();
        for (Map.Entry<String, Map<String, CachedPublication>> server : values.entrySet()) {
            for (Map.Entry<String, CachedPublication> snapshot : server.getValue().entrySet()) {
                if (server.getKey().equals(protectedServer) && snapshot.getKey().equals(protectedKey)) {
                    continue;
                }
                SnapshotIdentity identity = new SnapshotIdentity(server.getKey(), snapshot.getKey(),
                    snapshot.getValue());
                if (snapshot.getKey().equals(newestByServer.get(server.getKey()))) {
                    newest.add(identity);
                } else {
                    older.add(identity);
                }
            }
        }
        older.sort(oldestFirst);
        newest.sort(oldestFirst);
        older.addAll(newest);
        return older;
    }

    private boolean replaceSnapshots(Map<String, Map<String, CachedPublication>> values) {
        synchronized (pathLock) {
            byte[] encoded;
            try {
                encoded = encode(values);
            } catch (RuntimeException exception) {
                return false;
            }
            return replaceSnapshots(values, encoded);
        }
    }

    private boolean replaceSnapshots(Map<String, Map<String, CachedPublication>> values, byte[] encoded) {
        synchronized (pathLock) {
            requireAccess();
            installSnapshots(values);
            for (String server : attachments.keySet()) {
                CachedPublication newest = latestSnapshot(values.get(server));
                if (newest != null && newest.encodedEntry == null) {
                    attached.put(server, newest);
                }
            }
            publishShared(values);
            if (residentOnly || !replace(encoded)) return false;
            Map<String, Map<String, CachedPublication>> committed = pathState.snapshots;
            long generation = storage.generation();
            storage.afterCommit(() -> {
                synchronized (pathLock) {
                    storage.requireAccess();
                    if (generation != storage.generation()) return;
                    pathState.durableSnapshots = durableSnapshots(committed);
                    durableWrites.incrementAndGet();
                }
            });
            return true;
        }
    }

    private boolean durable(CachedPublication candidate) {
        if (pathState.durableSnapshots == null) return false;
        Map<String, WeakReference<CachedPublication>> server = pathState.durableSnapshots.get(candidate.serverId().canonicalText());
        WeakReference<CachedPublication> reference = server == null ? null : server.get(candidate.key().canonicalText());
        CachedPublication committed = reference == null ? null : reference.get();
        return committed != null && sameEncoded(committed, candidate);
    }

    private boolean durable(Map<String, Map<String, CachedPublication>> values) {
        if (pathState.durableSnapshots == null || !values.keySet().equals(pathState.durableSnapshots.keySet())) return false;
        for (Map.Entry<String, Map<String, CachedPublication>> server : values.entrySet()) {
            if (!server.getValue().keySet().equals(pathState.durableSnapshots.get(server.getKey()).keySet())) return false;
            for (CachedPublication publication : server.getValue().values()) if (!durable(publication)) return false;
        }
        return true;
    }

    private static Map<String, Map<String, WeakReference<CachedPublication>>> durableSnapshots(
        Map<String, Map<String, CachedPublication>> values) {
        Map<String, Map<String, WeakReference<CachedPublication>>> stamps = new LinkedHashMap<>();
        values.forEach((server, publications) -> {
            Map<String, WeakReference<CachedPublication>> entries = new LinkedHashMap<>();
            publications.forEach((key, publication) -> entries.put(key, new WeakReference<>(publication.encoded())));
            stamps.put(server, Map.copyOf(entries));
        });
        return Map.copyOf(stamps);
    }

    private boolean replace(byte[] encoded) {
        try {
            if (encoded != null && encoded.length > MAX_CACHE_BYTES) {
                return false;
            }
            byte[] payload = encoded == null ? new byte[0] : encoded;
            if (storage.readLegacyMutationJournal() != null) retained();
            storage.writeBytes("payload", payload);
            return Arrays.equals(payload, storage.readBytes("payload"));
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private Map<String, Map<String, CachedPublication>> copySnapshots(
        Map<String, Map<String, CachedPublication>> source) {
        Map<String, Map<String, CachedPublication>> copy = new LinkedHashMap<>();
        source.forEach((server, values) -> copy.put(server, new LinkedHashMap<>(values)));
        return copy;
    }

    private Map<String, Map<String, CachedPublication>> validateSnapshots(
        Map<String, Map<String, CachedPublication>> values) {
        Objects.requireNonNull(values, "Catalog publication cache snapshots are required");
        Map<String, Map<String, CachedPublication>> checked = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, CachedPublication>> serverEntry : values.entrySet()) {
            String serverKey = Objects.requireNonNull(serverEntry.getKey(), "Catalog cache server is required");
            ServerId serverId = ServerId.parseCanonicalText(serverKey);
            if (!serverId.canonicalText().equals(serverKey)) {
                throw new IllegalArgumentException("Catalog cache server key is not canonical");
            }
            Map<String, CachedPublication> serverValues = Objects.requireNonNull(serverEntry.getValue(),
                "Catalog cache server snapshots are required");
            if (serverValues.size() > maxSnapshots) {
                throw new IllegalArgumentException("Catalog publication cache retention is invalid");
            }
            Map<String, CachedPublication> checkedServer = new LinkedHashMap<>();
            for (Map.Entry<String, CachedPublication> cacheEntry : serverValues.entrySet()) {
                String cacheKey = Objects.requireNonNull(cacheEntry.getKey(), "Catalog cache key is required");
                CatalogCacheKey key = CatalogCacheKey.parseCanonicalText(cacheKey);
                if (!key.canonicalText().equals(cacheKey) || !serverId.equals(key.serverId())) {
                    throw new IllegalArgumentException("Catalog publication cache key is not bound to its server");
                }
                CachedPublication value = Objects.requireNonNull(cacheEntry.getValue(),
                    "Catalog publication cache snapshot is required");
                if (!serverId.equals(value.serverId()) || !key.equals(value.key())) {
                    throw new IllegalArgumentException("Catalog publication cache snapshot identity mismatch");
                }
                CachedPublication checkedValue = validate(serverId, value.publication(), value.canonicalBytes(),
                    value.hydrationProjection(), value.authoringPublication(), value.authoringCapabilities());
                if (checkedValue == null) {
                    throw new IllegalArgumentException("Catalog publication cache snapshot is invalid");
                }
                checkedServer.put(cacheKey, checkedValue);
            }
            rejectConflictingGenerations(checkedServer);
            checked.put(serverKey, Map.copyOf(checkedServer));
        }
        return immutableSnapshots(checked);
    }

    private Map<String, Map<String, CachedPublication>> mergeRestore(
        Map<String, Map<String, CachedPublication>> current,
        Map<String, Map<String, CachedPublication>> knownCurrent,
        Map<String, Map<String, CachedPublication>> requested) {
        Map<String, Map<String, CachedPublication>> restored = copySnapshots(current);
        for (Map.Entry<String, Map<String, CachedPublication>> serverEntry : knownCurrent.entrySet()) {
            String serverKey = serverEntry.getKey();
            Map<String, CachedPublication> knownServer = serverEntry.getValue();
            Map<String, CachedPublication> currentServer = current.getOrDefault(serverKey, Map.of());
            Map<String, CachedPublication> requestedServer = requested.getOrDefault(serverKey, Map.of());
            Map<String, CachedPublication> restoredServer = new LinkedHashMap<>(restored.getOrDefault(serverKey, Map.of()));
            for (String cacheKey : unionKeys(knownServer, requestedServer)) {
                CachedPublication known = knownServer.get(cacheKey);
                CachedPublication disk = currentServer.get(cacheKey);
                if (known != null && sameCachedPublication(disk, known)) {
                    CachedPublication replacement = requestedServer.get(cacheKey);
                    if (replacement == null) {
                        restoredServer.remove(cacheKey);
                    } else {
                        restoredServer.put(cacheKey, replacement);
                    }
                } else if (known == null && disk == null && current.containsKey(serverKey)) {
                    CachedPublication replacement = requestedServer.get(cacheKey);
                    if (replacement != null) {
                        restoredServer.put(cacheKey, replacement);
                    }
                }
            }
            if (restoredServer.isEmpty()) {
                restored.remove(serverKey);
            } else {
                restored.put(serverKey, Map.copyOf(restoredServer));
            }
        }
        for (Map.Entry<String, Map<String, CachedPublication>> serverEntry : requested.entrySet()) {
            if (knownCurrent.containsKey(serverEntry.getKey())) {
                continue;
            }
            Map<String, CachedPublication> currentServer = current.get(serverEntry.getKey());
            if (currentServer != null) {
                continue;
            }
            restored.put(serverEntry.getKey(), serverEntry.getValue());
        }
        return restored;
    }

    private static Set<String> unionKeys(Map<String, CachedPublication> first, Map<String, CachedPublication> second) {
        LinkedHashSet<String> keys = new LinkedHashSet<>(first.keySet());
        keys.addAll(second.keySet());
        return keys;
    }

    private static boolean sameSnapshots(Map<String, Map<String, CachedPublication>> first,
                                         Map<String, Map<String, CachedPublication>> second) {
        if (!first.keySet().equals(second.keySet())) {
            return false;
        }
        for (String server : first.keySet()) {
            Map<String, CachedPublication> firstValues = first.get(server);
            Map<String, CachedPublication> secondValues = second.get(server);
            if (!firstValues.keySet().equals(secondValues.keySet())) {
                return false;
            }
            for (String key : firstValues.keySet()) {
                if (!sameCachedPublication(firstValues.get(key), secondValues.get(key))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean sameCachedPublication(CachedPublication first, CachedPublication second) {
        if (first == second) {
            return true;
        }
        if (first == null || second == null) {
            return false;
        }
        return first.serverId().equals(second.serverId())
            && first.key().equals(second.key())
            && first.publication().equals(second.publication())
            && first.hydrationProjection().equals(second.hydrationProjection())
            && first.byteValue().equals(second.byteValue())
            && Objects.equals(first.authoringPublication(), second.authoringPublication())
            && first.authoringCapabilities().equals(second.authoringCapabilities());
    }

    private static boolean sameNodePublication(CachedPublication first, CachedPublication second) {
        return first.serverId().equals(second.serverId())
            && first.key().equals(second.key())
            && first.publication().equals(second.publication())
            && first.hydrationProjection().equals(second.hydrationProjection())
            && first.byteValue().equals(second.byteValue());
    }

    private static Map<String, Map<String, CachedPublication>> encodedSnapshots(
        Map<String, Map<String, CachedPublication>> values) {
        Map<String, Map<String, CachedPublication>> encoded = new LinkedHashMap<>();
        values.forEach((server, snapshots) -> {
            Map<String, CachedPublication> entries = new LinkedHashMap<>();
            snapshots.forEach((key, value) -> entries.put(key, value.encoded()));
            encoded.put(server, Map.copyOf(entries));
        });
        return Map.copyOf(encoded);
    }

    private static Map<String, Map<String, CachedPublication>> immutableSnapshots(Map<String, Map<String, CachedPublication>> values) {
        Map<String, Map<String, CachedPublication>> copy = new LinkedHashMap<>();
        values.forEach((server, snapshots) -> copy.put(server, Map.copyOf(snapshots)));
        return Map.copyOf(copy);
    }

    private static JsonValue.JsonObject object(JsonValue value, String name) {
        if (!(value instanceof JsonValue.JsonObject object)) {
            throw new IllegalArgumentException(name + " must be an object");
        }
        return object;
    }

    private static void requireFields(JsonValue.JsonObject object, Set<String> required, String... optional) {
        Set<String> optionalFields = Set.of(optional);
        if (!object.fields().keySet().containsAll(required)
            || object.fields().keySet().stream().anyMatch(field -> !required.contains(field) && !optionalFields.contains(field))) {
            throw new IllegalArgumentException("Catalog publication cache fields are invalid");
        }
    }

    private static long integer(JsonValue value, String name) {
        if (!(value instanceof JsonValue.JsonNumber number) || number.value().scale() != 0) {
            throw new IllegalArgumentException(name + " must be an integer");
        }
        try {
            return number.value().longValueExact();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException(name + " is out of range", exception);
        }
    }

    private static List<String> stringList(JsonValue value, String name) {
        if (!(value instanceof JsonValue.JsonArray array)) {
            throw new IllegalArgumentException(name + " must be an array");
        }
        List<String> values = new ArrayList<>(array.values().size());
        for (JsonValue member : array.values()) {
            if (!(member instanceof JsonValue.JsonString text) || text.value().isBlank()
                || !text.value().equals(text.value().strip())) {
                throw new IllegalArgumentException(name + " contains an invalid value");
            }
            values.add(text.value());
        }
        List<String> canonical = canonicalCapabilities(values);
        if (!canonical.equals(values)) {
            throw new IllegalArgumentException(name + " must be canonical");
        }
        return canonical;
    }

    public static final class CachedPublication {
        private final ServerId serverId;
        private final CatalogCacheKey key;
        private final CatalogCachePublication publication;
        private final CatalogCachePublication hydrationProjection;
        private final CatalogPublicationBytes canonicalBytes;
        private final CatalogAuthoringPublication authoringPublication;
        private final List<String> authoringCapabilities;
        private final long revision;
        private final CatalogPublicationBytes encodedEntry;
        private final boolean admitted;
        private WeakReference<CachedPublication> resident = new WeakReference<>(null);
        private CachedPublication encoded;

        public CachedPublication(ServerId serverId, CatalogCacheKey key, CatalogCachePublication publication,
                                 CatalogCachePublication hydrationProjection, byte[] canonicalBytes) {
            this(serverId, key, publication, hydrationProjection, canonicalBytes, null, List.of());
        }

        public CachedPublication(ServerId serverId, CatalogCacheKey key, CatalogCachePublication publication,
                                 CatalogCachePublication hydrationProjection, byte[] canonicalBytes,
                                 CatalogAuthoringPublication authoringPublication, List<String> authoringCapabilities) {
            this(serverId, key, publication, hydrationProjection, new CatalogPublicationBytes(canonicalBytes),
                authoringPublication, authoringCapabilities);
        }

        private CachedPublication(ServerId serverId, CatalogCacheKey key, CatalogCachePublication publication,
                                  CatalogCachePublication hydrationProjection, CatalogPublicationBytes canonicalBytes,
                                  CatalogAuthoringPublication authoringPublication, List<String> authoringCapabilities) {
            this(serverId, key, publication, hydrationProjection, canonicalBytes, authoringPublication, authoringCapabilities, false);
        }

        private CachedPublication(ServerId serverId, CatalogCacheKey key, CatalogCachePublication publication,
                                  CatalogCachePublication hydrationProjection, CatalogPublicationBytes canonicalBytes,
                                  CatalogAuthoringPublication authoringPublication, List<String> authoringCapabilities,
                                  boolean admitted) {
            this.admitted = admitted;
            this.serverId = Objects.requireNonNull(serverId, "Server ID is required");
            this.key = Objects.requireNonNull(key, "Catalog cache key is required");
            this.publication = Objects.requireNonNull(publication, "Catalog publication is required");
            this.hydrationProjection = Objects.requireNonNull(hydrationProjection, "Catalog hydration projection is required");
            if (publication.authoringPublication() != null || hydrationProjection.authoringPublication() != null) {
                throw new IllegalArgumentException("Catalog publication cache accepts node publication only");
            }
            this.canonicalBytes = Objects.requireNonNull(canonicalBytes, "Catalog publication bytes are required");
            this.authoringCapabilities = canonicalCapabilities(authoringCapabilities);
            this.authoringPublication = authoringPublication;
            if (authoringPublication == null && !this.authoringCapabilities.isEmpty()) {
                throw new IllegalArgumentException("Catalog authoring capabilities require a publication");
            }
            if (authoringPublication != null && (!key.hasCatalogBinding()
                || !key.catalogBinding().equals(authoringPublication.binding())
                || !key.projectionVersion().equals(authoringPublication.projectionVersion()))) {
                throw new IllegalArgumentException("Catalog authoring publication does not match its cache key");
            }
            revision = publication.revision();
            encodedEntry = null;
        }

        private CachedPublication(ServerId serverId, CatalogCacheKey key, long revision, CatalogPublicationBytes encodedEntry, CatalogPublicationBytes canonicalBytes) {
            this.serverId = serverId;
            this.key = key;
            this.revision = revision;
            this.encodedEntry = encodedEntry;
            admitted = false;
            publication = null;
            hydrationProjection = null;
            this.canonicalBytes = canonicalBytes;
            authoringPublication = null;
            authoringCapabilities = null;
        }

        public ServerId serverId() {
            return serverId;
        }

        public CatalogCacheKey key() {
            return key;
        }

        long revision() {
            return revision;
        }

        public CatalogCachePublication publication() {
            return resolve().publication;
        }

        public CatalogCachePublication hydrationProjection() {
            return resolve().hydrationProjection;
        }

        public byte[] canonicalBytes() {
            return resolve().canonicalBytes.copy();
        }

        public CatalogAuthoringPublication authoringPublication() {
            return resolve().authoringPublication;
        }

        public List<String> authoringCapabilities() {
            return resolve().authoringCapabilities;
        }

        private synchronized void remember(CachedPublication value) {
            resident = new WeakReference<>(value);
        }

        private synchronized void clearResident() {
            resident.clear();
        }

        private synchronized CachedPublication resolve() {
            if (encodedEntry == null) {
                return this;
            }
            CachedPublication value = resident.get();
            if (value == null) {
                value = decodeSnapshot(serverId, key, encodedEntry.copy());
                if (revision != value.revision()) {
                    throw new IllegalArgumentException("Catalog publication cache revision mismatch");
                }
                if (!canonicalBytes.equals(value.canonicalBytes)) throw new IllegalArgumentException("Catalog publication cache bytes mismatch");
                value = new CachedPublication(serverId, key, value.publication, value.hydrationProjection, canonicalBytes,
                    value.authoringPublication, value.authoringCapabilities, value.admitted);
                value.encoded = this;
                resident = new WeakReference<>(value);
            }
            return value;
        }

        private synchronized CachedPublication encoded() {
            if (encodedEntry != null) {
                return this;
            }
            if (encoded == null) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                output.write('{');
                if (authoringPublication != null) {
                    append(output, "\"authoring\":".getBytes(StandardCharsets.UTF_8));
                    append(output, JsonValue.fromJava(Map.of("publication", authoringCodec.encode(authoringPublication),
                        "capabilities", authoringCapabilities)).canonicalBytes(CanonicalLimits.catalog()));
                    output.write(',');
                }
                append(output, "\"projection\":".getBytes(StandardCharsets.UTF_8));
                if (publication.kind() == CatalogCachePublication.Kind.FULL && publication.equals(hydrationProjection)) {
                    append(output, "\"publication\"".getBytes(StandardCharsets.UTF_8));
                } else {
                    append(output, codec.encodeBytes(hydrationProjection));
                }
                append(output, ",\"publication\":".getBytes(StandardCharsets.UTF_8));
                CatalogPublicationBytes publicationBytes = admitted ? canonicalBytes : new CatalogPublicationBytes(codec.encodeBytes(publication));
                if (publicationBytes.length() >= MAX_CACHE_BYTES - output.size()) throw new IllegalArgumentException("Catalog publication cache exceeds its retention limit");
                encoded = new CachedPublication(serverId, key, revision, publicationBytes.surround(output.toByteArray(), new byte[]{'}'}), publicationBytes);
                encoded.resident = new WeakReference<>(this);
            }
            return encoded;
        }

        CatalogPublicationBytes byteValue() {
            return resolve().canonicalBytes;
        }

        int canonicalLength() {
            return resolve().canonicalBytes.length();
        }

        int canonicalByteLength() {
            return canonicalLength();
        }

        boolean matches(ReSyncCatalogPublicationProjection.Snapshot snapshot,
                        ReSyncCatalogAuthoringProjection.Snapshot authoring, List<String> capabilities) {
            CachedPublication value = resolve();
            if (snapshot == null || !key.equals(snapshot.publication().key())
                || revision != snapshot.publication().revision()
                || !value.publication.equals(snapshot.publication())
                || !value.hydrationProjection.equals(snapshot.hydrationPublication())
                || !snapshot.byteValue().equals(value.canonicalBytes)) {
                return false;
            }
            return authoring == null
                ? value.authoringPublication == null
                : authoring.key().equals(key) && authoring.revision() == revision
                    && authoring.publication().equals(value.authoringPublication)
                    && value.authoringCapabilities.equals(canonicalCapabilities(capabilities));
        }

        @Override
        public boolean equals(Object object) {
            return this == object || object instanceof CachedPublication other && sameCachedPublication(this, other);
        }

        @Override
        public int hashCode() {
            CachedPublication value = resolve();
            int result = Objects.hash(serverId, key, value.publication, value.hydrationProjection,
                value.authoringPublication, value.authoringCapabilities);
            return 31 * result + value.canonicalBytes.hashCode();
        }
    }

    private record AttachmentState(int count, long generation) {
    }

    static final class Attachment implements AutoCloseable {
        private ReSyncCatalogPublicationCache owner;
        private final String server;

        private Attachment(ReSyncCatalogPublicationCache owner, String server) {
            this.owner = owner;
            this.server = server;
        }

        @Override
        public void close() {
            ReSyncCatalogPublicationCache current;
            synchronized (this) {
                current = owner;
                owner = null;
            }
            if (current != null) {
                current.release(server);
            }
        }
    }

    public record State(Map<String, Map<String, CachedPublication>> snapshots) {
        public State {
            Objects.requireNonNull(snapshots, "Catalog publication cache snapshots are required");
            Map<String, Map<String, CachedPublication>> copy = new LinkedHashMap<>();
            snapshots.forEach((server, values) -> copy.put(Objects.requireNonNull(server, "Catalog cache server is required"),
                Map.copyOf(Objects.requireNonNull(values, "Catalog cache server snapshots are required"))));
            snapshots = Map.copyOf(copy);
        }

        @Override
        public Map<String, Map<String, CachedPublication>> snapshots() {
            return snapshots;
        }
    }

    public record Persistence(CatalogCacheKey key, long revision, Status status, String diagnostic) {
        public Persistence {
            key = Objects.requireNonNull(key, "Catalog cache key is required");
            if (revision < 0) {
                throw new IllegalArgumentException("Catalog publication revision cannot be negative");
            }
            status = Objects.requireNonNull(status, "Catalog cache persistence status is required");
            diagnostic = diagnostic == null ? "" : diagnostic;
            if (status == Status.STORED && !diagnostic.isEmpty()) {
                throw new IllegalArgumentException("Stored catalog cache persistence cannot carry a diagnostic");
            }
            if (status == Status.REJECTED && diagnostic.isBlank()) {
                throw new IllegalArgumentException("Rejected catalog cache persistence must carry a diagnostic");
            }
        }

        public static Persistence stored(CatalogCacheKey key, long revision) {
            return new Persistence(key, revision, Status.STORED, "");
        }

        public static Persistence rejected(CatalogCacheKey key, long revision, String diagnostic) {
            return new Persistence(key, revision, Status.REJECTED, diagnostic);
        }

        public boolean stored() {
            return status == Status.STORED;
        }

        public enum Status {
            STORED,
            REJECTED
        }
    }

    record CacheMetrics(long exactReplayStores, long validatedStores, long durableWrites) {
    }

    private record SnapshotIdentity(String server, String key, CachedPublication publication) {
    }

    private record PreparedReplacement(Map<String, Map<String, CachedPublication>> snapshots, byte[] encoded) {
    }

    private record PendingStore(CatalogCacheKey key, long revision, BooleanSupplier transaction,
                                Async<Persistence> completion, long loadGeneration, long storageGeneration) {
        private PendingStore {
            key = Objects.requireNonNull(key, "Catalog cache key is required");
            if (revision < 0) {
                throw new IllegalArgumentException("Catalog publication revision cannot be negative");
            }
            transaction = Objects.requireNonNull(transaction, "Catalog cache persistence transaction is required");
            completion = Objects.requireNonNull(completion, "Catalog cache persistence completion is required");
        }
    }

    private record ResidentPublication(CachedPublication encoded, CachedPublication decoded) {
    }

    private static final class MutationState {
        private long generation = Long.MIN_VALUE;
        private final Object admission = new Object();
        private Map<UUID, RetainedMutation> values;
        private Object stamp;
        private Set<String> bodies = Set.of();
        private Map<UUID, EncodedMutation> entries = Map.of();
        private int readVersion;
        private int pending;
        private Async<Void> tail = Async.completed(null);
    }

    private static final class StoreState {
        private final int maxSnapshots;
        private final MutationState mutations = new MutationState();
        private final Map<ReSyncCatalogPublicationCache, Boolean> owners = new WeakHashMap<>();
        private final Map<CatalogCacheKey, ResidentPublication> residents = new LinkedHashMap<>();
        private ResidentPublication unscoped;
        private Map<String, Map<String, CachedPublication>> snapshots;
        private Map<String, Map<String, WeakReference<CachedPublication>>> durableSnapshots;

        private StoreState(int maxSnapshots) {
            if (maxSnapshots < 1) {
                throw new IllegalArgumentException("Maximum catalog publication snapshots must be positive");
            }
            this.maxSnapshots = maxSnapshots;
        }

        private int maxSnapshots() {
            return maxSnapshots;
        }

        private MutationState mutations() {
            return mutations;
        }
    }
}

final class CatalogPublicationBytes {
    private final byte[][] parts;
    private final int length;
    private volatile boolean hashed;
    private int hash;

    CatalogPublicationBytes(byte[] value) {
        parts = new byte[][]{Objects.requireNonNull(value, "Catalog publication bytes are required").clone()};
        length = value.length;
    }

    private CatalogPublicationBytes(byte[] before, CatalogPublicationBytes value, byte[] after) {
        parts = new byte[value.parts.length + 2][];
        parts[0] = before.clone();
        System.arraycopy(value.parts, 0, parts, 1, value.parts.length);
        parts[parts.length - 1] = after.clone();
        length = Math.addExact(Math.addExact(before.length, value.length), after.length);
    }

    CatalogPublicationBytes surround(byte[] before, byte[] after) {
        return new CatalogPublicationBytes(before, this, after);
    }

    byte[] copy() {
        byte[] copy = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, copy, offset, part.length);
            offset += part.length;
        }
        return copy;
    }

    int length() {
        return length;
    }

    void appendTo(ByteArrayOutputStream output) {
        for (byte[] part : parts) output.write(part, 0, part.length);
    }

    boolean matches(byte[] bytes) {
        if (bytes == null || length != bytes.length) return false;
        if (parts.length == 1) return Arrays.equals(parts[0], bytes);
        int offset = 0;
        for (byte[] part : parts) {
            for (byte element : part) if (element != bytes[offset++]) return false;
        }
        return true;
    }

    @Override
    public boolean equals(Object object) {
        if (this == object) return true;
        if (!(object instanceof CatalogPublicationBytes other) || length != other.length) return false;
        int left = 0;
        int right = 0;
        int leftOffset = 0;
        int rightOffset = 0;
        while (left < parts.length && right < other.parts.length) {
            byte[] a = parts[left];
            byte[] b = other.parts[right];
            int count = Math.min(a.length - leftOffset, b.length - rightOffset);
            if (a != b || leftOffset != rightOffset) {
                for (int index = 0; index < count; index++) if (a[leftOffset + index] != b[rightOffset + index]) return false;
            }
            leftOffset += count;
            rightOffset += count;
            if (leftOffset == a.length) { left++; leftOffset = 0; }
            if (rightOffset == b.length) { right++; rightOffset = 0; }
        }
        return true;
    }

    @Override
    public int hashCode() {
        if (hashed) return hash;
        int result = 1;
        for (byte[] part : parts) for (byte value : part) result = 31 * result + value;
        hash = result;
        hashed = true;
        return result;
    }
}
