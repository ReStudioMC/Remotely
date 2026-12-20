package redxax.oxy.remotely;

import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.config.RemotelyConfigManager;
import redxax.oxy.remotely.config.DesktopRemotelyConfigManager;
import redxax.oxy.remotely.data.flow.ReSyncDesktopIdentityProvider;
import redxax.oxy.remotely.packcontent.RemotelyPackContentIntegration;
import redxax.oxy.remotely.servers.ReProxyAutoStartService;
import redxax.oxy.remotely.servers.reproxy.JvmIntegrationCatalog;
import redxax.oxy.remotely.servers.DesktopServerSchedules;
import redxax.oxy.remotely.ui.server.ServerTerminalPlatform;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.Rebase;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.DesktopJvm;
import restudio.rebase.platform.jvm.JvmRebasePlatform;
import restudio.rebase.platform.jvm.DesktopReStudioHost;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.ui.widgets.DesktopTerminalModelProvider;
import restudio.rebase.util.CredentialsManager;
import restudio.rebase.util.Executors;
import restudio.rescreen.Main;
import restudio.rescreen.ReStudioEntry;
import restudio.rescreen.config.Config;
import restudio.rescreen.config.ConfigManager;
import restudio.rescreen.logging.LogConsole;
import restudio.rescreen.logging.LogSettings;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.lang.Translation;
import restudio.rescreen.platform.desktop.DesktopAwt;
import restudio.rescreen.platform.desktop.StartupTiming;
import restudio.rescreen.platform.jvm.JvmProfiler;
import restudio.rescreen.platform.Async;
import restudio.rescreen.debug.Profiler;
import restudio.rescreen.ui.text.TextController;
import restudio.rescreen.ui.core.ScreenManager;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Consumer;

public class RemotelyInit {
    private static volatile Common common;
    private static final String MAC_RELAUNCH_PROPERTY = "remotely.macos.firstThreadReady";
    private static final AtomicBoolean CLIENT_WARMED = new AtomicBoolean();
    private static final Object WINDOW_LOCK = new Object();
    private static volatile CompletableFuture<Common> windowPrewarm;
    private static CompletableFuture<Translation.Prepared> translationPrewarm;

    public static Async<Void> initCommon() {
        return initCommon(RemotelyApplication.APP);
    }

    public static Async<Void> initCommon(RemotelyApplication application) {
        return initCommon(application, null);
    }

    public static Async<Void> initCommon(RemotelyApplication application, LogConsole console) {
        Common current = common;
        if (!isRebaseInitialized() || current != null && !current.prepared) prepareWindow(application, console);
        Async<Void> result = Async.pending();
        JvmIntegrationCatalog.initialize().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (result.isCancelled()) return;
            if (failure != null) {
                result.fail(failure);
                return;
            }
            try {
                initCommonReady(application, console);
                result.complete(null);
            } catch (Throwable error) {
                result.fail(error);
            }
        }));
        return result;
    }

    private static void initCommonReady(RemotelyApplication application, LogConsole console) {
        Common current = common;
        if (isRebaseInitialized() && (current == null || current.prepared)) {
            if (current != null) {
                installCommon();
                startCommon();
            }
            if (Config.applicationDir instanceof Path applicationDirectory) {
                StartupTiming.mark("remotely.identity.begin");
                ReSyncDesktopIdentityProvider.initialize(applicationDirectory);
                StartupTiming.mark("remotely.identity.ready");
            }
            return;
        }

        current = prepareWindow(application, console);
        StartupTiming.mark("remotely.config.apply.begin");
        Config.setConfigManager(current.config);
        StartupTiming.mark("remotely.config.apply.ready");
        prepareCommon(current, null);
        installCommon();
        startCommon();
    }

    public static void prewarmDesktopStartup() {
        ensureTranslationTask();
        JvmIntegrationCatalog.initialize();
        startWindowPrewarm().thenAcceptAsync(RemotelyInit::prewarmCommonTasks, Executors.IO);
    }

    private static CompletableFuture<Common> startWindowPrewarm() {
        CompletableFuture<Common> created;
        synchronized (WINDOW_LOCK) {
            Common current = common;
            if (current != null) return CompletableFuture.completedFuture(current);
            if (windowPrewarm != null && !windowPrewarm.isCompletedExceptionally()) {
                return windowPrewarm;
            }
            created = CompletableFuture.supplyAsync(() -> initializeWindow(RemotelyApplication.APP, null), Executors.IO);
            windowPrewarm = created;
        }
        created.whenComplete((ignored, failure) -> {
            if (failure != null) {
                synchronized (WINDOW_LOCK) {
                    if (windowPrewarm == created) windowPrewarm = null;
                }
            }
        });
        return created;
    }

    private static CompletableFuture<Translation.Prepared> ensureTranslationTask() {
        synchronized (WINDOW_LOCK) {
            if (translationPrewarm == null || translationPrewarm.isCompletedExceptionally()) {
                translationPrewarm = CompletableFuture.supplyAsync(() -> Translation.prepare("/assets/restudio/lang/", "en_us"), Executors.IO);
            }
            return translationPrewarm;
        }
    }

    private static void prewarmCommonTasks(Common current) {
        if (current == null) return;
        synchronized (current) {
            if (current.closed || current.stopping || current.prepared) return;
        }
        ensureIdentityTask(current);
        ensureReStudioTask(current);
        ensureInstancesTask(current).thenRun(() -> ensureManagerTask(current));
    }

    private static CompletableFuture<Void> ensureReStudioTask(Common current) {
        synchronized (current) {
            if (current.stopping || current.closed) return CompletableFuture.failedFuture(new Async.Cancellation());
            if (current.reStudioTask == null || current.reStudioTask.isCompletedExceptionally()) {
                current.reStudioTask = CompletableFuture.runAsync(() -> {
                    DesktopReStudioHost.install();
                    StartupTiming.mark("remotely.restudio.instance.begin");
                    ReStudio studio = ReStudio.getInstance();
                    StartupTiming.mark("remotely.restudio.instance.ready");
                    StartupTiming.mark("remotely.restudio.init.begin");
                    studio.init(current.directory, current.application.reStudioClientId(), action -> deliverProfile(current, action));
                    StartupTiming.mark("remotely.restudio.init.ready");
                }, Executors.IO);
            }
            return current.reStudioTask;
        }
    }

    private static void deliverProfile(Common current, Runnable action) {
        Consumer<Runnable> presenter;
        synchronized (current) {
            presenter = current.profilePresenter;
            if (presenter == null) {
                current.pendingProfile = action;
                return;
            }
        }
        presenter.accept(action);
    }

    private static CompletableFuture<RemotelyManager> ensureManagerTask(Common current) {
        synchronized (current) {
            if (current.stopping || current.closed) return CompletableFuture.failedFuture(new Async.Cancellation());
            if (current.managerTask == null) {
                current.managerTask = CompletableFuture.supplyAsync(() -> prepareManager(current), Executors.IO);
            }
            return current.managerTask;
        }
    }

    private static RemotelyManager prepareManager(Common current) {
        JvmTaskScheduler scheduler = new JvmTaskScheduler();
        current.scheduler = scheduler;
        TaskSchedulers.configure(scheduler);
        RemotelyManager manager = RemotelyManager.prepare(current.directory, current.config, current.application == RemotelyApplication.MOD);
        current.manager = manager;
        return manager;
    }

    private static CompletableFuture<Void> ensureIdentityTask(Common current) {
        synchronized (current) {
            if (current.stopping || current.closed) return CompletableFuture.failedFuture(new Async.Cancellation());
            if (current.identityTask == null || current.identityTask.isCompletedExceptionally()) {
                current.identityTask = CompletableFuture.runAsync(() -> {
                    StartupTiming.mark("remotely.identity.begin");
                    ReSyncDesktopIdentityProvider.initialize(current.directory);
                    StartupTiming.mark("remotely.identity.ready");
                }, Executors.IO);
            }
            return current.identityTask;
        }
    }

    private static CompletableFuture<Void> ensureInstancesTask(Common current) {
        synchronized (current) {
            if (current.stopping || current.closed) return CompletableFuture.failedFuture(new Async.Cancellation());
            if (current.instancesTask == null || current.instancesTask.isCompletedExceptionally()) {
                current.instancesTask = CompletableFuture.runAsync(() -> {
                    CredentialsManager.init(current.directory.toFile());
                    StartupTiming.mark("remotely.instances.begin");
                    InstanceManager.initialize(current.directory, current.config.getInstancesDir());
                    InstanceManager.getInstance().addLegacyInstancesDir(DesktopRemotelyPaths.legacyAppDir());
                    InstanceManager.getInstance().loadInstances();
                    StartupTiming.mark("remotely.instances.ready");
                }, Executors.IO);
            }
            return current.instancesTask;
        }
    }

    public static void prepareDesktopStorage() {
        prepareWindow(RemotelyApplication.APP, null);
        JvmIntegrationCatalog.initialize();
    }

    public static void prepareWindow() {
        Common current = prepareWindow(RemotelyApplication.APP, null);
        StartupTiming.mark("remotely.config.apply.begin");
        Config.setConfigManagerWithoutThemeReload(current.config);
        Config.refreshBackground();
        StartupTiming.mark("remotely.config.apply.ready");
    }

    private static Common prepareWindow(RemotelyApplication application, LogConsole console) {
        DesktopReStudioHost.install();
        Common current = common;
        if (current != null) return current;
        if (application == RemotelyApplication.APP && console == null) {
            CompletableFuture<Common> pending;
            synchronized (WINDOW_LOCK) {
                if (common != null) return common;
                pending = windowPrewarm;
            }
            if (pending != null) return await(pending);
        }
        return initializeWindow(application, console);
    }

    private static Common initializeWindow(RemotelyApplication application, LogConsole console) {
        synchronized (WINDOW_LOCK) {
            Common current = common;
            if (current != null) return current;

            StartupTiming.mark("remotely.bootstrap.begin");
            StartupTiming.mark("remotely.paths.begin");
            long preparing = Profiler.start();
            Path remotelyDir;
            try {
                remotelyDir = application == RemotelyApplication.APP && console == null
                        ? DesktopRemotelyPaths.prepareDesktopApplicationDir()
                        : DesktopRemotelyPaths.initializeApplicationDir();
            } finally { Profiler.end("remotely.storage.prepare", preparing); }
            StartupTiming.mark("remotely.paths.ready");
            Config.applicationDir = remotelyDir;
            JvmProfiler.start(DesktopRemotelyPaths.logsDir(remotelyDir), application == RemotelyApplication.APP ? "Remotely" : "Remotely Mod");
            StartupTiming.mark("remotely.logging.begin");
            LogSettings logSettings = LogSettings.standard(application == RemotelyApplication.APP ? "Remotely" : "Remotely Mod", DesktopRemotelyPaths.logsDir(remotelyDir));
            if (console == null) {
                ReLog.initialize(application == RemotelyApplication.MOD ? logSettings.withoutStandardStreamCapture() : logSettings);
            } else {
                ReLog.initialize(application == RemotelyApplication.MOD ? logSettings.withoutStandardStreamCapture() : logSettings, console);
            }
            StartupTiming.mark("remotely.logging.ready");
            StartupTiming.mark("remotely.config.begin");
            RemotelyConfigManager configManager = loadConfig(remotelyDir);
            current = new Common(application, remotelyDir, configManager);
            common = current;
            Runtime.getRuntime().addShutdownHook(new Thread(RemotelyInit::closeCommon, "Remotely Common Shutdown"));
            StartupTiming.mark("remotely.config.ready");
            return current;
        }
    }

    static RemotelyConfigManager loadConfig(Path directory) {
        if (directory.toAbsolutePath().normalize().equals(DesktopRemotelyPaths.appDir())) {
            await(JvmAsyncBridge.toFuture(DesktopRemotelyPaths.migrateLegacyAppDataAsync()));
        }
        return new DesktopRemotelyConfigManager(directory);
    }

    public static void prepareCommon() {
        prepareCommon(null);
    }

    public static void prepareCommon(Consumer<Runnable> profilePresenter) {
        Common current = Objects.requireNonNull(common, "Window Configuration Is Not Prepared");
        prepareCommon(current, profilePresenter);
    }

    public static void prepareCommon(RemotelyApplication application, LogConsole console) {
        prepareCommon(prepareWindow(application, console), null);
    }

    public static void warmClient() {
        if (!CLIENT_WARMED.compareAndSet(false, true)) return;
        TextController.previousWordPosition("", 0);
        ServerTerminalPlatform.NONE.access();
        DesktopTerminalModelProvider.prepare();
    }

    private static void prepareCommon(Common current, Consumer<Runnable> profilePresenter) {
        synchronized (current) {
            if (current.closed || current.stopping) throw new IllegalStateException("Common Services Are Closed");
            if (current.prepared) return;
            if (current.started) throw new IllegalStateException("Common Preparation Is Already Running");
            current.started = true;
        }
        try {
            prepareOwners(current, profilePresenter);
            synchronized (current) { current.prepared = true; }
        } catch (RuntimeException | Error failure) {
            try {
                closeCommon();
                synchronized (RemotelyInit.class) { if (common == current) common = null; }
                synchronized (WINDOW_LOCK) { if (common == null) windowPrewarm = null; }
            } catch (RuntimeException | Error cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static void prepareOwners(Common current, Consumer<Runnable> profilePresenter) {
        Consumer<Runnable> targetPresenter = profilePresenter != null ? profilePresenter : action -> ScreenManager.getInstance().execute(action);
        Runnable queuedProfile;
        synchronized (current) {
            current.profilePresenter = targetPresenter;
            queuedProfile = current.pendingProfile;
            current.pendingProfile = null;
        }
        CompletableFuture<Translation.Prepared> translationTask = ensureTranslationTask();
        CompletableFuture<Void> identityTask = ensureIdentityTask(current);
        CompletableFuture<Void> reStudioTask = ensureReStudioTask(current);
        await(ensureInstancesTask(current));

        RemotelyManager remotelyManager = current.application == RemotelyApplication.APP ? await(ensureManagerTask(current)) : prepareManager(current);
        Rebase.initialize(remotelyManager);
        StartupTiming.mark("remotely.platform.create.begin");
        Rebase.Platform platform = JvmRebasePlatform.create();
        StartupTiming.mark("remotely.platform.create.ready");
        StartupTiming.mark("remotely.platform.install.begin");
        Rebase.installPlatform(platform);
        StartupTiming.mark("remotely.platform.install.ready");
        if (current.application != RemotelyApplication.APP) {
            StartupTiming.mark("remotely.controller.begin");
            startLocalController(current);
            StartupTiming.mark("remotely.controller.checked");
        }
        await(reStudioTask);
        if (queuedProfile != null) targetPresenter.accept(queuedProfile);
        StartupTiming.mark("remotely.pack-content.begin");
        RemotelyPackContentIntegration.install();
        StartupTiming.mark("remotely.pack-content.ready");
        current.translation = await(translationTask);
        await(identityTask);
        StartupTiming.mark("remotely.bootstrap.ready");
    }

    private static <T> T await(CompletableFuture<T> future) {
        try { return future.join(); }
        catch (CompletionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error error) throw error;
            throw failure;
        }
    }

    public static void installCommon() {
        Common current = Objects.requireNonNull(common, "Common Services Are Not Prepared");
        synchronized (current) {
            if (!current.prepared || current.stopping || current.closed) throw new IllegalStateException("Common Services Are Not Ready");
        }
        Translation.install(current.translation);
    }

    public static void startCommon() {
        Common current = Objects.requireNonNull(common, "Common Services Are Not Prepared");
        synchronized (current) {
            if (!current.prepared || current.stopping || current.closed) throw new IllegalStateException("Common Services Are Not Ready");
        }
        startLocalController(current);
        startDeferredServices(current);
    }

    private static void startDeferredServices(Common current) {
        DesktopServerSchedules schedules;
        synchronized (current) {
            if (current.stopping || current.closed) return;
            if (current.schedules == null) {
                current.schedules = new DesktopServerSchedules(InstanceManager.getInstance());
            }
            schedules = current.schedules;
        }
        StartupTiming.mark("remotely.schedules.begin");
        schedules.start();
        StartupTiming.mark("remotely.schedules.ready");
        JvmAsyncBridge.toFuture(JvmIntegrationCatalog.initialize()).join();
        ReProxyAutoStartService reProxy;
        synchronized (current) {
            if (current.stopping || current.closed) return;
            if (current.reProxy == null) {
                current.reProxy = new ReProxyAutoStartService(InstanceManager.getInstance());
            }
            reProxy = current.reProxy;
        }
        StartupTiming.mark("remotely.reproxy.begin");
        try { reProxy.start(); }
        catch (RuntimeException failure) { ReLog.logger(LogTypes.APPLICATION).component(RemotelyInit.class).warn("ReProxy Auto Start Is Unavailable. Other Features Continue", failure); }
        StartupTiming.mark("remotely.reproxy.ready");
    }

    private static void startLocalController(Common current) {
        if (current.application == RemotelyApplication.APP) current.manager.startOnOpen();
        else current.manager.start();
    }

    public static void retireProxy(Instance instance) {
        Common current = common;
        if (current == null) return;
        synchronized (current) {
            if (current.reProxy != null) current.reProxy.retire(instance);
        }
    }

    public static void closeReProxy() {
        Common current = common;
        if (current == null) return;
        ReProxyAutoStartService reProxy;
        synchronized (current) {
            reProxy = current.reProxy;
        }
        if (reProxy != null) {
            reProxy.close();
            synchronized (current) {
                if (current.reProxy == reProxy) current.reProxy = null;
            }
        }
    }

    public static Async<Void> drainCommon() { return observe(drain(common)); }

    private static CompletableFuture<Void> drain(Common current) {
        if (current == null) return CompletableFuture.completedFuture(null);
        CompletableFuture<Void> result;
        CompletableFuture<Void> schedules;
        CompletableFuture<Void> manager;
        synchronized (current) {
            if (current.closed) return CompletableFuture.completedFuture(null);
            current.stopping = true;
            if (current.draining != null && !current.draining.isCompletedExceptionally()) return current.draining.copy();
            schedules = step(current, current.drains, "schedules", () -> current.schedules == null
                    ? CompletableFuture.completedFuture(null) : current.schedules.drain(Instant.now().plusSeconds(30)));
            CompletableFuture<Void> prepared = CompletableFuture.allOf(settled(current.identityTask), settled(current.reStudioTask), settled(current.instancesTask), settled(current.managerTask));
            manager = step(current, current.drains, "manager", () -> prepared.thenCompose(ignored -> current.manager == null
                    ? CompletableFuture.completedFuture(null) : current.manager.drain()));
            result = new CompletableFuture<>();
            current.draining = result;
        }
        RemotelyManager.all(List.of(schedules, manager)).whenComplete((ignored, failure) -> RemotelyManager.finish(result, failure));
        return result.copy();
    }

    private static CompletableFuture<Void> settled(CompletableFuture<?> task) {
        return task == null ? CompletableFuture.completedFuture(null) : task.handle((value, failure) -> null);
    }

    public static void closeCommon() { closeCommonAsync().join(); }

    public static CompletableFuture<Void> closeCommonAsync() {
        Common current = common;
        CompletableFuture<Common> pending = windowPrewarm;
        if (current == null && pending != null) return pending.handle((loaded, failure) -> loaded).thenCompose(RemotelyInit::closeCommonAsync);
        return closeCommonAsync(current);
    }

    private static CompletableFuture<Void> closeCommonAsync(Common current) {
        if (current == null) return CompletableFuture.completedFuture(null);
        CompletableFuture<Void> attempt;
        synchronized (current) {
            current.stopping = true;
            current.prepared = false;
            if (current.closed) return CompletableFuture.completedFuture(null);
            if (current.closing != null && !current.closing.isCompletedExceptionally()) return current.closing.copy();
            attempt = new CompletableFuture<>();
            current.closing = attempt;
        }
        CompletableFuture<Void> drained = drain(current);
        CompletableFuture<Void> proxy = step(current, current.closes, "proxy", () -> drained.thenRunAsync(RemotelyInit::closeReProxy));
        CompletableFuture<Void> schedules = step(current, current.closes, "schedules", () -> drained.thenCompose(ignored -> current.schedules == null
                ? CompletableFuture.completedFuture(null) : current.schedules.closeAsync()));
        CompletableFuture<Void> manager = step(current, current.closes, "manager", () -> RemotelyManager.all(List.of(proxy, schedules)).thenCompose(ignored -> current.manager == null
                ? CompletableFuture.completedFuture(null) : current.manager.closeAsync()));
        CompletableFuture<Void> scheduler = step(current, current.closes, "scheduler", () -> RemotelyManager.all(List.of(proxy, schedules, manager)).thenRun(() -> {
            if (current.scheduler != null) {
                current.scheduler.close();
                TaskSchedulers.clearIfCurrent(current.scheduler);
            }
        }));
        CompletableFuture<Void> release = step(current, current.closes, "authority", () -> RemotelyManager.all(List.of(scheduler, manager)).thenRun(() -> {
            if (current.manager != null) Rebase.release(current.manager);
        }));
        CompletableFuture<Void> profiler = step(current, current.closes, "profiler", () -> RemotelyManager.all(List.of(scheduler, release)).thenRun(JvmProfiler::close));
        CompletableFuture<Void> closed = RemotelyManager.all(List.of(proxy, schedules, manager, scheduler, release, profiler));
        closed.whenComplete((ignored, failure) -> {
            if (failure == null) {
                synchronized (current) {
                    current.closed = true;
                    current.schedules = null;
                    current.manager = null;
                    current.scheduler = null;
                    current.translation = null;
                    current.identityTask = null;
                    current.reStudioTask = null;
                    current.instancesTask = null;
                    current.managerTask = null;
                    current.profilePresenter = null;
                    current.pendingProfile = null;
                }
                synchronized (WINDOW_LOCK) {
                    if (common == current) windowPrewarm = null;
                }
            }
        });
        RemotelyManager.all(List.of(drained, closed)).whenComplete((ignored, failure) -> RemotelyManager.finish(attempt, failure));
        return attempt.copy();
    }

    private static CompletableFuture<Void> step(Common current, Map<String, CompletableFuture<Void>> steps, String id, Supplier<CompletableFuture<?>> action) {
        CompletableFuture<Void> result;
        synchronized (current) {
            CompletableFuture<Void> prior = steps.get(id);
            if (prior != null && !prior.isCompletedExceptionally()) return prior.copy();
            result = new CompletableFuture<>();
            steps.put(id, result);
        }
        try {
            CompletableFuture.supplyAsync(action).thenCompose(work -> work).whenComplete((ignored, failure) -> RemotelyManager.finish(result, failure));
        } catch (Throwable failure) { result.completeExceptionally(failure); }
        return result.copy();
    }

    private static <T> Async<T> observe(CompletableFuture<T> operation) {
        Async<T> result = Async.pending();
        operation.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    private static final class Common {
        private final RemotelyApplication application;
        private final Path directory;
        private final RemotelyConfigManager config;
        private volatile DesktopServerSchedules schedules;
        private volatile ReProxyAutoStartService reProxy;
        private volatile RemotelyManager manager;
        private volatile JvmTaskScheduler scheduler;
        private volatile Translation.Prepared translation;
        private volatile boolean prepared;
        private boolean started;
        private boolean stopping;
        private boolean closed;
        private CompletableFuture<Void> identityTask;
        private CompletableFuture<Void> reStudioTask;
        private CompletableFuture<Void> instancesTask;
        private CompletableFuture<RemotelyManager> managerTask;
        private Consumer<Runnable> profilePresenter;
        private Runnable pendingProfile;
        private CompletableFuture<Void> draining;
        private CompletableFuture<Void> closing;
        private final Map<String, CompletableFuture<Void>> drains = new ConcurrentHashMap<>();
        private final Map<String, CompletableFuture<Void>> closes = new ConcurrentHashMap<>();

        private Common(RemotelyApplication application, Path directory, RemotelyConfigManager config) {
            this.application = application;
            this.directory = directory;
            this.config = config;
        }
    }

    private static boolean isRebaseInitialized() {
        try {
            Rebase.get();
            return true;
        } catch (IllegalStateException ignored) {
            return false;
        }
    }

    public static Async<Void> initClient(ApplicationHost host) {
        RemotelyComposition.Builder builder = DesktopRemotelyComposition.create(host);
        StartupTiming.mark("remotely.composition.build.begin");
        RemotelyComposition composition = builder.build();
        StartupTiming.mark("remotely.composition.build.ready");
        StartupTiming.mark("remotely.session.start.begin");
        return startSession(composition).thenApply(session -> {
            StartupTiming.mark("remotely.session.start.ready");
            return null;
        });
    }

    public static Async<RemotelySession> startSession(RemotelyComposition composition) {
        return startSession(composition, null);
    }

    public static Async<RemotelySession> startSession(RemotelyComposition composition, LogConsole console) {
        Objects.requireNonNull(composition, "composition");
        Async<Void> ready = composition.capabilities().has(RemotelyComposition.Capability.REBASE_BOOTSTRAP)
                ? initCommon(composition.application(), console) : integrationCatalogReady();
        if (composition.capabilities().has(RemotelyComposition.Capability.STORAGE_MIGRATION)) {
            ready = ready.thenCompose(ignored -> DesktopRemotelyPaths.migrateLegacyAppDataAsync());
        }
        return ready.thenApply(ignored -> {
            RemotelySession session = new RemotelySession(composition);
            session.initialize();
            return session;
        });
    }

    private static Async<Void> integrationCatalogReady() {
        Async<Void> result = Async.pending();
        JvmIntegrationCatalog.initialize().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (result.isCancelled()) return;
            if (failure == null) result.complete(null);
            else result.fail(failure);
        }));
        return result;
    }

    public static void launchDesktop(String[] args, Consumer<Runnable> presented, Consumer<Boolean> closed) {
        ReStudioEntry.observeDesktop(presented, closed);
        main(args);
    }

    public static void main(String[] args) {
        StartupTiming.mark("remotely.main.entry");
        if (!DesktopJvm.prepare(RemotelyInit.class, args, MAC_RELAUNCH_PROPERTY)) return;
        DesktopAwt.initialize();
        StartupTiming.mark("remotely.awt.ready");
        ReStudioEntry.prepareDesktop();
        prewarmDesktopStartup();
        Main.setEntryClass(RemotelyEntry.class);
        Config.setConfigManagerWithoutThemeReload(new ConfigManager(null));
        StartupTiming.mark("remotely.platform.launch");
        Main.launch(args, Path.of(System.getProperty("user.home"), ".restudio", "rescreen", "remotely", "logs"));
    }
}
