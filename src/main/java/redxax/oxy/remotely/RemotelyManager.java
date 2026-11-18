package redxax.oxy.remotely;

import restudio.rebase.instance.Instance;

import redxax.oxy.remotely.util.BrowserSafeState;

import redxax.oxy.remotely.config.RemotelyConfigManager;
import redxax.oxy.remotely.config.DesktopRemotelyConfigManager;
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
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.instance.loaders.ModLoaderVersion;
import restudio.rebase.minecraft.GameVersion;
import restudio.rebase.launcher.ControllerClientLaunches;
import restudio.rebase.launcher.ClientLoaderQuery;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerRequest;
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
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class RemotelyManager implements IRebaseManager, AutoCloseable {
    private final InstanceManager instanceManager;
    private final RemotelyConfigManager configManager;
    private final BackupManager backupManager;
    private final AccountManager accountManager;
    private final CacheManager cacheManager;
    private final JavaManager javaManager;
    private final DesktopControllerSession controller;
    private final DesktopContentPacks contentPacks;
    private final DesktopControllerOwners controllerOwners = new DesktopControllerOwners();
    private record SshOwner(SSHManager.ConnectionBinding binding, DesktopSshController controller) { }
    private final Map<String, SshOwner> sshControllers = new HashMap<>();
    private final Runnable controllerInstances = this::enrollLocalServers;
    private final AtomicBoolean controllerChangePending = new AtomicBoolean();
    private final Runnable controllerChanges = this::controllerProjectionChanged;
    private volatile boolean controllerStarted;
    private CompletableFuture<Void> controllerStartup;
    private JavaManager.LocalRoute javaInventoryOwner;
    private CompletableFuture<Void> javaInventoryRefresh;
    private CompletableFuture<Void> controllerConnection;
    private CompletableFuture<Void> controllerInventory;
    private ControllerBinding controllerProfile;
    private long controllerGeneration;
    private long controllerUsableStart;
    private boolean controllerUsablePublished;
    private boolean controllerBackupsStarted;
    private Consumer<CompletableFuture<Void>> controllerObserver;
    private boolean controllerRetryPending;
    private long controllerRetryDelay;
    private boolean servicesClosed;
    private boolean servicesDraining;
    private CompletableFuture<Void> drainingServices;
    private CompletableFuture<Void> closingServices;
    private final Map<String, CompletableFuture<Void>> drains = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Void>> closes = new ConcurrentHashMap<>();
    private final OptionsPresetManager optionsPresetManager;
    private final PlaytimeManager playtimeManager;
    private final ResourceListManager resourceListManager;
    private final ResourceMetadataManager resourceMetadataManager;
    private final ResourceStateManager resourceStateManager;
    private final InstanceResourceManager instanceResourceManager;

    private final UpdateManager updateManager;
    private final ApplicationUpdateManager applicationUpdateManager;
    private final ServerTwinManager twinManager;
    private final List<IResourceProvider> resourceProviders;
    private final Map<String, CompletableFuture<List<ModLoaderVersion>>> loaderVersions = new HashMap<>();
    private CompletableFuture<Void> catalog;
    private final Map<String, GameVersion> allGameVersions = BrowserSafeState.map();
    private static final Duration CONTROLLER_START = Duration.ofMinutes(2);
    private static final Duration CONTROLLER_DRAIN = Duration.ofSeconds(30);
    private static final String VERSION_MANIFEST_URL = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";

    public RemotelyManager() {
        this(DesktopRemotelyPaths.appDir());
    }

    public RemotelyManager(Path applicationDir) {
        this(applicationDir, new DesktopRemotelyConfigManager(applicationDir));
    }

    public RemotelyManager(Path applicationDir, RemotelyConfigManager configManager) {
        this(bootstrap(applicationDir, configManager));
    }

    public static RemotelyManager prepare(Path applicationDir, RemotelyConfigManager configManager) {
        return new RemotelyManager(new Bootstrap(applicationDir, configManager, false));
    }

    private static Bootstrap bootstrap(Path applicationDir, RemotelyConfigManager configManager) {
        Bootstrap bootstrap = new Bootstrap(applicationDir, configManager, true);
        StartupTiming.mark("remotely.config.apply.begin");
        bootstrap.configManager().apply();
        StartupTiming.mark("remotely.config.apply.ready");
        return bootstrap;
    }

    private record Bootstrap(Path applicationDir, RemotelyConfigManager configManager, boolean start) {
        private Bootstrap {
            Objects.requireNonNull(applicationDir, "applicationDir");
            Objects.requireNonNull(configManager, "configManager");
        }
    }

    private RemotelyManager(Bootstrap bootstrap) {
        StartupTiming.mark("remotely.manager.begin");
        Path applicationDir = bootstrap.applicationDir();
        this.configManager = bootstrap.configManager();

        this.instanceManager = InstanceManager.getInstance();
        this.accountManager = null;
        StartupTiming.mark("remotely.backups.begin");
        StartupTiming.mark("remotely.backups.ready");
        try {
            this.cacheManager = new CacheManager(applicationDir);
            this.controller = session(applicationDir);
            this.controller.serverOwners(controllerOwners);
            this.javaManager = controller.java();
            this.backupManager = new ControllerBackupManager(new BackupManager(applicationDir, false), new DesktopControllerBackups(controller, () -> instanceManager, new DesktopControllerBackups.RestoreHost() {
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
            this.optionsPresetManager = new OptionsPresetManager(applicationDir);
            this.playtimeManager = new PlaytimeManager(applicationDir);
            this.resourceListManager = new ResourceListManager(applicationDir);
            this.resourceMetadataManager = new ResourceMetadataManager(applicationDir);
            this.resourceStateManager = new ResourceStateManager();
            this.applicationUpdateManager = new ApplicationUpdateManager(applicationDir, this, "remotely", "remotely-dev");
            this.twinManager = new ServerTwinManager(applicationDir);


            this.resourceProviders = List.of(
                    new ModrinthProvider(),
                    new CurseForgeProvider(),
                    new HangarProvider(),
                    new SpigetProvider()
            );

            this.instanceResourceManager = new InstanceResourceManager(resourceMetadataManager, cacheManager, resourceProviders, resourceStateManager, configManager);
            this.updateManager = new UpdateManager(applicationDir);
            this.contentPacks = new DesktopContentPacks(controller, instanceManager, applicationDir);
            instanceManager.installPackRuntime(new DesktopPackRuntime(controller, applicationDir, instanceManager, javaManager, resourceMetadataManager, resourceProviders, ignored -> contentPacks.packs()), isServerEnvironment());
            init();
            instanceManager.addChangeListener(controllerInstances);
            instanceManager.localServerRetirement(server -> controller.retireLocalServer(server, Instant.now().plus(CONTROLLER_DRAIN)));
            controller.serverAvailabilityChanged(this::controllerProjectionChanged);
            controller.projection().addChangeListener(controllerChanges);
            if (bootstrap.start()) start();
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
            javaInventoryRefresh = javaManager.ensureRuntimes().thenComposeAsync(ignored -> {
                synchronized (this) {
                    if (!controllerConnected() || !owner.equals(controller.javaRoutes().local())) {
                        return CompletableFuture.failedFuture(new IllegalStateException("Java Ownership Changed"));
                    }
                    return javaManager.getRuntimes().isEmpty() ? javaManager.refreshRuntimes() : CompletableFuture.completedFuture(null);
                }
            });
        }
        return javaInventoryRefresh.copy();
    }

    public synchronized boolean controllerConnected() {
        if (servicesClosed || servicesDraining || controllerProfile == null || controllerConnection == null
                || !controllerConnection.isDone() || controllerConnection.isCompletedExceptionally()) return false;
        return controller.profileReady(controllerProfile);
    }

    public CompletableFuture<DesktopControllerSession.TerminalServer> readyLocalServer(Instance instance) {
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
            return controller.readyLocalServer(instanceManager, (ControllerBackupManager) backupManager, instance, binding, Instant.now().plus(CONTROLLER_START))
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
            if (servicesClosed || servicesDraining || controllerRetryPending) return;
            controllerRetryPending = true;
            controllerRetryDelay = controllerRetryDelay == 0 ? 15_000 : Math.min(300_000, controllerRetryDelay * 2);
            delay = controllerRetryDelay;
        }
        CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS).execute(() -> {
            CompletableFuture<Void> connecting;
            synchronized (this) {
                controllerRetryPending = false;
                if (servicesClosed || servicesDraining || controllerStartup == null || !controllerStartup.isCompletedExceptionally()) return;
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

    private synchronized CompletableFuture<Void> connectController(long generation, Instant deadline, int remaining) {
        CompletableFuture<Void> work;
        try {
            requireControllerAttempt(generation);
            if (!Instant.now().isBefore(deadline)) return CompletableFuture.failedFuture(new IllegalStateException("Controller Admission Deadline Expired"));
            if (!controllerConnected()) {
                controllerInventory = null;
                controllerProfile = null;
                long connecting = Profiler.start();
                controllerConnection = controller.start("remotely", getInstancesDir(), Map.of(), ControllerTransfers.remotelyProfile(), deadline)
                        .thenComposeAsync(workspace -> JvmAsyncBridge.toFuture(contentPacks.restoreCreatedServers(workspace, failure ->
                                ReLog.logger(LogTypes.APPLICATION).component(RemotelyManager.class).warn("Could Not Restore Saved Server", failure)))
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
            CompletableFuture<Void> inventory = controllerConnection.thenComposeAsync(ignored -> {
                synchronized (this) {
                    requireControllerAttempt(generation);
                    if (!controllerConnected()) throw new IllegalStateException("The Controller Profile Changed Before Java Inventory");
                    if (controllerInventory == null || controllerInventory.isCompletedExceptionally()) {
                        long detecting = Profiler.start();
                        StartupTiming.mark("remotely.java-runtimes.begin");
                        controllerInventory = javaManager.ensureRuntimes().whenComplete((value, failure) -> {
                            Profiler.end("controller.java.inventory", detecting);
                            StartupTiming.mark(failure == null ? "remotely.java-runtimes.ready" : "remotely.java-runtimes.failed");
                        });
                    }
                    return controllerInventory.copy();
                }
            });
            inventory.whenComplete((ignored, failure) -> {
                if (failure == null) return;
                synchronized (this) {
                    if (servicesClosed || servicesDraining || generation != controllerGeneration) return;
                }
                ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely")).component(RemotelyManager.class).warn("Java Runtime List Could Not Refresh", failure);
            });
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
                    backupManager.start();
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
                controllerInventory = null;
                return connectController(generation, deadline, remaining - 1);
            }
        });
    }

    private CompletableFuture<Void> enrollControllerServers(long generation, Instant deadline) {
        synchronized (this) {
            requireControllerAttempt(generation);
            if (!controllerConnected()) return CompletableFuture.failedFuture(new IllegalStateException("The Controller Profile Changed Before Server Enrollment"));
            if (!Instant.now().isBefore(deadline)) return CompletableFuture.failedFuture(new IllegalStateException("Local Server Enrollment Timed Out"));
        }
        return controller.enrollServers(instanceManager, (ControllerBackupManager) backupManager, deadline).thenComposeAsync(ignored -> {
            synchronized (this) {
                requireControllerAttempt(generation);
                if (!controllerConnected()) return CompletableFuture.failedFuture(new IllegalStateException("The Controller Profile Changed During Server Enrollment"));
                if (controller.serversReady(instanceManager)) return CompletableFuture.completedFuture(null);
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
        if (controllerStartup != null && controllerStartup.isDone()) start();
        for (SshOwner owner : List.copyOf(sshControllers.values())) if (owner.binding().current() && owner.controller().ready()) {
            owner.controller().enrollServers(Instant.now().plus(CONTROLLER_START))
                    .whenComplete((ignored, failure) -> { if (failure != null) controllerFailed(failure); });
        }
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
            for (var entry : Map.copyOf(sshControllers).entrySet()) remoteWork.add(step(drains, "ssh:" + entry.getKey(), () -> entry.getValue().controller().drain()));
            pending.addAll(remoteWork);
            CompletableFuture<Void> local = step(drains, "controller", () -> controller == null ? CompletableFuture.completedFuture(null) : controller.drain(deadline));
            pending.add(local);
            List<CompletableFuture<?>> owners = new ArrayList<>(remoteWork);
            owners.add(local);
            CompletableFuture<Void> admitted = step(drains, "setup", () -> all(owners));
            pending.add(admitted);
            pending.add(step(drains, "backends", () -> admitted.thenCompose(ignored -> drainBackends(deadline))));
            pending.add(step(drains, "packs", () -> admitted.thenCompose(ignored -> instanceManager == null ? CompletableFuture.completedFuture(null) : instanceManager.quiescePacks(deadline))));
            pending.add(step(drains, "backups", () -> admitted.thenCompose(ignored -> backupManager == null ? CompletableFuture.completedFuture(null) : backupManager.quiesce(deadline))));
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
        CompletableFuture<Void> dependencies;
        Map<String, SshOwner> remotes;
        synchronized (this) {
            dependencies = all(List.of(drains.get("setup"), drains.get("backends"), drains.get("packs"), drains.get("backups")));
            remotes = Map.copyOf(sshControllers);
        }
        CompletableFuture<Void> backups = step(closes, "backups", () -> dependencies.thenRun(() -> { if (backupManager != null) backupManager.close(); }));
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
        all(List.of(drained, listener, backups, accountsDrained, accounts, remoteClosed, local)).whenComplete((ignored, failure) -> {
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

    @Override
    public InstanceResourceManager getResourceManager() {
        return instanceResourceManager;
    }

    @Override
    public ResourceStateManager getResourceStateManager() {
        return resourceStateManager;
    }


    @Override
    public UpdateManager getUpdateManager() {
        return updateManager;
    }

    @Override
    public BackupManager getBackupManager() {
        return backupManager;
    }

    @Override
    public CacheManager getCacheManager() {
        return cacheManager;
    }

    @Override
    public ResourceMetadataManager getResourceMetadataManager() {
        return resourceMetadataManager;
    }

    @Override
    public List<IResourceProvider> getResourceProviders() {
        return resourceProviders;
    }

    @Override
    public IResourceProvider getResourceProvider(String name) {
        return resourceProviders.stream().filter(p -> p.getName().equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    @Override
    public AccountManager getAccountManager() {
        return accountManager;
    }

    @Override
    public ResourceListManager getResourceListManager() {
        return resourceListManager;
    }

    @Override
    public OptionsPresetManager getOptionsPresetManager() {
        return optionsPresetManager;
    }

    @Override
    public PlaytimeManager getPlaytimeManager() {
        return playtimeManager;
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
        return twinManager;
    }

    @Override
    public ReStudio getReStudio() {
        return ReStudio.getInstance();
    }

    @Override
    public Path getLauncherJarPath() throws IOException {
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
    public void requireRestoreInstall(ControllerBackupManager.Restore request) { requireRestore(request); ((ControllerBackupManager) backupManager).requireRestoreInstall(request); }
    public void requireRestore(ControllerBackupManager.Restore request) {
        requireServicesOpen();
        if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
        ((ControllerBackupManager) backupManager).requireRestore(request);
    }
    public void restoreFolder(ControllerBackupManager.Restore request, RemotePath root) { ((ControllerBackupManager) backupManager).restoreFolder(request.id(), root.asString()); }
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

    public ContentPacks contentPacks() { return contentPacks.packs(); }
    public DesktopControllerOwners controllerOwners() { return controllerOwners; }
    public synchronized DesktopSshController sshController(RemoteHost host, Consumer<ControllerEnrollment.Progress> progress) {
        requireServicesOpen();
        if (servicesDraining) throw new IllegalStateException("Remotely Services Are Closing");
        SshOwner current = sshControllers.get(host.hostId);
        if (current != null && current.binding().current()) return current.controller();
        if (current != null) current.controller().close();
        SSHManager manager = Objects.requireNonNull(host.getExistingSshManager(), "Connect This SSH Host First");
        SSHManager.ConnectionBinding binding = manager.captureConnection();
        DesktopSshController created = new DesktopSshController(controller, host, instanceManager, (ControllerBackupManager) backupManager, progress);
        if (!binding.current()) { created.close(); throw new IllegalStateException("The SSH Connection Changed"); }
        sshControllers.put(host.hostId, new SshOwner(binding, created));
        return created;
    }
    public synchronized DesktopSshController existingSshController(Instance instance) {
        BackendConfig config = instance.getBackendConfig();
        SshOwner current = config == null || config.credentials == null ? null : sshControllers.get(config.credentials.get("hostId"));
        if (current == null || !current.binding().current() || !current.controller().ready()) throw new IllegalStateException("Connect This SSH Controller First");
        return current.controller();
    }

    private synchronized BackendFeatures sshFeatures(BackendConfig config, Instance instance) {
        if (config == null || config.credentials == null) return BackendFeatures.empty();
        SshOwner current = sshControllers.get(config.credentials.get("hostId"));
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
        CompletableFuture<Void> loading;
        synchronized (allGameVersions) {
            if (catalog == null) {
                catalog = JvmAsyncBridge.toFuture(new ControllerClientLaunches(controller.projection().transport()).catalog(catalogCall(null))).thenAccept(snapshot -> {
                    Map<String, GameVersion> selected = new HashMap<>();
                    for (var value : snapshot.versions()) {
                        GameVersion version = new GameVersion(value.id(), value.type(), value.base(), ModLoader.valueOf(value.loader()), value.loaderVersion(),
                                UserDataPaths.minecraftDir().resolve("versions").resolve(value.id()));
                        version.setReleaseTime(value.releasedAt());
                        selected.put(value.id(), version);
                    }
                    synchronized (allGameVersions) { allGameVersions.clear(); allGameVersions.putAll(selected); }
                });
                catalog.whenComplete((ignored, failure) -> { if (failure != null) synchronized (allGameVersions) { catalog = null; } });
            }
            loading = catalog;
        }
        loading.join();
        synchronized (allGameVersions) { return allGameVersions.values().stream().filter(value -> value.getModLoader() == ModLoader.VANILLA).toList(); }
    }

    @Override public List<ModLoaderVersion> getModLoaderVersions(ModLoader loader, String minecraft) {
        if (loader == null || loader == ModLoader.VANILLA) return List.of();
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
