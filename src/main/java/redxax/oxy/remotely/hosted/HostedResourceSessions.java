package redxax.oxy.remotely.hosted;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.restudio.api.models.ServerModels;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class HostedResourceSessions {
    private final HostedResourceHost host;
    private final ResourceMarketplaceProviderAdapter marketplace;
    private final RemotelyConfigStore config;
    private final Map<String, Entry> sessions = new HashMap<>();

    private record Stamp(String subject, String ticket, long generation, long authentication, String uuid, String backend, String version, String loader, ServerState server) { }
    private record ServerState(String name, String software, String image, String version, String loader, Map<String, String> modpack) { }
    private record Entry(Stamp stamp, ServerUiCapabilityProvider capabilities, HostedResources context) { }

    public HostedResourceSessions(HostedResourceHost host, ResourceMarketplaceProviderAdapter marketplace, RemotelyConfigStore config) {
        this.host = Objects.requireNonNull(host);
        this.marketplace = Objects.requireNonNull(marketplace);
        this.config = config;
    }

    public HostedResources context(ServerModels.ClientServerView server, ServerUiCapabilityProvider capabilities) {
        return context(server, capabilities, server == null ? null : server.version, server == null ? null : server.loader);
    }

    public synchronized HostedResources context(ServerModels.ClientServerView server, ServerUiCapabilityProvider capabilities, String version, String loader) {
        if (server == null || !host.resourceAlive() || !host.authenticated()) throw new IllegalStateException("Server Resources Are Unavailable");
        String id = id(server);
        if (id.isBlank()) throw new IllegalArgumentException("Server Identifier Is Required");
        Stamp stamp = new Stamp(value(host.resourceSubjectId()), value(host.resourceTicket()), host.resourceGeneration(),
                host.resourceAuthGeneration(), value(server.uuid), value(server.backendType), value(version), value(loader), state(server));
        Entry previous = sessions.get(id);
        if (previous != null && previous.stamp().equals(stamp) && previous.capabilities() == capabilities
                && previous.context().isRouteCurrent(previous.context().captureOperation())) return previous.context();
        retire(id, previous != null && authorityCurrent(previous.stamp(), server));
        HostedResources context = new HostedResources(marketplace, host.api(), id, stamp.version(), stamp.loader(), host, config, capabilities, server);
        context.retainForSession();
        sessions.put(id, new Entry(stamp, capabilities, context));
        return context;
    }

    public synchronized void retain(List<ServerModels.ClientServerView> servers) {
        Map<String, ServerModels.ClientServerView> inventory = new HashMap<>();
        Set<String> ambiguous = new HashSet<>();
        for (ServerModels.ClientServerView server : servers) {
            if (server == null || id(server).isBlank()) continue;
            String id = id(server);
            ServerModels.ClientServerView previous = inventory.putIfAbsent(id, server);
            if (previous != null && (!value(previous.uuid).equals(value(server.uuid)) || !value(previous.backendType).equals(value(server.backendType)))) ambiguous.add(id);
        }
        ambiguous.forEach(inventory::remove);
        for (String id : List.copyOf(sessions.keySet())) {
            ServerModels.ClientServerView server = inventory.get(id);
            Stamp stamp = sessions.get(id).stamp();
            if (server == null || !authorityCurrent(stamp, server)) retire(id);
            else if (!stamp.server().equals(state(server))) retire(id, true);
        }
    }

    private void retire(String id) {
        retire(id, false);
    }

    private void retire(String id, boolean replaced) {
        Entry previous = sessions.remove(id);
        if (previous == null) return;
        if (replaced) previous.context().replaceForResourceSession();
        else previous.context().invalidateForResourceSession();
        host.unregisterResourceContext(previous.context());
    }

    private boolean authorityCurrent(Stamp stamp, ServerModels.ClientServerView server) {
        return host.resourceAlive() && host.authenticated()
                && stamp.subject().equals(value(host.resourceSubjectId())) && stamp.ticket().equals(value(host.resourceTicket()))
                && stamp.generation() == host.resourceGeneration() && stamp.authentication() == host.resourceAuthGeneration()
                && stamp.uuid().equals(value(server.uuid)) && stamp.backend().equals(value(server.backendType));
    }

    public synchronized void clear() { List.copyOf(sessions.keySet()).forEach(this::retire); }

    private static String id(ServerModels.ClientServerView server) { return server.identifier == null || server.identifier.isBlank() ? value(server.uuid) : server.identifier; }

    private static ServerState state(ServerModels.ClientServerView server) {
        return new ServerState(value(server.name), value(server.software), value(server.dockerImage), value(server.version), value(server.loader), Map.of(
                "MODPACK_PROVIDER", environment(server, "MODPACK_PROVIDER"), "MODPACK_PROJECT_ID", environment(server, "MODPACK_PROJECT_ID"),
                "MODPACK_VERSION_ID", environment(server, "MODPACK_VERSION_ID"), "MODPACK_VERSION_NUMBER", environment(server, "MODPACK_VERSION_NUMBER")));
    }

    private static String environment(ServerModels.ClientServerView server, String key) { return server.environment == null ? "" : value(server.environment.get(key)); }
    private static String value(String value) { return value == null ? "" : value; }
}
