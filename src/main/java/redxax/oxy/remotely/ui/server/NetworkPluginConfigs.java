package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.network.NetworkPathSync;
import redxax.oxy.remotely.network.NetworkSharedDataPolicy;
import redxax.oxy.remotely.ui.server.NetworkResources.Copy;
import redxax.oxy.remotely.ui.server.ServerScreenHost.StorageFiles;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.RemoteFileSystemProvider.FileEntry;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TreeIndex;
import restudio.rebase.resource.ResourceType;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

final class NetworkPluginConfigs {
    private static final String PLUGINS = ResourceType.PLUGIN.getDirectoryName();
    private static final Pattern CONFIG = Pattern.compile("(config|configuration|settings|messages|lang|language|locale|translations|menus|kits|motd|commands|formats|rules)"
            + "\\.(yml|yaml|json|json5|toml|conf|properties|ini)");
    private static final Set<String> RESERVED = Set.of("resync", "resyncvelocity", "bstats", "update");

    record Option(String path, Set<String> serverIds) {
        Option {
            serverIds = Set.copyOf(serverIds);
        }
    }

    private record Scan(String server, List<String> paths, Throwable failure) {}

    static Async<List<Option>> discover(ServerScreenHost host, List<Copy> copies, BooleanSupplier current) {
        Map<String, Async<Scan>> scans = new LinkedHashMap<>();
        for (Copy copy : copies) {
            Set<String> names = folders(copy);
            if (names.isEmpty() || copy.file().pendingFile()) continue;
            String id = copy.server().view().id();
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            scans.computeIfAbsent(id, key -> Async.supply(() -> host.storageFiles(copy.server().target()))
                    .thenCompose(files -> scan(files, names, current)).handle((paths, failure) -> new Scan(key, paths, failure)));
        }
        return Async.allOf(scans.values().toArray(Async[]::new)).thenCompose(ignored -> {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            Map<String, Set<String>> found = new LinkedHashMap<>();
            int successful = 0;
            Throwable error = null;
            for (Async<Scan> request : scans.values()) {
                Scan result = request.value();
                if (result.failure() != null) {
                    error = result.failure();
                    continue;
                }
                successful++;
                for (String path : result.paths()) found.computeIfAbsent(path, key -> new LinkedHashSet<>()).add(result.server());
            }
            if (successful == 0 && error != null) return Async.failed(error);
            List<Option> options = found.entrySet().stream().map(entry -> new Option(entry.getKey(), entry.getValue()))
                    .sorted(Comparator.comparingInt((Option option) -> option.serverIds().size()).reversed()
                            .thenComparing(option -> !option.path().toLowerCase(Locale.ROOT).contains("/config."))
                            .thenComparing(Option::path)).toList();
            return Async.completed(options);
        });
    }

    static List<NetworkPathSync> rules(List<Copy> copies, List<NetworkPathSync> rules) {
        if (rules.isEmpty()) return List.of();
        Set<String> names = new LinkedHashSet<>();
        for (Copy copy : copies) names.addAll(folders(copy));
        if (names.isEmpty()) return List.of();
        return rules.stream().filter(rule -> applies(rule, names)).toList();
    }

    private static boolean applies(NetworkPathSync rule, Set<String> names) {
        for (String path : rule.paths()) {
            if (!path.startsWith(PLUGINS + "/")) continue;
            int start = PLUGINS.length() + 1;
            int end = path.indexOf('/', start);
            if (names.contains(path.substring(start, end < 0 ? path.length() : end).toLowerCase(Locale.ROOT))) return true;
        }
        if (!rule.paths().contains(PLUGINS) && (!rule.paths().contains(".") || rule.excluded().contains(PLUGINS))) return false;
        return names.stream().anyMatch(name -> rule.excluded().stream().noneMatch(path -> path.equalsIgnoreCase(PLUGINS + "/" + name)));
    }

    private static Set<String> folders(Copy copy) {
        var file = copy.file();
        var view = copy.server().view();
        if (file.getType() != ResourceType.PLUGIN || view.proxy() || !view.managed()) return Set.of();
        Set<String> names = new LinkedHashSet<>();
        if (file.getRequirements() != null) names.add(file.getRequirements().name().toLowerCase(Locale.ROOT));
        else {
            names.add(NetworkResources.fileFamily(file.getName()));
            names.add(NetworkResources.fileFamily(file.getFileName()));
        }
        names.removeIf(name -> name.isBlank() || name.startsWith(".") || name.contains("/") || name.contains("\\") || RESERVED.contains(name));
        return names;
    }

    private static Async<List<String>> scan(StorageFiles files, Set<String> names, BooleanSupplier current) {
        var access = files.provider().capability(CapabilityIds.FILES);
        if (!access.available()) return Async.failed(new IllegalStateException(access.detail()));
        return directory(files, files.root(), Set.of(PLUGINS), current).thenCompose(plugins -> {
            if (plugins == null || !plugins.fileName().equals(PLUGINS)) return Async.completed(List.of());
            return directory(files, plugins, names, current).thenCompose(folder -> {
                if (folder == null) return Async.completed(List.of());
                if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                return files.provider().ls(folder).thenApplyAsync(entries -> {
                    List<String> paths = new ArrayList<>();
                    for (FileEntry entry : entries) {
                        if (entry.isDirectory() || TreeIndex.DestinationInventory.symbolicLink(entry)) continue;
                        if (!CONFIG.matcher(entry.path().fileName().toLowerCase(Locale.ROOT)).matches() || tooLarge(entry)) continue;
                        RemotePath file = TreeIndex.directChild(folder, entry.path(), TreeIndex::relative);
                        paths.add(files.root().relativize(file).value());
                    }
                    return List.copyOf(paths);
                });
            });
        });
    }

    private static Async<RemotePath> directory(StorageFiles files, RemotePath parent, Set<String> names, BooleanSupplier current) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        return files.provider().ls(parent).thenApplyAsync(entries -> {
            RemotePath folder = null;
            for (FileEntry entry : entries) {
                if (!entry.isDirectory() || !names.contains(entry.path().fileName().toLowerCase(Locale.ROOT))) continue;
                if (folder != null || TreeIndex.DestinationInventory.symbolicLink(entry)) return null;
                folder = TreeIndex.directChild(parent, entry.path(), TreeIndex::relative);
            }
            return folder;
        });
    }

    private static boolean tooLarge(FileEntry entry) {
        String bytes = entry.metadata().getOrDefault("sizeBytes", entry.size());
        if (bytes == null || bytes.isBlank()) return false;
        try {
            return Long.parseLong(bytes) > NetworkSharedDataPolicy.DEFAULT_MAXIMUM_PAYLOAD_BYTES;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }
}
