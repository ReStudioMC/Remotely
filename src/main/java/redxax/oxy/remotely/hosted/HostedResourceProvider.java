package redxax.oxy.remotely.hosted;

import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rescreen.platform.Async;
import restudio.rebase.resource.ModpackProfile;
import restudio.rebase.resource.ResourceIndexOrchestrator;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.resource.provider.OnlineResourceVersion;
import restudio.rebase.resource.provider.AsyncResourceProvider;
import restudio.rebase.resource.provider.ResourceCompatibilityTokens;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.config.RebaseConfigStore;
import restudio.rebase.ui.screens.resources.ResourceDependencies;
import restudio.rebase.ui.screens.resources.ResourceForwarding;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerUpdate;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class HostedResourceProvider implements ResourceContainerProvider {
    private final HostedResourceHost screenHost;
    private final ServerModels.ClientServerView server;
    private final ResourceMarketplaceProviderAdapter marketplace;
    private final HostedResources resourceContext;
    private final ResourceForwarding forwarding;
    private final ResourceDependencies dependencies;
    private final Map<String, ResourceMarketplaceProvider.Card> cards = new LinkedHashMap<>();
    private final Map<String, String> icons = new LinkedHashMap<>();
    private final Map<String, Identifier> iconIds = new LinkedHashMap<>();
    private Identifier missingIcon;
    private final Map<Consumer<List<ResourceContainerItem>>, Consumer<HostedResources.CanonicalResourceInventory>> snapshotListeners = new LinkedHashMap<>();
    private String lastResourceWarning = "";

    public HostedResourceProvider(HostedResourceHost screenHost, ServerModels.ClientServerView server,
                                     ResourceMarketplaceProviderAdapter marketplace, HostedResources resourceContext) {
        this(screenHost, server, marketplace, resourceContext, ResourceForwarding.none());
    }

    public HostedResourceProvider(HostedResourceHost screenHost, ServerModels.ClientServerView server,
                                     ResourceMarketplaceProviderAdapter marketplace, HostedResources resourceContext,
                                     ResourceForwarding forwarding) {
        this.screenHost = screenHost;
        this.server = server;
        this.marketplace = marketplace;
        this.resourceContext = resourceContext;
        this.dependencies = ResourceDependencies.persisted(resource -> resourceContext.request(resourceContext.captureOperation(), () ->
                marketplace.source(resource.getProviderName()).getResourceVersionAsync(resource.getVersionId())));
        this.forwarding = forwarding == null ? ResourceForwarding.none() : forwarding;
    }

    @Override
    public ResourceForwarding forwarding() {
        return forwarding;
    }

    @Override
    public Object instance() {
        return server;
    }

    @Override
    public RebaseConfigStore resourceSettings() {
        return resourceContext.resourceConfig();
    }

    @Override
    public Async<List<ResourceContainerItem>> load(boolean force) {
        Object operation = resourceContext.captureOperation();
        if (!resourceContext.isRouteCurrent(operation)) return Async.failed(new Async.Cancellation());
        if (force) dependencies.clear();
        return resourceContext.canonicalResourceInventory(force).thenApply(inventory -> {
            if (!resourceContext.isRouteCurrent(operation)) throw new Async.Cancellation();
            return resourceSnapshot(inventory);
        });
    }

    @Override
    public Async<Void> retryIdentification(List<ResourceContainerItem> resources) {
        return resourceContext.retryIdentification(resources);
    }

    @Override
    public long pollIntervalMillis() {
        return 5000;
    }

    @Override
    public void addResourceSnapshotListener(Consumer<List<ResourceContainerItem>> listener) {
        if (listener == null || snapshotListeners.containsKey(listener)) return;
        Consumer<HostedResources.CanonicalResourceInventory> bridge = inventory -> listener.accept(resourceSnapshot(inventory));
        snapshotListeners.put(listener, bridge);
        resourceContext.addCanonicalInventoryListener(bridge);
    }

    @Override
    public void removeResourceSnapshotListener(Consumer<List<ResourceContainerItem>> listener) {
        Consumer<HostedResources.CanonicalResourceInventory> bridge = snapshotListeners.remove(listener);
        if (bridge != null) resourceContext.removeCanonicalInventoryListener(bridge);
    }

    private List<ResourceContainerItem> resourceSnapshot(HostedResources.CanonicalResourceInventory inventory) {
        Map<String, String> previousIcons = new LinkedHashMap<>(icons);
        cards.clear();
        icons.clear();
        if (inventory == null) {
            releaseIcons();
            forwarding.admit(List.of());
            return List.of();
        }
        String warning = inventory.warning();
        if (!warning.equals(lastResourceWarning)) {
            lastResourceWarning = warning;
            if (!warning.isBlank()) new Notification("Some Resources Could Not Be Loaded",
                    "Showing Available Resources. " + warning, Notification.Type.WARN);
        }
        List<ResourceContainerItem> resources = inventory.entries().stream().filter(Objects::nonNull)
                .map(this::resource).toList();
        List<ResourceContainerItem> nested = hierarchy(resources, inventory.modpack());
        HostedResources.ModpackProfile profile = inventory.modpack();
        if (profile != null && !nested.isEmpty() && nested.getFirst().getIconUrl() != null) {
            icons.put(key(nested.getFirst()), nested.getFirst().getIconUrl());
        }
        if (profile != null && !nested.isEmpty() && profile.provider() != null && !profile.provider().isBlank()
                && profile.projectId() != null && !profile.projectId().isBlank()) {
            ResourceMarketplaceProvider.Card card = new ResourceMarketplaceProvider.Card(profile.provider(), profile.projectId(),
                    profile.projectId(), ResourceType.MODPACK.getModrinthProjectType(), profile.name(), nested.getFirst().getDescription(),
                    List.of(), 0, 0, null, null, true, false);
            cards.put(nested.getFirst().path(), card);
        }
        List<Map.Entry<String, Identifier>> staleIcons = iconIds.entrySet().stream().filter(entry -> {
            String key = entry.getKey();
            String previous = previousIcons.get(key);
            String current = icons.get(key);
            return !(Objects.equals(previous, current) && current != null && !current.isBlank());
        }).toList();
        staleIcons.forEach(entry -> releaseIcon(entry.getKey(), entry.getValue()));
        forwarding.admit(nested);
        dependencies.prime(nested);
        return nested;
    }

    @Override
    public Async<Void> delete(ResourceContainerItem resource, boolean permanent) {
        Object operation = resourceContext.captureOperation();
        if (!resourceContext.isRouteCurrent(operation)) return Async.failed(new Async.Cancellation());
        if (!fileCapability("files.delete").available()) return failed("Resource Removal Is Unavailable");
        if (resource.isModpack()) {
            ResourceMarketplaceProvider.Card card = card(resource);
            if (card != null && resourceContext.supports(ResourceMarketplaceProvider.Action.DELETE, card)) {
                return resourceContext.action(ResourceMarketplaceProvider.Action.DELETE, card, null, null);
            }
            return deleteFile(operation, directory(resource), resource.getFileName());
        }
        ResourceContainerItem.FileIdentity file = ResourceContainerItem.FileIdentity.of(resource);
        return resourceContext.canonicalResourceInventory(false).thenCompose(inventory -> {
            ResourceIndexOrchestrator.ResolvedEntry selected = inventory.entries().stream()
                    .filter(entry -> file.matches(entry.path(), resourceType(entry.directoryPath()), entry.enabled(), entry.hash()))
                    .findFirst().orElse(null);
            if (selected == null) return Async.failed(new IllegalStateException("Resource Changed. Refresh And Try Again."));
            return deleteFile(operation, directory(file.path()), selected.fileName());
        });
    }

    private Async<Void> deleteFile(Object operation, String directory, String filename) {
        return resourceContext.request(operation, () -> screenHost.screenHost().capabilities(server).deleteFiles(server, directory, List.of(filename)))
                .thenCompose(ignored -> resourceContext.isRouteCurrent(operation)
                        ? resourceContext.canonicalResourceInventory(true).thenApply(inventory -> null) : Async.failed(new Async.Cancellation()));
    }

    @Override
    public Async<Boolean> detach(ResourceContainerItem resource) {
        return resourceContext.detachResource(key(resource));
    }

    @Override
    public Async<Map<String, OnlineResourceVersion>> checkUpdates(List<ResourceContainerItem> resources,
                                                                  BiConsumer<Integer, Integer> progress) {
        return checkUpdateResult(resources, progress).thenApply(UpdateCheck::updates);
    }

    @Override
    public Async<UpdateCheck> checkUpdateResult(List<ResourceContainerItem> resources, BiConsumer<Integer, Integer> progress) {
        List<ResourceContainerUpdate.Source> selected = resources == null ? List.of()
                : resources.stream().filter(Objects::nonNull).map(ResourceContainerUpdate.Source::of).toList();
        return resourceContext.checkUpdates(selected, progress);
    }

    @Override
    public Async<OnlineResourceVersion> checkUpdate(ResourceContainerItem resource) {
        if (resource == null) return Async.completed(null);
        ResourceContainerUpdate.Source source = ResourceContainerUpdate.Source.of(resource);
        return resourceContext.checkUpdates(List.of(source), null).thenApply(result -> {
            if (result.unchecked() > 0) throw new IllegalStateException(result.warning().isBlank() ? "The Resource Could Not Be Checked" : result.warning());
            return result.updates().get(source.file().updateKey());
        });
    }

    @Override
    public Async<Void> update(ResourceContainerItem resource, OnlineResourceVersion version,
                              BiConsumer<Long, Long> progress, Runnable refreshed, boolean backup) {
        if (resource == null) return failed("Resource Update Is Unavailable");
        return updateAll(List.of(new ResourceContainerUpdate(resource, version)),
                progress == null ? null : (status, percentage) -> progress.accept((long) percentage, 100L), refreshed, backup);
    }

    @Override
    public Async<Void> update(ResourceContainerItem resource, OnlineResourceVersion version, BiConsumer<Long, Long> progress,
                              Runnable refreshed, boolean backup, boolean repair, BiConsumer<String, Integer> status) {
        if (repair) return failed("Dependency Repair During Updates Is Unavailable");
        if (resource == null) return failed("Resource Update Is Unavailable");
        return updateAll(List.of(new ResourceContainerUpdate(resource, version)), status, refreshed, backup);
    }

    @Override
    public Async<Void> updateAll(List<ResourceContainerUpdate> updates, BiConsumer<String, Integer> progress,
                                 Runnable refreshed, boolean backup) {
        return resourceContext.updateRows(updates == null ? List.of() : List.copyOf(updates), backup, progress, refreshed);
    }

    @Override
    public Async<ResourceDependencies.Plan> dependencies(ResourceContainerItem resource, List<ResourceContainerItem> inventory) {
        return resourceContext.request(resourceContext.captureOperation(), () -> dependencies.enablePlan(resource, inventory));
    }

    @Override
    public Async<ResourceDependencies.Removal> dependents(List<ResourceContainerItem> selected, List<ResourceContainerItem> inventory, boolean deleting) {
        return resourceContext.request(resourceContext.captureOperation(), () -> dependencies.removal(selected, inventory, deleting));
    }

    @Override
    public Async<ResourceDependencies.Plan> dependencyChange(ResourceContainerItem resource, OnlineResourceVersion version, List<ResourceContainerItem> inventory) {
        return resourceContext.request(resourceContext.captureOperation(), () -> dependencies.change(resource, version, inventory));
    }

    @Override
    public Async<ResourceDependencies.UpdateReview> dependencyUpdates(List<ResourceContainerUpdate> updates, List<ResourceContainerItem> inventory) {
        return resourceContext.request(resourceContext.captureOperation(), () -> dependencies.reviewUpdates(updates, inventory));
    }

    @Override
    public String dependencyName(String provider, String project) {
        return marketplace.residentProjectTitle(provider, project);
    }

    @Override
    public boolean canInstallDependencies() {
        return fileCapability("files.pull").available();
    }

    @Override
    public Async<OnlineResourceVersion> dependencyVersion(ResourceContainerItem resource, String project, String version) {
        Object operation = resourceContext.captureOperation();
        if (!resourceContext.isRouteCurrent(operation)) return Async.failed(new Async.Cancellation());
        AsyncResourceProvider provider = marketplace.source(resource.getProviderName());
        String gameVersion = resourceContext.versionId();
        Async<OnlineResourceVersion> request = resourceContext.request(operation, () -> version != null && !version.isBlank()
                ? provider.getResourceVersionAsync(version)
                : provider.getLatestCompatibleVersionAsync(project, resourceContext.providerLoaderTokens(resource.getType()),
                gameVersion == null || gameVersion.isBlank() ? List.of() : List.of(gameVersion), resource.getType()).thenApply(value -> value.orElse(null)));
        return request.thenApply(value -> {
            if (value == null || !ResourceCompatibilityTokens.matches(value, resourceContext.providerLoaderTokens(resource.getType()), gameVersion, resource.getType())) {
                throw new IllegalStateException("No Compatible Required Dependency Is Available");
            }
            return value;
        });
    }

    @Override
    public Async<Void> installDependency(ResourceContainerItem resource, OnlineResourceVersion version) {
        return resourceContext.installDependency(resource, version);
    }

    @Override
    public Async<Void> repairDependencies(ResourceContainerItem resource, List<ResourceContainerItem> inventory) {
        return repairDependencies(resource, inventory, null);
    }

    @Override
    public Async<Void> repairDependencies(ResourceContainerItem resource, List<ResourceContainerItem> inventory, BiConsumer<String, Integer> progress) {
        if (!resourceContext.isRouteCurrent(resourceContext.captureOperation())) return Async.failed(new Async.Cancellation());
        return dependencies.repair(resource, inventory, this, progress);
    }

    @Override
    public Async<Void> toggle(ResourceContainerItem resource, boolean enabled) {
        Object operation = resourceContext.captureOperation();
        if (!resourceContext.isRouteCurrent(operation)) return Async.failed(new Async.Cancellation());
        if (resource == null || !fileCapability("resources.toggle").available()) return failed("Resource Toggle Is Unavailable");
        String source = key(resource);
        boolean disabled = source.toLowerCase(Locale.ROOT).endsWith(".disabled");
        String target = enabled && disabled ? source.substring(0, source.length() - ".disabled".length())
                : !enabled && !disabled ? source + ".disabled" : source;
        if (source.equals(target)) {
            resource.setEnabled(enabled);
            return Async.completed(null);
        }
        return resourceContext.request(operation, () -> screenHost.api().toggleResource(resourceContext.instanceId(), source, enabled))
                .handle((ignored, failure) -> failure)
                .thenCompose(failure -> {
                    if (!resourceContext.isOperationCurrent(operation, null)) return Async.failed(new Async.Cancellation());
                    if (failure == null) {
                        applyToggle(resource, source, target, enabled);
                        return Async.completed(null);
                    }
                    String directory = directory(resource);
                    String sourceName = source.substring(source.lastIndexOf('/') + 1);
                    String targetName = target.substring(target.lastIndexOf('/') + 1);
                    return resourceContext.request(operation, () -> screenHost.api().listResourceFiles(resourceContext.instanceId(), directory))
                            .handle((files, readFailure) -> readFailure == null && files != null
                                    && files.stream().anyMatch(file -> file != null && targetName.equals(file.name))
                                    && files.stream().noneMatch(file -> file != null && sourceName.equals(file.name)))
                            .thenCompose(confirmed -> {
                                if (!resourceContext.isOperationCurrent(operation, null)) return Async.failed(new Async.Cancellation());
                                if (!confirmed) return Async.failed(failure);
                                applyToggle(resource, source, target, enabled);
                                return Async.completed(null);
                            });
                });
    }

    private void applyToggle(ResourceContainerItem resource, String source, String target, boolean enabled) {
        resource.path(target);
        resource.setEnabled(enabled);
        ResourceMarketplaceProvider.Card card = cards.remove(source);
        if (card != null) cards.put(target, card);
        String icon = icons.remove(source);
        if (icon != null) icons.put(target, icon);
        Identifier iconId = iconIds.remove(source);
        if (iconId != null) iconIds.put(target, iconId);
        resourceContext.resourceToggled(source, target, resource);
    }

    @Override
    public Map<String, List<String>> groups() {
        return resourceContext.resourceGroups();
    }

    @Override
    public void saveGroups(Map<String, List<String>> groups) {
        resourceContext.saveResourceGroups(groups);
    }

    @Override
    public void openBrowser(ReScreen parent) {
        if (!resourceContext.isRouteCurrent(resourceContext.captureOperation())) return;
        if (parent != null && screenHost != null && server != null) {
            screenHost.openResourceBrowser(parent, server, HostedResources.defaultResourceType(server.loader));
        }
    }

    @Override
    public void openResource(ReScreen parent, ResourceContainerItem resource, Runnable refreshed) {
        openResource(parent, resource, refreshed, () -> true);
    }

    @Override
    public void openResource(ReScreen parent, ResourceContainerItem resource, Runnable refreshed, BooleanSupplier current) {
        if (!current.getAsBoolean() || !resourceContext.isRouteCurrent(resourceContext.captureOperation())) return;
        ResourceMarketplaceProvider.Card card = card(resource);
        if (card == null && resource != null && resource.getPageUrl() != null && !resource.getPageUrl().isBlank()) {
            ScreenManager.getInstance().runtime().hostActions().openBrowser(resource.getPageUrl());
            return;
        }
        if (card != null && card.provider() != null) {
            resourceContext.openResource(parent, marketplace, card, resource.getType(), true, screenHost, false, false, refreshed, current);
        }
    }

    @Override
    public void resolveIcon(ResourceContainerItem resource, Consumer<Identifier> resolved) {
        if (resolved == null) return;
        if (!resourceContext.isRouteCurrent(resourceContext.captureOperation())) {
            resolved.accept(missingIcon());
            return;
        }
        String resourceKey = key(resource);
        String icon = icons.get(resourceKey);
        Identifier current = iconIds.get(resourceKey);
        if (icon == null || icon.isBlank()) {
            if (current != null) {
                releaseIcon(resourceKey, current);
            }
            resolved.accept(missingIcon());
            return;
        }
        if (current == null && screenHost != null && screenHost.screenHost().application() != null) {
            current = screenHost.screenHost().application().registerRemoteImage(icon);
            if (current != null) iconIds.put(resourceKey, current);
        }
        resolved.accept(current);
    }

    private Identifier missingIcon() {
        if (missingIcon == null) missingIcon = Identifier.icon("missing.png");
        return missingIcon;
    }

    @Override
    public void stopWatching() {
        dependencies.clear();
        releaseIcons();
    }

    private void releaseIcons() {
        if (screenHost == null || screenHost.screenHost().application() == null) {
            iconIds.clear();
            return;
        }
        Map<String, Identifier> owned = new LinkedHashMap<>(iconIds);
        iconIds.clear();
        owned.values().forEach(screenHost.screenHost().application()::releaseRemoteImage);
    }

    private void releaseIcon(String resourceKey, Identifier icon) {
        iconIds.remove(resourceKey, icon);
        if (screenHost != null && screenHost.screenHost().application() != null) screenHost.screenHost().application().releaseRemoteImage(icon);
    }

    @Override
    public CapabilityDescriptor capability(String id) {
        if (!resourceContext.isRouteCurrent(resourceContext.captureOperation())) return CapabilityDescriptor.unavailable(id, "Server Resources Are Unavailable");
        if (CAPABILITY_TOGGLE.equals(id)) return fileCapability("resources.toggle");
        if (CAPABILITY_DELETE.equals(id)) return fileCapability("files.delete");
        if (CAPABILITY_OPEN.equals(id)) return CapabilityDescriptor.supported(id);
        if (CAPABILITY_IDENTIFY.equals(id)) return fileCapability("files.list");
        return resourceContext.capability(id);
    }

    private ResourceContainerItem resource(ResourceIndexOrchestrator.ResolvedEntry source) {
        ResourceType type = resourceType(source.directoryPath());
        String path = source.path();
        ResourceIndexOrchestrator.ResolvedMetadata metadata = source.metadata();
        String filename = source.fileName();
        ResourceContainerItem resource = new ResourceContainerItem(null, type, filename, source.enabled());
        resource.path(path);
        resource.setFileHash(source.hash());
        resource.setFileTimes(source.createdAt(), source.mtime());
        if (metadata == null) metadata = rememberedMetadata(path);
        if (metadata != null) {
            resource.setName(metadata.name() == null || metadata.name().isBlank() ? filename : metadata.name());
            resource.setDescription(metadata.description());
            if (metadata.version() != null && !metadata.version().isBlank()) resource.setVersion(metadata.version());
            resource.setAuthors(metadata.authors());
            resource.setProviderName(metadata.provider());
            resource.setProjectId(metadata.projectId());
            resource.setVersionId(metadata.versionId());
            resource.setIconUrl(metadata.iconUrl());
            resource.setPageUrl(metadata.pageUrl());
            resource.setMetadataStatus(metadata.status());
            resource.availableUpdate(metadata.availableUpdate());
        }
        if (metadata != null && metadata.provider() != null && !metadata.provider().isBlank()
                && metadata.projectId() != null && !metadata.projectId().isBlank()) {
            ResourceMarketplaceProvider.Card card = new ResourceMarketplaceProvider.Card(metadata.provider(), metadata.projectId(),
                    metadata.projectId(), type.getModrinthProjectType(), resource.getName(), resource.getDescription(), resource.getAuthors(),
                    0, 0, metadata.iconUrl(), null, true, metadata.availableUpdate() != null);
            cards.put(resource.path(), card);
        }
        if (metadata != null && metadata.iconUrl() != null && !metadata.iconUrl().isBlank()) icons.put(resource.path(), metadata.iconUrl());
        else resource.setIconId(missingIcon());
        return resource;
    }

    private ResourceIndexOrchestrator.ResolvedMetadata rememberedMetadata(String path) {
        ResourceMarketplaceProvider.Card card = cards.get(path);
        if (card == null || card.iconUrl() == null || card.iconUrl().isBlank()) return null;
        return new ResourceIndexOrchestrator.ResolvedMetadata(card.provider(), card.id(), null, null,
                card.title(), card.description(), card.authors(), String.join(", ", card.gameVersions() == null ? List.of() : card.gameVersions()),
                card.iconUrl(), null);
    }

    private static ResourceType resourceType(String directory) {
        String value = directory == null ? "" : directory.toLowerCase();
        if (value.contains("resourcepack")) return ResourceType.RESOURCE_PACK;
        if (value.contains("shaderpack")) return ResourceType.SHADER_PACK;
        if (value.contains("datapack")) return ResourceType.DATA_PACK;
        return value.contains("plugin") ? ResourceType.PLUGIN : ResourceType.MOD;
    }

    public static List<ResourceContainerItem> hierarchy(List<ResourceContainerItem> resources,
                                                 HostedResources.ModpackProfile profile) {
        List<ResourceContainerItem> flat = resources == null ? List.of() : resources.stream().filter(value -> value != null).toList();
        if (profile == null) return flat;
        List<ResourceContainerItem> children = flat.stream().filter(resource -> profile.owns(resource.path())).toList();
        List<ResourceContainerItem> independent = flat.stream().filter(resource -> !profile.owns(resource.path())).toList();
        ResourceContainerItem parent = new ResourceContainerItem(".meta/modpack-profile.json", ResourceType.MODPACK,
                "modpack-profile.json", true);
        parent.setModpack(true);
        parent.setName(profile.name());
        parent.setDescription(modpackDescription(children));
        parent.setVersion(ModpackProfile.displayVersion(profile.provider(), profile.version()));
        String author = ModpackProfile.displayAuthor(profile.provider(), profile.author());
        if (author != null) parent.setAuthors(List.of(author));
        if (ModpackProfile.SYNC_PROVIDER.equals(profile.provider())) parent.setIconUrl(ModpackProfile.syncIcon(profile.iconUrl()));
        parent.setProviderName(profile.provider());
        parent.setProjectId(profile.projectId());
        parent.setVersionId(profile.versionId());
        parent.setChildren(children);
        List<ResourceContainerItem> nested = new ArrayList<>();
        nested.add(parent);
        nested.addAll(independent);
        return List.copyOf(nested);
    }

    private static String modpackDescription(List<ResourceContainerItem> children) {
        int mods = 0;
        int resourcePacks = 0;
        int shaders = 0;
        int other = 0;
        for (ResourceContainerItem child : children) {
            switch (child.getType()) {
                case MOD -> mods++;
                case RESOURCE_PACK -> resourcePacks++;
                case SHADER_PACK -> shaders++;
                default -> other++;
            }
        }
        return "Mods: " + mods + " · Resource Packs: " + resourcePacks + " · Shaders: " + shaders + " · Other: " + other;
    }

    private ResourceMarketplaceProvider.Card card(ResourceContainerItem resource) {
        return cards.get(key(resource));
    }

    private CapabilityDescriptor fileCapability(String action) {
        if (!resourceContext.isRouteCurrent(resourceContext.captureOperation())) return CapabilityDescriptor.unavailable(action, "Server Resources Are Unavailable");
        if (screenHost == null || server == null) return CapabilityDescriptor.unavailable(action, "Server File Capability Is Unavailable");
        var availability = screenHost.screenHost().capabilities(server).availability(server, action);
        return availability.available() ? CapabilityDescriptor.supported(action)
                : CapabilityDescriptor.unavailable(action, availability.reason().isBlank()
                ? "Server File Capability Is Unavailable" : availability.reason());
    }

    private static String key(ResourceContainerItem resource) {
        return resource == null ? "" : resource.path();
    }

    private static String directory(ResourceContainerItem resource) {
        return directory(key(resource));
    }

    private static String directory(String path) {
        String normalized = path.replace('\\', '/');
        int separator = normalized.lastIndexOf('/');
        return separator < 0 ? "/" : normalized.substring(0, separator);
    }

    private static <T> Async<T> failed(String message) {
        return Async.failed(new UnsupportedOperationException(message));
    }
}
