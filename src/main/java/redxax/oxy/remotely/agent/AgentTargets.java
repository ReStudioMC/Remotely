package redxax.oxy.remotely.agent;

import restudio.rebase.agent.AgentAuthority.TaskOwner;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.resync.contract.canonical.CanonicalDigests;
import restudio.rescreen.platform.Async;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class AgentTargets implements AgentServerRegistry {
    public record Selection(String revision, List<AgentTarget> targets) {
        public Selection {
            targets = List.copyOf(targets);
        }
    }

    public record Availability(String revision, Admission admission, String detail) {
        public boolean available() { return admission == Admission.READY; }
    }

    public record Stamp(String revision) { }

    static final class SelectionScope {
        private final List<String> ids;
        private String catalogRevision;
        private Selection resident;

        SelectionScope(Set<String> ids) {
            this.ids = ids.stream().sorted().toList();
        }
    }

    private final AgentServerRegistry source;
    private Availability availability;
    private Snapshot resident;
    private Map<String, Server> servers = Map.of();
    private Map<String, AgentTarget> targets = Map.of();

    public AgentTargets(AgentServerRegistry source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    public synchronized Availability availability() {
        Snapshot snapshot = source.snapshot();
        Admission admission = source.admission();
        String detail = admission == Admission.READY ? "" : admission == Admission.FAILED ? source.admissionFailure() : "Server Catalog Is Loading";
        if (detail.isBlank() && admission != Admission.READY) detail = "Server Catalog Is Unavailable";
        if (availability == null || !availability.revision().equals(snapshot.revision()) || availability.admission() != admission || !availability.detail().equals(detail)) {
            availability = new Availability(snapshot.revision(), admission, detail);
        }
        return availability;
    }

    @Override
    public boolean ready() { return availability().available(); }

    @Override
    public Admission admission() { return source.admission(); }

    @Override
    public String admissionFailure() { return source.admissionFailure(); }

    @Override
    public void retryAdmission() { source.retryAdmission(); }

    @Override
    public TaskOwner taskOwner(String id) { return source.taskOwner(id); }

    @Override
    public TaskOwner turnOwner(AgentTarget target) { return source.turnOwner(target); }

    @Override
    public Async<Void> awaitAdmission() { return source.awaitAdmission(); }

    @Override
    public synchronized Snapshot snapshot() {
        Snapshot next = Objects.requireNonNull(source.snapshot(), "server snapshot");
        if (resident != null && resident.revision().equals(next.revision())) return resident;
        Map<String, Server> entries = new LinkedHashMap<>();
        Map<String, AgentTarget> identities = new LinkedHashMap<>();
        for (Server server : next.servers()) {
            entries.put(server.id(), server);
            identities.put(server.id(), new AgentTarget(server.id(), "server", server.generation(), server.revision(), server.name()));
        }
        servers = Map.copyOf(entries);
        targets = Map.copyOf(identities);
        resident = next;
        return resident;
    }

    synchronized Selection select(SelectionScope scope) {
        Snapshot admitted = snapshot();
        Availability state = availability();
        if (!state.available() || !state.revision().equals(admitted.revision())) {
            throw new IllegalStateException(state.detail().isBlank() ? "Server Catalog Is Changing. Try Again" : state.detail());
        }
        if (admitted.revision().equals(scope.catalogRevision)) return scope.resident;
        List<AgentTarget> selected = scope.ids.stream().map(targets::get).filter(Objects::nonNull).toList();
        String identity = admitted.revision() + "\n" + String.join("\n", scope.ids);
        scope.resident = new Selection(CanonicalDigests.hex(CanonicalDigests.sha256(identity.getBytes(StandardCharsets.UTF_8))), selected);
        scope.catalogRevision = admitted.revision();
        return scope.resident;
    }

    synchronized Stamp stamp(AgentContext context, SelectionScope scope) {
        Selection admitted = select(scope);
        if (!admitted.revision().equals(context.stamp().targetRevision()) || !admitted.targets().equals(context.targets())) {
            throw new IllegalStateException("Agent Selection Changed Before Sending");
        }
        Stamp stamp = new Stamp(resident.revision());
        if (!current(stamp)) throw new IllegalStateException("Server Catalog Changed Before Sending");
        return stamp;
    }

    public boolean current(Stamp stamp) {
        if (stamp == null || source.admission() != Admission.READY || !stamp.revision().equals(source.snapshot().revision())) return false;
        return source.admission() == Admission.READY && stamp.revision().equals(source.snapshot().revision());
    }

    @Override
    public Workspace workspace(String sessionId, String targetId, AgentContext.Runtime runtime) {
        Target expected = resolve(targetId);
        if (expected == null || !ready()) return null;
        Workspace workspace = source.workspace(sessionId, targetId, runtime);
        Target after = resolve(targetId);
        return after != null && expected.server().equals(after.server()) ? workspace : null;
    }

    @Override
    public Target resolve(String serverId) {
        snapshot();
        Server expected;
        synchronized (this) {
            expected = servers.get(serverId);
        }
        if (expected == null || !ready()) return null;
        Target live = source.resolve(serverId);
        if (live == null || !live.server().equals(expected)) return null;
        Snapshot after = snapshot();
        return ready() && expected.equals(after.server(serverId)) ? live : null;
    }
}
