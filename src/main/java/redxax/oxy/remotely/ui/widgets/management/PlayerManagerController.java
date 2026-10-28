package redxax.oxy.remotely.ui.widgets.management;

import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerPolicies;
import com.google.gson.JsonArray;
import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerActionResult;
import redxax.oxy.remotely.data.player.ControllerPlayerHistory;
import redxax.oxy.remotely.data.player.ReSyncPlayerHistory;

import redxax.oxy.remotely.util.BrowserSafeState;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.player.PlayerStreamStatus;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingUpdate;
import redxax.oxy.remotely.data.integrations.luckperms.ReSyncLuckPermsClient;
import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import redxax.oxy.remotely.data.player.PlayerService;
import redxax.oxy.remotely.data.player.PlayerUpdateBatch;
import redxax.oxy.remotely.data.player.PlayerFiles;
import redxax.oxy.remotely.data.player.management.PlayerManagementService;
import redxax.oxy.remotely.data.player.management.PlayerAnalytics;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.data.player.management.PlayerOperationResult;
import redxax.oxy.remotely.data.player.management.PlayerOperationRouter;
import redxax.oxy.remotely.data.playerdata.PlayerDataManager;
import redxax.oxy.remotely.data.playerdata.PlayerDataSource;
import restudio.rebase.minecraft.player.PlayerItem;
import redxax.oxy.remotely.data.player.action.IActionExecutor;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.source.IPlayerSource;
import redxax.oxy.remotely.session.StreamDataParser;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import redxax.oxy.remotely.ui.server.containers.PlayersContainer;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.util.*;
import java.time.Duration;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.managed.PlayerActionJson;

public class PlayerManagerController {

    public enum LoadState {
        LOADING,
        LOADED,
        UNAVAILABLE,
        FAILED
    }

    public record PlayerListSnapshot(List<UnifiedPlayer> players, boolean baseline, boolean presenceKnown, Set<UUID> onlinePlayers) {
        public PlayerListSnapshot {
            players = List.copyOf(players);
            onlinePlayers = Set.copyOf(onlinePlayers);
        }
        public PlayerListSnapshot(List<UnifiedPlayer> players, boolean baseline, boolean presenceKnown) {
            this(players, baseline, presenceKnown, players.stream().filter(UnifiedPlayer::isOnline).map(UnifiedPlayer::getUuid).collect(Collectors.toSet()));
        }
    }

    public record ActionValue(String uuid, String name, String icon, String command) {
    }

    public record Actions(List<ActionValue> values) {
        public Actions { values = List.copyOf(values); }
    }

    public interface DataSubscription extends AutoCloseable {
        Async<Void> lifetime();
        @Override void close();
    }

    private static final Actions EMPTY_ACTIONS = new Actions(List.of());
    private static final Map<ServerUiCapabilityProvider.ObservationKey, PlayerManagerController> registry = new HashMap<>();

    private volatile Object instance;
    private volatile ServerUiCapabilityProvider capabilities;
    private final Runnable capabilityListener = this::capabilitiesChanged;
    private final Set<PlayersContainer> playerPanes = BrowserSafeState.set();
    private PlayerService playerService;
    private PlayerDataManager playerDataManager;
    private PlayerManagementService playerManagementService;
    private PlayerAnalytics playerAnalytics;

    private IPlayerHistoryProvider historyProvider;

    private boolean listenerRegistered = false;
    private ServerUiCapabilityProvider.ContentPlayerSource standardFileSource;
    private volatile Actions actionSnapshot = EMPTY_ACTIONS;
    private int uiToken = 0;
    private volatile int playerActionsLoadToken = 0;
    private final Set<PlayerWatch> reSyncWatches = new HashSet<>();
    private final Set<HistoryWatch> historyWatches = new HashSet<>();
    private ReSyncFlowClient reSyncWatchClient;
    private final Map<UUID, UnifiedPlayer> operationPlayers = BrowserSafeState.map();
    private final PlayerOperationRouter operationRouter = new PlayerOperationRouter();
    private final List<Consumer<PlayerListSnapshot>> playerListeners = BrowserSafeState.list();
    private final List<PlayerObservation> presenceObservers = BrowserSafeState.list();
    private final List<DemandSource> standardSources = new ArrayList<>();
    private volatile long policyGeneration;
    private PolicyProjection policyProjection;
    private PolicyFailure policyFailure;
    private Async<Void> policyRead;
    private long streamGeneration;
    private DataSource dataSource;
    private DataSource parsingData;
    private List<DataLine> parsingLines;
    private boolean dataChanging;
    private final List<DataLease> dataLeases = new ArrayList<>();
    private volatile boolean playerBaselineActive;
    private volatile boolean nextPlayerSnapshotBaseline;
    private String playerPresenceIdentity = "";
    private volatile LoadState loadState = LoadState.LOADING;
    private volatile String loadFailure = "";
    private volatile ServerUiCapabilityProvider.Availability playerAvailability;
    private UnifiedPlayerSource unifiedPlayerSource;
    private ReSyncPlayerSource reSyncPlayerSource;
    private volatile PlayerSnapshot backendPlayers;
    private final PlayerFiles playerFiles = new PlayerFiles();
    private long whitelistGeneration;
    private volatile long serviceGeneration;
    private Async<Void> fileWrites = Async.completed(null);
    private long fileGeneration;
    private Async<Void> fileRead;
    private long fileReadToken;

    private PlayerManagerController(Object instance) {
        this(instance, defaultCapabilities(instance));
    }

    private PlayerManagerController(Object instance, ServerUiCapabilityProvider capabilities) {
        this.instance = instance;
        this.capabilities = capabilities == null ? ServerUiCapabilityProvider.unavailable() : capabilities;
        this.playerAvailability = this.capabilities.availability(instance, ServerUiCapabilityProvider.Capability.PLAYERS);
        this.capabilities.addCapabilityListener(capabilityListener);
        operationRouter.register("resync", 200, operation -> operation.type() == PlayerOperation.Type.INVENTORY_EDIT && operationPlayers.containsKey(operation.playerId())
                && canEditPlayerInventory(operationPlayers.get(operation.playerId())) && operation.baseRevision() >= 0L, this::executeReSyncOperation);
        operationRouter.register("player-service", 100, operation -> operation.type() != PlayerOperation.Type.INVENTORY_EDIT && isServerRunning()
                && supportsBackendOperation(operation), this::executePlayerServiceOperation);
        operationRouter.register("files", 100, operation -> PlayerFiles.editable(operation.type()) && this.capabilities.serverStopped(this.instance)
                && this.capabilities.playerFilesAvailability(this.instance).available(), this::executeOfflineOperation);
    }

    public static PlayerManagerController getOrCreate(Object instance) {
        return getOrCreate(instance, defaultCapabilities(instance));
    }

    public static PlayerManagerController getOrCreate(Object instance, ServerUiCapabilityProvider capabilities) {
        ServerUiCapabilityProvider selected = (capabilities == null ? defaultCapabilities(instance) : capabilities).owner(instance);
        ServerUiCapabilityProvider.ObservationKey key = selected.observationKey(instance);
        PlayerManagerController controller;
        synchronized (registry) {
            controller = registry.get(key);
            if (controller == null) {
                controller = new PlayerManagerController(instance, selected);
                registry.put(key, controller);
            }
        }
        controller.adoptCapabilities(instance, selected);
        return controller;
    }

    private void adoptCapabilities(Object current, ServerUiCapabilityProvider next) {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) {
                if (next == null || capabilities.sameOwner(next) && capabilities.sameTarget(instance, current)) return;
                capabilities.removeCapabilityListener(capabilityListener);
                instance = current;
                capabilities = next;
                playerAvailability = capabilities.availability(instance, ServerUiCapabilityProvider.Capability.PLAYERS);
                capabilities.addCapabilityListener(capabilityListener);
                if (playerService != null) {
                    uiToken++;
                    initializeService(true, ended);
                    ensureListenerRegistered();
                    syncPlayers();
                }
            }
        } finally {
            completeData(ended);
        }
    }

    private void capabilitiesChanged() {
        ServerUiCapabilityProvider provider = capabilities;
        Object server = instance;
        long generation = serviceGeneration;
        ScreenManager.getInstance().execute(() -> {
            if (provider != capabilities || server != instance || generation != serviceGeneration) return;
            invalidatePolicyRead();
            ServerUiCapabilityProvider.Availability next = capabilities.availability(instance, ServerUiCapabilityProvider.Capability.PLAYERS);
            ServerUiCapabilityProvider.Availability previous = playerAvailability;
            playerAvailability = next;
            if (Objects.equals(previous, next)) {
                updatePlayerDemand();
                syncPlayers();
                return;
            }
            if (playerService != null) reinitializeService();
            else applyAvailability(next);
        });
    }

    private static ServerUiCapabilityProvider defaultCapabilities(Object instance) {
        RemotelyClient client = RemotelyClient.INSTANCE;
        CollaborationGuestTarget guest = client == null || client.collaboration() == null ? null : client.collaboration().guest(instance);
        if (guest != null) return guest.capabilities();
        return client == null || client.getServerUiCapabilityProvider() == null
                ? ServerUiCapabilityProvider.unavailable() : client.getServerUiCapabilityProvider();
    }

    public void reloadProviders() {
        uiToken++;
        ensureServiceInitialized();
        ensureListenerRegistered();
        publishPlayers();
    }

    private void ensureServiceInitialized() {
        if (this.playerService != null && this.playerDataManager != null) return;
        initializeService(false);
    }

    private void reinitializeService() {
        uiToken++;
        initializeService(true);
        ensureListenerRegistered();
        publishPlayers();
    }

    private void ensureListenerRegistered() {
        if (playerService == null || listenerRegistered) return;
        PlayerService source = playerService;
        long generation = serviceGeneration;
        source.addListener(snapshot -> {
            if (source != playerService || generation != serviceGeneration) return;
            int token = uiToken;
            String presenceIdentity = playerPresenceIdentity();
            boolean known = !presenceIdentity.isEmpty();
            boolean baseline = nextPlayerSnapshotBaseline || known && !presenceIdentity.equals(playerPresenceIdentity);
            playerPresenceIdentity = presenceIdentity;
            nextPlayerSnapshotBaseline = false;
            List<UnifiedPlayer> stableSnapshot = snapshot == null ? List.of() : List.copyOf(snapshot);
            PlayerListSnapshot playerSnapshot = new PlayerListSnapshot(stableSnapshot, baseline, known);
            List<PlayerObservation> observers = List.copyOf(presenceObservers);
            ScreenManager.getInstance().execute(() -> {
                if (source != playerService || generation != serviceGeneration) return;
                if (token == uiToken) publishPlayers(source, generation, stableSnapshot);
                for (PlayerObservation observation : observers) observation.accept(playerSnapshot);
                for (Consumer<PlayerListSnapshot> listener : playerListeners) {
                    try {
                        listener.accept(playerSnapshot);
                    } catch (Exception ignored) {
                    }
                }
            });
        });
        listenerRegistered = true;
    }

    private void initializeService(boolean shutdownExisting) {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) { initializeService(shutdownExisting, ended); }
        } finally {
            completeData(ended);
        }
    }

    private void initializeService(boolean shutdownExisting, List<DataEnd> ended) {
        dataChanging = true;
        try {
            replacePlayerService(shutdownExisting, ended);
        } finally {
            dataChanging = false;
        }
        ensureBackgroundDataStream(ended);
    }

    private void replacePlayerService(boolean shutdownExisting, List<DataEnd> ended) {
        playerActionsLoadToken++;
        actionSnapshot = EMPTY_ACTIONS;
        retireDataStream(new IllegalStateException("Server Data Source Changed"), ended);
        retirePolicies();
        if (playerAnalytics != null) playerAnalytics.close();
        playerAnalytics = null;
        synchronized (playerFiles) {
            whitelistGeneration++;
            serviceGeneration++;
            fileGeneration++;
            playerFiles.clear();
        }
        if (shutdownExisting) {
            clearReSyncWatches();
            if (this.playerService != null) this.playerService.shutdown();
            if (this.historyProvider != null) this.historyProvider.shutdown();
            if (this.playerManagementService != null) this.playerManagementService.shutdown();
        }

        this.playerService = new PlayerService();
        this.playerDataManager = new PlayerDataManager();
        standardSources.clear();
        standardFileSource = null;
        unifiedPlayerSource = null;
        reSyncPlayerSource = null;
        listenerRegistered = false;
        Object api = capabilities.playerDataApi(instance);

        ServerUiCapabilityProvider.Availability availability = capabilities.availability(instance, ServerUiCapabilityProvider.Capability.PLAYERS);
        playerAvailability = availability;
        applyAvailability(availability);
        backendPlayers = null;
        unifiedPlayerSource = new UnifiedPlayerSource(capabilities, instance);
        playerService.registerSource(unifiedPlayerSource);
        reSyncPlayerSource = new ReSyncPlayerSource();
        playerService.registerSource(reSyncPlayerSource);
        for (IPlayerSource source : capabilities.supplementalPlayerSources(instance, null)) {
            if (source != null) playerService.registerSource(source);
        }
        for (IActionExecutor executor : capabilities.supplementalPlayerActionExecutors(instance, null)) {
            if (executor != null) playerService.registerExecutor(executor);
        }

        ServerUiCapabilityProvider.HistorySources playerHistory = capabilities.playerHistory(instance, api, null, name -> playerService.getRegistry().getAll().stream()
            .filter(p -> p.getName() != null && p.getName().equalsIgnoreCase(name))
            .map(UnifiedPlayer::getUuid)
            .findFirst().orElse(null)).orElse(null);
        IPlayerHistoryProvider standardHistory = playerHistory == null ? null : playerHistory.provider();
        ReSyncPlayerHistory archive = new ReSyncPlayerHistory(path -> capabilities.listFiles(instance, path), path -> capabilities.readFile(instance, path));
        this.historyProvider = new ControllerPlayerHistory(query -> capabilities.playerHistory(instance, query), () -> backendPlayers, standardHistory, archive);
        playerService.registerSource(archive);

        List<IPlayerSource> standardSources = capabilities.standardPlayerSources(instance, api, null, playerHistory == null ? null : playerHistory.collector());
        for (IPlayerSource source : standardSources) {
            if (source == null) continue;
            if (source instanceof ServerUiCapabilityProvider.ContentPlayerSource contentSource) {
                standardFileSource = contentSource;
                long generation = serviceGeneration;
                contentSource.onContent((name, content) -> {
                    if (contentSource == standardFileSource && generation == serviceGeneration) handleFileUpdate(name, content);
                });
            }
            DemandSource demand = new DemandSource(source);
            this.standardSources.add(demand);
            playerService.registerSource(demand);
        }

        long dataGeneration = serviceGeneration;
        for (PlayerDataSource source : capabilities.playerDataSources(instance, api, () -> dataGeneration == serviceGeneration ? backendPlayers : null)) {
            if (source != null) playerDataManager.registerSource(source);
        }

        if (this.historyProvider != null) this.historyProvider.initialize();
        this.playerManagementService = new PlayerManagementService(playerDataManager, historyProvider, this::getPlayerDossier, this::requestPlayerDossier, this::isReSyncPlayerManagementAvailable);
        if (backendPlayers != null && !backendPlayers.epoch().isBlank()) playerManagementService.invalidateData();
        loadActionsAsync();
        if (policyDemanded()) refreshWhitelist().exceptionally(error -> null);
        if (unifiedPlayerSource == null) refreshPlayerFiles().exceptionally(error -> null);
        syncPlayers();
    }

    private synchronized void clearReSyncWatches() {
        for (PlayerWatch watch : List.copyOf(reSyncWatches)) watch.close();
        for (HistoryWatch watch : List.copyOf(historyWatches)) watch.close();
        reSyncWatchClient = null;
    }

    private synchronized void loadActionsAsync() {
        int loadToken = ++playerActionsLoadToken;
        long generation = serviceGeneration;
        ServerUiCapabilityProvider owner = capabilities;
        owner.readPlayerActions(instance).thenAccept(content -> {
            List<PlayerAction> loadedActions = List.of();
            if (content != null && !content.isEmpty()) {
                try {
                    List<PlayerAction> loaded = PlayerActionJson.read(content);
                    loadedActions = loaded != null ? List.copyOf(loaded) : List.of();
                } catch (Exception e) {
                    loadedActions = List.of();
                }
            }

            applyLoadedActions(loadToken, generation, owner, loadedActions);
        }).exceptionally(e -> {
            applyLoadedActions(loadToken, generation, owner, List.of());
            return null;
        });
    }

    private synchronized void applyLoadedActions(int loadToken, long generation, ServerUiCapabilityProvider owner, List<PlayerAction> loadedActions) {
        if (loadToken != playerActionsLoadToken || generation != serviceGeneration || owner != capabilities) {
            return;
        }
        List<ActionValue> values = loadedActions.stream().map(action -> new ActionValue(action.uuid, action.name, action.icon, action.command)).toList();
        if (!actionSnapshot.values().equals(values)) actionSnapshot = new Actions(values);
        ScreenManager.getInstance().execute(() -> {
            if (loadToken != playerActionsLoadToken || generation != serviceGeneration || owner != capabilities) {
                return;
            }
            publishPlayers();
        });
    }

    public void setUiBindings(PlayersContainer container, TerminalWidget terminalWidget) {
        if (container != null) playerPanes.add(container);
        ensureServiceInitialized();
        ensureListenerRegistered();
        publishPlayers();
        updatePlayerDemand();
    }

    public void releaseUiBinding(PlayersContainer pane) {
        playerPanes.remove(pane);
        updatePlayerDemand();
    }

    private void updatePlayerDemand() {
        boolean demanded = presenceDemanded();
        for (DemandSource source : standardSources) source.setDemand(policyDemanded() && !capabilities.residentPlayers(instance));
        if (!policyDemanded()) {
            stopBackgroundDataStream();
            retirePolicies();
        }
        if (unifiedPlayerSource != null) unifiedPlayerSource.setDemand(demanded);
        if (reSyncPlayerSource != null) reSyncPlayerSource.setDemand(demanded);
        if (policyDemanded() && capabilities.residentPlayers(instance)) observePolicies();
        ensureBackgroundDataStream();
    }

    private boolean policyDemanded() {
        return !playerPanes.isEmpty() || !playerListeners.isEmpty();
    }

    private boolean presenceDemanded() {
        return policyDemanded() || !presenceObservers.isEmpty();
    }

    public final class PlayerObservation implements AutoCloseable {
        private final Consumer<PlayerListSnapshot> listener;
        private boolean closed;

        private PlayerObservation(Consumer<PlayerListSnapshot> listener) {
            this.listener = listener;
        }

        private synchronized void accept(PlayerListSnapshot snapshot) {
            if (closed) return;
            try { listener.accept(snapshot); } catch (RuntimeException ignored) { }
        }

        @Override
        public void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            presenceObservers.remove(this);
            updatePlayerDemand();
        }
    }

    public PlayerObservation observePresence(Consumer<PlayerListSnapshot> listener) {
        PlayerObservation observation = new PlayerObservation(Objects.requireNonNull(listener));
        presenceObservers.add(observation);
        try {
            ensureServiceInitialized();
            ensureListenerRegistered();
            observation.accept(new PlayerListSnapshot(playerService.getRegistry().getAll(), true, !playerPresenceIdentity().isEmpty()));
            updatePlayerDemand();
            return observation;
        } catch (RuntimeException failure) {
            observation.close();
            throw failure;
        }
    }

    private final class DemandSource implements IPlayerSource {
        private final IPlayerSource source;
        private boolean enabled;
        private boolean active;

        private DemandSource(IPlayerSource source) { this.source = source; }
        @Override public void init(PlayerService service) { source.init(service); }
        @Override public void enable() { enabled = true; setDemand(policyDemanded() && !capabilities.residentPlayers(instance)); }
        @Override public void disable() { enabled = false; setDemand(false); }
        @Override public void refresh() { if (active) source.refresh(); }
        @Override public int getPriority() { return source.getPriority(); }

        private void setDemand(boolean value) {
            value &= enabled;
            if (active == value) return;
            active = value;
            if (value) {
                try { source.enable(); }
                catch (RuntimeException failure) {
                    active = false;
                    throw failure;
                }
            } else source.disable();
        }
    }

    public void handleFileUpdate(String fileName, String content) {
        String name = fileName == null ? "" : fileName.substring(fileName.lastIndexOf('/') + 1);
        if (capabilities.residentPlayers(instance) && List.of("server.properties", "ops.json", "banned-players.json", "banned-ips.json", "whitelist.json", "usercache.json").contains(name)) {
            invalidatePolicyRead();
            if (policyDemanded()) refreshPolicies().exceptionally(error -> null);
            return;
        }
        if (List.of("ops.json", "banned-players.json", "banned-ips.json").contains(name)) {
            try {
                synchronized (playerFiles) {
                    fileGeneration++;
                    playerFiles.accept(name, true, content);
                    if (playerService != null) playerFiles.project(playerService);
                }
            } catch (RuntimeException failure) {
                ScreenManager.getInstance().execute(() -> new Notification("Player File Error", failure.getMessage(), Notification.Type.ERROR));
            }
        }
        if (fileName != null && (fileName.endsWith("/server.properties") || fileName.equals("server.properties")
                || fileName.endsWith("/whitelist.json") || fileName.equals("whitelist.json"))) {
            synchronized (playerFiles) {
                boolean properties = fileName.endsWith("server.properties");
                String accepted = properties ? playerFiles.snapshot().properties() : playerFiles.snapshot().content();
                if (!Objects.equals(accepted, content)) {
                    whitelistGeneration++;
                    try {
                        if (properties) playerFiles.properties(content);
                        else playerFiles.members(content);
                    } catch (RuntimeException failure) {
                        playerFiles.clearWhitelist();
                    }
                }
            }
            syncPlayers();
            if (fileName.endsWith("server.properties") && isWhitelistEnabled() && !playerFiles.snapshot().ready()) {
                refreshWhitelist().exceptionally(error -> null);
            }
        }
        if (standardFileSource != null) {
            standardFileSource.updateFromContent(fileName, content);
        }
    }

    public void fullRefresh() {
        ensureServiceInitialized();
        updatePlayerDemand();
        if (unifiedPlayerSource == null) refreshPlayerFiles().exceptionally(error -> null);
        syncPlayers();
        refreshWhitelist().exceptionally(error -> null);
        capabilities.preparePlayerSources(instance);
        ServerUiCapabilityProvider.Availability availability = capabilities.availability(instance, ServerUiCapabilityProvider.Capability.PLAYERS);
        playerAvailability = availability;
        if (!availability.available()) {
            applyAvailability(availability);
            if (isCapabilityLoading(availability)) capabilities.refresh(instance).exceptionally(error -> null);
        } else if (unifiedPlayerSource != null) {
            setLoadState(LoadState.LOADING, "");
        } else {
            setLoadState(LoadState.LOADED, "");
        }
        playerService.refreshSources();
    }

    public LoadState getLoadState() {
        return loadState;
    }

    public String getLoadFailure() {
        return loadFailure;
    }

    public ReSyncLuckPermsClient getLuckPermsClient() {
        FlowManager flowManager = RemotelyClient.INSTANCE != null ? RemotelyClient.INSTANCE.getFlowManager() : null;
        String serverId = getReSyncServerId();
        if (flowManager == null || serverId == null || serverId.isBlank() || !flowManager.isFlowClientConnected(serverId)) {
            return null;
        }
        ReSyncFlowClient client = flowManager.ensureFlowClient(serverId);
        return client == null ? null : client.luckPerms();
    }

    public Actions playerActionsSnapshot() {
        return actionSnapshot;
    }

    public List<PlayerAction> getPlayerActions() {
        List<PlayerAction> result = new ArrayList<>();
        for (ActionValue value : actionSnapshot.values()) {
            PlayerAction action = new PlayerAction(value.name(), value.icon(), value.command());
            action.uuid = value.uuid();
            result.add(action);
        }
        return result;
    }

    public int getOnlinePlayerCount() {
        if (playerService == null) {
            return 0;
        }
        return (int) playerService.getRegistry().getAll().stream().filter(UnifiedPlayer::isOnline).count();
    }

    public List<UnifiedPlayer> getOnlinePlayers() {
        if (playerService == null) {
            return List.of();
        }
        return playerService.getRegistry().getAll().stream().filter(UnifiedPlayer::isOnline).toList();
    }

    private String playerPresenceIdentity() {
        PlayerSnapshot backend = backendPlayers;
        if (backend != null && backend.complete() && backend.presenceCurrent(System.currentTimeMillis())) {
            return "controller:" + backend.owner() + ":" + backend.epoch() + ":" + backend.generation();
        }
        ReSyncPlayerSource source = reSyncPlayerSource;
        if (source != null && source.complete && source.owner != null && source.owner.isPlayerRosterCurrent(getReSyncServerId())) {
            return "resync:" + source.binding;
        }
        return "";
    }

    public void addPlayerListener(Consumer<PlayerListSnapshot> listener) {
        if (listener == null || playerListeners.contains(listener)) return;
        playerListeners.add(listener);
        ensureServiceInitialized();
        ensureListenerRegistered();
        listener.accept(new PlayerListSnapshot(List.copyOf(playerService.getRegistry().getAll()), true, !playerPresenceIdentity().isEmpty()));
        updatePlayerDemand();
        playerService.refreshSources();
        ensureBackgroundDataStream();
    }

    public void removePlayerListener(Consumer<PlayerListSnapshot> listener) {
        playerListeners.remove(listener);
        updatePlayerDemand();
    }

    public void refreshPlayerSnapshots() {
        ensureServiceInitialized();
        ensureListenerRegistered();
        if (unifiedPlayerSource != null) unifiedPlayerSource.refresh();
        if (reSyncPlayerSource != null) reSyncPlayerSource.refresh();
        if (policyDemanded()) {
            if (capabilities.residentPlayers(instance)) refreshPolicies().exceptionally(error -> null);
            else playerService.refreshSources();
        }
        ensureBackgroundDataStream();
    }

    public void beginPlayerBaseline() {
        ensureServiceInitialized();
        if (playerBaselineActive) return;
        playerBaselineActive = true;
        playerService.beginNotificationBatch();
    }

    public void endPlayerBaseline() {
        if (!playerBaselineActive || playerService == null) return;
        playerBaselineActive = false;
        nextPlayerSnapshotBaseline = true;
        playerService.endNotificationBatch();
    }

    public DataSubscription observeData(BiConsumer<Integer, String> listener) {
        Objects.requireNonNull(listener);
        ensureServiceInitialized();
        ensureListenerRegistered();
        DataLease lease = new DataLease(listener);
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) {
                if (dataLeases.size() >= 64) throw new IllegalStateException("Too Many Server Data Observers");
                dataLeases.add(lease);
                if (dataSource != null && !dataSource.retiring && !dataSource.settled && dataSource.current()) lease.source = dataSource;
                ensureBackgroundDataStream(ended);
            }
        } finally {
            completeData(ended);
        }
        return lease;
    }

    private boolean dataDemanded() {
        return !dataLeases.isEmpty() || policyDemanded() && !capabilities.residentPlayers(instance) && isServerRunning();
    }

    private void ensureBackgroundDataStream() {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) { ensureBackgroundDataStream(ended); }
        } finally {
            completeData(ended);
        }
    }

    private void ensureBackgroundDataStream(List<DataEnd> ended) {
        if (dataChanging) return;
        if (dataSource != null) {
            if (!dataSource.retiring && !dataSource.current()) retireDataStream(new IllegalStateException("Server Data Source Changed"), ended);
            return;
        }
        if (!dataDemanded()) return;
        Optional<ServerUiCapabilityProvider.DataStream> feature;
        try { feature = capabilities.dataStream(instance); }
        catch (RuntimeException failure) { endDataLeases(null, failure, ended); return; }
        if (feature.isEmpty()) {
            endDataLeases(null, new UnsupportedOperationException("Server Data Stream Is Unavailable"), ended);
            return;
        }
        DataSource source = new DataSource(feature.get());
        if (!source.current()) {
            endDataLeases(null, new IllegalStateException("Server Data Source Changed"), ended);
            return;
        }
        dataSource = source;
        for (DataLease lease : dataLeases) {
            lease.source = source;
            lease.baseline = true;
        }
        String root = source.stream.root();
        if (root == null) root = capabilities.serverDataRoot(instance);
        if (root == null) root = "";
        root = root.replace('\\', '/');
        String prefix = root.isBlank() || root.endsWith("/") ? root : root + "/";
        List<String> preLoadFiles = List.of("server.properties", "ops.json", "banned-players.json", "banned-ips.json", "whitelist.json", "usercache.json").stream()
                .map(file -> prefix + file).toList();
        source.opening = true;
        try {
            source.stream.streamData(prefix + "logs/latest.log", preLoadFiles,
                    (line, text) -> ScreenManager.getInstance().execute(() -> acceptData(source, line, text)))
                    .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> settleData(source, failure)));
        } catch (RuntimeException failure) {
            source.settled = true;
            source.failure = failure;
        } finally {
            source.opening = false;
        }
        if (source.retiring) stopDataSource(source, ended);
        finishDataSource(source, ended);
    }

    private void acceptData(DataSource source, Integer number, String text) {
        List<DataEnd> ended = new ArrayList<>();
        List<DataLine> lines = new ArrayList<>();
        try {
            synchronized (this) {
                if (dataSource != source || source.retiring) return;
                if (!source.current()) {
                    retireDataStream(new IllegalStateException("Server Data Source Changed"), ended);
                    return;
                }
                if ("[REMOTELY_PLAYER_BASELINE_START]".equals(text == null ? null : text.trim())) source.baseline = true;
                parsingData = source;
                parsingLines = lines;
                source.line = text;
                try { source.parser.accept(number, text); }
                finally { parsingData = null; parsingLines = null; source.line = null; }
                if ("[REMOTELY_PLAYER_BASELINE_END]".equals(text == null ? null : text.trim())) source.baseline = false;
            }
        } finally {
            completeData(ended);
        }
        for (DataLine line : List.copyOf(lines)) publishData(line);
    }

    private void settleData(DataSource source, Throwable failure) {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) {
                source.settled = true;
                source.failure = failure;
                finishDataSource(source, ended);
            }
        } finally {
            completeData(ended);
        }
    }

    private void finishDataSource(DataSource source, List<DataEnd> ended) {
        if (dataSource != source || !source.settled || source.opening || source.stopping) return;
        endPlayerBaseline();
        dataSource = null;
        endDataLeases(source, source.failure, ended);
        if (source.retiring && dataDemanded() || dataLeases.stream().anyMatch(lease -> lease.source == null)) ensureBackgroundDataStream(ended);
    }

    private void endDataLeases(DataSource source, Throwable failure, List<DataEnd> ended) {
        List<DataLease> selected = dataLeases.stream().filter(lease -> source == null || lease.source == source).toList();
        dataLeases.removeAll(selected);
        for (DataLease lease : selected) {
            lease.closed = true;
            ended.add(new DataEnd(lease, failure));
        }
    }

    private void completeData(List<DataEnd> ended) {
        for (DataEnd end : List.copyOf(ended)) {
            if (end.failure() == null) end.lease().completion.complete(null);
            else end.lease().completion.fail(end.failure());
        }
    }

    private void stopBackgroundDataStream() {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) { stopBackgroundDataStream(ended); }
        } finally {
            completeData(ended);
        }
    }

    private void stopBackgroundDataStream(List<DataEnd> ended) {
        if (!dataDemanded()) retireDataStream(null, ended);
    }

    private void retireDataStream(Throwable failure, List<DataEnd> ended) {
        DataSource source = dataSource;
        if (source != null) source.retiring = true;
        if (failure != null) endDataLeases(null, failure, ended);
        if (source == null) return;
        endPlayerBaseline();
        stopDataSource(source, ended);
    }

    private void stopDataSource(DataSource source, List<DataEnd> ended) {
        if (source.opening || source.stopRequested || source.settled) return;
        source.stopRequested = true;
        source.stopping = true;
        try { source.stream.stopStream(); }
        catch (RuntimeException failure) { endDataLeases(source, failure, ended); }
        finally { source.stopping = false; }
        finishDataSource(source, ended);
    }

    private record DataEnd(DataLease lease, Throwable failure) { }

    private record DataLine(DataSource source, ServerUiCapabilityProvider provider, Object server, int number, String line,
                            String output, boolean baseline, List<DataLease> recipients) { }

    private final class DataSource {
        private final long ticket = ++streamGeneration;
        private final long generation = serviceGeneration;
        private final ServerUiCapabilityProvider provider = capabilities;
        private final Object server = instance;
        private final ServerUiCapabilityProvider.DataStream stream;
        private final StreamDataParser parser = new StreamDataParser(PlayerManagerController.this);
        private String line;
        private boolean baseline;
        private boolean opening;
        private boolean retiring;
        private boolean stopRequested;
        private boolean stopping;
        private boolean settled;
        private Throwable failure;

        private DataSource(ServerUiCapabilityProvider.DataStream stream) { this.stream = stream; }

        private boolean current() {
            return ticket == streamGeneration && generation == serviceGeneration && provider == capabilities && server == instance && stream.current();
        }
    }

    private final class DataLease implements DataSubscription {
        private final BiConsumer<Integer, String> listener;
        private final Async<Void> completion = Async.pending();
        private final Async<Void> lifetime = Async.pending();
        private DataSource source;
        private boolean baseline;
        private boolean closed;

        private DataLease(BiConsumer<Integer, String> listener) {
            this.listener = listener;
            lifetime.onCancel(this::close);
            completion.whenComplete((ignored, failure) -> {
                if (failure == null) lifetime.complete(null);
                else lifetime.fail(failure);
            });
        }

        @Override public Async<Void> lifetime() { return lifetime; }

        @Override
        public void close() {
            List<DataEnd> ended = new ArrayList<>();
            try {
                synchronized (PlayerManagerController.this) {
                    if (closed) return;
                    closed = true;
                    dataLeases.remove(this);
                    ended.add(new DataEnd(this, null));
                    stopBackgroundDataStream(ended);
                }
            } finally {
                completeData(ended);
            }
        }
    }

    public void refreshPlayerActions() {
        loadActionsAsync();
    }

    public IPlayerHistoryProvider getHistoryProvider() { return historyProvider; }

    public PlayerDataManager getPlayerDataManager() {
        return playerDataManager;
    }

    public PlayerManagementService getPlayerManagementService() {
        ensureServiceInitialized();
        return playerManagementService;
    }

    public PlayerAnalytics getPlayerAnalytics() {
        ensureServiceInitialized();
        if (playerAnalytics == null) playerAnalytics = new PlayerAnalytics(historyProvider, this::getPlayerDossier, this::requestPlayerDossier, this::isReSyncPlayerManagementAvailable,
                (person, force) -> getPlayerManagementService().statistics(person.id(), person.name(), person.online(), force));
        return playerAnalytics;
    }

    public Object getInstance() {
        return instance;
    }

    public String getServerName() {
        return capabilities.serverName(instance);
    }

    public void handleLogOutput(int lineNumber, String line) {
        DataLine notice;
        synchronized (this) {
            DataSource source = parsingData;
            if (source != null && !currentData(source)) return;
            notice = new DataLine(source, capabilities, instance, lineNumber, line, source == null ? line : source.line,
                    source != null && source.baseline, List.copyOf(dataLeases));
            if (source != null) {
                parsingLines.add(notice);
                return;
            }
        }
        publishData(notice);
    }

    private boolean currentData(DataSource source) {
        return dataSource == source && !source.retiring && !source.settled && source.current();
    }

    private void publishData(DataLine notice) {
        synchronized (this) {
            if (notice.source() != null && !currentData(notice.source()) || notice.provider() != capabilities || notice.server() != instance) return;
        }
        notice.provider().logOutput(notice.server(), notice.number(), notice.line());
        if (notice.source() == null || notice.line() == null || "[REMOTELY_PLAYER_BASELINE_START]".equals(notice.line())
                || "[REMOTELY_PLAYER_BASELINE_END]".equals(notice.line())) return;
        for (DataLease lease : notice.recipients()) {
            synchronized (this) {
                if (!currentData(notice.source()) || notice.provider() != capabilities || notice.server() != instance) return;
                if (lease.closed || lease.source != notice.source() || !dataLeases.contains(lease) || notice.baseline() && !lease.baseline) continue;
            }
            try { lease.listener.accept(notice.number(), notice.output()); }
            catch (RuntimeException failure) {
                List<DataEnd> ended = new ArrayList<>();
                try {
                    synchronized (this) {
                        if (!lease.closed && dataLeases.remove(lease)) {
                            lease.closed = true;
                            ended.add(new DataEnd(lease, failure));
                            stopBackgroundDataStream(ended);
                        }
                    }
                } finally {
                    completeData(ended);
                }
            }
        }
    }

    public ServerUiCapabilityProvider.Availability playersAvailability() {
        return capabilities.availability(instance, ServerUiCapabilityProvider.Capability.PLAYERS);
    }

    private void applyAvailability(ServerUiCapabilityProvider.Availability availability) {
        if (availability != null && availability.available() || isCapabilityLoading(availability)) {
            setLoadState(LoadState.LOADING, "");
            return;
        }
        String reason = availability == null || availability.reason().isBlank()
                ? "Player Management Is Unavailable" : availability.reason();
        setLoadState(LoadState.UNAVAILABLE, reason);
    }

    private boolean isCapabilityLoading(ServerUiCapabilityProvider.Availability availability) {
        return availability != null && "Server Capabilities Are Loading".equals(availability.reason());
    }

    private void unifiedPlayersLoaded(UnifiedPlayerSource source) {
        if (source != unifiedPlayerSource) return;
        synchronized (playerFiles) {
            if (policyFailure != null && !policyFailure.matches(capabilities, instance, serviceGeneration, backendPlayers)) policyFailure = null;
            setLoadState(LoadState.LOADED, policyFailure == null ? "" : policyFailure.message());
        }
    }

    private void unifiedPlayersFailed(UnifiedPlayerSource source, Throwable failure) {
        if (source != unifiedPlayerSource) return;
        Throwable cause = failure;
        while (cause != null && cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String reason = cause == null || cause.getMessage() == null || cause.getMessage().isBlank()
                ? "Could Not Load Players" : cause.getMessage();
        setLoadState(LoadState.FAILED, reason);
    }

    private void setLoadState(LoadState state, String failure) {
        String reason = failure == null ? "" : failure;
        if (loadState == state && Objects.equals(loadFailure, reason)) return;
        loadState = state;
        loadFailure = reason;
        ScreenManager.getInstance().execute(() -> {
            publishPlayers();
        });
    }

    public String getReSyncServerId() {
        return capabilities.reSyncServerId(instance);
    }

    public void requestPlayerDossier(UUID playerId) {
        if (playerId == null || !isReSyncPlayerManagementAvailable()) return;
        RemotelyClient.INSTANCE.getFlowManager().requestPlayerDossier(getReSyncServerId(), playerId);
    }

    public boolean isReSyncPlayerManagementAvailable() {
        FlowManager flowManager = RemotelyClient.INSTANCE != null ? RemotelyClient.INSTANCE.getFlowManager() : null;
        String serverId = getReSyncServerId();
        return flowManager != null && serverId != null && !serverId.isBlank() && flowManager.isPlayerTrackingConnected(serverId);
    }

    public PlayerStreamStatus playerStreamStatus() {
        FlowManager manager = RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
        String serverId = getReSyncServerId();
        ReSyncFlowClient client = manager == null || serverId == null || serverId.isBlank() ? null : manager.ensureReSyncFlowClient(serverId);
        return client == null ? PlayerStreamStatus.EMPTY : client.playerStreamStatus();
    }

    public synchronized AutoCloseable watchPlayer(UUID playerId) {
        if (playerId == null) return () -> {};
        PlayerWatch watch = new PlayerWatch(playerId);
        reSyncWatches.add(watch);
        syncReSyncWatches();
        watch.bind(reSyncWatchClient);
        return watch;
    }

    public synchronized AutoCloseable watchHistory(UUID player, Set<String> categories) {
        HistoryWatch watch = new HistoryWatch(player, Set.copyOf(categories));
        historyWatches.add(watch);
        syncReSyncWatches();
        watch.bind(reSyncWatchClient);
        return watch;
    }

    ReSyncFlowClient playerVisualClient() {
        FlowManager manager = RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
        ReSyncFlowClient client = manager == null || !isReSyncPlayerManagementAvailable() ? null : manager.ensureFlowClient(getReSyncServerId());
        return client != null && client.supportsPlayerVisuals() ? client : null;
    }

    private synchronized void syncReSyncWatches() {
        FlowManager manager = RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
        ReSyncFlowClient next = manager == null || !isReSyncPlayerManagementAvailable() ? null : manager.ensureFlowClient(getReSyncServerId());
        if (historyProvider != null) historyProvider.streaming(!historyWatches.isEmpty() && next != null && next.supportsPlayerHistory()
                && historyWatches.stream().allMatch(watch -> watch.ready && watch.source == next));
        if (next == reSyncWatchClient) return;
        reSyncWatchClient = next;
        for (PlayerWatch watch : reSyncWatches) watch.bind(next);
        for (HistoryWatch watch : historyWatches) watch.bind(next);
    }

    private final class HistoryWatch implements AutoCloseable {
        private final UUID player;
        private final Set<String> categories;
        private volatile ReSyncFlowClient source;
        private AutoCloseable lease;
        private volatile long binding;
        private volatile boolean closed;
        private volatile boolean ready;

        private HistoryWatch(UUID player, Set<String> categories) {
            this.player = player;
            this.categories = categories;
        }

        private void bind(ReSyncFlowClient next) {
            if (closed || source == next) return;
            long ticket = ++binding;
            ready = false;
            if (lease != null) {
                try { lease.close(); } catch (Exception ignored) { }
            }
            source = next;
            lease = next == null ? null : next.watchPlayerHistory(player, categories, update -> ScreenManager.getInstance().execute(() -> {
                if (closed || ticket != binding || source != next || next != reSyncWatchClient || playerAnalytics == null) return;
                if ("historyReset".equals(update.getType())) {
                    ready = "subscription".equals(update.getReason());
                    syncReSyncWatches();
                    playerAnalytics.backfillChanged(playerService.getRegistry().getAll());
                    return;
                }
                if (update.getPlayerId() == null) return;
                UUID id;
                try { id = UUID.fromString(update.getPlayerId()); } catch (IllegalArgumentException ignored) { return; }
                PlayerDossier dossier = getPlayerDossier(id);
                if (dossier != null && playerService.getRegistry().get(id) == null) {
                    PlayerUpdateBatch discovered = new PlayerUpdateBatch("history", 0);
                    discovered.add(new PlayerUpdateBatch.PlayerUpdate(id, dossier.getPlayerName()));
                    playerService.submitUpdate(discovered);
                }
                playerAnalytics.activityChanged(id);
            }));
        }

        @Override public void close() {
            synchronized (PlayerManagerController.this) {
                if (closed) return;
                bind(null);
                closed = true;
                historyWatches.remove(this);
                syncReSyncWatches();
            }
        }
    }

    private final class PlayerWatch implements AutoCloseable {
        private final UUID player;
        private ReSyncFlowClient source;
        private AutoCloseable lease;
        private boolean closed;

        private PlayerWatch(UUID player) {
            this.player = player;
        }

        private void bind(ReSyncFlowClient next) {
            if (closed || source == next) return;
            if (lease != null) {
                try { lease.close(); } catch (Exception ignored) { }
            }
            source = next;
            lease = next == null ? null : next.watchPlayerData(player);
        }

        @Override
        public void close() {
            synchronized (PlayerManagerController.this) {
                if (closed) return;
                bind(null);
                closed = true;
                reSyncWatches.remove(this);
            }
        }
    }

    public boolean canEditPlayerInventory(UnifiedPlayer player) {
        return inventoryEditReason(player).isBlank();
    }

    public String inventoryEditReason(UnifiedPlayer player) {
        if (player == null || player.presence() == PlayerSnapshot.Presence.UNKNOWN) return "Presence Is Unknown";
        if (!player.isOnline()) return "Player Is Offline";
        if (!isReSyncPlayerManagementAvailable()) return "ReSync Is Not Connected";
        if (playerManagementService == null || !playerManagementService.currentReSync(player)) return "Waiting For Current Player Data";
        if (getInventoryRevision(player.getUuid()) < 0L) return "Waiting For Current Inventory";
        PlayerDossier dossier = getPlayerDossier(player.getUuid());
        if (dossier == null || dossier.getFacets().get("playerData") == null) return "Waiting For Current Player Data";
        FlowManager flowManager = RemotelyClient.INSTANCE.getFlowManager();
        return switch (flowManager.getPlayerControlOperationAvailability(getReSyncServerId(), "onlineInventoryEdit")) {
            case WAITING -> "Waiting For Player Control Capabilities";
            case UNSUPPORTED -> "Connected ReSync Does Not Support Inventory Editing";
            case AVAILABLE -> "";
        };
    }

    public Async<PlayerOperationResult> editPlayerInventory(UnifiedPlayer player, Map<String, PlayerItem> edits, List<PlayerItem> drops, long baseRevision) {
        if (!canEditPlayerInventory(player) || edits == null || drops == null || edits.isEmpty() && drops.isEmpty() || baseRevision < 0L) return Async.completed(PlayerOperationResult.failed("", inventoryEditReason(player)));
        if (!drops.isEmpty() && !canDropInventoryItems()) return Async.completed(PlayerOperationResult.failed("", "InventoryDropsUnavailable"));
        List<PlayerOperation.InventoryEdit> inventoryEdits = edits.entrySet().stream().map(entry -> new PlayerOperation.InventoryEdit(entry.getKey(), entry.getValue())).toList();
        PlayerOperation operation = new PlayerOperation(UUID.randomUUID().toString(), PlayerOperation.Type.INVENTORY_EDIT, player.getUuid(), "", false, baseRevision, inventoryEdits, drops);
        operationPlayers.put(player.getUuid(), player);
        return operationRouter.execute(operation).whenComplete((result, error) -> operationPlayers.remove(player.getUuid(), player));
    }

    public boolean canDropInventoryItems() {
        if (!isReSyncPlayerManagementAvailable()) return false;
        FlowManager manager = RemotelyClient.INSTANCE.getFlowManager();
        JsonObject capabilities = manager.getPlayerControlCapabilities(getReSyncServerId());
        return capabilities != null && capabilities.has("inventoryDrops") && capabilities.get("inventoryDrops").getAsBoolean();
    }

    public long getInventoryRevision(UUID playerId) {
        PlayerDossier dossier = getPlayerDossier(playerId);
        if (dossier == null || dossier.getFacets().get("playerData") == null) return -1L;
        Object revision = dossier.getFacets().get("playerData").getData().get("inventoryRevision");
        return revision instanceof Number number ? number.longValue() : -1L;
    }

    public PlayerDossier getPlayerDossier(UUID playerId) {
        if (playerId == null) {
            return null;
        }
        FlowManager flowManager = RemotelyClient.INSTANCE != null ? RemotelyClient.INSTANCE.getFlowManager() : null;
        String serverId = getReSyncServerId();
        if (flowManager == null || serverId == null || serverId.isBlank()) {
            return null;
        }
        return flowManager.getPlayerDossier(serverId, playerId);
    }

    public void kickPlayer(UnifiedPlayer player, String reason) {
        executeOperation(player, PlayerOperation.Type.KICK, reason, false).whenComplete((v, e) -> {
            if (e != null) {
                ScreenManager.getInstance().execute(() -> new Notification("Error", e.getMessage(), Notification.Type.ERROR));
            } else {
                refreshPlayerState();
            }
        });
    }

    public Async<PlayerOperationResult> banPlayer(UnifiedPlayer player, String reason, boolean ipBan) {
        return executeOperation(player, PlayerOperation.Type.BAN, reason, ipBan).whenComplete((v, e) -> {
            if (e != null) {
                ScreenManager.getInstance().execute(() -> new Notification("Error", e.getMessage(), Notification.Type.ERROR));
            } else {
                refreshPlayerState();
            }
        });
    }

    public void unbanPlayer(UnifiedPlayer player) {
        boolean ipBan = player.getBan().getValue() != null && "IP Ban".equals(player.getBan().getValue().source());
        executeOperation(player, PlayerOperation.Type.UNBAN, "", ipBan).whenComplete((v, e) -> {
            if (e != null) {
                ScreenManager.getInstance().execute(() -> new Notification("Error", e.getMessage(), Notification.Type.ERROR));
            } else {
                refreshPlayerState();
            }
        });
    }

    public void toggleOp(UnifiedPlayer player) {
        String action = player.isOp() ? "deop" : "op";
        executeOperation(player, player.isOp() ? PlayerOperation.Type.DEOP : PlayerOperation.Type.OP, "", false).whenComplete((v, e) -> {
            if (e != null) {
                ScreenManager.getInstance().execute(() -> new Notification("Error", e.getMessage(), Notification.Type.ERROR));
            } else {
                refreshPlayerState();
            }
        });
    }

    public boolean isWhitelistEnabled() {
        return playerFiles.snapshot().enabled();
    }

    public boolean isWhitelisted(UnifiedPlayer player) {
        return player != null && playerFiles.snapshot().players().containsKey(player.getUuid());
    }

    public Async<Void> refreshWhitelist() {
        if (capabilities.residentPlayers(instance)) return refreshPolicies();
        long generation;
        ServerUiCapabilityProvider provider = capabilities;
        synchronized (playerFiles) {
            generation = ++whitelistGeneration;
        }
        return readPlayerContent(provider, "server.properties").thenCompose(properties -> {
            synchronized (playerFiles) {
                if (generation != whitelistGeneration || provider != capabilities) return Async.failed(new IllegalStateException("Whitelist Changed. Try Again"));
                playerFiles.properties(properties);
                if (!playerFiles.snapshot().enabled()) return Async.completed(null);
            }
            return readPlayerFile(provider, "whitelist.json").thenAccept(content -> {
                synchronized (playerFiles) {
                    if (generation != whitelistGeneration || provider != capabilities) throw new IllegalStateException("Whitelist Changed. Try Again");
                    playerFiles.members(content.content());
                }
            });
        }).whenComplete((ignored, failure) -> {
            synchronized (playerFiles) {
                if (generation != whitelistGeneration || provider != capabilities) return;
                if (failure != null) playerFiles.clearWhitelist();
                else if (playerService != null) playerFiles.project(playerService);
            }
            syncPlayers();
        });
    }

    private Async<String> readPlayerContent(ServerUiCapabilityProvider provider, String path) {
        try {
            return Objects.requireNonNull(provider.readFile(instance, path));
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    private record PolicyKey(String owner, String epoch, String generation, String players, String ips) {
    }

    private record PolicyFailure(ServerUiCapabilityProvider provider, Object server, long service, String owner, String epoch, String generation,
                                 PlayerSnapshot.Status status, String message, long delay, long retryAt) {
        private boolean matches(ServerUiCapabilityProvider provider, Object server, long service, PlayerSnapshot snapshot) {
            return this.provider == provider && this.server == server && this.service == service && snapshot != null
                    && owner.equals(snapshot.owner()) && epoch.equals(snapshot.epoch()) && generation.equals(snapshot.generation())
                    && status == snapshot.availability().status();
        }
    }

    private record PolicyProjection(PolicyKey key, List<PlayerPolicies.Entry> entries, List<PlayerPolicies.IpBan> bans, Map<UUID, PlayerPolicies.Address> addresses) {
        private PolicyProjection {
            entries = List.copyOf(entries);
            bans = List.copyOf(bans);
            addresses = Map.copyOf(addresses);
        }
    }

    private static boolean samePlayerOwner(PlayerSnapshot.Stamp left, PlayerSnapshot.Stamp right) {
        return left.owner().equals(right.owner()) && left.epoch().equals(right.epoch()) && left.generation().equals(right.generation());
    }

    private void invalidatePolicyRead() {
        Async<Void> read;
        synchronized (playerFiles) {
            policyGeneration++;
            read = policyRead;
            policyRead = null;
            policyFailure = null;
        }
        if (read != null) read.cancel();
    }

    private void retirePolicies() {
        Async<Void> read;
        synchronized (playerFiles) {
            policyGeneration++;
            read = policyRead;
            policyRead = null;
            policyProjection = null;
            policyFailure = null;
            playerFiles.clear();
            if (playerService != null) for (UnifiedPlayer player : playerService.getRegistry().getAll()) {
                if ("player-files".equals(player.getOp().getSource())) player.updateOp(false, "player-files", -1);
                if ("player-files".equals(player.getBan().getSource())) player.updateBan(null, "player-files", -1);
                if ("player-files".equals(player.getIp().getSource())) player.updateIp(null, "player-files", -1);
            }
        }
        if (read != null) read.cancel();
    }

    private void observePolicies() {
        refreshPolicies(false).exceptionally(error -> null);
    }

    private Async<Void> refreshPolicies() {
        return refreshPolicies(true);
    }

    private Async<Void> refreshPolicies(boolean force) {
        ServerUiCapabilityProvider provider;
        Object server;
        PlayerSnapshot snapshot;
        long generation;
        long ticket;
        Async<Void> result;
        PolicyProjection resident;
        synchronized (playerFiles) {
            provider = capabilities;
            server = instance;
            snapshot = backendPlayers;
            generation = serviceGeneration;
            if (force || policyFailure != null && !policyFailure.matches(provider, server, generation, snapshot)) policyFailure = null;
            if (!force && !policyDemanded()) return Async.completed(null);
            if (snapshot == null || snapshot.epoch().isBlank() || !snapshot.presenceCurrent(System.currentTimeMillis())) {
                return force ? Async.failed(new IllegalStateException("Refresh Players Before Loading Policies")) : Async.completed(null);
            }
            if (!force && policyFailure != null && System.nanoTime() - policyFailure.retryAt() < 0) return Async.completed(null);
            if (policyRead != null && !policyRead.isDone()) return policyRead;
            ticket = ++policyGeneration;
            result = Async.pending();
            policyRead = result;
            resident = policyProjection;
        }
        PolicyPages pages = new PolicyPages(provider, server, snapshot.stamp(), ticket, generation, resident);
        Async<Void> read;
        try {
            read = pages.players("").thenCompose(ignored -> provider.playerIpPoliciesAvailable(server) ? pages.ips("") : Async.completed(null));
        } catch (RuntimeException failure) {
            read = Async.failed(failure);
        }
        Async<Void> pending = read;
        result.onCancel(pending::cancel);
        Async.withTimeout(pending, TaskSchedulers.current(), Duration.ofMillis(provider.playerTimeoutMillis(server)))
                .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                    synchronized (playerFiles) {
                        PlayerSnapshot current = backendPlayers;
                        if (ticket != policyGeneration || generation != serviceGeneration || provider != capabilities || server != instance
                                || result.isCancelled() || current == null || !current.presenceCurrent(System.currentTimeMillis())
                                || !samePlayerOwner(snapshot.stamp(), current.stamp()) || snapshot.availability().status() != current.availability().status()) {
                            pending.cancel();
                            if (policyRead == result) policyRead = null;
                            result.fail(new IllegalStateException("Server Generation Changed. Refresh Players"));
                            return;
                        }
                        try {
                            if (failure != null) {
                                pending.cancel();
                                throw new IllegalStateException("Player Policies Could Not Be Loaded", failure);
                            }
                            PolicyKey key = new PolicyKey(current.owner(), current.epoch(), current.generation(), pages.revision, pages.ipRevision);
                            if (policyProjection == null || !policyProjection.key().equals(key)) {
                                pages.project(key);
                            }
                            if (ticket != policyGeneration || result.isCancelled()) {
                                result.fail(new IllegalStateException("Server Generation Changed. Refresh Players"));
                                return;
                            }
                            policyFailure = null;
                            if (policyDemanded()) setLoadState(LoadState.LOADED, "");
                            result.complete(null);
                        } catch (RuntimeException error) {
                            if (ticket != policyGeneration || result.isCancelled()) {
                                result.fail(error);
                                return;
                            }
                            String message = error.getMessage() == null || error.getMessage().isBlank() ? "Player Policies Could Not Be Loaded" : error.getMessage();
                            if (message.length() > 512) message = message.substring(0, 512);
                            long delay = policyFailure != null && policyFailure.matches(provider, server, generation, current)
                                    ? Math.min(policyFailure.delay() * 2, 30_000_000_000L) : 2_000_000_000L;
                            policyFailure = new PolicyFailure(provider, server, generation, current.owner(), current.epoch(), current.generation(),
                                    current.availability().status(), message, delay, System.nanoTime() + delay);
                            if (policyDemanded()) setLoadState(LoadState.LOADED, message);
                            result.fail(error);
                        } finally {
                            if (policyRead == result) policyRead = null;
                        }
                    }
                    syncPlayers();
                }));
        return result;
    }

    private final class PolicyPages {
        private final ServerUiCapabilityProvider provider;
        private final Object server;
        private final PlayerSnapshot.Stamp expected;
        private final long ticket;
        private final long generation;
        private final PolicyProjection resident;
        private List<PlayerPolicies.Entry> entries = new ArrayList<>();
        private List<PlayerPolicies.IpBan> bans = new ArrayList<>();
        private Map<UUID, PlayerPolicies.Address> addresses = new LinkedHashMap<>();
        private final Set<String> cursors = new HashSet<>();
        private String revision;
        private String ipRevision = "";
        private boolean whitelistEnabled;

        private PolicyPages(ServerUiCapabilityProvider provider, Object server, PlayerSnapshot.Stamp expected, long ticket, long generation, PolicyProjection resident) {
            this.provider = provider;
            this.server = server;
            this.expected = expected;
            this.ticket = ticket;
            this.generation = generation;
            this.resident = resident != null && resident.key().owner().equals(expected.owner()) && resident.key().epoch().equals(expected.epoch())
                    && resident.key().generation().equals(expected.generation()) ? resident : null;
        }

        private void check(PlayerSnapshot.Stamp stamp, String failure, String cursor) {
            PlayerSnapshot current = backendPlayers;
            if (ticket != policyGeneration || generation != serviceGeneration || provider != capabilities || server != instance || current == null || !samePlayerOwner(expected, current.stamp())
                    || !samePlayerOwner(expected, stamp)) throw new IllegalStateException("Server Generation Changed. Refresh Players");
            if (!failure.isEmpty()) throw new IllegalStateException(failure);
            if (!cursor.isEmpty() && (!cursors.add(cursor) || cursors.size() > 8192)) throw new IllegalStateException("Player Policy Pages Are Invalid");
        }

        private Async<Void> players(String cursor) {
            return provider.playerPolicies(server, new PlayerPolicies.Query(expected, 500, cursor)).thenCompose(page -> {
                check(page.stamp(), page.failure(), page.nextCursor());
                if (revision != null && (!revision.equals(page.revision()) || whitelistEnabled != page.whitelistEnabled())) {
                    throw new IllegalStateException("Player Policies Changed. Refresh Players");
                }
                if (page.revision().isBlank()) throw new IllegalStateException("Player Policy Revision Is Missing");
                revision = page.revision();
                whitelistEnabled = page.whitelistEnabled();
                if (cursor.isEmpty() && resident != null && resident.key().players().equals(revision)) {
                    entries = resident.entries();
                    return Async.completed(null);
                }
                entries.addAll(page.entries());
                return page.nextCursor().isEmpty() ? Async.completed(null) : players(page.nextCursor());
            });
        }

        private Async<Void> ips(String cursor) {
            return provider.playerIpPolicies(server, new PlayerPolicies.Query(expected, 500, cursor)).thenCompose(page -> {
                check(page.stamp(), page.failure(), page.nextCursor());
                if (!ipRevision.isEmpty() && !ipRevision.equals(page.revision())) throw new IllegalStateException("Player IP Policies Changed. Refresh Players");
                if (page.revision().isBlank()) throw new IllegalStateException("Player IP Policy Revision Is Missing");
                ipRevision = page.revision();
                if (cursor.isEmpty() && resident != null && resident.key().ips().equals(ipRevision)) {
                    bans = resident.bans();
                    addresses = resident.addresses();
                    return Async.completed(null);
                }
                bans.addAll(page.entries());
                for (PlayerPolicies.Address address : page.addresses()) addresses.put(address.playerId(), address);
                return page.nextCursor().isEmpty() ? Async.completed(null) : ips(page.nextCursor());
            });
        }

        private void project(PolicyKey key) {
            JsonArray operators = new JsonArray();
            JsonArray banned = new JsonArray();
            JsonArray members = new JsonArray();
            JsonArray ips = new JsonArray();
            PlayerUpdateBatch batch = new PlayerUpdateBatch("player-files", 1000);
            for (PlayerPolicies.Entry entry : entries) {
                JsonObject value = new JsonObject();
                value.addProperty("uuid", entry.playerId().toString());
                value.addProperty("name", entry.name());
                if (entry.operator()) operators.add(value.deepCopy());
                if (entry.whitelisted()) members.add(value.deepCopy());
                if (entry.ban() != null) banned.add(ban(value, entry.ban()));
                batch.add(new PlayerUpdateBatch.PlayerUpdate(entry.playerId(), entry.name()));
            }
            for (PlayerPolicies.IpBan entry : bans) {
                JsonObject value = new JsonObject();
                value.addProperty("ip", entry.address());
                ips.add(ban(value, entry.ban()));
            }
            for (PlayerPolicies.Address address : addresses.values()) {
                PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(address.playerId(), address.name());
                update.setIp(address.address());
                batch.add(update);
            }
            if (policyProjection != null) for (UUID id : policyProjection.addresses().keySet()) {
                if (addresses.containsKey(id)) continue;
                UnifiedPlayer player = playerService.getRegistry().get(id);
                if (player != null) {
                    PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(id, player.getName());
                    update.clearIp();
                    batch.add(update);
                }
            }
            playerFiles.properties("white-list=" + whitelistEnabled);
            playerFiles.members(members.toString());
            playerFiles.accept("ops.json", true, operators.toString());
            playerFiles.accept("banned-players.json", true, banned.toString());
            if (provider.playerIpPoliciesAvailable(server)) playerFiles.accept("banned-ips.json", true, ips.toString());
            policyProjection = new PolicyProjection(key, entries, bans, addresses);
            playerService.beginNotificationBatch();
            try {
                playerService.submitUpdate(batch);
                playerFiles.project(playerService);
            } finally { playerService.endNotificationBatch(); }
        }

        private JsonObject ban(JsonObject value, PlayerPolicies.Ban ban) {
            value.addProperty("created", ban.created());
            value.addProperty("source", ban.source());
            value.addProperty("expires", ban.expires());
            value.addProperty("reason", ban.reason());
            return value;
        }
    }

    public Async<Void> refreshPlayerFiles() {
        if (capabilities.residentPlayers(instance)) return refreshPolicies();
        ServerUiCapabilityProvider provider = capabilities;
        long generation = serviceGeneration;
        long token;
        Async<Void> result = Async.pending();
        synchronized (playerFiles) {
            if (fileRead != null && !fileRead.isDone() && fileReadToken == fileGeneration) return fileRead;
            token = ++fileGeneration;
            fileReadToken = token;
            fileRead = result;
        }
        try {
            provider.listFiles(instance, "/").thenCompose(entries -> {
                List<Async<Void>> reads = new ArrayList<>();
                for (String path : List.of("ops.json", "banned-players.json", "banned-ips.json")) {
                    boolean exists = entries.stream().anyMatch(entry -> entry != null && entry.isFile && path.equals(entry.name));
                    Async<String> content = exists ? readPlayerContent(provider, path) : Async.completed("[]");
                    reads.add(content.thenAccept(value -> {
                        synchronized (playerFiles) {
                            if (provider != capabilities || generation != serviceGeneration || token != fileGeneration) return;
                            playerFiles.accept(path, exists, value);
                        }
                    }));
                }
                return Async.allOf(reads.toArray(Async[]::new)).thenRun(() -> {
                    synchronized (playerFiles) {
                        if (provider != capabilities || generation != serviceGeneration || token != fileGeneration) {
                            throw new IllegalStateException("Player Files Changed. Refresh And Try Again");
                        }
                        if (playerService != null) playerFiles.project(playerService);
                    }
                });
            }).whenComplete((ignored, failure) -> {
                if (failure == null) result.complete(null);
                else result.fail(failure);
            });
        } catch (RuntimeException failure) {
            result.fail(failure);
        }
        return result;
    }

    private record FileContent(boolean exists, String content) {
    }

    private Async<FileContent> readPlayerFile(ServerUiCapabilityProvider provider, String path) {
        return provider.listFiles(instance, "/").thenCompose(entries -> {
            boolean exists = entries.stream().anyMatch(entry -> entry != null && entry.isFile && path.equals(entry.name));
            return exists ? readPlayerContent(provider, path).thenApply(content -> new FileContent(true, content))
                    : Async.completed(new FileContent(false, "[]"));
        });
    }

    private Async<Void> requireStopped(ServerUiCapabilityProvider provider, long generation) {
        if (provider != capabilities || generation != serviceGeneration) return Async.failed(new IllegalStateException("Server Session Changed"));
        return provider.status(instance).thenCompose(status -> ServerUiCapabilityProvider.stopped(status)
                ? Async.completed(null) : Async.failed(new IllegalStateException("Stop Server Before Editing Player Files")));
    }

    private synchronized Async<PlayerOperationResult> executeOfflineOperation(PlayerOperation operation) {
        UnifiedPlayer player = operationPlayers.get(operation.playerId());
        if (player == null) return Async.failed(new IllegalArgumentException("Player Is Unavailable"));
        ServerUiCapabilityProvider provider = capabilities;
        long generation = serviceGeneration;
        Async<Void> write = fileWrites.handle((ignored, failure) -> null).thenCompose(ignored -> requireStopped(provider, generation))
                .thenCompose(ignored -> {
                    if (isWhitelistAction(operation.type())) return refreshWhitelist().thenCompose(next -> isWhitelistEnabled()
                            ? Async.completed(null) : Async.failed(new IllegalStateException("Enable Whitelist In Server Settings First")));
                    return Async.completed(null);
                }).thenCompose(ignored -> readPlayerFile(provider, PlayerFiles.path(operation)))
                .thenCompose(content -> {
                    PlayerFiles.Edit edit;
                    synchronized (playerFiles) {
                        if (provider != capabilities || generation != serviceGeneration) return Async.failed(new IllegalStateException("Server Session Changed"));
                        edit = playerFiles.edit(operation, player, content.exists(), content.content());
                    }
                    if (edit.before().equals(edit.after())) return Async.completed(null);
                    return readPlayerFile(provider, edit.path()).thenCompose(current -> {
                        if (current.exists() != edit.existed() || !current.content().equals(edit.before())) {
                            return Async.failed(new IllegalStateException("Player File Changed. Refresh And Try Again"));
                        }
                        return requireStopped(provider, generation).thenCompose(ignored -> {
                            if (provider != capabilities || generation != serviceGeneration) return Async.failed(new IllegalStateException("Server Session Changed"));
                            if (!provider.serverStopped(instance)) return Async.failed(new IllegalStateException("Stop Server Before Editing Player Files"));
                            return provider.writeFile(instance, edit.path(), edit.after());
                        }).thenRun(() -> {
                            synchronized (playerFiles) {
                                if (provider != capabilities || generation != serviceGeneration) return;
                                playerFiles.accept(edit.path(), true, edit.after());
                                if ("whitelist.json".equals(edit.path())) playerFiles.members(edit.after());
                                handleFileUpdate(edit.path(), edit.after());
                            }
                        });
                    });
                }).thenRun(() -> {
                    if (provider == capabilities && generation == serviceGeneration && playerService != null) playerFiles.project(playerService);
                });
        fileWrites = write;
        return write.thenApply(ignored -> new PlayerOperationResult(operation.operationId(), true, "", 0L, null));
    }

    private void syncPlayers() {
        ScreenManager.getInstance().execute(this::publishPlayers);
    }

    private void publishPlayers() {
        PlayerService source = playerService;
        long generation = serviceGeneration;
        if (source != null) publishPlayers(source, generation, List.copyOf(source.getRegistry().getAll()));
    }

    private void publishPlayers(PlayerService source, long generation, List<UnifiedPlayer> snapshot) {
        List<PlayersContainer> panes;
        synchronized (playerPanes) { panes = List.copyOf(playerPanes); }
        for (PlayersContainer pane : panes) {
            if (source != playerService || generation != serviceGeneration) return;
            if (playerPanes.contains(pane)) pane.syncUi(snapshot);
        }
    }

    public void setWhitelisted(UnifiedPlayer player, boolean value) {
        setWhitelisted(List.of(player), value);
    }

    public void setWhitelisted(List<UnifiedPlayer> players, boolean value) {
        List<UnifiedPlayer> selected = List.copyOf(players);
        long session = serviceGeneration;
        ServerUiCapabilityProvider provider = capabilities;
        refreshWhitelist().thenCompose(ignored -> {
            if (session != serviceGeneration || provider != capabilities) return Async.failed(new IllegalStateException("Server Session Changed"));
            return Async.allOf(selected.stream().map(player -> executeOperation(player,
                    value ? PlayerOperation.Type.WHITELIST : PlayerOperation.Type.UNWHITELIST, "", false)).toArray(Async[]::new));
        })
                .thenCompose(ignored -> settleWhitelist(selected, value, session, provider, 3))
                .whenComplete((result, failure) -> {
                    if (session != serviceGeneration || provider != capabilities) return;
                    if (failure != null) {
                        refreshWhitelist().exceptionally(error -> null);
                        ScreenManager.getInstance().execute(() -> new Notification("Whitelist Error", failure.getMessage(), Notification.Type.ERROR));
                    } else {
                        refreshPlayerState();
                    }
                });
    }

    private Async<Void> settleWhitelist(List<UnifiedPlayer> players, boolean value, long session, ServerUiCapabilityProvider provider, int attempts) {
        if (session != serviceGeneration || provider != capabilities) return Async.failed(new IllegalStateException("Server Session Changed"));
        return refreshWhitelist().thenCompose(ignored -> {
            if (session != serviceGeneration || provider != capabilities) return Async.failed(new IllegalStateException("Server Session Changed"));
            PlayerFiles.Snapshot snapshot = playerFiles.snapshot();
            if (!snapshot.enabled() || players.stream().allMatch(player -> snapshot.players().containsKey(player.getUuid()) == value)) {
                return Async.completed(null);
            }
            if (attempts == 0) return Async.failed(new IllegalStateException("Whitelist Update Could Not Be Confirmed. Refresh The Player List"));
            return AsyncTools.delay(TaskSchedulers.current(), Duration.ofMillis(250))
                    .thenCompose(next -> settleWhitelist(players, value, session, provider, attempts - 1));
        });
    }

    public void runCustomCommand(UnifiedPlayer player, String commandTemplate) {
        if (commandTemplate == null || commandTemplate.isEmpty()) return;
        String command = commandTemplate
            .replace("$name", player.getName())
            .replace("$uuid", player.getUuid().toString());

        submitPlayerCommands(player, command).whenComplete((result, error) -> {
            if (error != null || result == null || !result.success() && result.outcome() != PlayerActionResult.Outcome.SUBMITTED) {
                String reason = error != null ? "No Confirmation Received. Refresh Before Trying Again" : result == null ? "No Result Received" : result.reason();
                ScreenManager.getInstance().execute(() -> new Notification("Commands Not Confirmed", reason, Notification.Type.ERROR));
            } else {
                refreshPlayerState();
            }
        });
    }

    public boolean isServerRunning() {
        return capabilities.serverRunning(instance);
    }

    private void refreshPlayerState() {
        refreshPlayerFiles().exceptionally(error -> null);
        refreshWhitelist().exceptionally(error -> null);
        playerService.refreshSources();
    }

    public boolean canExecutePlayerAction(String actionType) {
        PlayerOperation.Type type = operationType(actionType);
        if (isWhitelistAction(type) && (!isWhitelistEnabled() || !playerFiles.snapshot().ready())) return false;
        return type != null && operationRouter.supports(new PlayerOperation("capability", type, null, "", false, 0L, List.of()));
    }

    private boolean isWhitelistAction(PlayerOperation.Type type) {
        return type == PlayerOperation.Type.WHITELIST || type == PlayerOperation.Type.UNWHITELIST;
    }

    private Async<PlayerOperationResult> executeOperation(UnifiedPlayer player, PlayerOperation.Type type, String text, boolean flag) {
        if (isWhitelistAction(type) && (!isWhitelistEnabled() || !playerFiles.snapshot().ready())) {
            return Async.failed(new IllegalStateException("Enable Whitelist In Server Settings First"));
        }
        if (PlayerFiles.editable(type) && (player == null || player.getName() == null || !player.getName().matches("[A-Za-z0-9_]{1,16}"))) {
            return Async.failed(new IllegalArgumentException("Player Name Is Invalid"));
        }
        if (PlayerFiles.editable(type) && flag && PlayerFiles.address(player.getIp().getValue()).isBlank()) {
            return Async.failed(new IllegalArgumentException("Player IP Is Unavailable"));
        }
        PlayerOperation operation = new PlayerOperation(UUID.randomUUID().toString(), type, player.getUuid(), text, flag, 0L, List.of());
        operationPlayers.put(player.getUuid(), player);
        return operationRouter.execute(operation).whenComplete((result, error) -> operationPlayers.remove(player.getUuid(), player));
    }

    private boolean supportsBackendOperation(PlayerOperation operation) {
        PlayerSnapshot snapshot = backendPlayers;
        if (snapshot == null || !snapshot.fresh(System.currentTimeMillis())) return false;
        if (operation.playerId() != null && snapshot.targetPolicy() == PlayerSnapshot.TargetPolicy.ONLINE_UUID
                && operation.type() != PlayerOperation.Type.COMMAND && snapshot.players().stream().noneMatch(value -> value.uuid().equals(operation.playerId()) && value.presence() == PlayerSnapshot.Presence.ONLINE)) return false;
        if (operation.type() == PlayerOperation.Type.COMMAND) {
            UnifiedPlayer target = operation.playerId() == null ? null : operationPlayers.get(operation.playerId());
            if (target != null) {
                try { return snapshot.actions().contains(commandPayload(target, operation.text()).action()); } catch (IllegalArgumentException failure) { return false; }
            }
            return snapshot.actions().contains(PlayerCommand.Action.CUSTOM) || snapshot.actions().contains(PlayerCommand.Action.GAME_MODE)
                    || snapshot.actions().contains(PlayerCommand.Action.TELEPORT) || snapshot.actions().contains(PlayerCommand.Action.EXPERIENCE);
        }
        PlayerCommand.Action action = backendAction(operation);
        return action != null && snapshot.actions().contains(action);
    }

    private PlayerCommand.Action backendAction(PlayerOperation operation) {
        if (operation.type() == PlayerOperation.Type.BAN && operation.flag()) return PlayerCommand.Action.BAN_IP;
        if (operation.type() == PlayerOperation.Type.UNBAN && operation.flag()) return PlayerCommand.Action.UNBAN_IP;
        try { return PlayerCommand.Action.valueOf(operation.type().name()); } catch (IllegalArgumentException failure) { return null; }
    }

    private Async<PlayerOperationResult> executePlayerServiceOperation(PlayerOperation operation) {
        UnifiedPlayer target = operationPlayers.get(operation.playerId());
        if (target == null) return Async.completed(PlayerOperationResult.failed(operation.operationId(), "Player Unavailable"));
        PlayerCommand.Payload payload = operation.type() == PlayerOperation.Type.COMMAND ? commandPayload(target, operation.text())
                : new PlayerCommand.Moderation(backendAction(operation), target.getName(), operation.text(), operation.flag() ? PlayerFiles.address(target.getIp().getValue()) : "");
        return submitPlayerCommand(target, operation.operationId(), payload).thenApply(result -> new PlayerOperationResult(result.operationId(), result.confirmed(), result.reason(), 0L, null, result.outcome()));
    }

    public Async<PlayerActionResult> submitPlayerCommand(UnifiedPlayer player, PlayerCommand.Payload payload) {
        return submitPlayerCommand(player, UUID.randomUUID().toString(), payload);
    }

    private Async<PlayerActionResult> submitPlayerCommand(UnifiedPlayer player, String operationId, PlayerCommand.Payload payload) {
        PlayerSnapshot snapshot = backendPlayers;
        if (snapshot == null || !snapshot.fresh(System.currentTimeMillis()) || !snapshot.actions().contains(payload.action())) {
            return Async.completed(PlayerActionResult.unavailable(operationId, "Player Action Is Unavailable"));
        }
        if (!(payload instanceof PlayerCommand.Custom) && snapshot.targetPolicy() == PlayerSnapshot.TargetPolicy.ONLINE_UUID
                && (player == null || snapshot.players().stream().noneMatch(value -> value.uuid().equals(player.getUuid()) && value.presence() == PlayerSnapshot.Presence.ONLINE))) {
            return Async.completed(PlayerActionResult.unavailable(operationId, "This Action Requires A Confirmed Online Player"));
        }
        PlayerCommand command = new PlayerCommand(operationId, player == null ? null : player.getUuid(), snapshot.stamp(), payload);
        long generation = serviceGeneration;
        return capabilities.playerCommand(instance, command).handle((result, failure) -> {
            if (failure != null || result == null || generation != serviceGeneration) return new PlayerActionResult(operationId, PlayerActionResult.Outcome.UNKNOWN,
                    "Outcome Unknown. Refresh Before Trying Again", snapshot.stamp());
            return result;
        }).thenApply(result -> {
            if (result.outcome() == PlayerActionResult.Outcome.SUBMITTED || result.outcome() == PlayerActionResult.Outcome.UNKNOWN) {
                ScreenManager.getInstance().execute(() -> new Notification(result.outcome() == PlayerActionResult.Outcome.SUBMITTED ? "Command Sent" : "Outcome Unknown",
                        result.reason().isBlank() ? "Refresh To Check The Result Before Trying Again" : result.reason(), Notification.Type.INFO));
            }
            if (generation == serviceGeneration) invalidatePolicyRead();
            if (unifiedPlayerSource != null) unifiedPlayerSource.refresh();
            return result;
        });
    }

    private PlayerCommand.Payload commandPayload(UnifiedPlayer player, String command) {
        String value = command == null ? "" : command.trim();
        if (value.startsWith("/")) value = value.substring(1);
        String[] words = value.split("\\s+");
        try {
            if (words.length == 3 && "gamemode".equals(words[0]) && player.getName().equals(words[2])) {
                return new PlayerCommand.GameMode(player.getName(), PlayerCommand.Mode.valueOf(words[1].toUpperCase(Locale.ROOT)));
            }
            if (words.length == 3 && List.of("tp", "teleport").contains(words[0]) && player.getName().equals(words[1])) {
                return new PlayerCommand.Teleport(player.getName(), new PlayerCommand.PlayerTarget(words[2]));
            }
            if (words.length == 5 && List.of("xp", "experience").contains(words[0]) && player.getName().equals(words[2])) {
                return new PlayerCommand.Experience(player.getName(), Integer.parseInt(words[3]), PlayerCommand.ExperienceOperation.valueOf(words[1].toUpperCase(Locale.ROOT)), PlayerCommand.ExperienceUnit.valueOf(words[4].toUpperCase(Locale.ROOT)));
            }
        } catch (IllegalArgumentException failure) { throw new IllegalArgumentException("Player Command Is Invalid", failure); }
        return new PlayerCommand.Custom(value);
    }

    private Async<Void> settlePlayerFiles(PlayerOperation operation, UnifiedPlayer player, long generation, int attempts) {
        if (generation != serviceGeneration) return Async.failed(new IllegalStateException("Server Session Changed"));
        return refreshPlayerFiles().handle((ignored, failure) -> failure).thenCompose(failure -> {
            if (generation != serviceGeneration) return Async.failed(new IllegalStateException("Server Session Changed"));
            boolean added = operation.type() == PlayerOperation.Type.BAN || operation.type() == PlayerOperation.Type.OP;
            if (failure == null && playerFiles.contains(operation, player) == added) return Async.completed(null);
            if (attempts == 0) return Async.failed(failure == null ? new IllegalStateException("Player Update Could Not Be Confirmed. Refresh The Player List") : failure);
            return AsyncTools.delay(TaskSchedulers.current(), Duration.ofMillis(250))
                    .thenCompose(next -> settlePlayerFiles(operation, player, generation, attempts - 1));
        });
    }

    private Async<PlayerOperationResult> executeReSyncOperation(PlayerOperation operation) {
        UnifiedPlayer target = operationPlayers.get(operation.playerId());
        if (target == null) return Async.completed(PlayerOperationResult.failed(operation.operationId(), "Player Unavailable"));
        return capabilities.playerOperation(instance, operation);
    }

    private PlayerOperation.Type operationType(String action) {
        if (action == null) return null;
        try {
            return PlayerOperation.Type.valueOf(action.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private String actionName(PlayerOperation.Type type) {
        return type == null ? "" : type.name().toLowerCase(Locale.ROOT);
    }

    public Async<List<PlayerSession>> getPlayerSessions(UUID uuid) {
        if (historyProvider != null) return historyProvider.getSessions(uuid);
        return capabilities.playerSessions(instance, uuid).exceptionally(error -> List.of());
    }

    private final class ReSyncPlayerSource implements IPlayerSource {
        private PlayerService service;
        private volatile FlowManager owner;
        private AutoCloseable subscription;
        private volatile ReSyncFlowClient subscribedClient;
        private volatile boolean enabled;
        private volatile long binding;
        private volatile boolean demanded;
        private volatile boolean requested;
        private volatile boolean complete;
        private long connectAt;
        private final Map<UUID, PlayerDossier> roster = new LinkedHashMap<>();
        private TaskScheduler.ScheduledTask expiry;
        private final BrowserSafeState.LongValue epoch = new BrowserSafeState.LongValue();
        private final BrowserSafeState.LongValue streamEpoch = new BrowserSafeState.LongValue();
        private final Object deliveryLock = new Object();
        private final ArrayDeque<PresenceDelivery> deliveries = new ArrayDeque<>();
        private Object deliveryTask;

        private record PresenceDelivery(PlayerTrackingUpdate update, long ticket, long stream, ReSyncFlowClient source, int generation, boolean replaceable) {}

        @Override public void init(PlayerService service) { this.service = service; }
        @Override public void enable() {
            enabled = true;
            setDemand(presenceDemanded());
        }
        @Override public int getPriority() { return 40; }

        @Override public synchronized void disable() {
            enabled = false;
            demanded = false;
            requested = false;
            binding++;
            epoch.incrementAndGet();
            closeSubscription();
            if (service != null) service.clearReSyncPresence();
        }

        private void setDemand(boolean value) {
            synchronized (this) {
                value &= enabled;
                if (demanded == value) return;
                demanded = value;
                if (!value) {
                    binding++;
                    epoch.incrementAndGet();
                    requested = false;
                    closeSubscription();
                    if (service != null) service.clearReSyncPresence();
                }
            }
            if (value) refresh();
        }

        @Override public synchronized void refresh() {
            if (!enabled || !demanded || service == null) return;
            syncReSyncWatches();
            FlowManager manager = RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
            if (manager != owner) {
                binding++;
                epoch.incrementAndGet();
                closeSubscription();
                service.clearReSyncPresence();
                requested = false;
                owner = manager;
                connectAt = 0;
            }
            if (owner == null) return;
            long now = System.currentTimeMillis();
            if (isServerRunning() && !isReSyncPlayerManagementAvailable() && now >= connectAt) {
                connectAt = now + 5000;
                capabilities.connectReSync(instance, owner);
            }
            ReSyncFlowClient current = isReSyncPlayerManagementAvailable() ? owner.ensureReSyncFlowClient(getReSyncServerId()) : null;
            if (current != subscribedClient) {
                binding++;
                epoch.incrementAndGet();
                closeSubscription();
                service.clearReSyncPresence();
                requested = false;
                subscribedClient = current;
            }
            if (subscription == null && current != null) {
                long ticket = binding;
                subscription = owner.addPlayerTrackingListener(current.getServerId(), update -> admitted(update, ticket, current), () -> unavailable(ticket));
            }
            if (isReSyncPlayerManagementAvailable() && !requested) {
                requested = true;
                PlayerTrackingUpdate cached = owner.getPlayerRoster(getReSyncServerId());
                if (cached != null) admitted(cached, binding, current);
                else owner.requestPlayerTrackingSnapshot(getReSyncServerId());
            }
        }

        private void admitted(PlayerTrackingUpdate update, long ticket, ReSyncFlowClient source) {
            if (update == null || !enabled || !demanded || ticket != binding || source == null) return;
            String type = update.getType();
            boolean snapshot = "roster".equalsIgnoreCase(type) || "snapshot".equalsIgnoreCase(type);
            boolean heartbeat = "heartbeat".equalsIgnoreCase(type);
            if (!snapshot && !heartbeat && !"presence".equalsIgnoreCase(type) && !"delta".equalsIgnoreCase(type)) return;
            long stream = streamEpoch.get();
            int generation = source.handshakeObservation().activeGeneration();
            List<PlayerDossier> dossiers = update.getDossier() == null ? update.getDossiers() : List.of(update.getDossier());
            List<PlayerDossier> values = new ArrayList<>(dossiers.size());
            for (PlayerDossier dossier : dossiers) {
                if (dossier == null) continue;
                values.add(new PlayerDossier(dossier.getPlayerId(), dossier.getPlayerName(), dossier.isOnline(), 0, 0, 0,
                    null, List.of(), List.of(), Map.of()));
            }
            PlayerTrackingUpdate presence = new PlayerTrackingUpdate(type, "", null, update.getDossier() == null || values.isEmpty() ? null : values.getFirst(),
                update.getDossier() == null ? List.copyOf(values) : List.of());
            PresenceDelivery delivery = new PresenceDelivery(presence, ticket, stream, source, generation, snapshot || heartbeat);
            Object task = null;
            boolean full;
            synchronized (deliveryLock) {
                if (!enabled || !demanded || ticket != binding || stream != streamEpoch.get()) return;
                PresenceDelivery last = deliveries.peekLast();
                if (last != null && last.replaceable() && delivery.replaceable() && last.ticket() == ticket && last.stream() == stream
                    && last.source() == source && last.generation() == generation
                    && ("heartbeat".equalsIgnoreCase(last.update().getType()) == heartbeat)) deliveries.removeLast();
                full = deliveries.size() >= 128;
                if (!full) {
                    deliveries.addLast(delivery);
                    if (deliveryTask != null) return;
                    task = new Object();
                    deliveryTask = task;
                }
            }
            if (full) {
                source.rejectPlayerStreamDelivery(generation);
                throw new IllegalStateException("Player Presence Queue Is Full");
            }
            scheduleDelivery(task);
        }

        private void scheduleDelivery(Object task) {
            try {
                ScreenManager.getInstance().execute(() -> drainDeliveries(task));
            } catch (RuntimeException failure) {
                PresenceDelivery rejected;
                synchronized (deliveryLock) {
                    if (deliveryTask != task) return;
                    rejected = deliveries.peekFirst();
                    deliveries.clear();
                    deliveryTask = null;
                }
                if (rejected != null) rejected.source().rejectPlayerStreamDelivery(rejected.generation());
                throw failure;
            }
        }

        private void drainDeliveries(Object task) {
            long started = System.nanoTime();
            try {
                for (int count = 0; count < 32 && (count == 0 || System.nanoTime() - started < 4_000_000L); count++) {
                    PresenceDelivery delivery;
                    synchronized (deliveryLock) {
                        if (deliveryTask != task) return;
                        delivery = deliveries.pollFirst();
                        if (delivery == null) return;
                    }
                    if (!delivery.source().isPlayerStreamCurrent(delivery.generation())) continue;
                    try {
                        admit(delivery.update(), delivery.ticket(), delivery.stream(), delivery.source());
                    } catch (RuntimeException failure) {
                        delivery.source().rejectPlayerStreamDelivery(delivery.generation());
                        throw failure;
                    }
                }
            } finally {
                boolean pending;
                synchronized (deliveryLock) {
                    pending = deliveryTask == task && !deliveries.isEmpty();
                    if (deliveryTask == task && !pending) deliveryTask = null;
                }
                if (pending) scheduleDelivery(task);
            }
        }

        private void clearDeliveries() {
            synchronized (deliveryLock) {
                deliveries.clear();
                deliveryTask = null;
            }
        }

        private synchronized void admit(PlayerTrackingUpdate update, long ticket, long stream, ReSyncFlowClient source) {
            if (!enabled || !demanded || ticket != binding || stream != streamEpoch.get() || !isReSyncPlayerManagementAvailable()) return;
            if (source != subscribedClient || owner.ensureReSyncFlowClient(getReSyncServerId()) != source) return;
            String type = update.getType();
            boolean snapshot = "roster".equalsIgnoreCase(type) || "snapshot".equalsIgnoreCase(type);
            boolean heartbeat = "heartbeat".equalsIgnoreCase(type);
            if (!snapshot && !heartbeat && !"presence".equalsIgnoreCase(type) && !"delta".equalsIgnoreCase(type)) return;
            if (snapshot) {
                nextPlayerSnapshotBaseline = true;
                roster.clear();
                complete = true;
            }
            if ("delta".equalsIgnoreCase(type) && update.getDossier() != null) {
                PlayerDossier value = update.getDossier();
                try {
                    PlayerDossier previous = roster.get(UUID.fromString(value.getPlayerId()));
                    if (previous != null && previous.isOnline() == value.isOnline() && Objects.equals(previous.getPlayerName(), value.getPlayerName())) return;
                } catch (IllegalArgumentException ignored) { return; }
            }
            if (!heartbeat) {
                List<PlayerDossier> dossiers = update.getDossier() == null ? update.getDossiers() : List.of(update.getDossier());
                for (PlayerDossier dossier : dossiers) {
                    if (dossier == null || dossier.getPlayerId() == null) continue;
                    try { roster.put(UUID.fromString(dossier.getPlayerId()), dossier); } catch (IllegalArgumentException ignored) { }
                }
                PlayerUpdateBatch batch = new PlayerUpdateBatch("resync", getPriority());
                Map<UUID, Boolean> presence = new LinkedHashMap<>();
                roster.forEach((id, dossier) -> presence.put(id, dossier.isOnline()));
                if (complete) service.applyReSyncPresence(presence, System.currentTimeMillis() + 15000);
                for (Map.Entry<UUID, PlayerDossier> item : roster.entrySet()) {
                    if (service.hasCurrentPresence(item.getKey())) continue;
                    UnifiedPlayer existing = service.getRegistry().get(item.getKey());
                    PlayerDossier dossier = item.getValue();
                    if (existing != null && existing.hasOnlineSource("resync") && existing.isOnline() == dossier.isOnline()
                            && Objects.equals(existing.getName(), dossier.getPlayerName())) continue;
                    PlayerUpdateBatch.PlayerUpdate player = new PlayerUpdateBatch.PlayerUpdate(item.getKey(), dossier.getPlayerName());
                    player.setOnline(dossier.isOnline());
                    batch.add(player);
                }
                if (complete) for (UnifiedPlayer existing : service.getRegistry().getAll()) {
                    if (roster.containsKey(existing.getUuid()) || service.hasCurrentPresence(existing.getUuid())
                            || existing.hasOnlineSource("resync") && !existing.isOnline()) continue;
                    PlayerUpdateBatch.PlayerUpdate player = new PlayerUpdateBatch.PlayerUpdate(existing.getUuid(), existing.getName());
                    player.setOnline(false);
                    batch.add(player);
                }
                if (snapshot || !batch.getUpdates().isEmpty()) service.submitUpdate(batch);
            } else if (complete) service.renewReSyncPresence(System.currentTimeMillis() + 15000);
            long lease = epoch.incrementAndGet();
            if (expiry != null) expiry.cancel();
            expiry = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().execute(() -> expire(ticket, lease)), Duration.ofSeconds(15));
        }

        private synchronized void expire(long ticket, long lease) {
            if (!current(ticket, lease)) return;
            complete = false;
            requested = false;
            roster.clear();
            service.clearReSyncPresence();
        }

        private synchronized void unavailable(long ticket) {
            if (!enabled || ticket != binding) return;
            long captured = streamEpoch.incrementAndGet();
            clearDeliveries();
            epoch.incrementAndGet();
            requested = false;
            ScreenManager.getInstance().execute(() -> disconnect(ticket, captured));
        }

        private synchronized void disconnect(long ticket, long stream) {
            if (!enabled || !demanded || ticket != binding || stream != streamEpoch.get()) return;
            complete = false;
            roster.clear();
            service.clearReSyncPresence();
        }

        private boolean current(long ticket, long captured) {
            return enabled && demanded && ticket == binding && captured == epoch.get();
        }

        private void closeSubscription() {
            clearDeliveries();
            subscribedClient = null;
            if (expiry != null) expiry.cancel();
            expiry = null;
            complete = false;
            roster.clear();
            if (subscription != null) {
                try { subscription.close(); } catch (Exception ignored) { }
                subscription = null;
            }
        }
    }

    private final class UnifiedPlayerSource implements IPlayerSource {
        private final ServerUiCapabilityProvider capabilities;
        private final Object instance;
        private PlayerService service;
        private volatile boolean enabled;
        private volatile long request;
        private boolean demanded;
        private boolean reading;
        private volatile boolean presenceAdmitted;
        private Async<PlayerSnapshot> snapshotRead;
        private TaskScheduler.ScheduledTask poll;
        private TaskScheduler.ScheduledTask expiry;

        private UnifiedPlayerSource(ServerUiCapabilityProvider capabilities, Object instance) {
            this.capabilities = capabilities;
            this.instance = instance;
        }

        @Override
        public void init(PlayerService context) {
            service = context;
        }

        @Override
        public void enable() {
            enabled = true;
            setDemand(presenceDemanded());
            refresh();
        }

        @Override
        public void disable() {
            synchronized (this) { enabled = false; }
            setDemand(false);
        }

        private void setDemand(boolean value) {
            Async<PlayerSnapshot> cancel = null;
            synchronized (this) {
                value &= enabled;
                if (demanded == value && (value || snapshotRead == null && expiry == null)) return;
                demanded = value;
                if (value) {
                    poll = TaskSchedulers.current().scheduleAtFixedRate(() -> {
                        synchronized (UnifiedPlayerSource.this) {
                            if (!demanded || !enabled) return;
                            refresh();
                        }
                        ReSyncPlayerSource source = reSyncPlayerSource;
                        if (source != null) source.refresh();
                    }, Duration.ofSeconds(1), Duration.ofSeconds(1));
                } else {
                    request++;
                    reading = false;
                    cancel = snapshotRead;
                    snapshotRead = null;
                    if (poll != null) poll.cancel();
                    poll = null;
                    if (expiry != null) expiry.cancel();
                    expiry = null;
                    presenceAdmitted = false;
                    service.clearSnapshot();
                    if (this == unifiedPlayerSource) backendPlayers = null;
                }
            }
            if (cancel != null) cancel.cancel();
            if (value) refresh();
        }

        @Override
        public int getPriority() {
            return 30;
        }

        @Override
        public synchronized void refresh() {
            if (!enabled || !demanded || service == null || reading || this != unifiedPlayerSource) return;
            reading = true;
            long ticket = ++request;
            Async<PlayerSnapshot> raw;
            try { raw = capabilities.playerSnapshot(instance); }
            catch (RuntimeException failure) { raw = Async.failed(failure); }
            Async<PlayerSnapshot> source = raw;
            snapshotRead = Async.withTimeout(source, TaskSchedulers.current(), Duration.ofMillis(capabilities.playerTimeoutMillis(instance)));
            snapshotRead.whenComplete((players, error) -> {
                if (error != null) source.cancel();
                ScreenManager.getInstance().execute(() -> {
                    synchronized (UnifiedPlayerSource.this) {
                        if (!enabled || !demanded || ticket != request || this != unifiedPlayerSource) return;
                        reading = false;
                        snapshotRead = null;
                        if (error != null || players == null) {
                            if (backendPlayers != null && backendPlayers.presenceCurrent(System.currentTimeMillis())) {
                                unifiedPlayersLoaded(this);
                            } else {
                                invalidatePolicyRead();
                                backendPlayers = null;
                                presenceAdmitted = false;
                                service.clearSnapshot();
                                unifiedPlayersFailed(this, error == null ? new IllegalStateException("Player State Is Unavailable") : error);
                            }
                        } else {
                            apply(players);
                            if (players.availability().available() || players.availability().status() == PlayerSnapshot.Status.STOPPED) unifiedPlayersLoaded(this);
                            else setLoadState(LoadState.LOADED, players.availability().reason());
                        }
                    }
                });
            });
        }

        private void apply(PlayerSnapshot snapshot) {
            if (!enabled || service == null || snapshot == null) return;
            PlayerSnapshot previous = backendPlayers;
            boolean policyOwnerChanged;
            synchronized (playerFiles) {
                PolicyKey key = policyProjection == null ? null : policyProjection.key();
                policyOwnerChanged = key != null && (!key.owner().equals(snapshot.owner()) || !key.epoch().equals(snapshot.epoch()) || !key.generation().equals(snapshot.generation()));
            }
            if (policyOwnerChanged || previous != null && !samePlayerOwner(previous.stamp(), snapshot.stamp())) retirePolicies();
            else if (previous != null && previous.availability().status() != snapshot.availability().status()) invalidatePolicyRead();
            backendPlayers = snapshot;
            if (!snapshot.epoch().isBlank() && playerDataManager.admit(snapshot)) {
                if (playerManagementService != null) playerManagementService.invalidateData();
                if (playerAnalytics != null) playerAnalytics.invalidateStatistics();
            }
            long now = System.currentTimeMillis();
            boolean changed = previous == null || !previous.stamp().equals(snapshot.stamp()) || !previous.availability().equals(snapshot.availability())
                    || presenceAdmitted != snapshot.presenceCurrent(now);
            if (changed) service.applySnapshot(snapshot);
            else service.renewSnapshot(snapshot);
            presenceAdmitted = snapshot.presenceCurrent(now);
            if (policyDemanded() && this == unifiedPlayerSource) {
                if (changed) playerFiles.project(service);
                if (capabilities.residentPlayers(instance)) observePolicies();
            }
            if (expiry != null) expiry.cancel();
            expiry = null;
            long remaining = snapshot.freshUntil() - now;
            if (remaining >= 0 && remaining < 120_000) expiry = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().execute(() -> {
                synchronized (UnifiedPlayerSource.this) {
                    if (enabled && backendPlayers == snapshot && !snapshot.presenceCurrent(System.currentTimeMillis())) {
                        presenceAdmitted = false;
                        service.clearSnapshot();
                    }
                }
            }), Duration.ofMillis(remaining + 1));
        }
    }

    public boolean supportsPlayerOperation(UnifiedPlayer player, PlayerOperation.Type type) {
        if (player == null || player.getUuid() == null || type == null) return false;
        if (type == PlayerOperation.Type.KICK && !player.isOnline()) return false;
        PlayerSnapshot snapshot = backendPlayers;
        if (isServerRunning() && type != PlayerOperation.Type.COMMAND && type != PlayerOperation.Type.INVENTORY_EDIT
                && snapshot != null && snapshot.targetPolicy() == PlayerSnapshot.TargetPolicy.ONLINE_UUID
                && snapshot.players().stream().noneMatch(value -> value.uuid().equals(player.getUuid()) && value.presence() == PlayerSnapshot.Presence.ONLINE)) return false;
        if ((type == PlayerOperation.Type.WHITELIST || type == PlayerOperation.Type.UNWHITELIST) && !isWhitelistEnabled()) return false;
        return canExecutePlayerAction(actionName(type));
    }

    public Async<PlayerOperationResult> submitPlayerCommands(UnifiedPlayer player, String text) {
        List<String> commands = Arrays.stream((text == null ? "" : text).replace("\r\n", "\n").replace('\r', '\n').split("\n"))
                .map(String::trim).filter(command -> !command.isEmpty()).toList();
        if (commands.isEmpty()) return Async.completed(PlayerOperationResult.failed(UUID.randomUUID().toString(), "At Least One Command Is Required"));
        ServerUiCapabilityProvider owner = capabilities;
        long generation = serviceGeneration;
        Async<PlayerOperationResult> chain = Async.completed(null);
        for (String command : commands) {
            chain = chain.thenCompose(previous -> {
                if (previous != null && !previous.success() && previous.outcome() != PlayerActionResult.Outcome.SUBMITTED) return Async.completed(previous);
                if (owner != capabilities || generation != serviceGeneration) {
                    return Async.completed(PlayerOperationResult.failed(UUID.randomUUID().toString(), "The Server Connection Changed. Refresh To Check The Result"));
                }
                return AsyncTools.withTimeout(submitPlayerOperation(player, PlayerOperation.Type.COMMAND, command, false), TaskSchedulers.current(), Duration.ofSeconds(25))
                        .thenApply(result -> previous != null && previous.outcome() == PlayerActionResult.Outcome.SUBMITTED && result.success() ? previous : result);
            });
        }
        return chain;
    }

    public Async<PlayerOperationResult> submitPlayerOperation(UnifiedPlayer player, PlayerOperation.Type type, String text, boolean flag) {
        String requestId = UUID.randomUUID().toString();
        if (!supportsPlayerOperation(player, type)) return Async.completed(PlayerOperationResult.failed(requestId, "This Action Is Unavailable For This Player"));
        ServerUiCapabilityProvider owner = capabilities;
        Async<Void> admission = type == PlayerOperation.Type.WHITELIST || type == PlayerOperation.Type.UNWHITELIST ? refreshWhitelist() : Async.completed(null);
        return admission.thenCompose(ignored -> {
            if (owner != capabilities || !supportsPlayerOperation(player, type)) return Async.completed(PlayerOperationResult.failed(requestId, "Server Capabilities Changed. Refresh Players"));
            return executeOperation(player, type, text == null ? "" : text.trim(), flag);
        }).thenApply(result -> {
            if (owner != capabilities) return PlayerOperationResult.failed(requestId, "The Server Connection Changed. Refresh To Check The Result");
            return result == null ? PlayerOperationResult.failed(requestId, "No Confirmation Was Received. Refresh To Check The Result") : result;
        });
    }
}
