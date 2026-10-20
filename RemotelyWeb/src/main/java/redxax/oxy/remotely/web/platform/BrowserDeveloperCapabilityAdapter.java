package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.DeveloperCapabilityProviders;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.restudio.api.models.ServerModels;

import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

public final class BrowserDeveloperCapabilityAdapter implements DeveloperCapabilityProviders.Adapter {
    private static volatile BrowserDeveloperCapabilityAdapter active;
    private final BrowserRemotelyServerApi api;
    private Function<Object, CollaborationGuestTarget> guests = ignored -> null;

    public BrowserDeveloperCapabilityAdapter(BrowserRemotelyServerApi api) {
        this.api = Objects.requireNonNull(api, "api");
    }

    public static BrowserDeveloperCapabilityAdapter install(BrowserRemotelyServerApi api) {
        BrowserDeveloperCapabilityAdapter adapter = new BrowserDeveloperCapabilityAdapter(api);
        active = adapter;
        DeveloperCapabilityProviders.install(adapter);
        return adapter;
    }

    public static void clearIfCurrent(BrowserDeveloperCapabilityAdapter adapter) {
        if (active != adapter) {
            return;
        }
        active = null;
        DeveloperCapabilityProviders.install(DeveloperCapabilityProviders.Adapter.unavailable());
    }

    public void collaboration(Function<Object, CollaborationGuestTarget> guests) {
        this.guests = Objects.requireNonNull(guests);
    }

    @Override
    public DeveloperCapabilityProvider resolve(Object context) {
        CollaborationGuestTarget guest = guests.apply(context);
        if (guest != null) return guest.capabilities().developer(guest.view());
        if (shared(context)) return DeveloperCapabilityProvider.unavailable();
        if (context instanceof DeveloperCapabilityProvider provider) {
            return provider;
        }
        String serverId = serverId(context);
        return serverId.isBlank() ? DeveloperCapabilityProvider.unavailable() : api.developer(serverId);
    }

    @Override
    public DeveloperCapabilityProvider local() {
        return DeveloperCapabilityProvider.unavailable();
    }

    @Override
    public RemoteFileSystemProvider filesystem(Object context) {
        CollaborationGuestTarget guest = guests.apply(context);
        if (guest != null) return guest.files();
        if (shared(context)) return RemoteFileSystemProvider.unavailable();
        String serverId = serverId(context);
        return serverId.isBlank() ? null : api.developer(serverId).logicalFilesystem();
    }

    public TerminalSessionProvider terminal(Object context, String id) {
        CollaborationGuestTarget guest = guests.apply(context);
        if (guest == null && context == null && id != null && id.startsWith("server:")) guest = guests.apply(id.substring("server:".length()).trim());
        if (guest != null) return guest.terminal();
        if (shared(context)) return null;
        String serverId = serverId(context);
        if (serverId.isBlank() && context == null && id != null && id.startsWith("server:")) {
            serverId = id.substring("server:".length()).trim();
        }
        return serverId.isBlank() ? null : api.terminalSessionProvider(serverId);
    }

    private static boolean shared(Object context) {
        return context instanceof CollaborationGuestTarget || context instanceof ServerModels.ClientServerView server
                && ("COLLABORATION".equalsIgnoreCase(server.backendType)
                || server.environment != null && server.environment.containsKey("collaboration.session"));
    }

    private static String serverId(Object context) {
        if (context instanceof String value) {
            return value.trim();
        }
        if (context instanceof ServerModels.ClientServerView server) {
            if (server.identifier != null && !server.identifier.isBlank()) {
                return server.identifier;
            }
            return server.uuid == null ? "" : server.uuid;
        }
        if (context instanceof Map<?, ?> values) {
            Object identifier = values.get("identifier");
            if (identifier == null) identifier = values.get("serverId");
            return identifier == null ? "" : String.valueOf(identifier).trim();
        }
        return "";
    }
}
