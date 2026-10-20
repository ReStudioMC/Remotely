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
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.util.CredentialsManager;
import restudio.rescreen.Main;
import restudio.rescreen.config.Config;
import restudio.rescreen.config.ConfigManager;
import restudio.rescreen.logging.LogConsole;
import restudio.rescreen.logging.LogSettings;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.lang.Translation;
import restudio.rescreen.platform.desktop.DesktopAwt;
import restudio.rescreen.platform.desktop.StartupTiming;
import restudio.rescreen.platform.jvm.JvmProfiler;
import restudio.rescreen.platform.RecoveryFailure;
import restudio.rescreen.platform.Async;
import restudio.rescreen.debug.Profiler;
import restudio.rescreen.ui.text.TextController;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.RuntimeMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

public class RemotelyInit {
    private static volatile Common common;
    private static final String MAC_RELAUNCH_PROPERTY = "remotely.macos.firstThreadReady";

    public static void initCommon() {
        initCommon(RemotelyApplication.APP);
    }

    public static void initCommon(RemotelyApplication application) {
        initCommon(application, null);
    }

    public static void initCommon(RemotelyApplication application, LogConsole console) {
        Common current = common;
        if (isRebaseInitialized() && (current == null || current.prepared)) {
            JvmIntegrationCatalog.initialize();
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
    }

    public static void prepareWindow() {
        Common current = prepareWindow(RemotelyApplication.APP, null);
        current.config.deferPanorama();
        StartupTiming.mark("remotely.config.apply.begin");
        Config.setConfigManagerWithoutThemeReload(current.config);
        StartupTiming.mark("remotely.config.apply.ready");
    }

    private static Common prepareWindow(RemotelyApplication application, LogConsole console) {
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
        TextController.previousWordPosition("", 0);
        ServerTerminalPlatform.NONE.access();
    }

    private static void prepareCommon(Common current, Consumer<Runnable> profilePresenter) {
        synchronized (current) {
            if (current.closed || current.stopping) throw new IllegalStateException("Common Services Are Closed");
            if (current.prepared) return;
            if (current.started) throw new IllegalStateException("Common Preparation Has Already Started");
            current.started = true;
        }
        JvmIntegrationCatalog.initialize();
        current.translation = Translation.prepare("/assets/restudio/lang/", "en_us");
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
        RemotelyManager remotelyManager = RemotelyManager.prepare(remotelyDir, configManager);
        current.manager = remotelyManager;
        Rebase.initialize(remotelyManager);
        StartupTiming.mark("remotely.platform.create.begin");
        Rebase.Platform platform = JvmRebasePlatform.create();
        StartupTiming.mark("remotely.platform.create.ready");
        StartupTiming.mark("remotely.platform.install.begin");
        Rebase.installPlatform(platform);
        StartupTiming.mark("remotely.platform.install.ready");
        StartupTiming.mark("remotely.controller.begin");
        try { remotelyManager.start(); }
        catch (RuntimeException failure) {
            Throwable detail = failure;
            while (detail.getCause() != null && detail.getCause() != detail) detail = detail.getCause();
            throw new RecoveryFailure("Could Not Connect Controller: " + detail.getMessage(), failure);
        }
        StartupTiming.mark("remotely.controller.ready");
        StartupTiming.mark("remotely.schedules.begin");
        DesktopServerSchedules schedules = new DesktopServerSchedules(InstanceManager.getInstance());
        current.schedules = schedules;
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
        reProxy.start();
        StartupTiming.mark("remotely.reproxy.ready");
        StartupTiming.mark("remotely.pack-content.begin");
        RemotelyPackContentIntegration.install();
        StartupTiming.mark("remotely.pack-content.ready");
        current.prepared = true;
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

    public static Async<Void> drainCommon() {
        Common current = common;
        if (current == null) return Async.completed(null);
        RemotelyManager manager;
        DesktopServerSchedules schedules;
        synchronized (current) {
            if (current.closed) return Async.completed(null);
            current.stopping = true;
            manager = current.manager;
            schedules = current.schedules;
        }
        Async<Void> stopped = schedules == null ? Async.completed(null)
                : JvmAsyncBridge.fromFuture(schedules.drain(Instant.now().plusSeconds(30)));
        return stopped.thenCompose(ignored -> manager == null ? Async.completed(null) : JvmAsyncBridge.fromFuture(manager.drain()));
    }

    public static void closeCommon() {
        Common current = common;
        if (current == null) return;
        JvmAsyncBridge.toFuture(drainCommon()).join();
        DesktopServerSchedules schedules;
        RemotelyManager manager;
        JvmTaskScheduler scheduler;
        synchronized (current) {
            if (current.closed) return;
            current.stopping = true;
            current.prepared = false;
            schedules = current.schedules;
            manager = current.manager;
            scheduler = current.scheduler;
        }
        Throwable failure = close(null, RemotelyInit::closeReProxy);
        if (schedules != null) failure = close(failure, schedules::close);
        if (manager != null) failure = close(failure, manager::close);
        if (scheduler != null) failure = close(failure, () -> { TaskSchedulers.clearIfCurrent(scheduler); scheduler.close(); });
        failure = close(failure, JvmProfiler::close);
        if (failure instanceof RuntimeException error) throw error;
        if (failure instanceof Error error) throw error;
        synchronized (current) {
            current.closed = true;
            current.schedules = null;
            current.manager = null;
            current.scheduler = null;
            current.translation = null;
        }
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

    public static void initClient(ApplicationHost host) {
        RemotelyComposition.Builder builder = DesktopRemotelyComposition.create(host);
        StartupTiming.mark("remotely.composition.build.begin");
        RemotelyComposition composition = builder.build();
        StartupTiming.mark("remotely.composition.build.ready");
        StartupTiming.mark("remotely.session.start.begin");
        startSession(composition);
        StartupTiming.mark("remotely.session.start.ready");
    }

    public static RemotelySession startSession(RemotelyComposition composition) {
        return startSession(composition, null);
    }

    public static RemotelySession startSession(RemotelyComposition composition, LogConsole console) {
        Objects.requireNonNull(composition, "composition");
        if (composition.capabilities().has(RemotelyComposition.Capability.REBASE_BOOTSTRAP)) {
            initCommon(composition.application(), console);
        }
        RemotelySession session = new RemotelySession(composition);
        session.initialize();
        if (composition.capabilities().has(RemotelyComposition.Capability.STORAGE_MIGRATION)) {
            DesktopRemotelyPaths.migrateLegacyAppDataAsync();
        }
        return session;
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
