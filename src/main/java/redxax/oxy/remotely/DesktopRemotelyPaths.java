package redxax.oxy.remotely;

import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.instance.InstanceStorageLayout;
import restudio.rescreen.platform.Async;
import restudio.rebase.util.ApplicationStorageMigrator;
import restudio.rebase.util.UserDataPaths;
import restudio.rebase.process.ControllerLocalInstall;
import restudio.rebase.process.ManagedControllerScope.Product;
import restudio.rescreen.config.AppStoragePaths;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

public final class DesktopRemotelyPaths {
    private static final String LEGACY_MIGRATION_MARKER = ".storage-migration-v2-complete";
    private static final Set<String> EXCLUDED_MIGRATION_ROOTS = Set.of(".meta", "instances", "quick-servers", "java-runtimes");
    private static CompletableFuture<Void> migration;
    private static CompletableFuture<Void> controllerPrivacy;

    private DesktopRemotelyPaths() {
    }

    public static Path appDir() {
        return UserDataPaths.appDir(RemotelyPaths.applicationId());
    }

    public static Path instancesDir() {
        return UserDataPaths.instancesDir(RemotelyPaths.applicationId());
    }

    public static Path legacyAppDir() {
        return UserDataPaths.instanceStorageDir(RemotelyPaths.applicationId());
    }

    public static Path dataDir(Path applicationDir) {
        return AppStoragePaths.data(applicationDir);
    }

    public static Path logsDir(Path applicationDir) {
        return AppStoragePaths.logs(applicationDir);
    }

    public static Path minecraftVersionsDir() {
        return UserDataPaths.minecraftDir().resolve("versions");
    }

    public static Path initializeApplicationDir() {
        Path appDir = appDir();
        ControllerLocalInstall.prepareApplication(appDir, Product.REMOTELY);
        organizeApplicationDir(appDir);
        initializeInstanceStorage();
        return appDir;
    }

    static Path prepareDesktopApplicationDir() {
        Path appDir = appDir();
        prepareControllerApplicationAsync(appDir).exceptionally(failure -> null).join();
        organizeApplicationDir(appDir);
        CompletableFuture.runAsync(DesktopRemotelyPaths::initializeInstanceStorage, Thread::startVirtualThread);
        return appDir;
    }

    static synchronized CompletableFuture<Void> prepareControllerApplicationAsync(Path appDir) {
        if (controllerPrivacy == null || controllerPrivacy.isCompletedExceptionally()) {
            controllerPrivacy = CompletableFuture.runAsync(
                    () -> ControllerLocalInstall.prepareApplication(appDir, Product.REMOTELY),
                    Thread::startVirtualThread);
        }
        return controllerPrivacy.copy();
    }

    static void awaitControllerApplicationPrepared() {
        CompletableFuture<Void> pending;
        synchronized (DesktopRemotelyPaths.class) {
            pending = controllerPrivacy;
        }
        if (pending != null) pending.join();
        else ControllerLocalInstall.prepareApplication(appDir(), Product.REMOTELY);
    }

    private static void organizeApplicationDir(Path appDir) {
        try {
            Files.createDirectories(appDir);
            ApplicationStorageMigrator.organize(appDir);
        } catch (IOException exception) {
            ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.application("Remotely")).component(DesktopRemotelyPaths.class).error("Could not organize Remotely application storage", exception);
        }
    }

    private static void initializeInstanceStorage() {
        try {
            InstanceStorageLayout.initialize(UserDataPaths.instanceStorageDir(RemotelyPaths.applicationId()), RemotelyPaths.applicationId());
        } catch (IOException exception) {
            ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.application("Remotely")).component(DesktopRemotelyPaths.class).error("Could not create Remotely storage", exception);
        }
    }

    public static synchronized Async<Void> migrateLegacyAppDataAsync() {
        if (migration == null || migration.isCompletedExceptionally()) {
            migration = CompletableFuture.runAsync(() -> migrateLegacyAppData(appDir()), Thread::startVirtualThread);
        }
        return JvmAsyncBridge.fromFuture(migration.copy());
    }

    private static void migrateLegacyAppData(Path appDir) {
        Path legacyDir = legacyAppDir();
        if (!Files.isDirectory(legacyDir) || legacyDir.equals(appDir.toAbsolutePath().normalize())) {
            return;
        }
        Path marker = AppStoragePaths.meta(appDir).resolve("migrations").resolve(LEGACY_MIGRATION_MARKER);
        if (Files.exists(marker)) {
            return;
        }
        Path settings = legacyDir.resolve("config.properties");
        if (Files.isRegularFile(settings)) {
            try { ApplicationStorageMigrator.organizeLegacyEntry(appDir, settings); }
            catch (IOException failure) { throw new UncheckedIOException("Could Not Migrate Application Settings", failure); }
        }
        try {
            Files.createDirectories(appDir);
            boolean complete = true;
            try (var entries = Files.list(legacyDir)) {
                for (Path source : entries.toList()) {
                    if (isMigrationExcluded(source)) {
                        continue;
                    }
                    try {
                        ApplicationStorageMigrator.organizeLegacyEntry(appDir, source);
                    } catch (IOException exception) {
                        complete = false;
                        ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.resource(source.toString(), "Legacy Data")).component(DesktopRemotelyPaths.class).operation("Migrate Storage").error("Could not migrate Remotely data", exception);
                    }
                }
            }
            ApplicationStorageMigrator.organize(appDir);
            if (complete) {
                Files.createDirectories(marker.getParent());
                Files.writeString(marker, "done");
            }
        } catch (IOException exception) {
            ReLog.logger(LogTypes.FILESYSTEM).source(LogSource.application("Remotely")).component(DesktopRemotelyPaths.class).operation("Migrate Storage").error("Could not migrate Remotely data", exception);
        }
    }

    private static boolean isMigrationExcluded(Path source) {
        Path name = source.getFileName();
        if (name != null && EXCLUDED_MIGRATION_ROOTS.contains(name.toString().toLowerCase(Locale.ROOT))) {
            return true;
        }
        return Files.isDirectory(source) && Files.isRegularFile(source.resolve("instance.properties"));
    }
}
