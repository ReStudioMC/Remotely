package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.packcontent.DesktopGlyphPreviewAccess;
import redxax.oxy.remotely.packcontent.GlyphPreviewAccess;
import redxax.oxy.remotely.packcontent.GlyphPreviewRenderer;
import redxax.oxy.remotely.packcontent.RemotelyPackContentIntegration;
import redxax.oxy.remotely.servers.QuickServerSyncManager;
import redxax.oxy.remotely.servers.ReProxyManager;
import redxax.oxy.remotely.servers.JvmReProxyConnectorCapability;
import restudio.rebase.api.unified.InstanceApi;
import restudio.rebase.api.unified.adapter.UnifiedFileSystemProvider;
import restudio.rebase.backend.feature.ResourceUsageFeature;
import restudio.rebase.backend.impl.PteroBackend;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceOperation;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.localcontrol.LifecycleManager;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.localcontrol.LocalServerControllerModels;
import restudio.rebase.ui.widgets.TerminalTextDecoration;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class DesktopServerTerminalPlatform implements ServerTerminalPlatform {
    private static final long STATUS_POLL_MS = 2_000;
    private static final long RESOURCE_POLL_MS = 7_500;
    private static final long LOCAL_START_GATE_MS = 15_000;
    private static final long LOCAL_START_GATE_POLL_MS = 250;

    private final Instance instance;
    private volatile boolean attached;
    private volatile long attachment;
    private boolean localSessionAvailable;
    private final AtomicBoolean localServerStartIssued = new AtomicBoolean();
    private final AtomicReference<String> localStartGateOperationId = new AtomicReference<>("");
    private final AtomicBoolean localLaunchAllowed = new AtomicBoolean();
    private Consumer<InstanceState> stateListener;
    private Consumer<InstanceOperation> operationListener;
    private GlyphPreviewRenderer glyphPreviewRenderer;
    private long lastStatusPoll;
    private long lastResourcePoll;
    private long lastStartRequested;
    private String recoveredStartOperationId = "";
    private String lastFailureNotice = "";

    public DesktopServerTerminalPlatform(Instance instance) {
        this.instance = instance;
    }

    @Override
    public void configure(ServerTerminal terminal) {
        if (instance == null || instance.getPath() == null) return;
        Path root = Path.of(instance.getPath());
        UnifiedFileSystemProvider provider = new UnifiedFileSystemProvider(InstanceApi.of(instance).files());
        GlyphPreviewAccess access = new DesktopGlyphPreviewAccess(instance, provider, root);
        glyphPreviewRenderer = new GlyphPreviewRenderer(access, null, null);
        terminal.setTextDecoration(new TerminalTextDecoration() {
            @Override
            public Prepared prepare(String text) {
                return glyphPreviewRenderer.prepareTerminal(text, RemotelyPackContentIntegration.mode());
            }

            @Override
            public boolean draw(TerminalTextDecoration.TerminalTextDecorationContext context) {
                return glyphPreviewRenderer.replaceTerminal(context, RemotelyPackContentIntegration.mode());
            }

            @Override
            public void afterDraw(TerminalTextDecoration.TerminalTextDecorationOverlayContext context) {
                glyphPreviewRenderer.drawTerminalOverlay(context);
            }

            @Override
            public boolean mouseClicked(ReMouseEvent event) {
                return glyphPreviewRenderer.openHoveredAsset(event.x(), event.y(), event.nativeButton());
            }
        });
    }

    @Override
    public void attach(ServerTerminal terminal) {
        if (instance == null) return;
        attachment++;
        attached = true;
        stateListener = state -> applyState(terminal, state);
        operationListener = operation -> {
            boolean active = operation != null && operation.isActive()
                    && (operation.type() != InstanceOperation.Type.START || !terminal.isTerminalReady());
            String message = operation == null ? "Working..." : operation.hasProgress()
                    ? operation.message() + "\n" + operation.progress() + "%" : operation.message();
            terminal.setPlatformOperation(active, message);
        };
        instance.addStateListener(stateListener);
        instance.addOperationListener(operationListener);
        applyState(terminal, instance.getState());
        applyOperation(terminal, instance.getOperation());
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
        glyphPreviewRenderer = null;
    }

    @Override
    public void tick(ServerTerminal terminal, long now) {
        if (instance == null) return;
        if (!isLocal()) {
            if (now - lastResourcePoll < RESOURCE_POLL_MS || instance.getBackend() == null) return;
            lastResourcePoll = now;
            if (instance.getBackendConfig() != null && PteroBackend.isPanelType(instance.getBackendConfig().type)) {
                instance.getBackend().getFeature(ResourceUsageFeature.class).ifPresent(feature -> feature.getResources().exceptionally(failure -> null));
            }
            return;
        }
        if (now - lastStatusPoll < STATUS_POLL_MS) return;
        lastStatusPoll = now;
        Instance target = instance;
        long requestedAttachment = attachment;
        Thread.ofVirtual().name("Remotely Local Status Poll").start(() -> {
            LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(target);
            if (status == null || !status.ok || !status.knownSession) return;
            ScreenManager.getInstance().execute(() -> {
                if (attached && attachment == requestedAttachment) applyLocalStatus(terminal, status);
            });
        });
    }

    @Override
    public void startRequested(ServerTerminal terminal) {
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
        ReProxyManager.stop(JvmReProxyConnectorCapability.server(instance), null);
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
                    if (!attached || attachment != requestedAttachment) return;
                    InstanceOperation operation = instance.getOperation();
                    if (operation == null || !operation.id().equals(stopOperationId)) return;
                    applyLocalStatus(terminal, status);
                });
            } catch (Exception exception) {
                LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
                ScreenManager.getInstance().execute(() -> {
                    if (!attached || attachment != requestedAttachment || !isCurrentStopRequest(stopOperationId)) return;
                    if (status == null || !status.ok) {
                        LifecycleManager.unconfirmed(instance, stopOperationId, "Process Controller Unavailable");
                        notifyFailure(terminal, "Server Stop Unconfirmed", exception.getMessage());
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
                            notifyFailure(terminal, "Server Stop Failed", exception.getMessage());
                            return;
                        }
                        LifecycleManager.unconfirmed(instance, stopOperationId, "Stop Result Is Unconfirmed");
                        notifyFailure(terminal, "Server Stop Unconfirmed", exception.getMessage());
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
        return !isLocal() || localSessionAvailable;
    }

    @Override
    public boolean beforeStartServerProcess(ServerTerminal terminal) {
        if (!isLocal()) return true;
        if (!localLaunchAllowed.compareAndSet(true, false)) return false;
        return localServerStartIssued.compareAndSet(false, true);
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
        if (lastStartRequested <= 0 || status.startTimeMs >= lastStartRequested) return false;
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
        long requestedAttachment = attachment;
        Thread.ofVirtual().name("Remotely Local Connection Lost").start(() -> {
            LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
            if (status == null || !status.ok || !status.knownSession) return;
            ScreenManager.getInstance().execute(() -> {
                if (attached && attachment == requestedAttachment) applyLocalStatus(terminal, status);
            });
        });
        return true;
    }

    @Override
    public boolean canUseConsoleFallback(ServerTerminal terminal) {
        return instance != null && instance.getBackend() instanceof ReStudioBackend backend && backend.canUseConsoleFallback();
    }

    @Override
    public boolean useConsoleFallback(ServerTerminal terminal) {
        if (!(instance != null && instance.getBackend() instanceof ReStudioBackend backend) || !backend.useConsoleFallback()) return false;
        terminal.enableFakeInput("> ", command -> backend.getExecution().sendCommand(command));
        return true;
    }

    private void applyState(ServerTerminal terminal, InstanceState state) {
        if (state == null) return;
        terminal.acceptPlatformState(state.name());
        if (state == InstanceState.RUNNING && canStartTerminalFromInstanceState(isLocal()) && !terminal.isTerminalReady()) {
            ScreenManager.getInstance().execute(() -> {
                if (!terminal.isTerminalReady()) {
                    terminal.start();
                }
            });
        }
        if (state == InstanceState.STARTING && canStartTerminalFromInstanceState(isLocal()) && !terminal.isTerminalReady()) {
            ScreenManager.getInstance().execute(() -> {
                if (!terminal.isTerminalReady()) terminal.startServerProcess();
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
        if (attached && status != null) status.apply(instance, () -> applyAdmittedLocalStatus(terminal, status));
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
                terminal.acceptPlatformState("running");
                instance.setState(InstanceState.RUNNING);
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
                        ScreenManager.getInstance().execute(() -> attachRunningLocalServer(terminal, operationId));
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
                finishLocalStartGate(terminal, operationId, failure.getMessage());
            } finally {
                localStartGateOperationId.compareAndSet(operationId, "");
            }
        });
    }

    private void finishLocalStartGate(ServerTerminal terminal, String operationId, String message) {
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
            notifyFailure(terminal, "Server Start Failed", detail);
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

    private void attachRunningLocalServer(ServerTerminal terminal, String operationId) {
        if (!isStartOperationCurrent(operationId)) return;
        terminal.acceptPlatformState("running");
        instance.setState(InstanceState.RUNNING);
        attachIfNeeded(terminal);
    }

    private boolean isStartOperationCurrent(String operationId) {
        return instance != null && operationId != null && !operationId.isBlank()
                && LifecycleManager.isActiveOperation(instance, operationId, InstanceOperation.Type.START)
                && instance.getState() != InstanceState.STOPPING
                && !LifecycleManager.isStopPending(instance);
    }

    private void notifyFailure(ServerTerminal terminal, String title, String message) {
        String detail = message == null || message.isBlank() ? "No controller details were provided." : message;
        String key = title + "|" + detail;
        if (key.equals(lastFailureNotice)) return;
        lastFailureNotice = key;
        new Notification(title, detail, Notification.Type.ERROR);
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
                && (status.pid > 0 || status.wrapperPid > 0 || status.serverPid > 0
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
