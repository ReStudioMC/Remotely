package redxax.oxy.remotely.ui.server;

import restudio.rebase.backend.RemoteFileTransfer;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.resource.ResourceRequirements;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.provider.ResourceCompatibilityTokens;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.ui.screens.resources.ResourceContainerUpdate;
import restudio.rebase.ui.screens.resources.ResourceEnablePopup;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.rescreen.ReScreen;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class NetworkResources {
    private static final Pattern FILE_VERSION = Pattern.compile("[-_. +](?:mc|v)?[0-9]+(?:[.+_-].*)?$");

    static String fileFamily(String name) {
        String base = name.toLowerCase(Locale.ROOT);
        if (base.endsWith(".disabled")) base = base.substring(0, base.length() - 9);
        if (base.endsWith(".jar")) base = base.substring(0, base.length() - 4);
        return FILE_VERSION.matcher(base).replaceFirst("");
    }

    record Server(NetworkOverviewProvider.ServerView view, Object target, ResourceContainerProvider resources, ResourceBrowserContext context,
                  List<ResourceContainerItem> inventory, List<ResourceContainerItem> files) {
        String name() {
            return view.name();
        }

        boolean supports(ResourceType type) {
            return (type == ResourceType.PLUGIN ? context.supportsPlugins() : context.supportsMods())
                    || files.stream().anyMatch(file -> file.getType() == type);
        }

        String software() {
            String software = context.serverSoftwareType();
            return software == null || software.isBlank() ? view.proxy() ? "Proxy" : "Server" : software;
        }

        boolean pending() {
            return resources.pollIntervalMillis() > 0 && (resources.metadataPending() || files.stream()
                    .anyMatch(file -> file.pendingFile() || "pending".equals(file.getMetadataStatus())));
        }

        Async<Server> refresh() {
            return NetworkResources.inventory(view, target, resources, context, !resources.metadataPending());
        }

        boolean backup() {
            return resources.available(ResourceContainerProvider.CAPABILITY_BACKUP);
        }

        List<ResourceContainerItem> matches(Project project) {
            return files.stream().filter(file -> Project.of(file).equals(project)).toList();
        }
    }

    record Project(ResourceType type, String provider, String id) {
        static Project of(ResourceContainerItem item) {
            if (item.hasMarketplaceProject()) return new Project(item.getType(), item.getProviderName().toLowerCase(Locale.ROOT), item.getProjectId());
            if (item.getRequirements() != null) return new Project(item.getType(), "", "declared:" + ResourceRequirements.key(item.getRequirements().name()));
            String name = item.getFileName().toLowerCase(Locale.ROOT);
            return new Project(item.getType(), "", name.endsWith(".disabled") ? name.substring(0, name.length() - 9) : name);
        }
    }

    record Copy(Server server, ResourceContainerItem file) {
        String version() {
            String version = file.getVersion();
            return version == null || version.isBlank() || "N/A".equals(version) ? file.getFileName() : version;
        }

        String incompatible(Server destination) {
            if (server == destination) return "Source";
            ResourceType type = file.getType();
            if (!jar(file.getFileName()) || !file.isEnabled() || file.pendingFile()) return "Select An Enabled JAR File";
            if (server.view().proxy() != destination.view().proxy() || !destination.supports(type)) return "Different Server Type";
            if (type == ResourceType.MOD && !Objects.equals(server.context().minecraftVersion(), destination.context().minecraftVersion())) return "Different Minecraft Version";
            if (type == ResourceType.MOD && server.context().providerLoaderTokens(type).stream().noneMatch(destination.context().providerLoaderTokens(type)::contains)) {
                return "Different Mod Loader";
            }
            return "";
        }

        String blocked(Server destination) {
            ResourceType type = file.getType();
            String reason = incompatible(destination);
            if (!reason.isBlank()) return reason;
            List<ResourceContainerItem> matches = destination.matches(Project.of(file));
            String family = fileFamily(file.getFileName());
            for (ResourceContainerItem other : destination.files()) {
                if (other.getType() != type || matches.contains(other)) continue;
                if (family.equals(fileFamily(other.getFileName()))
                        || file.getRequirements() != null && other.getRequirements() != null
                        && file.getRequirements().name().equalsIgnoreCase(other.getRequirements().name())) {
                    return "Check Existing " + other.getFileName();
                }
            }
            if (matches.size() > 1) return "Multiple Copies Installed";
            if (!matches.isEmpty()) {
                ResourceContainerItem current = matches.getFirst();
                if (current.pendingFile()) return "File Is Changing";
                if (!current.isEnabled()) return "Installed But Disabled";
                if (file.getFileHash() != null && !file.getFileHash().isBlank() && file.getFileHash().equals(current.getFileHash())) return "Already Installed";
                if (file.hasMarketplaceProject() && file.getVersionId() != null && !file.getVersionId().isBlank()) {
                    if (file.getVersionId().equals(current.getVersionId())) return "Already Installed";
                    return destination.resources().available(ResourceContainerProvider.CAPABILITY_UPDATE_SELECTION) ? "" : "Updates Unavailable";
                }
                if (!file.getFileName().equals(current.getFileName())) return "Different File Installed";
            }
            return "";
        }

        Async<Void> sync(ReScreen screen, ServerScreenHost host, Server destination, BooleanSupplier current) {
            require(current);
            List<ResourceContainerItem> matches = destination.matches(Project.of(file));
            if (!matches.isEmpty() && file.hasMarketplaceProject() && file.getVersionId() != null && !file.getVersionId().isBlank()) {
                String reason = blocked(destination);
                if (!reason.isBlank()) return Async.failed(new IllegalStateException(reason));
                ResourceContainerItem installed = matches.getFirst();
                return destination.resources().dependencyVersion(installed, file.getProjectId(), file.getVersionId()).thenCompose(version -> {
                    require(current);
                    if (version == null || !file.getVersionId().equals(version.id) || !file.getProjectId().equals(version.projectId)) {
                        throw new IllegalStateException("Version Is Unavailable");
                    }
                    return update(screen, destination, List.of(new ResourceContainerUpdate(installed, version)), destination.backup(), current);
                });
            }
            return send(host, destination, current);
        }

        Async<Void> send(ServerScreenHost host, Server destination, BooleanSupplier current) {
            require(current);
            String reason = blocked(destination);
            if (!reason.isBlank()) return Async.failed(new IllegalStateException(reason));
            ServerScreenHost.StorageFiles source = host.storageFiles(server.target());
            ServerScreenHost.StorageFiles target = host.storageFiles(destination.target());
            RemotePath folder = target.root().resolve(file.getType().getDirectoryName());
            RemotePath path = source.root().resolve(file.getType().getDirectoryName()).resolve(file.getFileName());
            return prepareFolder(destination, target, file.getType(), List.of(file.getFileName()), current).thenCompose(ignored -> {
                require(current);
                return RemoteFileTransfer.transfer(source.provider(), List.of(path), target.provider(), folder, false, null);
            }).thenApply(result -> {
                if (result.failure() != null) throw new IllegalStateException(result.failure().detail());
                if (result.copiedCount() != 1) throw new IllegalStateException("Copy Was Not Confirmed");
                return null;
            });
        }
    }

    static Async<Server> load(ServerScreenHost host, NetworkOverviewProvider.ServerView view, Object target, boolean force) {
        if (target == null) throw new IllegalStateException("Server Is Unavailable");
        ResourceContainerProvider provider = host.resourceSearchProvider(target);
        ResourceBrowserContext context = host.resourceSearchContext(target, host.resourceSearchMarketplace(target));
        if (provider == null || !provider.supportsContainer() || context == null) throw new IllegalStateException("Resources Are Unavailable");
        return inventory(view, target, provider, context, force);
    }

    private static Async<Server> inventory(NetworkOverviewProvider.ServerView view, Object target, ResourceContainerProvider provider,
                                           ResourceBrowserContext context, boolean force) {
        return provider.loadInventory(force).thenApply(inventory -> {
            List<ResourceContainerItem> files = new ArrayList<>();
            collect(inventory, files);
            return new Server(view, target, provider, context, inventory, List.copyOf(files));
        });
    }

    private static void collect(List<ResourceContainerItem> inventory, List<ResourceContainerItem> files) {
        for (ResourceContainerItem item : inventory) {
            if (item.getType() == ResourceType.MOD || item.getType() == ResourceType.PLUGIN) files.add(item);
            collect(item.getChildren(), files);
        }
    }

    static Async<Void> update(ReScreen screen, Server server, List<ResourceContainerUpdate> selected, boolean backup, BooleanSupplier current) {
        require(current);
        return ResourceEnablePopup.updates(screen, server.resources(), selected, true, null).thenCompose(review -> {
            require(current);
            return server.resources().updateAll(review.updates(), (step, percent) -> {}, () -> {}, backup);
        });
    }

    static boolean jar(String name) {
        return name != null && name.length() > 4 && name.toLowerCase(Locale.ROOT).endsWith(".jar")
                && !name.contains("/") && !name.contains("\\") && !name.contains(":") && name.indexOf(0) < 0;
    }

    static boolean accepts(Server server, ResourceType type, List<TransferSource> files) {
        if (type != ResourceType.PLUGIN && type != ResourceType.MOD || !server.supports(type) || files.isEmpty()
                || files.stream().anyMatch(file -> !jar(file.name()))) return false;
        List<String> loaders = server.context().providerLoaderTokens(type);
        return files.stream().allMatch(file -> ResourceCompatibilityTokens.matches(List.of(), List.of(), file.name(), loaders, null, type));
    }

    static String conflict(Server server, ResourceType type, List<TransferSource> files) {
        if (!accepts(server, type, files)) return "Unsupported";
        for (TransferSource source : files) {
            String family = fileFamily(source.name());
            for (ResourceContainerItem installed : server.files()) {
                if (installed.getType() != type || !family.equals(fileFamily(installed.getFileName()))) continue;
                if (installed.pendingFile()) return "File Is Changing";
                if (!installed.isEnabled()) return "Installed But Disabled";
                if (!source.name().equals(installed.getFileName())) return "Check Existing " + installed.getFileName();
            }
        }
        return "";
    }

    static Async<Void> install(ServerScreenHost host, Server server, ResourceType type, List<TransferSource> files, BooleanSupplier current) {
        require(current);
        String problem = conflict(server, type, files);
        if (!problem.isBlank()) return Async.failed(new IllegalStateException(problem));
        ServerScreenHost.StorageFiles target = host.storageFiles(server.target());
        RemotePath folder = target.root().resolve(type.getDirectoryName());
        return prepareFolder(server, target, type, files.stream().map(TransferSource::name).toList(), current).thenCompose(ignored -> Async.supplyAsync(() -> {
            require(current);
            List<TransferSource> copies = new ArrayList<>();
            try {
                for (TransferSource file : files) {
                    TransferSource copy = file.replay();
                    if (copy == null) throw new IllegalStateException("Choose These Files Again To Install Them");
                    copies.add(copy);
                }
                return copies;
            } catch (RuntimeException failure) {
                copies.forEach(TransferSource::close);
                throw failure;
            }
        })).thenCompose(copies -> {
            try {
                require(current);
                return target.provider().upload(copies, folder);
            } catch (RuntimeException failure) {
                copies.forEach(TransferSource::close);
                throw failure;
            }
        });
    }

    private static Async<Void> prepareFolder(Server server, ServerScreenHost.StorageFiles target, ResourceType type, List<String> names,
                                           BooleanSupplier current) {
        RemotePath folder = target.root().resolve(type.getDirectoryName());
        var capability = target.provider().uploadCapability(folder);
        if (!capability.available()) return Async.failed(new IllegalStateException(capability.detail()));
        return target.provider().exists(folder).thenCompose(exists -> {
            require(current);
            if (!exists) return target.provider().createDirectory(folder);
            Set<String> families = names.stream().map(NetworkResources::fileFamily).collect(Collectors.toSet());
            Set<String> replacements = server.files().stream().filter(file -> file.getType() == type && file.isEnabled() && !file.pendingFile())
                    .map(ResourceContainerItem::getFileName).filter(names::contains).collect(Collectors.toSet());
            return target.provider().ls(folder).thenApply(entries -> {
                for (var entry : entries) {
                    String name = entry.path().fileName();
                    if ((jar(name) || name.toLowerCase(Locale.ROOT).endsWith(".jar.disabled")) && families.contains(fileFamily(name))
                            && (entry.isDirectory() || !replacements.contains(name))) {
                        throw new IllegalStateException("Check Existing " + name + " Before Installing");
                    }
                }
                return null;
            });
        });
    }

    private static void require(BooleanSupplier current) {
        if (!current.getAsBoolean()) throw new IllegalStateException("Network Changed. Review The Selected Servers");
    }
}
