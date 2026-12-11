package redxax.oxy.remotely.ui.server;

import restudio.rebase.minecraft.PlayerRead;
import restudio.rebase.minecraft.PlayerReadWire;

import restudio.rebase.backend.player.PlayerHistory;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.backend.player.PlayerStatistics;
import restudio.rebase.backend.player.PlayerPolicies;
import restudio.rebase.backend.player.PlayerCommand;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rebase.backend.player.PlayerDetails;
import restudio.rebase.backend.player.PlayerEquipment;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.host.DesktopServerHost;
import redxax.oxy.remotely.data.player.IPlayerHistoryCollector;
import redxax.oxy.remotely.data.player.PlayerService;
import redxax.oxy.remotely.data.player.source.IPlayerSource;
import redxax.oxy.remotely.data.player.source.StandardFileSource;
import redxax.oxy.remotely.data.player.standard.StandardPlayerHistoryProvider;
import redxax.oxy.remotely.data.playerdata.PlayerDataSource;
import redxax.oxy.remotely.data.playerdata.sources.WorldPlayerDataSource;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerTrackingJson;
import redxax.oxy.remotely.data.managed.PlayerSession;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.data.player.management.PlayerOperationResult;
import redxax.oxy.remotely.data.player.management.ReSyncPlayerDataAdapter;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.player.action.IActionExecutor;
import restudio.rebase.minecraft.player.PlayerData;
import redxax.oxy.remotely.packcontent.GlyphPreviewAccess;
import redxax.oxy.remotely.packcontent.DesktopGlyphPreviewAccess;
import restudio.rebase.api.RebaseApiFactory;
import restudio.rebase.api.RebaseAPI;
import restudio.rebase.backend.feature.DataStreamFeature;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.feature.PlayerManagementFeature;
import restudio.rebase.backend.feature.ResourceUsageFeature;
import restudio.rebase.backend.feature.ServerHealthFeature;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.backend.feature.TerminalFeature;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.restudio.ReStudio;
import restudio.rescreen.platform.Async;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmDeveloperCapabilityProvider;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.widgets.TerminalWidget;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

public interface DesktopServerUiCapabilities extends ServerUiCapabilityProvider {
    @Override
    default ObservationKey observationKey(Object server) {
        if (!(server instanceof Instance instance)) return ServerUiCapabilityProvider.super.observationKey(server);
        Instance.Binding committed = instance.catalogBinding();
        if (committed == null || !committed.metadata().id().equals(instance.getInstanceId())
                || !Objects.equals(committed.metadata().path(), instance.getPath())) throw new IllegalStateException("Save The Server Target Before Observing Its Players");
        BackendConfig config = instance.getBackendConfig();
        String type = config == null ? "LOCAL" : Objects.toString(config.type, "LOCAL").toUpperCase(Locale.ROOT);
        List<String> fields = new ArrayList<>(List.of("hostId", "host", "apiUrl", "panelUrl", "port", "user", "serverId", "identifier", "registryPath"));
        if ("RESTUDIO".equals(type)) fields.add("uuid");
        Map<String, String> source = new LinkedHashMap<>();
        List<String> namespace = new ArrayList<>(List.of("desktop", type, Objects.toString(committed.metadata().path(), "")));
        for (String key : fields) {
            String value = config == null || config.credentials == null ? "" : Objects.toString(config.credentials.get(key), "");
            source.put(key, value);
            namespace.add(value);
        }
        ServerBackend backend = instance.getBackend();
        String connection = instance.backendStamp();
        ControllerUiAccess access = backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null);
        if (access != null) {
            ControllerBinding binding = access.binding();
            ControllerAssociation association = binding.association();
            namespace.addAll(List.of("controller", binding.scope().serviceId(), binding.scope().epoch(), binding.scope().workspaceId(),
                    binding.scope().requestNamespace(), binding.kind().name(), binding.profileId(), binding.instanceId(), association.state().name(),
                    association.source().name(), association.kind().name(), association.resourceId(), association.sourceId(), association.ownerId()));
        }
        if ("RESTUDIO".equals(type)) {
            ReStudio studio = ReStudio.getInstance();
            ReStudio.Authority authority = studio == null ? null : studio.authority();
            if (authority == null) throw new IllegalStateException("Sign In To Observe This Server");
            namespace.addAll(List.of("hosted", studio.getApi().getBaseUrl(), authority.userId(), authority.sessionId().toString()));
        }
        BackendConfig current = instance.getBackendConfig();
        if (!type.equals(current == null ? "LOCAL" : Objects.toString(current.type, "LOCAL").toUpperCase(Locale.ROOT))) throw new IllegalStateException("The Registered Server Source Changed");
        for (String key : fields) {
            String value = current == null || current.credentials == null ? "" : Objects.toString(current.credentials.get(key), "");
            if (!source.get(key).equals(value)) throw new IllegalStateException("The Registered Server Source Changed");
        }
        if (instance.currentBackend() != backend || !connection.equals(instance.backendStamp()) || !committed.metadata().id().equals(instance.getInstanceId())
                || !Objects.equals(committed.metadata().path(), instance.getPath())) throw new IllegalStateException("The Registered Server Source Changed");
        return new ObservationKey(namespace, committed.metadata().id());
    }

    @Override
    default Async<PlayerEquipment.Snapshot> playerEquipment(Object server, PlayerEquipment.Query query) {
        if (server instanceof Instance instance) {
            ServerBackend backend = instance.currentBackend();
            if (backend == null) return Async.completed(null);
            return backend.getFeature(PlayerManagementFeature.class)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.equipment(query)).thenApply(result -> instance.currentBackend() == backend ? result : null))
                    .orElseGet(() -> Async.completed(null));
        }
        return ServerUiCapabilityProvider.super.playerEquipment(server, query);
    }

    @Override
    default Async<PlayerStatistics.Snapshot> playerStatistics(Object server, PlayerStatistics.Query query) {
        if (server instanceof Instance instance) {
            ServerBackend backend = instance.currentBackend();
            if (backend == null) return Async.completed(null);
            return backend.getFeature(PlayerManagementFeature.class)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.statistics(query)).thenApply(result -> {
                        if (instance.currentBackend() != backend) throw new IllegalStateException("Player Server Changed. Refresh Players");
                        return result;
                    })).orElseGet(() -> Async.completed(null));
        }
        return ServerUiCapabilityProvider.super.playerStatistics(server, query);
    }

    @Override
    default Async<PlayerDetails.Result> playerDetails(Object server, PlayerDetails.Request request) {
        if (server instanceof Instance instance && instance.getBackend() != null) {
            return instance.getBackend().getFeature(PlayerManagementFeature.class)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.details(request)))
                    .orElseGet(() -> Async.failed(new UnsupportedOperationException("Player Details Are Unavailable")));
        }
        return ServerUiCapabilityProvider.super.playerDetails(server, request);
    }

    @Override
    default Async<PlayerRead.Result> playerRead(Object server, PlayerRead.Request request) {
        if (server instanceof Instance instance && instance.getBackend() != null) {
            return instance.getBackend().getFeature(PlayerManagementFeature.class).map(feature -> JvmAsyncBridge.fromFuture(feature.snapshot().thenCompose(snapshot -> {
                PlayerSnapshot.Stamp expected = request.expected();
                if (snapshot == null || !snapshot.fresh(System.currentTimeMillis()) || expected == null || !expected.owner().equals(snapshot.owner())
                        || !expected.epoch().equals(snapshot.epoch()) || !expected.generation().equals(snapshot.generation())) {
                    return CompletableFuture.completedFuture(PlayerRead.Result.unavailable(request, "Server Generation Changed"));
                }
                return feature.read(request).thenApply(result -> PlayerReadWire.checked(request, result));
            }))).orElseGet(() -> Async.completed(PlayerRead.Result.unavailable(request, "Player Data Is Unavailable")));
        }
        return ServerUiCapabilityProvider.super.playerRead(server, request);
    }

    @Override
    default Async<PlayerSnapshot> playerSnapshot(Object server) {
        if (server instanceof Instance instance && instance.getBackend() != null) {
            return instance.getBackend().getFeature(PlayerManagementFeature.class)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.snapshot()))
                    .orElseGet(() -> Async.completed(PlayerSnapshot.unavailable(serverId(instance), "Player State Is Unavailable")));
        }
        return ServerUiCapabilityProvider.super.playerSnapshot(server);
    }

    @Override
    default int playerFallbackPollMillis(Object server) {
        BackendConfig config = server instanceof Instance instance ? instance.getBackendConfig() : null;
        return config != null && "LOCAL".equalsIgnoreCase(config.type) ? 1000 : 5000;
    }

    @Override
    default boolean residentPlayers(Object server) {
        ServerBackend backend = server instanceof Instance instance ? instance.getBackend() : null;
        return backend != null && backend.getFeature(PlayerManagementFeature.class).filter(PlayerManagementFeature::resident).isPresent();
    }

    @Override
    default boolean playerIpPoliciesAvailable(Object server) {
        return residentPlayers(server);
    }

    @Override
    default Async<PlayerPolicies.Snapshot> playerPolicies(Object server, PlayerPolicies.Query query) {
        if (server instanceof Instance instance) {
            ServerBackend backend = instance.getBackend();
            if (backend == null) return Async.failed(new UnsupportedOperationException("Player Policies Are Unavailable"));
            return backend.getFeature(PlayerManagementFeature.class).filter(PlayerManagementFeature::resident)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.policies(query)).thenApply(page -> {
                        if (instance.getBackend() != backend) throw new IllegalStateException("Server Connection Changed. Refresh Players");
                        return page;
                    }))
                    .orElseGet(() -> Async.failed(new UnsupportedOperationException("Player Policies Are Unavailable")));
        }
        return ServerUiCapabilityProvider.super.playerPolicies(server, query);
    }

    @Override
    default Async<PlayerPolicies.IpSnapshot> playerIpPolicies(Object server, PlayerPolicies.Query query) {
        if (server instanceof Instance instance) {
            ServerBackend backend = instance.getBackend();
            if (backend == null) return Async.failed(new UnsupportedOperationException("Player IP Policies Are Unavailable"));
            return backend.getFeature(PlayerManagementFeature.class).filter(PlayerManagementFeature::resident)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.ipPolicies(query)).thenApply(page -> {
                        if (instance.getBackend() != backend) throw new IllegalStateException("Server Connection Changed. Refresh Players");
                        return page;
                    }))
                    .orElseGet(() -> Async.failed(new UnsupportedOperationException("Player IP Policies Are Unavailable")));
        }
        return ServerUiCapabilityProvider.super.playerIpPolicies(server, query);
    }

    @Override
    default Async<PlayerHistory> playerHistory(Object server, PlayerHistory.Query query) {
        if (server instanceof Instance instance && instance.getBackend() != null) {
            return instance.getBackend().getFeature(PlayerManagementFeature.class)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.history(query)))
                    .orElseGet(() -> Async.completed(PlayerHistory.unavailable(serverId(instance), "Player History Is Unavailable")));
        }
        return ServerUiCapabilityProvider.super.playerHistory(server, query);
    }

    @Override
    default Async<PlayerActionResult> playerCommand(Object server, PlayerCommand command) {
        if (server instanceof Instance instance && instance.getBackend() != null) {
            return instance.getBackend().getFeature(PlayerManagementFeature.class)
                    .map(feature -> JvmAsyncBridge.fromFuture(feature.execute(command)))
                    .orElseGet(() -> Async.completed(PlayerActionResult.unavailable(command.operationId(), "Player Action Is Unavailable")));
        }
        return ServerUiCapabilityProvider.super.playerCommand(server, command);
    }

    default String serverId(Instance instance) {
        if (instance == null) return "";
        if (instance.getBackendConfig() != null && instance.getBackendConfig().credentials != null) {
            String identifier = instance.getBackendConfig().credentials.get("identifier");
            if (identifier != null && !identifier.isBlank()) return identifier;
        }
        return instance.getInstanceId() == null ? "" : instance.getInstanceId();
    }

    default String serverId(ServerModels.ClientServerView server) {
        if (server == null) {
            return "";
        }
        if (server.identifier != null && !server.identifier.isBlank()) {
            return server.identifier;
        }
        return server.uuid == null ? "" : server.uuid;
    }

    default Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(ServerModels.ClientServerView server, String directory) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<String> readFile(ServerModels.ClientServerView server, String path) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<Void> writeFile(ServerModels.ClientServerView server, String path, String content) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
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

    default Async<Void> sendCommand(ServerModels.ClientServerView server, String command) {
        return Async.failed(new UnsupportedOperationException("Server Console Is Unavailable"));
    }

    default Async<Void> setPower(ServerModels.ClientServerView server, String signal) {
        return Async.failed(new UnsupportedOperationException("Server Lifecycle Is Unavailable"));
    }

    default Async<ServerModels.ServerStatus> status(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Status Is Unavailable"));
    }

    default Async<ServerModels.ServerStats> stats(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Statistics Are Unavailable"));
    }

    default Async<ServerModels.WebsocketData> consoleSession(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Console Is Unavailable"));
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

    default Availability availability(ServerModels.ClientServerView server, Capability capability) {
        if (server == null) {
            return Availability.missing("No Server Is Selected");
        }
        return Availability.missing("Server Capability Is Unavailable");
    }

    default Availability availability(ServerModels.ClientServerView server, String action) {
        Capability capability = capability(action);
        return capability == null ? server == null ? Availability.missing("No Server Is Selected") : Availability.supported() : availability(server, capability);
    }

    default Async<RemotelyServerApi.ServerCapabilities> refresh(ServerModels.ClientServerView server) {
        return Async.failed(new UnsupportedOperationException("Server Capability Inventory Is Unavailable"));
    }

    default boolean supports(ServerModels.ClientServerView server, Capability capability) {
        return availability(server, capability).available();
    }

    default String unavailableReason(ServerModels.ClientServerView server, Capability capability) {
        Availability state = availability(server, capability);
        return state.available() ? "" : state.reason();
    }

    private static Capability capability(String action) {
        if (action == null || action.isBlank()) return null;
        for (Capability capability : Capability.values()) {
            if (capability.action().equals(action)) return capability;
        }
        return null;
    }

    private static int memoryLimitMegabytes(long bytes) {
        if (bytes <= 0) return 0;
        long megabytes = Math.round(bytes / (1024d * 1024d));
        return megabytes >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(1, megabytes);
    }

    default Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(Instance instance, String directory) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<String> readFile(Instance instance, String path) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default Async<Void> writeFile(Instance instance, String path, String content) {
        return Async.failed(new UnsupportedOperationException("Server Files Are Unavailable"));
    }

    default DeveloperCapabilityProvider developer(Instance instance) {
        return DeveloperCapabilityProvider.unavailable();
    }

    default DeveloperCapabilityProvider developer(String serverId) {
        return DeveloperCapabilityProvider.unavailable();
    }

    default Async<Void> sendCommand(Instance instance, String command) {
        return Async.failed(new UnsupportedOperationException("Server Console Is Unavailable"));
    }

    default Async<String> startServer(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Server Start Is Unavailable"));
    }

    default Async<Void> stopServer(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Server Stop Is Unavailable"));
    }

    default Async<Void> killServer(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Server Kill Is Unavailable"));
    }

    default Async<Void> setPower(Instance instance, String signal) {
        return Async.failed(new UnsupportedOperationException("Server Lifecycle Is Unavailable"));
    }

    default Async<ServerModels.ServerStatus> status(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Server Status Is Unavailable"));
    }

    default Async<ServerHealth> health(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Server Health Is Unavailable"));
    }

    default Async<ServerModels.WebsocketData> consoleSession(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Server Console Is Unavailable"));
    }

    default Async<ServerModels.ServerStats> stats(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Server Statistics Are Unavailable"));
    }

    default Async<ServerModels.ReSyncConfig> reSyncConfig(Instance instance) {
        return Async.failed(new UnsupportedOperationException("ReSync Is Unavailable"));
    }

    default Async<String> reSyncApiKey(Instance instance) {
        return Async.failed(new UnsupportedOperationException("ReSync Is Unavailable"));
    }

    default Async<String> reSyncVersion(Instance instance) {
        return Async.failed(new UnsupportedOperationException("ReSync Is Unavailable"));
    }

    default Async<ServerModels.ReSyncProvisionResult> provisionReSync(Instance instance) {
        return Async.failed(new UnsupportedOperationException("ReSync Provisioning Is Unavailable"));
    }

    default Async<ServerModels.ReSyncProvisionResult> updateReSync(Instance instance) {
        return Async.failed(new UnsupportedOperationException("ReSync Provisioning Is Unavailable"));
    }

    default String backendType(Instance instance) {
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().type == null || instance.getBackendConfig().type.isBlank()) {
            return "LOCAL";
        }
        return instance.getBackendConfig().type;
    }

    default Async<List<RemotelyServerApi.Player>> players(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"));
    }

    default Async<Void> playerAction(Instance instance, RemotelyServerApi.PlayerAction action) {
        return Async.failed(new UnsupportedOperationException("Player Management Is Unavailable"));
    }

    default Async<PlayerDossier> playerDetails(Instance instance, UUID playerId) {
        FlowManager flowManager = flowManager();
        String serverId = serverId(instance);
        if (flowManager == null || serverId.isBlank() || playerId == null || !flowManager.isPlayerTrackingConnected(serverId)) {
            return Async.failed(new UnsupportedOperationException("Player Details Are Unavailable"));
        }
        flowManager.requestPlayerDossier(serverId, playerId);
        PlayerDossier dossier = flowManager.getPlayerDossier(serverId, playerId);
        return dossier == null ? Async.failed(new IllegalStateException("Player Details Are Loading")) : Async.completed(dossier);
    }

    default Async<List<PlayerSession>> playerSessions(Instance instance, UUID playerId) {
        return playerDetails(instance, playerId).thenApply(dossier -> dossier.getSessions().stream().map(session -> {
            PlayerSession result = new PlayerSession(playerId, dossier.getPlayerName(), "", session.getStartedAt());
            result.endTime = session.getEndedAt();
            return result;
        }).toList());
    }

    default Async<PlayerData> playerData(Instance instance, UUID playerId) {
        return playerDetails(instance, playerId).thenApply(dossier -> {
            var contribution = ReSyncPlayerDataAdapter.adapt(dossier, 0L);
            return contribution == null ? PlayerData.empty() : contribution.data();
        });
    }

    default Async<PlayerOperationResult> playerOperation(Instance instance, PlayerOperation operation) {
        FlowManager flowManager = flowManager();
        String serverId = serverId(instance);
        if (flowManager == null || serverId.isBlank() || operation == null || !flowManager.isPlayerTrackingConnected(serverId)) {
            return Async.failed(new UnsupportedOperationException("Player Action Is Unavailable"));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        String action = operation.type().name().toLowerCase(Locale.ROOT);
        if (operation.type() == PlayerOperation.Type.INVENTORY_EDIT) {
            action = "inventoryEditBatch";
            payload.put("baseInventoryRevision", operation.baseRevision());
            payload.put("edits", operation.inventoryEdits().stream().map(edit -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("slot", edit.slot());
                value.put("itemId", edit.item() == null ? "minecraft:air" : edit.item().id());
                value.put("count", edit.item() == null ? 0 : edit.item().count());
                value.put("item", edit.item() == null ? Map.of() : edit.item().tag());
                return value;
            }).toList());
            payload.put("drops", operation.inventoryDrops().stream().map(item -> {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("itemId", item.id());
                value.put("count", item.count());
                value.put("item", item.tag());
                return value;
            }).toList());
        } else {
            payload.put("text", operation.text());
            payload.put("flag", operation.flag());
        }
        return flowManager.requestPlayerControl(serverId, action, operation.playerId(), payload).thenApply(response -> {
            JsonObject data = response.has("playerData") && response.get("playerData").isJsonObject() ? response.getAsJsonObject("playerData") : null;
            Map<String, Object> values = PlayerTrackingJson.readData(data);
            var contribution = data == null ? null : ReSyncPlayerDataAdapter.adapt(values, System.currentTimeMillis(), 0L);
            long revision = contribution == null ? -1L : contribution.inventoryRevision();
            return new PlayerOperationResult(operation.operationId(), response.has("success") && response.get("success").getAsBoolean(),
                response.has("reason") ? response.get("reason").getAsString() : "", revision, contribution == null ? null : contribution.data());
        });
    }

    default List<IPlayerSource> supplementalPlayerSources(Instance instance, TerminalWidget terminal) {
        return List.of();
    }

    default List<IActionExecutor> supplementalPlayerActionExecutors(Instance instance, TerminalWidget terminal) {
        return List.of();
    }

    default Optional<ServerUiCapabilityProvider.HistorySources> playerHistory(Instance instance, RebaseAPI api,
                                                                               TerminalWidget terminal, Function<String, UUID> uuidResolver) {
        return Optional.empty();
    }

    default List<IPlayerSource> standardPlayerSources(Instance instance, RebaseAPI api, TerminalWidget terminal,
                                                      IPlayerHistoryCollector historyCollector) {
        return List.of();
    }

    default List<PlayerDataSource> playerDataSources(Instance instance, RebaseAPI api) {
        return List.of();
    }

    default Async<String> readPlayerActions(Instance instance) {
        return Async.failed(new UnsupportedOperationException("Player Actions Are Unavailable"));
    }

    default Optional<ServerUiCapabilityProvider.DataStream> dataStream(Instance instance) {
        return Optional.empty();
    }

    private static FlowManager flowManager() {
        return RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
    }

    default Optional<GlyphPreviewAccess> glyphPreview(Instance instance) {
        return Optional.empty();
    }

    Availability availability(Instance instance, Capability capability);

    default CompletableFuture<ResourceUsage> resourceUsage(Instance instance) {
        if (instance == null || instance.getBackend() == null) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("Resource Usage Is Unavailable"));
        }
        return instance.getBackend().getFeature(ResourceUsageFeature.class)
                .map(feature -> feature.getResources().thenApply(value -> value == null ? null : new ResourceUsage(
                        value.memoryBytes(), value.cpuPercent(), value.memoryLimitBytes(), value.uptimeMs())))
                .orElseGet(() -> CompletableFuture.failedFuture(new UnsupportedOperationException("Resource Usage Is Unavailable")));
    }

    record ResourceUsage(long memoryBytes, double cpuPercent, long memoryLimitBytes, long uptimeMs) {
    }

    default boolean isPanelManaged(Instance instance) {
        String type = backendType(instance);
        return "PTERO".equalsIgnoreCase(type) || "CALAGOPUS".equalsIgnoreCase(type) || "CRAFTY".equalsIgnoreCase(type);
    }

    default boolean supports(Instance instance, Capability capability) {
        return availability(instance, capability).available();
    }

    default String unavailableReason(Instance instance, Capability capability) {
        Availability state = availability(instance, capability);
        return state.available() ? "" : state.reason();
    }

    default String serverId(Object server) {
        if (server instanceof Instance value) return serverId(value);
        if (server instanceof ServerModels.ClientServerView value) return serverId(value);
        return "";
    }

    default String serverName(Object server) {
        if (server instanceof ServerModels.ClientServerView value) {
            return value.name == null ? "" : value.name;
        }
        Instance value = instance(server);
        return value == null || value.getName() == null ? "" : value.getName();
    }

    default void logOutput(Object server, int lineNumber, String line) {
        if (server instanceof ServerModels.ClientServerView) {
            ServerUiCapabilityProvider.super.logOutput(server, lineNumber, line);
            return;
        }
        Instance value = instance(server);
        if (value != null) value.onLogOutput(lineNumber, line);
    }

    default Object playerDataApi(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.playerDataApi(server);
        }
        Instance value = instance(server);
        if (value == null) return null;
        try {
            return RebaseApiFactory.get(value);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    default String serverDataRoot(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.serverDataRoot(server);
        }
        Instance value = instance(server);
        return value == null || value.getPath() == null ? "" : value.getPath().replace('\\', '/');
    }

    default boolean serverRunning(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.serverRunning(server);
        }
        Instance value = instance(server);
        return value != null && value.getState() == InstanceState.RUNNING;
    }

    @Override
    default boolean serverStopped(Object server) {
        Instance value = instance(server);
        return value != null && (value.getState() == InstanceState.STOPPED || value.getState() == InstanceState.CRASHED
                || value.getState() == InstanceState.SAVED);
    }

    default Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(Object server, String directory) {
        if (server instanceof ServerModels.ClientServerView value) return listFiles(value, directory);
        return listFiles(instance(server), directory);
    }

    default Async<String> readFile(Object server, String path) {
        if (server instanceof ServerModels.ClientServerView value) return readFile(value, path);
        return readFile(instance(server), path);
    }

    default Async<Void> writeFile(Object server, String path, String content) {
        if (server instanceof ServerModels.ClientServerView value) return writeFile(value, path, content);
        return writeFile(instance(server), path, content);
    }

    @Override
    default DeveloperCapabilityProvider developer(Object server) {
        if (server instanceof ServerModels.ClientServerView value) return developer(value);
        return developer(instance(server));
    }

    default Async<Void> sendCommand(Object server, String command) {
        if (server instanceof ServerModels.ClientServerView value) return sendCommand(value, command);
        return sendCommand(instance(server), command);
    }

    default Async<String> startServer(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("Server Start Is Unavailable"));
        }
        return startServer(instance(server));
    }

    default Async<Void> stopServer(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("Server Stop Is Unavailable"));
        }
        return stopServer(instance(server));
    }

    default Async<Void> killServer(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("Server Kill Is Unavailable"));
        }
        return killServer(instance(server));
    }

    default Async<Void> setPower(Object server, String signal) {
        if (server instanceof ServerModels.ClientServerView value) return setPower(value, signal);
        return setPower(instance(server), signal);
    }

    default Async<ServerModels.ServerStatus> status(Object server) {
        if (server instanceof ServerModels.ClientServerView value) return status(value);
        return status(instance(server));
    }

    default Async<ServerHealth> health(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("Server Health Is Unavailable"));
        }
        return health(instance(server));
    }

    default Async<ServerModels.WebsocketData> consoleSession(Object server) {
        if (server instanceof ServerModels.ClientServerView value) return consoleSession(value);
        return consoleSession(instance(server));
    }

    default Async<ServerModels.ServerStats> stats(Object server) {
        if (server instanceof ServerModels.ClientServerView value) return stats(value);
        return stats(instance(server));
    }

    default Async<ServerModels.ReSyncConfig> reSyncConfig(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("ReSync Is Unavailable"));
        }
        return reSyncConfig(instance(server));
    }

    default Async<String> reSyncApiKey(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("ReSync Is Unavailable"));
        }
        return reSyncApiKey(instance(server));
    }

    default Async<String> reSyncVersion(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("ReSync Is Unavailable"));
        }
        return reSyncVersion(instance(server));
    }

    default Async<ServerModels.ReSyncProvisionResult> provisionReSync(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("ReSync Provisioning Is Unavailable"));
        }
        return provisionReSync(instance(server));
    }

    default Async<ServerModels.ReSyncProvisionResult> updateReSync(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("ReSync Provisioning Is Unavailable"));
        }
        return updateReSync(instance(server));
    }

    default String backendType(Object server) {
        if (server instanceof ServerModels.ClientServerView value) {
            return value.backendType == null || value.backendType.isBlank() ? "LOCAL" : value.backendType;
        }
        return backendType(instance(server));
    }

    @Override
    default Async<List<RemotelyServerApi.Player>> players(Object server) {
        if (server instanceof ServerModels.ClientServerView value) return players(value);
        return players(instance(server));
    }

    @Override
    default Async<Void> playerAction(Object server, RemotelyServerApi.PlayerAction action) {
        if (server instanceof ServerModels.ClientServerView value) return playerAction(value, action);
        return playerAction(instance(server), action);
    }

    @Override
    default Async<PlayerDossier> playerDetails(Object server, UUID playerId) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.playerDetails(server, playerId);
        }
        return playerDetails(instance(server), playerId);
    }

    @Override
    default Async<List<PlayerSession>> playerSessions(Object server, UUID playerId) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.playerSessions(server, playerId);
        }
        return playerSessions(instance(server), playerId);
    }

    default Async<PlayerData> playerData(Object server, UUID playerId) {
        if (server instanceof ServerModels.ClientServerView) {
            return Async.failed(new UnsupportedOperationException("Player Details Are Unavailable"));
        }
        return playerData(instance(server), playerId);
    }

    @Override
    default Async<PlayerOperationResult> playerOperation(Object server, PlayerOperation operation) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.playerOperation(server, operation);
        }
        return playerOperation(instance(server), operation);
    }

    @Override
    default List<IPlayerSource> supplementalPlayerSources(Object server, TerminalWidget terminal) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.supplementalPlayerSources(server, terminal);
        }
        return supplementalPlayerSources(instance(server), terminal);
    }

    @Override
    default List<IActionExecutor> supplementalPlayerActionExecutors(Object server, TerminalWidget terminal) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.supplementalPlayerActionExecutors(server, terminal);
        }
        return supplementalPlayerActionExecutors(instance(server), terminal);
    }

    @Override
    default Optional<ServerUiCapabilityProvider.HistorySources> playerHistory(Object server, Object api, TerminalWidget terminal,
                                                                               Function<String, UUID> uuidResolver) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.playerHistory(server, api, terminal, uuidResolver);
        }
        return playerHistory(instance(server), api instanceof RebaseAPI value ? value : null, terminal, uuidResolver);
    }

    @Override
    default List<IPlayerSource> standardPlayerSources(Object server, Object api, TerminalWidget terminal,
                                                       IPlayerHistoryCollector historyCollector) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.standardPlayerSources(server, api, terminal, historyCollector);
        }
        return standardPlayerSources(instance(server), api instanceof RebaseAPI value ? value : null, terminal, historyCollector);
    }

    @Override
    default List<PlayerDataSource> playerDataSources(Object server, Object api) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.playerDataSources(server, api);
        }
        return playerDataSources(instance(server), api instanceof RebaseAPI value ? value : null);
    }

    @Override
    default Async<String> readPlayerActions(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.readPlayerActions(server);
        }
        return readPlayerActions(instance(server));
    }

    @Override
    default Optional<ServerUiCapabilityProvider.DataStream> dataStream(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return ServerUiCapabilityProvider.super.dataStream(server);
        }
        return dataStream(instance(server));
    }

    @Override
    default Availability availability(Object server, Capability capability) {
        if (server instanceof ServerModels.ClientServerView value) return availability(value, capability);
        return availability(instance(server), capability);
    }

    default CompletableFuture<ResourceUsage> resourceUsage(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("Resource Usage Is Unavailable"));
        }
        return resourceUsage(instance(server));
    }

    default Optional<GlyphPreviewAccess> glyphPreview(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return Optional.empty();
        }
        return glyphPreview(instance(server));
    }

    default boolean isPanelManaged(Object server) {
        if (server instanceof ServerModels.ClientServerView) {
            return false;
        }
        return isPanelManaged(instance(server));
    }

    default String unavailableReason(Object server, Capability capability) {
        if (server instanceof ServerModels.ClientServerView value) return unavailableReason(value, capability);
        return unavailableReason(instance(server), capability);
    }

    private static Instance instance(Object server) {
        return server instanceof Instance value ? value : null;
    }

    static DesktopServerUiCapabilities desktop() {
        return DefaultDesktopServerUiCapabilities.INSTANCE;
    }

    static DesktopServerUiCapabilities desktop(Instance instance) {
        return new BoundDesktopServerUiCapabilities(instance);
    }

    static DesktopServerUiCapabilities unavailableDesktop() {
        return UnavailableDesktopServerUiCapabilities.INSTANCE;
    }

    final class UnavailableDesktopServerUiCapabilities implements DesktopServerUiCapabilities {
        private static final UnavailableDesktopServerUiCapabilities INSTANCE = new UnavailableDesktopServerUiCapabilities();

        private UnavailableDesktopServerUiCapabilities() {
        }

        @Override
        public Availability availability(Instance instance, Capability capability) {
            if (instance == null) {
                return Availability.missing("No Server Is Selected");
            }
            return Availability.missing("Server Capability Is Unavailable");
        }
    }

    final class DefaultDesktopServerUiCapabilities implements DesktopServerUiCapabilities {
        private static final DefaultDesktopServerUiCapabilities INSTANCE = new DefaultDesktopServerUiCapabilities();

        private DefaultDesktopServerUiCapabilities() {
        }

        private FileSystemProvider fileSystem(ServerBackend backend) {
            if (backend.getFileSystem() == null) {
                throw new UnsupportedOperationException("Server Files Are Unavailable");
            }
            return backend.getFileSystem();
        }

        private static <T> Async<T> backendRequest(Instance instance, Function<ServerBackend, Async<T>> request) {
            try {
                ServerBackend backend = instance == null ? null : instance.getBackend();
                return backend == null ? Async.failed(new IllegalStateException("Server Is Connecting")) : request.apply(backend);
            } catch (RuntimeException failure) { return Async.failed(failure); }
        }

        private static <T> Async<T> executionRequest(Instance instance, Function<ServerBackend, Async<T>> request) {
            if (!DesktopServerHost.isSshInstance(instance)) return backendRequest(instance, request);
            try {
                ServerBackend backend = DesktopServerHost.connectedSshBackend(instance);
                if (backend != null) return request.apply(backend);
                RemotelyClient client = RemotelyClient.INSTANCE;
                if (client != null && client.getHost().serverScreenHost(client) instanceof DesktopServerHost host) {
                    return host.readySshServer(instance).thenCompose(request);
                }
                return Async.failed(new IllegalStateException("Connect This Server To Its Controller First"));
            } catch (RuntimeException failure) { return Async.failed(failure); }
        }

        @Override
        public DeveloperCapabilityProvider developer(Instance instance) {
            return new JvmDeveloperCapabilityProvider(instance);
        }

        @Override
        public Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(Instance instance, String directory) {
            return backendRequest(instance, backend -> JvmAsyncBridge.fromFuture(fileSystem(backend).ls(localPath(instance, directory)).thenApply(entries -> entries.stream().map(entry -> {
                ServerModels.PteroFileObjectAttributes result = new ServerModels.PteroFileObjectAttributes();
                result.name = entry.displayName;
                result.isFile = !entry.isDirectory;
                if (result.isFile) {
                    String exact = entry.metadata == null ? null : entry.metadata.get("sizeBytes");
                    if (exact == null || exact.isBlank()) exact = entry.size;
                    try {
                        result.size = exact == null ? null : Long.parseLong(exact);
                    } catch (NumberFormatException ignored) {
                        result.size = null;
                    }
                    if (entry.metadata != null) {
                        result.sha1 = entry.metadata.get("sha1");
                        String modified = entry.metadata.get("modifiedEpoch");
                        if (modified != null) try {
                            result.modifiedAt = Instant.ofEpochMilli(Long.parseLong(modified)).toString();
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                return result;
            }).toList())));
        }

        @Override
        public Async<String> readFile(Instance instance, String path) {
            return backendRequest(instance, backend -> JvmAsyncBridge.fromFuture(fileSystem(backend).read(localPath(instance, path))));
        }

        @Override
        public Async<ServerModels.ServerStatus> status(Instance instance) {
            if (instance == null) {
                return Async.failed(new UnsupportedOperationException("Server Status Is Unavailable"));
            }
            ServerModels.ServerStatus status = new ServerModels.ServerStatus();
            status.currentState = instance.getState() == null ? "UNKNOWN" : instance.getState().name();
            status.installing = instance.getState() == InstanceState.INSTALLING;
            return Async.completed(status);
        }

        @Override
        public Async<ServerModels.ServerStats> stats(Instance instance) {
            return JvmAsyncBridge.fromFuture(resourceUsage(instance).thenApply(usage -> {
                ServerModels.ServerStats stats = new ServerModels.ServerStats();
                stats.currentState = instance == null || instance.getState() == null ? "UNKNOWN" : instance.getState().name();
                if (usage == null) return stats;
                stats.resources = new ServerModels.ServerResources();
                stats.resources.memoryBytes = usage.memoryBytes();
                stats.resources.cpuAbsolute = usage.cpuPercent();
                stats.resources.uptime = usage.uptimeMs();
                stats.resources.limits = new ServerModels.Limits();
                stats.resources.limits.memory = memoryLimitMegabytes(usage.memoryLimitBytes());
                return stats;
            }));
        }

        @Override
        public Async<ServerModels.ReSyncConfig> reSyncConfig(Instance instance) {
            return reSyncApi(instance, "ReSync Configuration Is Unavailable", RemotelyServerApi::getReSyncConfig);
        }

        @Override
        public Async<String> reSyncApiKey(Instance instance) {
            return reSyncApi(instance, "ReSync Api Key Is Unavailable", RemotelyServerApi::getReSyncApiKey);
        }

        @Override
        public Async<String> reSyncVersion(Instance instance) {
            return reSyncApi(instance, "ReSync Version Is Unavailable", RemotelyServerApi::getReSyncVersion);
        }

        @Override
        public Async<ServerModels.ReSyncProvisionResult> provisionReSync(Instance instance) {
            return reSyncApi(instance, "ReSync Provisioning Is Unavailable", RemotelyServerApi::provisionReSync);
        }

        @Override
        public Async<ServerModels.ReSyncProvisionResult> updateReSync(Instance instance) {
            return reSyncApi(instance, "ReSync Update Is Unavailable", RemotelyServerApi::updateReSync);
        }

        @Override
        public Async<Void> writeFile(Instance instance, String path, String content) {
            return backendRequest(instance, backend -> JvmAsyncBridge.fromFuture(fileSystem(backend).write(localPath(instance, path), content)));
        }

        @Override
        public Async<Void> sendCommand(Instance instance, String command) {
            return executionRequest(instance, backend -> JvmAsyncBridge.fromFuture(backend.getExecution().sendCommand(command)));
        }

        @Override
        public Async<String> startServer(Instance instance) {
            return executionRequest(instance, backend -> JvmAsyncBridge.fromFuture(backend.getExecution().startServer()));
        }

        @Override
        public Async<Void> stopServer(Instance instance) {
            return executionRequest(instance, backend -> JvmAsyncBridge.fromFuture(backend.getExecution().stopServer()));
        }

        @Override
        public Async<Void> killServer(Instance instance) {
            return executionRequest(instance, backend -> JvmAsyncBridge.fromFuture(backend.getExecution().killServer()));
        }

        @Override
        public Async<List<RemotelyServerApi.Player>> players(Instance instance) {
            return backendRequest(instance, backend -> {
                PlayerManagementFeature players = backend.getFeature(PlayerManagementFeature.class)
                        .orElseThrow(() -> new UnsupportedOperationException("Player Management Is Unavailable"));
                if (!players.supportsOnlinePlayers()) return Async.failed(new UnsupportedOperationException("Online Player List Is Unavailable"));
                return JvmAsyncBridge.fromFuture(players.getOnlinePlayers().thenApply(values -> values.stream()
                        .map(player -> new RemotelyServerApi.Player(player.uuid(), player.name(), true, false, -1, ""))
                        .toList()));
            });
        }

        @Override
        public Async<Void> playerAction(Instance instance, RemotelyServerApi.PlayerAction action) {
            if (action == null || action.playerId() == null) return Async.failed(new IllegalArgumentException("Player Is Unavailable"));
            if ("unban".equals(action.action()) && action.flag()) {
                if (action.argument() == null || !action.argument().matches("[0-9a-fA-F:.]+")) return Async.failed(new IllegalArgumentException("Player IP Is Invalid"));
                return sendCommand(instance, "pardon-ip " + action.argument());
            }
            if ("whitelist".equals(action.action()) || "unwhitelist".equals(action.action())) {
                if (action.playerName() == null || !action.playerName().matches("[A-Za-z0-9_]{1,16}")) {
                    return Async.failed(new IllegalArgumentException("Player Name Is Invalid"));
                }
                return sendCommand(instance, "whitelist " + ("whitelist".equals(action.action()) ? "add " : "remove ") + action.playerName());
            }
            return backendRequest(instance, backend -> {
                PlayerManagementFeature players = backend.getFeature(PlayerManagementFeature.class)
                        .orElseThrow(() -> new UnsupportedOperationException("Player Management Is Unavailable"));
                return switch (action.action().toLowerCase(Locale.ROOT)) {
                    case "kick" -> JvmAsyncBridge.fromFuture(players.kick(action.playerId(), action.argument()));
                    case "ban" -> JvmAsyncBridge.fromFuture(players.ban(action.playerId(), action.argument(), action.flag()));
                    case "unban" -> JvmAsyncBridge.fromFuture(players.unban(action.playerId()));
                    case "op" -> JvmAsyncBridge.fromFuture(players.setOp(action.playerId(), true));
                    case "deop" -> JvmAsyncBridge.fromFuture(players.setOp(action.playerId(), false));
                    default -> Async.failed(new UnsupportedOperationException("Unknown Player Action: " + action.action()));
                };
            });
        }

        @Override
        public Async<ServerHealth> health(Instance instance) {
            return backendRequest(instance, backend -> JvmAsyncBridge.fromFuture(backend.getFeature(ServerHealthFeature.class)
                    .orElseThrow(() -> new UnsupportedOperationException("Server Health Is Unavailable")).checkHealth()));
        }

        @Override
        public Optional<GlyphPreviewAccess> glyphPreview(Instance instance) {
            if (instance == null || instance.getPath() == null) return Optional.empty();
            ServerBackend backend = instance.getBackend();
            if (backend == null || backend.getFileSystem() == null) return Optional.empty();
            return Optional.of(new DesktopGlyphPreviewAccess(instance, fileSystem(backend), Path.of(instance.getPath())));
        }

        @Override
        public Async<Void> setPower(Instance instance, String signal) {
            String normalized = signal == null ? "" : signal.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "start" -> startServer(instance).thenApply(ignored -> null);
                case "stop" -> stopServer(instance);
                case "kill" -> killServer(instance);
                case "restart" -> executionRequest(instance, backend -> JvmAsyncBridge.fromFuture(backend.getExecution().restartServer()));
                default -> Async.failed(new IllegalArgumentException("Unknown server power signal: " + signal));
            };
        }

        @Override
        public String backendType(Instance instance) {
            if (instance == null) return "LOCAL";
            ServerBackend backend = instance.getBackend();
            if (backend == null || backend.getFileSystem() == null) return DesktopServerUiCapabilities.super.backendType(instance);
            String metadata = fileSystem(backend).getMetadata("type");
            return metadata == null || metadata.isBlank() ? DesktopServerUiCapabilities.super.backendType(instance) : metadata;
        }

        @Override
        public List<IPlayerSource> supplementalPlayerSources(Instance instance, TerminalWidget terminal) {
            return List.of();
        }

        @Override
        public Optional<ServerUiCapabilityProvider.HistorySources> playerHistory(Instance instance, RebaseAPI api, TerminalWidget terminal,
                                                                                 Function<String, UUID> uuidResolver) {
            if (instance == null || instance.getPath() == null) return Optional.empty();
            StandardPlayerHistoryProvider history = new StandardPlayerHistoryProvider(instance, api, terminal, Path.of(instance.getPath()), uuidResolver);
            return Optional.of(new ServerUiCapabilityProvider.HistorySources(history, null));
        }

        @Override
        public List<IPlayerSource> standardPlayerSources(Instance instance, RebaseAPI api, TerminalWidget terminal,
                                                          IPlayerHistoryCollector historyCollector) {
            if (instance == null) {
                return List.of();
            }
            List<IPlayerSource> sources = new ArrayList<>();
            sources.add(new ContentPlayerSourceAdapter(new StandardFileSource(instance, api)));
            return List.copyOf(sources);
        }

        @Override
        public List<PlayerDataSource> playerDataSources(Instance instance, RebaseAPI api) {
            if (instance == null) return List.of();
            ServerBackend backend = instance.getBackend();
            if (backend != null && backend.getFeature(PlayerManagementFeature.class).filter(PlayerManagementFeature::resident).isPresent()) return List.of();
            BackendConfig config = instance.getBackendConfig();
            int priority = config != null && "RESTUDIO".equalsIgnoreCase(config.type) ? 10 : 40;
            return List.of(new WorldPlayerDataSource(instance, api, priority));
        }

        @Override
        public Optional<ServerUiCapabilityProvider.DataStream> dataStream(Instance instance) {
            if (instance == null) return Optional.empty();
            ServerBackend backend = instance.getBackend();
            if (backend == null) return Optional.empty();
            String stamp;
            String root;
            synchronized (instance) {
                if (instance.currentBackend() != backend) return Optional.empty();
                stamp = instance.backendStamp();
                root = instance.getPath();
            }
            return backend.getFeature(DataStreamFeature.class).map(feature -> new ServerUiCapabilityProvider.DataStream() {
                private final Async<Void> lifetime = Async.pending();
                private final Runnable changed = () -> { if (!current()) stopStream(); };
                private boolean opened;
                private volatile boolean stopped;
                private volatile boolean settled;

                @Override
                public String root() { return root; }

                @Override
                public boolean current() {
                    synchronized (instance) {
                        return instance.currentBackend() == backend && stamp.equals(instance.backendStamp()) && Objects.equals(root, instance.getPath());
                    }
                }

                @Override
                public synchronized Async<Void> streamData(String logPath, List<String> preLoadFiles, BiConsumer<Integer, String> onLine) {
                    if (opened) return Async.failed(new IllegalStateException("Server Data Source Is Already Open"));
                    opened = true;
                    if (!current()) return Async.failed(new IllegalStateException("Server Data Source Changed"));
                    instance.addBackendListener(changed);
                    try {
                        feature.streamData(logPath, preLoadFiles, (number, text) -> {
                            if (stopped || settled || !current()) return;
                            onLine.accept(number, text);
                        }).whenComplete((ignored, failure) -> {
                            synchronized (this) { settled = true; }
                            instance.removeBackendListener(changed);
                            if (!current()) lifetime.fail(new IllegalStateException("Server Data Source Changed"));
                            else if (failure != null) lifetime.fail(failure);
                            else lifetime.complete(null);
                        });
                        if (!current()) stopStream();
                    } catch (RuntimeException failure) {
                        settled = true;
                        instance.removeBackendListener(changed);
                        lifetime.fail(failure);
                    }
                    return lifetime;
                }

                @Override
                public synchronized void stopStream() {
                    if (!opened || stopped || settled) return;
                    stopped = true;
                    feature.stopStream();
                }
            });
        }

        @Override
        public Async<String> readPlayerActions(Instance instance) {
            if (instance == null || instance.getPath() == null) return Async.completed(null);
            return JvmAsyncBridge.fromFuture(RebaseApiFactory.get(instance).readFile(Path.of(instance.getPath(), "Remotely", "player-actions.json")));
        }

        @Override
        public Availability availability(Instance instance, Capability capability) {
            if (instance == null) {
                return Availability.missing("No Server Is Selected");
            }
            if (capability == null) {
                return Availability.missing("Capability Is Unknown");
            }
            ServerBackend backend = instance.getBackend();
            if (backend == null) return Availability.loading("Connecting To Server");
            if (capability == Capability.LOCAL_LIFECYCLE) {
                return isLocal(instance)
                        ? Availability.supported()
                        : Availability.missing("Local Lifecycle Is Unavailable For This Server");
            }
            return switch (capability) {
                case FILES -> backend.capability(CapabilityIds.FILES).available()
                        ? Availability.supported()
                        : Availability.missing(backend.capability(CapabilityIds.FILES).detail());
                case CONSOLE -> Availability.supported();
                case PLAYERS -> backend.getFeature(PlayerManagementFeature.class).isPresent()
                        ? Availability.supported()
                        : Availability.missing("Player Management Is Unavailable");
                case HEALTH -> backend.getFeature(ServerHealthFeature.class).isPresent()
                        ? Availability.supported()
                        : Availability.missing("Server Health Is Unavailable");
                case RESOURCES -> backend.getFeature(ResourceUsageFeature.class).isPresent()
                        ? Availability.supported()
                        : Availability.missing("Resource Usage Is Unavailable");
                case TERMINAL -> {
                    TerminalFeature terminal = backend.getFeature(TerminalFeature.class).orElse(null);
                    if (terminal == null) yield Availability.missing("Terminal Attach Is Unavailable");
                    CapabilityDescriptor descriptor = terminal.capability(CapabilityIds.TERMINAL);
                    yield descriptor.available() ? Availability.supported() : Availability.missing(descriptor.detail());
                }
                case LOCAL_LIFECYCLE -> Availability.supported();
                case RESYNC -> Availability.supported();
            };
        }

        private boolean isLocal(Instance instance) {
            String type = backendType(instance);
            return type == null || "LOCAL".equalsIgnoreCase(type.trim().toUpperCase(Locale.ROOT));
        }

        private static Path localPath(Instance instance, String path) {
            if (instance == null || instance.getPath() == null || instance.getPath().isBlank()) {
                throw new UnsupportedOperationException("Server Path Is Unavailable");
            }
            Path root = Path.of(instance.getPath()).toAbsolutePath().normalize();
            String value = path == null || path.isBlank() || "/".equals(path) ? "" : path;
            Path requested = Path.of(value);
            Path resolved = requested.isAbsolute() && requested.normalize().startsWith(root)
                    ? requested.normalize()
                    : root.resolve(value.replaceFirst("^[\\\\/]+", "")).normalize();
            if (!resolved.startsWith(root)) {
                throw new IllegalArgumentException("Path Is Outside Server Directory");
            }
            return resolved;
        }

        private static <T> Async<T> reSyncApi(Instance instance, String unavailableMessage,
                                               BiFunction<RemotelyServerApi, String, Async<T>> request) {
            RemotelyClient client = RemotelyClient.INSTANCE;
            String serverId = instance == null ? "" : DesktopServerUiCapabilities.desktop().serverId(instance);
            RemotelyServerApi api = client == null ? null : client.getApiClient();
            if (api == null || serverId.isBlank()) {
                return Async.failed(new UnsupportedOperationException(unavailableMessage));
            }
            return request.apply(api, serverId);
        }

        private static final class ContentPlayerSourceAdapter implements ServerUiCapabilityProvider.ContentPlayerSource {
            private final StandardFileSource delegate;

            private ContentPlayerSourceAdapter(StandardFileSource delegate) {
                this.delegate = delegate;
            }

            @Override
            public void init(PlayerService context) {
                delegate.init(context);
            }

            @Override
            public void enable() {
                delegate.enable();
            }

            @Override
            public void disable() {
                delegate.disable();
            }

            @Override
            public int getPriority() {
                return delegate.getPriority();
            }

            @Override
            public void refresh() {
                delegate.refresh();
            }

            @Override
            public void updateFromContent(String fileName, String content) {
                delegate.updateFromContent(fileName, content);
            }

            @Override
            public void onContent(BiConsumer<String, String> listener) {
                delegate.onContent(listener);
            }
        }
    }

    final class BoundDesktopServerUiCapabilities implements DesktopServerUiCapabilities {
        private final Instance instance;

        @Override
        public boolean sameOwner(ServerUiCapabilityProvider other) {
            return other instanceof BoundDesktopServerUiCapabilities bound && instance == bound.instance;
        }

        @Override
        public ServerUiCapabilityProvider owner(Object server) {
            return server == instance ? DesktopServerUiCapabilities.desktop() : this;
        }

        @Override
        public ObservationKey observationKey(Object server) {
            return DesktopServerUiCapabilities.desktop().observationKey(instance);
        }

        @Override public Async<PlayerRead.Result> playerRead(Object server, PlayerRead.Request request) { return DesktopServerUiCapabilities.desktop().playerRead(instance, request); }
        @Override public Async<PlayerDetails.Result> playerDetails(Object server, PlayerDetails.Request request) { return DesktopServerUiCapabilities.desktop().playerDetails(instance, request); }
        @Override public Async<PlayerEquipment.Snapshot> playerEquipment(Object server, PlayerEquipment.Query query) { return DesktopServerUiCapabilities.desktop().playerEquipment(instance, query); }
        @Override public Async<PlayerStatistics.Snapshot> playerStatistics(Object server, PlayerStatistics.Query query) { return DesktopServerUiCapabilities.desktop().playerStatistics(instance, query); }
        @Override public Async<PlayerSnapshot> playerSnapshot(Object server) { return DesktopServerUiCapabilities.desktop().playerSnapshot(instance); }
        @Override public int playerFallbackPollMillis(Object server) { return DesktopServerUiCapabilities.desktop().playerFallbackPollMillis(instance); }
        @Override public boolean residentPlayers(Object server) { return DesktopServerUiCapabilities.desktop().residentPlayers(instance); }
        @Override public boolean playerIpPoliciesAvailable(Object server) { return DesktopServerUiCapabilities.desktop().playerIpPoliciesAvailable(instance); }
        @Override public Async<PlayerPolicies.Snapshot> playerPolicies(Object server, PlayerPolicies.Query query) { return DesktopServerUiCapabilities.desktop().playerPolicies(instance, query); }
        @Override public Async<PlayerPolicies.IpSnapshot> playerIpPolicies(Object server, PlayerPolicies.Query query) { return DesktopServerUiCapabilities.desktop().playerIpPolicies(instance, query); }
        @Override public Async<PlayerHistory> playerHistory(Object server, PlayerHistory.Query query) { return DesktopServerUiCapabilities.desktop().playerHistory(instance, query); }
        @Override public Async<PlayerActionResult> playerCommand(Object server, PlayerCommand command) { return DesktopServerUiCapabilities.desktop().playerCommand(instance, command); }


        @Override
        public boolean serverRunning(Object server) {
            return DesktopServerUiCapabilities.desktop().serverRunning(instance);
        }

        @Override
        public boolean serverStopped(Object server) {
            return DesktopServerUiCapabilities.desktop().serverStopped(instance);
        }

        @Override
        public Availability playerFilesAvailability(Object server) {
            return DesktopServerUiCapabilities.desktop().availability(instance, Capability.FILES);
        }

        private BoundDesktopServerUiCapabilities(Instance instance) {
            this.instance = instance;
        }

        @Override
        public String serverId(ServerModels.ClientServerView server) {
            return instance == null ? DesktopServerUiCapabilities.super.serverId(server) : DesktopServerUiCapabilities.desktop().serverId(instance);
        }

        @Override
        public Async<List<ServerModels.PteroFileObjectAttributes>> listFiles(ServerModels.ClientServerView server, String directory) {
            return DesktopServerUiCapabilities.desktop().listFiles(instance, directory);
        }

        @Override
        public Async<String> readFile(ServerModels.ClientServerView server, String path) {
            return DesktopServerUiCapabilities.desktop().readFile(instance, path);
        }

        @Override
        public Async<Void> writeFile(ServerModels.ClientServerView server, String path, String content) {
            return DesktopServerUiCapabilities.desktop().writeFile(instance, path, content);
        }

        @Override
        public Async<Void> deleteFiles(ServerModels.ClientServerView server, String root, List<String> files) {
            if (instance == null || instance.getBackend() == null || instance.getBackend().getFileSystem() == null) {
                return Async.failed(new UnsupportedOperationException("File Deletion Is Unavailable"));
            }
            List<Path> paths = files == null ? List.of() : files.stream().map(file -> DefaultDesktopServerUiCapabilities.localPath(instance, file)).toList();
            return JvmAsyncBridge.fromFuture(instance.getBackend().getFileSystem().deleteToTrash(paths));
        }

        @Override
        public Async<Void> renameFiles(ServerModels.ClientServerView server, String root, List<ServerModels.PteroFileRenameItem> files) {
            if (instance == null || instance.getBackend() == null || instance.getBackend().getFileSystem() == null || files == null || files.isEmpty()) {
                return Async.failed(new UnsupportedOperationException("File Rename Is Unavailable"));
            }
            List<Async<Void>> operations = files.stream().map(file -> instance.getBackend().getFileSystem().rename(DefaultDesktopServerUiCapabilities.localPath(instance, file.from), DefaultDesktopServerUiCapabilities.localPath(instance, file.to)))
                    .map(JvmAsyncBridge::fromFuture).toList();
            return Async.allOf(operations.toArray(Async[]::new));
        }

        @Override
        public Async<Void> createFolder(ServerModels.ClientServerView server, String root, String name) {
            if (instance == null || instance.getBackend() == null || instance.getBackend().getFileSystem() == null) {
                return Async.failed(new UnsupportedOperationException("Folder Creation Is Unavailable"));
            }
            return JvmAsyncBridge.fromFuture(instance.getBackend().getFileSystem().createDirectory(DefaultDesktopServerUiCapabilities.localPath(instance, (root == null ? "" : root) + "/" + name)));
        }

        @Override
        public DeveloperCapabilityProvider developer(ServerModels.ClientServerView server) {
            return DesktopServerUiCapabilities.desktop().developer(instance);
        }

        @Override
        public Async<Void> sendCommand(ServerModels.ClientServerView server, String command) {
            return DesktopServerUiCapabilities.desktop().sendCommand(instance, command);
        }

        @Override
        public Async<Void> setPower(ServerModels.ClientServerView server, String signal) {
            return DesktopServerUiCapabilities.desktop().setPower(instance, signal);
        }

        @Override
        public Async<ServerModels.ServerStatus> status(ServerModels.ClientServerView server) {
            ServerModels.ServerStatus result = new ServerModels.ServerStatus();
            result.currentState = instance == null || instance.getState() == null ? "Unknown" : instance.getState().name();
            return Async.completed(result);
        }

        @Override
        public Async<ServerModels.ServerStats> stats(ServerModels.ClientServerView server) {
            return JvmAsyncBridge.fromFuture(DesktopServerUiCapabilities.desktop().resourceUsage(instance).thenApply(usage -> {
                if (usage == null) {
                    return null;
                }
                ServerModels.ServerStats result = new ServerModels.ServerStats();
                result.currentState = instance == null || instance.getState() == null ? "Unknown" : instance.getState().name();
                result.resources = new ServerModels.ServerResources();
                result.resources.memoryBytes = usage.memoryBytes();
                result.resources.cpuAbsolute = usage.cpuPercent();
                result.resources.uptime = usage.uptimeMs();
                result.resources.limits = new ServerModels.Limits();
                result.resources.limits.memory = memoryLimitMegabytes(usage.memoryLimitBytes());
                return result;
            }));
        }

        @Override
        public Async<ServerModels.WebsocketData> consoleSession(ServerModels.ClientServerView server) {
            return Async.failed(new UnsupportedOperationException("Local Terminal Uses The Embedded Console"));
        }

        @Override
        public Async<List<RemotelyServerApi.Player>> players(ServerModels.ClientServerView server) {
            return DesktopServerUiCapabilities.desktop().players(instance);
        }

        @Override
        public Async<Void> playerAction(ServerModels.ClientServerView server, RemotelyServerApi.PlayerAction action) {
            return DesktopServerUiCapabilities.desktop().playerAction(instance, action);
        }

        @Override
        public List<IPlayerSource> supplementalPlayerSources(Instance ignored, TerminalWidget terminal) {
            return DesktopServerUiCapabilities.desktop().supplementalPlayerSources(instance, terminal);
        }

        @Override
        public List<IActionExecutor> supplementalPlayerActionExecutors(Instance ignored, TerminalWidget terminal) {
            return DesktopServerUiCapabilities.desktop().supplementalPlayerActionExecutors(instance, terminal);
        }

        @Override
        public Optional<ServerUiCapabilityProvider.HistorySources> playerHistory(Instance ignored, RebaseAPI api,
                                                                                 TerminalWidget terminal, Function<String, UUID> uuidResolver) {
            return DesktopServerUiCapabilities.desktop().playerHistory(instance, api, terminal, uuidResolver);
        }

        @Override
        public List<IPlayerSource> standardPlayerSources(Instance ignored, RebaseAPI api, TerminalWidget terminal,
                                                          IPlayerHistoryCollector historyCollector) {
            return DesktopServerUiCapabilities.desktop().standardPlayerSources(instance, api, terminal, historyCollector);
        }

        @Override
        public List<PlayerDataSource> playerDataSources(Instance ignored, RebaseAPI api) {
            return DesktopServerUiCapabilities.desktop().playerDataSources(instance, api);
        }

        @Override
        public Async<String> readPlayerActions(Instance ignored) {
            return DesktopServerUiCapabilities.desktop().readPlayerActions(instance);
        }

        @Override
        public Optional<ServerUiCapabilityProvider.DataStream> dataStream(Instance ignored) {
            return DesktopServerUiCapabilities.desktop().dataStream(instance);
        }

        @Override
        public Availability availability(ServerModels.ClientServerView server, Capability capability) {
            return DesktopServerUiCapabilities.desktop().availability(instance, capability);
        }

        @Override
        public Availability availability(Instance ignored, Capability capability) {
            return DesktopServerUiCapabilities.desktop().availability(instance, capability);
        }

    }

}
