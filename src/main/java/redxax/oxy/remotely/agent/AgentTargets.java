package redxax.oxy.remotely.agent;

import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.resync.contract.canonical.CanonicalDigests;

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

    private final AgentServerRegistry source;
    private Snapshot resident;
    private Map<String, Server> servers = Map.of();
    private Map<String, AgentTarget> targets = Map.of();
    private Set<String> selectedIds = Set.of();
    private Selection selection;

    public AgentTargets(AgentServerRegistry source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public boolean ready() { return source.ready(); }

    @Override
    public Admission admission() { return source.admission(); }

    @Override
    public String admissionFailure() { return source.admissionFailure(); }

    @Override
    public void retryAdmission() { source.retryAdmission(); }

    @Override
    public synchronized Snapshot snapshot() {
        Snapshot next = Objects.requireNonNull(source.snapshot(), "server snapshot");
        synchronized (this) {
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
            selection = null;
            return resident;
        }
    }

    public List<AgentTarget> selected(Set<String> ids) {
        return select(ids).targets();
    }

    public Selection select(Set<String> ids) {
        Snapshot admitted = snapshot();
        synchronized (this) {
            if (!source.ready() && admitted.servers().isEmpty()) {
                String failure = source.admissionFailure();
                throw new IllegalStateException(failure.isBlank() ? "Server Catalog Is Changing. Try Again" : failure);
            }
            if (selection != null && selectedIds.equals(ids)) return selection;
            List<AgentTarget> selected = ids.stream().sorted().map(targets::get).filter(Objects::nonNull).toList();
            selectedIds = Set.copyOf(ids);
            selection = new Selection(CanonicalDigests.hex(CanonicalDigests.sha256(String.join("\n", ids.stream().sorted().toList()).getBytes(StandardCharsets.UTF_8))), selected);
            return selection;
        }
    }

    @Override
    public Workspace workspace(String sessionId, String targetId, AgentContext.Runtime runtime) {
        Target expected = resolve(targetId);
        if (expected == null) return null;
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
        if (expected == null) return null;
        Target live = source.resolve(serverId);
        if (live == null || !live.server().equals(expected)) return null;
        Snapshot after = snapshot();
        return expected.equals(after.server(serverId)) ? live : null;
    }
}
