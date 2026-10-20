package redxax.oxy.remotely.agent.catalog.registry;

import redxax.oxy.remotely.agent.catalog.AgentDirectory;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.Candidate;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.CandidateKey;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.Distribution;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.HostAvailability;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.SourceSnapshot;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.Status;
import redxax.oxy.remotely.agent.catalog.AgentLaunch;
import redxax.oxy.remotely.agent.catalog.registry.RegistryEntry.Plan;
import redxax.oxy.remotely.agent.catalog.registry.RegistryEntry.Unsupported;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Sha256;
import restudio.rescreen.platform.TaskScheduler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class AcpRegistry implements AgentDirectory.Provider, AutoCloseable {
    public static final String ID = "acp-registry";

    public static final class Snapshot {
        private final String revision;
        private final String etag;
        private final Map<String, RegistryEntry> entries;
        private final List<RegistryEntry> ordered;
        private final Map<String, String> search;
        private final SourceSnapshot source;
        private final List<String> diagnostics;

        private Snapshot(String revision, String etag, Map<String, RegistryEntry> entries, SourceSnapshot source, List<String> diagnostics) {
            this.revision = revision;
            this.etag = etag;
            this.entries = Map.copyOf(entries);
            this.ordered = entries.values().stream().sorted(Comparator.comparing(RegistryEntry::name).thenComparing(RegistryEntry::id)).toList();
            Map<String, String> search = new LinkedHashMap<>();
            for (RegistryEntry entry : ordered) {
                search.put(entry.id(), (entry.id() + " " + entry.name() + " " + entry.description() + " " + String.join(" ", entry.authors())).toLowerCase(Locale.ROOT));
            }
            this.search = Map.copyOf(search);
            this.source = source;
            this.diagnostics = List.copyOf(diagnostics);
        }

        private Snapshot(Snapshot previous, String etag) {
            revision = previous.revision;
            this.etag = etag;
            entries = previous.entries;
            ordered = previous.ordered;
            search = previous.search;
            source = previous.source;
            diagnostics = previous.diagnostics;
        }

        public String revision() { return revision; }
        public String etag() { return etag; }
        public Map<String, RegistryEntry> entries() { return entries; }
        public RegistryEntry entry(String id) { return entries.get(id); }
        public SourceSnapshot source() { return source; }
        public List<String> diagnostics() { return diagnostics; }

        public List<RegistryEntry> search(String query, int limit) {
            if (query == null || query.length() > 256 || limit < 1 || limit > 100) throw new IllegalArgumentException("Registry Search Exceeds Its Limits");
            String normalized = query.strip().toLowerCase(Locale.ROOT);
            List<RegistryEntry> result = new ArrayList<>();
            for (RegistryEntry entry : ordered) {
                if (search.get(entry.id()).contains(normalized)) {
                    result.add(entry);
                    if (result.size() == limit) break;
                }
            }
            return List.copyOf(result);
        }
    }

    private final AcpRegistryClient client;
    private final AcpRegistryParser parser = new AcpRegistryParser();
    private final TaskScheduler worker;
    private final String platform;
    private volatile Snapshot snapshot = new Snapshot("unloaded", "", Map.of(), new SourceSnapshot(ID, "unloaded", List.of()), List.of());
    private Async<SourceSnapshot> pending;
    private Async<AcpRegistryClient.Response> request;
    private long generation;
    private boolean closed;

    public AcpRegistry(AcpRegistryClient client, TaskScheduler worker, String platform) {
        this.client = Objects.requireNonNull(client, "client");
        this.worker = Objects.requireNonNull(worker, "worker");
        this.platform = Objects.requireNonNull(platform, "platform");
        if (!RegistryEntry.PLATFORMS.contains(platform) && !platform.equals("browser") && !platform.equals("unsupported")) {
            throw new IllegalArgumentException("Registry Host Platform Is Unknown");
        }
    }

    @Override public String id() { return ID; }
    @Override public HostAvailability availability() { return client.availability(); }
    public Snapshot snapshot() { return snapshot; }

    @Override public Async<SourceSnapshot> refresh() {
        Async<SourceSnapshot> operation;
        Snapshot previous;
        long ticket;
        synchronized (this) {
            if (closed) return Async.failed(new IllegalStateException("Registry Is Closed"));
            if (pending != null) return pending;
            if (!availability().available()) return Async.failed(new IllegalStateException(availability().reason()));
            previous = snapshot;
            operation = Async.pending();
            pending = operation;
            ticket = ++generation;
        }
        operation.onCancel(() -> cancel(operation, ticket));
        try {
            Async<AcpRegistryClient.Response> fetched = client.fetch(previous.etag());
            synchronized (this) {
                if (!current(operation, ticket)) { fetched.cancel(); return operation; }
                request = fetched;
            }
            fetched.whenComplete((response, failure) -> {
                if (failure != null) { fail(operation, ticket, failure); return; }
                try {
                    worker.execute(() -> prepare(operation, ticket, previous, response));
                } catch (RuntimeException rejected) { fail(operation, ticket, rejected); }
            });
        } catch (RuntimeException failure) { fail(operation, ticket, failure); }
        return operation;
    }

    private void prepare(Async<SourceSnapshot> operation, long ticket, Snapshot previous, AcpRegistryClient.Response response) {
        synchronized (this) { if (!current(operation, ticket)) return; }
        try {
            Snapshot next;
            if (response == null) throw new IllegalStateException("Registry Response Is Missing");
            if (response.unchanged()) {
                if (previous.revision().equals("unloaded")) throw new IllegalStateException("Registry Has No Previous Committed Response");
                next = previous;
            } else {
                byte[] bytes = response.bytes();
                String revision = "sha256:" + Sha256.hex(bytes);
                if (revision.equals(previous.revision())) {
                    next = response.etag().equals(previous.etag()) ? previous : new Snapshot(previous, response.etag());
                } else {
                    AcpRegistryParser.Result parsed = parser.parseResult(bytes);
                    Map<String, RegistryEntry> entries = parsed.entries();
                    List<Candidate> candidates = new ArrayList<>();
                    List<String> diagnostics = new ArrayList<>(parsed.diagnostics());
                    for (RegistryEntry entry : entries.values().stream().sorted(Comparator.comparing(RegistryEntry::id)).toList()) {
                        try {
                            candidates.add(candidate(entry));
                        } catch (RuntimeException rejected) {
                            String reason = rejected.getMessage();
                            if (reason == null || reason.isBlank()) reason = "Candidate Projection Is Unsupported";
                            if (reason.length() > 512) reason = reason.substring(0, 512);
                            diagnostics.add("Agent " + entry.id() + ". " + reason);
                        }
                    }
                    next = new Snapshot(revision, response.etag(), entries, new SourceSnapshot(ID, revision, candidates), diagnostics);
                }
            }
            synchronized (this) {
                if (!current(operation, ticket)) return;
                snapshot = next;
                pending = null;
                request = null;
            }
            operation.complete(next.source());
        } catch (RuntimeException failure) { fail(operation, ticket, failure); }
    }

    private Candidate candidate(RegistryEntry entry) {
        List<Distribution> distributions = new ArrayList<>();
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("Source", AcpRegistryClient.SOURCE);
        facts.put("Version", entry.version());
        put(facts, "Description", entry.description());
        facts.put("CLI", "Not Checked");
        facts.put("ACP Adapter", "Not Checked. Registry Listing Only");
        facts.put("Authentication", "Not Reported By Registry. Checked After Connection");
        facts.put("Host Platform", platform);
        put(facts, "Repository", entry.repository());
        put(facts, "Website", entry.website());
        put(facts, "Authors", String.join(", ", entry.authors()));
        put(facts, "License", entry.license());
        put(facts, "License URL", entry.licenseUrl());
        put(facts, "Icon URL", entry.iconUrl());
        int planIndex = 0;
        for (Plan plan : entry.plans()) {
            String fact = "Distribution " + (++planIndex);
            String unavailable = plan.unavailable(platform);
            if (plan instanceof Unsupported unsupported) {
                String details = plan.id() + ". " + unavailable + ". Recipe " + unsupported.recipe();
                put(facts, fact, details.length() <= 4000 ? details : plan.id() + ". " + unavailable + ". Full Recipe Is Available In The Registry Entry");
                continue;
            }
            Distribution distribution = plan.distribution();
            if (unavailable.isEmpty()) distributions.add(distribution);
            String details = distribution.kind() + " " + distribution.platform() + " " + distribution.executable();
            if (!distribution.arguments().isEmpty()) details += " Args " + distribution.arguments();
            if (!distribution.archiveUrl().isEmpty()) details += " Archive " + distribution.archiveUrl();
            if (!distribution.sha256().isEmpty()) details += " SHA-256 " + distribution.sha256();
            if (!distribution.environment().isEmpty()) details += " Environment " + distribution.environment();
            if (!unavailable.isEmpty()) details += ". " + unavailable;
            put(facts, fact, details.length() <= 4000 ? details : "Full Distribution Details Are Available In The Registry Entry");
        }
        String detail = distributions.isEmpty() ? "Setup Is Unavailable On This Host. Open Info For Requirements"
                : "Install This Agent, Then Connect To Sign In";
        return new Candidate(new CandidateKey(ID, entry.id()), entry.id(), entry.name(), Status.ADAPTER_REQUIRED, detail,
                AgentLaunch.empty(), distributions, facts);
    }

    private static void put(Map<String, String> facts, String key, String value) {
        if (value.isEmpty()) return;
        StringBuilder displayed = new StringBuilder();
        for (int index = 0; index < value.length(); index++) {
            char next = value.charAt(index);
            if (next == '\\') displayed.append("\\\\");
            else if (Character.isISOControl(next)) {
                String hex = Integer.toHexString(next);
                displayed.append("\\u").append("0".repeat(4 - hex.length())).append(hex);
            } else displayed.append(next);
        }
        facts.put(key, displayed.length() <= 4096 ? displayed.toString() : "Full Text Is Available In The Registry Entry");
    }

    private synchronized boolean current(Async<SourceSnapshot> operation, long ticket) {
        return !closed && generation == ticket && pending == operation;
    }

    private void fail(Async<SourceSnapshot> operation, long ticket, Throwable failure) {
        synchronized (this) {
            if (!current(operation, ticket)) return;
            pending = null;
            request = null;
        }
        operation.fail(failure);
    }

    private void cancel(Async<SourceSnapshot> operation, long ticket) {
        Async<AcpRegistryClient.Response> previous;
        synchronized (this) {
            if (!current(operation, ticket)) return;
            ++generation;
            pending = null;
            previous = request;
            request = null;
        }
        if (previous != null) previous.cancel();
    }

    @Override public void close() {
        Async<SourceSnapshot> previous;
        Async<AcpRegistryClient.Response> fetched;
        synchronized (this) {
            if (closed) return;
            closed = true;
            ++generation;
            previous = pending;
            fetched = request;
            pending = null;
            request = null;
        }
        if (fetched != null) fetched.cancel();
        if (previous != null) previous.fail(new IllegalStateException("Registry Is Closed"));
    }
}
