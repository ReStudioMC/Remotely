package redxax.oxy.remotely.agent.catalog;

import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.transport.AgentControls;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class AgentDirectory implements AutoCloseable {
    public enum Status { AVAILABLE, CLI_FOUND, ADAPTER_REQUIRED, RUNTIME_MISSING, UNAVAILABLE }
    public enum Operation { DISCOVER, INSTALL, CONNECT }
    public enum DistributionKind { ARCHIVE, NPX, UVX }

    public record HostAvailability(boolean available, String reason) {
        public HostAvailability {
            reason = Objects.requireNonNull(reason, "reason");
            if (!available && reason.isBlank()) throw new IllegalArgumentException("Unavailable Host Needs A Reason");
        }
        public static HostAvailability ready() { return new HostAvailability(true, ""); }
        public static HostAvailability unavailable(String reason) { return new HostAvailability(false, reason); }
    }

    public record CandidateKey(String providerId, String id) {
        public CandidateKey {
            requireId(providerId, "Provider ID");
            requireId(id, "Candidate ID");
        }
    }

    public record Distribution(String id, DistributionKind kind, String platform, String executable, List<String> arguments,
                               String archiveUrl, String sha256, Map<String, String> environment) {
        public Distribution {
            requireId(id, "Distribution ID");
            Objects.requireNonNull(kind, "kind");
            requireText(platform, "Distribution Platform", 128);
            executable = Objects.requireNonNull(executable, "executable");
            arguments = List.copyOf(arguments);
            archiveUrl = Objects.requireNonNull(archiveUrl, "archiveUrl");
            sha256 = Objects.requireNonNull(sha256, "sha256");
            environment = AgentDirectory.environment(environment);
            if (executable.length() > 4096 || executable.indexOf('\0') >= 0 || arguments.size() > 64
                    || arguments.stream().anyMatch(value -> value.length() > 4096 || value.indexOf('\0') >= 0)
                    || AgentLaunch.argumentsJson(arguments).length() > 16384) throw new IllegalArgumentException("Distribution Command Exceeds Its Limits");
            if (!archiveUrl.isEmpty() && (!archiveUrl.startsWith("https://") || archiveUrl.length() > 4096 || archiveUrl.contains("@"))) {
                throw new IllegalArgumentException("Distribution Archive Must Use HTTPS Without Credentials");
            }
            if (!sha256.isEmpty() && !sha256.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("Distribution Digest Is Invalid");
        }
    }

    public record Candidate(CandidateKey key, String agentId, String title, Status status, String detail, AgentLaunch launch,
                            List<Distribution> distributions, Map<String, String> facts) {
        public Candidate {
            Objects.requireNonNull(key, "key");
            requireText(agentId, "Agent ID", 512);
            requireText(title, "Agent Title", 128);
            Objects.requireNonNull(status, "status");
            detail = Objects.requireNonNull(detail, "detail");
            if (detail.length() > 4096) throw new IllegalArgumentException("Agent Detail Exceeds Its Limit");
            launch = Objects.requireNonNull(launch, "launch");
            distributions = List.copyOf(distributions);
            facts = Map.copyOf(facts);
            if (distributions.size() > 32 || distributions.stream().map(Distribution::id).distinct().count() != distributions.size() || facts.size() > 32) {
                throw new IllegalArgumentException("Agent Candidate Exceeds Its Limits");
            }
            facts.forEach((name, value) -> {
                requireText(name, "Fact Name", 128);
                requireText(value, "Fact Value", 4096);
            });
            if (status == Status.AVAILABLE && !launch.configured()) throw new IllegalArgumentException("Available Agent Needs An ACP Launch");
        }
    }

    public record SourceSnapshot(String providerId, String revision, List<Candidate> candidates) {
        public SourceSnapshot {
            requireId(providerId, "Provider ID");
            requireText(revision, "Source Revision", 256);
            candidates = List.copyOf(candidates);
            if (candidates.size() > 2048 || candidates.stream().anyMatch(value -> !value.key().providerId().equals(providerId))
                    || candidates.stream().map(Candidate::key).distinct().count() != candidates.size()) {
                throw new IllegalArgumentException("Source Candidates Must Have Unique Matching Identities");
            }
        }
    }

    public interface Provider {
        String id();
        HostAvailability availability();
        Async<SourceSnapshot> refresh();
    }

    public record Stored(String revision, String selectedProfileId, List<AgentProfile> profiles, List<String> diagnostics) {
        public Stored {
            requireText(revision, "Profile Store Revision", 128);
            selectedProfileId = Objects.requireNonNull(selectedProfileId, "selectedProfileId");
            profiles = List.copyOf(profiles);
            diagnostics = List.copyOf(diagnostics);
            if (profiles.size() > 64 || profiles.stream().map(AgentProfile::id).distinct().count() != profiles.size()) {
                throw new IllegalArgumentException("Profiles Must Have Unique IDs And At Most 64 Entries");
            }
            if (!selectedProfileId.isEmpty() && !profiles.stream().map(AgentProfile::id).toList().contains(selectedProfileId)) {
                throw new IllegalArgumentException("Selected Profile Is Missing");
            }
        }
    }

    public record Preference(String id, String schema, String value) {
        public Preference {
            requireText(id, "Agent Choice ID", 128);
            requireText(schema, "Agent Choice Schema", 32768);
            requireText(value, "Agent Choice Value", 2048);
        }
    }

    public interface Store {
        Async<Stored> load();
        default Async<Stored> reload() { return load(); }
        Async<Stored> save(String expectedRevision, Stored next);
        default Map<String, Preference> preferences(AgentProfile profile) { return Map.of(); }
        default AgentControls.View cachedControls(AgentProfile profile) { return null; }
        default Async<Void> rememberControls(AgentProfile profile, AgentControls.View view) { return Async.completed(null); }
        default AgentSession.SendMode sendMode() { return AgentSession.SendMode.STEER; }
        default Async<Void> rememberSendMode(AgentSession.SendMode mode) {
            return Async.failed(new UnsupportedOperationException("Saved Send Mode Is Unavailable"));
        }
        default Async<Void> remember(AgentProfile profile, Preference preference) {
            return Async.failed(new UnsupportedOperationException("Saved Agent Choices Are Unavailable"));
        }
    }

    public interface Publication {
        void publish(Stored previous, Stored next, Runnable expose);
    }

    public record InstallReview(CandidateKey candidate, String sourceRevision, Distribution distribution, Distribution sourceDistribution, boolean unreviewedApproved) {
        public InstallReview {
            Objects.requireNonNull(candidate, "candidate");
            requireText(sourceRevision, "Source Revision", 256);
            Objects.requireNonNull(distribution, "distribution");
            Objects.requireNonNull(sourceDistribution, "sourceDistribution");
            if (!distribution.id().equals(sourceDistribution.id()) || distribution.kind() != sourceDistribution.kind()
                    || !distribution.platform().equals(sourceDistribution.platform()) || !distribution.arguments().equals(sourceDistribution.arguments())
                    || !distribution.environment().equals(sourceDistribution.environment()) || !distribution.archiveUrl().equals(sourceDistribution.archiveUrl())
                    || !distribution.sha256().equals(sourceDistribution.sha256())) throw new IllegalArgumentException("Prepared Distribution Changed Its Source Recipe");
            if (!distribution.executable().equals(sourceDistribution.executable())) {
                String source = sourceDistribution.executable();
                String exact = distribution.executable();
                boolean valid = distribution.kind() == DistributionKind.NPX && source.matches("(?:@[a-z0-9_.-]+/)?[a-z0-9_.-]+")
                        && exact.startsWith(source + "@") && exact.substring(source.length() + 1).matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?")
                        || distribution.kind() == DistributionKind.UVX && source.matches("[A-Za-z0-9][A-Za-z0-9_.-]*")
                        && exact.startsWith(source + "==") && exact.substring(source.length() + 2).matches("[0-9]+(?:\\.[0-9]+)*(?:(?:a|b|rc)[0-9]+)?(?:\\.post[0-9]+)?(?:\\.dev[0-9]+)?");
                if (!valid) throw new IllegalArgumentException("Prepared Package Must Pin Its Original Name");
            }
        }
        public InstallReview(CandidateKey candidate, String sourceRevision, Distribution distribution) {
            this(candidate, sourceRevision, distribution, distribution, false);
        }
        public InstallReview approveUnreviewed() { return new InstallReview(candidate, sourceRevision, distribution, sourceDistribution, true); }
        public InstallReview prepared(Distribution value) { return new InstallReview(candidate, sourceRevision, value, sourceDistribution, unreviewedApproved); }
    }

    public record InstallProgress(String stage, int current, int total) {
        public InstallProgress {
            requireText(stage, "Install Stage", 256);
            if (current < 0 || total < 0 || total > 0 && current > total) throw new IllegalArgumentException("Install Progress Is Invalid");
        }
        public static InstallProgress stage(String stage) { return new InstallProgress(stage, 0, 0); }
    }

    public interface HostOperations {
        HostAvailability availability(Operation operation);
        default Async<InstallReview> prepare(InstallReview review, BooleanSupplier current) { return Async.completed(review); }
        Async<Void> install(InstallReview review, BooleanSupplier current);
        default Async<Void> install(InstallReview review, BooleanSupplier current, Consumer<InstallProgress> progress) { return install(review, current); }
        default Async<Void> install(InstallReview review) { return install(review, () -> true); }
    }

    public record Snapshot(String revision, Stored saved, Map<String, SourceSnapshot> sources, Map<CandidateKey, Candidate> candidates,
                           Map<String, AgentProfile> profiles, Map<String, HostAvailability> providers, Map<Operation, HostAvailability> host,
                           boolean loading, boolean saving, boolean installing, List<String> refreshing, Map<String, String> failures) {
        public Snapshot {
            sources = Map.copyOf(sources);
            candidates = Map.copyOf(candidates);
            profiles = Map.copyOf(profiles);
            providers = Map.copyOf(providers);
            host = Map.copyOf(host);
            refreshing = List.copyOf(refreshing);
            failures = Map.copyOf(failures);
        }
        public AgentProfile selectedProfile() { return profiles.get(saved.selectedProfileId()); }
    }

    private final Store store;
    private final Map<String, Provider> providers;
    private final HostOperations host;
    private final Map<String, String> refreshAfter;
    private final Set<String> invalidated = new LinkedHashSet<>();
    private final Consumer<Runnable> dispatch;
    private final Map<String, SourceSnapshot> sources = new LinkedHashMap<>();
    private final Map<String, String> failures = new LinkedHashMap<>();
    private final Map<String, Async<SourceSnapshot>> refreshing = new LinkedHashMap<>();
    private final List<Consumer<Snapshot>> listeners = new ArrayList<>();
    private final Async<Snapshot> ready = Async.pending();
    private Stored saved = new Stored("unloaded", "", List.of(), List.of());
    private volatile Snapshot snapshot;
    private Publication publication = (previous, next, expose) -> expose.run();
    private boolean publicationBound;
    private Async<Snapshot> reading = ready;
    private Async<Stored> writing;
    private Async<Void> installing;
    private long sequence;
    private boolean loading = true;
    private boolean closed;

    public AgentDirectory(Store store, List<Provider> providers, HostOperations host, Consumer<Runnable> dispatch) {
        this(store, providers, host, dispatch, Map.of());
    }

    public AgentDirectory(Store store, List<Provider> providers, HostOperations host, Consumer<Runnable> dispatch, Map<String, String> refreshAfter) {
        this.store = Objects.requireNonNull(store, "store");
        this.host = Objects.requireNonNull(host, "host");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        Map<String, Provider> indexed = new LinkedHashMap<>();
        if (providers.size() > 16) throw new IllegalArgumentException("Too Many Agent Providers");
        for (Provider provider : providers) {
            requireId(provider.id(), "Provider ID");
            if (indexed.putIfAbsent(provider.id(), provider) != null) throw new IllegalArgumentException("Duplicate Agent Provider ID");
        }
        this.providers = Map.copyOf(indexed);
        this.refreshAfter = Map.copyOf(refreshAfter);
        this.refreshAfter.forEach((source, dependent) -> {
            if (source.equals(dependent) || !indexed.containsKey(source) || !indexed.containsKey(dependent)) throw new IllegalArgumentException("Agent Refresh Dependency Is Invalid");
        });
        publishState();
        try {
            Stored previous = saved;
            store.load().whenComplete((value, failure) -> dispatch.accept(() -> finishProfiles(previous, value, failure, ready, null)));
        } catch (RuntimeException failure) {
            finishProfiles(saved, null, failure, ready, null);
        }
    }

    public static HostOperations unavailableHost(String reason) {
        HostAvailability availability = HostAvailability.unavailable(reason);
        return new HostOperations() {
            @Override public HostAvailability availability(Operation operation) { return availability; }
            @Override public Async<Void> install(InstallReview review, BooleanSupplier current) { return Async.failed(new IllegalStateException(reason)); }
        };
    }

    public static Provider unavailableProvider(String id, String reason) {
        requireId(id, "Provider ID");
        HostAvailability availability = HostAvailability.unavailable(reason);
        return new Provider() {
            @Override public String id() { return id; }
            @Override public HostAvailability availability() { return availability; }
            @Override public Async<SourceSnapshot> refresh() { return Async.failed(new IllegalStateException(reason)); }
        };
    }

    public Snapshot snapshot() { return snapshot; }
    public Async<Snapshot> ready() { return ready; }

    public synchronized void publication(Publication value) {
        requireOpen();
        if (publicationBound) throw new IllegalStateException("Agent Directory Publication Already Has An Owner");
        publication = Objects.requireNonNull(value, "publication");
        publicationBound = true;
    }

    public synchronized AutoCloseable listen(Consumer<Snapshot> listener) {
        requireOpen();
        if (listeners.size() >= 64) throw new IllegalStateException("Too Many Directory Listeners");
        listeners.add(Objects.requireNonNull(listener, "listener"));
        return () -> { synchronized (AgentDirectory.this) { listeners.remove(listener); } };
    }

    public Async<Snapshot> refresh(String providerId) {
        Provider provider;
        Async<SourceSnapshot> operation = Async.pending();
        synchronized (this) {
            requireOpen();
            provider = providers.get(providerId);
            if (provider == null) return Async.failed(new IllegalArgumentException("Unknown Agent Provider"));
            Async<SourceSnapshot> pending = refreshing.get(providerId);
            if (pending != null) return pending.thenApply(ignored -> snapshot());
            HostAvailability availability = provider.availability();
            if (!availability.available()) return Async.failed(new IllegalStateException(availability.reason()));
            refreshing.put(providerId, operation);
            failures.remove(providerId);
            publishState();
        }
        notifyListeners();
        try {
            Async<SourceSnapshot> request = Objects.requireNonNull(provider.refresh(), "refresh request");
            operation.onCancel(request::cancel);
            request.whenComplete((value, failure) -> dispatch.accept(() -> {
                Throwable rejected = failure;
                String dependent = null;
                boolean again = false;
                boolean stale;
                synchronized (this) {
                    stale = closed || refreshing.get(providerId) != operation;
                    if (!stale) {
                        refreshing.remove(providerId);
                        if (rejected == null && (value == null || !providerId.equals(value.providerId()))) {
                            rejected = new IllegalArgumentException("Agent Source Identity Does Not Match");
                        }
                        if (rejected == null) {
                            SourceSnapshot previous = sources.get(providerId);
                            if (previous != null && previous.revision().equals(value.revision()) && !previous.equals(value)) {
                                rejected = new IllegalStateException("Agent Source Changed Without A New Revision");
                            } else if (!value.equals(previous)) {
                                sources.put(providerId, value);
                                dependent = refreshAfter.get(providerId);
                                if (dependent != null && refreshing.containsKey(dependent)) {
                                    invalidated.add(dependent);
                                    dependent = null;
                                }
                            }
                        }
                        again = invalidated.remove(providerId);
                        if (rejected != null) failures.put(providerId, "Agent Refresh Failed. Previous Results Are Retained");
                        publishState();
                    }
                }
                if (stale) {
                    operation.fail(new IllegalStateException("Agent Directory Refresh Was Superseded"));
                    return;
                }
                notifyListeners();
                if (rejected == null) operation.complete(value);
                else operation.fail(rejected);
                if (dependent != null) refreshDependent(dependent);
                if (again) refreshDependent(providerId);
            }));
        } catch (RuntimeException failure) {
            synchronized (this) {
                refreshing.remove(providerId);
                failures.put(providerId, "Agent Refresh Could Not Start");
                publishState();
            }
            notifyListeners();
            operation.fail(failure);
        }
        return operation.thenApply(ignored -> snapshot());
    }

    private void refreshDependent(String id) {
        synchronized (this) { if (closed) return; }
        try { refresh(id); } catch (RuntimeException ignored) { }
    }

    public AgentSession.SendMode sendMode() {
        synchronized (this) { requireOpen(); }
        return store.sendMode();
    }

    public Async<Void> rememberSendMode(AgentSession.SendMode mode) {
        synchronized (this) { requireOpen(); }
        return store.rememberSendMode(Objects.requireNonNull(mode, "mode"));
    }

    public Map<String, Preference> preferences(AgentProfile profile) {
        synchronized (this) { requireOpen(); }
        return store.preferences(profile);
    }

    public AgentControls.View cachedControls(AgentProfile profile) {
        synchronized (this) {
            requireOpen();
            if (!currentConnection(profile)) return null;
        }
        return store.cachedControls(profile);
    }

    public Async<Void> rememberControls(AgentProfile profile, AgentControls.View view) {
        synchronized (this) {
            requireOpen();
            if (!currentConnection(profile)) return Async.failed(new IllegalStateException("Agent Profile Changed"));
        }
        return store.rememberControls(profile, Objects.requireNonNull(view, "view"));
    }

    private boolean currentConnection(AgentProfile profile) {
        if (profile == null) return false;
        AgentProfile current = saved.profiles().stream().filter(value -> value.id().equals(profile.id())).findFirst().orElse(null);
        return current != null && current.agentId().equals(profile.agentId()) && current.launch().equals(profile.launch())
                && current.integrations().equals(profile.integrations());
    }

    public Async<Void> remember(AgentProfile profile, Preference preference) {
        synchronized (this) { requireOpen(); }
        return store.remember(profile, preference);
    }

    public Async<Snapshot> reloadProfiles() {
        Async<Snapshot> operation = Async.pending();
        Stored previous;
        synchronized (this) {
            requireOpen();
            if (loading || writing != null) return Async.failed(new IllegalStateException("Agent Profiles Are Busy"));
            loading = true;
            reading = operation;
            previous = saved;
            publishState();
        }
        notifyListeners();
        try {
            store.reload().whenComplete((value, failure) -> dispatch.accept(() -> finishProfiles(previous, value, failure, operation, null)));
        } catch (RuntimeException failure) {
            finishProfiles(previous, null, failure, operation, null);
        }
        return operation;
    }

    public Async<Snapshot> refresh() {
        List<Async<?>> pending = new ArrayList<>();
        for (String id : providers.keySet()) pending.add(refresh(id));
        return Async.allOf(pending.toArray(Async<?>[]::new)).thenApply(ignored -> snapshot());
    }

    public Async<Snapshot> save(AgentProfile profile, String expectedRevision) {
        Objects.requireNonNull(profile, "profile");
        Stored next;
        synchronized (this) {
            requireWritable(expectedRevision);
            AgentProfile previous = snapshot.profiles().get(profile.id());
            if (previous != null && !previous.revision().equals(profile.revision())) return Async.failed(new IllegalStateException("Agent Profile Changed. Reload It Before Saving"));
            if (profile.equals(previous)) return Async.completed(snapshot);
            String revision = nextRevision();
            List<AgentProfile> profiles = new ArrayList<>(saved.profiles());
            profiles.removeIf(value -> value.id().equals(profile.id()));
            profiles.add(profile.withRevision(revision));
            next = new Stored(revision, saved.selectedProfileId().isEmpty() ? profile.id() : saved.selectedProfileId(), profiles, saved.diagnostics());
        }
        return commit(next, expectedRevision);
    }

    public Async<Snapshot> select(String profileId, String expectedRevision) {
        Stored next;
        synchronized (this) {
            requireWritable(expectedRevision);
            if (!snapshot.profiles().containsKey(profileId)) return Async.failed(new IllegalArgumentException("Unknown Agent Profile"));
            if (saved.selectedProfileId().equals(profileId)) return Async.completed(snapshot);
            next = new Stored(nextRevision(), profileId, saved.profiles(), saved.diagnostics());
        }
        return commit(next, expectedRevision);
    }

    public Async<Snapshot> remove(String profileId, String expectedRevision) {
        Stored next;
        synchronized (this) {
            requireWritable(expectedRevision);
            if (!snapshot.profiles().containsKey(profileId)) return Async.failed(new IllegalArgumentException("Unknown Agent Profile"));
            List<AgentProfile> profiles = saved.profiles().stream().filter(value -> !value.id().equals(profileId)).toList();
            String selected = saved.selectedProfileId().equals(profileId) ? "" : saved.selectedProfileId();
            next = new Stored(nextRevision(), selected, profiles, saved.diagnostics());
        }
        return commit(next, expectedRevision);
    }

    public InstallReview review(CandidateKey key, String distributionId) {
        Snapshot current = snapshot;
        Candidate candidate = current.candidates().get(key);
        if (candidate == null) throw new IllegalArgumentException("Agent Candidate Is Unavailable");
        Distribution distribution = candidate.distributions().stream().filter(value -> value.id().equals(distributionId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Agent Distribution Is Unavailable"));
        return new InstallReview(key, current.sources().get(key.providerId()).revision(), distribution);
    }

    public Async<InstallReview> prepareInstall(CandidateKey key, String distributionId) {
        InstallReview captured;
        synchronized (this) {
            requireOpen();
            captured = review(key, distributionId);
        }
        return host.prepare(captured, () -> currentReview(captured));
    }

    private synchronized boolean currentReview(InstallReview captured) {
        if (closed) return false;
        SourceSnapshot source = sources.get(captured.candidate().providerId());
        Candidate candidate = snapshot.candidates().get(captured.candidate());
        return source != null && source.revision().equals(captured.sourceRevision()) && candidate != null
                && candidate.distributions().contains(captured.sourceDistribution());
    }

    public Async<Void> install(InstallReview review) { return install(review, ignored -> { }); }

    public Async<Void> install(InstallReview review, Consumer<InstallProgress> progress) {
        Objects.requireNonNull(review, "review");
        Objects.requireNonNull(progress, "progress");
        Async<Void> result = Async.pending();
        synchronized (this) {
            requireOpen();
            if (installing != null) return Async.failed(new IllegalStateException("An Agent Installation Is In Progress"));
            SourceSnapshot source = sources.get(review.candidate().providerId());
            if (source == null || !source.revision().equals(review.sourceRevision()) || !currentReview(review)) {
                return Async.failed(new IllegalStateException("Agent Installation Changed. Review It Again"));
            }
            HostAvailability available = host.availability(Operation.INSTALL);
            if (!available.available()) return Async.failed(new IllegalStateException(available.reason()));
            installing = result;
            failures.remove("install");
            publishState();
        }
        notifyListeners();
        boolean admitted;
        synchronized (this) {
            admitted = !closed && installing == result && !result.isCancelled();
            if (!admitted && installing == result) {
                installing = null;
                if (!closed) publishState();
            }
        }
        if (!admitted) {
            result.cancel();
            notifyListeners();
            return result;
        }
        try {
            Async<Void> request = Objects.requireNonNull(host.install(review, () -> currentInstall(result), value -> installProgress(result, progress, value)), "installation");
            result.onCancel(request::cancel);
            request.whenComplete((value, failure) -> dispatch.accept(() -> {
                boolean stale;
                synchronized (this) {
                    stale = closed || installing != result;
                    if (!stale) {
                        installing = null;
                        if (failure != null) failures.put("install", "Agent Installation Failed. Review Its Requirements And Retry");
                        publishState();
                    }
                }
                if (stale) { result.cancel(); return; }
                notifyListeners();
                if (failure == null) {
                    result.complete(null);
                    synchronized (this) { if (closed) return; }
                    refresh();
                } else result.fail(failure);
            }));
        } catch (RuntimeException failure) {
            boolean current;
            synchronized (this) {
                current = !closed && installing == result;
                if (current) {
                    installing = null;
                    failures.put("install", "Agent Installation Could Not Start");
                    publishState();
                }
            }
            if (current) notifyListeners();
            result.fail(failure);
        }
        return result;
    }

    private void installProgress(Async<Void> operation, Consumer<InstallProgress> observer, InstallProgress value) {
        try {
            dispatch.accept(() -> {
                if (!currentInstall(operation)) return;
                try { observer.accept(value); } catch (RuntimeException ignored) { }
            });
        } catch (RuntimeException ignored) { }
    }

    private synchronized boolean currentInstall(Async<Void> operation) {
        return !closed && installing == operation && !operation.isCancelled();
    }

    private Async<Snapshot> commit(Stored next, String expectedRevision) {
        Async<Stored> operation = Async.pending();
        Async<Snapshot> result = Async.pending();
        Stored previous;
        synchronized (this) {
            requireWritable(expectedRevision);
            previous = saved;
            writing = operation;
            publishState();
        }
        notifyListeners();
        try {
            store.save(previous.revision(), next).whenComplete((value, failure) -> dispatch.accept(() -> {
                Throwable rejected = failure;
                if (rejected == null && !next.equals(value)) rejected = new IllegalStateException("Profile Store Returned An Unexpected Commit");
                finishProfiles(previous, value, rejected, result, operation);
            }));
        } catch (RuntimeException failure) {
            finishProfiles(previous, null, failure, result, operation);
        }
        return result;
    }

    private void finishProfiles(Stored previous, Stored next, Throwable failure, Async<Snapshot> result, Async<Stored> write) {
        Publication hook;
        boolean current;
        synchronized (this) {
            current = profileOperation(previous, result, write);
            hook = publication;
        }
        if (!current) {
            result.fail(new IllegalStateException("Agent Profile Publication Was Superseded"));
            return;
        }
        Throwable rejected = failure;
        if (rejected == null && next == null) rejected = new IllegalStateException("Profile Store Returned No Data");
        if (rejected == null && next.revision().equals(previous.revision()) && !next.equals(previous)) {
            rejected = new IllegalStateException("Agent Profiles Changed Without A New Revision");
        }
        boolean[] exposed = {false};
        if (rejected == null) {
            try {
                hook.publish(previous, next, () -> {
                    synchronized (AgentDirectory.this) {
                        if (exposed[0] || !profileOperation(previous, result, write)) throw new IllegalStateException("Agent Profile Publication Was Superseded");
                        saved = next.equals(previous) ? previous : next;
                        if (write == null) { loading = false; reading = null; }
                        else writing = null;
                        failures.remove("profiles");
                        publishState();
                        exposed[0] = true;
                    }
                });
                if (!exposed[0]) rejected = new IllegalStateException("Agent Profile Publication Did Not Complete");
            } catch (RuntimeException publishFailure) { rejected = publishFailure; }
        }
        synchronized (this) {
            if (rejected != null) {
                if (write == null && reading == result) { loading = false; reading = null; }
                else if (writing == write) writing = null;
                failures.put("profiles", exposed[0] ? "Profiles Were Saved But Connection Reconciliation Failed. Reconnect Before Continuing"
                        : "Agent Profiles Could Not Be Published. Reload Profiles Before Continuing");
                publishState();
            }
        }
        notifyListeners();
        if (rejected == null) result.complete(snapshot);
        else result.fail(rejected);
    }

    private boolean profileOperation(Stored previous, Async<Snapshot> read, Async<Stored> write) {
        return !closed && saved.revision().equals(previous.revision()) && (write == null ? loading && reading == read : writing == write);
    }

    private String nextRevision() { return UUID.randomUUID().toString(); }

    private void requireWritable(String expected) {
        requireOpen();
        if (loading || failures.containsKey("profiles") && saved.revision().equals("unloaded")) throw new IllegalStateException("Agent Profiles Are Not Loaded");
        if (writing != null) throw new IllegalStateException("An Agent Profile Save Is In Progress");
        if (!saved.revision().equals(expected)) throw new IllegalStateException("Agent Profiles Changed. Reload Before Saving");
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Agent Directory Is Closed");
    }

    private void publishState() {
        Map<CandidateKey, Candidate> candidates = new LinkedHashMap<>();
        sources.values().forEach(source -> source.candidates().forEach(candidate -> candidates.put(candidate.key(), candidate)));
        Map<String, AgentProfile> profiles = new LinkedHashMap<>();
        saved.profiles().forEach(profile -> profiles.put(profile.id(), profile));
        Map<String, HostAvailability> availability = new LinkedHashMap<>();
        providers.forEach((id, provider) -> availability.put(id, provider.availability()));
        Map<Operation, HostAvailability> operations = new LinkedHashMap<>();
        for (Operation operation : Operation.values()) operations.put(operation, host.availability(operation));
        snapshot = new Snapshot(Long.toString(++sequence), saved, sources, candidates, profiles, availability, operations,
                loading, writing != null, installing != null, List.copyOf(refreshing.keySet()), failures);
    }

    private void notifyListeners() {
        List<Consumer<Snapshot>> current;
        Snapshot value;
        synchronized (this) {
            current = List.copyOf(listeners);
            value = snapshot;
        }
        for (Consumer<Snapshot> listener : current) {
            try { listener.accept(value); } catch (RuntimeException ignored) { }
        }
    }

    @Override public void close() {
        List<Async<SourceSnapshot>> pending;
        Async<Void> install;
        synchronized (this) {
            if (closed) return;
            closed = true;
            install = installing;
            pending = List.copyOf(refreshing.values());
            refreshing.clear();
            invalidated.clear();
            listeners.clear();
        }
        ready.cancel();
        if (install != null) install.cancel();
        pending.forEach(Async::cancel);
        for (Provider provider : providers.values()) {
            if (provider instanceof AutoCloseable resource) {
                try { resource.close(); } catch (Exception ignored) { }
            }
        }
    }

    public static Map<String, String> environment(Map<String, String> values) {
        Map<String, String> result = Map.copyOf(values);
        if (result.size() > 32) throw new IllegalArgumentException("Too Many Agent Environment Values");
        result.forEach((name, value) -> {
            if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,127}") || value.length() > 4096 || value.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Agent Environment Value Is Invalid");
            }
        });
        return result;
    }

    public static void requireId(String value, String name) { requireText(value, name, 160); }

    public static void requireText(String value, String name, int maximum) {
        if (value == null || value.isBlank() || value.length() > maximum || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(name + " Is Invalid");
        }
    }
}
