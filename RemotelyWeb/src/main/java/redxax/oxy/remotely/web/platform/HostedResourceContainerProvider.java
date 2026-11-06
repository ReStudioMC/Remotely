package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.hosted.HostedResourceProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.screens.resources.ResourceForwarding;

final class HostedResourceContainerProvider extends HostedResourceProvider {
    HostedResourceContainerProvider(BrowserServerScreenHost host, ServerModels.ClientServerView server,
                                    ResourceMarketplaceProviderAdapter marketplace, HostedResourceContext context) {
        super(new BrowserResourceHost(host), server, marketplace, context);
    }

    HostedResourceContainerProvider(BrowserServerScreenHost host, ServerModels.ClientServerView server,
                                    ResourceMarketplaceProviderAdapter marketplace, HostedResourceContext context, ResourceForwarding forwarding) {
        super(new BrowserResourceHost(host), server, marketplace, context, forwarding);
    }
}
