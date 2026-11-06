package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.hosted.HostedResources;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.restudio.api.models.ServerModels;

import java.util.function.Consumer;

final class HostedResourceContext extends HostedResources {
    HostedResourceContext(ResourceMarketplaceProviderAdapter marketplace, Object remoteHost) {
        super(marketplace, new BrowserResourceHost(remoteHost));
    }

    HostedResourceContext(ResourceMarketplaceProviderAdapter marketplace, BrowserRemotelyServerApi api,
                          String serverId, String version, String loader, Object remoteHost) {
        super(marketplace, api, serverId, version, loader, new BrowserResourceHost(remoteHost));
    }

    HostedResourceContext(ResourceMarketplaceProviderAdapter marketplace, BrowserRemotelyServerApi api,
                          String serverId, String version, String loader, Object remoteHost, RemotelyConfigStore config) {
        super(marketplace, api, serverId, version, loader, new BrowserResourceHost(remoteHost), config);
    }

    HostedResourceContext(ResourceMarketplaceProviderAdapter marketplace, BrowserRemotelyServerApi api,
                          String serverId, String version, String loader, Object remoteHost, RemotelyConfigStore config,
                          ServerUiCapabilityProvider capabilities, ServerModels.ClientServerView server) {
        super(marketplace, api, serverId, version, loader, new BrowserResourceHost(remoteHost), config, capabilities, server);
    }

    HostedResourceContext(ResourceMarketplaceProviderAdapter marketplace, BrowserRemotelyServerApi api,
                          String serverId, String version, String loader, Object remoteHost, RemotelyConfigStore config,
                          ServerUiCapabilityProvider capabilities, ServerModels.ClientServerView server, Consumer<ModpackSelection> selection) {
        super(marketplace, api, serverId, version, loader, new BrowserResourceHost(remoteHost), config, capabilities, server, selection);
    }
}
