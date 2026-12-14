package redxax.oxy.remotely.ui.widgets;
import restudio.rebase.backend.ResourceUsage;
import java.time.Duration;

import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.host.DesktopServerHost;
import redxax.oxy.remotely.network.DesktopNetworkManager;
import redxax.oxy.remotely.network.DesktopNetworkAccess;
import redxax.oxy.remotely.ui.server.ServerIconManager;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.widgets.ServerPlayerEvents.Event;
import restudio.rebase.Rebase;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.feature.ResourceUsageFeature;
import restudio.rebase.hosting.RemoteHost;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceState;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.ExpandableWindowTitleWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.WindowTitleBarRenderer;
import restudio.rescreen.util.Identifier;
import restudio.resync.network.NetworkEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public final class ServerPulseTitleExtension extends ExpandableWindowTitleWidget implements AutoCloseable {
    private record ServerSnapshot(Instance instance, long uptimeMs, double cpuPercent, long memoryBytes, long memoryLimitBytes, List<UnifiedPlayer> players) {
    }

    private static final class PlayerSubscription {
        private final Instance instance;
        private final long generation;
        private Async<PlayerManagerController> binding;
        private PlayerManagerController.PlayerObservation observation;

        private PlayerSubscription(Instance instance, long generation) {
            this.instance = instance;
            this.generation = generation;
        }

        private void close() {
            if (binding != null) binding.cancel();
            if (observation != null) observation.close();
        }
    }

    private static final long INITIAL_REFRESH_DELAY_MS = 4_000L;
    private static final long REFRESH_INTERVAL_MS = 5_000L;
    private static final long DISCOVERY_INTERVAL_MS = 30_000L;
    private static final long EVENT_DURATION_MS = 4_200L;
    private static final float EVENT_EXIT_START = 0.78f;
    private static final int BASE_HEIGHT = 8;
    private static final int EVENT_HEAD_SIZE = 8;
    private static final int EVENT_HEIGHT = 12;
    private static final int EVENT_HORIZONTAL_PADDING = 5;
    private final RemotelyClient client;
    private final DesktopServerHost serverHost;
    private final boolean deferInitialRefresh;
    private boolean initialRefreshScheduled;
    private final BrowserSafeState.BooleanValue refreshing = new BrowserSafeState.BooleanValue();
    private final ServerIconManager iconManager;
    private final Map<UUID, PlayerHead> playerFaces = new HashMap<>();
    private final Map<String, PlayerSubscription> subscriptions = new HashMap<>();
    private final ServerPlayerEvents playerEvents = new ServerPlayerEvents(this::playerScope, this::usesNetworkPlayerEvents, this::updateSnapshotPlayers, event -> invalidatePaint());
    private final Runnable refreshPresentation = this::scheduleRefresh;
    private Consumer<NetworkEvent> networkEventListener;
    private long networkGeneration;
    private final Map<String, MountableButtonWidget> rows = new LinkedHashMap<>();
    private final MountableButtonWidget emptyRow = new MountableButtonWidget.Builder("No Running Servers").description("Statuses update automatically").build();
    private volatile List<ServerSnapshot> snapshots = List.of();
    private volatile boolean closed;
    private long playerSubscriptionGeneration;
    private TaskScheduler.ScheduledTask refreshTimer;
    private Object refreshScope;
    private boolean watchingRefresh;
    private volatile long nextDiscoveryAt;
    private DesktopNetworkManager networkManager;
    private boolean expandedContentVisible;
    private float expandedContentWidth;
    private float expandedContentHeight;
    private float expandedContentOpacity = 1f;

    public ServerPulseTitleExtension(RemotelyClient client, DesktopServerHost serverHost, DesktopNetworkManager networkManager) {
        this(client, serverHost, networkManager, false);
    }

    public ServerPulseTitleExtension(RemotelyClient client, DesktopServerHost serverHost, DesktopNetworkManager networkManager, boolean deferInitialRefresh) {
        super(WindowTitleBarRenderer.BUTTON_WIDTH, WindowTitleBarRenderer.BUTTON_HEIGHT);
        this.client = client;
        this.serverHost = serverHost;
        this.deferInitialRefresh = deferInitialRefresh;
        this.iconManager = new ServerIconManager(client.getComposition().serverIconProvider());
        bindNetworkEvents(networkManager);
        emptyRow.entranceAnimationEnabled = false;
        selectable = true;
        setSelected(true);
    }

    @Override
    protected int getExpandedWidth() {
        int contentWidth = snapshots.stream().limit(8).mapToInt(server -> Math.max(TextRenderer.getWidth(server.instance().getName()),
                TextRenderer.getWidth(serverDescription(server))) + 20).max().orElse(TextRenderer.getWidth("Statuses update automatically") + 20);
        return Math.clamp(contentWidth, 280, 560);
    }

    @Override
    protected int getExpandedHeight() {
        return 10 + Math.clamp(snapshots.size(), 1, 8) * 31;
    }

    @Override
    protected int getRestingWidth(long now) {
        return currentEvents(now).stream().mapToInt(event -> {
            int fullWidth = eventWidth(event);
            return getCollapsedWidth() + Math.round((fullWidth - getCollapsedWidth()) * eventVisibility(event, now));
        }).max().orElse(getCollapsedWidth());
    }

    @Override
    protected int getRestingHeight(long now) {
        List<Event> events = currentEvents(now);
        if (events.isEmpty()) return BASE_HEIGHT;
        return Math.max(BASE_HEIGHT, Math.round(events.stream().map(event -> EVENT_HEIGHT * eventVisibility(event, now)).reduce(0f, Float::sum)));
    }

    @Override
    public void tick() {
        if (closed) return;
        bindNetworkEvents();
        if (!watchingRefresh) {
            watchingRefresh = true;
            ScreenManager.getInstance().addPresentationListener(refreshPresentation);
            scheduleRefresh();
        }
        long now = System.currentTimeMillis();
        playerEvents.tick(now);
        List<Event> events = currentEvents(now);
        if (!playerFaces.isEmpty()) playerFaces.entrySet().removeIf(entry -> {
            for (Event visible : events) if (visible.playerId().equals(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        Event event = events.isEmpty() ? null : events.getFirst();
        schedulePlayerEvents();
        setAccent(ThemeManager.getAccent(event == null ? "default" : event.joined() ? "nice" : "danger"));
        setSelected(true);
        super.tick();
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (closed) return false;
        if (isExpanded()) {
            for (MountableButtonWidget row : rows.values()) {
                if (row.isVisible() && row.isMouseOver(event.x(), event.y()) && row.mouseClicked(event.retarget(row, event.x(), event.y()))) {
                    return event.finish(true);
                }
            }
        }
        return super.mouseClicked(event);
    }

    @Override
    protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        if (closed) return;
        long now = System.currentTimeMillis();
        if (isExpanded()) {
            expandedContentVisible = true;
            expandedContentWidth = renderWidth();
            expandedContentHeight = renderHeight();
            expandedContentOpacity = 1f;
        } else if (getWidth() == getRestingWidth(now) && getHeight() == getRestingHeight(now)) {
            expandedContentVisible = false;
        }
        if (expandedContentVisible) {
            float distance = Math.max(Math.abs(expandedContentWidth - targetWidth), Math.abs(expandedContentHeight - targetHeight));
            float remaining = Math.max(Math.abs(renderWidth() - targetWidth), Math.abs(renderHeight() - targetHeight));
            float opacity = isExpanded() ? 1f : distance == 0f ? 0f : Math.clamp((remaining / distance - 0.25f) / 0.75f, 0f, 1f);
            expandedContentOpacity = Math.min(expandedContentOpacity, opacity);
            if (expandedContentOpacity > 0f) drawExpandedContent(context, mouseX, mouseY, expandedContentOpacity);
            return;
        }
        List<Event> events = currentEvents(now);
        if (!events.isEmpty()) FrameSchedule.animate();
        for (int index = 0; index < events.size(); index++) {
            drawPlayerEvent(context, events.get(index), now, index, events.size());
        }
    }

    private void drawPlayerEvent(IDrawContext context, Event event, long now, int index, int count) {
        float progress = Math.clamp((now - event.createdAt()) / (float) EVENT_DURATION_MS, 0f, 1f);
        float entrance = Math.clamp(progress / 0.16f, 0f, 1f);
        float exit = Math.clamp((progress - EVENT_EXIT_START) / (1f - EVENT_EXIT_START), 0f, 1f);
        float easedEntrance = 1f - (1f - entrance) * (1f - entrance) * (1f - entrance);
        float easedExit = exit * exit * exit;
        float innerHeight = Math.max(1f, (renderHeight() - 2f) / count);
        float innerTop = getY() + 1f + innerHeight * index;
        float raster = Math.max(1f, ScreenManager.getInstance().getGuiScale());
        float offsetX = renderX() - getX();
        float offsetY = renderY() - getY();
        float textY = snap(innerTop + offsetY + (innerHeight - ITextRenderer.fontHeight) / 2f, raster) - offsetY;
        float headY = snap(innerTop + offsetY + (innerHeight - EVENT_HEAD_SIZE) / 2f, raster) - offsetY;
        int contentWidth = eventContentWidth(event);
        float contentOffsetX = -(1f - easedEntrance) * contentWidth + easedExit * contentWidth;
        float contentX = snap(renderX() + renderWidth() - EVENT_HORIZONTAL_PADDING - contentWidth + contentOffsetX, raster) - offsetX;
        context.pushScissorState();
        context.enableScissor(getX() + 1f, innerTop, getX() + renderWidth() - 1f, innerTop + innerHeight);
        context.getMatrices().push();
        context.getMatrices().translate(contentX, textY, 0);
        Identifier face = playerFace(event);
        context.drawPixelArt(face, 0, headY - textY, EVENT_HEAD_SIZE, EVENT_HEAD_SIZE);
        int textX = EVENT_HEAD_SIZE + 4;
        String sign = event.joined() ? "+" : "-";
        context.drawText(sign, textX, 0, ThemeManager.getAccent(event.joined() ? "nice" : "danger").getAccentColor(), false);
        textX += TextRenderer.cachedWidth(sign) + 3;
        context.drawText(eventMessage(event), textX, 0, ThemeManager.getColor(ThemeColor.text), false);
        context.getMatrices().pop();
        context.disableScissor();
        context.popScissorState();
    }

    private static float snap(float value, float raster) {
        return Math.round(value * raster) / raster;
    }

    private void scheduleRefresh() {
        refreshScope = null;
        if (refreshTimer != null) refreshTimer.cancel();
        refreshTimer = null;
        ScreenManager manager = ScreenManager.getInstance();
        if (closed || !manager.presentationActive()) return;
        Object scope = new Object();
        refreshScope = scope;
        Duration initialDelay = deferInitialRefresh && !initialRefreshScheduled
                ? Duration.ofMillis(INITIAL_REFRESH_DELAY_MS) : Duration.ZERO;
        initialRefreshScheduled = true;
        refreshTimer = TaskSchedulers.current().scheduleAtFixedRate(() -> manager.executeQuiet(() -> {
            if (!closed && refreshScope == scope && isVisible()) requestRefresh(System.currentTimeMillis(), scope);
        }), initialDelay, Duration.ofMillis(REFRESH_INTERVAL_MS));
    }

    private void requestRefresh(long now, Object scope) {
        List<Instance> known = knownInstances();
        List<Instance> active = known.stream().filter(instance -> isLifecycleActive(instance.getState())
                || subscriptions.containsKey(instance.getInstanceId()) && shouldProbe(instance)).toList();
        reconcileSubscriptions(active);
        if (!refreshing.compareAndSet(false, true)) return;
        discoverInstances(now).thenCompose(this::collectSnapshots).whenComplete((result, throwable) -> {
            if (!closed && throwable == null && result != null) ScreenManager.getInstance().executeQuiet(() -> {
                if (!closed && refreshScope == scope) applySnapshots(result);
            });
            refreshing.set(false);
        });
    }

    private Async<List<Instance>> discoverInstances(long now) {
        Async<?> discovery = Async.completed(null);
        if (now >= nextDiscoveryAt) {
            nextDiscoveryAt = now + DISCOVERY_INTERVAL_MS;
            if (serverHost.authenticated() && serverHost.restudioInstances().isEmpty()) {
                discovery = AsyncTools.withTimeout(serverHost.restudioServers(), TaskSchedulers.current(), Duration.ofSeconds(8)).exceptionally(ignored -> null);
            }
        }
        return discovery.thenApply(ignored -> knownInstances().stream().filter(this::shouldProbe).toList());
    }

    private List<Instance> knownInstances() {
        InstanceManager manager = Rebase.get().getInstanceManager();
        Map<String, Instance> instances = new LinkedHashMap<>();
        for (Instance instance : manager.getLocalInstances()) addDiscoveredInstance(instances, instance);
        for (RemoteHost host : manager.getRemoteHosts()) {
            for (Instance instance : manager.getRemoteInstances(host)) addDiscoveredInstance(instances, instance);
        }
        for (Instance instance : serverHost.restudioInstances()) instances.put(discoveryKey(instance), instance);
        return List.copyOf(instances.values());
    }

    private void addDiscoveredInstance(Map<String, Instance> instances, Instance instance) {
        if (instance != null) instances.putIfAbsent(discoveryKey(instance), instance);
    }

    private String discoveryKey(Instance instance) {
        BackendConfig config = instance.getBackendConfig();
        String identifier = config != null && config.credentials != null ? config.credentials.get("identifier") : null;
        String type = config == null || config.type == null ? "INSTANCE" : config.type.toUpperCase(Locale.ROOT);
        return identifier == null || identifier.isBlank() ? instance.getInstanceId() : type + ":" + identifier;
    }

    private boolean shouldProbe(Instance instance) {
        if (isLifecycleActive(instance.getState())) return true;
        BackendConfig config = instance.getBackendConfig();
        return config != null && config.type != null && !"LOCAL".equalsIgnoreCase(config.type);
    }

    private Async<List<ServerSnapshot>> collectSnapshots(List<Instance> instances) {
        if (closed) return Async.completed(List.of());
        List<Async<ServerSnapshot>> futures = instances.stream().map(this::collectSnapshot).toList();
        return Async.allOf(futures.toArray(Async[]::new))
                .thenApply(ignored -> futures.stream().map(Async::join).filter(this::isActiveSnapshot).toList());
    }

    private synchronized boolean isActiveSnapshot(ServerSnapshot snapshot) {
        if (closed) return false;
        if (isLifecycleActive(snapshot.instance().getState())) return true;
        boolean hasUsage = snapshot.uptimeMs() > 0 || snapshot.cpuPercent() > 0 || snapshot.memoryBytes() > 0;
        BackendConfig config = snapshot.instance().getBackendConfig();
        if (hasUsage && (config == null || !"RESTUDIO".equalsIgnoreCase(config.type))) snapshot.instance().setState(InstanceState.RUNNING);
        return hasUsage;
    }

    private boolean isLifecycleActive(InstanceState state) {
        return state == InstanceState.RUNNING || state == InstanceState.STARTING || state == InstanceState.STOPPING;
    }

    private Async<ServerSnapshot> collectSnapshot(Instance instance) {
        ResourceUsage empty = emptyUsage();
        return AsyncTools.withTimeout(resourceUsage(instance), TaskSchedulers.current(), Duration.ofSeconds(4)).exceptionally(ignored -> empty)
                .thenApply(usage -> new ServerSnapshot(instance, usage.uptimeMs(), usage.cpuPercent(), usage.memoryBytes(), usage.memoryLimitBytes(), List.of()));
    }

    private Async<ResourceUsage> resourceUsage(Instance instance) {
        ServerBackend backend = isLifecycleActive(instance.getState()) ? instance.getBackend() : instance.currentBackend();
        if (backend == null) return Async.completed(emptyUsage());
        return backend.getFeature(ResourceUsageFeature.class).map(ResourceUsageFeature::getResourcesAsync).orElseGet(() -> Async.completed(emptyUsage()));
    }

    private ResourceUsage emptyUsage() {
        return new ResourceUsage(0, 0, 0, 0, 0, 0, 0);
    }

    private void applySnapshots(List<ServerSnapshot> updated) {
        reconcileSubscriptions(updated.stream().map(ServerSnapshot::instance).toList());
        List<ServerSnapshot> merged = new ArrayList<>();
        for (ServerSnapshot snapshot : updated) {
            String id = snapshot.instance().getInstanceId();
            List<UnifiedPlayer> players = playerEvents.hasPresence(id) ? playerEvents.players(id) : null;
            merged.add(new ServerSnapshot(snapshot.instance(), snapshot.uptimeMs(), snapshot.cpuPercent(), snapshot.memoryBytes(), snapshot.memoryLimitBytes(),
                    players == null ? snapshot.players() : players));
        }
        List<ServerSnapshot> next = List.copyOf(merged);
        if (next.equals(snapshots)) return;
        snapshots = next;
        if (isExpanded() || expandedContentVisible) invalidatePaint();
    }

    private void reconcileSubscriptions(List<Instance> running) {
        Set<String> runningIds = running.stream().map(Instance::getInstanceId).collect(Collectors.toSet());
        List<String> removed = subscriptions.keySet().stream().filter(id -> !runningIds.contains(id)).toList();
        for (String id : removed) {
            playerEvents.forget(id);
            subscriptions.remove(id).close();
        }
        for (Instance instance : running) {
            String id = instance.getInstanceId();
            PlayerSubscription subscription = subscriptions.get(id);
            if (subscription != null && subscription.instance != instance) {
                playerEvents.forget(id);
                subscriptions.remove(id);
                subscription.close();
                subscription = null;
            }
            if (subscription == null) {
                long generation = ++playerSubscriptionGeneration;
                PlayerSubscription created = new PlayerSubscription(instance, generation);
                subscriptions.put(id, created);
                created.binding = PlayerManagerController.getOrCreateAsync(instance, null, null,
                        () -> !closed && subscriptions.get(id) == created);
                created.binding.whenComplete((controller, failure) -> {
                    if (closed || subscriptions.get(id) != created) return;
                    created.binding = null;
                    if (failure != null) {
                        subscriptions.remove(id, created);
                        return;
                    }
                    try {
                        created.observation = controller.observePresence(snapshot -> {
                            PlayerSubscription current = subscriptions.get(id);
                            if (!closed && current == created && current.generation == generation) {
                                playerEvents.accept(id, snapshot, System.currentTimeMillis());
                                schedulePlayerEvents();
                            }
                        });
                        if (closed || subscriptions.get(id) != created) created.close();
                    } catch (RuntimeException error) {
                        subscriptions.remove(id, created);
                        created.close();
                    }
                });
            }
        }
    }

    private String playerScope(String instanceId) {
        DesktopNetworkManager manager = currentNetworkManager();
        if (manager != null) {
            String networkId = manager.getNetworkForInstance(instanceId).map(network -> network.networkId()).orElse("");
            if (!networkId.isBlank()) return "network:" + networkId;
        }
        PlayerSubscription subscription = subscriptions.get(instanceId);
        String networkId = subscription == null ? "" : subscription.instance.getNetworkId();
        return networkId.isBlank() ? "instance:" + instanceId : "network:" + networkId;
    }

    private void bindNetworkEvents() {
        bindNetworkEvents(currentNetworkManager());
    }

    private void bindNetworkEvents(DesktopNetworkManager current) {
        if (closed || current == networkManager) return;
        if (networkManager != null) networkManager.removeRuntimeEventListener(networkEventListener);
        networkManager = current;
        long generation = ++networkGeneration;
        networkEventListener = event -> applyNetworkEvent(current, generation, event);
        if (current != null) current.addRuntimeEventListener(networkEventListener);
    }

    private DesktopNetworkManager currentNetworkManager() {
        return DesktopNetworkAccess.manager(client);
    }

    private boolean usesNetworkPlayerEvents(String scope) {
        if (!scope.startsWith("network:")) return false;
        DesktopNetworkManager manager = currentNetworkManager();
        return manager != null && manager.getRuntimeSnapshot(scope.substring("network:".length())).connected();
    }

    private void applyNetworkEvent(DesktopNetworkManager owner, long generation, NetworkEvent event) {
        ScreenManager.getInstance().executeQuiet(() -> {
            if (closed || networkManager != owner || networkGeneration != generation) return;
            playerEvents.acceptNetwork(event, System.currentTimeMillis());
            schedulePlayerEvents();
        });
    }

    private void schedulePlayerEvents() {
        long next = playerEvents.nextWorkAt();
        if (next != Long.MAX_VALUE) FrameSchedule.deadline(next);
    }

    private void updateSnapshotPlayers(String instanceId, List<UnifiedPlayer> players) {
        if (snapshots.stream().noneMatch(snapshot -> snapshot.instance().getInstanceId().equals(instanceId) && !snapshot.players().equals(players))) return;
        List<ServerSnapshot> updated = snapshots.stream().map(snapshot -> snapshot.instance().getInstanceId().equals(instanceId)
                ? new ServerSnapshot(snapshot.instance(), snapshot.uptimeMs(), snapshot.cpuPercent(), snapshot.memoryBytes(), snapshot.memoryLimitBytes(), players)
                : snapshot).toList();
        snapshots = updated;
        if (isExpanded() || expandedContentVisible) invalidatePaint();
    }

    private List<Event> currentEvents(long now) {
        return playerEvents.currentEvents(now);
    }

    private String formatStatus(ServerSnapshot server) {
        if (server.instance().getState() == InstanceState.STARTING) return "Starting";
        if (server.instance().getState() == InstanceState.STOPPING) return "Stopping";
        long uptimeMs = server.uptimeMs();
        if (uptimeMs <= 0) return "Running";
        long minutes = uptimeMs / 60_000L;
        long hours = minutes / 60L;
        long days = hours / 24L;
        if (days > 0) return days + "d " + hours % 24 + "h";
        if (hours > 0) return hours + "h " + minutes % 60 + "m";
        return Math.max(1, minutes) + "m";
    }

    private String formatMemory(long used, long limit) {
        double usedGb = used / 1_073_741_824.0;
        if (limit <= 0) return String.format(Locale.ROOT, "%.1f GB", usedGb);
        return String.format(Locale.ROOT, "%.1f/%.1f GB", usedGb, limit / 1_073_741_824.0);
    }

    private String formatPlayers(List<UnifiedPlayer> players) {
        if (players.isEmpty()) return "No Players";
        String visible = String.join(", ", players.stream().map(UnifiedPlayer::getName).map(name -> name == null || name.isBlank() ? "Unknown" : name).limit(3).toList());
        return players.size() > 3 ? visible + " +" + (players.size() - 3) : visible;
    }

    private String eventMessage(Event event) {
        return event.name() + (event.joined() ? " Joined" : " Left");
    }

    private int eventWidth(Event event) {
        return EVENT_HORIZONTAL_PADDING * 2 + eventContentWidth(event);
    }

    private int eventContentWidth(Event event) {
        String sign = event.joined() ? "+" : "-";
        return EVENT_HEAD_SIZE + 4 + TextRenderer.cachedWidth(sign) + 3 + TextRenderer.cachedWidth(eventMessage(event));
    }

    private float eventVisibility(Event event, long now) {
        float progress = Math.clamp((now - event.createdAt()) / (float) EVENT_DURATION_MS, 0f, 1f);
        float exit = Math.clamp((progress - EVENT_EXIT_START) / (1f - EVENT_EXIT_START), 0f, 1f);
        return 1f - exit * exit * exit;
    }

    private Identifier playerFace(Event event) {
        PlayerHead head = playerFaces.computeIfAbsent(event.playerId(), ignored -> new PlayerHead());
        head.update(event.name(), event.playerId());
        return head.image();
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        if (watchingRefresh) ScreenManager.getInstance().removePresentationListener(refreshPresentation);
        scheduleRefresh();
        networkGeneration++;
        playerSubscriptionGeneration++;
        if (networkManager != null) networkManager.removeRuntimeEventListener(networkEventListener);
        networkManager = null;
        List<PlayerSubscription> detached = List.copyOf(subscriptions.values());
        subscriptions.clear();
        for (PlayerSubscription subscription : detached) {
            try { subscription.close(); } catch (RuntimeException ignored) { }
        }
        playerFaces.values().forEach(PlayerHead::close);
        playerFaces.clear();
        playerEvents.clear();
        rows.clear();
        snapshots = List.of();
    }

    private String serverDescription(ServerSnapshot server) {
        return formatStatus(server) + " • " + Math.round(server.cpuPercent()) + "% CPU • "
                + formatMemory(server.memoryBytes(), server.memoryLimitBytes()) + " • " + formatPlayers(server.players());
    }

    private void drawExpandedContent(IDrawContext context, int mouseX, int mouseY, float opacity) {
        List<ServerSnapshot> current = snapshots.stream().limit(8).toList();
        synchronizeRows(current);
        context.pushScissorState();
        context.enableScissor(getX() + 2, getY() + 2, getX() + getWidth() - 2, getY() + getHeight() - 2);
        int rowX = getX() + 5;
        int rowWidth = Math.max(1, Math.round(expandedContentWidth) - 10);
        int rowY = getY() + 5;
        if (current.isEmpty()) {
            emptyRow.setActive(false);
            emptyRow.setPosition(rowX, rowY);
            emptyRow.setSize(rowWidth, 28);
            emptyRow.setOpacity(opacity);
            emptyRow.render(context, mouseX, mouseY, 0f);
        } else {
            for (ServerSnapshot server : current) {
                MountableButtonWidget row = rows.get(server.instance().getInstanceId());
                row.setName(server.instance().getName());
                row.setDescription(serverDescription(server));
                row.setAccent(ThemeManager.getDefaultAccent());
                row.setPosition(rowX, rowY);
                row.setSize(rowWidth, 28);
                row.setOpacity(opacity);
                row.render(context, mouseX, mouseY, 0f);
                rowY += 31;
            }
        }
        context.disableScissor();
        context.popScissorState();
    }

    private void synchronizeRows(List<ServerSnapshot> servers) {
        rows.keySet().retainAll(servers.stream().map(server -> server.instance().getInstanceId()).toList());
        for (ServerSnapshot server : servers) {
            rows.computeIfAbsent(server.instance().getInstanceId(), id -> {
                Identifier quickIcon = iconManager.getQuickIconId(server.instance());
                MountableButtonWidget row = new MountableButtonWidget.Builder(server.instance().getName())
                        .icon(quickIcon == null ? Identifier.icon("server.png") : quickIcon)
                        .onClick(() -> openServerDetails(id)).build();
                row.entranceAnimationEnabled = false;
                Consumer<Identifier> updateIcon = icon -> ScreenManager.getInstance().execute(() -> {
                    if (!closed && rows.get(server.instance().getInstanceId()) == row) row.setIcon(icon);
                });
                iconManager.loadIconIdAsync(server.instance(), updateIcon);
                iconManager.loadRemoteIconAsync(server.instance(), () -> {
                    if (!closed) iconManager.loadIconIdAsync(server.instance(), updateIcon);
                });
                return row;
            });
        }
    }

    private void openServerDetails(String id) {
        if (closed) return;
        snapshots.stream().map(ServerSnapshot::instance).filter(instance -> id.equals(instance.getInstanceId())).findFirst()
                .ifPresent(instance -> client.openInstanceInTerminal(ScreenManager.getInstance().getCurrentScreen(), instance));
    }
}
