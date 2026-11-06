package redxax.oxy.remotely.hosted;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import redxax.oxy.remotely.ui.settings.controllers.ServerFeatureSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerGeneralSettingsProvider;
import restudio.rebase.backend.feature.AsyncBackupFeature;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.backend.feature.BackupOperations;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.schedule.ServerScheduleModels;
import restudio.rescreen.platform.Async;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Supplier;

public final class HostedSettingsProviders {
    private HostedSettingsProviders() { }

    public static class General implements ServerGeneralSettingsProvider {
        private final RemoteServerConfigurationTarget target;

        public General(RemoteServerConfigurationTarget target) { this.target = Objects.requireNonNull(target); }
        @Override public String name() { return target.name(); }
        @Override public void name(String value) { target.name(value); }
        @Override public String property(String key, String fallback) {
            String value = target.property(key);
            return value == null ? fallback : value;
        }
        @Override public void setProperty(String key, String value) { target.property(key, value); }
    }

    public static class Features implements ServerFeatureSettingsProvider {
        private final BiFunction<String, String, String> read;
        private final BiConsumer<String, String> write;

        public Features(BiFunction<String, String, String> read, BiConsumer<String, String> write) {
            this.read = Objects.requireNonNull(read);
            this.write = Objects.requireNonNull(write);
        }
        @Override public boolean local() { return false; }
        @Override public boolean lifecyclePersistent() { return true; }
        @Override public void lifecyclePersistent(boolean value) { throw managedLifecycle(); }
        @Override public boolean restartOnCrash() { return true; }
        @Override public void restartOnCrash(boolean value) { throw managedLifecycle(); }
        @Override public int restartDelaySeconds() { return 5; }
        @Override public void restartDelaySeconds(int value) { throw managedLifecycle(); }
        @Override public int restartMaxAttempts() { return 3; }
        @Override public void restartMaxAttempts(int value) { throw managedLifecycle(); }
        @Override public String property(String key, String fallback) { return read.apply(key, fallback); }
        @Override public void setProperty(String key, String value) { write.accept(key, value); }

        private static UnsupportedOperationException managedLifecycle() {
            return new UnsupportedOperationException("Hosted Lifecycle Is Managed By The Server");
        }
    }

    public static AsyncBackupFeature backups(RemotelyServerApi api, String serverId, RemotelyConfigStore config, Supplier<String> subject, BooleanSupplier current) {
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(subject, "subject");
        Objects.requireNonNull(current, "current");
        String id = requireServerId(serverId);
        return new AsyncBackupFeature() {
            public String ownerId() { return id; }
            public String operationOwnerId() { return subject.get() + ":" + id; }
            public boolean durableOperations() { return true; }
            public BackupOperations.CreateRequest pendingCreate() {
                requireCurrent(current);
                String key = createKey(subject, id);
                if (config == null || key.isEmpty()) return null;
                String stored = config.get(key, "");
                if (stored.isBlank()) return null;
                BackupOperations.CreateRequest request = BackupOperations.decodeCreate(stored, id);
                if (request != null) return request;
                if (validRequestId(stored.split("\\|", -1)[0])) {
                    throw new IllegalStateException("Saved Backup Creation Requires Manual Recovery");
                }
                config.remove(key);
                config.save();
                return null;
            }
            public void saveCreate(BackupOperations.CreateRequest request) {
                requireCurrent(current);
                String key = createKey(subject, id);
                if (config == null || key.isEmpty()) throw new IllegalStateException("Backup Creation Identity Storage Is Unavailable");
                config.set(key, BackupOperations.encode(request));
                config.save();
                BackupOperations.CreateRequest saved = BackupOperations.decodeCreate(config.get(key, ""), id);
                if (!request.equals(saved)) throw new IllegalStateException("Backup Creation Identity Could Not Be Saved");
            }
            public void clearCreate(BackupOperations.CreateRequest request) {
                requireCurrent(current);
                String key = createKey(subject, id);
                if (config == null || key.isEmpty()) return;
                BackupOperations.CreateRequest saved = BackupOperations.decodeCreate(config.get(key, ""), id);
                if (saved == null || !request.requestId().equals(saved.requestId())) return;
                config.remove(key);
                config.save();
            }
            public BackupOperations.RestoreRequest pendingRestore() {
                requireCurrent(current);
                String key = restoreKey(subject, id);
                if (config == null || key.isEmpty()) return null;
                String stored = config.get(key, "");
                if (stored.isBlank()) return null;
                BackupOperations.RestoreRequest request = BackupOperations.decode(stored, id);
                if (request != null) return request;
                String[] fields = stored.split("\\|", -1);
                if (fields.length > 0 && validRequestId(fields[0])) {
                    throw new IllegalStateException("Saved Restore Requires Manual Recovery");
                }
                config.remove(key);
                config.save();
                return null;
            }
            public void saveRestore(BackupOperations.RestoreRequest request) {
                requireCurrent(current);
                String key = restoreKey(subject, id);
                if (config == null || key.isEmpty()) throw new IllegalStateException("Restore Identity Storage Is Unavailable");
                config.set(key, BackupOperations.encode(request));
                config.save();
                BackupOperations.RestoreRequest saved = BackupOperations.decode(config.get(key, ""), id);
                if (!request.equals(saved)) {
                    throw new IllegalStateException("Restore Identity Could Not Be Saved");
                }
            }
            public void clearRestore(BackupOperations.RestoreRequest request) {
                requireCurrent(current);
                String key = restoreKey(subject, id);
                if (config == null || key.isEmpty()) return;
                BackupOperations.RestoreRequest saved = BackupOperations.decode(config.get(key, ""), id);
                if (saved == null || !request.requestId().equals(saved.requestId())) return;
                config.remove(key);
                config.save();
            }
            public Async<List<ServerModels.Backup>> getBackups() { return checked(current, () -> api.getBackups(id)); }
            public Async<ServerModels.Backup> createBackup(String name, List<String> ignoredFiles, boolean locked) { return checked(current, () -> api.createBackup(id, name, ignoredFiles, locked)); }
            public Async<BackupOperations.CreateResult> createBackup(BackupOperations.CreateRequest request) { return checked(current, () -> api.createBackup(request)); }
            public Async<BackupOperations.CreateResult> observeCreate(BackupOperations.CreateRequest request) { return checked(current, () -> api.observeCreate(request)); }
            public Async<Void> deleteBackup(String backupUuid) { return checked(current, () -> api.deleteBackup(id, backupUuid)); }
            public Async<String> getDownloadUrl(String backupUuid) { return checked(current, () -> api.getBackupDownloadUrl(id, backupUuid)); }
            public Async<Void> restoreBackup(String backupUuid, boolean truncate) { return checked(current, () -> api.restoreBackup(id, backupUuid, truncate)); }
            public Async<BackupOperations.RestoreResult> restoreBackup(BackupOperations.RestoreRequest request) { return checked(current, () -> api.restoreBackup(request)); }
            public Async<BackupOperations.RestoreResult> observeRestore(BackupOperations.RestoreRequest request) { return checked(current, () -> api.observeRestore(request)); }
            public Async<ServerModels.BackupRestoreDiscovery> discoverRestore() { return checked(current, () -> api.discoverRestore(id)); }
            public Async<ServerModels.Backup> toggleBackupLock(String backupUuid) { return checked(current, () -> api.toggleBackupLock(id, backupUuid)); }
        };
    }

    public static AsyncServerScheduleFeature schedules(RemotelyServerApi api, String serverId, BooleanSupplier current) {
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(current, "current");
        String id = requireServerId(serverId);
        return new AsyncServerScheduleFeature() {
            public ServerScheduleModels.Capabilities scheduleCapabilities() { return current.getAsBoolean() ? api.scheduleCapabilities(id) : ServerScheduleModels.Capabilities.unavailable("The Server Account Changed"); }
            public Async<List<ServerScheduleModels.Schedule>> listSchedules() { return checked(current, () -> api.listSchedules(id)); }
            public Async<ServerScheduleModels.Schedule> createSchedule(ServerScheduleModels.Mutation mutation, String key) {
                return checked(current, () -> api.createSchedule(id, mutation, key));
            }
            public Async<ServerScheduleModels.Schedule> updateSchedule(String scheduleId, ServerScheduleModels.Mutation mutation,
                                                                        String revision, String key) {
                return checked(current, () -> api.updateSchedule(id, scheduleId, mutation, revision, key));
            }
            public Async<Void> deleteSchedule(String scheduleId, String revision, String key) {
                return checked(current, () -> api.deleteSchedule(id, scheduleId, revision, key));
            }
            public Async<ServerScheduleModels.Run> runSchedule(String scheduleId, String key) {
                return checked(current, () -> api.runSchedule(id, scheduleId, key));
            }
        };
    }

    private static String requireServerId(String serverId) {
        if (serverId == null || serverId.isBlank()) throw new IllegalArgumentException("Server Identifier Is Required");
        return serverId;
    }

    private static String restoreKey(Supplier<String> subject, String serverId) {
        return BackupOperations.storageKey(subject.get(), serverId);
    }

    private static String createKey(Supplier<String> subject, String serverId) {
        return BackupOperations.createStorageKey(subject.get(), serverId);
    }

    private static boolean validRequestId(String value) {
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException failure) {
            return false;
        }
    }

    private static void requireCurrent(BooleanSupplier current) {
        if (!current.getAsBoolean()) throw new Async.Cancellation();
    }

    private static <T> Async<T> checked(BooleanSupplier current, Supplier<Async<T>> request) {
        if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        return request.get().thenApply(value -> {
            requireCurrent(current);
            return value;
        });
    }
}
