package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.hosted.HostedResourceApi;
import redxax.oxy.remotely.hosted.HostedResourceHost;
import redxax.oxy.remotely.hosted.HostedResources;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.resource.ResourceIdentifier;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.GalleryMediaProvider;
import restudio.rescreen.platform.browser.BrowserGalleryMediaProvider;
import restudio.rescreen.ui.rescreen.ReScreen;

final class BrowserResourceHost implements HostedResourceHost {
    private final BrowserServerScreenHost host;
    private final ResourceIdentifier fallback = new ResourceIdentifier(null);

    BrowserResourceHost(Object host) { this.host = host instanceof BrowserServerScreenHost value ? value : null; }
    @Override public ServerScreenHost screenHost() { return host; }
    @Override public HostedResourceApi api() { return host != null && host.serverApi() instanceof HostedResourceApi value ? value : null; }
    @Override public TaskScheduler scheduler() { return new BrowserTaskScheduler(); }
    @Override public ResourceIdentifier resourceIdentifier() { return host == null ? fallback : host.resourceIdentifier(); }
    @Override public void registerResourceContext(HostedResources context) { if (host != null) host.registerResourceContext(context); }
    @Override public void unregisterResourceContext(HostedResources context) { if (host != null) host.unregisterResourceContext(context); }
    @Override public long resourceGeneration() { return host == null ? 0 : host.resourceGeneration(); }
    @Override public long resourceAuthGeneration() { return host == null ? 0 : host.resourceAuthGeneration(); }
    @Override public boolean resourceAlive() { return host == null || host.resourceAlive(); }
    @Override public boolean authenticated() { return BrowserLaunchSession.authenticated(); }
    @Override public String resourceSubjectId() {
        if (host != null) return host.resourceSubjectId();
        try { return BrowserLaunchSession.metadata().subjectId(); }
        catch (UnsatisfiedLinkError unavailable) { return ""; }
    }
    @Override public String resourceTicket() { return BrowserLaunchSession.ticket(); }
    @Override public GalleryMediaProvider galleryMedia() { return BrowserGalleryMediaProvider.INSTANCE; }
    @Override public void openResourceBrowser(ReScreen parent, ServerModels.ClientServerView server, ResourceType type) {
        if (host == null) throw new IllegalStateException("Server Resources Are Unavailable");
        host.openServerResourceBrowser(parent, server, type);
    }
}
