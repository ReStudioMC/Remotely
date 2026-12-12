package redxax.oxy.remotely.network;

import java.util.Locale;
import java.util.Map;

public record NetworkCondition(String nodeId, String type, NetworkIncidentSeverity severity, String summary, String detail) {
    public static void collect(Map<String, NetworkCondition> conditions, NetworkMember member, NetworkRuntimeNodePresence presence, String name) {
        if (!member.isManaged() || !member.resyncEnabled() && !member.isProxy()) return;
        String id = member.nodeId();
        if (presence == null) {
            if (!member.isProxy()) {
                conditions.put("runtime.node.missing:" + id, new NetworkCondition(id, "runtime.node.missing", NetworkIncidentSeverity.WARNING,
                        name + " Has No Live Data", "Check that ReSync is installed and connected to the proxy."));
            }
            return;
        }
        if (presence.status() == NetworkRuntimeNodeStatus.OFFLINE || presence.status() == NetworkRuntimeNodeStatus.REVOKED) {
            boolean revoked = presence.status() == NetworkRuntimeNodeStatus.REVOKED;
            conditions.put("runtime.node.status:" + id, new NetworkCondition(id, "runtime.node.status", NetworkIncidentSeverity.CRITICAL,
                    name + (revoked ? " Lost ReSync Access" : " Is Offline In ReSync"),
                    revoked ? "Renew the server connection before reconnecting." : "Check the ReSync log on this server and the proxy."));
            return;
        }
        if (presence.mspt() >= 50 || presence.tps() >= 0 && presence.tps() < 18) {
            NetworkIncidentSeverity severity = presence.mspt() >= 100 || presence.tps() >= 0 && presence.tps() < 15 ? NetworkIncidentSeverity.CRITICAL : NetworkIncidentSeverity.WARNING;
            String detail = presence.mspt() < 0 ? "" : String.format(Locale.ROOT, "%.1f ms Per Tick", presence.mspt());
            if (presence.tps() >= 0) detail += (detail.isEmpty() ? "" : " • ") + String.format(Locale.ROOT, "%.1f TPS", presence.tps());
            conditions.put("runtime.node.tick:" + id, new NetworkCondition(id, "runtime.performance.tick", severity, name + " Is Falling Behind", detail));
        }
        if (presence.heapMaximum() > 0) {
            double heap = (double) presence.heapUsed() / presence.heapMaximum();
            if (heap >= 0.9) {
                NetworkIncidentSeverity severity = heap >= 0.97 ? NetworkIncidentSeverity.CRITICAL : NetworkIncidentSeverity.WARNING;
                conditions.put("runtime.node.memory:" + id, new NetworkCondition(id, "runtime.performance.memory", severity, name + " Memory Is High", Math.round(heap * 100) + "% Heap Used"));
            }
        }
        if (presence.capacity() > 0 && presence.players() >= presence.capacity()) {
            conditions.put("runtime.node.capacity:" + id, new NetworkCondition(id, "runtime.capacity", NetworkIncidentSeverity.WARNING,
                    name + " Is Full", presence.players() + "/" + presence.capacity() + " Players"));
        }
    }
}
