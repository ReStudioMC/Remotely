package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.ServerCollaborationModels;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.settings.MinecraftPropertySettings;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.GuestConnection;
import restudio.rebase.collaboration.CollaborationGuestAccess;
import restudio.rebase.collaboration.CollaborationChannel;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Failure;
import com.google.gson.JsonElement;
import java.util.function.BiFunction;

import com.google.gson.JsonObject;
import java.time.Duration;
import restudio.rebase.collaboration.CollaborationControllerSession;
import restudio.rebase.collaboration.CollaborationControllerTransport;
import restudio.rebase.collaboration.CollaborationReceipts;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerClient;
import restudio.rebase.controller.ControllerCodec;
import restudio.rebase.controller.ControllerClients;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.backend.feature.ControllerUiAccess;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import java.util.ArrayList;
import restudio.rebase.controller.ControllerOperation;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import restudio.rebase.content.ContentClient;
import restudio.rebase.backend.player.ControllerPlayerClient;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.capability.WorldMapCapabilities;
import restudio.rebase.worldmap.ControllerWorldMapSource;
import restudio.rebase.worldmap.WorldMapCodecs;
import restudio.rebase.worldmap.WorldMapModels.CatalogRequest;
import restudio.rebase.worldmap.WorldMapModels.CatalogResponse;
import restudio.rebase.worldmap.WorldMapModels.SectionBatchRequest;
import restudio.rebase.worldmap.WorldSectionRange;
import restudio.rebase.worldmap.WorldMapModels.SectionRangeRequest;
import restudio.rebase.worldmap.WorldMapModels.SectionRangeResponse;
import restudio.rebase.worldmap.WorldMapModels.SurfaceBatchRequest;
import restudio.rebase.worldmap.WorldMapModels.SurfaceBatchResponse;
import restudio.rebase.backend.ServerConnectionInfo;
import restudio.rebase.backend.UncertainFileEffect;
import restudio.rebase.backup.ControllerBackupClient;
import restudio.rebase.schedule.ControllerScheduleClient;
import restudio.rebase.reproxy.ControllerProxyClient;
import restudio.rebase.settings.ControllerSettingsClient;
import restudio.rebase.settings.ControllerSettingsModels;
import restudio.rebase.settings.ControllerSettingsWire;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.content.ContentResourceContainerProvider;
import restudio.rebase.content.ContentModels;
import restudio.rebase.content.ContentService;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.ui.screens.resources.ResourceForwarding;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import com.google.gson.JsonArray;
import redxax.oxy.remotely.ui.settings.controllers.ControllerProxySettings;

import redxax.oxy.remotely.data.flow.FlowManager;
import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.collaboration.CollaborationAccess;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import redxax.oxy.remotely.ui.server.ServerDetailsTarget;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.player.PlayerRosterObservation;
import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.rewind.ControllerRewindClient;
import restudio.rebase.rewind.RewindFeatures;
import restudio.rebase.rewind.RewindOperations;
import redxax.oxy.remotely.RemotelyClient;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.JsonTreeParser;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

public final class CollaborationGuestTarget implements ServerDetailsTarget, AutoCloseable {
    private static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();
    private static final RemotePath ICON = RemotePath.of("/icon.png");
    private final CollaborationControllerSession controller;
    private final CollaborationControllerTransport controllerTransport;
    private final ControllerTransport contentTransport;
    private final CollaborationReceipts receipts;
    private final ContentClient content;
    private final ControllerPlayerClient players;
    private final ControllerBackupClient backups;
    private final ControllerScheduleClient schedules;
    private final ControllerProxyClient proxy;
    private final ControllerSettingsClient settings;
    private final CollaborationControllerSettings settingsBridge;
    private final RemoteServerConfigurationTarget configuration;
    private String metadataStamp;
    private Async<Void> metadataLoading;
    private Async<Void> appearanceLoading;
    private String appearanceMetadata;
    private String appearanceRevision;
    private Consumer<ServerExecutionRequests.Appearance> appearanceObserver = value -> {};
    private Consumer<String> nameObserver = value -> {};
    private volatile String settingsName;
    private long appearanceReadAt;
    private final String accountId;
    private volatile Server server;
    private final Authorization authorization;
    private final GuestConnection access;
    private final BiFunction<String, JsonElement, Async<JsonElement>> worldReader;
    private final BooleanSupplier admission;
    private final int maxMessageBytes;
    private final ServerModels.ClientServerView view = new SharedView();
    private final CollaborationGuestCapabilities capabilities;
    private final CollaborationFileSystem files;
    private final CollaborationTerminalProvider terminal;
    private final Set<Async<JsonObject>> pending = new LinkedHashSet<>();
    private volatile ServerScreenHost.ServerState state = ServerScreenHost.ServerState.UNKNOWN;
    private volatile boolean closed;
    private volatile AuthorityMatch authorityMatch;
    private volatile Observation observation;

    private record AuthorityMatch(Authorization authorization, boolean matches) { }
    private record Observation(CollaborationAccess.Stamp stamp, ServerUiCapabilityProvider.ObservationKey key) { }

    private CollaborationReSyncTransport reSync;
    private Async<Void> reSyncOpening;
    volatile CollaborationComposition.WorldPicker worldPicker;
    private volatile String reSyncServerId = "";
    private ContentResourceUi resourceUi;
    private ControllerOperations resourceOperations;
    private CollaborationBackups backupUi;
    private ControllerProxySettings proxyUi;
    private ControllerRewindClient rewind;
    private List<String> executionRoutes = List.of();

    private final class SharedView extends ServerModels.ClientServerView implements RewindFeatures.Target {
        @Override public RewindFeature rewindFeature() { return CollaborationGuestTarget.this.rewindFeature(); }
    }

    public synchronized RewindFeature rewindFeature() {
        if (!active() || !controllerAvailable() || !capabilities.action("rewind.read").available()) return RewindFeatures.unavailable();
        if (rewind == null) {
            RemotelyClient client = RemotelyClient.INSTANCE;
            if (client == null || !(client.getComposition().configManager() instanceof RewindOperations.Scope storage)) return RewindFeatures.unavailable();
            rewind = new ControllerRewindClient(controllerTransport, controller::workspace, operations(), binding -> storage.rewindOperations(
                    RewindOperations.storageKey("recollab:" + accountId, access.userId(), server.id() + ":" + binding.scope().serviceId() + ":" + binding.scope().workspaceId())));
        }
        return rewind;
    }

    public CollaborationGuestTarget(String accountId, Server server, Authorization authorization,
                                    Map<String, CapabilityDescriptor> hostActions, CollaborationGuestAccess access,
                                    int maxMessageBytes, BooleanSupplier active) {
        this(accountId, server, authorization, hostActions, access, maxMessageBytes, active, null);
    }

    public CollaborationGuestTarget(String accountId, Server server, Authorization authorization,
                                    Map<String, CapabilityDescriptor> hostActions, GuestConnection access,
                                    int maxMessageBytes, BooleanSupplier active, BiFunction<String, JsonElement, Async<JsonElement>> worldReader) {
        this(accountId, server, authorization, hostActions, access, maxMessageBytes, active, worldReader, null);
    }

    CollaborationGuestTarget(String accountId, Server server, Authorization authorization,
                             Map<String, CapabilityDescriptor> hostActions, GuestConnection access,
                             int maxMessageBytes, BooleanSupplier active, BiFunction<String, JsonElement, Async<JsonElement>> worldReader,
                             CollaborationFileSystem.DeviceDownloads deviceDownloads) {
        this.worldReader = worldReader;
        this.accountId = Objects.requireNonNull(accountId);
        if (accountId.isBlank()) throw new IllegalArgumentException("Account Is Required");
        this.server = Objects.requireNonNull(server);
        this.authorization = Objects.requireNonNull(authorization);
        if (!server.id().equals(authorization.serverId())) throw new IllegalArgumentException("Shared Server Does Not Match");
        this.access = Objects.requireNonNull(access);
        this.admission = Objects.requireNonNull(active);
        controller = new CollaborationControllerSession(access, CODECS);
        controllerTransport = new CollaborationControllerTransport(access, CODECS, controller::binding, controller::revision,
                ScreenManager.getInstance().getHostActionHandler().persistentStore("collaboration.receipts." + access.userId() + "." + server.id()));
        receipts = new CollaborationReceipts(access, CODECS);
        contentTransport = new ControllerTransport() {
            @Override public <T> Async<T> get(String path, Class<T> type) { return controllerTransport.get(path, type); }
            @SuppressWarnings("unchecked")
            @Override public <Q, T> Async<T> post(String path, Q request, Class<T> type) {
                Async<T> response = controllerTransport.post(path, request, type);
                if (type != ControllerOperation.class || !(request instanceof ControllerCall<?> call)) return response;
                return response.exceptionallyCompose(failure -> recoverContentOperation(call, failure).thenApply(operation -> (T) operation));
            }
        };
        content = new ContentClient(contentTransport);
        players = new ControllerPlayerClient(controllerTransport, () -> new ControllerPlayerClient.Lease(controller.binding(), controller.revision("players")));
        backups = new ControllerBackupClient(controllerTransport, controller::binding, () -> controller.revision("backups"));
        schedules = new ControllerScheduleClient(controllerTransport, controller::binding, () -> controller.revision("schedules"));
        proxy = new ControllerProxyClient(controllerTransport, () -> new ControllerProxyClient.Lease(controller.binding(), controller.revision("proxy")));
        if (maxMessageBytes < 1024 || maxMessageBytes > CollaborationWire.MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("Collaboration Message Limit Is Invalid");
        this.maxMessageBytes = maxMessageBytes;
        view.identifier = server.id();
        view.uuid = server.id();
        view.name = server.name();
        view.backendType = "COLLABORATION";
        view.nodeName = server.plugin() ? "RemotelyLink" : "ReCollab";
        view.environment = new LinkedHashMap<>(Map.of("backend", "COLLABORATION", "collaboration.session", authorization.sessionId()));
        configuration = new RemoteServerConfigurationTarget(view);
        capabilities = new CollaborationGuestCapabilities(this, hostActions);
        files = new CollaborationFileSystem(this, deviceDownloads);
        terminal = new CollaborationTerminalProvider(this);
        ControllerClient eventClient = ControllerClients.create(controllerTransport, TaskSchedulers.current(), this::active);
        ControllerClients.Events events = ControllerClients.events(eventClient);
        settings = new ControllerSettingsClient(controllerTransport, controller::binding, () -> controller.revision("settings"), (scope, features, changed, failed) -> {
            CapabilityDescriptor capability = capabilities.action("settings.changes");
            if (!capability.available()) {
                if ("Owner Backend Does Not Support This Action".equals(capability.detail())) {
                    throw new UnsupportedOperationException(server.plugin() ? "Update RemotelyLink To Enable Live Settings Changes" : "Update The Host Controller To Enable Live Settings Changes");
                }
                throw new SecurityException("Live Settings Changes Are Unavailable. " + capability.detail());
            }
            return events.observe(scope, features, changed, failed);
        });
        settingsBridge = new CollaborationControllerSettings(this);
    }

    public CollaborationControllerSession controller() { return controller; }
    public CollaborationControllerTransport controllerTransport() { return controllerTransport; }
    ControllerTransport contentTransport() { return contentTransport; }
    public CollaborationReceipts receipts() { return receipts; }
    public ContentClient content() { return content; }
    public ControllerPlayerClient players() { return players; }
    public ControllerBackupClient backups() { return backups; }
    public ControllerScheduleClient schedules() { return schedules; }
    public ControllerProxyClient proxy() { return proxy; }
    public ControllerSettingsClient settings() { return settings; }
    public CollaborationChannel.Connection connection() {
        return access.connection();
    }

    public String connectionReport() {
        return access.connectionReport();
    }

    public boolean pluginController() { return server.plugin(); }
    public RemoteServerConfigurationTarget configuration() { return configuration; }
    public ServerSettingsFeature.Access configurationAccess() {
        if (capabilities.action("settings.read").available()) return ServerSettingsFeature.Access.FILES;
        return capabilities.action(MinecraftPropertySettings.READ).available() ? ServerSettingsFeature.Access.PROVIDER : ServerSettingsFeature.Access.NONE;
    }

    public record Worlds(CatalogResponse catalog, ControllerWorldMapSource.Transport transport) {}

    public ServerScreenHost.ActionAvailability mapAccess() {
        if (!active()) return ServerScreenHost.ActionAvailability.disabled("The Shared Session Has Ended");
        if (worldMapAvailable() || capabilities.action("resync.open").available()) return ServerScreenHost.ActionAvailability.enabled();
        if (!CollaborationAccess.worldMapSource(server.kind())) return ServerScreenHost.ActionAvailability.disabled("This Host Does Not Share Saved Terrain And ReSync Is Unavailable");
        if (!CollaborationAccess.permits(authorization.permissions(), Set.of(WorldMapCapabilities.GRANT_READ))) {
            return ServerScreenHost.ActionAvailability.disabled("Ask The Owner To Grant View World Map Access");
        }
        if (worldReader == null && !controllerAvailable()) return ServerScreenHost.ActionAvailability.disabled("Shared Controller Access Is Required For Saved Terrain");
        for (String action : List.of(WorldMapCapabilities.CATALOG_ID, WorldMapCapabilities.SURFACE_BATCH_ID)) {
            var capability = capabilities.action(action);
            if (!capability.available()) return ServerScreenHost.ActionAvailability.disabled("Saved Terrain Is Unavailable. " + capability.detail());
        }
        return ServerScreenHost.ActionAvailability.disabled("View World Map Requires Shared Access To The Server Root");
    }

    public boolean worldMapAvailable() {
        return (worldReader != null || controllerAvailable()) && worldMapAction(WorldMapCapabilities.CATALOG_ID) && worldMapAction(WorldMapCapabilities.SURFACE_BATCH_ID);
    }

    private boolean worldMapAction(String action) {
        return CollaborationAccess.worldMapSource(server.kind()) && capabilities.action(action).available()
                && authorization.scopes().stream().anyMatch(scope -> CollaborationAccess.worldMapScope(scope.root(), scope.recursive(), scope.actions(), action));
    }

    public Async<Worlds> worlds() {
        String stamp = access.metadataStamp();
        return readWorldMap(WorldMapCapabilities.CATALOG_ID, "catalog", new CatalogRequest(""),
                    WorldMapCodecs.catalogRequest(), CatalogResponse.class).thenApply(catalog -> new Worlds(catalog, new WorldMap(stamp, catalog)));
    }

    private <Q, R> Async<R> readWorldMap(String action, String route, Q request, ControllerCodec<Q> codec, Class<R> response) {
        if (!worldMapAction(action)) return Async.failed(new SecurityException("World Map Access Requires A Shared Server Root"));
        if (worldReader != null) return worldReader.apply(action, codec.encode(request)).thenApply(data -> {
            if (!worldMapAction(action)) throw new SecurityException("World Map Access Has Ended");
            return CODECS.require(response).decode(data);
        });
        return controller.ready().thenCompose(workspace -> controllerTransport.read(WorldMapCapabilities.FEATURE_ID, route,
                codec.encode(request).getAsJsonObject(), response));
    }

    private final class WorldMap implements ControllerWorldMapSource.Transport {
        private String stamp;
        private CatalogResponse initial;
        private long epoch;
        private ServerUiCapabilityProvider.ObservationKey cacheObservation;
        private String cacheAuthority;

        private WorldMap(String stamp, CatalogResponse initial) {
            this.stamp = stamp;
            this.initial = initial;
        }

        @Override public synchronized Async<CatalogResponse> catalog(CatalogRequest request) {
            bindingEpoch();
            if (initial != null && request.knownStamp().isEmpty()) {
                CatalogResponse admitted = initial;
                initial = null;
                return Async.completed(admitted);
            }
            return readWorldMap(WorldMapCapabilities.CATALOG_ID, "catalog", request, WorldMapCodecs.catalogRequest(), CatalogResponse.class);
        }

        @Override public Async<SurfaceBatchResponse> surfaceBatch(SurfaceBatchRequest request) {
            return readWorldMap(WorldMapCapabilities.SURFACE_BATCH_ID, "surface-batch", request, WorldMapCodecs.surfaceBatchRequest(), SurfaceBatchResponse.class);
        }

        @Override public Async<SectionRangeResponse> sectionRange(SectionRangeRequest request) {
            return readWorldMap(WorldMapCapabilities.SECTION_RANGE_ID, "section-range", request, WorldMapCodecs.sectionRangeRequest(), SectionRangeResponse.class);
        }

        @Override public boolean supportsSectionBatch() {
            return worldReader == null && access.supportsSectionBatch() && worldMapAction(WorldMapCapabilities.SECTION_RANGE_ID);
        }

        @Override public Async<List<WorldSectionRange>> sectionsBatch(SectionBatchRequest request) {
            if (!supportsSectionBatch()) return Async.failed(new SecurityException("World Map Batch Access Has Ended"));
            return controller.ready().thenCompose(workspace -> controllerTransport.sectionsBatch(request));
        }

        @Override public synchronized long bindingEpoch() {
            String current = worldMapAvailable() ? access.metadataStamp() : "";
            if (!stamp.equals(current)) {
                stamp = current;
                initial = null;
                epoch++;
            }
            return epoch;
        }

        @Override public synchronized String renderCacheAuthority() {
            if (!active()) return null;
            ServerUiCapabilityProvider.ObservationKey current = observationKey();
            if (!current.equals(cacheObservation)) {
                cacheObservation = current;
                cacheAuthority = current.toString();
            }
            return cacheAuthority;
        }
    }

    public Async<ServerHealth> health() {
        var unavailable = new ServerHealth(id(), ServerHealth.UNKNOWN_GAME, ServerHealth.LaunchAvailability.ADAPTER_UNAVAILABLE, List.of(), false);
        if (!controllerAvailable() || !capabilities.action("server.state").available()) return Async.completed(unavailable);
        return readyExecutionCatalogue().thenCompose(ignored -> executionRouteAvailable("health")
                ? controllerTransport.read("server-execution", "health", new JsonObject(), ServerHealth.class) : Async.completed(unavailable));
    }

    Async<Void> readyExecutionCatalogue() {
        return controller.ready().thenCompose(ignored -> controllerTransport.readyCatalogue()).thenAccept(ignored -> {
            synchronized (this) {
                if (!active()) return;
                var routes = List.of("appearance", "health", "information", "resources").stream().filter(this::executionRouteAvailable).toList();
                if (executionRoutes.equals(routes)) return;
                executionRoutes = routes;
            }
            capabilities.changed();
        });
    }

    public boolean executionRouteAvailable(String route) {
        return controllerAvailable() && capabilities.action("server.state").available() && controllerTransport.supportsRoute("server-execution", route);
    }

    public boolean connectionInfoAvailable() {
        return executionRouteAvailable("information") || controllerAvailable() && capabilities.action("proxy.status").available();
    }

    public Async<String> connectionInfo() {
        Async<String> address = Async.pending();
        ScreenManager.getInstance().execute(() -> {
            try {
                if (!active() || !capabilities.action("proxy.status").available()) address.complete("");
                else {
                    ControllerProxySettings settings = proxySettings();
                    settings.refresh().whenComplete((ignored, failure) -> address.complete(settings.forwardedAddress()));
                }
            } catch (RuntimeException unavailable) {
                address.complete("");
            }
        });
        return address.thenCompose(value -> {
            if (!value.isBlank() || !controllerAvailable() || !capabilities.action("server.state").available()) return Async.completed(value);
            return readyExecutionCatalogue().thenCompose(ignored -> executionRouteAvailable("information")
                    ? controllerTransport.read("server-execution", "information", new JsonObject(), ServerConnectionInfo.class).thenApply(CollaborationGuestTarget::guestAddress)
                    : Async.completed(value));
        });
    }

    private static String guestAddress(ServerConnectionInfo info) {
        boolean published = info.publicAddress() != null && !info.publicAddress().isBlank();
        String host = info.hostIp();
        return published || host != null && !host.isBlank() && !"localhost".equalsIgnoreCase(host) ? info.getDisplayString() : "";
    }

    public void invalidateController() { settings.invalidate(); controller.invalidate(); controllerTransport.invalidateCatalogue(); recovery.invalidate(); }

    public synchronized Async<Void> refreshMetadata() {
        if (!active() || !controllerAvailable()) return Async.completed(null);
        Async<Void> appearance = capabilities.action("server.state").available()
                ? readyExecutionCatalogue().thenCompose(ignored -> executionRouteAvailable("appearance") ? refreshAppearance(false) : Async.completed(null))
                : Async.completed(null);
        Async<Throwable> appearanceResult = appearance.handle((ignored, failure) -> failure);
        return refreshSettingsMetadata().handle((ignored, failure) -> failure).thenCompose(settingsFailure -> appearanceResult.thenCompose(appearanceFailure -> {
            Throwable failure = settingsFailure == null ? appearanceFailure : settingsFailure;
            return failure == null ? Async.completed(null) : Async.failed(failure);
        }));
    }

    private synchronized Async<Void> refreshSettingsMetadata() {
        if (!capabilities.action("settings.read").available()) return Async.completed(null);
        String stamp = access.metadataStamp();
        if (Objects.equals(metadataStamp, stamp)) return Async.completed(null);
        if (metadataLoading != null) return metadataLoading;
        Async<Void> result = Async.pending();
        metadataLoading = result;
        controller.ready().thenCompose(ignored -> settings.snapshot()).whenComplete((snapshot, failure) -> {
            synchronized (CollaborationGuestTarget.this) {
                if (metadataLoading != result) return;
                metadataLoading = null;
                try {
                    if (failure != null) { result.fail(failure); return; }
                    if (!active() || !Objects.equals(stamp, access.metadataStamp())) throw new IllegalStateException("Shared Server Metadata Changed");
                    metadataStamp = stamp;
                    applySettings(snapshot);
                    result.complete(null);
                } catch (RuntimeException invalid) {
                    metadataStamp = null;
                    result.fail(invalid);
                }
            }
        });
        return result;
    }

    private synchronized Async<Void> refreshAppearance(boolean force) {
        if (!active()) return Async.failed(new SecurityException("Collaboration Session Has Ended"));
        String stamp = access.metadataStamp();
        long now = Clock.system().millis();
        if (appearanceLoading != null) return force
                ? appearanceLoading.handle((ignored, failure) -> null).thenCompose(ignored -> refreshAppearance(true)) : appearanceLoading;
        if (!force && Objects.equals(stamp, appearanceMetadata) && now - appearanceReadAt < 60000) return Async.completed(null);
        Async<Void> result = Async.pending();
        appearanceLoading = result;
        JsonObject input = new JsonObject();
        input.addProperty("knownRevision", Objects.requireNonNullElse(appearanceRevision, ""));
        controller.ready().thenCompose(ignored -> controllerTransport.read("server-execution", "appearance", input, ServerExecutionRequests.Appearance.class))
                .whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
                    synchronized (CollaborationGuestTarget.this) {
                        if (appearanceLoading != result) return;
                        appearanceLoading = null;
                        if (failure != null) { result.fail(failure); return; }
                        if (!active() || !Objects.equals(stamp, access.metadataStamp())) { result.complete(null); return; }
                        appearanceMetadata = stamp;
                        appearanceReadAt = now;
                        if (!Objects.equals(appearanceRevision, value.revision())) {
                            restoreAppearance(value);
                            appearanceObserver.accept(value);
                        }
                        result.complete(null);
                    }
                }));
        return result;
    }

    synchronized void observeAppearance(Consumer<ServerExecutionRequests.Appearance> observer) { appearanceObserver = Objects.requireNonNull(observer); }
    synchronized void observeName(Consumer<String> observer) { nameObserver = Objects.requireNonNull(observer); }

    void restoreName(String name) { configuration.name(name); }
    Server directoryServer() { return server; }

    synchronized void restoreAppearance(ServerExecutionRequests.Appearance value) {
        appearanceRevision = value.revision();
        view.environment = new LinkedHashMap<>(view.environment);
        CollaborationGuests.apply(view, value);
        capabilities.changed();
    }

    public synchronized void applySettings(ControllerSettingsModels.Snapshot snapshot) {
        if (!active()) return;
        if (!snapshot.binding().equals(controller.binding())) throw new IllegalStateException("Shared Server Settings Ownership Changed");
        String previousName = view.name;
        var values = snapshot.values();
        CollaborationSettingsData.apply(configuration, ControllerSettingsWire.values(values));
        settingsName = values.name();
        view.loader = CollaborationGuests.resourceLoader(values.software(), values.loader());
        view.environment.putAll(snapshot.values().settings());
        capabilities.changed();
        if (!Objects.equals(previousName, settingsName)) nameObserver.accept(settingsName);
    }

    public Async<Void> rename(String name) {
        if (!controllerAvailable() || !capabilities.action("settings.save").available()) {
            return Async.failed(new UnsupportedOperationException("Server Rename Is Unavailable"));
        }
        return settingsBridge.rename(name);
    }

    public Async<Void> customizeIcon(byte[] png) {
        if (!pluginController() || !controllerAvailable() || !capabilities.action("server.state").available()
                || !files.operationCapability(CapabilityIds.FILES, List.of(ICON.parent()), null).available()) {
            return Async.failed(new SecurityException("Connect To The Server With Icon Editing Access"));
        }
        if (png == null || png.length == 0 || png.length > 256 * 1024) return Async.failed(new IllegalArgumentException("Server Icon Is Invalid"));
        return readyExecutionCatalogue().thenCompose(ignored -> {
            if (!executionRouteAvailable("appearance")) return Async.failed(new UnsupportedOperationException("Server Appearance Is Unavailable"));
            return files.replaceBinary(ICON, png).thenCompose(done -> refreshAppearance(true));
        });
    }
    public synchronized ControllerOperations operations() {
        if (closed) throw new SecurityException("Shared Server Has Closed");
        if (resourceOperations == null) {
            ControllerClient client = ControllerClients.create(controllerTransport);
            resourceOperations = new ControllerOperations((scope, feature, request) -> client.operation(scope, feature, request)
                    .exceptionallyCompose(failure -> active() && failure instanceof Failure remote && remote.retryable()
                            ? afterReceiptDelay().thenCompose(ignored -> client.operation(scope, feature, request))
                            : Async.failed(failure)), TaskSchedulers.current(), this::active);
        }
        return resourceOperations;
    }

    private Async<ControllerOperation> recoverContentOperation(ControllerCall<?> call, Throwable failure) {
        if (!active() || failure instanceof Async.Cancellation || failure instanceof ControllerRejected
                || failure instanceof SecurityException || failure instanceof UnsupportedOperationException
                || failure instanceof IllegalArgumentException || failure instanceof Failure remote
                && !remote.retryable() && !Set.of("UNKNOWN", "OPERATION_FAILED", "RECOVERY_PENDING").contains(remote.code())) {
            return Async.failed(failure);
        }
        var original = controllerTransport.pendingReceipts().stream()
                .filter(pending -> pending.read().feature().equals(ContentService.FEATURE)
                        && pending.read().scope().equals(call.scope()) && pending.read().request().equals(call.request()))
                .findFirst().orElse(null);
        if (original == null) return Async.failed(failure);
        return controllerTransport.recover(original).exceptionallyCompose(receiptFailure -> {
            if (receiptFailure != failure) failure.addSuppressed(receiptFailure);
            return Async.failed(original.read().kind() == CollaborationReceipts.Kind.TRASH_RESULT
                    ? new UncertainFileEffect(id(), "Trash", "Collaboration", failure) : failure);
        });
    }
    public synchronized ControllerProxySettings proxySettings() {
        if (closed) throw new SecurityException("Shared Server Has Closed");
        if (proxyUi == null) proxyUi = new ControllerProxySettings(view.name, proxy, operations(), controller::binding,
                () -> controller.ready().thenApply(ignored -> null), this::active, action -> capabilities.action(action).available(), null);
        return proxyUi;
    }
    public synchronized BackupSettingsProvider backupProvider() {
        if (closed) throw new SecurityException("Shared Server Has Closed");
        if (backupUi == null) {
            JsonObject snapshot = new JsonObject(); snapshot.add("backupOptions", new JsonArray());
            backupUi = new CollaborationBackups(this, new RemoteServerConfigurationTarget(view), snapshot);
        }
        return backupUi;
    }
    public synchronized ContentResourceUi resources(ResourceMarketplaceProviderAdapter marketplace) {
        if (closed) throw new SecurityException("Shared Server Has Closed");
        if (resourceUi == null) {
            operations();
            resourceUi = new ContentResourceUi(this, content, () -> new ContentResourceContainerProvider.Lease(new ContentModels.Target(controller.binding(), ContentModels.Namespace.SERVER), controller.revision(ContentService.FEATURE)),
                    resourceOperations, marketplace, action -> capabilities.action(action).available(), () -> view.version, () -> view.loader, ResourceForwarding.none(),
                    ScreenManager.getInstance().getHostActionHandler().persistentStore("collaboration.resources." + authorization.serverId()), null,
                    listener -> { capabilities.addCapabilityListener(listener); return () -> capabilities.removeCapabilityListener(listener); },
                    this::readyResources, () -> { controller.invalidate(); return controller.ready().thenApply(ignored -> null); });
            resourceUi.provider().addResourceSnapshotListener(this::packMetadata);
        }
        return resourceUi;
    }

    private Async<Void> readyResources() {
        return controller.ready().thenCompose(ignored -> {
            String loader = view.loader;
            if (!pluginController() || loader != null && !loader.isBlank() && !"VANILLA".equalsIgnoreCase(loader)
                    && view.version != null && !view.version.isBlank()) return Async.completed(null);
            return refreshMetadata().exceptionally(failure -> null);
        });
    }
    public Async<Void> refreshPackMetadata(ResourceMarketplaceProviderAdapter marketplace) {
        if (!controllerAvailable() || !capabilities.action("content.inventory").available()) return Async.completed(null);
        return resources(marketplace).provider().load(false).thenAccept(this::packMetadata);
    }
    private synchronized void packMetadata(List<ResourceContainerItem> values) {
        if (!active()) return;
        RemoteServerConfigurationTarget.projectModpack(view, values);
    }
    public ControllerOperation operation(JsonObject value) { return CODECS.require(ControllerOperation.class).decode(value); }

    public AutoCloseable observeOperation(String id, Consumer<ControllerOperation> observer) {
        Consumer<CollaborationWire.Message> listener = message -> {
            if (!active() || !sessionId().equals(message.sessionId()) || !"EVENT".equals(message.kind()) || message.result() == null || !message.result().has("retained")) return;
            JsonObject retained = message.result().getAsJsonObject("retained");
            ControllerOperation operation = CODECS.require(ControllerOperation.class).decode(retained.get("operation"));
            if (operation.id().equals(id) && operation.scope().equals(controller.binding().scope())) observer.accept(operation);
        };
        access.addEventListener(listener);
        return () -> access.removeEventListener(listener);
    }

    public AutoCloseable observeController(Runnable changed) {
        Consumer<CollaborationWire.Message> listener = message -> {
            if (active() && sessionId().equals(message.sessionId()) && "EVENT".equals(message.kind())) changed.run();
        };
        access.addEventListener(listener);
        return () -> access.removeEventListener(listener);
    }

    private final RecoveryAccess recovery = new RecoveryAccess();

    @Override public ControllerUiAccess recoveryAccess() { return controllerAvailable() ? recovery : null; }
    @Override public ServerUiCapabilityProvider.Availability recoveryEffects() {
        return ServerUiCapabilityProvider.Availability.missing("Request Changes Require The Original Operation Owner");
    }

    private final class RecoveryAccess implements ControllerUiAccess {
        private final List<Runnable> listeners = new ArrayList<>();
        private ControllerClient client;
        private ControllerCatalogue catalogue;
        private Async<ControllerCatalogue> loading;
        private Throwable failure;
        private String stamp;
        private long generation;
        private long retryAt;

        @Override public ControllerTransport transport() { return controllerTransport; }
        @Override public synchronized ControllerClient client() {
            if (client == null) client = ControllerClients.create(controllerTransport);
            return client;
        }
        @Override public ControllerOperations operations() { return CollaborationGuestTarget.this.operations(); }
        @Override public ControllerBinding binding() { return controller.binding(); }
        @Override public ControllerOwner owner(String feature) { controller.revision(feature); return ControllerOwner.SERVICE; }
        @Override public String revision(String feature) { return controller.revision(feature); }

        @Override public ControllerCatalogue catalogue() {
            Async<ControllerCatalogue> result;
            long expected;
            String metadata = access.metadataStamp();
            synchronized (this) {
                if (!active() || !controllerAvailable()) throw new SecurityException("Shared Controller Recovery Is Unavailable");
                if (!Objects.equals(metadata, stamp)) {
                    generation++;
                    catalogue = null;
                    loading = null;
                    failure = null;
                    stamp = metadata;
                }
                if (catalogue != null) return catalogue;
                if (loading != null && !loading.isDone()) return null;
                if (failure != null && Clock.system().millis() < retryAt) throw new IllegalStateException("Recovery Requests Could Not Be Loaded. Refresh To Retry", failure);
                expected = generation;
                result = Async.pending();
                loading = result;
            }
            controller.ready().thenCompose(workspace -> client().catalogue(workspace.binding())).whenComplete((value, problem) -> {
                List<Runnable> changed;
                synchronized (RecoveryAccess.this) {
                    if (!active() || expected != generation || loading != result || !metadata.equals(access.metadataStamp())) {
                        result.fail(new SecurityException("Shared Controller Recovery Changed"));
                        return;
                    }
                    if (problem == null) {
                        try {
                            if (value == null || !binding().equals(value.binding())) problem = new SecurityException("Shared Controller Recovery Binding Changed");
                        } catch (RuntimeException changedBinding) { problem = changedBinding; }
                    }
                    if (problem == null) catalogue = value;
                    else {
                        failure = problem;
                        retryAt = Clock.system().millis() + 1000L;
                    }
                    changed = List.copyOf(listeners);
                }
                if (problem == null) result.complete(value);
                else result.fail(problem);
                changed.forEach(Runnable::run);
            });
            synchronized (this) { return catalogue; }
        }

        @Override public void reloadCatalogue(String expected) {
            synchronized (this) {
                if (catalogue != null && !catalogue.stamp().equals(expected)) return;
            }
            invalidate();
        }

        private void invalidate() {
            Async<ControllerCatalogue> previous;
            synchronized (this) {
                generation++;
                catalogue = null;
                failure = null;
                previous = loading;
                loading = null;
            }
            if (previous != null) previous.fail(new IllegalStateException("Shared Controller Recovery Changed"));
        }

        @Override public AutoCloseable observe(Runnable changed) {
            synchronized (this) { listeners.add(changed); }
            AutoCloseable observation = observeController(changed);
            return () -> {
                synchronized (RecoveryAccess.this) { listeners.remove(changed); }
                observation.close();
            };
        }

        @Override public Async<Void> refresh() {
            invalidateController();
            return controller.ready().thenApply(ignored -> null);
        }
    }

    boolean requiresVersionedSaves() { return access.requiresVersionedSaves(); }

    public boolean controllerAvailable() { return capabilities.action("controller.workspace").available(); }

    public ServerModels.ClientServerView view() { return view; }
    public CollaborationGuestCapabilities capabilities() { return capabilities; }
    public CollaborationFileSystem files() { return files; }
    public CollaborationTerminalProvider terminal() { return terminal; }
    public Authorization authorization() { return authorization; }
    public CollaborationAccess.Grant admittedGrant() {
        if (!active()) throw new IllegalStateException("Collaboration Session Has Ended");
        return access.admittedGrant();
    }
    public ServerUiCapabilityProvider.ObservationKey observationKey() {
        CollaborationAccess.Stamp stamp = admittedGrant().stamp();
        Observation cached = observation;
        if (cached != null && cached.stamp().equals(stamp)) return cached.key();
        ServerUiCapabilityProvider.ObservationKey key = new ServerUiCapabilityProvider.ObservationKey(List.of("collaboration", accountId, stamp.issuer().kind().name(), stamp.issuer().id(),
                stamp.issuer().epoch(), stamp.principal().id(), stamp.target().generation(), stamp.sessionId(), stamp.revision()), stamp.target().id());
        observation = new Observation(stamp, key);
        return key;
    }
    public String accountId() { return accountId; }
    public String sessionId() { return authorization.sessionId(); }
    public int maxMessageBytes() { return maxMessageBytes; }
    public boolean active() {
        if (closed || !admission.getAsBoolean() || !access.active()) return false;
        Authorization current = access.authorization();
        AuthorityMatch cached = authorityMatch;
        if (cached != null && cached.authorization() == current) return cached.matches();
        boolean matches = sameAuthority(authorization, current);
        authorityMatch = new AuthorityMatch(current, matches);
        return matches;
    }
    @Override public Object value() { return view; }
    @Override public String id() { return server.id(); }
    @Override public String name() { return view.name; }
    @Override public String path() { return files.initialPath().asString(); }
    @Override public String backendType() { return "COLLABORATION"; }
    @Override public boolean server() { return true; }
    @Override public boolean local() { return false; }
    @Override public ServerScreenHost.ServerState state() { return state; }
    @Override public synchronized void setState(ServerScreenHost.ServerState state) {
        ServerScreenHost.ServerState previous = this.state;
        this.state = Objects.requireNonNull(state);
        Map<String, String> environment = new LinkedHashMap<>(view.environment);
        environment.put("backend", "COLLABORATION");
        environment.put("collaboration.session", sessionId());
        environment.put("state", state.name());
        environment.put("currentState", state.name());
        view.environment = environment;
        view.isInstalling = state == ServerScreenHost.ServerState.INSTALLING;
        if (previous != state) capabilities.changed();
    }

    boolean matches(String account, Server source, Authorization accepted) {
        return active() && accountId.equals(account) && server.id().equals(source.id())
                && server.sourceId().equals(source.sourceId()) && server.ownerId().equals(source.ownerId())
                && server.kind().equals(source.kind()) && sameAuthority(authorization, accepted);
    }

    synchronized void refresh(Server current, Map<String, CapabilityDescriptor> hostActions) {
        if (closed) return;
        updateDirectoryName(current);
        capabilities.refreshHost(hostActions);
        refreshMetadata();
    }

    synchronized void updateDirectoryName(Server current) {
        if (closed || Long.parseLong(current.revision()) < Long.parseLong(server.revision())) return;
        boolean renamed = !server.name().equals(current.name()) && (current.plugin() || settingsName == null);
        server = current;
        if (renamed && !Objects.equals(view.name, current.name())) {
            if (current.plugin()) settingsName = null;
            restoreName(current.name());
            capabilities.changed();
        }
    }

    private static boolean sameAuthority(Authorization admitted, Authorization current) {
        return current != null && admitted.serverId().equals(current.serverId()) && admitted.sessionId().equals(current.sessionId())
                && admitted.participantId().equals(current.participantId()) && admitted.generation().equals(current.generation())
                && admitted.revision().equals(current.revision()) && admitted.permissions().equals(current.permissions())
                && admitted.scopes().equals(current.scopes()) && admitted.reviewRequired() == current.reviewRequired();
    }

    Async<JsonObject> request(String action, String path, JsonObject arguments) {
        try {
            if (!active()) throw new IllegalStateException("Collaboration Session Has Ended");
            String capabilityAction = action;
            if (controllerAvailable() && "settings.read".equals(action)) {
                if (arguments.has("catalog")) capabilityAction = "settings.catalog";
                else if (arguments.has("refreshJava")) capabilityAction = "settings.java.refresh";
            }
            CapabilityDescriptor capability = capabilities.action(capabilityAction);
            if (!capability.available()) throw new UnsupportedOperationException(capability.detail());
            String normalized = CollaborationWire.normalizePath(path);
            if (action.startsWith("file.") && authorization.scopes().stream().noneMatch(scope -> CollaborationWire.contains(scope, action, normalized))) {
                throw new SecurityException("File Is Outside Your Shared Scope");
            }
            if ("file.move".equals(action) && authorization.scopes().stream().noneMatch(scope -> CollaborationWire.contains(scope, "file.move", arguments.get("to").getAsString()))) {
                throw new SecurityException("Destination Is Outside Your Shared Scope");
            }
            JsonObject isolated = arguments.deepCopy();
            if (argumentBytes(action, normalized, isolated) < 0) throw new IllegalArgumentException("Collaboration Request Is Too Large");
            Async<JsonObject> result = Async.pending();
            synchronized (pending) {
                if (pending.size() >= 32 || closed) throw new IllegalStateException("Collaboration Request Queue Is Full Or Closed");
                pending.add(result);
            }
            Async<JsonObject> operation;
            try {
                if (result.isDone()) return result;
                operation = controllerAvailable() && (action.equals("settings.read") || action.equals("settings.save"))
                        ? settingsBridge.request(action, isolated) : access.request(action, normalized, isolated);
            } catch (Throwable failure) {
                synchronized (pending) { pending.remove(result); }
                result.fail(failure);
                return result;
            }
            if (access instanceof CollaborationGuestAccess guest && ("file.create".equals(action) || "file.write".equals(action))) {
                operation = operation.exceptionallyCompose(failure -> {
                    if (!(failure instanceof Failure remote) || !"UNKNOWN".equals(remote.code())) return Async.failed(failure);
                    Async<JsonObject> receipt = remote.operationId().isBlank() || remote.requestIdentity().isBlank()
                            ? Async.failed(remote) : recoverFileWrite(guest, remote, 3);
                    return receipt.exceptionallyCompose(problem -> Async.failed(problem == remote
                            ? new UncertainFileEffect(id(), "File Write", "Collaboration", remote) : problem));
                });
            }
            result.onCancel(operation::cancel);
            operation.whenComplete((value, failure) -> {
                synchronized (pending) { pending.remove(result); }
                if (result.isDone()) return;
                if (failure instanceof Failure remote && "CANCELLED".equals(remote.code())) result.cancel();
                else if (failure != null) result.fail(failure);
                else if (!active()) result.fail(new IllegalStateException("Collaboration Session Has Ended"));
                else if (value == null || JsonTreeParser.write(value).getBytes(StandardCharsets.UTF_8).length > CollaborationWire.MAX_RESULT_BYTES) result.fail(new IllegalArgumentException("Collaboration Response Is Invalid"));
                else result.complete(value.deepCopy());
            });
            return result;
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    private Async<JsonObject> recoverFileWrite(CollaborationGuestAccess guest, Failure original, int attempts) {
        if (!active()) return Async.failed(original);
        return guest.receipt(original.operationId(), original.requestIdentity()).handle((receipt, failure) -> {
            if (failure != null) {
                boolean retryable = failure instanceof Failure remote && remote.retryable();
                return retryable && attempts > 1
                        ? afterReceiptDelay().thenCompose(ignored -> recoverFileWrite(guest, original, attempts - 1))
                        : Async.<JsonObject>failed(original);
            }
            if (!original.operationId().equals(CollaborationWire.string(receipt, "operationId"))
                    || !original.requestIdentity().equals(CollaborationWire.string(receipt, "requestIdentity"))) {
                return Async.<JsonObject>failed(new SecurityException("Original File Write Receipt Changed"));
            }
            if ("SUCCEEDED".equals(CollaborationWire.string(receipt, "state"))) {
                JsonElement result = receipt.get("result");
                return result != null && result.isJsonObject() ? Async.completed(result.getAsJsonObject()) : Async.<JsonObject>failed(original);
            }
            return attempts > 1 ? afterReceiptDelay().thenCompose(ignored -> recoverFileWrite(guest, original, attempts - 1)) : Async.<JsonObject>failed(original);
        }).thenCompose(Function.identity());
    }

    private Async<Void> afterReceiptDelay() {
        Async<Void> delay = Async.pending();
        var task = TaskSchedulers.current().schedule(() -> delay.complete(null), Duration.ofMillis(500));
        return delay.onCancel(task::cancel);
    }

    PlayerRosterObservation observePlayerRoster(Runnable changed, Consumer<Throwable> failure) {
        return active() ? access.observePlayerRoster(changed, failure) : null;
    }

    int argumentBytes(String action, String path, JsonObject arguments) {
        CollaborationWire.Message envelope = CollaborationWire.request("x".repeat(255), sessionId(), authorization.generation(), action, id(), path, arguments);
        return maxMessageBytes - 32 - CollaborationWire.encode(envelope).getBytes(StandardCharsets.UTF_8).length;
    }

    Async<Void> openReSync(Supplier<Async<Void>> open) {
        Async<Void> result;
        synchronized (this) {
            if (!active()) return Async.failed(new IllegalStateException("Shared Server Has Closed"));
            if (reSyncOpening != null) return reSyncOpening;
            result = Async.pending();
            reSyncOpening = result;
        }
        result.whenComplete((ignored, failure) -> {
            synchronized (CollaborationGuestTarget.this) {
                if (reSyncOpening == result) reSyncOpening = null;
            }
        });
        try {
            Async<Void> operation = open.get();
            result.onCancel(operation::cancel);
            operation.whenComplete((ignored, failure) -> {
                if (failure == null) result.complete(null);
                else result.fail(failure);
            });
        } catch (RuntimeException | Error failure) {
            result.fail(failure);
        }
        return result;
    }

    synchronized CollaborationReSyncTransport reSyncTransport() { return reSync; }

    synchronized void reSync(CollaborationReSyncTransport transport, String serverId) {
        if (reSync != null) reSync.close();
        if (closed) transport.close(); else { reSync = transport; reSyncServerId = serverId; }
    }

    public synchronized String reSyncServerId() { return reSync != null && reSync.isOpen() ? reSyncServerId : ""; }
    public synchronized FlowManager.ServerConnectionToken reSyncConnection(FlowManager flows) {
        return active() && reSync != null && reSync.isOpen() ? flows.networkConnectionToken(reSyncServerId, reSync) : null;
    }

    public CollaborationService collaboration() { return access.collaboration(); }

    public void event(CollaborationWire.Message message) {
        if (!active() || !"EVENT".equals(message.kind()) || !sessionId().equals(message.sessionId()) || !authorization.generation().equals(message.generation()) || !id().equals(message.resource())) return;
        if ("terminal.view".equals(message.action()) && capabilities.action("terminal.view").available()) {
            JsonObject value = message.result() == null ? message.arguments() : message.result();
            if (value.has("failure")) terminal.failed(CollaborationWire.string(value, "failure"));
            else if (value.has("output") && value.get("output").isJsonPrimitive()) terminal.output(value.get("output").getAsString());
        }
        if ("server.state".equals(message.action()) && capabilities.action("server.state").available()) {
            JsonObject value = message.result() == null ? message.arguments() : message.result();
            if (value.has("state")) setState(value.has("installing") && value.get("installing").getAsBoolean() ? ServerScreenHost.ServerState.INSTALLING : ServerScreenHost.ServerState.parse(value.get("state").getAsString()));
        }
    }

    @Override
    public void close() {
        Async<Void> opening;
        synchronized (this) {
            if (closed) return;
            closed = true;
            opening = reSyncOpening;
            if (metadataLoading != null) metadataLoading.fail(new IllegalStateException("Shared Server Has Closed"));
            metadataLoading = null;
            if (appearanceLoading != null) appearanceLoading.fail(new IllegalStateException("Shared Server Has Closed"));
            appearanceLoading = null;
            ServerIconProvider.releaseSharedIcon(view);
            appearanceObserver = value -> {};
            nameObserver = value -> {};
        }
        CollaborationComposition.WorldPicker picker = worldPicker;
        if (picker != null) ScreenManager.getInstance().execute(picker::close);
        if (opening != null) opening.cancel();
        List<Async<JsonObject>> operations;
        synchronized (pending) { operations = List.copyOf(pending); pending.clear(); }
        operations.forEach(Async::cancel);
        if (reSync != null) reSync.close();
        if (resourceUi != null) resourceUi.close();
        if (resourceOperations != null) resourceOperations.close();
        if (backupUi != null) backupUi.cleanup();
        if (proxyUi != null) proxyUi.close();
        files.close();
        terminal.close();
        recovery.invalidate();
        settings.close();
        controller.close();
        capabilities.closed();
    }
}
