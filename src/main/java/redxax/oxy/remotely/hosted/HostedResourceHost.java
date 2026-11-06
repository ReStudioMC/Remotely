package redxax.oxy.remotely.hosted;

import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.resource.ResourceIdentifier;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.GalleryMediaProvider;
import restudio.rescreen.ui.rescreen.ReScreen;

public interface HostedResourceHost {
    ServerScreenHost screenHost();
    HostedResourceApi api();
    TaskScheduler scheduler();
    ResourceIdentifier resourceIdentifier();
    void registerResourceContext(HostedResources context);
    void unregisterResourceContext(HostedResources context);
    long resourceGeneration();
    long resourceAuthGeneration();
    boolean resourceAlive();
    boolean authenticated();
    String resourceSubjectId();
    String resourceTicket();
    GalleryMediaProvider galleryMedia();
    void openResourceBrowser(ReScreen parent, ServerModels.ClientServerView server, ResourceType type);
}
