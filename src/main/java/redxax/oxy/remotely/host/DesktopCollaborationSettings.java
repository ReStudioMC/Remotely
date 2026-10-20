package redxax.oxy.remotely.host;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Gson;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rebase.settings.controllers.DesktopVersionSettingsAdapters;
import restudio.rebase.collaboration.CollaborationServices;
import redxax.oxy.remotely.collaboration.CollaborationSettingsData;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.backup.BackupInfo;
import restudio.rebase.backup.BackupManager;
import restudio.rebase.backup.BackupPathResolver;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;
import redxax.oxy.remotely.ui.settings.controllers.ServerJvmSettingsProvider;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Base64;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.function.Supplier;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class DesktopCollaborationSettings implements CollaborationServices.Settings {
    private final TaskScheduler scheduler;
    private final InstanceManager instances;
    private final Instance instance;
    private final BackupManager backups;
    private final VersionSettingsCatalog catalog;
    private final ServerJvmSettingsProvider java;
    private final Map<String, Async<JsonArray>> catalogs = new LinkedHashMap<>();
    private final Map<String, Download> downloads = new LinkedHashMap<>();

    DesktopCollaborationSettings(Instance instance, BackupManager backups, InstanceManager instances, TaskScheduler scheduler, VersionSettingsCatalog catalog) {
        this(instance, backups, instances, scheduler, catalog, null);
    }

    DesktopCollaborationSettings(Instance instance, BackupManager backups, InstanceManager instances, TaskScheduler scheduler,
                                  VersionSettingsCatalog catalog, ServerJvmSettingsProvider java) {
        this.java = java;
        this.instance = instance;
        this.backups = backups;
        this.instances = instances;
        this.scheduler = scheduler;
        this.catalog = catalog;
    }

    @Override public Map<String, CapabilityDescriptor> capabilities() {
        Map<String, CapabilityDescriptor> result = new LinkedHashMap<>();
        for (String action : List.of("settings.read", "settings.save", "backup.list", "backup.create", "backup.delete", "backup.restore", "backup.extend", "backup.download")) {
            result.put(action, CapabilityDescriptor.supported(action));
        }
        return Map.copyOf(result);
    }

    @Override public Async<JsonObject> invoke(Authorization authorization, ExecutionAdmission admission, String action, JsonObject arguments) {
        try {
            admission.check();
            return switch (action) {
                case "settings.read" -> arguments.has("catalog") ? catalog(arguments) : arguments.has("refreshJava") && java != null
                        ? accepted(admission, java::refreshRemoteRuntimes).thenApply(ignored -> snapshot()) : Async.completed(snapshot());
                case "settings.save" -> save(authorization, admission, arguments);
                case "backup.list" -> Async.completed(list(arguments));
                case "backup.create" -> create(admission, arguments);
                case "backup.restore" -> accepted(admission, () -> JvmAsyncBridge.fromFuture(backups.restoreBackup(backup(arguments)))).thenApply(ignored -> new JsonObject());
                case "backup.delete" -> accepted(admission, () -> Async.supplyAsync(() -> { backups.deleteBackup(backup(arguments)); return new JsonObject(); }));
                case "backup.extend" -> accepted(admission, () -> Async.supplyAsync(() -> { backups.extendBackup(backup(arguments), Duration.ofDays(CollaborationWire.integer(arguments, "days", 3, 1, 36500))); return new JsonObject(); }));
                case "backup.download" -> download(authorization, admission, arguments);
                default -> Async.failed(new UnsupportedOperationException("Shared Setting Action Is Unavailable"));
            };
        } catch (Throwable failure) { return Async.failed(failure); }
    }

    private Async<JsonObject> catalog(JsonObject arguments) {
        String kind = CollaborationWire.string(arguments, "catalog");
        String software = CollaborationWire.string(arguments, "software");
        String version = CollaborationWire.string(arguments, "version");
        String loader = CollaborationWire.string(arguments, "loader");
        if (software.length() > 128 || version.length() > 128 || loader.length() > 64) throw new IllegalArgumentException("Catalog Selection Is Invalid");
        String key = kind + ':' + software + ':' + version + ':' + loader;
        Async<JsonArray> entries;
        synchronized (catalogs) {
            entries = catalogs.get(key);
            if (entries == null) {
                if (catalogs.size() >= 64) throw new IllegalStateException("Too Many Catalog Selections");
                Gson gson = new Gson();
                entries = switch (kind) {
                    case "game" -> catalog.gameVersions().thenApply(values -> gson.toJsonTree(values).getAsJsonArray());
                    case "loader" -> catalog.modLoaderVersions(ModLoader.valueOf(loader), version).thenApply(values -> gson.toJsonTree(values).getAsJsonArray());
                    case "builds" -> catalog.builds(software, version).thenApply(values -> gson.toJsonTree(values).getAsJsonArray());
                    case "software" -> catalog.software().thenApply(values -> {
                        JsonArray result = new JsonArray();
                        values.forEach((name, value) -> { JsonObject entry = gson.toJsonTree(value).getAsJsonObject(); entry.addProperty("key", name); result.add(entry); });
                        return result;
                    });
                    case "versions" -> catalog.versions(software).thenApply(values -> {
                        JsonArray result = new JsonArray();
                        values.forEach((name, value) -> { JsonObject entry = gson.toJsonTree(value).getAsJsonObject(); entry.addProperty("key", name); result.add(entry); });
                        return result;
                    });
                    default -> Async.failed(new IllegalArgumentException("Catalog Is Invalid"));
                };
                catalogs.put(key, entries);
                Async<JsonArray> resident = entries;
                entries.whenComplete((ignored, failure) -> { if (failure != null) synchronized (catalogs) { catalogs.remove(key, resident); } });
            }
        }
        int offset = CollaborationWire.integer(arguments, "offset", 0, 0, 10000);
        return entries.thenApply(values -> {
            if (offset > values.size()) throw new IllegalArgumentException("Catalog Offset Changed");
            JsonArray page = new JsonArray();
            int end = Math.min(values.size(), offset + 16);
            for (int index = offset; index < end; index++) page.add(values.get(index));
            JsonObject result = new JsonObject();
            result.add("items", page);
            result.addProperty("next", end < values.size() ? end : -1);
            return result;
        });
    }

    private JsonObject values(Instance source) {
        JsonObject result = new JsonObject();
        result.addProperty("name", source.getName());
        result.addProperty("version", source.getVersionId());
        result.addProperty("software", source.getServerSoftwareType());
        result.addProperty("build", source.getServerBuildNumber());
        result.addProperty("loader", source.getModLoader().name());
        result.addProperty("loaderVersion", source.getModLoaderVersion() == null ? "" : source.getModLoaderVersion());
        JsonObject settings = new JsonObject();
        CollaborationSettingsData.KEYS.forEach(key -> { if (source.getSettings().containsKey(key)) settings.addProperty(key, source.getSettings().getProperty(key)); });
        result.add("settings", settings);
        return result;
    }

    private JsonObject snapshot() {
        JsonObject result = new JsonObject();
        result.add("values", values(instance));
        result.addProperty("local", instance.getBackendConfig() == null || "LOCAL".equalsIgnoreCase(instance.getBackendConfig().type));
        JsonArray options = new JsonArray();
        BackupPathResolver.getServerOptions(instance).forEach(options::add);
        result.add("backupOptions", options);
        if (java != null) {
            result.addProperty("memory", java.maximumMemoryMb());
            result.addProperty("minimumJava", java.minimumJavaVersion(instance.getVersionId()));
            result.addProperty("maximumJava", java.maximumJavaVersion(instance.getVersionId()));
            JsonArray runtimes = new JsonArray();
            List<ServerJvmSettingsProvider.RuntimeOption> choices = java.remote() ? java.remoteRuntimes() : java.runtimes();
            choices.forEach(option -> {
                JsonObject value = new JsonObject();
                value.addProperty("name", option.name());
                value.addProperty("path", option.path());
                value.addProperty("major", option.majorVersion());
                runtimes.add(value);
            });
            result.add("runtimes", runtimes);
        }
        return result;
    }

    private Async<JsonObject> save(Authorization authorization, ExecutionAdmission admission, JsonObject arguments) {
        JsonObject expected = arguments.getAsJsonObject("expected");
        JsonObject replacement = arguments.getAsJsonObject("values");
        if (expected == null || replacement == null) throw new IllegalArgumentException("Shared Settings Are Required");
        JsonObject properties = replacement.getAsJsonObject("settings");
        if (properties == null || !CollaborationSettingsData.KEYS.containsAll(properties.keySet())) throw new IllegalArgumentException("Shared Settings Are Invalid");
        if (!authorization.permissions().contains("*") && !authorization.permissions().contains("backups.update")) {
            for (String key : CollaborationSettingsData.KEYS) {
                if (key.startsWith("backup.") && !Objects.equals(expected.getAsJsonObject("settings").get(key), properties.get(key))) {
                    throw new SecurityException("Your Shared Permissions Do Not Allow Backup Configuration Changes");
                }
            }
        }
        String name = CollaborationWire.string(replacement, "name").trim();
        if (name.isEmpty() || name.length() > 128) throw new IllegalArgumentException("Server Name Is Invalid");
        Instance template = new Instance(instance, instance.getName());
        Set<String> retained = new HashSet<>(instance.getSettings().stringPropertyNames());
        retained.removeAll(CollaborationSettingsData.KEYS);
        boolean repair = CollaborationWire.bool(arguments, "repair");
        boolean reinstall = CollaborationWire.bool(arguments, "reinstall");
        return accepted(admission, () -> JvmAsyncBridge.fromFuture(instances.applyInstanceEdit(instance, template, name, repair, reinstall,
                null, retained, current -> {
                    admission.check();
                    if (!values(current).equals(expected)) throw new IllegalStateException("Server Settings Changed. Reopen Settings And Try Again");
                    template.setModLoader(ModLoader.valueOf(CollaborationWire.string(replacement, "loader")));
                    template.setModLoaderVersion(CollaborationWire.string(replacement, "loaderVersion"));
                    template.setVersionId(CollaborationWire.string(replacement, "version"));
                    template.setServerSoftwareType(CollaborationWire.string(replacement, "software"));
                    template.setServerBuildNumber(CollaborationWire.string(replacement, "build"));
                    for (String key : CollaborationSettingsData.KEYS) {
                        if (properties.has(key)) {
                            String value = properties.get(key).getAsString();
                            if (value.length() > 8192 || value.indexOf('\0') >= 0) throw new IllegalArgumentException("Shared Setting Is Invalid");
                            if (key.equals("javaPath") && !value.equals(current.getSettings().getProperty(key, ""))) throw new IllegalArgumentException("Choose The Java Runtime On The Host");
                            if (key.equals("local.restart.delay_seconds") || key.equals("local.restart.max_attempts") || key.equals("backup.auto.intervalMinutes") || key.equals("backup.auto.retentionDays")) {
                                int number = Integer.parseInt(value);
                                if (number < 1 || number > 525600) throw new IllegalArgumentException("Shared Setting Is Outside Its Limits");
                            }
                            template.getSettings().setProperty(key, value);
                        }
                    }
                }, false))).thenApply(ignored -> snapshot());
    }

    private JsonObject list(JsonObject arguments) {
        List<BackupInfo> current = backups.getBackupsForInstance(instance.getInstanceId());
        int offset = CollaborationWire.integer(arguments, "offset", 0, 0, Integer.MAX_VALUE);
        int end = Math.min(current.size(), offset + 8);
        if (offset > current.size()) throw new IllegalArgumentException("Backup List Changed");
        JsonArray entries = new JsonArray();
        for (int index = offset; index < end; index++) entries.add(CollaborationSettingsData.backup(current.get(index)));
        JsonObject result = new JsonObject();
        result.add("backups", entries);
        result.addProperty("next", end < current.size() ? end : -1);
        result.addProperty("active", backups.isAutoBackupActive(instance));
        result.addProperty("started", Long.toString(backups.getAutoBackupStartedAt(instance)));
        result.addProperty("nextRun", Long.toString(backups.getNextAutoBackupRunAt(instance)));
        return result;
    }

    private Async<JsonObject> create(ExecutionAdmission admission, JsonObject arguments) {
        List<String> options = CollaborationSettingsData.strings(arguments.getAsJsonArray("paths"));
        List<String> available = BackupPathResolver.getServerOptions(instance);
        List<String> selected = options.stream().filter(option -> !option.startsWith("custom:")).toList();
        if (!available.containsAll(selected)) throw new IllegalArgumentException("Choose Backup Contents From This Server");
        List<Path> paths = new ArrayList<>(BackupPathResolver.resolveServerPaths(instance, selected));
        Path root = Path.of(instance.getPath()).toAbsolutePath().normalize();
        for (String option : options) {
            if (!option.startsWith("custom:")) continue;
            String relative = CollaborationWire.normalizePath(option.substring(7));
            if (relative.equals("/")) throw new IllegalArgumentException("Choose A Folder Inside This Server");
            Path path = root.resolve(relative.substring(1)).normalize();
            try {
                if (!path.startsWith(root) || !path.toRealPath().startsWith(root.toRealPath())) throw new SecurityException("Backup Path Is Outside The Shared Server");
            } catch (IOException failure) { throw new IllegalArgumentException("Backup Path Is Unavailable", failure); }
            paths.add(path);
        }
        if (paths.isEmpty()) throw new IllegalArgumentException("No Backup Files Were Selected");
        int days = CollaborationWire.integer(arguments, "days", 3, 1, 36500);
        String description = CollaborationWire.string(arguments, "description");
        if (description.length() > 512) throw new IllegalArgumentException("Backup Description Is Too Long");
        return accepted(admission, () -> JvmAsyncBridge.fromFuture(backups.createBackup(instance, description, paths, Duration.ofDays(days))))
                .thenApply(CollaborationSettingsData::backup);
    }

    private BackupInfo backup(JsonObject arguments) {
        String id = CollaborationWire.string(arguments, "backup");
        return backups.getBackupsForInstance(instance.getInstanceId()).stream().filter(value -> value.getBackupId().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Backup Is No Longer Available"));
    }

    private Async<JsonObject> download(Authorization authorization, ExecutionAdmission admission, JsonObject arguments) {
        String operation = CollaborationWire.string(arguments, "operation");
        if (operation.equals("open")) {
            BackupInfo backup = backup(arguments);
            return accepted(admission, () -> Async.supplyAsync(() -> {
                admission.check();
                try {
                    Path temporary = Files.createTempFile("remotely-backup-", ".zip");
                    try {
                        backups.downloadBackup(backup, temporary, null, () -> { try { admission.check(); return false; } catch (RuntimeException ended) { return true; } }).join();
                        admission.check();
                        Download download = new Download(UUID.randomUUID().toString(), authorization, admission.stamp(), temporary, FileChannel.open(temporary, StandardOpenOption.READ));
                        ExecutionAdmission.Registration registration;
                        try { registration = admission.register(download.id, () -> Async.supplyAsync(() -> { retire(download); return null; })); }
                        catch (Throwable failure) { download.close(); throw failure; }
                        try {
                            synchronized (downloads) {
                                if (downloads.size() >= 4) throw new IllegalStateException("Too Many Shared Downloads");
                                downloads.put(download.id, download);
                            }
                            admission.check();
                            scheduler.schedule(() -> retire(download), Duration.ofMinutes(10));
                            JsonObject result = new JsonObject();
                            result.addProperty("download", download.id);
                            result.addProperty("size", Long.toString(download.channel.size()));
                            return result;
                        } catch (Throwable failure) { retire(download); throw failure; }
                        finally { registration.complete(); }
                    } catch (Throwable failure) { Files.deleteIfExists(temporary); throw failure; }
                } catch (IOException failure) { throw new IllegalStateException("Backup Download Failed", failure); }
            }));
        }
        Download download;
        synchronized (downloads) { download = downloads.get(CollaborationWire.string(arguments, "download")); }
        if (download == null || !sameAuthority(download.authority, admission.stamp())) throw new SecurityException("Shared Download Has Ended");
        return accepted(admission, () -> Async.supplyAsync(() -> {
            admission.check();
            synchronized (download) {
                try {
                    if (operation.equals("close")) { retire(download); return new JsonObject(); }
                    if (!operation.equals("read")) throw new IllegalArgumentException("Download Operation Is Invalid");
                    long offset = Long.parseLong(CollaborationWire.string(arguments, "offset"));
                    if (offset < 0 || offset > download.channel.size()) throw new IllegalArgumentException("Download Offset Is Invalid");
                    ByteBuffer buffer = ByteBuffer.allocate(8192);
                    int count = download.channel.read(buffer, offset);
                    if (count < 0) count = 0;
                    JsonObject result = new JsonObject();
                    result.addProperty("content", Base64.getEncoder().encodeToString(Arrays.copyOf(buffer.array(), count)));
                    result.addProperty("offset", Long.toString(offset));
                    result.addProperty("last", offset + count == download.channel.size());
                    return result;
                } catch (IOException failure) { throw new IllegalStateException("Backup Download Failed", failure); }
            }
        }));
    }

    @Override public Async<Void> revoke(Authorization authorization) {
        List<Download> pending;
        synchronized (downloads) {
            pending = downloads.values().stream().filter(value -> value.authorization.sessionId().equals(authorization.sessionId())
                    && value.authorization.participantId().equals(authorization.participantId()) && value.authorization.generation().equals(authorization.generation())
                    && value.authorization.revision().equals(authorization.revision())).toList();
        }
        return Async.supplyAsync(() -> { pending.forEach(this::retire); return null; });
    }

    private void retire(Download download) {
        synchronized (download) {
            download.close();
            synchronized (downloads) { downloads.remove(download.id, download); }
        }
    }

    private static boolean sameAuthority(ExecutionAdmission.Stamp first, ExecutionAdmission.Stamp second) {
        return first.authorityId().equals(second.authorityId()) && first.principalId().equals(second.principalId())
                && first.serverId().equals(second.serverId()) && first.sessionId().equals(second.sessionId())
                && first.generation().equals(second.generation()) && first.revision().equals(second.revision());
    }

    private static <T> Async<T> accepted(ExecutionAdmission admission, Supplier<Async<T>> operation) {
        ExecutionAdmission.Accepted accepted = admission.admit();
        try { return operation.get().whenComplete((value, failure) -> accepted.close()); }
        catch (Throwable failure) { accepted.close(); return Async.failed(failure); }
    }

    private static final class Download {
        private final String id;
        private final ExecutionAdmission.Stamp authority;
        private final Authorization authorization;
        private final Path path;
        private final FileChannel channel;
        private Download(String id, Authorization authorization, ExecutionAdmission.Stamp authority, Path path, FileChannel channel) { this.id = id; this.authorization = authorization; this.authority = authority; this.path = path; this.channel = channel; }
        private void close() {
            try { channel.close(); Files.deleteIfExists(path); }
            catch (IOException failure) { throw new IllegalStateException("Shared Download Cleanup Failed", failure); }
        }
    }
}
