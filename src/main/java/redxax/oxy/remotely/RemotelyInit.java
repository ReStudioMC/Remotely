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
import restudio.rebase.platform.jvm.JvmRebasePlatform;
import restudio.rebase.platform.jvm.DesktopReStudioHost;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.ui.widgets.DesktopTerminalModelProvider;
import restudio.rebase.util.CredentialsManager;
import restudio.rescreen.Main;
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
import restudio.rescreen.platform.jvm.JvmClassWarmup;
import restudio.rescreen.platform.Async;
import restudio.rescreen.debug.Profiler;
import restudio.rescreen.ui.text.TextController;
import restudio.rescreen.ui.core.ScreenManager;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.function.Consumer;

public class RemotelyInit {
    private static volatile Common common;
    private static final String MAC_RELAUNCH_PROPERTY = "remotely.macos.firstThreadReady";
    private static final AtomicBoolean CLIENT_WARMED = new AtomicBoolean();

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

    public static void prepareDesktopStorage() {
        prepareWindow(RemotelyApplication.APP, null);
        JvmIntegrationCatalog.initialize();
    }

    public static void prepareWindow() {
        Common current = prepareWindow(RemotelyApplication.APP, null);
        current.config.deferPanorama();
        StartupTiming.mark("remotely.config.apply.begin");
        Config.setConfigManagerWithoutThemeReload(current.config);
        StartupTiming.mark("remotely.config.apply.ready");
    }

    private static Common prepareWindow(RemotelyApplication application, LogConsole console) {
        DesktopReStudioHost.install();
        Common current = common;
        if (current != null) return current;

        StartupTiming.mark("remotely.bootstrap.begin");
        StartupTiming.mark("remotely.paths.begin");
        long preparing = Profiler.start();
        Path remotelyDir;
        try { remotelyDir = DesktopRemotelyPaths.initializeApplicationDir(); }
        finally { Profiler.end("remotely.storage.prepare", preparing); }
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
        RemotelyConfigManager configManager = new DesktopRemotelyConfigManager(remotelyDir);
        current = new Common(application, remotelyDir, configManager);
        common = current;
        Runtime.getRuntime().addShutdownHook(new Thread(RemotelyInit::closeCommon, "Remotely Common Shutdown"));
        StartupTiming.mark("remotely.config.ready");
        return current;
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
        JvmClassWarmup.prepare(RemotelyInit.class, "redxax.oxy.remotely.agent", "redxax.oxy.remotely.ui.server");
        JvmClassWarmup.prepare(DesktopTerminalModelProvider.class, "restudio.rebase.ui.widgets", "restudio.rebase.ui.screens.editor.completion.ui");
        JvmClassWarmup.prepare(ScreenManager.class, "restudio.rescreen.ui.widgets", "restudio.rescreen.ui.rescreen");
        DesktopTerminalModelProvider.prepare();
    }

    private static void prepareCommon(Common current, Consumer<Runnable> profilePresenter) {
        synchronized (current) {
            if (current.closed || current.stopping) throw new IllegalStateException("Common Services Are Closed");
            if (current.prepared) return;
            if (current.started) throw new IllegalStateException("Common Preparation Is Already Running");
            current.started = true;
        }
        Deque<Runnable> acquired = new ArrayDeque<>();
        try {
            prepareOwners(current, profilePresenter, acquired);
            synchronized (current) { current.prepared = true; }
        } catch (RuntimeException | Error failure) {
            try {
                closeCommon();
                synchronized (RemotelyInit.class) { if (common == current) common = null; }
            } catch (RuntimeException | Error cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private static void prepareOwners(Common current, Consumer<Runnable> profilePresenter, Deque<Runnable> acquired) {
        JvmIntegrationCatalog.initialize().join();
        current.translation = Translation.prepare("/assets/restudio/lang/", "en_us");
        acquired.push(() -> { synchronized (current) { current.translation = null; } });
        Path remotelyDir = current.directory;
        RemotelyConfigManager configManager = current.config;
        CredentialsManager.init(remotelyDir.toFile());
        StartupTiming.mark("remotely.instances.begin");
        InstanceManager.initialize(remotelyDir, configManager.getInstancesDir());
        InstanceManager.getInstance().addLegacyInstancesDir(DesktopRemotelyPaths.legacyAppDir());
        InstanceManager.getInstance().loadInstances();
        StartupTiming.mark("remotely.instances.ready");

        JvmTaskScheduler scheduler = new JvmTaskScheduler();
        current.scheduler = scheduler;
        TaskSchedulers.configure(scheduler);
        acquired.push(() -> { TaskSchedulers.clearIfCurrent(scheduler); scheduler.close(); synchronized (current) { if (current.scheduler == scheduler) current.scheduler = null; } });
        RemotelyManager remotelyManager = RemotelyManager.prepare(remotelyDir, configManager);
        current.manager = remotelyManager;
        acquired.push(() -> { remotelyManager.close(); synchronized (current) { if (current.manager == remotelyManager) current.manager = null; } });
        Rebase.initialize(remotelyManager);
        acquired.push(() -> Rebase.release(remotelyManager));
        StartupTiming.mark("remotely.platform.create.begin");
        Rebase.Platform platform = JvmRebasePlatform.create();
        StartupTiming.mark("remotely.platform.create.ready");
        StartupTiming.mark("remotely.platform.install.begin");
        Rebase.installPlatform(platform);
        StartupTiming.mark("remotely.platform.install.ready");
        StartupTiming.mark("remotely.controller.begin");
        remotelyManager.start();
        StartupTiming.mark("remotely.controller.requested");
        StartupTiming.mark("remotely.schedules.begin");
        DesktopServerSchedules schedules = new DesktopServerSchedules(InstanceManager.getInstance());
        current.schedules = schedules;
        acquired.push(() -> { schedules.close(); synchronized (current) { if (current.schedules == schedules) current.schedules = null; } });
        schedules.start();
        StartupTiming.mark("remotely.schedules.ready");
        StartupTiming.mark("remotely.restudio.instance.begin");
        ReStudio studio = ReStudio.getInstance();
        StartupTiming.mark("remotely.restudio.instance.ready");
        StartupTiming.mark("remotely.restudio.init.begin");
        if (profilePresenter == null) {
            studio.init(remotelyDir, current.application.reStudioClientId());
        } else {
            studio.init(remotelyDir, current.application.reStudioClientId(), profilePresenter);
        }
        StartupTiming.mark("remotely.restudio.init.ready");
        StartupTiming.mark("remotely.identity.begin");
        ReSyncDesktopIdentityProvider.initialize(remotelyDir);
        StartupTiming.mark("remotely.identity.ready");
        StartupTiming.mark("remotely.reproxy.begin");
        ReProxyAutoStartService reProxy = new ReProxyAutoStartService(InstanceManager.getInstance());
        current.reProxy = reProxy;
        acquired.push(RemotelyInit::closeReProxy);
        try { reProxy.start(); }
        catch (RuntimeException failure) { ReLog.logger(LogTypes.APPLICATION).component(RemotelyInit.class).warn("ReProxy Auto Start Is Unavailable. Other Features Continue", failure); }
        StartupTiming.mark("remotely.reproxy.ready");
        StartupTiming.mark("remotely.pack-content.begin");
        RemotelyPackContentIntegration.install();
        StartupTiming.mark("remotely.pack-content.ready");
        StartupTiming.mark("remotely.bootstrap.ready");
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
        current.manager.start();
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
            manager = step(current, current.drains, "manager", () -> current.manager == null
                    ? CompletableFuture.completedFuture(null) : current.manager.drain());
            result = new CompletableFuture<>();
            current.draining = result;
        }
        RemotelyManager.all(List.of(schedules, manager)).whenComplete((ignored, failure) -> RemotelyManager.finish(result, failure));
        return result.copy();
    }

    public static void closeCommon() { closeCommonAsync().join(); }

    public static CompletableFuture<Void> closeCommonAsync() {
        Common current = common;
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
        CompletableFuture<Void> proxy = step(current, current.closes, "proxy", () -> CompletableFuture.runAsync(RemotelyInit::closeReProxy));
        CompletableFuture<Void> schedules = step(current, current.closes, "schedules", () -> current.drains.get("manager").thenCompose(ignored -> current.schedules == null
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
            if (failure == null) synchronized (current) {
                current.closed = true;
                current.schedules = null;
                current.manager = null;
                current.scheduler = null;
                current.translation = null;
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

    private static Throwable close(Throwable failure, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | Error error) {
            if (failure == null) return error;
            failure.addSuppressed(error);
        }
        return failure;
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
        return ready.thenApply(ignored -> {
            RemotelySession session = new RemotelySession(composition);
            session.initialize();
            if (composition.capabilities().has(RemotelyComposition.Capability.STORAGE_MIGRATION)) {
                DesktopRemotelyPaths.migrateLegacyAppDataAsync();
            }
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

    public static void main(String[] args) {
        StartupTiming.mark("remotely.main.entry");
        if (!ensureMacFirstThread(args)) {
            return;
        }
        DesktopAwt.initialize();
        StartupTiming.mark("remotely.awt.ready");
        Main.setEntryClass(RemotelyEntry.class);
        Config.setConfigManagerWithoutThemeReload(new ConfigManager(null));
        StartupTiming.mark("remotely.platform.launch");
        Main.main(args);
    }

    private static boolean ensureMacFirstThread(String[] args) {
        if (!isMacOs() || Boolean.getBoolean(MAC_RELAUNCH_PROPERTY) || hasStartOnFirstThreadArg()) {
            return true;
        }

        List<String> command = new ArrayList<>();
        command.add(getJavaBinaryPath());
        command.add("-XstartOnFirstThread");
        command.add("-D" + MAC_RELAUNCH_PROPERTY + "=true");

        RuntimeMXBean runtimeMXBean = ManagementFactory.getRuntimeMXBean();
        for (String jvmArg : runtimeMXBean.getInputArguments()) {
            if (!"-XstartOnFirstThread".equals(jvmArg) && !jvmArg.startsWith("-D" + MAC_RELAUNCH_PROPERTY + "=")) {
                command.add(jvmArg);
            }
        }

        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(RemotelyInit.class.getName());
        command.addAll(List.of(args));

        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.inheritIO();

        try {
            Process process = processBuilder.start();
            int exitCode = process.waitFor();
            System.exit(exitCode);
            return false;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("Failed to relaunch with -XstartOnFirstThread", e);
        }
    }

    private static String getJavaBinaryPath() {
        String executableName = isWindows() ? "java.exe" : "java";
        String currentCommand = ProcessHandle.current().info().command().orElse(null);
        if (currentCommand != null && !currentCommand.isBlank()) {
            Path current = Path.of(currentCommand).toAbsolutePath().normalize();
            if (Files.isRegularFile(current) && current.getFileName().toString().equalsIgnoreCase(executableName)) {
                return current.toString();
            }
        }
        Path javaHomeExecutable = Path.of(System.getProperty("java.home"), "bin", executableName);
        if (Files.isRegularFile(javaHomeExecutable)) {
            return javaHomeExecutable.toAbsolutePath().normalize().toString();
        }
        throw new IllegalStateException("Current Java Launcher Is Unavailable");
    }

    private static boolean hasStartOnFirstThreadArg() {
        return ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-XstartOnFirstThread");
    }

    private static boolean isMacOs() {
        return System.getProperty("os.name", "").toLowerCase().contains("mac");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }
}
