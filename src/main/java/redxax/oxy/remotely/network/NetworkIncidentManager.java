package redxax.oxy.remotely.network;

import restudio.resync.network.NetworkEvent;
import restudio.resync.network.NetworkEventTopics;
import restudio.resync.network.NetworkPlayerLifecycle;
import restudio.resync.network.NetworkPlayerLifecycleCodec;
import restudio.resync.network.NetworkPlayerLifecycleType;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;


public class NetworkIncidentManager {
    private static final int MAXIMUM_INCIDENTS_PER_NETWORK = 1000;
    private static final long RESOLVED_RETENTION_MILLIS = Duration.ofDays(30).toMillis();
    private static final long REFRESH_INTERVAL_MILLIS = Duration.ofMinutes(5).toMillis();
    private static final long HEAT_WINDOW_MILLIS = Duration.ofHours(24).toMillis();
    private static final Set<String> EXPECTED_DISCOVERY_FINDINGS = Set.of("member.external.unmanaged", "port.conflict.resolved-by-plan");
    private final NetworkIncidentRepository repository;
    private final Map<String, History> histories = new LinkedHashMap<>();

    private record History(List<NetworkIncident> incidents, List<NetworkIncident> open, long oldestResolved, List<NetworkIncident> transfers) {
        static History of(List<NetworkIncident> values) {
            List<NetworkIncident> sorted = values.stream().sorted(Comparator.comparingLong(NetworkIncident::updatedAt).reversed()).toList();
            List<NetworkIncident> open = new ArrayList<>();
            List<NetworkIncident> transfers = new ArrayList<>();
            long oldest = Long.MAX_VALUE;
            for (NetworkIncident incident : sorted) {
                if (incident.status() == NetworkIncidentStatus.OPEN) open.add(incident);
                else oldest = incident.updatedAt();
                if (incident.type().equals("transfer.failure") && !incident.nodeId().isBlank()) transfers.add(incident);
            }
            return new History(sorted, List.copyOf(open), oldest, List.copyOf(transfers));
        }
    }

    public NetworkIncidentManager(Path applicationDirectory) {
        repository = new NetworkIncidentRepository(applicationDirectory);
    }

    public synchronized void observeRuntime(NetworkDefinition network, NetworkRuntimeSnapshot snapshot) {
        if (network == null || snapshot == null || !network.networkId().equals(snapshot.networkId())) {
            return;
        }
        if (snapshot.state() == NetworkRuntimeConnectionState.CONNECTING) {
            return;
        }
        long now = Instant.now().toEpochMilli();
        Map<String, NetworkCondition> connection = new LinkedHashMap<>();
        if (snapshot.state() == NetworkRuntimeConnectionState.RECONNECTING || snapshot.state() == NetworkRuntimeConnectionState.UNAVAILABLE) {
            NetworkIncidentSeverity severity = snapshot.state() == NetworkRuntimeConnectionState.UNAVAILABLE ? NetworkIncidentSeverity.CRITICAL : NetworkIncidentSeverity.WARNING;
            connection.put("runtime.connection", new NetworkCondition("", "runtime.connection", severity, titleCase(snapshot.state().name()) + " Runtime", snapshot.message()));
        }
        reconcile(network.networkId(), NetworkIncidentSource.RUNTIME, "runtime.connection", connection, now);
        if (snapshot.state() == NetworkRuntimeConnectionState.DISABLED) {
            reconcile(network.networkId(), NetworkIncidentSource.RUNTIME, "runtime.node.", Map.of(), now);
        }
        if (!snapshot.connected()) {
            return;
        }
        Map<String, NetworkCondition> nodes = new LinkedHashMap<>();
        for (NetworkMember member : network.members()) {
            NetworkCondition.collect(nodes, member, snapshot.liveNode(member.nodeId(), now).orElse(null), member.routeName());
        }
        reconcile(network.networkId(), NetworkIncidentSource.RUNTIME, "runtime.node.", nodes, now);
    }

    public synchronized void observeDiscovery(NetworkDiscoveryResult discovery) {
        if (discovery == null || discovery.network() == null) {
            return;
        }
        long now = Instant.now().toEpochMilli();
        Map<String, NetworkCondition> conditions = new LinkedHashMap<>();
        for (NetworkValidationIssue issue : discovery.issues()) {
            if (issue.severity() == NetworkValidationIssue.Severity.INFO || EXPECTED_DISCOVERY_FINDINGS.contains(issue.code())) {
                continue;
            }
            String nodeId = discovery.network().members().stream().filter(member -> member.nodeId().equals(issue.subject()) || member.instanceId().equals(issue.subject())).map(NetworkMember::nodeId).findFirst().orElse("");
            NetworkIncidentSeverity severity = issue.severity() == NetworkValidationIssue.Severity.ERROR ? NetworkIncidentSeverity.CRITICAL : NetworkIncidentSeverity.WARNING;
            String key = "discovery:" + issue.code() + ":" + issue.subject();
            conditions.put(key, new NetworkCondition(nodeId, "discovery." + issue.code(), severity, readableCode(issue.code()), issue.message()));
        }
        reconcile(discovery.network().networkId(), NetworkIncidentSource.DISCOVERY, "discovery:", conditions, now);
    }

    public synchronized void observeEvent(NetworkDefinition network, NetworkEvent event) {
        if (network == null || event == null || !network.networkId().equals(event.networkId()) || !NetworkEventTopics.PLAYER_LIFECYCLE.equals(event.channel())) {
            return;
        }
        NetworkPlayerLifecycle lifecycle = NetworkPlayerLifecycleCodec.decode(event.payload());
        if (lifecycle.type() != NetworkPlayerLifecycleType.TRANSFER_FAILED) {
            return;
        }
        List<NetworkIncident> incidents = new ArrayList<>(history(network.networkId()).incidents());
        String key = "event.transfer.failure:" + event.eventId();
        if (incidents.stream().anyMatch(incident -> incident.key().equals(key))) {
            return;
        }
        String route = lifecycle.targetRoute().isBlank() ? lifecycle.sourceRoute() : lifecycle.targetRoute();
        String nodeId = network.members().stream().filter(member -> member.routeName().equalsIgnoreCase(route)).map(NetworkMember::nodeId).findFirst().orElse("");
        String path = lifecycle.sourceRoute() + (lifecycle.targetRoute().isBlank() ? "" : " → " + lifecycle.targetRoute());
        String detail = path + (lifecycle.failure().isBlank() ? "" : " • " + titleCase(lifecycle.failure()));
        long occurredAt = Math.max(0, lifecycle.occurredAt());
        incidents.add(NetworkIncident.open(network.networkId(), key, nodeId, "transfer.failure", NetworkIncidentSource.EVENT, NetworkIncidentSeverity.WARNING, "Transfer Failed • " + lifecycle.playerName(), detail, occurredAt).resolve(occurredAt));
        persist(network.networkId(), incidents, Instant.now().toEpochMilli());
    }

    public synchronized List<NetworkIncident> incidents(String networkId) {
        return history(networkId).incidents();
    }

    public synchronized int openCount(String networkId) {
        return history(networkId).open().size();
    }

    public synchronized Map<String, Integer> transferFailureHeat(String networkId) {
        long cutoff = Instant.now().toEpochMilli() - HEAT_WINDOW_MILLIS;
        Map<String, Integer> heat = new LinkedHashMap<>();
        for (NetworkIncident transfer : history(networkId).transfers()) {
            if (transfer.updatedAt() < cutoff) break;
            heat.merge(transfer.nodeId(), 1, Integer::sum);
        }
        return Map.copyOf(heat);
    }

    public synchronized void delete(String networkId) {
        histories.remove(networkId);
        repository.delete(networkId);
    }

    private void reconcile(String networkId, NetworkIncidentSource source, String namespace, Map<String, NetworkCondition> active, long now) {
        History current = history(networkId);
        List<NetworkIncident> changed = null;
        for (NetworkIncident incident : current.open()) {
            if (incident.source() != source || !incident.key().startsWith(namespace)) continue;
            NetworkCondition condition = active.get(incident.key());
            NetworkIncident updated;
            if (condition == null) {
                updated = incident.resolve(now);
            } else if (incident.severity() != condition.severity() || !incident.summary().equals(condition.summary())
                    || !incident.detail().equals(condition.detail()) && now - incident.updatedAt() >= REFRESH_INTERVAL_MILLIS) {
                updated = incident.refresh(condition.severity(), condition.summary(), condition.detail(), now);
            } else continue;
            if (changed == null) changed = new ArrayList<>(current.incidents());
            changed.set(changed.indexOf(incident), updated);
        }
        for (Map.Entry<String, NetworkCondition> entry : active.entrySet()) {
            if (current.open().stream().anyMatch(incident -> incident.source() == source && incident.key().equals(entry.getKey()))) continue;
            NetworkCondition condition = entry.getValue();
            if (changed == null) changed = new ArrayList<>(current.incidents());
            changed.add(NetworkIncident.open(networkId, entry.getKey(), condition.nodeId(), condition.type(), source, condition.severity(), condition.summary(), condition.detail(), now));
        }
        if (changed != null) persist(networkId, changed, now);
    }

    private History history(String networkId) {
        History history = histories.computeIfAbsent(networkId, id -> History.of(repository.load(id)));
        long now = Instant.now().toEpochMilli();
        if (history.oldestResolved() >= now - RESOLVED_RETENTION_MILLIS) return history;
        persist(networkId, new ArrayList<>(history.incidents()), now);
        return histories.get(networkId);
    }

    private void persist(String networkId, List<NetworkIncident> incidents, long now) {
        incidents.removeIf(incident -> incident.status() == NetworkIncidentStatus.RESOLVED && incident.updatedAt() < now - RESOLVED_RETENTION_MILLIS);
        if (incidents.size() > MAXIMUM_INCIDENTS_PER_NETWORK) {
            List<NetworkIncident> retained = incidents.stream().sorted(Comparator.comparing((NetworkIncident incident) -> incident.status() == NetworkIncidentStatus.OPEN).reversed().thenComparing(NetworkIncident::updatedAt, Comparator.reverseOrder())).limit(MAXIMUM_INCIDENTS_PER_NETWORK).toList();
            incidents.clear();
            incidents.addAll(retained);
        }
        repository.save(networkId, incidents);
        histories.put(networkId, History.of(incidents));
    }

    private String readableCode(String code) {
        return titleCase(code == null ? "Network Finding" : code.replace('.', ' '));
    }

    private static String titleCase(String value) {
        String normalized = value == null ? "" : value.toLowerCase(Locale.ROOT).replace('_', ' ');
        StringBuilder result = new StringBuilder(normalized.length());
        boolean capitalize = true;
        for (char character : normalized.toCharArray()) {
            result.append(capitalize ? Character.toUpperCase(character) : character);
            capitalize = character == ' ';
        }
        return result.toString();
    }
}
