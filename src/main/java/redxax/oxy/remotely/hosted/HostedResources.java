package redxax.oxy.remotely.hosted;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.ui.screens.resources.ResourceContainerUpdate;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.BackupCreation;
import restudio.rebase.backend.feature.BackupOperations;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.RemotelyCapabilityException;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.GalleryMediaProvider;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.logging.LogTypes;
import restudio.rebase.resource.ResourceIndexOrchestrator;
import restudio.rebase.resource.ResourceIdentifier;
import restudio.rebase.resource.ResourceIndexEntries;
import restudio.rebase.resource.ResourceIndexRequests;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.ResourceUpdatePolicy;
import restudio.rebase.resource.ResourceUpdateBatch;
import restudio.rebase.resource.ResourceReleaseSelection;
import restudio.rebase.resource.UpdatePolicy;
import restudio.rebase.resource.WorldArchiveInstaller;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.resource.marketplace.ResourceOverviewProvider;
import restudio.rebase.resource.provider.AsyncResourceProvider;
import restudio.rebase.resource.provider.OnlineResourceVersion;
import restudio.rebase.resource.provider.ResourceCompatibilityTokens;
import restudio.rebase.resource.provider.ResourceProviderException;
import restudio.rebase.restudio.api.ReStudioApiException;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.screens.resources.ResourceOverviewScreen;
import restudio.rebase.ui.screens.resources.ResourceContainerCapabilities;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.IsoTimes;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyGroup;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class HostedResources implements ResourceBrowserContext {
    @Override public Object resourceTarget() { return server; }

    private static final int RESOURCE_SEARCH_SCAN_PAGES = 2;
    private static final int HASH_BATCH_SIZE = 64;
    private static final long HOSTED_UPDATE_HASH_LIMIT = 128L * 1024L * 1024L;
    private final ResourceMarketplaceProviderAdapter marketplace;
    private final HostedResourceApi api;
    private final ServerUiCapabilityProvider serverCapabilities;
    private final ServerModels.ClientServerView server;
    private final String serverId;
    private final String version;
    private final String loader;
    private final HostedResourceHost remoteHost;
    private final RemotelyConfigStore configStore;
    private final Consumer<ModpackSelection> modpackSelection;
    private final ResourceIndexOrchestrator resourceIndex = new ResourceIndexOrchestrator();
    private ResourceContainerProvider dependencyProvider;
    private final ResourceIdentifier identifier;
    private boolean maintainingIndex;
    private Async<ResourceIndexOrchestrator.Result> indexMaintenance;
    private volatile Async<Void> resourceUpdate;
    private boolean discoveringUpdates;
    private boolean updateDiscoveryCompleted;
    private boolean updateDiscoveryFailed;
    private Async<List<InstalledResource>> updateDiscovery;
    private final List<Consumer<ResourceBrowserContext.ResourceChange>> resourceListeners = new ArrayList<>();
    private final List<Consumer<CanonicalResourceInventory>> canonicalInventoryListeners = new ArrayList<>();
    private final Map<String, HostedResourceApi.HostedModpackCapabilities> modpackCapabilities = new LinkedHashMap<>();
    private final ResourceTasks scheduler;
    private final Set<Async<ServerModels.Backup>> resourceBackups = new LinkedHashSet<>();
    private final Set<Async<HostedResourceApi.HostedModpackJob>> modpackObservers = new LinkedHashSet<>();
    private final Set<Async<RemotePath>> worldObservers = new LinkedHashSet<>();
    private TaskScheduler.ScheduledTask pendingResourceNotification;
    private OperationFence pendingResourceNotificationFence;
    private ResourceCacheKey cacheKey;
    private ResourceDataCache dataCache;
    private String selectedProvider;
    private boolean sessionOwned;
    private volatile boolean retired;
    private String retirementReason = "Server Resources Are Unavailable";
    private long lifecycleGeneration = 1L;
    private final Map<Async<?>, SharedRequest> sharedRequests = new IdentityHashMap<>();
    private final Map<Async<?>, SharedRequest> sharedViews = new IdentityHashMap<>();
    private final Set<Async<?>> resourceRequests = new LinkedHashSet<>();

    public HostedResources(ResourceMarketplaceProviderAdapter marketplace, HostedResourceHost remoteHost) {
        this(marketplace, null, null, null, null, remoteHost, null, null, null);
    }

    public HostedResources(ResourceMarketplaceProviderAdapter marketplace, HostedResourceApi api,
                                  String serverId, String version, String loader, HostedResourceHost remoteHost) {
        this(marketplace, api, serverId, version, loader, remoteHost, null, null, null);
    }

    public HostedResources(ResourceMarketplaceProviderAdapter marketplace, HostedResourceApi api,
                                  String serverId, String version, String loader, HostedResourceHost remoteHost,
                                  RemotelyConfigStore configStore) {
        this(marketplace, api, serverId, version, loader, remoteHost, configStore, null, null);
    }

    public HostedResources(ResourceMarketplaceProviderAdapter marketplace, HostedResourceApi api,
                                  String serverId, String version, String loader, HostedResourceHost remoteHost,
                                  RemotelyConfigStore configStore, ServerUiCapabilityProvider serverCapabilities,
                                  ServerModels.ClientServerView server) {
        this(marketplace, api, serverId, version, loader, remoteHost, configStore, serverCapabilities, server, null);
    }

    public HostedResources(ResourceMarketplaceProviderAdapter marketplace, HostedResourceApi api,
                                  String serverId, String version, String loader, HostedResourceHost remoteHost,
                                  RemotelyConfigStore configStore, ServerUiCapabilityProvider serverCapabilities,
                                  ServerModels.ClientServerView server, Consumer<ModpackSelection> modpackSelection) {
        this.marketplace = marketplace;
        this.api = api;
        this.server = server == null ? serverView(serverId) : server;
        this.serverCapabilities = serverCapabilities == null
                ? api == null ? ServerUiCapabilityProvider.unavailable() : ServerUiCapabilityProvider.api(api)
                : serverCapabilities;
        this.serverId = serverId == null ? "" : serverId;
        this.version = version;
        this.loader = loader;
        this.remoteHost = Objects.requireNonNull(remoteHost);
        this.scheduler = new ResourceTasks(remoteHost.scheduler());
        this.configStore = configStore;
        this.identifier = remoteHost.screenHost() != null ? remoteHost.resourceIdentifier() : new ResourceIdentifier(configStore);
        this.modpackSelection = modpackSelection;
        this.cacheKey = resourceCacheKey();
        this.dataCache = new ResourceDataCache(cacheKey);
        if (serverCapabilities == null && api != null && !this.serverId.isBlank()) this.serverCapabilities.refresh(this.server);
        remoteHost.registerResourceContext(this);
    }

    public static ResourceType defaultResourceType(String loader) {
        return ResourceCompatibilityTokens.compatibleTokens(loader).stream().anyMatch(ResourceCompatibilityTokens::isPlugin)
                ? ResourceType.PLUGIN : ResourceType.MOD;
    }

    public static List<String> resourceDirectories(String loader) {
        return resourceDirectories(loader, "world");
    }

    public static List<String> resourceDirectories(String loader, String worldName) {
        List<String> tokens = ResourceCompatibilityTokens.compatibleTokens(loader);
        boolean mods = tokens.stream().anyMatch(ResourceCompatibilityTokens::isModded);
        boolean plugins = tokens.stream().anyMatch(ResourceCompatibilityTokens::isPlugin);
        List<String> directories = new ArrayList<>();
        if (mods && plugins) {
            directories.add("/mods");
            directories.add("/plugins");
        } else if (plugins) {
            directories.add("/plugins");
        } else {
            directories.add("/mods");
        }
        String datapackDirectory = "/" + normalizedWorldName(worldName) + "/datapacks";
        if (!directories.contains(datapackDirectory)) directories.add(datapackDirectory);
        return List.copyOf(directories);
    }

    @Override
    public boolean hasInstance() {
        return api != null && !serverId.isBlank();
    }

    @Override
    public boolean isServer() {
        return hasInstance();
    }

    @Override
    public Async<ResourceMarketplaceProvider.Details> details(ResourceMarketplaceProvider.Card resource) {
        return details(resource, captureFence());
    }

    private Async<ResourceMarketplaceProvider.Details> details(ResourceMarketplaceProvider.Card resource, OperationFence fence) {
        if (!isResourceCurrent(fence)) return staleOperation();
        if (resource == null) return Async.completed(null);
        if (marketplace == null) return Async.completed(null);
        return loadDetails(resource, fence).thenApply(details -> {
            if (!isCurrent(fence)) return null;
            if (details == null) return null;
            ResourceMarketplaceProvider.Card detailedCard = details.card() == null ? resource : details.card();
            ResourceMarketplaceProvider.Card statefulCard = installedCard(detailedCard);
            return new ResourceMarketplaceProvider.Details(statefulCard, details.body(), details.projectUrl(), details.sourceUrl(),
                    details.issuesUrl(), details.wikiUrl(), details.discordUrl(), details.license(), details.createdAt(),
                    details.updatedAt(), details.gameVersions(), details.loaders(), details.links(), details.gallery(),
                    details.websiteUrl(), details.documentationUrl(), details.licenseUrl(), details.donations(),
                    details.creators(), details.averageRating(), details.ratingCount());
        });
    }

    private Async<ResourceMarketplaceProvider.Details> loadDetails(ResourceMarketplaceProvider.Card resource,
                                                                    OperationFence fence) {
        if (!isCurrent(fence)) return staleOperation();
        return request(fence, () -> marketplace.details(resource.provider(), resource.id())).thenApply(details -> isCurrent(fence) ? details : null);
    }

    @Override
    public Async<List<ResourceMarketplaceProvider.Version>> versions(ResourceMarketplaceProvider.Card resource) {
        return versions(resource, captureFence());
    }

    @Override
    public Async<State> state(ResourceMarketplaceProvider.Card resource) {
        OperationFence fence = captureFence();
        if (!isResourceCurrent(fence)) return staleOperation();
        if (resource == null) return Async.completed(State.standard());
        return ensureInventory(fence).thenApply(ignored -> {
            ResourceIndexOrchestrator.ResolvedEntry installed = canonicalResources(resource).stream().findFirst().orElse(null);
            Mode mode = ResourceType.getTypeFromString(resource.type()) == ResourceType.MODPACK && hasLinkedModpack()
                    ? Mode.LINKED : Mode.STANDARD;
            return new State(mode, installed == null || installed.metadata() == null ? "" : Objects.requireNonNullElse(installed.metadata().versionId(), ""),
                    installed == null ? "" : installed.fileName(), hasInstance(), hasInstance() ? "" : "Server Target Is Unavailable");
        });
    }

    private Async<List<ResourceMarketplaceProvider.Version>> versions(ResourceMarketplaceProvider.Card resource, OperationFence fence) {
        if (!isResourceCurrent(fence)) return staleOperation();
        if (resource == null) return Async.completed(List.of());
        if (marketplace == null) return Async.completed(List.of());
        return request(fence, () -> marketplace.versions(resource.provider(), resource.id())).thenCompose(versions -> {
            if (!isCurrent(fence)) return staleOperation();
            return Async.completed(versions == null ? List.of()
                    : versions.stream().filter(candidate -> matchesServer(candidate, resource)).toList());
        });
    }

    @Override
    public boolean supports(ResourceMarketplaceProvider.Action action, ResourceMarketplaceProvider.Card resource) {
        if (!ensureDataCache()) return false;
        return action != null && resource != null && switch (action) {
            case INSTALL -> creationModpack(resource) || installSupported(resource);
            case UPDATE -> capabilitiesAvailable("files.read", "files.list", "files.pull", "files.rename", "files.delete")
                    && canonicalResources(resource).size() == 1 && hasUpdate(resource);
            case DELETE -> capabilitiesAvailable("files.read", "files.list", "files.delete") && hasInstalled(resource);
            case CHANGE_MODPACK -> api != null && hasInstance() && ResourceType.MODPACK == ResourceType.getTypeFromString(resource.type());
            case OPEN, SELECT -> true;
            default -> false;
        };
    }

    @Override
    public Availability availability(ActionRequest request) {
        if (!ensureDataCache()) return Availability.unavailable(retirementReason);
        if (request == null || request.action() == null || request.resource() == null) {
            return Availability.unavailable("Resource Action Is Unavailable");
        }
        if (api != null && request.action() == ResourceMarketplaceProvider.Action.INSTALL
                && ResourceType.getTypeFromString(request.resource().type()) == ResourceType.WORLD && !api.worldInstallation().available()) {
            return Availability.unavailable(api.worldInstallation().detail());
        }
        if (request.action() == ResourceMarketplaceProvider.Action.CHANGE_MODPACK) {
            HostedResourceApi.HostedModpackCapabilities capabilities = modpackCapabilities.get(request.resource().provider());
            if (capabilities == null) return Availability.unavailable("Checking Modpack Install Capability");
            HostedResourceApi.HostedModpackAvailability value = hasLinkedModpack() ? capabilities.change() : capabilities.install();
            if (value == null || !value.supported()) {
                return Availability.unavailable(value == null || value.reason() == null || value.reason().isBlank()
                        ? "Change Modpack Is Unavailable For This Server" : value.reason());
            }
        }
        return supports(request.action(), request.resource()) ? Availability.supported() : Availability.unavailable(switch (request.action()) {
            case INSTALL -> "Install Is Unavailable For This Server";
            case UPDATE -> "Update Is Unavailable For This Resource";
            case DELETE -> "Remove Is Unavailable For This Resource";
            case CHANGE_MODPACK -> "Change Modpack Requires The Modpack Install Capability";
            case OPEN -> "Open Is Unavailable";
            case SELECT -> "Selection Is Unavailable";
        });
    }

    public Async<Void> refreshModpackCapabilities(ResourceMarketplaceProvider.Card resource) {
        if (!ensureDataCache()) return staleOperation();
        if (creationModpack(resource)) {
            return Async.completed(null);
        }
        if (api == null || resource == null || ResourceType.getTypeFromString(resource.type()) != ResourceType.MODPACK) {
            return Async.completed(null);
        }
        OperationFence fence = captureFence();
        return request(fence, () -> api.getHostedModpackCapabilities(serverId, resource.provider())).thenApply(value -> {
            if (!isResourceCurrent(fence)) throw new Async.Cancellation();
            modpackCapabilities.put(resource.provider(), value == null
                    ? unavailableModpackCapabilities(resource.provider(), "Modpack Capabilities Are Unavailable") : value);
            return (Void) null;
        }).exceptionally(failure -> {
            if (!isResourceCurrent(fence) || isCancellation(failure)) throw new Async.Cancellation();
            modpackCapabilities.put(resource.provider(), unavailableModpackCapabilities(resource.provider(), failureMessage(failure)));
            return null;
        });
    }

    @Override
    public Map<String, CapabilityDescriptor> capabilities() {
        return Map.of(
                ResourceContainerCapabilities.GROUPING, configStore == null
                        ? CapabilityDescriptor.unavailable(ResourceContainerCapabilities.GROUPING, "Resource Group Storage Is Unavailable")
                        : CapabilityDescriptor.supported(ResourceContainerCapabilities.GROUPING),
                ResourceContainerCapabilities.NESTED, CapabilityDescriptor.supported(ResourceContainerCapabilities.NESTED),
                ResourceContainerCapabilities.DETACH, mutationCapability(ResourceContainerCapabilities.DETACH,
                        "Detaching Resources Requires Server File Editing", "files.read", "files.write"),
                ResourceContainerCapabilities.UPDATE_SELECTION, CapabilityDescriptor.supported(
                        ResourceContainerCapabilities.UPDATE_SELECTION),
                ResourceContainerCapabilities.BACKUP, mutationCapability(ResourceContainerCapabilities.BACKUP,
                        "Server Backups Are Unavailable", "backups.create", "backups.list"),
                ResourceContainerCapabilities.UPLOAD, CapabilityDescriptor.supported(
                        ResourceContainerCapabilities.UPLOAD));
    }

    @Override
    public void openExternal(String url) {
        if (url != null && !url.isBlank()) ScreenManager.getInstance().hostActions().openBrowser(url);
    }

    @Override
    public boolean isProxyServer() {
        return compatibilityTokens().stream().anyMatch(ResourceCompatibilityTokens::isProxy);
    }

    @Override
    public boolean supportsPlugins() {
        return compatibilityTokens().stream().anyMatch(ResourceCompatibilityTokens::isPlugin);
    }

    @Override
    public boolean supportsMods() {
        return compatibilityTokens().stream().anyMatch(ResourceCompatibilityTokens::isModded);
    }

    @Override
    public boolean supportsDeferredQuickActions() {
        return true;
    }

    @Override
    public boolean hasLinkedModpack() {
        return server != null && server.environment != null && server.environment.get("MODPACK_PROJECT_ID") != null
                && !server.environment.get("MODPACK_PROJECT_ID").isBlank();
    }

    @Override
    public String modLoader() {
        return loader;
    }

    @Override
    public String serverSoftwareType() {
        return server == null || server.software == null || server.software.isBlank() ? loader : server.software;
    }

    @Override
    public String versionId() {
        return version;
    }

    @Override
    public List<String> providerLoaderTokens(ResourceType type) {
        List<String> tokens = compatibilityTokens();
        return switch (type == null ? ResourceType.MODPACK : type) {
            case MOD -> tokens.stream().filter(ResourceCompatibilityTokens::isModded).toList();
            case PLUGIN -> tokens.stream().filter(ResourceCompatibilityTokens::isPlugin).toList();
            default -> List.of();
        };
    }

    private List<String> compatibilityTokens() {
        LinkedHashSet<String> tokens = new LinkedHashSet<>(ResourceCompatibilityTokens.compatibleTokens(loader));
        if (server != null) tokens.addAll(ResourceCompatibilityTokens.compatibleTokens(server.software));
        return List.copyOf(tokens);
    }

    @Override
    public boolean preserveUnknownResourceMetadata() {
        return true;
    }

    @Override
    public int resourceSearchScanBudget(ResourceType type) {
        return RESOURCE_SEARCH_SCAN_PAGES;
    }

    @Override
    public String normalizeCompatibilityToken(String value) {
        return ResourceCompatibilityTokens.normalize(value);
    }

    @Override
    public boolean isModdedCompatibilityToken(String value) {
        return ResourceCompatibilityTokens.isModded(value);
    }

    @Override
    public boolean isPluginCompatibilityToken(String value) {
        return ResourceCompatibilityTokens.isPlugin(value);
    }

    private boolean matchesServer(ResourceMarketplaceProvider.Version candidate, ResourceMarketplaceProvider.Card resource) {
        ResourceType type = resource == null ? ResourceType.MODPACK : ResourceType.getTypeFromString(resource.type());
        return matchesServer(candidate, type == null ? ResourceType.MODPACK : type);
    }

    private boolean matchesServer(ResourceMarketplaceProvider.Version candidate, ResourceType type) {
        if (candidate == null) return false;
        ResourceType resolvedType = type == null ? ResourceType.MODPACK : type;
        return ResourceCompatibilityTokens.matches(toOnlineVersion(candidate), providerLoaderTokens(resolvedType), minecraftVersion(), resolvedType);
    }

    private static OnlineResourceVersion toOnlineVersion(ResourceMarketplaceProvider.Version source) {
        OnlineResourceVersion result = new OnlineResourceVersion();
        result.id = source.id();
        result.name = source.name();
        result.versionNumber = source.number();
        result.versionType = source.channel();
        result.datePublished = source.publishedAt();
        result.gameVersions = source.gameVersions() == null ? List.of() : source.gameVersions().stream()
                .filter(Objects::nonNull).toList();
        result.loaders = source.loaders() == null ? List.of() : source.loaders().stream().filter(Objects::nonNull).toList();
        List<OnlineResourceVersion.VersionFile> files = new ArrayList<>();
        if (source.files() != null) {
            source.files().stream().filter(Objects::nonNull).forEach(file -> {
                OnlineResourceVersion.VersionFile mapped = new OnlineResourceVersion.VersionFile();
                mapped.id = file.id();
                mapped.filename = file.name();
                mapped.size = file.size();
                mapped.primary = file.primary();
                mapped.isServerPack = file.serverPack();
                mapped.url = file.downloadUrl();
                files.add(mapped);
            });
        }
        if (files.stream().noneMatch(file -> file.filename != null && !file.filename.isBlank())
                && source.fileName() != null && !source.fileName().isBlank()) {
            OnlineResourceVersion.VersionFile mapped = new OnlineResourceVersion.VersionFile();
            mapped.filename = source.fileName();
            mapped.size = source.fileSize();
            mapped.primary = true;
            files.add(mapped);
        }
        result.files = List.copyOf(files);
        return result;
    }

    @Override
    public String lastProvider(String key) {
        if (configStore != null && !configStore.isResourceRememberProvider()) return preferredProvider();
        if (selectedProvider != null && marketplace.providers().contains(selectedProvider)) return selectedProvider;
        if (configStore != null) {
            String remembered = configStore.getResourceBrowserLastProvider(key);
            if (remembered != null && marketplace.providers().contains(remembered)) {
                selectedProvider = remembered;
                return remembered;
            }
        }
        selectedProvider = marketplace.providers().contains(preferredProvider()) ? preferredProvider()
                : marketplace.providers().stream().findFirst().orElse(null);
        return selectedProvider;
    }

    @Override
    public void saveLastProvider(String key, String provider) {
        if (!ensureDataCache()) return;
        if (provider == null || provider.isBlank() || !marketplace.providers().contains(provider)) return;
        selectedProvider = provider;
        if (configStore == null || !configStore.isResourceRememberProvider()) return;
        configStore.setResourceBrowserLastProvider(key, provider);
        configStore.save();
    }

    @Override
    public Async<String> defaultGameVersion() {
        return Async.completed(ResourceBrowserContext.concreteGameVersion(version) ? version : "any");
    }

    @Override
    public Async<List<InstalledResource>> installedResources() {
        if (!hasInstance()) return Async.completed(List.of());
        OperationFence fence = captureFence();
        Async<List<InstalledResource>> request = canonicalResourceIndex(false, fence).thenApply(this::installedProjection);
        return view(request);
    }

    @Override
    public Async<List<InstalledResource>> discoverUpdates() {
        if (!ensureDataCache()) return staleOperation();
        if (!hasInstance()) return Async.completed(List.of());
        if (isQuickUpdateBusy()) return Async.failed(new IllegalStateException("A Resource Update Is Already Running"));
        discoveringUpdates = true;
        updateDiscoveryCompleted = false;
        updateDiscoveryFailed = false;
        Async<Void> discovery = requireComplete(maintainIndex(false, false));
        OperationFence fence = captureFence();
        ResourceDataCache cache = dataCache;
        long generation = cache.resourceIndexGeneration;
        Async<List<InstalledResource>> request = discovery.thenApply(ignored -> {
            if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
            return installedProjection(cache.canonicalResourceResult);
        });
        updateDiscovery = request;
        request.whenComplete((installed, failure) -> {
            if (updateDiscovery != request) return;
            updateDiscovery = null;
            discoveringUpdates = false;
            if (!isInventoryCurrent(fence, cache, generation)) return;
            updateDiscoveryCompleted = failure == null;
            updateDiscoveryFailed = failure != null;
            notifyResourceListeners(fence);
        });
        return view(request);
    }

    private List<InstalledResource> installedProjection(ResourceIndexOrchestrator.Result result) {
        List<ResourceIndexOrchestrator.ResolvedEntry> resources = dataCache.indexedResources;
        if (resources == null || resources.isEmpty()) resources = result == null ? List.of() : result.resources();
        if (resources == null) return List.of();
        return resources.stream().filter(resource -> resource != null && resource.metadata() != null
                && resource.metadata().projectId() != null && !resource.metadata().projectId().isBlank())
                .map(resource -> new InstalledResource(resource.metadata().provider(), resource.metadata().projectId(),
                        resource.metadata().availableUpdate() != null, installedType(resource),
                        resource.metadata().availableUpdate() == null ? "" : resource.metadata().availableUpdate().id,
                        resource.path() + ":" + Objects.requireNonNullElse(resource.metadata().versionId(), ""))).distinct().toList();
    }

    private static ResourceType installedType(ResourceIndexOrchestrator.ResolvedEntry resource) {
        String directory = directory(resource).toLowerCase(Locale.ROOT);
        String name = directory.substring(directory.lastIndexOf('/') + 1);
        for (ResourceType type : ResourceType.values()) if (Objects.equals(name, type.getDirectoryName())) return type;
        OnlineResourceVersion update = resource.metadata().availableUpdate();
        return update == null ? null : ResourceType.getTypeFromString(update.projectType);
    }

    Async<ResourceContainerProvider.UpdateCheck> checkUpdates(List<ResourceContainerUpdate.Source> selected,
                                                               BiConsumer<Integer, Integer> progress) {
        if (selected.isEmpty()) return Async.completed(new ResourceContainerProvider.UpdateCheck(Map.of(), 0, ""));
        if (isQuickUpdateBusy()) return Async.failed(new IllegalStateException("A Resource Update Is Already Running"));
        Async<ResourceIndexOrchestrator.Result> discovery = maintainIndex(false, false);
        OperationFence fence = captureFence();
        ResourceDataCache cache = dataCache;
        long generation = cache.resourceIndexGeneration;
        return view(discovery).thenApply(result -> {
            if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
            Map<String, OnlineResourceVersion> updates = new LinkedHashMap<>();
            Map<String, ResourceIndexOrchestrator.ResolvedEntry> entries = new LinkedHashMap<>();
            result.resources().forEach(entry -> entries.put(entry.path(), entry));
            int completed = 0;
            int unchecked = 0;
            for (ResourceContainerUpdate.Source source : selected) {
                ResourceIndexOrchestrator.ResolvedEntry entry = entries.get(source.file().path());
                ResourceIndexOrchestrator.ResolvedMetadata metadata = entry == null ? null : entry.metadata();
                if (!matches(source, entry) || metadata == null || metadata.provider() == null || metadata.projectId() == null
                        || metadata.versionId() == null) {
                    unchecked++;
                } else if (metadata.availableUpdate() != null) {
                    updates.put(source.file().updateKey(), metadata.availableUpdate());
                } else if (result.failures().containsKey("provider:" + resourceKey(metadata.provider(), metadata.projectId()))) {
                    unchecked++;
                }
                if (progress != null) progress.accept(++completed, selected.size());
            }
            String warning = result.failures().values().stream().distinct().limit(3).reduce((left, right) -> left + "\n" + right).orElse("");
            return new ResourceContainerProvider.UpdateCheck(updates, unchecked, warning);
        });
    }

    private static boolean matches(ResourceContainerUpdate.Source source, ResourceIndexOrchestrator.ResolvedEntry entry) {
        if (entry == null || !source.file().matches(entry.path(), installedType(entry), entry.enabled(), entry.hash())) return false;
        ResourceIndexOrchestrator.ResolvedMetadata metadata = entry.metadata();
        return source.matchesMetadata(metadata == null ? null : metadata.provider(), metadata == null ? null : metadata.projectId(),
                metadata == null ? null : metadata.versionId());
    }

    private Async<List<OnlineResourceVersion>> compatibleReleases(ResourceMarketplaceProvider.Card resource, OperationFence fence, boolean refresh) {
        ResourceType type = ResourceType.getTypeFromString(resource.type());
        String game = minecraftVersion();
        List<String> loaders = providerLoaderTokens(type);
        List<String> games = game == null || game.isBlank() ? List.of() : List.of(game);
        return request(fence, () -> refresh ? marketplace.refreshReleases(resource, loaders, games, type)
                : marketplace.releases(resource, loaders, games, type))
                .thenApply(releases -> releases.stream().filter(release -> ResourceCompatibilityTokens.matches(release, loaders, game, type)).toList());
    }

    @Override
    public boolean isQuickUpdateBusy() { return resourceUpdate != null && !resourceUpdate.isDone(); }

    private record ResourceIndexLoad(ResourceDataCache cache, long generation, Async<ResourceIndexOrchestrator.Result> request) {
    }

    private Async<ResourceIndexOrchestrator.Result> canonicalResourceIndex(boolean force, OperationFence fence) {
        ResourceIndexLoad load = loadResourceIndex(force, fence);
        return load.request().thenApply(result -> {
            if (!isInventoryCurrent(fence, load.cache(), load.generation())) throw new Async.Cancellation();
            return result;
        });
    }

    private ResourceIndexLoad loadResourceIndex(boolean force, OperationFence fence) {
        if (!isResourceCurrent(fence)) return new ResourceIndexLoad(dataCache, dataCache.resourceIndexGeneration, staleOperation());
        if (!hasInstance()) return new ResourceIndexLoad(dataCache, dataCache.resourceIndexGeneration,
                Async.completed(new ResourceIndexOrchestrator.Result(List.of(), Map.of())));
        String preferred = preferredProvider();
        ResourceUpdatePolicy policy = ResourceUpdatePolicy.from(configStore);
        String stamp = preferred + ":" + (configStore == null || configStore.isResourceAutoIdentification())
                + ":" + (configStore == null || configStore.isResourceProviderFallback()) + ":" + policy.includePrereleases();
        boolean preferenceChanged = !Objects.equals(dataCache.preferredProvider, stamp);
        if (preferenceChanged) force = true;
        if (!preferenceChanged && (!force || maintainingIndex) && dataCache.canonicalResourceRequest != null && isDataCurrent(fence)) {
            if (!dataCache.canonicalResourceRequest.isDone() || dataCache.canonicalResourceResult == null) {
                return new ResourceIndexLoad(dataCache, dataCache.resourceIndexGeneration, view(dataCache.canonicalResourceRequest));
            }
            return new ResourceIndexLoad(dataCache, dataCache.resourceIndexGeneration, Async.completed(dataCache.canonicalResourceResult));
        }
        ResourceDataCache cache = dataCache;
        cache.preferredProvider = stamp;
        if (preferenceChanged) cache.indexedResources = cache.indexedResources.stream().map(entry ->
                new ResourceIndexOrchestrator.ResolvedEntry(entry.directoryPath(), entry.fileName(), entry.size(), entry.mtime(), entry.enabled(),
                        entry.hash(), entry.murmur2(), null, entry.createdAt())).toList();
        long generation = ++cache.resourceIndexGeneration;
        cancel(cache.canonicalResourceRequest);
        cancel(cache.resourceDirectoriesRequest);
        List.copyOf(cache.resourceDirectoryRequests.values()).forEach(HostedResources::cancel);
        cache.resourceDirectoryRequests.clear();
        cache.resourceDirectoriesRequest = null;
        cancel(cache.resourceHydrationRequest);
        cache.resourceHydrationRequest = null;
        cache.resourceHydrationScheduled = false;
        cache.resourceHydrationGeneration++;
        cancel(cache.modpackProfileRequest);
        cache.modpackProfileRequest = null;
        cache.modpackProfileScheduled = false;
        cache.canonicalResourceResult = null;
        Async<ResourceIndexOrchestrator.Result> request = withCapabilities(() -> resourceDirectoriesAsync(fence)
                .thenCompose(directories -> {
                    if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
                    cache.resourceDirectorySnapshots.keySet().removeIf(path -> !directories.contains(path));
                    cache.resourceFailureMessages.keySet().removeIf(path -> !isDiscoveryFailure(path)
                            && !directories.contains(path));
                    return resourceIndex.indexPhysical(directories, resourceSource(fence, cache, generation)).thenApply(result -> {
                        if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
                        return completePhysicalIndex(result);
                    });
                }), "files.read", "files.list");
        cache.canonicalResourceRequest = request;
        request.whenComplete((result, failure) -> {
            if (!isInventoryCurrent(fence, cache, generation)) return;
            if (failure != null) {
                if (cache.canonicalResourceRequest == request) {
                    cache.canonicalResourceRequest = null;
                    cache.canonicalResourceResult = null;
                }
                return;
            }
            if (cache.canonicalResourceRequest != request) return;
            List<ResourceIndexOrchestrator.ResolvedEntry> resources = result == null ? List.of()
                    : preserveLastGoodMetadata(result.resources());
            cache.indexedResources = resources;
            cache.canonicalResourceResult = new ResourceIndexOrchestrator.Result(resources,
                    result == null ? Map.of() : result.failures());
            cache.resourceFailureMessages.keySet().removeIf(path -> !isDiscoveryFailure(path)
                    && !cache.resourceDirectorySnapshots.containsKey(path));
            if (result != null) mergeResourceFailures(result.failures());
            cache.modpackProfile = null;
            notifyResourceListeners(fence);
            if (isInventoryCurrent(fence, cache, generation)) scheduleResourceHydration(result, fence);
        });
        return new ResourceIndexLoad(cache, generation, view(request));
    }

    private boolean isInventoryCurrent(OperationFence fence, ResourceDataCache cache, long generation) {
        return cache == dataCache && cache.resourceIndexGeneration == generation && isResourceCurrent(fence)
                && fence.updatePolicy().includePrereleases() == (configStore != null && configStore.isResourceIncludePrereleases());
    }

    public static ResourceIndexOrchestrator.Result completePhysicalIndex(ResourceIndexOrchestrator.Result result) {
        if (!result.failures().isEmpty()) {
            throw new IllegalStateException("Resource Directories Could Not Be Loaded: " + result.failures());
        }
        return result;
    }

    private ResourceIndexOrchestrator.Source resourceSource(OperationFence fence, ResourceDataCache cache, long generation) {
        return new ResourceIndexOrchestrator.Source() {
            @Override
            public Async<List<ResourceIndexOrchestrator.Entry>> list(String directory) {
                if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
                return listResourceDirectory(directory, fence, cache, generation).thenApply(entries -> {
                    if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
                    Map<String, ResourceIndexOrchestrator.ResolvedEntry> previous = new LinkedHashMap<>();
                    cache.indexedResources.forEach(entry -> previous.put(entry.path(), entry));
                    List<ResourceIndexOrchestrator.Entry> mapped = ResourceIndexEntries.fromFiles(directory, entries).stream()
                            .map(entry -> autoIdentification() || maintainingIndex ? ResourceIndexEntries.forIdentification(entry) : entry).map(entry -> {
                        ResourceIndexOrchestrator.ResolvedEntry physical = new ResourceIndexOrchestrator.ResolvedEntry(entry.directoryPath(), entry.fileName(),
                                entry.size(), entry.mtime(), entry.enabled(), entry.hash(), entry.murmur2(), entry.metadata(), entry.createdAt());
                        ResourceIndexOrchestrator.ResolvedEntry retained = retainMetadata(previous.get(physical.path()), physical);
                        ResourceIndexOrchestrator.ResolvedMetadata metadata = retained.metadata();
                        if (metadata != null && "Identification Failed".equals(metadata.status())) metadata = entry.metadata();
                        return new ResourceIndexOrchestrator.Entry(entry.directoryPath(), entry.fileName(), entry.size(), entry.mtime(), entry.enabled(),
                                retained.hash(), retained.murmur2(), metadata, entry.createdAt());
                    }).toList();
                    cache.resourceDirectorySnapshots.put(directory, mapped);
                    recordResourceFailure(directory, null);
                    return mapped;
                });
            }

            @Override
            public List<ResourceIndexOrchestrator.Entry> snapshot(String directory) {
                return cache.resourceDirectorySnapshots.getOrDefault(directory, List.of());
            }

            @Override
            public Async<Map<String, ResourceIndexOrchestrator.HashResolution>> resolveHashes(
                    List<ResourceIndexOrchestrator.Entry> files) {
                List<String> paths = ResourceIndexRequests.paths(files);
                if (paths.isEmpty()) return Async.completed(Map.of());
                if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
                Map<String, ResourceIndexOrchestrator.HashResolution> hashes = new LinkedHashMap<>();
                paths.forEach(path -> hashes.put(path, null));
                boolean[] batchFailed = {false};
                List<List<String>> hashBatches = ResourceIndexRequests.batches(paths, HASH_BATCH_SIZE);
                int batchCount = hashBatches.size();
                int batchNumber = 0;
                Async<Void> batches = Async.completed(null);
                for (List<String> batch : hashBatches) {
                    int currentBatch = ++batchNumber;
                    batches = batches.thenCompose(ignored -> {
                        if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
                        Async<List<ServerModels.ResourceFileHash>> request;
                        try {
                            request = Objects.requireNonNull(request(fence, () -> api.resolveResourceFileHashes(serverId, batch)), "Resource Hash Request");
                        } catch (Throwable failure) {
                            request = Async.failed(failure);
                        }
                        return request.thenApply(values -> {
                            if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
                            ResourceIndexRequests.merge(hashes, values.stream().map(value -> new ResourceIndexRequests.HashValue(
                                    value.path, value.sha1, fingerprintValue(normalizeFingerprint(value.murmur2)))).toList());
                            return null;
                        }).handle((ignoredValue, failure) -> {
                            if (failure == null) return null;
                            if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
                            if (isCancellation(failure)) throw rethrow(failure);
                            batchFailed[0] = true;
                            cache.resourceFailureMessages.put("files.hash",
                                    "Hash Batch " + currentBatch + "/" + batchCount + " Failed: "
                                            + failureMessage(failure, "Resource Hash Resolution Failed"));
                            return null;
                        });
                    });
                }
                return batches.thenApply(ignored -> {
                    if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
                    hashes.values().removeIf(Objects::isNull);
                    if (!batchFailed[0]) cache.resourceFailureMessages.remove("files.hash");
                    return hashes;
                });
            }
        };
    }


    private boolean autoIdentification() {
        return configStore == null || configStore.isResourceAutoIdentification();
    }

    private void scheduleResourceHydration(ResourceIndexOrchestrator.Result physical, OperationFence fence) {
        if (physical == null || !isResourceCurrent(fence) || maintainingIndex || !autoIdentification()) return;
        ResourceDataCache cache = dataCache;
        long inventoryGeneration = cache.resourceIndexGeneration;
        long generation = ++cache.resourceHydrationGeneration;
        cache.resourceHydrationScheduled = true;
        scheduler.execute(() -> {
            if (!isInventoryCurrent(fence, cache, inventoryGeneration) || cache.resourceHydrationGeneration != generation) return;
            cache.resourceHydrationScheduled = false;
            hydrateResources(physical, fence, cache, inventoryGeneration);
        });
    }

    private Async<ResourceIndexOrchestrator.Result> hydrateResources(ResourceIndexOrchestrator.Result physical, OperationFence fence,
                                                                     ResourceDataCache cache, long inventoryGeneration) {
        cancel(cache.resourceHydrationRequest);
        long generation = ++cache.resourceHydrationGeneration;
        ResourceIndexOrchestrator.MetadataResolver resolver = new ResourceIndexOrchestrator.MetadataResolver() {
            @Override
            public Async<ResourceIndexOrchestrator.MetadataResolution> resolve(List<String> hashes, List<Long> fingerprints) {
                return resolveMetadata(hashes, fingerprints, fence);
            }

            @Override
            public Async<ResourceIndexOrchestrator.MetadataResolution> resolveEntries(List<ResourceIndexOrchestrator.Entry> entries) {
                return identifyResources(entries, fence);
            }
        };
        Async<ResourceIndexOrchestrator.Result> hydration = resourceIndex.hydrate(physical, resourceSource(fence, cache, inventoryGeneration), resolver);
        cache.resourceHydrationRequest = hydration;
        return hydration.handle((result, failure) -> {
            if (cache.resourceHydrationRequest != hydration || cache.resourceHydrationGeneration != generation
                    || !isInventoryCurrent(fence, cache, inventoryGeneration)) throw new Async.Cancellation();
            cache.resourceHydrationRequest = null;
            if (failure != null) {
                if (!isCancellation(failure)) cache.resourceFailureMessages.put("providers", failureMessage(failure, "Resource Provider Resolution Failed"));
                notifyResourceListeners(fence);
                throw rethrow(failure);
            }
            List<ResourceIndexOrchestrator.ResolvedEntry> resources = preserveLastGoodMetadata(result.resources());
            cache.indexedResources = resources;
            cache.canonicalResourceResult = new ResourceIndexOrchestrator.Result(resources, result.failures());
            cache.resourceFailureMessages.keySet().removeIf(path -> "providers".equals(path) || path.startsWith("provider:"));
            mergeResourceFailures(result.failures());
            notifyResourceListeners(fence);
            return cache.canonicalResourceResult;
        });
    }

    public String instanceId() {
        return serverId;
    }

    public boolean activeInventory() {
        return !canonicalInventoryListeners.isEmpty() || !resourceListeners.isEmpty();
    }

    public RemotelyConfigStore resourceConfig() {
        return configStore;
    }

    public Async<Void> maintainIndex(boolean purge) {
        return requireComplete(maintainIndex(purge, true));
    }

    private static Async<Void> requireComplete(Async<ResourceIndexOrchestrator.Result> request) {
        return request.thenApply(result -> {
            if (!result.failures().isEmpty()) throw new IllegalStateException(String.join("\n", result.failures().values()));
            return null;
        });
    }

    private Async<ResourceIndexOrchestrator.Result> maintainIndex(boolean purge, boolean retire) {
        if (!ensureDataCache()) return staleOperation();
        if (indexMaintenance != null && !indexMaintenance.isDone()) return indexMaintenance;
        clearInventoryCache(retire);
        maintainingIndex = true;
        OperationFence fence = captureFence();
        ResourceDataCache cache = dataCache;
        Async<ResourceIndexOrchestrator.Result> request = canonicalResourceInventory(true).thenCompose(inventory -> {
            if (!isCurrent(fence)) return Async.failed(new Async.Cancellation());
            List<ResourceIndexOrchestrator.Entry> files = inventory.entries().stream().map(entry -> new ResourceIndexOrchestrator.Entry(
                    entry.directoryPath(), entry.fileName(), entry.size(), entry.mtime(), entry.enabled(), entry.hash(), entry.murmur2(), null, entry.createdAt())).toList();
            return request(fence, () -> identifier.maintain(files, purge, remoteHost.scheduler())).thenCompose(ignored -> {
                if (!isCurrent(fence)) return Async.failed(new Async.Cancellation());
                return hydrateResources(cache.canonicalResourceResult, fence, cache, cache.resourceIndexGeneration);
            });
        });
        indexMaintenance = request;
        request.whenComplete((ignored, failure) -> {
            if (indexMaintenance != request) return;
            indexMaintenance = null;
            maintainingIndex = false;
        });
        return request;
    }

    private List<ResourceIndexOrchestrator.ResolvedEntry> preserveLastGoodMetadata(
            List<ResourceIndexOrchestrator.ResolvedEntry> physical) {
        Map<String, ResourceIndexOrchestrator.ResolvedEntry> previous = new LinkedHashMap<>();
        dataCache.indexedResources.stream().filter(Objects::nonNull)
                .forEach(entry -> previous.put(entry.path(), entry));
        if (previous.isEmpty() || physical == null || physical.isEmpty()) return physical == null ? List.of() : physical;
        return physical.stream().filter(Objects::nonNull).map(entry -> retainMetadata(previous.get(entry.path()), entry)).toList();
    }

    public static ResourceIndexOrchestrator.ResolvedEntry retainMetadata(ResourceIndexOrchestrator.ResolvedEntry previous,
                                                                  ResourceIndexOrchestrator.ResolvedEntry current) {
        if (current.metadata() != null && current.metadata().status() != null && !current.metadata().status().isBlank()) return current;
        if (previous == null || !previous.path().equals(current.path()) || previous.size() != current.size()
                || previous.mtime() != current.mtime()
                || previous.createdAt() > 0 && current.createdAt() > 0 && previous.createdAt() != current.createdAt()) return current;
        if (current.hash() != null && !current.hash().isBlank()
                && !normalizeHash(current.hash()).equals(normalizeHash(previous.hash()))) return current;
        if (current.murmur2() != null && !current.murmur2().equals(previous.murmur2())) return current;
        if (current.mtime() <= 0 && (current.hash() == null || current.hash().isBlank()
                || previous.hash() == null || previous.hash().isBlank())) return current;
        String hash = current.hash() == null || current.hash().isBlank() ? previous.hash() : current.hash();
        Long murmur2 = current.murmur2() == null ? previous.murmur2() : current.murmur2();
        ResourceIndexOrchestrator.ResolvedMetadata metadata = current.metadata() == null ? previous.metadata() : current.metadata();
        return new ResourceIndexOrchestrator.ResolvedEntry(current.directoryPath(), current.fileName(), current.size(),
                current.mtime(), current.enabled(), hash, murmur2, metadata, current.createdAt());
    }

    private String preferredProvider() {
        return configStore == null ? "Modrinth" : configStore.getPreferredResourceProvider();
    }

    private Async<ResourceIndexOrchestrator.MetadataResolution> resolveMetadata(List<String> hashes, List<Long> fingerprints, OperationFence fence) {
        List<ResourceIndexOrchestrator.Entry> entries = new ArrayList<>();
        if (hashes != null) hashes.forEach(hash -> entries.add(new ResourceIndexOrchestrator.Entry("", hash, 0, 0, true, hash, null)));
        if (fingerprints != null) fingerprints.forEach(value -> entries.add(new ResourceIndexOrchestrator.Entry("", "fingerprint:" + value, 0, 0, true, null, value)));
        return identifyResources(entries, fence);
    }

    private Async<ResourceIndexOrchestrator.MetadataResolution> identifyResources(List<ResourceIndexOrchestrator.Entry> entries, OperationFence fence) {
        String preferred = preferredProvider();
        boolean fallback = configStore == null || configStore.isResourceProviderFallback();
        ResourceIdentifier.Lookup lookup = new ResourceIdentifier.Lookup() {
            @Override
            public List<String> providers() {
                return prioritizeProvider(marketplace.providers(), preferred);
            }

            @Override
            public Async<Map<String, OnlineResourceVersion>> hashes(String provider, List<String> hashes) {
                AsyncResourceProvider source = marketplace.source(provider);
                if (source == null) return Async.failed(new IllegalStateException("Resource Provider Is Unavailable"));
                return source.supportsHashLookup() ? request(fence, () -> marketplace.searchByHashes(provider, hashes)) : Async.completed(Map.of());
            }

            @Override
            public Async<Map<String, OnlineResourceVersion>> fingerprints(String provider, List<Long> fingerprints) {
                AsyncResourceProvider source = marketplace.source(provider);
                if (source == null) return Async.failed(new IllegalStateException("Resource Provider Is Unavailable"));
                return source.supportsFingerprintLookup() ? request(fence, () -> marketplace.searchByFingerprints(provider, fingerprints)) : Async.completed(Map.of());
            }
        };
        return request(fence, () -> identifier.identify(entries, lookup)).thenCompose(outcomes -> {
            if (!preferred.equals(preferredProvider())) return Async.failed(new Async.Cancellation());
            if (fallback != (configStore == null || configStore.isResourceProviderFallback())) return Async.failed(new Async.Cancellation());
            Map<String, ResourceIndexMatch> matches = new LinkedHashMap<>();
            Map<String, String> failures = new LinkedHashMap<>();
            Map<String, ResourceIndexOrchestrator.ResolvedMetadata> unresolved = new LinkedHashMap<>();
            for (ResourceIndexOrchestrator.Entry entry : entries) {
                ResourceIdentifier.Outcome outcome = outcomes.get(ResourceIdentifier.path(entry));
                failures.putAll(outcome.failures());
                ResourceIdentifier.Match match = outcome.preferred(preferred, fallback);
                if (match != null) {
                    if (entry.hash() != null && !entry.hash().isBlank()) {
                        mergeProviderMatches(matches, match.provider(), Map.of(entry.hash(), match.version()), false);
                    }
                    if (entry.murmur2() != null) {
                        mergeProviderMatches(matches, match.provider(), Map.of(entry.murmur2().toString(), match.version()), true);
                    }
                } else {
                    ResourceIndexOrchestrator.ResolvedMetadata value = new ResourceIndexOrchestrator.ResolvedMetadata(null, null, null, null,
                            null, null, List.of(), null, null, null, null, outcome.failures().isEmpty() ? "Not Identified" : "Identification Failed");
                    if (entry.hash() != null && !entry.hash().isBlank()) unresolved.put(ResourceIndexOrchestrator.hashKey(entry.hash()), value);
                    if (entry.murmur2() != null) unresolved.putIfAbsent(ResourceIndexOrchestrator.fingerprintKey(entry.murmur2()), value);
                }
            }
            return resolveMetadata(matches, failures, fence).thenApply(result -> {
                if (!preferred.equals(preferredProvider())) throw new Async.Cancellation();
                if (fallback != (configStore == null || configStore.isResourceProviderFallback())) throw new Async.Cancellation();
                unresolved.putAll(result.metadata());
                return new ResourceIndexOrchestrator.MetadataResolution(unresolved, result.failures());
            });
        });
    }

    public Async<Void> retryIdentification(List<ResourceContainerItem> resources) {
        return maintainIndex(false);
    }

    private Async<ResourceIndexOrchestrator.MetadataResolution> resolveMetadata(
            Map<String, ResourceIndexMatch> matches, Map<String, String> lookupFailures, OperationFence fence) {
        ResourceUpdatePolicy policy = ResourceUpdatePolicy.from(configStore);
        Map<String, ResourceIndexMatch> projects = new LinkedHashMap<>();
        Map<String, List<String>> projectKeys = new LinkedHashMap<>();
        if (matches != null) {
            matches.forEach((key, match) -> {
                if (match == null || match.version() == null || match.version().projectId == null
                        || match.version().projectId.isBlank()) return;
                String projectKey = resourceKey(match.provider(), match.version().projectId);
                projects.putIfAbsent(projectKey, match);
                projectKeys.computeIfAbsent(projectKey, ignored -> new ArrayList<>()).add(key);
            });
        }
        Map<String, ResourceIndexOrchestrator.ResolvedMetadata> resolved = new LinkedHashMap<>();
        Map<String, String> failures = new LinkedHashMap<>();
        if (lookupFailures != null) failures.putAll(lookupFailures);
        Async<Void> sequence = Async.completed(null);
        for (Map.Entry<String, ResourceIndexMatch> entry : projects.entrySet()) {
            String projectKey = entry.getKey();
            ResourceIndexMatch match = entry.getValue();
            sequence = sequence.thenCompose(ignored -> resolveProject(match, fence)
                    .thenApply(result -> {
                        requireUpdatePolicy(fence);
                        ResourceMarketplaceProvider.Details detail = result.details().value();
                        List<OnlineResourceVersion> available = result.versions().value();
                        ResourceMarketplaceProvider.Card card = detail == null ? null : detail.card();
                        String typeValue = card == null || card.type() == null || card.type().isBlank()
                                ? match.version().projectType : card.type();
                        ResourceType type = ResourceType.getTypeFromString(typeValue);
                        for (String key : projectKeys.getOrDefault(projectKey, List.of())) {
                            ResourceIndexMatch exact = matches.get(key);
                            OnlineResourceVersion installed = exact.version();
                            List<OnlineResourceVersion> releases = withInstalledRelease(available, installed.id, installed);
                            if (releases != available) marketplace.retainRelease(releaseCard(exact, card), installed);
                            OnlineResourceVersion update = ResourceReleaseSelection.latest(releases, installed.id,
                                    exact.version().versionNumber, new UpdatePolicy(policy.includePrereleases()), type).orElse(null);
                            ResourceIndexOrchestrator.ResolvedMetadata metadata = new ResourceIndexOrchestrator.ResolvedMetadata(
                                    exact.provider(), exact.version().projectId, exact.version().id, exact.version().versionNumber,
                                    card == null ? exact.version().name : card.title(),
                                    card == null ? null : card.description(), card == null ? List.of() : card.authors(),
                                    card == null || card.gameVersions() == null ? null : String.join(", ", card.gameVersions()),
                                    card == null ? null : card.iconUrl(), update);
                            resolved.put(key, metadata);
                        }
                        String failure = metadataFailure(result);
                        if (failure != null) failures.put("provider:" + projectKey, failure);
                        return null;
                    }));
        }
        return sequence.thenApply(ignored -> new ResourceIndexOrchestrator.MetadataResolution(resolved, failures));
    }

    private Async<MetadataResult> resolveProject(ResourceIndexMatch match, OperationFence fence) {
        Async<ResourceMarketplaceProvider.Details> details;
        try {
            details = Objects.requireNonNull(request(fence, () -> marketplace.details(match.provider(), match.version().projectId)),
                    "Resource Details Request");
        } catch (Throwable failure) {
            details = Async.failed(failure);
        }
        return details.handle((value, failure) -> new OperationResult<>(value, failure)).thenCompose(detailsResult -> {
            if (detailsResult.failure() instanceof Async.Cancellation) return Async.failed(detailsResult.failure());
            ResourceMarketplaceProvider.Details detail = detailsResult.value();
            ResourceMarketplaceProvider.Card resource = releaseCard(match, detail == null ? null : detail.card());
            Async<List<OnlineResourceVersion>> versions;
            try {
                versions = compatibleReleases(resource, fence, maintainingIndex);
            } catch (Throwable failure) {
                versions = Async.failed(failure);
            }
            return versions.handle((available, failure) -> new OperationResult<>(
                            available == null ? List.<OnlineResourceVersion>of() : available, failure))
                    .thenCompose(versionsResult -> {
                        if (versionsResult.failure() instanceof Async.Cancellation) return Async.failed(versionsResult.failure());
                        return Async.completed(new MetadataResult(detailsResult, versionsResult));
                    });
        });
    }

    private static ResourceMarketplaceProvider.Card releaseCard(ResourceIndexMatch match, ResourceMarketplaceProvider.Card card) {
        if (card != null) return card;
        OnlineResourceVersion installed = match.version();
        return new ResourceMarketplaceProvider.Card(match.provider(), installed.projectId, installed.projectId, installed.projectType,
                installed.name, "", List.of(), 0, 0, null, null, true, false);
    }

    private static List<OnlineResourceVersion> withInstalledRelease(List<OnlineResourceVersion> releases, String installedId,
                                                                    OnlineResourceVersion exact) {
        if (exact == null || ResourceReleaseSelection.installed(releases, installedId).isPresent()
                || ResourceReleaseSelection.installed(List.of(exact), installedId).isEmpty()) return releases;
        List<OnlineResourceVersion> choices = new ArrayList<>(releases);
        choices.add(exact);
        return choices;
    }

    private static String metadataFailure(MetadataResult result) {
        String detailsFailure = result.details().failure() == null ? null
                : "Details: " + failureMessage(result.details().failure(), "Unavailable");
        String versionsFailure = result.versions().failure() == null ? null
                : "Versions: " + failureMessage(result.versions().failure(), "Unavailable");
        if (detailsFailure == null) return versionsFailure;
        if (versionsFailure == null) return detailsFailure;
        return detailsFailure + ". " + versionsFailure;
    }

    private void mergeResourceFailures(Map<String, String> failures) {
        if (failures == null) return;
        dataCache.resourceFailureMessages.putAll(failures);
    }

    public static void mergeProviderMatches(Map<String, ResourceIndexMatch> matches, String provider,
                                     Map<String, OnlineResourceVersion> values, boolean fingerprint) {
        if (values == null) return;
        values.forEach((key, version) -> {
            if (version == null || version.projectId == null || version.projectId.isBlank()) return;
            String normalized = fingerprint ? ResourceIndexOrchestrator.fingerprintKey(fingerprintValue(key))
                    : ResourceIndexOrchestrator.hashKey(normalizeHash(key));
            if (!normalized.isBlank()) matches.putIfAbsent(normalized, new ResourceIndexMatch(provider, version));
        });
    }

    private static long modifiedAt(String value) {
        if (value == null || value.isBlank()) return 0L;
        try {
            Long parsed = IsoTimes.millis(value);
            return parsed == null ? 0L : parsed;
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    public Map<String, List<String>> resourceGroups() {
        if (configStore == null) return Map.of();
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (RemotelyGroup group : configStore.getInstanceGroups(resourceGroupContext(serverId))) {
            if (group != null && !group.name().isBlank() && !group.members().isEmpty()) {
                groups.put(group.name(), group.members());
            }
        }
        return groups;
    }

    public void saveResourceGroups(Map<String, List<String>> groups) {
        if (!ensureDataCache()) return;
        if (configStore == null) return;
        List<RemotelyGroup> values = new ArrayList<>();
        int index = 0;
        if (groups != null) {
            for (Map.Entry<String, List<String>> entry : groups.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null || entry.getValue().isEmpty()) continue;
                values.add(new RemotelyGroup("resource-" + index++, entry.getKey(), entry.getValue()));
            }
        }
        configStore.setInstanceGroups(resourceGroupContext(serverId), values);
        configStore.save();
    }

    public Async<Void> createResourceBackup(String name) {
        return createResourceBackup(name, captureFence(), null).thenApply(backup -> null);
    }

    private Async<ServerModels.Backup> createResourceBackup(String name, OperationFence fence, Consumer<String> progress) {
        return withCapabilities(() -> {
            if (!isCurrent(fence)) return staleOperation();
            Async<ServerModels.Backup> backup = awaitResourceBackup(api, serverId, name, scheduler, () -> isResourceCurrent(fence), progress);
            resourceBackups.add(backup);
            backup.whenComplete((ignored, failure) -> resourceBackups.remove(backup));
            return backup;
        }, "backups.create", "backups.list");
    }

    public static Async<Void> awaitResourceBackup(RemotelyServerApi api, String serverId, String name,
                                                  TaskScheduler scheduler, BooleanSupplier current) {
        return awaitResourceBackup(api, serverId, name, scheduler, current, null).thenApply(backup -> null);
    }

    private static Async<ServerModels.Backup> awaitResourceBackup(RemotelyServerApi api, String serverId, String name, TaskScheduler scheduler,
                                                                  BooleanSupplier current, Consumer<String> progress) {
        BackupOperations.CreateRequest request = new BackupOperations.CreateRequest(UUID.randomUUID().toString(), serverId, name, List.of(), false);
        return BackupCreation.await(request, () -> api.createBackup(request), () -> api.observeCreate(request),
                () -> api.getBackups(serverId), scheduler, current, progress);
    }

    public Async<Boolean> detachResource(String path) {
        OperationFence fence = captureFence();
        if (!isResourceCurrent(fence)) return staleOperation();
        if (path == null || path.isBlank()) return Async.completed(false);
        return withCapabilities(() -> ensureModpackProfile().thenCompose(profile -> {
            if (profile == null || !profile.owns(path)) return Async.completed(false);
            ModpackProfile detached = profile.detach(path);
            return request(fence, () -> serverCapabilities.writeFile(server, ".meta/modpack-profile.json", detached.json())).thenApply(ignored -> {
                clearInventoryCache();
                notifyResourceListeners(captureFence());
                return true;
            });
        }), "files.read", "files.write");
    }

    @Override
    public synchronized void addResourceListener(Consumer<ResourceBrowserContext.ResourceChange> listener) {
        if (listener != null && !resourceListeners.contains(listener)) resourceListeners.add(listener);
    }

    @Override
    public synchronized void removeResourceListener(Consumer<ResourceBrowserContext.ResourceChange> listener) {
        resourceListeners.remove(listener);
    }

    public synchronized void addCanonicalInventoryListener(Consumer<CanonicalResourceInventory> listener) {
        if (listener != null && !canonicalInventoryListeners.contains(listener)) canonicalInventoryListeners.add(listener);
    }

    public synchronized void removeCanonicalInventoryListener(Consumer<CanonicalResourceInventory> listener) {
        canonicalInventoryListeners.remove(listener);
    }

    public Async<CanonicalResourceInventory> canonicalResourceInventory(boolean force) {
        OperationFence fence = captureFence();
        ResourceIndexLoad load = loadResourceIndex(force, fence);
        ResourceDataCache cache = load.cache();
        long generation = load.generation();
        return load.request().thenApply(result -> {
            if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
            List<ResourceIndexOrchestrator.ResolvedEntry> resources = dataCache.indexedResources;
            if (resources.isEmpty() && result != null && !result.resources().isEmpty()) resources = result.resources();
            if (!isResourceCurrent(fence)) throw new Async.Cancellation();
            scheduleModpackProfile(resources, fence);
            if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
            return new CanonicalResourceInventory(resources, dataCache.modpackProfile, canonicalFailures(result));
        });
    }

    private void scheduleModpackProfile(List<ResourceIndexOrchestrator.ResolvedEntry> resources, OperationFence fence) {
        if (!hasInstance() || !isResourceCurrent(fence) || dataCache.modpackProfile != null
                || dataCache.modpackProfileRequest != null || dataCache.modpackProfileScheduled) return;
        ResourceDataCache cache = dataCache;
        long generation = cache.resourceIndexGeneration;
        cache.modpackProfileScheduled = true;
        scheduler.execute(() -> {
            if (!isInventoryCurrent(fence, cache, generation)) return;
            Async<ModpackProfile> request;
            try {
                request = canonicalModpackProfile(resources, fence);
            } catch (Throwable failure) {
                recordResourceFailure(".meta/modpack-profile.json", failure);
                request = Async.completed(null);
            }
            cache.modpackProfileRequest = request;
            request.whenComplete((profile, failure) -> {
                if (!isInventoryCurrent(fence, cache, generation)) return;
                if (failure != null) {
                    Throwable cause = ResourceProviderException.unwrap(failure);
                    if (!(cause instanceof Async.Cancellation)) {
                        recordResourceFailure(".meta/modpack-profile.json", cause);
                    }
                }
                notifyResourceListeners(fence);
            });
        });
    }

    private List<ResourceFailure> canonicalFailures(ResourceIndexOrchestrator.Result result) {
        Map<String, String> values = new LinkedHashMap<>();
        if (result != null) values.putAll(result.failures());
        dataCache.resourceFailureMessages.forEach(values::putIfAbsent);
        return values.entrySet().stream().map(entry -> new ResourceFailure(entry.getKey(), entry.getValue())).toList();
    }

    private Async<ModpackProfile> canonicalModpackProfile(List<ResourceIndexOrchestrator.ResolvedEntry> resources, OperationFence fence) {
        if (!isResourceCurrent(fence)) return staleOperation();
        if (!hasInstance()) return Async.completed(null);
        if (dataCache.modpackProfile != null) return Async.completed(dataCache.modpackProfile);
        if (dataCache.modpackProfileRequest != null) return dataCache.modpackProfileRequest;
        ResourceDataCache cache = dataCache;
        long generation = cache.resourceIndexGeneration;
        return request(fence, () -> api.resourceProfile(serverId)).handle((content, failure) -> {
            if (!isInventoryCurrent(fence, cache, generation)) throw new Async.Cancellation();
            if (failure != null) {
                Throwable cause = ResourceProviderException.unwrap(failure);
                if (cause instanceof Async.Cancellation cancellation) throw cancellation;
                dataCache.modpackProfile = null;
                recordResourceFailure(".meta/modpack-profile.json", new IllegalStateException("Modpack Profile Is Unavailable"));
                return null;
            }
            if (content == null || content.isBlank()) {
                dataCache.modpackProfile = null;
                recordResourceFailure(".meta/modpack-profile.json", null);
                return null;
            }
            ModpackProfile profile = profile(content, resources, server);
            dataCache.modpackProfile = profile;
            recordResourceFailure(".meta/modpack-profile.json", null);
            return profile;
        });
    }

    public void addCapabilityListener(Runnable listener) {
        serverCapabilities.addCapabilityListener(listener);
    }

    public void removeCapabilityListener(Runnable listener) {
        serverCapabilities.removeCapabilityListener(listener);
    }

    @Override
    public Async<Void> action(ResourceMarketplaceProvider.Action action, ResourceMarketplaceProvider.Card resource,
                              ResourceMarketplaceProvider.Version version, Runnable refreshed) {
        if (action == null || resource == null) return Async.failed(new IllegalArgumentException("Resource Action Is Unavailable"));
        OperationFence fence = captureFence();
        if (!isCurrent(fence)) return staleOperation();
        return switch (action) {
            case INSTALL -> install(resource, version, null, refreshed, fence);
            case UPDATE -> update(resource, version, null, refreshed, fence);
            case DELETE -> delete(resource, refreshed, fence);
            case CHANGE_MODPACK -> changeModpack(resource, version, refreshed, fence);
            case OPEN -> details(resource, fence).thenApply(loaded -> {
                if (!isCurrent(fence)) return null;
                String url = loaded == null ? "" : loaded.projectUrl();
                if (url == null || url.isBlank()) throw new IllegalStateException("Resource Link Is Unavailable");
                openExternal(url);
                return null;
            });
            case SELECT -> Async.completed(null);
            default -> Async.failed(new UnsupportedOperationException("Managed Resource Actions Are Unavailable For This Host"));
        };
    }

    @Override
    public Async<Void> action(ActionRequest request, Runnable refreshed) {
        if (request == null) return Async.failed(new IllegalArgumentException("Resource Action Is Unavailable"));
        OperationFence fence = captureFence();
        if (!isCurrent(fence)) return staleOperation();
        return switch (request.action()) {
            case INSTALL -> install(request.resource(), request.version(), request.file(), refreshed, fence);
            case UPDATE -> update(request.resource(), request.version(), request.file(), refreshed, fence);
            case CHANGE_MODPACK -> changeModpack(request.resource(), request.version(), request.file(), refreshed, fence);
            default -> action(request.action(), request.resource(), request.version(), refreshed);
        };
    }

    private Async<Void> changeModpack(ResourceMarketplaceProvider.Card resource, ResourceMarketplaceProvider.Version selected,
                                      Runnable refreshed, OperationFence fence) {
        return changeModpack(resource, selected, null, refreshed, fence);
    }

    private Async<Void> changeModpack(ResourceMarketplaceProvider.Card resource, ResourceMarketplaceProvider.Version selected,
                                      ResourceMarketplaceProvider.VersionFile file, Runnable refreshed, OperationFence fence) {
        if (api == null || !hasInstance()) return Async.failed(new UnsupportedOperationException("Change Modpack Is Unavailable For This Server"));
        return latestVersion(resource, selected, fence).thenCompose(version -> request(fence, () -> api.getHostedModpackCapabilities(serverId, resource.provider()))
                .thenCompose(capabilities -> {
                    if (capabilities == null) {
                        return Async.failed(new IllegalStateException("Modpack Capabilities Are Unavailable"));
                    }
                    modpackCapabilities.put(resource.provider(), capabilities);
                    boolean linked = hasLinkedModpack();
                    HostedResourceApi.HostedModpackAvailability availability = linked ? capabilities.change() : capabilities.install();
                    if (availability == null || !availability.supported()) {
                        String reason = availability == null || availability.reason() == null || availability.reason().isBlank()
                                ? "Change Modpack Is Unavailable For This Server" : availability.reason();
                        return Async.failed(new UnsupportedOperationException(reason));
                    }
                    HostedResourceApi.HostedModpackRequest request = new HostedResourceApi.HostedModpackRequest(
                            resource.provider(), resource.id(), version.id(), file == null ? null : file.id(), version.number(), null, this.version,
                            loader, null, server == null ? null : server.dockerImage, UUID.randomUUID().toString());
                    Notification progress = progressNotification(linked ? "Changing Modpack" : "Installing Modpack");
                    Async<HostedResourceApi.HostedModpackJob> preflight = capabilities.preflight() != null
                            && capabilities.preflight().supported()
                            ? request(fence, () -> api.preflightHostedModpack(serverId, request)).thenCompose(job -> awaitModpackJob(job, progress, fence))
                            : Async.completed(null);
                    return preflight.thenCompose(ignored -> {
                        updateModpackProgress(progress, "Preparing Server", 0);
                        Async<HostedResourceApi.HostedModpackJob> operation = linked
                                ? request(fence, () -> api.changeHostedModpack(serverId, request)) : request(fence, () -> api.installHostedModpack(serverId, request));
                        return operation.thenCompose(job -> awaitModpackJob(job, progress, fence));
                    }).thenCompose(job -> {
                        if (!isCurrent(fence)) return Async.completed(null);
                        if (server != null) {
                            if (server.environment == null) server.environment = new LinkedHashMap<>();
                            server.environment.put("MODPACK_PROVIDER", resource.provider());
                            server.environment.put("MODPACK_PROJECT_ID", resource.id());
                            server.environment.put("MODPACK_VERSION_ID", version.id());
                            server.environment.put("MODPACK_VERSION_NUMBER", version.number());
                        }
                        return refreshCanonicalInventory(fence).thenApply(ignored -> {
                            progress.update().message(linked ? "Modpack Changed" : "Modpack Installed")
                                    .description(resource.title()).type(Notification.Type.SUCCESS).loading(false)
                                    .autoSlideOut(true).progress(100, 100).commit();
                            if (refreshed != null) refreshed.run();
                            notifyResourceListeners(fence);
                            return (Void) null;
                        });
                    }).whenComplete((ignored, failure) -> {
                        if (failure == null) return;
                        if (isCancellation(failure)) {
                            progress.update().message(linked ? "Modpack Change Cancelled" : "Modpack Installation Cancelled")
                                    .type(Notification.Type.INFO).loading(false).autoSlideOut(true).action(null).commit();
                            return;
                        }
                        progress.update().message(linked ? "Change Failed" : "Installation Failed")
                                .description(failureMessage(failure)).cause(failure).type(Notification.Type.ERROR).loading(false)
                                .autoSlideOut(true).commit();
                    });
                }));
    }

    private Async<HostedResourceApi.HostedModpackJob> awaitModpackJob(
            HostedResourceApi.HostedModpackJob job, Notification progress, OperationFence fence) {
        Async<HostedResourceApi.HostedModpackJob> result = Async.pending();
        synchronized (this) { modpackObservers.add(result); }
        result.whenComplete((value, failure) -> { synchronized (this) { modpackObservers.remove(result); } });
        pollModpackJob(job, progress, fence, result);
        return result;
    }

    public Async<Void> unlockModpack(String provider) {
        if (api == null || !hasInstance() || provider == null || provider.isBlank()) {
            return Async.failed(new UnsupportedOperationException("Unlock Modpack Is Unavailable For This Server"));
        }
        OperationFence fence = captureFence();
        return request(fence, () -> api.getHostedModpackCapabilities(serverId, provider)).thenCompose(capabilities -> {
            HostedResourceApi.HostedModpackAvailability availability = capabilities == null ? null : capabilities.unlock();
            if (availability == null || !availability.supported()) {
                String reason = availability == null || availability.reason() == null || availability.reason().isBlank()
                        ? "Unlock Modpack Is Unavailable For This Server" : availability.reason();
                return Async.failed(new UnsupportedOperationException(reason));
            }
            return request(fence, () -> api.unlockHostedModpack(serverId, provider, UUID.randomUUID().toString()))
                    .thenCompose(job -> awaitModpackJob(job, null, fence)).thenCompose(job -> {
                        if (server != null && server.environment != null) {
                            server.environment.remove("MODPACK_PROVIDER");
                            server.environment.remove("MODPACK_PROJECT_ID");
                            server.environment.remove("MODPACK_VERSION_ID");
                            server.environment.remove("MODPACK_VERSION_NUMBER");
                        }
                        return refreshCanonicalInventory(fence).thenApply(ignored -> {
                            notifyResourceListeners(fence);
                            return null;
                        });
                    });
        });
    }

    private void pollModpackJob(HostedResourceApi.HostedModpackJob job, Notification progress,
                                OperationFence fence, Async<HostedResourceApi.HostedModpackJob> result) {
        if (result.isDone()) return;
        if (!isCurrent(fence)) {
            result.fail(new IllegalStateException("Server Context Changed"));
            return;
        }
        if (job == null || job.id() == null || job.id().isBlank()) {
            result.fail(new IllegalStateException("Modpack Job Is Unavailable"));
            return;
        }
        String status = job.status() == null ? "" : job.status().toLowerCase(Locale.ROOT);
        if (progress != null) updateModpackProgress(progress, modpackJobDescription(job), job.progress());
        if (status.equals("completed") || status.equals("complete") || status.equals("succeeded") || status.equals("success")) {
            result.complete(job);
            return;
        }
        if (status.equals("failed") || status.equals("error") || status.equals("cancelled") || status.equals("canceled")) {
            result.fail(new IllegalStateException(job.error() == null || job.error().isBlank() ? "Modpack Operation Failed" : job.error()));
            return;
        }
        scheduler.schedule(() -> {
            if (result.isDone()) return;
            if (!isCurrent(fence)) { result.fail(new Async.Cancellation()); return; }
            request(fence, () -> api.getHostedModpackJob(job.id())).whenComplete((next, failure) -> {
                if (failure != null) result.fail(failure);
                else pollModpackJob(next, progress, fence, result);
            });
        }, Duration.ofSeconds(1));
    }

    private static Notification progressNotification(String message) {
        return new Notification.Builder().message(message).description("Checking Server")
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).progress(0, 100).build();
    }

    private static void updateModpackProgress(Notification notification, String description, int progress) {
        if (progress >= 0) notification.updateProgress(description, Math.min(progress, 100), 100);
        else notification.update().description(description).commit();
    }

    private static String modpackJobDescription(HostedResourceApi.HostedModpackJob job) {
        String operation = job.operation() == null ? "Modpack" : switch (job.operation().toLowerCase(Locale.ROOT)) {
            case "preflight" -> "Checking Downloads";
            case "install" -> "Installing Modpack";
            case "change" -> "Changing Modpack";
            default -> "Preparing Server";
        };
        return operation;
    }

    private static String failureMessage(Throwable failure) {
        return failureMessage(failure, "Modpack Operation Failed");
    }

    private static String failureMessage(Throwable failure, String fallback) {
        Throwable current = ResourceProviderException.unwrap(failure);
        String message = current == null ? null : current.getMessage();
        if (message == null || message.isBlank()) message = failure == null ? null : failure.getMessage();
        return message == null || message.isBlank() ? fallback : message;
    }

    private static boolean isCancellation(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof Async.Cancellation) return true;
            if (current.getCause() == current) break;
            current = current.getCause();
        }
        return false;
    }

    private static RuntimeException rethrow(Throwable failure) {
        return failure instanceof RuntimeException exception ? exception : new IllegalStateException(failure);
    }

    private HostedResourceApi.HostedModpackCapabilities unavailableModpackCapabilities(String provider, String reason) {
        HostedResourceApi.HostedModpackAvailability unavailable =
                new HostedResourceApi.HostedModpackAvailability(false, reason, "");
        return new HostedResourceApi.HostedModpackCapabilities(serverId, provider, false,
                unavailable, unavailable, unavailable, unavailable);
    }

    @Override
    public ResourceContainerProvider dependencyProvider() {
        if (dependencyProvider == null && remoteHost.screenHost() != null) {
            dependencyProvider = new HostedResourceProvider(remoteHost, server, marketplace, this);
        }
        return dependencyProvider;
    }

    @Override
    public Async<OnlineResourceVersion> actionVersion(ResourceMarketplaceProvider.Card resource, ResourceType type) {
        OperationFence fence = captureFence();
        return request(fence, () -> marketplace.latestRelease(resource, providerLoaderTokens(type),
                versionId() == null || versionId().isBlank() ? List.of() : List.of(versionId()), type));
    }

    @Override
    public OnlineResourceVersion availableUpdate(ResourceMarketplaceProvider.Card resource, ResourceType type) {
        if (!isResourceCurrent(captureFence())) return null;
        List<ResourceIndexOrchestrator.ResolvedEntry> installed = canonicalResources(resource).stream()
                .filter(value -> installedType(value) == type).toList();
        if (installed.size() != 1) return null;
        ResourceIndexOrchestrator.ResolvedMetadata metadata = installed.getFirst().metadata();
        OnlineResourceVersion update = metadata.availableUpdate();
        if (update == null || update.id == null || update.id.isBlank() || !resource.id().equals(update.projectId)
                || update.id.equals(metadata.versionId())
                || !ResourceCompatibilityTokens.matches(update, providerLoaderTokens(type), versionId(), type)) return null;
        return marketplace.retainRelease(resource, update);
    }

    public Async<Void> installDependency(ResourceContainerItem resource, OnlineResourceVersion version) {
        OperationFence fence = captureFence();
        ResourceMarketplaceProvider.Card card = new ResourceMarketplaceProvider.Card(resource.getProviderName(), version.projectId, null,
                resource.getType().getModrinthProjectType(), resource.getName(), "", List.of(), 0, 0, null, null, false, false);
        OnlineResourceVersion.VersionFile file = version.files == null ? null : version.files.stream().filter(Objects::nonNull)
                .filter(value -> value.primary).findFirst().or(() -> version.files.stream().filter(Objects::nonNull).findFirst()).orElse(null);
        if (file == null || file.filename == null || file.filename.isBlank()) return Async.failed(new IllegalStateException("Resource Download Is Unavailable"));
        return withCapabilities(() -> resourceDirectoriesAsync(fence)
                .thenCompose(ignored -> request(fence, () -> marketplace.source(card.provider()).getDirectFileURLAsync(version, file)))
                .thenCompose(url -> {
                    if (!isCurrent(fence)) return Async.failed(new Async.Cancellation());
                    if (url == null || url.isBlank()) return Async.failed(new IllegalStateException("Resource Download Is Unavailable"));
                    return pullFile(url, resourceDirectory(card), file.filename, fence);
                })).thenRun(this::invalidateFileCache);
    }

    private Async<Void> install(ResourceMarketplaceProvider.Card resource, ResourceMarketplaceProvider.Version selected,
                                ResourceMarketplaceProvider.VersionFile selectedFile, Runnable refreshed, OperationFence fence) {
        if (creationModpack(resource)) {
            return latestVersion(resource, selected, fence).thenCompose(version -> resolveDownload(resource, version, selectedFile, fence).thenApply(download -> {
                if (!isCurrent(fence)) return null;
                String selectedLoader = version.loaders() == null || version.loaders().isEmpty() ? "" : version.loaders().getFirst();
                selectedLoader = selectedLoader == null ? "" : selectedLoader.replace("-", "").replace("_", "").toUpperCase(Locale.ROOT);
                String minecraftVersion = version.gameVersions() == null ? "" : version.gameVersions().stream()
                        .filter(value -> value != null && value.matches("[0-9]+\\.[0-9]+(?:\\.[0-9]+)?"))
                        .findFirst().orElse("");
                if (!Set.of("FABRIC", "FORGE", "NEOFORGE", "QUILT").contains(selectedLoader) || minecraftVersion.isBlank()) {
                    throw new IllegalStateException("This Modpack Version Has No Server Software");
                }
                modpackSelection.accept(new ModpackSelection(resource.title() + " Server", resource.provider(), resource.id(),
                        version.id(), version.number(), selectedLoader, minecraftVersion, download.url()));
                if (refreshed != null) refreshed.run();
                return null;
            }));
        }
        if (!installEligible(resource)) {
            return Async.failed(new UnsupportedOperationException("Resource Install Is Unavailable For This Server"));
        }
        return withCapabilities(() -> resourceDirectoriesAsync(fence).thenCompose(ignored -> installVersion(resource, selected, fence)
                .thenCompose(version -> resolveDownload(resource, version, selectedFile, fence).thenCompose(download ->
                        pullFile(download.url(), resourceDirectory(resource), download.filename(), fence))))
                .thenCompose(ignored -> refreshCanonicalInventory(fence)).thenApply(ignored -> {
                    if (!isCurrent(fence)) return null;
                    if (refreshed != null) refreshed.run();
                    return null;
                }), "files.read", "files.list", "files.pull");
    }

    public Async<RemotePath> installWorld(ResourceMarketplaceProvider.Card resource, ResourceMarketplaceProvider.Version selected,
                                   String name, boolean replace) {
        if (api != null && !api.worldInstallation().available()) return Async.failed(new UnsupportedOperationException(api.worldInstallation().detail()));
        if (!hasInstance() || resource == null || ResourceType.getTypeFromString(resource.type()) != ResourceType.WORLD
                || !marketplace.supportsType(resource.provider(), ResourceType.WORLD)) {
            return Async.failed(new UnsupportedOperationException("World Installation Is Unavailable"));
        }
        OperationFence fence = captureFence();
        return withCapabilities(() -> request(fence, () -> api.getFileContentAllowMissing(serverId, "server.properties"))
                .thenCompose(properties -> request(fence, () -> api.getFileContentAllowMissing(serverId, "bukkit.yml")).thenCompose(bukkit -> {
                    WorldArchiveInstaller.ServerLocation location = WorldArchiveInstaller.serverLocation(RemotePath.root(), properties, bukkit);
                    String worldName = WorldArchiveInstaller.validName(replace ? location.activeWorld() : name);
                    RemotePath target = location.container().resolve(worldName);
                    return installVersion(resource, selected, fence).thenCompose(version -> resolveDownload(resource, version, null, fence))
                            .thenCompose(download -> {
                                if (download.filename() == null || !download.filename().toLowerCase(Locale.ROOT).endsWith(".zip")
                                        || !download.filename().equals(RemotePath.of(download.filename()).fileName())) {
                                    return Async.failed(new IllegalArgumentException("Select A ZIP World Archive"));
                                }
                                RemotelyServerApi.WorldInstall request = new RemotelyServerApi.WorldInstall(UUID.randomUUID(), download.url(),
                                        download.filename(), target.asString(), replace, properties, bukkit);
                                return request(fence, () -> api.pendingWorld(serverId)).thenCompose(original -> {
                                    if (!isResourceCurrent(fence)) return staleOperation();
                                    if (original == null) return new HostedWorld(request, fence).start(false);
                                    if (original.sameIntent(request)) return new HostedWorld(original, fence).start(true);
                                    return request(fence, () -> api.worldOperation(serverId, original.requestId())).thenCompose(receipt -> {
                                        if (!isResourceCurrent(fence)) return staleOperation();
                                        if (terminalWorld(receipt)) return new HostedWorld(request, fence).start(false);
                                        return Async.failed(new IllegalStateException("World Operation " + original.requestId() + " Is Still Awaiting Native Settlement"));
                                    });
                                });
                            });
                })), "world.install", "files.read");
    }

    private static boolean terminalWorld(RemotelyServerApi.WorldReceipt receipt) {
        return receipt != null && Set.of(RemotelyServerApi.WorldState.COMMITTED, RemotelyServerApi.WorldState.ROLLED_BACK,
                RemotelyServerApi.WorldState.NO_EFFECT).contains(receipt.state());
    }

    private final class HostedWorld {
        private RemotelyServerApi.WorldInstall request;
        private final OperationFence fence;
        private final Async<RemotePath> result = Async.pending();
        private TaskScheduler.ScheduledTask timeout;
        private TaskScheduler.ScheduledTask retry;
        private String fingerprint;

        private HostedWorld(RemotelyServerApi.WorldInstall request, OperationFence fence) { this.request = request; this.fence = fence; }

        private Async<RemotePath> start(boolean observe) {
            synchronized (HostedResources.this) { worldObservers.add(result); }
            result.whenComplete((ignored, failure) -> {
                synchronized (HostedResources.this) { worldObservers.remove(result); }
                if (timeout != null) timeout.cancel();
                if (retry != null) retry.cancel();
            });
            if (!current()) return result;
            timeout = scheduler.schedule(() -> result.fail(new IllegalStateException("World Operation " + request.requestId()
                    + " Is Still Awaiting Native Settlement. Retry This World To Continue Its Original Request")), Duration.ofMinutes(16));
            invoke(observe);
            return result;
        }

        private boolean current() {
            if (result.isDone()) return false;
            if (!retired && isDataCurrent(fence) && isHostCurrent(fence)) return true;
            result.cancel();
            return false;
        }

        private void invoke(boolean observe) {
            if (!current()) return;
            Async<RemotelyServerApi.WorldReceipt> operation = request(captureFence(), () -> observe
                    ? api.worldOperation(serverId, request.requestId()) : api.installWorld(serverId, request));
            operation.whenComplete((receipt, failure) -> {
                if (!current()) return;
                if (failure != null) { schedule(); return; }
                if (receipt == null || !request.requestId().equals(receipt.operationId()) || !serverId.equals(receipt.serverId())) { schedule(); return; }
                if (receipt.fingerprint() != null) {
                    if (fingerprint != null && !fingerprint.equals(receipt.fingerprint())) {
                        result.fail(new IllegalStateException("Original World Fingerprint Changed"));
                        return;
                    }
                    fingerprint = receipt.fingerprint();
                }
                if (receipt.target() != null && !request.target().equals(receipt.target())) {
                    result.fail(new IllegalStateException("Original World Target Changed"));
                    return;
                }
                if (receipt.state() == RemotelyServerApi.WorldState.COMMITTED) {
                    invalidateFileCache();
                    result.complete(RemotePath.of(request.target()));
                } else if (receipt.state() == RemotelyServerApi.WorldState.NO_EFFECT || receipt.state() == RemotelyServerApi.WorldState.ROLLED_BACK) {
                    result.fail(new IllegalStateException(receipt.message() == null ? "World Installation Did Not Change The Original World" : receipt.message()));
                } else { schedule(); }
            });
        }

        private void schedule() {
            if (!current()) return;
            retry = scheduler.schedule(() -> {
                if (!current()) return;
                request(captureFence(), () -> api.pendingWorld(serverId)).whenComplete((saved, failure) -> {
                    if (!current()) return;
                    if (failure != null) { schedule(); return; }
                    if (saved != null && saved.sameIntent(request)) request = saved;
                    invoke(false);
                });
            }, Duration.ofSeconds(2));
        }
    }

    Async<Void> updateRows(List<ResourceContainerUpdate> rows, boolean backup, BiConsumer<String, Integer> progress, Runnable refreshed) {
        if (rows.isEmpty()) return Async.completed(null);
        OperationFence fence = captureFence();
        List<HostedUpdate> updates = rows.stream().map(row -> new HostedUpdate(row.source(), null,
                row.newVersion == null ? null : row.newVersion.id, null)).toList();
        String name = "Pre-Update Backup For " + updates.size() + (updates.size() == 1 ? " Resource" : " Resources");
        return update(updates, backup ? name : null, progress, refreshed, fence);
    }

    private Async<Void> update(ResourceMarketplaceProvider.Card resource, ResourceMarketplaceProvider.Version selected,
                               ResourceMarketplaceProvider.VersionFile selectedFile, Runnable refreshed, OperationFence fence) {
        return update(List.of(new HostedUpdate(null, resource, selected == null ? null : selected.id(), selectedFile)),
                null, null, refreshed, fence);
    }

    private Async<Void> update(List<HostedUpdate> updates, String backupName, BiConsumer<String, Integer> progress,
                               Runnable refreshed, OperationFence fence) {
        Async<Void> result = Async.pending();
        synchronized (this) {
            if (isQuickUpdateBusy()) return Async.failed(new IllegalStateException("A Resource Update Is Already Running"));
            resourceUpdate = result;
        }
        result.whenComplete((ignored, failure) -> {
            synchronized (this) {
                if (resourceUpdate == result) resourceUpdate = null;
            }
        });
        Async<Void> request = Async.supply(() -> withCapabilities(() -> ensureInventory(fence).thenCompose(ignored -> {
            List<PreparedUpdate> prepared = new ArrayList<>();
            Map<String, Async<List<OnlineResourceVersion>>> releases = new LinkedHashMap<>();
            Async<Void> preparation = Async.completed(null);
            for (HostedUpdate update : updates) {
                preparation = preparation.thenCompose(unused -> prepareUpdate(update, releases, fence).thenAccept(prepared::add));
            }
            return preparation.thenCompose(unused -> {
                requireUpdatePolicy(fence);
                Set<String> paths = new LinkedHashSet<>();
                for (PreparedUpdate selection : prepared) {
                    if (!paths.add(selection.path(selection.original()))
                            || !selection.original().equals(selection.target()) && !paths.add(selection.path(selection.target()))) {
                        return Async.failed(new IllegalStateException("Selected Resource Updates Share A File Path"));
                    }
                }
                Async<ServerModels.Backup> backup = backupName == null ? Async.completed(null)
                        : createResourceBackup(backupName, fence, status -> reportUpdate(progress, status, 0));
                return backup.thenCompose(receipt -> applyUpdates(prepared, receipt, progress, fence));
            });
        }), "files.read", "files.list", "files.pull", "files.rename", "files.delete")).thenCompose(operation -> operation);
        Async<Void> observed = request.handle((ignored, failure) -> failure).thenCompose(failure -> {
            if (!isResourceCurrent(fence)) return failure == null ? staleOperation() : Async.failed(failure);
            return refreshCanonicalInventory(fence).handle((ignored, refreshFailure) -> {
                if (failure != null) {
                    if (refreshFailure != null && failure != refreshFailure) failure.addSuppressed(refreshFailure);
                    throw rethrow(failure);
                }
                if (isCurrent(fence)) {
                    if (refreshFailure != null) {
                        recordResourceFailure("/", refreshFailure);
                        notifyResourceListeners(fence);
                    }
                    if (refreshed != null) refreshed.run();
                }
                return (Void) null;
            });
        });
        observed.whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return view(result);
    }

    private record HostedUpdate(ResourceContainerUpdate.Source source, ResourceMarketplaceProvider.Card resource,
                                String selected, ResourceMarketplaceProvider.VersionFile file) { }

    private record PreparedUpdate(String name, String directory, String original, String target, String hash, String url,
                                  String expectedDownloadHash) {
        private PreparedUpdate {
            for (String part : directory.substring(1).split("/")) {
                if (!part.isEmpty()) requireResourceFileName(part);
            }
            requireResourceFileName(original);
            requireResourceFileName(target);
            int longestName = Math.max(Math.max(original.length(), target.length()),
                    ".remotely-update-00000000-0000-0000-0000-000000000000.previous".length());
            if (directory.length() + longestName + 1 > 512) {
                throw new IllegalStateException("The Resource Path Is Too Long For A Hosted Update");
            }
        }

        private String path(String filename) {
            return "/".equals(directory) ? directory + filename : directory + "/" + filename;
        }
    }

    private Async<PreparedUpdate> prepareUpdate(HostedUpdate update, Map<String, Async<List<OnlineResourceVersion>>> projects, OperationFence fence) {
        requireUpdatePolicy(fence);
        List<ResourceIndexOrchestrator.ResolvedEntry> entries = update.source() == null ? canonicalResources(update.resource())
                : dataCache.indexedResources.stream().filter(entry -> matches(update.source(), entry)).toList();
        if (entries.size() != 1) return Async.failed(new IllegalStateException(entries.isEmpty()
                ? "Installed Resource Changed. Refresh And Try Again" : "Select An Exact Installed File In Resources"));
        ResourceIndexOrchestrator.ResolvedEntry installed = entries.getFirst();
        if (installed.size() > HOSTED_UPDATE_HASH_LIMIT) {
            return Async.failed(new IllegalStateException("The Installed Resource Exceeds The Hosted Update Verification Limit"));
        }
        ResourceIndexOrchestrator.ResolvedMetadata metadata = installed.metadata();
        String hash = normalizeHash(installed.hash());
        if (metadata == null || metadata.provider() == null || metadata.provider().isBlank() || metadata.projectId() == null
                || metadata.projectId().isBlank() || metadata.versionId() == null || metadata.versionId().isBlank() || !hash.matches("[0-9a-f]{40}")) {
            return Async.failed(new IllegalStateException("Refresh Resource Identification Before Updating This File"));
        }
        ResourceType type = installedType(installed);
        if (type == null || type == ResourceType.MODPACK) return Async.failed(new IllegalStateException("Resource Update Is Unavailable"));
        ResourceMarketplaceProvider.Card card = new ResourceMarketplaceProvider.Card(metadata.provider(), metadata.projectId(), metadata.projectId(),
                type.getModrinthProjectType(), metadata.name(), metadata.description(), metadata.authors(), 0, 0, null, null, true, true);
        String project = resourceKey(card) + ":" + type.name();
        return projects.computeIfAbsent(project, ignored -> compatibleReleases(card, fence, true)).thenCompose(releases -> {
            requireUpdatePolicy(fence);
            List<OnlineResourceVersion> choices = releases;
            if (update.selected() != null) {
                OnlineResourceVersion baseline = ResourceReleaseSelection.installed(releases, metadata.versionId()).orElse(null);
                choices = releases.stream().filter(release -> release == baseline || update.selected().equals(release.id)).toList();
            }
            return chooseUpdate(card, choices, metadata, type, fence);
        }).thenCompose(next -> {
            if (next == null || update.selected() != null && !update.selected().equals(next.id)) {
                return Async.failed(new IllegalStateException("The Selected Update Has Changed. Check For Updates Again"));
            }
            return resolveDownload(card, ResourceMarketplaceProviderAdapter.version(next), update.file(), fence).thenApply(download -> {
                String name = requireResourceFileName(download.filename());
                String target = installed.enabled() || name.toLowerCase(Locale.ROOT).endsWith(".disabled") ? name : name + ".disabled";
                if (installed.enabled() && target.toLowerCase(Locale.ROOT).endsWith(".disabled")) {
                    throw new IllegalStateException("The Selected Release Has An Invalid Filename");
                }
                OnlineResourceVersion.VersionFile selected = next.files.stream().filter(file -> file != null && name.equals(file.filename))
                        .findFirst().orElse(null);
                if (selected != null && selected.size > HOSTED_UPDATE_HASH_LIMIT) {
                    throw new IllegalStateException("The Selected Resource Exceeds The Hosted Update Verification Limit");
                }
                String expected = selected == null || selected.hashes == null ? "" : normalizeHash(selected.hashes.get("sha1"));
                return new PreparedUpdate(first(metadata.name(), installed.fileName()), directory(installed),
                        installed.fileName(), target, hash, download.url(), expected);
            });
        });
    }

    private Async<OnlineResourceVersion> chooseUpdate(ResourceMarketplaceProvider.Card card, List<OnlineResourceVersion> choices,
                                                      ResourceIndexOrchestrator.ResolvedMetadata installed, ResourceType type, OperationFence fence) {
        UpdatePolicy policy = new UpdatePolicy(fence.updatePolicy().includePrereleases());
        String installedId = installed.versionId();
        String installedNumber = installed.version();
        OnlineResourceVersion next = ResourceReleaseSelection.latest(choices, installedId, installedNumber, policy, type).orElse(null);
        if (next != null || ResourceReleaseSelection.installed(choices, installedId).isPresent()
                || choices.stream().noneMatch(release -> ResourceReleaseSelection.newer(release, installedId, installedNumber, policy, type)
                == ResourceReleaseSelection.Eligibility.BASELINE_REQUIRED)) return Async.completed(next);
        return request(fence, () -> marketplace.resourceVersion(card, installedId)).thenApply(exact -> {
            requireUpdatePolicy(fence);
            return ResourceReleaseSelection.latest(withInstalledRelease(choices, installedId, exact), installedId, installedNumber,
                    policy, type).orElse(null);
        });
    }

    private void requireUpdatePolicy(OperationFence fence) {
        if (!isResourceCurrent(fence) || !fence.updatePolicy().equals(ResourceUpdatePolicy.from(configStore))) throw new Async.Cancellation();
    }

    private static String requireResourceFileName(String name) {
        if (name == null || name.isBlank() || name.length() > 255 || !name.equals(name.strip()) || name.equals(".") || name.equals("..")
                || ".remotely-trash".equalsIgnoreCase(name) || name.contains("/") || name.contains("\\") || name.contains(":")
                || name.chars().anyMatch(character -> character < 0x20 || character == 0x7f)) {
            throw new IllegalStateException("The Selected Resource Filename Is Invalid");
        }
        return name;
    }

    private Async<Void> applyUpdates(List<PreparedUpdate> updates, ServerModels.Backup backup, BiConsumer<String, Integer> progress,
                                     OperationFence fence) {
        ResourceUpdateBatch batch = new ResourceUpdateBatch();
        List<AppliedUpdate> applied = new ArrayList<>();
        Async<Void> work = Async.completed(null);
        for (int index = 0; index < updates.size(); index++) {
            PreparedUpdate update = updates.get(index);
            int percentage = index * 100 / updates.size();
            work = work.thenCompose(ignored -> {
                requireUpdatePolicy(fence);
                reportUpdate(progress, "Updating " + update.name(), percentage);
                return applyUpdate(update, fence).thenAccept(replacement -> {
                    applied.add(replacement);
                    batch.add(new ResourceUpdateBatch.Change(() -> rollbackUpdate(replacement, fence),
                            () -> cleanupReplacement(replacement, fence)));
                });
            });
        }
        return work.handle((ignored, failure) -> failure).thenCompose(failure -> {
            if (failure == null) {
                Async<Void> verified = Async.completed(null);
                for (AppliedUpdate replacement : applied) {
                    verified = verified.thenCompose(ignored -> verifyReplacement(replacement, fence));
                }
                return verified.thenCompose(ignored -> batch.cleanup());
            }
            return batch.rollback().handle((ignored, rollbackFailure) -> {
                if (rollbackFailure == null && (backup == null || isCancellation(failure))) throw rethrow(failure);
                String recovery = rollbackFailure == null ? "" : "\nEarlier Update Recovery Needs Review: "
                        + failureMessage(rollbackFailure, "Previous Files Were Kept");
                String archive = backup == null ? "" : "\nPre-Update Backup: " + backup.name + " (" + backup.uuid + ")";
                if (rollbackFailure != null && rollbackFailure != failure) failure.addSuppressed(rollbackFailure);
                throw new IllegalStateException(failureMessage(failure, "Resource Update Failed") + recovery + archive, failure);
            });
        });
    }

    private record AppliedUpdate(PreparedUpdate update, String previous, String downloaded) { }

    private Async<Void> rollbackUpdate(AppliedUpdate applied, OperationFence fence) {
        PreparedUpdate update = applied.update();
        PreparedUpdate undo = new PreparedUpdate(update.name(), update.directory(), update.target(), update.original(),
                applied.downloaded(), null, update.hash());
        String stage = ".remotely-update-" + UUID.randomUUID() + ".rollback";
        return replaceUpdate(undo, applied.previous(), stage, update.hash(), true, fence)
                .thenCompose(restored -> cleanupReplacement(restored, fence));
    }

    private Async<Void> verifyReplacement(AppliedUpdate applied, OperationFence fence) {
        PreparedUpdate update = applied.update();
        return replacementFiles(update, fence).thenCompose(files -> {
            ServerModels.PteroFileObjectAttributes target = files.get(update.target());
            if (target == null || !target.isFile || target.symlink
                    || !update.original().equals(update.target()) && files.containsKey(update.original())) {
                return Async.failed(new IllegalStateException("The Updated Resource Path Has Changed"));
            }
            return verifyHash(update, update.target(), applied.downloaded(), fence).thenApply(ignored -> (Void) null);
        }).exceptionallyCompose(failure -> Async.failed(updateRecovery(update, applied.previous(), update.target(), failure)));
    }

    private Async<Void> cleanupReplacement(AppliedUpdate applied, OperationFence fence) {
        PreparedUpdate update = applied.update();
        return replacementFiles(update, fence).thenCompose(files -> {
            ServerModels.PteroFileObjectAttributes previous = files.get(applied.previous());
            if (previous == null) return Async.completed(null);
            if (!previous.isFile || previous.symlink) {
                return Async.failed(new IllegalStateException("The Update Recovery File Has Changed"));
            }
            return verifyHash(update, applied.previous(), update.hash(), fence)
                    .thenCompose(ignored -> verifyReplacement(applied, fence))
                    .thenCompose(ignored -> deleteFiles(update.directory(), List.of(applied.previous()), fence));
        }).exceptionallyCompose(failure -> Async.failed(failure instanceof UpdateRecovery ? failure
                : updateRecovery(update, applied.previous(), update.target(), failure)));
    }

    private Async<AppliedUpdate> applyUpdate(PreparedUpdate update, OperationFence fence) {
        String id = ".remotely-update-" + UUID.randomUUID();
        String incoming = id + ".incoming";
        String previous = id + ".previous";
        return replacementFiles(update, fence).thenCompose(files -> {
            requireOriginal(update, files);
            if ((!update.original().equals(update.target()) && files.containsKey(update.target()))
                    || files.containsKey(incoming) || files.containsKey(previous)) {
                return Async.failed(new IllegalStateException("A File Already Exists At The Update Destination: " + update.target()));
            }
            return verifyHash(update, update.original(), update.hash(), fence);
        }).thenCompose(ignored -> pullFile(update.url(), update.directory(), incoming, fence)
                .thenCompose(unused -> verifyHash(update, incoming, update.expectedDownloadHash(), fence))
                .exceptionallyCompose(failure -> Async.failed(updateRecovery(update, previous, incoming, failure))))
                .thenCompose(downloaded -> replaceUpdate(update, incoming, previous, downloaded, false, fence));
    }

    private Async<AppliedUpdate> replaceUpdate(PreparedUpdate update, String incoming, String previous, String downloaded,
                                              boolean rollback, OperationFence fence) {
        boolean[] unsettledRename = {false};
        Async<Void> replace = replacementFiles(update, fence).thenCompose(files -> {
            if (!rollback) requireUpdatePolicy(fence);
            requireOriginal(update, files);
            if (files.containsKey(previous) || !update.original().equals(update.target()) && files.containsKey(update.target())) {
                return Async.failed(new IllegalStateException("The Update Destination Has Changed"));
            }
            return verifyHash(update, incoming, downloaded, fence).thenCompose(verified -> verifyHash(update, update.original(), update.hash(), fence));
        }).thenCompose(ignored -> {
            if (!rollback) requireUpdatePolicy(fence);
            return renameUpdate(update, update.original(), previous, unsettledRename, fence);
        }).thenCompose(ignored -> verifyHash(update, previous, update.hash(), fence))
                .thenCompose(ignored -> replacementFiles(update, fence))
                .thenCompose(files -> {
                    if (files.containsKey(update.original()) || files.containsKey(update.target())) {
                        return Async.failed(new IllegalStateException("The Update Destination Has Changed"));
                    }
                    return verifyHash(update, incoming, downloaded, fence);
                }).thenCompose(ignored -> {
                    if (!rollback) requireUpdatePolicy(fence);
                    return renameUpdate(update, incoming, update.target(), unsettledRename, fence);
                });
        return replace.handle((ignored, failure) -> failure).thenCompose(failure -> {
            if (unsettledRename[0]) return Async.failed(updateRecovery(update, previous, incoming, failure));
            return settleUpdate(update, incoming, previous, downloaded, rollback, failure, fence);
        });
    }

    private Async<AppliedUpdate> settleUpdate(PreparedUpdate update, String incoming, String previous, String downloaded,
                                             boolean rollback, Throwable failure, OperationFence fence) {
        if (!isResourceCurrent(fence)) return Async.failed(updateRecovery(update, previous, incoming, failure));
        return replacementFiles(update, fence).thenCompose(files -> {
            boolean original = files.containsKey(update.original());
            boolean target = files.containsKey(update.target());
            if (target && !files.containsKey(incoming) && files.containsKey(previous) && (update.original().equals(update.target()) || !original)) {
                return verifyHash(update, update.target(), downloaded, fence)
                        .thenCompose(verified -> verifyHash(update, previous, update.hash(), fence))
                        .thenApply(verified -> new AppliedUpdate(update, previous, downloaded));
            }
            boolean incomingPresent = files.containsKey(incoming);
            if (files.containsKey(previous) && !original && (!target || !update.original().equals(update.target()) && incomingPresent)) {
                return verifyHash(update, previous, update.hash(), fence)
                        .thenCompose(verified -> renameUpdate(update, previous, update.original(), fence))
                        .thenCompose(ignored -> verifyHash(update, update.original(), update.hash(), fence))
                        .thenCompose(verified -> !rollback && incomingPresent
                                ? removeUpdateFile(update, incoming, downloaded, fence) : Async.completed(null))
                        .thenCompose(ignored -> Async.<AppliedUpdate>failed(new UnchangedUpdate("Update Failed. The Original File Was Restored", failure)));
            }
            if (original && !files.containsKey(previous) && incomingPresent) {
                return verifyHash(update, update.original(), update.hash(), fence)
                        .thenCompose(verified -> rollback ? Async.completed(null) : removeUpdateFile(update, incoming, downloaded, fence))
                        .thenCompose(ignored -> Async.<AppliedUpdate>failed(new UnchangedUpdate("Update Failed. The Original File Is Still Installed", failure)));
            }
            return Async.failed(updateRecovery(update, previous, incoming, failure));
        }).exceptionallyCompose(problem -> {
            if (problem instanceof UpdateRecovery || problem instanceof UnchangedUpdate) return Async.failed(problem);
            if (failure != null && failure != problem) problem.addSuppressed(failure);
            return Async.failed(updateRecovery(update, previous, incoming, problem));
        });
    }

    private static final class UnchangedUpdate extends IllegalStateException {
        private UnchangedUpdate(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static final class UpdateRecovery extends IllegalStateException {
        private UpdateRecovery(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static UpdateRecovery updateRecovery(PreparedUpdate update, String previous, String incoming, Throwable cause) {
        return new UpdateRecovery("Resource Update Needs Review Before Retrying: " + update.path(update.original())
                + "\nRecovery Files: " + update.path(previous) + ", " + update.path(incoming), cause);
    }

    private Async<Map<String, ServerModels.PteroFileObjectAttributes>> replacementFiles(PreparedUpdate update, OperationFence fence) {
        return request(fence, () -> api.listResourceFilesForUpdate(serverId, update.directory())).thenApply(files -> {
            Map<String, ServerModels.PteroFileObjectAttributes> names = new LinkedHashMap<>();
            for (ServerModels.PteroFileObjectAttributes file : files) {
                if (file != null && file.name != null && names.putIfAbsent(file.name, file) != null) {
                    throw new IllegalStateException("The Resource Folder Contains An Ambiguous Filename");
                }
            }
            return names;
        });
    }

    private static void requireOriginal(PreparedUpdate update, Map<String, ServerModels.PteroFileObjectAttributes> files) {
        ServerModels.PteroFileObjectAttributes file = files.get(update.original());
        if (file == null || !file.isFile || file.symlink) {
            throw new IllegalStateException("The Installed Resource Has Changed. Refresh And Try Again");
        }
        if (file.size == null || file.size < 0 || file.size > HOSTED_UPDATE_HASH_LIMIT) {
            throw new IllegalStateException("The Installed Resource Size Cannot Be Verified For A Hosted Update");
        }
    }

    private Async<String> verifyHash(PreparedUpdate update, String filename, String expected, OperationFence fence) {
        String path = update.path(filename);
        return request(fence, () -> api.resolveResourceFileHashesForUpdate(serverId, List.of(path))).thenApply(files -> {
            if (files == null || files.size() != 1 || files.getFirst() == null || !path.equals(files.getFirst().path)) {
                throw new IllegalStateException("The Resource File Could Not Be Verified: " + path);
            }
            if ("size_limit".equals(files.getFirst().status)) {
                throw new IllegalStateException("The Resource Exceeds The Hosted Update Verification Limit: " + path);
            }
            String hash = normalizeHash(files.getFirst().sha1);
            if (!hash.matches("[0-9a-f]{40}") || !expected.isBlank() && !expected.equals(hash)) {
                throw new IllegalStateException("The Resource File Has Changed Or Could Not Be Verified: " + path);
            }
            return hash;
        });
    }

    private Async<Void> renameUpdate(PreparedUpdate update, String original, String target, boolean[] unsettledRename, OperationFence fence) {
        unsettledRename[0] = true;
        return renameUpdate(update, original, target, fence).handle((ignored, failure) -> {
            if (failure == null || failure instanceof RemotelyCapabilityException rejection && "file_rename_no_effect".equals(rejection.code())) {
                unsettledRename[0] = false;
            }
            if (failure != null) throw rethrow(failure);
            return null;
        });
    }

    private Async<Void> renameUpdate(PreparedUpdate update, String original, String target, OperationFence fence) {
        ServerModels.PteroFileRenameItem rename = new ServerModels.PteroFileRenameItem();
        rename.from = original;
        rename.to = target;
        return request(fence, () -> api.renameFiles(serverId, update.directory(), List.of(rename)));
    }

    private Async<Void> removeUpdateFile(PreparedUpdate update, String name, String hash, OperationFence fence) {
        return replacementFiles(update, fence).thenCompose(files -> {
            if (!files.containsKey(name)) return Async.completed(null);
            if (!files.get(name).isFile || files.get(name).symlink) {
                return Async.failed(new IllegalStateException("The Update Recovery File Has Changed: " + update.path(name)));
            }
            return verifyHash(update, name, hash, fence).thenCompose(ignored -> deleteFiles(update.directory(), List.of(name), fence));
        });
    }

    private static void reportUpdate(BiConsumer<String, Integer> progress, String status, int percentage) {
        if (progress != null) progress.accept(status, percentage);
    }

    private Async<ResourceMarketplaceProviderAdapter.Download> resolveDownload(ResourceMarketplaceProvider.Card resource,
                                                                                ResourceMarketplaceProvider.Version version,
                                                                                ResourceMarketplaceProvider.VersionFile selectedFile, OperationFence fence) {
        if (selectedFile == null) return request(fence, () -> marketplace.resolveDownload(resource, version));
        return request(fence, () -> marketplace.resourceVersion(resource, version)).thenCompose(found -> {
            if (found == null || found.files == null) return Async.failed(new IllegalStateException("Resource Download Is Unavailable"));
            OnlineResourceVersion.VersionFile target = found.files.stream().filter(Objects::nonNull)
                    .filter(candidate -> (selectedFile.id() == null || selectedFile.id().isBlank() || selectedFile.id().equals(candidate.id))
                            && (selectedFile.name() == null || selectedFile.name().isBlank() || selectedFile.name().equals(candidate.filename))
                            && (selectedFile.id() != null && !selectedFile.id().isBlank() || selectedFile.name() != null && !selectedFile.name().isBlank()))
                    .findFirst().orElse(null);
            if (target == null || target.filename == null || target.filename.isBlank()) {
                return Async.failed(new IllegalStateException("Resource Download Is Unavailable"));
            }
            try {
                return request(fence, () -> marketplace.source(resource.provider()).getDirectFileURLAsync(found, target)).thenCompose(url ->
                        url == null || url.isBlank() ? Async.failed(new IllegalStateException("Resource Download Is Unavailable"))
                                : Async.completed(new ResourceMarketplaceProviderAdapter.Download(url, target.filename)));
            } catch (Throwable failure) {
                return Async.failed(failure);
            }
        });
    }

    private Async<Void> delete(ResourceMarketplaceProvider.Card resource, Runnable refreshed, OperationFence fence) {
        if (!hasInstance() || !supportsResourceResolution(resource)) {
            return Async.failed(new UnsupportedOperationException("Resource Removal Is Unavailable"));
        }
        return withCapabilities(() -> ensureInventory(fence).thenCompose(ignored -> {
            List<ResourceIndexOrchestrator.ResolvedEntry> files = canonicalResources(resource);
            if (files.isEmpty()) return Async.completed(null);
            Map<String, List<String>> grouped = new LinkedHashMap<>();
            for (ResourceIndexOrchestrator.ResolvedEntry file : files) grouped.computeIfAbsent(directory(file), ignoredDirectory -> new ArrayList<>()).add(file.fileName());
            Async<Void> result = Async.completed(null);
            for (Map.Entry<String, List<String>> entry : grouped.entrySet()) {
                result = result.thenCompose(done -> deleteFiles(entry.getKey(), entry.getValue(), fence));
            }
            return result;
        }).thenCompose(ignored -> refreshCanonicalInventory(fence)).thenApply(ignored -> {
            if (!isCurrent(fence)) return null;
            if (refreshed != null) refreshed.run();
            return null;
        }), "files.read", "files.list", "files.delete");
    }

    private Async<ResourceMarketplaceProvider.Version> latestVersion(ResourceMarketplaceProvider.Card resource,
                                                                      ResourceMarketplaceProvider.Version selected,
                                                                      OperationFence fence) {
        if (!isResourceCurrent(fence)) return staleOperation();
        if (selected != null) return Async.completed(selected);
        return versions(resource, fence).thenCompose(available -> available == null || available.isEmpty()
                ? Async.failed(new IllegalStateException("No Compatible Resource Version Is Available"))
                : Async.completed(available.stream().max(Comparator.comparing(HostedResources::publishedAt)).orElse(available.getFirst())));
    }

    private Async<Void> ensureInventory(OperationFence fence) {
        if (!isCurrent(fence)) return staleOperation();
        return installedResources().thenApply(ignored -> null);
    }

    private Async<Void> refreshCanonicalInventory(OperationFence fence) {
        if (!isCurrent(fence)) return staleOperation();
        dataCache.canonicalResourceRequest = null;
        dataCache.canonicalResourceResult = null;
        return canonicalResourceIndex(true, fence).thenApply(ignored -> null);
    }

    private List<ResourceIndexOrchestrator.ResolvedEntry> canonicalResources(ResourceMarketplaceProvider.Card resource) {
        if (resource == null) return List.of();
        return dataCache.indexedResources.stream().filter(value -> value != null && value.metadata() != null
                && Objects.equals(value.metadata().provider(), resource.provider())
                && Objects.equals(value.metadata().projectId(), resource.id())).toList();
    }

    private static String directory(ResourceIndexOrchestrator.ResolvedEntry resource) {
        if (resource == null || resource.directoryPath() == null || resource.directoryPath().isBlank()) return "/";
        String path = resource.directoryPath().replace('\\', '/');
        while (path.startsWith("/")) path = path.substring(1);
        return "/" + path;
    }

    private Async<ModpackProfile> ensureModpackProfile() {
        if (!ensureDataCache()) return staleOperation();
        if (dataCache.modpackProfile != null) return Async.completed(dataCache.modpackProfile);
        return canonicalModpackProfile(dataCache.indexedResources, captureFence());
    }

    public static ModpackProfile profile(String content, List<?> entries, ServerModels.ClientServerView server) {
        JsonObject root;
        try {
            root = HostedJson.object(content);
        } catch (RuntimeException ignored) {
            return null;
        }
        boolean linked = server != null && server.environment != null
                && server.environment.get("MODPACK_PROJECT_ID") != null && !server.environment.get("MODPACK_PROJECT_ID").isBlank();
        List<JsonObject> declared = HostedJson.objects(root, "content");
        if (!linked && declared.isEmpty() && HostedJson.string(root, "projectId").isBlank()) return null;
        Set<String> preserved = new LinkedHashSet<>(HostedJson.strings(root, "preservedConflicts").stream()
                .map(HostedResources::resourcePath).filter(value -> !value.isBlank()).toList());
        Set<String> owned = new LinkedHashSet<>();
        for (JsonObject item : declared) {
            String path = resourcePath(HostedJson.string(item, "path"));
            if (!path.isBlank() && !preserved.contains(path)) owned.add(path);
        }
        if (declared.isEmpty() && linked && entries != null) {
            JsonArray values = new JsonArray();
            for (Object value : entries) {
                if (value == null) continue;
                String path;
                String hash;
                String murmur2;
                if (value instanceof ResourceIndexOrchestrator.ResolvedEntry entry) {
                    path = resourcePath(entry.path());
                    hash = entry.hash();
                    murmur2 = entry.murmur2() == null ? null : Long.toString(entry.murmur2());
                } else {
                    continue;
                }
                if (path.isBlank()) continue;
                JsonObject item = new JsonObject();
                HostedJson.put(item, "path", path);
                HostedJson.put(item, "sha1", hash);
                HostedJson.put(item, "murmur2", murmur2);
                values.add(item);
                if (!preserved.contains(path)) owned.add(path);
            }
            root.add("content", values);
        }
        String environmentProvider = environment(server, "MODPACK_PROVIDER");
        String environmentProject = environment(server, "MODPACK_PROJECT_ID");
        String environmentVersionId = environment(server, "MODPACK_VERSION_ID");
        String environmentVersion = environment(server, "MODPACK_VERSION_NUMBER");
        String name = first(HostedJson.string(root, "name"), server == null ? null : server.name, "Installed Modpack");
        String provider = first(HostedJson.string(root, "provider"), environmentProvider);
        String projectId = first(HostedJson.string(root, "projectId"), environmentProject);
        String versionId = first(HostedJson.string(root, "versionId"), environmentVersionId);
        String version = first(HostedJson.string(root, "versionNumber"), environmentVersion, "Installed");
        HostedJson.put(root, "name", name);
        HostedJson.put(root, "provider", provider);
        HostedJson.put(root, "projectId", projectId);
        HostedJson.put(root, "versionId", versionId);
        HostedJson.put(root, "versionNumber", version);
        JsonArray conflicts = new JsonArray();
        preserved.forEach(conflicts::add);
        root.add("preservedConflicts", conflicts);
        return new ModpackProfile(name, provider, projectId, versionId, version, owned, preserved, root.toString(),
                HostedJson.string(root, "author"), HostedJson.string(root, "iconUrl"));
    }

    private Async<List<String>> resourceDirectoriesAsync() {
        return resourceDirectoriesAsync(captureFence());
    }

    private Async<List<String>> resourceDirectoriesAsync(OperationFence fence) {
        if (!isResourceCurrent(fence)) return staleOperation();
        if (!hasInstance()) return Async.completed(List.of());
        ResourceDataCache cache = dataCache;
        long generation = cache.resourceIndexGeneration;
        if (dataCache.resourceDirectoriesRequest != null && isDataCurrent(fence)) return view(dataCache.resourceDirectoriesRequest);
        dataCache.resourceFailureMessages.remove("server.properties");
        dataCache.resourceFailureMessages.remove("/");
        Async<List<String>> request = request(fence, () -> api.getFileContentAllowMissing(serverId, "server.properties"))
                .handle((content, failure) -> new OperationResult<>(content, failure))
                .thenCompose(result -> {
                    if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
                    if (result.failure() != null) {
                        recordResourceFailure("server.properties", result.failure());
                        dataCache.worldName = "world";
                    } else {
                        recordResourceFailure("server.properties", null);
                        dataCache.worldName = resolveWorldName(result.value());
                    }
                    List<String> directories = resourceDirectories(loader, dataCache.worldName);
                    return request(fence, () -> api.listResourceFiles(serverId, "/"))
                            .handle((root, failure) -> new OperationResult<>(root, failure))
                            .thenCompose(rootResult -> {
                                if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
                                if (rootResult.failure() != null) {
                                    recordResourceFailure("/", rootResult.failure());
                                    return Async.failed(rootResult.failure());
                                }
                                if (rootResult.value() == null) return Async.failed(new IllegalStateException("Resource Root Response Is Missing"));
                                recordResourceFailure("/", null);
                                return Async.completed(mergeResourceDirectories(directories, rootResult.value()));
                            });
                });
        dataCache.resourceDirectoriesRequest = request;
        request.whenComplete((ignored, failure) -> {
            if (failure == null) return;
            if (dataCache.resourceDirectoriesRequest == request) dataCache.resourceDirectoriesRequest = null;
        });
        return view(request);
    }

    public List<String> mergeResourceDirectories(List<String> defaults,
                                          List<ServerModels.PteroFileObjectAttributes> rootEntries) {
        if (rootEntries == null) return defaults == null ? List.of() : List.copyOf(defaults);
        return ResourceIndexOrchestrator.mergeDirectories(defaults, rootEntries.stream().filter(Objects::nonNull)
                .filter(entry -> !entry.isFile).map(entry -> entry.name).toList());
    }

    private Async<List<ServerModels.PteroFileObjectAttributes>> listResourceDirectory(String directory, OperationFence fence,
                                                                                     ResourceDataCache cache, long generation) {
        if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
        String key = directory == null || directory.isBlank() ? "/" : directory;
        Async<List<ServerModels.PteroFileObjectAttributes>> cached = dataCache.resourceDirectoryRequests.get(key);
        if (cached != null) return view(cached);
        Async<List<ServerModels.PteroFileObjectAttributes>> request = request(fence, () -> api.listResourceFiles(serverId, key))
                .handle((files, failure) -> new OperationResult<>(files, failure))
                .thenCompose(result -> {
                    if (!isInventoryCurrent(fence, cache, generation)) return staleOperation();
                    if (result.failure() != null) return absentResourceDirectory(key, result.failure(), fence);
                    return result.value() == null ? Async.failed(new IllegalStateException("Resource Directory Response Is Missing"))
                            : Async.completed(result.value());
                });
        dataCache.resourceDirectoryRequests.put(key, request);
        request.whenComplete((ignored, failure) -> {
            if (failure == null) return;
            if (dataCache.resourceDirectoryRequests.get(key) == request) dataCache.resourceDirectoryRequests.remove(key);
        });
        return view(request);
    }

    private Async<List<ServerModels.PteroFileObjectAttributes>> absentResourceDirectory(String path, Throwable failure, OperationFence fence) {
        if (!(failure instanceof ReStudioApiException response && response.getStatus() == 404) || "/".equals(path)) {
            return Async.failed(failure);
        }
        int separator = path.lastIndexOf('/');
        String parent = separator <= 0 ? "/" : path.substring(0, separator);
        String name = path.substring(separator + 1);
        return request(fence, () -> api.listResourceFiles(serverId, parent))
                .handle((files, parentFailure) -> new OperationResult<>(files, parentFailure))
                .thenCompose(result -> {
                    if (result.failure() == null) {
                        if (result.value() == null) return Async.failed(new IllegalStateException("Resource Parent Directory Response Is Missing"));
                        boolean present = result.value().stream()
                                .anyMatch(file -> file != null && name.equals(file.name));
                        return present ? Async.failed(failure) : Async.completed(List.<ServerModels.PteroFileObjectAttributes>of());
                    }
                    return "/".equals(parent) ? Async.failed(result.failure())
                            : absentResourceDirectory(parent, result.failure(), fence);
                });
    }

    private void recordResourceFailure(String path, Throwable failure) {
        if (path == null || path.isBlank()) return;
        if (failure == null) {
            dataCache.resourceFailureMessages.remove(path);
        } else {
            dataCache.resourceFailureMessages.put(path, resourceFailureMessage(failure));
        }
    }

    public List<ResourceFailure> resourceFailureSnapshot() {
        List<ResourceFailure> failures = new ArrayList<>();
        dataCache.resourceFailureMessages.forEach((path, message) -> failures.add(new ResourceFailure(path, message)));
        return List.copyOf(failures);
    }

    private static boolean isDiscoveryFailure(String path) {
        return "server.properties".equals(path) || "/".equals(path);
    }

    private static String resourceFailureMessage(Throwable failure) {
        return failureMessage(failure, "Resource Folder Unavailable");
    }

    private void notifyResourceListeners(OperationFence fence) {
        scheduleResourceNotification(fence);
    }

    private void scheduleResourceNotification(OperationFence fence) {
        if (!isResourceCurrent(fence)) return;
        synchronized (this) {
            pendingResourceNotificationFence = fence;
            if (pendingResourceNotification != null) pendingResourceNotification.cancel();
            pendingResourceNotification = scheduler.schedule(this::dispatchResourceListeners, Duration.ofMillis(50));
        }
    }

    private void dispatchResourceListeners() {
        OperationFence fence;
        List<Consumer<ResourceBrowserContext.ResourceChange>> listeners;
        List<Consumer<CanonicalResourceInventory>> canonicalInventoryListeners;
        synchronized (this) {
            pendingResourceNotification = null;
            fence = pendingResourceNotificationFence;
            pendingResourceNotificationFence = null;
            listeners = List.copyOf(resourceListeners);
            canonicalInventoryListeners = List.copyOf(this.canonicalInventoryListeners);
        }
        if (!isResourceCurrent(fence)) return;
        CanonicalResourceInventory canonicalSnapshot = new CanonicalResourceInventory(dataCache.indexedResources,
                dataCache.modpackProfile, resourceFailureSnapshot());
        ResourceDataCache cache = dataCache;
        long generation = cache.resourceIndexGeneration;
        for (Consumer<CanonicalResourceInventory> listener : canonicalInventoryListeners) {
            if (!isInventoryCurrent(fence, cache, generation)) return;
            listener.accept(canonicalSnapshot);
        }
        for (Consumer<ResourceBrowserContext.ResourceChange> listener : listeners) {
            if (!isInventoryCurrent(fence, cache, generation)) return;
            ResourceBrowserContext.ResourceChange.EventType type = discoveringUpdates
                    ? ResourceBrowserContext.ResourceChange.EventType.LOAD_STARTED : updateDiscoveryCompleted
                    ? ResourceBrowserContext.ResourceChange.EventType.LOAD_COMPLETED : updateDiscoveryFailed
                    ? ResourceBrowserContext.ResourceChange.EventType.LOAD_FAILED : ResourceBrowserContext.ResourceChange.EventType.REFRESHED;
            listener.accept(new ResourceBrowserContext.ResourceChange(type,
                    type == ResourceBrowserContext.ResourceChange.EventType.LOAD_COMPLETED ? installedProjection(cache.canonicalResourceResult) : List.of()));
        }
        updateDiscoveryCompleted = false;
        updateDiscoveryFailed = false;
    }

    public static List<String> prioritizeProvider(List<String> providers, String preferred) {
        if (providers == null || providers.isEmpty()) return List.of();
        if (preferred == null || !providers.contains(preferred) || Objects.equals(providers.getFirst(), preferred)) return List.copyOf(providers);
        List<String> ordered = new ArrayList<>();
        ordered.add(preferred);
        providers.stream().filter(provider -> !Objects.equals(provider, preferred)).forEach(ordered::add);
        return List.copyOf(ordered);
    }

    private boolean hasInstalled(ResourceMarketplaceProvider.Card resource) {
        return supportsResourceResolution(resource) && !canonicalResources(resource).isEmpty();
    }

    private boolean hasUpdate(ResourceMarketplaceProvider.Card resource) {
        return hasInstalled(resource) && canonicalResources(resource).stream()
                .anyMatch(value -> value.metadata() != null && value.metadata().availableUpdate() != null);
    }

    private ResourceMarketplaceProvider.Card installedCard(ResourceMarketplaceProvider.Card resource) {
        if (resource == null || !hasInstalled(resource)) return resource;
        boolean update = hasUpdate(resource);
        return new ResourceMarketplaceProvider.Card(resource.provider(), resource.id(), resource.slug(), resource.type(), resource.title(),
                resource.description(), resource.authors(), resource.downloads(), resource.followers(), resource.iconUrl(), resource.bannerUrl(),
                true, update, resource.categories(), resource.gameVersions(), resource.loaders(), resource.clientSide(), resource.serverSide());
    }

    private static String normalizedWorldName(String value) {
        String normalized = value == null ? "" : value.trim().replace('\\', '/');
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        List<String> parts = new ArrayList<>();
        for (String part : normalized.split("/")) {
            if (part.isBlank() || ".".equals(part) || "..".equals(part)) continue;
            parts.add(part);
        }
        return parts.isEmpty() ? "world" : String.join("/", parts);
    }

    private static String resolveWorldName(String content) {
        if (content == null || content.isBlank()) return "world";
        for (String line : content.replace("\r", "").split("\n")) {
            String value = line.trim();
            if (value.isBlank() || value.startsWith("#")) continue;
            int separator = value.indexOf('=');
            if (separator <= 0 || !"level-name".equalsIgnoreCase(value.substring(0, separator).trim())) continue;
            return normalizedWorldName(value.substring(separator + 1));
        }
        return "world";
    }

    private static String normalizeHash(String hash) {
        if (hash == null) return "";
        String normalized = hash.strip().toLowerCase(Locale.ROOT);
        return normalized.startsWith("sha1:") ? normalized.substring(5) : normalized;
    }

    private static String normalizeFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) return "";
        Long value = fingerprintValue(fingerprint);
        return value == null ? fingerprint.strip() : Long.toString(value);
    }

    private static Long fingerprintValue(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) return null;
        try {
            long value = Long.parseLong(fingerprint.strip());
            return value >= 0 ? value : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Instant publishedAt(ResourceMarketplaceProvider.Version version) {
        if (version == null || version.publishedAt() == null || version.publishedAt().isBlank()) return Instant.EPOCH;
        try {
            Instant parsed = IsoTimes.parse(version.publishedAt());
            return parsed == null ? Instant.EPOCH : parsed;
        } catch (RuntimeException ignored) {
            return Instant.EPOCH;
        }
    }

    private static String resourceKey(ResourceMarketplaceProvider.Card resource) {
        return resource == null ? "" : resourceKey(resource.provider(), resource.id());
    }

    private static String resourceKey(String provider, String projectId) {
        return Objects.requireNonNullElse(provider, "") + ":" + Objects.requireNonNullElse(projectId, "");
    }

    private static String fileKey(String directory, String filename) {
        String normalizedDirectory = directory == null ? "" : directory.strip().replace('\\', '/');
        while (normalizedDirectory.startsWith("/")) normalizedDirectory = normalizedDirectory.substring(1);
        while (normalizedDirectory.endsWith("/")) normalizedDirectory = normalizedDirectory.substring(0, normalizedDirectory.length() - 1);
        String normalizedFilename = filename == null ? "" : filename.strip().replace('\\', '/');
        while (normalizedFilename.startsWith("/")) normalizedFilename = normalizedFilename.substring(1);
        return normalizedDirectory.isBlank() ? normalizedFilename : normalizedDirectory + "/" + normalizedFilename;
    }

    private static String hashPath(String value) {
        String normalized = Objects.requireNonNullElse(value, "").strip().replace('\\', '/');
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        while (normalized.contains("//")) normalized = normalized.replace("//", "/");
        return normalized;
    }

    private void clearInventoryCache() {
        clearInventoryCache(true);
    }

    private void clearInventoryCache(boolean retire) {
        if (retire) advanceLifecycleGeneration();
        dataCache.resourceIndexGeneration++;
        dataCache.resourceHydrationGeneration++;
        List<Async<List<ServerModels.PteroFileObjectAttributes>>> directoryRequests =
                List.copyOf(dataCache.resourceDirectoryRequests.values());
        cancelPendingResourceNotification();
        cancel(dataCache.canonicalResourceRequest);
        cancel(dataCache.resourceHydrationRequest);
        cancel(dataCache.modpackProfileRequest);
        cancel(dataCache.resourceDirectoriesRequest);
        directoryRequests.forEach(HostedResources::cancel);
        dataCache.canonicalResourceRequest = null;
        dataCache.canonicalResourceResult = null;
        dataCache.resourceHydrationRequest = null;
        dataCache.resourceHydrationScheduled = false;
        dataCache.modpackProfileRequest = null;
        dataCache.modpackProfileScheduled = false;
        dataCache.resourceDirectoriesRequest = null;
        dataCache.indexedResources = List.of();
        dataCache.modpackProfile = null;
        dataCache.resourceDirectorySnapshots.clear();
        dataCache.resourceDirectoryRequests.clear();
        dataCache.resourceFailureMessages.keySet().removeIf(path -> !isDiscoveryFailure(path));
    }

    public void invalidateFileCache() {
        if (!isResourceCurrent(captureFence())) return;
        clearInventoryCache();
    }

    public void resourceToggled(String source, String target, ResourceContainerItem resource) {
        OperationFence fence = captureFence();
        if (!isResourceCurrent(fence)) return;
        ResourceDataCache cache = dataCache;
        ResourceIndexOrchestrator.ResolvedEntry previous = cache.indexedResources.stream()
                .filter(entry -> source.equals(entry.path())).findFirst().orElse(null);
        ResourceIndexOrchestrator.ResolvedEntry updated = toggledEntry(previous, source, target, resource);
        if (updated == null
                || cache.indexedResources.stream().anyMatch(entry -> target.equals(entry.path()))) {
            invalidateFileCache();
            return;
        }
        boolean hydrating = cache.resourceHydrationRequest != null || cache.resourceHydrationScheduled;
        cache.resourceIndexGeneration++;
        cache.resourceHydrationGeneration++;
        cancel(cache.canonicalResourceRequest);
        cancel(cache.resourceHydrationRequest);
        cache.resourceHydrationRequest = null;
        cache.resourceHydrationScheduled = false;
        List.copyOf(cache.resourceDirectoryRequests.values()).forEach(HostedResources::cancel);
        cache.resourceDirectoryRequests.clear();
        if (cache.modpackProfileRequest != null && !cache.modpackProfileRequest.isDone()) {
            cancel(cache.modpackProfileRequest);
            cache.modpackProfileRequest = null;
        }
        cache.modpackProfileScheduled = false;
        String filename = target.substring(target.lastIndexOf('/') + 1);
        cache.indexedResources = cache.indexedResources.stream().map(entry -> entry.equals(previous) ? updated : entry).toList();
        cache.resourceDirectorySnapshots.computeIfPresent(previous.directoryPath(), (directory, entries) -> entries.stream().map(entry ->
                entry.fileName().equals(previous.fileName()) ? new ResourceIndexOrchestrator.Entry(entry.directoryPath(), filename,
                        entry.size(), entry.mtime(), resource.isEnabled(), entry.hash(), entry.murmur2(), entry.metadata(), entry.createdAt()) : entry).toList());
        Map<String, String> failures = cache.canonicalResourceResult == null ? Map.of() : cache.canonicalResourceResult.failures();
        cache.canonicalResourceResult = new ResourceIndexOrchestrator.Result(cache.indexedResources, failures);
        cache.canonicalResourceRequest = Async.completed(cache.canonicalResourceResult);
        notifyResourceListeners(fence);
        if (hydrating) scheduleResourceHydration(cache.canonicalResourceResult, fence);
    }

    public static ResourceIndexOrchestrator.ResolvedEntry toggledEntry(ResourceIndexOrchestrator.ResolvedEntry previous, String source,
                                                               String target, ResourceContainerItem resource) {
        if (previous == null || !source.equals(previous.path()) || !resourcePath(source).equals(resourcePath(target))
                || !Objects.equals(previous.hash(), resource.getFileHash())) return null;
        ResourceIndexOrchestrator.ResolvedMetadata metadata = previous.metadata();
        if (metadata != null && (!Objects.equals(metadata.provider(), resource.getProviderName())
                || !Objects.equals(metadata.projectId(), resource.getProjectId()) || !Objects.equals(metadata.versionId(), resource.getVersionId()))) return null;
        return new ResourceIndexOrchestrator.ResolvedEntry(previous.directoryPath(), target.substring(target.lastIndexOf('/') + 1),
                previous.size(), previous.mtime(), resource.isEnabled(), previous.hash(), previous.murmur2(), metadata, previous.createdAt());
    }

    private static void clearDataCache(ResourceDataCache cache) {
        cache.resourceIndexGeneration++;
        cache.resourceHydrationGeneration++;
        List<Async<List<ServerModels.PteroFileObjectAttributes>>> directoryRequests =
                List.copyOf(cache.resourceDirectoryRequests.values());
        cancel(cache.canonicalResourceRequest);
        cancel(cache.resourceHydrationRequest);
        cancel(cache.modpackProfileRequest);
        cancel(cache.resourceDirectoriesRequest);
        directoryRequests.forEach(HostedResources::cancel);
        cache.canonicalResourceRequest = null;
        cache.canonicalResourceResult = null;
        cache.resourceHydrationRequest = null;
        cache.resourceHydrationScheduled = false;
        cache.modpackProfileRequest = null;
        cache.modpackProfileScheduled = false;
        cache.resourceDirectoriesRequest = null;
        cache.indexedResources = List.of();
        cache.modpackProfile = null;
        cache.resourceDirectorySnapshots.clear();
        cache.resourceDirectoryRequests.clear();
        cache.resourceFailureMessages.clear();
    }

    private static <T> Async<T> staleOperation() {
        return Async.failed(new Async.Cancellation());
    }

    private <T> Async<T> view(Async<T> shared) {
        if (shared == null) return Async.completed(null);
        Async<T> result = Async.pending();
        SharedRequest request;
        synchronized (this) {
            request = sharedViews.get(shared);
            if (request == null) request = sharedRequests.get(shared);
            if (request == null) {
                request = new SharedRequest(shared);
                sharedRequests.put(shared, request);
            }
            request.subscribers++;
            sharedViews.put(result, request);
        }
        SharedRequest subscription = request;
        shared.whenComplete((value, failure) -> {
            if (!result.isCancelled()) {
                if (shared.isCancelled()) result.fail(new Async.Cancellation());
                else if (failure == null) result.complete(value);
                else result.fail(failure);
            }
            releaseSharedView(result, subscription);
        });
        result.onCancel(() -> releaseSharedView(result, subscription));
        return result;
    }

    private void releaseSharedView(Async<?> view, SharedRequest request) {
        boolean cancel = false;
        synchronized (this) {
            if (sharedViews.remove(view) == null || request.subscribers <= 0) return;
            request.subscribers--;
            if (request.subscribers == 0) {
                sharedRequests.remove(request.shared, request);
                cancel = !request.shared.isDone() && !ownsSharedRequest(request.shared);
            }
        }
        if (cancel) request.shared.cancel();
    }

    private boolean ownsSharedRequest(Async<?> shared) {
        if (shared == null) return false;
        if (shared == resourceUpdate) return true;
        ResourceDataCache cache = dataCache;
        if (cache.canonicalResourceRequest == shared || cache.resourceDirectoriesRequest == shared) return true;
        return cache.resourceDirectoryRequests.values().stream().anyMatch(value -> value == shared);
    }

    @Override
    public void invalidate() {
        if (!sessionOwned) retireResourceWork();
    }

    void retainForSession() { sessionOwned = true; }

    public void invalidateForResourceSession() {
        retireResourceSession("Server Resources Are Unavailable");
    }

    void replaceForResourceSession() {
        retireResourceSession("Server Resources Changed. Reopen The Resource Browser");
    }

    private void retireResourceSession(String reason) {
        if (retired) return;
        retirementReason = reason;
        retired = true;
        retireResourceWork();
    }

    private void retireResourceWork() {
        advanceLifecycleGeneration();
        List<Async<RemotePath>> worlds;
        synchronized (this) { worlds = List.copyOf(worldObservers); worldObservers.clear(); }
        worlds.forEach(HostedResources::cancel);
        discoveringUpdates = false;
        updateDiscoveryCompleted = false;
        updateDiscoveryFailed = false;
        cancel(updateDiscovery);
        updateDiscovery = null;
        cancel(indexMaintenance);
        indexMaintenance = null;
        maintainingIndex = false;
        cancelPendingResourceNotification();
        scheduler.cancelAll();
        clearDataCache(dataCache);
        modpackCapabilities.clear();
        synchronized (this) {
            sharedRequests.clear();
            sharedViews.clear();
        }
        cacheKey = null;
    }

    private static void cancel(Async<?> request) {
        if (request != null && !request.isDone()) request.cancel();
    }

    private void cancelPendingResourceNotification() {
        synchronized (this) {
            if (pendingResourceNotification != null) pendingResourceNotification.cancel();
            pendingResourceNotification = null;
            pendingResourceNotificationFence = null;
        }
    }

    private OperationFence captureFence() {
        if (!ensureDataCache()) return null;
        HostedResourceHost host = remoteHost;
        String subjectId = host == null ? launchSubjectId() : host.resourceSubjectId();
        if (subjectId == null || subjectId.isBlank()) subjectId = launchSubjectId();
        return new OperationFence(this, lifecycleGeneration, host, host == null ? 0L : host.resourceGeneration(),
                host == null ? 0L : host.resourceAuthGeneration(), resourceHost().authenticated(), subjectId,
                resourceHost().resourceTicket(),
                ScreenManager.getInstance().getCurrentScreen(), ResourceUpdatePolicy.from(configStore));
    }

    private boolean isCurrent(OperationFence fence) {
        return isResourceCurrent(fence)
                && (fence.screen() == null || ScreenManager.getInstance().isScreenActive(fence.screen()));
    }

    private boolean isResourceCurrent(OperationFence fence) {
        return !retired && isDataCurrent(fence) && isHostCurrent(fence) && fence.lifecycleGeneration() == lifecycleGeneration;
    }

    private boolean isDataCurrent(OperationFence fence) {
        if (fence == null || fence.owner() != this || dataCache.key != null && (!Objects.equals(dataCache.key.subjectId(), fence.subjectId())
                || !Objects.equals(dataCache.key.serverId(), serverId)
                || dataCache.key.hostGeneration() != fence.hostGeneration()
                || dataCache.key.authGeneration() != fence.authGeneration()
                || !Objects.equals(dataCache.key.ticket(), fence.ticket()))) return false;
        if (fence.authenticated() != resourceHost().authenticated()) return false;
        if (!Objects.equals(fence.ticket(), resourceHost().resourceTicket())) return false;
        String currentSubjectId = launchSubjectId();
        if (!fence.subjectId().isBlank() && !currentSubjectId.isBlank() && !Objects.equals(fence.subjectId(), currentSubjectId)) {
            return false;
        }
        return true;
    }

    private boolean isHostCurrent(OperationFence fence) {
        if (fence.host() != null && (!fence.host().resourceAlive() || fence.host().resourceGeneration() != fence.hostGeneration()
                || fence.host().resourceAuthGeneration() != fence.authGeneration()
                || !Objects.equals(fence.host().resourceSubjectId(), fence.subjectId())
                || !Objects.equals(fence.host().resourceTicket(), fence.ticket()))) {
            return false;
        }
        return true;
    }

    private String resourceSubjectId() {
        HostedResourceHost host = remoteHost;
        String subjectId = host == null ? launchSubjectId() : host.resourceSubjectId();
        if (subjectId == null || subjectId.isBlank()) subjectId = launchSubjectId();
        return subjectId == null ? "" : subjectId;
    }

    private HostedResourceHost resourceHost() { return remoteHost; }

    private String launchSubjectId() { return resourceHost().resourceSubjectId(); }

    public GalleryMediaProvider galleryMedia() { return resourceHost().galleryMedia(); }

    private ResourceCacheKey resourceCacheKey() {
        if (serverId.isBlank()) return null;
        HostedResourceHost host = remoteHost;
        return new ResourceCacheKey(resourceSubjectId(), serverId, Objects.requireNonNullElse(version, ""),
                Objects.requireNonNullElse(loader, ""), host == null ? 0L : host.resourceGeneration(),
                host == null ? 0L : host.resourceAuthGeneration(), resourceHost().resourceTicket());
    }

    private void advanceLifecycleGeneration() {
        lifecycleGeneration++;
        if (lifecycleGeneration <= 0) lifecycleGeneration = 1L;
        List<Async<?>> requests;
        synchronized (this) { requests = List.copyOf(resourceRequests); resourceRequests.clear(); }
        requests.forEach(HostedResources::cancel);
        for (Async<ServerModels.Backup> backup : List.copyOf(resourceBackups)) backup.cancel();
        List<Async<HostedResourceApi.HostedModpackJob>> retired;
        synchronized (this) { retired = List.copyOf(modpackObservers); modpackObservers.clear(); }
        retired.forEach(result -> result.fail(new Async.Cancellation()));
    }

    private boolean ensureDataCache() {
        if (retired) return false;
        if (sessionOwned && (!remoteHost.resourceAlive() || !remoteHost.authenticated())) {
            invalidateForResourceSession();
            return false;
        }
        ResourceCacheKey currentKey = resourceCacheKey();
        if (Objects.equals(cacheKey, currentKey)) return true;
        if (sessionOwned) {
            invalidateForResourceSession();
            return false;
        }
        ResourceDataCache previous = dataCache;
        cacheKey = currentKey;
        dataCache = new ResourceDataCache(currentKey);
        if (previous != null && previous != dataCache) {
            cancelPendingResourceNotification();
            scheduler.cancelAll();
            clearDataCache(previous);
        }
        modpackCapabilities.clear();
        advanceLifecycleGeneration();
        return true;
    }

    <T> Async<T> request(Object operation, Supplier<Async<T>> work) {
        if (!(operation instanceof OperationFence fence) || !isResourceCurrent(fence)) return staleOperation();
        Async<T> result = Async.pending();
        synchronized (this) { resourceRequests.add(result); }
        result.whenComplete((value, failure) -> { synchronized (this) { resourceRequests.remove(result); } });
        try {
            if (result.isDone() || !isResourceCurrent(fence)) {
                result.fail(new Async.Cancellation());
                return result;
            }
            Async<T> source = Objects.requireNonNull(work.get());
            result.onCancel(source::cancel);
            source.whenComplete((value, failure) -> {
                if (!isResourceCurrent(fence)) result.fail(new Async.Cancellation());
                else if (failure != null) result.fail(failure);
                else result.complete(value);
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    private record ResourceCacheKey(String subjectId, String serverId, String version, String loader, long hostGeneration,
                                    long authGeneration, String ticket) {
    }

    private static final class ResourceDataCache {
        private final ResourceCacheKey key;
        private List<ResourceIndexOrchestrator.ResolvedEntry> indexedResources = List.of();
        private String preferredProvider;
        private final Map<String, String> resourceFailureMessages = new LinkedHashMap<>();
        private final Map<String, List<ResourceIndexOrchestrator.Entry>> resourceDirectorySnapshots = new LinkedHashMap<>();
        private final Map<String, Async<List<ServerModels.PteroFileObjectAttributes>>> resourceDirectoryRequests = new LinkedHashMap<>();
        private long resourceIndexGeneration;
        private Async<ResourceIndexOrchestrator.Result> canonicalResourceRequest;
        private ResourceIndexOrchestrator.Result canonicalResourceResult;
        private Async<ResourceIndexOrchestrator.Result> resourceHydrationRequest;
        private boolean resourceHydrationScheduled;
        private long resourceHydrationGeneration;
        private Async<ModpackProfile> modpackProfileRequest;
        private boolean modpackProfileScheduled;
        private Async<List<String>> resourceDirectoriesRequest;
        private String worldName = "world";
        private ModpackProfile modpackProfile;

        private ResourceDataCache(ResourceCacheKey key) {
            this.key = key;
        }
    }

    private static final class SharedRequest {
        private final Async<?> shared;
        private int subscribers;

        private SharedRequest(Async<?> shared) {
            this.shared = shared;
        }
    }

    private record OperationResult<T>(T value, Throwable failure) {
    }

    private record MetadataResult(OperationResult<ResourceMarketplaceProvider.Details> details,
                                         OperationResult<List<OnlineResourceVersion>> versions) {
    }

    public record ResourceFailure(String path, String message) {
        public ResourceFailure {
            path = path == null || path.isBlank() ? "/" : path;
            message = message == null || message.isBlank() ? "Resource Unavailable" : message;
        }

        public String detail() {
            return path + ": " + message;
        }
    }

    public record CanonicalResourceInventory(List<ResourceIndexOrchestrator.ResolvedEntry> entries, ModpackProfile modpack,
                                      List<ResourceFailure> failures) {
        public CanonicalResourceInventory {
            entries = entries == null ? List.of() : List.copyOf(entries);
            failures = failures == null ? List.of() : List.copyOf(failures);
        }

        public String warning() {
            return failures.stream().map(ResourceFailure::detail).reduce((left, right) -> left + "; " + right).orElse("");
        }
    }

    public record ResourceIndexMatch(String provider, OnlineResourceVersion version) {
    }

    public record ModpackProfile(String name, String provider, String projectId, String versionId, String version,
                                 Set<String> ownedPaths, Set<String> preservedPaths, String json, String author, String iconUrl) {
        public ModpackProfile {
            ownedPaths = ownedPaths == null ? Set.of() : Set.copyOf(ownedPaths);
            preservedPaths = preservedPaths == null ? Set.of() : Set.copyOf(preservedPaths);
        }

        public boolean owns(String path) {
            return ownedPaths.contains(resourcePath(path));
        }

        public ModpackProfile detach(String path) {
            String normalized = resourcePath(path);
            if (!ownedPaths.contains(normalized)) return this;
            Set<String> owned = new LinkedHashSet<>(ownedPaths);
            owned.remove(normalized);
            Set<String> preserved = new LinkedHashSet<>(preservedPaths);
            preserved.add(normalized);
            JsonObject root = HostedJson.object(json);
            JsonArray values = new JsonArray();
            preserved.stream().sorted().forEach(values::add);
            root.add("preservedConflicts", values);
            return new ModpackProfile(name, provider, projectId, versionId, version, owned, preserved, root.toString(), author, iconUrl);
        }
    }

    public record ModpackSelection(String name, String provider, String projectId, String versionId, String versionNumber,
                            String loader, String minecraftVersion, String downloadUrl) {
    }

    private Async<ResourceMarketplaceProvider.Version> installVersion(ResourceMarketplaceProvider.Card resource,
                                                                       ResourceMarketplaceProvider.Version selected,
                                                                       OperationFence fence) {
        if (selected != null) return Async.completed(selected);
        return versions(resource, fence).thenCompose(available -> available == null || available.isEmpty()
                ? Async.failed(new IllegalStateException("No Compatible Resource Version Is Available"))
                : Async.completed(available.getFirst()));
    }

    private boolean installSupported(ResourceMarketplaceProvider.Card resource) {
        return capabilitiesAvailable("files.read", "files.list", "files.pull") && installEligible(resource);
    }

    private boolean creationModpack(ResourceMarketplaceProvider.Card resource) {
        return !hasInstance() && modpackSelection != null && resource != null
                && ResourceType.getTypeFromString(resource.type()) == ResourceType.MODPACK;
    }

    private boolean installEligible(ResourceMarketplaceProvider.Card resource) {
        if (resource == null || api == null || serverId.isBlank() || marketplace == null
                || !marketplace.providers().contains(resource.provider())) return false;
        if (!marketplace.source(resource.provider()).supportsDownloads()) return false;
        ResourceType type = ResourceType.getTypeFromString(resource.type());
        if (!marketplace.supportsType(resource.provider(), type)) return false;
        return type == ResourceType.MOD && supportsMods() || type == ResourceType.PLUGIN && supportsPlugins()
                || type == ResourceType.DATA_PACK || type == ResourceType.RESOURCE_PACK || type == ResourceType.SHADER_PACK;
    }

    private boolean supportsResourceResolution(ResourceMarketplaceProvider.Card resource) {
        if (resource == null || marketplace == null || !marketplace.providers().contains(resource.provider())) return false;
        AsyncResourceProvider source = marketplace.source(resource.provider());
        return source.supportsHashLookup() || source.supportsFingerprintLookup();
    }

    private Async<Void> pullFile(String url, String directory, String filename, OperationFence fence) {
        return withCapabilities(() -> request(fence, () -> api.pullFile(serverId, url, directory, filename)), "files.pull");
    }

    private Async<Void> deleteFiles(String directory, List<String> files, OperationFence fence) {
        return withCapabilities(() -> request(fence, () -> api.deleteFiles(serverId, directory, files)), "files.delete");
    }

    private boolean capabilitiesAvailable(String... actions) {
        for (String action : actions) {
            if (!serverCapabilities.availability(server, action).available()) return false;
        }
        return true;
    }

    private CapabilityDescriptor mutationCapability(String id, String fallback, String... actions) {
        if (!ensureDataCache()) return CapabilityDescriptor.unavailable(id, retirementReason);
        if (!hasInstance()) return CapabilityDescriptor.unavailable(id, fallback);
        ServerUiCapabilityProvider.Availability availability = unavailableCapability(actions);
        return availability == null ? CapabilityDescriptor.supported(id)
                : CapabilityDescriptor.unavailable(id, reason(availability, fallback));
    }

    private <T> Async<T> withCapabilities(Supplier<Async<T>> operation, String... actions) {
        OperationFence fence = captureFence();
        if (!isResourceCurrent(fence)) return staleOperation();
        ServerUiCapabilityProvider.Availability unavailable = unavailableCapability(actions);
        if (unavailable == null) return operation.get();
        if ("Server Capabilities Are Loading".equals(unavailable.reason())) {
            return request(fence, () -> serverCapabilities.refresh(server)).thenCompose(ignored -> {
                if (!isResourceCurrent(fence)) return staleOperation();
                ServerUiCapabilityProvider.Availability refreshed = unavailableCapability(actions);
                return refreshed == null ? operation.get() : Async.failed(new UnsupportedOperationException(reason(refreshed, "Server File Capability Is Unavailable")));
            });
        }
        return Async.failed(new UnsupportedOperationException(reason(unavailable, "Server File Capability Is Unavailable")));
    }

    private ServerUiCapabilityProvider.Availability unavailableCapability(String... actions) {
        for (String action : actions) {
            ServerUiCapabilityProvider.Availability availability = serverCapabilities.availability(server, action);
            if (!availability.available()) return availability;
        }
        return null;
    }

    private static String reason(ServerUiCapabilityProvider.Availability availability, String fallback) {
        return availability == null || availability.reason().isBlank() ? fallback : availability.reason();
    }

    public static String resourceGroupContext(String serverId) {
        return "resources:" + Objects.requireNonNullElse(serverId, "");
    }

    private static String resourcePath(String value) {
        String normalized = Objects.requireNonNullElse(value, "").strip().replace('\\', '/');
        while (normalized.startsWith("/")) normalized = normalized.substring(1);
        while (normalized.contains("//")) normalized = normalized.replace("//", "/");
        String lower = normalized.toLowerCase(Locale.ROOT);
        return lower.endsWith(".disabled") ? normalized.substring(0, normalized.length() - ".disabled".length()) : normalized;
    }

    private static String environment(ServerModels.ClientServerView server, String key) {
        return server == null || server.environment == null ? null : server.environment.get(key);
    }

    private static String first(String... values) {
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.isBlank()) return value;
            }
        }
        return "";
    }

    private static ServerModels.ClientServerView serverView(String serverId) {
        ServerModels.ClientServerView server = new ServerModels.ClientServerView();
        server.identifier = serverId == null ? "" : serverId;
        return server;
    }

    private String resourceDirectory(ResourceMarketplaceProvider.Card resource) {
        ResourceType type = ResourceType.getTypeFromString(resource.type());
        return type == ResourceType.PLUGIN ? "/plugins" : type == ResourceType.DATA_PACK
                ? "/" + normalizedWorldName(dataCache.worldName) + "/datapacks" : type == ResourceType.RESOURCE_PACK
                ? "/resourcepacks" : type == ResourceType.SHADER_PACK ? "/shaderpacks" : "/mods";
    }

    @Override
    public void saveCollection(Object collection, List<ResourceMarketplaceProvider.Card> entries, Runnable callback) {
        if (callback != null) callback.run();
    }

    @Override
    public void acceptSelection(Object callback, List<ResourceMarketplaceProvider.Card> entries) {
        if (!(callback instanceof Consumer<?> consumer)) {
            log("Resource Selection Unavailable", new IllegalArgumentException("Resource Selection Callback Is Unavailable"));
            return;
        }
        try {
            @SuppressWarnings("unchecked") Consumer<List<ResourceMarketplaceProvider.Card>> typed =
                    (Consumer<List<ResourceMarketplaceProvider.Card>>) consumer;
            typed.accept(entries == null ? List.of() : List.copyOf(entries));
        } catch (RuntimeException failure) {
            log("Resource Selection Failed", failure);
        }
    }

    @Override
    public void openResource(Screen parent, ResourceMarketplaceProvider source, ResourceMarketplaceProvider.Card resource,
                             ResourceType type, boolean server, Object remoteHost, boolean reStudioContext,
                             boolean replacement, Runnable changeCallback) {
        openResource(parent, source, resource, type, server, remoteHost, reStudioContext, replacement, changeCallback, () -> true);
    }

    @Override
    public Async<ResourceOverviewScreen> prepareOverview(ReScreen parent, ResourceMarketplaceProvider source,
                                                        ResourceMarketplaceProvider.Card resource, ResourceOverviewProvider.Mode mode,
                                                        BooleanSupplier current) {
        Async<ResourceOverviewScreen> result = Async.pending();
        try {
            if (!hasInstance() || !current.getAsBoolean() || source != marketplace || resource == null
                    || mode == ResourceOverviewProvider.Mode.INSTALL) return Async.failed(new IllegalStateException("Resource Target Is Unavailable"));
            OperationFence fence = captureFence();
            installedResources().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                if (result.isDone()) return;
                try {
                    if (!isCurrent(fence) || !current.getAsBoolean()) result.cancel();
                    else if (failure != null) result.fail(failure);
                    else result.complete(new ResourceOverviewScreen(parent, new HostedResourceOverview(this, source,
                            installedCard(resource), ResourceType.getTypeFromString(resource.type()), mode, null)));
                } catch (RuntimeException error) { result.fail(error); }
            }));
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    public void openResource(Screen parent, ResourceMarketplaceProvider source, ResourceMarketplaceProvider.Card resource,
                             ResourceType type, boolean server, Object remoteHost, boolean reStudioContext,
                             boolean replacement, Runnable changeCallback, BooleanSupplier current) {
        if (!(parent instanceof ReScreen reScreen) || !current.getAsBoolean() || !ScreenManager.getInstance().isScreenActive(parent)) {
            ReLog.logger(LogTypes.USER_INTERFACE).component("Hosted Resources").debug("Resource Open Rejected Before Admission");
            return;
        }
        OperationFence fence = captureFence();
        if (!isCurrent(fence) || !current.getAsBoolean()) {
            ReLog.logger(LogTypes.USER_INTERFACE).component("Hosted Resources")
                    .with("provider", resource.provider()).with("resource", resource.id())
                    .debug("Resource Open Rejected For Inactive Route");
            return;
        }
        openResourceScreen(reScreen, source, resource, type, server, remoteHost, reStudioContext, replacement, changeCallback);
    }

    private void openResourceScreen(ReScreen parent, ResourceMarketplaceProvider source, ResourceMarketplaceProvider.Card resource,
                                    ResourceType type, boolean server, Object remoteHost, boolean reStudioContext,
                                    boolean replacement, Runnable changeCallback) {
        ResourceOverviewScreen screen = new ResourceOverviewScreen(parent,
                new HostedResourceOverview(this, source, installedCard(resource), type, replacement, changeCallback));
        ReLog.logger(LogTypes.USER_INTERFACE).component("Hosted Resources")
                .with("provider", resource.provider()).with("resource", resource.id())
                .debug("Resource Overview Opening");
        if (screen.getDesktopAppId().equals(parent.getDesktopAppId())) {
            ScreenManager.getInstance().navigate(parent, screen);
        } else {
            ScreenManager.getInstance().setScreen(screen);
        }
    }

    @Override
    public void log(String message, Throwable failure) {
        String title = message == null || message.isBlank() ? "Resource Operation Failed" : message;
        String detail = "The Resource Operation Could Not Finish. Refresh The Server And Try Again";
        ReLog.logger(LogTypes.USER_INTERFACE).component("Hosted Resources").error(title, failure);
        Notification.error(title, detail, failure);
    }

    @Override
    public Object captureOperation() {
        return captureFence();
    }

    @Override
    public boolean isOperationCurrent(Object operation, Screen screen) {
        return operation instanceof OperationFence fence && isCurrent(fence)
                && (screen == null || ScreenManager.getInstance().isScreenActive(screen));
    }

    public boolean overviewCurrent(Object operation) {
        return operation instanceof OperationFence fence && isResourceCurrent(fence);
    }

    @Override
    public boolean isRouteCurrent(Object operation) { return overviewCurrent(operation); }

    private record OperationFence(HostedResources owner, long lifecycleGeneration, HostedResourceHost host, long hostGeneration,
                                  long authGeneration, boolean authenticated, String subjectId, String ticket, Screen screen,
                                  ResourceUpdatePolicy updatePolicy) {
    }
}
