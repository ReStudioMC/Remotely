package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.packcontent.DesktopGlyphPreviewAccess;
import redxax.oxy.remotely.packcontent.GlyphPreviewRenderer;
import redxax.oxy.remotely.packcontent.RemotelyPackContentIntegration;
import redxax.oxy.remotely.servers.QuickServerSyncManager;
import redxax.oxy.remotely.servers.ReProxyManager;
import redxax.oxy.remotely.servers.JvmReProxyConnectorCapability;
import restudio.rebase.api.unified.InstanceApi;
import restudio.rebase.api.unified.adapter.UnifiedFileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.backend.feature.ResourceUsageFeature;
import restudio.rebase.backend.impl.PteroBackend;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceOperation;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.localcontrol.LifecycleManager;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.localcontrol.LocalServerControllerModels;
import restudio.rebase.service.ServerJarInstallationService;
import restudio.rebase.terminal.TerminalProcessManager;
import restudio.rebase.ui.widgets.TerminalTextDecoration;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.Async;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.logging.ReLogger;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class DesktopServerTerminalPlatform implements ServerTerminalPlatform {
    private static final long LOCAL_START_GATE_MS = 15_000;
    private static final long LOCAL_START_GATE_POLL_MS = 250;
    private static final long LOCAL_ATTACH_MS = 15_000;
    private static final long LOCAL_ATTACH_POLL_MS = 500;
    private static final long LOCAL_RECONNECT_POLL_MS = 5_000;

    private final Instance instance;
    private ServerTerminal view;
    private volatile boolean attached;
    private volatile long attachment;
    private boolean localSessionAvailable;
    private boolean readingLocalStatus;
    private long localAttachDeadline;
    private long nextLocalStatus;
    private String localStatusFailure = "";
    private long localStatusGeneration;
    private boolean localAttachDelayed;
    private Consumer<InstanceState> stateListener;
    private Consumer<InstanceOperation> operationListener;
    private DesktopGlyphPreviewAccess glyphPreviewAccess;
    private String lastFailureNotice = "";

    public DesktopServerTerminalPlatform(Instance instance) {
        this.instance = instance;
    }

    private void prepareGlyphs(ServerTerminal terminal) {
        String path = instance.getPath();
        ServerBackend backend = instance.currentBackend();
        if (path == null || backend == null) return;
        long generation = attachment;
        Async.supplyAsync(() -> {
            if (instance.currentBackend() != backend || !Objects.equals(instance.getPath(), path)) return null;
            UnifiedFileSystemProvider provider = new UnifiedFileSystemProvider(InstanceApi.of(instance).files());
            return new DesktopGlyphPreviewAccess(instance, provider, Path.of(path));
        }).whenComplete((access, failure) -> ScreenManager.getInstance().execute(() -> {
            if (access == null) return;
            if (failure != null || !attached || attachment != generation || view != terminal || !terminal.current()
                    || instance.currentBackend() != backend || !Objects.equals(instance.getPath(), path)) {
                access.close();
                return;
            }
            applyGlyphs(terminal, access);
        }));
    }

    private void applyGlyphs(ServerTerminal terminal, DesktopGlyphPreviewAccess access) {
        if (glyphPreviewAccess != null) glyphPreviewAccess.close();
        glyphPreviewAccess = access;
        GlyphPreviewRenderer renderer = access.renderer(null, null);
        terminal.setTextDecoration(new TerminalTextDecoration() {
            @Override
            public Stamp stamp() {
                return renderer.terminalStamp(RemotelyPackContentIntegration.mode());
            }

            @Override
            public Prepared prepare(String text) {
                return renderer.prepareTerminal(text, RemotelyPackContentIntegration.mode());
            }

            @Override
            public boolean draw(TerminalTextDecoration.TerminalTextDecorationContext context) {
                return renderer.replaceTerminal(context, RemotelyPackContentIntegration.mode());
            }

            @Override
            public void afterDraw(TerminalTextDecoration.TerminalTextDecorationOverlayContext context) {
                renderer.drawTerminalOverlay(context);
            }

            @Override
            public boolean mouseClicked(ReMouseEvent event) {
                return renderer.openHoveredAsset(event.x(), event.y(), event.nativeButton());
            }
        });
        terminal.invalidatePaint();
    }

    @Override
    public void attach(ServerTerminal terminal) {
        if (instance == null) return;
        attachment++;
        attached = true;
        view = terminal;
        readingLocalStatus = false;
        resetLocalAttach();
        prepareGlyphs(terminal);
        long generation = attachment;
        stateListener = state -> ScreenManager.getInstance().execute(() -> {
            if (attached && attachment == generation && view == terminal && terminal.current() && instance.getState() == state) applyState(terminal, state);
        });
        operationListener = operation -> ScreenManager.getInstance().execute(() -> {
            if (!attached || attachment != generation || view != terminal || !terminal.current() || instance.getOperation() != operation) return;
            if (operation != null && operation.type() == InstanceOperation.Type.INSTALL && operation.jarDownload()
                    && operation.status() == InstanceOperation.Status.FAILED) {
                terminal.setPlatformOperation(new Operation(operation.id(), "Download Needs Attention",
                        operation.error() == null ? operation.message() : operation.error(), "", operation.progress(),
                        new Action("Retry Download", screen -> retryDownload(terminal, operation)), null, true));
                return;
            }
            boolean active = operation != null && operation.isActive()
                    && (operation.type() != InstanceOperation.Type.START || !terminal.isTerminalReady());
            terminal.setPlatformOperation(active ? new Operation(operation.id(), operation.message(), "", "", operation.progress(),
                    null, null, operation.type() == InstanceOperation.Type.INSTALL) : null);
        });
        instance.addStateListener(stateListener);
        instance.addOperationListener(operationListener);
        applyState(terminal, instance.getState());
        applyOperation(terminal, instance.getOperation());
    }

    private void retryDownload(ServerTerminal terminal, InstanceOperation operation) {
        if (!attached || !terminal.current() || view != terminal || instance.getOperation() != operation) return;
        ServerJarInstallationService.getInstance().installServerJarWithLogger(instance).whenComplete((path, failure) -> {
            if (failure != null) ScreenManager.getInstance().execute(() -> {
                InstanceOperation current = instance.getOperation();
                if (!attached || !terminal.current() || view != terminal || current == null || current == operation || !current.jarDownload()) {
                    Notification.error("Server Jar Repair Failed", failure);
                }
            });
        });
    }

    @Override
    public void detach(ServerTerminal terminal) {
        attached = false;
        attachment++;
        resetLocalAttach();
        if (instance != null) {
            if (stateListener != null) instance.removeStateListener(stateListener);
            if (operationListener != null) instance.removeOperationListener(operationListener);
        }
        terminal.setTextDecoration(null);
        stateListener = null;
        operationListener = null;
        if (glyphPreviewAccess != null) glyphPreviewAccess.close();
        glyphPreviewAccess = null;
        view = null;
    }

    @Override
    public void tick(ServerTerminal terminal, long now) {
        if (instance == null || !terminal.current()) return;
        if (isLocal()) {
            if (terminal.isTerminalReady() || !terminal.platformDesiredRunning()) {
                if (terminal.isTerminalReady()) lastFailureNotice = "";
                resetLocalAttach();
                return;
            }
            boolean preparing = !localSessionAvailable && LifecycleManager.startClaimed(instance);
            if (preparing) localAttachDeadline = 0;
            else if (localAttachDeadline == 0) localAttachDeadline = now + LOCAL_ATTACH_MS;
            if (!preparing && !localAttachDelayed && now >= localAttachDeadline) {
                localAttachDelayed = true;
                String detail = localStatusFailure.isEmpty() ? "The Local Server Terminal Did Not Respond" : localStatusFailure;
                notifyFailure(terminal, "Could Not Connect To The Local Server Terminal", detail);
            }
            refreshLocalStatus(terminal);
            FrameSchedule.deadline(Math.max(now + LOCAL_ATTACH_POLL_MS, nextLocalStatus));
        } else {
            if (!terminal.resourcesDue(now) || instance.currentBackend() == null) return;
            if (instance.getBackendConfig() != null && PteroBackend.isPanelType(instance.getBackendConfig().type)) {
                instance.currentBackend().getFeature(ResourceUsageFeature.class).ifPresent(feature -> feature.getResources().exceptionally(failure -> null));
            }
        }
    }

    @Override
    public void startRequested(ServerTerminal terminal) {
        localSessionAvailable = false;
        resetLocalAttach();
        lastFailureNotice = "";
        if (instance == null) return;
        boolean local = isLocal();
        String operationId = local ? LocalServerControllerClient.claimStart(instance) : LifecycleManager.requestStart(instance);
        if (operationId == null) {
            applyState(terminal, instance.getState());
            return;
        }
        instance.setState(InstanceState.STARTING);
        if (local) beginLocalStart(terminal, operationId);
    }

    @Override
    public void stopRequested(ServerTerminal terminal) {
        resetLocalAttach();
        localSessionAvailable = false;
        if (instance == null) return;
        long requestedAttachment = attachment;
        String stopOperationId = isLocal() ? LocalServerControllerClient.requestStop(instance) : LifecycleManager.requestStop(instance);
        if (stopOperationId == null) {
            applyState(terminal, instance.getState());
            return;
        }
        instance.setState(InstanceState.STOPPING);
        if (!isLocal()) return;
        ReProxyManager.stopQuietly(JvmReProxyConnectorCapability.server(instance), null);
        Thread.ofVirtual().name("Remotely Local Server Stop").start(() -> {
            try {
                LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.stop(instance, stopOperationId);
                if (status != null) status.apply(instance, () -> {
                    InstanceOperation operation = instance.getOperation();
                    if (status.ok && status.knownSession && "STOPPED".equalsIgnoreCase(status.state)
                            && operation != null && operation.id().equals(stopOperationId)) {
                        QuickServerSyncManager.syncBackAfterStop(instance);
                    }
                });
                ScreenManager.getInstance().execute(() -> {
                    if (!attached || !terminal.current() || attachment != requestedAttachment) return;
                    InstanceOperation operation = instance.getOperation();
                    if (operation == null || !operation.id().equals(stopOperationId)) return;
                    applyLocalStatus(terminal, status);
                });
            } catch (IOException | RuntimeException failure) {
                reportActionFailure(terminal, requestedAttachment, stopOperationId, "Server Stop Failed", failure);
            }
        });
    }

    private void reportActionFailure(ServerTerminal terminal, long generation, String operationId, String title, Exception failure) {
        ScreenManager.getInstance().execute(() -> {
            InstanceOperation operation = instance.getOperation();
            if (!attached || attachment != generation || view != terminal || !terminal.current() || operation == null
                    || !operationId.equals(operation.id()) || operation.status() != InstanceOperation.Status.FAILED) return;
            notifyFailure(terminal, title, operation.error() == null ? failure.getMessage() : operation.error(), failure);
        });
    }

    @Override
    public boolean canAttachTerminal(ServerTerminal terminal) {
        if (isLocal()) return localSessionAvailable;
        if (!controllerSsh()) return true;
        InstanceState state = instance.getState();
        return state == InstanceState.STARTING || state == InstanceState.RUNNING;
    }

    @Override
    public boolean beforeStartServerProcess(ServerTerminal terminal) {
        if (isLocal()) return false;
        if (!controllerSsh()) return true;
        terminal.start();
        return false;
    }

    private boolean controllerSsh() {
        ServerBackend backend = instance.currentBackend();
        return instance.getBackendConfig() != null && "SSH".equalsIgnoreCase(instance.getBackendConfig().type)
                && backend != null && backend.getFeature(ExecutionControl.class).isPresent();
    }

    @Override
    public boolean replacesStatusPolling() {
        return isLocal();
    }

    @Override
    public void stopProcessAsync(ServerTerminal terminal) {
        if (isLocal()) {
            long session = terminal.sessionGeneration();
            ScreenManager.getInstance().execute(() -> {
                if (view == terminal && terminal.current() && session == terminal.sessionGeneration()) terminal.platformStopProcess();
            });
            return;
        }
        Thread.ofVirtual().name("Remotely Terminal Close").start(terminal::platformStopProcess);
    }

    @Override
    public boolean isStaleLocalControllerStatus(Object value) {
        if (!(value instanceof LocalServerControllerModels.StatusResponse status)) return false;
        if (!status.current(instance)) return true;
        InstanceOperation operation = instance.getOperation();
        if (operation == null || !operation.isActive()) return false;
        if (operation.type() == InstanceOperation.Type.STOP) return isManagedServerAlive(status) && "RUNNING".equalsIgnoreCase(status.desiredState);
        return operation.type() == InstanceOperation.Type.START && Math.max(status.startTimeMs, status.lastExitAtMs) < operation.startedAt()
                && ("STOPPING".equalsIgnoreCase(status.state) || "STOPPED".equalsIgnoreCase(status.state) || "CRASHED".equalsIgnoreCase(status.state));
    }

    @Override
    public boolean connectionLost(ServerTerminal terminal, String reason) {
        if (instance == null || !isLocal()) return false;
        long session = terminal.sessionGeneration();
        ScreenManager.getInstance().execute(() -> {
            if (!attached || view != terminal || !terminal.current() || session != terminal.sessionGeneration()) return;
            terminal.platformStopProcess();
            localSessionAvailable = false;
            if (!terminal.platformDesiredRunning()) return;
            logLocalStatus(reason == null || reason.isBlank() ? "Waiting For The Local Server Terminal" : reason, null);
            refreshLocalStatus(terminal);
            FrameSchedule.deadline(Math.max(System.currentTimeMillis() + 1, nextLocalStatus));
        });
        return true;
    }

    private void resetLocalAttach() {
        if (readingLocalStatus) localStatusGeneration++;
        readingLocalStatus = false;
        localAttachDelayed = false;
        localAttachDeadline = 0;
        nextLocalStatus = 0;
        localStatusFailure = "";
    }

    private void refreshLocalStatus(ServerTerminal terminal) {
        long now = System.currentTimeMillis();
        if (!attached || view != terminal || !terminal.current() || readingLocalStatus || now < nextLocalStatus || terminal.isTerminalReady() || !terminal.platformDesiredRunning()) return;
        readingLocalStatus = true;
        nextLocalStatus = now + (localAttachDelayed ? LOCAL_RECONNECT_POLL_MS : LOCAL_ATTACH_POLL_MS);
        long request = ++localStatusGeneration;
        long requestedAttachment = attachment;
        Async.supplyAsync(() -> LocalServerControllerClient.status(instance)).whenComplete((status, failure) ->
                ScreenManager.getInstance().execute(() -> {
                    if (!attached || view != terminal || !terminal.current() || attachment != requestedAttachment || request != localStatusGeneration) return;
                    readingLocalStatus = false;
                    if (terminal.isTerminalReady() || !terminal.platformDesiredRunning()) return;
                    if (status == null || !status.ok || !status.knownSession) {
                        localSessionAvailable = false;
                        if (status != null && status.ok && LifecycleManager.startClaimed(instance)) return;
                        String detail = failure == null ? null : failure.getMessage();
                        if (status != null && status.error != null && !status.error.isBlank()) detail = status.error;
                        logLocalStatus(detail == null || detail.isBlank() ? "Waiting For The Local Controller To Confirm The Server" : detail, status);
                        return;
                    }
                    boolean[] applied = {false};
                    status.apply(instance, () -> {
                        if (isStaleLocalControllerStatus(status)) return;
                        applied[0] = true;
                        applyAdmittedLocalStatus(terminal, status);
                    });
                    if (!applied[0] && !LifecycleManager.startClaimed(instance) && !terminal.isTerminalReady() && terminal.platformDesiredRunning()) {
                        logLocalStatus("Server Status Was Superseded Before Terminal Attachment", status);
                    }
                }));
    }

    private void logLocalStatus(String reason, LocalServerControllerModels.StatusResponse status) {
        if (reason.equals(localStatusFailure)) return;
        localStatusFailure = reason;
        ReLogger logger = ReLog.logger(LogTypes.PROCESS_MANAGEMENT).source(LogSource.instance(instance.getInstanceId(), instance.getName()))
                .component(DesktopServerTerminalPlatform.class).operation("Attach Local Terminal").with("reason", reason);
        if (status != null) {
            logger = logger.with("status", status.state).with("known", status.knownSession).with("inputAvailable", status.inputAvailable);
            var observation = status.observation();
            if (observation != null) logger = logger.with("epoch", observation.epoch()).with("generation", observation.generation()).with("revision", observation.revision());
        }
        logger.warn("Local Terminal Attachment Will Retry");
    }

    @Override
    public boolean canUseConsoleFallback(ServerTerminal terminal) {
        return instance != null && instance.getBackend() instanceof ReStudioBackend backend && backend.canUseConsoleFallback();
    }

    @Override
    public boolean useConsoleFallback(ServerTerminal terminal) {
        if (!(instance != null && instance.getBackend() instanceof ReStudioBackend backend) || !backend.useConsoleFallback()) return false;
        terminal.enableFakeInput("> ", command -> {
            if (terminal.current() && instance.currentBackend() == backend) backend.getExecution().sendCommand(command);
        });
        return true;
    }

    private void applyState(ServerTerminal terminal, InstanceState state) {
        if (state == null || !terminal.current()) return;
        terminal.acceptPlatformState(state.name());
        if (isLocal()) {
            if (state == InstanceState.RUNNING || state == InstanceState.STARTING) {
                nextLocalStatus = 0;
                refreshLocalStatus(terminal);
            } else {
                localSessionAvailable = false;
                resetLocalAttach();
            }
        }
        if (state == InstanceState.RUNNING && canStartTerminalFromInstanceState(isLocal()) && !terminal.isTerminalReady()) {
            ScreenManager.getInstance().execute(() -> {
                if (terminal.current() && !terminal.isTerminalReady()) {
                    terminal.start();
                }
            });
        }
        if (state == InstanceState.STARTING && canStartTerminalFromInstanceState(isLocal()) && !terminal.isTerminalReady()) {
            ScreenManager.getInstance().execute(() -> {
                if (terminal.current() && !terminal.isTerminalReady()) terminal.startServerProcess();
            });
        }
        if ((state == InstanceState.STOPPED || state == InstanceState.CRASHED) && !terminal.platformDesiredRunning()) {
            terminal.platformStopAndShowStopped();
        }
    }

    private void applyOperation(ServerTerminal terminal, InstanceOperation operation) {
        if (operationListener != null) operationListener.accept(operation);
    }

    private void applyLocalStatus(ServerTerminal terminal, LocalServerControllerModels.StatusResponse status) {
        if (attached && terminal.current() && status != null) status.apply(instance, () -> applyAdmittedLocalStatus(terminal, status));
    }

    private void applyAdmittedLocalStatus(ServerTerminal terminal, LocalServerControllerModels.StatusResponse status) {
        if (status == null || !status.ok || isStaleLocalControllerStatus(status)) return;
        InstanceOperation operation = instance.getOperation();
        if (operation != null && operation.isActive() && operation.type() == InstanceOperation.Type.INSTALL) return;
        localSessionAvailable = hasManagedProcess(status);
        if (!status.knownSession) return;
        String state = status.state == null ? "" : status.state.trim().toUpperCase(Locale.ROOT);
        boolean stopPending = stopPending(operation, status);
        if (!localSessionAvailable && "STARTING".equals(state) && "RUNNING".equalsIgnoreCase(status.desiredState)) localAttachDeadline = 0;
        switch (state) {
            case "STARTING" -> {
                if (stopPending) {
                    terminal.acceptPlatformState("stopping");
                    instance.setState(InstanceState.STOPPING);
                    return;
                }
                terminal.acceptPlatformState("starting");
                instance.setState(InstanceState.STARTING);
                attachIfNeeded(terminal);
            }
            case "RUNNING" -> {
                if (stopPending) {
                    terminal.acceptPlatformState("stopping");
                    instance.setState(InstanceState.STOPPING);
                    return;
                }
                terminal.acceptPlatformState(status.ready ? "running" : "starting");
                instance.setState(status.ready ? InstanceState.RUNNING : InstanceState.STARTING);
                attachIfNeeded(terminal);
            }
            case "STOPPING" -> {
                terminal.acceptPlatformState("stopping");
                if (stopPending) instance.setState(InstanceState.STOPPING);
            }
            case "STOPPED" -> {
                LifecycleManager.complete(instance, LifecycleManager.activeOperationId(instance), InstanceState.STOPPED);
                QuickServerSyncManager.syncBackAfterStop(instance);
                ReProxyManager.stopQuietly(JvmReProxyConnectorCapability.server(instance), null);
                terminal.acceptPlatformState("stopped");
                terminal.platformStopAndShowStopped();
            }
            case "CRASHED" -> {
                String detail = status.lastError == null || status.lastError.isBlank() ? "Server Crashed" : status.lastError;
                LifecycleManager.fail(instance, LifecycleManager.activeOperationId(instance), InstanceState.CRASHED, detail);
                notifyFailure(terminal, status.exitCode != null && status.exitCode == 0 ? "Server Stopped During Startup" : "Server Crashed", detail);
                terminal.acceptPlatformState("crashed");
                terminal.platformStopAndShowStopped();
            }
            default -> {
            }
        }
    }

    private void attachIfNeeded(ServerTerminal terminal) {
        if (!terminal.isTerminalReady()) terminal.start();
    }

    private void beginLocalStart(ServerTerminal terminal, String operationId) {
        long generation = attachment;
        ServerBackend selected = instance.currentBackend();
        Thread.ofVirtual().name("Remotely Local Server Start").start(() -> {
            try {
                LocalServerControllerClient.launch(instance, operationId, () -> {
                    ServerBackend backend = selected == null ? instance.getBackend() : selected;
                    if (backend == null || instance.currentBackend() != backend) throw new IOException("Server Execution Selection Changed");
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LOCAL_START_GATE_MS);
                    while (true) {
                        LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
                        if (!LifecycleManager.isActiveOperation(instance, operationId, InstanceOperation.Type.START)) throw new IOException("Server Start Was Superseded");
                        if (status == null || status.ok && !status.knownSession) break;
                        if (status.ok) {
                            if ("STOPPING".equalsIgnoreCase(status.state) || stopPending(null, status)) throw new IOException("Server Is Still Stopping");
                            if (!hasManagedProcess(status) || isManagedServerAlive(status)) break;
                        }
                        if (System.nanoTime() >= deadline) throw new IOException("Timed Out Preparing Server Start");
                        try { Thread.sleep(LOCAL_START_GATE_POLL_MS); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Server Start Was Interrupted", interrupted);
                        }
                    }
                    return TerminalProcessManager.ensureServerRunning(instance, backend.getExecution());
                });
                ScreenManager.getInstance().execute(() -> {
                    if (!attached || attachment != generation || view != terminal || !terminal.current()) return;
                    nextLocalStatus = 0;
                    refreshLocalStatus(terminal);
                });
            } catch (IOException | RuntimeException failure) {
                reportActionFailure(terminal, generation, operationId, "Server Start Failed", failure);
            }
        });
    }

    private void notifyFailure(ServerTerminal terminal, String title, String message) {
        notifyFailure(terminal, title, message, null);
    }

    private void notifyFailure(ServerTerminal terminal, String title, String message, Throwable failure) {
        String detail = message == null || message.isBlank() ? "Check The Server Status And Controller Connection Before Trying Again" : message;
        String key = title + "|" + detail;
        if (key.equals(lastFailureNotice)) return;
        lastFailureNotice = key;
        Notification.error(title, detail, failure);
        terminal.appendOutput(title + ": " + detail + System.lineSeparator());
    }

    private static boolean stopPending(InstanceOperation operation, LocalServerControllerModels.StatusResponse status) {
        return operation != null && operation.isActive() && operation.type() == InstanceOperation.Type.STOP
                || "STOPPED".equalsIgnoreCase(status.desiredState) && ("STARTING".equalsIgnoreCase(status.state)
                || "RUNNING".equalsIgnoreCase(status.state) || "STOPPING".equalsIgnoreCase(status.state));
    }

    private static boolean isManagedServerAlive(LocalServerControllerModels.StatusResponse status) {
        if (status == null || !status.ok || !status.knownSession) return false;
        if (!hasManagedProcess(status)) return false;
        String state = status.state == null ? "" : status.state.trim().toUpperCase(Locale.ROOT);
        return "STARTING".equals(state) || "RUNNING".equals(state) || "STOPPING".equals(state);
    }

    private static boolean hasManagedProcess(LocalServerControllerModels.StatusResponse status) {
        return status != null && status.ok && status.knownSession
                && (status.inputAvailable || status.pid > 0 || status.wrapperPid > 0 || status.serverPid > 0
                || status.pids != null && status.pids.stream().anyMatch(value -> value != null && value > 0));
    }

    static boolean canStartTerminalFromInstanceState(boolean local) {
        return !local;
    }

    private boolean isLocal() {
        if (instance == null || instance.getBackendConfig() == null) return true;
        String type = instance.getBackendConfig().type;
        return type == null || type.isBlank() || "LOCAL".equalsIgnoreCase(type);
    }
}
