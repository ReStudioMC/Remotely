package redxax.oxy.remotely;

import redxax.oxy.remotely.config.RemotelyConfigManager;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.host.DesktopServerHost;
import redxax.oxy.remotely.host.ReScreenApplicationHost;
import redxax.oxy.remotely.ui.widgets.ServerPulseTitleExtension;
import redxax.oxy.remotely.network.DesktopNetworkAccess;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerManagerScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.Rebase;
import restudio.rebase.instance.Instance;
import restudio.rebase.minecraft.assets.MinecraftAssetsManager;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.restudio.reporting.DesktopTesterReports;
import restudio.rebase.restudio.reporting.TesterReports;
import restudio.rebase.ui.screens.editor.completion.CodeCompletionRegistry;
import restudio.rebase.ui.widgets.DesktopTerminalModelProvider;
import restudio.rebase.update.UpdateAvailablePopup;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.lwjgl.MinecraftAssetSource;
import restudio.rescreen.platform.desktop.StartupTiming;
import restudio.rescreen.platform.desktop.DesktopStartup;
import restudio.rescreen.ReStudioEntry;
import restudio.rescreen.config.Config;
import restudio.rescreen.text.EmojiManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.DiagnosticReports;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.WindowTitleExtension;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CompletableFuture;

public class RemotelyEntry extends ReStudioEntry {
    private List<WindowTitleExtension> windowTitleExtensions = List.of();
    private volatile RemotelySession session;
    private volatile DesktopStartup startup;
    private final StartupLane lane = new StartupLane();
    private volatile MinecraftAssetSource assets;
    private volatile boolean closing;
    private boolean fallbackStarting;
    private volatile Async<Void> fallbackStartup;
    private CompletableFuture<Void> exitAttempt;
    private final Object presentationLock = new Object();
    private Runnable pendingProfile;
    private boolean screenReady;
    private volatile boolean presentationClosed;

    @Override
    public Async<Void> requestExit() {
        CompletableFuture<Void> attempt;
        synchronized (this) {
            closing = true;
            lane.close();
            if (fallbackStartup != null) fallbackStartup.cancel();
            if (exitAttempt != null && !exitAttempt.isCompletedExceptionally()) return observeExit(exitAttempt);
            attempt = new CompletableFuture<>();
            exitAttempt = attempt;
        }
        try { closeTitleExtensions(); }
        catch (RuntimeException failure) {
            attempt.completeExceptionally(failure);
            return observeExit(attempt);
        }
        DesktopStartup current = startup;
        discardProfile(current);
        CompletableFuture<?> stopped = current == null ? CompletableFuture.completedFuture(null) : JvmAsyncBridge.toFuture(current.stop());
        stopped.thenCompose(ignored -> {
            CompletableFuture<Void> common;
            CompletableFuture<Void> client;
            try { common = JvmAsyncBridge.toFuture(RemotelyInit.drainCommon()); }
            catch (Throwable failure) { common = CompletableFuture.failedFuture(failure); }
            RemotelySession active = session;
            try { client = active == null ? CompletableFuture.completedFuture(null) : JvmAsyncBridge.toFuture(active.drainedClose(observeExit(common))); }
            catch (Throwable failure) { client = CompletableFuture.failedFuture(failure); }
            CompletableFuture<Void> closed = client.thenCompose(done -> RemotelyInit.closeCommonAsync()).thenRun(() -> assets = null);
            return RemotelyManager.all(List.of(common, client, closed));
        }).whenComplete((ignored, failure) -> RemotelyManager.finish(attempt, failure));
        return observeExit(attempt);
    }

    private static Async<Void> observeExit(CompletableFuture<Void> operation) {
        Async<Void> result = Async.pending();
        operation.whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return result;
    }

    @Override
    public boolean ownsLoggingInitialization() {
        return true;
    }

    @Override
    public void prewarmStartup() {
        RemotelyInit.prewarmDesktopStartup();
    }

    @Override
    public DesktopStartup.Plan startup() {
        return this::start;
    }

    private Async<Void> start(DesktopStartup task) {
        startup = task;
        StartupTiming.mark("remotely.entry.init.begin");
        task.result().whenComplete((result, failure) -> {
            if (failure == null && result.outcome() == DesktopStartup.Outcome.READY && !closing) lane.start();
            else lane.close();
        });
        StartupTiming.mark("remotely.images.begin");
        Async<Void> images = task.prepareImages(List.of(
                Identifier.icon("missing.png"), Identifier.icon("terminal.png"), Identifier.icon("explorer.png"),
                Identifier.icon("remotely.png"), Identifier.icon("steve.png"), Identifier.icon("newTab.png")))
                .thenApply(ignored -> { StartupTiming.mark("remotely.images.ready"); return null; });
        return task.background("Preparing Storage", () -> {
            RemotelyInit.prepareDesktopStorage();
            return null;
        }).thenCompose(ignored -> task.ui("Loading Settings", RemotelyInit::prepareWindow))
                .thenCompose(ignored -> {
                    RemotelyConfigManager config = getRemotelyConfigManager();
                    Async<Void> common = task.background("Connecting Controller", () -> {
                        RemotelyInit.prepareCommon(request -> presentProfile(task, request));
                        return null;
                    });
                    Async<Void> preparedAssets = task.background("Preparing Assets", () -> {
                        prepareAssets(config);
                        return null;
                    });
                    Async<RemotelySession> desktop = task.background("Preparing Desktop Services", () -> {
                        RemotelySession active = createSession();
                        session = active;
                        active.composition().prepare();
                        return active;
                    });
                    return Async.allOf(common, preparedAssets).thenCompose(done -> desktop);
                }).thenCompose(active -> {
            Async<RemotelySession> prepared = task.background("Preparing Client", () -> {
                StartupTiming.mark("remotely.session.start.begin");
                active.prepare();
                StartupTiming.mark("remotely.session.prepare.ready");
                return active;
            });
            return Async.allOf(prepared, images).thenApply(ignored -> active);
        }).thenCompose(active -> task.ui("Applying Desktop Settings", () -> {
            RemotelyInit.installCommon();
            active.install();
            StartupTiming.mark("remotely.session.start.ready");
        }))
                .thenCompose(ignored -> {
                    lane.defer(0, "background-services", RemotelyInit::startCommon);
                    lane.defer(1, "updates", this::requestUpdates);
                    lane.defer(2, "editor-support", () -> {
                        EmojiManager.load();
                        CodeCompletionRegistry.installDefaults();
                        RemotelySession active = session;
                        if (active != null && !closing) active.client().ensureRewindEditor();
                    });
                    return task.ui("Opening Server Manager", this::finishStartup);
                }).whenComplete((ignored, failure) -> {
                    if (failure != null) discardProfile(task);
                });
    }

    @Override
    public void init() {
        StartupTiming.mark("remotely.entry.init.begin");
        if (closing) return;
        if (session == null || !session.isInitialized()) {
            if (fallbackStarting) return;
            fallbackStarting = true;
            fallbackStartup = RemotelyInit.initCommon();
            if (closing) fallbackStartup.cancel();
            fallbackStartup.whenComplete((ignored, failure) -> {
                fallbackStarting = false;
                fallbackStartup = null;
                if (closing) return;
                if (failure != null) {
                    Notification.error("Startup Failed", "Could Not Start Remotely", failure);
                    return;
                }
                prepareAssets(getRemotelyConfigManager());
                session = createSession();
                StartupTiming.mark("remotely.session.start.begin");
                session.prepare();
                session.install();
                StartupTiming.mark("remotely.session.start.ready");
                requestUpdates();
                finishStartup();
            });
            return;
        }
        finishStartup();
    }

    private static void warm() {
        try {
            RemotelyInit.warmClient();
            LocalDate.now().format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy"));
            DesktopTerminalModelProvider.prepare();
        } catch (RuntimeException | LinkageError ignored) {
        }
    }

    private RemotelySession createSession() {
        lane.defer(1, "warmup", RemotelyEntry::warm);
        RemotelyComposition.Builder builder = DesktopRemotelyComposition.create(new ReScreenApplicationHost(), startup, lane);
        StartupTiming.mark("remotely.composition.build.begin");
        RemotelyComposition composition = builder.build();
        StartupTiming.mark("remotely.composition.build.ready");
        return new RemotelySession(composition);
    }

    private void prepareAssets(RemotelyConfigManager config) {
        assets = MinecraftAssetsManager.prepare(config, config.getApplicationDir()).getAssetSource();
    }

    private void finishStartup() {
        if (closing) return;
        RemotelyClient client = session.client();
        closeTitleExtensions();
        DesktopServerHost servers = (DesktopServerHost) client.getHost().serverScreenHost(client);
        windowTitleExtensions = List.of(new ServerPulseTitleExtension(client, servers, DesktopNetworkAccess.manager(client), startup != null));

        client.getHost().ensureTextRenderer();

        StartupTiming.mark("remotely.screens.begin");
        setupScreens();
        if (Rebase.get() instanceof RemotelyManager manager) manager.controller().enableNativeRecoveryReview();
        StartupTiming.mark("remotely.screens.ready");
        StartupTiming.mark("remotely.entry.init.ready");
        DesktopStartup generation = startup;
        if (generation != null) {
            synchronized (presentationLock) {
                if (!canPresentProfile(generation)) return;
                screenReady = true;
            }
            showProfile(generation);
        } else lane.start();
    }

    private void closeTitleExtensions() {
        List<WindowTitleExtension> previous = windowTitleExtensions;
        windowTitleExtensions = List.of();
        for (WindowTitleExtension extension : previous) {
            if (extension instanceof ServerPulseTitleExtension pulse) pulse.close();
        }
    }

    @Override
    public void shutdown() {
        closing = true;
        closeTitleExtensions();
    }

    private void presentProfile(DesktopStartup generation, Runnable request) {
        synchronized (presentationLock) {
            if (!canPresentProfile(generation)) {
                if (startup == generation) pendingProfile = null;
                return;
            }
            pendingProfile = request;
            if (!screenReady) return;
        }
        ScreenManager.getInstance().execute(() -> showProfile(generation));
    }

    private void showProfile(DesktopStartup generation) {
        Runnable request;
        synchronized (presentationLock) {
            if (!canPresentProfile(generation)) {
                if (startup == generation) pendingProfile = null;
                return;
            }
            if (!screenReady) return;
            request = pendingProfile;
            pendingProfile = null;
        }
        if (request != null && canPresentProfile(generation)) request.run();
    }

    private boolean canPresentProfile(DesktopStartup generation) {
        return !closing && startup == generation && !presentationClosed && !generation.isStopping();
    }

    private void discardProfile(DesktopStartup generation) {
        synchronized (presentationLock) {
            if (startup != generation) return;
            presentationClosed = true;
            screenReady = false;
            pendingProfile = null;
        }
    }

    private void requestUpdates() {
        if (closing) return;
        RemotelySession active = session;
        DesktopStartup generation = startup;
        if (active == null || !Rebase.get().getConfigManager().isUpdateCheckOnStartup()) return;
        var updates = Rebase.get().getApplicationUpdateManager();
        updates.checkForUpdates().thenAccept(check -> check.update().ifPresent(releaseInfo -> {
            if (!canShowUpdate(active, generation)) return;
            ScreenManager.getInstance().execute(() -> {
                if (canShowUpdate(active, generation)) UpdateAvailablePopup.show(releaseInfo, updates);
            });
        }));
    }

    private boolean canShowUpdate(RemotelySession active, DesktopStartup generation) {
        return !closing && session == active && startup == generation && (generation == null || !generation.isStopping());
    }

    @Override
    public String getIconResourcePath() {
        return "/assets/restudio/logos/Reemotely.png";
    }

    @Override
    public Identifier getIconIdentifier() {
        return Identifier.of("restudio", "logos/Reemotely.png");
    }

    @Override
    public String getWindowTitle() {
        return "Remotely";
    }

    @Override
    public boolean isWindowTitleStatic() {
        return true;
    }

    @Override
    public List<WindowTitleExtension> getWindowTitleExtensions() {
        return windowTitleExtensions;
    }

    @Override
    public DiagnosticReports diagnosticReports() {
        return desktopDiagnosticReports();
    }

    public static DiagnosticReports desktopDiagnosticReports() {
        return DesktopTesterReports.create("Remotely", RemotelyEntry.class, RemotelyEntry::diagnosticController);
    }

    private static TesterReports.Target diagnosticController(Screen screen) {
        if (screen instanceof ServerDetailsScreen details) {
            Object target = details.collaborationTarget();
            if (CollaborationComposition.isGuest(target)) return TesterReports.Target.unavailable("none");
            if (target instanceof Instance instance) {
                if (DesktopServerHost.isSshInstance(instance)) {
                    var credentials = instance.getBackendConfig().credentials;
                    return diagnosticSsh(credentials == null ? null : credentials.get("hostId"));
                }
                if (instance.getBackendConfig() != null && instance.getBackendConfig().type != null
                        && !instance.getBackendConfig().type.isBlank() && !"LOCAL".equalsIgnoreCase(instance.getBackendConfig().type)) {
                    return TesterReports.Target.unavailable("hosted");
                }
            } else if (target != null) return TesterReports.Target.unavailable("hosted");
        }
        if (screen instanceof ServerManagerScreen servers) {
            ServerScreenHost.HostView host = servers.diagnosticHost();
            if (host != null) {
                if (host.panel()) return TesterReports.Target.unavailable("hosted", host.id());
                return diagnosticSsh(host.id());
            }
        }
        return DesktopTesterReports.localController();
    }

    private static TesterReports.Target diagnosticSsh(String hostId) {
        if (hostId == null || hostId.isBlank()) return TesterReports.Target.unavailable("ssh");
        if (!(Rebase.get() instanceof RemotelyManager manager)) return TesterReports.Target.unavailable("ssh", hostId);
        return DesktopTesterReports.sshController(hostId, () -> {
            var bound = manager.boundSshController(hostId);
            return bound == null ? null : bound.connectedPeer();
        });
    }

    @Override
    protected Path desktopConfigRoot() {
        return DesktopRemotelyPaths.appDir();
    }

    @Override
    public MinecraftAssetSource minecraftAssets() {
        return new MinecraftAssetSource() {
            @Override public String getMinecraftVersion() {
                MinecraftAssetSource current = assets;
                return current == null ? "" : current.getMinecraftVersion();
            }
            @Override public long getReadinessRevision() {
                MinecraftAssetSource current = assets;
                return current == null ? 0L : current.getReadinessRevision();
            }
            @Override public boolean supportsWorkerReads() {
                MinecraftAssetSource current = assets;
                return current != null && current.supportsWorkerReads();
            }
            @Override
            public byte[] readAsset(String path) throws IOException {
                MinecraftAssetSource current = assets;
                if (current == null) throw new FileNotFoundException(path);
                return current.readAsset(path);
            }

            @Override
            public List<String> listAssets(String prefix, String suffix) throws IOException {
                MinecraftAssetSource current = assets;
                return current == null ? List.of() : current.listAssets(prefix, suffix);
            }

            @Override
            public long getRevision() {
                MinecraftAssetSource current = assets;
                return current == null ? 0L : current.getRevision();
            }
        };
    }

    @Override
    protected void setupScreens() {
        session.client().openServerManager(null);
        StartupTiming.mark("remotely.initial-screen.ready");
        requestMinecraftAssetsStartupProvision();
    }

    private void requestMinecraftAssetsStartupProvision() {
        Screen current = ScreenManager.getInstance().getCurrentScreen();
        ReScreen screen = current instanceof ReScreen reScreen ? reScreen : null;
        MinecraftAssetsManager.get(getRemotelyConfigManager(), getRemotelyConfigManager().getApplicationDir()).requestStartupProvision(screen);
    }

    private RemotelyConfigManager getRemotelyConfigManager() {
        if (Config.configManager instanceof RemotelyConfigManager remotelyConfigManager) {
            return remotelyConfigManager;
        }
        throw new IllegalStateException("Remotely config manager not initialized");
    }
}
