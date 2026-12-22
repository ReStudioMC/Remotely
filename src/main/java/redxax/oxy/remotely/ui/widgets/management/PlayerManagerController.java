package redxax.oxy.remotely.ui.widgets.management;

import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerStatistics;
import restudio.rebase.backend.player.PlayerEquipment;
import restudio.rebase.backend.player.PlayerRosterObservation;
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
import redxax.oxy.remotely.data.player.PlayerService.PresencePlayer;
import redxax.oxy.remotely.data.player.PlayerUpdateBatch;
import redxax.oxy.remotely.data.player.PlayerFiles;
import redxax.oxy.remotely.data.player.management.PlayerManagementService;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerDataContribution;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.ReSyncPlayerDataAdapter;
import redxax.oxy.remotely.data.player.management.PlayerAnalytics;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.data.player.management.PlayerOperationResult;
import redxax.oxy.remotely.data.player.management.PlayerOperationRouter;
import redxax.oxy.remotely.data.playerdata.PlayerDataManager;
import redxax.oxy.remotely.data.playerdata.PlayerDataSource;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import restudio.rebase.minecraft.player.PlayerData;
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
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.managed.PlayerActionJson;

public class PlayerManagerController {
    private static final long POLICY_REFRESH_INTERVAL_NANOS = Duration.ofSeconds(5).toNanos();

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
    private static final Map<Object, PlayerManagerController> targets = new IdentityHashMap<>();

    private volatile Object instance;
    private volatile ServerUiCapabilityProvider capabilities;
    private final Runnable capabilityListener = this::capabilitiesChanged;
    private final Runnable presentationListener = this::presentationChanged;
    private boolean presentationListening;
    private final Set<PlayersContainer> playerPanes = BrowserSafeState.set();
    private PlayerService playerService;
    private volatile PlayerDataManager playerDataManager;
    private PlayerManagementService playerManagementService;
    private ProfilePrewarm profilePrewarm;
    private PlayerAnalytics playerAnalytics;

    private IPlayerHistoryProvider historyProvider;

    private boolean playerPreparing;
    private long projectionRequest;
    private volatile PlayerRoster players = PlayerRoster.empty();
    private boolean rosterBaseline = true;
    private boolean listenerRegistered = false;
    private ServerUiCapabilityProvider.ContentPlayerSource standardFileSource;
    private volatile Actions actionSnapshot = EMPTY_ACTIONS;
    private int uiToken = 0;
    private volatile int playerActionsLoadToken = 0;
    private final Set<PlayerWatch> reSyncWatches = new HashSet<>();
    private final Set<HistoryWatch> historyWatches = new HashSet<>();
    private volatile ReSyncFlowClient reSyncWatchClient;
    private final Map<String, UnifiedPlayer> operationPlayers = BrowserSafeState.map();
    private final PlayerOperationRouter operationRouter = new PlayerOperationRouter();
    private final List<Consumer<PlayerListSnapshot>> playerListeners = BrowserSafeState.list();
    private final List<PlayerObservation> presenceObservers = BrowserSafeState.list();
    private final List<DemandSource> standardSources = new ArrayList<>();
    private volatile long policyGeneration;
    private PolicyProjection policyProjection;
    private PolicyFailure policyFailure;
    private long policyRefreshAt;
    private Async<Void> policyRead;
    private boolean policyReadRequired;
    private long streamGeneration;
    private long streamLoadToken;
    private boolean streamLoading;
    private DataSource dataSource;
    private DataSource parsingData;
    private List<DataLine> parsingLines;
    private boolean dataChanging;
    private final List<DataLease> dataLeases = new ArrayList<>();
    private volatile boolean playerBaselineActive;
    private final BrowserSafeState.LongValue playerBaseline = new BrowserSafeState.LongValue();
    private long publishedPlayerBaseline;
    private String playerPresenceIdentity = "";
    private volatile LoadState loadState = LoadState.LOADING;
    private volatile String loadFailure = "";
    private volatile ServerUiCapabilityProvider.Availability playerAvailability = ServerUiCapabilityProvider.Availability.loading("Loading Players");
    private volatile boolean residentPlayers;
    private boolean serviceReady;
    private boolean serviceLoading;
    private long capabilityToken;
    private volatile Object targetStamp;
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
    private long updateToken;
    private final Map<String, Long> fileUpdates = new HashMap<>();

    private PlayerManagerController(Object instance) {
        this(instance, defaultCapabilities(instance));
    }

    private PlayerManagerController(Object instance, ServerUiCapabilityProvider capabilities) {
        this.instance = instance;
        this.capabilities = capabilities == null ? ServerUiCapabilityProvider.unavailable() : capabilities;
        this.capabilities.addCapabilityListener(capabilityListener);
        operationRouter.register("resync", 200, operation -> operation.type() == PlayerOperation.Type.INVENTORY_EDIT
                && canEditPlayerInventory(operationPlayers.get(operation.operationId())) && operation.baseRevision() >= 0L, this::executeReSyncOperation);
        operationRouter.register("player-service", 100, operation -> operation.type() != PlayerOperation.Type.INVENTORY_EDIT && isServerRunning()
                && supportsBackendOperation(operation), this::executePlayerServiceOperation);
        operationRouter.register("files", 100, operation -> PlayerFiles.editable(operation.type()) && this.capabilities.serverStopped(this.instance)
                && this.capabilities.playerFilesAvailability(this.instance).available(), this::executeOfflineOperation);
    }

    public static PlayerManagerController getOrCreate(Object instance) {
        return getOrCreate(instance, defaultCapabilities(instance));
    }

    private record ControllerKey(ServerUiCapabilityProvider provider, ServerUiCapabilityProvider.ObservationKey key,
                                 PlayerManagerController previous, ServerUiCapabilityProvider previousProvider, Object previousTarget, boolean same) { }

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
        controller.adoptCapabilities(instance, selected, controller.capabilities.sameOwner(selected) && controller.capabilities.sameTarget(controller.instance, instance));
        return controller;
    }

    public static Async<PlayerManagerController> getOrCreateAsync(Object target, ServerUiCapabilityProvider provider) {
        return getOrCreateAsync(target, provider, null, () -> true);
    }

    public static Async<PlayerManagerController> getOrCreateAsync(Object target, ServerUiCapabilityProvider provider, Object stamp, BooleanSupplier current) {
        if (stamp != null && current.getAsBoolean()) {
            synchronized (registry) {
                PlayerManagerController resident = targets.get(target);
                if (resident != null && resident.instance == target && resident.capabilities == provider && Objects.equals(resident.targetStamp, stamp)) {
                    return Async.completed(resident);
                }
            }
        }
        Async<PlayerManagerController> result = Async.pending();
        Async.supplyAsync(() -> {
            ServerUiCapabilityProvider selected = (provider == null ? defaultCapabilities(target) : provider).owner(target);
            ServerUiCapabilityProvider.ObservationKey key = selected.observationKey(target);
            PlayerManagerController previous;
            synchronized (registry) { previous = registry.get(key); }
            ServerUiCapabilityProvider oldProvider = previous == null ? null : previous.capabilities;
            Object oldTarget = previous == null ? null : previous.instance;
            boolean same = previous != null && oldProvider.sameOwner(selected) && oldProvider.sameTarget(oldTarget, target);
            return new ControllerKey(selected, key, previous, oldProvider, oldTarget, same);
        }).whenComplete((key, failure) -> ScreenManager.getInstance().execute(() -> {
            if (result.isCancelled()) return;
            if (!current.getAsBoolean()) {
                result.fail(new IllegalStateException("Server Target Changed"));
                return;
            }
            if (failure != null) {
                result.fail(failure);
                return;
            }
            PlayerManagerController controller;
            synchronized (registry) {
                controller = registry.get(key.key());
                if (controller == null) {
                    controller = new PlayerManagerController(target, key.provider());
                    registry.put(key.key(), controller);
                }
            }
            boolean same = controller == key.previous() && controller.capabilities == key.previousProvider()
                    && controller.instance == key.previousTarget() && key.same();
            if (controller.instance == target && controller.capabilities == key.provider()) same = true;
            boolean changed = !same;
            controller.adoptCapabilities(target, key.provider(), same);
            if (stamp != null && !Objects.equals(stamp, controller.targetStamp)) {
                boolean replaced = controller.targetStamp != null;
                controller.targetStamp = stamp;
                if (replaced && !changed && controller.playerService != null) controller.reinitializeService();
            }
            if (stamp != null) {
                synchronized (registry) { targets.put(target, controller); }
            }
            result.complete(controller);
        }));
        return result;
    }

    private void adoptCapabilities(Object current, ServerUiCapabilityProvider next, boolean same) {
        boolean initialized;
        synchronized (this) {
            if (next == null || same) return;
            capabilities.removeCapabilityListener(capabilityListener);
            instance = current;
            capabilities = next;
            capabilityToken++;
            playerAvailability = ServerUiCapabilityProvider.Availability.loading("Loading Players");
            capabilities.addCapabilityListener(capabilityListener);
            initialized = playerService != null;
        }
        if (initialized) reinitializeService();
    }

    private record CapabilityState(ServerUiCapabilityProvider.Availability availability, boolean resident) { }

    private void capabilitiesChanged() {
        ServerUiCapabilityProvider provider = capabilities;
        Object server = instance;
        long generation = serviceGeneration;
        ScreenManager.getInstance().execute(() -> {
            if (provider != capabilities || server != instance || generation != serviceGeneration) return;
            long ticket = ++capabilityToken;
            Async.supplyAsync(() -> new CapabilityState(provider.availability(server, ServerUiCapabilityProvider.Capability.PLAYERS), provider.residentPlayers(server)))
                    .whenComplete((next, failure) -> ScreenManager.getInstance().execute(() -> {
                        if (ticket != capabilityToken || provider != capabilities || server != instance || generation != serviceGeneration) return;
                        if (failure != null) {
                            setLoadState(LoadState.FAILED, failure.getMessage());
                            return;
                        }
                        invalidatePolicyRead();
                        ServerUiCapabilityProvider.Availability previous = playerAvailability;
                        playerAvailability = next.availability();
                        if (playerService == null) {
                            residentPlayers = next.resident();
                            applyAvailability(next.availability());
                            return;
                        }
                        boolean recovering = next.availability().retryable() || isCapabilityLoading(next.availability());
                        if (!recovering && residentPlayers != next.resident()) {
                            reinitializeService();
                            return;
                        }
                        if (!Objects.equals(previous, next.availability())) {
                            if (next.availability().available()) {
                                if (unifiedPlayerSource != null) unifiedPlayerSource.refresh();
                            } else if (!recovering || loadState != LoadState.LOADED) {
                                applyAvailability(next.availability());
                            }
                        }
                        updatePlayerDemand();
                        syncPlayers();
                    }));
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
        if (playerService != null && !serviceReady && !serviceLoading) initializeService(true);
        else ensureServiceInitialized();
        ensureListenerRegistered();
        syncPlayers();
        if (serviceReady) {
            loadActionsAsync();
            if (unifiedPlayerSource != null) unifiedPlayerSource.refresh();
        }
    }

    private void ensureServiceInitialized() {
        if (playerService == null || playerDataManager == null) initializeService(false);
        else if (!serviceReady && !serviceLoading) initializeService(true);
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
        BrowserSafeState.BooleanValue queued = new BrowserSafeState.BooleanValue();
        ScreenManager screen = ScreenManager.getInstance();
        source.onChange(() -> {
            if (!queued.compareAndSet(false, true)) return;
            screen.executeQuiet(() -> {
                queued.set(false);
                if (source == playerService && generation == serviceGeneration) preparePlayers(source, generation);
            });
        });
        listenerRegistered = true;
        preparePlayers(source, generation);
    }

    private record ServiceParts(ServerUiCapabilityProvider.Availability availability, boolean resident,
                                List<IPlayerSource> supplemental, List<IActionExecutor> executors,
                                ServerUiCapabilityProvider.HistorySources history, List<IPlayerSource> standard,
                                List<PlayerDataSource> data) { }

    private void initializeService(boolean shutdownExisting) {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) {
                try { replacePlayerService(shutdownExisting, ended); }
                finally { dataChanging = false; }
            }
        } finally {
            completeData(ended);
        }
    }

    private void replacePlayerService(boolean shutdownExisting, List<DataEnd> ended) {
        dataChanging = true;
        removePresentationListener();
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
            if (profilePrewarm != null) profilePrewarm.bind(null);
            clearReSyncWatches();
            if (playerService != null) playerService.shutdown();
            if (historyProvider != null) historyProvider.shutdown();
            if (playerManagementService != null) playerManagementService.shutdown();
        }
        playerPreparing = false;
        projectionRequest++;
        players = PlayerRoster.empty();
        rosterBaseline = true;
        playerService = new PlayerService();
        playerDataManager = new PlayerDataManager();
        standardSources.clear();
        standardFileSource = null;
        unifiedPlayerSource = null;
        reSyncPlayerSource = null;
        listenerRegistered = false;
        backendPlayers = null;
        residentPlayers = false;
        serviceReady = false;
        serviceLoading = true;
        playerAvailability = ServerUiCapabilityProvider.Availability.loading("Loading Players");
        setLoadState(LoadState.LOADING, "");
        ServerUiCapabilityProvider owner = capabilities;
        Object target = instance;
        PlayerService service = playerService;
        long generation = serviceGeneration;
        historyProvider = new ControllerPlayerHistory(query -> owner.playerHistory(target, query), () -> backendPlayers, null);
        playerManagementService = new PlayerManagementService(playerDataManager, historyProvider, this::getPlayerDossier, this::requestPlayerDossier, this::isReSyncPlayerManagementAvailable);
        dataChanging = false;
        Async.supplyAsync(() -> prepareService(owner, target, service, generation))
                .whenComplete((parts, failure) -> ScreenManager.getInstance().execute(() -> applyService(owner, target, service, generation, parts, failure)));
    }

    private ServiceParts prepareService(ServerUiCapabilityProvider owner, Object target, PlayerService service, long generation) {
        Object api = owner.playerDataApi(target);
        ServerUiCapabilityProvider.Availability availability = owner.availability(target, ServerUiCapabilityProvider.Capability.PLAYERS);
        boolean resident = owner.residentPlayers(target);
        List<IPlayerSource> supplemental = owner.supplementalPlayerSources(target, null).stream().filter(Objects::nonNull).toList();
        List<IActionExecutor> executors = owner.supplementalPlayerActionExecutors(target, null).stream().filter(Objects::nonNull).toList();
        ServerUiCapabilityProvider.HistorySources history = owner.playerHistory(target, api, null, name -> service.getRegistry().getAll().stream()
                .filter(player -> player.getName() != null && player.getName().equalsIgnoreCase(name))
                .map(UnifiedPlayer::getUuid).findFirst().orElse(null)).orElse(null);
        List<IPlayerSource> standard = owner.standardPlayerSources(target, api, null, history == null ? null : history.collector())
                .stream().filter(Objects::nonNull).toList();
        List<PlayerDataSource> data = owner.playerDataSources(target, api, () -> generation == serviceGeneration ? backendPlayers : null)
                .stream().filter(Objects::nonNull).toList();
        return new ServiceParts(availability, resident, supplemental, executors, history, standard, data);
    }

    private void applyService(ServerUiCapabilityProvider owner, Object target, PlayerService service, long generation, ServiceParts parts, Throwable failure) {
        if (owner != capabilities || target != instance || generation != serviceGeneration || service != playerService) return;
        if (failure != null) {
            failService(failure);
            return;
        }
        try {
            residentPlayers = parts.resident();
            playerAvailability = parts.availability();
            applyAvailability(parts.availability());
            unifiedPlayerSource = new UnifiedPlayerSource(owner, target);
            service.registerSource(unifiedPlayerSource);
            reSyncPlayerSource = new ReSyncPlayerSource();
            service.registerSource(reSyncPlayerSource);
            for (IPlayerSource source : parts.supplemental()) service.registerSource(source);
            for (IActionExecutor executor : parts.executors()) service.registerExecutor(executor);
            IPlayerHistoryProvider standardHistory = parts.history() == null ? null : parts.history().provider();
            ReSyncPlayerHistory archive = new ReSyncPlayerHistory(path -> owner.listFiles(target, path), path -> owner.readFile(target, path));
            historyProvider.shutdown();
            playerManagementService.shutdown();
            if (playerAnalytics != null) playerAnalytics.close();
            playerAnalytics = null;
            historyProvider = new ControllerPlayerHistory(query -> owner.playerHistory(target, query), () -> backendPlayers, standardHistory, archive);
            service.registerSource(archive);
            for (IPlayerSource source : parts.standard()) {
                if (source instanceof ServerUiCapabilityProvider.ContentPlayerSource contentSource) {
                    standardFileSource = contentSource;
                    contentSource.onContent((name, content) -> {
                        if (contentSource == standardFileSource && generation == serviceGeneration) applyFileUpdate(name, content, true);
                    });
                }
                DemandSource demand = new DemandSource(source);
                standardSources.add(demand);
                service.registerSource(demand);
            }
            for (PlayerDataSource source : parts.data()) playerDataManager.registerSource(source);
            historyProvider.initialize();
            playerManagementService = new PlayerManagementService(playerDataManager, historyProvider, this::getPlayerDossier, this::requestPlayerDossier, this::isReSyncPlayerManagementAvailable);
            serviceReady = true;
            serviceLoading = false;
            if (profilePrewarm != null) profilePrewarm.bind(playerManagementService);
            ensureListenerRegistered();
            loadActionsAsync();
            updatePlayerDemand();
            if (policyDemanded() && !residentPlayers) refreshWhitelist().exceptionally(error -> null);
            syncPlayers();
        } catch (RuntimeException error) {
            failService(error);
        }
    }

    private void failService(Throwable failure) {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) {
                serviceReady = false;
                serviceLoading = false;
                setLoadState(LoadState.FAILED, failure.getMessage() == null ? "Could Not Load Players" : failure.getMessage());
                retireDataStream(failure, ended);
            }
        } finally {
            completeData(ended);
        }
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
        Object target = instance;
        Async.supplyAsync(() -> owner.readPlayerActions(target)).thenCompose(request -> request)
                .thenCompose(content -> Async.supplyAsync(() -> prepareActions(content)))
                .whenComplete((actions, failure) -> ScreenManager.getInstance().execute(() ->
                        applyLoadedActions(loadToken, generation, owner, target, failure == null ? actions : EMPTY_ACTIONS)));
    }

    private static Actions prepareActions(String content) {
        if (content == null || content.isEmpty()) return EMPTY_ACTIONS;
        try {
            List<PlayerAction> loaded = PlayerActionJson.read(content);
            return loaded == null ? EMPTY_ACTIONS : new Actions(loaded.stream()
                    .map(action -> new ActionValue(action.uuid, action.name, action.icon, action.command)).toList());
        } catch (Exception failure) {
            return EMPTY_ACTIONS;
        }
    }

    private void applyLoadedActions(int loadToken, long generation, ServerUiCapabilityProvider owner, Object target, Actions actions) {
        synchronized (this) {
            if (loadToken != playerActionsLoadToken || generation != serviceGeneration || owner != capabilities || target != instance) return;
            if (!actionSnapshot.equals(actions)) actionSnapshot = actions;
        }
        publishPlayers();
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
        syncPresentationListener();
        boolean demanded = presenceDemanded();
        for (DemandSource source : standardSources) source.setDemand(policyDemanded() && !residentPlayers);
        if (!policyDemanded()) {
            stopBackgroundDataStream();
            suspendPolicies();
        }
        if (unifiedPlayerSource != null) unifiedPlayerSource.setDemand(demanded);
        if (reSyncPlayerSource != null) reSyncPlayerSource.setDemand(demanded);
        if (policyDemanded() && residentPlayers) observePolicies();
        if (serviceReady) ensureBackgroundDataStream();
        if (playerService != null && players.full() != policyDemanded()) preparePlayers(playerService, serviceGeneration);
    }

    private boolean policyDemanded() {
        return ScreenManager.getInstance().presentationActive() && (!playerPanes.isEmpty() || !playerListeners.isEmpty());
    }

    private void syncPresentationListener() {
        boolean interested = !playerPanes.isEmpty() || !playerListeners.isEmpty() || !reSyncWatches.isEmpty() || !historyWatches.isEmpty();
        if (interested == presentationListening) return;
        if (interested) {
            presentationListening = true;
            ScreenManager.getInstance().addPresentationListener(presentationListener);
        } else removePresentationListener();
    }

    private void removePresentationListener() {
        if (!presentationListening) return;
        presentationListening = false;
        ScreenManager.getInstance().removePresentationListener(presentationListener);
    }

    private void presentationChanged() {
        for (PlayersContainer pane : List.copyOf(playerPanes)) pane.presentationChanged();
        updatePlayerDemand();
        syncReSyncWatches();
        if (policyDemanded() && players.full()) publishPlayers();
    }

    private boolean presenceDemanded() {
        return policyDemanded() || !presenceObservers.isEmpty() || policyReadRequired && policyRead != null && !policyRead.isDone();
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
            observation.accept(new PlayerListSnapshot(players.online(), true, players.snapshot().presenceKnown(), players.snapshot().onlinePlayers()));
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
        @Override public void enable() { enabled = true; setDemand(policyDemanded() && !residentPlayers); }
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
        applyFileUpdate(fileName, content, false);
    }

    private void applyFileUpdate(String fileName, String content, boolean validated) {
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        long generation = serviceGeneration;
        ScreenManager.getInstance().execute(() -> {
            if (provider != capabilities || target != instance || generation != serviceGeneration) return;
            String name = fileName == null ? "" : fileName.substring(fileName.lastIndexOf('/') + 1);
            boolean policy = List.of("ops.json", "banned-players.json", "banned-ips.json").contains(name);
            boolean members = "whitelist.json".equals(name);
            boolean properties = "server.properties".equals(name);
            boolean tracked = policy || members || "usercache.json".equals(name);
            if (residentPlayers && (properties || tracked)) {
                invalidatePolicyRead();
                if (policyDemanded()) refreshPolicies().exceptionally(error -> null);
                return;
            }
            if (tracked && !validated && standardFileSource != null && policyDemanded()) {
                standardFileSource.updateFromContent(name, content);
                return;
            }
            boolean whitelist = properties || members;
            if (policy || whitelist) {
                long ticket = ++updateToken;
                fileUpdates.put(name, ticket);
                if (policy) fileGeneration++;
                if (whitelist) whitelistGeneration++;
                BooleanSupplier current = () -> provider == capabilities && target == instance && generation == serviceGeneration
                        && Objects.equals(fileUpdates.get(name), ticket);
                prepareFiles(next -> {
                    if (policy) next.accept(name, true, content);
                    else if (properties) next.properties(content);
                    else next.members(content);
                }, current).thenCompose(ignored -> projectFiles().exceptionally(error -> null)).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (!current.getAsBoolean()) return;
                    if (failure != null && policyDemanded()) Notification.error("Player File Could Not Load", failure);
                    syncPlayers();
                    if (properties && isWhitelistEnabled() && !playerFiles.snapshot().ready()) refreshWhitelist().exceptionally(error -> null);
                }));
            }
        });
    }

    public void fullRefresh() {
        if (playerService != null && !serviceReady && !serviceLoading) initializeService(true);
        else ensureServiceInitialized();
        if (!serviceReady) return;
        updatePlayerDemand();
        syncPlayers();
        refreshWhitelist().exceptionally(error -> null);
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        long generation = serviceGeneration;
        long ticket = ++capabilityToken;
        Async.supplyAsync(() -> {
            provider.preparePlayerSources(target);
            return provider.availability(target, ServerUiCapabilityProvider.Capability.PLAYERS);
        }).whenComplete((availability, failure) -> ScreenManager.getInstance().execute(() -> {
            if (ticket != capabilityToken || generation != serviceGeneration || provider != capabilities || target != instance) return;
            if (failure != null) {
                setLoadState(LoadState.FAILED, failure.getMessage());
                return;
            }
            playerAvailability = availability;
            if (!availability.available()) {
                applyAvailability(availability);
                if (isCapabilityLoading(availability)) Async.supplyAsync(() -> provider.refresh(target)).thenCompose(request -> request).exceptionally(error -> null);
            } else if (loadState != LoadState.LOADED) {
                setLoadState(LoadState.LOADING, "");
            }
            playerService.refreshSources();
        }));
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
        return players.online().size();
    }

    public List<UnifiedPlayer> getOnlinePlayers() {
        if (playerService == null) {
            return List.of();
        }
        return players.online();
    }

    private String playerPresenceIdentity() {
        PlayerSnapshot backend = backendPlayers;
        ReSyncPlayerSource source = reSyncPlayerSource;
        if (source != null && source.currentRoster()
                && (backend == null || backend.availability().status() != PlayerSnapshot.Status.STOPPED || !backend.presenceCurrent(System.currentTimeMillis()))) {
            return "resync:" + source.binding + ":" + source.rosterGeneration;
        }
        if (backend != null && backend.complete() && backend.presenceCurrent(System.currentTimeMillis())) {
            return "controller:" + backend.owner() + ":" + backend.epoch() + ":" + backend.generation();
        }
        return "";
    }

    public void addPlayerListener(Consumer<PlayerListSnapshot> listener) {
        if (listener == null || playerListeners.contains(listener)) return;
        playerListeners.add(listener);
        ensureServiceInitialized();
        ensureListenerRegistered();
        if (policyDemanded() && players.full()) listener.accept(new PlayerListSnapshot(players.snapshot().players(), true, players.snapshot().presenceKnown(), players.snapshot().onlinePlayers()));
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
            if (residentPlayers) refreshPolicies().exceptionally(error -> null);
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
        playerBaseline.incrementAndGet();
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
        return !dataLeases.isEmpty() || policyDemanded() && !residentPlayers && isServerRunning();
    }

    private void ensureBackgroundDataStream() {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) { ensureBackgroundDataStream(ended); }
        } finally {
            completeData(ended);
        }
    }

    private record StreamParts(ServerUiCapabilityProvider.DataStream stream, String prefix, List<String> files) { }

    private void ensureBackgroundDataStream(List<DataEnd> ended) {
        if (dataChanging || !serviceReady || dataSource != null || streamLoading || !dataDemanded()) return;
        long ticket = ++streamLoadToken;
        long generation = serviceGeneration;
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        streamLoading = true;
        Async.supplyAsync(() -> {
            ServerUiCapabilityProvider.DataStream stream = provider.dataStream(target)
                    .orElseThrow(() -> new UnsupportedOperationException("Server Data Stream Is Unavailable"));
            if (!stream.current()) throw new IllegalStateException("Server Data Source Changed");
            String root = stream.root();
            if (root == null) root = provider.serverDataRoot(target);
            if (root == null) root = "";
            root = root.replace('\\', '/');
            String prefix = root.isBlank() || root.endsWith("/") ? root : root + "/";
            List<String> files = List.of("server.properties", "ops.json", "banned-players.json", "banned-ips.json", "whitelist.json", "usercache.json")
                    .stream().map(file -> prefix + file).toList();
            return new StreamParts(stream, prefix, files);
        }).whenComplete((parts, failure) -> ScreenManager.getInstance().execute(() -> applyStream(ticket, generation, provider, target, parts, failure)));
    }

    private void applyStream(long ticket, long generation, ServerUiCapabilityProvider provider, Object target, StreamParts parts, Throwable failure) {
        List<DataEnd> ended = new ArrayList<>();
        try {
            synchronized (this) {
                if (ticket != streamLoadToken || generation != serviceGeneration || provider != capabilities || target != instance) return;
                streamLoading = false;
                if (!dataDemanded() || dataSource != null) return;
                if (failure != null) {
                    endDataLeases(null, failure, ended);
                    return;
                }
                DataSource source = new DataSource(parts.stream());
                dataSource = source;
                for (DataLease lease : dataLeases) {
                    lease.source = source;
                    lease.baseline = true;
                }
                source.opening = true;
                Async.supplyAsync(() -> {
                    if (source.retiring || !source.stream.current()) throw new IllegalStateException("Server Data Source Changed");
                    return source.stream.streamData(parts.prefix() + "logs/latest.log", parts.files(),
                            (line, text) -> ScreenManager.getInstance().execute(() -> acceptData(source, line, text)));
                }).whenComplete((stream, error) -> ScreenManager.getInstance().execute(() -> {
                    List<DataEnd> completed = new ArrayList<>();
                    try {
                        synchronized (PlayerManagerController.this) {
                            source.opening = false;
                            if (error != null) {
                                source.settled = true;
                                source.failure = error;
                            } else {
                                stream.whenComplete((ignored, result) -> ScreenManager.getInstance().execute(() -> settleData(source, result)));
                            }
                            if (source.retiring) stopDataSource(source, completed);
                            finishDataSource(source, completed);
                        }
                    } finally {
                        completeData(completed);
                    }
                }));
            }
        } finally {
            completeData(ended);
        }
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
        streamLoadToken++;
        streamLoading = false;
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
        Async.supplyAsync(() -> {
            source.stream.stopStream();
            return null;
        }).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            List<DataEnd> completed = new ArrayList<>();
            try {
                synchronized (PlayerManagerController.this) {
                    if (failure != null) endDataLeases(source, failure, completed);
                    source.stopping = false;
                    finishDataSource(source, completed);
                }
            } finally {
                completeData(completed);
            }
        }));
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
        private volatile boolean retiring;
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

    public record CrowdEquipment(Map<UUID, Map<String, MinecraftRenderItem>> items, Set<UUID> failed) {
        public CrowdEquipment {
            items = Map.copyOf(items);
            failed = Set.copyOf(failed);
        }
    }

    public Async<CrowdEquipment> readCrowdEquipment(List<UnifiedPlayer> players, Consumer<Map<UUID, Map<String, MinecraftRenderItem>>> residentReady) {
        PlayerDataManager source = playerDataManager;
        if (!serviceReady || source == null) return Async.completed(new CrowdEquipment(Map.of(), Set.of()));
        long revision = source.identityRevision();
        PlayerSnapshot captured = backendPlayers;
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        String server = getReSyncServerId();
        BooleanSupplier current = () -> playerDataManager == source && source.identityRevision() == revision && provider == capabilities && target == instance;
        TaskScheduler scheduler = TaskSchedulers.current();
        return AsyncTools.supply(scheduler, () -> {
            Map<UUID, Map<String, MinecraftRenderItem>> items = new LinkedHashMap<>();
            if (!current.getAsBoolean()) return items;
            for (UnifiedPlayer player : players) {
                PlayerData data = liveEquipment(player);
                if (data == null) {
                    PlayerDataManager.Resident resident = source.resident(player.getUuid(), player.getName(), player.isOnline());
                    if (resident.inventory()) data = resident.data();
                }
                if (data != null) items.put(player.getUuid(), PlayerAppearance.projectEquipment(server, data));
            }
            return items;
        }).thenCompose(items -> {
            if (!current.getAsBoolean()) return Async.completed(new CrowdEquipment(Map.of(), Set.of()));
            List<UnifiedPlayer> missing = players.stream().filter(player -> !items.containsKey(player.getUuid())).toList();
            if (missing.isEmpty()) return Async.completed(new CrowdEquipment(items, Set.of()));
            if (!items.isEmpty()) residentReady.accept(Map.copyOf(items));
            if (captured != null && !captured.owner().isBlank()) {
                List<UUID> ids = missing.stream().map(UnifiedPlayer::getUuid).toList();
                PlayerEquipment.Query query = new PlayerEquipment.Query(captured.stamp(), ids);
                Async<PlayerEquipment.Snapshot> request = Async.supplyAsync(() -> provider.playerEquipment(target, query)).thenCompose(value -> value);
                Async<PlayerEquipment.Snapshot> bounded = policyDeadline(request, Duration.ofMillis(provider.playerTimeoutMillis(target)));
                return bounded.exceptionally(failure -> null).thenCompose(reply -> {
                    if (!current.getAsBoolean()) return Async.completed(new CrowdEquipment(Map.of(), Set.of()));
                    if (reply == null) return readFallbackCrowdEquipment(missing, source, server, current, items);
                    return AsyncTools.supply(scheduler, () -> {
                        if (!current.getAsBoolean()) return new CrowdEquipment(Map.of(), Set.of());
                        PlayerSnapshot latest = backendPlayers;
                        if (latest == null || !samePlayerOwner(captured.stamp(), latest.stamp())
                                || !samePlayerOwner(query.expected(), reply.stamp())) return new CrowdEquipment(items, Set.copyOf(ids));
                        Set<UUID> remaining = new HashSet<>(ids);
                        for (PlayerEquipment.Entry entry : reply.entries()) {
                            if (!remaining.remove(entry.player())) return new CrowdEquipment(items, Set.copyOf(ids));
                            PlayerEquipment.Look look = entry.equipment();
                            items.put(entry.player(), look == null ? Map.of()
                                    : PlayerAppearance.projectEquipment(server, look.armor(), look.mainHand(), look.offHand()));
                        }
                        return new CrowdEquipment(items, remaining);
                    });
                });
            }
            return readFallbackCrowdEquipment(missing, source, server, current, items);
        });
    }

    private Async<CrowdEquipment> readFallbackCrowdEquipment(List<UnifiedPlayer> missing, PlayerDataManager source, String server,
                                                             BooleanSupplier current, Map<UUID, Map<String, MinecraftRenderItem>> base) {
        Map<UUID, Map<String, MinecraftRenderItem>> items = new LinkedHashMap<>(base);
        Set<UUID> failed = new HashSet<>();
        int limit = Math.min(missing.size(), 4);
        List<Async<Void>> reads = new ArrayList<>(limit);
        for (int index = 0; index < limit; index++) {
            UnifiedPlayer player = missing.get(index);
            reads.add(readSingleCrowdEquipment(player, source, server, current).whenComplete((gear, failure) -> {
                synchronized (items) {
                    if (failure == null && gear != null) items.put(player.getUuid(), gear);
                    else failed.add(player.getUuid());
                }
            }).thenApply(ignored -> null));
        }
        return Async.allOf(reads.toArray(Async[]::new)).handle((ignored, failure) -> {
            synchronized (items) { return new CrowdEquipment(items, failed); }
        });
    }

    private Async<Map<String, MinecraftRenderItem>> readSingleCrowdEquipment(UnifiedPlayer player, PlayerDataManager source, String server, BooleanSupplier current) {
        Async<Map<String, MinecraftRenderItem>> result = Async.pending();
        BooleanSupplier active = () -> !result.isDone() && current.getAsBoolean();
        AsyncTools.run(TaskSchedulers.current(), () -> {
            if (!active.getAsBoolean()) {
                result.complete(null);
                return;
            }
            Async<PlayerData> live;
            try { live = crowdLiveEquipment(player); }
            catch (RuntimeException failure) { live = Async.failed(failure); }
            result.onCancel(live::cancel);
            live.whenComplete((data, failure) -> {
                try {
                    if (!active.getAsBoolean() || data != null) {
                        finishCrowdEquipment(result, active, server, data);
                        return;
                    }
                    PlayerDataManager.Resident resident = source.resident(player.getUuid(), player.getName(), player.isOnline());
                    if (resident.inventory()) finishCrowdEquipment(result, active, server, resident.data());
                    else source.refreshIfDue(player.getUuid(), player.getName(), player.isOnline(), 5000L).whenComplete((loaded, error) -> {
                        PlayerDataManager.Resident ready = source.resident(player.getUuid(), player.getName(), player.isOnline());
                        finishCrowdEquipment(result, active, server, ready.inventory() ? ready.data() : null);
                    });
                } catch (RuntimeException error) {
                    result.fail(error);
                }
            });
        }).whenComplete((unused, failure) -> {
            if (failure != null) result.fail(failure);
        });
        return result;
    }

    private static void finishCrowdEquipment(Async<Map<String, MinecraftRenderItem>> result, BooleanSupplier current, String server, PlayerData data) {
        try {
            result.complete(current.getAsBoolean() && data != null ? PlayerAppearance.projectEquipment(server, data) : null);
        } catch (RuntimeException error) {
            result.fail(error);
        }
    }

    private Async<PlayerData> crowdLiveEquipment(UnifiedPlayer player) {
        if (!player.isOnline() || !isReSyncPlayerManagementAvailable()) return Async.completed(null);
        PlayerData cached = liveEquipment(player);
        if (cached != null) return Async.completed(cached);
        AutoCloseable lease = watchPlayer(player.getUuid(), false);
        Async<PlayerData> result = Async.pending();
        TaskScheduler scheduler = TaskSchedulers.current();
        long until = System.nanoTime() + Duration.ofMillis(1800).toNanos();
        try {
            TaskScheduler.ScheduledTask task = scheduler.scheduleAtFixedRate(() -> {
                try {
                    PlayerData data = liveEquipment(player);
                    if (data != null || System.nanoTime() >= until || !isReSyncPlayerManagementAvailable()) result.complete(data);
                } catch (RuntimeException error) {
                    result.fail(error);
                }
            }, Duration.ofMillis(100), Duration.ofMillis(120));
            result.whenComplete((data, failure) -> {
                task.cancel();
                try { scheduler.execute(() -> closeCrowdWatch(lease)); }
                catch (RuntimeException ignored) { closeCrowdWatch(lease); }
            });
            return result;
        } catch (RuntimeException error) {
            closeCrowdWatch(lease);
            return Async.failed(error);
        }
    }

    private PlayerData liveEquipment(UnifiedPlayer player) {
        if (!player.isOnline() || !isReSyncPlayerManagementAvailable()) return null;
        PlayerDossier dossier = getPlayerDossier(player.getUuid());
        if (dossier == null || !dossier.isOnline()) return null;
        var facet = dossier.getFacets().get("playerData");
        if (facet == null || !facet.getData().containsKey("inventory")) return null;
        PlayerDataContribution data = ReSyncPlayerDataAdapter.adapt(dossier, 0);
        return data != null && data.sections().contains(PlayerSection.INVENTORY) ? data.data() : null;
    }

    private static void closeCrowdWatch(AutoCloseable watch) {
        try { watch.close(); } catch (Exception ignored) { }
    }

    public PlayerManagementService getPlayerManagementService() {
        ensureServiceInitialized();
        return playerManagementService;
    }

    ProfilePrewarm watchEquipment(UnifiedPlayer player, Consumer<Map<String, MinecraftRenderItem>> gear) {
        ensureServiceInitialized();
        ProfilePrewarm watch = new ProfilePrewarm(player.snapshot(), gear);
        watch.sync();
        return watch;
    }

    ProfilePrewarm watchPreview(UnifiedPlayer player, Consumer<PlayerManagementSnapshot> listener) {
        ensureServiceInitialized();
        ProfilePrewarm watch = new ProfilePrewarm(player.snapshot(), null);
        watch.preview = listener;
        watch.sync();
        return watch;
    }

    public ProfilePrewarm prewarmPlayerProfile(UnifiedPlayer player, Consumer<Map<String, MinecraftRenderItem>> gear) {
        ensureServiceInitialized();
        if (profilePrewarm != null) profilePrewarm.retire();
        ProfilePrewarm next = new ProfilePrewarm(player.snapshot(), gear);
        profilePrewarm = next;
        if (serviceReady) next.bind(playerManagementService);
        return next;
    }

    public boolean claimProfilePrewarm(UnifiedPlayer player, PlayerManagementService owner) {
        ProfilePrewarm current = profilePrewarm;
        if (current == null || !current.opening || current.owner != owner || !current.player.getUuid().equals(player.getUuid())) return false;
        current.retire();
        return true;
    }

    public final class ProfilePrewarm implements AutoCloseable {
        private final Object preparing = new Object();
        private UnifiedPlayer player;
        private Consumer<Map<String, MinecraftRenderItem>> gear;
        private Consumer<PlayerManagementSnapshot> preview;
        private PlayerManagementService owner;
        private volatile PlayerManagementService.Subscription subscription;
        private AutoCloseable watch;
        private TaskScheduler.ScheduledTask expiry;
        private PlayerData projected;
        private long projection;
        private volatile long binding;
        private boolean opening;
        private volatile boolean retired;

        private ProfilePrewarm(UnifiedPlayer player, Consumer<Map<String, MinecraftRenderItem>> gear) {
            this.player = player;
            this.gear = gear;
        }

        void sync() { bind(serviceReady ? playerManagementService : null); }

        private void bind(PlayerManagementService next) {
            bind(next, player);
        }

        public void retarget(UnifiedPlayer next) {
            if (retired || opening || next == player || !player.getUuid().equals(next.getUuid())) return;
            if (player.presence() == next.presence() && Objects.equals(player.getName(), next.getName())) return;
            bind(owner, next.snapshot());
        }

        private void bind(PlayerManagementService next, UnifiedPlayer target) {
            if (retired || owner == next && player == target) return;
            if (owner != null && gear != null) gear.accept(Map.of());
            release();
            owner = next;
            player = target;
            if (next == null) return;
            if (target.isOnline()) {
                try { watch = watchPlayer(target.getUuid(), preview != null); } catch (RuntimeException ignored) { }
            }
            boolean requestDossier = watch == null;
            long ticket = binding;
            try {
                TaskSchedulers.current().execute(() -> {
                    synchronized (preparing) {
                        if (retired || binding != ticket) return;
                        try {
                            PlayerManagementService.Subscription opened = next.prewarm(target, snapshot -> accept(next, ticket, snapshot), requestDossier);
                            subscription = opened;
                            if (retired || binding != ticket) opened.close();
                        } catch (RuntimeException ignored) { }
                    }
                });
            } catch (RuntimeException ignored) { }
        }

        private void accept(PlayerManagementService source, long ticket, PlayerManagementSnapshot snapshot) {
            if (retired || binding != ticket || source != playerManagementService) return;
            if (preview != null) {
                preview.accept(snapshot);
                return;
            }
            if (gear == null) return;
            PlayerData data = snapshot.equipmentData();
            PlayerData previous = projected;
            if (previous == data || previous != null && data != null && previous.inventory() == data.inventory() && previous.armor() == data.armor()
                    && previous.offhand() == data.offhand() && previous.selectedSlot() == data.selectedSlot()) return;
            projected = data;
            long sequence = ++projection;
            if (data == null) {
                gear.accept(Map.of());
                return;
            }
            String server = getReSyncServerId();
            try {
                TaskSchedulers.current().execute(() -> {
                    if (retired || binding != ticket) return;
                    Map<String, MinecraftRenderItem> items = PlayerAppearance.projectEquipment(server, data);
                    ScreenManager.getInstance().execute(() -> {
                        if (!retired && binding == ticket && projection == sequence && gear != null && source == playerManagementService) gear.accept(items);
                    });
                });
            } catch (RuntimeException ignored) { }
        }

        public void opening() {
            if (retired || opening) return;
            try {
                expiry = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().executeQuiet(this::retire), Duration.ofSeconds(3));
                opening = true;
            } catch (RuntimeException ignored) { }
        }

        private void release() {
            binding++;
            projected = null;
            PlayerManagementService.Subscription previous = subscription;
            subscription = null;
            if (previous != null) {
                try { previous.close(); } catch (RuntimeException ignored) { }
            }
            if (watch != null) {
                try { watch.close(); } catch (Exception ignored) { }
                watch = null;
            }
        }

        private void retire() {
            if (retired) return;
            retired = true;
            gear = null;
            preview = null;
            if (expiry != null) expiry.cancel();
            if (profilePrewarm == this) profilePrewarm = null;
            release();
        }

        @Override public void close() {
            gear = null;
            if (!opening) retire();
        }
    }

    public PlayerAnalytics getPlayerAnalytics() {
        ensureServiceInitialized();
        if (playerAnalytics == null) playerAnalytics = new PlayerAnalytics(historyProvider, this::getPlayerDossier, this::requestPlayerDossier, this::isReSyncPlayerManagementAvailable,
                (person, force) -> getPlayerManagementService().statistics(person.id(), person.name(), force), this::readAnalyticsStatistics, capabilities.playerStatisticsBatchSize());
        return playerAnalytics;
    }

    public List<UnifiedPlayer> analyticsRoster() {
        PlayerSnapshot backend = backendPlayers;
        if (!serviceReady || !players.full() || residentPlayers && backend == null) return null;
        List<UnifiedPlayer> roster = players.snapshot().players();
        if (roster.isEmpty() && (loadState != LoadState.LOADED || residentPlayers && !backend.complete() && policyProjection == null)) return null;
        return roster;
    }

    private Async<PlayerStatistics.Snapshot> readAnalyticsStatistics(List<UUID> players) {
        PlayerSnapshot captured = backendPlayers;
        if (captured == null || captured.owner().isBlank() || captured.epoch().isBlank()) return Async.completed(null);
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        PlayerStatistics.Query query = new PlayerStatistics.Query(captured.stamp(), players);
        return provider.playerStatistics(target, query).thenApply(result -> {
            PlayerSnapshot latest = backendPlayers;
            if (provider != capabilities || target != instance || latest == null || !samePlayerOwner(captured.stamp(), latest.stamp())) {
                throw new IllegalStateException("Player Server Changed. Refresh Players");
            }
            return PlayerStatistics.checked(query, result);
        });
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
        return playerAvailability;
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
        return availability != null && (availability.state() == ServerUiCapabilityProvider.ReadState.LOADING
                || "Server Capabilities Are Loading".equals(availability.reason()));
    }

    private void unifiedPlayersLoaded(UnifiedPlayerSource source) {
        if (source != unifiedPlayerSource) return;
        synchronized (playerFiles) {
            if (policyFailure != null && !policyFailure.matches(capabilities, instance, serviceGeneration, backendPlayers)) policyFailure = null;
            if (residentPlayers && policyDemanded() && policyProjection == null) {
                PlayerSnapshot snapshot = backendPlayers;
                if (snapshot == null || snapshot.owner().isBlank()) {
                    String reason = snapshot == null ? "" : snapshot.availability().reason();
                    setLoadState(LoadState.FAILED, reason.isBlank() ? "Player State Is Unavailable" : reason);
                } else if (policyFailure == null && !snapshot.presenceCurrent(System.currentTimeMillis())) {
                    setLoadState(LoadState.LOADING, "");
                } else setLoadState(LoadState.LOADED, policyFailure == null ? "" : policyFailure.message());
                return;
            }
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

    public AutoCloseable watchPlayer(UUID playerId) { return watchPlayer(playerId, true); }

    private synchronized AutoCloseable watchPlayer(UUID playerId, boolean refreshControls) {
        if (playerId == null) return () -> {};
        PlayerWatch watch = new PlayerWatch(playerId, refreshControls);
        reSyncWatches.add(watch);
        try {
            syncPresentationListener();
            syncReSyncWatches();
            watch.bind(reSyncWatchClient);
            return watch;
        } catch (RuntimeException | Error failure) {
            try { watch.close(); } catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public synchronized AutoCloseable watchHistory(UUID player, Set<String> categories) {
        HistoryWatch watch = new HistoryWatch(player, Set.copyOf(categories));
        historyWatches.add(watch);
        syncPresentationListener();
        syncReSyncWatches();
        watch.bind(reSyncWatchClient);
        return watch;
    }

    ReSyncFlowClient playerRecordingClient() {
        RemotelyClient client = RemotelyClient.INSTANCE;
        FlowManager manager = client == null ? null : client.getFlowManager();
        if (manager == null) return null;
        String server = getReSyncServerId();
        return server == null || server.isBlank() ? null : manager.existingFlowClient(server);
    }

    ReSyncFlowClient playerVisualClient() {
        FlowManager manager = RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
        ReSyncFlowClient client = manager == null || !isReSyncPlayerManagementAvailable() ? null : manager.ensureFlowClient(getReSyncServerId());
        return client != null && client.supportsPlayerVisuals() ? client : null;
    }

    private synchronized void syncReSyncWatches() {
        FlowManager manager = RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
        ReSyncFlowClient next = !ScreenManager.getInstance().presentationActive() || manager == null || !isReSyncPlayerManagementAvailable() ? null : manager.ensureFlowClient(getReSyncServerId());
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
                syncPresentationListener();
                syncReSyncWatches();
            }
        }
    }

    private final class PlayerWatch implements AutoCloseable {
        private final UUID player;
        private final boolean refreshControls;
        private ReSyncFlowClient source;
        private AutoCloseable lease;
        private boolean closed;

        private PlayerWatch(UUID player, boolean refreshControls) {
            this.player = player;
            this.refreshControls = refreshControls;
        }

        private void bind(ReSyncFlowClient next) {
            if (closed || source == next) return;
            if (lease != null) {
                try { lease.close(); } catch (Exception ignored) { }
            }
            source = next;
            lease = next == null ? null : next.watchPlayerData(player, refreshControls);
        }

        @Override
        public void close() {
            synchronized (PlayerManagerController.this) {
                if (closed) return;
                bind(null);
                closed = true;
                reSyncWatches.remove(this);
                syncPresentationListener();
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
        operationPlayers.put(operation.operationId(), player);
        return operationRouter.execute(operation).whenComplete((result, error) -> operationPlayers.remove(operation.operationId(), player));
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
        runModeration(player, PlayerOperation.Type.KICK, reason, false);
    }

    public Async<PlayerOperationResult> banPlayer(UnifiedPlayer player, String reason, boolean ipBan) {
        return runModeration(player, PlayerOperation.Type.BAN, reason, ipBan);
    }

    public void unbanPlayer(UnifiedPlayer player) {
        runModeration(player, PlayerOperation.Type.UNBAN, "", isIpUnban(player, PlayerOperation.Type.UNBAN));
    }

    public void toggleOp(UnifiedPlayer player) {
        runModeration(player, player.isOp() ? PlayerOperation.Type.DEOP : PlayerOperation.Type.OP, "", false);
    }

    private Async<PlayerOperationResult> runModeration(UnifiedPlayer player, PlayerOperation.Type type, String reason, boolean flag) {
        String name = PlayerDetails.name(player);
        return AsyncTools.withTimeout(submitPlayerOperation(player, type, reason, flag), TaskSchedulers.current(), Duration.ofSeconds(25))
                .whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> PlayerActionMenu.showResult(PlayerActionMenu.label(type), name, result, failure)));
    }

    public boolean isWhitelistEnabled() {
        return playerFiles.snapshot().enabled();
    }

    public boolean isWhitelisted(UnifiedPlayer player) {
        return player != null && playerFiles.snapshot().players().containsKey(player.getUuid());
    }

    UnifiedPlayer currentPlayer(UUID id) {
        PlayerService service = playerService;
        return service == null ? null : service.getRegistry().get(id);
    }

    private static <T> Async<T> onUi(Supplier<T> work) {
        Async<T> result = Async.pending();
        ScreenManager.getInstance().execute(() -> {
            try { result.complete(work.get()); }
            catch (RuntimeException failure) { result.fail(failure); }
        });
        return result;
    }

    public Async<Void> refreshWhitelist() {
        return onUi(this::readWhitelist).thenCompose(request -> request);
    }

    private Async<Void> readWhitelist() {
        if (residentPlayers) return refreshPolicies();
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        long service = serviceGeneration;
        long generation = ++whitelistGeneration;
        BooleanSupplier current = () -> generation == whitelistGeneration && service == serviceGeneration && provider == capabilities && target == instance;
        Async<Void> read = readPlayerContent(provider, target, "server.properties")
                .thenCompose(properties -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                    PlayerFiles next = new PlayerFiles();
                    next.properties(properties);
                    return next;
                })).thenCompose(next -> {
                    if (!next.snapshot().enabled()) return Async.completed(next.value());
                    return readPlayerFile(provider, target, "whitelist.json").thenCompose(content -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                        next.members(content.content());
                        return next.value();
                    }));
                }).thenCompose(value -> prepareFiles(next -> next.whitelist(value), current));
        return read.handle((ignored, failure) -> failure).thenCompose(failure -> onUi(() -> {
            if (!current.getAsBoolean()) throw new IllegalStateException("Whitelist Changed. Try Again");
            if (failure != null) {
                throw new IllegalStateException("Whitelist Could Not Be Loaded", failure);
            }
            syncPlayers();
            return null;
        })).thenCompose(ignored -> projectFiles());
    }

    private Async<String> readPlayerContent(ServerUiCapabilityProvider provider, Object target, String path) {
        return Async.supplyAsync(() -> Objects.requireNonNull(provider.readFile(target, path))).thenCompose(request -> request);
    }

    private record PolicyKey(String owner, String epoch, String generation, String players) {
    }

    private record PolicyFailure(ServerUiCapabilityProvider provider, Object server, long service, String owner, String epoch, String generation,
                                 PlayerSnapshot.Status status, String message, long delay, long retryAt) {
        private boolean matches(ServerUiCapabilityProvider provider, Object server, long service, PlayerSnapshot snapshot) {
            return this.provider == provider && this.server == server && this.service == service && snapshot != null
                    && owner.equals(snapshot.owner()) && epoch.equals(snapshot.epoch()) && generation.equals(snapshot.generation())
                    && status == snapshot.availability().status();
        }
    }

    private record IpPolicy(String revision, boolean addressesAvailable, List<PlayerPolicies.IpBan> bans, Map<UUID, PlayerPolicies.Address> addresses) {
        private static final IpPolicy EMPTY = new IpPolicy("", false, List.of(), Map.of());

        private IpPolicy {
            bans = List.copyOf(bans);
            addresses = Map.copyOf(addresses);
        }
    }

    private record PolicyProjection(PolicyKey key, List<PlayerPolicies.Entry> entries, IpPolicy ips) {
        private PolicyProjection { entries = List.copyOf(entries); }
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
            policyRefreshAt = System.nanoTime();
        }
        if (read != null) read.cancel();
    }

    private void retirePolicies() {
        Async<Void> read;
        long ticket;
        synchronized (playerFiles) {
            ticket = ++policyGeneration;
            read = policyRead;
            policyRead = null;
            policyProjection = null;
            policyFailure = null;
            playerFiles.clear();
        }
        if (read != null) read.cancel();
        PlayerService source = playerService;
        if (source == null) return;
        long generation = serviceGeneration;
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        long projection = ++projectionRequest;
        PlayerFiles.Value value = playerFiles.value();
        BooleanSupplier current = () -> ticket == policyGeneration && generation == serviceGeneration && source == playerService
                && provider == capabilities && target == instance && projection == projectionRequest && playerFiles.value() == value;
        AsyncTools.supply(TaskSchedulers.current(), () -> {
            List<PlayerUpdateBatch> batches = new ArrayList<>();
            PlayerUpdateBatch batch = new PlayerUpdateBatch("player-files", -1);
            for (UnifiedPlayer player : source.getRegistry().getAll().stream().map(UnifiedPlayer::snapshot).toList()) {
                PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(player.getUuid(), player.getName());
                if ("player-files".equals(player.getOp().getSource())) update.setOp(false);
                if ("player-files".equals(player.getBan().getSource())) update.clearBan();
                if ("player-files".equals(player.getIp().getSource())) update.clearIp();
                if (update.getOp() == null && !update.shouldClearBan() && !update.shouldClearIp()) continue;
                batch.add(update);
                if (batch.getUpdates().size() == 64) {
                    batches.add(batch);
                    batch = new PlayerUpdateBatch("player-files", -1);
                }
            }
            if (!batch.getUpdates().isEmpty()) batches.add(batch);
            return List.copyOf(batches);
        }).thenCompose(batches -> applyBatches(source, batches, 0, current)).exceptionally(error -> null);
    }

    private void suspendPolicies() {
        Async<Void> read;
        synchronized (playerFiles) {
            if (policyRead == null || policyReadRequired) return;
            policyGeneration++;
            read = policyRead;
            policyRead = null;
        }
        read.cancel();
    }

    private void observePolicies() {
        refreshPolicies(false).exceptionally(error -> null);
    }

    private Async<Void> refreshPolicies() {
        return refreshPolicies(true);
    }

    private Async<Void> refreshPolicies(boolean force) {
        return onUi(() -> readPolicies(force)).thenCompose(request -> request);
    }

    private Async<Void> readPolicies(boolean force) {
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
            if (snapshot == null || snapshot.owner().isBlank()) {
                return force ? Async.failed(new IllegalStateException("Refresh Players Before Loading Policies")) : Async.completed(null);
            }
            if (policyRead != null && !policyRead.isDone()) {
                policyReadRequired |= force;
                return policyRead;
            }
            if (!force) {
                long now = System.nanoTime();
                if (policyFailure != null && now - policyFailure.retryAt() < 0) return Async.completed(null);
                if (policyFailure == null && policyProjection != null && now - policyRefreshAt < 0) return Async.completed(null);
            }
            ticket = ++policyGeneration;
            result = Async.pending();
            policyRead = result;
            policyReadRequired = force;
            resident = policyProjection;
        }
        PolicyPages pages = new PolicyPages(provider, server, snapshot.stamp(), ticket, generation, resident);
        result.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!policyDemanded()) updatePlayerDemand();
        }));
        Duration timeout = Duration.ofMillis(provider.playerTimeoutMillis(server));
        Async<Void> playerPolicies = Async.supply(() -> policyDeadline(pages.players(""), timeout)).thenCompose(read -> read);
        Async<IpPolicy> ipPolicies = Async.supply(() -> pages.readIps(timeout)).thenCompose(read -> read);
        BooleanSupplier current = () -> {
            PlayerSnapshot observed = backendPlayers;
            return ticket == policyGeneration && generation == serviceGeneration && provider == capabilities && server == instance
                    && !result.isCancelled() && observed != null && samePlayerOwner(snapshot.stamp(), observed.stamp())
                    && snapshot.availability().status() == observed.availability().status();
        };
        Async<Void> saved = playerPolicies.thenCompose(ignored -> AsyncTools.supply(TaskSchedulers.current(), pages::preparePlayers))
                .thenCompose(prepared -> publishPolicy(prepared, current));
        Async<Void> pending = saved.thenCompose(ignored -> ipPolicies).thenCompose(ips -> {
            if (ips == null) return Async.completed(null);
            return onUi(() -> {
                if (!current.getAsBoolean()) throw new IllegalStateException("Server Generation Changed. Refresh Players");
                return policyProjection == null || policyProjection.ips() == ips ? null : playerFiles.value();
            }).thenCompose(base -> base == null ? Async.completed(null)
                    : AsyncTools.supply(TaskSchedulers.current(), () -> pages.prepare(base, ips, false))
                            .thenCompose(prepared -> publishPolicy(prepared, current)));
        });
        result.onCancel(() -> {
            pending.cancel();
            saved.cancel();
            playerPolicies.cancel();
            ipPolicies.cancel();
        });
        pending.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            synchronized (playerFiles) {
                if (policyRead == result) policyRead = null;
                if (!current.getAsBoolean()) {
                    ipPolicies.cancel();
                    result.fail(new IllegalStateException("Server Generation Changed. Refresh Players"));
                    return;
                }
                if (failure == null) {
                    policyFailure = null;
                    policyRefreshAt = System.nanoTime() + POLICY_REFRESH_INTERVAL_NANOS;
                    result.complete(null);
                    return;
                }
                ipPolicies.cancel();
                PlayerSnapshot observed = backendPlayers;
                String message = failure.getMessage() == null || failure.getMessage().isBlank() ? "Player Policies Could Not Be Loaded" : failure.getMessage();
                if (message.length() > 512) message = message.substring(0, 512);
                long delay = policyFailure != null && policyFailure.matches(provider, server, generation, observed)
                        ? Math.min(policyFailure.delay() * 2, 30_000_000_000L) : 2_000_000_000L;
                policyFailure = new PolicyFailure(provider, server, generation, observed.owner(), observed.epoch(), observed.generation(),
                        observed.availability().status(), message, delay, System.nanoTime() + delay);
                if (policyDemanded()) setLoadState(loadState == LoadState.LOADED || observed.presenceCurrent(System.currentTimeMillis()) || policyProjection != null
                        ? LoadState.LOADED : LoadState.FAILED, message);
                result.fail(failure);
            }
        }));
        return result;
    }

    private Async<Void> publishPolicy(PreparedPolicy prepared, BooleanSupplier current) {
        if (prepared == null) return Async.completed(null);
        return onUi(() -> {
            long projection;
            PlayerService source;
            synchronized (playerFiles) {
                if (!current.getAsBoolean() || playerFiles.value() != prepared.base()) throw new IllegalStateException("Player Policies Changed. Refresh Players");
                playerFiles.apply(prepared.value());
                projection = ++projectionRequest;
                source = playerService;
            }
            BooleanSupplier valid = () -> current.getAsBoolean() && source == playerService && projection == projectionRequest && playerFiles.value() == prepared.value();
            return applyBatches(source, prepared.batches(), 0, valid).thenCompose(ignored -> PlayerManagerController.<Void>onUi(() -> {
                synchronized (playerFiles) {
                    if (!valid.getAsBoolean()) throw new IllegalStateException("Server Generation Changed. Refresh Players");
                    policyProjection = prepared.policy();
                    policyFailure = null;
                }
                if (policyDemanded()) setLoadState(LoadState.LOADED, "");
                syncPlayers();
                return null;
            }));
        }).thenCompose(request -> request);
    }

    private static <T> Async<T> policyDeadline(Async<T> request, Duration timeout) {
        return Async.withTimeout(request, TaskSchedulers.current(), timeout).whenComplete((value, failure) -> {
            if (failure != null) request.cancel();
        });
    }

    private record PreparedPolicy(PlayerFiles.Value base, PlayerFiles.Value value, PolicyProjection policy, List<PlayerUpdateBatch> batches) { }

    private final class PolicyPages {
        private final ServerUiCapabilityProvider provider;
        private final Object server;
        private final PlayerSnapshot.Stamp expected;
        private final long ticket;
        private final long generation;
        private final PolicyProjection resident;
        private final PlayerService source;
        private final PlayerFiles.Value base;
        private final Set<String> cursors = new HashSet<>();
        private List<PlayerPolicies.Entry> entries = new ArrayList<>();
        private String revision;
        private boolean whitelistEnabled;

        private PolicyPages(ServerUiCapabilityProvider provider, Object server, PlayerSnapshot.Stamp expected, long ticket, long generation, PolicyProjection resident) {
            this.provider = provider;
            this.server = server;
            this.source = playerService;
            this.base = playerFiles.value();
            this.expected = expected;
            this.ticket = ticket;
            this.generation = generation;
            this.resident = resident != null && resident.key().owner().equals(expected.owner()) && resident.key().epoch().equals(expected.epoch())
                    && resident.key().generation().equals(expected.generation()) ? resident : null;
        }

        private void check(PlayerSnapshot.Stamp stamp, String failure, String cursor, Set<String> seen) {
            PlayerSnapshot current = backendPlayers;
            if (ticket != policyGeneration || generation != serviceGeneration || provider != capabilities || server != instance || current == null || !samePlayerOwner(expected, current.stamp())
                    || !samePlayerOwner(expected, stamp)) throw new IllegalStateException("Server Generation Changed. Refresh Players");
            if (!failure.isEmpty()) throw new IllegalStateException(failure);
            if (!cursor.isEmpty() && (!seen.add(cursor) || seen.size() > 8192)) throw new IllegalStateException("Player Policy Pages Are Invalid");
        }

        private Async<Void> players(String cursor) {
            return Async.supplyAsync(() -> provider.playerPolicies(server, new PlayerPolicies.Query(expected, 500, cursor)))
                    .thenCompose(request -> request).thenCompose(page -> Async.supplyAsync(() -> {
                check(page.stamp(), page.failure(), page.nextCursor(), cursors);
                if (revision != null && (!revision.equals(page.revision()) || whitelistEnabled != page.whitelistEnabled())) {
                    throw new IllegalStateException("Player Policies Changed. Refresh Players");
                }
                if (page.revision().isBlank()) throw new IllegalStateException("Player Policy Revision Is Missing");
                revision = page.revision();
                whitelistEnabled = page.whitelistEnabled();
                if (cursor.isEmpty() && resident != null && resident.key().players().equals(revision)) {
                    entries = resident.entries();
                    return Async.<Void>completed(null);
                }
                entries.addAll(page.entries());
                return page.nextCursor().isEmpty() ? Async.<Void>completed(null) : players(page.nextCursor());
            }).thenCompose(request -> request));
        }

        private Async<IpPolicy> readIps(Duration timeout) {
            Async<IpPolicy> read = Async.supplyAsync(() -> provider.playerIpPoliciesAvailable(server)
                    ? new IpPages().read("") : Async.completed(IpPolicy.EMPTY)).thenCompose(request -> request);
            return policyDeadline(read, timeout).exceptionally(failure -> null);
        }

        private final class IpPages {
            private final Set<String> cursors = new HashSet<>();
            private final List<PlayerPolicies.IpBan> bans = new ArrayList<>();
            private final Map<UUID, PlayerPolicies.Address> addresses = new LinkedHashMap<>();
            private String revision;
            private boolean addressesAvailable;

            private Async<IpPolicy> read(String cursor) {
                return Async.supplyAsync(() -> provider.playerIpPolicies(server, new PlayerPolicies.Query(expected, 500, cursor)))
                        .thenCompose(request -> request).thenCompose(page -> Async.supplyAsync(() -> {
                    check(page.stamp(), page.revision().isBlank() ? page.failure() : "", page.nextCursor(), cursors);
                    if (page.revision().isBlank()) throw new IllegalStateException("Player IP Policy Revision Is Missing");
                    if (revision != null && (!revision.equals(page.revision()) || addressesAvailable != page.available())) {
                        throw new IllegalStateException("Player IP Policies Changed. Refresh Players");
                    }
                    revision = page.revision();
                    addressesAvailable = page.available();
                    IpPolicy previous = resident == null ? IpPolicy.EMPTY : resident.ips();
                    if (cursor.isEmpty() && previous.revision().equals(revision) && previous.addressesAvailable() == addressesAvailable) {
                        return Async.completed(previous);
                    }
                    bans.addAll(page.entries());
                    if (addressesAvailable) for (PlayerPolicies.Address address : page.addresses()) addresses.put(address.playerId(), address);
                    return page.nextCursor().isEmpty() ? Async.completed(new IpPolicy(revision, addressesAvailable, bans, addresses)) : read(page.nextCursor());
                }).thenCompose(request -> request));
            }
        }

        private PreparedPolicy preparePlayers() {
            if (resident != null && resident.key().players().equals(revision)) return null;
            return prepare(base, resident == null ? IpPolicy.EMPTY : resident.ips(), true);
        }

        private PreparedPolicy prepare(PlayerFiles.Value base, IpPolicy ipPolicy, boolean includePlayers) {
            PolicyKey key = new PolicyKey(expected.owner(), expected.epoch(), expected.generation(), revision);
            PlayerFiles files = PlayerFiles.copy(base);
            Map<UUID, UnifiedPlayer> players = new LinkedHashMap<>();
            for (UnifiedPlayer player : source.getRegistry().getAll()) players.put(player.getUuid(), player.copy());
            JsonArray operators = new JsonArray();
            JsonArray banned = new JsonArray();
            JsonArray members = new JsonArray();
            JsonArray ips = new JsonArray();
            PlayerUpdateBatch batch = new PlayerUpdateBatch("player-files", 1000);
            List<PlayerPolicies.Entry> changedPlayers = includePlayers ? entries : List.of();
            for (PlayerPolicies.Entry entry : changedPlayers) {
                JsonObject value = new JsonObject();
                value.addProperty("uuid", entry.playerId().toString());
                value.addProperty("name", entry.name());
                if (entry.operator()) operators.add(value.deepCopy());
                if (entry.whitelisted()) members.add(value.deepCopy());
                if (entry.ban() != null) banned.add(ban(value, entry.ban()));
                batch.add(new PlayerUpdateBatch.PlayerUpdate(entry.playerId(), entry.name()));
            }
            for (PlayerPolicies.IpBan entry : ipPolicy.bans()) {
                JsonObject value = new JsonObject();
                value.addProperty("ip", entry.address());
                ips.add(ban(value, entry.ban()));
            }
            for (PlayerPolicies.Address address : ipPolicy.addresses().values()) {
                PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(address.playerId(), address.name());
                update.setIp(address.address());
                batch.add(update);
            }
            for (UnifiedPlayer player : players.values()) {
                if (ipPolicy.addresses().containsKey(player.getUuid()) || !"player-files".equals(player.getIp().getSource())) continue;
                PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(player.getUuid(), player.getName());
                update.clearIp();
                batch.add(update);
            }
            if (includePlayers) {
                files.properties("white-list=" + whitelistEnabled);
                files.members(members.toString());
                files.accept("ops.json", true, operators.toString());
                files.accept("banned-players.json", true, banned.toString());
            }
            files.accept("banned-ips.json", !ipPolicy.revision().isEmpty(), ips.toString());
            List<PlayerUpdateBatch> batches = new ArrayList<>();
            PlayerUpdateBatch chunk = new PlayerUpdateBatch("player-files", 1000);
            for (PlayerUpdateBatch.PlayerUpdate update : batch.getUpdates()) {
                UnifiedPlayer player = players.computeIfAbsent(update.getUuid(), id -> new UnifiedPlayer(id, update.getName()));
                if (update.getIp() != null) player.updateIp(update.getIp(), "player-files", 1000);
                else if (update.shouldClearIp()) player.updateIp(null, "player-files", 1000);
                chunk.add(update);
                if (chunk.getUpdates().size() == 64) {
                    batches.add(chunk);
                    chunk = new PlayerUpdateBatch("player-files", 1000);
                }
            }
            if (!chunk.getUpdates().isEmpty()) batches.add(chunk);
            batches.addAll(files.projection(List.copyOf(players.values())));
            return new PreparedPolicy(base, files.value(), new PolicyProjection(key, entries, ipPolicy), List.copyOf(batches));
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
        return onUi(this::readPlayerFiles).thenCompose(request -> request);
    }

    private Async<Void> readPlayerFiles() {
        if (residentPlayers) return refreshPolicies();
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
        Object target = instance;
        BooleanSupplier current = () -> provider == capabilities && target == instance && generation == serviceGeneration && token == fileGeneration;
        Async.supplyAsync(() -> provider.listFiles(target, "/")).thenCompose(request -> request).thenCompose(entries ->
                AsyncTools.supply(TaskSchedulers.current(), () -> {
                    Set<String> names = new HashSet<>();
                    for (var entry : entries) if (entry != null && entry.isFile) names.add(entry.name);
                    return Set.copyOf(names);
                })).thenCompose(names -> {
            List<Async<FileContent>> reads = new ArrayList<>();
            List<String> paths = List.of("ops.json", "banned-players.json", "banned-ips.json");
            for (String path : paths) {
                boolean exists = names.contains(path);
                reads.add((exists ? readPlayerContent(provider, target, path) : Async.completed("[]"))
                        .thenApply(value -> new FileContent(exists, value)));
            }
            return Async.allOf(reads.toArray(Async[]::new)).thenCompose(ignored -> prepareFiles(next -> {
                for (int i = 0; i < paths.size(); i++) {
                    FileContent value = reads.get(i).value();
                    next.accept(paths.get(i), value.exists(), value.content());
                }
            }, current));
        }).thenCompose(ignored -> projectFiles()).whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return result;
    }

    private record FileContent(boolean exists, String content) {
    }

    private Async<FileContent> readPlayerFile(ServerUiCapabilityProvider provider, String path) {
        return readPlayerFile(provider, instance, path);
    }

    private Async<FileContent> readPlayerFile(ServerUiCapabilityProvider provider, Object target, String path) {
        return Async.supplyAsync(() -> provider.listFiles(target, "/")).thenCompose(request -> request)
                .thenCompose(entries -> AsyncTools.supply(TaskSchedulers.current(), () -> entries.stream()
                        .anyMatch(entry -> entry != null && entry.isFile && path.equals(entry.name)))).thenCompose(exists -> {
            return exists ? readPlayerContent(provider, target, path).thenApply(content -> new FileContent(true, content))
                    : Async.completed(new FileContent(false, "[]"));
        });
    }

    private Async<Void> requireStopped(ServerUiCapabilityProvider provider, long generation) {
        if (provider != capabilities || generation != serviceGeneration) return Async.failed(new IllegalStateException("Server Session Changed"));
        Object target = instance;
        return AsyncTools.supply(TaskSchedulers.current(), () -> provider.status(target)).thenCompose(request -> request).thenCompose(status -> ServerUiCapabilityProvider.stopped(status)
                ? Async.completed(null) : Async.failed(new IllegalStateException("Stop Server Before Editing Player Files")));
    }

    private synchronized Async<PlayerOperationResult> executeOfflineOperation(PlayerOperation operation) {
        UnifiedPlayer player = operationPlayers.get(operation.operationId());
        if (player == null) return Async.failed(new IllegalArgumentException("Player Is Unavailable"));
        UnifiedPlayer selected = player.snapshot();
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        long generation = serviceGeneration;
        BooleanSupplier current = () -> provider == capabilities && target == instance && generation == serviceGeneration;
        Async<Void> write = fileWrites.handle((ignored, failure) -> null).thenCompose(ignored -> requireStopped(provider, generation))
                .thenCompose(ignored -> {
                    if (isWhitelistAction(operation.type())) return refreshWhitelist().thenCompose(next -> isWhitelistEnabled()
                            ? Async.completed(null) : Async.failed(new IllegalStateException("Enable Whitelist In Server Settings First")));
                    return Async.completed(null);
                }).thenCompose(ignored -> readPlayerFile(provider, target, PlayerFiles.path(operation)))
                .thenCompose(content -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                    if (!current.getAsBoolean()) throw new IllegalStateException("Server Session Changed");
                    return new PlayerFiles().edit(operation, selected, content.exists(), content.content());
                })).thenCompose(edit -> {
                    Async<Void> stored;
                    if (edit.before().equals(edit.after())) stored = Async.completed(null);
                    else stored = readPlayerFile(provider, target, edit.path()).thenCompose(value -> {
                        if (value.exists() != edit.existed() || !value.content().equals(edit.before())) {
                            return Async.failed(new IllegalStateException("Player File Changed. Refresh And Try Again"));
                        }
                        return requireStopped(provider, generation).thenCompose(ignored -> AsyncTools.supply(TaskSchedulers.current(), () -> {
                            if (!current.getAsBoolean()) throw new IllegalStateException("Server Session Changed");
                            if (!provider.serverStopped(target)) throw new IllegalStateException("Stop Server Before Editing Player Files");
                            return provider.writeFile(target, edit.path(), edit.after());
                        }).thenCompose(request -> request));
                    });
                    return stored.thenCompose(ignored -> onUi(() -> {
                        if (!current.getAsBoolean()) throw new IllegalStateException("Server Session Changed");
                        long ticket = ++updateToken;
                        fileUpdates.put(edit.path(), ticket);
                        if ("whitelist.json".equals(edit.path())) whitelistGeneration++;
                        else fileGeneration++;
                        return ticket;
                    })).thenCompose(ticket -> prepareFiles(next -> {
                        next.accept(edit.path(), edit.existed() || !edit.before().equals(edit.after()), edit.after());
                        if ("whitelist.json".equals(edit.path())) next.members(edit.after());
                    }, () -> current.getAsBoolean() && Objects.equals(fileUpdates.get(edit.path()), ticket)));
                }).thenCompose(ignored -> projectFiles());
        fileWrites = write;
        return write.thenApply(ignored -> new PlayerOperationResult(operation.operationId(), true, "", 0L, null));
    }

    private void syncPlayers() {
        ScreenManager.getInstance().execute(this::publishPlayers);
    }

    private record PlayerRoster(PlayerListSnapshot snapshot, PlayerListSnapshot presence, List<UnifiedPlayer> online, long revision, boolean full) {
        private static PlayerRoster empty() {
            PlayerListSnapshot empty = new PlayerListSnapshot(List.of(), true, false, Set.of());
            return new PlayerRoster(empty, empty, List.of(), 0L, false);
        }
    }

    private void preparePlayers(PlayerService source, long generation) {
        if (playerPreparing) return;
        String identity = playerPresenceIdentity();
        boolean full = policyDemanded();
        long revision = source.revision();
        long baselineNumber = playerBaseline.get();
        boolean known = !identity.isEmpty();
        boolean baseline = rosterBaseline || baselineNumber != publishedPlayerBaseline || known && !identity.equals(playerPresenceIdentity);
        if (revision >= 0 && players.revision() == revision && players.full() == full && !baseline && identity.equals(playerPresenceIdentity)) return;
        playerPreparing = true;
        int token = uiToken;
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        PlayerRoster previous = players;
        AsyncTools.supply(TaskSchedulers.current(), () -> {
            long before = source.revision();
            if (before < 0) return null;
            List<UnifiedPlayer> selected = source.getRegistry().getAll().stream().filter(player -> full || player.isOnline()).map(UnifiedPlayer::snapshot)
                    .sorted(Comparator.comparing(UnifiedPlayer::isOnline).reversed()
                            .thenComparing(player -> Objects.requireNonNullElse(player.getName(), ""), String.CASE_INSENSITIVE_ORDER)
                            .thenComparing(UnifiedPlayer::getUuid)).toList();
            if (before != source.revision()) return null;
            if (selected.equals(previous.snapshot().players())) selected = previous.snapshot().players();
            List<UnifiedPlayer> online = full ? selected.stream().filter(UnifiedPlayer::isOnline).toList() : selected;
            if (online.equals(previous.online())) online = previous.online();
            Set<UUID> ids = sameOnlineNames(online, previous.online()) ? previous.presence().onlinePlayers()
                    : online.stream().map(UnifiedPlayer::getUuid).collect(Collectors.toUnmodifiableSet());
            PlayerListSnapshot snapshot = new PlayerListSnapshot(selected, baseline, known, ids);
            PlayerListSnapshot presence = full ? new PlayerListSnapshot(online, baseline, known, ids) : snapshot;
            return new PlayerRoster(snapshot, presence, online, before, full);
        }).whenComplete((prepared, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (source != playerService || generation != serviceGeneration || provider != capabilities || target != instance) return;
            playerPreparing = false;
            if (failure != null) {
                setLoadState(LoadState.FAILED, "Could Not Load Players");
                return;
            }
            if (prepared == null || token != uiToken || full != policyDemanded() || baselineNumber != playerBaseline.get()
                    || !identity.equals(playerPresenceIdentity())) {
                preparePlayers(source, generation);
                return;
            }
            players = prepared;
            playerPresenceIdentity = identity;
            publishedPlayerBaseline = baselineNumber;
            rosterBaseline = false;
            if (baseline || previous.presence().presenceKnown() != known || prepared.presence().onlinePlayers() != previous.presence().onlinePlayers()) {
                for (PlayerObservation observation : List.copyOf(presenceObservers)) observation.accept(prepared.presence());
            }
            publishPlayers();
            if (full && (!previous.full() || baseline || previous.presence().presenceKnown() != known
                    || previous.snapshot().players() != prepared.snapshot().players())) for (Consumer<PlayerListSnapshot> listener : List.copyOf(playerListeners)) {
                try { listener.accept(prepared.snapshot()); } catch (RuntimeException ignored) { }
            }
            if (prepared.revision() != source.revision()) preparePlayers(source, generation);
        }));
    }

    private static boolean sameOnlineNames(List<UnifiedPlayer> left, List<UnifiedPlayer> right) {
        if (left == right) return true;
        if (left.size() != right.size()) return false;
        for (int index = 0; index < left.size(); index++) {
            UnifiedPlayer a = left.get(index);
            UnifiedPlayer b = right.get(index);
            if (!a.getUuid().equals(b.getUuid()) || !Objects.equals(a.getName(), b.getName())) return false;
        }
        return true;
    }

    private void publishPlayers() {
        if (!policyDemanded() || !players.full()) return;
        List<UnifiedPlayer> roster = analyticsRoster();
        if (roster != null) getPlayerAnalytics().prewarmOverview(roster);
        PlayerService source = playerService;
        long generation = serviceGeneration;
        for (PlayersContainer pane : List.copyOf(playerPanes)) {
            if (source != playerService || generation != serviceGeneration) return;
            if (playerPanes.contains(pane)) pane.syncUi(players.snapshot().players());
        }
    }

    private Async<Void> prepareFiles(Consumer<PlayerFiles> edit, BooleanSupplier current) {
        return onUi(() -> {
            if (!current.getAsBoolean()) throw new IllegalStateException("Player Files Changed. Refresh And Try Again");
            return playerFiles.value();
        }).thenCompose(base -> AsyncTools.supply(TaskSchedulers.current(), () -> {
            PlayerFiles next = PlayerFiles.copy(base);
            edit.accept(next);
            return next.value();
        }).thenCompose(value -> onUi(() -> {
            if (!current.getAsBoolean()) throw new IllegalStateException("Player Files Changed. Refresh And Try Again");
            if (playerFiles.value() != base) return false;
            playerFiles.apply(value);
            return true;
        }).thenCompose(applied -> applied ? Async.completed(null) : prepareFiles(edit, current))));
    }

    private Async<Void> projectFiles() {
        return onUi(this::startProjection).thenCompose(request -> request);
    }

    private Async<Void> startProjection() {
        if (residentPlayers && policyRead != null && !policyRead.isDone()) return policyRead;
        PlayerService source = playerService;
        ServerUiCapabilityProvider provider = capabilities;
        Object target = instance;
        long generation = serviceGeneration;
        PlayerFiles.Value value = playerFiles.value();
        long ticket = ++projectionRequest;
        if (source == null) return Async.completed(null);
        BooleanSupplier current = () -> ticket == projectionRequest && source == playerService && generation == serviceGeneration
                && provider == capabilities && target == instance && playerFiles.value() == value;
        return AsyncTools.supply(TaskSchedulers.current(), () -> PlayerFiles.copy(value).projection(source.getRegistry().getAll().stream()
                .map(UnifiedPlayer::snapshot).toList())).thenCompose(batches -> applyBatches(source, batches, 0, current));
    }

    private Async<Void> applyBatches(PlayerService source, List<PlayerUpdateBatch> batches, int index, BooleanSupplier current) {
        if (batches.isEmpty() || index >= batches.size()) return Async.completed(null);
        return onUi(() -> {
            if (!current.getAsBoolean()) throw new IllegalStateException("Player Files Changed. Refresh And Try Again");
            int end = Math.min(index + 64, batches.size());
            source.beginNotificationBatch();
            try {
                for (int cursor = index; cursor < end; cursor++) source.submitUpdate(batches.get(cursor));
            } finally {
                source.endNotificationBatch();
            }
            return end;
        }).thenCompose(next -> next < batches.size() ? applyBatches(source, batches, next, current) : Async.completed(null));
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
                        ScreenManager.getInstance().execute(() -> Notification.error("Whitelist Update Failed", failure));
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

        String name = PlayerDetails.name(player);
        submitPlayerCommands(player, command).whenComplete((result, error) ->
                ScreenManager.getInstance().execute(() -> PlayerActionMenu.showResult("Run Commands", name, result, error)));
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
        String operationId = UUID.randomUUID().toString();
        if (isWhitelistAction(type) && (!isWhitelistEnabled() || !playerFiles.snapshot().ready())) {
            return Async.completed(PlayerOperationResult.unavailable(operationId, "Enable Whitelist In Server Settings First"));
        }
        if (PlayerFiles.editable(type) && (player == null || player.getName() == null || !player.getName().matches("[A-Za-z0-9_]{1,16}"))) {
            return Async.completed(PlayerOperationResult.failed(operationId, "Player Name Is Invalid"));
        }
        if (PlayerFiles.editable(type) && flag && PlayerFiles.address(player.getIp().getValue()).isBlank()) {
            return Async.completed(PlayerOperationResult.unavailable(operationId, "Player IP Is Unavailable"));
        }
        PlayerOperation operation = new PlayerOperation(operationId, type, player.getUuid(), text, flag, 0L, List.of());
        operationPlayers.put(operationId, player);
        return operationRouter.execute(operation).whenComplete((result, error) -> operationPlayers.remove(operationId, player));
    }

    private boolean supportsBackendOperation(PlayerOperation operation) {
        PlayerSnapshot snapshot = backendPlayers;
        if (snapshot == null || !snapshot.fresh(System.currentTimeMillis())) return false;
        if (operation.playerId() != null && snapshot.targetPolicy() == PlayerSnapshot.TargetPolicy.ONLINE_UUID
                && operation.type() != PlayerOperation.Type.COMMAND && snapshot.players().stream().noneMatch(value -> value.uuid().equals(operation.playerId()) && value.presence() == PlayerSnapshot.Presence.ONLINE)) return false;
        if (operation.type() == PlayerOperation.Type.COMMAND) {
            UnifiedPlayer target = operationPlayers.get(operation.operationId());
            if (target != null) {
                try { return snapshot.actions().contains(commandPayload(target, operation.text()).action()); } catch (IllegalArgumentException failure) { return false; }
            }
            return snapshot.actions().contains(PlayerCommand.Action.CUSTOM) || snapshot.actions().contains(PlayerCommand.Action.GAME_MODE)
                    || snapshot.actions().contains(PlayerCommand.Action.TELEPORT) || snapshot.actions().contains(PlayerCommand.Action.EXPERIENCE);
        }
        PlayerCommand.Action action = backendAction(operation.type(), operation.flag());
        return action != null && snapshot.actions().contains(action);
    }

    private PlayerCommand.Action backendAction(PlayerOperation.Type type, boolean flag) {
        return switch (type) {
            case BAN -> flag ? PlayerCommand.Action.BAN_IP : PlayerCommand.Action.BAN;
            case UNBAN -> flag ? PlayerCommand.Action.UNBAN_IP : PlayerCommand.Action.UNBAN;
            case COMMAND -> PlayerCommand.Action.CUSTOM;
            case INVENTORY_EDIT -> null;
            default -> PlayerCommand.Action.valueOf(type.name());
        };
    }

    private Async<PlayerOperationResult> executePlayerServiceOperation(PlayerOperation operation) {
        UnifiedPlayer target = operationPlayers.get(operation.operationId());
        if (target == null) return Async.completed(PlayerOperationResult.failed(operation.operationId(), "Player Unavailable"));
        PlayerCommand.Payload payload = operation.type() == PlayerOperation.Type.COMMAND ? commandPayload(target, operation.text())
                : new PlayerCommand.Moderation(backendAction(operation.type(), operation.flag()), target.getName(), operation.text(), operation.flag() ? PlayerFiles.address(target.getIp().getValue()) : "");
        return submitPlayerCommand(target, operation.operationId(), payload).thenApply(result -> new PlayerOperationResult(result.operationId(), result.confirmed(), result.reason(), 0L, null, result.outcome()));
    }

    public Async<PlayerActionResult> submitPlayerCommand(UnifiedPlayer player, PlayerCommand.Payload payload) {
        ActionContext context = playerActionContext();
        return submitPlayerCommand(player, UUID.randomUUID().toString(), payload).thenApply(result -> {
            requestPlayerRefresh(context, result.outcome(), payload.action());
            return result;
        });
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
        ActionContext context = playerActionContext(snapshot);
        if (!context.matches(playerActionContext())) return Async.completed(PlayerActionResult.unavailable(operationId, "Server State Changed. Review The Player List"));
        return context.provider().playerCommand(context.server(), command).handle((result, failure) -> {
            if (failure != null || result == null) {
                return new PlayerActionResult(operationId, PlayerActionResult.Outcome.UNKNOWN, "", snapshot.stamp());
            }
            return result;
        });
    }

    private void requestPlayerRefresh(ActionContext context, PlayerActionResult.Outcome outcome, PlayerCommand.Action action) {
        if (action == null) return;
        switch (outcome) {
            case CONFIRMED, SUBMITTED, UNKNOWN, CONFLICT -> ScreenManager.getInstance().executeQuiet(() -> {
                if (context.matches(playerActionContext())) refreshAfterPlayerCommand(action);
            });
            default -> { }
        }
    }

    private void refreshAfterPlayerCommand(PlayerCommand.Action action) {
        UnifiedPlayerSource source = unifiedPlayerSource;
        if (source != null) source.refresh();
        boolean whitelist = action == PlayerCommand.Action.WHITELIST || action == PlayerCommand.Action.UNWHITELIST;
        boolean policy = switch (action) {
            case BAN, UNBAN, BAN_IP, UNBAN_IP, OP, DEOP, CUSTOM -> true;
            default -> false;
        };
        if (!(whitelist || policy)) return;
        if (residentPlayers) {
            invalidatePolicyRead();
            observePolicies();
        } else {
            if (policy) {
                fileGeneration++;
                refreshPlayerFiles().exceptionally(error -> null);
            }
            if (whitelist || action == PlayerCommand.Action.CUSTOM) refreshWhitelist().exceptionally(error -> null);
        }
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
        UnifiedPlayer target = operationPlayers.get(operation.operationId());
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
        private volatile int rosterGeneration;
        private boolean explicitPresence;
        private TaskScheduler.ScheduledTask expiry;
        private final BrowserSafeState.LongValue epoch = new BrowserSafeState.LongValue();
        private final BrowserSafeState.LongValue streamEpoch = new BrowserSafeState.LongValue();
        private final Object deliveryLock = new Object();
        private final ArrayDeque<PresenceDelivery> deliveries = new ArrayDeque<>();
        private Object deliveryTask;

        private record PresenceDelivery(String type, Map<UUID, PresencePlayer> players, long ticket, long stream, ReSyncFlowClient source, int generation, boolean replaceable) {}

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
                ServerUiCapabilityProvider provider = capabilities;
                Object target = instance;
                FlowManager flow = owner;
                long generation = serviceGeneration;
                Async.supplyAsync(() -> {
                    if (generation == serviceGeneration && provider == capabilities && target == instance && enabled && demanded) provider.connectReSync(target, flow);
                    return null;
                });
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
                subscription = owner.addLivePlayerTrackingListener(current.getServerId(),
                        (update, generation) -> admitted(update, ticket, current, generation), () -> unavailable(ticket));
            }
            if (isReSyncPlayerManagementAvailable() && !requested) {
                requested = true;
                owner.requestPlayerTrackingSnapshot(getReSyncServerId());
            }
        }

        private void admitted(PlayerTrackingUpdate update, long ticket, ReSyncFlowClient source, int generation) {
            if (update == null || !enabled || !demanded || ticket != binding || !source.isPlayerStreamCurrent(generation)) return;
            String type = update.getType();
            boolean snapshot = "roster".equalsIgnoreCase(type) || "snapshot".equalsIgnoreCase(type);
            boolean heartbeat = "heartbeat".equalsIgnoreCase(type);
            if (!snapshot && !heartbeat && !"presence".equalsIgnoreCase(type) && !"delta".equalsIgnoreCase(type)) return;
            long stream = streamEpoch.get();
            List<PlayerDossier> dossiers = update.getDossier() == null ? update.getDossiers() : List.of(update.getDossier());
            Map<UUID, PresencePlayer> values = new LinkedHashMap<>();
            for (PlayerDossier dossier : dossiers) {
                if (dossier == null || dossier.getPlayerId() == null) continue;
                try { values.put(UUID.fromString(dossier.getPlayerId()), new PresencePlayer(dossier.getPlayerName(), dossier.isOnline())); }
                catch (IllegalArgumentException ignored) { }
            }
            PresenceDelivery delivery = new PresenceDelivery(type, Map.copyOf(values), ticket, stream, source, generation, snapshot || heartbeat);
            Object task = null;
            boolean full;
            synchronized (deliveryLock) {
                if (!enabled || !demanded || ticket != binding || stream != streamEpoch.get()) return;
                PresenceDelivery last = deliveries.peekLast();
                if (last != null && last.replaceable() && delivery.replaceable() && last.ticket() == ticket && last.stream() == stream
                    && last.source() == source && last.generation() == generation
                    && ("heartbeat".equalsIgnoreCase(last.type()) == heartbeat)) deliveries.removeLast();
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
                        admit(delivery);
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

        private synchronized void admit(PresenceDelivery delivery) {
            long ticket = delivery.ticket();
            long stream = delivery.stream();
            ReSyncFlowClient source = delivery.source();
            if (!enabled || !demanded || ticket != binding || stream != streamEpoch.get() || !isReSyncPlayerManagementAvailable()) return;
            if (source != subscribedClient || owner.ensureReSyncFlowClient(getReSyncServerId()) != source) return;
            if (!source.isPlayerStreamCurrent(delivery.generation())) return;
            String type = delivery.type();
            boolean snapshot = "roster".equalsIgnoreCase(type) || "snapshot".equalsIgnoreCase(type);
            boolean heartbeat = "heartbeat".equalsIgnoreCase(type);
            if (!snapshot && !heartbeat && !"presence".equalsIgnoreCase(type) && !"delta".equalsIgnoreCase(type)) return;
            if (snapshot) {
                boolean baseline = !complete || rosterGeneration != delivery.generation();
                rosterGeneration = delivery.generation();
                explicitPresence = "roster".equalsIgnoreCase(type);
                complete = true;
                if (baseline) playerBaseline.incrementAndGet();
            } else if (!complete || rosterGeneration != delivery.generation()) return;
            long until = System.currentTimeMillis() + 15000;
            if (snapshot) {
                service.applyReSyncPresence(delivery.players(), true, until);
                preparePlayers(service, serviceGeneration);
            } else if (heartbeat) service.renewReSyncPresence(until);
            else if (!explicitPresence || "presence".equalsIgnoreCase(type)) service.applyReSyncPresence(delivery.players(), false, until);
            else return;
            long lease = epoch.incrementAndGet();
            if (expiry != null) expiry.cancel();
            expiry = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().execute(() -> expire(ticket, lease)), Duration.ofSeconds(15));
        }

        private synchronized void expire(long ticket, long lease) {
            if (!current(ticket, lease)) return;
            complete = false;
            requested = false;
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
            service.clearReSyncPresence();
        }

        private boolean currentRoster() {
            ReSyncFlowClient client = subscribedClient;
            return complete && client != null && client.isPlayerStreamCurrent(rosterGeneration);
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
        private boolean refreshAgain;
        private long refreshDelay = 1000;
        private volatile boolean presenceAdmitted;
        private Async<PlayerSnapshot> snapshotRead;
        private TaskScheduler.ScheduledTask poll;
        private TaskScheduler.ScheduledTask expiry;
        private Runnable presentationWake;
        private Object rosterOwner;
        private PlayerRosterObservation rosterObservation;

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
        }

        @Override
        public void disable() {
            synchronized (this) { enabled = false; }
            setDemand(false);
        }

        private void setDemand(boolean value) {
            Async<PlayerSnapshot> cancel = null;
            PlayerRosterObservation retire = null;
            synchronized (this) {
                value &= enabled;
                if (demanded == value && (value || snapshotRead == null && expiry == null && rosterObservation == null)) return;
                demanded = value;
                if (!value) {
                    request++;
                    reading = false;
                    refreshAgain = false;
                    refreshDelay = 1000;
                    cancel = snapshotRead;
                    snapshotRead = null;
                    rosterOwner = null;
                    retire = rosterObservation;
                    rosterObservation = null;
                    if (poll != null) poll.cancel();
                    poll = null;
                    clearPresentationWake();
                    if (expiry != null) expiry.cancel();
                    expiry = null;
                    presenceAdmitted = false;
                    service.clearSnapshot();
                    if (this == unifiedPlayerSource) backendPlayers = null;
                }
            }
            if (cancel != null) cancel.cancel();
            if (retire != null) retire.close();
            if (value) refresh();
        }

        @Override
        public int getPriority() {
            return 30;
        }

        @Override
        public synchronized void refresh() {
            refresh(true);
        }

        private void clearPresentationWake() {
            Runnable wake = presentationWake;
            if (wake == null) return;
            presentationWake = null;
            ScreenManager.getInstance().removePresentationListener(wake);
        }

        private synchronized void refresh(boolean fast) {
            if (!enabled || !demanded || service == null || this != unifiedPlayerSource) return;
            if (rosterObservation != null && !rosterObservation.active()) {
                rosterObservation.close();
                rosterObservation = null;
                rosterOwner = null;
            }
            if (rosterOwner == null) startRosterObservation();
            if (fast) refreshDelay = 1000;
            if (reading) {
                refreshAgain |= fast;
                return;
            }
            if (poll != null) poll.cancel();
            poll = null;
            clearPresentationWake();
            reading = true;
            long ticket = ++request;
            Async<PlayerSnapshot> source = Async.supplyAsync(() -> capabilities.playerSnapshot(instance)).thenCompose(request -> request);
            snapshotRead = Async.withTimeout(source, TaskSchedulers.current(), Duration.ofMillis(capabilities.playerTimeoutMillis(instance)));
            snapshotRead.whenComplete((players, error) -> {
                if (error != null) source.cancel();
                ScreenManager.getInstance().executeQuiet(() -> {
                    synchronized (UnifiedPlayerSource.this) {
                        if (!enabled || !demanded || ticket != request || this != unifiedPlayerSource) return;
                        reading = false;
                        snapshotRead = null;
                        PlayerSnapshot previous = backendPlayers;
                        boolean changed = players != null && (previous == null || !previous.stamp().equals(players.stamp())
                                || !previous.availability().equals(players.availability()) || previous.complete() != players.complete()
                                || !previous.actions().equals(players.actions()) || previous.targetPolicy() != players.targetPolicy()
                                || presenceAdmitted != players.presenceCurrent(System.currentTimeMillis()));
                        refreshDelay = fast || changed ? 1000 : Math.min(5000, refreshDelay * 2);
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
                            if (residentPlayers || players.availability().available()
                                    || players.availability().status() == PlayerSnapshot.Status.STOPPED) unifiedPlayersLoaded(this);
                            else setLoadState(LoadState.LOADED, players.availability().reason());
                        }
                        if (refreshAgain) {
                            refreshAgain = false;
                            refresh(true);
                        } else scheduleRefresh();
                    }
                });
            });
        }

        private void scheduleRefresh() {
            if (!enabled || !demanded || this != unifiedPlayerSource) return;
            clearPresentationWake();
            boolean watching = rosterObservation != null && rosterObservation.active();
            long now = System.currentTimeMillis();
            long delay = refreshDelay;
            boolean present = backendPlayers != null && backendPlayers.presenceCurrent(now);
            if (watching) {
                if (!present) return;
                delay = Math.max(1000, backendPlayers.freshUntil() - now - 1000);
            } else {
                ReSyncPlayerSource live = reSyncPlayerSource;
                boolean stopped = backendPlayers != null && backendPlayers.availability().status() == PlayerSnapshot.Status.STOPPED;
                if ((live == null || !live.currentRoster() || stopped) && capabilities.serverRunning(instance)) {
                    delay = Math.min(delay, capabilities.playerFallbackPollMillis(instance));
                }
                if (present) delay = Math.min(delay, Math.max(1000, backendPlayers.freshUntil() - now - 1000));
                if (!Presentation.active()) delay = Math.max(delay, 30_000L);
            }
            long ticket = request;
            poll = TaskSchedulers.current().schedule(() -> {
                synchronized (UnifiedPlayerSource.this) {
                    if (!enabled || !demanded || ticket != request || this != unifiedPlayerSource) return;
                    poll = null;
                    clearPresentationWake();
                    refresh(false);
                }
                ReSyncPlayerSource source = reSyncPlayerSource;
                if (!watching && source != null) source.refresh();
            }, Duration.ofMillis(delay));
            if (!watching && !Presentation.active() && delay >= 30_000L) {
                Runnable wake = () -> {
                    if (Presentation.active()) synchronized (UnifiedPlayerSource.this) {
                        if (enabled && demanded && ticket == request && this == unifiedPlayerSource) {
                            clearPresentationWake();
                            refresh(false);
                        }
                    }
                };
                presentationWake = wake;
                ScreenManager.getInstance().addPresentationListener(wake);
                if (Presentation.active()) wake.run();
            }
        }

        private void startRosterObservation() {
            Object owner = new Object();
            rosterOwner = owner;
            try {
                rosterObservation = capabilities.observePlayerRoster(instance, () -> ScreenManager.getInstance().execute(() -> {
                    synchronized (UnifiedPlayerSource.this) {
                        if (rosterOwner == owner) refresh(true);
                    }
                }), failure -> ScreenManager.getInstance().execute(() -> {
                    synchronized (UnifiedPlayerSource.this) {
                        if (rosterOwner != owner) return;
                        rosterObservation = null;
                        if (backendPlayers == null || !backendPlayers.presenceCurrent(System.currentTimeMillis())) {
                            presenceAdmitted = false;
                            backendPlayers = null;
                            service.clearSnapshot();
                        }
                        refresh(true);
                    }
                }));
                if (rosterObservation == null && rosterOwner == owner) rosterOwner = null;
            } catch (RuntimeException unavailable) {
                rosterObservation = null;
            }
        }

        private void apply(PlayerSnapshot snapshot) {
            if (!enabled || service == null || snapshot == null) return;
            long now = System.currentTimeMillis();
            PlayerSnapshot previous = backendPlayers;
            boolean policyOwnerChanged;
            synchronized (playerFiles) {
                PolicyKey key = policyProjection == null ? null : policyProjection.key();
                policyOwnerChanged = key != null && (!key.owner().equals(snapshot.owner()) || !key.epoch().equals(snapshot.epoch()) || !key.generation().equals(snapshot.generation()));
            }
            if (policyOwnerChanged || previous != null && !samePlayerOwner(previous.stamp(), snapshot.stamp())) retirePolicies();
            else if (previous != null && previous.availability().status() != snapshot.availability().status()) invalidatePolicyRead();
            backendPlayers = snapshot;
            if (playerDataManager.admit(snapshot)) {
                if (playerManagementService != null) playerManagementService.invalidateData();
                if (playerAnalytics != null) playerAnalytics.invalidateStatistics();
            }
            boolean changed = previous == null || !previous.stamp().equals(snapshot.stamp()) || !previous.availability().equals(snapshot.availability())
                    || presenceAdmitted != snapshot.presenceCurrent(now);
            if (changed) service.applySnapshot(snapshot);
            else service.renewSnapshot(snapshot);
            presenceAdmitted = snapshot.presenceCurrent(now);
            if (changed) preparePlayers(service, serviceGeneration);
            if (policyDemanded() && this == unifiedPlayerSource) {
                if (changed && (!residentPlayers || policyProjection != null)) projectFiles().exceptionally(error -> null);
                if (residentPlayers) observePolicies();
            }
            if (expiry != null) expiry.cancel();
            expiry = null;
            long remaining = snapshot.freshUntil() - now;
            if (remaining >= 0 && remaining < 120_000) expiry = TaskSchedulers.current().schedule(() -> ScreenManager.getInstance().execute(() -> {
                synchronized (UnifiedPlayerSource.this) {
                    if (enabled && backendPlayers == snapshot && !snapshot.presenceCurrent(System.currentTimeMillis())) {
                        presenceAdmitted = false;
                        service.clearSnapshot();
                        if (rosterObservation != null && rosterObservation.active()) refresh(false);
                        else if (poll == null) scheduleRefresh();
                    }
                }
            }), Duration.ofMillis(remaining + 1));
        }
    }

    record ActionContext(long service, ServerUiCapabilityProvider provider, Object server, boolean live, String owner, String epoch, String generation) {
        boolean matches(ActionContext current) {
            return service == current.service && provider == current.provider && server == current.server && live == current.live
                    && owner.equals(current.owner) && epoch.equals(current.epoch) && generation.equals(current.generation);
        }
    }

    ActionContext playerActionContext() {
        return playerActionContext(backendPlayers);
    }

    private ActionContext playerActionContext(PlayerSnapshot snapshot) {
        ServerUiCapabilityProvider provider = capabilities;
        Object server = instance;
        boolean live = provider.serverRunning(server);
        return snapshot == null ? new ActionContext(serviceGeneration, provider, server, live, "", "", "")
                : new ActionContext(serviceGeneration, provider, server, live, snapshot.owner(), snapshot.epoch(), snapshot.generation());
    }

    boolean isIpUnban(UnifiedPlayer player, PlayerOperation.Type type) {
        var ban = player.getBan().getValue();
        return type == PlayerOperation.Type.UNBAN && ban != null && "IP Ban".equals(ban.source());
    }

    public boolean supportsPlayerOperation(UnifiedPlayer player, PlayerOperation.Type type) {
        return player != null && supportsPlayerOperation(player, type, isIpUnban(player, type));
    }

    boolean supportsPlayerOperation(UnifiedPlayer player, PlayerOperation.Type type, boolean flag) {
        if (player == null || player.getUuid() == null || type == null) return false;
        if (type == PlayerOperation.Type.KICK && !player.isOnline()) return false;
        if (flag && PlayerFiles.address(player.getIp().getValue()).isBlank()) return false;
        PlayerSnapshot snapshot = backendPlayers;
        if (isServerRunning() && type != PlayerOperation.Type.COMMAND && type != PlayerOperation.Type.INVENTORY_EDIT
                && snapshot != null && snapshot.targetPolicy() == PlayerSnapshot.TargetPolicy.ONLINE_UUID
                && (playerService == null || !playerService.snapshotOnline(player.getUuid()))) return false;
        if (isWhitelistAction(type) && (!isWhitelistEnabled() || !playerFiles.snapshot().ready())) return false;
        return operationRouter.supports(new PlayerOperation("capability", type, null, "", flag, 0L, List.of()));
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
                    return Async.completed(PlayerOperationResult.unknown(UUID.randomUUID().toString(), "The Server Connection Changed"));
                }
                return AsyncTools.withTimeout(submitPlayerOperation(player, PlayerOperation.Type.COMMAND, command, false), TaskSchedulers.current(), Duration.ofSeconds(25))
                        .thenApply(result -> previous != null && previous.outcome() == PlayerActionResult.Outcome.SUBMITTED && result.success() ? previous : result);
            });
        }
        return chain;
    }

    public Async<PlayerOperationResult> submitPlayerOperation(UnifiedPlayer player, PlayerOperation.Type type, String text, boolean flag) {
        String requestId = UUID.randomUUID().toString();
        if (!supportsPlayerOperation(player, type, flag)) return Async.completed(PlayerOperationResult.unavailable(requestId, "This Action Is Unavailable For This Player"));
        ActionContext context = playerActionContext();
        Async<Void> admission = type == PlayerOperation.Type.WHITELIST || type == PlayerOperation.Type.UNWHITELIST ? refreshWhitelist() : Async.completed(null);
        return admission.handle((ignored, failure) -> failure).thenCompose(failure -> {
            if (failure != null) return Async.completed(PlayerOperationResult.unavailable(requestId, "Refresh The Player List Before Updating The Whitelist"));
            if (!context.matches(playerActionContext()) || !supportsPlayerOperation(player, type, flag)) {
                return Async.completed(PlayerOperationResult.unavailable(requestId, "Server State Changed. Review The Player List"));
            }
            boolean live = isServerRunning();
            return executeOperation(player, type, text == null ? "" : text.trim(), flag).thenApply(result -> {
                if (live && result != null) requestPlayerRefresh(context, result.outcome(), backendAction(type, flag));
                return result;
            });
        }).thenApply(result -> result == null ? PlayerOperationResult.unknown(requestId, "") : result);
    }
}
