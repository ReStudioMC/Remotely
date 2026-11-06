package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.hosted.HostedResourceOverview;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;

final class HostedResourceOverviewProvider extends HostedResourceOverview {
    HostedResourceOverviewProvider(HostedResourceContext context, ResourceMarketplaceProvider marketplace,
                                   ResourceMarketplaceProvider.Card card, ResourceType type, boolean replacement, Runnable changed) {
        super(context, marketplace, card, type, replacement, changed);
    }

    HostedResourceOverviewProvider(HostedResourceContext context, ResourceMarketplaceProvider marketplace,
                                   ResourceMarketplaceProvider.Card card, ResourceType type, Mode mode, Runnable changed) {
        super(context, marketplace, card, type, mode, changed);
    }
}
