package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.ssh.SshHostFiles;

import redxax.oxy.remotely.collaboration.CollaborationServerSources;
import redxax.oxy.remotely.ssh.SshHostConsole;
import restudio.rescreen.util.NotificationDetails;

import restudio.rebase.platform.ExternalOpenResult;

import com.google.gson.JsonObject;

import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationReSyncTransport;
import redxax.oxy.remotely.collaboration.CollaborationSettings;
import restudio.rebase.collaboration.CapabilityCollaborationExecution;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.DirectControllerLink;
import redxax.oxy.remotely.collaboration.HostedCollaborationFiles;
import redxax.oxy.remotely.collaboration.HostedCollaborationControls;
import restudio.rebase.collaboration.ServerCollaborationModels.Registration;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.collaboration.ServerCollaborationRuntime;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import redxax.oxy.remotely.ui.server.NetworkCreationPlan;
import restudio.rebase.resource.ResourcePoolClient;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.hosted.HostedSettingsDocuments;
import redxax.oxy.remotely.hosted.HostedModpackSettings;
import redxax.oxy.remotely.hosted.HostedResources;
import redxax.oxy.remotely.hosted.HostedResourceProvider;
import redxax.oxy.remotely.hosted.HostedResourceSessions;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore.Entry;
import redxax.oxy.remotely.RemotelyCapabilityException;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.servers.ReProxyManager;
import redxax.oxy.remotely.servers.reproxy.PluginForwarding;
import redxax.oxy.remotely.servers.reproxy.PluginConfigDecoration;
import redxax.oxy.remotely.servers.reproxy.HostedPluginAccess;
import redxax.oxy.remotely.servers.reproxy.NetworkPluginForwarding;
import redxax.oxy.remotely.network.NetworkDefinition;
import restudio.rebase.ui.screens.resources.ResourceForwarding;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.FlowManagerUiAdapter;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.packcontent.GlyphPreviewMode;
import redxax.oxy.remotely.packcontent.GlyphPreviewRenderer;
import redxax.oxy.remotely.packcontent.NexoGlyphPreviewAccess;
import redxax.oxy.remotely.ui.server.ServerConfigurationScreen;
import redxax.oxy.remotely.ui.server.ServerCreationFlow;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiComposition;
import redxax.oxy.remotely.ui.server.ServerConfigurationUiPlatform;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.NetworkOverviewScreen;
import redxax.oxy.remotely.ui.server.NetworkOverviewProvider;
import redxax.oxy.remotely.ui.server.NewTerminalTargetProvider;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerManagerScreen;
import redxax.oxy.remotely.ui.server.ResourcePoolScreen;
import redxax.oxy.remotely.network.NetworkLifecycleOperation;
import redxax.oxy.remotely.network.HostedNetworkClient;
import redxax.oxy.remotely.network.HostedNetworkPendingStore;
import redxax.oxy.remotely.network.protocol.NetworkOperationStatus;
import redxax.oxy.remotely.ui.server.ServerIconManager;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import redxax.oxy.remotely.ui.server.ResourceContainerAdapter;
import redxax.oxy.remotely.ui.server.CanonicalResourceContainerAdapter;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerTerminalPlatform;
import redxax.oxy.remotely.ui.server.ServerTerminal;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.TerminalPartition;
import restudio.rebase.collaboration.CollaborationAccess.Grant;
import redxax.oxy.remotely.ui.server.ServerDetailsTarget;
import redxax.oxy.remotely.ui.server.ClientServerDetailsTarget;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import restudio.rebase.content.ContentModels;
import restudio.rebase.content.ContentResourceUi;
import redxax.oxy.remotely.ui.settings.controllers.PlayerActionsFileProvider;
import redxax.oxy.remotely.ui.settings.controllers.PortManagementSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerExtraSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerFeatureSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerGeneralSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ReSyncServerLiveSettingsProvider;
import redxax.oxy.remotely.ssh.SshHostReSync;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsAuthority;
import redxax.oxy.remotely.ui.settings.controllers.ServerPlanSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerJvmSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.SubuserSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.UnavailableServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.UnavailablePlayerActionsFileProvider;
import redxax.oxy.remotely.discord.DiscordRpcSettingsController;
import redxax.oxy.remotely.ui.widgets.InstanceResourceWidget;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.FileExplorerRuntime;
import restudio.rebase.backend.FileIndex;
import restudio.rebase.backend.FileTags;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rescreen.platform.Async;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.ResourceIdentifier;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter.VersionContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.provider.AsyncReStudioMarketplaceProvider;
import restudio.rebase.resource.provider.ResourceProviderCatalog;
import restudio.rebase.resource.provider.ResourceProviderTransport;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.storage.StorageBreakdownIndex;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.restudio.community.ReStudioCommunityProvider;
import restudio.rebase.restudio.api.ReStudioAdminClient;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rebase.settings.controllers.ModpackSettingsProvider;
import restudio.rebase.settings.controllers.ModpackSettingsTarget;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.developer.search.BackupStartSearch;
import restudio.rebase.settings.controllers.SettingsActionCapability;
import restudio.rebase.settings.controllers.MinecraftAssetsSettingsProvider;
import restudio.rebase.settings.controllers.VersionSettingsCatalog;
import restudio.rebase.settings.controllers.VersionSettingsTarget;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rebase.ui.widgets.IconCustomizerWidget;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.screens.editor.EditorDecorationBinding;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.widgets.editor.TextLineDecoration;
import restudio.rebase.ui.screens.feedback.FeedbackBrowserScreen;
import restudio.rebase.ui.screens.notification.InboxScreen;
import restudio.rebase.ui.screens.resources.ResourceBrowserScreen;
import restudio.rebase.ui.screens.resources.ResourceContainer;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.ui.screens.auth.ReStudioLoginScreen;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyRecentItem;
import redxax.oxy.remotely.config.RemotelyViewStateStore;
import redxax.oxy.remotely.config.SettingsScreenFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.Function;

public final class BrowserServerScreenHost implements ServerScreenHost {
    @Override
    public HttpTransport weatherTransport() {
        BrowserRemotelyServerApi api = browserApi();
        return api == null ? null : api.transport();
    }
    private static final int MAX_CACHED_SERVER_STATES = 128;
    private static final long POWER_TRANSITION_GRACE_MS = 25_000;

    private final BrowserApplicationHost application;
    private final RemotelyServerApi serverApi;
    private final TaskScheduler scheduler;
    private final FlowManager suppliedFlowManager;
    private final RemotelyClient remotelyClient;
    private BrowserRemoteHosts remoteHosts;
    private HostedNetworkPendingStore pendingHostedNetworks;
    private final ResourceMarketplaceProviderAdapter resourceMarketplace;
    private BrowserResourceProviderGateway resourceGateway;
    private final BrowserFileExplorerPersistence fileExplorerPersistence;
    private FileTags fileTags;
    private final ServerIconProvider iconProvider;
    private final FileExplorerProviders.Snapshot previousFileExplorerProviders;
    private final FileExplorerRuntime.Snapshot previousFileExplorerRuntime;
    private final Map<List<String>, TerminalObservation.Admission> terminalAdmissions = new LinkedHashMap<>();
    private long terminalAssociation;
    private record TerminalSource(String identifier, String uuid, String backend) {
        private static TerminalSource selected(ServerModels.ClientServerView server) {
            return new TerminalSource(Objects.toString(server.identifier, ""), Objects.toString(server.uuid, ""), browserBackendType(server).toUpperCase(Locale.ROOT));
        }
    }
    private record TerminalOwner(TerminalSource source, long association, String transport, RemotelyServerApi.ObservationNamespace namespace) { }
    private final Map<String, TerminalOwner> terminalSources = new LinkedHashMap<>();
    private Async<Void> terminalInventory;
    private long terminalInventoryGeneration;
    private BrowserRemotelyServerApi.ObservationLease observationRegistration;
    private final Map<String, ServerUiCapabilityProvider> capabilityProviders = new LinkedHashMap<>();
    private final Map<String, NexoGlyphPreviewAccess> glyphPreviews = new LinkedHashMap<>();
    private final Map<String, DeveloperCapabilityProvider> developerProviders = new LinkedHashMap<>();
    private final Map<String, DeveloperCapabilityProvider.Workspace.Binding> developerBindings = new LinkedHashMap<>();
    private final Set<String> resolvedDeveloperBindings = new HashSet<>();
    private final Map<String, HostContext> developerBindingRequests = new LinkedHashMap<>();
    private final Map<String, List<Consumer<DeveloperCapabilityProvider.Workspace.Binding>>> developerBindingWaiters = new LinkedHashMap<>();
    private final Map<String, ServerState> serverStates = new LinkedHashMap<>();
    private final Map<String, Long> stateRevisions = new LinkedHashMap<>();
    private long stateRevision;
    private final Map<String, Long> powerTransitions = new LinkedHashMap<>();
    private final Map<String, List<Consumer<ServerState>>> stateListeners = new LinkedHashMap<>();
    private final Map<String, InitialStateRequest> stateRequests = new LinkedHashMap<>();
    private final Map<String, PlayerMetrics> playerMetrics = new LinkedHashMap<>();
    private final Map<String, Long> playerMetricRefreshes = new LinkedHashMap<>();
    private final Set<String> playerMetricRequests = new HashSet<>();
    private final Set<Runnable> instanceChangeListeners = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Runnable> networkChangeListeners = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Runnable> runtimeChangeListeners = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<String, PluginForwarding> pluginForwarding = new LinkedHashMap<>();
    private final Map<String, NetworkPluginForwarding> networkPluginForwarding = new LinkedHashMap<>();
    private NetworkPluginForwarding.Coordinator pluginChanges = new NetworkPluginForwarding.Coordinator();
    private String pluginAuthority = "";
    private final Runnable pluginNetworkChanged = () -> networkPluginForwarding.values().forEach(NetworkPluginForwarding::invalidate);
    private boolean pluginNetworkListening;
    private ResourceIdentifier resourceIdentifier;
    private HostedResourceSessions resourceSessions;
    private final Set<HostedResources> resourceContexts = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Consumer<BrowserRemotelyServerApi.ManagerSnapshot> browserInstanceChangeListener = this::handleBrowserInstanceChange;
    private final Consumer<BrowserRemotelyServerApi.ManagerSnapshot> browserNetworkChangeListener = this::handleBrowserNetworkChange;
    private final Consumer<BrowserRemotelyServerApi.ManagerSnapshot> browserRuntimeChangeListener = this::handleBrowserRuntimeChange;
    private final Runnable authStateListener = this::handleAuthenticationChange;
    private final Runnable ticketListener = this::handleAuthenticationChange;
    private final Runnable sessionExpiryListener = this::handleSessionExpiry;
    private boolean sessionExpiryNotified;
    private boolean authenticationObserved;
    private boolean observedAuthenticated;
    private String observedSubjectId = "";
    private String observedTicket = "";
    private String observedCollaborationAuthority = "";
    private long hostGeneration = 1L;
    private long resourceGeneration = 1L;
    private long resourceAuthGeneration = 1L;
    private boolean authenticationCleanupInProgress;
    private ServerCollaborationRuntime collaborationRuntime;
    private final Map<String, HostedShare> hostedShares = new LinkedHashMap<>();
    private final Consumer<BrowserRemotelyServerApi.ManagerSnapshot> hostedInventoryChanged = this::validateHostedShares;
    private BrowserCollaborationFilesTransport hostedFilesTransport;
    private List<GuestInventory> guestInventory = List.of();
    private final Consumer<ServerCollaborationRuntime.Snapshot> collaborationChanged = ignored -> execute(() -> {
        if (this.closed || collaborationRuntime == null) return;
        CollaborationComposition composition = collaboration();
        List<GuestInventory> current = composition == null ? List.of() : composition.views().stream().map(view -> {
            CollaborationGuestTarget guest = composition.guest(view);
            return new GuestInventory(view, guest == null ? ServerState.UNKNOWN : guest.state());
        }).toList();
        if (guestInventory.equals(current)) return;
        guestInventory = current;
        List.copyOf(instanceChangeListeners).forEach(Runnable::run);
    });
    private boolean closed;

    public BrowserServerScreenHost(BrowserApplicationHost application, RemotelyServerApi serverApi, TaskScheduler scheduler, FlowManager flowManager) {
        this(application, serverApi, scheduler, flowManager, null);
    }

    public BrowserServerScreenHost(BrowserApplicationHost application, RemotelyClient remotelyClient) {
        this(application, remotelyClient == null ? null : remotelyClient.getComposition().apiClient(),
                remotelyClient == null ? null : remotelyClient.getComposition().scheduler(),
                null, remotelyClient);
    }

    private FlowManager flowManager() {
        return remotelyClient == null ? suppliedFlowManager : remotelyClient.getFlowManager();
    }

    @Override
    public ServerScreenHost.ServerManagerMode serverManagerMode() {
        return ServerScreenHost.ServerManagerMode.REACTOR_ONLY;
    }

    private BrowserServerScreenHost(BrowserApplicationHost application, RemotelyServerApi serverApi, TaskScheduler scheduler,
                                    FlowManager flowManager, RemotelyClient remotelyClient) {
        this.application = application;
        this.serverApi = serverApi;
        this.scheduler = scheduler;
        this.suppliedFlowManager = flowManager;
        this.remotelyClient = remotelyClient;
        this.fileExplorerPersistence = new BrowserFileExplorerPersistence(configStore() instanceof BrowserRemotelyConfigStore config ? config : null);
        this.iconProvider = new BrowserServerIconProvider(() -> configStore() instanceof BrowserRemotelyConfigStore config ? config : null);
        this.previousFileExplorerProviders = FileExplorerProviders.snapshot();
        this.previousFileExplorerRuntime = FileExplorerRuntime.snapshot();
        this.resourceMarketplace = createResourceMarketplace();
        BrowserLaunchSession.addAuthStateListener(authStateListener);
        BrowserLaunchSession.addTicketListener(ticketListener);
        BrowserLaunchSession.addSessionExpiryListener(sessionExpiryListener);
        installCollaboration(remotelyClient == null ? null : remotelyClient.collaborationRuntime());
        observeAuthentication(false);
        if (serverApi instanceof BrowserRemotelyServerApi browserApi) observationRegistration = browserApi.observeNamespaces(this::observationNamespace);
        installFileExplorerRuntime();
        FileEditorScreen.setEditorDecorationBinder(this::bindEditorDecoration);
        FileExplorerProviders.installDescriptorResolver(this, (type, credentials, serverId) -> {
            if ("COLLABORATION".equalsIgnoreCase(type)) {
                CollaborationGuestTarget guest = collaborationGuest(serverId);
                return guest == null ? RemoteFileSystemProvider.unavailable() : guest.files();
            }
            if (!authenticated() || serverId == null || serverId.isBlank() || !supportedServerBackend(type)) {
                return RemoteFileSystemProvider.unavailable();
            }
            BrowserRemotelyServerApi browserApi = browserApi();
            if (browserApi == null) return RemoteFileSystemProvider.unavailable();
            ServerModels.ClientServerView server = new ServerModels.ClientServerView();
            server.identifier = serverId;
            server.name = credentials == null ? null : credentials.get("serverName");
            server.backendType = type;
            return new BrowserServerFileSystemProvider(this, browserApi, capabilities(server), server);
        });
    }

    public void installCollaboration(ServerCollaborationRuntime runtime) {
        if (closed || remotelyClient != null && remotelyClient.collaborationRuntime() != runtime) return;
        if (collaborationRuntime == runtime) return;
        if (collaborationRuntime != null) collaborationRuntime.removeListener(collaborationChanged);
        collaborationRuntime = runtime;
        if (runtime != null) runtime.addListener(collaborationChanged);
    }

    @Override
    public CollaborationGuestTarget collaborationGuest(Object value) {
        if (collaborationRuntime == null || !authenticated()) return null;
        if (!(value instanceof String) && remotelyClient != null && remotelyClient.collaboration() != null) {
            return remotelyClient.collaboration().guest(value);
        }
        if (value instanceof ServerDetailsTarget target) value = target.value();
        String id = value instanceof String text ? text : serverId(asServerView(value));
        var access = collaborationRuntime.guest(id);
        Object target = access == null || access.authorization() == null ? null : collaborationRuntime.guests().get(access.authorization().sessionId());
        return target instanceof CollaborationGuestTarget guest && guest.active() ? guest : null;
    }

    @Override
    public ServerCollaborationSettingsProvider collaborationSettings(Object value) {
        ServerModels.ClientServerView server = serverView(value);
        if (value instanceof Server registered && "HOSTED".equals(registered.kind())
                || server != null && "RESTUDIO".equalsIgnoreCase(browserBackendType(server))) {
            return ServerCollaborationSettingsProvider.unavailable("Manage Reactor Access In Server Access");
        }
        CollaborationComposition composition = collaboration();
        if (directServer(server) || value instanceof Server registered && "SSH".equals(registered.kind())) {
            BrowserRemoteHosts hosts = directHosts();
            var workspace = hosts == null ? null : server == null ? hosts.collaborationWorkspace((Server) value) : hosts.workspace(server);
            if (composition == null || workspace == null) return ServerCollaborationSettingsProvider.unavailable("Connect To This SSH Server To Manage Sharing");
            return workspace.collaborationSettings(composition,
                    () -> application.hostActionHandler().persistentStore("ssh.collaboration." + workspace.serverView().identifier));
        }
        if (server == null && value instanceof Server registered) {
            BrowserRemotelyServerApi api = browserApi();
            if (api == null || composition == null || !registered.ownerId().equals(currentSubjectId()) || !"HOSTED".equals(registered.kind())) {
                return ServerCollaborationSettingsProvider.unavailable("Open This Server On Its Host To Prepare Sharing");
            }
            List<ServerModels.ClientServerView> matches = api.cachedServers().stream()
                    .filter(candidate -> registered.sourceId().equals(serverId(candidate))).toList();
            if (matches.size() != 1) return ServerCollaborationSettingsProvider.unavailable("Refresh Your Servers And Try Again");
            server = matches.getFirst();
        }
        if (composition == null || server == null || shared(server) || demo() || !authenticated()
                || !"RESTUDIO".equalsIgnoreCase(browserBackendType(server)) || serverId(server).isBlank()) {
            return ServerCollaborationSettingsProvider.unavailable();
        }
        String source = serverId(server);
        String account = composition.accountAuthority().get();
        if (account == null || account.isBlank()) return ServerCollaborationSettingsProvider.unavailable();
        composition.owner(source, server);
        HostedShare previous = hostedShares.get(source);
        String identity = hostedIdentity(server);
        if (previous == null || !previous.account().equals(account) || !previous.identity().equals(identity)) {
            if (previous != null) {
                hostedShares.remove(source);
                composition.runtime().unbind(source);
            }
            BrowserRemotelyServerApi api = browserApi();
            if (api == null || remotelyClient == null) return ServerCollaborationSettingsProvider.unavailable();
            if (hostedFilesTransport == null) hostedFilesTransport = new BrowserCollaborationFilesTransport(api.transport());
            Object token = new Object();
            ServerUiCapabilityProvider provider = capabilities(server);
            CapabilityCollaborationExecution execution = new CapabilityCollaborationExecution(CollaborationServerSources.from(provider, server),
                    new BrowserServerFileSystemProvider(this, api, provider, server),
                    new HostedCollaborationFiles(source, hostedFilesTransport),
                    new HostedCollaborationControls(source, hostedFilesTransport::request), new BrowserCollaborationConsole(api, source),
                    (authorization, action, path) -> {
                        HostedShare current = hostedShares.get(source);
                        if (closed || current == null || current.token() != token || !authenticated()
                                || !account.equals(composition.accountAuthority().get()) || !composition.runtime().isCurrent(authorization)) {
                            throw new SecurityException("The Shared Server Connection Changed");
                        }
                    }, remotelyClient.getComposition().clock(), scheduler) {
                @Override protected boolean diagnosticsEnabled() { return "https://dev.restudiomc.net/api".equals(BrowserLaunchSession.apiBaseUrl()); }
            };
            HostedShare owner = new HostedShare(account, identity, token, execution);
            hostedShares.put(source, owner);
            api.addInstanceChangeListener(hostedShares, hostedInventoryChanged);
            composition.runtime().bind(new Registration(source, "HOSTED", serverName(server)), execution).whenComplete((bound, failure) -> {
                if (failure != null) execute(() -> {
                    hostedShares.remove(source, owner);
                    if (hostedShares.isEmpty()) api.removeInstanceChangeListener(hostedShares, hostedInventoryChanged);
                });
            });
        }
        return new ServerCollaborationSettingsProvider(composition.runtime(), source);
    }

    private void clearHostedShares() {
        List<String> sources = List.copyOf(hostedShares.keySet());
        hostedShares.clear();
        if (collaborationRuntime != null) sources.forEach(collaborationRuntime::unbind);
        BrowserRemotelyServerApi api = browserApi();
        if (api != null) api.removeInstanceChangeListener(hostedShares, hostedInventoryChanged);
        if (closed && hostedFilesTransport != null) {
            hostedFilesTransport.close();
            hostedFilesTransport = null;
        }
    }

    private void validateHostedShares(BrowserRemotelyServerApi.ManagerSnapshot snapshot) {
        if (snapshot == null || closed) return;
        Map<String, ServerModels.ClientServerView> inventory = new LinkedHashMap<>();
        snapshot.instances().forEach(server -> inventory.put(serverId(server), server));
        List<String> invalid = new ArrayList<>();
        hostedShares.forEach((source, owner) -> {
            ServerModels.ClientServerView server = inventory.get(source);
            if (server == null || !owner.identity().equals(hostedIdentity(server))) invalid.add(source);
        });
        invalid.forEach(source -> {
            hostedShares.remove(source);
            if (collaborationRuntime != null) collaborationRuntime.unbind(source);
        });
        if (hostedShares.isEmpty() && browserApi() != null) browserApi().removeInstanceChangeListener(hostedShares, hostedInventoryChanged);
    }

    private static String hostedIdentity(ServerModels.ClientServerView server) {
        return serverId(server) + '\u0000' + Objects.toString(server.uuid, "") + '\u0000'
                + browserBackendType(server) + '\u0000' + Objects.toString(server.nodeName, "");
    }

    private record HostedShare(String account, String identity, Object token, CapabilityCollaborationExecution execution) { }
    private record GuestInventory(ServerModels.ClientServerView view, ServerState state) { }

    private static boolean shared(Object value) {
        return CollaborationComposition.isGuest(value);
    }

    @Override
    public CollaborationComposition collaboration() {
        return remotelyClient == null ? null : remotelyClient.collaboration();
    }

    @Override
    public Object collaborationTarget(Server registered) {
        CollaborationComposition composition = collaboration();
        if (registered != null && "SSH".equals(registered.kind()) && composition != null && registered.ownerId().equals(composition.accountSubject().get())) {
            BrowserRemoteHosts hosts = directHosts();
            var workspace = hosts == null ? null : hosts.collaborationWorkspace(registered);
            return workspace == null ? null : workspace.serverView();
        }
        BrowserRemotelyServerApi api = browserApi();
        HostContext context = new HostContext(hostGeneration, currentSubjectId());
        String authority = BrowserLaunchSession.authorityKey();
        if (registered == null || !"HOSTED".equals(registered.kind()) || composition == null || api == null || !isCurrent(context)
                || context.subjectId().isBlank() || !context.subjectId().equals(composition.accountSubject().get())
                || authority.isBlank() || !authority.equals(observedCollaborationAuthority)
                || observationRegistration == null || !observationRegistration.current()) return null;
        long generation = terminalInventoryGeneration;
        List<ServerModels.ClientServerView> inventory = api.cachedServers();
        ServerModels.ClientServerView selected = null;
        for (ServerModels.ClientServerView candidate : inventory) {
            if ((!registered.id().equals(candidate.identifier) && !registered.id().equals(candidate.uuid))
                    || (!registered.sourceId().equals(candidate.identifier) && !registered.sourceId().equals(candidate.uuid))) continue;
            if (selected != null) return null;
            selected = candidate;
        }
        if (selected == null || selected.identifier == null || selected.identifier.isBlank() || selected.uuid == null || selected.uuid.isBlank()
                || !"RESTUDIO".equalsIgnoreCase(selected.backendType) || !"RESTUDIO".equalsIgnoreCase(browserBackendType(selected)) || shared(selected)) return null;
        TerminalOwner source = terminalSources.get(selected.identifier);
        return source != null && source.source().equals(TerminalSource.selected(selected)) && currentTerminalSource(selected.identifier, source)
                && generation == terminalInventoryGeneration && api.cachedServers() == inventory && isCurrent(context)
                && authority.equals(BrowserLaunchSession.authorityKey()) && composition == collaboration()
                && context.subjectId().equals(composition.accountSubject().get()) ? selected : null;
    }

    @Override
    public String collaborationServiceId(Object target) {
        if (closed || !authenticated() || shared(target)) return "";
        ServerModels.ClientServerView server = serverView(target);
        return server == null || !"RESTUDIO".equalsIgnoreCase(browserBackendType(server)) ? "" : Objects.toString(server.uuid, "");
    }

    @Override
    public CollaborationService collaborationService(Object target) {
        String id = collaborationServiceId(target);
        if (id.isBlank() || serverApi == null || serverApi.reactorSessions() == null) return null;
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) return null;
        try { return serverApi.reactorSessions().collaboration(serverId(server), id); }
        catch (IllegalStateException unavailable) { return null; }
    }

    @Override
    public BrowserApplicationHost application() {
        return application;
    }

    RemotelyServerApi serverApi() {
        return serverApi;
    }

    @Override
    public ServerDetailsTarget detailsTarget(Object value) {
        CollaborationGuestTarget guest = collaborationGuest(value);
        if (guest != null) return guest;
        if (value instanceof ServerDetailsTarget target) return target;
        ServerModels.ClientServerView server = serverView(value);
        return server == null ? ServerDetailsTarget.unavailable(value) : new ClientServerDetailsTarget(server);
    }

    @Override
    public ServerScreenHost.ServerIdentity identity(Object value) {
        ServerModels.ClientServerView server = serverView(value);
        if (server == null) return ServerScreenHost.super.identity(value);
        String backend = browserBackendType(server);
        return new ServerScreenHost.ServerIdentity(serverId(server), serverName(server), backend, "", true,
                "LOCAL".equalsIgnoreCase(backend), server.isInstalling);
    }

    public void close() {
        if (observationRegistration != null) { observationRegistration.close(); observationRegistration = null; }
        BrowserLaunchSession.removeAuthStateListener(authStateListener);
        BrowserLaunchSession.removeTicketListener(ticketListener);
        BrowserLaunchSession.removeSessionExpiryListener(sessionExpiryListener);
        closed = true;
        clearHostedShares();
        if (collaborationRuntime != null) collaborationRuntime.removeListener(collaborationChanged);
        collaborationRuntime = null;
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi != null) browserApi.removeManagerPollingOwner(this);
        if (resourceGateway != null) resourceGateway.close();
        clearBrowserSessionState();
        sessionExpiryNotified = false;
        authenticationObserved = false;
        observedAuthenticated = false;
        observedSubjectId = "";
        observedTicket = "";
        FileExplorerProviders.restore(previousFileExplorerProviders);
        FileExplorerRuntime.restore(previousFileExplorerRuntime);
        FileEditorScreen.setEditorDecorationBinder(null);
    }

    @Override
    public Async<ExternalOpenResult> openExternal(String url) {
        return ExternalOpenResult.open(() -> application.hostActionHandler().openBrowserAsync(url));
    }

    @Override
    public ServerUiCapabilityProvider capabilities(ServerModels.ClientServerView server) {
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            return hosts == null ? ServerUiCapabilityProvider.unavailable() : hosts.capabilities(server);
        }
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) return guest.capabilities();
        if (shared(server)) return ServerUiCapabilityProvider.unavailable();
        if (serverApi instanceof BrowserRemotelyServerApi && (observationRegistration == null || !observationRegistration.current())) return ServerUiCapabilityProvider.unavailable();
        String serverId = serverId(server);
        if (serverId.isBlank() || serverApi == null) return ServerUiCapabilityProvider.unavailable();
        TerminalOwner source = terminalSources.get(serverId);
        if (source == null) {
            terminalInventory();
            return ServerUiCapabilityProvider.unavailable();
        }
        ServerUiCapabilityProvider provider = capabilityProviders.get(serverId);
        if (provider != null) return provider;
        RemotelyServerApi.ObservationNamespace admitted = serverApi.observationNamespace(serverId).orElse(null);
        if (admitted == null) return ServerUiCapabilityProvider.unavailable();
        source = terminalSources.get(serverId);
        if (source == null) return ServerUiCapabilityProvider.unavailable();
        provider = ServerUiCapabilityProvider.api(serverApi, flowManager(), admitted.namespace());
        capabilityProviders.put(serverId, provider);
        ServerUiCapabilityProvider selected = provider;
        long association = source.association();
        provider.addCapabilityListener(() -> terminalCapabilityChanged(serverId, selected, association, server));
        provider.refresh(server);
        return provider;
    }

    Optional<RemotelyServerApi.ObservationNamespace> observationNamespace(BrowserRemotelyServerApi api, String targetId, List<String> authority) {
        observeAuthentication(true);
        if (closed || serverApi != api || observationRegistration == null || !observationRegistration.current()
                || !authenticated() || targetId == null) return Optional.empty();
        TerminalOwner source = terminalSources.get(targetId);
        if (source == null) return Optional.empty();
        if (source.namespace() != null) return Optional.of(source.namespace());
        List<String> namespace = new ArrayList<>(authority);
        namespace.add(Long.toString(hostGeneration));
        namespace.add(source.source().identifier());
        namespace.add(source.source().uuid());
        namespace.add(source.source().backend());
        namespace.add(Long.toString(source.association()));
        RemotelyServerApi.ObservationNamespace admitted = new RemotelyServerApi.ObservationNamespace(namespace, targetId);
        terminalSources.put(targetId, new TerminalOwner(source.source(), source.association(), source.transport(), admitted));
        return Optional.of(admitted);
    }

    private Async<Void> terminalInventory() {
        if (terminalInventory != null) return terminalInventory;
        BrowserRemotelyServerApi api = browserApi();
        if (api == null || !authenticated()) return Async.failed(new SecurityException("The Browser Session Has Ended"));
        HostContext context = captureContext();
        long expected = terminalInventoryGeneration;
        Async<Void> result = Async.pending();
        terminalInventory = result;
        api.getServers().whenComplete((servers, failure) -> execute(() -> {
            if (!isCurrent(context)) { result.fail(new Async.Cancellation()); return; }
            if (failure != null) { result.fail(failure); return; }
            if (expected == terminalInventoryGeneration) retainTerminalSources(servers);
            result.complete(null);
        }));
        return result;
    }

    private void retainTerminalSources(List<ServerModels.ClientServerView> servers) {
        terminalInventoryGeneration++;
        if (resourceSessions != null) resourceSessions.retain(servers);
        Map<String, TerminalSource> selections = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        List<ServerUiCapabilityProvider> retired = new ArrayList<>();
        for (ServerModels.ClientServerView server : servers) {
            String id = serverId(server);
            if (id.isBlank()) continue;
            TerminalSource selected = TerminalSource.selected(server);
            TerminalSource previous = selections.putIfAbsent(id, selected);
            if (previous != null && !previous.equals(selected)) ambiguous.add(id);
        }
        ambiguous.forEach(selections::remove);
        for (Map.Entry<String, TerminalSource> entry : selections.entrySet()) {
            String id = entry.getKey();
            TerminalSource selected = entry.getValue();
            TerminalOwner previous = terminalSources.get(id);
            if (previous != null && previous.source().equals(selected)) continue;
            terminalSources.put(id, new TerminalOwner(selected, ++terminalAssociation, null, null));
            ServerUiCapabilityProvider provider = capabilityProviders.remove(id);
            if (provider != null) retired.add(provider);
        }
        for (String id : new ArrayList<>(terminalSources.keySet())) {
            if (selections.containsKey(id)) continue;
            terminalSources.remove(id);
            ServerUiCapabilityProvider provider = capabilityProviders.remove(id);
            if (provider != null) retired.add(provider);
        }
        retired.forEach(ServerUiCapabilityProvider::invalidate);
    }

    private void retireTerminalSources() {
        terminalSources.clear();
        terminalInventory = null;
        terminalInventoryGeneration++;
        List<ServerUiCapabilityProvider> retired = new ArrayList<>(capabilityProviders.values());
        capabilityProviders.clear();
        retired.forEach(ServerUiCapabilityProvider::invalidate);
    }

    private void terminalCapabilityChanged(String id, ServerUiCapabilityProvider provider, long association, ServerModels.ClientServerView server) {
        if (closed || capabilityProviders.get(id) != provider) return;
        TerminalOwner source = terminalSources.get(id);
        if (source == null || source.association() != association) return;
        ServerUiCapabilityProvider.Observation observation = provider.admittedObservation(server).orElse(null);
        if (observation == null) return;
        RemotelyServerApi.CapabilityAvailability action = observation.inventory().action("console.terminal");
        if (!action.supported()) return;
        String transport = Objects.toString(action.transport(), "");
        if (Objects.equals(source.transport(), transport)) return;
        if (source.transport() == null) {
            terminalSources.put(id, new TerminalOwner(source.source(), association, transport, source.namespace()));
            return;
        }
        terminalSources.put(id, new TerminalOwner(source.source(), ++terminalAssociation, transport, null));
        capabilityProviders.remove(id, provider);
        provider.invalidate();
        notifyBrowserListeners(instanceChangeListeners);
    }

    @Override
    public boolean supportsDevelopment(Object target) {
        ServerModels.ClientServerView server = serverView(target);
        if (shared(target) || !serverActionAvailability(server, Action.DEVELOPMENT).available()) return false;
        String serverId = serverId(server);
        if (serverId.isBlank() || browserApi() == null || !authenticated()) return false;
        resolveDevelopmentBinding(server, null);
        String key = developmentKey(serverId);
        DeveloperCapabilityProvider provider = developerProviders.get(key);
        DeveloperCapabilityProvider.Workspace.Binding binding = developerBindings.get(key);
        CapabilityDescriptor capability = provider == null ? null : provider.capability(CapabilityIds.DEVELOPER);
        CapabilityDescriptor files = provider == null ? null : provider.capability(CapabilityIds.FILES);
        return binding != null && capability != null && capability.available() && files != null && files.available();
    }

    @Override
    public Async<String> connectionInfo(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.connectionInfo();
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) return Async.completed("");
        if (server.fullDomain != null && !server.fullDomain.isBlank()) return Async.completed(server.fullDomain);
        if (server.ipAlias != null && !server.ipAlias.isBlank()) return Async.completed(withPort(server.ipAlias, server.port));
        if (server.subdomain != null && !server.subdomain.isBlank()) return Async.completed(server.subdomain);
        if (server.ip == null || server.ip.isBlank()) return Async.completed("");
        return Async.completed(withPort(server.ip, server.port));
    }

    @Override
    public boolean supportsReProxy(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        return guest != null && guest.controllerAvailable() && guest.capabilities().action("proxy.status").available();
    }

    @Override
    public boolean isReProxyForwarded(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null && guest.controllerAvailable()) return guest.proxySettings().forwarded();
        if (!supportsReProxy(target)) return false;
        try {
            Connection connection = ReProxyManager.connectionForServer(serverId(serverView(target)));
            return connection != null && ReProxyManager.isForwarded(connection.id());
        } catch (IllegalStateException ignored) {
            return false;
        }
    }

    @Override
    public void refreshReProxy(Object target, Runnable onComplete) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null && guest.controllerAvailable()) { guest.proxySettings().refresh().whenComplete((ignored, failure) -> execute(() -> { if (onComplete != null) onComplete.run(); })); return; }
        if (!supportsReProxy(target) || !isCurrent(captureContext()) || ReProxyManager.accountSummary() != null) {
            if (onComplete != null) onComplete.run();
            return;
        }
        ReProxyManager.refreshSummary().whenComplete((summary, failure) -> execute(() -> {
            if (onComplete != null) onComplete.run();
        }));
    }

    @Override
    public void startReProxy(Object target, Runnable onComplete) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null && guest.controllerAvailable()) { guest.proxySettings().change(true).whenComplete((ignored, failure) -> execute(() -> { if (onComplete != null) onComplete.run(); })); return; }
        if (!supportsReProxy(target)) {
            if (onComplete != null) onComplete.run();
            return;
        }
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) {
            unavailable(Action.NETWORK_LIFECYCLE);
            return;
        }
        startReProxyOperation(server)
                .whenComplete((ignored, failure) -> execute(() -> {
                    if (failure != null) {
                        application.notify("ReProxy Start Failed", failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
                        return;
                    }
                    if (onComplete != null) onComplete.run();
                }));
    }

    @Override
    public void stopReProxy(Object target, Runnable onComplete) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null && guest.controllerAvailable()) { guest.proxySettings().change(false).whenComplete((ignored, failure) -> execute(() -> { if (onComplete != null) onComplete.run(); })); return; }
        if (!supportsReProxy(target)) {
            if (onComplete != null) onComplete.run();
            return;
        }
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) {
            unavailable(Action.NETWORK_LIFECYCLE);
            return;
        }
        stopReProxyOperation(server)
                .whenComplete((ignored, failure) -> execute(() -> {
                    if (failure != null) {
                        application.notify("ReProxy Stop Failed", failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
                        return;
                    }
                    if (onComplete != null) onComplete.run();
                }));
    }

    @Override
    public ServerUiCapabilityProvider.Availability healthRepairAvailability(ServerModels.ClientServerView server, String repair) {
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
            return workspace != null && workspace.supportsRepair(repair) ? ServerUiCapabilityProvider.Availability.supported()
                    : ServerUiCapabilityProvider.Availability.missing("The SSH Controller Does Not Offer This Repair");
        }
        return ServerUiCapabilityProvider.Availability.missing("Server Repair Is Unavailable In The Browser");
    }

    @Override
    public Async<ServerScreenHost.ServerMetrics> metrics(RemotelyServerApi api, Object target) {
        if (shared(target)) return ServerScreenHost.super.metrics(api, target);
        ServerModels.ClientServerView server = serverView(target);
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
            return workspace == null ? Async.failed(new Async.Cancellation()) : workspace.metrics();
        }
        HostContext context = captureContext();
        BrowserRemotelyServerApi browserApi = browserApi();
        if (!isCurrent(context) || server == null || browserApi == null || serverId(server).isBlank()) {
            return Async.failed(new UnsupportedOperationException("Server Statistics Are Unavailable"));
        }
        return browserApi.resourceUsage(serverId(server)).thenApply(stats -> {
            if (!isCurrent(context)) return emptyMetrics(server);
            if (stats == null) {
                return clearMetrics(server);
            }
            long limit = stats.memoryLimitBytes() > 0 ? stats.memoryLimitBytes() : memoryLimit(server);
            refreshPlayerMetrics(server, browserApi, context);
            PlayerMetrics players = playerMetrics.getOrDefault(serverId(server), new PlayerMetrics(0, 0));
            return new ServerScreenHost.ServerMetrics(stats.uptimeMs(), stats.cpuPercent(),
                stats.memoryBytes(), limit, players.players(), players.maxPlayers());
        }).exceptionally(failure -> {
            if (!isCurrent(context)) return emptyMetrics(server);
            if (isSessionExpired(failure)) {
                notifySessionExpired();
            }
            return clearMetrics(server);
        });
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> localServers() {
        return Async.failed(new UnsupportedOperationException("Local Server Inventory Requires A Connected Desktop Host"));
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> restudioServers() {
        return restudioServers(false);
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> restudioServers(boolean allUsers) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi == null || !authenticated()) {
            return Async.completed(List.of());
        }
        String authority = BrowserLaunchSession.authorityKey();
        long selectedGeneration = terminalInventoryGeneration;
        return browserApi.getServers(allUsers).thenApply(servers -> {
            if (!authenticated() || !authority.equals(BrowserLaunchSession.authorityKey())) throw new Async.Cancellation();
            if (selectedGeneration == terminalInventoryGeneration) retainTerminalSources(servers);
            return servers;
        });
    }

    @Override
    public ReStudioAdminClient adminClient() {
        BrowserRemotelyServerApi api = browserApi();
        return api == null ? null : new ReStudioAdminClient(api::adminRequest);
    }

    @Override
    public boolean impersonating() {
        return !BrowserLaunchSession.impersonationToken().isBlank();
    }

    @Override
    public Async<Void> applyImpersonation(ReStudioAdminClient.Impersonation session) {
        return switchAdminSession(session.token());
    }

    @Override
    public Async<Void> endImpersonation() {
        ReStudioAdminClient admin = adminClient();
        Async<Void> stopped = admin == null ? Async.completed(null) : admin.stop();
        return stopped.handle((ignored, failure) -> null).thenCompose(ignored -> switchAdminSession(""));
    }

    private Async<Void> switchAdminSession(String token) {
        Async<Void> result = Async.pending();
        BrowserLaunchSession.impersonationToken(token);
        BrowserLaunchSession.launch(new BrowserLaunchSession.Callback() {
            @Override
            public void ready(BrowserLaunchSession.Metadata metadata) {
                result.complete(null);
            }

            @Override
            public void failed(String message) {
                result.fail(new IllegalStateException(message));
            }
        });
        return result;
    }

    @Override
    public void reloadInstances() {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi == null || closed || !authenticated()) return;
        browserApi.reloadInstances(this);
    }

    @Override
    public void addInstanceChangeListener(Runnable listener) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi == null || listener == null || !instanceChangeListeners.add(listener)) return;
        browserApi.addInstanceChangeListener(this, browserInstanceChangeListener);
    }

    @Override
    public void removeInstanceChangeListener(Runnable listener) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (listener == null || !instanceChangeListeners.remove(listener)) return;
        if (browserApi != null && instanceChangeListeners.isEmpty()) {
            browserApi.removeInstanceChangeListener(this, browserInstanceChangeListener);
        }
    }

    @Override
    public void addNetworkChangeListener(Runnable listener) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi == null || listener == null || !networkChangeListeners.add(listener)) return;
        browserApi.addNetworkChangeListener(this, browserNetworkChangeListener);
    }

    @Override
    public void removeNetworkChangeListener(Runnable listener) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (listener == null || !networkChangeListeners.remove(listener)) return;
        if (browserApi != null && networkChangeListeners.isEmpty()) {
            browserApi.removeNetworkChangeListener(this, browserNetworkChangeListener);
        }
    }

    @Override
    public void addRuntimeChangeListener(Runnable listener) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi == null || listener == null || !runtimeChangeListeners.add(listener)) return;
        browserApi.addRuntimeChangeListener(this, browserRuntimeChangeListener);
    }

    @Override
    public void removeRuntimeChangeListener(Runnable listener) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (listener == null || !runtimeChangeListeners.remove(listener)) return;
        if (browserApi != null && runtimeChangeListeners.isEmpty()) {
            browserApi.removeRuntimeChangeListener(this, browserRuntimeChangeListener);
        }
    }

    @Override
    public List<RemotelyRecentItem> recentRestudioItems() {
        if (remotelyClient == null) {
            return List.of();
        }
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        return config == null ? List.of() : config.getRecentRestudioItems();
    }

    @Override
    public void recordRecentRestudioItem(RemotelyRecentItem item) {
        if (remotelyClient == null) {
            return;
        }
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        if (config != null) {
            config.recordRecentRestudioItem(item);
        }
    }

    @Override
    public void removeRecentRestudioItem(RemotelyRecentItem item) {
        if (remotelyClient == null || item == null) {
            return;
        }
        RemotelyConfigStore config = remotelyClient.getComposition().configManager();
        if (config != null) {
            config.setRecentRestudioItems(config.getRecentRestudioItems().stream()
                    .filter(existing -> !existing.key().equals(item.key()))
                    .toList());
        }
    }

    @Override
    public boolean openRecentRestudioItem(Screen current, RemotelyRecentItem item) {
        BrowserRemotelyServerApi browserApi = browserApi();
        HostContext context = captureContext();
        if (!isCurrent(context) || browserApi == null || item == null || item.serverId().isBlank()) {
            return false;
        }
        browserApi.getServer(item.serverId()).whenComplete((server, failure) -> execute(() -> {
            if (!isCurrent(context)) return;
            if (failure != null || server == null || serverId(server).isBlank()) {
                recentUnavailable(item);
                return;
            }
            if (item.kind() == RemotelyRecentItem.Kind.SERVER) {
                if (!mergeServerScreen(current, server, false)) recentUnavailable(item);
                return;
            }
            FlowManager flowManager = flowManager();
            if (flowManager == null) {
                recentUnavailable(item);
                return;
            }
            int separator = item.path().indexOf(':');
            if (separator <= 0 || separator >= item.path().length() - 1) {
                recentUnavailable(item);
                return;
            }
            recordRecentRestudioItem(item);
            flowManager.openReSyncStudio(serverId(server), server, "", server.name);
            String type = item.path().substring(0, separator).toLowerCase(Locale.ROOT);
            String id = item.path().substring(separator + 1);
            flowManager.openStudioDocument(serverId(server), item.path(), screen -> {
                if (isCurrent(context)) screen.openWorkspaceResource(type, id);
            });
        }));
        return true;
    }

    private void recentUnavailable(RemotelyRecentItem item) {
        removeRecentRestudioItem(item);
        application.notify("Recent Item Unavailable", "The Saved ReStudio Item Was Removed", ReSyncNotificationLevel.ERROR);
    }

    @Override
    public boolean openServerPath(Screen current, String path) {
        return openRecentRestudioPath(current, path);
    }

    @Override
    public boolean authenticated() {
        return !closed && BrowserLaunchSession.authenticated();
    }

    private boolean demo() {
        return BrowserLaunchSession.metadata().demo();
    }

    @Override
    public ServerScreenHost.AccountIdentity accountIdentity() {
        if (closed) return new ServerScreenHost.AccountIdentity(false, "", "Sign In", "steve.png");
        observeAuthentication(true);
        boolean authenticated = authenticated();
        if (!authenticated) {
            return new ServerScreenHost.AccountIdentity(false, "", "Sign In", "steve.png");
        }
        BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
        if (session.demo()) return new ServerScreenHost.AccountIdentity(true, session.subjectId(), "Reactor Demo", "Reactor.png");
        ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
        String subjectId = firstNonBlank(session.subjectId(), provider.userId());
        String displayName = firstNonBlank(session.displayName(), provider.displayName());
        displayName = firstNonBlank(displayName, session.username());
        displayName = firstNonBlank(displayName, provider.username());
        displayName = firstNonBlank(displayName, session.sessionLabel());
        displayName = firstNonBlank(displayName, "Account");
        String avatar = firstNonBlank(session.avatarUrl(), "steve.png");
        return new ServerScreenHost.AccountIdentity(true, subjectId, displayName, avatar);
    }

    @Override
    public Async<Identifier> accountAvatar() {
        HostContext context = captureContext();
        observeAuthentication(true);
        if (!isCurrent(context)) return Async.completed(null);
        BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
        if (session.demo()) return Async.completed(null);
        String ticket = BrowserLaunchSession.ticket();
        boolean subjectUpgradeable = context.subjectId().isBlank();
        ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
        return provider.getAccount().thenCompose(account -> {
            String responseSubjectId = account == null || account.id == null ? "" : account.id;
            if (!isCurrentAccountResponse(context, ticket, responseSubjectId, subjectUpgradeable)) return Async.completed(null);
            if (account != null) {
                BrowserLaunchSession.updateAccountMetadata(account.id, account.username, account.displayName, account.email, account.avatarUrl, session.sessionLabel());
            }
            if (!isCurrentAccountResponse(context, ticket, responseSubjectId, subjectUpgradeable)) return Async.completed(null);
            if (subjectUpgradeable && !responseSubjectId.isBlank()) adoptAccountSubject(ticket, responseSubjectId);
            BrowserLaunchSession.Metadata updated = BrowserLaunchSession.metadata();
            return provider.loadAvatarId(firstNonBlank(updated.subjectId(), provider.userId()), updated.avatarUrl()).exceptionally(ignored -> {
                if (!isCurrentAccountResponse(context, ticket, responseSubjectId, subjectUpgradeable)) return null;
                String avatar = BrowserLaunchSession.metadata().avatarUrl();
                return avatar.isBlank() ? null : application.registerRemoteImage(avatar);
            });
        }).exceptionally(ignored -> {
            if (!isCurrentAccountResponse(context, ticket, "", false)) return null;
            String avatar = BrowserLaunchSession.metadata().avatarUrl();
            return avatar.isBlank() ? null : application.registerRemoteImage(avatar);
        });
    }

    @Override
    public ServerScreenHost.EnvironmentNotice environmentNotice() {
        if (!BrowserLaunchSession.metadata().demo()) return ServerScreenHost.super.environmentNotice();
        String description = "Shared Server. Sample Players And Plugins. Configuration Saves Stay In Your Preview";
        return new ServerScreenHost.EnvironmentNotice("Reactor Demo", description, "Reactor.png");
    }

    @Override
    public void addAuthStateListener(Runnable listener) {
        BrowserLaunchSession.addAuthStateListener(listener);
    }

    @Override
    public void removeAuthStateListener(Runnable listener) {
        BrowserLaunchSession.removeAuthStateListener(listener);
    }

    @Override
    public ServerIconProvider iconProvider() {
        return iconProvider;
    }

    @Override
    public Object iconTarget(ServerModels.ClientServerView server) {
        return server;
    }

    @Override
    public ServerScreenHost.NetworkJobView latestNetworkJob(ServerScreenHost.NetworkView network) {
        return null;
    }

    @Override
    public Async<List<ServerScreenHost.HostView>> remoteHosts() {
        BrowserRemoteHosts hosts = directHosts();
        return hosts == null ? Async.completed(List.of()) : hosts.hosts();
    }

    @Override
    public DirectControllerLink.Diagnostics directHostDiagnostics(ServerScreenHost.HostView host) {
        BrowserRemoteHosts hosts = directHosts();
        return hosts == null || host == null ? null : hosts.diagnostics(host.id());
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> hostServers(ServerScreenHost.HostView host) {
        BrowserRemoteHosts hosts = directHosts();
        return hosts == null || host == null ? Async.completed(List.of()) : hosts.servers(host.id());
    }

    @Override public List<ServerModels.ClientServerView> connectedSshTerminalServers() {
        BrowserRemoteHosts hosts = directHosts();
        return hosts == null ? List.of() : hosts.terminalServers();
    }

    private BrowserRemoteHosts directHosts() {
        BrowserRemotelyServerApi api = browserApi();
        if (remoteHosts != null && !remoteHosts.active()) clearDirectHosts();
        if (closed || api == null || !BrowserRemoteHosts.authorized(BrowserLaunchSession.authorityKey())) return null;
        if (remoteHosts == null) {
            BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
            remoteHosts = new BrowserRemoteHosts(api, scheduler, application.hostActionHandler().persistentStore("ssh-host-labels")
                    .namespace(BrowserLaunchSession.backendOrigin()).namespace(session.subjectId()), application.hostActionHandler());
        }
        return remoteHosts;
    }

    private static boolean directServer(ServerModels.ClientServerView server) {
        return server != null && BrowserRemoteHosts.SERVER_TYPE.equals(server.backendType);
    }

    @Override public AsyncServerScheduleFeature sshSchedules(ServerModels.ClientServerView server) {
        BrowserRemoteHosts hosts = directServer(server) ? directHosts() : null;
        var workspace = hosts == null ? null : hosts.workspace(server);
        return workspace == null ? null : workspace.schedules();
    }

    @Override public BackupSettingsProvider sshBackups(ServerModels.ClientServerView server, RemoteServerConfigurationTarget draft) {
        BrowserRemoteHosts hosts = directHosts();
        BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
        return workspace == null ? ServerScreenHost.super.sshBackups(server, draft) : workspace.backups(draft);
    }

    BrowserRemoteHosts.Workspace worldMapWorkspace(ServerModels.ClientServerView server) {
        if (!directServer(server)) return null;
        BrowserRemoteHosts hosts = directHosts();
        return hosts == null ? null : hosts.workspace(server);
    }

    private void clearDirectHosts() {
        if (remoteHosts == null) return;
        remoteHosts.close();
        remoteHosts = null;
    }

    @Override public boolean browserSshHostSetup() { return true; }

    @Override
    public Async<byte[]> selectSshHostKey() {
        int max = 128 * 1024;
        return application.hostActionHandler().selectFiles(1, max, max).thenApply(files -> files.isEmpty() ? new byte[0] : files.getFirst().bytes());
    }

    @Override
    public Async<ServerScreenHost.HostView> setupSshHost(ServerScreenHost.RemoteHostDraft draft, byte[] key, boolean approveDefaultRoot,
                                                        BiConsumer<String, Runnable> confirm, Consumer<String> status) {
        BrowserRemoteHosts hosts = directHosts();
        if (hosts == null) {
            Arrays.fill(key, (byte) 0);
            return Async.failed(new SecurityException("Sign In To Connect An SSH Host"));
        }
        return hosts.setup(draft, key, approveDefaultRoot, confirm, status);
    }

    @Override
    public void forgetSshHostFingerprint(String address, int port) {
        BrowserRemoteHosts hosts = directHosts();
        if (hosts == null) throw new SecurityException("Sign In To Manage SSH Hosts");
        hosts.forgetSshHostFingerprint(address, port);
    }

    @Override
    public Async<NetworkView> networkForServer(Object target) {
        ServerModels.ClientServerView server = serverView(target);
        if (demo() || !authenticated() || server == null || directServer(server) || collaborationGuest(target) != null) return Async.completed(null);
        BrowserRemotelyServerApi api = browserApi();
        List<NetworkView> views = api == null ? null : api.cachedNetworks();
        if (views == null) return ServerScreenHost.super.networkForServer(target);
        String id = serverId(server);
        return Async.completed(views.stream().filter(view -> view.members().contains(id)).findFirst().orElse(null));
    }

    @Override
    public Async<List<ServerScreenHost.NetworkView>> networks() {
        if (demo()) return Async.completed(List.of());
        BrowserRemotelyServerApi browserApi = browserApi();
        return browserApi == null || !authenticated() ? Async.completed(List.of()) : browserApi.getNetworks();
    }

    @Override
    public Async<List<ServerScreenHost.GroupView>> groups(String context) {
        if (remotelyClient == null || !(remotelyClient.getComposition().configManager() instanceof BrowserRemotelyConfigStore config)) {
            return Async.completed(List.of());
        }
        return Async.completed(config.getInstanceGroupViews(context));
    }

    @Override
    public Async<List<ServerScreenHost.PlanView>> reactorPlans() {
        if (demo()) return Async.completed(List.of());
        BrowserRemotelyServerApi browserApi = browserApi();
        return browserApi == null ? Async.completed(List.of()) : browserApi.getPlans().thenApply(plans -> plans == null ? List.of()
                : plans.stream().filter(Objects::nonNull).map(plan -> new ServerScreenHost.PlanView(
                        plan.id, plan.name, plan.memoryMb, plan.diskMb, plan.cpuPercent, plan.priceCents)).toList());
    }

    @Override
    public Async<Void> saveServerOrder(String context, List<String> serverIds) {
        if (remotelyClient != null && remotelyClient.getComposition().configManager() instanceof BrowserRemotelyConfigStore config) {
            config.setInstanceOrder(context, serverIds == null ? List.of() : serverIds);
        }
        return Async.completed(null);
    }

    @Override
    public Async<Void> saveGroup(String context, ServerScreenHost.GroupView group) {
        if (remotelyClient != null && remotelyClient.getComposition().configManager() instanceof BrowserRemotelyConfigStore config
                && group != null) {
            List<ServerScreenHost.GroupView> groups = new ArrayList<>(config.getInstanceGroupViews(context));
            groups.removeIf(value -> Objects.equals(value.id(), group.id()));
            if (!group.members().isEmpty()) groups.add(group);
            config.setInstanceGroupViews(context, groups);
        }
        return Async.completed(null);
    }

    @Override
    public Async<Void> saveConfiguredGroups(String context, List<ServerScreenHost.GroupView> requested) {
        if (remotelyClient != null && remotelyClient.getComposition().configManager() instanceof BrowserRemotelyConfigStore config) {
            List<ServerScreenHost.GroupView> groups = requested == null ? List.of() : requested.stream()
                    .filter(Objects::nonNull)
                    .filter(group -> !group.members().isEmpty())
                    .map(group -> new ServerScreenHost.GroupView(group.id().isBlank() ? UUID.randomUUID().toString() : group.id(), group.name(), group.members()))
                    .toList();
            config.setInstanceGroupViews(context, groups);
        }
        return Async.completed(null);
    }

    @Override
    public Async<Void> serverAction(ServerModels.ClientServerView server, String action) {
        if (directServer(server)) return Async.failed(new UnsupportedOperationException("This Action Is Unavailable For The Direct Controller"));
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if ("hide".equals(normalized)) {
            RemotelyConfigStore config = configStore();
            if (config != null) {
                String id = serverId(server);
                if (!id.isBlank()) config.hideRestudioServer(id);
                if (server != null && server.name != null && !server.name.isBlank()) config.hideRestudioServer(server.name);
            }
            return Async.completed(null);
        }
        return switch (normalized) {
            case "duplicate" -> duplicateOperation(server);
            case "trash" -> Async.failed(new UnsupportedOperationException("Hosted Server Trash Is Unavailable"));
            case "delete" -> deleteOperation(server);
            case "install-resync", "provision-resync" -> capabilityOperation(server, "resync.provision",
                    () -> serverApi.provisionReSync(serverId(server)).thenApply(ignored -> null));
            case "update-resync" -> capabilityOperation(server, "resync.update",
                    () -> serverApi.updateReSync(serverId(server)).thenApply(ignored -> null));
            default -> Async.failed(new UnsupportedOperationException("Server Action Is Unavailable"));
        };
    }

    @Override
    public Async<Void> customizeIcon(ServerModels.ClientServerView server, ServerScreenHost.HostView host,
                                     Identifier icon, Runnable onComplete) {
        if (server == null || serverId(server).isBlank() || icon == null) {
            return Async.failed(new IllegalArgumentException("Server Icon Is Unavailable"));
        }
        HostContext context = captureContext();
        Runnable guardedCompletion = onComplete == null ? null : () -> {
            if (isCurrent(context)) onComplete.run();
        };
        return new ServerIconManager(iconProvider).customizeIcon(server, host, icon, guardedCompletion);
    }

    @Override
    public void openIconCustomizer(Screen current, ServerModels.ClientServerView server,
                                   ServerScreenHost.HostView host, Runnable onComplete) {
        if (current == null || server == null || serverId(server).isBlank()) {
            unavailable(Action.CUSTOMIZE_ICON);
            return;
        }
        ServerIconManager iconManager = new ServerIconManager(iconProvider);
        List<Identifier> icons = iconManager.loadIconAssetIds();
        if (icons.isEmpty()) {
            application.notify("Icon Customizer Unavailable", "Icon Assets Are Unavailable", ReSyncNotificationLevel.WARN);
            return;
        }
        HostContext context = captureContext();
        if (!isCurrent(context)) return;
        List<Integer> tints = iconManager.loadIconTints();
        Runnable guardedCompletion = onComplete == null ? null : () -> {
            if (isCurrent(context)) onComplete.run();
        };
        MinecraftAssetsSettingsProvider.Settings minecraftAssetSettings =
                configStore() instanceof MinecraftAssetsSettingsProvider.Settings settings ? settings : null;
        IconCustomizerWidget popup = IconCustomizerWidget.selecting("Icon Customizer", icons, tints,
                application.getGameAssets(), new BrowserMinecraftAssetsSettingsProvider(minecraftAssetSettings), selection -> {
            if (!isCurrent(context)) return;
            ServerIconProvider.Customization customization = new ServerIconProvider.Customization(selection.image(), selection.tint(), selection.rendered());
            iconManager.customizeIcon(server, host, customization, guardedCompletion).whenComplete((ignored, failure) -> execute(() -> {
                if (!isCurrent(context) || failure == null) return;
                application.notify("Icon Customizer Unavailable", failureMessage(failure), ReSyncNotificationLevel.WARN, failure);
            }));
        });
        current.addDrawableChild(popup);
        popup.show();
    }

    @Override
    public Async<Void> hostAction(ServerScreenHost.HostView host, String action) {
        BrowserRemoteHosts hosts = directHosts();
        if (hosts == null || host == null || !BrowserRemoteHosts.HOST_TYPE.equals(host.type())) {
            return Async.failed(new IllegalStateException("Remote Host Is Unavailable"));
        }
        return switch (action) {
            case "connect", "connect-controller", "test" -> hosts.connect(host.id());
            case "delete" -> hosts.revoke(host.id());
            default -> Async.failed(new UnsupportedOperationException("Remote Host Action Is Unavailable"));
        };
    }

    @Override
    public Async<ServerScreenHost.HostView> saveRemoteHost(ServerScreenHost.RemoteHostDraft draft) {
        return Async.failed(new UnsupportedOperationException("Remote Host Configuration Requires A Connected Desktop Host"));
    }

    @Override
    public Async<Void> networkAction(ServerScreenHost.NetworkView network, String action) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi == null || network == null || network.id().isBlank()) {
            return Async.failed(new IllegalArgumentException("Network Is Unavailable"));
        }
        NetworkOverviewProvider provider = NetworkOverviewProvider.forClient(remotelyClient);
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "open", "settings", "manage" -> {
                openNetworkSettings(application.getCurrentScreen(), network.id());
                yield Async.completed(null);
            }
            case "start" -> provider.lifecycle(network.id(), NetworkLifecycleOperation.START).thenApply(ignored -> null);
            case "stop" -> provider.lifecycle(network.id(), NetworkLifecycleOperation.STOP).thenApply(ignored -> null);
            case "restart" -> provider.lifecycle(network.id(), NetworkLifecycleOperation.RESTART).thenApply(ignored -> null);
            case "rolling-restart" -> provider.lifecycle(network.id(), NetworkLifecycleOperation.ROLLING_RESTART).thenApply(ignored -> null);
            case "reconcile", "repair" -> provider.reconcile(network.id()).thenApply(ignored -> null);
            case "resume", "recover" -> recoverNetwork(provider, network.id(), false);
            case "rollback" -> recoverNetwork(provider, network.id(), true);
            case "preflight" -> provider.preflight(network.id()).thenApply(ignored -> null);
            case "dissolve", "delete" -> provider.dissolve(network.id()).thenApply(ignored -> null);
            default -> normalized.startsWith("rename:") ? renameNetwork(provider, network.id(), action.substring(action.indexOf(':') + 1))
                    : Async.failed(new UnsupportedOperationException("Network Action Is Unavailable"));
        };
    }

    @Override
    public ResourcePoolClient resourcePools() {
        return serverApi.resourcePools();
    }

    @Override
    public Async<String> createHostedNetwork(NetworkCreationPlan plan) {
        return createHostedNetwork(plan, null);
    }

    @Override
    public Async<String> createHostedNetwork(NetworkCreationPlan plan, Consumer<NetworkOperationStatus> progress) {
        if (!authenticated() || serverApi == null || scheduler == null) {
            return Async.failed(new IllegalStateException("Sign In To Create A Reactor Network"));
        }
        try {
            String account = hostedAccount();
            return runHostedNetwork(pendingHostedNetworks().admit(account, plan.hostedCommand()), account, progress);
        } catch (RuntimeException error) {
            return Async.failed(error);
        }
    }

    @Override
    public HostedNetworkPendingStore.Pending pendingHostedNetwork() {
        ServerScreenHost.AccountIdentity identity = accountIdentity();
        return identity.authenticated() && !identity.subjectId().isBlank()
                ? pendingHostedNetworks().current(hostedAccount()) : null;
    }

    @Override
    public HostedNetworkPendingStore hostedNetworkPendingStore() {
        return pendingHostedNetworks();
    }

    @Override
    public String hostedNetworkAccount() {
        return hostedAccount();
    }

    @Override
    public String authenticationSession() {
        return BrowserLaunchSession.authenticated() ? BrowserLaunchSession.authorityKey() : "";
    }

    @Override
    public Async<String> resumeHostedNetwork() {
        return resumeHostedNetwork(null);
    }

    @Override
    public Async<String> resumeHostedNetwork(Consumer<NetworkOperationStatus> progress) {
        try {
            String account = hostedAccount();
            HostedNetworkPendingStore.Pending pending = pendingHostedNetwork();
            return pending == null ? Async.failed(new IllegalStateException("No Pending Network Request")) : runHostedNetwork(pending, account, progress);
        } catch (RuntimeException error) {
            return Async.failed(error);
        }
    }

    @Override
    public void discardHostedNetwork(String requestId, String networkId) {
        pendingHostedNetworks().discard(hostedAccount(), requestId, networkId);
    }

    @Override
    public void acknowledgeHostedNetwork(String requestId, String networkId) {
        pendingHostedNetworks().acknowledgeTerminal(hostedAccount(), requestId, networkId);
    }

    private HostedNetworkPendingStore pendingHostedNetworks() {
        if (pendingHostedNetworks == null) pendingHostedNetworks = new HostedNetworkPendingStore(
                Objects.requireNonNull(configStore(), "Network Configuration Is Unavailable"));
        return pendingHostedNetworks;
    }

    private String hostedAccount() {
        ServerScreenHost.AccountIdentity identity = accountIdentity();
        return identity.authenticated() ? "true:" + BrowserLaunchSession.apiBaseUrl() + ":" + identity.subjectId() : "";
    }

    private Async<String> runHostedNetwork(HostedNetworkPendingStore.Pending pending, String account,
                                          Consumer<NetworkOperationStatus> progress) {
        HostContext context = captureContext();
        if (!isCurrent(context) || !account.equals(hostedAccount())) {
            return Async.failed(new IllegalStateException("Sign In To Create A Reactor Network"));
        }
        Async<NetworkOperationStatus> request = serverApi.hostedNetworks().execute(pending.command(), pending.body(), scheduler,
                () -> isCurrent(context), progress);
        request.whenComplete((status, error) -> {
            if (status != null) {
                pendingHostedNetworks().clearTerminal(account, pending.command().requestId(), pending.command().networkId());
            } else if (error instanceof HostedNetworkClient.OperationFailure terminal) {
                pendingHostedNetworks().markTerminal(account, pending.command().requestId(), pending.command().networkId(),
                        terminal.status().state());
            }
        });
        return request.thenApply(status -> hostedNetworkViewId(status.networkId()));
    }

    @Override
    public Async<Void> createNetwork(String name, String proxyId, List<String> backendIds, boolean installReSync) {
        BrowserRemotelyServerApi browserApi = browserApi();
        return browserApi == null ? Async.failed(new UnsupportedOperationException("Network Creation Is Unavailable"))
                : browserApi.createNetwork(name, proxyId, backendIds, installReSync);
    }

    @Override
    public Async<Void> networkServerAction(String networkId, String serverId, String action, boolean installReSync) {
        if (networkId == null || networkId.isBlank() || serverId == null || serverId.isBlank()) {
            return Async.failed(new IllegalArgumentException("Network Member Is Unavailable"));
        }
        NetworkOverviewProvider provider = NetworkOverviewProvider.forClient(remotelyClient);
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "attach", "add", "attach-resync", "install-resync" -> provider.attach(networkId,
                    new NetworkOverviewProvider.AttachRequest(serverId, "", installReSync || normalized.endsWith("-resync") || "install-resync".equals(normalized))).thenApply(ignored -> null);
            case "detach", "remove" -> provider.detach(networkId, serverId).thenApply(ignored -> null);
            default -> Async.failed(new UnsupportedOperationException("Network Membership Action Is Unavailable"));
        };
    }

    @Override
    public boolean mergeServerScreen(Screen current, ServerModels.ClientServerView server, boolean openDevelopment) {
        if (remotelyClient == null || !authenticated() || server == null || serverId(server).isBlank()) return false;
        if (demo()) openDevelopment = false;
        if (!shared(server) && !directServer(server)) {
            application.activateReSyncServerContext(serverId(server));
            recordRecentRestudioServer(serverId(server), serverId(server), server.name);
        }
        if (ServerDetailsScreen.reuse(current, remotelyClient, server, openDevelopment)) return true;
        application.setScreen(new ServerDetailsScreen(current, remotelyClient, server, openDevelopment));
        return true;
    }

    void openNetworkServer(Screen current, String serverId) {
        BrowserRemotelyServerApi browserApi = browserApi();
        HostContext context = captureContext();
        if (browserApi == null || remotelyClient == null || serverId == null || serverId.isBlank()) {
            throw new UnsupportedOperationException("Server Is Unavailable");
        }
        browserApi.getServer(serverId).whenComplete((server, failure) -> execute(() -> {
            if (!isCurrent(context)) return;
            if (failure != null || server == null) {
                application.notify("Server Unavailable", "Server Is Unavailable", ReSyncNotificationLevel.WARN, failure);
                return;
            }
            mergeServerScreen(current, server, false);
        }));
    }

    private Async<Void> renameNetwork(NetworkOverviewProvider provider, String networkId, String name) {
        return provider.load(networkId).thenCompose(state -> provider.save(networkId,
                new NetworkOverviewProvider.SaveRequest(state.network().revision(), name, state.network().routingGroups(), state.network().syncRealms(),
                        state.network().features(), state.network().sharedDataPolicy()))).thenApply(ignored -> null);
    }

    private Async<Void> recoverNetwork(NetworkOverviewProvider provider, String networkId, boolean rollback) {
        return provider.load(networkId).thenCompose(state -> {
            if (state.jobs().isEmpty()) return Async.failed(new UnsupportedOperationException("Network Job Is Unavailable"));
            String jobId = state.jobs().getFirst().jobId();
            return (rollback ? provider.rollbackJob(networkId, jobId) : provider.resumeJob(networkId, jobId)).thenApply(ignored -> null);
        });
    }

    @Override
    public void openGlobalTerminal(Screen current) {
        if (current == null || browserApi() == null || remotelyClient == null || !authenticated()) {
            unavailable(Action.GLOBAL_TERMINAL);
            return;
        }
        remotelyClient.openMultiTerminal(current);
    }

    @Override
    public NewTerminalTargetProvider newTerminalTargetProvider() {
        return new NewTerminalTargetProvider() {
            @Override
            public Async<Object> newTarget(List<Object> openTargets) {
                return Async.failed(new UnsupportedOperationException("New Terminal Tabs Are Unavailable In Browser"));
            }

            @Override
            public boolean supports(Object target) {
                return target instanceof ServerModels.ClientServerView server && !serverId(server).isBlank();
            }

            @Override
            public Async<Object> resolve(Object target) {
                return target instanceof ServerModels.ClientServerView server && !serverId(server).isBlank()
                        ? Async.completed(server) : Async.completed(null);
            }

            @Override
            public Async<State> restore(State current) {
                RemotelyViewStateStore.State saved = remotelyClient == null
                        ? RemotelyViewStateStore.State.empty() : remotelyClient.getBrowserViewState();
                return restudioServers().thenApply(servers -> {
                    var available = new ArrayList<>(servers);
                    available.addAll(connectedSshTerminalServers());
                    return restoredTerminalState(available, current, saved);
                });
            }

            @Override
            public void persist(State state) {
                if (remotelyClient == null) return;
                List<RemotelyViewStateStore.TerminalTab> tabs = state.tabs().stream()
                        .filter(tab -> tab.target() instanceof ServerModels.ClientServerView)
                        .filter(tab -> !shared(tab.target()))
                        .map(tab -> new RemotelyViewStateStore.TerminalTab(terminalStateId(tab.target()), tab.name()))
                        .filter(tab -> !tab.serverId().isBlank())
                        .toList();
                remotelyClient.saveBrowserTerminalState(tabs, state.activeIndex());
            }
        };
    }

    static Async<ServerModels.ClientServerView> terminalServer(ServerUiCapabilityProvider provider,
                                                                ServerModels.ClientServerView server) {
        return provider.refresh(server)
                .handle((ignored, failure) -> failure == null
                        && provider.availability(server, ServerUiCapabilityProvider.Capability.TERMINAL).available() ? server : null);
    }

    static NewTerminalTargetProvider.State restoredTerminalState(List<ServerModels.ClientServerView> servers,
                                                                  NewTerminalTargetProvider.State current,
                                                                  RemotelyViewStateStore.State saved) {
        Map<String, ServerModels.ClientServerView> available = new LinkedHashMap<>();
        if (servers != null) {
            for (ServerModels.ClientServerView server : servers) {
                String id = serverId(server);
                if (!id.isBlank()) available.putIfAbsent(id, server);
            }
        }
        List<NewTerminalTargetProvider.Tab> restored = new ArrayList<>();
        RemotelyViewStateStore.State persisted = saved == null ? RemotelyViewStateStore.State.empty() : saved;
        for (RemotelyViewStateStore.TerminalTab descriptor : persisted.terminalTabs()) {
            ServerModels.ClientServerView server = available.get(descriptor.serverId());
            if (server != null) restored.add(new NewTerminalTargetProvider.Tab(server, descriptor.name()));
        }
        NewTerminalTargetProvider.State open = current == null ? new NewTerminalTargetProvider.State(List.of(), 0) : current;
        for (NewTerminalTargetProvider.Tab tab : open.tabs()) {
            if (!(tab.target() instanceof ServerModels.ClientServerView server)) continue;
            String id = serverId(server);
            ServerModels.ClientServerView availableServer = available.get(id);
            if (availableServer == null || restored.stream().anyMatch(value -> id.equals(terminalTargetKey(value.target())))) continue;
            restored.add(new NewTerminalTargetProvider.Tab(availableServer, tab.name()));
        }
        String selectedId = "";
        if (!open.tabs().isEmpty()) {
            Object target = open.tabs().get(Math.clamp(open.activeIndex(), 0, open.tabs().size() - 1)).target();
            selectedId = terminalTargetKey(target);
        }
        if (selectedId.isBlank() && !persisted.terminalTabs().isEmpty()) {
            selectedId = persisted.terminalTabs().get(persisted.terminalTabIndex()).serverId();
        }
        int selectedIndex = 0;
        for (int index = 0; index < restored.size(); index++) {
            if (selectedId.equals(terminalTargetKey(restored.get(index).target()))) {
                selectedIndex = index;
                break;
            }
        }
        return new NewTerminalTargetProvider.State(restored, selectedIndex);
    }

    private static String terminalStateId(Object target) {
        if (target instanceof ServerModels.ClientServerView server) return serverId(server);
        return "";
    }

    private static String terminalTargetKey(Object target) {
        if (target instanceof ServerModels.ClientServerView server) return serverId(server);
        return "";
    }

    @Override
    public void openGlobalFileExplorer(Screen current) {
        if (current == null || browserApi() == null) {
            unavailable(Action.FILE_EXPLORER);
            return;
        }
        HostContext context = captureContext();
        if (!isCurrent(context)) return;
        restudioServers().whenComplete((servers, failure) -> execute(() -> {
            if (!isCurrent(context)) return;
            if (failure != null) {
                application.notify("Files Unavailable", failureMessage(failure), ReSyncNotificationLevel.WARN, failure);
                return;
            }
            List<ServerModels.ClientServerView> available = servers == null ? List.of() : servers.stream()
                    .filter(Objects::nonNull)
                    .filter(server -> !serverId(server).isBlank())
                    .filter(this::isVisibleExplorerServer)
                    .toList();
            if (available.isEmpty()) {
                application.notify("Files Unavailable", "No ReStudio Servers Are Available", ReSyncNotificationLevel.WARN, failure);
                return;
            }
            BrowserRemotelyServerApi browserApi = browserApi();
            if (browserApi == null) {
                unavailable(Action.FILE_EXPLORER);
                return;
            }
            List<BrowserServerFileRootProvider.ServerRoot> roots = available.stream().map(server ->
                    new BrowserServerFileRootProvider.ServerRoot(serverId(server), server.name,
                            explorerRootProvider(server))).toList();
            FileExplorerProviders.installServerRoots(this, explorerRoots(available));
            RemotePath root = RemotePath.root();
            application.setScreen(new FileExplorerScreen(current, null, root, root, false, new BrowserServerFileRootProvider(roots)));
        }));
    }

    private RemoteFileSystemProvider explorerRootProvider(ServerModels.ClientServerView server) {
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) return guest.files().scopeView();
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            return hosts == null ? RemoteFileSystemProvider.unavailable() : hosts.files(server);
        }
        return shared(server) || browserApi() == null ? RemoteFileSystemProvider.unavailable()
                : new BrowserServerFileSystemProvider(this, browserApi(), capabilities(server), server);
    }

    private List<FileExplorerProviders.Root> explorerRoots(List<ServerModels.ClientServerView> servers) {
        List<FileExplorerProviders.Root> roots = new ArrayList<>();
        for (ServerModels.ClientServerView server : servers) {
            CollaborationGuestTarget guest = collaborationGuest(server);
            if (guest != null) {
                for (RemotePath root : guest.files().roots()) {
                    roots.add(new FileExplorerProviders.Root(guest.name() + " · " + root.asString(), root, guest.files(),
                            guest.view(), null, iconProvider.getQuickIconId(guest.view())));
                }
            } else if (!shared(server)) {
                roots.add(new FileExplorerProviders.Root(serverName(server), RemotePath.root(), explorerRootProvider(server),
                        server, null, iconProvider.getQuickIconId(server)));
            }
        }
        return List.copyOf(roots);
    }

    @Override
    public Async<TerminalObservation.Admission> terminalAdmission(Object target) {
        ServerModels.ClientServerView server = serverView(target);
        if (directServer(server)) return directTerminalAdmission(server);
        try {
            HostContext context = captureContext();
            String authority = BrowserLaunchSession.authorityKey();
            String endpoint = BrowserLaunchSession.apiBaseUrl();
            if (!isCurrent(context) || context.subjectId().isBlank()) return Async.failed(new SecurityException("The Browser Session Has Ended"));
            CollaborationGuestTarget guest = collaborationGuest(target);
            if (guest != null) {
                Grant grant = guest.admittedGrant();
                TerminalPartition partition = TerminalPartition.guest(grant);
                var matcher = partition.matcher();
                BooleanSupplier current = () -> isCurrent(context) && authority.equals(BrowserLaunchSession.authorityKey())
                        && endpoint.equals(BrowserLaunchSession.apiBaseUrl()) && collaborationGuest(target) == guest && guest.active()
                        && matcher.test(guest.admittedGrant());
                return Async.completed(admitTerminal(List.of("guest", guest.sessionId(), guest.id()), partition, current, changed -> {
                    guest.capabilities().addCapabilityListener(changed);
                    addAuthStateListener(changed);
                    addInstanceChangeListener(changed);
                    return () -> {
                        guest.capabilities().removeCapabilityListener(changed);
                        removeAuthStateListener(changed);
                        removeInstanceChangeListener(changed);
                    };
                }));
            }
            if (shared(target)) return Async.failed(new SecurityException("The Shared Session Has Ended"));
            String id = serverId(server);
            if (server == null || id.isBlank()) return Async.failed(new IllegalStateException("The Server Target Is Unavailable"));
            Async<Void> selected = terminalSources.containsKey(id) ? Async.completed(null) : terminalInventory();
            return selected.thenCompose(ignored -> browserTerminalAdmission(server, context, authority, endpoint));
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<TerminalObservation.Admission> directTerminalAdmission(ServerModels.ClientServerView server) {
        BrowserRemoteHosts hosts = directHosts();
        BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
        if (workspace == null) return Async.completed(TerminalObservation.Admission.unavailable("The Controller Server Is Unavailable"));
        HostContext context = captureContext();
        return capabilities(server).refresh(server).thenApply(ignored -> {
            if (!isCurrent(context) || !workspace.currentTarget()) throw new Async.Cancellation();
            if (!workspace.allows("console.terminal")) return TerminalObservation.Admission.unavailable("The Controller Does Not Offer A Console Stream");
            TerminalPartition partition = SshHostConsole.partition(BrowserLaunchSession.authorityKey(), server.identifier, workspace.binding());
            BooleanSupplier selected = () -> isCurrent(context) && hosts.workspace(server) != null;
            BooleanSupplier current = () -> {
                BrowserRemoteHosts.Workspace active = hosts.workspace(server);
                return isCurrent(context) && active != null && active.allows("console.terminal");
            };
            return admitTerminal(List.of("direct-controller", server.identifier), partition, selected, current, changed -> {
                addAuthStateListener(changed);
                addInstanceChangeListener(changed);
                return () -> {
                    removeAuthStateListener(changed);
                    removeInstanceChangeListener(changed);
                };
            });
        });
    }

    private Async<TerminalObservation.Admission> browserTerminalAdmission(ServerModels.ClientServerView server, HostContext context, String authority, String endpoint) {
        String id = serverId(server);
        TerminalOwner source = terminalSources.get(id);
        if (source == null) return Async.failed(new SecurityException("The Registered Browser Server Is Unavailable"));
        if (!isCurrent(context) || !authority.equals(BrowserLaunchSession.authorityKey()) || !endpoint.equals(BrowserLaunchSession.apiBaseUrl())) {
            return Async.failed(new SecurityException("The Browser Session Has Ended"));
        }
        ServerUiCapabilityProvider provider = capabilities(server);
        Async<?> ready = provider.admittedObservation(server).isPresent() ? Async.completed(null) : provider.refresh(server);
        return ready.thenApply(ignored -> {
            if (!isCurrent(context) || !authority.equals(BrowserLaunchSession.authorityKey()) || !endpoint.equals(BrowserLaunchSession.apiBaseUrl())
                    || capabilityProviders.get(id) != provider || !currentTerminalSource(id, source)) throw new SecurityException("The Selected Browser Server Changed");
            ServerUiCapabilityProvider.Observation admitted = provider.admittedObservation(server)
                    .orElseThrow(() -> new SecurityException("The Admitted Server Capability Inventory Is Unavailable"));
            if (!id.equals(admitted.target()) || !admitted.inventory().action("console.terminal").supported()) {
                throw new SecurityException("Terminal Attach Is Unavailable For This Server");
            }
            String transport = Objects.toString(admitted.inventory().action("console.terminal").transport(), "");
            terminalCapabilityChanged(id, provider, source.association(), server);
            if (!currentTerminalSource(id, source) || capabilityProviders.get(id) != provider) throw new SecurityException("The Selected Terminal Transport Changed");
            TerminalPartition partition = TerminalPartition.selected("browser", List.of(endpoint, context.subjectId(), authority,
                    Long.toString(context.generation()), admitted.target(), source.source().identifier(), source.source().uuid(),
                    source.source().backend(), Long.toString(source.association()), transport));
            BooleanSupplier selection = () -> isCurrent(context) && authority.equals(BrowserLaunchSession.authorityKey())
                    && endpoint.equals(BrowserLaunchSession.apiBaseUrl()) && capabilityProviders.get(id) == provider
                    && currentTerminalSource(id, source);
            BooleanSupplier current = () -> selection.getAsBoolean() && provider.admittedObservation(server).filter(value -> id.equals(value.target())
                    && value.inventory().action("console.terminal").supported()
                    && transport.equals(Objects.toString(value.inventory().action("console.terminal").transport(), ""))).isPresent();
            return admitTerminal(List.of("browser", id), partition, selection, current, changed -> {
                provider.addCapabilityListener(changed);
                addAuthStateListener(changed);
                addInstanceChangeListener(changed);
                return () -> {
                    provider.removeCapabilityListener(changed);
                    removeAuthStateListener(changed);
                    removeInstanceChangeListener(changed);
                };
            });
        });
    }

    private boolean currentTerminalSource(String id, TerminalOwner expected) {
        if (serverApi instanceof BrowserRemotelyServerApi && (observationRegistration == null || !observationRegistration.current())) return false;
        TerminalOwner current = terminalSources.get(id);
        return current != null && current.association() == expected.association() && current.source().equals(expected.source());
    }

    private TerminalObservation.Admission admitTerminal(List<String> key, TerminalPartition partition, BooleanSupplier current,
                                                       Function<Runnable, AutoCloseable> invalidation) {
        return admitTerminal(key, partition, current, current, invalidation);
    }

    private synchronized TerminalObservation.Admission admitTerminal(List<String> key, TerminalPartition partition, BooleanSupplier selection,
                                                                     BooleanSupplier current, Function<Runnable, AutoCloseable> invalidation) {
        if (!current.getAsBoolean()) throw new SecurityException("The Selected Terminal Source Changed");
        TerminalObservation.Admission previous = terminalAdmissions.get(key);
        boolean same = previous != null && previous.selected() && previous.stamp().securityPartition().equals(partition);
        if (same && previous.available()) return previous;
        TargetStamp stamp = same ? previous.stamp() : new TargetStamp(partition, key.toString(), Long.toString(++terminalAssociation));
        BooleanSupplier selected = () -> {
            synchronized (BrowserServerScreenHost.this) {
                TerminalObservation.Admission value = terminalAdmissions.get(key);
                if (value == null || !stamp.equals(value.stamp())) return false;
            }
            return terminalSelected(selection);
        };
        Function<Runnable, AutoCloseable> observe = changed -> invalidation.apply(() -> {
            if (!terminalSelected(selection)) synchronized (BrowserServerScreenHost.this) {
                TerminalObservation.Admission value = terminalAdmissions.get(key);
                if (value != null && stamp.equals(value.stamp())) terminalAdmissions.remove(key);
            }
            changed.run();
        });
        TerminalObservation.Admission admitted = new TerminalObservation.Admission(stamp, selected,
                () -> selected.getAsBoolean() && current.getAsBoolean(), observe, "");
        terminalAdmissions.put(List.copyOf(key), admitted);
        return admitted;
    }

    private static boolean terminalSelected(BooleanSupplier selected) {
        try { return selected.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    @Override
    public TerminalSessionProvider terminalProvider(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (shared(server)) return ServerScreenHost.super.terminalProvider(api, server);
        if (directServer(server)) return size -> {
            BrowserRemoteHosts hosts = directHosts();
            BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
            if (workspace == null || !workspace.allows("console.terminal")) throw new IllegalStateException("Controller Console Stream Is Unavailable");
            return workspace.terminal().open(size);
        };
        if (server == null || !(serverApi instanceof BrowserRemotelyServerApi browserApi)) {
            return null;
        }
        String serverId = server.identifier == null || server.identifier.isBlank() ? server.uuid : server.identifier;
        return serverId == null || serverId.isBlank() ? null : browserApi.terminalSessionProvider(serverId);
    }

    @Override
    public ServerTerminalPlatform terminalPlatform(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (shared(server)) return ServerScreenHost.super.terminalPlatform(api, server);
        if (directServer(server)) return ServerTerminalPlatform.NONE;
        NexoGlyphPreviewAccess access = glyphPreview(server);
        return access == null ? ServerTerminalPlatform.NONE : new BrowserServerTerminalPlatform(access, this::glyphPreviewMode);
    }

    @Override
    public void configureTerminalInput(RemotelyServerApi api, ServerModels.ClientServerView server, TerminalWidget terminal) {
        if (!(terminal instanceof ServerTerminal view)) return;
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
            if (workspace == null || !workspace.allows("console.command")) {
                terminal.disableFakeInput();
                return;
            }
            HostContext context = captureContext();
            terminal.enableFakeInput("> ", command -> {
                BrowserRemoteHosts.Workspace active = hosts.workspace(server);
                if (!view.current() || !isCurrent(context) || active == null || !active.allows("console.command")) {
                    terminal.disableFakeInput();
                    return;
                }
                capabilities(server).sendCommand(server, command).whenComplete((ignored, failure) -> {
                    if (failure == null) return;
                    execute(() -> {
                        if (view.current() && isCurrent(context) && hosts.workspace(server) == active) {
                            application.notify("Command Failed", failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
                        }
                    });
                });
            });
            return;
        }
        if (shared(server)) {
            CollaborationGuestTarget guest = collaborationGuest(server);
            if (guest == null || !guest.capabilities().action("terminal.sendCommand").available()) {
                terminal.disableFakeInput();
                return;
            }
            HostContext context = captureContext();
            String authority = BrowserLaunchSession.authorityKey();
            terminal.enableFakeInput("> ", command -> {
                if (!view.current() || !isCurrent(context) || !authority.equals(BrowserLaunchSession.authorityKey()) || collaborationGuest(server) != guest
                        || !guest.capabilities().action("terminal.sendCommand").available()) {
                    terminal.disableFakeInput();
                    return;
                }
                guest.capabilities().sendCommand(guest.view(), command).whenComplete((ignored, failure) -> {
                    if (failure == null) return;
                    execute(() -> {
                        if (!view.current() || !isCurrent(context) || !authority.equals(BrowserLaunchSession.authorityKey()) || collaborationGuest(server) != guest) return;
                        application.notify("Command Failed", failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
                    });
                });
            });
            return;
        }
        terminal.disableFakeInput();
    }

    @Override
    public ResourceContainerAdapter createResourceContainer(ReScreen host, Object instance, ServerModels.ClientServerView server,
                                                            int x, int y, int width, int height) {
        ResourceContainerProvider provider = resourceSearchProvider(server);
        if (provider == null) return null;
        ResourceContainer container = new ResourceContainer(host, provider, x, y, width, height, InstanceResourceWidget::new, true);
        return new CanonicalResourceContainerAdapter(container);
    }

    @Override
    public ResourceMarketplaceProvider resourceSearchMarketplace(Object target) {
        return resourceMarketplace();
    }

    @Override public void openServerReProxySettings(Screen current, Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null && supportsReProxy(target)) guest.proxySettings().open(current);
    }

    @Override
    public ResourceBrowserContext resourceSearchContext(Object target, ResourceMarketplaceProvider marketplace) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.controllerAvailable() ? guest.resources(resourceMarketplace()) : null;
        if (shared(target)) return null;
        if (!(marketplace instanceof ResourceMarketplaceProviderAdapter adapter)) return null;
        ServerModels.ClientServerView server = target == null ? null : serverView(target);
        if (directServer(server)) return sshResources(server);
        String id = server == null ? "" : serverId(server);
        BrowserRemotelyServerApi api = browserApi();
        if (target != null && (api == null || id.isBlank())) return null;
        return server == null || adapter != resourceMarketplace()
                ? new HostedResourceContext(adapter, api, id, server == null ? null : server.version, server == null ? null : server.loader,
                        this, configStore(), server == null ? null : capabilities(server), server)
                : resourceSessions().context(server, capabilities(server));
    }

    @Override
    public BackupStartSearch.Backend startBackups(ReScreen owner, Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return BackupStartSearch.Backend.local(owner, guest::backupProvider, guest::active);
        if (shared(target)) return BackupStartSearch.Backend.unavailable("Backups Are Unavailable In Collaboration");
        ServerModels.ClientServerView server = serverView(target);
        if (directServer(server)) return BackupStartSearch.Backend.unavailable("Controller Backup Management Is Unavailable");
        BrowserRemotelyServerApi api = browserApi();
        String id = serverId(server);
        if (demo()) return BackupStartSearch.Backend.unavailable("Backups Are Unavailable In Reactor Demo");
        if (server == null || api == null || id.isBlank()) return ServerScreenHost.super.startBackups(owner, target);
        return BackupStartSearch.Backend.managed(owner, BrowserHostedSettingsProviders.backups(api, id, configStore()));
    }

    @Override
    public ResourceContainerProvider resourceSearchProvider(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.controllerAvailable() ? guest.resources(resourceMarketplace()).provider() : null;
        if (shared(target)) return null;
        ServerModels.ClientServerView server = serverView(target);
        if (directServer(server)) {
            ContentResourceUi ui = sshResources(server);
            return ui == null ? null : ui.provider();
        }
        BrowserRemotelyServerApi browserApi = browserApi();
        String id = serverId(server);
        if (browserApi == null || id.isBlank()) {
            return null;
        }
        ResourceMarketplaceProviderAdapter marketplace = resourceMarketplace();
        HostedResources context = resourceSessions().context(server, capabilities(server));
        ResourceForwarding forwarding = networkForwarding(server);
        return new HostedResourceProvider(new BrowserResourceHost(this), server, marketplace, context, forwarding);
    }

    @Override public ContentResourceUi sshResources(ServerModels.ClientServerView server) {
        BrowserRemoteHosts hosts = directHosts();
        BrowserRemoteHosts.Workspace target = hosts == null || server == null ? null : hosts.workspace(server);
        return target == null ? null : target.resources(resourceMarketplace(), configStore());
    }

    private PluginForwarding forwarding(ServerModels.ClientServerView server) {
        String id = serverId(server);
        return forwarding(id, serverName(server), server == null ? 0 : server.port);
    }

    private PluginForwarding forwarding(String id, String name, int port) {
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi == null || id.isBlank()) return null;
        String authority = BrowserLaunchSession.authorityKey();
        if (!authority.equals(pluginAuthority)) {
            networkPluginForwarding.values().forEach(NetworkPluginForwarding::close);
            networkPluginForwarding.clear();
            pluginChanges = new NetworkPluginForwarding.Coordinator();
            pluginForwarding.values().forEach(PluginForwarding::close);
            pluginForwarding.clear();
            pluginAuthority = authority;
        }
        return pluginForwarding.computeIfAbsent(id, ignored -> new PluginForwarding(new HostedPluginAccess(id, name, port,
                (method, path, body) -> browserApi.networkRequest(method, path, body == null ? null : BrowserJson.parse(body)).thenApply(JsonObject::toString),
                () -> !closed && BrowserLaunchSession.authenticated() && authority.equals(BrowserLaunchSession.authorityKey()))));
    }

    private ResourceForwarding networkForwarding(ServerModels.ClientServerView server) {
        PluginForwarding forwarding = forwarding(server);
        if (forwarding == null) return ResourceForwarding.none();
        if (!pluginNetworkListening) {
            addNetworkChangeListener(pluginNetworkChanged);
            pluginNetworkListening = true;
        }
        String id = serverId(server);
        return networkPluginForwarding.computeIfAbsent(id, ignored -> new NetworkPluginForwarding(forwarding,
                () -> serverApi.networkOverviewProvider(remotelyClient).loadForServer(id).thenApply(state -> pluginNetwork(state, id))
                        .exceptionallyCompose(failure -> "Network Is Unavailable".equals(failure.getMessage()) ? Async.completed(null) : Async.failed(failure)), pluginChanges));
    }

    private NetworkPluginForwarding.Network pluginNetwork(NetworkOverviewProvider.OverviewState state, String id) {
        NetworkDefinition network = state.network();
        if (network == null) return null;
        Map<String, NetworkOverviewProvider.ServerView> servers = new LinkedHashMap<>();
        state.servers().forEach(server -> servers.put(server.id(), server));
        List<NetworkPluginForwarding.Member> members = network.members().stream().map(member -> {
            NetworkOverviewProvider.ServerView server = servers.get(member.instanceId());
            String serverId = server == null ? "" : server.serverId();
            return new NetworkPluginForwarding.Member(serverId.isBlank() ? member.instanceId() : serverId, member.routeName(), member.hostScope(), member.address(), member.port(), member.isProxy(),
                    !member.isManaged() || serverId.isBlank() ? null : forwarding(serverId, server.name(), server.port()));
        }).toList();
        return new NetworkPluginForwarding.Network(network.networkId(), network.revision(), id, members, true);
    }

    @Override
    public ResourceForwarding serverResourceForwarding(Object value) {
        if (shared(value)) return ResourceForwarding.none();
        ServerModels.ClientServerView server = serverView(value);
        return directServer(server) ? ResourceForwarding.none() : networkForwarding(server);
    }

    @Override
    public Async<Void> setServerPower(RemotelyServerApi api, ServerModels.ClientServerView server, String signal) {
        if (shared(server) || directServer(server)) return capabilities(server).setPower(server, signal);
        HostContext context = captureContext();
        String capability = "kill".equalsIgnoreCase(signal) ? "server.kill" : "server.lifecycle";
        return capabilityOperation(server, capability, () -> serverApi.setServerPower(serverId(server), signal)
                .thenApply(ignored -> {
                    if (isCurrent(context)) {
                        String id = serverId(server);
                        ServerState targetState = requestedState(signal);
                        if (!id.isBlank()) {
                            if (targetState == ServerState.STOPPED) powerTransitions.remove(id);
                            else powerTransitions.put(id, System.currentTimeMillis());
                        }
                        updateServerState(server, targetState);
                    }
                    return null;
                }));
    }

    @Override
    public ServerUiCapabilityProvider.Availability killAvailability(Object target) {
        ServerModels.ClientServerView server = serverView(target);
        return server == null ? ServerUiCapabilityProvider.Availability.missing("Server Kill Is Unavailable")
                : capabilities(server).availability(server, "server.kill");
    }

    @Override
    public Async<ServerModels.ServerStatus> serverStatus(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (shared(server)) return capabilities(server).status(server);
        if (directServer(server)) return capabilities(server).status(server).thenApply(status -> {
            applyPolledServerState(server, ServerState.parse(status.currentState));
            return status;
        });
        HostContext context = captureContext();
        if (serverApi == null || serverId(server).isBlank() || !isCurrent(context)) {
            return Async.failed(new UnsupportedOperationException("Server Status Is Unavailable"));
        }
        return observeSessionFailure(serverApi.getServerStatus(serverId(server)).thenApply(status -> {
            if (status != null && isCurrent(context)) {
                applyPolledServerState(server, status.installing ? ServerState.INSTALLING : ServerState.parse(status.currentState));
            }
            return status;
        }), context);
    }

    @Override
    public ServerState state(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.state();
        if (shared(target)) return ServerState.UNKNOWN;
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) return ServerState.UNKNOWN;
        String id = serverId(server);
        if (id.isBlank()) return ServerState.UNKNOWN;
        ServerState cached = serverStates.get(id);
        if (cached != null) return cached;
        if (server.isInstalling) return ServerState.INSTALLING;
        if (server.environment != null) {
            String value = server.environment.get("state");
            if (value == null || value.isBlank()) value = server.environment.get("currentState");
            if (value == null || value.isBlank()) value = server.environment.get("current_state");
            ServerState environmentState = ServerState.parse(value);
            if (environmentState != ServerState.UNKNOWN) return environmentState;
        }
        if (target instanceof BrowserServerConfigurationTarget configuration) {
            return ServerState.parse(configuration.stateValue());
        }
        if (!directServer(server)) requestInitialState(server);
        return ServerState.UNKNOWN;
    }

    Async<ServerModels.ServerStatus> reSyncStatus(RemotelyServerApi provider, String id,
                                                ServerModels.ClientServerView server, BooleanSupplier providerCurrent) {
        HostContext context = captureContext();
        String authority = BrowserLaunchSession.authorityKey();
        ServerModels.ClientServerView target = server;
        BrowserRemotelyServerApi inventory = browserApi();
        ServerModels.ClientServerView registered = inventory == null ? null
            : inventory.cachedServers().stream().filter(value -> id.equals(serverId(value))).findFirst().orElse(null);
        if (registered != null) {
            if (target != null && target.uuid != null && !target.uuid.isBlank() && !Objects.equals(target.uuid, registered.uuid)) {
                return Async.failed(new Async.Cancellation());
            }
            target = registered;
        }
        if (target == null || !id.equals(serverId(target)) || provider != serverApi || !providerCurrent.getAsBoolean()
            || !isCurrent(context)) return Async.failed(new Async.Cancellation());
        ServerModels.ClientServerView selected = target;
        ServerIdentity identity = identity(selected);
        String uuid = selected.uuid;
        long revision = stateRevisions.getOrDefault(id, 0L);
        Long transition = powerTransitions.get(id);
        Async<ServerModels.ServerStatus> result = Async.pending();
        provider.getServerStatus(id).whenComplete((status, failure) -> execute(() -> {
            ServerModels.ClientServerView resident = inventory == null ? null
                : inventory.cachedServers().stream().filter(value -> id.equals(serverId(value))).findFirst().orElse(null);
            if (!isCurrent(context) || !authority.equals(BrowserLaunchSession.authorityKey()) || provider != serverApi
                || !providerCurrent.getAsBoolean() || !identity.equals(identity(selected)) || !id.equals(serverId(selected))
                || !Objects.equals(uuid, selected.uuid) || registered != null && resident == null
                || resident != null && (!Objects.equals(uuid, resident.uuid) || !identity.backendType().equals(identity(resident).backendType()))
                || revision != stateRevisions.getOrDefault(id, 0L) || !Objects.equals(transition, powerTransitions.get(id))) {
                result.fail(new Async.Cancellation());
                return;
            }
            if (failure != null || status == null) {
                result.fail(failure == null ? new IllegalStateException("Server Status Is Unavailable") : failure);
                return;
            }
            applyPolledServerState(selected, status.installing ? ServerState.INSTALLING : ServerState.parse(status.currentState));
            result.complete(status);
        }));
        return result;
    }

    @Override
    public void setState(Object target, ServerState state) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) { guest.setState(state); return; }
        if (shared(target)) return;
        updateServerState(serverView(target), state);
    }

    @Override
    public void addStateListener(Object target, Consumer<ServerState> listener) {
        String id = serverId(serverView(target));
        if (id.isBlank() || listener == null) return;
        List<Consumer<ServerState>> listeners = stateListeners.computeIfAbsent(id, ignored -> new ArrayList<>());
        if (!listeners.contains(listener)) listeners.add(listener);
    }

    @Override
    public void removeStateListener(Object target, Consumer<ServerState> listener) {
        String id = serverId(serverView(target));
        if (id.isBlank() || listener == null) return;
        List<Consumer<ServerState>> listeners = stateListeners.get(id);
        if (listeners == null) return;
        listeners.remove(listener);
        if (listeners.isEmpty()) stateListeners.remove(id);
    }

    @Override
    public Async<ServerHealth> serverHealth(ServerModels.ClientServerView server) {
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            return hosts == null ? Async.failed(new IllegalStateException("The Direct Controller Connection Has Ended")) : hosts.health(server);
        }
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) return guest.health();
        if (shared(server)) return Async.failed(new UnsupportedOperationException("Shared Server Has Disconnected"));
        BrowserRemotelyServerApi api = browserApi();
        HostContext context = captureContext();
        if (api == null || serverId(server).isBlank() || !isCurrent(context)) {
            return Async.failed(new UnsupportedOperationException("Server Health Is Unavailable"));
        }
        return observeSessionFailure(api.getServerHealth(serverId(server)).thenApply(health -> {
            if (!isCurrent(context)) throw new IllegalStateException("Browser Session Expired");
            if (health == null) throw new UnsupportedOperationException("Server Health Is Unavailable");
            return health.health();
        }), context);
    }

    @Override
    public Async<Void> sendServerCommand(RemotelyServerApi api, ServerModels.ClientServerView server, String command) {
        if (shared(server) || directServer(server)) return capabilities(server).sendCommand(server, command);
        return capabilityOperation(server, "console.command", () -> serverApi.sendServerCommand(serverId(server), command));
    }

    @Override
    public Async<Void> repairServer(ServerModels.ClientServerView server, String repair) {
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
            HostContext context = captureContext();
            return workspace == null || !isCurrent(context) ? Async.failed(new Async.Cancellation()) : workspace.repair(repair, () -> isCurrent(context));
        }
        return Async.failed(new UnsupportedOperationException("Server Repair Is Unavailable In The Browser"));
    }

    @Override
    public void openFileExplorer(Screen current, ServerModels.ClientServerView server) {
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) {
            remotelyClient.collaboration().openFiles(current, server, application);
            return;
        }
        if (shared(server)) { unavailable(Action.FILE_EXPLORER); return; }
        if (server == null) {
            unavailable(Action.FILE_EXPLORER);
            return;
        }
        if (directServer(server)) {
            withCapability(server, "files.list", () -> {
                RemotePath root = RemotePath.root();
                application.setScreen(new FileExplorerScreen(current, server, root, root, false, explorerRootProvider(server)));
            });
            return;
        }
        withCapability(server, "files.list", () -> {
            BrowserRemotelyServerApi browserApi = browserApi();
            if (browserApi == null) {
                unavailable(Action.FILE_EXPLORER);
                return;
            }
            HostContext context = captureContext();
            restudioServers().whenComplete((servers, failure) -> execute(() -> {
                if (!isCurrent(context)) return;
                List<ServerModels.ClientServerView> available = new ArrayList<>();
                if (servers != null) available.addAll(servers.stream()
                        .filter(Objects::nonNull)
                        .filter(candidate -> !serverId(candidate).isBlank())
                        .filter(this::isVisibleExplorerServer)
                        .toList());
                RemotePath root = RemotePath.root();
                List<FileExplorerProviders.Root> roots = explorerRoots(available);
                FileExplorerProviders.installServerRoots(this, roots);
                FileExplorerProviders.Root selected = roots.stream()
                        .filter(candidate -> serverId(server).equals(candidate.provider().getMetadata("serverId")))
                        .findFirst()
                        .orElseGet(() -> new FileExplorerProviders.Root(serverName(server), root,
                                new BrowserServerFileSystemProvider(this, browserApi, capabilities(server), server), server, null,
                                iconProvider.getQuickIconId(server)));
                application.setScreen(new FileExplorerScreen(current, selected.context(), root, root, false, selected.provider()));
            }));
        });
    }

    private boolean isVisibleExplorerServer(ServerModels.ClientServerView server) {
        RemotelyConfigStore config = configStore();
        List<String> hidden = config == null ? List.of() : config.getHiddenRestudioServers();
        if (hidden.isEmpty()) return true;
        String id = serverId(server);
        String name = serverName(server);
        return !hidden.contains(id) && !hidden.contains(name);
    }

    @Override
    public void openFileExplorer(Screen current, Object instance) {
        ServerModels.ClientServerView server = serverView(instance);
        if (server == null) {
            unavailable(Action.FILE_EXPLORER);
            return;
        }
        openFileExplorer(current, server);
    }

    @Override
    public StorageFiles storageFiles(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return new StorageFiles(guest.files(), RemotePath.of(guest.path()));
        if (shared(target)) return ServerScreenHost.super.storageFiles(target);
        ServerModels.ClientServerView server = serverView(target);
        if (directServer(server)) return new StorageFiles(explorerRootProvider(server), RemotePath.root());
        BrowserRemotelyServerApi api = browserApi();
        if (server == null || api == null) return ServerScreenHost.super.storageFiles(target);
        return new StorageFiles(new BrowserServerFileSystemProvider(this, api, capabilities(server), server), RemotePath.root(),
                directory -> api.storageDirectory(serverId(server), directory)
                        .thenApply(StorageBreakdownIndex::fromStorageDirectory));
    }

    @Override
    public Object fileSourceOwner(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest;
        ServerModels.ClientServerView server = serverView(target);
        if (directServer(server)) {
            BrowserRemoteHosts hosts = directHosts();
            return hosts == null ? null : hosts.workspace(server);
        }
        return browserApi();
    }

    @Override
    public void openDevelopment(Screen current, ServerModels.ClientServerView server) {
        if (!serverActionAvailability(server, Action.DEVELOPMENT).available()) {
            unavailable(Action.DEVELOPMENT);
            return;
        }
        resolveDevelopmentBinding(server, binding -> {
            if (binding == null) {
                unavailable(Action.DEVELOPMENT);
                return;
            }
            DeveloperCapabilityProvider provider = developerProviders.get(developmentKey(serverId(server)));
            if (provider == null || !provider.capability(CapabilityIds.DEVELOPER).available()
                    || !provider.capability(CapabilityIds.FILES).available()) {
                unavailable(Action.DEVELOPMENT);
                return;
            }
            application.setScreen(new FileEditorScreen(current, server, provider, binding.root().path(), null, binding.root().path()));
        });
    }

    @Override
    public void openReSyncStudio(Screen current, ServerModels.ClientServerView server) {
        if (shared(server)) {
            CollaborationGuestTarget guest = collaborationGuest(server);
            if (guest != null) CollaborationReSyncTransport.open(guest, flowManager(), scheduler)
                    .exceptionally(failure -> { application.notify("ReSync Connection Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure); return null; });
            return;
        }
        if (directServer(server)) {
            application.notify("ReSync Unavailable", SshHostReSync.WEB_UNAVAILABLE, ReSyncNotificationLevel.WARN);
            return;
        }
        if (demo()) {
            unavailable(Action.RESYNC_STUDIO);
            return;
        }
        FlowManager flowManager = flowManager();
        if (flowManager == null) {
            unavailable(Action.RESYNC_STUDIO);
            return;
        }
        flowManager.openReSyncStudio(serverId(server), server, "", server.name);
    }

    @Override public ServerLiveSettingsProvider controllerLiveSettings(ServerModels.ClientServerView server) {
        return directServer(server) ? new UnavailableServerLiveSettingsProvider(SshHostReSync.WEB_UNAVAILABLE) : null;
    }

    @Override
    public void openNetworkSettings(Screen current, String networkId, NetworkOverviewScreen.Section section) {
        if (demo()) {
            unavailable(Action.NETWORK_SETTINGS);
            return;
        }
        if (!authenticated()) {
            unavailable(Action.NETWORK_SETTINGS);
            return;
        }
        application.setScreen(new NetworkOverviewScreen(current, NetworkOverviewProvider.forClient(remotelyClient), networkId).openTab(section));
    }


    @Override
    public void openServerConfiguration(Screen current, ServerModels.ClientServerView server) {
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) { CollaborationSettings.open(current, remotelyClient, this, guest); return; }
        if (directServer(server)) { openDirectSettings(current, server, null, null); return; }
        if (demo()) {
            HostContext context = captureContext();
            browserApi().demoPreview(serverId(server)).whenComplete((preview, failure) -> execute(() -> {
                if (!isCurrent(context)) return;
                if (failure != null) application.notify("Configuration Preview Unavailable", failureMessage(failure), ReSyncNotificationLevel.WARN, failure);
                else openServerConfiguration(current, (Object) server);
            }));
            return;
        }
        withCapability(server, "settings.read", () -> {
            openServerConfiguration(current, (Object) server);
        });
    }

    @Override
    public void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String initialTab,
                                        String diskMiB) {
        openServerConfiguration(current, server, initialTab, diskMiB, null);
    }

    @Override
    public void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String initialTab,
                                        String diskMiB, String setting) {
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) { CollaborationSettings.open(current, remotelyClient, this, guest, initialTab, setting); return; }
        if (directServer(server)) { openDirectSettings(current, server, initialTab, setting); return; }
        if (demo()) {
            openServerConfiguration(current, server);
            return;
        }
        withCapability(server, "settings.read", () -> ScreenManager.getInstance().navigate(current,
                new ServerConfigurationScreen(current, server, null, remotelyClient, initialTab, diskMiB).focusSetting(setting)));
    }

    @Override
    public void openServerConfiguration(Screen current, Object instance) {
        CollaborationGuestTarget guest = collaborationGuest(instance);
        if (guest != null) { CollaborationSettings.open(current, remotelyClient, this, guest); return; }
        if (shared(instance)) { unavailable(Action.SERVER_CONFIGURATION); return; }
        ServerModels.ClientServerView server = serverView(instance);
        if (server == null) {
            unavailable(Action.SERVER_CONFIGURATION);
            return;
        }
        if (directServer(server)) { openDirectSettings(current, server, null, null); return; }
        application.setScreen(new ServerConfigurationScreen(current, server, null, remotelyClient));
    }

    private void openDirectSettings(Screen current, ServerModels.ClientServerView server, String tab, String setting) {
        withCapability(server, "settings.read", () -> {
            BrowserRemoteHosts hosts = directHosts();
            BrowserRemoteHosts.Workspace workspace = hosts == null ? null : hosts.workspace(server);
            if (workspace == null) { unavailable(Action.SERVER_CONFIGURATION); return; }
            SshHostFiles files = workspace.files();
            CollaborationSettings.openController(current, remotelyClient, this, server, files, files.documents(),
                    workspace::settingsRequest, workspace::selected, tab, setting);
        });
    }

    @Override
    public ServerSettingsFeature.Access configurationAccess(Object value) {
        CollaborationGuestTarget guest = collaborationGuest(value);
        if (guest != null) return guest.configurationAccess();
        if (shared(value)) return ServerSettingsFeature.Access.NONE;
        return serverView(value) == null ? ServerSettingsFeature.Access.NONE : ServerSettingsFeature.Access.FILES;
    }

    @Override
    public ServerConfigurationTarget configurationTarget(Object value) {
        CollaborationGuestTarget guest = collaborationGuest(value);
        if (guest != null) return guest.configuration();
        if (shared(value)) return ServerConfigurationTarget.unavailable(value);
        if (value instanceof BrowserServerConfigurationTarget target) return target;
        if (value instanceof ServerModels.ClientServerView server) {
            if (demo() && browserApi() != null) {
                var preview = browserApi().demoPreview(serverId(server)).getNow(null);
                if (preview != null) return preview.configuration(() -> new BrowserServerConfigurationTarget(server).copy(server.name));
            }
            return new BrowserServerConfigurationTarget(server);
        }
        return ServerConfigurationTarget.unavailable(value);
    }

    @Override
    public ServerConfigurationTarget copyConfigurationTarget(Object value, String name) {
        ServerConfigurationTarget target = configurationTarget(value);
        return target instanceof BrowserServerConfigurationTarget browser ? browser.copy(name) : target;
    }

    @Override
    public ServerConfigurationTarget createConfigurationTarget() {
        return BrowserServerConfigurationTarget.create();
    }

    @Override
    public void configureTargetDefaults(ServerConfigurationTarget target) {
        if (!(target instanceof BrowserServerConfigurationTarget browser)) return;
        browser.backend("RESTUDIO", Map.of());
        browser.property("server-port", "25565");
    }

    @Override
    public void applyTargetPreset(ServerConfigurationTarget target, Object preset) {
        if (!(target instanceof BrowserServerConfigurationTarget browser)
                || !(preset instanceof HostedResourceContext.ModpackSelection modpack)) {
            ServerScreenHost.super.applyTargetPreset(target, preset);
            return;
        }
        browser.linkModpack(modpack.provider(), modpack.projectId(), modpack.versionId(), modpack.versionNumber());
        if (modpack.loader() != null && !modpack.loader().isBlank()) {
            browser.softwareValue(modpack.loader());
        }
    }

    @Override
    public ServerScreenHost.ConfigurationValues configurationValues(Object value) {
        if (!(value instanceof BrowserServerConfigurationTarget target)) return ServerScreenHost.super.configurationValues(value);
        return new ServerScreenHost.ConfigurationValues(target.name(), target.version(), target.software(), target.software(),
                target.build(), target.linkedModpack(), target.properties());
    }

    @Override
    public void setConfigurationName(Object value, String name) {
        configurationTarget(value).name(name);
    }

    @Override
    public void setConfigurationState(Object value, String state) {
        ServerConfigurationTarget target = configurationTarget(value);
        target.state(state);
        if (target instanceof BrowserServerConfigurationTarget browser) {
            updateServerState(browser.view(), ServerState.parse(state));
        }
    }

    @Override
    public void copyConfigurationState(Object source, Object destination) {
        ServerConfigurationTarget from = configurationTarget(source);
        ServerConfigurationTarget to = configurationTarget(destination);
        if (from instanceof BrowserServerConfigurationTarget sourceTarget && to instanceof BrowserServerConfigurationTarget target) {
            target.name(sourceTarget.name());
            target.backend(sourceTarget.backendType(), sourceTarget.backendCredentials());
            target.versionValue(sourceTarget.version());
            target.softwareValue(sourceTarget.software());
            target.buildValue(sourceTarget.build());
            sourceTarget.properties().forEach(target::property);
        }
    }

    @Override
    public void removeConfigurationProperty(Object value, String key) {
        configurationTarget(value).removeProperty(key);
    }

    @Override
    public void setConfigurationProperty(Object value, String key, String propertyValue) {
        configurationTarget(value).property(key, propertyValue);
    }

    @Override
    public void recordConfigurationLog(Object value, String message) {
        configurationTarget(value).log(message);
    }

    @Override
    public Async<Void> loadInstanceProperties(Object value, boolean remote) {
        if (!(value instanceof BrowserServerConfigurationTarget target)) return Async.completed(null);
        HostContext context = captureContext();
        BrowserRemotelyServerApi browserApi = browserApi();
        String id = target.id();
        if (browserApi == null || id.isBlank()) return Async.completed(null);
        return capabilityOperation(target.view(), "files.read", () -> browserApi.readConfiguration(id, "server.properties")
                .thenAccept(content -> {
                    if (isCurrent(context)) target.replaceProperties(parseProperties(content));
                })).handle((ignored, failure) -> {
                    if (failure != null && isSessionExpired(failure)) {
                        if (failure instanceof RuntimeException runtime) throw runtime;
                        throw new IllegalStateException(failure);
                    }
                    if (failure == null || !isCurrent(context)) return null;
                    application.notify("Server Properties Unavailable", "Could Not Load Server Properties. Existing Values Were Kept.", ReSyncNotificationLevel.WARN, failure);
                    return null;
                });
    }

    @Override
    public <T> Async<T> configurationLoad(String operation, Async<T> load, Supplier<T> fallback) {
        HostContext context = captureContext();
        return load.handle((value, failure) -> {
            if (failure != null && isSessionExpired(failure)) {
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException(failure);
            }
            if (failure == null) return value;
            if (!isRecoverableConfigurationFailure(failure)) {
                if (failure instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException(failure);
            }
            if (!isCurrent(context)) return fallback.get();
            application.notify("Server Configuration Partially Unavailable", (operation == null || operation.isBlank() ? "Some Configuration" : operation) + " Could Not Be Loaded. Available Settings Remain Open.", ReSyncNotificationLevel.WARN, failure);
            return fallback.get();
        });
    }

    @Override
    public Async<Void> reloadInstanceSettings(Object value, boolean remote) {
        return Async.completed(null);
    }

    @Override
    public boolean usesInstanceMetadataReloads() {
        return false;
    }

    @Override
    public boolean refreshGeneralAfterProperties() {
        return false;
    }

    @Override
    public ServerSettingsDataController createServerSettingsController(Object value, ServerSettingsSnapshot snapshot) {
        if (!(value instanceof BrowserServerConfigurationTarget target) || browserApi() == null || target.id().isBlank()) {
            return ServerSettingsDataController.unavailable();
        }
        HostedSettingsDocuments documents = configurationDocuments(target, false);
        var catalogs = remotelyClient == null ? null : remotelyClient.getComposition().serverSettingsCatalogService();
        FlowManager flowManager = flowManager();
        var token = flowManager == null ? null : flowManager.currentServerConnectionToken(target.id());
        var view = catalogs == null ? null : catalogs.open(target.id(), token == null ? 0L : token.generation(), target.minecraftVersion());
        return documents.controller(target, view, ScreenManager.getInstance()::execute);
    }

    @Override
    public ServerSettingsDataController createNewServerSettingsController(Object value, ServerSettingsSnapshot snapshot) {
        if (!(value instanceof BrowserServerConfigurationTarget target)) return ServerSettingsDataController.unavailable();
        HostedSettingsDocuments documents = HostedSettingsDocuments.fresh();
        var catalogs = remotelyClient == null ? null : remotelyClient.getComposition().serverSettingsCatalogService();
        var view = catalogs == null ? null : catalogs.open(target.id(), 0L, target.minecraftVersion());
        return documents.controller(target, view, ScreenManager.getInstance()::execute);
    }

    @SuppressWarnings("unchecked")
    static <T> Async<T> residentCatalog(Map<String, Async<?>> requests, String key, Supplier<Async<T>> fetch) {
        Async<?> existing = requests.get(key);
        Async<T> result;
        if (existing != null) result = (Async<T>) existing;
        else {
            result = fetch.get();
            requests.put(key, result);
            Async<T> admitted = result;
            result.whenComplete((value, failure) -> {
                if (failure != null) requests.remove(key, admitted);
            });
        }
        Async<T> consumer = Async.pending();
        result.whenComplete((value, failure) -> {
            if (failure == null) consumer.complete(value);
            else consumer.fail(failure);
        });
        return consumer;
    }

    @Override
    public ServerScreenHost.ConfigurationUi createConfigurationUi(Screen owner, ConfigurationState state,
                                                                  ServerSettingsDataController settingsController,
                                                                  Map<String, String> remoteVariables,
                                                                  List<String> extraFiles,
                                                                  Runnable reloadDataDrivenSettings,
                                                                  BooleanSupplier allowServerSoftwareChange) {
        if (state == null || !(state.draft() instanceof BrowserServerConfigurationTarget target)) {
            return ServerScreenHost.super.createConfigurationUi(owner, state, settingsController, remoteVariables, extraFiles,
                    reloadDataDrivenSettings, allowServerSoftwareChange);
        }
        BrowserServerConfigurationTarget original = state.original() instanceof BrowserServerConfigurationTarget value ? value : null;
        BrowserServerConfigurationTarget managed = original == null ? target : original;
        BrowserRemotelyServerApi api = browserApi();
        Map<String, Async<?>> catalogRequests = new LinkedHashMap<>();
        VersionSettingsCatalog catalog = new VersionSettingsCatalog() {
            private <T> Async<T> resident(String key, Supplier<Async<T>> fetch) {
                return residentCatalog(catalogRequests, key, fetch);
            }

            @Override public Async<List<GameVersion>> gameVersions() { return resident("game", api::getCatalogGameVersions); }
            @Override public Async<List<ModLoaderVersion>> modLoaderVersions(ModLoader loader, String gameVersion) {
                return resident("loader:" + loader + ':' + gameVersion, () -> api.getCatalogModLoaderVersions(loader, gameVersion));
            }
            @Override public Async<Map<String, Software>> software() { return resident("software", api::getCatalogSoftware); }
            @Override public Async<Map<String, Version>> versions(String software) {
                return resident("versions:" + software, () -> api.getCatalogVersions(software));
            }
            @Override public Async<List<Build>> builds(String software, String version) {
                return resident("builds:" + software + ':' + version, () -> demo()
                        ? versions(software).thenCompose(values -> values.containsKey(version) ? api.getCatalogBuilds(software, version)
                                : Async.completed(List.of(new Build("latest", "Latest"))))
                        : api.getCatalogBuilds(software, version));
            }
        };
        DiscordRpcSettingsController.InstanceSettings discord = new DiscordRpcSettingsController.InstanceSettings() {
            @Override public String get(String key, String fallback) { return target.property(key) == null ? fallback : target.property(key); }
            @Override public void set(String key, String value) { target.property(key, value); }
            @Override public void remove(String key) { target.removeProperty(key); }
        };
        HostedSettingsDocuments documents = configurationDocuments(target, true);
        ServerLiveSettingsProvider liveSettings = browserLiveSettingsProvider(target);
        ServerConfigurationUiPlatform platform = new ServerConfigurationUiPlatform() {
            @Override public Object target() { return target; }
            @Override public Object originalTarget() { return original == null ? target : original; }
            @Override public String name() { return target.name(); }
            @Override public boolean linkedModpack() { return target.linkedModpack(); }
            @Override public VersionSettingsTarget versionTarget() { return target; }
            @Override public VersionSettingsCatalog versionCatalog() { return catalog; }
            @Override public ModpackSettingsTarget modpackTarget() { return target; }
            @Override public ModpackSettingsTarget managedModpackTarget() { return managed; }
            @Override public ModpackSettingsProvider modpackProvider() { return browserModpackProvider(target); }
            @Override public DiscordRpcSettingsController.InstanceSettings discordSettings() { return discord; }
            @Override public SettingsActionCapability discordCapability() { return SettingsActionCapability.supported("settings.discord-rpc"); }
            @Override public ServerFeatureSettingsProvider featureSettingsProvider() { return new BrowserServerFeatureSettingsProvider(target); }
            @Override public ServerGeneralSettingsProvider generalSettingsProvider() { return new BrowserServerGeneralSettingsProvider(target); }
            @Override public ServerPlanSettingsProvider planSettingsProvider() { return api::getPlans; }
            @Override public ServerJvmSettingsProvider jvmSettingsProvider() { return null; }
            @Override public BackupSettingsProvider backupProvider() {
                return demo() ? BackupSettingsProvider.unavailable(false, true, "Backups Are Not Available In Reactor Demo")
                        : BackupSettingsProvider.managed(owner, BrowserHostedSettingsProviders.backups(api, target.id(), configStore()));
            }
            @Override public AsyncServerScheduleFeature scheduleProvider() {
                return BrowserHostedSettingsProviders.schedules(api, target.id());
            }
            @Override public PortManagementSettingsProvider portProvider() {
                return demo() ? PortManagementSettingsProvider.unavailable("Network Changes Are Not Available In Reactor Demo")
                        : BrowserHostedSettingsProviders.ports(api, target.id());
            }
            @Override public SubuserSettingsProvider subuserProvider() {
                return demo() ? SubuserSettingsProvider.unavailable("Sharing Is Not Available In Reactor Demo")
                        : BrowserHostedSettingsProviders.subusers(api, target.id());
            }
            @Override public ServerCollaborationSettingsProvider collaborationSettingsProvider() {
                return collaborationSettings(target.view());
            }
            @Override public PlayerActionsFileProvider playerActionsFileProvider() {
                return demo() ? new UnavailablePlayerActionsFileProvider("Unavailable In Reactor Demo")
                        : new BrowserPlayerActionsFileProvider(api, target.id());
            }
            @Override public ServerLiveSettingsProvider liveSettingsProvider() { return liveSettings; }
            @Override public ServerExtraSettingsController.DocumentAccess documentAccess() { return documents; }
        };
        return ServerConfigurationUiComposition.create(owner, state, settingsController, remoteVariables, extraFiles,
                reloadDataDrivenSettings, allowServerSoftwareChange, defaultInstanceLocation(), platform);
    }

    private HostedSettingsDocuments configurationDocuments(BrowserServerConfigurationTarget target, boolean enforceCapabilities) {
        BrowserRemotelyServerApi api = browserApi();
        HostContext context = captureContext();
        return new HostedSettingsDocuments(
                path -> configurationOperation(context, target, enforceCapabilities, "files.read", () -> api.readConfiguration(target.id(), path)),
                (path, content) -> configurationOperation(context, target, enforceCapabilities, "files.write", () -> api.writeConfiguration(target.id(), path, content)),
                path -> configurationOperation(context, target, enforceCapabilities, "files.list", () -> api.listFiles(target.id(), path)).thenApply(files -> files == null ? List.of()
                        : files.stream().filter(Objects::nonNull).map(file -> new Entry(file.name, !file.isFile))
                        .filter(entry -> !entry.name().isBlank()).toList()));
    }

    private <T> Async<T> configurationOperation(HostContext context, BrowserServerConfigurationTarget target, boolean enforceCapabilities, String action,
                                               Supplier<Async<T>> operation) {
        if (!isCurrent(context)) return Async.failed(new IllegalStateException("Browser Session Expired"));
        return observeSessionFailure(enforceCapabilities ? capabilityOperation(target.view(), action, operation) : operation.get(), context);
    }

    private ServerLiveSettingsProvider browserLiveSettingsProvider(BrowserServerConfigurationTarget target) {
        return new ServerLiveSettingsAuthority(new ReSyncServerLiveSettingsProvider(flowManager(), target.id()),
                new UnavailableServerLiveSettingsProvider("MSMP Requires A Direct Authenticated Management Connection"));
    }

    private ModpackSettingsProvider browserModpackProvider(BrowserServerConfigurationTarget serverTarget) {
        return new HostedModpackSettings(resourceMarketplace(), target -> modpackContext(browserModpackTarget(target, serverTarget)),
                application::setScreen, this::execute);
    }

    private BrowserServerConfigurationTarget browserModpackTarget(ModpackSettingsTarget target, BrowserServerConfigurationTarget fallback) {
        return target instanceof BrowserServerConfigurationTarget browser ? browser : fallback;
    }

    private HostedResources modpackContext(BrowserServerConfigurationTarget target) {
        if (target.id().isBlank()) return new HostedResourceContext(resourceMarketplace(), browserApi(), "", target.version(), target.software(), this,
                configStore(), capabilities(target.view()), target.view());
        return resourceSessions().context(target.view(), capabilities(target.view()), target.version(), target.software());
    }

    @Override
    public Async<List<String>> listInstanceFiles(Object value) {
        if (!(value instanceof BrowserServerConfigurationTarget target) || browserApi() == null || target.id().isBlank()) {
            return Async.completed(List.<String>of());
        }
        HostContext context = captureContext();
        return capabilityOperation(target.view(), "files.list", () -> browserApi().listFiles(target.id(), "/")
                .thenApply(files -> files == null ? List.<String>of() : files.stream().filter(Objects::nonNull)
                        .map(file -> file.name == null ? "" : file.name).filter(name -> !name.isBlank()).toList()))
                .handle((files, failure) -> {
                    if (failure != null && isSessionExpired(failure)) {
                        if (failure instanceof RuntimeException runtime) throw runtime;
                        throw new IllegalStateException(failure);
                    }
                    if (failure == null) return files == null ? List.<String>of() : files;
                    if (!isCurrent(context)) return List.<String>of();
                    application.notify("Server File Discovery Unavailable", "Could Not Load The Server File List. Settings Remain Available.", ReSyncNotificationLevel.WARN, failure);
                    return List.<String>of();
                });
    }

    @Override
    public Async<Void> saveInstanceConfiguration(Object value, ServerSettingsDataController settingsController) {
        if (!(value instanceof BrowserServerConfigurationTarget target) || browserApi() == null || target.id().isBlank()) {
            return Async.failed(new UnsupportedOperationException("Hosted Server Configuration Is Unavailable"));
        }
        BrowserRemotelyServerApi api = browserApi();
        if (demo()) return api.demoPreview(target.id()).thenAccept(preview -> preview.configuration(target.copy(target.name())));
        return capabilityOperation(target.view(), "settings.write", () -> api.renameServer(target.id(), target.name()).thenApply(ignored -> null));
    }

    @Override
    public Async<Void> applyInstanceEdit(Object original, Object template, String newName,
                                         boolean repairStartScript, boolean reinstallSoftware,
                                         Notification notification,
                                         ServerSettingsDataController settingsController) {
        if (!(template instanceof BrowserServerConfigurationTarget target) || browserApi() == null || target.id().isBlank()) {
            return Async.failed(new UnsupportedOperationException("Hosted Server Configuration Is Unavailable"));
        }
        BrowserRemotelyServerApi api = browserApi();
        if (demo()) {
            HostContext context = captureContext();
            return api.demoPreview(target.id()).thenCompose(preview -> {
                if (!isCurrent(context)) return Async.failed(new IllegalStateException("Demo Session Ended"));
                Async<Void> save = settingsController == null ? Async.completed(null) : settingsController.save(target);
                return save.thenRun(() -> {
                    if (!isCurrent(context)) throw new IllegalStateException("Demo Session Ended");
                    preview.configuration(target.copy(newName == null ? target.name() : newName));
                    application.notify("Configuration Preview Saved", "These Changes Stay In Your Demo Session", ReSyncNotificationLevel.INFO);
                });
            });
        }
        Async<Void> result = capabilityOperation(target.view(), "settings.write",
                () -> api.renameServer(target.id(), newName == null ? target.name() : newName));
        if (reinstallSoftware) {
            result = result.thenCompose(ignored -> capabilityOperation(target.view(), "settings.write",
                    () -> api.reinstallServer(target.id())));
        }
        return settingsController == null ? result : result.thenCompose(ignored -> settingsController.save(target));
    }

    @Override
    public Async<Void> writeInstanceFile(Object value, String path, String content) {
        if (!(value instanceof BrowserServerConfigurationTarget target) || browserApi() == null || target.id().isBlank()) {
            return Async.failed(new UnsupportedOperationException("Hosted Server Files Are Unavailable"));
        }
        return capabilityOperation(target.view(), "files.write", () -> browserApi().writeConfiguration(target.id(), path, content));
    }

    @Override
    public Async<ServerModels.CheckoutResponse> createHostedCheckout(String serverName, String planName,
                                                                       Map<String, String> environment,
                                                                       Map<String, String> fileConfigs,
                                                                       String subdomain,
                                                                       ServerModels.CustomPlanRequest customPlan) {
        BrowserRemotelyServerApi api = browserApi();
        return api == null ? Async.failed(new UnsupportedOperationException("Hosted Checkout Is Unavailable"))
                : api.createHostedCheckout(serverName, planName, environment, fileConfigs, subdomain, customPlan);
    }

    @Override
    public Async<Void> renameInstance(Object instance, String name) {
        ServerModels.ClientServerView server = serverView(instance);
        if (server == null || serverId(server).isBlank()) {
            return Async.failed(new IllegalArgumentException("Server Identifier Is Unavailable"));
        }
        String previousName = server.name;
        return capabilityOperation(server, "settings.write", () -> serverApi.renameServer(serverId(server), name))
                .thenApply(ignored -> {
                    server.name = name;
                    return (Void) null;
                }).exceptionally(failure -> {
                    server.name = previousName;
                    throw failure instanceof RuntimeException runtime ? runtime : new IllegalStateException(failure);
                });
    }

    @Override
    public Async<Void> renameRemoteServer(Object instance, String name) {
        return Async.completed(null);
    }

    private void resolveDevelopmentBinding(ServerModels.ClientServerView server,
                                           Consumer<DeveloperCapabilityProvider.Workspace.Binding> completion) {
        BrowserRemotelyServerApi api = browserApi();
        String id = serverId(server);
        HostContext context = captureContext();
        if (api == null || id.isBlank() || !isCurrent(context) || !api.developerAvailable()) {
            if (completion != null) completion.accept(null);
            return;
        }
        String key = developmentKey(id);
        DeveloperCapabilityProvider provider = developerProviders.computeIfAbsent(key, ignored -> api.developer(id));
        DeveloperCapabilityProvider.Workspace.Binding cached = developerBindings.get(key);
        if (resolvedDeveloperBindings.contains(key)) {
            if (completion != null) completion.accept(cached);
            return;
        }
        if (completion != null) developerBindingWaiters.computeIfAbsent(key, ignored -> new ArrayList<>()).add(completion);
        if (developerBindingRequests.putIfAbsent(key, context) != null) return;
        provider.workspace().current().whenComplete((binding, failure) -> application.execute(() -> {
            if (!sameHostContext(context, developerBindingRequests.get(key)) || !isCurrent(context)) return;
            developerBindingRequests.remove(key);
            if (!Objects.equals(key, developmentKey(id)) || !api.developerAvailable()) {
                developerBindings.remove(key);
                resolvedDeveloperBindings.remove(key);
                List<Consumer<DeveloperCapabilityProvider.Workspace.Binding>> waiters = developerBindingWaiters.remove(key);
                if (waiters != null) waiters.forEach(waiter -> waiter.accept(null));
                return;
            }
            if (failure == null) resolvedDeveloperBindings.add(key);
            if (failure == null && binding != null) developerBindings.put(key, binding);
            else developerBindings.remove(key);
            if (failure == null && binding != null && application.getCurrentScreen() instanceof ServerDetailsScreen details) {
                details.refreshDevelopmentAvailability(server);
            }
            List<Consumer<DeveloperCapabilityProvider.Workspace.Binding>> waiters = developerBindingWaiters.remove(key);
            if (waiters != null) waiters.forEach(waiter -> waiter.accept(failure == null ? binding : null));
        }));
    }

    private String developmentKey(String serverId) {
        BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
        return BrowserLaunchSession.authorityKey() + ":" + firstNonBlank(session.subjectId(), session.grantId()) + ":" + serverId;
    }

    @Override
    public void openWorld(Screen current, ServerModels.ClientServerView server) {
        if (openCollaborationWorld(current, server)) return;
        if (demo()) {
            unavailable(Action.WORLD);
            return;
        }
        if (!isCurrent(captureContext())) return;
        FlowManager flowManager = flowManager();
        if (flowManager == null) {
            unavailable(Action.WORLD);
            return;
        }
        if (directServer(server)) {
            withCapability(server, BrowserRemoteHosts.WORLD_MAP, () -> {
                if (current == null || ScreenManager.getInstance().isScreenActive(current)) {
                    FlowManagerUiAdapter.forHost(application).openWorldMap(flowManager, application, serverId(server), server, "world", current);
                }
            });
        } else {
            flowManager.openWorldMap(serverId(server), server, "world");
        }
    }

    @Override
    public void duplicateServer(Screen current, ServerModels.ClientServerView server) {
        HostContext context = captureContext();
        if (!isCurrent(context)) return;
        String name = server == null || server.name == null || server.name.isBlank() ? "Server Copy" : server.name + " Copy";
        withCapability(server, "server.duplicate", () -> serverApi.duplicateServer(serverId(server), name, UUID.randomUUID().toString()).whenComplete((copy, failure) ->
                execute(() -> {
                    if (!isCurrent(context)) return;
                    if (failure != null) {
                        application.notify("Duplicate Failed", failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
                        return;
                    }
                    handleDuplicate(serverId(server), copy, false, context);
                })));
    }

    private void handleDuplicate(String serverId, RemotelyServerApi.DuplicateServerResult result, boolean polling, HostContext context) {
        if (!isCurrent(context)) return;
        if (result == null) {
            application.notify("Duplicate Failed", "Duplicate Status Unavailable", ReSyncNotificationLevel.ERROR);
            return;
        }
        if (result.checkoutUrl() != null && !result.checkoutUrl().isBlank()) {
            application.setClipboard(result.checkoutUrl());
            application.notify("Checkout Link Copied", "Complete Checkout To Create The Server", ReSyncNotificationLevel.SUCCESS);
            return;
        }
        String status = result.status() == null ? "" : result.status().toUpperCase();
        if ("COMPLETED".equals(status)) {
            application.notify("Server Duplicated", "Server Is Ready", ReSyncNotificationLevel.SUCCESS);
            return;
        }
        if ("FAILED".equals(status) || "EXPIRED".equals(status)) {
            application.notify("Duplicate Failed", result.phase() == null || result.phase().isBlank() ? status : result.phase(), ReSyncNotificationLevel.ERROR);
            return;
        }
        if (!polling) application.notify("Server Duplicate", "Server Duplication Started", ReSyncNotificationLevel.INFO);
        if (result.intentId() == null || result.intentId().isBlank()) return;
        schedule(() -> {
            if (!isCurrent(context)) return;
            serverApi.duplicateStatus(serverId, result.intentId()).whenComplete((next, failure) -> execute(() -> {
                if (!isCurrent(context)) return;
                if (failure != null) {
                    application.notify("Duplication Status Unavailable", failureMessage(failure), ReSyncNotificationLevel.WARN, failure);
                    return;
                }
                handleDuplicate(serverId, next, true, context);
            }));
        }, Duration.ofSeconds(2));
    }

    @Override
    public void deleteServer(Screen current, ServerModels.ClientServerView server) {
        HostContext context = captureContext();
        if (!isCurrent(context)) return;
        Runnable closeDeletedTabs = captureDeletedServerTabs(server);
        withCapability(server, "server.delete", () -> serverApi.deleteServer(serverId(server), server == null ? "" : server.name).whenComplete((ignored, failure) ->
                execute(() -> {
                    if (!isCurrent(context)) return;
                    if (failure != null) {
                        application.notify("Delete Failed", failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
                        return;
                    }
                    ServerUiCapabilityProvider retiredCapabilities = capabilityProviders.remove(serverId(server));
                    if (retiredCapabilities != null) retiredCapabilities.invalidate();
                    closeDeletedTabs.run();
                    application.notify("Server Deleted", "Server Deleted", ReSyncNotificationLevel.SUCCESS);
                    if (remotelyClient != null) remotelyClient.openServerManager(null);
                })));
    }

    @Override
    public void createServer(Screen current) {
        if (demo()) {
            unavailable(Action.CREATE_SERVER);
            return;
        }
        if (remotelyClient == null) {
            unavailable(Action.CREATE_SERVER);
            return;
        }
        application.setScreen(new ServerConfigurationScreen(current, null, null, remotelyClient, true, null));
    }

    @Override
    public void createServer(Screen current, ServerScreenHost.HostView host) {
        if (!directHost(host)) {
            createServer(current);
            return;
        }
        if (!directHostAction(host, BrowserRemoteHosts.CREATE).available() || remotelyClient == null) {
            unavailable(Action.CREATE_SERVER);
            return;
        }
        application.setScreen(new ServerConfigurationScreen(current, null, host, remotelyClient));
    }

    @Override
    public void configureRemoteTarget(ServerConfigurationTarget target, ServerScreenHost.HostView host, ServerConfigurationTarget source) {
        if (directHost(host) && target instanceof BrowserServerConfigurationTarget browser) {
            browser.backend(BrowserRemoteHosts.SERVER_TYPE, Map.of());
        }
    }

    @Override
    public Async<Object> createRemoteInstance(Object value, ServerScreenHost.HostView host, Map<String, String> files,
                                              Consumer<InstallationProgress> progress) {
        BrowserRemoteHosts remote = directHosts();
        if (remote == null || !directHost(host) || !(value instanceof BrowserServerConfigurationTarget target)) {
            return Async.failed(new IllegalStateException("The Selected Controller Is Unavailable"));
        }
        ContentModels.ServerCreation input = ServerCreationFlow.serverInput(target, files);
        return remote.create(host.id(), BrowserRemoteHosts.CREATE, "server-create", input, ContentModels.ServerCreation.class,
                        progress == null ? null : receipt -> progress.accept(new InstallationProgress(receipt.detail(), receipt.progress())))
                .thenApply(created -> {
                    notifyBrowserListeners(runtimeChangeListeners);
                    return created;
                });
    }

    private static boolean directHost(ServerScreenHost.HostView host) {
        return host != null && BrowserRemoteHosts.HOST_TYPE.equals(host.type());
    }

    private ActionAvailability directHostAction(ServerScreenHost.HostView host, String operation) {
        BrowserRemoteHosts remote = directHosts();
        return remote != null && remote.allowsHostAction(host.id(), operation) ? ActionAvailability.enabled()
                : ActionAvailability.disabled("The Controller Does Not Offer This Action In Approved Storage");
    }

    @Override
    public void importServer(Screen current) {
        if (demo()) {
            unavailable(Action.IMPORT_SERVER);
            return;
        }
        unavailable(Action.IMPORT_SERVER);
    }

    @Override
    public void openRemoteHost(Screen current) {
        ActionAvailability availability = remoteHostAvailability();
        if (!availability.available()) {
            application.notify("Add Remote Host Unavailable", availability.reason(), ReSyncNotificationLevel.WARN);
            return;
        }
        if (!authenticated()) {
            signIn(current, () -> openRemoteHost(current));
            return;
        }
        if (current instanceof ServerManagerScreen manager) {
            manager.openRemoteHostEditor();
        } else if (ScreenManager.getInstance().getDesktopSuperScreen() instanceof ServerManagerScreen manager) {
            application.setScreen(manager);
            manager.openRemoteHostEditor();
        } else if (remotelyClient != null) {
            ServerManagerScreen manager = new ServerManagerScreen(current, remotelyClient);
            manager.openRemoteHostEditor();
            application.setScreen(manager);
        } else {
            application.notify("Add Remote Host Unavailable", "Open Servers To Add A Host", ReSyncNotificationLevel.WARN);
        }
    }

    private ActionAvailability remoteHostAvailability() {
        return remoteHostAvailability(!closed && browserApi() != null, demo() || !BrowserLaunchSession.impersonationToken().isBlank(),
                !authenticated() || BrowserRemoteHosts.authorized(BrowserLaunchSession.authorityKey()));
    }

    static ActionAvailability remoteHostAvailability(boolean connected, boolean restricted, boolean sessionReady) {
        if (!connected) return ActionAvailability.disabled("Reconnect To Add A Host");
        if (restricted) return ActionAvailability.disabled("Host Setup Requires The Owner Account");
        return sessionReady ? ActionAvailability.enabled() : ActionAvailability.disabled("Reconnect Your Account To Add A Host");
    }

    @Override
    public void openInbox(Screen current) {
        application.setScreen(new InboxScreen(current));
    }

    @Override
    public void openSettings(Screen current) {
        openSettings(current, null);
    }

    @Override
    public List<String> extraGlobalSettingTabs() { return List.of("Connections"); }

    @Override
    public void openSettings(Screen current, String initialTab) {
        openSettings(current, initialTab, null);
    }

    @Override
    public void openSettings(Screen current, String initialTab, String setting) {
        if (demo()) {
            unavailable(Action.HOST_SETTINGS);
            return;
        }
        if (!(current instanceof ReScreen parent)) {
            unavailable(Action.HOST_SETTINGS);
            return;
        }
        Object configured = remotelyClient == null ? null : remotelyClient.getComposition().configManager();
        if (!(configured instanceof BrowserRemotelyConfigStore config)) {
            unavailable(Action.HOST_SETTINGS);
            return;
        }
        application.setScreen(SettingsScreenFactory.createGlobalSettingsScreen(parent, config,
                BrowserGlobalSettingsProviders.create(parent, config, browserApi(), this), initialTab).focusSetting(setting));
    }

    @Override
    public void openReactorPlan(Screen current, ServerScreenHost.PlanView plan) {
        if (plan == null || plan.name().isBlank()) {
            openReactorPlans(current);
            return;
        }
        if (remotelyClient == null) {
            unavailable(Action.REACTOR_PLANS);
            return;
        }
        application.setScreen(new ServerConfigurationScreen(current, null, null, remotelyClient, true, plan.name()));
    }

    @Override
    public void openReactorPlans(Screen current) {
        if (demo()) {
            unavailable(Action.REACTOR_PLANS);
            return;
        }
        application.hostActionHandler().openBrowser("https://restudiomc.net/hosting");
    }

    @Override
    public void openPanel(Screen current, ServerScreenHost.HostView host) {
        if (demo()) {
            unavailable(Action.OPEN_PANEL);
            return;
        }
        if (host == null || host.address().isBlank()) {
            unavailable(Action.OPEN_PANEL);
            return;
        }
        application.hostActionHandler().openBrowser(host.address());
    }

    @Override
    public void openModpackBrowser(Screen current) {
        if (demo()) {
            unavailable(Action.MODPACK_SERVER);
            return;
        }
        application.notify("Modpack Browser Unavailable", "Browser Modpack Installation Requires A Server Target",
                ReSyncNotificationLevel.WARN);
    }

    @Override
    public void openModpackBrowser(Screen current, ServerScreenHost.HostView remoteHost, boolean reStudioContext) {
        BrowserRemotelyServerApi api = browserApi();
        if (directHost(remoteHost) && api != null && remotelyClient != null && directHostAction(remoteHost, BrowserRemoteHosts.INSTALL_PACK).available()) {
            ServerCreationFlow.openModpacks(current, remoteHost, remotelyClient, resourceMarketplace(), new BrowserResourceHost(this),
                    configStore(), application::setScreen, selection -> installDirectModpack(current, remoteHost, selection));
            return;
        }
        if (!authenticated() || !reStudioContext || api == null || remotelyClient == null) {
            unavailable(Action.MODPACK_SERVER);
            return;
        }
        ServerCreationFlow.openModpacks(current, null, remotelyClient, resourceMarketplace(), new BrowserResourceHost(this),
                configStore(), application::setScreen, null);
    }

    private void installDirectModpack(Screen parent, ServerScreenHost.HostView host, HostedResourceContext.ModpackSelection selection) {
        BrowserRemoteHosts remote = directHosts();
        if (remote == null) { unavailable(Action.MODPACK_SERVER); return; }
        ContentModels.PackInstall input = ServerCreationFlow.packInput(selection);
        application.setScreen(parent);
        runDirectSetup(parent, remote, host, "Installing Modpack", selection.name(), BrowserRemoteHosts.INSTALL_PACK, "install-pack", input, ContentModels.PackInstall.class);
    }

    private <Q> void runDirectSetup(Screen parent, BrowserRemoteHosts remote, ServerScreenHost.HostView host, String title,
                                    String name, String operation, String kind, Q input, Class<Q> type) {
        HostContext scope = captureContext();
        ServerCreationFlow.runDirectSetup(parent, remotelyClient, title, name, () -> isCurrent(scope),
                () -> notifyBrowserListeners(runtimeChangeListeners), progress -> remote.create(host.id(), operation, kind, input, type, progress));
    }

    void openServerResourceBrowser(Screen current, ServerModels.ClientServerView server, ResourceType type) {
        BrowserRemotelyServerApi api = browserApi();
        String id = serverId(server);
        if (api == null || id.isBlank()) {
            unavailable(Action.MODPACK_SERVER);
            return;
        }
        ResourceMarketplaceProviderAdapter marketplace = resourceMarketplace();
        ResourceBrowserContext context = resourceSessions().context(server, capabilities(server));
        application.setScreen(ResourceBrowserScreen.createCached(current, marketplace, context,
                type == null ? ResourceType.MODPACK : type, true, null, true, null));
    }

    @Override
    public void openReports(Screen current) {
        if (demo()) {
            unavailable(Action.REPORTS);
            return;
        }
        application.setScreen(new FeedbackBrowserScreen(current, "Remotely"));
    }

    @Override
    public void signIn(Screen current, Runnable onSuccess) {
        Screen parent = current == null ? application.getCurrentScreen() : current;
        if (parent instanceof ReStudioLoginScreen) return;
        application.setScreen(new ReStudioLoginScreen(parent, () -> {
            if (closed || !BrowserLaunchSession.authenticated()) return;
            sessionExpiryNotified = false;
            application.setScreen(parent);
            if (onSuccess != null) onSuccess.run();
        }));
    }

    private TaskScheduler resourceScheduler() {
        return scheduler == null ? new BrowserTaskScheduler() : scheduler;
    }

    private ResourceMarketplaceProviderAdapter resourceMarketplace() {
        return resourceMarketplace;
    }

    private RemotelyConfigStore configStore() {
        return remotelyClient == null ? null : remotelyClient.getComposition().configManager();
    }

    private GlyphPreviewMode glyphPreviewMode() {
        RemotelyConfigStore config = configStore();
        return config == null ? GlyphPreviewMode.INLINE_HOVER : config.getGlyphPreviewMode();
    }

    private NexoGlyphPreviewAccess glyphPreview(ServerModels.ClientServerView server) {
        if (demo()) return null;
        String id = serverId(server);
        BrowserRemotelyServerApi api = browserApi();
        if (id.isBlank() || api == null) return null;
        return glyphPreviews.computeIfAbsent(id, ignored -> {
            RemotePath root = RemotePath.root();
            RemoteFileSystemProvider files = new BrowserServerFileSystemProvider(this, api, capabilities(server), server);
            return new NexoGlyphPreviewAccess(files, root, new BrowserGlyphPreviewRuntime(api, files, server, root));
        });
    }

    private void bindEditorDecoration(EditorDecorationBinding binding) {
        if (binding == null || binding.editor() == null || !(binding.provider() instanceof BrowserServerFileSystemProvider provider)) return;
        NexoGlyphPreviewAccess access = glyphPreview(provider.server);

        String filePath = binding.filePath() == null ? null : binding.filePath().asString();
        GlyphPreviewRenderer renderer = new GlyphPreviewRenderer(access, filePath, binding.language());
        TextLineDecoration glyphs = access == null ? null : new TextLineDecoration() {
            @Override
            public void draw(TextLineDecorationContext context) {
                renderer.drawEditor(context, glyphPreviewMode());
            }

            @Override
            public void afterDraw(TextLineDecorationOverlayContext context) {
                renderer.drawEditorOverlay(context);
            }

            @Override
            public boolean mouseClicked(TextLineDecorationClickContext context) {
                return renderer.openHoveredAsset(context.mouseX(), context.mouseY(), context.button());
            }
        };
        binding.editor().setLineDecoration(PluginConfigDecoration.compose(glyphs, PluginConfigDecoration.bind(binding, forwarding(provider.server), false)));
        if (access != null) access.refresh();
    }

    private void installFileExplorerRuntime() {
        installFileTags();
        FileExplorerRuntime.installSettingsResolver(this, fileExplorerPersistence::settings);
        FileExplorerRuntime.installSortSaver(this, fileExplorerPersistence::saveSort);
        FileExplorerRuntime.installServerNameResolver(this, serverId -> {
            BrowserRemotelyServerApi api = browserApi();
            if (api == null) return Async.completed(null);
            return guardOperation(api::getServers).thenApply(servers -> {
                if (servers == null) return null;
                for (ServerModels.ClientServerView server : servers) {
                    if (server != null && Objects.equals(serverId, BrowserServerScreenHost.serverId(server))) return server.name;
                }
                return null;
            });
        });
        FileExplorerRuntime.installTabsResolver(this, new FileExplorerRuntime.TabsResolver() {
            @Override
            public void save(String key, List<FileExplorerRuntime.TabDescriptor> tabs, int activeIndex) {
                fileExplorerPersistence.saveTabs(key, tabs, activeIndex);
            }

            @Override
            public FileExplorerRuntime.LoadedState load(String key) {
                return fileExplorerPersistence.loadTabs(key);
            }
        });
    }

    private void installFileTags() {
        if (fileTags != null) fileTags.close();
        HostContext context = captureContext();
        fileTags = new FileTags(fileExplorerPersistence.fileTagStore(() -> isCurrent(context)));
        FileExplorerRuntime.installFileTags(this, fileTags);
    }

    private ResourceMarketplaceProviderAdapter createResourceMarketplace() {
        Clock clock = remotelyClient == null ? null : remotelyClient.getComposition().clock();
        if (clock == null) clock = new BrowserClock();
        BrowserRemotelyServerApi browserApi = serverApi instanceof BrowserRemotelyServerApi value ? value : null;
        HttpTransport transport = browserApi == null ? new BrowserHttpTransport() : browserApi.transport();
        resourceGateway = new BrowserResourceProviderGateway(transport);
        ResourceProviderTransport providerTransport = new ResourceProviderTransport(
                transport, resourceScheduler(), resourceGateway);
        Clock providerClock = clock;
        AsyncReStudioMarketplaceProvider.Client restudioClient = browserApi == null ? null
                : new BrowserReStudioMarketplaceClient(browserApi.browserMarketplace());
        boolean includeReStudio = restudioClient != null;
        return new ResourceMarketplaceProviderAdapter(ResourceProviderCatalog.instantiateBrowser(includeReStudio,
                definition -> ResourceProviderCatalog.createAsync(definition, providerTransport, providerClock, restudioClient)),
                VersionContext.empty(), true);
    }

    @Override
    public void signOut(Screen current) {
        if (impersonating()) {
            endImpersonation();
            return;
        }
        BrowserLaunchSession.signOut();
    }

    void onAuthenticationInvalidated() {
        if (closed) return;
        authenticationCleanupInProgress = true;
        authenticationObserved = false;
        observedAuthenticated = false;
        observedSubjectId = "";
        resourceMarketplace.clearCatalogCache();
        try {
            clearBrowserSessionState();
            BrowserLaunchSession.clearLocalSession();
        } finally {
            authenticationCleanupInProgress = false;
            sessionExpiryNotified = false;
        }
    }

    @Override
    public void openImportExplorer(Screen current, ServerScreenHost.HostView host, ServerModels.ClientServerView server) {
        if (directHost(host)) {
            BrowserRemoteHosts remote = directHosts();
            if (remote == null || !remote.allowsHostAction(host.id(), BrowserRemoteHosts.IMPORT)) {
                unavailable(Action.IMPORT_SERVER);
                return;
            }
            showDirectImports(current, remote, host, "");
            return;
        }
        importServer(current);
    }

    private void showDirectImports(Screen current, BrowserRemoteHosts remote, ServerScreenHost.HostView host, String after) {
        HostContext owner = captureContext();
        remote.importCandidates(host.id(), after).whenComplete((page, failure) -> execute(() -> {
            if (!isCurrent(owner) || !ScreenManager.getInstance().isScreenActive(current)) return;
            if (failure != null) {
                application.notify("Controller Import Unavailable", failureMessage(failure), ReSyncNotificationLevel.WARN, failure);
                return;
            }
            PopupWidget[] visible = new PopupWidget[1];
            PopupWidget.Builder builder = new PopupWidget.Builder("Import Server From " + host.name()).width(435);
            if (page.entries().isEmpty()) builder.addMarkdown("", "No Importable Servers Found In ~/remotely/instances");
            for (ContentModels.ServerImport choice : page.entries()) {
                builder.addRow(choice.folder(), new MountableButtonWidget.Builder(choice.jar()).description("Register This Server With The Controller")
                        .onClick(() -> {
                            visible[0].hide();
                            if (!isCurrent(owner)) return;
                            runDirectSetup(current, remote, host, "Importing Server", choice.folder(), BrowserRemoteHosts.IMPORT, "server-import",
                                    choice, ContentModels.ServerImport.class);
                        }).build());
            }
            if (!page.next().isEmpty()) builder.addTitleAction("Next", () -> {
                visible[0].hide();
                showDirectImports(current, remote, host, page.next());
            }, PopupWidget.TitleActionRole.SECONDARY);
            visible[0] = builder.build();
            visible[0].centerOnOwner().show();
        }));
    }

    @Override
    public boolean supports(Action action) {
        if (action == null) return true;
        if (demo()) return switch (action) {
            case FILE_EXPLORER, GLOBAL_TERMINAL, SIGN_OUT, SERVER_CONFIGURATION -> true;
            default -> false;
        };
        return switch (action) {
            case FILE_EXPLORER, GLOBAL_TERMINAL, DEVELOPMENT, RESYNC_STUDIO, WORLD,
                    SERVER_CONFIGURATION, DUPLICATE_SERVER, DELETE_SERVER, CREATE_SERVER, INBOX,
                    HOST_SETTINGS, REPORTS, SIGN_IN, SIGN_OUT, REACTOR_PLANS, OPEN_PANEL,
                    RESYNC_PROVISION, RESYNC_UPDATE, CUSTOMIZE_ICON, MODPACK_SERVER, RESOURCES -> true;
            case NETWORK_SETTINGS -> BrowserLaunchSession.authenticated();
            case REMOTE_HOST -> remoteHostAvailability().available();
            default -> false;
        };
    }

    @Override
    public void openResources(Screen current) {
        application.setScreen(new ResourcePoolScreen(current, remotelyClient));
    }

    @Override
    public ActionAvailability managerAction(Action action, Object target) {
        if (action == null) return ActionAvailability.enabled();
        if (action == Action.REMOTE_HOST) return remoteHostAvailability();
        if (demo()) return demoManagerAction(action);
        if (target instanceof ServerScreenHost.HostView host && directHost(host)) {
            switch (action) {
                case CREATE_SERVER -> { return directHostAction(host, BrowserRemoteHosts.CREATE); }
                case MODPACK_SERVER -> { return directHostAction(host, BrowserRemoteHosts.INSTALL_PACK); }
                case IMPORT_SERVER -> { return directHostAction(host, BrowserRemoteHosts.IMPORT); }
                default -> { }
            }
        }
        ServerModels.ClientServerView server = serverView(target);
        if (directServer(server)) return serverActionAvailability(server, action);
        ActionAvailability browserAvailability = browserManagerAction(action, target, authenticated());
        if (browserAvailability != null) return browserAvailability;
        return supports(action) ? ActionAvailability.enabled()
                : ActionAvailability.disabled(action.name().replace('_', ' ') + " Is Unavailable");
    }

    static ActionAvailability browserManagerAction(Action action, Object target, boolean authenticated) {
        if (action == null) return ActionAvailability.enabled();
        return switch (action) {
            case CREATE_SERVER, MODPACK_SERVER -> ServerCreationFlow.reactorAction(action, target, authenticated);
            case NETWORK_CREATE -> authenticated ? ActionAvailability.enabled()
                    : ActionAvailability.disabled("Sign In To Create A Reactor Network");
            case NETWORK_IMPORT -> ActionAvailability.disabled("Network Import Requires A Connected Desktop Host");
            case RELAUNCHED_SYNC_SERVER -> ActionAvailability.disabled("Sync From Relaunched Requires The Desktop App");
            case IMPORT_SERVER -> ActionAvailability.disabled("Server Import Requires A Connected Desktop Host");
            default -> null;
        };
    }

    @Override
    public ActionAvailability serverActionAvailability(ServerModels.ClientServerView server, Action action) {
        if (!directServer(server)) return ServerScreenHost.super.serverActionAvailability(server, action);
        if (action == null) return ActionAvailability.disabled("This Action Is Unavailable For The Direct Controller");
        if (action == Action.RESYNC_STUDIO) return ActionAvailability.disabled(SshHostReSync.WEB_UNAVAILABLE);
        String required = switch (action) {
            case FILE_EXPLORER -> "files.list";
            case SERVER_CONFIGURATION -> "settings.read";
            case WORLD -> BrowserRemoteHosts.WORLD_MAP;
            default -> "";
        };
        if (!required.isEmpty()) {
            ServerUiCapabilityProvider.Availability availability = capabilities(server).availability(server, required);
            return availability.available() || availability.retryable() ? ActionAvailability.enabled() : ActionAvailability.disabled(availability.reason());
        }
        return ActionAvailability.disabled("This Action Is Unavailable For The Direct Controller");
    }

    static ActionAvailability demoManagerAction(Action action) {
        if (action == null) return ActionAvailability.enabled();
        return switch (action) {
            case FILE_EXPLORER, GLOBAL_TERMINAL, SIGN_OUT, SERVER_CONFIGURATION -> ActionAvailability.enabled();
            default -> ActionAvailability.disabled("Unavailable In Reactor Demo");
        };
    }

    private void withCapability(ServerModels.ClientServerView server, String action, Runnable operation) {
        HostContext context = captureContext();
        if (!isCurrent(context)) return;
        ServerUiCapabilityProvider provider = capabilities(server);
        ServerUiCapabilityProvider.Availability availability = provider.availability(server, action);
        if (availability.available()) {
            if (!isCurrent(context)) return;
            operation.run();
            return;
        }
        if (availability.retryable()) {
            provider.refresh(server).whenComplete((ignored, failure) -> execute(() -> {
                if (!isCurrent(context)) return;
                if (failure != null) {
                    application.notify("Action Unavailable", failureMessage(failure), ReSyncNotificationLevel.WARN, failure);
                    return;
                }
                ServerUiCapabilityProvider.Availability refreshed = provider.availability(server, action);
                if (refreshed.available() && isCurrent(context)) operation.run();
                else application.notify("Action Unavailable", refreshed.reason(), ReSyncNotificationLevel.WARN, failure);
            }));
            return;
        }
        application.notify("Action Unavailable", availability.reason(), ReSyncNotificationLevel.WARN);
    }

    private <T> Async<T> capabilityOperation(ServerModels.ClientServerView server, String action, Supplier<Async<T>> operation) {
        HostContext context = captureContext();
        if (!isCurrent(context)) return Async.failed(new IllegalStateException("Browser Session Expired"));
        ServerUiCapabilityProvider provider = capabilities(server);
        ServerUiCapabilityProvider.Availability availability = provider.availability(server, action);
        if (availability.available()) return observeSessionFailure(operation.get(), context);
        if (availability.retryable()) {
            return observeSessionFailure(provider.refresh(server).thenCompose(ignored -> {
                if (!isCurrent(context)) return Async.failed(new IllegalStateException("Browser Session Expired"));
                return capabilityOperation(server, action, operation);
            }), context);
        }
        return Async.failed(new UnsupportedOperationException(availability.reason()));
    }

    private Async<Void> startReProxyOperation(ServerModels.ClientServerView server) {
        HostContext context = captureContext();
        String id = serverId(server);
        if (id.isBlank()) return Async.failed(new IllegalArgumentException("Choose A Server"));
        return ReProxyManager.refreshSummary().thenCompose(summary -> {
            Connection connection;
            try {
                connection = ReProxyManager.connectionForServer(id);
            } catch (IllegalStateException unavailable) {
                connection = null;
            }
            if (connection == null) {
                Async<Void> result = Async.pending();
                execute(() -> {
                    if (!isCurrent(context)) {
                        result.completeExceptionally(new IllegalStateException("Browser Session Expired"));
                        return;
                    }
                    try {
                        openSettings(application.getCurrentScreen(), "ReProxy");
                        result.complete(null);
                    } catch (RuntimeException failure) {
                        result.completeExceptionally(failure);
                    }
                });
                return result;
            }
            return ReProxyManager.startConnection(connection);
        });
    }

    private Async<Void> stopReProxyOperation(ServerModels.ClientServerView server) {
        String id = serverId(server);
        if (id.isBlank()) return Async.failed(new IllegalArgumentException("Choose A Server"));
        return ReProxyManager.refreshSummary().thenCompose(summary -> {
            Connection connection = ReProxyManager.connectionForServer(id);
            if (connection == null) return Async.completed(null);
            return ReProxyManager.stopConnection(connection.id(), null);
        });
    }

    private static boolean capabilityLoading(ServerUiCapabilityProvider.Availability availability) {
        return availability != null && "Server Capabilities Are Loading".equals(availability.reason());
    }

    private Async<Void> duplicateOperation(ServerModels.ClientServerView server) {
        if (server == null || serverId(server).isBlank() || serverApi == null) {
            return Async.failed(new IllegalArgumentException("Server Identifier Is Unavailable"));
        }
        String name = server.name == null || server.name.isBlank() ? "Server Copy" : server.name + " Copy";
        return capabilityOperation(server, "server.duplicate",
                () -> serverApi.duplicateServer(serverId(server), name, UUID.randomUUID().toString()).thenApply(ignored -> null));
    }

    private Async<Void> deleteOperation(ServerModels.ClientServerView server) {
        if (server == null || serverId(server).isBlank() || serverApi == null) {
            return Async.failed(new IllegalArgumentException("Server Identifier Is Unavailable"));
        }
        return capabilityOperation(server, "server.delete",
                () -> serverApi.deleteServer(serverId(server), server.name).thenApply(ignored -> null));
    }

    private void execute(Runnable task) {
        if (task == null) return;
        if (scheduler == null) task.run();
        else scheduler.execute(task);
    }

    private void schedule(Runnable task, Duration delay) {
        if (task == null) return;
        if (scheduler == null) task.run();
        else scheduler.schedule(task, delay);
    }

    private BrowserRemotelyServerApi browserApi() {
        return serverApi instanceof BrowserRemotelyServerApi value ? value : null;
    }

    private void handleAuthenticationChange() {
        if (authenticationCleanupInProgress || closed) return;
        observeAuthentication(true);
    }

    private void handleSessionExpiry() {
        if (!closed) notifySessionExpired();
    }

    private void observeAuthentication(boolean clearOnChange) {
        boolean currentAuthenticated = BrowserLaunchSession.authenticated();
        String authority = currentAuthenticated ? BrowserLaunchSession.authorityKey() : "";
        boolean authorityChanged = authenticationObserved && !observedCollaborationAuthority.equals(authority);
        if (authorityChanged) clearHostedShares();
        observedCollaborationAuthority = authority;
        ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
        String currentSubjectId = currentAuthenticated
                ? firstNonBlank(BrowserLaunchSession.metadata().subjectId(), provider == null ? "" : provider.userId()) : "";
        String currentTicket = currentAuthenticated ? BrowserLaunchSession.ticket() : "";
        boolean changed = authenticationEpochChanged(authenticationObserved, observedAuthenticated, observedSubjectId,
                currentAuthenticated, currentSubjectId);
        boolean ticketChanged = authenticationObserved && !Objects.equals(observedTicket, currentTicket);
        authenticationObserved = true;
        observedAuthenticated = currentAuthenticated;
        observedSubjectId = currentSubjectId;
        observedTicket = currentTicket;
        if (clearOnChange && authorityChanged) retireTerminalSources();
        if (ticketChanged) {
            advanceResourceAuthGeneration();
            retireResourceContexts();
        }
        if (clearOnChange && (changed || ticketChanged)) resourceMarketplace.clearCatalogCache();
        if (clearOnChange && changed) {
            clearBrowserSessionState();
            sessionExpiryNotified = false;
        }
    }

    static boolean authenticationEpochChanged(boolean observed, boolean previousAuthenticated, String previousSubjectId,
                                              boolean authenticated, String subjectId) {
        return observed && (previousAuthenticated != authenticated || !Objects.equals(previousSubjectId, subjectId));
    }

    private void clearBrowserSessionState() {
        clearHostedShares();
        clearDirectHosts();
        if (pluginNetworkListening) removeNetworkChangeListener(pluginNetworkChanged);
        pluginNetworkListening = false;
        networkPluginForwarding.values().forEach(NetworkPluginForwarding::close);
        networkPluginForwarding.clear();
        pluginChanges = new NetworkPluginForwarding.Coordinator();
        pluginForwarding.values().forEach(PluginForwarding::close);
        pluginForwarding.clear();
        pluginAuthority = "";
        if (remotelyClient != null) remotelyClient.storageBreakdownIndex().clear();
        advanceHostGeneration();
        if (fileTags != null) fileTags.close();
        if (!closed) installFileTags();
        retireResourceContexts();
        FileExplorerProviders.clearServerRoots(this);
        BrowserRemotelyServerApi browserApi = browserApi();
        if (browserApi != null) {
            browserApi.closeAllTerminals();
            browserApi.resetManagerSnapshot(this);
        }
        if (remotelyClient != null) remotelyClient.getSessionManager().shutdownAll();
        ServerTerminal.shutdownAll();
        retireTerminalSources();
        glyphPreviews.values().forEach(NexoGlyphPreviewAccess::close);
        glyphPreviews.clear();
        developerProviders.clear();
        developerBindings.clear();
        resolvedDeveloperBindings.clear();
        developerBindingRequests.clear();
        developerBindingWaiters.clear();
        serverStates.clear();
        stateRevisions.clear();
        stateListeners.clear();
        stateRequests.clear();
        playerMetrics.clear();
        playerMetricRefreshes.clear();
        playerMetricRequests.clear();
        if (closed) {
            synchronized (resourceContexts) {
                resourceContexts.clear();
            }
        }
    }

    private void advanceHostGeneration() {
        hostGeneration++;
        if (hostGeneration <= 0) hostGeneration = 1L;
        advanceResourceAuthGeneration();
    }

    private void advanceResourceAuthGeneration() {
        resourceGeneration++;
        if (resourceGeneration <= 0) resourceGeneration = 1L;
        resourceAuthGeneration++;
        if (resourceAuthGeneration <= 0) resourceAuthGeneration = 1L;
    }

    ResourceIdentifier resourceIdentifier() {
        if (resourceIdentifier == null) resourceIdentifier = new ResourceIdentifier(configStore());
        return resourceIdentifier;
    }

    Async<Void> maintainResourceIndexes(String instanceId, boolean purge) {
        HostContext owner = captureContext();
        return restudioServers().thenCompose(servers -> {
            if (!isCurrent(owner)) return Async.failed(new Async.Cancellation());
            List<ServerModels.ClientServerView> targets = servers.stream()
                    .filter(server -> instanceId.isBlank() || instanceId.equals(serverId(server))).toList();
            if (!instanceId.isBlank() && targets.isEmpty()) return Async.failed(new IllegalStateException("Instance Is No Longer Available"));
            Async<Void> sequence = instanceId.isBlank()
                    ? resourceIdentifier().maintain(null, purge, new BrowserTaskScheduler()) : Async.completed(null);
            List<String> failures = new ArrayList<>();
            for (ServerModels.ClientServerView server : targets) {
                sequence = sequence.thenCompose(ignored -> {
                    if (!isCurrent(owner)) return Async.failed(new Async.Cancellation());
                    HostedResources resident = resourceSessions().context(server, capabilities(server));
                    List<HostedResources> contexts;
                    synchronized (resourceContexts) {
                        contexts = resourceContexts.stream().filter(context -> serverId(server).equals(context.instanceId())
                                && (context == resident || context.activeInventory())).toList();
                    }
                    Async<Void> refresh = Async.completed(null);
                    for (HostedResources context : contexts) refresh = refresh.thenCompose(value -> context.maintainIndex(purge && !instanceId.isBlank()));
                    return refresh;
                }).handle((ignored, failure) -> {
                    if (failure != null) failures.add(server.name + ": " + failureMessage(failure));
                    return (Void) null;
                });
            }
            return sequence.thenCompose(ignored -> failures.isEmpty() ? Async.completed(null)
                    : Async.failed(new IllegalStateException(String.join("\n", failures))));
        });
    }

    private HostedResourceSessions resourceSessions() {
        if (resourceSessions == null) resourceSessions = new HostedResourceSessions(new BrowserResourceHost(this), resourceMarketplace(), configStore());
        return resourceSessions;
    }

    void unregisterResourceContext(HostedResources context) {
        synchronized (resourceContexts) { resourceContexts.remove(context); }
    }

    void registerResourceContext(HostedResources context) {
        if (context == null || closed) return;
        synchronized (resourceContexts) {
            resourceContexts.add(context);
        }
    }

    private void retireResourceContexts() {
        List<HostedResources> contexts;
        synchronized (resourceContexts) {
            contexts = List.copyOf(resourceContexts);
            resourceContexts.clear();
        }
        contexts.forEach(HostedResources::invalidateForResourceSession);
        if (resourceSessions != null) resourceSessions.clear();
    }

    private HostContext captureContext() {
        observeAuthentication(true);
        return new HostContext(hostGeneration, currentSubjectId());
    }

    private boolean isCurrent(HostContext context) {
        return context != null && !closed && context.generation() == hostGeneration
                && BrowserLaunchSession.authenticated() && Objects.equals(context.subjectId(), currentSubjectId());
    }

    static boolean sameHostContext(HostContext expected, HostContext actual) {
        return Objects.equals(expected, actual);
    }

    private boolean isCurrentAccountResponse(HostContext context, String ticket, String responseSubjectId, boolean subjectUpgradeable) {
        if (context == null || closed || context.generation() != hostGeneration || !BrowserLaunchSession.authenticated()
                || !Objects.equals(ticket, BrowserLaunchSession.ticket())) return false;
        if (responseSubjectId != null && !responseSubjectId.isBlank() && !context.subjectId().isBlank()
                && !Objects.equals(context.subjectId(), responseSubjectId)) return false;
        String currentSubjectId = currentSubjectId();
        return Objects.equals(context.subjectId(), currentSubjectId) || subjectUpgradeable && responseSubjectId != null
                && !responseSubjectId.isBlank() && Objects.equals(responseSubjectId, currentSubjectId);
    }

    private void adoptAccountSubject(String ticket, String subjectId) {
        authenticationObserved = true;
        observedAuthenticated = true;
        observedSubjectId = subjectId;
        observedTicket = ticket;
    }

    private boolean isCurrentGeneration(long generation) {
        return !closed && generation == hostGeneration;
    }

    long resourceGeneration() {
        return resourceGeneration;
    }

    long resourceAuthGeneration() {
        return resourceAuthGeneration;
    }

    boolean resourceAlive() {
        return !closed;
    }

    String resourceSubjectId() {
        return currentSubjectId();
    }

    String resourceTicket() {
        return BrowserLaunchSession.ticket();
    }

    private String currentSubjectId() {
        if (!BrowserLaunchSession.authenticated()) return "";
        BrowserLaunchSession.Metadata session = BrowserLaunchSession.metadata();
        ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
        return firstNonBlank(session.subjectId(), provider == null ? "" : provider.userId());
    }

    private <T> Async<T> guardCurrent(Async<T> value) {
        return guardCurrent(value, captureContext());
    }

    private <T> Async<T> guardCurrent(Async<T> value, HostContext context) {
        return value.thenApply(result -> {
            if (!isCurrent(context)) throw new IllegalStateException("Browser Session Expired");
            return result;
        });
    }

    private <T> Async<T> guardOperation(Supplier<Async<T>> operation) {
        HostContext context = captureContext();
        if (!isCurrent(context)) return Async.failed(new IllegalStateException("Browser Session Expired"));
        try {
            return guardCurrent(operation.get(), context);
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public String collaborationResourceId(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.id();
        if (shared(target)) return "";
        ServerModels.ClientServerView server = asServerView(target);
        return server != null && "RESTUDIO".equalsIgnoreCase(browserBackendType(server)) ? server.identifier : "";
    }

    @Override
    public ServerModels.ClientServerView serverView(Object target) {
        return asServerView(target);
    }

    static ServerModels.ClientServerView asServerView(Object target) {
        if (target instanceof CollaborationGuestTarget guest) return guest.view();
        if (target instanceof ServerDetailsTarget details) return asServerView(details.value());
        if (target instanceof BrowserServerConfigurationTarget configuration) return configuration.view();
        return target instanceof ServerModels.ClientServerView server ? server : null;
    }

    private static String browserBackendType(ServerModels.ClientServerView server) {
        if (server == null) return "";
        if (server.environment != null) {
            String backend = server.environment.get("backend");
            if (backend != null && !backend.isBlank()) return backend;
        }
        if (server.backendType != null && !server.backendType.isBlank()) return server.backendType;
        return "RESTUDIO";
    }

    private static boolean supportedServerBackend(String type) {
        return "RESTUDIO".equalsIgnoreCase(type) || "PTERO".equalsIgnoreCase(type)
                || "PTERODACTYL".equalsIgnoreCase(type) || "CALAGOPUS".equalsIgnoreCase(type);
    }

    private static boolean isLocalBackend(ServerModels.ClientServerView server) {
        return "LOCAL".equalsIgnoreCase(browserBackendType(server));
    }

    private static String serverName(ServerModels.ClientServerView server) {
        if (server == null) return "";
        if (server.name != null && !server.name.isBlank()) return server.name;
        return serverId(server);
    }

    static String serverId(ServerModels.ClientServerView server) {
        if (server == null) return "";
        if (server.identifier != null && !server.identifier.isBlank()) return server.identifier;
        return server.uuid == null ? "" : server.uuid;
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second == null ? "" : second;
    }

    private void handleBrowserInstanceChange(BrowserRemotelyServerApi.ManagerSnapshot snapshot) {
        if (snapshot == null || closed) return;
        long generation = hostGeneration;
        String authority = BrowserLaunchSession.authorityKey();
        execute(() -> {
            if (!isCurrentGeneration(generation) || !authenticated() || !authority.equals(BrowserLaunchSession.authorityKey())) return;
            retainTerminalSources(snapshot.instances());
            for (ServerModels.ClientServerView server : snapshot.instances()) {
                ServerModels.ServerStatus status = snapshot.statuses().get(serverId(server));
                if (status == null) continue;
                ServerState state = status.installing ? ServerState.INSTALLING : ServerState.parse(status.currentState);
                if (state != ServerState.UNKNOWN) applyPolledServerState(server, state);
            }
            notifyBrowserListeners(instanceChangeListeners);
        });
    }

    private void handleBrowserNetworkChange(BrowserRemotelyServerApi.ManagerSnapshot ignored) {
        if (closed) return;
        long generation = hostGeneration;
        execute(() -> {
            if (isCurrentGeneration(generation) && authenticated()) notifyBrowserListeners(networkChangeListeners);
        });
    }

    private void handleBrowserRuntimeChange(BrowserRemotelyServerApi.ManagerSnapshot ignored) {
        if (closed) return;
        long generation = hostGeneration;
        execute(() -> {
            if (isCurrentGeneration(generation) && authenticated()) notifyBrowserListeners(runtimeChangeListeners);
        });
    }

    private static void notifyBrowserListeners(Set<Runnable> listeners) {
        for (Runnable listener : List.copyOf(listeners)) listener.run();
    }

    private void updateServerState(ServerModels.ClientServerView server, ServerState state) {
        if (server == null || state == null) return;
        String id = serverId(server);
        if (id.isBlank()) return;
        Map<String, String> environment = server.environment == null ? new LinkedHashMap<>() : new LinkedHashMap<>(server.environment);
        environment.put("state", state.name());
        environment.put("currentState", state.name());
        environment.put("current_state", state.name());
        server.environment = environment;
        server.isInstalling = state == ServerState.INSTALLING;
        ServerModels.ServerStatus observed = new ServerModels.ServerStatus();
        observed.currentState = state.name();
        observed.installing = server.isInstalling;
        capabilities(server).observeStatus(server, observed);
        ServerState previous = serverStates.put(id, state);
        if (state != previous) stateRevisions.put(id, ++stateRevision);
        trimStateCache();
        if (state == previous) return;
        List<Consumer<ServerState>> listeners = stateListeners.get(id);
        if (listeners == null || listeners.isEmpty()) return;
        long generation = hostGeneration;
        for (Consumer<ServerState> listener : List.copyOf(listeners)) {
            execute(() -> {
                if (isCurrentGeneration(generation)) listener.accept(state);
            });
        }
    }

    private void applyPolledServerState(ServerModels.ClientServerView server, ServerState polledState) {
        if (server == null || polledState == null || polledState == ServerState.UNKNOWN) return;
        String id = serverId(server);
        if (!id.isBlank()) {
            Long transitionTime = powerTransitions.get(id);
            if (transitionTime != null) {
                if (System.currentTimeMillis() - transitionTime < POWER_TRANSITION_GRACE_MS) {
                    ServerState currentState = serverStates.get(id);
                    if (currentState == ServerState.STOPPING && (polledState == ServerState.RUNNING || polledState == ServerState.STARTING)) {
                        return;
                    }
                    if (currentState == ServerState.STARTING && polledState == ServerState.STOPPED) {
                        return;
                    }
                    powerTransitions.remove(id);
                } else {
                    powerTransitions.remove(id);
                }
            }
        }
        updateServerState(server, polledState);
    }

    private void requestInitialState(ServerModels.ClientServerView server) {
        String id = serverId(server);
        HostContext context = captureContext();
        if (!isCurrent(context) || id.isBlank()) return;
        String ticket = BrowserLaunchSession.ticket();
        InitialStateRequest previous = stateRequests.get(id);
        if (previous != null && Objects.equals(previous.ticket(), ticket)
                && previous.retryAt() > System.currentTimeMillis()) return;
        if (stateRequests.size() >= MAX_CACHED_SERVER_STATES && previous == null) {
            stateRequests.remove(stateRequests.keySet().iterator().next());
        }
        InitialStateRequest request = new InitialStateRequest(ticket, Long.MAX_VALUE);
        stateRequests.put(id, request);
        try {
            serverStatus(null, server).whenComplete((ignored, failure) -> execute(() ->
                    completeInitialState(id, context, request, failure)));
        } catch (Throwable failure) {
            completeInitialState(id, context, request, failure);
        }
    }

    private void completeInitialState(String id, HostContext context, InitialStateRequest request, Throwable failure) {
        if (!isCurrent(context) || stateRequests.get(id) != request) return;
        if (failure != null) {
            stateRequests.put(id, new InitialStateRequest(request.ticket(),
                    System.currentTimeMillis() + BrowserRemotelyServerApi.readFailureDelay(failure)));
            if (isSessionExpired(failure)) notifySessionExpired();
        }
    }

    private record InitialStateRequest(String ticket, long retryAt) {
    }

    private void refreshPlayerMetrics(ServerModels.ClientServerView server, BrowserRemotelyServerApi browserApi, HostContext context) {
        String id = serverId(server);
        if (!isCurrent(context) || id.isBlank() || !playerMetricRequests.add(id)) return;
        long now = System.currentTimeMillis();
        Long lastRefresh = playerMetricRefreshes.get(id);
        if (lastRefresh != null && now - lastRefresh < 5000L) {
            playerMetricRequests.remove(id);
            return;
        }
        ServerUiCapabilityProvider provider = capabilities(server);
        Async<List<RemotelyServerApi.Player>> players = (provider.availability(server, "players.list").available()
                ? provider.players(server) : Async.<List<RemotelyServerApi.Player>>completed(List.of())).exceptionally(failure -> {
            if (isCurrent(context) && isSessionExpired(failure)) notifySessionExpired();
            return List.of();
        });
        Async<String> properties = browserApi.getFileContent(id, "server.properties").exceptionally(failure -> {
            if (isCurrent(context) && isSessionExpired(failure)) notifySessionExpired();
            return "";
        });
        Async.allOf(players, properties).whenComplete((ignored, failure) -> execute(() -> {
            if (!isCurrent(context)) {
                playerMetricRequests.remove(id);
                return;
            }
            int online = players.getNow(List.of()).stream().filter(Objects::nonNull).filter(RemotelyServerApi.Player::online).toList().size();
            int maximum = parseMaximumPlayers(properties.getNow(""));
            playerMetrics.put(id, new PlayerMetrics(online, maximum));
            playerMetricRefreshes.put(id, System.currentTimeMillis());
            playerMetricRequests.remove(id);
        }));
    }

    private void trimStateCache() {
        while (serverStates.size() > MAX_CACHED_SERVER_STATES) {
            String removable = serverStates.keySet().stream().filter(id -> !stateListeners.containsKey(id)).findFirst().orElse(null);
            if (removable == null) return;
            serverStates.remove(removable);
            stateRevisions.remove(removable);
            powerTransitions.remove(removable);
        }
    }

    private static ServerState requestedState(String signal) {
        return switch (signal == null ? "" : signal.trim().toLowerCase(Locale.ROOT)) {
            case "start" -> ServerState.STARTING;
            case "stop" -> ServerState.STOPPING;
            case "kill" -> ServerState.STOPPED;
            default -> ServerState.UNKNOWN;
        };
    }

    private static String withPort(String address, int port) {
        if (address == null || address.isBlank() || port <= 0 || port == 25565) return address == null ? "" : address;
        if (address.endsWith(":" + port)) return address;
        return address + ":" + port;
    }

    private static long memoryLimit(ServerModels.ClientServerView server) {
        if (server == null || server.limits == null || server.limits.memory == null || server.limits.memory <= 0) return 0;
        return server.limits.memory * 1024L * 1024L;
    }

    private static ServerScreenHost.ServerMetrics emptyMetrics(ServerModels.ClientServerView server) {
        return new ServerScreenHost.ServerMetrics(0, 0, 0, memoryLimit(server), 0, 0);
    }

    private ServerScreenHost.ServerMetrics clearMetrics(ServerModels.ClientServerView server) {
        String id = serverId(server);
        playerMetrics.remove(id);
        playerMetricRefreshes.remove(id);
        return emptyMetrics(server);
    }

    private static int parseMaximumPlayers(String content) {
        String value = parseProperties(content).get("max-players");
        if (value == null || value.isBlank()) return 0;
        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private <T> Async<T> observeSessionFailure(Async<T> value) {
        return observeSessionFailure(value, null);
    }

    private <T> Async<T> observeSessionFailure(Async<T> value, HostContext context) {
        return value.handle((result, failure) -> {
            if (failure == null) return result;
            if (isSessionExpired(failure) && (context == null || isCurrent(context))) notifySessionExpired();
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException(failure);
        });
    }

    private void notifySessionExpired() {
        if (closed || sessionExpiryNotified) return;
        boolean demo = BrowserLaunchSession.metadata().demo();
        onAuthenticationInvalidated();
        sessionExpiryNotified = true;
        application.notify(demo ? "Reactor Demo Ended" : "Sign In Required",
                demo ? "Your Demo Session Has Ended" : "Your Browser Session Expired", demo ? ReSyncNotificationLevel.INFO : ReSyncNotificationLevel.ERROR);
        if (!demo) signIn(application.getCurrentScreen());
    }

    private void handleSessionFailure(HostContext context, Throwable failure) {
        if (isSessionExpired(failure) && isCurrent(context)) notifySessionExpired();
    }

    static boolean isSessionExpired(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof RemotelyCapabilityException capability
                    && "reactor_demo_session_expired".equals(capability.code())) return true;
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("browser session expired")) return true;
            current = current.getCause();
        }
        return false;
    }

    private static boolean isRecoverableConfigurationFailure(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            String message = current.getMessage();
            if (message != null) {
                int marker = message.indexOf("Status ");
                if (marker >= 0) {
                    try {
                        int status = Integer.parseInt(message.substring(marker + 7).trim());
                        if (status >= 500 && status < 600) return true;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private record PlayerMetrics(int players, int maxPlayers) {
    }

    record HostContext(long generation, String subjectId) {
    }

    private static Map<String, String> parseProperties(String content) {
        Map<String, String> result = new LinkedHashMap<>();
        if (content == null || content.isBlank()) return result;
        for (String line : content.replace("\r", "").split("\n")) {
            String value = line.trim();
            if (value.isBlank() || value.startsWith("#") || value.startsWith("!")) continue;
            int separator = value.indexOf('=');
            if (separator < 0) separator = value.indexOf(':');
            if (separator <= 0) continue;
            result.put(value.substring(0, separator).trim(), value.substring(separator + 1).trim());
        }
        return result;
    }

    private static String serializeProperties(Map<String, String> values) {
        if (values == null || values.isEmpty()) return "";
        StringBuilder result = new StringBuilder();
        values.forEach((key, value) -> {
            if (key == null || key.isBlank()) return;
            result.append(key).append('=').append(value == null ? "" : value).append('\n');
        });
        return result.toString();
    }

    private static String failureMessage(Throwable failure) {
        if (failure == null) return "Operation Failed";
        Throwable current = failure;
        while (current.getCause() != null && current.getCause() != current) current = current.getCause();
        return current.getMessage() == null || current.getMessage().isBlank() ? "Operation Failed" : current.getMessage();
    }

    private static final class BrowserServerFileSystemProvider implements RemoteFileSystemProvider,
            BrowserFileExplorerAdapters.BrowserDownloadDragSource {
        private final BrowserServerScreenHost owner;
        private final BrowserRemotelyServerApi api;
        private final ServerUiCapabilityProvider capabilities;
        private final ServerModels.ClientServerView server;
        private final String serverId;
        private final BrowserServerFileTransfer transfer;
        private final HostContext context;
        private final String authority;
        private FileIndex index;

        private BrowserServerFileSystemProvider(BrowserServerScreenHost owner, BrowserRemotelyServerApi api, ServerUiCapabilityProvider capabilities,
                                                ServerModels.ClientServerView server) {
            this.owner = Objects.requireNonNull(owner, "owner");
            this.api = Objects.requireNonNull(api, "api");
            this.capabilities = capabilities == null ? ServerUiCapabilityProvider.unavailable() : capabilities;
            this.server = server == null ? new ServerModels.ClientServerView() : server;
            this.serverId = serverId(this.server);
            this.transfer = new BrowserServerFileTransfer(api, this.serverId);
            this.context = owner.captureContext();
            this.authority = BrowserLaunchSession.authorityKey();
        }

        @Override
        public synchronized FileIndex fileIndex() {
            if (!current() || serverId.isBlank()) return null;
            ServerUiCapabilityProvider.Availability availability = capabilities.availability(server, "files.list");
            if (!availability.available() && !availability.retryable()) return null;
            if (index == null) index = api.fileIndex(serverId);
            return index;
        }

        @Override
        public Map<String, CapabilityDescriptor> capabilities() {
            return Map.of(
                    CapabilityIds.FILES, capability(CapabilityIds.FILES, "files.list"),
                    CapabilityIds.SEARCH, capability(CapabilityIds.SEARCH, "files.list"),
                    CapabilityIds.TRASH, capability(CapabilityIds.TRASH, "files.version", "files.trash", "files.trash-list", "files.restore", "files.purge"),
                    CapabilityIds.COMPRESS, capability(CapabilityIds.COMPRESS, "files.compress"),
                    CapabilityIds.DECOMPRESS, capability(CapabilityIds.DECOMPRESS, "files.decompress"),
                    CapabilityIds.TRANSFER, capability(CapabilityIds.TRANSFER, "files.upload", "files.download"),
                    CapabilityIds.DOWNLOAD, capability(CapabilityIds.DOWNLOAD, "files.download"),
                    CapabilityIds.EXTERNAL_OPEN, capability(CapabilityIds.EXTERNAL_OPEN, "files.download"));
        }

        @Override
        public CapabilityDescriptor operationCapability(String operation, List<RemotePath> sources, RemotePath destination) {
            String id = operation == null || operation.isBlank() ? CapabilityIds.FILES : operation;
            if (BrowserLaunchSession.metadata().demo() && CapabilityIds.WRITE.equals(id)) {
                RemotePath target = sources != null && !sources.isEmpty() ? sources.getFirst() : destination;
                if (target == null || !BrowserLaunchSession.demoPathEditable(remote(target))) {
                    return CapabilityDescriptor.unavailable(CapabilityIds.WRITE, "File Is Read Only In Reactor Demo");
                }
            }
            CapabilityDescriptor available = CapabilityIds.TRASH.equals(id)
                    ? capability(id, "files.version", "files.trash")
                    : capability(id, CapabilityIds.FILES.equals(id) || CapabilityIds.SEARCH.equals(id) ? "files.list" : id);
            if (!available.available()) return available;
            if (CapabilityIds.COPY.equals(operation) && sources != null && destination != null) {
                RemotePath targetDirectory = normalized(destination);
                for (RemotePath source : sources) {
                    if (source == null || source.isRoot()) continue;
                    if (!normalized(parent(source)).equals(targetDirectory)) {
                        return CapabilityDescriptor.unavailable(CapabilityIds.COPY,
                                "Remote File Copy To Another Folder Is Unavailable");
                    }
                }
            }
            return available;
        }

        @Override
        public boolean canTransferNative(List<RemotePath> sources, RemoteFileSystemProvider destination, RemotePath directory, boolean move) {
            return destination == this && operationCapability(move ? CapabilityIds.MOVE : CapabilityIds.COPY, sources, directory).available();
        }

        @Override
        public CapabilityDescriptor externalOpenCapability(RemotePath path, boolean directory) {
            if (directory) {
                return CapabilityDescriptor.unavailable(CapabilityIds.EXTERNAL_OPEN,
                        "Browser Folder Opening Is Unavailable");
            }
            if (path == null || path.isRoot()) {
                return CapabilityDescriptor.unavailable(CapabilityIds.EXTERNAL_OPEN, "Select A File To Open");
            }
            return capability(CapabilityIds.EXTERNAL_OPEN, "files.download");
        }

        @Override
        public Async<List<RemoteFileSystemProvider.FileEntry>> ls(RemotePath path) {
            String directory = remoteDirectory(path);
            return operation("files.list", () -> capabilities.listFiles(server, directory).thenApply(values -> {
                if (values == null) return List.of();
                return values.stream().filter(Objects::nonNull).map(value -> {
                    RemotePath entryPath = normalized(path).resolve(value.name == null ? "" : value.name);
                    boolean isDirectory = !value.isFile;
                    String size = isDirectory ? "-" : value.size == null ? "" : String.valueOf(value.size);
                    return new RemoteFileSystemProvider.FileEntry(entryPath, isDirectory, size,
                            value.modifiedAt == null ? "-" : value.modifiedAt, value.name,
                            Map.of("mimetype", value.mimetype == null ? "" : value.mimetype));
                }).toList();
            }));
        }

        @Override
        public Async<Void> copy(List<RemotePath> sources, RemotePath destination) {
            if (sources == null || sources.isEmpty() || destination == null) return Async.completed(null);
            RemotePath targetDirectory = normalized(destination);
            Async<Void> result = Async.completed(null);
            for (RemotePath source : sources) {
                if (source == null || source.isRoot()) continue;
                RemotePath sourceDirectory = parent(source);
                if (!normalized(sourceDirectory).equals(targetDirectory)) {
                    return unsupported("Remote File Copy To Another Folder Is Unavailable");
                }
                String location = remote(source);
                if (location.isBlank()) continue;
                result = result.thenCompose(ignored -> operation("files.copy", () -> api.copyFile(serverId, location)));
            }
            return owner.guardCurrent(result);
        }

        @Override
        public Async<Void> move(List<RemotePath> sources, RemotePath destination) {
            if (sources == null || sources.isEmpty() || destination == null) return Async.completed(null);
            Async<Void> result = Async.completed(null);
            for (RemotePath source : sources) {
                if (source == null) continue;
                RemotePath target = destination.resolve(source.fileName());
                String from = remote(source);
                String to = remote(target);
                if (from.isBlank() || to.isBlank() || from.equals(to)) continue;
                result = result.thenCompose(ignored -> operation("files.move", () -> capabilities.renameFiles(server, "/", List.of(rename(from, to)))));
            }
            return owner.guardCurrent(result);
        }

        @Override
        public Async<Void> delete(List<RemotePath> paths) {
            if (paths == null || paths.isEmpty()) return Async.completed(null);
            Async<Void> result = Async.completed(null);
            for (RemotePath path : paths) {
                result = result.thenCompose(ignored -> operation("files.delete", () -> capabilities.deleteFiles(server, remoteDirectory(parent(path)), List.of(path.fileName()))));
            }
            return owner.guardCurrent(result);
        }

        @Override
        public Async<RemotePath> createArchive(List<RemotePath> paths) {
            RemotePath directory;
            try {
                directory = RemoteFileSystemProvider.archiveDirectory(paths);
            } catch (RuntimeException failure) {
                return Async.failed(failure);
            }
            List<String> names = paths.stream().map(RemotePath::fileName).toList();
            return operation("files.compress", () -> api.createFileArchive(serverId, remoteDirectory(directory), names))
                    .thenApply(name -> RemoteFileSystemProvider.archivePath(directory, name));
        }

        @Override
        public Async<Void> compress(List<RemotePath> paths) {
            if (paths == null || paths.isEmpty()) return unsupported("Select Files To Archive");
            RemotePath parent = parent(paths.getFirst());
            if (paths.stream().anyMatch(path -> path == null || !parent.equals(parent(path)))) {
                return unsupported("Archive Sources Must Share A Folder");
            }
            List<String> names = paths.stream().map(RemotePath::fileName).toList();
            return operation("files.compress", () -> api.compressFiles(serverId, remoteDirectory(parent), names));
        }

        @Override
        public Async<Void> decompress(RemotePath path) {
            if (path == null || path.isRoot()) return unsupported("Select An Archive To Unarchive");
            return operation("files.decompress", () -> api.decompressFile(serverId, remoteDirectory(parent(path)), path.fileName()));
        }

        @Override
        public Async<Void> deleteToTrash(List<RemotePath> paths) {
            if (paths == null || paths.isEmpty()) return Async.completed(null);
            Async<Void> result = Async.completed(null);
            for (RemotePath path : paths) {
                result = result.thenCompose(ignored -> operation("files.version", () -> operation("files.trash", () -> api.getFileVersion(serverId, remote(path))
                        .thenCompose(version -> api.trashFile(serverId, remote(path), version == null ? "" : version.version())))
                        .thenApply(ignoredTrash -> null)));
            }
            return owner.guardCurrent(result);
        }

        @Override
        public Async<List<RemoteFileSystemProvider.TrashEntry>> trash() {
            return operation("files.trash-list", () -> api.listTrash(serverId).thenApply(values -> values == null ? List.of() : values.stream().filter(Objects::nonNull)
                    .map(value -> new RemoteFileSystemProvider.TrashEntry(value.id(), RemotePath.of(value.path()), value.directory(), value.size(), value.deletedAt(), value.version())).toList()));
        }

        @Override
        public Async<Void> restoreTrash(List<String> ids) {
            return operation("files.restore", () -> trashAction(ids, (id, entry) -> operation(
                    "files.restore", () -> api.restoreTrash(serverId, id, entry.version()).thenApply(ignored -> null))));
        }

        @Override
        public Async<Void> purgeTrash(List<String> ids) {
            return operation("files.purge", () -> trashAction(ids, (id, entry) -> operation(
                    "files.purge", () -> api.purgeTrash(serverId, id, entry.version()))));
        }

        @Override
        public Async<String> read(RemotePath path) {
            return operation("files.read", () -> capabilities.readFile(server, remote(path)));
        }

        @Override
        public boolean supportsBoundedRead() {
            return capability(CapabilityIds.FILES, "files.read").available();
        }

        @Override
        public Async<BoundedText> readBounded(RemotePath path, int maxBytes) {
            RemoteFileSystemProvider.requireReadLimit(maxBytes);
            return operation("files.read", () -> api.getFileContentBounded(serverId, remote(path), maxBytes));
        }

        @Override
        public Async<Void> write(RemotePath path, String content) {
            if (BrowserLaunchSession.metadata().demo() && !BrowserLaunchSession.demoPathEditable(remote(path))) {
                return unsupported("File Is Read Only In Reactor Demo");
            }
            return operation("files.write", () -> capabilities.writeFile(server, remote(path), content == null ? "" : content));
        }

        @Override
        public Async<Void> upload(List<TransferSource> sources, RemotePath destination) {
            return upload(sources, destination, (sent, total) -> {
            });
        }

        @Override
        public Async<Void> upload(List<TransferSource> sources, RemotePath destination, BiConsumer<Long, Long> progressCallback) {
            return operation("files.upload", () -> transfer.upload(sources, destination, progressCallback));
        }

        @Override
        public Async<Void> download(List<RemotePath> sources, TransferSink destination) {
            return download(sources, destination, (received, total) -> {
            }, () -> false);
        }

        @Override
        public Async<Void> download(List<RemotePath> sources, TransferSink destination, BiConsumer<Long, Long> progressCallback,
                                    BooleanSupplier isCancelled) {
            return operation("files.download", () -> transfer.download(sources, destination, progressCallback, isCancelled));
        }

        @Override
        public DeviceDownloadCapability deviceDownloadCapability(List<RemotePath> sources) {
            CapabilityDescriptor availability;
            if (sources == null || sources.isEmpty()) {
                availability = CapabilityDescriptor.unavailable(CapabilityIds.DOWNLOAD, "Select Files To Download");
            } else if (sources.stream().anyMatch(path -> path == null || path.isRoot())) {
                availability = CapabilityDescriptor.unavailable(CapabilityIds.DOWNLOAD, "Select Files To Download");
            } else {
                availability = capability(CapabilityIds.DOWNLOAD, "files.download");
            }
            return new DeviceDownloadCapability(availability, DeviceDownloadFeedback.NATIVE);
        }

        @Override
        public Async<DeviceDownloadResult> downloadToDevice(List<RemotePath> sources, BiConsumer<Long, Long> progressCallback,
                                                            BooleanSupplier isCancelled) {
            if (isCancelled != null && isCancelled.getAsBoolean()) return Async.failed(new Async.Cancellation());
            List<String> selected = sources == null ? List.of() : sources.stream()
                    .filter(Objects::nonNull).map(this::remote).toList();
            return operation("files.download", () -> api.downloadFiles(serverId, selected, progressCallback, isCancelled))
                    .thenApply(ignored -> DeviceDownloadResult.started());
        }

        @Override
        public Async<String> downloadUrl(RemotePath path) {
            if (path == null || path.isRoot()) return Async.failed(new IllegalArgumentException("Select A File To Drag"));
            return operation("files.download", () -> api.downloadFile(serverId, remote(path)));
        }

        @Override
        public Async<Void> openExternally(RemotePath path, boolean directory) {
            if (directory) return unsupported("Browser Folder Opening Is Unavailable");
            if (path == null || path.isRoot()) return unsupported("Select A File To Open");
            return operation("files.download", () -> api.openFileDownload(serverId, remote(path)));
        }

        @Override
        public Async<Void> rename(RemotePath oldPath, RemotePath newPath) {
            if (oldPath == null || newPath == null) return unsupported("Remote File Rename Is Unavailable");
            String from = remote(oldPath);
            String to = remote(newPath);
            if (from.isBlank() || to.isBlank() || from.equals(to)) return Async.completed(null);
            return operation("files.rename", () -> capabilities.renameFiles(server, "/", List.of(rename(from, to))));
        }

        @Override
        public Async<Void> createFile(RemotePath path) {
            return operation("files.create-file", () -> capabilities.writeFile(server, remote(path), ""));
        }

        @Override
        public Async<Void> createDirectory(RemotePath path) {
            if (path == null || path.fileName().isBlank()) return unsupported("Remote Folder Creation Is Unavailable");
            return operation("files.create-folder", () -> capabilities.createFolder(server, remoteDirectory(parent(path)), path.fileName()));
        }

        @Override
        public Async<Boolean> exists(RemotePath path) {
            if (path == null || path.isRoot()) return Async.completed(true);
            return owner.guardOperation(() -> ls(parent(path)).thenApply(values -> values.stream().anyMatch(value -> value.path().equals(path))));
        }

        @Override
        public void invalidateCache(RemotePath path) {
        }

        @Override
        public String getMetadata(String key) {
            if ("type".equalsIgnoreCase(key)) return browserBackendType(server);
            if ("host".equalsIgnoreCase(key)) return BrowserLaunchSession.apiBaseUrl();
            if ("serverId".equalsIgnoreCase(key)) return serverId;
            if ("serverName".equalsIgnoreCase(key)) return server == null ? null : server.name;
            if ("homeDir".equalsIgnoreCase(key)) return "/";
            return null;
        }

        @Override
        public RemotePath canonicalPath(RemotePath path) {
            return normalized(path);
        }

        private Async<Void> trashAction(List<String> ids, TrashOperation operation) {
            if (ids == null || ids.isEmpty()) return Async.completed(null);
            return trash().thenCompose(entries -> {
                Async<Void> result = Async.completed(null);
                for (String id : ids) {
                    RemoteFileSystemProvider.TrashEntry entry = entries.stream().filter(value -> Objects.equals(value.id(), id)).findFirst().orElse(null);
                    if (entry != null) result = result.thenCompose(ignored -> operation.apply(id, entry));
                }
                return result;
            });
        }

        private <T> Async<T> operation(String action, Supplier<Async<T>> operation) {
            if (!current()) return Async.failed(new IllegalStateException("The Server File View Changed"));
            return owner.capabilityOperation(server, action, () -> current() ? operation.get()
                    : Async.failed(new IllegalStateException("The Server File View Changed"))).thenApply(result -> {
                if (!current()) throw new IllegalStateException("The Server File View Changed");
                return result;
            });
        }

        private CapabilityDescriptor capability(String id, String... actions) {
            if (!current()) return CapabilityDescriptor.unavailable(id, "The Server File View Changed");
            for (String action : actions) {
                ServerUiCapabilityProvider.Availability availability = capabilities.availability(server, action);
                if (!availability.available()) {
                    return CapabilityDescriptor.unavailable(id, availability.reason().isBlank()
                            ? "Server File Capability Is Unavailable" : availability.reason());
                }
            }
            return CapabilityDescriptor.supported(id);
        }

        private boolean current() {
            return owner.isCurrent(context) && authority.equals(BrowserLaunchSession.authorityKey());
        }

        private static ServerModels.ClientServerView server(String serverId) {
            ServerModels.ClientServerView server = new ServerModels.ClientServerView();
            server.identifier = serverId == null ? "" : serverId;
            return server;
        }

        private RemotePath normalized(RemotePath path) {
            return path == null ? RemotePath.root() : path;
        }

        private String remote(RemotePath path) {
            String value = normalized(path).asString();
            if (value.isBlank() || "/".equals(value) || ".".equals(value)) return "";
            return value.startsWith("/") ? value.substring(1) : value;
        }

        private String remoteDirectory(RemotePath path) {
            String value = remote(path);
            return value.isBlank() ? "/" : value;
        }

        private RemotePath parent(RemotePath path) {
            RemotePath parent = path == null ? null : path.getParent();
            return parent == null ? RemotePath.root() : parent;
        }

        private ServerModels.PteroFileRenameItem rename(String from, String to) {
            ServerModels.PteroFileRenameItem value = new ServerModels.PteroFileRenameItem();
            value.from = from == null ? "" : from;
            value.to = to == null ? "" : to;
            return value;
        }

        private <T> Async<T> unsupported(String message) {
            return Async.failed(new UnsupportedOperationException(message));
        }

        @FunctionalInterface
        private interface TrashOperation {
            Async<Void> apply(String id, RemoteFileSystemProvider.TrashEntry entry);
        }
    }
}
