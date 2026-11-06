package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.flow.data.FlowDataType;
import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.resync.contract.canonical.CanonicalHash;
import restudio.resync.contract.cache.CatalogProjectionVersion;
import restudio.resync.flow.cache.CatalogAuthoringPublication;
import restudio.resync.flow.cache.CatalogAuthoringPublicationCodec;
import restudio.resync.flow.cache.CatalogCacheKey;
import restudio.resync.flow.cache.CatalogCachePublication;
import restudio.resync.flow.cache.CatalogCachePublicationCodec;
import restudio.resync.flow.identity.CatalogBinding;
import restudio.resync.flow.identity.CapabilityId;
import restudio.resync.flow.identity.ContentHash;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.InspectorFieldId;
import restudio.resync.flow.identity.ServerId;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

public final class ReSyncCatalogAuthoringProjection {
    public static final String NON_CANONICAL_SERVER_ID = "CATALOG_AUTHORING_SERVER_ID_NON_CANONICAL";
    public static final String BINDING_MISMATCH = "CATALOG_AUTHORING_BINDING_MISMATCH";
    public static final String NON_CANONICAL = "CATALOG_AUTHORING_NON_CANONICAL";
    public static final String PROJECTION_VERSION_MISMATCH = "CATALOG_AUTHORING_PROJECTION_VERSION_MISMATCH";

    private static final CatalogProjectionVersion PROJECTION_VERSION = CatalogProjectionVersion.current();
    private static final CatalogAuthoringPublicationCodec CODEC = new CatalogAuthoringPublicationCodec();

    private final ServerId expectedServerId;
    private final String identityDiagnostic;
    private final BrowserSafeState.ReferenceValue<Snapshot> active = new BrowserSafeState.ReferenceValue<>();
    private final Map<ContractRef<InspectorFieldId>, Optional<AdvertisedOptionSourceResolver.Resolved>> optionSources = new HashMap<>();
    private CatalogCacheKey optionKey;
    private long optionRevision;
    private ContentHash optionChecksum;

    public ReSyncCatalogAuthoringProjection(ServerId expectedServerId) {
        this(Objects.requireNonNull(expectedServerId, "Expected server ID is required"), null);
    }

    private ReSyncCatalogAuthoringProjection(ServerId expectedServerId, String identityDiagnostic) {
        this.expectedServerId = expectedServerId;
        this.identityDiagnostic = identityDiagnostic;
    }

    public static ReSyncCatalogAuthoringProjection forConfiguredServerId(String configuredServerId) {
        try {
            if (configuredServerId == null || configuredServerId.isBlank()) {
                throw new IllegalArgumentException("Configured server ID is blank");
            }
            ServerId expectedServerId = ServerId.parseCanonicalText(configuredServerId);
            if (!expectedServerId.canonicalText().equals(configuredServerId)) {
                throw new IllegalArgumentException("Configured server ID is not canonical");
            }
            return new ReSyncCatalogAuthoringProjection(expectedServerId, null);
        } catch (RuntimeException exception) {
            return new ReSyncCatalogAuthoringProjection(null, NON_CANONICAL_SERVER_ID);
        }
    }

    public synchronized Optional<ServerId> expectedServerId() {
        return Optional.ofNullable(expectedServerId);
    }

    public synchronized Optional<String> identityDiagnostic() {
        return Optional.ofNullable(identityDiagnostic);
    }

    public synchronized Optional<Snapshot> active() {
        return Optional.ofNullable(active.get());
    }

    synchronized Optional<AdvertisedOptionSourceResolver.Resolved> optionSource(Snapshot snapshot,
                                                                               ContractRef<InspectorFieldId> reference) {
        Snapshot current = active.get();
        if (current == null || snapshot == null || reference == null || !current.key().equals(snapshot.key())
            || current.revision() != snapshot.revision() || !current.checksum().equals(snapshot.checksum())) {
            return Optional.empty();
        }
        if (!current.key().equals(optionKey) || current.revision() != optionRevision
            || !current.checksum().equals(optionChecksum)) {
            optionSources.clear();
            optionKey = current.key();
            optionRevision = current.revision();
            optionChecksum = current.checksum();
        }
        return optionSources.computeIfAbsent(reference,
            source -> AdvertisedOptionSourceResolver.resolve(current.publication(), source));
    }

    public synchronized Optional<CatalogAuthoringPublication> activePublication() {
        return active().map(Snapshot::publication);
    }

    public synchronized Optional<CatalogAuthoringPublication> activeAuthoringPublication() {
        return activePublication();
    }

    public synchronized Optional<ContentHash> activeChecksum() {
        return active().map(Snapshot::checksum);
    }

    public synchronized Optional<ContentHash> activeAuthoringPublicationChecksum() {
        return activeChecksum();
    }

    public synchronized Optional<Prepared> prepare(CatalogCacheKey key, long revision,
                                                    CatalogAuthoringPublication publication,
                                                    byte[] canonicalBytes) {
        return prepare(key, revision, publication, canonicalBytes, false);
    }

    synchronized Optional<Prepared> prepareValidated(CatalogCachePublicationCodec.ValidatedPublication validated) {
        Objects.requireNonNull(validated, "Validated catalog publication is required");
        CatalogCachePublication publication = validated.publication();
        CatalogAuthoringPublication authoring = Objects.requireNonNull(publication.authoringPublication(),
            "Validated catalog authoring publication is required");
        return prepare(publication.key(), publication.revision(), authoring,
            Objects.requireNonNull(validated.authoringCanonicalBytes(), "Validated authoring bytes are required"), true);
    }

    synchronized Optional<Prepared> prepareWorkerValidated(CatalogCacheKey key, long revision,
                                                            CatalogAuthoringPublication publication,
                                                            byte[] canonicalBytes) {
        return prepare(key, revision, publication, canonicalBytes, true);
    }

    private Optional<Prepared> prepare(CatalogCacheKey key, long revision,
                                       CatalogAuthoringPublication publication,
                                       byte[] canonicalBytes, boolean validated) {
        Snapshot previous = active.get();
        if (previous != null && key != null && key.equals(previous.key()) && revision == previous.revision()) {
            return previous.canonicalBytesEqual(canonicalBytes) && previous.publication().equals(publication)
                ? Optional.of(new Prepared(previous, previous)) : Optional.empty();
        }
        Snapshot candidate = validate(key, revision, publication, canonicalBytes, validated);
        if (candidate == null) {
            return Optional.empty();
        }
        if (previous != null) {
            if (key.equals(previous.key())) {
                if (revision < previous.revision()) {
                    return Optional.empty();
                }
                if (revision == previous.revision()) {
                    if (sameSnapshot(candidate, previous)) {
                        return Optional.of(new Prepared(previous, previous));
                    }
                    return Optional.empty();
                }
            } else if (!sameAuthority(previous.key(), key)
                || key.catalogGeneration() <= previous.key().catalogGeneration()) {
                return Optional.empty();
            }
        }
        return Optional.of(new Prepared(previous, candidate));
    }

    public synchronized boolean apply(CatalogCacheKey key, long revision,
                                       CatalogAuthoringPublication publication,
                                       byte[] canonicalBytes) {
        Optional<Prepared> prepared = prepare(key, revision, publication, canonicalBytes);
        if (prepared.isEmpty()) {
            return false;
        }
        return commit(prepared.orElseThrow());
    }

    public synchronized boolean commit(Prepared prepared) {
        Objects.requireNonNull(prepared, "Prepared authoring projection is required");
        if (active.get() != prepared.previous()) {
            return false;
        }
        Snapshot candidate = prepared.candidate();
        if (candidate == prepared.previous()) {
            return true;
        }
        if (validate(candidate.key(), candidate.revision(), candidate.publication(), candidate.canonicalBytes()) == null
            || !acceptsTransition(prepared.previous(), candidate)) {
            return false;
        }
        active.set(candidate);
        return true;
    }

    synchronized boolean commitPrepared(Prepared prepared) {
        Objects.requireNonNull(prepared, "Prepared authoring projection is required");
        if (active.get() != prepared.previous()) {
            return false;
        }
        active.set(prepared.candidate());
        return true;
    }

    synchronized void restorePrepared(Snapshot snapshot) {
        active.set(snapshot);
    }

    public synchronized void restore(Snapshot snapshot) {
        if (snapshot == null) {
            clear();
            return;
        }
        if (validate(snapshot.key(), snapshot.revision(), snapshot.publication(), snapshot.canonicalBytes()) == null) {
            throw new IllegalArgumentException("Catalog authoring snapshot is invalid");
        }
        active.set(snapshot);
    }

    public synchronized void clear() {
        active.set(null);
        optionSources.clear();
        optionKey = null;
        optionChecksum = null;
    }

    public static ContentHash checksum(byte[] canonicalBytes) {
        Objects.requireNonNull(canonicalBytes, "Catalog authoring bytes are required");
        CatalogAuthoringPublication publication = CODEC.decodeBytes(canonicalBytes);
        if (!Arrays.equals(canonicalBytes, CODEC.encodeBytes(publication))) {
            throw new IllegalArgumentException("Catalog authoring bytes are not canonical");
        }
        return CatalogCachePublicationCodec.authoringPublicationChecksum(publication);
    }

    private Snapshot validate(CatalogCacheKey key, long revision,
                              CatalogAuthoringPublication publication, byte[] canonicalBytes) {
        return validate(key, revision, publication, canonicalBytes, false);
    }

    private Snapshot validate(CatalogCacheKey key, long revision,
                              CatalogAuthoringPublication publication, byte[] canonicalBytes, boolean validated) {
        if (key == null || publication == null || canonicalBytes == null || canonicalBytes.length == 0
            || expectedServerId == null || !expectedServerId.equals(key.serverId())
            || !key.hasCatalogBinding() || revision < 0L
            || !PROJECTION_VERSION.equals(key.projectionVersion())
            || !PROJECTION_VERSION.equals(publication.projectionVersion())
            || !CatalogAuthoringPublication.supportsProjectionVersion(publication.projectionVersion())) {
            return null;
        }
        CatalogBinding binding = publication.binding();
        if (binding == null || !binding.equals(key.catalogBinding())) {
            return null;
        }
        try {
            if (!validated) {
                CatalogAuthoringPublication decoded = CODEC.decodeBytes(canonicalBytes);
                if (!publication.equals(decoded) || !Arrays.equals(canonicalBytes, CODEC.encodeBytes(decoded))) {
                    return null;
                }
            }
            ContentHash checksum = new ContentHash(CanonicalHash.sha256(
                CatalogCachePublicationCodec.AUTHORING_PUBLICATION_HASH_DOMAIN, canonicalBytes));
            if (!checksum.equals(CatalogCachePublicationCodec.authoringPublicationChecksum(publication))) return null;
            return new Snapshot(key, revision, publication, canonicalBytes, checksum, true);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static boolean sameAuthority(CatalogCacheKey first, CatalogCacheKey second) {
        return first.serverId().equals(second.serverId())
            && first.projectionVersion().equals(second.projectionVersion());
    }

    private static boolean sameSnapshot(Snapshot first, Snapshot second) {
        return first.key().equals(second.key())
            && first.revision() == second.revision()
            && first.publication().equals(second.publication())
            && first.checksum().equals(second.checksum())
            && Arrays.equals(first.canonicalBytes(), second.canonicalBytes());
    }

    private static boolean acceptsTransition(Snapshot previous, Snapshot candidate) {
        if (previous == null) {
            return true;
        }
        if (candidate.key().equals(previous.key())) {
            return candidate.revision() > previous.revision()
                || candidate.revision() == previous.revision() && sameSnapshot(candidate, previous);
        }
        return sameAuthority(previous.key(), candidate.key())
            && candidate.key().catalogGeneration() > previous.key().catalogGeneration();
    }

    public record Prepared(Snapshot previous, Snapshot candidate) {
        public Prepared {
            Objects.requireNonNull(candidate, "Prepared authoring candidate is required");
        }
    }

    public static final class Snapshot {
        private final CatalogCacheKey key;
        private final long revision;
        private final CatalogAuthoringPublication publication;
        private final byte[] canonicalBytes;
        private final ContentHash checksum;
        private final boolean validatedWitness;
        private List<FlowDataType> valueTypes;
        private Set<ContractRef<CapabilityId>> editableCapabilities;
        private Set<String> resourceCapabilities;

        public Snapshot(CatalogCacheKey key, long revision, CatalogAuthoringPublication publication,
                        byte[] canonicalBytes, ContentHash checksum) {
            this(key, revision, publication, canonicalBytes, checksum, false);
        }

        private Snapshot(CatalogCacheKey key, long revision, CatalogAuthoringPublication publication,
                         byte[] canonicalBytes, ContentHash checksum, boolean validated) {
            this.key = Objects.requireNonNull(key, "Catalog authoring cache key is required");
            this.revision = revision;
            this.publication = Objects.requireNonNull(publication, "Catalog authoring publication is required");
            this.canonicalBytes = Objects.requireNonNull(canonicalBytes, "Catalog authoring bytes are required").clone();
            if (this.canonicalBytes.length == 0) {
                throw new IllegalArgumentException("Catalog authoring bytes cannot be empty");
            }
            this.checksum = Objects.requireNonNull(checksum, "Catalog authoring checksum is required");
            if (!validated && !checksum.equals(ReSyncCatalogAuthoringProjection.checksum(this.canonicalBytes))) {
                throw new IllegalArgumentException("Catalog authoring checksum does not match bytes");
            }
            this.validatedWitness = validated;
        }

        boolean validatedWitness() {
            return validatedWitness;
        }

        public CatalogCacheKey key() {
            return key;
        }

        public long revision() {
            return revision;
        }

        public CatalogAuthoringPublication publication() {
            return publication;
        }

        public byte[] canonicalBytes() {
            return canonicalBytes.clone();
        }

        public ContentHash checksum() {
            return checksum;
        }

        synchronized List<FlowDataType> valueTypes() {
            if (valueTypes == null) {
                valueTypes = ReSyncValueTypeCatalog.project(publication);
            }
            return valueTypes;
        }

        synchronized Set<ContractRef<CapabilityId>> editableCapabilities() {
            if (editableCapabilities == null) {
                Set<ContractRef<CapabilityId>> supported = new LinkedHashSet<>();
                for (CatalogAuthoringPublication.Entry entry : publication.capabilities()) {
                    if (entry != null && entry.editable()) supported.add(entry.reference());
                }
                editableCapabilities = Set.copyOf(supported);
            }
            return editableCapabilities;
        }

        synchronized Set<String> resourceCapabilities() {
            if (resourceCapabilities == null) {
                Set<String> supported = new LinkedHashSet<>(ReSyncProtocolEnvelopeProjection.genericResourceCapabilities(
                    ReSyncProtocolContract.FLOW_CONTRACT.clientCapabilities()));
                Set<ContractRef<CapabilityId>> advertised = new LinkedHashSet<>(editableCapabilities());
                advertised.addAll(publication.advertisedEditCapabilities());
                for (ContractRef<CapabilityId> capability : advertised) {
                    supported.add(capability.canonicalText());
                    if ("restudio.resync".equals(capability.owner().canonicalText())) supported.add(capability.id().value());
                }
                resourceCapabilities = Set.copyOf(supported);
            }
            return resourceCapabilities;
        }

        public boolean canonicalBytesEqual(byte[] bytes) {
            return Arrays.equals(canonicalBytes, bytes);
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) {
                return true;
            }
            if (!(object instanceof Snapshot other)) {
                return false;
            }
            return key.equals(other.key)
                && revision == other.revision
                && publication.equals(other.publication)
                && Arrays.equals(canonicalBytes, other.canonicalBytes)
                && checksum.equals(other.checksum);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(key, revision, publication, checksum);
            return 31 * result + Arrays.hashCode(canonicalBytes);
        }
    }
}
