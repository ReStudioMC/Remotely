package redxax.oxy.remotely.ui.server;

import restudio.rebase.minecraft.PlayerRead;
import restudio.rebase.minecraft.PlayerReadWire;

import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerRosterObservation;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rebase.backend.player.PlayerPolicies;
import restudio.rebase.backend.player.PlayerCustomActions;
import restudio.rebase.backend.player.PlayerDetails;
import restudio.rebase.backend.player.PlayerEquipment;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.player.IPlayerHistoryCollector;
import redxax.oxy.remotely.data.player.IPlayerHistoryProvider;
import redxax.oxy.remotely.data.player.action.IActionExecutor;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.data.player.management.PlayerOperationResult;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.data.player.source.IPlayerSource;
import redxax.oxy.remotely.data.playerdata.PlayerDataSource;
import redxax.oxy.remotely.data.playerdata.PlayerDataSnapshot;
import redxax.oxy.remotely.data.playerdata.sources.RconPlayerDataSource;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rescreen.platform.Async;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.widgets.TerminalWidget;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.BooleanSupplier;

public interface ServerUiCapabilityProvider {
    default boolean sameOwner(ServerUiCapabilityProvider other) { return this == other; }

    default boolean sameTarget(Object previous, Object current) { return previous == current; }

    default ServerUiCapabilityProvider owner(Object server) { return this; }

    record ObservationKey(List<String> namespace, String target) {
        public ObservationKey {
            namespace = List.copyOf(namespace);
            target = Objects.requireNonNull(target);
            if (namespace.isEmpty() || namespace.size() > 64 || target.isBlank() || target.length() > 4096
                    || namespace.stream().anyMatch(value -> value.length() > 4096)) throw new IllegalArgumentException("Server Observation Identity Is Invalid");
        }
    }

    default ObservationKey observationKey(Object server) {
        throw new IllegalStateException("Server Observation Authority Is Unavailable");
    }

    enum Capability {
        FILES("files.list"),
        CONSOLE("console.command"),
        PLAYERS("players.list"),
        HEALTH("health.read"),
        RESOURCES("resources.read"),
        TERMINAL("console.terminal"),
        LOCAL_LIFECYCLE("server.lifecycle"),
        RESYNC("resync.connect");

        private final String action;

        Capability(String action) {
            this.action = action;
        }

        public String action() {
            return action;
        }
    }

    enum ReadState { READY, LOADING, FAILED, UNAVAILABLE }

    record Availability(boolean available, String reason, ReadState state) {
        public Availability(boolean available, String reason) {
            this(available, reason, available ? ReadState.READY : ReadState.UNAVAILABLE);
        }

        public Availability {
            reason = reason == null ? "" : reason.trim();
        }

        public boolean retryable() { return state == ReadState.LOADING || state == ReadState.FAILED; }
        public static Availability supported() { return new Availability(true, "", ReadState.READY); }
        public static Availability missing(String reason) { return new Availability(false, reason, ReadState.UNAVAILABLE); }
        public static Availability loading(String reason) { return new Availability(false, reason, ReadState.LOADING); }
        public static Availability failed(String reason) { return new Availability(false, reason, ReadState.FAILED); }
    }

    default String serverId(ServerModels.ClientServerView server) {
        if (server == null) return "";
        if (server.identifier != null && !server.identifier.isBlank()) return server.identifier;
        return server.uuid == null ? "" : server.uuid;
    }

    default String serverId(Object server) {
        return server instanceof ServerModels.ClientServerView view ? serverId(view) : "";
    }

    default String reSyncServerId(Object server) {
        return serverId(server);
    }

    default void connectReSync(Object server, FlowManager flows) {
        flows.ensureFlowClient(reSyncServerId(server), false);
    }

    default String serverName(Object server) {
        return server instanceof ServerModels.ClientServerView view && view.name != null ? view.name : "";
    }

    default void logOutput(Object server, int lineNumber, String line) {
    }

    default Object playerDataApi(Object server) {
        return null;
    }

    default String serverDataRoot(Object server) {
        return "";
    }

    default boolean serverRunning(Object server) {
        return true;
    }

    default boolean serverStopped(Object server) {
        return false;
    }

    default void observeStatus(Object server, ServerModels.ServerStatus status) {
    }

    default Availability playerFilesAvailability(Object server) {
        return server instanceof ServerModels.ClientServerView view ? availability(view, "files.write") : availability(server, Capability.FILES);
    }

    default void preparePlayerSources(Object server) {
    }

    default Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(ServerModels.ClientServerView server, String directory) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(Object server, String directory) {
        return server instanceof ServerModels.ClientServerView view ? listFiles(view, directory)
                : Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<String> readFile(ServerModels.ClientServerView server, String path) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<String> readFile(Object server, String path) {
        return server instanceof ServerModels.ClientServerView view ? readFile(view, path)
                : Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<Void> writeFile(ServerModels.ClientServerView server, String path, String content) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<Void> writeFile(Object server, String path, String content) {
        return server instanceof ServerModels.ClientServerView view ? writeFile(view, path, content)
                : Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<Void> deleteFiles(ServerModels.ClientServerView server, String root, List<String> files) {
        return Async.failed(new UnsupportedOperationException("File Deletion Is Unavailable"));
    }

    default Async<Void> renameFiles(ServerModels.ClientServerView server, String root, List<ServerModels.PteroFileRenameItem> files) {
        return Async.failed(new UnsupportedOperationException("File Rename Is Unavailable"));
    }

    default Async<Void> createFolder(ServerModels.ClientServerView server, String root, String name) {
        return Async.failed(new UnsupportedOperationException("Folder Creation Is Unavailable"));
    }

    default DeveloperCapabilityProvider developer(ServerModels.ClientServerView server) {
        return developer(serverId(server));
    }

    default DeveloperCapabilityProvider developer(Object server) {
        String id = serverId(server);
        return id.isBlank() ? DeveloperCapabilityProvider.unavailable() : developer(id);
    }

    default DeveloperCapabilityProvider developer(String serverId) {
        return DeveloperCapabilityProvider.unavailable();
    }

    default Async<Void> sendCommand(ServerModels.ClientServerView server, String command) {
        return Async.failed(new UnsupportedOperationException("Server Console Is Unavailable"));
    }

    default Async<Void> setPower(ServerModels.ClientServerView server, String signal) {
        return Async.failed(new UnsupportedOperationException("Server Lifecycle Is Unavailable"));
    }

    default Async<ServerModels.ServerStatus> status(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Status Is Unavailable"));
    }

    default Async<ServerModels.ServerStatus> status(Object server) {
        return server instanceof ServerModels.ClientServerView view ? status(view)
                : Async.failed(new UnsupportedOperationException("Server Status Is Unavailable"));
    }

    static boolean stopped(ServerModels.ServerStatus status) {
        if (status == null || status.installing || status.currentState == null) return false;
        return List.of("stopped", "offline", "crashed", "saved").contains(status.currentState.toLowerCase(Locale.ROOT));
    }

    default Async<ServerModels.ServerStats> stats(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Statistics Are Unavailable"));
    }

    default Async<ServerModels.WebsocketData> consoleSession(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Console Is Unavailable"));
    }

    default Async<PlayerRead.Result> playerRead(Object server, PlayerRead.Request request) {
        return Async.completed(PlayerRead.Result.unavailable(request, "Player Data Is Unavailable"));
    }

    default int playerTimeoutMillis(Object server) { return 5000; }

    default int playerFallbackPollMillis(Object server) { return 5000; }

    default Async<PlayerSnapshot> playerSnapshot(Object server) {
        return Async.completed(PlayerSnapshot.unavailable(serverId(server), "Player State Is Unavailable"));
    }

    default PlayerRosterObservation observePlayerRoster(Object server, Runnable changed, Consumer<Throwable> failure) { return null; }

    default Async<PlayerHistory> playerHistory(Object server, PlayerHistory.Query query) {
        return Async.completed(PlayerHistory.unavailable(serverId(server), "Player History Is Unavailable"));
    }

    default Async<PlayerActionResult> playerCommand(Object server, PlayerCommand command) {
        return Async.completed(PlayerActionResult.unavailable(command.operationId(), "Player Action Is Unavailable"));
    }

    default boolean residentPlayers(Object server) {
        return false;
    }

    default boolean playerIpPoliciesAvailable(Object server) {
        return false;
    }

    default Async<PlayerPolicies.Snapshot> playerPolicies(Object server, PlayerPolicies.Query query) {
        return Async.failed(new UnsupportedOperationException("Player Policies Are Unavailable"));
    }

    default Async<PlayerPolicies.IpSnapshot> playerIpPolicies(Object server, PlayerPolicies.Query query) {
        return Async.failed(new UnsupportedOperationException("Player IP Policies Are Unavailable"));
    }

    default Async<PlayerCustomActions.Catalog> playerCustomActions(Object server) {
        return Async.failed(new UnsupportedOperationException("Player Custom Actions Are Unavailable"));
    }

    default Async<PlayerActionResult> playerCustomCommand(Object server, PlayerCustomActions.Execute request) {
        return Async.completed(PlayerActionResult.unavailable(request.operationId(), "Player Custom Action Is Unavailable"));
    }

    default Async<PlayerActionResult> playerStoppedCommand(Object server, PlayerCommand command) {
        return Async.completed(PlayerActionResult.unavailable(command.operationId(), "Saved Player Action Is Unavailable"));
    }

    default Async<PlayerEquipment.Snapshot> playerEquipment(Object server, PlayerEquipment.Query query) {
        return Async.completed(null);
    }

    default Async<PlayerDetails.Result> playerDetails(Object server, PlayerDetails.Request request) {
        return Async.failed(new UnsupportedOperationException("Player Details Are Unavailable"));
    }

    default Async<List<RemotelyServerApi.Player>> players(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"));
    }

    default Async<Void> playerAction(ServerModels.ClientServerView server, RemotelyServerApi.PlayerAction action) {
        return Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"));
    }

    default Async<RemotelyServerApi.PlayerDetails> playerDetails(ServerModels.ClientServerView server, UUID playerId) {
        return Async.failed(new UnsupportedOperationException("Player Details Are Unavailable"));
    }

    default Async<List<RemotelyServerApi.Player>> players(Object server) {
        return server instanceof ServerModels.ClientServerView view ? players(view)
                : Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"));
    }

    default Async<Void> playerAction(Object server, RemotelyServerApi.PlayerAction action) {
        return server instanceof ServerModels.ClientServerView view ? playerAction(view, action)
                : Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"));
    }

    default Async<PlayerDossier> playerDetails(Object server, UUID playerId) {
        return Async.failed(new UnsupportedOperationException("Player Details Are Unavailable"));
    }

    default Async<List<PlayerSession>> playerSessions(Object server, UUID playerId) {
        return Async.failed(new UnsupportedOperationException("Player History Is Unavailable"));
    }

    default Async<PlayerOperationResult> playerOperation(Object server, PlayerOperation operation) {
        return Async.failed(new UnsupportedOperationException("Player Action Is Unavailable"));
    }

    default Availability availability(ServerModels.ClientServerView server, Capability capability) {
        return server == null ? Availability.missing("No Server Is Selected") : Availability.missing("Server Capability Is Unavailable");
    }

    default Availability availability(ServerModels.ClientServerView server, String action) {
        return server == null ? Availability.missing("No Server Is Selected") : Availability.missing("Server Capability Is Unavailable");
    }

    default Async<RemotelyServerApi.ServerCapabilities> refresh(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Capability Inventory Is Unavailable"));
    }

    default void invalidate() { }

    default void addCapabilityListener(Runnable listener) {
    }

    default void removeCapabilityListener(Runnable listener) {
    }

    record Observation(String target, RemotelyServerApi.ServerCapabilities inventory) {
    }

    default Optional<Observation> admittedObservation(Object server) {
        return Optional.empty();
    }

    default List<IPlayerSource> supplementalPlayerSources(Object server, TerminalWidget terminal) {
        return List.of();
    }

    default List<IActionExecutor> supplementalPlayerActionExecutors(Object server, TerminalWidget terminal) {
        return List.of();
    }

    default Optional<HistorySources> playerHistory(Object server, Object api, TerminalWidget terminal,
                                                  Function<String, UUID> uuidResolver) {
        return Optional.empty();
    }

    default List<IPlayerSource> standardPlayerSources(Object server, Object api, TerminalWidget terminal,
                                                       IPlayerHistoryCollector historyCollector) {
        return List.of();
    }

    default List<PlayerDataSource> playerDataSources(Object server, Object api) {
        return List.of();
    }

    default List<PlayerDataSource> playerDataSources(Object server, Object api, Supplier<PlayerSnapshot> current) {
        List<PlayerDataSource> sources = new ArrayList<>(playerDataSources(server, api));
        sources.add(new PlayerDataSource() {
            @Override public String getId() { return "controller-saved"; }
            @Override public int getPriority() { return 20; }
            @Override public boolean isOnlineOnly() { return false; }
            @Override public Async<PlayerDataSnapshot> fetch(UUID playerId, String name) { return fetch(playerId, name, () -> true); }
            @Override public Async<PlayerDataSnapshot> fetch(UUID playerId, String name, BooleanSupplier valid) {
                PlayerSnapshot captured = current.get();
                if (captured == null || !valid.getAsBoolean()) return Async.completed(null);
                PlayerSnapshot.Stamp expected = captured.stamp();
                if (expected.owner().isBlank() || expected.epoch().isBlank()) return Async.completed(null);
                PlayerDetails.Request request = new PlayerDetails.Request(playerId, name, PlayerDetails.Mode.SAVED, expected);
                return playerDetails(server, request).thenApply(result -> {
                    PlayerSnapshot latest = current.get();
                    if (!valid.getAsBoolean() || latest == null || !samePlayerOwner(latest.stamp(), expected)) return null;
                    if (result == null || !playerId.equals(result.playerId()) || !samePlayerOwner(result.stamp(), expected) || !result.available()) return null;
                    return new PlayerDataSnapshot(playerId, result.data(), result.source(), getPriority());
                });
            }
        });
        RconPlayerDataSource source = new RconPlayerDataSource(request -> {
            if (!currentPlayerRead(current.get(), request.expected())) return Async.completed(PlayerRead.Result.unavailable(request, "Player State Is Unavailable"));
            return playerRead(server, request).thenApply(result -> PlayerReadWire.checked(request, result));
        });
        sources.add(new PlayerDataSource() {
            @Override public String getId() { return source.getId(); }
            @Override public int getPriority() { return source.getPriority(); }
            @Override public boolean isOnlineOnly() { return source.isOnlineOnly(); }
            @Override public Async<PlayerDataSnapshot> fetch(UUID playerId, String name) { return fetch(playerId, name, () -> true); }
            @Override public Async<PlayerDataSnapshot> fetch(UUID playerId, String name, BooleanSupplier valid) {
                PlayerSnapshot captured = current.get();
                if (captured == null || !captured.fresh(System.currentTimeMillis()) || !valid.getAsBoolean()) return Async.completed(null);
                PlayerSnapshot.Stamp expected = captured.stamp();
                BooleanSupplier admitted = () -> valid.getAsBoolean() && currentPlayerRead(current.get(), expected);
                return source.fetch(playerId, name, expected, admitted).thenApply(result -> admitted.getAsBoolean() ? result : null);
            }
        });
        return List.copyOf(sources);
    }

    private static boolean currentPlayerRead(PlayerSnapshot snapshot, PlayerSnapshot.Stamp expected) {
        return snapshot != null && expected != null && snapshot.fresh(System.currentTimeMillis()) && snapshot.owner().equals(expected.owner())
                && snapshot.epoch().equals(expected.epoch()) && snapshot.generation().equals(expected.generation());
    }

    private static boolean samePlayerOwner(PlayerSnapshot.Stamp actual, PlayerSnapshot.Stamp expected) {
        return actual.owner().equals(expected.owner()) && actual.epoch().equals(expected.epoch()) && actual.generation().equals(expected.generation());
    }

    default Async<String> readPlayerActions(Object server) {
        return Async.failed(new UnsupportedOperationException("Player Actions Are Unavailable"));
    }

    default Optional<DataStream> dataStream(Object server) {
        return Optional.empty();
    }

    default boolean supports(ServerModels.ClientServerView server, Capability capability) {
        return availability(server, capability).available();
    }

    default Availability availability(Object server, Capability capability) {
        return server instanceof ServerModels.ClientServerView view ? availability(view, capability)
                : server == null ? Availability.missing("No Server Is Selected") : Availability.missing("Server Capability Is Unavailable");
    }

    default boolean supports(Object server, Capability capability) {
        return availability(server, capability).available();
    }

    default Async<RemotelyServerApi.ServerCapabilities> refresh(Object server) {
        return server instanceof ServerModels.ClientServerView view ? refresh(view)
                : Async.failed(new UnsupportedOperationException("Server Capability Inventory Is Unavailable"));
    }

    record HistorySources(IPlayerHistoryProvider provider, IPlayerHistoryCollector collector) {
    }

    interface ContentPlayerSource extends IPlayerSource {
        void updateFromContent(String fileName, String content);

        default void onContent(BiConsumer<String, String> listener) {
        }
    }

    interface DataStream {
        Async<Void> streamData(String logPath, List<String> preLoadFiles, BiConsumer<Integer, String> onLine);

        void stopStream();

        default boolean current() { return true; }

        default String root() { return null; }
    }

    static ServerUiCapabilityProvider unavailable() {
        return UnavailableServerUiCapabilityProvider.INSTANCE;
    }

    static ServerUiCapabilityProvider api(RemotelyServerApi api) {
        return new ApiServerUiCapabilityProvider(api, null, List.of());
    }

    static ServerUiCapabilityProvider api(RemotelyServerApi api, FlowManager flowManager) {
        return new ApiServerUiCapabilityProvider(api, flowManager, List.of());
    }

    static ServerUiCapabilityProvider api(RemotelyServerApi api, FlowManager flowManager, List<String> namespace) {
        return new ApiServerUiCapabilityProvider(api, flowManager, namespace);
    }

    final class ApiServerUiCapabilityProvider implements ServerUiCapabilityProvider {
        private final RemotelyServerApi api;
        private final FlowManager flowManager;
        private final List<String> observationNamespace;
        private final Map<String, InventoryRead> inventories = new LinkedHashMap<>();
        private long inventoryGeneration;

        private static final class InventoryRead {
            private final long generation;
            private final Async<RemotelyServerApi.ServerCapabilities> completion = Async.pending();
            private RemotelyServerApi.ServerCapabilities inventory;
            private Observation observation;
            private Availability availability = Availability.loading("Server Capabilities Are Loading");

            private InventoryRead(long generation) { this.generation = generation; }
        }
        private final List<Runnable> capabilityListeners = new ArrayList<>();
        private final Map<String, Lifecycle> lifecycles = new LinkedHashMap<>();
        private final Map<String, Long> lifecycleGenerations = new LinkedHashMap<>();

        private record Lifecycle(boolean running, boolean stopped) {
        }

        @Override
        public boolean serverRunning(Object server) {
            synchronized (lifecycles) {
                Lifecycle lifecycle = lifecycles.get(serverId(server));
                return lifecycle != null && lifecycle.running();
            }
        }

        @Override
        public boolean serverStopped(Object server) {
            synchronized (lifecycles) {
                Lifecycle lifecycle = lifecycles.get(serverId(server));
                return lifecycle != null && lifecycle.stopped();
            }
        }

        @Override
        public void observeStatus(Object server, ServerModels.ServerStatus status) {
            String id = serverId(server);
            publishStatus(id, status, null);
        }

        private void publishStatus(String id, ServerModels.ServerStatus status, Long generation) {
            Lifecycle next = new Lifecycle(status != null && !status.installing && "running".equalsIgnoreCase(status.currentState), stopped(status));
            boolean changed;
            synchronized (lifecycles) {
                if (generation != null && !generation.equals(lifecycleGenerations.get(id))) throw new IllegalStateException("Server State Changed. Try Again");
                Lifecycle previous = lifecycles.put(id, next);
                changed = !next.equals(previous);
                if (changed) lifecycleGenerations.merge(id, 1L, Long::sum);
            }
            if (changed) List.copyOf(capabilityListeners).forEach(Runnable::run);
        }

        private ApiServerUiCapabilityProvider(RemotelyServerApi api, FlowManager flowManager, List<String> namespace) {
            this.api = api;
            this.flowManager = flowManager;
            this.observationNamespace = List.copyOf(namespace);
        }

        @Override
        public ObservationKey observationKey(Object server) {
            String id = serverId(server);
            Optional<RemotelyServerApi.ObservationNamespace> admitted = api == null ? Optional.empty() : api.observationNamespace(id);
            RemotelyServerApi.ObservationNamespace selected = admitted.orElseThrow(() -> new IllegalStateException("Server Observation Authority Has Not Been Admitted"));
            if (!observationNamespace.isEmpty() && !observationNamespace.equals(selected.namespace())) throw new IllegalStateException("Server Observation Authority Changed");
            return new ObservationKey(selected.namespace(), selected.target());
        }

        @Override
        public boolean sameOwner(ServerUiCapabilityProvider other) {
            return other instanceof ApiServerUiCapabilityProvider selected && api == selected.api;
        }

        @Override
        public boolean sameTarget(Object previous, Object current) {
            return previous instanceof ServerModels.ClientServerView && current instanceof ServerModels.ClientServerView
                    && observationKey(previous).equals(observationKey(current));
        }

        @Override
        public Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(ServerModels.ClientServerView server, String directory) {
            return requiredApi().listFiles(requiredId(server), directory);
        }

        @Override
        public Async<String> readFile(ServerModels.ClientServerView server, String path) {
            return requiredApi().getFileContent(requiredId(server), path);
        }

        @Override
        public Async<Void> writeFile(ServerModels.ClientServerView server, String path, String content) {
            return requiredApi().writeFile(requiredId(server), path, content);
        }

        @Override
        public Async<Void> deleteFiles(ServerModels.ClientServerView server, String root, List<String> files) {
            return requiredApi().deleteFiles(requiredId(server), root, files);
        }

        @Override
        public Async<Void> renameFiles(ServerModels.ClientServerView server, String root, List<ServerModels.PteroFileRenameItem> files) {
            return requiredApi().renameFiles(requiredId(server), root, files);
        }

        @Override
        public Async<Void> createFolder(ServerModels.ClientServerView server, String root, String name) {
            return requiredApi().createFolder(requiredId(server), root, name);
        }

        @Override
        public DeveloperCapabilityProvider developer(String serverId) {
            return api == null ? DeveloperCapabilityProvider.unavailable() : api.developer(serverId);
        }

        @Override
        public Async<Void> sendCommand(ServerModels.ClientServerView server, String command) {
            return requiredApi().sendServerCommand(requiredId(server), command);
        }

        @Override
        public Async<Void> setPower(ServerModels.ClientServerView server, String signal) {
            return requiredApi().setServerPower(requiredId(server), signal);
        }

        @Override
        public Async<ServerModels.ServerStatus> status(ServerModels.ClientServerView server) {
            String id = requiredId(server);
            long generation;
            synchronized (lifecycles) {
                generation = lifecycleGenerations.merge(id, 1L, Long::sum);
            }
            return requiredApi().getServerStatus(id).thenApply(status -> {
                publishStatus(id, status, generation);
                return status;
            });
        }

        @Override
        public Async<ServerModels.ServerStats> stats(ServerModels.ClientServerView server) {
            return requiredApi().getServerResources(requiredId(server));
        }

        @Override
        public Async<ServerModels.WebsocketData> consoleSession(ServerModels.ClientServerView server) {
            return requiredApi().getServerWebsocket(requiredId(server));
        }

        @Override
        public Async<PlayerRead.Result> playerRead(Object server, PlayerRead.Request request) {
            return requiredApi().readPlayer(serverId(server), request);
        }

        @Override
        public Async<PlayerDetails.Result> playerDetails(Object server, PlayerDetails.Request request) {
            if (request.mode() == PlayerDetails.Mode.SAVED) return requiredApi().readSavedPlayer(serverId(server), request);
            return ServerUiCapabilityProvider.super.playerDetails(server, request);
        }

        @Override
        public Async<PlayerSnapshot> playerSnapshot(Object server) {
            String id = serverId(server);
            return requiredApi().getPlayerSnapshot(id);
        }

        @Override
        public Async<PlayerHistory> playerHistory(Object server, PlayerHistory.Query query) {
            return requiredApi().getPlayerHistory(serverId(server), query);
        }

        @Override
        public Async<PlayerActionResult> playerCommand(Object server, PlayerCommand command) {
            return requiredApi().executePlayerCommand(serverId(server), command);
        }

        @Override
        public Async<List<RemotelyServerApi.Player>> players(ServerModels.ClientServerView server) {
            String serverId = requiredId(server);
            return refresh(server).thenCompose(inventory -> inventory.action("players.list").supported()
                    ? requiredApi().getPlayers(serverId)
                    : Async.failed(new UnsupportedOperationException("Player Management Is Unavailable")))
                    .thenCompose(result -> result == null || !result.supported()
                    ? Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"))
                    : Async.completed(result.players()));
        }

        @Override
        public Async<Void> playerAction(ServerModels.ClientServerView server, RemotelyServerApi.PlayerAction action) {
            if (action == null || action.playerId() == null) {
                return Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"));
            }
            return requiredApi().executePlayerAction(requiredId(server), action);
        }

        @Override
        public List<IActionExecutor> supplementalPlayerActionExecutors(Object server, TerminalWidget terminal) {
            String serverId = serverId(server);
            if (serverId.isBlank() || api == null) return List.of();
            return List.of(new BrowserPlayerActionExecutor(api, serverId));
        }

        @Override
        public Async<String> readPlayerActions(Object server) {
            String serverId = serverId(server);
            if (serverId.isBlank()) return Async.failed(new UnsupportedOperationException("Player Actions Are Unavailable"));
            return refresh(server).thenCompose(inventory -> inventory.action("players.actions").supported()
                    ? requiredApi().getFileContent(serverId, "Remotely/player-actions.json").exceptionally(ignored -> "")
                    : Async.completed(""));
        }

        @Override
        public Async<RemotelyServerApi.PlayerDetails> playerDetails(ServerModels.ClientServerView server, UUID playerId) {
            if (flowManager == null || playerId == null) return Async.failed(new UnsupportedOperationException("ReSync Player Details Are Unavailable"));
            String serverId = requiredId(server);
            return flowManager.requestOnlinePlayers(serverId).thenCompose(players -> {
                var dossier = flowManager.getPlayerDossier(serverId, playerId);
                if (dossier == null) return Async.failed(new IllegalStateException("Player Details Are Unavailable"));
                Map<String, Object> data = new LinkedHashMap<>();
                dossier.getFacets().forEach((facet, state) -> data.put(facet, state == null ? Map.of() : state.getData()));
                List<RemotelyServerApi.PlayerSession> sessions = dossier.getSessions().stream()
                        .map(session -> new RemotelyServerApi.PlayerSession(session.getStartedAt(), session.getEndedAt())).toList();
                RemotelyServerApi.Player player = new RemotelyServerApi.Player(playerId, dossier.getPlayerName(), dossier.isOnline(), false, -1, "");
                return Async.completed(new RemotelyServerApi.PlayerDetails(player, dossier.getFirstSeenAt(), dossier.getLastSeenAt(),
                        dossier.getTotalPlayTimeMs(), sessions, data));
            });
        }

        @Override
        public Availability availability(ServerModels.ClientServerView server, Capability capability) {
            return availability(server, capability == null ? "" : capability.action());
        }

        @Override
        public Availability availability(ServerModels.ClientServerView server, String action) {
            if (api == null || serverId(server).isBlank()) return Availability.missing("Server Identifier Is Unavailable");
            RemotelyServerApi.ServerCapabilities inventory;
            synchronized (inventories) {
                InventoryRead read = inventories.get(serverId(server));
                if (read == null) return Availability.loading("Server Capabilities Are Loading");
                if (read.inventory == null) return read.availability;
                inventory = read.inventory;
            }
            RemotelyServerApi.CapabilityAvailability state = inventory.action(action);
            if (state.supported() && reSyncAction(action) && !"resync.websocket".equals(state.transport())) {
                return Availability.missing("ReSync WebSocket Transport Is Unavailable");
            }
            return state.supported() ? Availability.supported() : Availability.missing(state.reason().isBlank() ? "Capability Is Unavailable" : state.reason());
        }

        @Override
        public Optional<Observation> admittedObservation(Object server) {
            synchronized (inventories) {
                InventoryRead read = inventories.get(serverId(server));
                return read == null ? Optional.empty() : Optional.ofNullable(read.observation);
            }
        }

        @Override
        public Async<RemotelyServerApi.ServerCapabilities> refresh(ServerModels.ClientServerView server) {
            String serverId = requiredId(server);
            InventoryRead read;
            synchronized (inventories) {
                InventoryRead previous = inventories.get(serverId);
                if (previous != null && !previous.completion.isDone()) return inventoryView(previous.completion);
                read = new InventoryRead(++inventoryGeneration);
                if (previous != null) {
                    read.inventory = previous.inventory;
                    read.observation = previous.observation;
                }
                inventories.put(serverId, read);
            }
            notifyCapabilityListeners();
            try {
                requiredApi().getServerCapabilities(serverId).whenComplete((inventory, failure) -> {
                    Throwable problem = failure == null && inventory == null ? new IllegalStateException("Server Capability Inventory Is Unavailable") : failure;
                    if (problem == null && !serverId.equals(inventory.serverId())) problem = new IllegalStateException("Server Capability Target Changed");
                    synchronized (inventories) {
                        InventoryRead current = inventories.get(serverId);
                        if (current != read || current.generation != read.generation) {
                            read.completion.fail(new IllegalStateException("Server Capability Request Changed"));
                            return;
                        }
                        if (problem == null) {
                            read.inventory = inventory;
                            Observation next = new Observation(serverId, inventory);
                            if (!next.equals(read.observation)) read.observation = next;
                            read.availability = Availability.supported();
                        } else {
                            read.inventory = null;
                            read.observation = null;
                            read.availability = Availability.failed(problem.getMessage() == null || problem.getMessage().isBlank()
                                ? "Server Capability Inventory Is Unavailable. Retry The Action" : problem.getMessage());
                        }
                    }
                    if (problem == null) read.completion.complete(inventory);
                    else read.completion.fail(problem);
                    notifyCapabilityListeners();
                });
            } catch (RuntimeException failure) {
                synchronized (inventories) {
                    if (inventories.get(serverId) == read) {
                        read.inventory = null;
                        read.observation = null;
                        read.availability = Availability.failed("Server Capability Inventory Is Unavailable. Retry The Action");
                    }
                }
                read.completion.fail(failure);
                notifyCapabilityListeners();
            }
            return inventoryView(read.completion);
        }

        private static Async<RemotelyServerApi.ServerCapabilities> inventoryView(Async<RemotelyServerApi.ServerCapabilities> source) {
            Async<RemotelyServerApi.ServerCapabilities> result = Async.pending();
            source.whenComplete((value, failure) -> {
                if (failure == null) result.complete(value);
                else result.fail(failure);
            });
            return result;
        }

        @Override
        public void invalidate() {
            List<InventoryRead> retired;
            synchronized (inventories) {
                inventoryGeneration++;
                retired = List.copyOf(inventories.values());
                inventories.clear();
            }
            retired.forEach(read -> read.completion.fail(new IllegalStateException("Server Capability Request Changed")));
            notifyCapabilityListeners();
        }

        @Override
        public synchronized void addCapabilityListener(Runnable listener) {
            if (listener != null && !capabilityListeners.contains(listener)) capabilityListeners.add(listener);
        }

        @Override
        public synchronized void removeCapabilityListener(Runnable listener) {
            capabilityListeners.remove(listener);
        }

        private void notifyCapabilityListeners() {
            List<Runnable> listeners;
            synchronized (this) {
                listeners = List.copyOf(capabilityListeners);
            }
            listeners.forEach(listener -> {
                try {
                    listener.run();
                } catch (RuntimeException ignored) {
                }
            });
        }

        private RemotelyServerApi requiredApi() {
            if (api == null) throw new IllegalStateException("Server API Is Unavailable");
            return api;
        }

        private String requiredId(ServerModels.ClientServerView server) {
            String id = serverId(server);
            if (id.isBlank()) throw new IllegalArgumentException("A server identifier is required");
            return id;
        }

        private static boolean reSyncAction(String action) {
            return action != null && (action.startsWith("world.") || action.startsWith("resync."));
        }

        private static final class BrowserPlayerActionExecutor implements IActionExecutor {
            private final RemotelyServerApi api;
            private final String serverId;

            private BrowserPlayerActionExecutor(RemotelyServerApi api, String serverId) {
                this.api = api;
                this.serverId = serverId;
            }

            @Override
            public boolean canExecute(String actionType) {
                return "command".equals(actionType);
            }

            @Override
            public Async<Void> execute(UnifiedPlayer player, String actionType, Object... args) {
                if (player == null || player.getUuid() == null) {
                    return Async.failed(new IllegalArgumentException("Player Is Unavailable"));
                }
                String command = args.length > 0 && args[0] instanceof String value ? value : "";
                RemotelyServerApi.PlayerAction action = new RemotelyServerApi.PlayerAction(
                        actionType, player.getUuid(), player.getName(), command, false);
                return api.executePlayerAction(serverId, action);
            }

            @Override
            public int getPriority() {
                return 30;
            }
        }
    }

    final class UnavailableServerUiCapabilityProvider implements ServerUiCapabilityProvider {
        private static final UnavailableServerUiCapabilityProvider INSTANCE = new UnavailableServerUiCapabilityProvider();

        private UnavailableServerUiCapabilityProvider() {
        }
    }
}
