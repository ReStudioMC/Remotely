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

import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class DesktopServerTerminalPlatform implements ServerTerminalPlatform {
    private static final long LOCAL_START_GATE_MS = 15_000;
    private static final long LOCAL_START_GATE_POLL_MS = 250;
    private static final long LOCAL_ATTACH_MS = 15_000;
    private static final long LOCAL_ATTACH_POLL_MS = 500;

    private final Instance instance;
    private ServerTerminal view;
    private volatile boolean attached;
    private volatile long attachment;
    private boolean localSessionAvailable;
    private boolean readingLocalStatus;
    private long localAttachDeadline;
    private long nextLocalStatus;
    private String localStatusFailure = "";
    private final AtomicBoolean localServerStartIssued = new AtomicBoolean();
    private final AtomicReference<String> localStartGateOperationId = new AtomicReference<>("");
    private final AtomicBoolean localLaunchAllowed = new AtomicBoolean();
    private Consumer<InstanceState> stateListener;
    private Consumer<InstanceOperation> operationListener;
    private DesktopGlyphPreviewAccess glyphPreviewAccess;
    private long lastStartRequested;
    private String recoveredStartOperationId = "";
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
        stateListener = state -> applyState(terminal, state);
        operationListener = operation -> {
            if (!attached || attachment != generation || view != terminal || !terminal.current()) return;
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
        };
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
        localStartGateOperationId.set("");
        localLaunchAllowed.set(false);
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
                resetLocalAttach();
                return;
            }
            if (localAttachDeadline == 0) localAttachDeadline = now + LOCAL_ATTACH_MS;
            if (now >= localAttachDeadline) {
                if (localAttachDeadline != Long.MAX_VALUE) {
                    localAttachDeadline = Long.MAX_VALUE;
                    localSessionAvailable = false;
                    String detail = localStatusFailure.isEmpty() ? "The Local Server Terminal Did Not Respond" : localStatusFailure;
                    notifyFailure(terminal, "Could Not Connect To The Local Server Terminal", detail);
                }
                return;
            }
            refreshLocalStatus(terminal);
            FrameSchedule.deadline(Math.min(localAttachDeadline, Math.max(now + LOCAL_ATTACH_POLL_MS, nextLocalStatus)));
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
        localServerStartIssued.set(false);
        localStartGateOperationId.set("");
        localLaunchAllowed.set(false);
        lastStartRequested = System.currentTimeMillis();
        recoveredStartOperationId = "";
        if (instance == null) return;
        String operationId = isLocal() ? LocalServerControllerClient.requestStart(instance) : LifecycleManager.requestStart(instance);
        if (operationId == null) return;
        instance.setState(InstanceState.STARTING);
        if (isLocal()) beginLocalStartGate(terminal, operationId);
    }

    @Override
    public void stopRequested(ServerTerminal terminal) {
        localServerStartIssued.set(false);
        localStartGateOperationId.set("");
        localLaunchAllowed.set(false);
        recoveredStartOperationId = "";
        if (instance == null) return;
        long requestedAttachment = attachment;
        String stopOperationId = isLocal() ? LocalServerControllerClient.requestStop(instance) : LifecycleManager.requestStop(instance);
        if (stopOperationId == null) return;
        instance.setState(InstanceState.STOPPING);
        if (!isLocal()) return;
        ReProxyManager.stopQuietly(JvmReProxyConnectorCapability.server(instance), null);
        Thread.ofVirtual().name("Remotely Local Server Stop").start(() -> {
            try {
                LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.stop(instance);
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
            } catch (Exception exception) {
                LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
                ScreenManager.getInstance().execute(() -> {
                    if (!attached || !terminal.current() || attachment != requestedAttachment || !isCurrentStopRequest(stopOperationId)) return;
                    if (status == null || !status.ok) {
                        LifecycleManager.unconfirmed(instance, stopOperationId, "Process Controller Unavailable");
                        notifyFailure(terminal, "Server Stop Unconfirmed", "Refresh The Server Status Before Trying Again", exception);
                        return;
                    }
                    status.apply(instance, () -> {
                        if (!isCurrentStopRequest(stopOperationId)) return;
                        if (status.knownSession && ("STOPPED".equalsIgnoreCase(status.state) || "CRASHED".equalsIgnoreCase(status.state))) {
                            applyAdmittedLocalStatus(terminal, status);
                            return;
                        }
                        if (isManagedServerAlive(status) && "RUNNING".equalsIgnoreCase(status.desiredState)
                                && "RUNNING".equalsIgnoreCase(status.state) && status.ready) {
                            LifecycleManager.restoreRunning(instance, stopOperationId, "Could Not Stop Instance");
                            terminal.acceptPlatformState(instance.getState().name());
                            terminal.platformSetDesiredRunning(true);
                            notifyFailure(terminal, "Server Stop Failed", "The Server Is Still Running. Try Stopping It Again", exception);
                            return;
                        }
                        LifecycleManager.unconfirmed(instance, stopOperationId, "Stop Result Is Unconfirmed");
                        notifyFailure(terminal, "Server Stop Unconfirmed", "Refresh The Server Status Before Trying Again", exception);
                    });
                });
            }
        });
    }

    private boolean isCurrentStopRequest(String operationId) {
        InstanceOperation operation = instance == null ? null : instance.getOperation();
        return operation != null && operation.isActive() && operation.type() == InstanceOperation.Type.STOP && operation.id().equals(operationId);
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
        if (!isLocal()) {
            if (!controllerSsh()) return true;
            terminal.start();
            return false;
        }
        if (!localLaunchAllowed.compareAndSet(true, false)) return false;
        return localServerStartIssued.compareAndSet(false, true);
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
        Thread.ofVirtual().name("Remotely Terminal Close").start(terminal::platformStopProcess);
    }

    @Override
    public boolean isStaleLocalControllerStatus(Object value) {
        if (!(value instanceof LocalServerControllerModels.StatusResponse status)) return false;
        if (!status.current(instance)) return true;
        if (lastStartRequested <= 0 || Math.max(status.startTimeMs, status.lastExitAtMs) >= lastStartRequested) return false;
        String state = status.state == null ? "" : status.state.trim().toUpperCase(Locale.ROOT);
        boolean stale = "STOPPING".equals(state) || "STOPPED".equals(state) || "CRASHED".equals(state);
        InstanceOperation operation = instance == null ? null : instance.getOperation();
        if (!stale || instance == null || stopPending(operation, status)) return stale;
        boolean cleanCrash = "CRASHED".equals(state) && (status.lastError == null || status.lastError.isBlank());
        return !(startPending(operation, status) && ("STOPPED".equals(state) || cleanCrash));
    }

    @Override
    public boolean connectionLost(ServerTerminal terminal, String reason) {
        if (instance == null || !isLocal()) return false;
        ScreenManager.getInstance().execute(() -> {
            if (!attached || view != terminal || !terminal.current() || localAttachDeadline == Long.MAX_VALUE) return;
            localSessionAvailable = false;
            logLocalStatus(reason == null || reason.isBlank() ? "Waiting For The Local Server Terminal" : reason, null);
            refreshLocalStatus(terminal);
            FrameSchedule.deadline(Math.max(System.currentTimeMillis() + 1, nextLocalStatus));
        });
        return true;
    }

    private void resetLocalAttach() {
        localAttachDeadline = 0;
        nextLocalStatus = 0;
        localStatusFailure = "";
    }

    private void refreshLocalStatus(ServerTerminal terminal) {
        long now = System.currentTimeMillis();
        if (!attached || view != terminal || !terminal.current() || readingLocalStatus || now < nextLocalStatus || now >= localAttachDeadline && localAttachDeadline != 0) return;
        readingLocalStatus = true;
        nextLocalStatus = now + LOCAL_ATTACH_POLL_MS;
        long requestedAttachment = attachment;
        Async.supplyAsync(() -> LocalServerControllerClient.status(instance)).whenComplete((status, failure) ->
                ScreenManager.getInstance().execute(() -> {
                    if (!attached || view != terminal || !terminal.current() || attachment != requestedAttachment) return;
                    readingLocalStatus = false;
                    if (localAttachDeadline == Long.MAX_VALUE) return;
                    if (status == null || !status.ok || !status.knownSession) {
                        if (!terminal.isTerminalReady() && terminal.platformDesiredRunning()) {
                            logLocalStatus(status != null && status.error != null && !status.error.isBlank()
                                    ? status.error : "Waiting For The Local Controller To Confirm The Server", status);
                        }
                        return;
                    }
                    boolean[] applied = {false};
                    status.apply(instance, () -> {
                        if (isStaleLocalControllerStatus(status)) return;
                        applied[0] = true;
                        applyAdmittedLocalStatus(terminal, status);
                    });
                    if (!applied[0] && !terminal.isTerminalReady() && terminal.platformDesiredRunning()) {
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
        if (isLocal()) ScreenManager.getInstance().execute(() -> refreshLocalStatus(terminal));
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
        boolean startPending = startPending(operation, status);
        boolean stopPending = stopPending(operation, status);
        boolean cleanCrash = "CRASHED".equals(state) && (status.lastError == null || status.lastError.isBlank());
        if (("STOPPED".equals(state) || cleanCrash) && startPending && !stopPending) {
            if (recoverLocalStart(terminal)) return;
            terminal.acceptPlatformState("starting");
            instance.setState(InstanceState.STARTING);
            return;
        }
        if (("STOPPED".equals(state) || "CRASHED".equals(state)) && !stopPending && hasManagedProcess(status)) {
            lastFailureNotice = "";
            terminal.acceptPlatformState("running");
            terminal.platformSetDesiredRunning(true);
            instance.setState(InstanceState.RUNNING);
            attachIfNeeded(terminal);
            return;
        }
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
                lastFailureNotice = "";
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
                boolean restart = instance.isLocalRestartOnCrash();
                terminal.acceptPlatformState(restart ? "starting" : "crashed");
                if (!restart) terminal.platformStopAndShowStopped();
            }
            default -> {
            }
        }
    }

    private void attachIfNeeded(ServerTerminal terminal) {
        if (!terminal.isTerminalReady()) terminal.start();
    }

    private boolean recoverLocalStart(ServerTerminal terminal) {
        String operationId = LifecycleManager.activeOperationId(instance);
        if (operationId == null || operationId.isBlank()) operationId = LifecycleManager.requestStart(instance);
        if (operationId == null || operationId.isBlank() || operationId.equals(recoveredStartOperationId)) return false;
        if (operationId.equals(localStartGateOperationId.get()) || localServerStartIssued.get()) return false;
        recoveredStartOperationId = operationId;
        localServerStartIssued.set(false);
        localLaunchAllowed.set(false);
        terminal.acceptPlatformState("starting");
        instance.setState(InstanceState.STARTING);
        beginLocalStartGate(terminal, operationId);
        return true;
    }

    private void beginLocalStartGate(ServerTerminal terminal, String operationId) {
        if (terminal == null || operationId == null || operationId.isBlank()) return;
        String currentOperationId = localStartGateOperationId.get();
        if (operationId.equals(currentOperationId)) return;
        localStartGateOperationId.set(operationId);
        Thread.ofVirtual().name("Remotely Local Start Gate").start(() -> {
            long deadline = System.currentTimeMillis() + LOCAL_START_GATE_MS;
            try {
                while (System.currentTimeMillis() < deadline) {
                    if (!isStartOperationCurrent(operationId)) return;
                    LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
                    if (!isStartOperationCurrent(operationId)) return;
                    if (status == null || !status.knownSession) {
                        launchLocalServerProcess(terminal, operationId);
                        return;
                    }
                    if (!status.ok) {
                        if (!waitForLocalStartGate()) return;
                        continue;
                    }
                    String state = status.state == null ? "" : status.state.trim().toUpperCase(Locale.ROOT);
                    if ("STOPPING".equals(state) || LifecycleManager.isStopPending(instance)
                            || instance.getState() == InstanceState.STOPPING) return;
                    if ("RUNNING".equals(state)) {
                        ScreenManager.getInstance().execute(() -> {
                            if (isStartOperationCurrent(operationId)) applyLocalStatus(terminal, status);
                        });
                        return;
                    }
                    if (("STOPPED".equals(state) || "CRASHED".equals(state)) && !hasManagedProcess(status)) {
                        launchLocalServerProcess(terminal, operationId);
                        return;
                    }
                    if (!waitForLocalStartGate()) return;
                }
                finishLocalStartGate(terminal, operationId, "Timed Out Preparing Server Start");
            } catch (RuntimeException failure) {
                finishLocalStartGate(terminal, operationId, "Could Not Prepare Server Start. Check The Controller Connection And Retry", failure);
            } finally {
                localStartGateOperationId.compareAndSet(operationId, "");
            }
        });
    }

    private void finishLocalStartGate(ServerTerminal terminal, String operationId, String message) {
        finishLocalStartGate(terminal, operationId, message, null);
    }

    private void finishLocalStartGate(ServerTerminal terminal, String operationId, String message, Throwable failure) {
        LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
        ScreenManager.getInstance().execute(() -> {
            if (!isStartOperationCurrent(operationId)) return;
            lastStartRequested = 0;
            if (status != null && status.ok && status.knownSession && (hasManagedProcess(status)
                    || "STARTING".equalsIgnoreCase(status.state) || "RUNNING".equalsIgnoreCase(status.state))) {
                applyLocalStatus(terminal, status);
                return;
            }
            String detail = message == null || message.isBlank() ? "Could Not Prepare Server Start" : message;
            LifecycleManager.fail(instance, operationId, InstanceState.CRASHED, detail);
            terminal.acceptPlatformState("crashed");
            terminal.platformSetDesiredRunning(false);
            terminal.platformStopAndShowStopped();
            notifyFailure(terminal, "Server Start Failed", detail, failure);
        });
    }

    private boolean waitForLocalStartGate() {
        try {
            Thread.sleep(LOCAL_START_GATE_POLL_MS);
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void launchLocalServerProcess(ServerTerminal terminal, String operationId) {
        ScreenManager.getInstance().execute(() -> {
            if (!isStartOperationCurrent(operationId)) return;
            localLaunchAllowed.set(true);
            terminal.startServerProcess();
        });
    }

    private boolean isStartOperationCurrent(String operationId) {
        return attached && view != null && view.current() && instance != null && operationId != null && !operationId.isBlank()
                && LifecycleManager.isActiveOperation(instance, operationId, InstanceOperation.Type.START)
                && instance.getState() != InstanceState.STOPPING
                && !LifecycleManager.isStopPending(instance);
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

    private static boolean startPending(InstanceOperation operation, LocalServerControllerModels.StatusResponse status) {
        return operation != null && operation.isActive() && operation.type() == InstanceOperation.Type.START
                || "RUNNING".equalsIgnoreCase(status.desiredState) && "STARTING".equalsIgnoreCase(status.state);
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
