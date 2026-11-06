package redxax.oxy.remotely.android;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.collaboration.NativeCollaborationAccount;
import redxax.oxy.remotely.hosted.HostedResourceApi;
import redxax.oxy.remotely.hosted.HostedResourceHost;
import redxax.oxy.remotely.hosted.HostedResourceProvider;
import redxax.oxy.remotely.hosted.HostedResourceSessions;
import redxax.oxy.remotely.hosted.HostedResources;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.resource.ResourceIdentifier;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.feature.BackupOperations;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter.VersionContext;
import restudio.rebase.resource.provider.ResourceProviderCatalog;
import restudio.rebase.resource.provider.ResourceProviderGateway;
import restudio.rebase.resource.provider.ResourceProviderTransport;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.api.ReStudioApiException;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.screens.resources.ResourceBrowserScreen;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.GalleryMediaProvider;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.ui.rescreen.ReScreen;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

public final class AndroidHostedResources extends AndroidServerApi implements HostedResourceApi, HostedResourceHost, AutoCloseable {
    private static final Gson JSON = new Gson();
    private final AndroidHostedAccess access;
    private final NativeCollaborationAccount account;
    private final Consumer<Runnable> dispatcher;
    private final Set<Async<?>> published = new HashSet<>();
    private HostedResourceSessions resources;
    private final Set<HostedResources> contexts = new HashSet<>();
    private AndroidHost host;
    private TaskScheduler scheduler;
    private ResourceIdentifier identifier;
    private ResourceMarketplaceProviderAdapter marketplace;
    private volatile long generation = 1;
    private volatile boolean closed;

    public AndroidHostedResources(ReStudio studio, NativeCollaborationAccount account, AndroidHostedAccess access, Consumer<Runnable> dispatcher) {
        super(studio, account, access);
        this.access = access;
        this.account = account;
        this.dispatcher = Objects.requireNonNull(dispatcher);
    }

    public void bindResources(AndroidHost host, AndroidConfig config, TaskScheduler scheduler, HttpTransport http) {
        if (this.host != null) throw new IllegalStateException("Resource Host Is Already Configured");
        this.host = host;
        this.scheduler = new TaskScheduler() {
            @Override public void execute(Runnable task) { host.execute(task); }
            @Override public ScheduledTask schedule(Runnable task, Duration delay) { return scheduler.schedule(() -> host.execute(task), delay); }
            @Override public ScheduledTask scheduleAtFixedRate(Runnable task, Duration delay, Duration period) {
                return scheduler.scheduleAtFixedRate(() -> host.execute(task), delay, period);
            }
        };
        identifier = new ResourceIdentifier(config);
        ResourceProviderGateway gateway = new ResourceProviderGateway() {
            @Override public <T> Async<HttpResponse<T>> send(String provider, HttpRequest request, HttpResponse.BodyHandler<T> handler) {
                return publish(access.proxy(provider, request, handler));
            }
            @Override public Async<HttpResponse<Void>> sendStreaming(String provider, HttpRequest request, HttpResponse.ChunkConsumer consumer) {
                return publish(access.proxyStreaming(provider, request, consumer));
            }
        };
        ResourceProviderTransport transport = new ResourceProviderTransport(http, this.scheduler, gateway);
        marketplace = new ResourceMarketplaceProviderAdapter(ResourceProviderCatalog.instantiate(false,
                definition -> ResourceProviderCatalog.createAsync(definition, transport, Clock.system())), VersionContext.empty(), true);
        resources = new HostedResourceSessions(this, marketplace, config);
    }

    public ResourceMarketplaceProviderAdapter resourceMarketplace() { return marketplace; }
    public ResourceContainerProvider resourceProvider(ServerModels.ClientServerView server) {
        return new HostedResourceProvider(this, server, marketplace, resource(server));
    }
    public ResourceBrowserContext resourceContext(ServerModels.ClientServerView server) { return resource(server); }

    public HostedResources settingsContext(RemoteServerConfigurationTarget target) { return resource(target.view(), target.version(), target.software()); }

    private HostedResources resource(ServerModels.ClientServerView server) {
        return resource(server, server == null ? null : server.version, server == null ? null : server.loader);
    }

    private synchronized HostedResources resource(ServerModels.ClientServerView server, String version, String loader) {
        if (closed || host == null || resources == null || server == null || account.get().isBlank()) throw new IllegalStateException("Server Resources Are Unavailable");
        return resources.context(server, host.capabilities(server), version, loader);
    }

    public synchronized void invalidateResources() {
        generation++;
        List.copyOf(contexts).forEach(HostedResources::invalidateForResourceSession);
        contexts.clear();
        if (resources != null) resources.clear();
        if (marketplace != null) marketplace.clearCatalogCache();
    }

    @Override public void close() {
        List<Async<?>> pending;
        synchronized (this) {
            if (closed) return;
            closed = true;
            pending = List.copyOf(published);
            published.clear();
            invalidateResources();
        }
        dispatcher.accept(() -> pending.forEach(result -> result.fail(new Async.Cancellation())));
    }
    @Override public ServerScreenHost screenHost() { return host; }
    @Override public HostedResourceApi api() { return this; }
    @Override public TaskScheduler scheduler() { return scheduler; }
    @Override public ResourceIdentifier resourceIdentifier() { return identifier; }
    @Override public synchronized void registerResourceContext(HostedResources context) { if (!closed) contexts.add(context); }
    @Override public synchronized void unregisterResourceContext(HostedResources context) { contexts.remove(context); }
    public synchronized void retainResources(List<ServerModels.ClientServerView> servers) { if (resources != null) resources.retain(servers); }
    @Override public long resourceGeneration() { return generation; }
    @Override public long resourceAuthGeneration() { return generation; }
    @Override public boolean resourceAlive() { return !closed; }
    @Override public boolean authenticated() { return !closed && !account.get().isBlank(); }
    @Override public String resourceSubjectId() { return account.subject(); }
    @Override public String resourceTicket() { return account.get(); }
    @Override public GalleryMediaProvider galleryMedia() { return GalleryMediaProvider.UNAVAILABLE; }

    private <T> Async<T> publish(Async<T> source) {
        Async<T> result = Async.pending();
        long expected;
        synchronized (this) {
            expected = generation;
            if (closed) {
                dispatcher.accept(() -> result.fail(new Async.Cancellation()));
                source.cancel();
                return result;
            }
            published.add(result);
        }
        result.whenComplete((value, failure) -> { synchronized (this) { published.remove(result); } });
        result.onCancel(source::cancel);
        source.whenComplete((value, failure) -> dispatcher.accept(() -> {
            if (result.isDone()) return;
            if (closed || generation != expected) result.fail(new Async.Cancellation());
            else if (failure == null) result.complete(value);
            else result.fail(failure);
        }));
        return result;
    }

    @Override public Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(String serverId, String directory) { return publish(super.listFiles(serverId, directory)); }
    @Override public Async<List<ServerModels.PteroFileObjectAttributes>> listResourceFiles(String serverId, String directory) { return publish(super.listResourceFiles(serverId, directory)); }
    @Override public Async<ServerCapabilities> getServerCapabilities(String serverId) { return publish(super.getServerCapabilities(serverId)); }
    @Override public Async<List<ServerModels.ResourceFileHash>> resolveResourceFileHashes(String serverId, List<String> paths) { return publish(super.resolveResourceFileHashes(serverId, paths)); }
    @Override public Async<String> getFileContent(String serverId, String path) { return publish(super.getFileContent(serverId, path)); }
    @Override public Async<List<ServerModels.Backup>> getBackups(String serverId) { return publish(super.getBackups(serverId)); }
    @Override public Async<BackupOperations.CreateResult> createBackup(BackupOperations.CreateRequest request) { return publish(super.createBackup(request)); }
    @Override public Async<BackupOperations.CreateResult> observeCreate(BackupOperations.CreateRequest request) { return publish(super.observeCreate(request)); }
    @Override public Async<Void> pullFile(String serverId, String url, String directory, String filename) { return publish(super.pullFile(serverId, url, directory, filename)); }
    @Override public Async<Void> deleteFiles(String serverId, String root, List<String> files) { return publish(super.deleteFiles(serverId, root, files)); }
    @Override public Async<Void> renameFiles(String serverId, String root, List<ServerModels.PteroFileRenameItem> files) { return publish(super.renameFiles(serverId, root, files)); }

    @Override
    public void openResourceBrowser(ReScreen parent, ServerModels.ClientServerView server, ResourceType type) {
        host.setScreen(ResourceBrowserScreen.createCached(parent, marketplace, resourceContext(server), type, true, server, true, null));
    }

    @Override public Async<String> resourceProfile(String serverId) { return getFileContentAllowMissing(serverId, ".meta/modpack-profile.json"); }
    @Override public CapabilityDescriptor worldInstallation() { return CapabilityDescriptor.unavailable("world.install", "World Installation Is Unavailable On Android"); }
    @Override
    public Async<String> getFileContentAllowMissing(String serverId, String path) {
        return getFileContent(serverId, path).exceptionallyCompose(failure -> {
            Throwable cause = failure;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            return cause instanceof ReStudioApiException response && response.getStatus() == 404 ? Async.completed(null) : Async.failed(failure);
        });
    }

    @Override
    public Async<HostedModpackCapabilities> getHostedModpackCapabilities(String serverId, String provider) {
        return publish(access.request("GET", "/servers/" + path(serverId) + "/modpacks/capabilities?provider=" + path(provider), null))
                .thenApply(value -> JSON.fromJson(value, HostedModpackCapabilities.class));
    }
    @Override public Async<HostedModpackJob> preflightHostedModpack(String serverId, HostedModpackRequest request) { return modpack(serverId, "preflight", request); }
    @Override public Async<HostedModpackJob> installHostedModpack(String serverId, HostedModpackRequest request) { return modpack(serverId, "install", request); }
    @Override public Async<HostedModpackJob> changeHostedModpack(String serverId, HostedModpackRequest request) { return modpack(serverId, "change", request); }
    private Async<HostedModpackJob> modpack(String serverId, String action, HostedModpackRequest request) {
        if (request == null || request.provider() == null || request.provider().isBlank() || request.projectId() == null || request.projectId().isBlank()
                || request.idempotencyKey() == null || request.idempotencyKey().isBlank()) return Async.failed(new IllegalArgumentException("Complete Modpack Selection Is Required"));
        JsonObject body = JSON.toJsonTree(request).getAsJsonObject();
        body.entrySet().removeIf(entry -> entry.getValue().isJsonPrimitive() && entry.getValue().getAsJsonPrimitive().isString()
                && entry.getValue().getAsString().isBlank());
        return publish(access.request("POST", "/servers/" + path(serverId) + "/modpacks/" + action, body))
                .thenApply(value -> JSON.fromJson(value, HostedModpackJob.class));
    }
    @Override
    public Async<HostedModpackJob> unlockHostedModpack(String serverId, String provider, String idempotencyKey) {
        JsonObject body = new JsonObject();
        body.addProperty("provider", provider);
        body.addProperty("idempotencyKey", idempotencyKey);
        return publish(access.request("POST", "/servers/" + path(serverId) + "/modpacks/unlock", body)).thenApply(value -> JSON.fromJson(value, HostedModpackJob.class));
    }
    @Override public Async<HostedModpackJob> getHostedModpackJob(String jobId) {
        return publish(access.request("GET", "/jobs/" + path(jobId), null)).thenApply(value -> JSON.fromJson(value, HostedModpackJob.class));
    }
    private static String path(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Resource Identifier Is Required");
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
