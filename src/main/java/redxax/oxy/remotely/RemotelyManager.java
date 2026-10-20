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
import restudio.rebase.content.app.DesktopPackRuntime;
import restudio.rebase.content.app.DesktopContentPacks;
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
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import restudio.rebase.backend.BackendFactory;
import restudio.rebase.backend.BackendConfig;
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
    private final DesktopControllerOwners controllerOwners = new DesktopControllerOwners();
    private record SshOwner(SSHManager.ConnectionBinding binding, DesktopSshController controller) { }
    private final Map<String, SshOwner> sshControllers = new HashMap<>();
    private final Runnable controllerInstances = this::enrollLocalServers;
    private volatile boolean controllerStarted;
    private CompletableFuture<Void> controllerStartup;
    private CompletableFuture<Void> controllerConnection;
    private boolean servicesClosed;
    private boolean servicesDraining;
    private CompletableFuture<Void> drainingServices;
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
            this.backupManager = new ControllerBackupManager(new BackupManager(applicationDir, false), new DesktopControllerBackups(controller, () -> instanceManager));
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
            DesktopContentPacks content = new DesktopContentPacks(controller, instanceManager, applicationDir);
            instanceManager.installPackRuntime(new DesktopPackRuntime(controller, applicationDir, instanceManager, javaManager, resourceMetadataManager, resourceProviders, ignored -> content.packs()), isServerEnvironment());
            init();
            instanceManager.addChangeListener(controllerInstances);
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
            if (controllerStartup == null) controllerStartup = startController();
            connecting = controllerConnection;
        }
        long started = Profiler.start();
        try { connecting.join(); }
        finally { Profiler.end("remotely.controller.wait", started); }
    }

    private CompletableFuture<Void> startController() {
        StartupTiming.mark("remotely.java-runtimes.begin");
        CompletableFuture<Void> starting;
        try {
            long connecting = Profiler.start();
            controllerConnection = controller.start("remotely", getInstancesDir(), Map.of(), ControllerTransfers.remotelyProfile(), Instant.now().plus(CONTROLLER_START))
                    .thenApply(ignored -> (Void) null).whenComplete((ignored, failure) -> Profiler.end("controller.profile.enroll", connecting));
            CompletableFuture<Void> inventory = controllerConnection.thenCompose(ignored -> {
                synchronized (this) {
                    requireServicesOpen();
                    if (servicesDraining) return CompletableFuture.completedFuture(null);
                    long detecting = Profiler.start();
                    return javaManager.ensureRuntimes().whenComplete((result, failure) -> Profiler.end("controller.java.inventory", detecting));
                }
            });
            CompletableFuture<Void> enrollment = controllerConnection.thenCompose(ignored -> {
                synchronized (this) {
                    requireServicesOpen();
                    if (servicesDraining) return CompletableFuture.completedFuture(null);
                    controllerStarted = true;
                    long enrolling = Profiler.start();
                    return controller.enrollServers(instanceManager, (ControllerBackupManager) backupManager, Instant.now().plus(CONTROLLER_START))
                            .whenComplete((result, failure) -> Profiler.end("controller.servers.enroll", enrolling));
                }
            }).handle((ignored, failure) -> {
                synchronized (this) {
                    if (!servicesClosed && !servicesDraining && controllerStarted) backupManager.start();
                }
                if (failure != null) throw failure instanceof CompletionException wrapped ? wrapped : new CompletionException(failure);
                return (Void) null;
            });
            starting = CompletableFuture.allOf(enrollment, inventory);
        } catch (RuntimeException failure) {
            starting = CompletableFuture.failedFuture(failure);
            controllerConnection = starting;
        }
        StartupTiming.mark("remotely.java-runtimes.requested");
        return starting.whenComplete((ignored, failure) -> { if (failure != null) controllerFailed(failure); });
    }

    private void requireServicesOpen() {
        if (servicesClosed) throw new IllegalStateException("Remotely Services Are Closed");
    }

    private synchronized void enrollLocalServers() {
        if (servicesClosed || servicesDraining) return;
        if (controllerStarted) controller.enrollServers(instanceManager, (ControllerBackupManager) backupManager, Instant.now().plus(CONTROLLER_START))
                .whenComplete((ignored, failure) -> { if (failure != null) controllerFailed(failure); });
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
        CompletableFuture<Void> starting;
        List<CompletableFuture<Void>> remotes = new ArrayList<>();
        Instant deadline = Instant.now().plus(CONTROLLER_DRAIN);
        synchronized (this) {
            if (servicesClosed) return CompletableFuture.completedFuture(null);
            if (drainingServices != null && !drainingServices.isCompletedExceptionally()) {
                return drainingServices.copy().orTimeout(CONTROLLER_DRAIN.toMillis(), TimeUnit.MILLISECONDS);
            }
            servicesDraining = true;
            controllerStarted = false;
            result = new CompletableFuture<>();
            drainingServices = result;
            starting = controllerConnection == null ? CompletableFuture.completedFuture(null) : controllerConnection;
            sshControllers.values().forEach(owner -> remotes.add(owner.controller().drain()));
        }
        CompletableFuture<Throwable> settling = starting.<Throwable>handle((ignored, failure) -> null);
        for (CompletableFuture<Void> remote : remotes) settling = settle(settling, () -> remote);
        if (controller != null) settling = settle(settling, () -> controller.drain(deadline));
        if (instanceManager != null) settling = settle(settling, () -> drainBackends(deadline));
        if (instanceManager != null) settling = settle(settling, () -> instanceManager.quiescePacks(deadline));
        if (backupManager != null) settling = settle(settling, () -> backupManager.quiesce(deadline));
        settling.whenComplete((failure, unexpected) -> {
            if (unexpected != null) result.completeExceptionally(unexpected);
            else if (failure != null) result.completeExceptionally(failure);
            else result.complete(null);
        });
        return result.copy().orTimeout(CONTROLLER_DRAIN.toMillis(), TimeUnit.MILLISECONDS);
    }

    private CompletableFuture<Void> drainBackends(Instant deadline) {
        CompletableFuture<Throwable> settling = CompletableFuture.completedFuture(null);
        for (Instance instance : instanceManager.getAllInstances()) {
            settling = settle(settling, () -> {
                ServerBackend backend = instance.currentBackend();
                if (!(backend instanceof LocalBackend) && !(backend instanceof SshBackend)) return CompletableFuture.completedFuture(null);
                CompletableFuture<Throwable> pending = CompletableFuture.completedFuture(null);
                ServerScheduleFeature schedules = backend.getFeature(ServerScheduleFeature.class).orElse(null);
                if (schedules instanceof ServerScheduleEngine engine) pending = settle(pending, () -> engine.quiesce(deadline));
                if (backend instanceof LocalBackend local) pending = settle(pending, () -> local.quiesceController(deadline));
                else if (backend instanceof SshBackend ssh) pending = settle(pending, () -> ssh.quiesceOriginalTrash(deadline));
                return pending.thenAccept(failure -> {
                    if (failure != null) throw failure instanceof CompletionException wrapped ? wrapped : new CompletionException(failure);
                });
            });
        }
        return settling.thenAccept(failure -> {
            if (failure != null) throw failure instanceof CompletionException wrapped ? wrapped : new CompletionException(failure);
        });
    }

    private static CompletableFuture<Throwable> settle(CompletableFuture<Throwable> previous, Supplier<CompletableFuture<?>> work) {
        return previous.thenCompose(original -> {
            CompletableFuture<?> pending;
            try { pending = work.get(); }
            catch (RuntimeException failure) { pending = CompletableFuture.failedFuture(failure); }
            return pending.handle((ignored, failure) -> {
                if (original == null) return failure;
                if (failure == null || failure == original) return original;
                CompletionException combined = new CompletionException(original);
                combined.addSuppressed(failure);
                return combined;
            });
        });
    }

    private void closeServices() {
        drain().join();
        synchronized (this) {
            servicesClosed = true;
            controllerStarted = false;
        }
        instanceManager.removeChangeListener(controllerInstances);
        try {
            backupManager.close();
        } finally {
            try {
                if (accountManager != null) accountManager.shutdown();
            } finally {
                closeController();
            }
        }
    }

    private void closeController() {
        if (controller == null) return;
        synchronized (this) {
            sshControllers.values().forEach(owner -> owner.controller().close());
            sshControllers.clear();
        }
        controller.close();
    }

    private void init() {
        BackendFactory.register("LOCAL", (cfg, inst) -> new LocalBackend(cfg != null ? cfg : new BackendConfig("LOCAL", new HashMap<>()), inst, controller.features(inst)));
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

    public DesktopControllerSession controller() { return controller; }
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
        if (!current.binding().current()) throw new IllegalStateException("Reconnect The Registered SSH Controller Before Opening This Server");
        return current.controller().features(instance);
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
