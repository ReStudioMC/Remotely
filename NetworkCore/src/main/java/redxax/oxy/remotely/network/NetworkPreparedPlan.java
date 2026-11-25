package redxax.oxy.remotely.network;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

public final class NetworkPreparedPlan {
    private final NetworkReconciliationPlan plan;
    private final Map<NetworkConfigDocumentKey, NetworkDocumentSnapshot> documents;
    private transient Compilation compilation;

    public NetworkPreparedPlan(NetworkReconciliationPlan plan, Map<NetworkConfigDocumentKey, NetworkDocumentSnapshot> documents) {
        this.plan = plan;
        this.documents = documents == null ? Map.of() : Map.copyOf(documents);
    }

    public NetworkReconciliationPlan plan() { return plan; }
    public Map<NetworkConfigDocumentKey, NetworkDocumentSnapshot> documents() { return documents; }

    synchronized Compilation compiled(String proxyId, Supplier<List<NetworkDocumentChange>> compile) {
        if (compilation == null || !compilation.proxyId().equals(proxyId)) {
            List<NetworkDocumentChange> changes = compile.get();
            compilation = new Compilation(proxyId, changes, changes.stream().map(NetworkDocumentChange::document).toList());
        }
        return compilation;
    }

    @Override public boolean equals(Object other) {
        return other instanceof NetworkPreparedPlan prepared && Objects.equals(plan, prepared.plan) && documents.equals(prepared.documents);
    }

    @Override public int hashCode() { return Objects.hash(plan, documents); }

    record Compilation(String proxyId, List<NetworkDocumentChange> changes, List<NetworkJobDocument> documents) { }
}
