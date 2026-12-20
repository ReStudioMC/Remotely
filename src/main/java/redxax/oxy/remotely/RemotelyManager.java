package redxax.oxy.remotely;

import restudio.rebase.instance.Instance;

import redxax.oxy.remotely.agent.RemotelyAgentStore;
import redxax.oxy.remotely.config.RemotelyConfigManager;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.backend.impl.CalagopusBackend;
import restudio.rebase.backend.impl.CraftyBackend;
import restudio.rebase.update.ApplicationUpdateManager;
import restudio.rebase.IRebaseManager;
import restudio.rebase.account.AccountManager;
import restudio.rebase.backup.BackupManager;
import restudio.rebase.backup.ControllerBackupManager;
import restudio.rebase.backup.DesktopControllerBackups;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.util.ssh.SshControllerInstaller;
import restudio.rebase.util.ssh.SshOriginalAdmission.StorageRefused;
import restudio.rebase.content.app.DesktopPackRuntime;
import restudio.rebase.content.app.DesktopContentPacks;
import restudio.rebase.content.app.ContentPacks;
import restudio.rebase.cache.CacheManager;
import restudio.rebase.config.RebaseConfigManager;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.java.JavaManager;
import restudio.rebase.controller.jvm.ControllerTransfers;
import restudio.rebase.controller.jvm.DesktopControllerSession;
import restudio.rebase.controller.jvm.DesktopSshController;
import restudio.rebase.controller.jvm.ControllerEnrollment;
import restudio.rescreen.config.AppStoragePaths;
import restudio.rescreen.debug.Profiler;
import restudio.rebase.backend.BackendFeatures;
import restudio.rebase.backend.BackendUnavailable;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.feature.ServerScheduleFeature;
import restudio.rebase.platform.jvm.ServerScheduleEngine;
import restudio.rebase.hosting.RemoteHost;
import restudio.rebase.util.ssh.SSHManager;
import java.util.function.Consumer;
import redxax.oxy.remotely.servers.DesktopControllerOwners;
import redxax.oxy.remotely.servers.sync.DesktopServerContentSyncService;
import restudio.rebase.preset.OptionsPresetManager;
import restudio.rebase.preset.ResourceListManager;
import restudio.rebase.resource.InstanceResourceManager;
import restudio.rebase.resource.ResourceMetadataManager;
import restudio.rebase.resource.ResourceStateManager;
import restudio.rebase.resource.UpdateManager;
import restudio.rebase.resource.provider.*;

import restudio.rebase.restudio.ReStudio;
import restudio.rebase.twin.ServerTwinManager;
import restudio.rebase.util.PlaytimeManager;
import restudio.rebase.util.FileTransferProgress;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.instance.loaders.ModLoaderVersion;
import restudio.rebase.minecraft.GameVersion;
import restudio.rebase.launcher.ControllerClientLaunches;
import restudio.rebase.launcher.ClientLoaderQuery;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerProducts;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerRecovery;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.process.ControllerLocalInstall;
import restudio.rebase.restudio.reporting.TesterReports.Enrollment;
import restudio.rebase.util.UserDataPaths;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Function;
import java.util.function.BiConsumer;
import restudio.rebase.backend.BackendFactory;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.backend.impl.LocalBackend;
import restudio.rebase.backend.impl.PteroBackend;
import restudio.rebase.backend.impl.SshBackend;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.desktop.StartupTiming;
import restudio.rebase.platform.jvm.JvmAsyncBridge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class RemotelyManager implements IRebaseManager, AutoCloseable {
    private final InstanceManager instanceManager;
    private final RemotelyConfigManager configManager;
    private final Path applicationDir;
    private volatile ControllerBackupManager backupManager;
    private final AccountManager accountManager;
    private volatile CacheManager cacheManager;
    private final JavaManager javaManager;
    private final DesktopControllerSession controller;
    private volatile DesktopContentPacks contentPacks;
    private volatile boolean packRuntimeInstalled;
    private final DesktopControllerOwners controllerOwners = new DesktopControllerOwners();
    private record SshOwner(RemoteHost host, SSHManager.ConnectionBinding binding, DesktopSshController controller, SshMigration migration) { }
    private final Map<String, SshOwner> sshControllers = new ConcurrentHashMap<>();
    private final Map<DesktopSshController, SshSetup> sshSetups = new IdentityHashMap<>();
    private final Runnable controllerInstances = this::enrollLocalServers;
    private final AtomicBoolean controllerChangePending = new AtomicBoolean();
    private final AtomicBoolean localAgentFenced = new AtomicBoolean();
    private final Runnable controllerChanges = this::controllerProjectionChanged;
    private volatile boolean controllerStarted;
    private CompletableFuture<Void> controllerStartup;
    private CompletableFuture<Void> controllerConnection;
    private JavaManager.LocalRoute javaInventoryOwner;
    private CompletableFuture<Void> javaInventoryRefresh;
    private ControllerBinding controllerProfile;
    private long controllerGeneration;
    private long controllerUsableStart;
    private boolean controllerUsablePublished;
    private boolean controllerBackupsStarted;
    private Consumer<CompletableFuture<Void>> controllerObserver;
    private boolean controllerStartupChecked;
    private boolean controllerRetryPending;
    private long controllerRetryDelay;
    private volatile boolean servicesClosed;
    private volatile boolean servicesDraining;
    private CompletableFuture<Void> drainingServices;
    private CompletableFuture<Void> closingServices;
    private final Map<String, CompletableFuture<Void>> drains = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Void>> closes = new ConcurrentHashMap<>();
    private volatile OptionsPresetManager optionsPresetManager;
    private volatile PlaytimeManager playtimeManager;
    private volatile ResourceListManager resourceListManager;
    private volatile ResourceMetadataManager resourceMetadataManager;
    private final ResourceStateManager resourceStateManager;
    private volatile InstanceResourceManager instanceResourceManager;

    private volatile UpdateManager updateManager;
    private final ApplicationUpdateManager applicationUpdateManager;
    private volatile ServerTwinManager twinManager;
    private volatile List<IResourceProvider> resourceProviders;
    private final Map<String, CompletableFuture<List<ModLoaderVersion>>> loaderVersions = new HashMap<>();
    private VersionCatalog catalog;
    private record CatalogRoute(long generation, ControllerBinding binding, String revision) { }
    private record VersionCatalog(CatalogRoute route, CompletableFuture<LocalBaseVersions> result) { }
    private static final Duration CONTROLLER_START = Duration.ofMinutes(2);
    private static final Duration CONTROLLER_DRAIN = Duration.ofSeconds(30);
    private static final String VERSION_MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";

    public RemotelyManager() {
        this(DesktopRemotelyPaths.appDir());
    }

    public RemotelyManager(Path applicationDir) {
        this(applicationDir, RemotelyInit.loadConfig(applicationDir));
    }

    public RemotelyManager(Path applicationDir, RemotelyConfigManager configManager) {
        this(bootstrap(applicationDir, configManager));
    }

    public static RemotelyManager prepare(Path applicationDir, RemotelyConfigManager configManager) {
        return prepare(applicationDir, configManager, false);
    }

    static RemotelyManager prepare(Path applicationDir, RemotelyConfigManager configManager, boolean minecraft) {
        return new RemotelyManager(new Bootstrap(applicationDir, configManager, false, minecraft));
    }

    private static Bootstrap bootstrap(Path applicationDir, RemotelyConfigManager configManager) {
        Bootstrap bootstrap = new Bootstrap(applicationDir, configManager, true, false);
        StartupTiming.mark("remotely.config.apply.begin");
        bootstrap.configManager().apply();
        StartupTiming.mark("remotely.config.apply.ready");
        return bootstrap;
    }

    private record Bootstrap(Path applicationDir, RemotelyConfigManager configManager, boolean start, boolean minecraft) {
        private Bootstrap {
            Objects.requireNonNull(applicationDir, "applicationDir");
            Objects.requireNonNull(configManager, "configManager");
        }
    }

    private RemotelyManager(Bootstrap bootstrap) {
        StartupTiming.mark("remotely.manager.begin");
        applicationDir = bootstrap.applicationDir();
        this.configManager = bootstrap.configManager();

        this.instanceManager = InstanceManager.getInstance();
        this.accountManager = null;
        StartupTiming.mark("remotely.backups.begin");
        StartupTiming.mark("remotely.backups.ready");
        try {
            this.applicationUpdateManager = new ApplicationUpdateManager(applicationDir, this, "remotely", "remotely-dev", bootstrap.minecraft());
            this.controller = session(applicationDir);
            this.controller.serverOwners(controllerOwners);
            this.javaManager = controller.java();
            this.resourceStateManager = new ResourceStateManager();
            init();
            instanceManager.addChangeListener(controllerInstances);
            instanceManager.localInstanceRetirement(instance -> controller.retireLocalInstance(instance, Instant.now().plus(CONTROLLER_DRAIN)));
            instanceManager.sshServerRemoval(this::removeSshServer);
            controller.serverAvailabilityChanged(this::controllerProjectionChanged);
            controller.projection().addChangeListener(controllerChanges);
            controller.projection().addRecoveryListener(this::resumeControllerAfterRecovery);
            if (bootstrap.start()) {
                DesktopServerContentSyncService.reclaimScratch(applicationDir);
                start();
            }
            StartupTiming.mark("remotely.manager.ready");
        } catch (RuntimeException | Error failure) {
            try {
                closeServices();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static DesktopControllerSession session(Path applicationDir) {
        try {
            return new DesktopControllerSession("remotely", applicationDir, DesktopRemotelyPaths.legacyAppDir());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public synchronized void startOnOpen() {
        requireServicesOpen();
        if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
        if (controllerStartup != null || controllerStartupChecked) return;
        controllerStartupChecked = true;
        DesktopRemotelyPaths.awaitControllerApplicationPrepared();
        DesktopServerContentSyncService.reclaimScratch(applicationDir);
        if (hasLocalServers() || !Files.notExists(AppStoragePaths.temp(applicationDir).resolve("packs"), LinkOption.NOFOLLOW_LINKS)
                || ControllerLocalInstall.mayHaveLocalState()) start();
    }

    private boolean hasLocalServers() {
        InstanceManager.LocalServers local = instanceManager.catalog().local();
        return !instanceManager.localInventoryComplete() || !instanceManager.localServersCurrent(local) || !local.servers().isEmpty();
    }

    public CompletableFuture<Void> readyLocalProfile() {
        return controller.connection().thenCompose(ignored -> readyLocalProfileAfterConnection());
    }

    private synchronized CompletableFuture<Void> readyLocalProfileAfterConnection() {
        try {
            requireServicesOpen();
            if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
            if (controllerConnected()) return CompletableFuture.completedFuture(null);
            start();
            CompletableFuture<Void> startup = controllerStartup;
            if (controllerConnection == null) return startup.copy();
            return controllerConnection.handle((ignored, failure) -> controllerConnected())
                    .thenCompose(ready -> ready ? CompletableFuture.completedFuture(null) : startup);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    public synchronized CompletableFuture<Void> readyJavaRuntimes() {
        try {
            requireServicesOpen();
            if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
            if (!controllerConnected()) start();
            CompletableFuture<Void> connection = controllerConnection == null ? controllerStartup : controllerConnection;
            return connection.thenComposeAsync(ignored -> prepareJavaRuntimes());
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    public synchronized boolean javaRuntimesReady() {
        if (javaInventoryRefresh == null || !javaInventoryRefresh.isDone() || javaInventoryRefresh.isCompletedExceptionally() || !controllerConnected()) return false;
        try { return javaInventoryOwner.equals(controller.javaRoutes().local()); }
        catch (ControllerProjection.Unavailable changed) { return false; }
    }

    private synchronized CompletableFuture<Void> prepareJavaRuntimes() {
        if (!controllerConnected()) return CompletableFuture.failedFuture(new IllegalStateException("The Local Controller Is Unavailable"));
        JavaManager.LocalRoute owner = controller.javaRoutes().local();
        if (!owner.equals(javaInventoryOwner) || javaInventoryRefresh == null || javaInventoryRefresh.isCompletedExceptionally()) {
            javaInventoryOwner = owner;
            javaInventoryRefresh = javaManager.ensureRuntimes().thenCompose(ignored -> javaManager.loadRuntimeInventory()).thenRun(() -> {
                synchronized (this) {
                    if (!controllerConnected() || !owner.equals(controller.javaRoutes().local())) {
                        throw new IllegalStateException("Java Ownership Changed");
                    }
                }
            });
        }
        return javaInventoryRefresh.copy();
    }

    public void start() {
        CompletableFuture<Void> connecting;
        synchronized (this) {
            requireServicesOpen();
            if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
            if (controllerStartup == null || controllerStartup.isDone() && (controllerStartup.isCompletedExceptionally()
                    || !controllerConnected() || !controller.serversReady(instanceManager))) startController();
            connecting = controllerStartup;
        }
        connecting.whenComplete((ignored, failure) -> {
            synchronized (this) {
                if (connecting != controllerStartup || servicesClosed || servicesDraining) return;
                if (failure != null) retryController();
                else controllerRetryDelay = 0;
            }
        });
    }

    public synchronized boolean controllerConnected() {
        if (servicesClosed || servicesDraining || controllerProfile == null || controllerConnection == null
                || !controllerConnection.isDone() || controllerConnection.isCompletedExceptionally()) return false;
        return controller.profileReady(controllerProfile);
    }

    public synchronized Enrollment diagnosticEnrollment() {
        if (servicesClosed || servicesDraining) return Enrollment.UNAVAILABLE;
        try {
            var snapshot = controller.projection().snapshot();
            if (snapshot.info().ready() == ControllerReady.RECOVERY) return Enrollment.RECOVERY;
            ControllerWorkspace profile = snapshot.workspaces().get(controller.profileId());
            if (profile != null && profile.features().stream().anyMatch(feature -> feature.ready() == ControllerReady.RECOVERY)) return Enrollment.RECOVERY;
        } catch (ControllerProjection.Unavailable pending) { }
        if (controllerStartup == null || controllerStartup.isCancelled()) return Enrollment.NOT_READY;
        boolean connected = controllerConnected();
        if (!controllerStartup.isDone()) return connected ? Enrollment.ENROLLING_SERVERS : Enrollment.CONNECTING;
        if (controllerStartup.isCompletedExceptionally()) {
            return ControllerRecovery.find(controllerStartup.exceptionNow()) != null ? Enrollment.RECOVERY : Enrollment.BLOCKED;
        }
        return connected && controllerStarted ? Enrollment.READY : Enrollment.NOT_READY;
    }

    public boolean localOptionalFeatureAbsent(String feature) {
        try {
            var info = controller.projection().snapshot().info();
            return info.ready() == ControllerReady.READY && ControllerProducts.optionalFeatureAbsent(info, feature);
        } catch (ControllerProjection.Unavailable pending) {
            return false;
        }
    }

    public CompletableFuture<DesktopControllerSession.TerminalServer> readyLocalServer(Instance instance) {
        return controller.connection().thenCompose(ignored -> readyLocalServerAfterConnection(instance));
    }

    private CompletableFuture<DesktopControllerSession.TerminalServer> readyLocalServerAfterConnection(Instance instance) {
        CompletableFuture<Void> connecting;
        synchronized (this) {
            try {
                requireServicesOpen();
                if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
                if (!controllerConnected()) start();
                connecting = controllerConnection == null ? controllerStartup : controllerConnection;
            } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
        }
        return connecting.thenComposeAsync(ignored -> {
            ControllerBinding binding;
            synchronized (this) {
                if (connecting != controllerConnection || !controllerConnected()) {
                    return CompletableFuture.failedFuture(new IOException("The Local Controller Connection Changed"));
                }
                binding = controllerProfile;
            }
            return controller.readyLocalServer(instanceManager, ensureBackupManager(), instance, binding, Instant.now().plus(CONTROLLER_START))
                    .thenApply(server -> {
                        synchronized (this) {
                            if (connecting != controllerConnection || !binding.equals(controllerProfile) || !controllerConnected()) {
                                throw new CompletionException(new IOException("The Local Controller Connection Changed"));
                            }
                        }
                        return server;
                    });
        });
    }

    public synchronized Runnable observeController(Consumer<CompletableFuture<Void>> observer) {
        controllerObserver = Objects.requireNonNull(observer);
        if (controllerStartup != null) observer.accept(controllerStartup.copy());
        return () -> {
            synchronized (RemotelyManager.this) {
                if (controllerObserver == observer) controllerObserver = null;
            }
        };
    }

    private void retryController() {
        long delay;
        synchronized (this) {
            if (servicesClosed || servicesDraining || controllerRetryPending || controller.projection().nativeRecoveryActionRequired()) return;
            controllerRetryPending = true;
            controllerRetryDelay = controllerRetryDelay == 0 ? 15_000 : Math.min(300_000, controllerRetryDelay * 2);
            delay = controllerRetryDelay;
        }
        CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(() -> {
            CompletableFuture<Void> connecting;
            synchronized (this) {
                controllerRetryPending = false;
                if (servicesClosed || servicesDraining || controllerStartup == null || !controllerStartup.isCompletedExceptionally()
                        || controller.projection().nativeRecoveryActionRequired()) return;
                startController();
                connecting = controllerStartup;
            }
            connecting.whenComplete((ignored, failure) -> {
                synchronized (this) {
                    if (connecting != controllerStartup || servicesClosed || servicesDraining) return;
                    if (failure != null) retryController();
                    else controllerRetryDelay = 0;
                }
            });
        });
    }

    private void startController() {
        long generation = ++controllerGeneration;
        long started = Profiler.start();
        if (controllerStartup == null) {
            controllerUsableStart = started;
            StartupTiming.mark("remotely.controller-first-usable.begin");
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        controllerStartup = result;
        controllerStarted = false;
        StartupTiming.mark("remotely.controller-operation.begin");
        CompletableFuture<Void> work = connectController(generation, Instant.now().plus(CONTROLLER_START), 4);
        work.whenCompleteAsync((ignored, failure) -> {
            Throwable outcome = failure;
            boolean firstUsable = false;
            synchronized (this) {
                try {
                    requireControllerAttempt(generation);
                    if (outcome == null) {
                        if (!controllerConnected() || !controller.serversReady(instanceManager)) throw new IllegalStateException("The Controller Changed Before Services Became Usable");
                        controllerStarted = true;
                        if (!controllerUsablePublished) {
                            controllerUsablePublished = true;
                            firstUsable = true;
                        }
                    }
                } catch (RuntimeException changed) { outcome = changed; }
            }
            try {
                Profiler.end("controller.startup.attempt", started);
                if (firstUsable) {
                    Profiler.end("controller.first-usable-operation", controllerUsableStart);
                    StartupTiming.mark("remotely.controller-first-usable.ready");
                }
                StartupTiming.mark(outcome == null ? "remotely.controller-operation.ready" : "remotely.controller-operation.failed");
                if (outcome != null) controllerFailed(outcome);
            } finally {
                finish(result, outcome);
                if (outcome == null) controllerProjectionChanged();
            }
        });
        if (controllerObserver != null) {
            try { controllerObserver.accept(result.copy()); }
            catch (RuntimeException failure) {
                ReLog.logger(LogTypes.APPLICATION).component(RemotelyManager.class).warn("Controller Startup Could Not Be Displayed", failure);
            }
        }
    }

    public boolean localAgentFenced() { return localAgentFenced.get(); }

    private CompletableFuture<Void> drainLocalAgent(Instant deadline) {
        localAgentFenced.set(true);
        return CompletableFuture.supplyAsync(() -> {
            RemotelyClient client = RemotelyClient.INSTANCE;
            return client == null ? CompletableFuture.<Void>completedFuture(null) : JvmAsyncBridge.toFuture(client.getComposition().drainLocalAgent());
        }).thenCompose(flushed -> flushed).orTimeout(Math.max(1, Duration.between(Instant.now(), deadline).toMillis()), TimeUnit.MILLISECONDS);
    }

    private synchronized CompletableFuture<Void> connectController(long generation, Instant deadline, int remaining) {
        CompletableFuture<Void> work;
        try {
            requireControllerAttempt(generation);
            if (!Instant.now().isBefore(deadline)) return CompletableFuture.failedFuture(new IllegalStateException("Controller Admission Deadline Expired"));
            if (!controllerConnected()) {
                DesktopRemotelyPaths.awaitControllerApplicationPrepared();
                DesktopContentPacks packs = ensureContentPacks();
                controllerProfile = null;
                long connecting = Profiler.start();
                controllerConnection = controller.start("remotely", getInstancesDir(), Map.of(), ControllerTransfers.remotelyProfile(new RemotelyAgentStore(configManager), this::drainLocalAgent), deadline)
                        .thenComposeAsync(workspace -> JvmAsyncBridge.toFuture(packs.restoreCreatedServers(workspace))
                                .thenApply(ignored -> workspace))
                        .thenAcceptAsync(workspace -> {
                            synchronized (this) {
                                requireControllerAttempt(generation);
                                if (!workspace.binding().equals(controller.profile().binding())) throw new IllegalStateException("The Controller Profile Changed Before Connection");
                                controllerProfile = workspace.binding();
                            }
                        }).whenComplete((ignored, failure) -> {
                            Profiler.end("controller.profile.enroll", connecting);
                            StartupTiming.mark(failure == null ? "remotely.controller-profile.ready" : "remotely.controller-profile.failed");
                        });
            }
            CompletableFuture<Void> enrollment = controllerConnection.thenComposeAsync(ignored -> {
                long enrolling = Profiler.start();
                StartupTiming.mark("remotely.controller-servers.begin");
                return enrollControllerServers(generation, deadline).whenComplete((value, failure) -> {
                    Profiler.end("controller.servers.enroll", enrolling);
                    StartupTiming.mark(failure == null ? "remotely.controller-servers.ready" : "remotely.controller-servers.failed");
                });
            });
            work = enrollment.thenRunAsync(() -> {
                synchronized (this) {
                    requireControllerAttempt(generation);
                    if (!controllerConnected() || !controller.serversReady(instanceManager)) throw new IllegalStateException("The Controller Changed Before Services Became Usable");
                    if (controllerBackupsStarted) return;
                    ensureBackupManager().start();
                    controllerBackupsStarted = true;
                }
            });
        } catch (RuntimeException failure) {
            work = CompletableFuture.failedFuture(failure);
        }
        return work.exceptionallyComposeAsync(failure -> {
            synchronized (this) {
                requireControllerAttempt(generation);
                if (remaining == 0 || !DesktopControllerSession.connectionChanged(failure)) return CompletableFuture.failedFuture(failure);
                ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely")).component(RemotelyManager.class).with("remaining", remaining)
                        .warn("Controller Connection Changed During Startup. Reconnecting", failure);
                controllerProfile = null;
                controllerConnection = null;
                return connectController(generation, deadline, remaining - 1);
            }
        });
    }

    private CompletableFuture<Void> enrollControllerServers(long generation, Instant deadline) {
        ControllerBinding binding;
        synchronized (this) {
            requireControllerAttempt(generation);
            binding = controllerProfile;
            if (binding == null) return CompletableFuture.failedFuture(new IllegalStateException("The Local Controller Profile Is Unavailable"));
            if (!Instant.now().isBefore(deadline)) return CompletableFuture.failedFuture(new IllegalStateException("Local Server Enrollment Timed Out"));
        }
        return controller.enrollServers(instanceManager, ensureBackupManager(), binding, deadline).thenComposeAsync(ignored -> {
            synchronized (this) {
                requireControllerAttempt(generation);
                if (controllerConnected() && controller.serversReady(instanceManager)) return CompletableFuture.completedFuture(null);
            }
            return enrollControllerServers(generation, deadline);
        });
    }

    private void requireControllerAttempt(long generation) {
        requireServicesOpen();
        if (servicesDraining || generation != controllerGeneration) throw new CancellationException("Controller Startup Was Superseded Or Closed");
    }

    private void requireServicesOpen() {
        if (servicesClosed) throw new IllegalStateException("Remotely Services Are Closed");
    }

    private synchronized void resumeControllerAfterRecovery() {
        CompletableFuture<Void> attempt = controllerStartup;
        if (servicesClosed || servicesDraining || attempt == null) return;
        attempt.whenCompleteAsync((ignored, failure) -> {
            synchronized (this) {
                if (failure != null && controllerStartup == attempt && !servicesClosed && !servicesDraining) start();
            }
        });
    }

    private void controllerProjectionChanged() {
        if (!controllerChangePending.compareAndSet(false, true)) return;
        CompletableFuture.runAsync(() -> {
            synchronized (this) {
                controllerChangePending.set(false);
                if (servicesClosed || servicesDraining || controllerStartup == null || !controllerStartup.isDone() || controllerStartup.isCompletedExceptionally()) return;
                if (!controllerConnected() || !controller.serversReady(instanceManager)) {
                    controllerStarted = false;
                    start();
                }
            }
        });
    }

    private synchronized void enrollLocalServers() {
        if (servicesClosed || servicesDraining) return;
        if (controllerStartup == null ? !instanceManager.catalog().local().servers().isEmpty() : controllerStartup.isDone()) start();
        for (SshOwner owner : List.copyOf(sshControllers.values())) migrateSshServers(owner);
    }

    private static void controllerFailed(Throwable failure) {
        ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely")).component(RemotelyManager.class).warn("Could Not Start Controller Services", failure);
    }

    @Override
    public void close() {
        closeServices();
    }

    public CompletableFuture<Void> drain() {
        CompletableFuture<Void> result;
        List<CompletableFuture<?>> pending = new ArrayList<>();
        synchronized (this) {
            if (servicesClosed) return CompletableFuture.completedFuture(null);
            servicesDraining = true;
            controllerStarted = false;
            if (drainingServices != null && !drainingServices.isCompletedExceptionally()) return drainingServices.copy();
            Instant deadline = Instant.now().plus(CONTROLLER_DRAIN);
            List<CompletableFuture<?>> remoteWork = new ArrayList<>();
            for (var entry : Map.copyOf(sshControllers).entrySet()) {
                SshOwner owner = entry.getValue();
                CompletableFuture<Void> migration = owner.migration().work;
                remoteWork.add(step(drains, "ssh:" + entry.getKey(), () -> migration == null ? owner.controller().drain()
                        : all(List.of(migration, owner.controller().drain()))));
            }
            pending.addAll(remoteWork);
            CompletableFuture<Void> local = step(drains, "controller", () -> controller == null ? CompletableFuture.completedFuture(null) : controller.drain(deadline));
            pending.add(local);
            List<CompletableFuture<?>> owners = new ArrayList<>(remoteWork);
            owners.add(local);
            CompletableFuture<Void> admitted = step(drains, "setup", () -> all(owners));
            pending.add(admitted);
            pending.add(step(drains, "backends", () -> admitted.thenCompose(ignored -> drainBackends(deadline))));
            pending.add(step(drains, "packs", () -> admitted.thenCompose(ignored -> instanceManager == null ? CompletableFuture.completedFuture(null) : instanceManager.quiescePacks(deadline))));
            pending.add(step(drains, "backups", () -> admitted.thenCompose(ignored -> {
                ControllerBackupManager current = backupManager;
                return current == null ? CompletableFuture.completedFuture(null) : current.quiesce(deadline);
            })));
            result = new CompletableFuture<>();
            drainingServices = result;
        }
        all(pending).whenComplete((ignored, failure) -> finish(result, failure));
        return result.copy();
    }

    private CompletableFuture<Void> drainBackends(Instant deadline) {
        List<CompletableFuture<?>> pending = new ArrayList<>();
        if (instanceManager == null) return CompletableFuture.completedFuture(null);
        for (Instance instance : instanceManager.getAllInstances()) {
            pending.add(step(drains, "backend:" + instance.getInstanceId(), () -> {
                ServerBackend backend = instance.currentBackend();
                List<CompletableFuture<?>> work = new ArrayList<>();
                ServerScheduleFeature schedules = backend == null ? null : backend.getFeature(ServerScheduleFeature.class).orElse(null);
                if (schedules instanceof ServerScheduleEngine engine) work.add(engine.quiesce(deadline));
                Instance.Binding binding = instance.catalogBinding();
                if (binding != null && binding.metadata().server() && (binding.metadata().backend().equals("LOCAL") || binding.metadata().backend().equals("SSH"))) {
                    work.add(controllerOwners.proxy(binding, deadline));
                }
                if (backend instanceof LocalBackend local) work.add(local.quiesceController(deadline));
                else if (backend instanceof SshBackend ssh) work.add(ssh.quiesceOriginalTrash(deadline));
                return all(work);
            }));
        }
        return all(pending);
    }

    public CompletableFuture<Void> closeAsync() {
        CompletableFuture<Void> attempt;
        synchronized (this) {
            servicesDraining = true;
            controllerStarted = false;
            if (servicesClosed) return CompletableFuture.completedFuture(null);
            if (closingServices != null && !closingServices.isCompletedExceptionally()) return closingServices.copy();
            attempt = new CompletableFuture<>();
            closingServices = attempt;
        }
        CompletableFuture<Void> drained = drain();
        CompletableFuture<Void> listener = step(closes, "listener", () -> CompletableFuture.runAsync(() -> {
            if (instanceManager != null) instanceManager.removeChangeListener(controllerInstances);
            if (controller != null) controller.projection().removeChangeListener(controllerChanges);
        }));
        CompletableFuture<Void> contentSync = step(closes, "content-sync", () -> CompletableFuture.runAsync(DesktopServerContentSyncService::closeIfInitialized));
        CompletableFuture<Void> dependencies;
        Map<String, SshOwner> remotes;
        synchronized (this) {
            dependencies = all(List.of(drains.get("setup"), drains.get("backends"), drains.get("packs"), drains.get("backups")));
            remotes = Map.copyOf(sshControllers);
        }
        CompletableFuture<Void> backups = step(closes, "backups", () -> dependencies.thenRun(() -> {
            ControllerBackupManager current = backupManager;
            if (current != null) current.close();
        }));
        CompletableFuture<Void> accountsDrained = step(drains, "accounts", () -> drains.get("setup").thenCompose(ignored -> accountManager == null
                ? CompletableFuture.completedFuture(null) : accountManager.drainForService()));
        CompletableFuture<Void> accounts = step(closes, "accounts", () -> accountsDrained.thenRun(() -> { if (accountManager != null) accountManager.shutdown(); }));
        List<CompletableFuture<?>> remoteCloses = new ArrayList<>();
        for (var entry : remotes.entrySet()) {
            remoteCloses.add(step(closes, "ssh:" + entry.getKey(), () -> all(List.of(dependencies, drains.get("ssh:" + entry.getKey())))
                    .thenCompose(ignored -> entry.getValue().controller().closeAsync()).thenRun(() -> {
                        synchronized (this) { sshControllers.remove(entry.getKey(), entry.getValue()); }
                    })));
        }
        CompletableFuture<Void> remoteClosed = all(remoteCloses);
        CompletableFuture<Void> local = step(closes, "controller", () -> all(List.of(dependencies, backups, accounts, remoteClosed, drains.get("controller")))
                .thenCompose(ignored -> controller == null ? CompletableFuture.completedFuture(null) : controller.closeAsync()));
        all(List.of(drained, listener, contentSync, backups, accountsDrained, accounts, remoteClosed, local)).whenComplete((ignored, failure) -> {
            if (failure == null) synchronized (this) { servicesClosed = true; }
            finish(attempt, failure);
        });
        return attempt.copy();
    }

    private void closeServices() { closeAsync().join(); }

    private CompletableFuture<Void> step(Map<String, CompletableFuture<Void>> steps, String id, Supplier<CompletableFuture<?>> action) {
        CompletableFuture<Void> result;
        synchronized (this) {
            CompletableFuture<Void> prior = steps.get(id);
            if (prior != null && !prior.isCompletedExceptionally()) return prior.copy();
            result = new CompletableFuture<>();
            steps.put(id, result);
        }
        try {
            CompletableFuture.supplyAsync(action).thenCompose(work -> work).whenComplete((ignored, failure) -> finish(result, failure));
        } catch (Throwable failure) { result.completeExceptionally(failure); }
        return result.copy();
    }

    static CompletableFuture<Void> all(List<CompletableFuture<?>> work) {
        return all(work, "Cleanup Is Still Incomplete");
    }

    private static CompletableFuture<Void> all(List<CompletableFuture<?>> work, String message) {
        List<CompletableFuture<Throwable>> outcomes = work.stream().map(operation -> operation.handle((ignored, failure) -> failure)).toList();
        return CompletableFuture.allOf(outcomes.toArray(CompletableFuture[]::new)).thenCompose(ignored -> {
            List<Throwable> failures = new ArrayList<>();
            IdentityHashMap<Throwable, Boolean> seen = new IdentityHashMap<>();
            for (CompletableFuture<Throwable> outcome : outcomes) collectFailure(outcome.join(), failures, seen);
            if (failures.isEmpty()) return CompletableFuture.completedFuture(null);
            if (failures.size() == 1) return CompletableFuture.failedFuture(failures.getFirst());
            CompletionException errors = new CompletionException(message, failures.getFirst());
            for (int index = 1; index < failures.size(); index++) errors.addSuppressed(failures.get(index));
            return CompletableFuture.failedFuture(errors);
        });
    }

    private static void collectFailure(Throwable failure, List<Throwable> failures, IdentityHashMap<Throwable, Boolean> seen) {
        if (failure == null || seen.put(failure, Boolean.TRUE) != null) return;
        if (failure instanceof CompletionException && failure.getCause() != null) {
            collectFailure(failure.getCause(), failures, seen);
            for (Throwable suppressed : failure.getSuppressed()) collectFailure(suppressed, failures, seen);
        } else failures.add(failure);
    }

    static void finish(CompletableFuture<Void> result, Throwable failure) {
        if (failure == null) result.complete(null);
        else result.completeExceptionally(failure);
    }

    private void init() {
        BackendFactory.register("LOCAL", (cfg, inst) -> LocalBackend.forController(cfg != null ? cfg : new BackendConfig("LOCAL", new HashMap<>()), inst, controller.features(inst)));
        BackendFactory.register("SSH", (cfg, inst) -> new SshBackend(cfg, inst, sshFeatures(cfg, inst)));
        BackendFactory.register("PTERO", PteroBackend::new);
        BackendFactory.register("CALAGOPUS", CalagopusBackend::new);
        BackendFactory.register("CRAFTY", CraftyBackend::new);
        BackendFactory.register("RESTUDIO", ReStudioBackend::new);
    }

    @Override
    public InstanceManager getInstanceManager() {
        return instanceManager;
    }

    private DesktopContentPacks ensureContentPacks() {
        DesktopContentPacks current = contentPacks;
        if (current != null && packRuntimeInstalled) return current;
        synchronized (this) {
            if (contentPacks == null) {
                contentPacks = new DesktopContentPacks(controller, instanceManager, applicationDir);
            }
            if (!packRuntimeInstalled) {
                DesktopContentPacks owned = contentPacks;
                instanceManager.installPackRuntime(new DesktopPackRuntime(controller, applicationDir, instanceManager,
                        javaManager, getResourceMetadataManager(), getResourceProviders(), ignored -> owned.packs()), isServerEnvironment());
                packRuntimeInstalled = true;
            }
            return contentPacks;
        }
    }

    private ControllerBackupManager ensureBackupManager() {
        ControllerBackupManager current = backupManager;
        if (current != null) return current;
        synchronized (this) {
            if (backupManager == null) {
                backupManager = new ControllerBackupManager(new BackupManager(applicationDir, false),
                        new DesktopControllerBackups(controller, () -> instanceManager, new DesktopControllerBackups.RestoreHost() {
                            public String actor() { return restoreActor(); }
                            public CompletableFuture<Void> read(ControllerBackupManager.Restore original) { return sshController(restoreHost(original), ignored -> { }).attachRestored(original); }
                            public CompletableFuture<Void> verify(ControllerBackupManager.Restore original) { return sshController(restoreHost(original), ignored -> { }).verifyRestore(original); }
                            public CompletableFuture<ControllerBackupManager.ArchiveSource> prove(ControllerBackupManager.Restore original) {
                                return sshController(restoreHost(original), ignored -> { }).proveRestore(original, Instant.now().plusSeconds(300));
                            }
                            public CompletableFuture<Void> prepare(ControllerBackupManager.Restore original, Consumer<ControllerScope> bound, boolean readOnly) {
                                return prepareRestore(original, bound, readOnly);
                            }
                        }));
            }
            return backupManager;
        }
    }

    @Override
    public InstanceResourceManager getResourceManager() {
        InstanceResourceManager current = instanceResourceManager;
        if (current != null) return current;
        synchronized (this) {
            if (instanceResourceManager == null) {
                instanceResourceManager = new InstanceResourceManager(getResourceMetadataManager(), getCacheManager(),
                        getResourceProviders(), resourceStateManager, configManager);
            }
            return instanceResourceManager;
        }
    }

    @Override
    public ResourceStateManager getResourceStateManager() {
        return resourceStateManager;
    }


    @Override
    public UpdateManager getUpdateManager() {
        UpdateManager current = updateManager;
        if (current != null) return current;
        synchronized (this) {
            if (updateManager == null) updateManager = new UpdateManager(applicationDir);
            return updateManager;
        }
    }

    @Override
    public BackupManager getBackupManager() {
        return ensureBackupManager();
    }

    @Override
    public CacheManager getCacheManager() {
        CacheManager current = cacheManager;
        if (current != null) return current;
        synchronized (this) {
            if (cacheManager == null) cacheManager = new CacheManager(applicationDir);
            return cacheManager;
        }
    }

    @Override
    public ResourceMetadataManager getResourceMetadataManager() {
        ResourceMetadataManager current = resourceMetadataManager;
        if (current != null) return current;
        synchronized (this) {
            if (resourceMetadataManager == null) resourceMetadataManager = new ResourceMetadataManager(applicationDir);
            return resourceMetadataManager;
        }
    }

    @Override
    public List<IResourceProvider> getResourceProviders() {
        List<IResourceProvider> current = resourceProviders;
        if (current != null) return current;
        synchronized (this) {
            if (resourceProviders == null) {
                resourceProviders = List.of(
                        new ModrinthProvider(),
                        new CurseForgeProvider(),
                        new HangarProvider(),
                        new SpigetProvider()
                );
            }
            return resourceProviders;
        }
    }

    @Override
    public IResourceProvider getResourceProvider(String name) {
        return getResourceProviders().stream().filter(p -> p.getName().equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    @Override
    public AccountManager getAccountManager() {
        return accountManager;
    }

    @Override
    public ResourceListManager getResourceListManager() {
        ResourceListManager current = resourceListManager;
        if (current != null) return current;
        synchronized (this) {
            if (resourceListManager == null) resourceListManager = new ResourceListManager(applicationDir);
            return resourceListManager;
        }
    }

    @Override
    public OptionsPresetManager getOptionsPresetManager() {
        OptionsPresetManager current = optionsPresetManager;
        if (current != null) return current;
        synchronized (this) {
            if (optionsPresetManager == null) optionsPresetManager = new OptionsPresetManager(applicationDir);
            return optionsPresetManager;
        }
    }

    @Override
    public PlaytimeManager getPlaytimeManager() {
        PlaytimeManager current = playtimeManager;
        if (current != null) return current;
        synchronized (this) {
            if (playtimeManager == null) playtimeManager = new PlaytimeManager(applicationDir);
            return playtimeManager;
        }
    }

    @Override
    public JavaManager getJavaManager() {
        return javaManager;
    }

    @Override
    public ApplicationUpdateManager getApplicationUpdateManager() {
        return applicationUpdateManager;
    }

    @Override
    public RebaseConfigManager getConfigManager() {
        return configManager;
    }

    @Override
    public ServerTwinManager getTwinManager() {
        ServerTwinManager current = twinManager;
        if (current != null) return current;
        synchronized (this) {
            if (twinManager == null) twinManager = new ServerTwinManager(applicationDir);
            return twinManager;
        }
    }

    @Override
    public ReStudio getReStudio() {
        return ReStudio.getInstance();
    }

    @Override
    public Path getLauncherJarPath() throws IOException {
        String host = System.getProperty("restudio.desktop.host");
        if (host != null) return Path.of(host);
        try {
            return Path.of(RemotelyInit.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception error) {
            throw new IOException("Could not determine launcher JAR path", error);
        }
    }

    @Override
    public void log(String message) {
        ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely")).component(RemotelyManager.class).debug(message);
    }

    @Override
    public String getName() {
        return "Remotely";
    }

    @Override
    public Path getInstancesDir() {
        return instanceManager.getInstancesDir();
    }

    public interface RestoreConsent {
        CompletableFuture<Void> setup(RemoteHost host, DesktopSshController controller, ControllerBackupManager.Restore request, Consumer<ControllerScope> bound, boolean install);
    }
    private volatile RestoreConsent restoreConsent;
    public void restoreConsent(RestoreConsent consent) { restoreConsent = consent; }
    public void clearRestoreConsent(RestoreConsent consent) { if (restoreConsent == consent) restoreConsent = null; }
    public void requireRestoreInstall(ControllerBackupManager.Restore request) { requireRestore(request); ensureBackupManager().requireRestoreInstall(request); }
    public void requireRestore(ControllerBackupManager.Restore request) {
        requireServicesOpen();
        if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
        ensureBackupManager().requireRestore(request);
    }
    public void restoreFolder(ControllerBackupManager.Restore request, RemotePath root) { ensureBackupManager().restoreFolder(request.id(), root.asString()); }
    private String restoreActor() {
        String user = ReStudio.getInstance().getUserId();
        return controller.projection().clientId() + ":" + (user == null ? "" : user);
    }
    private RemoteHost restoreHost(ControllerBackupManager.Restore request) {
        return instanceManager.getRemoteHosts().stream().filter(host -> Objects.equals(host.hostId, request.target().hostId())).findFirst().orElseThrow();
    }
    private CompletableFuture<Void> prepareRestore(ControllerBackupManager.Restore request, Consumer<ControllerScope> bound, boolean readOnly) {
        RemoteHost host = restoreHost(request);
        DesktopSshController selected = sshController(host, ignored -> { });
        RemotePath root = request.profileRoot() == null ? null : RemotePath.of(request.profileRoot());
        return selected.connectRestore(root, request, bound, readOnly, Instant.now().plusSeconds(300)).handle((ignored, failure) -> {
            if (failure == null) return CompletableFuture.<Void>completedFuture(null);
            Throwable cause = failure;
            while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
            boolean retainedSetup = request.owner() == null && request.installManifest() != null;
            if (readOnly || request.owner() != null && cause instanceof SshControllerInstaller.ControllerAbsent
                    || !retainedSetup && !(cause instanceof SshControllerInstaller.ControllerAbsent || cause instanceof DesktopSshController.ProfileRequired)) {
                return CompletableFuture.<Void>failedFuture(cause);
            }
            RestoreConsent consent = restoreConsent;
            if (consent == null) return CompletableFuture.<Void>failedFuture(new IllegalStateException("Open The Server Manager To Continue Controller Setup"));
            requireRestore(request);
            return consent.setup(host, selected, request, bound, retainedSetup || cause instanceof SshControllerInstaller.ControllerAbsent);
        }).thenCompose(Function.identity());
    }

    public DesktopControllerSession controller() { return controller; }

    public ContentPacks contentPacks() { return ensureContentPacks().packs(); }
    public DesktopControllerOwners controllerOwners() { return controllerOwners; }

    public synchronized CompletableFuture<DesktopSshController> readySshController(RemoteHost host, boolean update,
            Supplier<CompletableFuture<Boolean>> confirmUpdate, BiConsumer<String, Integer> progress,
            Consumer<List<DesktopSshController.EnrollmentIssue>> enrollmentIssues) {
        try {
            requireSshHost(host);
            DesktopSshController selected = sshController(host, ignored -> { });
            SshOwner owner = sshControllers.get(host.hostId);
            if (enrollmentIssues != null) owner.migration().report = enrollmentIssues;
            SshSetup pending = sshSetups.get(selected);
            if (pending != null && (!update || pending.update)) return pending.observe(progress);
            if (!update && selected.ready()) {
                migrateSshServers(owner);
                return CompletableFuture.completedFuture(selected);
            }

            SshSetup setup = new SshSetup(update);
            sshSetups.put(selected, setup);
            CompletableFuture<DesktopSshController> result = setup.observe(progress);
            Supplier<CompletableFuture<RemotePath>> profileFolder = () -> {
                setup.stage("Enrolling SSH Controller");
                return prepareSshServerFolder(host, owner);
            };
            CompletableFuture<Void> currentSetup = pending == null ? CompletableFuture.completedFuture(null)
                    : pending.result.handle((ready, failure) -> null);
            CompletableFuture<Void> migration = owner.migration().work;
            CompletableFuture<Void> connecting = update
                    ? (migration == null ? currentSetup : CompletableFuture.allOf(currentSetup, migration)).thenComposeAsync(ignored -> {
                        synchronized (this) {
                            if (!currentSshMigration(owner) || sshSetups.get(selected) != setup) {
                                return CompletableFuture.failedFuture(new IllegalStateException("The SSH Connection Changed Before Updating The Controller"));
                            }
                        }
                        return activateSshController(selected, confirmUpdate, setup, profileFolder);
                    })
                    : selected.connectProfile(null, Map.of(), Instant.now().plusSeconds(300)).exceptionallyCompose(failure -> {
                    Throwable cause = controllerSetupCause(failure);
                    if (cause instanceof SshControllerInstaller.ControllerAbsent) return activateSshController(selected, confirmUpdate, setup, profileFolder);
                    if (cause instanceof DesktopSshController.ProfileRequired) {
                        return profileFolder.get().thenCompose(root -> selected.connectProfile(root, Map.of(), Instant.now().plusSeconds(300)));
                    }
                    return CompletableFuture.failedFuture(cause);
                });
            connecting.thenApply(ignored -> {
                        synchronized (this) {
                            if (!currentSshMigration(owner) || !selected.serversReady()) throw new IllegalStateException("The SSH Controller Is Unavailable");
                        }
                        return selected;
                    }).whenComplete((ready, failure) -> {
                        synchronized (this) {
                            sshSetups.remove(selected, setup);
                            if (failure == null) migrateSshServers(owner);
                        }
                        if (failure == null) setup.result.complete(ready);
                        else setup.result.completeExceptionally(failure);
                    });
            return result;
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    public synchronized CompletableFuture<Void> repairSshFolders(RemoteHost host, List<StorageRefused> approvals) {
        SshOwner owner = sshControllers.get(host.hostId);
        if (owner == null || !currentSshMigration(owner) || sshSetups.containsKey(owner.controller()) || !owner.controller().ready()) {
            return CompletableFuture.failedFuture(new IOException("Reconnect The SSH Controller Before Repairing Folder Permissions"));
        }
        List<StorageRefused> selected = List.copyOf(approvals);
        if (selected.isEmpty()) return CompletableFuture.completedFuture(null);
        SshMigration migration = owner.migration();
        if (migration.work != null) return migration.work.thenCompose(ignored -> repairSshFolders(host, selected));
        SSHManager ssh = host.getExistingSshManager();
        if (ssh == null) return CompletableFuture.failedFuture(new IOException("The SSH Host Connection Changed"));
        CompletableFuture<Void> work = new CompletableFuture<>();
        CompletableFuture<Void> result = new CompletableFuture<>();
        migration.work = work;
        CompletableFuture<Void> repair = CompletableFuture.completedFuture(null);
        for (StorageRefused approval : selected) {
            repair = repair.thenCompose(ignored -> {
                synchronized (this) {
                    if (!currentSshMigration(owner) || host.getExistingSshManager() != ssh) {
                        return CompletableFuture.failedFuture(new IOException("The SSH Host Connection Changed"));
                    }
                    return ssh.originalTrash().repair(approval);
                }
            });
        }
        repair.whenComplete((ignored, failure) -> {
            synchronized (this) {
                migration.work = null;
                migration.changed = false;
                if (currentSshMigration(owner)) {
                    migration.reported = Set.of();
                    migrateSshServers(owner);
                }
            }
            work.complete(null);
            if (failure == null) result.complete(null);
            else result.completeExceptionally(failure);
        });
        return result;
    }

    private synchronized void migrateSshServers(SshOwner owner) {
        if (!currentSshMigration(owner) || sshSetups.containsKey(owner.controller()) || !owner.controller().serversReady()) return;
        SshMigration migration = owner.migration();
        if (migration.work != null) {
            migration.changed = true;
            return;
        }
        CompletableFuture<Void> work = new CompletableFuture<>();
        migration.work = work;
        List<DesktopSshController.EnrollmentIssue> issues = new ArrayList<>();
        CompletableFuture<Void> discovery = migration.discovered ? CompletableFuture.completedFuture(null)
                : CompletableFuture.completedFuture(null).thenComposeAsync(value -> instanceManager.fetchRemoteInstances(owner.host()))
                        .thenRun(() -> {
                            synchronized (this) { migration.discovered = true; }
                        });
        discovery.handle((value, failure) -> {
            if (failure != null) issues.add(sshEnrollmentIssue(owner.host(), "Saved SSH Servers", failure));
            return null;
        }).thenComposeAsync(value -> {
            synchronized (this) { if (!currentSshMigration(owner)) return CompletableFuture.completedFuture(null); }
            return owner.controller().restoreCreatedServers().handle((restored, failure) -> {
                if (failure == null) issues.addAll(restored);
                else issues.add(sshEnrollmentIssue(owner.host(), "Created SSH Servers", failure));
                return null;
            });
        }).thenCompose(value -> {
            synchronized (this) { if (!currentSshMigration(owner)) return CompletableFuture.completedFuture(List.<DesktopSshController.EnrollmentIssue>of()); }
            return owner.controller().enrollServers(Instant.now().plus(CONTROLLER_START));
        }).whenComplete((enrollment, failure) -> {
            if (failure == null) issues.addAll(enrollment);
            else issues.add(sshEnrollmentIssue(owner.host(), "Saved SSH Servers", failure));
            Consumer<List<DesktopSshController.EnrollmentIssue>> report;
            List<DesktopSshController.EnrollmentIssue> changed;
            synchronized (this) {
                migration.work = null;
                boolean again = migration.changed;
                migration.changed = false;
                if (!currentSshMigration(owner)) {
                    work.complete(null);
                    return;
                }
                report = migration.report;
                changed = issues.stream().filter(issue -> !migration.reported.contains(SshIssue.from(issue))).toList();
                if (report != null) migration.reported = issues.stream().map(SshIssue::from).collect(Collectors.toUnmodifiableSet());
                if (again) migrateSshServers(owner);
            }
            try {
                if (report != null && !changed.isEmpty()) report.accept(changed);
                else if (report == null) for (var issue : changed) controllerFailed(issue.cause());
            } finally { work.complete(null); }
        });
    }

    private boolean currentSshMigration(SshOwner owner) {
        return !servicesClosed && !servicesDraining && sshControllers.get(owner.host().hostId) == owner
                && owner.binding().current() && instanceManager.getRemoteHosts().contains(owner.host());
    }

    private static DesktopSshController.EnrollmentIssue sshEnrollmentIssue(RemoteHost host, String server, Throwable failure) {
        return new DesktopSshController.EnrollmentIssue(server, host.name, controllerSetupCause(failure));
    }

    private static final class SshMigration {
        private CompletableFuture<Void> work;
        private Consumer<List<DesktopSshController.EnrollmentIssue>> report;
        private Set<SshIssue> reported = Set.of();
        private boolean discovered;
        private boolean changed;
    }

    private record SshIssue(String server, String folder, Class<?> type, String detail, RecoveryIssue recovery) {
        private static SshIssue from(DesktopSshController.EnrollmentIssue issue) {
            Throwable cause = issue.cause();
            ControllerRecovery recovery = ControllerRecovery.find(cause);
            RecoveryIssue original = recovery == null ? null : new RecoveryIssue(recovery.blocker(), recovery.epoch(), recovery.transport());
            return new SshIssue(issue.server(), issue.folder(), cause.getClass(), cause.getMessage(), original);
        }
    }

    private record RecoveryIssue(ControllerRecovery.Blocker blocker, String epoch, ControllerTransport transport) { }

    private static CompletableFuture<Void> activateSshController(DesktopSshController controller, Supplier<CompletableFuture<Boolean>> confirmUpdate,
                                                                 SshSetup setup, Supplier<CompletableFuture<RemotePath>> profileFolder) {
        return controller.prepareInstall(setup::stage, setup::transfer, setup.update).thenCompose(prepared -> {
            boolean retire = "LEGACY".equals(prepared.legacy().state());
            if (retire) setup.stage("Waiting For Controller Update Confirmation");
            CompletableFuture<Boolean> approval = retire ? confirmUpdate.get() : CompletableFuture.completedFuture(true);
            return approval.thenCompose(approved -> {
                if (!approved) return CompletableFuture.failedFuture(new Async.Cancellation());
                setup.stage("Starting SSH Controller");
                return controller.activateProfile(prepared, retire, profileFolder, Instant.now().plusSeconds(setup.update ? 600 : 300), setup.update ? setup::stage : null)
                        .thenRun(() -> setup.stage("Verified Build " + prepared.build()));
            });
        });
    }

    private static final class SshSetup {
        private final boolean update;
        private final CompletableFuture<DesktopSshController> result = new CompletableFuture<>();
        private final List<BiConsumer<String, Integer>> observers = new ArrayList<>();
        private String stage = "Checking SSH Controller";
        private String detail = stage;
        private int percent = -1;
        private long lastUpdate;
        private FileTransferProgress transfer;

        private SshSetup(boolean update) { this.update = update; }

        synchronized CompletableFuture<DesktopSshController> observe(BiConsumer<String, Integer> observer) {
            if (observer != null) {
                observers.add(observer);
                observer.accept(detail, percent);
            }
            return result.copy();
        }

        synchronized void stage(String stage) {
            this.stage = stage;
            lastUpdate = 0;
            transfer = null;
            publish(stage, -1);
        }

        synchronized void transfer(long bytes, long total) {
            long now = System.nanoTime();
            if (bytes < total && now - lastUpdate < Duration.ofMillis(250).toNanos()) return;
            lastUpdate = now;
            if (transfer == null) transfer = new FileTransferProgress(total);
            transfer.update(bytes, total);
            publish(stage + " · " + transfer.formatProgress(), transfer.getPercentage());
        }

        private void publish(String detail, int percent) {
            this.detail = detail;
            this.percent = percent;
            for (var observer : observers) observer.accept(detail, percent);
        }
    }

    private static Throwable controllerSetupCause(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure;
    }

    private CompletableFuture<RemotePath> prepareSshServerFolder(RemoteHost host, SshOwner owner) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                requireSshHost(host);
                SSHManager ssh = host.getExistingSshManager();
                if (ssh == null) throw new IllegalStateException("The SSH Host Connection Changed");
                SSHManager.ConnectionFence connection = ssh.connectionFence(owner.binding());
                String home = ssh.getHome();
                if (home == null || home.isBlank()) throw new IOException("The SSH Home Folder Is Unavailable");
                RemotePath root = RemotePath.of(home).resolve("remotely/instances");
                if (!root.isAbsolute()) throw new IOException("The SSH Home Folder Must Be Absolute");
                if (root.asString().startsWith("/")) connection.mkdirs(root.asString(), () -> requireSshHost(host), 0755);
                else connection.mkdirs(root.asString(), () -> requireSshHost(host));
                return root;
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        });
    }

    private void requireSshHost(RemoteHost host) {
        if (host == null || host.isPanelHost() || !instanceManager.getRemoteHosts().contains(host)) {
            throw new IllegalStateException("The SSH Host Is Unavailable");
        }
    }

    public synchronized DesktopSshController sshController(RemoteHost host, Consumer<ControllerEnrollment.Progress> progress) {
        requireServicesOpen();
        if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
        SshOwner current = sshControllers.get(host.hostId);
        if (current != null && current.host() == host && current.binding().current()) return current.controller();
        if (current != null) current.controller().closeAsync().whenComplete((ignored, failure) -> { if (failure != null) controllerFailed(failure); });
        SSHManager manager = Objects.requireNonNull(host.getExistingSshManager(), "Connect This SSH Host First");
        SSHManager.ConnectionBinding binding = manager.captureConnection();
        DesktopSshController created = new DesktopSshController(controller, host, instanceManager, ensureBackupManager(), progress);
        if (!binding.current()) { created.closeAsync(); throw new IllegalStateException("The SSH Connection Changed"); }
        sshControllers.put(host.hostId, new SshOwner(host, binding, created, new SshMigration()));
        return created;
    }
    public synchronized DesktopSshController existingSshController(Instance instance) {
        BackendConfig config = instance.getBackendConfig();
        SshOwner current = sshOwner(config == null || config.credentials == null ? null : config.credentials.get("hostId"));
        if (current == null || !current.binding().current() || !current.controller().serversReady()) throw new IllegalStateException("Connect This SSH Controller First");
        return current.controller();
    }

    public synchronized DesktopSshController existingSshController(RemoteHost host) {
        DesktopSshController connected = connectedSshController(host);
        if (connected == null) throw new IllegalStateException("Connect This SSH Controller First");
        return connected;
    }

    public synchronized DesktopSshController connectedSshController(RemoteHost host) {
        requireSshHost(host);
        SshOwner current = sshOwner(host.hostId);
        return current != null && current.host() == host && current.binding().current() && current.controller().ready() ? current.controller() : null;
    }

    public DesktopSshController boundSshController(String hostId) {
        SshOwner owner = sshOwner(hostId);
        return servicesClosed || servicesDraining || owner == null || !owner.binding().current() || sshOwner(hostId) != owner ? null : owner.controller();
    }

    private SshOwner sshOwner(String hostId) { return hostId == null ? null : sshControllers.get(hostId); }

    private CompletableFuture<InstanceManager.SshServerRetirement> removeSshServer(RemoteHost host, Instance instance, boolean permanent) {
        try {
            requireSshHost(host);
            host.getSshManager().connectSFTPOrThrow();
            DesktopSshController selected = sshController(host, ignored -> { });
            Instant deadline = Instant.now().plusSeconds(120);
            CompletableFuture<Void> ready = selected.ready() ? CompletableFuture.completedFuture(null) : selected.connectProfile(null, Map.of(), deadline);
            return ready.<CompletableFuture<InstanceManager.SshServerRetirement>>handle((ignored, failure) -> {
                if (failure == null) return selected.removeServer(instance, permanent, deadline);
                Throwable cause = controllerSetupCause(failure);
                if (cause instanceof SshControllerInstaller.ControllerAbsent) {
                    return CompletableFuture.failedFuture(new IllegalStateException("Connect This Server To Its Controller Before Deleting It", cause));
                }
                if (cause instanceof DesktopSshController.ProfileRequired) {
                    return CompletableFuture.failedFuture(new IllegalStateException("Connect The SSH Host To Finish Controller Setup Before Removing This Server", cause));
                }
                return CompletableFuture.failedFuture(cause);
            }).thenCompose(Function.identity());
        } catch (IOException | RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    private synchronized BackendFeatures sshFeatures(BackendConfig config, Instance instance) {
        if (config == null || config.credentials == null) return BackendFeatures.empty();
        SshOwner current = sshOwner(config.credentials.get("hostId"));
        if (current == null) return BackendFeatures.empty();
        if (!current.binding().current()) throw new BackendUnavailable(new IllegalStateException("Reconnect The Registered SSH Controller Before Opening This Server"));
        try {
            return current.controller().features(instance);
        } catch (ControllerProjection.Unavailable unavailable) {
            throw new BackendUnavailable(unavailable);
        }
    }

    private <T> ControllerCall<T> catalogCall(T input) {
        ControllerBinding binding = controller.profile().binding();
        return new ControllerCall<>(new ControllerRequest(binding.scope().requestNamespace(), UUID.randomUUID().toString()), binding,
                controller.projection().feature(controller.profileId(), "client-launch").revision(), input);
    }

    @Override public List<GameVersion> getLocalBaseVersions() {
        return versionCatalog().join().versions();
    }

    @Override public Async<LocalBaseVersions> localBaseVersions() {
        return JvmAsyncBridge.fromFuture(versionCatalog());
    }

    private CompletableFuture<LocalBaseVersions> versionCatalog() {
        return CompletableFuture.supplyAsync(this::readyLocalProfile)
                .thenCompose(Function.identity()).thenComposeAsync(ignored -> loadVersionCatalog());
    }

    private synchronized CompletableFuture<LocalBaseVersions> loadVersionCatalog() {
        CatalogRoute route = catalogRoute();
        if (catalog != null && route.equals(catalog.route()) && !catalog.result().isCompletedExceptionally()) return catalog.result();

        ControllerCall<Void> call = new ControllerCall<>(new ControllerRequest(route.binding().scope().requestNamespace(), UUID.randomUUID().toString()),
                route.binding(), route.revision(), null);
        CompletableFuture<LocalBaseVersions> result = JvmAsyncBridge.toFuture(new ControllerClientLaunches(controller.projection().transport()).catalog(call))
                .thenApply(snapshot -> {
                    Map<String, GameVersion> versions = new HashMap<>();
                    Path root = UserDataPaths.minecraftDir().resolve("versions");
                    for (var value : snapshot.versions()) {
                        GameVersion version = new GameVersion(value.id(), value.type(), value.base(), ModLoader.valueOf(value.loader()), value.loaderVersion(),
                                root.resolve(value.id()));
                        version.setReleaseTime(value.releasedAt());
                        versions.put(value.id(), version);
                    }
                    LocalBaseVersions prepared = new LocalBaseVersions(versions.values().stream().filter(version -> version.getModLoader() == ModLoader.VANILLA).toList());
                    synchronized (this) {
                        if (!route.equals(catalogRoute())) throw new IllegalStateException("The Local Controller Changed While Loading Minecraft Versions");
                    }
                    return prepared;
                });
        catalog = new VersionCatalog(route, result);
        return result;
    }

    private CatalogRoute catalogRoute() {
        if (!controllerConnected()) throw new IllegalStateException("The Local Controller Is Unavailable");
        ControllerWorkspace workspace = controller.profile();
        String revision = workspace.features().stream().filter(feature -> "client-launch".equals(feature.id())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Minecraft Versions Are Unavailable")).revision();
        return new CatalogRoute(controllerGeneration, workspace.binding(), revision);
    }

    @Override public List<ModLoaderVersion> getModLoaderVersions(ModLoader loader, String minecraft) {
        if (loader == null || loader == ModLoader.VANILLA) return List.of();
        readyLocalProfile().join();
        String key = controller.profile().binding().revision() + ":" + loader + ":" + minecraft;
        CompletableFuture<List<ModLoaderVersion>> loading;
        synchronized (loaderVersions) {
            loading = loaderVersions.computeIfAbsent(key, ignored -> JvmAsyncBridge.toFuture(new ControllerClientLaunches(controller.projection().transport())
                    .loaders(catalogCall(new ClientLoaderQuery(loader.name(), minecraft)))).thenApply(snapshot -> snapshot.versions().stream()
                            .map(value -> new ModLoaderVersion(loader, value.version(), null)).toList()));
        }
        loading.whenComplete((ignored, failure) -> { if (failure != null) synchronized (loaderVersions) { loaderVersions.remove(key, loading); } });
        return loading.join();
    }
}
