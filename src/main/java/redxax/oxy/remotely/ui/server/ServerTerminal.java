package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewLease;
import redxax.oxy.remotely.session.TerminalObservation.Status;
import redxax.oxy.remotely.host.ApplicationHost;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.screens.editor.completion.CompletionItem;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconMessage;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.theme.ThemeManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public class ServerTerminal extends TerminalWidget implements ServerTerminalLifecycle {
    private static final ApplicationHost EMPTY_APPLICATION = new ApplicationHost() {
        @Override
        public void setScreen(Screen screen) {
        }

        @Override
        public Screen getCurrentScreen() {
            return null;
        }

        @Override
        public void ensureTextRenderer() {
        }

        @Override
        public MinecraftGameAssets getGameAssets() {
            return MinecraftGameAssets.EMPTY;
        }

        @Override
        public Object getFontIdentifier(String namespace, String path) {
            return null;
        }

        @Override
        public void openParentScreen(Screen currentScreen, Object parent) {
        }

        @Override
        public void setClipboard(String text) {
        }

        @Override
        public boolean shouldCloseRootScreen() {
            return false;
        }

        @Override
        public String getGameVersion() {
            return "";
        }

        @Override
        public String getGameUserName() {
            return "";
        }

        @Override
        public String getGameUUID() {
            return "";
        }
    };
    private static final Pattern ANSI_PATTERN = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern COMPLETION_CONFIRMATION_PATTERN = Pattern.compile("(?i)(?:do you wish to see all|display all)\\s+\\d+\\s+possibilit");
    private static final Pattern COMPLETION_VALUE_PATTERN = Pattern.compile("^([-#?@A-Za-z0-9_~^][#?@A-Za-z0-9_:.+*/~^=,\\-]*)(?:\\s+\\(([^)]*)\\))?$");
    private static final Pattern COMPLETION_DESCRIPTION_PATTERN = Pattern.compile("^\\(([^)]*)\\)$");
    private static final long STATUS_POLL_MS = 2_000;
    private static final long CONNECT_ATTEMPT_COOLDOWN_MS = 3_000;
    private static final long START_GRACE_MS = 90_000;
    private static final long STOP_GRACE_MS = 90_000;
    private static final int MAX_RECONNECT_DELAY_SECONDS = 15;

    private final ServerScreenHost host;
    private final ServerTerminalPlatform platform;
    private final RemotelyServerApi api;
    private final ServerModels.ClientServerView server;
    private final IconMessage stoppedMessage;
    private final IconMessage connectingMessage;
    private final OperationView operationView;
    private final IconMessage reconnectingMessage;
    private final AnimatedButton consoleFallbackButton;
    private final AccessView accessView;
    private ServerTerminalPlatform.Access access;
    private volatile Map<String, RemotelyServerApi.Player> players = Map.of();
    private boolean playersLoaded;
    private boolean playersLoading;
    private long nextPlayersLoad;
    private ViewLease lease;
    private RemotelyConfigStore config;
    private boolean disposed;
    private boolean reconnecting;
    private boolean explicitDisconnect;
    private boolean forceStoppedView;
    private String reconnectReason = "";
    private int reconnectCountdown;
    private int reconnectDelaySeconds = 3;
    private long lastTick;
    private long lastStatusPoll;
    private long lastConnectAttempt;
    private long lastStartRequested;
    private long lastStopRequested;
    private boolean statusRequestInFlight;
    private boolean consoleFallbackVisible;
    private int consoleFallbackY;
    private String state = "stopped";
    private DesiredPower desiredPower = DesiredPower.UNKNOWN;
    private volatile ServerTerminalPlatform.Operation platformOperation;
    private Supplier<ServerTerminalPlatform.Operation> operationSource = () -> null;
    private Runnable operationRefresh = () -> { };
    private long lastOperationPoll;
    private volatile boolean maintenanceOwned;
    private ServerTerminalPlatform.Operation shownOperation;
    private final ServerTerminalPlatform.Operation installation = new ServerTerminalPlatform.Operation("installation", "Preparing Server", "Preparing Java And Server Runtime", "", -1, null, null, true);
    private volatile long retainedOutputGeneration;
    private volatile boolean liveOutputObserved;
    private boolean retainedStoppedPaint;
    private Presentation presentation = Presentation.TERMINAL;
    private IconMessage centeredMessage;

    private enum Presentation {
        TERMINAL,
        ACCESS,
        OPERATION,
        RECONNECTING,
        CONNECTING,
        STOPPED
    }

    private enum DesiredPower {
        UNKNOWN,
        RUNNING,
        STOPPED
    }

    public static ServerTerminal createRetained(ServerScreenHost host, RemotelyServerApi api, ServerModels.ClientServerView server,
                                                int x, int y, int width, int height, TerminalSessionProvider provider) {
        ServerTerminal terminal = new ServerTerminal(host, api, server, x, y, width, height, provider);
        terminal.retainTerminalPaint();
        return terminal;
    }

    public ServerTerminal(ServerScreenHost host, RemotelyServerApi api, ServerModels.ClientServerView server,
                           int x, int y, int width, int height, TerminalSessionProvider provider) {
        this(host, api, server, x, y, width, height, provider, null);
    }

    static ServerTerminal installLog(int x, int y, int width, int height) {
        var terminal = new ServerTerminal(null, null, null, x, y, width, height, null, ServerTerminalPlatform.OUTPUT);
        terminal.retainTerminalPaint();
        terminal.setCursorVisible(false);
        return terminal;
    }

    private ServerTerminal(ServerScreenHost host, RemotelyServerApi api, ServerModels.ClientServerView server,
                           int x, int y, int width, int height, TerminalSessionProvider provider, ServerTerminalPlatform override) {
        super(x, y, width, height, provider);
        this.host = host == null ? ServerScreenHost.of(EMPTY_APPLICATION) : host;
        ServerTerminalPlatform configuredPlatform = override == null ? this.host.terminalPlatform(api, server) : override;
        this.platform = configuredPlatform == null ? ServerTerminalPlatform.NONE : configuredPlatform;
        this.api = api;
        this.server = server;
        setTerminalResponsesEnabled(false);
        setSendExitOnShutdown(false);
        this.stoppedMessage = new IconMessage(0, 0, 64, 64, "Ready When You Are", "zz.png") {
            @Override
            public boolean updatesWhenHidden() {
                return false;
            }
        };
        this.connectingMessage = new IconMessage(0, 0, 64, 64, "Connecting...", "reverse.png");
        this.connectingMessage.setIcon(Identifier.animatedIcon("loadingGreen"));
        this.operationView = new OperationView(() -> shownOperation, this::current, () -> this.host.application().getCurrentScreen());
        this.reconnectingMessage = new IconMessage(0, 0, 64, 64, "Connection Lost\nReconnecting...", "reverse.png");
        this.consoleFallbackButton = AnimatedButton.createRetained(0, 0, 150, 18, "Use WebSocket Console");
        this.consoleFallbackButton.setAction(this::useConsoleFallback);
        this.accessView = new AccessView(platform::access, this::current);
        addOutputListener(this::onTerminalOutput);
        setOnConnectionLost(this::handleConnectionLost);
        platform.configure(this);
    }

    public ServerTerminal(int x, int y, int width, int height, TerminalSessionProvider provider) {
        this(null, null, null, x, y, width, height, provider);
    }

    void bindLease(ViewLease lease, RemotelyConfigStore config) {
        if (this.lease == lease) return;
        if (this.lease != null) throw new IllegalStateException("Terminal View Is Already Bound");
        this.lease = lease;
        this.config = config;
        if (!current()) return;
        platform.attach(this);
        if (platform.followsServerState()) {
            loadRetainedOutput();
            setPtyCompletionProvider(this::buildCompletions);
            loadPlayers();
        }
    }

    public boolean current() { return !disposed && lease != null && lease.current(); }
    public boolean resourcesDue(long now) { return current() && lease.observation().resourcesDue(now); }

    @Override
    protected boolean ptyCompletionEnabled() { return config != null && config.getTerminalCodeSuggestions(); }

    public static void shutdownAll() { }

    @Override
    public void start() {
        if (!current()) return;
        if (platform.access() != null) return;
        if ((platform.followsServerState() && !isRunningState()) || !platform.canAttachTerminal(this)) {
            if (!platform.replacesStatusPolling()) refreshStatus();
            return;
        }
        super.start();
        if (!platform.replacesStatusPolling()) refreshStatus();
    }

    @Override
    public void startServerProcess() {
        if (!current()) return;
        if (!platform.beforeStartServerProcess(this)) return;
        super.startServerProcess();
        if (!platform.replacesStatusPolling()) refreshStatus();
    }

    @Override
    public void stopProcess() {
        retainedOutputGeneration++;
        super.stopProcess();
    }

    @Override
    public void shutdown() {
        if (disposed) return;
        disposed = true;
        retainedOutputGeneration++;
        platform.detach(this);
        super.shutdown();
    }

    @Override
    protected void onLiveOutput() {
        if (liveOutputObserved) return;
        liveOutputObserved = true;
        retainedOutputGeneration++;
    }

    protected final ServerTerminal retainStoppedPaint() {
        retainedStoppedPaint = true;
        return this;
    }

    @Override
    protected boolean livePaint() {
        return liveTerminalPaint() || !retainsTerminalPaint()
                && !(retainedStoppedPaint && !disposed && presentation == Presentation.STOPPED);
    }

    @Override
    protected void prepareContent(int mouseX, int mouseY) {
        access = platform.access();
        ServerTerminalPlatform.Operation operation = currentOperation();
        if (shownOperation != operation) {
            shownOperation = operation;
            invalidatePaint();
        }
        boolean fallback = access == null && !disposed && !isTerminalReady() && platform.canUseConsoleFallback(this);
        Presentation next = terminalPresentation();
        if (presentation != next || consoleFallbackVisible != fallback) {
            presentation = next;
            consoleFallbackVisible = fallback;
            invalidatePaint();
        }
        super.prepareContent(mouseX, mouseY);
        centeredMessage = switch (presentation) {
            case RECONNECTING -> reconnectingMessage;
            case CONNECTING -> connectingMessage;
            case STOPPED -> stoppedMessage;
            default -> null;
        };
        consoleFallbackY = getY() + getHeight() - consoleFallbackButton.getHeight() - 8;
        if (presentation == Presentation.OPERATION) {
            operationView.setPosition(getX(), getY());
            operationView.setWidth(getWidth());
            operationView.setHeight(getHeight());
        } else if (presentation == Presentation.ACCESS) {
            accessView.setPosition(getX(), getY());
            accessView.setWidth(getWidth());
            accessView.setHeight(getHeight());
        } else if (centeredMessage != null) {
            int contentHeight = centeredMessage.getContentHeight();
            int groupHeight = contentHeight + (consoleFallbackVisible ? consoleFallbackButton.getHeight() + 12 : 0);
            int top = getY() + Math.max(0, (getHeight() - groupHeight) / 2);
            centeredMessage.setPosition(getX() + (getWidth() - centeredMessage.getWidth()) / 2, top);
            if (consoleFallbackVisible) consoleFallbackY = top + contentHeight + 12;
        }
        if (consoleFallbackVisible) {
            consoleFallbackButton.setPosition(getX() + (getWidth() - consoleFallbackButton.getWidth()) / 2, consoleFallbackY);
        }
    }

    @Override
    protected boolean rendersTerminalCaret() { return presentation == Presentation.TERMINAL; }

    private Presentation terminalPresentation() {
        if (access != null) return Presentation.ACCESS;
        if (!platform.followsServerState()) return Presentation.TERMINAL;
        if (shouldShowOperationOverlay()) return Presentation.OPERATION;
        boolean hasContent = getHistoryLinesCount() > 0 || getCursorY() > 4;
        if (reconnecting && !hasContent) return Presentation.RECONNECTING;
        if (isRunningState() && !isTerminalReady() && !explicitDisconnect && !forceStoppedView && !hasContent) return Presentation.CONNECTING;
        boolean stopped = !"crashed".equals(state) && !"stopping".equals(state)
                && ("stopped".equals(state) || "offline".equals(state) || desiredPower == DesiredPower.STOPPED
                || forceStoppedView || explicitDisconnect);
        return stopped && (!hasContent || forceStoppedView) ? Presentation.STOPPED : Presentation.TERMINAL;
    }

    @Override
    protected void collectPaintControls(List<Widget> controls) {
        if (presentation == Presentation.ACCESS) controls.add(accessView);
        else if (presentation == Presentation.OPERATION) controls.add(operationView);
        else {
            if (centeredMessage == null) super.collectPaintControls(controls);
            else controls.add(centeredMessage);
            if (consoleFallbackVisible) controls.add(consoleFallbackButton);
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (!maintenanceOwned) pollMaintenance(System.currentTimeMillis());
    }

    void ownMaintenance() { maintenanceOwned = true; }

    @Override
    public boolean updatesWhenHidden() { return !maintenanceOwned; }

    void pollMaintenance(long now) {
        if (!current()) return;
        Presentation previous = terminalPresentation();
        ServerTerminalPlatform.Access previousAccess = access;
        if (now - lastOperationPoll >= STATUS_POLL_MS) {
            lastOperationPoll = now;
            operationRefresh.run();
        }
        platform.tick(this, now);
        if (platform.followsServerState()) loadPlayers();
        access = platform.access();
        if (access == null && !platform.replacesStatusPolling() && now - lastStatusPoll >= STATUS_POLL_MS) {
            lastStatusPoll = now;
            refreshStatus();
        }
        if (reconnecting && now - lastTick >= 1_000) {
            lastTick = now - (now - lastTick) % 1_000;
            reconnectCountdown--;
            if (reconnectCountdown <= 0) {
                reconnecting = false;
                stopProcess();
                if (shouldStartServerProcess()) startServerProcess();
                else start();
            } else {
                reconnectingMessage.setMessage("Connection Lost: " + reconnectReason + "\nReconnecting in " + reconnectCountdown + "s");
            }
        }
        if (maintenanceOwned && (previous != terminalPresentation() || !Objects.equals(previousAccess, access)
                || !Objects.equals(shownOperation, currentOperation()))) FrameSchedule.request();
    }

    @Override
    protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        if (presentation == Presentation.OPERATION) {
            operationView.submitPrepared(context, mouseX, mouseY, 0);
            return;
        }
        if (presentation == Presentation.ACCESS) {
            accessView.submitPrepared(context, mouseX, mouseY, 0);
            return;
        }
        drawTerminalContent(context, mouseX, mouseY);
        if (consoleFallbackVisible) consoleFallbackButton.submitPrepared(context, mouseX, mouseY, 0);
    }

    private void drawTerminalContent(IDrawContext context, int mouseX, int mouseY) {
        if (centeredMessage != null) {
            centeredMessage.submitPrepared(context, mouseX, mouseY, 0);
            return;
        }
        if (consoleFallbackVisible) {
            context.pushScissorState();
            try {
                context.enableScissor(getX(), getY(), getX() + getWidth(), consoleFallbackY - 8);
                super.drawContent(context, mouseX, mouseY);
            } finally {
                context.popScissorState();
            }
        } else {
            super.drawContent(context, mouseX, mouseY);
        }
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (presentation == Presentation.OPERATION) return operationView.mouseClicked(event);
        if (accessView.mouseClicked(event)) return true;
        if (platform.access() != null) return false;
        if (consoleFallbackVisible && platform.canUseConsoleFallback(this) && consoleFallbackButton.mouseClicked(event)) return true;
        return super.mouseClicked(event);
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        return presentation == Presentation.OPERATION ? operationView.keyPressed(event) : super.keyPressed(event);
    }

    static final class OperationView extends AnimatedWidget {
        private static final Pattern PERCENTAGE = Pattern.compile("\\d+%");
        private final Supplier<ServerTerminalPlatform.Operation> source;
        private final BooleanSupplier current;
        private final Supplier<Screen> screen;
        private final IconMessage message = new IconMessage(0, 0, 64, 64, "", "remotely.png");
        private final AnimatedButton resume = AnimatedButton.createRetained(0, 0, 150, 22, "Resume Import");
        private final AnimatedButton cancel = AnimatedButton.createRetained(0, 0, 150, 22, "Cancel Upload");
        private final List<Widget> controls = List.of(message, resume, cancel);
        private ServerTerminalPlatform.Operation shown;

        OperationView(Supplier<ServerTerminalPlatform.Operation> source, BooleanSupplier current, Supplier<Screen> screen) {
            super(0, 0, 0, 0, "");
            this.source = source;
            this.current = current;
            this.screen = screen;
            transparent = true;
            autoSetHovered = false;
            entranceAnimationEnabled = false;
            message.setFadeTextOverflow(true);
            resume.setAccent(ThemeManager.getAccent("nice"));
            resume.setAction(() -> invoke(true));
            cancel.setAction(() -> invoke(false));
        }

        private void invoke(boolean primary) {
            ServerTerminalPlatform.Operation operation = source.get();
            Screen target = screen.get();
            if (!current.getAsBoolean() || operation == null || shown == null || !operation.id().equals(shown.id()) || target == null) return;
            ServerTerminalPlatform.Action action = primary ? operation.resume() : operation.cancel();
            if (action != null) action.run().accept(target);
        }

        @Override protected boolean livePaint() { return false; }

        @Override
        protected void prepareContent(int mouseX, int mouseY) {
            ServerTerminalPlatform.Operation operation = source.get();
            if (operation == null) return;
            if (shown != operation) {
                shown = operation;
                message.setMessage(operationMessage(operation));
                resume.setVisible(operation.resume() != null);
                cancel.setVisible(operation.cancel() != null);
                if (resume.isVisible()) resume.setMessage(operation.resume().label());
                if (cancel.isVisible()) cancel.setMessage(operation.cancel().label());
            }
            int width = Math.max(1, Math.min(620, getWidth() - 24));
            boolean stacked = width < 310 && resume.isVisible() && cancel.isVisible();
            int actions = resume.isVisible() || cancel.isVisible() ? stacked ? 50 : 26 : 0;
            int contentHeight = message.getContentHeight();
            int top = getY() + Math.max(0, (getHeight() - contentHeight - actions) / 2);
            message.setPosition(getX() + (getWidth() - width) / 2, top);
            message.setSize(width, contentHeight);
            top += contentHeight;
            int buttonWidth = Math.min(150, width);
            resume.setWidth(buttonWidth);
            cancel.setWidth(buttonWidth);
            int totalWidth = resume.isVisible() && cancel.isVisible() && !stacked ? buttonWidth * 2 + 8 : buttonWidth;
            int buttonLeft = getX() + (getWidth() - totalWidth) / 2;
            resume.setPosition(buttonLeft, top);
            cancel.setPosition(resume.isVisible() && !stacked ? buttonLeft + buttonWidth + 8 : buttonLeft, stacked ? top + 26 : top);
        }

        private static String operationMessage(ServerTerminalPlatform.Operation operation) {
            String title = operation.title();
            String detail = operation.detail();
            String transfer = operation.transfer();
            StringBuilder text = new StringBuilder(title);
            if (detail != null && !detail.isBlank() && !title.equals(detail.strip())) text.append('\n').append(detail);
            if (!transfer.isBlank()) text.append('\n').append(transfer);
            if (operation.progress() >= 0 && !PERCENTAGE.matcher(text).find()) {
                text.append(transfer.isBlank() ? "\n" : " • ").append(operation.progress()).append('%');
            }
            return text.toString();
        }

        @Override
        protected void prepareChildren(IDrawContext context, int mouseX, int mouseY, float delta) {
            commitPaintChildren(controls);
            for (Widget control : controls) control.advanceOwner(paintOwner(), this, context, mouseX, mouseY, delta);
        }

        @Override protected void childPaintChanged(Widget child) { invalidateComposition(); }

        @Override
        protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            if (shown == null) return;
            for (Widget control : controls) if (control.isVisible()) control.submitPrepared(context, mouseX, mouseY, 0);
        }

        @Override
        public boolean mouseClicked(ReMouseEvent event) {
            if (!current.getAsBoolean()) return false;
            return resume.isVisible() && resume.mouseClicked(event) || cancel.isVisible() && cancel.mouseClicked(event);
        }

        @Override public boolean canBeFocused() { return false; }
    }

    static final class AccessView extends AnimatedWidget {
        private final Supplier<ServerTerminalPlatform.Access> source;
        private final BooleanSupplier current;
        private final IconMessage message = new IconMessage(0, 0, 64, 64, "", "server.png");
        private final AnimatedButton button = AnimatedButton.createRetained(0, 0, 150, 18, "Connect");
        private final List<Widget> controls = List.of(message, button);
        private ServerTerminalPlatform.Access shown;

        AccessView(Supplier<ServerTerminalPlatform.Access> source, BooleanSupplier current) {
            super(0, 0, 0, 0, "");
            this.source = source;
            this.current = current;
            transparent = true;
            autoSetHovered = false;
            entranceAnimationEnabled = false;
            button.setVisible(false);
            button.setAction(() -> {
                ServerTerminalPlatform.Access access = source.get();
                if (current.getAsBoolean() && access == shown && actionable(access)) access.request().run();
            });
        }

        private boolean actionable(ServerTerminalPlatform.Access access) {
            return access != null && access.request() != null && access.action() != null && !access.action().isBlank();
        }

        @Override
        protected boolean livePaint() {
            return false;
        }

        @Override
        protected void prepareContent(int mouseX, int mouseY) {
            ServerTerminalPlatform.Access access = source.get();
            button.setVisible(current.getAsBoolean() && actionable(access));
            if (access == null) {
                if (shown != null) {
                    shown = null;
                    invalidatePaint();
                }
                return;
            }
            if (shown != access) {
                shown = access;
                message.setMessage(access.message());
                message.setIcon(access.icon());
                if (access.action() != null) button.setMessage(access.action());
            }
            int contentHeight = message.getContentHeight();
            int groupHeight = contentHeight + (button.isVisible() ? button.getHeight() + 12 : 0);
            int top = getY() + Math.max(0, (getHeight() - groupHeight) / 2);
            message.setPosition(getX() + (getWidth() - message.getWidth()) / 2, top);
            if (button.isVisible()) {
                button.setPosition(getX() + (getWidth() - button.getWidth()) / 2, top + contentHeight + 12);
            }
        }

        @Override
        protected void prepareChildren(IDrawContext context, int mouseX, int mouseY, float delta) {
            commitPaintChildren(controls);
            for (Widget control : controls) control.advanceOwner(paintOwner(), this, context, mouseX, mouseY, delta);
        }

        @Override
        protected void childPaintChanged(Widget child) {
            invalidateComposition();
        }

        @Override
        protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            if (shown == null) return;
            message.submitPrepared(context, mouseX, mouseY, 0);
            if (button.isVisible()) button.submitPrepared(context, mouseX, mouseY, 0);
        }

        @Override
        public boolean mouseClicked(ReMouseEvent event) {
            return current.getAsBoolean() && shown == source.get() && actionable(shown) && button.isVisible() && button.mouseClicked(event);
        }

        @Override
        public boolean canBeFocused() {
            return false;
        }
    }

    @Override
    public void notifyStartRequested() {
        if (!current()) return;
        if (!platform.followsServerState()) return;
        retainedOutputGeneration++;
        desiredPower = DesiredPower.RUNNING;
        lastStartRequested = System.currentTimeMillis();
        lastStopRequested = 0;
        explicitDisconnect = false;
        forceStoppedView = false;
        reconnecting = false;
        reconnectDelaySeconds = 1;
        state = "starting";
        clearLog();
        broadcastNotice("Start Requested...");
        stopProcess();
        lastConnectAttempt = System.currentTimeMillis();
        platform.startRequested(this);
        if (platform.replacesStatusPolling()) return;
        if (shouldStartServerProcess()) startServerProcess();
        else start();
    }

    @Override
    public void notifyStopRequested() {
        if (!current()) return;
        if (!platform.followsServerState()) return;
        discardPendingInput();
        retainedOutputGeneration++;
        desiredPower = DesiredPower.STOPPED;
        lastStopRequested = System.currentTimeMillis();
        lastStartRequested = 0;
        explicitDisconnect = false;
        forceStoppedView = false;
        reconnecting = false;
        broadcastNotice("Stop Requested...");
        broadcastNotice("Waiting For Shutdown...");
        state = "stopping";
        if (!platform.replacesStatusPolling()) setObservedState(ServerScreenHost.ServerState.STOPPING);
        platform.stopRequested(this);
    }

    @Override
    public boolean isStaleLocalControllerStatus(Object status) {
        return platform.isStaleLocalControllerStatus(status);
    }

    @Override
    public void stopProcessAsync() {
        if (!current()) return;
        platform.stopProcessAsync(this);
    }

    private void onTerminalOutput(String message) {
        if (!current()) return;
        if (!platform.followsServerState() || platform.replacesStatusPolling()) return;
        if (message == null || !message.contains("Server is offline.")) return;
        if (desiredPower == DesiredPower.STOPPED || explicitDisconnect) {
            forceStoppedView = true;
            reconnecting = false;
            stopProcessAsync();
            return;
        }
        handleConnectionLost("Server Is Offline");
    }

    private void refreshStatus() {
        if (api == null || server == null || !current() || statusRequestInFlight) return;
        statusRequestInFlight = true;
        long requestedStart = lastStartRequested;
        long requestedStop = lastStopRequested;
        ViewLease requested = lease;
        long generation = requested.observation().generation();
        Async.supplyAsync(() -> requested.observation().status()).thenCompose(value -> value)
                .whenComplete((value, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                    statusRequestInFlight = false;
                    if (lease != requested || generation != requested.observation().generation() || !current() || failure != null || value == null
                            || requestedStart != lastStartRequested || requestedStop != lastStopRequested) return;
                    Presentation previous = terminalPresentation();
                    applyStatus(value);
                    if (previous != terminalPresentation()) FrameSchedule.request();
                }));
    }

    private void applyStatus(Status value) {
        String observed = value.currentState() == null ? "offline" : value.currentState().trim().toLowerCase(Locale.ROOT);
        boolean stopping = !value.suspended() && !value.installing() && ("running".equals(observed) || "starting".equals(observed))
                && desiredPower == DesiredPower.STOPPED && lastStopRequested > 0
                && System.currentTimeMillis() - lastStopRequested < STOP_GRACE_MS;
        if (stopping) return;
        state = observed;
        if (value.suspended() || value.installing()) {
            desiredPower = value.suspended() ? DesiredPower.STOPPED : DesiredPower.RUNNING;
            forceStoppedView = value.suspended();
            explicitDisconnect = value.suspended();
            setObservedState(value.suspended() ? ServerScreenHost.ServerState.STOPPED : ServerScreenHost.ServerState.INSTALLING);
            if (value.suspended() || value.installing()) stopProcess();
            return;
        }
        if ("running".equals(state) || "starting".equals(state)) {
            desiredPower = DesiredPower.RUNNING;
            explicitDisconnect = false;
            forceStoppedView = false;
            setObservedState("running".equals(state) ? ServerScreenHost.ServerState.RUNNING : ServerScreenHost.ServerState.STARTING);
            if ("running".equals(state)) {
                lastStartRequested = 0;
                lastStopRequested = 0;
            }
            if (!platform.replacesStatusPolling() && !isTerminalReady() && !reconnecting
                    && System.currentTimeMillis() - lastConnectAttempt >= CONNECT_ATTEMPT_COOLDOWN_MS) {
                lastConnectAttempt = System.currentTimeMillis();
                if ("running".equals(state) || "starting".equals(state)) {
                    if (shouldStartServerProcess()) startServerProcess();
                    else start();
                }
            }
            return;
        }
        if ("stopping".equals(state)) {
            desiredPower = DesiredPower.STOPPED;
            reconnecting = false;
            setObservedState(ServerScreenHost.ServerState.STOPPING);
            return;
        }
        if ("offline".equals(state) || "stopped".equals(state) || "crashed".equals(state)) {
            boolean withinStartGrace = desiredPower == DesiredPower.RUNNING && lastStartRequested > 0
                    && System.currentTimeMillis() - lastStartRequested < START_GRACE_MS;
            if (withinStartGrace) {
                state = "starting";
                setObservedState(ServerScreenHost.ServerState.STARTING);
                if (!platform.replacesStatusPolling() && !isTerminalReady() && !reconnecting
                        && System.currentTimeMillis() - lastConnectAttempt >= CONNECT_ATTEMPT_COOLDOWN_MS) {
                    lastConnectAttempt = System.currentTimeMillis();
                    if (shouldStartServerProcess()) startServerProcess();
                    else start();
                }
                return;
            }
            desiredPower = host.terminalRestartsOnCrash(api, server) && "crashed".equals(state)
                    ? DesiredPower.RUNNING : DesiredPower.STOPPED;
            setObservedState("crashed".equals(state) ? ServerScreenHost.ServerState.CRASHED : ServerScreenHost.ServerState.STOPPED);
            if (desiredPower == DesiredPower.RUNNING) {
                explicitDisconnect = false;
                forceStoppedView = false;
            } else {
                explicitDisconnect = true;
                forceStoppedView = true;
                stopProcess();
            }
        }
    }

    private void handleConnectionLost(String reason) {
        if (!current()) return;
        if (platform.connectionLost(this, reason)) return;
        host.application().execute(() -> {
            if (!current()) return;
            if (desiredPower == DesiredPower.STOPPED || explicitDisconnect) {
                reconnecting = false;
                forceStoppedView = true;
                stopProcess();
                return;
            }
            scheduleReconnect(reason == null || reason.isBlank() ? "Disconnected" : reason);
        });
    }

    private void scheduleReconnect(String reason) {
        if (reconnecting || desiredPower == DesiredPower.STOPPED) return;
        reconnecting = true;
        reconnectReason = reason;
        if ("starting".equals(state)) {
            reconnectDelaySeconds = 1;
        }
        reconnectCountdown = Math.max(1, reconnectDelaySeconds);
        reconnectDelaySeconds = Math.min(MAX_RECONNECT_DELAY_SECONDS, reconnectDelaySeconds * 2);
        lastTick = System.currentTimeMillis();
        reconnectingMessage.setMessage("Connection Lost: " + reconnectReason + "\nReconnecting in " + reconnectCountdown + "s");
    }

    private boolean operationActive() {
        return "installing".equals(state);
    }

    private ServerTerminalPlatform.Operation currentOperation() {
        ServerTerminalPlatform.Operation operation = current() ? operationSource.get() : null;
        if (operation == null) operation = platformOperation;
        return operation == null && operationActive() ? installation : operation;
    }

    private boolean shouldShowOperationOverlay() {
        if (shownOperation == null) return false;
        return shownOperation.blocking() || !isTerminalReady() && getHistoryLinesCount() == 0 && getCursorY() <= 4;
    }

    private void setObservedState(ServerScreenHost.ServerState observedState) {
        if (observedState != null && observedState != ServerScreenHost.ServerState.UNKNOWN) {
            host.setState(server, observedState);
            ServerScreenHost.ServerState accepted = host.state(server);
            if (accepted != null && accepted != ServerScreenHost.ServerState.UNKNOWN) acceptPlatformState(accepted.name());
        }
    }

    void setPlatformOperation(ServerTerminalPlatform.Operation operation) {
        if (Objects.equals(platformOperation, operation)) return;
        platformOperation = operation;
        if (maintenanceOwned) FrameSchedule.request();
    }

    public void setOperationSource(Supplier<ServerTerminalPlatform.Operation> source, Runnable refresh) {
        operationSource = Objects.requireNonNull(source);
        operationRefresh = Objects.requireNonNull(refresh);
        operationRefresh.run();
    }

    public boolean importPending() {
        ServerTerminalPlatform.Operation operation = current() ? operationSource.get() : null;
        return operation != null && operation.blocking();
    }

    void acceptPlatformState(String value) {
        if (!platform.followsServerState()) return;
        if (value == null || value.isBlank()) return;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        boolean changed = !normalized.equals(state);
        state = normalized;
        if (maintenanceOwned && changed) FrameSchedule.request();
        if ("running".equals(normalized) || "starting".equals(normalized)) {
            desiredPower = DesiredPower.RUNNING;
            explicitDisconnect = false;
            forceStoppedView = false;
            if ("running".equals(normalized)) lastStartRequested = 0;
            if (!platform.replacesStatusPolling() && !isTerminalReady() && !reconnecting
                    && System.currentTimeMillis() - lastConnectAttempt >= CONNECT_ATTEMPT_COOLDOWN_MS) {
                lastConnectAttempt = System.currentTimeMillis();
                if (shouldStartServerProcess()) startServerProcess();
                else start();
            }
            return;
        }
        if ("stopping".equals(normalized)) {
            desiredPower = DesiredPower.STOPPED;
            reconnecting = false;
            return;
        }
        if ("offline".equals(normalized) || "stopped".equals(normalized) || "crashed".equals(normalized)) {
            desiredPower = "crashed".equals(normalized) && !platform.replacesStatusPolling() && host.terminalRestartsOnCrash(api, server)
                    ? DesiredPower.RUNNING : DesiredPower.STOPPED;
            explicitDisconnect = desiredPower == DesiredPower.STOPPED;
            forceStoppedView = explicitDisconnect;
            reconnecting = false;
        }
    }

    boolean platformDesiredRunning() {
        return desiredPower == DesiredPower.RUNNING;
    }

    void platformStopProcess() {
        stopProcess();
    }

    void platformStopAndShowStopped() {
        reconnecting = false;
        forceStoppedView = true;
        explicitDisconnect = true;
        stopProcess();
    }

    void platformSetDesiredRunning(boolean running) {
        desiredPower = running ? DesiredPower.RUNNING : DesiredPower.STOPPED;
        explicitDisconnect = !running;
        forceStoppedView = !running;
    }

    private boolean isRunningState() {
        return "running".equals(state) || "starting".equals(state);
    }

    private boolean shouldStartServerProcess() {
        return host.terminalStartsServerProcess(api, server);
    }

    private void loadRetainedOutput() {
        if (host == null || server == null || liveOutputObserved) return;
        long generation = retainedOutputGeneration;
        ViewLease requested = lease;
        long observationGeneration = requested.observation().generation();
        Async.supplyAsync(() -> requested.observation().retainedOutput()).thenCompose(value -> value)
                .whenComplete((output, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (lease != requested || observationGeneration != requested.observation().generation() || failure != null
                            || output == null || output.isBlank()) return;
                    tryAppendRetainedOutput(generation, output);
                }));
    }

    private synchronized void tryAppendRetainedOutput(long generation, String output) {
        if (!current() || liveOutputObserved || generation != retainedOutputGeneration || getHistoryLinesCount() != 0) return;
        appendOutput(output);
    }

    private void loadPlayers() {
        if (host == null || server == null || !current() || playersLoaded || playersLoading) return;
        long now = System.currentTimeMillis();
        if (now < nextPlayersLoad) return;
        nextPlayersLoad = now + 5000;
        playersLoading = true;
        ViewLease requested = lease;
        long generation = requested.observation().generation();
        Async.supplyAsync(() -> {
            ServerUiCapabilityProvider provider = host.capabilities(server);
            return provider.availability(server, ServerUiCapabilityProvider.Capability.PLAYERS).available()
                    ? provider.players(server) : Async.<List<RemotelyServerApi.Player>>completed(null);
        }).thenCompose(value -> value).thenApplyAsync(values -> {
            if (values == null) return null;
            Map<String, RemotelyServerApi.Player> prepared = new HashMap<>();
            for (RemotelyServerApi.Player player : values) {
                if (player != null && player.name() != null && !player.name().isBlank()) prepared.put(player.name().toLowerCase(Locale.ROOT), player);
            }
            return Map.copyOf(prepared);
        }).whenComplete((values, failure) -> ScreenManager.getInstance().execute(() -> {
            playersLoading = false;
            if (lease != requested || generation != requested.observation().generation() || !current() || failure != null || values == null) return;
            playersLoaded = true;
            players = values;
        }));
    }

    private List<CompletionItem> buildCompletions(PtyCompletionRequest request) {
        String raw = request.rawOutput();
        if (request.input().isBlank() || raw.isBlank() || raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0
                || COMPLETION_CONFIRMATION_PATTERN.matcher(raw).find()) return List.of();
        String plain = ANSI_PATTERN.matcher(raw).replaceAll(" ");
        String prefix = request.token().toLowerCase(Locale.ROOT);
        Map<String, PtyCandidate> candidates = parseCandidates(plain, prefix, request.input());
        if (candidates.size() < 2) return List.of();
        List<CompletionItem> items = new ArrayList<>(candidates.size());
        for (PtyCandidate candidate : candidates.values()) {
            RemotelyServerApi.Player player = players.get(candidate.value().toLowerCase(Locale.ROOT));
            String detail = candidate.description().isBlank() ? player == null ? "" : "Player" : candidate.description();
            items.add(new CompletionItem(candidate.value(), candidate.value(), detail,
                    player == null ? CompletionItem.Kind.OTHER : CompletionItem.Kind.PLAYER, player == null ? 0 : 100));
        }
        return items;
    }

    private Map<String, PtyCandidate> parseCandidates(String output, String prefix, String input) {
        Map<String, PtyCandidate> candidates = new LinkedHashMap<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.equals(input)) continue;
            String[] columns = line.split("\\s{2,}");
            if (columns.length == 1 && !line.contains("(")) columns = line.split("\\s+");
            for (int i = 0; i < columns.length && candidates.size() < 200; i++) {
                Matcher valueMatcher = COMPLETION_VALUE_PATTERN.matcher(columns[i].trim());
                if (!valueMatcher.matches()) continue;
                String value = valueMatcher.group(1);
                String normalized = value.toLowerCase(Locale.ROOT);
                if (value.length() > 128 || normalized.equals(prefix) || !prefix.isEmpty() && !normalized.startsWith(prefix)) continue;
                String description = valueMatcher.group(2) == null ? "" : valueMatcher.group(2).trim();
                if (description.isEmpty() && i + 1 < columns.length) {
                    Matcher descriptionMatcher = COMPLETION_DESCRIPTION_PATTERN.matcher(columns[i + 1].trim());
                    if (descriptionMatcher.matches()) description = descriptionMatcher.group(1).trim();
                }
                candidates.putIfAbsent(normalized, new PtyCandidate(value, description));
            }
        }
        return candidates;
    }

    private void useConsoleFallback() {
        if (!current()) return;
        if (!platform.useConsoleFallback(this)) return;
        reconnecting = false;
        reconnectReason = "";
        reconnectDelaySeconds = 3;
        stopProcess();
        start();
    }

    private void broadcastNotice(String line) {
        appendOutput(line + System.lineSeparator());
        host.recordTerminalNotice(api, server, line);
    }

    protected static String serverId(ServerModels.ClientServerView server) {
        if (server == null) return "";
        if (server.identifier != null && !server.identifier.isBlank()) return server.identifier;
        return server.uuid == null ? "" : server.uuid;
    }

    private record PtyCandidate(String value, String description) {
    }
}
