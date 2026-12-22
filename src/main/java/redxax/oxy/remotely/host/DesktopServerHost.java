package redxax.oxy.remotely.host;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.rescreen.debug.Profiler;
import restudio.rescreen.util.NotificationDetails;
import restudio.rebase.backend.ResourceUsage;
import restudio.rebase.platform.ExternalOpenResult;
import restudio.rebase.developer.search.BackupStartSearch;
import restudio.rebase.platform.jvm.JvmBackupSettingsProvider;

import restudio.rebase.backend.ServerBackend;
import redxax.oxy.remotely.network.NetworkBootstrap;
import redxax.oxy.remotely.flow.ui.NetworkReSync;
import redxax.oxy.remotely.flow.ui.ReSyncProvisioningService;
import redxax.oxy.remotely.network.HostedNetworkClient;
import redxax.oxy.remotely.network.HostedNetworkPendingStore;
import redxax.oxy.remotely.network.protocol.NetworkOperationStatus;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.StartupLane;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.RemotelyManager;
import restudio.rebase.collaboration.CollaborationServices;
import restudio.rebase.collaboration.CollaborationService;
import redxax.oxy.remotely.collaboration.CollaborationSettings;
import restudio.rebase.collaboration.CollaborationReSyncHost;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rebase.settings.controllers.DesktopVersionSettingsAdapters;
import redxax.oxy.remotely.ui.settings.controllers.DesktopServerJvmSettingsProvider;
import restudio.rescreen.platform.websocket.WebSocketOptions;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.collaboration.DesktopCollaborationExecution;
import restudio.rebase.collaboration.ServerCollaborationModels.Registration;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.FileAccess;
import restudio.rebase.collaboration.CapabilityCollaborationExecution.Guard;
import redxax.oxy.remotely.collaboration.HostedCollaborationControls;
import redxax.oxy.remotely.collaboration.HostedCollaborationFiles;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rebase.controller.jvm.ControllerDeviceAccess;
import restudio.rebase.controller.jvm.ControllerDeviceClient;
import restudio.rebase.controller.jvm.ControllerOwnerPairing;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.impl.LocalBackend;
import restudio.rebase.backend.impl.ControllerTrashFileSystem;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.platform.jvm.JvmFileSystemAdapter;
import restudio.rebase.platform.jvm.JvmRemoteFileSystemProvider;
import restudio.rebase.resource.ServerImportSource;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.collaboration.ServerCollaborationModels.Session;
import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rebase.collaboration.ServerCollaborationOwner;
import restudio.rebase.collaboration.ServerCollaborationClient;
import restudio.rebase.collaboration.ControllerCollaborationOwner;
import restudio.rebase.collaboration.LoadingCollaborationOwner;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerFeature;
import restudio.rebase.controller.ControllerProducts;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.ui.controller.ControllerRecoveryReview.RecoveryServer;
import restudio.rebase.controller.ControllerLocalWorkspace;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerClients;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerUpdateNotice;
import restudio.rebase.controller.jvm.DesktopControllerSession;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import restudio.rescreen.platform.Clock;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.ReStudioServerApi;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.config.RemotelyConfigManager;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyGroup;
import redxax.oxy.remotely.config.RemotelyRecentItem;
import redxax.oxy.remotely.config.DesktopSettingsScreenFactory;
import redxax.oxy.remotely.data.flow.FlowManagerUiAdapter;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.session.TerminalSession;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.TerminalPartition;
import restudio.rebase.collaboration.CollaborationAccess.Grant;
import restudio.rebase.backend.feature.TerminalFeature;
import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkAdoptionReport;
import redxax.oxy.remotely.network.NetworkCreationMember;
import redxax.oxy.remotely.network.NetworkCreationRequest;
import redxax.oxy.remotely.network.NetworkHostScope;
import redxax.oxy.remotely.network.NetworkJob;
import redxax.oxy.remotely.network.NetworkJobStatus;
import redxax.oxy.remotely.network.NetworkJobType;
import redxax.oxy.remotely.network.NetworkLifecycleOperation;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.NetworkMemberManagement;
import redxax.oxy.remotely.network.NetworkMemberRole;
import redxax.oxy.remotely.network.NetworkRuntimeNodePresence;
import redxax.oxy.remotely.network.NetworkRuntimeSnapshot;
import redxax.oxy.remotely.network.DesktopNetworkAccess;
import redxax.oxy.remotely.network.DesktopNetworkManager;
import redxax.oxy.remotely.servers.QuickServerSyncManager;
import redxax.oxy.remotely.servers.ReProxyManager;
import redxax.oxy.remotely.servers.ReProxyTarget;
import redxax.oxy.remotely.servers.sync.DesktopRelaunchedInstanceDiscovery;
import redxax.oxy.remotely.servers.sync.DesktopServerContentSyncService;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider;
import redxax.oxy.remotely.ui.settings.controllers.RelaunchedSyncPopup;
import redxax.oxy.remotely.servers.reproxy.PluginForwarding;
import redxax.oxy.remotely.packcontent.RemotelyPackContentIntegration;
import redxax.oxy.remotely.ui.settings.controllers.ReProxyAddresses;
import redxax.oxy.remotely.ui.settings.controllers.ReProxyServerSettingsController;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.settings.Setting;
import redxax.oxy.remotely.servers.reproxy.JvmPluginAccess;
import redxax.oxy.remotely.servers.reproxy.HostedPluginAccess;
import redxax.oxy.remotely.servers.reproxy.NetworkPluginForwarding;
import redxax.oxy.remotely.servers.reproxy.SshPluginAccess;
import restudio.rebase.ui.screens.resources.ResourceForwarding;
import restudio.rebase.reproxy.ReProxyModels.Binding;
import restudio.rebase.reproxy.ReProxyModels.AddressSpec;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.reproxy.ReProxyModels.Operation;
import restudio.rebase.reproxy.ReProxyModels.Suffix;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.restudio.api.ReStudioApiClient;
import restudio.rebase.restudio.api.ReStudioAdminClient;
import redxax.oxy.remotely.servers.JvmReProxyConnectorCapability;
import redxax.oxy.remotely.ui.server.NetworkAdoptionScreen;
import redxax.oxy.remotely.ui.server.NetworkMigrationScreen;
import redxax.oxy.remotely.ui.server.NetworkOverviewScreen;
import redxax.oxy.remotely.ui.server.NetworkCreationPlan;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.NewTerminalTargetProvider;
import restudio.rebase.backend.impl.SshTerminalFeature;
import redxax.oxy.remotely.ui.server.ServerManagerScreen;
import redxax.oxy.remotely.ui.server.ResourcePoolScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.NetworkOverviewProvider;
import redxax.oxy.remotely.ui.server.DesktopNetworkOverviewProvider;
import redxax.oxy.remotely.ui.server.ServerIconManager;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import redxax.oxy.remotely.ui.server.DesktopServerIconProvider;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import redxax.oxy.remotely.ui.server.DesktopServerUiCapabilities;
import redxax.oxy.remotely.ui.server.DesktopServerDevelopmentProvider;
import redxax.oxy.remotely.ui.server.ServerDevelopmentProvider;
import redxax.oxy.remotely.ui.server.ServerDetailsTarget;
import redxax.oxy.remotely.ui.server.ServerRecovery;
import redxax.oxy.remotely.ui.server.ClientServerDetailsTarget;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore;
import redxax.oxy.remotely.ui.settings.data.DesktopServerSettingsPackMatcher;
import redxax.oxy.remotely.ui.settings.data.DesktopServerSettingsDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsController;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.server.ServerConfigurationScreen;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerCreationFiles;
import redxax.oxy.remotely.ui.server.DesktopServerConfigurationUi;
import redxax.oxy.remotely.ui.server.DesktopServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.DesktopTerminalSessionProvider;
import redxax.oxy.remotely.ui.server.DesktopServerTerminalPlatform;
import redxax.oxy.remotely.ui.server.ServerTerminalPlatform;
import redxax.oxy.remotely.ui.server.ServerTerminal;
import redxax.oxy.remotely.ui.server.ServerTerminalLifecycle;
import redxax.oxy.remotely.ui.server.CanonicalResourceContainerAdapter;
import redxax.oxy.remotely.ui.server.ResourceContainerAdapter;
import redxax.oxy.remotely.ui.widgets.InstanceResourceWidget;
import restudio.rebase.Rebase;
import restudio.rebase.api.RebaseApiFactory;
import restudio.rebase.api.unified.InstanceApi;
import restudio.rebase.api.unified.internal.StandardOutputStateParser;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.storage.StorageBreakdownIndex;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.ExecutionProvider;
import restudio.rebase.backend.ExecutionStatus;
import restudio.rebase.backend.feature.ExecutionStatusFeature;
import restudio.rebase.backend.impl.LocalTerminalFeature;
import restudio.rebase.backend.impl.PteroBackend;
import restudio.rebase.backend.crafty.CraftyClient;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.backend.feature.ModpackManagementFeature;
import restudio.rebase.backend.feature.ResourceUsageFeature;
import restudio.rebase.backend.feature.ServerInfoFeature;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.localcontrol.LocalServerControllerModels;
import restudio.rebase.localcontrol.LifecycleManager;
import restudio.rebase.minecraft.MinecraftWorldPaths;
import restudio.rebase.minecraft.nbt.LocalNbtFileSource;
import restudio.rebase.minecraft.nbt.NbtEditorSource;
import restudio.rebase.minecraft.nbt.RemoteNbtFileSource;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceOperation;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.instance.InstanceFactory;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceProfile;
import restudio.rebase.instance.InstanceRepairer;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.instance.JvmInstancePaths;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.hosting.RemoteHost;
import restudio.rebase.resource.InstanceDropImporter;
import restudio.rebase.util.Executors;
import restudio.rebase.util.ssh.SSHManager;
import restudio.rebase.util.ssh.SshControllerConnection;
import restudio.rebase.util.ssh.SshControllerInstaller.ControllerAbsent;
import restudio.rebase.util.ssh.SshControllerInstaller.DesktopManaged;
import restudio.rebase.util.ssh.SshControllerInstaller.UpdatePaused;
import restudio.rebase.util.ssh.SshOriginalAdmission.StorageRefused;
import restudio.rebase.controller.jvm.DesktopSshController;
import restudio.rebase.controller.jvm.DesktopSshController.ControllerBuilds;
import restudio.rebase.controller.jvm.DesktopSshController.ProfileRecoveryRequiresUpdate;
import restudio.rebase.controller.ControllerSshProtocol.ProfileRefusal;
import restudio.rebase.controller.jvm.DesktopSshController.ProfileRequired;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.backup.ControllerBackupManager;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.platform.jvm.JvmMinecraftAssetsSettingsProvider;
import restudio.rebase.platform.jvm.JvmStandardOutputStateParser;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.restudio.api.ReStudioApiException;
import restudio.rebase.restudio.AuthStateListener;
import restudio.rebase.restudio.live.LiveSession;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.SessionState;
import restudio.rebase.ui.screens.auth.ReStudioLoginScreen;
import restudio.rebase.ui.screens.feedback.FeedbackBrowserScreen;
import restudio.rebase.ui.screens.notification.InboxScreen;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.ResourcePoolClient;
import restudio.rebase.resource.marketplace.JvmResourceMarketplaceAdapter;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceOverviewProvider.VersionDefaults;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.ui.screens.resources.ResourceContainer;
import restudio.rebase.content.app.PackInstalls;
import restudio.rebase.ui.screens.resources.DesktopResourceContainerProvider;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRecovery;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.java.JvmProcessorCount;
import restudio.rebase.settings.ControllerSettingsClient;
import restudio.rebase.settings.ControllerSettingsRules;
import restudio.rebase.settings.ControllerSettingsModels.Change;
import restudio.rebase.settings.ControllerSettingsModels.Snapshot;
import restudio.rebase.settings.ControllerSettingsModels.Values;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.content.ContentResourceContainerProvider;
import restudio.rebase.content.ContentModels;
import restudio.rebase.content.ContentClient;
import restudio.rebase.content.ContentProgress;
import restudio.rebase.content.ContentService;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.resource.provider.JvmAsyncResourceProviderAdapter;
import restudio.rebase.reproxy.ControllerProxyClient;
import redxax.oxy.remotely.ui.settings.controllers.ControllerProxySettings;
import redxax.oxy.remotely.ui.settings.controllers.DesktopReProxySettingsCapability;
import redxax.oxy.remotely.ui.settings.controllers.ReProxySettingsController;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.widgets.IconCustomizerWidget;
import restudio.rebase.ui.widgets.TerminalWidget;
import redxax.oxy.remotely.ui.server.WorldHistoryNavigation;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.BrowserUtils;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.ResourceManager;

import java.awt.image.BufferedImage;
import java.time.Instant;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.UUID;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.IdentityHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public final class DesktopServerHost implements ServerScreenHost {
    private final HttpTransport weatherTransport = JvmHttpTransport.deferred();

    @Override
    public HttpTransport weatherTransport() { return weatherTransport; }
    private static final String DESKTOP_HOST_ID = "remotely.desktopHostId";
    private static final String DESKTOP_SSH_PATH = "remotely.desktopSshPath";
    private static final String HOSTED_NETWORK_PREFIX = "hosted:";
    private static final String SSH_UPDATE_DETAIL = "Running Servers Stay Online When The Host Supports Live Updates. Otherwise The Update Waits.";
    private final RemotelyClient client;
    private final StartupLane startupLane;
    private final Map<Instance, ContentResourceUi> controllerResources = new IdentityHashMap<>();
    private final Map<Instance, ControllerUiAccess> controllerResourceAccess = new IdentityHashMap<>();
    private final Map<Instance, JvmSettingsEdit> jvmSettingsEdits = new IdentityHashMap<>();
    private record JvmSettingsEdit(ControllerUiAccess access, ControllerSettingsClient settings, Async<Snapshot> baseline,
                                   AtomicInteger projectedCount) { }
    private ResourceMarketplaceProviderAdapter controllerMarketplace;
    private record OwnerView(Instance instance, Instance.Binding target, ControllerUiAccess access, CollaborationComposition composition, ControllerBinding binding,
                             String account, LoadingCollaborationOwner control) { }
    private record OwnerObservation(ControllerUiAccess access, AutoCloseable subscription) { }
    private record ApprovalView(ControllerUiAccess access, String account, ControllerApproval value) { }
    private final Map<Instance, ApprovalView> controllerApprovals = new IdentityHashMap<>();
    private final Map<String, OwnerView> controllerOwners = new HashMap<>();
    private final Map<Instance, Runnable> controllerOwnerChanges = new IdentityHashMap<>();
    private final Map<Instance, OwnerObservation> controllerOwnerObservations = new IdentityHashMap<>();
    private final Set<Instance> controllerOwnerRefreshes = Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean controllerInventoryQueued;
    private InstanceManager.Catalog controllerOwnerCatalog;
    private Set<Instance> controllerOwnerTargets = Set.of();
    private final Object collaborationTargetsLock = new Object();
    private InstanceManager.Catalog collaborationCatalog;
    private Map<String, List<Instance.Binding>> collaborationTargets = Map.of();
    private final Map<Instance, ControllerProxySettings> controllerProxies = new IdentityHashMap<>();
    private final Map<Instance, String> controllerProxyAccounts = new IdentityHashMap<>();
    private final Map<Instance, ControllerUiAccess> controllerProxyAccess = new IdentityHashMap<>();
    private final InstanceRefresh instanceRefresh = new InstanceRefresh(this);
    private final Map<String, SharedOwner> collaborationOwners = new LinkedHashMap<>();
    private final Map<String, LocalSharing> localSharing = new LinkedHashMap<>();
    private volatile CollaborationComposition watchedCollaboration;
    private volatile ServerCollaborationRuntime watchedRuntime;
    private Consumer<ServerCollaborationRuntime.Snapshot> collaborationChanges;
    private SharingInventory sharingInventory;
    private record SharingInventory(String account, List<Server> servers, List<Session> sessions) {}
    private record SharedOwner(Instance instance, ServerBackend backend, BackendConfig config, String path, String account,
                               String stamp, Async<Server> binding, Runnable changed) { }

    private final Map<List<String>, TerminalObservation.Admission> terminalAdmissions = new HashMap<>();
    private long terminalAssociation;
    private final Set<Runnable> instanceListeners = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Runnable, Consumer<List<NetworkDefinition>>> networkListeners = new IdentityHashMap<>();
    private final Map<Runnable, DesktopNetworkManager> networkListenerOwners = new IdentityHashMap<>();
    private final Map<Runnable, ReStudioServerApi> hostedNetworkListeners = new IdentityHashMap<>();
    private final Object networkRefreshLock = new Object();
    private final Map<String, NetworkSetup> networkSetups = new LinkedHashMap<>();
    private List<NetworkDefinition> localCatalog = List.of();
    private List<NetworkView> localViews = List.of();
    private String localNetworkError = "";
    private Notification localNetworkWarning;
    private boolean retryingNetworks;
    private HostedRefresh hostedRefresh;
    private static final class HostedRefresh {
        private final ReStudioServerApi api;
        private final UUID session;
        private final String account;
        private long requested;
        private long completed;
        private List<ServerScreenHost.NetworkView> views = List.of();
        private Notification warning;
        private HostedRefresh(ReStudioServerApi api, UUID session, String account) {
            this.api = api;
            this.session = session;
            this.account = account;
        }
    }
    private final Map<Runnable, Consumer<NetworkRuntimeSnapshot>> runtimeListeners = new IdentityHashMap<>();
    private final Map<Instance, Map<Consumer<ServerScreenHost.ServerState>, Consumer<InstanceState>>> stateListeners = new IdentityHashMap<>();
    private final Map<Instance, ExecutionWatch> executionWatches = new IdentityHashMap<>();
    private final Map<Runnable, AuthStateListener> authStateListeners = new IdentityHashMap<>();
    private final Map<Runnable, ReStudio> authStateOwners = new IdentityHashMap<>();
    private final Map<String, Instance> restudioBridgeInstances = new ConcurrentHashMap<>();
    private final Map<String, ServerModels.ClientServerView> restudioBridgeViews = new ConcurrentHashMap<>();
    private final Object restudioLoadLock = new Object();
    private final List<RestudioScope> restudioScopes = List.of(new RestudioScope(false), new RestudioScope(true));
    private ReStudio restudioInventoryOwner;
    private LiveSession restudioInventorySession;
    private AutoCloseable restudioInventorySubscription;
    private TaskScheduler.ScheduledTask restudioRefreshTask;
    private final Runnable restudioInventoryAuth = this::watchRestudioInventory;

    private record RestudioSnapshot(ReStudio studio, ReStudio.Authority authority, String endpoint, RestudioInventory inventory,
                                    List<Instance> instances) {
        private boolean current(ReStudio studio, ReStudio.Authority authority) {
            return this.studio == studio && authority != null && this.authority.userId().equals(authority.userId())
                    && this.authority.sessionId().equals(authority.sessionId()) && endpoint.equals(studio.getApi().getBaseUrl());
        }
    }

    private static final class RestudioScope {
        private final boolean allUsers;
        private long generation;
        private RestudioLoad load;
        private boolean admitted;
        private boolean notify;
        private volatile RestudioSnapshot snapshot;

        private RestudioScope(boolean allUsers) {
            this.allUsers = allUsers;
        }
    }

    private record RestudioLoad(ReStudio studio, ReStudio.Authority authority, String endpoint,
                                Async<List<ServerModels.ClientServerView>> result) {
        private boolean current() {
            ReStudio.Authority current = studio.authority();
            return ReStudio.getInstance() == studio && studio.isAuthenticated() && current != null
                    && authority.userId().equals(current.userId()) && authority.sessionId().equals(current.sessionId())
                    && endpoint.equals(studio.getApi().getBaseUrl());
        }

        private Async<List<ServerModels.ClientServerView>> subscribe() {
            Async<List<ServerModels.ClientServerView>> subscriber = Async.pending();
            result.whenComplete((servers, failure) -> {
                if (failure == null) subscriber.complete(servers);
                else subscriber.fail(failure);
            });
            return subscriber;
        }
    }
    private record RestudioObservation(String identifier, Instance instance, ServerModels.ClientServerView server,
                                       InstanceOperation operation) { }
    private String restudioAuthorityKey = "";
    private final AtomicLong reProxyAuthGeneration = new AtomicLong();
    private final ServerIconProvider iconProvider;
    private final ServerIconManager iconManager;
    private final HostedNetworkPendingStore pendingHostedNetworks;
    private final Map<String, PluginForwarding> pluginForwarding = new ConcurrentHashMap<>();
    private final Map<String, NetworkPluginForwarding> networkPluginForwarding = new ConcurrentHashMap<>();
    private final Map<String, PluginPort> pluginPorts = new ConcurrentHashMap<>();
    private record PluginPort(NetworkDefinition network, String nodeId, int port) { }
    private NetworkPluginForwarding.Coordinator pluginChanges = new NetworkPluginForwarding.Coordinator();
    private DesktopNetworkManager pluginNetworks;
    private ReStudioServerApi pluginHostedApi;
    private final Runnable pluginHostedChanged = () -> networkPluginForwarding.values().forEach(NetworkPluginForwarding::invalidate);
    private final Consumer<List<NetworkDefinition>> pluginNetworkListener = ignored -> networkPluginForwarding.values().forEach(NetworkPluginForwarding::invalidate);
    private record PluginOwner(ReStudio studio, ReStudioApiClient api, ReStudioEnvironment environment, String user, UUID session) { }
    private PluginOwner pluginOwner;

    private List<Instance> preparedServers;
    private final RemotelyManager.RestoreConsent restoreConsent = (host, controller, request, bound, install) ->
            JvmAsyncBridge.toFuture(restoreControllerConsent(host, install, request, bound));
    private volatile boolean installed;
    private volatile boolean closed;
    private final InstanceManager.SshPackCreation sshPackCreation = this::installSshPack;
    private final Map<String, SshControllerStatus> sshControllers = new ConcurrentHashMap<>();

    public DesktopServerHost(RemotelyClient client) {
        this(client, null);
    }

    public DesktopServerHost(RemotelyClient client, StartupLane startupLane) {
        this.client = Objects.requireNonNull(client, "client");
        this.startupLane = startupLane;
        this.iconProvider = client.getComposition().serverIconProvider();
        this.iconManager = new ServerIconManager(iconProvider);
        this.pendingHostedNetworks = new HostedNetworkPendingStore(client.getComposition().configManager());
        preparedServers = startupLane == null ? InstanceManager.getInstance().getAllInstances().stream().filter(this::isAttachedLocalServer).toList() : List.of();
    }

    public void install() {
        if (closed) throw new IllegalStateException("Server Host Is Closed");
        if (installed) return;
        installed = true;
        Rebase.get().getInstanceManager().sshPackCreation(sshPackCreation);
        ReStudio.getInstance().configureLiveSessions(client.getComposition().scheduler());
        addAuthStateListener(restudioInventoryAuth);
        addAuthStateListener(this::clearHostedRefresh);
        addAuthStateListener(this::refreshControllerOwners);
        addInstanceChangeListener(this::refreshControllerOwners);
        if (startupLane == null) watchRestudioInventory();
        else startupLane.defer(1, "restudio-live", this::watchRestudioInventory);
        if (Rebase.get() instanceof RemotelyManager manager) manager.restoreConsent(restoreConsent);
        CollaborationComposition composition = client.collaboration();
        if (composition != null) {
            watchedCollaboration = composition;
            composition.onReady(() -> application().execute(() -> installCollaboration(composition)));
            composition.onClose(() -> {
                unwatchCollaboration(composition);
                closeControllerOwners();
                closeLocalSharing();
                List<SharedOwner> owners;
                synchronized (collaborationOwners) {
                    owners = List.copyOf(collaborationOwners.values());
                    collaborationOwners.clear();
                }
                owners.forEach(owner -> owner.instance().removeBackendListener(owner.changed()));
            });
        }
        JvmReProxyConnectorCapability.configureGamePort(instance -> {
            DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
            if (instance.getNetworkId().isBlank() && (manager == null || manager.getNetworkForInstance(instance.getInstanceId()).isEmpty())) {
                return instance.getPort();
            }
            return pluginGamePort(instance);
        });
        ReProxyManager.configure(ReStudio.getInstance().getApi().reProxy(), JvmReProxyConnectorCapability.INSTANCE);
        FileExplorerProviders.installAdditionalRootGroups(this, this::reactorExplorerRootGroups);
        FileExplorerProviders.installSavedNbt(this, this::savedNbtFile);
        RemotelyPackContentIntegration.install(binding -> {
            ResourceForwarding forwarding = serverResourceForwarding(binding.instance());
            return forwarding instanceof PluginForwarding flow ? flow : null;
        });
        addAuthStateListener(this::clearPluginForwarding);
        addAuthStateListener(reProxyAuthGeneration::incrementAndGet);
        ReProxyManager.configureCreation(() -> new ReProxyManager.CreationAdmission(hostedAccount(), reProxyCreationAdmission()));
        if (startupLane == null) {
            List<Instance> servers = preparedServers;
            client.getComposition().scheduler().execute(() -> reconcilePreparedPluginForwarding(servers));
        } else {
            startupLane.defer(2, "plugin-forwarding", () -> {
                if (closed) return;
                List<Instance> servers = InstanceManager.getInstance().getAllInstances().stream().filter(this::isAttachedLocalServer).toList();
                reconcilePreparedPluginForwarding(servers);
            });
        }
    }

    private void reconcilePreparedPluginForwarding(List<Instance> servers) {
        for (Instance instance : servers) {
            if (closed) return;
            pluginForwarding(instance).reconcile();
        }
        if (closed) closePluginForwarding();
    }

    private synchronized void installCollaboration(CollaborationComposition composition) {
        ServerCollaborationRuntime runtime = composition.runtime();
        if (closed || !installed || collaboration() != composition || watchedCollaboration != composition
                || runtime == null || watchedRuntime == runtime) return;
        if (watchedRuntime != null) watchedRuntime.removeListener(collaborationChanges);
        watchedRuntime = runtime;
        sharingInventory = null;
        collaborationChanges = snapshot -> {
            String account = runtime.snapshotAuthority();
            application().execute(() -> {
                if (closed || collaboration() != composition || composition.runtime() != runtime
                        || watchedRuntime != runtime || !Objects.equals(account, composition.accountAuthority().get())) return;
                invalidateCollaborationOwners();
                SharingInventory next = new SharingInventory(account, snapshot.servers(), snapshot.sessions());
                if (next.equals(sharingInventory)) return;
                sharingInventory = next;
                for (Runnable listener : List.copyOf(instanceListeners)) listener.run();
            });
        };
        runtime.addListener(collaborationChanges);
        refreshControllerOwners();
    }

    private synchronized void unwatchCollaboration(CollaborationComposition expected) {
        if (expected != null && watchedCollaboration != null && watchedCollaboration != expected) return;
        if (watchedRuntime != null) watchedRuntime.removeListener(collaborationChanges);
        watchedCollaboration = null;
        watchedRuntime = null;
        collaborationChanges = null;
        sharingInventory = null;
    }

    private void closeLocalSharing() {
        List<LocalSharing> previous;
        synchronized (localSharing) {
            previous = List.copyOf(localSharing.values());
            localSharing.clear();
        }
        previous.forEach(LocalSharing::close);
    }

    public void detachUi() {
        closed = true;
        synchronized (networkSetups) { networkSetups.clear(); }
        sshControllers.values().forEach(SshControllerStatus::dismiss);
        sshControllers.clear();
        jvmSettingsEdits.values().forEach(edit -> edit.settings().close());
        jvmSettingsEdits.clear();
        clearHostedRefresh();
        if (localNetworkWarning != null) localNetworkWarning.dismiss();
        localNetworkWarning = null;
        closeControllerOwners();
        closeRestudioInventory();
        clearRestudioBridge();
        unwatchCollaboration(null);
        closeLocalSharing();
        preparedServers = List.of();
        FileExplorerProviders.clearAdditionalRootGroups(this);
        FileExplorerProviders.clearSavedNbt(this);
        for (Runnable listener : List.copyOf(instanceListeners)) removeInstanceChangeListener(listener);
        for (Runnable listener : List.copyOf(authStateListeners.keySet())) removeAuthStateListener(listener);
        for (Runnable listener : List.copyOf(networkListeners.keySet())) removeNetworkChangeListener(listener);
        for (Runnable listener : List.copyOf(hostedNetworkListeners.keySet())) removeNetworkChangeListener(listener);
        for (Runnable listener : List.copyOf(runtimeListeners.keySet())) removeRuntimeChangeListener(listener);
        stateListeners.forEach((instance, listeners) -> listeners.values().forEach(instance::removeStateListener));
        stateListeners.clear();
        executionWatches.values().forEach(ExecutionWatch::close);
        executionWatches.clear();
    }

    public void close() {
        if (!closed) detachUi();
        Rebase.get().getInstanceManager().clearSshPackCreation(sshPackCreation);
        if (Rebase.get() instanceof RemotelyManager manager) manager.clearRestoreConsent(restoreConsent);
        unwatchCollaboration(null);
        closeLocalSharing();
        closeControllerOwners();
        controllerResources.values().forEach(ContentResourceUi::close);
        controllerResources.clear();
        controllerResourceAccess.clear();
        controllerProxies.values().forEach(ControllerProxySettings::close);
        controllerProxies.clear();
        controllerProxyAccess.clear();
        synchronized (controllerApprovals) { controllerApprovals.clear(); }
        closePluginForwarding();
    }

    private void closeControllerOwners() {
        synchronized (controllerOwnerChanges) {
            controllerOwnerChanges.forEach(Instance::removeBackendListener);
            controllerOwnerChanges.clear();
            controllerOwnerRefreshes.clear();
            controllerOwnerCatalog = null;
            controllerOwnerTargets = Set.of();
        }
        controllerOwnerObservations.values().forEach(value -> closeOwnerObservation(value.subscription()));
        controllerOwnerObservations.clear();
        Map<String, OwnerView> retired;
        synchronized (controllerOwners) {
            retired = Map.copyOf(controllerOwners);
            controllerOwners.clear();
        }
        retired.forEach(this::retireOwnerView);
    }

    private void retireOwnerView(String source, OwnerView view) {
        view.composition().retireOwner(source, view.control());
        view.control().close();
        ServerCollaborationRuntime runtime = view.composition().runtime();
        if (runtime != null) runtime.presentationChanged();
    }

    private static void closeOwnerObservation(AutoCloseable observation) {
        try { observation.close(); }
        catch (Exception failure) { ReLog.logger(LogTypes.APPLICATION).component(DesktopServerHost.class).warn("Collaboration Observation Close Failed", failure); }
    }

    private void refreshControllerOwners() {
        synchronized (controllerOwnerChanges) { if (closed || controllerInventoryQueued) return; controllerInventoryQueued = true; }
        application().execute(() -> {
            synchronized (controllerOwnerChanges) { controllerInventoryQueued = false; }
            if (closed || watchedCollaboration == null || watchedCollaboration != collaboration() || watchedCollaboration.runtime() == null) return;
            InstanceManager.Catalog catalog = Rebase.get().getInstanceManager().catalog();
            if (catalog != controllerOwnerCatalog) {
                controllerOwnerTargets = Set.copyOf(catalog.bindings().stream().filter(binding -> binding.metadata().server()).map(Instance.Binding::owner).toList());
                controllerOwnerCatalog = catalog;
            }
            Set<Instance> targets = controllerOwnerTargets;
            List<Instance> removed;
            synchronized (controllerOwnerChanges) { removed = controllerOwnerChanges.keySet().stream().filter(instance -> !targets.contains(instance)).toList(); }
            for (Instance instance : removed) {
                Runnable changed;
                synchronized (controllerOwnerChanges) { changed = controllerOwnerChanges.remove(instance); }
                if (changed != null) instance.removeBackendListener(changed);
                OwnerObservation observation = controllerOwnerObservations.remove(instance);
                if (observation != null) closeOwnerObservation(observation.subscription());
                retireControllerOwner(instance);
            }
            targets.forEach(this::reconcileControllerOwner);
        });
    }

    private void watchControllerOwner(Instance instance, ControllerUiAccess access) {
        Runnable changed;
        synchronized (controllerOwnerChanges) {
            changed = controllerOwnerChanges.get(instance);
            if (changed == null) {
                changed = () -> {
                    synchronized (controllerOwnerChanges) { if (closed || !controllerOwnerRefreshes.add(instance)) return; }
                    application().execute(() -> {
                        synchronized (controllerOwnerChanges) { controllerOwnerRefreshes.remove(instance); }
                        if (!closed) {
                            synchronized (controllerOwnerChanges) { if (!controllerOwnerChanges.containsKey(instance)) return; }
                            reconcileControllerOwner(instance);
                        }
                    });
                };
                controllerOwnerChanges.put(instance, changed);
                instance.addBackendListener(changed);
            }
        }
        OwnerObservation previous = controllerOwnerObservations.get(instance);
        if (previous != null && previous.access() == access) return;
        if (previous != null) { controllerOwnerObservations.remove(instance); closeOwnerObservation(previous.subscription()); }
        if (access != null) controllerOwnerObservations.put(instance, new OwnerObservation(access, access.observe(changed)));
    }

    private static ControllerAssociation selectedLink(ControllerBinding binding) {
        return binding.association().forEnvironment(ReStudio.getInstance().getEnvironment().name());
    }

    private boolean ownerCurrent(Instance instance, Instance.Binding target, ControllerUiAccess access, CollaborationComposition composition, ControllerBinding binding, String account) {
        try {
            return !closed && watchedCollaboration == composition && collaboration() == composition && account.equals(composition.accountAuthority().get())
                    && target != null && target.current() && target.owner() == instance
                    && (binding.association().peer() == null || selectedLink(binding).ownerId().equals(composition.accountSubject().get()))
                    && binding.equals(access.binding()) && instance.currentBackend() != null
                    && instance.currentBackend().getFeature(ControllerUiAccess.class).orElse(null) == access;
        } catch (RuntimeException unavailable) { return false; }
    }

    private void reconcileControllerOwner(Instance instance) {
        Map<String, OwnerView> retired = new LinkedHashMap<>();
        synchronized (controllerOwners) {
            controllerOwners.forEach((source, view) -> {
                if (view.instance() == instance && (!ownerCurrent(instance, view.target(), view.access(), view.composition(), view.binding(), view.account()) || !view.control().current())) retired.put(source, view);
            });
            retired.forEach((source, view) -> controllerOwners.remove(source, view));
        }
        retired.forEach(this::retireOwnerView);
        CollaborationComposition composition = collaboration();
        ServerBackend backend = instance.currentBackend();
        ControllerUiAccess access = backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null);
        try {
            watchControllerOwner(instance, access);
            if (composition != null && access != null && instance.isServer()) {
                ControllerOwner owner = collaborationOwner(access);
                if (owner == null || owner == ControllerOwner.CLIENT) return;
                ControllerAssociation association = selectedLink(access.binding());
                if (association.state() == ControllerAssociation.State.LINKED && association.ownerId().equals(composition.accountSubject().get())) controllerOwner(instance, access, composition);
            }
        } catch (ControllerProjection.Unavailable | ControllerProjection.WorkspaceUnavailable reconnecting) {
            return;
        } catch (RuntimeException failure) {
            ReLog.logger(LogTypes.APPLICATION).component(DesktopServerHost.class).warn("Collaboration View Refresh Failed", failure);
        }
    }

    private void retireControllerOwner(Instance instance) {
        Map<String, OwnerView> retired = new LinkedHashMap<>();
        synchronized (controllerOwners) {
            controllerOwners.forEach((source, view) -> { if (view.instance() == instance) retired.put(source, view); });
            retired.forEach((source, view) -> controllerOwners.remove(source, view));
        }
        retired.forEach(this::retireOwnerView);
    }

    @Override
    public CollaborationComposition collaboration() { return client.collaboration(); }

    private CollaborationGuestTarget guest(Object target) { return collaborationGuest(target); }

    @Override
    public ServerCollaborationSettingsProvider collaborationSettings(Object target) {
        if (closed) return ServerCollaborationSettingsProvider.unavailable("The Server View Is Closed");
        if (target instanceof Server registered && "HOSTED".equals(registered.kind())
                || target instanceof ServerModels.ClientServerView view && isReStudioTarget(view)) {
            return ServerCollaborationSettingsProvider.unavailable("Manage Reactor Access In Server Access");
        }
        Instance instance = instance(target);
        if (instance == null && target instanceof Server server) {
            CollaborationComposition composition = collaboration();
            if (composition == null || !server.ownerId().equals(composition.accountSubject().get())) {
                return ServerCollaborationSettingsProvider.unavailable("Sign In As This Server Owner");
            }
            List<Instance.Binding> matches = Rebase.get().getInstanceManager().catalog().bindings().stream()
                    .filter(value -> value.current() && value.metadata().server() && server.sourceId().equals(collaborationSource(value.owner()))).toList();
            if (matches.size() != 1) return ServerCollaborationSettingsProvider.unavailable(matches.isEmpty()
                    ? "Open This Server On Its Host To Prepare Sharing" : "This Server Has More Than One Local Match");
            Instance.Binding selected = matches.getFirst();
            if (!selected.current()) return ServerCollaborationSettingsProvider.unavailable("The Server Connection Changed. Refresh And Try Again");
            instance = selected.owner();
        }
        if (instance == null && target instanceof ServerModels.ClientServerView view) instance = resolve(view);
        if (instance != null && instance.getBackendConfig() != null && "RESTUDIO".equalsIgnoreCase(instance.getBackendConfig().type)) {
            return ServerCollaborationSettingsProvider.unavailable("Manage Reactor Access In Server Access");
        }
        CollaborationComposition composition = collaboration();
        if (composition == null || instance == null || !instance.isServer()) return ServerCollaborationSettingsProvider.unavailable();
        String source = collaborationSource(instance);
        if (source.isBlank()) return ServerCollaborationSettingsProvider.unavailable();
        ServerBackend backend = instance.currentBackend();
        ControllerUiAccess access = backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null);
        if (access != null) {
            try {
                ControllerOwner owner = collaborationOwner(access);
                if (owner == null) return ServerCollaborationSettingsProvider.unavailable("This Controller Does Not Support Collaboration");
                if (owner != ControllerOwner.CLIENT) return controllerOwner(instance, access, composition);
            } catch (ControllerProjection.Unavailable | ControllerProjection.WorkspaceUnavailable reconnecting) {
                return ServerCollaborationSettingsProvider.unavailable("The Controller Connection Is Not Ready");
            }
        }
        if (isSshInstance(instance)) return ServerCollaborationSettingsProvider.unavailable("Connect This Server To Its Controller First");
        LocalSharing waiting;
        synchronized (localSharing) { waiting = localSharing.get(source); }
        if (composition.runtime() == null || waiting != null && waiting.matches(composition, instance)) {
            return waitingCollaboration(composition, instance, source);
        }
        if (waiting != null) {
            synchronized (localSharing) { localSharing.remove(source, waiting); }
            waiting.close();
        }
        composition.owner(source, instance);
        bindCollaboration(instance, source).whenComplete((server, failure) -> {
            if (failure != null) application().execute(() -> application().notify("Collaboration Unavailable", "Open This Server And Try Sharing Again", ReSyncNotificationLevel.WARN, failure));
        });
        return new ServerCollaborationSettingsProvider(composition.runtime(), source);
    }

    @Override
    public Object collaborationTarget(Server server) {
        CollaborationComposition composition = collaboration();
        if (closed || server == null || composition == null) return null;
        if ("HOSTED".equals(server.kind())) {
            synchronized (restudioLoadLock) {
                ReStudio studio = ReStudio.getInstance();
                ReStudio.Authority authority = studio == null ? null : studio.authority();
                if (authority == null || !studio.isAuthenticated() || !authority.userId().equals(composition.accountSubject().get())) return null;
                ServerModels.ClientServerView selected = null;
                for (ServerModels.ClientServerView candidate : restudioBridgeViews.values()) {
                    if ((!server.id().equals(candidate.identifier) && !server.id().equals(candidate.uuid))
                            || (!server.sourceId().equals(candidate.identifier) && !server.sourceId().equals(candidate.uuid))) continue;
                    if (selected != null) return null;
                    selected = candidate;
                }
                if (selected == null || selected.identifier == null || selected.identifier.isBlank() || selected.uuid == null || selected.uuid.isBlank()
                        || !"RESTUDIO".equalsIgnoreCase(selected.backendType) || CollaborationComposition.isGuest(selected)) return null;
                ServerModels.ClientServerView target = selected;
                boolean current = restudioScopes.stream().map(scope -> scope.snapshot).filter(Objects::nonNull)
                        .filter(snapshot -> snapshot.current(studio, authority)).anyMatch(snapshot -> snapshot.inventory().servers().stream()
                                .anyMatch(candidate -> target.identifier.equals(candidate.identifier) && target.uuid.equals(candidate.uuid)
                                        && "RESTUDIO".equalsIgnoreCase(candidate.backendType)));
                return current && restudioBridgeViews.get(target.identifier) == target && composition == collaboration()
                        && ReStudio.getInstance() == studio && studio.isAuthenticated() && authority.equals(studio.authority())
                        && authority.userId().equals(composition.accountSubject().get()) ? target : null;
            }
        }
        if (!server.ownerId().equals(composition.accountSubject().get())) return null;
        List<Instance.Binding> matches;
        synchronized (collaborationTargetsLock) {
            InstanceManager.Catalog catalog = Rebase.get().getInstanceManager().catalog();
            if (catalog != collaborationCatalog) {
                Map<String, List<Instance.Binding>> indexed = new LinkedHashMap<>();
                for (Instance.Binding binding : catalog.bindings()) {
                    if (!binding.current() || !binding.metadata().server()) continue;
                    String source = collaborationSource(binding.owner());
                    if (!source.isBlank()) indexed.computeIfAbsent(source, ignored -> new ArrayList<>()).add(binding);
                }
                indexed.replaceAll((source, bindings) -> List.copyOf(bindings));
                collaborationTargets = Map.copyOf(indexed);
                collaborationCatalog = catalog;
            }
            matches = collaborationTargets.getOrDefault(server.sourceId(), List.of());
        }
        return matches.size() == 1 && matches.getFirst().current() ? matches.getFirst().owner() : null;
    }

    @Override
    public boolean collaborationTargetCurrent(Server server, Object target) {
        Object current = collaborationTarget(server);
        return current != null && current == target;
    }

    @Override
    public boolean collaborationHostedLocally(Server server) {
        Object target = collaborationTarget(server);
        return target instanceof Instance instance && isLocalInstance(instance);
    }

    @Override
    public void prepareCollaboration(Object target) {
        Instance selected = instance(target);
        if (selected == null && target instanceof ServerModels.ClientServerView view) selected = resolve(view);
        CollaborationComposition composition = collaboration();
        if (closed || selected == null || !selected.isServer() || composition == null) return;
        String source = collaborationSource(selected);
        if (source.isBlank()) return;
        ServerBackend backend = selected.currentBackend();
        if (backend == null) return;
        ControllerUiAccess access = backend.getFeature(ControllerUiAccess.class).orElse(null);
        try {
            ControllerOwner owner = access == null ? ControllerOwner.CLIENT : collaborationOwner(access);
            if (owner == null) return;
            if (owner != ControllerOwner.CLIENT) {
                ControllerBinding binding = access.binding();
                ControllerAssociation association = selectedLink(binding);
                if (association.state() != ControllerAssociation.State.LINKED || !association.ownerId().equals(composition.accountSubject().get())) return;
                String account = composition.accountAuthority().get();
                synchronized (controllerOwners) {
                    OwnerView current = controllerOwners.get(source);
                    if (current != null && current.access() == access && current.composition() == composition && current.control().current() && current.target().current() && current.binding().equals(binding) && current.account().equals(account)) return;
                }
                controllerOwner(selected, access, composition);
                return;
            }
        } catch (ControllerProjection.Unavailable | ControllerProjection.WorkspaceUnavailable reconnecting) {
            return;
        }
        if (isSshInstance(selected)) return;
        if (composition.resourceId(source).isBlank()) return;
        composition.owner(source, selected);
        if (composition.runtime() == null || composition.runtime().collaboration(composition.resourceId(source)) == null) waitingCollaboration(composition, selected, source);
    }

    private static ControllerOwner collaborationOwner(ControllerUiAccess access) {
        for (ControllerFeature feature : access.features()) {
            if ("collaboration".equals(feature.id())) return feature.owner();
        }
        return null;
    }

    private ServerCollaborationSettingsProvider waitingCollaboration(CollaborationComposition composition, Instance instance, String source) {
        LocalSharing previous;
        LocalSharing view;
        synchronized (localSharing) {
            previous = localSharing.get(source);
            if (previous != null && previous.matches(composition, instance)) return new ServerCollaborationSettingsProvider(previous.control, source);
            view = new LocalSharing(composition, instance, source);
            localSharing.put(source, view);
        }
        if (previous != null) previous.close();
        try { composition.onReady(() -> application().execute(view::open)); }
        catch (IllegalStateException failure) {
            synchronized (localSharing) { localSharing.remove(source, view); }
            view.close();
            return ServerCollaborationSettingsProvider.unavailable("The Shared Server Changed. Open Its Settings Again");
        }
        return new ServerCollaborationSettingsProvider(view.control, source);
    }

    private final class LocalSharing {
        private final CollaborationComposition composition;
        private final Instance instance;
        private final String source;
        private final ServerBackend backend;
        private final BackendConfig config;
        private final String path;
        private final String account;
        private final String stamp;
        private final Async<ServerCollaborationOwner> admission = Async.pending();
        private final LoadingCollaborationOwner control;

        private LocalSharing(CollaborationComposition composition, Instance instance, String source) {
            this.composition = composition;
            this.instance = instance;
            this.source = source;
            backend = instance.currentBackend();
            config = instance.getBackendConfig();
            path = instance.getPath();
            account = composition.accountAuthority().get();
            stamp = instance.backendStamp();
            control = new LoadingCollaborationOwner(admission, this::load);
        }

        private boolean matches(CollaborationComposition selected, Instance target) {
            return composition == selected && instance == target && instance.currentBackend() == backend
                    && instance.getBackendConfig() == config && Objects.equals(path, instance.getPath())
                    && Objects.equals(stamp, instance.backendStamp()) && Objects.equals(account, composition.accountAuthority().get());
        }

        private boolean current() {
            synchronized (localSharing) { if (localSharing.get(source) != this) return false; }
            return !closed && collaboration() == composition && matches(composition, instance);
        }

        private Async<ServerCollaborationOwner> load() {
            if (!current()) return Async.failed(new IllegalStateException("The Shared Server Or Signed In Account Changed"));
            ServerCollaborationRuntime runtime = composition.runtime();
            if (runtime == null) return Async.failed(new IllegalStateException("Retry Collaboration To Open Recovery Storage"));
            composition.owner(source, instance);
            return bindCollaboration(instance, source).thenApply(server -> {
                if (!current() || composition.runtime() != runtime) throw new IllegalStateException("The Original Collaboration Runtime Changed");
                return ServerCollaborationOwner.local(runtime);
            });
        }

        private void open() {
            load().whenComplete((owner, failure) -> {
                if (failure != null) admission.fail(failure);
                else admission.complete(owner);
            });
        }

        private void close() {
            admission.fail(new IllegalStateException("The Shared Server View Is Closed"));
            control.close();
        }
    }

    private ServerCollaborationSettingsProvider controllerOwner(Instance instance, ControllerUiAccess access, CollaborationComposition composition) {
        ControllerBinding binding = access.binding();
        Instance.Binding target = instance.catalogBinding();
        ControllerAssociation association = selectedLink(binding);
        String account = composition.accountAuthority().get();
        String subject = composition.accountSubject().get();
        if (association.kind() != ControllerAssociation.ResourceKind.SERVER) return ServerCollaborationSettingsProvider.unavailable();
        if (account == null || account.isBlank() || subject == null || subject.isBlank()) return ServerCollaborationSettingsProvider.unavailable("Sign In To Share This Server");
        if (binding.association().peer() != null && !association.ownerId().equals(subject)) return ServerCollaborationSettingsProvider.unavailable("Sign In As This Server Owner");
        String source = association.sourceId();
        watchControllerOwner(instance, access);
        synchronized (composition) {
            synchronized (controllerOwners) {
                if (!ownerCurrent(instance, target, access, composition, binding, account)) return ServerCollaborationSettingsProvider.unavailable("The Server Connection Changed. Open Its Settings Again");
                OwnerView current = controllerOwners.get(source);
                if (current != null && current.access() == access && current.composition() == composition && current.control().current() && current.target().current() && current.binding().equals(binding) && current.account().equals(account)) {
                    current.control().refresh();
                    return controllerSettings(instance, access, composition, current.control(), source, account);
                }
                if (current != null) retireOwnerView(source, current);
                ServerCollaborationClient cloud = new ServerCollaborationClient(new ServerCollaborationClient.Transport() {
                    @Override public Async<String> request(String method, String path, String body) { return ReStudioCommunityProviders.current().collaborationRequest(method, path, body); }
                    @Override public Async<String> requestDrain(String path, String body, String proof) { return ReStudioCommunityProviders.current().collaborationDrainRequest(path, body, proof); }
                });
                Instance selected = instance;
                ControllerApproval approval = controllerApproval(instance, access, composition, cloud);
                Function<Server, ServerCollaborationOwner> admitted = server -> {
                    if (server == null) return null;
                    ControllerBinding committed = access.binding();
                    ControllerAssociation linked = selectedLink(committed);
                    if (closed || !account.equals(composition.accountAuthority().get()) || !subject.equals(composition.accountSubject().get())
                            || linked.state() != ControllerAssociation.State.LINKED
                            || !linked.resourceId().equals(server.id()) || !linked.ownerId().equals(server.ownerId()) || !linked.sourceId().equals(server.sourceId())
                            || !linked.source().name().equals(server.kind())) throw new SecurityException("The Registered Server Association Changed");
                    return new ControllerCollaborationOwner(cloud, server, client.getComposition().scheduler(), client.getComposition().clock(),
                            () -> ownerCurrent(selected, target, access, composition, committed, account),
                            ScreenManager.getInstance().getHostActionHandler().persistentStore("controller.owner." + approval.environment().scope() + "." + subject + "." + server.id()));
                };
                Function<CompletableFuture<Server>, Async<ServerCollaborationOwner>> admission = future -> {
                    Async<Server> request = JvmAsyncBridge.fromFuture(future);
                    Async<ServerCollaborationOwner> result = Async.pending();
                    result.onCancel(request::cancel);
                    request.whenComplete((server, failure) -> {
                        if (result.isDone()) return;
                        if (failure != null) { result.fail(failure); return; }
                        try {
                            ServerCollaborationOwner owner = admitted.apply(server);
                            if (!result.complete(owner) && owner != null) owner.close();
                        } catch (Throwable problem) { result.fail(problem); }
                    });
                    return result;
                };
                LoadingCollaborationOwner control = new LoadingCollaborationOwner(() -> admission.apply(approval.restore()),
                        null, association.state() == ControllerAssociation.State.LINKED && subject.equals(association.ownerId()) ? access : null,
                        client.getComposition().scheduler(), () -> ownerCurrent(selected, target, access, composition, binding, account),
                        () -> prepareControllerOwner(selected, target, access, composition, binding, account, subject, approval), association.resourceId());
                controllerOwners.put(source, new OwnerView(instance, target, access, composition, binding, account, control));
                composition.owner(source, selected, control);
                return controllerSettings(instance, access, composition, control, source, account);
            }
        }
    }

    private static ControllerUiAccess approvalAccess(Instance instance, ControllerUiAccess original) {
        ServerBackend backend = instance.currentBackend();
        ControllerUiAccess current = backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null);
        if (current == null || current == original) return current;
        return current.client() == original.client() && current.binding().equals(original.binding()) ? current : null;
    }

    private Async<ServerCollaborationOwner> prepareControllerOwner(Instance instance, Instance.Binding target, ControllerUiAccess access, CollaborationComposition composition,
                                               ControllerBinding original, String account, String subject, ControllerApproval approval) {
        if (!ownerCurrent(instance, target, access, composition, original, account)) return Async.failed(new SecurityException("The Original Server Sharing Source Changed"));
        Async<ControllerApproval.Hosting> request = JvmAsyncBridge.fromFuture(approval.approveSharing(instance.getName()));
        Async<ServerCollaborationOwner> result = Async.pending();
        result.onCancel(request::cancel);
        request.whenComplete((receipt, failure) -> {
            if (failure != null) { result.fail(failure); return; }
            try {
                application().execute(() -> {
                    try {
                        ControllerUiAccess committedAccess = approvalAccess(instance, access);
                        if (committedAccess == null || receipt == null || !original.equals(receipt.original()) || !subject.equals(receipt.server().ownerId())
                                || !selectedLink(receipt.committed()).resourceId().equals(receipt.server().id())
                                || !receipt.committed().association().sourceId().equals(receipt.server().sourceId())
                                || !ownerCurrent(instance, instance.catalogBinding(), committedAccess, composition, receipt.committed(), account)) {
                            throw new SecurityException("The Prepared Server Sharing Source Changed");
                        }
                        reconcileControllerOwner(instance);
                        OwnerView current;
                        synchronized (controllerOwners) { current = controllerOwners.get(receipt.committed().association().sourceId()); }
                        if (current == null || current.instance() != instance || current.access() != committedAccess || current.composition() != composition
                                || !current.account().equals(account) || !current.binding().equals(receipt.committed()) || !current.control().current()) {
                            throw new IllegalStateException("The Prepared Server Projection Is Unavailable");
                        }
                        result.complete(current.control());
                    } catch (Throwable problem) { result.fail(problem); }
                });
            } catch (Throwable problem) { result.fail(problem); }
        });
        return result;
    }

    private ServerCollaborationSettingsProvider controllerSettings(Instance instance, ControllerUiAccess access, CollaborationComposition composition,
                                                                  ServerCollaborationOwner control, String source, String account) {
        String service = ControllerApproval.accountService(ReStudio.getInstance().getEnvironment());
        return new ServerCollaborationSettingsProvider(control, source, "", screen -> {
            if (closed || !(screen instanceof ReScreen owner) || !account.equals(composition.accountAuthority().get())) {
                throw new IllegalStateException("The Server Or Signed In Account Changed");
            }
            ServerDetailsTarget target = detailsTarget(instance);
            if (target.controllerAccess() != access) throw new IllegalStateException("The Server Controller Changed");
            ServerRecovery recovery = new ServerRecovery(owner, target, () -> !closed && account.equals(composition.accountAuthority().get())
                    && instance.currentBackend() != null && instance.currentBackend().getFeature(ControllerUiAccess.class).orElse(null) == access);
            return recovery::close;
        }, () -> {
            if (!(control instanceof LoadingCollaborationOwner loading)) return null;
            ServerCollaborationOwner successor = loading.prepared();
            if (successor == null || successor == control) return null;
            OwnerView current;
            synchronized (controllerOwners) { current = controllerOwners.get(source); }
            if (current == null || current.control() != successor || current.instance() != instance || current.access() != approvalAccess(instance, access)
                    || current.composition() != composition || !current.account().equals(account) || !current.control().current()) return null;
            return controllerSettings(instance, current.access(), composition, successor, source, account);
        }, () -> !closed && watchedCollaboration == composition && collaboration() == composition && account.equals(composition.accountAuthority().get())
                && approvalAccess(instance, access) != null,
                ControllerApproval.APPROVAL_DAYS + "-Day Hosting Permission Through " + service);
    }

    private ControllerApproval controllerApproval(Instance instance, ControllerUiAccess access, CollaborationComposition composition, ServerCollaborationClient cloud) {
        String account = composition.accountAuthority().get();
        synchronized (controllerApprovals) {
            ReStudioEnvironment environment = ReStudio.getInstance().getEnvironment();
            ApprovalView current = controllerApprovals.get(instance);
            if (current != null && current.access() == access && current.account().equals(account) && current.value().environment() == environment) return current.value();
            if (!(Rebase.get() instanceof RemotelyManager manager)) throw new IllegalStateException("Controller Approval Is Unavailable");
            DesktopSshController ssh = access.binding().association().source() == ControllerAssociation.Source.SSH ? manager.existingSshController(instance) : null;
            ControllerProjection projection = ssh == null ? manager.controller().projection() : ssh.projection();
            if (!projection.workspace(access.binding().scope().workspaceId()).binding().equals(access.binding())) throw new SecurityException("The Controller Workspace Changed");
            ControllerApproval value = new ControllerApproval(projection, access.binding().scope().workspaceId(), ssh == null ? null : ssh.peer(), cloud,
                    ReStudio.getInstance().getApi().async(), composition.accountSubject(), this::controllerApprovalConsent,
                    () -> !closed && account.equals(composition.accountAuthority().get()) && ReStudio.getInstance().getEnvironment() == environment
                            && approvalAccess(instance, access) != null, environment);
            controllerApprovals.put(instance, new ApprovalView(access, account, value));
            return value;
        }
    }

    private CompletableFuture<Boolean> controllerApprovalConsent(ControllerApproval.Consent consent) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        application().execute(() -> {
            if (result.isDone()) return;
            Screen current = ScreenManager.getInstance().getCurrentScreen();
            if (closed || current == null) { result.complete(false); return; }
            PopupWidget[] popup = new PopupWidget[1];
            PopupWidget.Builder builder = new PopupWidget.Builder(consent.title()).width(480).setResizable(false)
                    .onClose(() -> result.complete(false));
            consentText(builder, consent.description(), 450);
            consentText(builder, "Server: " + consent.server(), 450);
            consentText(builder, "Account Service: " + consent.accountService(), 450);
            consentText(builder, "Access: " + consent.access(), 450);
            consentText(builder, "Expires: " + DateTimeFormatter.ofPattern("dd MMM uuuu, HH:mm z").withZone(ZoneId.systemDefault()).format(consent.expires()), 450);
            builder.addTitleAction("Approve", () -> { result.complete(true); popup[0].hide(); }, PopupWidget.TitleActionRole.PRIMARY);
            builder.addTitleAction("Cancel", () -> { result.complete(false); popup[0].hide(); }, PopupWidget.TitleActionRole.SECONDARY);
            popup[0] = builder.build();
            result.whenComplete((accepted, failure) -> { if (result.isCancelled()) application().execute(popup[0]::hide); });
            current.addDrawableChild(popup[0]);
            popup[0].show();
        });
        return result;
    }

    @Override public boolean backgroundRegenAvailable(Object value) {
        Instance selected = instance(value);
        ReStudio studio = ReStudio.getInstance();
        if (selected == null || studio == null || !studio.isAuthenticated() || studio.getEnvironment() == ReStudioEnvironment.LOCAL
                || !(Rebase.get() instanceof RemotelyManager manager)) return false;
        try {
            if (isSshInstance(selected)) {
                var access = selected.currentBackend() == null ? null : selected.currentBackend().getFeature(ControllerUiAccess.class).orElse(null);
                var ssh = manager.existingSshController(selected);
                if (access == null || ssh == null || studio.authority() == null) return false;
                var binding = access.binding();
                var association = binding.association();
                var peer = ssh.projection();
                if (association.state() != ControllerAssociation.State.LINKED || association.source() != ControllerAssociation.Source.SSH
                        || !association.ownerId().equals(studio.authority().userId()) || !association.sourceId().equals(collaborationSource(selected))
                        || !binding.equals(peer.workspace(binding.scope().workspaceId()).binding()) || !deviceReady(peer, binding)) return false;
            } else if (restudioInstances().stream().noneMatch(candidate -> candidate == selected)) return false;
            var controller = manager.controller();
            var feature = controller.projection().feature(controller.profile().scope().workspaceId(), "device");
            return feature != null && feature.owner() == ControllerOwner.SERVICE && feature.ready() == ControllerReady.READY;
        } catch (RuntimeException unavailable) { return false; }
    }

    @Override public Async<Void> approveBackgroundRegen(Object value) {
        if (!backgroundRegenAvailable(value)) return Async.failed(new IllegalStateException("Background Regen Requires An Owned Server And A Ready Controller"));
        Instance selected = instance(value);
        ReStudio studio = ReStudio.getInstance();
        ReStudio.Authority authority = studio.authority();
        if (authority == null) return Async.failed(new SecurityException("The Signed In Account Changed"));
        ReStudioEnvironment environment = studio.getEnvironment();
        if (isSshInstance(selected)) return approveSshRegen(selected, studio, authority, environment);
        String server = restudioIdentifier(selected);
        String account = authority.userId();
        var controller = ((RemotelyManager) Rebase.get()).controller();
        var projection = controller.projection();
        ControllerBinding binding = controller.profile().binding();
        var feature = projection.feature(binding.scope().workspaceId(), "device");
        if (server.isBlank() || feature == null) return Async.failed(new IllegalStateException("Background Regen Target Is Unavailable"));
        Supplier<ControllerBinding> current = () -> {
            var session = studio.authority();
            if (closed || ReStudio.getInstance() != studio || studio.getEnvironment() != environment || session == null
                    || !account.equals(session.userId()) || !authority.sessionId().equals(session.sessionId())
                    || !binding.equals(controller.profile().binding()) || restudioInstances().stream().noneMatch(candidate -> candidate == selected)) {
                throw new SecurityException("The Controller Or Signed In Account Changed");
            }
            return binding;
        };
        ControllerDeviceClient device = new ControllerDeviceClient(projection.transport(), current,
                () -> projection.feature(current.get().scope().workspaceId(), "device").revision(), environment);
        ControllerOwnerPairing pairing = new ControllerOwnerPairing(studio.getApi().async(), () -> { current.get(); return account; });
        ServerCollaborationClient cloud = new ServerCollaborationClient(new ServerCollaborationClient.Transport() {
            @Override public Async<String> request(String method, String path, String body) { return ReStudioCommunityProviders.current().collaborationRequest(method, path, body); }
            @Override public Async<String> requestDrain(String path, String body, String proof) { return ReStudioCommunityProviders.current().collaborationDrainRequest(path, body, proof); }
        });
        String grant = UUID.randomUUID().toString();
        return studio.getApi().async().controllerApprovalDeadline(() -> {
            current.get();
            return true;
        }).thenCompose(expires -> {
            var consent = new ControllerApproval.Consent("Allow Regen Background Reads", "Let Regen read this server after Remotely closes.", selected.getName(),
                    "Server Status And Online Players", expires, ControllerApproval.accountService(environment));
            return JvmAsyncBridge.fromFuture(controllerApprovalConsent(consent).thenCompose(approved -> {
                if (!approved) return CompletableFuture.failedFuture(new Async.Cancellation());
                current.get();
                return JvmAsyncBridge.toFuture(cloud.register(new Registration(server, "HOSTED", selected.getName()))).thenCompose(registered -> {
                    current.get();
                    if (!server.equals(registered.id()) || !server.equals(registered.sourceId()) || !account.equals(registered.ownerId()) || !"HOSTED".equals(registered.kind())) {
                        throw new SecurityException("The Owned Reactor Server Changed");
                    }
                    return device.status().thenCompose(status -> {
                        current.get();
                        if (status.kind() != ControllerDeviceAccess.StatusKind.READY) {
                            return pairing.pairRegen(projection, device, current, account, server, grant, expires, ignored -> CompletableFuture.completedFuture(true)).thenAccept(snapshot -> {
                                current.get();
                                if (snapshot.grants().stream().noneMatch(valueGrant -> grant.equals(valueGrant.id()) && server.equals(valueGrant.resourceId())
                                        && "REGEN_BACKGROUND".equals(valueGrant.scope()))) throw new SecurityException("The Approved Regen Grant Is Missing");
                            });
                        }
                        return pairing.grantRegen(device, account, server, grant, expires, ignored -> CompletableFuture.completedFuture(true)).thenAccept(ignored -> current.get());
                    });
                });
            }));
        });
    }

    private static boolean deviceReady(ControllerProjection projection, ControllerBinding binding) {
        var feature = projection.feature(binding.scope().workspaceId(), "device");
        return feature != null && feature.owner() == ControllerOwner.SERVICE && feature.ready() == ControllerReady.READY;
    }

    private Async<Void> approveSshRegen(Instance selected, ReStudio studio, ReStudio.Authority authority, ReStudioEnvironment environment) {
        var manager = (RemotelyManager) Rebase.get();
        var local = manager.controller();
        var remote = manager.existingSshController(selected);
        var access = selected.currentBackend().getFeature(ControllerUiAccess.class).orElseThrow();
        ControllerBinding readerBinding = local.profile().binding();
        ControllerBinding peerBinding = access.binding();
        ControllerProjection readerProjection = local.projection();
        ControllerProjection peerProjection = remote.projection();
        BooleanSupplier current = () -> {
            var session = studio.authority();
            return !closed && ReStudio.getInstance() == studio && studio.getEnvironment() == environment && session != null
                    && authority.userId().equals(session.userId()) && authority.sessionId().equals(session.sessionId())
                    && selected.currentBackend() != null && selected.currentBackend().getFeature(ControllerUiAccess.class).orElse(null) == access
                    && manager.existingSshController(selected) == remote && readerBinding.equals(local.profile().binding()) && peerBinding.equals(access.binding())
                    && peerBinding.equals(peerProjection.workspace(peerBinding.scope().workspaceId()).binding());
        };
        var reader = new ControllerDeviceClient(readerProjection.transport(), () -> readerBinding,
                () -> readerProjection.feature(readerBinding.scope().workspaceId(), "device").revision(), environment);
        var peer = new ControllerDeviceClient(peerProjection.transport(), () -> peerBinding,
                () -> peerProjection.feature(peerBinding.scope().workspaceId(), "device").revision(), environment);
        return JvmAsyncBridge.fromFuture(reader.status().thenCombine(peer.status(), (source, target) -> {
            if (!current.getAsBoolean() || source.kind() != ControllerDeviceAccess.StatusKind.READY || target.kind() != ControllerDeviceAccess.StatusKind.READY) {
                throw new IllegalStateException("Pair Both Controllers Before Approving Background Reads");
            }
            var from = source.snapshot().device();
            var to = target.snapshot().device();
            if (from.deviceId().equals(to.deviceId()) || !from.ownerId().equals(to.ownerId()) || !authority.userId().equals(from.ownerId().toString())) {
                throw new SecurityException("The Paired Controller Owner Changed");
            }
            return JvmAsyncBridge.toFuture(studio.getApi().async().controllerApprovalDeadline(current)).thenCompose(expires -> {
                String grant = UUID.randomUUID().toString();
                JsonObject body = new JsonObject();
                body.addProperty("grantId", grant);
                body.addProperty("reader", from.deviceId().toString());
                body.addProperty("readerRevision", from.revision());
                body.addProperty("peer", to.deviceId().toString());
                body.addProperty("peerRevision", to.revision());
                body.addProperty("resourceId", peerBinding.association().resourceId());
                body.addProperty("sourceId", peerBinding.association().sourceId());
                body.addProperty("serviceId", peerBinding.scope().serviceId());
                body.addProperty("workspaceId", peerBinding.scope().workspaceId());
                body.addProperty("expiresAt", expires.toString());
                var consent = new ControllerApproval.Consent("Allow Regen Background Reads", "Let this controller read the paired SSH server after Remotely closes.",
                        selected.getName(), "Server Status And Online Players", expires, ControllerApproval.accountService(environment));
                return controllerApprovalConsent(consent).thenCompose(approved -> {
                    if (!approved || !current.getAsBoolean()) return CompletableFuture.<Void>failedFuture(new Async.Cancellation());
                    return JvmAsyncBridge.toFuture(studio.getApi().async().communityRequest("POST", "/controller-device/regen-ssh/approve", body.toString(), current))
                            .thenCompose(reply -> {
                                if (!current.getAsBoolean() || !grant.equals(JsonParser.parseString(reply).getAsJsonObject().get("grantId").getAsString())) {
                                    throw new SecurityException("The Approved SSH Grant Changed");
                                }
                                var approval = new ControllerDeviceAccess.SshGrantAdmission(UUID.fromString(grant), from, to, peerBinding.scope().serviceId(),
                                        peerBinding.scope().workspaceId(), peerBinding.association().sourceId(), peerBinding.association().resourceId(), expires.toString(), environment.name());
                                return reader.admitSsh(approval).thenAccept(snapshot -> {
                                    if (!current.getAsBoolean() || snapshot.grants().stream().noneMatch(scope -> grant.equals(scope.id()) && "REGEN_SSH".equals(scope.scope()))) {
                                        throw new SecurityException("The Local Controller Did Not Retain The Approved SSH Grant");
                                    }
                                });
                            });
                });
            });
        }).thenCompose(value -> value));
    }

    private static void consentText(PopupWidget.Builder builder, String text, int width) {
        for (int start = 0; start < text.length();) {
            int end = start;
            int space = -1;
            while (end < text.length()) {
                int next = end + Character.charCount(text.codePointAt(end));
                if (end > start && TextRenderer.tr.getWidth(text.substring(start, next)) > width) break;
                if (Character.isWhitespace(text.codePointAt(end))) space = end;
                end = next;
            }
            if (end < text.length() && space > start) end = space;
            builder.addRow(new PopupWidget.PopupRow.Builder(text.substring(start, end)).build());
            start = end;
            while (start < text.length() && Character.isWhitespace(text.codePointAt(start))) start += Character.charCount(text.codePointAt(start));
        }
    }

    private static String collaborationSource(Instance instance) {
        String canonical = restudioIdentifier(instance);
        if (!canonical.isBlank()) return canonical;
        String id = instance.getInstanceId();
        return id == null || id.isBlank() ? "" : ControllerProducts.instanceSource("remotely", instance.getBackendConfig() != null
                && "SSH".equalsIgnoreCase(instance.getBackendConfig().type) ? ControllerAssociation.Source.SSH : ControllerAssociation.Source.LOCAL, id).id();
    }

    private Async<Server> bindCollaboration(Instance instance, String source) {
        if (isSshInstance(instance)) return Async.failed(new IllegalStateException("Shared SSH Servers Require Their Controller"));
        CollaborationComposition composition = collaboration();
        ServerCollaborationRuntime runtime = composition == null ? null : composition.runtime();
        if (closed || runtime == null) return Async.failed(new IllegalStateException("Collaboration Is Unavailable. Retry To Open Recovery Storage"));
        String account = composition.accountAuthority().get();
        if (account == null || account.isBlank()) return Async.failed(new IllegalStateException("Sign In To Share This Server"));
        ServerBackend backend = instance.currentBackend();
        if (backend == null) return Async.failed(new IllegalStateException("Open This Server Before Sharing It"));
        BackendConfig config = instance.getBackendConfig();
        String path = instance.getPath();
        String stamp = instance.backendStamp();
        Async<Server> binding = Async.pending();
        SharedOwner owner = new SharedOwner(instance, backend, config, path, account, stamp, binding, this::invalidateCollaborationOwners);
        SharedOwner previous;
        synchronized (collaborationOwners) {
            previous = collaborationOwners.get(source);
            if (previous != null && previous.instance() == instance && previous.backend() == backend
                    && previous.config() == config && Objects.equals(previous.path(), path) && previous.account().equals(account)
                    && previous.stamp().equals(stamp)) {
                return previous.binding();
            }
            collaborationOwners.put(source, owner);
        }
        if (previous != null) {
            previous.instance().removeBackendListener(previous.changed());
            runtime.unbind(source);
        }
        instance.addBackendListener(owner.changed());
        try {
            String kind = backend instanceof ReStudioBackend ? "HOSTED" : isLocalInstance(instance) ? "LOCAL"
                    : config != null && "SSH".equalsIgnoreCase(config.type) ? "SSH" : "OTHER";
            Guard guard = (authorization, action, requested) -> {
                if (!runtime.isCurrent(authorization)) throw new SecurityException("Collaboration Authority Changed");
                if (instance.currentBackend() != backend || instance.getBackendConfig() != config
                        || !stamp.equals(instance.backendStamp()) || !Objects.equals(path, instance.getPath())
                        || !account.equals(composition.accountAuthority().get())) {
                    runtime.unbind(source);
                    throw new SecurityException("The Shared Server Connection Changed");
                }
            };
            FileSystemProvider filesystem = backend.getFileSystem();
            RemoteFileSystemProvider files = filesystem == null ? RemoteFileSystemProvider.unavailable() : filesystem.logical();
            if (files == null) files = JvmRemoteFileSystemProvider.from(filesystem);
            FileAccess access = backend instanceof ReStudioBackend hosted
                    ? new HostedCollaborationFiles(hosted.getServerId(), ReStudioCommunityProviders.current()::collaborationRequest)
                    : filesystem == null ? FileAccess.unavailable("Server Files Are Unavailable")
                    : DesktopCollaborationExecution.nativeFiles(backend, path);
            DesktopCollaborationExecution execution = backend instanceof ReStudioBackend hosted
                    ? new DesktopCollaborationExecution(DesktopServerUiCapabilities.desktop(instance), instance, backend, files, access,
                    new HostedCollaborationControls(hosted.getServerId(), ReStudioCommunityProviders.current()::collaborationRequest),
                    DesktopCollaborationExecution.console(instance), guard, Clock.system(), client.getComposition().scheduler())
                    : new DesktopCollaborationExecution(DesktopServerUiCapabilities.desktop(instance), instance, backend, files, access,
                    DesktopCollaborationExecution.console(instance), guard, Clock.system(), client.getComposition().scheduler());
            CollaborationReSyncHost reSync = new CollaborationReSyncHost(() -> client.getFlowManager().resolveReSyncProfile(source, serverView(instance)).thenApply(resolution -> {
                if (resolution == null || !resolution.available() || resolution.profile() == null) {
                    String issue = resolution == null ? null : resolution.issue();
                    if ("ReSyncServerIdMissing".equals(issue) || "ReSyncServerIdInvalid".equals(issue) || "ReSyncLegacyInstallation".equals(issue)) throw new IllegalStateException("Update ReSync On The Host. Its Server Identity Is Unavailable");
                    throw new IllegalStateException("ReSync Is Not Configured On The Host");
                }
                var profile = resolution.profile();
                return new CollaborationReSyncHost.RelayEndpoint(profile.serverId(), profile.wsUrl(), profile.apiKey(), WebSocketOptions.empty());
            }), JvmWebSocketTransport.deferred(32 * 1024 * 1024), client.getComposition().scheduler(), client.getComposition().clock());
            execution.services(new CollaborationServices(new DesktopCollaborationSettings(instance, Rebase.get().getBackupManager(), Rebase.get().getInstanceManager(), client.getComposition().scheduler(), DesktopVersionSettingsAdapters.catalog(), new DesktopServerJvmSettingsProvider(instance)), reSync));
            execution.icons(iconProvider);
            Async<Server> request;
            synchronized (collaborationOwners) {
                if (collaborationOwners.get(source) != owner || instance.currentBackend() != backend || instance.getBackendConfig() != config
                        || !stamp.equals(instance.backendStamp()) || !Objects.equals(path, instance.getPath())) {
                    throw new SecurityException("The Shared Server Connection Changed");
                }
                request = runtime.bind(new Registration(source, kind, instance.getName()), execution);
            }
            binding.onCancel(request::cancel);
            request.whenComplete((server, failure) -> {
                boolean current;
                synchronized (collaborationOwners) { current = collaborationOwners.get(source) == owner; }
                if (!current) binding.cancel();
                else if (failure != null) binding.fail(failure);
                else binding.complete(server);
                if (failure != null) {
                    boolean removed;
                    synchronized (collaborationOwners) { removed = collaborationOwners.remove(source, owner); }
                    if (removed) instance.removeBackendListener(owner.changed());
                }
            });
        } catch (Throwable failure) {
            boolean removed;
            synchronized (collaborationOwners) { removed = collaborationOwners.remove(source, owner); }
            if (removed) instance.removeBackendListener(owner.changed());
            binding.fail(failure);
        }
        return binding;
    }

    private void invalidateCollaborationOwners() {
        CollaborationComposition composition = collaboration();
        ServerCollaborationRuntime runtime = composition == null ? null : composition.runtime();
        if (closed || runtime == null) return;
        Map<String, SharedOwner> invalid = new LinkedHashMap<>();
        synchronized (collaborationOwners) {
            collaborationOwners.forEach((source, owner) -> {
                if (owner.instance().currentBackend() != owner.backend() || owner.instance().getBackendConfig() != owner.config()
                        || !owner.stamp().equals(owner.instance().backendStamp()) || !Objects.equals(owner.path(), owner.instance().getPath())
                        || !owner.account().equals(composition.accountAuthority().get())) invalid.put(source, owner);
            });
            invalid.keySet().forEach(collaborationOwners::remove);
        }
        invalid.forEach((source, owner) -> {
            owner.instance().removeBackendListener(owner.changed());
            runtime.unbind(source);
        });
    }

    @Override
    public String collaborationResourceId(Object target) {
        if (target instanceof ServerDetailsTarget details) target = details.value();
        if (CollaborationComposition.isGuest(target)) return "";
        Instance instance = instance(target);
        if (instance == null && target instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null) return "";
        String source = collaborationSource(instance);
        CollaborationComposition composition = collaboration();
        String resource = composition == null ? "" : composition.resourceId(source);
        return resource.isBlank() ? restudioIdentifier(instance) : resource;
    }

    @Override
    public String collaborationServiceId(Object target) {
        if (closed || CollaborationComposition.isGuest(target)) return "";
        if (target instanceof ServerDetailsTarget details) target = details.value();
        if (CollaborationComposition.isGuest(target)) return "";
        Instance selected = instance(target);
        if (selected == null && target instanceof ServerModels.ClientServerView view) selected = resolve(view);
        if (selected == null || restudioIdentifier(selected).isBlank()) return "";
        ServerModels.ClientServerView server = restudioBridgeViews.get(restudioIdentifier(selected));
        return server == null ? "" : Objects.toString(server.uuid, "");
    }

    @Override
    public CollaborationService collaborationService(Object target) {
        if (target instanceof ServerDetailsTarget details) target = details.value();
        String id = collaborationServiceId(target);
        if (id.isBlank()) return null;
        ReStudio studio = ReStudio.getInstance();
        if (studio.authority() == null) return null;
        ServerModels.ClientServerView server = target instanceof ServerModels.ClientServerView view ? view : restudioBridgeViews.get(restudioIdentifier(instance(target)));
        if (server == null || server.identifier == null || server.identifier.isBlank()) return null;
        try { return studio.reactorSessions().collaboration(server.identifier, id); }
        catch (IllegalStateException unavailable) { return null; }
    }

    @Override
    public ServerModels.ClientServerView serverView(Object value) {
        if (value instanceof CollaborationGuestTarget target) return target.view();
        if (value instanceof ServerModels.ClientServerView server) return server;
        Instance instance = instance(value);
        if (instance == null) return null;
        String identifier = restudioIdentifier(instance);
        if (!identifier.isBlank()) {
            ServerModels.ClientServerView server = restudioBridgeViews.get(identifier);
            if (server != null) return server;
        }
        return desktopServerView(instance);
    }

    @Override
    public ServerScreenHost.ServerIconAccent serverIconAccent(ServerModels.ClientServerView server, boolean isCreate) {
        if (server == null || isCreate) return ServerScreenHost.ServerIconAccent.DEFAULT;
        Instance instance = resolve(server);
        if (instance == null) return ServerScreenHost.super.serverIconAccent(server, false);
        ServerState process = state(instance);
        if (process == ServerState.CRASHED) return ServerIconAccent.DANGER;
        if (process == ServerState.STOPPED) return ServerIconAccent.DEFAULT;
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        NetworkDefinition network = manager == null ? null : manager.getNetworkForInstance(instance.getInstanceId()).orElse(null);
        NetworkMember member = network == null ? null : network.members().stream()
                .filter(candidate -> candidate.instanceId().equals(instance.getInstanceId())).findFirst().orElse(null);
        NetworkRuntimeNodePresence presence = null;
        if (manager != null && network != null && member != null) {
            NetworkRuntimeSnapshot snapshot = manager.getRuntimeSnapshot(network.networkId());
            if (snapshot != null && snapshot.connected()) presence = snapshot.node(member.nodeId()).orElse(null);
        }
        if (presence != null) {
            return switch (presence.status()) {
                case ONLINE -> ServerScreenHost.ServerIconAccent.NICE;
                case DRAINING, MAINTENANCE, OFFLINE -> ServerScreenHost.ServerIconAccent.DEFAULT;
                case REVOKED -> ServerScreenHost.ServerIconAccent.DANGER;
            };
        }
        return switch (process) {
            case RUNNING, STARTING, STOPPING -> ServerScreenHost.ServerIconAccent.NICE;
            default -> ServerScreenHost.ServerIconAccent.DEFAULT;
        };
    }

    @Override
    public Object iconTarget(ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) return server;
        return resolve(server);
    }

    @Override
    public ServerIconProvider iconProvider() {
        return iconProvider;
    }

    @Override
    public String serverOrderKey(ServerModels.ClientServerView server) {
        Instance instance = resolve(server);
        if (instance != null) return instanceOrderKey(instance);
        String identifier = restudioIdentifier(server);
        if (!identifier.isBlank() && restudioBridgeViews.containsKey(identifier)) return "RESTUDIO_" + identifier;
        return ServerScreenHost.super.serverOrderKey(server);
    }

    @Override
    public ServerScreenHost.ServerIdentity identity(Object value) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) {
            instance = resolve(server);
        }
        if (instance == null) return ServerScreenHost.super.identity(value);
        BackendConfig config = instance.getBackendConfig();
        String backend = config == null || config.type == null ? "LOCAL" : config.type;
        return new ServerScreenHost.ServerIdentity(instance.getInstanceId(), instance.getName(), backend,
                instance.getPath(), instance.isServer(), isLocalInstance(instance), instance.getState() == InstanceState.INSTALLING);
    }

    @Override
    public ServerDetailsTarget detailsTarget(Object value) {
        CollaborationGuestTarget guest = guest(value);
        if (guest != null) return guest;
        if (value instanceof ServerDetailsTarget target) return target;
        if (value instanceof Instance instance) return new DesktopServerDetailsTarget(instance);
        if (value instanceof ServerModels.ClientServerView server) {
            Instance instance = resolve(server);
            return instance == null ? new ClientServerDetailsTarget(server) : new DesktopServerDetailsTarget(instance);
        }
        return ServerDetailsTarget.unavailable(value);
    }

    @Override
    public ServerScreenHost.ServerState state(Object value) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) {
            instance = resolve(server);
        }
        if (instance == null) return ServerScreenHost.super.state(value);
        InstanceOperation operation = instance.getOperation();
        if (isSshInstance(instance) && (operation == null || !operation.isActive())) {
            ExecutionStatusFeature execution = executionStatus(instance);
            ExecutionStatus observed = execution == null ? null : execution.latest();
            return observed == null ? ServerScreenHost.ServerState.UNKNOWN : parseState(observed.state());
        }
        return parseState(instance.getState());
    }

    private static ExecutionStatusFeature executionStatus(Instance instance) {
        ServerBackend backend = instance.currentBackend();
        return backend == null ? null : backend.getFeature(ExecutionStatusFeature.class).orElse(null);
    }

    @Override
    public Async<String> connectionInfo(Object value) {
        CollaborationGuestTarget shared = guest(value);
        if (shared != null) return shared.connectionInfo();
        Instance instance = instance(value);
        if (controllerProxy(value, true)) {
            Async<String> address = Async.pending();
            application().execute(() -> {
                try {
                    ControllerProxySettings controller = controllerProxyUi(value);
                    address.complete(controller == null ? "" : controller.forwardedAddress());
                } catch (RuntimeException failure) {
                    address.fail(failure);
                }
            });
            return address.exceptionally(failure -> "").thenCompose(forwarded -> forwarded.isBlank()
                    ? directConnectionInfo(instance) : Async.completed(forwarded));
        }
        if (instance == null) return Async.completed("");
        String forwarded = ReProxyManager.getForwardedAddress(reProxyTarget(value));
        if (forwarded != null && !forwarded.isBlank()) return Async.completed(forwarded);
        return directConnectionInfo(instance);
    }

    private Async<String> directConnectionInfo(Instance instance) {
        if (instance == null || instance.getBackend() == null) return Async.completed("");
        ServerInfoFeature feature = instance.getBackend().getFeature(ServerInfoFeature.class).orElse(null);
        if (feature == null) return Async.completed("");
        return JvmAsyncBridge.fromFuture(feature.getConnectionInfo()).thenApply(info -> info == null ? "" : info.getDisplayString());
    }

    @Override
    public String reProxyAddress(Object value) {
        Instance instance = instance(value);
        return ReProxyManager.getForwardedAddress(reProxyTarget(value));
    }

    @Override
    public boolean localPortOpen(Object value) {
        Instance instance = instance(value);
        if (instance == null || instance.getPort() < 1 || instance.getPort() > 65535) return false;
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", instance.getPort()), 350);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public Async<ServerScreenHost.LocalStatus> localStatus(Object value) {
        Instance target = localStatusTarget(value);
        if (target == null) return Async.completed(null);
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> localStatus(target, LocalServerControllerClient.status(target)), Executors.IO));
    }

    @Override
    public List<Async<ServerScreenHost.LocalStatus>> localStatuses(List<?> targets) {
        List<Instance> owners = targets.stream().map(this::localStatusTarget).toList();
        List<Instance> requested = owners.stream().filter(Objects::nonNull).toList();
        var batch = CompletableFuture.supplyAsync(() -> LocalServerControllerClient.statuses(requested, Executors.IO), Executors.IO);
        List<Async<ServerScreenHost.LocalStatus>> results = new ArrayList<>(owners.size());
        int index = 0;
        for (Instance owner : owners) {
            if (owner == null) {
                results.add(Async.completed(null));
                continue;
            }
            int request = index++;
            results.add(JvmAsyncBridge.fromFuture(batch.thenCompose(statuses -> statuses.get(request)).thenApply(status -> localStatus(owner, status))));
        }
        return results;
    }

    private Instance localStatusTarget(Object value) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) {
            instance = resolve(server);
        }
        return instance != null && isLocalInstance(instance) ? instance : null;
    }

    private static ServerScreenHost.LocalStatus localStatus(Instance target, LocalServerControllerModels.StatusResponse status) {
        if (status == null) return null;
        LocalServerControllerModels.Observation observation = status.observation();
        return new ServerScreenHost.LocalStatus(status.ok, status.knownSession, status.ready, status.state,
                status.desiredState, status.exitCode, status.lastError, status.pid, status.wrapperPid,
                status.serverPid, status.pids, status.startTimeMs, status.lastExitAtMs,
                observation == null ? null : observation.owner(), observation == null ? "" : observation.epoch(),
                observation == null ? 0 : observation.generation(), observation == null ? 0 : observation.revision(),
                () -> status.current(target), action -> status.apply(target, action));
    }

    @Override
    public boolean isStaleLocalStatus(Object value, ServerScreenHost.LocalStatus status) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        return instance != null && status != null && (status.observationOwner() != null && status.observationOwner() != instance
                || isStaleLocalStatus(instance.getOperation(), status));
    }

    static boolean isStaleLocalStatus(InstanceOperation operation, ServerScreenHost.LocalStatus status) {
        if (status == null) return false;
        if (!status.current()) return true;
        if (operation == null || !operation.isActive()) return false;
        if (operation.type() == InstanceOperation.Type.START) {
            String state = status.state().trim().toUpperCase(Locale.ROOT);
            return Math.max(status.startTimeMs(), status.stopTimeMs()) < operation.startedAt()
                    && ("STOPPING".equals(state) || "STOPPED".equals(state) || "CRASHED".equals(state));
        }
        if (operation.type() == InstanceOperation.Type.STOP && "RUNNING".equalsIgnoreCase(status.desiredState())) {
            String state = status.state().trim().toUpperCase(Locale.ROOT);
            return "STARTING".equals(state) || "RUNNING".equals(state) || "STOPPING".equals(state);
        }
        return false;
    }

    @Override
    public void applyLocalStatus(Object value, ServerScreenHost.LocalStatus status, TerminalSession session) {
        if (status != null) status.apply(() -> applyAdmittedLocalStatus(value, status, session));
    }

    private void applyAdmittedLocalStatus(Object value, ServerScreenHost.LocalStatus status, TerminalSession session) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) {
            instance = resolve(server);
        }
        if (instance == null || status == null || !status.controllerAvailable() || !status.knownSession()
                || isStaleLocalStatus(instance, status)) return;
        InstanceOperation operation = instance.getOperation();
        if (operation != null && operation.isActive() && operation.type() == InstanceOperation.Type.INSTALL) return;
        String state = status.state().trim().toUpperCase(Locale.ROOT);
        switch (state) {
            case "STARTING" -> {
                LifecycleManager.requestStart(instance);
                instance.setState(InstanceState.STARTING);
            }
            case "RUNNING" -> {
                instance.setState(status.ready() ? InstanceState.RUNNING : InstanceState.STARTING);
            }
            case "STOPPING" -> {
                if ("RUNNING".equalsIgnoreCase(status.desiredState())) LifecycleManager.requestStart(instance);
                else LifecycleManager.requestStop(instance);
                instance.setState(InstanceState.STOPPING);
            }
            case "STOPPED" -> {
                LifecycleManager.complete(instance, LifecycleManager.activeOperationId(instance), InstanceState.STOPPED);
                QuickServerSyncManager.syncBackAfterStop(instance);
                ReProxyManager.stopQuietly(JvmReProxyConnectorCapability.server(instance), null);
                if (session != null && session.getTerminalWidget() instanceof ServerTerminalLifecycle terminal
                        && session.getTerminalWidget() instanceof TerminalWidget widget && widget.isTerminalReady()) {
                    terminal.stopProcessAsync();
                }
            }
            case "CRASHED" -> {
                String message = status.lastError().isBlank() ? "Server Crashed" : status.lastError();
                LifecycleManager.fail(instance, LifecycleManager.activeOperationId(instance), InstanceState.CRASHED, message);
                ReProxyManager.stopQuietly(JvmReProxyConnectorCapability.server(instance), null);
                if (session != null && session.getTerminalWidget() instanceof ServerTerminalLifecycle terminal
                        && session.getTerminalWidget() instanceof TerminalWidget widget && widget.isTerminalReady()) {
                    terminal.stopProcessAsync();
                }
            }
            default -> {
            }
        }
    }

    @Override
    public boolean isQuickServer(Object value) {
        Instance instance = instance(value);
        return instance != null && "true".equalsIgnoreCase(instance.getSettings().getProperty("quickServer.enabled"));
    }

    @Override
    public ReProxyTarget reProxyTarget(Object value) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null || !instance.isServer() || !isLocalInstance(instance)) return null;
        return new ReProxyTarget(instance.getInstanceId(), instance.getName(), pluginGamePort(instance),
                new Binding("", "LOCAL", instance.getInstanceId(), "", "", "", ""),
                instance.getSettings().getProperty("reproxy.connectionId", ""), instance.getSettings().getProperty("reproxy.bindingId", ""));
    }

    @Override public boolean supportsReProxy(Object value) {
        return reProxyTarget(value) != null || controllerProxy(value, false);
    }

    @Override public boolean managedReProxy(Object value) {
        return controllerProxy(value, true);
    }

    private boolean controllerProxy(Object value, boolean create) {
        if (guest(value) != null) return ServerScreenHost.super.managedReProxy(value);
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        ServerBackend backend = instance == null ? null : create ? instance.getBackend() : instance.currentBackend();
        if (backend == null) return false;
        ControllerUiAccess access = backend.getFeature(ControllerUiAccess.class).orElse(null);
        if (access == null) return false;
        try { return access.owner("proxy") != ControllerOwner.CLIENT; }
        catch (IllegalStateException absent) { return false; }
    }

    @Override
    public NetworkRole networkRole(Object value) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null || !isLocalInstance(instance)) return NetworkRole.NONE;
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        NetworkDefinition network = manager == null ? null : manager.getNetworkForInstance(instance.getInstanceId()).orElse(null);
        return network == null ? NetworkRole.NONE : instance.getInstanceId().equals(network.proxyInstanceId()) ? NetworkRole.PROXY : NetworkRole.MEMBER;
    }

    @Override
    public ServerModels.ClientServerView reProxyNetworkServer(String proxyId) {
        if (proxyId == null || proxyId.isBlank()) return null;
        Instance instance = Rebase.get().getInstanceManager().getInstanceById(proxyId);
        return instance != null && networkRole(instance) == NetworkRole.PROXY && reProxyTarget(instance) != null ? serverView(instance) : null;
    }

    @Override
    public Async<ReProxyTarget> loadReProxyTarget(Object value) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null || reProxyTarget(instance) == null) return Async.completed(null);
        Instance target = instance;
        return loadInstanceProperties(target, false).thenApply(ignored -> reProxyTarget(target));
    }

    @Override
    public Async<Void> saveReProxyConnection(Object value, Connection connection) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null || reProxyTarget(instance) == null) return Async.failed(new IllegalArgumentException("Choose A Private Server"));
        return ReProxyManager.setConnection(JvmReProxyConnectorCapability.server(instance), connection);
    }

    @Override
    public ActionAvailability reProxyCreationAvailability(HostView host) {
        if (host != null) return ActionAvailability.disabled("ReProxy Addresses Require A Local Server");
        return hostedAccount().isBlank() ? ActionAvailability.disabled("Sign In To ReStudio To Create A Server Address")
                : ActionAvailability.enabled();
    }

    @Override
    public String authenticationSession() {
        ReStudio studio = ReStudio.getInstance();
        return studio != null && studio.isAuthenticated() && studio.getSessionId() != null ? studio.getSessionId().toString() : "";
    }

    @Override
    public Async<List<Suffix>> reProxyCreationSuffixes() {
        try {
            ActionAvailability availability = reProxyCreationAvailability(null);
            if (!availability.available()) return Async.failed(new IllegalStateException(availability.reason()));
            BooleanSupplier admitted = reProxyCreationAdmission();
            return ReProxyManager.serverCatalog().thenApply(catalog -> {
                if (!admitted.getAsBoolean()) throw new Async.Cancellation();
                return catalog.suffixes().stream().filter(suffix -> "READY".equalsIgnoreCase(suffix.readiness())
                        && "ACTIVE".equalsIgnoreCase(suffix.state()) && suffix.transports().contains("TCP")
                        && suffix.routingModes().contains("JAVA_HOSTNAME")).toList();
            });
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public boolean pendingReProxyCreation(Object value) {
        Instance instance = reProxyCreationInstance(value);
        return instance != null && isLocalInstance(instance)
                && ReProxyManager.pendingCreation(JvmReProxyConnectorCapability.server(instance));
    }

    @Override
    public Async<Void> prepareReProxyCreation(Object value, AddressSpec address, String requestId) {
        if (address == null) return Async.completed(null);
        try {
            Instance instance = reProxyCreationInstance(value);
            if (instance == null || reProxyTarget(instance) == null) throw new IllegalArgumentException("Choose A Local Server To Create An Address");
            String account = hostedAccount();
            BooleanSupplier admitted = reProxyAddressAdmission(instance, reProxyCreationAdmission());
            var server = JvmReProxyConnectorCapability.server(instance);
            ReProxyManager.CreationIntent intent = ReProxyManager.creationIntent(server);
            if (intent == null) intent = ReProxyManager.CreationIntent.create(account, server, server.port(), address, requestId);
            if (!account.equals(intent.account()) || !requestId.equals(intent.requestId()) || !address.equals(intent.address())) {
                throw new IllegalStateException("Resume The Saved Server Address Before Choosing Another Address");
            }
            return ReProxyManager.prepareCreation(server, intent, admitted);
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Void> resumeReProxyCreation(Object value) {
        try {
            Instance instance = reProxyCreationInstance(value);
            if (instance == null || reProxyTarget(instance) == null) return Async.completed(null);
            var server = JvmReProxyConnectorCapability.server(instance);
            ReProxyManager.CreationIntent intent = ReProxyManager.creationIntent(server);
            if (intent == null) return Async.completed(null);
            if (!hostedAccount().equals(intent.account())) throw new IllegalStateException("Sign In To The Account That Created This Server Address");
            return ReProxyManager.prepareCreation(server, intent, reProxyAddressAdmission(instance, reProxyCreationAdmission()));
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
    }

    private BooleanSupplier reProxyCreationAdmission() {
        ReStudio studio = ReStudio.getInstance();
        if (studio == null || !studio.isAuthenticated() || studio.getUserId() == null || studio.getSessionId() == null) {
            throw new IllegalStateException("Sign In To ReStudio To Create A Server Address");
        }
        PluginOwner owner = pluginOwner(studio);
        long generation = reProxyAuthGeneration.get();
        return () -> reProxyAuthGeneration.get() == generation && ReStudio.getInstance() == studio
                && studio.isAuthenticated() && owner.equals(pluginOwner(studio));
    }

    private Instance reProxyCreationInstance(Object value) {
        Instance instance = instance(value);
        return instance == null && value instanceof ServerModels.ClientServerView server ? resolve(server) : instance;
    }

    private static BooleanSupplier reProxyInstanceAdmission(Instance instance, BooleanSupplier admitted) {
        String id = instance.getInstanceId();
        String path = instance.getPath();
        BackendConfig backend = instance.getBackendConfig();
        return () -> admitted.getAsBoolean() && InstanceManager.getInstance().getInstanceById(id) == instance
                && Objects.equals(path, instance.getPath()) && instance.getBackendConfig() == backend && isLocalInstance(instance);
    }

    private BooleanSupplier reProxyAddressAdmission(Instance instance, BooleanSupplier admitted) {
        BooleanSupplier current = reProxyInstanceAdmission(instance, admitted);
        String networkId = instance.getNetworkId();
        String nodeId = instance.getNetworkNodeId();
        long revision = instance.getNetworkRevision();
        int port = pluginGamePort(instance);
        return () -> current.getAsBoolean() && Objects.equals(networkId, instance.getNetworkId())
                && Objects.equals(nodeId, instance.getNetworkNodeId()) && revision == instance.getNetworkRevision()
                && port == pluginGamePort(instance);
    }

    @Override
    public BooleanSupplier networkCreationAdmission(NetworkCreationPlan plan) {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        String issue = localNetworkIssue(manager);
        if (!issue.isBlank()) throw new IllegalStateException(issue);
        BooleanSupplier address = plan.reProxyAddress() == null ? () -> true : reProxyCreationAdmission();
        return () -> !closed && manager == DesktopNetworkAccess.manager(client) && manager.getLoadError().isBlank() && address.getAsBoolean();
    }

    @Override
    public boolean isReProxyForwarded(Object value) {
        ControllerProxySettings controller = controllerProxyUi(value);
        if (controller != null) return controller.forwarded();
        return ReProxyManager.isForwarded(reProxyTarget(value));
    }

    @Override
    public ControllerProxySettings.Status reProxyStatus(Object value) {
        ControllerProxySettings controller = controllerProxyUi(value);
        if (controller != null) return controller.status();
        ReProxyManager.Status status = ReProxyManager.serverStatus(reProxyTarget(value));
        boolean forwarded = status != null && status.ready();
        return new ControllerProxySettings.Status(status != null && status.enabled(), forwarded, forwarded ? status.address() : "");
    }

    @Override
    public AutoCloseable observeReProxy(Object value, Runnable changed) {
        ControllerProxySettings controller = controllerProxyUi(value);
        if (controller != null) return controller.observe(changed);
        ReProxyTarget target = reProxyTarget(value);
        return target == null ? () -> { } : ReProxyManager.watchServer(target, ignored -> changed.run());
    }

    @Override
    public void refreshReProxy(Object value, Runnable onComplete) {
        ControllerProxySettings controller = controllerProxyUi(value);
        if (controller != null) { controller.refresh().whenComplete((ignored, failure) -> application().execute(() -> { if (onComplete != null) onComplete.run(); })); return; }
        if (reProxyTarget(value) == null) {
            if (onComplete != null) onComplete.run();
            return;
        }
        ReProxyManager.serverSummary().whenComplete((summary, error) -> application().execute(() -> {
            if (onComplete != null) onComplete.run();
        }));
    }

    @Override
    public void startReProxy(Object value, Runnable onComplete) {
        ControllerProxySettings controller = controllerProxyUi(value);
        if (controller != null) { changeControllerProxy(value, controller, true, onComplete); return; }
        ReProxyTarget target = reProxyTarget(value);
        if (target == null) {
            try { unavailable(Action.NETWORK_LIFECYCLE); }
            finally { if (onComplete != null) onComplete.run(); }
            return;
        }
        loadReProxyTarget(value).thenCompose(ReProxyManager::startServer).whenComplete((ignored, error) -> application().execute(() -> {
            if (error != null) application().notify("ReProxy Connection Failed", ReProxyManager.failureMessage(error), ReSyncNotificationLevel.ERROR, error);
            if (onComplete != null) onComplete.run();
            if (ReProxyManager.missingConnection(error)) openServerReProxySettings(ScreenManager.getInstance().getCurrentScreen(), value);
        }));
    }

    @Override
    public void stopReProxy(Object value, Runnable onComplete) {
        ControllerProxySettings controller = controllerProxyUi(value);
        if (controller != null) { changeControllerProxy(value, controller, false, onComplete); return; }
        ReProxyTarget target = reProxyTarget(value);
        if (target == null) {
            try { unavailable(Action.NETWORK_LIFECYCLE); }
            finally { if (onComplete != null) onComplete.run(); }
            return;
        }
        ReProxyManager.stopServer(target).whenComplete((ignored, error) -> application().execute(() -> {
            if (error != null) application().notify("ReProxy Disconnect Failed", ReProxyManager.failureMessage(error), ReSyncNotificationLevel.ERROR, error);
            if (onComplete != null) onComplete.run();
        }));
    }

    private void changeControllerProxy(Object value, ControllerProxySettings controller, boolean enabled, Runnable onComplete) {
        boolean shared = guest(value) != null;
        controller.change(enabled).whenComplete((ignored, failure) -> application().execute(() -> {
            if (failure != null && !shared && !(failure instanceof Async.Cancellation)) {
                application().notify(enabled ? "ReProxy Connection Failed" : "ReProxy Disconnect Failed", ReProxyManager.failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
            }
            if (onComplete != null) onComplete.run();
        }));
    }

    @Override
    public void setState(Object value, ServerScreenHost.ServerState state) {
        if (CollaborationComposition.isGuest(value)) {
            CollaborationGuestTarget guest = guest(value);
            if (guest != null && state != null) guest.setState(state);
            return;
        }
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) {
            instance = resolve(server);
        }
        if (instance != null && state != null) {
            try {
                instance.setState(InstanceState.valueOf(state.name()));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    @Override
    public void addStateListener(Object value, Consumer<ServerScreenHost.ServerState> listener) {
        Instance instance = instance(value);
        if (instance == null || listener == null) return;
        Consumer<InstanceState> bridge = state -> listener.accept(isSshInstance(instance) ? state(instance) : parseState(state));
        Map<Consumer<ServerScreenHost.ServerState>, Consumer<InstanceState>> listeners = stateListeners.computeIfAbsent(instance,
                ignored -> new IdentityHashMap<>());
        Consumer<InstanceState> previous = listeners.put(listener, bridge);
        if (previous != null) instance.removeStateListener(previous);
        instance.addStateListener(bridge);
        if (isSshInstance(instance) && !executionWatches.containsKey(instance)) {
            ExecutionWatch watch = new ExecutionWatch(instance);
            executionWatches.put(instance, watch);
            instance.addBackendListener(watch.changed);
            watch.bind();
        }
    }

    @Override
    public void removeStateListener(Object value, Consumer<ServerScreenHost.ServerState> listener) {
        Instance instance = instance(value);
        if (instance == null || listener == null) return;
        Map<Consumer<ServerScreenHost.ServerState>, Consumer<InstanceState>> listeners = stateListeners.get(instance);
        if (listeners == null) return;
        Consumer<InstanceState> bridge = listeners.remove(listener);
        if (bridge != null) instance.removeStateListener(bridge);
        if (listeners.isEmpty()) {
            stateListeners.remove(instance);
            ExecutionWatch watch = executionWatches.remove(instance);
            if (watch != null) watch.close();
        }
    }

    @Override
    public AutoCloseable observeState(Object target, Consumer<ServerScreenHost.ServerState> listener) {
        Instance instance = instance(target);
        if (instance == null && target instanceof ServerModels.ClientServerView server) instance = resolve(server);
        return ServerScreenHost.super.observeState(instance == null ? target : instance, listener);
    }

    private final class ExecutionWatch {
        private final Instance instance;
        private final Runnable changed = () -> application().execute(this::bind);
        private ExecutionStatusFeature source;
        private AutoCloseable subscription;
        private ExecutionStatus observed;

        private ExecutionWatch(Instance instance) { this.instance = instance; }

        private void bind() {
            if (closed || executionWatches.get(instance) != this) return;
            ExecutionStatusFeature next = executionStatus(instance);
            if (source == next) return;
            if (subscription != null) closeOwnerObservation(subscription);
            source = next;
            observed = null;
            subscription = next == null ? null : next.observe(status -> application().execute(() -> publish(next, status)),
                    failure -> application().execute(() -> publish(next, null)));
            if (next == null || next.latest() == null) publish(next, null);
        }

        private void publish(ExecutionStatusFeature owner, ExecutionStatus status) {
            if (closed || executionWatches.get(instance) != this || source != owner || executionStatus(instance) != owner) return;
            if (status != null) {
                if (!status.equals(owner.latest())) return;
                ExecutionStatus previous = observed;
                observed = status;
                if (LifecycleManager.isStartPending(instance) && status.state() == InstanceState.STOPPED
                        && (previous == null || previous.state() == InstanceState.STOPPED)) return;
                InstanceState before = instance.getState();
                instance.setState(status.state());
                if (before != instance.getState()) return;
            }
            var listeners = stateListeners.get(instance);
            if (listeners != null) {
                ServerScreenHost.ServerState state = state(instance);
                List.copyOf(listeners.keySet()).forEach(listener -> listener.accept(state));
            }
        }

        private void close() {
            instance.removeBackendListener(changed);
            if (subscription != null) closeOwnerObservation(subscription);
            subscription = null;
            source = null;
        }
    }

    @Override
    public void onServerTabSelected(Object value) {
        Instance instance = instance(value);
        if (instance == null || !instance.isServer()) return;
        Instance.Binding binding = instance.catalogBinding();
        String stamp = binding == null ? null : binding.generation();
        PlayerManagerController.getOrCreateAsync(instance, DesktopServerUiCapabilities.desktop(), stamp, () -> instance.catalogBinding() == binding)
                .thenAccept(PlayerManagerController::reloadProviders);
    }

    @Override
    public Async<Void> startServer(RemotelyServerApi api, Object value) {
        Instance instance = instance(value);
        return instance == null ? ServerScreenHost.super.startServer(api, value) : DesktopServerUiCapabilities.desktop().setPower(instance, "start");
    }

    @Override
    public Async<Void> stopServer(RemotelyServerApi api, Object value) {
        Instance instance = instance(value);
        return instance == null ? ServerScreenHost.super.stopServer(api, value) : DesktopServerUiCapabilities.desktop().setPower(instance, "stop");
    }

    @Override
    public Async<Void> killServer(RemotelyServerApi api, Object value) {
        Instance instance = instance(value);
        if (instance != null && isLocalInstance(instance)) {
            String operationId = LifecycleManager.activeOperationId(instance);
            if (LifecycleManager.isActiveOperation(instance, operationId, InstanceOperation.Type.STOP)) {
                return JvmAsyncBridge.fromFuture(CompletableFuture.runAsync(() -> {
                    try { LocalServerControllerClient.kill(instance, operationId); }
                    catch (IOException failure) { throw new CompletionException(failure); }
                }, Executors.IO));
            }
        }
        return instance == null ? ServerScreenHost.super.killServer(api, value) : DesktopServerUiCapabilities.desktop().setPower(instance, "kill");
    }

    @Override
    public Async<ServerScreenHost.ServerMetrics> metrics(RemotelyServerApi api, Object value) {
        Instance instance = instance(value);
        if (instance == null) {
            ServerModels.ClientServerView server = serverView(value);
            if (server == null || guest(value) != null) return ServerScreenHost.super.metrics(api, value);
            Async<List<RemotelyServerApi.Player>> players = capabilities(server).players(server).exceptionally(ignored -> List.of());
            return ServerScreenHost.super.metrics(api, server).thenCompose(metrics -> players.thenApply(values ->
                    new ServerScreenHost.ServerMetrics(metrics.uptimeMs(), metrics.cpuPercent(), metrics.memoryBytes(),
                            normalizeMemoryLimit(server, metrics.memoryLimitBytes()), onlinePlayers(values),
                            configuredMaxPlayers(null, server))));
        }
        ServerModels.ClientServerView server = desktopServerView(instance);
        Async<List<RemotelyServerApi.Player>> players = capabilities(server).players(server).exceptionally(ignored -> List.of());
        return resourceUsage(instance).thenCompose(usage -> players.thenApply(values -> {
            int maxPlayers = configuredMaxPlayers(instance, server);
            int playerCount = onlinePlayers(values);
            if (usage == null) return new ServerScreenHost.ServerMetrics(0, 0, 0, 0, playerCount, maxPlayers);
            return new ServerScreenHost.ServerMetrics(usage.uptimeMs(), usage.cpuPercent(), usage.memoryBytes(),
                    usage.memoryLimitBytes(), playerCount, maxPlayers);
        }));
    }

    private static int onlinePlayers(List<RemotelyServerApi.Player> players) {
        return players == null ? 0 : (int) players.stream().filter(Objects::nonNull).filter(RemotelyServerApi.Player::online).count();
    }

    private static long normalizeMemoryLimit(ServerModels.ClientServerView server, long value) {
        if (server == null || server.limits == null || server.limits.memory == null || value != server.limits.memory.longValue()) return value;
        return server.limits.memory.longValue() * 1024L * 1024L;
    }

    private static Async<ResourceUsage> resourceUsage(Instance instance) {
        if (instance == null || instance.getBackend() == null) {
            return Async.failed(new UnsupportedOperationException("Server Statistics Are Unavailable"));
        }
        return instance.getBackend().getFeature(ResourceUsageFeature.class)
                .map(feature -> JvmAsyncBridge.fromFuture(feature.getResources()))
                .orElseGet(() -> Async.failed(new UnsupportedOperationException("Server Statistics Are Unavailable")));
    }

    private static int configuredMaxPlayers(Instance instance, ServerModels.ClientServerView server) {
        String[] keys = {"maxPlayers", "max_players", "server.max-players", "max-player-count"};
        if (server != null && server.environment != null) {
            for (String key : keys) {
                int value = parsePositiveInt(server.environment.get(key));
                if (value > 0) return value;
            }
        }
        if (instance != null && instance.getServerProperties() != null) {
            int value = parsePositiveInt(instance.getServerProperties().getProperty("max-players"));
            if (value > 0) return value;
        }
        return 0;
    }

    private static int parsePositiveInt(String value) {
        try {
            return value == null ? 0 : Math.max(0, Integer.parseInt(value.trim()));
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    @Override
    public String requestStart(Object value) {
        return requestStart(instance(value));
    }

    @Override
    public String requestStop(Object value) {
        return requestStop(instance(value));
    }

    @Override
    public String activeOperationId(Object value) {
        return activeOperationId(instance(value));
    }

    @Override
    public void completeOperation(Object value, String operationId, Object state) {
        completeOperation(instance(value), operationId, state);
    }

    @Override
    public void restoreRunning(Object value, String operationId, String reason) {
        restoreRunning(instance(value), operationId, reason);
    }

    @Override
    public void failOperation(Object value, String operationId, Object state, String reason) {
        failOperation(instance(value), operationId, state, reason);
    }

    @Override
    public void beginStart(Object value) {
        beginStart(instance(value));
    }

    @Override
    public void markReady(Object value, String operationId) {
        markReady(instance(value), operationId);
    }

    @Override
    public boolean isStopPending(Object value) {
        return isStopPending(instance(value));
    }

    @Override
    public Async<Void> loadInstanceProperties(Object value, boolean remote) {
        return loadInstanceProperties(instance(value), remote);
    }

    @Override
    public Async<Void> loadInstanceProperties(Object source, Object draft, boolean remote) {
        Instance owner = instance(source);
        Instance target = instance(draft);
        if (owner == null || target == null) return Async.failed(new IllegalStateException("Server Configuration Is Unavailable"));
        Properties properties = target.getServerProperties();
        Properties before = new Properties();
        before.putAll(properties);
        return JvmAsyncBridge.fromFuture(CompletableFuture.completedFuture(owner)
                .thenComposeAsync(Instance::loadRemoteServerProperties, Executors.IO)).thenRun(() -> {
            Properties loaded = new Properties();
            loaded.putAll(owner.getServerProperties());
            Set<String> keys = new HashSet<>(before.stringPropertyNames());
            keys.addAll(loaded.stringPropertyNames());
            synchronized (properties) {
                for (String key : keys) {
                    if (!Objects.equals(properties.getProperty(key), before.getProperty(key))) continue;
                    String value = loaded.getProperty(key);
                    if (value != null) properties.setProperty(key, value);
                    else properties.remove(key);
                }
            }
        });
    }

    @Override
    public Async<Void> reloadInstanceSettings(Object value, boolean remote) {
        return reloadInstanceSettings(instance(value), remote);
    }

    @Override
    public Async<Void> reloadInstanceSettings(Object source, Object draft, boolean remote) {
        Instance target = instance(draft);
        return target == null ? Async.completed(null) : projectJvmSettings(target, Async.completed(null));
    }

    @Override
    public Async<List<String>> listInstanceFiles(Object value) {
        return listInstanceFiles(instance(value));
    }

    @Override
    public Async<Void> loadInstanceModpack(Object value) {
        return loadInstanceModpack(instance(value));
    }

    @Override
    public Async<Void> loadInstanceModpack(Object source, Object draft) {
        Instance owner = instance(source);
        Instance target = instance(draft);
        return owner == null || target == null ? Async.completed(null) : loadInstanceModpack(owner, target);
    }

    @Override
    public Async<Object> createLocalInstance(Object template, String location) {
        return createLocalInstance(template, location, defaultCreationFiles(template), null);
    }

    @Override
    public Async<Object> createLocalInstance(Object template, String location, Map<String, String> files, Consumer<InstallationProgress> progress) {
        Instance value = instance(template);
        if (value == null || !value.isServer()) return Async.failed(new IllegalArgumentException("Server Configuration Is Unavailable"));
        if (!(Rebase.get() instanceof RemotelyManager manager)) return Async.failed(new IllegalStateException("The Local Controller Is Unavailable"));
        try {
            Path root = (location == null || location.isBlank() ? manager.getInstancesDir() : Path.of(location)).toAbsolutePath().normalize();
            ContentModels.ServerCreation creation = serverCreation(value, files, root.toString());
            return JvmAsyncBridge.fromFuture(manager.readyLocalProfile()).thenCompose(ignored ->
                    manager.contentPacks().createServer(creation, progress == null ? null :
                            (message, percent) -> progress.accept(new InstallationProgress(message, percent)))).thenApply(result -> (Object) result);
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Void> readyCreatedServer(Object target) {
        Instance instance = instance(target);
        if (isSshInstance(instance)) return readySshServer(instance).thenApply(ignored -> null);
        if (instance == null || !isLocalInstance(instance)) return Async.failed(new IllegalStateException("The Registered Local Server Is Unavailable"));
        return localTerminal(instance).thenApply(ignored -> null);
    }

    public Async<ServerBackend> readySshServer(Instance instance) {
        try {
            if (closed || !isSshInstance(instance)) throw new IllegalStateException("The Saved SSH Server Is Unavailable");
            BackendConfig config = instance.getBackendConfig();
            RemoteHost host = config.credentials == null ? null : findHostById(Rebase.get().getInstanceManager(), config.credentials.get("hostId"));
            if (host == null || !registeredTerminal(instance, host)) throw new IllegalStateException("The Saved SSH Host Is Unavailable");
            ServerBackend attached = connectedSshBackend(instance);
            if (attached != null) return Async.completed(attached);
            Instance.Binding binding = instance.catalogBinding();
            if (binding == null) throw new IllegalStateException("The Saved SSH Server Has No Committed Identity");
            Instance.Metadata original = binding.metadata();
            return readySshController(host, null).thenCompose(controller ->
                    JvmAsyncBridge.fromFuture(controller.enrollServer(instance, Instant.now().plusSeconds(300)))).thenApply(ignored -> {
                ServerBackend backend = connectedSshBackend(instance);
                Instance.Binding current = instance.catalogBinding();
                if (closed || backend == null || current == null || !original.id().equals(current.metadata().id())
                        || !Objects.equals(original.path(), current.metadata().path()) || !registeredTerminal(instance, host)) {
                    throw new IllegalStateException("The Selected SSH Server Changed During Connection");
                }
                return backend;
            });
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    public static ServerBackend connectedSshBackend(Instance instance) {
        ServerBackend backend = instance.currentBackend();
        if (backend == null) return null;
        return backend.getFeature(ControllerUiAccess.class)
                .filter(access -> access.transport() instanceof SshControllerConnection peer && peer.current())
                .map(ignored -> backend).orElse(null);
    }

    @Override
    public Async<Object> createRemoteInstance(Object template, ServerScreenHost.HostView host) {
        return createRemoteInstance(template, host, defaultCreationFiles(template), null);
    }

    @Override
    public Async<Object> createRemoteInstance(Object template, ServerScreenHost.HostView host, Map<String, String> files, Consumer<InstallationProgress> progress) {
        Instance value = instance(template);
        RemoteHost remote = findHost(host);
        if (value == null || !value.isServer() || remote == null) return Async.failed(new IllegalArgumentException("Remote Server Details Are Unavailable"));
        if (remote.isPanelHost()) return Async.failed(new UnsupportedOperationException("Server Panels Do Not Allow Server Creation"));
        try {
            ContentModels.ServerCreation creation = serverCreation(value, files, "");
            return readySshController(remote, progress).thenCompose(controller ->
                    JvmAsyncBridge.fromFuture(controller.createServer(creation, progress == null ? null :
                            (message, percent) -> progress.accept(new InstallationProgress(message, percent))))).thenApply(result -> (Object) result);
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    private Map<String, String> defaultCreationFiles(Object template) {
        return ServerCreationFiles.controllerFiles(configurationTarget(template), ServerSettingsDataController.unavailable(), null, null);
    }

    private static ContentModels.ServerCreation serverCreation(Instance instance, Map<String, String> files, String location) {
        Map<String, String> profile = new LinkedHashMap<>();
        Properties properties = instance.toProperties();
        properties.stringPropertyNames().forEach(key -> profile.put(key, properties.getProperty(key)));
        profile.remove("path");
        profile.keySet().removeIf(key -> key.startsWith("backend."));
        return new ContentModels.ServerCreation(profile, files, location);
    }

    @Override
    public Async<Void> saveInstanceConfiguration(Object value, ServerSettingsDataController settingsController) {
        return saveInstanceConfiguration(instance(value), settingsController);
    }

    @Override
    public Async<Void> applyInstanceEdit(Object original, Object template, String newName,
                                         boolean repairStartScript, boolean reinstallSoftware,
                                         Notification notification, ServerSettingsDataController settingsController) {
        return applyInstanceEdit(instance(original), instance(template), newName, repairStartScript, reinstallSoftware,
                notification, settingsController);
    }

    @Override
    public Async<Void> refreshRemoteInstance(ServerScreenHost.HostView host) {
        return refreshRemoteInstance(findHost(host));
    }

    @Override
    public ServerScreenHost.HostView resolveRemoteHost(Object value, ServerScreenHost.HostView context) {
        RemoteHost resolved = resolveRemoteHost(instance(value), findHost(context));
        return resolved == null ? null : toHostView(resolved);
    }

    @Override
    public Async<Void> writeInstanceFile(Object value, String path, String content) {
        return writeInstanceFile(instance(value), path, content);
    }

    @Override
    public Async<ServerScreenHost.ImportResult> importDroppedFiles(Object target, List<?> files) {
        return importDroppedFiles(instance(target), files);
    }

    @Override
    public Object twinLocal(Object remote) {
        return twinLocal(instance(remote));
    }

    @Override
    public Object developmentSource(Object candidate) {
        if (CollaborationComposition.isGuest(candidate)) {
            CollaborationGuestTarget guest = guest(candidate);
            CollaborationComposition composition = collaboration();
            ServerModels.ClientServerView view = guest == null ? serverView(candidate) : guest.view();
            if (composition == null || view == null) return null;
            Object owner = composition.cursorTarget(view.identifier);
            return owner == null ? composition.views().stream().filter(listed -> Objects.equals(listed.identifier, view.identifier)).findFirst().orElse(null) : owner;
        }
        return developmentSource(candidate instanceof ServerModels.ClientServerView server ? resolve(server) : instance(candidate));
    }

    @Override
    public Async<Void> renameInstance(Object value, String name) {
        if (CollaborationComposition.isGuest(value)) return ServerScreenHost.super.renameInstance(value, name);
        return renameInstance(instance(value), name);
    }

    @Override
    public Async<Void> renameRemoteServer(Object value, String name) {
        return renameRemoteServer(instance(value), name);
    }

    @Override
    public void openFileExplorer(Screen current, Object value) {
        if (CollaborationComposition.isGuest(value)) {
            if (collaboration() != null) collaboration().openFiles(current, value, application());
            return;
        }
        openFileExplorer(current, instance(value));
    }

    @Override
    public void openServerConfiguration(Screen current, Object value) {
        CollaborationGuestTarget guest = guest(value);
        if (guest != null) { CollaborationSettings.open(current, client, this, guest); return; }
        openServerConfiguration(current, instance(value));
    }

    @Override
    public void openModpackBrowser(Screen current, ServerScreenHost.HostView host, boolean reStudioContext) {
        RemoteHost remoteHost = findHost(host);
        if (host != null && remoteHost == null && !reStudioContext) {
            unavailable(Action.MODPACK_SERVER);
            return;
        }
        openModpackBrowser(current, remoteHost, reStudioContext);
    }

    @Override
    public PackInstalls.Source<Instance> packInstallSource(ServerScreenHost.HostView host) {
        if (closed || impersonating() || !(Rebase.get() instanceof RemotelyManager manager)) return null;
        if (host == null) return manager.contentPacks().installDrafts();
        if (host.panel() || !host.connected() || !"SSH".equalsIgnoreCase(host.type())) return null;
        RemoteHost remote = findHost(host);
        if (remote == null) return null;
        DesktopSshController selected = manager.connectedSshController(remote);
        return selected == null ? null : selected.installDrafts();
    }

    @Override
    public ApplicationHost application() {
        return client.getHost();
    }

    @Override
    public boolean reviewLocalControllerRecovery() {
        if (closed || impersonating() || !(Rebase.get() instanceof RemotelyManager manager)) return false;
        manager.controller().reviewRecovery();
        return true;
    }

    @Override
    public List<RecoveryServer> desktopRecovery(HostView host, ControllerProjection projection, ControllerWorkspace[] workspaces) {
        if (host == null || closed || impersonating() || !(Rebase.get() instanceof RemotelyManager manager)) return List.of();
        RemoteHost remote = findHost(host);
        DesktopSshController connected = remote == null ? null : manager.boundSshController(remote.hostId);
        return connected == null ? List.of() : connected.desktopRecovery(projection, workspaces);
    }

    @Override
    public Async<ControllerProjection> recoveryProjection(HostView host) {
        try {
            if (closed || impersonating() || !(Rebase.get() instanceof RemotelyManager manager)) {
                return Async.failed(new IllegalStateException("Controller Recovery Is Unavailable In This Session"));
            }
            if (host == null) return Async.completed(manager.controller().projection());
            RemoteHost remote = findHost(host);
            if (remote == null || !"SSH".equalsIgnoreCase(remote.getType())) return Async.failed(new IllegalStateException("The SSH Host Is Unavailable"));
            DesktopSshController connected = manager.connectedSshController(remote);
            if (connected != null) return Async.completed(connected.projection());
            return connectSshHost(remote).thenCompose(ignored -> {
                if (closed || impersonating() || findHost(host) != remote) {
                    return Async.failed(new IllegalStateException("The SSH Host Is Unavailable"));
                }
                DesktopSshController selected = manager.sshController(remote, progress -> { });
                return JvmAsyncBridge.fromFuture(selected.recoveryProjection(Instant.now().plusSeconds(300)))
                        .exceptionallyCompose(failure -> Async.failed(failure instanceof ControllerAbsent || failure instanceof ProfileRequired
                                ? new IOException("Choose Connect Controller In The SSH Host Settings To Finish Setup", failure) : failure))
                        .thenApply(projection -> {
                            if (closed || impersonating() || findHost(host) != remote) {
                                throw new IllegalStateException("The SSH Controller Connection Changed");
                            }
                            return projection;
                        });
            });
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public ServerConfigurationTarget configurationTarget(Object value) {
        CollaborationGuestTarget guest = guest(value);
        if (guest != null) return guest.configuration();
        Instance resolved = instance(value);
        return resolved == null ? ServerConfigurationTarget.unavailable(value) : new DesktopServerConfigurationTarget(resolved);
    }

    @Override
    public Collection<String> settingsSoftwareTokens(Object target) {
        return DesktopServerSettingsPackMatcher.softwareTokens(instance(target));
    }

    @Override
    public ServerConfigurationTarget copyConfigurationTarget(Object value, String name) {
        if (!(value instanceof Instance instance)) return ServerConfigurationTarget.unavailable(value);
        Instance copy = new Instance(instance, name == null ? instance.getName() : name);
        BackendConfig backend = instance.getBackendConfig();
        if (backend != null) {
            copy.setBackendConfig(new BackendConfig(backend.type,
                new LinkedHashMap<>(backend.credentials == null ? Map.of() : backend.credentials)));
        }
        return new DesktopServerConfigurationTarget(copy);
    }

    @Override
    public ServerConfigurationTarget createConfigurationTarget() {
        Instance instance = new Instance("New Server", client.getHost().getGameVersion(), "");
        instance.setServer(true);
        return new DesktopServerConfigurationTarget(instance);
    }

    @Override
    public void applyTargetPreset(ServerConfigurationTarget target, Object preset) {
        ServerScreenHost.super.applyTargetPreset(target, preset instanceof String value ? creationPreset(value) : preset);
    }

    @Override
    public ServerScreenHost.HostView hostView(Object value) {
        if (value instanceof ServerScreenHost.HostView host) return host;
        return value instanceof RemoteHost host ? toHostView(host) : null;
    }

    @Override
    public void configureTargetDefaults(ServerConfigurationTarget target) {
        if (!(target instanceof DesktopServerConfigurationTarget desktop)) return;
        Instance instance = (Instance) desktop.raw();
        instance.setLocalLifecyclePersistent(true);
        instance.setLocalRestartOnCrash(true);
    }

    @Override
    public void configureRemoteTarget(ServerConfigurationTarget target, ServerScreenHost.HostView view, ServerConfigurationTarget source) {
        if (!(target instanceof DesktopServerConfigurationTarget desktop)) return;
        RemoteHost host = findHost(view);
        if (host == null) return;
        Instance instance = (Instance) desktop.raw();
        if (host.isPanelHost() && source instanceof DesktopServerConfigurationTarget sourceTarget
                && PteroBackend.isPanelType(sourceTarget.backendType())) {
            BackendConfig sourceBackend = ((Instance) sourceTarget.raw()).getBackendConfig();
            instance.setBackendConfig(sourceBackend == null ? null : new BackendConfig(sourceBackend.type,
                    new LinkedHashMap<>(sourceBackend.credentials == null ? Map.of() : sourceBackend.credentials)));
            return;
        }
        Map<String, String> credentials = new LinkedHashMap<>();
        credentials.put("host", host.getIp());
        credentials.put("hostId", host.hostId);
        if (host.isPanelHost()) {
            credentials.put("apiUrl", "CRAFTY".equalsIgnoreCase(host.getType()) ? CraftyClient.normalizeUrl(host.getIp()) : PteroBackend.normalizePanelUrl(host.getIp()));
            instance.setBackendConfig(new BackendConfig(host.getType().toUpperCase(Locale.ROOT), credentials));
            return;
        }
        credentials.put("port", String.valueOf(host.getPort()));
        credentials.put("user", host.getUser());
        credentials.put("password", host.getPassword());
        credentials.put("authMode", host.getAuthMode());
        if (host.getKeyPath() != null && !host.getKeyPath().isBlank()) credentials.put("keyPath", host.getKeyPath());
        if (host.getInstanceRegistryPath() != null && !host.getInstanceRegistryPath().isBlank()) credentials.put("registryPath", host.getInstanceRegistryPath());
        if (host.getKeyPassphrase() != null && !host.getKeyPassphrase().isBlank()) credentials.put("keyPassphrase", host.getKeyPassphrase());
        instance.setBackendConfig(new BackendConfig("SSH", credentials));
    }

    @Override
    public Async<ExternalOpenResult> openExternal(String url) {
        return ExternalOpenResult.open(() -> ScreenManager.getInstance().hostActions().openBrowserAsync(url));
    }

    @Override
    public ServerScreenHost.ConfigurationUi createConfigurationUi(Screen owner,
                                                                   ServerScreenHost.ConfigurationState state,
                                                                   ServerSettingsDataController settingsController,
                                                                   Map<String, String> remoteVariables,
                                                                   List<String> extraFiles,
                                                                   Runnable reloadDataDrivenSettings,
                                                                   BooleanSupplier allowServerSoftwareChange) {
        ContentResourceUi content = state.editMode() ? controllerResourceUi(state.original()) : null;
        ConfigurationUi ui = DesktopServerConfigurationUi.create(owner, state, settingsController, remoteVariables, extraFiles,
                reloadDataDrivenSettings, allowServerSoftwareChange, defaultInstanceLocation(), content == null ? null : content.modpacks(content::unlockPack));
        Instance original = instance(state.original());
        Instance draft = instance(state.draft());
        ControllerUiAccess access = original == null ? null : jvmSettingsAccess(original);
        if (access != null && draft != null) {
            ControllerSettingsClient settings = new ControllerSettingsClient(access.transport(), access::binding, () -> access.revision("settings"));
            Async<Snapshot> baseline = Async.supply(() -> access.ready("settings")).thenCompose(ready -> ready).thenCompose(ignored -> settings.snapshot());
            JvmSettingsEdit previous = jvmSettingsEdits.put(draft, new JvmSettingsEdit(access, settings, baseline,
                    new AtomicInteger(JvmProcessorCount.value(draft.getJvmArgs()))));
            if (previous != null) previous.settings().close();
        }
        if (access == null || draft == null) return appendProxySettings(owner, state, ui, ui.cleanup());
        Runnable cleanup = () -> {
            JvmSettingsEdit edit = jvmSettingsEdits.remove(draft);
            if (edit != null) edit.settings().close();
            ui.cleanup().run();
        };
        return appendProxySettings(owner, state, ui, cleanup);
    }

    private ConfigurationUi appendProxySettings(Screen owner, ConfigurationState state, ConfigurationUi ui, Runnable cleanup) {
        ControllerProxySettings controlled = state.editMode() ? controllerProxyUi(state.original()) : null;
        if (controlled != null) {
            controlled.owner(() -> owner instanceof ServerConfigurationScreen configuration ? configuration.settingsOwner() : owner);
            Map<String, Supplier<List<Setting>>> settings = new LinkedHashMap<>(ui.settings());
            settings.put("ReProxy", controlled::settings);
            return new ConfigurationUi(settings, () -> { controlled.pause(); cleanup.run(); }, ui.title(), ui.planName(), ui.subdomain(),
                    ui.customPlan(), ui.localLocation(), ui.poolResources(), ui.startupLoaded(), ui.reProxyAddress());
        }
        ReProxyTarget target = state.editMode() ? reProxyTarget(state.original()) : null;
        if (target == null) return cleanup == ui.cleanup() ? ui : new ConfigurationUi(ui.settings(), cleanup, ui.title(), ui.planName(), ui.subdomain(), ui.customPlan(),
                ui.localLocation(), ui.poolResources(), ui.startupLoaded(), ui.reProxyAddress());
        ReProxyServerSettingsController proxy = new ReProxyServerSettingsController(this, state.original(), target);
        proxy.owner(() -> owner instanceof ServerConfigurationScreen configuration ? configuration.settingsOwner() : owner);
        Map<String, Supplier<List<Setting>>> settings = new LinkedHashMap<>(ui.settings());
        settings.put("ReProxy", proxy::getSettings);
        return new ConfigurationUi(settings, () -> { proxy.cleanup(); cleanup.run(); }, ui.title(), ui.planName(), ui.subdomain(),
                ui.customPlan(), ui.localLocation(), ui.poolResources(), ui.startupLoaded(), ui.reProxyAddress());
    }

    @Override
    public ServerSettingsFeature providerSettings(Object value) {
        Instance instance = instance(value);
        return instance == null || instance.getBackend() == null ? null : instance.getBackend().getFeature(ServerSettingsFeature.class).orElse(null);
    }

    @Override
    public ServerSettingsFeature.Access configurationAccess(Object value) {
        CollaborationGuestTarget guest = guest(value);
        if (guest != null) return guest.configurationAccess();
        Instance instance = instance(value);
        if (instance == null) return ServerSettingsFeature.Access.NONE;
        ServerBackend current = instance.currentBackend();
        if (current != null) return current.configurationAccess();
        BackendConfig config = instance.getBackendConfig();
        if (config == null || config.type == null || config.type.isBlank()) return ServerSettingsFeature.Access.NONE;
        return switch (config.type.trim().toUpperCase(Locale.ROOT)) {
            case "LOCAL", "SSH", "RESTUDIO" -> ServerSettingsFeature.Access.FILES;
            case "CALAGOPUS", "CRAFTY" -> ServerSettingsFeature.Access.PROVIDER;
            case "PTERO", "PTERODACTYL", "PANEL" -> ServerSettingsFeature.Access.NONE;
            default -> {
                ServerBackend backend = instance.getBackend();
                yield backend == null ? ServerSettingsFeature.Access.NONE : backend.configurationAccess();
            }
        };
    }

    @Override
    public ServerUiCapabilityProvider capabilities(ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) {
            CollaborationGuestTarget guest = guest(server);
            return guest == null ? ServerUiCapabilityProvider.unavailable() : guest.capabilities();
        }
        Instance instance = resolve(server);
        return instance == null ? DesktopServerUiCapabilities.desktop() : DesktopServerUiCapabilities.desktop(instance);
    }

    @Override
    public ServerUiCapabilityProvider.Availability lifecycleAvailability(Object value) {
        if (CollaborationComposition.isGuest(value)) {
            CollaborationGuestTarget guest = guest(value);
            return guest == null ? ServerUiCapabilityProvider.Availability.missing("The Shared Session Has Ended")
                    : guest.capabilities().availability(guest.view(), "server.lifecycle");
        }
        Instance resolved = instance(value);
        if (resolved == null && value instanceof ServerModels.ClientServerView server) resolved = resolve(server);
        if (resolved == null || resolved.getBackend() == null || resolved.getBackend().getExecution() == null) {
            return ServerUiCapabilityProvider.Availability.missing("Server Lifecycle Is Unavailable");
        }
        CapabilityDescriptor capability = resolved.getBackend().getExecution().capabilities().get(CapabilityIds.EXECUTION);
        return capability != null && !capability.available() ? ServerUiCapabilityProvider.Availability.missing(capability.detail())
                : ServerUiCapabilityProvider.Availability.supported();
    }

    @Override
    public ServerDevelopmentProvider developmentProvider() {
        return new DesktopServerDevelopmentProvider();
    }

    @Override
    public boolean supportsDevelopment(Object value) {
        Instance instance = instance(value);
        return instance != null && instance.getBackendConfig() != null && instance.getBackendConfig().type != null
                && !"LOCAL".equalsIgnoreCase(instance.getBackendConfig().type);
    }

    @Override
    public String developmentConfigPath() {
        return DesktopRemotelyPaths.appDir().resolve("data").toString();
    }

    @Override
    public boolean authenticated() {
        ReStudio studio = ReStudio.getInstance();
        return studio != null && studio.isAuthenticated();
    }

    @Override
    public ServerScreenHost.AccountIdentity accountIdentity() {
        ReStudio studio = ReStudio.getInstance();
        if (studio == null) {
            return new ServerScreenHost.AccountIdentity(false, "", "Sign In", "steve.png");
        }
        String subjectId = firstNonBlank(studio.getUserId(), studio.getUsername(), studio.getEmail());
        String displayName = firstNonBlank(studio.getDisplayName(), studio.getUsername(), studio.getEmail());
        if (studio.isAuthenticated() && !displayName.isBlank()) {
            return new ServerScreenHost.AccountIdentity(true, subjectId, displayName, "steve.png");
        }
        String sessionLabel = switch (studio.getSessionState()) {
            case RESTORING -> "Restoring Session";
            case REFRESHING -> "Refreshing Session";
            case CONNECTION_LOST -> "Reconnecting";
            case REAUTH_REQUIRED -> "Sign In Required";
            default -> "";
        };
        if (!sessionLabel.isBlank()) {
            return new ServerScreenHost.AccountIdentity(studio.isAuthenticated(), subjectId, sessionLabel, "steve.png");
        }
        return new ServerScreenHost.AccountIdentity(studio.isAuthenticated(), subjectId,
                studio.isAuthenticated() ? "Account" : "Sign In", "steve.png");
    }

    @Override
    public ReStudioAdminClient adminClient() {
        return new ReStudioAdminClient(ReStudio.getInstance().getApi().async()::communityRequest);
    }

    @Override
    public boolean impersonating() {
        return ReStudio.getInstance().isImpersonating();
    }

    @Override
    public Async<Void> applyImpersonation(ReStudioAdminClient.Impersonation session) {
        try {
            ReStudio.getInstance().impersonate(session);
            return Async.completed(null);
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    @Override
    public Async<Void> endImpersonation() {
        ReStudio studio = ReStudio.getInstance();
        return adminClient().stop().handle((ignored, failure) -> {
            studio.stopImpersonating();
            if (failure != null) throw new IllegalStateException("Returned To Your Account. The Support Session Will Expire Automatically", failure);
            return null;
        });
    }

    @Override
    public Async<Identifier> accountAvatar() {
        ReStudio studio = ReStudio.getInstance();
        if (studio == null || !studio.isAuthenticated()) {
            return Async.completed(null);
        }
        return JvmAsyncBridge.fromFuture(studio.loadAvatarId()).exceptionally(ignored -> null);
    }

    @Override
    public InstanceRefresh instanceRefresh() {
        return instanceRefresh;
    }

    @Override
    public void prepareInstances() {
    }

    @Override
    public void reloadInstances() {
        InstanceManager instances;
        try {
            instances = Rebase.get().getInstanceManager();
        } catch (RuntimeException exception) {
            return;
        }
        Map<String, SSHManager> activeSessions = new LinkedHashMap<>();
        try {
            for (RemoteHost host : instances.getRemoteHosts()) {
                if (host == null || host.isPanelHost()) continue;
                SSHManager manager = host.getExistingSshManager();
                if (manager != null && manager.isConnected()) activeSessions.put(host.hostId, manager);
            }
            instances.loadInstances();
            instanceRefresh.reloaded();
            for (RemoteHost host : instances.getRemoteHosts()) {
                if (host == null || host.isPanelHost()) continue;
                SSHManager manager = activeSessions.get(host.hostId);
                if (manager == null) continue;
                RemoteHost previous = manager.getRemoteHost();
                if (previous == host) {
                    activeSessions.remove(host.hostId);
                } else if (previous != null && Objects.equals(host.getIp(), previous.getIp()) && Objects.equals(host.getUser(), previous.getUser()) && host.getPort() == previous.getPort()) {
                    manager.updateHostReference(host);
                    host.setSshManager(manager);
                    activeSessions.remove(host.hostId);
                } else {
                    try {
                        manager.shutdown();
                    } catch (Exception ignored) {
                    }
                    activeSessions.remove(host.hostId);
                }
            }
            for (SSHManager manager : activeSessions.values()) {
                try {
                    manager.shutdown();
                } catch (Exception ignored) {
                }
            }
        } catch (RuntimeException ignored) {
        }
    }

    public String requestStart(Instance instance) {
        return instance == null ? "" : isLocalInstance(instance) ? LocalServerControllerClient.requestStart(instance) : LifecycleManager.requestStart(instance);
    }

    public String requestStop(Instance instance) {
        return instance == null ? "" : isLocalInstance(instance) ? LocalServerControllerClient.requestStop(instance) : LifecycleManager.requestStop(instance);
    }

    public String activeOperationId(Instance instance) {
        if (instance == null) return "";
        String operationId = LifecycleManager.activeOperationId(instance);
        return operationId == null ? "" : operationId;
    }

    public void completeOperation(Instance instance, String operationId, Object state) {
        if (instance != null && state instanceof InstanceState value) LifecycleManager.complete(instance, operationId, value);
    }

    public void restoreRunning(Instance instance, String operationId, String reason) {
        if (instance != null) LifecycleManager.restoreRunning(instance, operationId, reason);
    }

    public void failOperation(Instance instance, String operationId, Object state, String reason) {
        if (instance != null && state instanceof InstanceState value) LifecycleManager.fail(instance, operationId, value, reason);
    }

    public void beginStart(Instance instance) {
        if (instance != null) LifecycleManager.beginStart(instance);
    }

    public void markReady(Instance instance, String operationId) {
        if (instance != null) LifecycleManager.markReady(instance, operationId);
    }

    public boolean isStopPending(Instance instance) {
        return instance != null && LifecycleManager.isStopPending(instance);
    }

    public Async<Void> loadInstanceProperties(Instance instance, boolean remote) {
        if (instance == null) {
            return Async.completed(null);
        }
        if (remote) {
            return JvmAsyncBridge.fromFuture(instance.loadRemoteServerProperties());
        }
        return JvmAsyncBridge.fromFuture(CompletableFuture.runAsync(instance::loadServerProperties));
    }

    public Async<Void> reloadInstanceSettings(Instance instance, boolean remote) {
        if (instance == null) return Async.completed(null);
        Async<Void> base = remote ? JvmAsyncBridge.fromFuture(CompletableFuture.completedFuture(instance)
                .thenComposeAsync(Instance::reloadSettingsFromBackend, Executors.IO)) : Async.completed(null);
        return projectJvmSettings(instance, base);
    }

    private Async<Void> projectJvmSettings(Instance instance, Async<Void> base) {
        JvmSettingsEdit edit = jvmSettingsEdits.get(instance);
        int initial = JvmProcessorCount.value(instance.getJvmArgs());
        if (edit == null || initial != edit.projectedCount().get()) return base;
        return base.thenCompose(ignored -> {
            int loaded = JvmProcessorCount.value(instance.getJvmArgs());
            edit.projectedCount().set(loaded);
            return edit.baseline().thenAccept(snapshot -> {
                String current = instance.getJvmArgs();
                if (JvmProcessorCount.value(current) != loaded) return;
                int count = JvmProcessorCount.value(snapshot.values().settings().get("jvmArgs"));
                if (loaded != count) instance.setJvmArgs(JvmProcessorCount.withValue(current, count));
                edit.projectedCount().set(count);
            });
        });
    }

    public Async<List<String>> listInstanceFiles(Instance instance) {
        if (instance == null || instance.getPath() == null || instance.getPath().isBlank()) {
            return Async.completed(List.of());
        }
        return JvmAsyncBridge.fromFuture(CompletableFuture.completedFuture(instance)
                .thenComposeAsync(owner -> RebaseApiFactory.get(owner).listDirectory(Path.of(owner.getPath())), Executors.IO)
                .thenApply(entries -> {
                    List<String> result = new ArrayList<>();
                    if (entries != null) {
                        entries.forEach(entry -> result.add(entry == null ? "" : entry.toString()));
                    }
                    return result;
                })
                .exceptionally(ignored -> List.of()));
    }

    public Async<Void> loadInstanceModpack(Instance instance) {
        return instance == null ? Async.completed(null) : loadInstanceModpack(instance, instance);
    }

    private Async<Void> loadInstanceModpack(Instance owner, Instance draft) {
        BackendConfig backendConfig = owner.getBackendConfig();
        if (backendConfig == null || "LOCAL".equalsIgnoreCase(backendConfig.type)) {
            return Async.completed(null);
        }
        return JvmAsyncBridge.fromFuture(CompletableFuture.completedFuture(owner).thenComposeAsync(instance -> {
            ServerBackend backend = instance.getBackend();
            ModpackManagementFeature feature = backend == null ? null : backend.getFeature(ModpackManagementFeature.class).orElse(null);
            if (feature == null) return CompletableFuture.completedFuture(null);
            String stamp = instance.backendStamp();
            return feature.getInstalledModpackInfo().thenAccept(info -> info.ifPresent(modpack -> {
                if (instance.currentBackend() != backend || !stamp.equals(instance.backendStamp())) return;
                draft.setModpackProvider(modpack.provider());
                draft.setModpackProjectId(modpack.projectId());
                draft.setModpackVersionId(modpack.versionId());
                draft.setModpackVersionNumber(modpack.versionNumber());
            }));
        }, Executors.IO));
    }

    @Override
    public String defaultInstanceLocation() {
        return Rebase.get().getInstancesDir().toString();
    }

    @Override
    public ServerSettingsDataController createServerSettingsController(Object instance, ServerSettingsSnapshot snapshot) {
        if (!(instance instanceof Instance value)) {
            return ServerSettingsDataController.unavailable();
        }
        var catalogs = client.getComposition().serverSettingsCatalogService();
        var token = client.getFlowManager() == null ? null
            : client.getFlowManager().currentServerConnectionToken(value.getInstanceId());
        var view = catalogs == null ? null : catalogs.open(value.getInstanceId(), token == null ? 0L : token.generation(),
            value.getVersionId());
        if (value.getPath() == null || value.getPath().isBlank()) {
            return DesktopServerSettingsDataController.forInstallation(value, snapshot, view);
        }
        if (configurationAccess(value) == ServerSettingsFeature.Access.PROVIDER) {
            return DesktopServerSettingsDataController.forProvider(value, snapshot, RebaseApiFactory.get(value), view);
        }
        return new ServerSettingsController(value, snapshot, RebaseApiFactory.get(value), view);
    }

    @Override
    public ServerSettingsDataController createServerSettingsController(Object source, Object draft, ServerSettingsSnapshot snapshot) {
        if (!(source instanceof Instance owner) || !(draft instanceof Instance value)) return ServerSettingsDataController.unavailable();
        var catalogs = client.getComposition().serverSettingsCatalogService();
        var token = client.getFlowManager() == null ? null : client.getFlowManager().currentServerConnectionToken(owner.getInstanceId());
        var view = catalogs == null ? null : catalogs.open(owner.getInstanceId(), token == null ? 0L : token.generation(), value.getVersionId());
        if (owner.getPath() == null || owner.getPath().isBlank()) return DesktopServerSettingsDataController.forInstallation(value, snapshot, view);
        ServerBackend backend = owner.currentBackend();
        boolean provider = backend != null && backend.configurationAccess() == ServerSettingsFeature.Access.PROVIDER;
        return DesktopServerSettingsDataController.forEdit(owner, value, snapshot, view, provider);
    }

    @Override
    public ServerSettingsDataController createNewServerSettingsController(Object instance, ServerSettingsSnapshot snapshot) {
        return createNewServerSettingsController(instance, snapshot, null);
    }

    @Override
    public ServerSettingsDataController createNewServerSettingsController(Object instance, ServerSettingsSnapshot snapshot,
                                                                          ServerSettingsDocumentStore documents) {
        if (!(instance instanceof Instance value)) return ServerSettingsDataController.unavailable();
        var catalogs = client.getComposition().serverSettingsCatalogService();
        var view = catalogs == null ? null : catalogs.open(value.getInstanceId(), 0L, value.getVersionId());
        return DesktopServerSettingsDataController.forNewServer(value, snapshot, view, documents);
    }

    public Async<Void> saveInstanceConfiguration(Instance instance, ServerSettingsDataController settingsController) {
        if (instance == null || settingsController == null) {
            return Async.failed(new IllegalArgumentException("Server Configuration Is Unavailable"));
        }
        return JvmAsyncBridge.fromFuture(instance.saveServerProperties())
                .thenCompose(ignored -> settingsController.save(instance))
                .thenCompose(ignored -> JvmAsyncBridge.fromFuture(instance.save()));
    }

    public Async<Void> applyInstanceEdit(Instance original, Instance template, String newName,
                                         boolean repairStartScript, boolean reinstallSoftware,
                                         Notification notification, ServerSettingsDataController settingsController) {
        if (original == null || template == null || settingsController == null) {
            return Async.failed(new IllegalArgumentException("Server Configuration Is Unavailable"));
        }
        if (!reinstallSoftware && repairStartScript) template.preserveServerSoftwareFrom(original);
        Set<String> retained = new HashSet<>();
        original.getSettings().stringPropertyNames().stream().filter(key -> key.startsWith("reproxy.")).forEach(retained::add);
        template.getSettings().stringPropertyNames().stream().filter(key -> key.startsWith("reproxy.")).forEach(retained::add);
        JvmSettingsEdit edit = jvmSettingsEdits.get(template);
        boolean repair = repairStartScript && (reinstallSoftware || !sameJvmArgumentsExceptProcessorCount(original, template));
        ControllerUiAccess access = jvmSettingsAccess(original);
        if (access == null && isSshInstance(original)) {
            return Async.failed(new IllegalStateException("Reconnect The SSH Controller And Reopen Server Settings"));
        }
        if ((repair || reinstallSoftware) && access != null) {
            if (edit != null && edit.access() != access) return Async.failed(new IllegalStateException("Server Settings Owner Changed. Reopen Settings And Try Again"));
            return updateManagedSettings(original, template, newName, reinstallSoftware, notification, settingsController, retained, access, edit);
        }
        int count = JvmProcessorCount.value(template.getJvmArgs());
        if (edit != null && count != edit.projectedCount().get()) {
            return edit.baseline().thenCompose(snapshot -> {
                String before = snapshot.values().settings().get("jvmArgs");
                boolean processorOnly = !reinstallSoftware && sameExceptProcessorCount(original, template, newName, retained);
                if (count == JvmProcessorCount.value(before)) {
                    edit.projectedCount().set(count);
                    if (processorOnly) return settingsController.save(original);
                    return persistInstanceEdit(original, template, newName, repair, reinstallSoftware, notification, settingsController, retained);
                }
                if (jvmSettingsAccess(original) != edit.access()) return Async.failed(new IllegalStateException("Server Settings Owner Changed. Reopen Settings And Try Again"));
                Async<Void> local = processorOnly ? settingsController.save(original)
                        : persistInstanceEdit(original, template, newName, repair, reinstallSoftware, notification, settingsController, retained);
                return local.thenCompose(ignored -> saveJvmProcessorCount(edit, snapshot, count))
                        .thenCompose(ignored -> advanceJvmSettingsEdit(template, edit, count));
            });
        }
        if (!reinstallSoftware && sameExceptProcessorCount(original, template, newName, retained)) {
            if (edit != null) return settingsController.save(original);
            return persistInstanceEdit(original, template, newName, false, false, notification, settingsController, retained);
        }
        return persistInstanceEdit(original, template, newName, repair, reinstallSoftware, notification, settingsController, retained);
    }

    private record ManagedSettingsTarget(Instance instance, String path, RemoteHost host, TerminalHost hostIdentity,
                                         ControllerProjection projection, ControllerBinding binding) { }

    private Async<Void> updateManagedSettings(Instance original, Instance draft, String name, boolean reinstall, Notification notification,
                                               ServerSettingsDataController documents, Set<String> retained, ControllerUiAccess access, JvmSettingsEdit edit) {
        if (name == null || name.isBlank()) return Async.failed(new IllegalArgumentException("Server Name Is Required"));
        Instance proposed = new Instance(draft, name.trim());
        ControllerSettingsClient settings = edit == null ? managedSettingsClient(access) : edit.settings();
        Async<Void> work = Async.supplyAsync(() -> managedSettingsTarget(original, access)).thenCompose(target -> {
            Async<Snapshot> baseline = edit == null ? access.ready("settings").thenCompose(ignored -> settings.snapshot()) : edit.baseline();
            return baseline.thenCompose(snapshot -> {
                requireManagedSettingsTarget(target, snapshot.binding());
                Values before = snapshot.values();
                Map<String, String> values = new LinkedHashMap<>(before.settings());
                for (String key : ControllerSettingsRules.KEYS) {
                    String requested = proposed.getSettings().getProperty(key);
                    if (!retained.contains(key) && requested != null && !Objects.equals(requested, original.getSettings().getProperty(key))) values.put(key, requested);
                }
                Values after = new Values(proposed.getName(), reinstall ? proposed.getVersionId() : before.version(),
                        reinstall ? proposed.getServerSoftwareType() : before.software(), reinstall ? Objects.toString(proposed.getServerBuildNumber(), "") : before.build(),
                        reinstall ? proposed.getModLoader().name() : before.loader(), reinstall ? Objects.toString(proposed.getModLoaderVersion(), "") : before.loaderVersion(), values);
                return commitManagedSettings(access, settings, snapshot.binding(), new Change(snapshot.revision(), before, after, true, reinstall), notification)
                        .thenCompose(committed -> mirrorManagedSettings(target, access, committed, proposed, retained, documents)
                                .thenCompose(saved -> refreshManagedSettingsStatus(target, access))
                                .exceptionallyCompose(failure -> Async.failed(new IllegalStateException(
                                        "The Controller Updated The Server. Its Saved Details Could Not Be Refreshed.", failure))));
            });
        });
        if (edit == null) return work.whenComplete((ignored, failure) -> settings.close());
        return work.thenCompose(ignored -> advanceJvmSettingsEdit(draft, edit, JvmProcessorCount.value(proposed.getJvmArgs())));
    }

    private static ControllerSettingsClient managedSettingsClient(ControllerUiAccess access) {
        return new ControllerSettingsClient(access.transport(), access::binding, () -> access.revision("settings"));
    }

    private ManagedSettingsTarget managedSettingsTarget(Instance instance, ControllerUiAccess access) {
        if (closed || !(Rebase.get() instanceof RemotelyManager manager)) throw new IllegalStateException("Server Settings Are Unavailable");
        ControllerBinding binding = access.binding();
        boolean ssh = isSshInstance(instance);
        RemoteHost host = ssh ? findHost(instance) : null;
        if (ssh && host == null || !binding.instanceId().equals(instance.getInstanceId())) throw new IllegalStateException("Server Settings Owner Changed");
        ControllerProjection projection = ssh ? manager.existingSshController(instance).projection() : manager.controller().projection();
        ManagedSettingsTarget target = new ManagedSettingsTarget(instance, instance.getPath(), host, host == null ? null : terminalHost(host), projection, binding);
        requireManagedSettingsTarget(target, binding);
        return target;
    }

    private void requireManagedSettingsTarget(ManagedSettingsTarget target, ControllerBinding expected) {
        Instance instance = target.instance();
        ServerBackend backend = instance.getBackend();
        ControllerUiAccess access = backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null);
        if (closed || access == null || access.transport() != target.projection().transport() || !target.binding().sameOwner(expected)
                || !expected.equals(access.binding()) || access.owner("settings") != ControllerOwner.SERVICE
                || !Objects.equals(target.path(), instance.getPath()) || !registeredTerminal(instance, target.host())
                || target.host() != null && !Objects.equals(target.hostIdentity(), terminalHost(target.host()))) {
            throw new IllegalStateException("Server Settings Owner Changed. Reopen Settings And Try Again");
        }
    }

    private Async<ControllerBinding> commitManagedSettings(ControllerUiAccess access, ControllerSettingsClient settings, ControllerBinding expected,
                                                           Change change, Notification notification) {
        return settings.commit(expected, change, access.operations(), access::refresh, receipt -> {
            if (notification != null) application().execute(() ->
                    notification.update().description(receipt.detail()).progress(receipt.progress(), 1000).commit());
        });
    }

    private Async<Void> mirrorManagedSettings(ManagedSettingsTarget target, ControllerUiAccess access, ControllerBinding committed, Instance proposed,
                                               Set<String> retained, ServerSettingsDataController documents) {
        return access.ready("content-v1").thenCompose(ignored -> {
            requireManagedSettingsTarget(target, committed);
            ControllerProjection projection = target.projection();
            if (target.host() == null) return projection.client().local(committed.scope(), projection.clientId());
            RemotelyManager manager = (RemotelyManager) Rebase.get();
            DesktopSshController ssh = manager.existingSshController(target.instance());
            if (ssh.projection() != projection) return Async.failed(new IllegalStateException("The SSH Controller Connection Changed"));
            return ssh.readCommittedServer(committed);
        }).thenCompose(local -> Async.supplyAsync(() -> committedSettings(target, local))).thenCompose(profile -> {
            Instance original = target.instance();
            proposed.setName(profile.getName());
            proposed.setVersionId(profile.getVersionId());
            proposed.applyServerSoftware(profile.getConfiguredServerSoftwareType(), profile.getServerSoftwareCategories(), profile.getServerSoftwareCompatibility());
            proposed.setModLoader(profile.getModLoader());
            proposed.setModLoaderVersion(profile.getModLoaderVersion());
            proposed.setServerBuildNumber(profile.getServerBuildNumber());
            proposed.setServerJarPath(profile.getServerJarPath());
            proposed.setStartupScriptPath(profile.getStartupScriptPath());
            for (String key : ControllerSettingsRules.KEYS) {
                String value = profile.getSettings().get(key);
                if (value != null) proposed.getSettings().setProperty(key, value);
                else proposed.getSettings().remove(key);
            }
            return JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().applyInstanceEdit(original, proposed, profile.getName(),
                    false, false, null, retained, selected -> {
                        if (selected != original) throw new IllegalStateException("The Saved Server Changed During Update");
                        requireManagedSettingsTarget(target, profile.binding());
                        selected.setServerJarPath(profile.getServerJarPath());
                        selected.setStartupScriptPath(profile.getStartupScriptPath());
                        for (String key : ControllerSettingsRules.KEYS) {
                            if (!retained.contains(key) && !profile.getSettings().containsKey(key)) selected.getSettings().remove(key);
                        }
                    }, documents != null)).thenCompose(ignored -> documents == null ? Async.completed(null) : documents.save(original));
        });
    }

    private InstanceProfile committedSettings(ManagedSettingsTarget target, ControllerLocalWorkspace local) {
        ControllerBinding binding = local.workspace().binding();
        requireManagedSettingsTarget(target, binding);
        try {
            boolean rootMatches = target.host() == null ? Path.of(target.path()).toRealPath().equals(Path.of(local.root()))
                    : RemotePath.of(target.path()).equals(RemotePath.of(local.root()));
            if (!rootMatches || !target.projection().clientId().equals(local.clientId())) throw new IllegalStateException("The Committed Server Folder Changed");
            return InstanceProfile.from(binding, local.profile(), local.root(), JvmInstancePaths.INSTANCE);
        } catch (IOException failure) { throw new CompletionException(failure); }
    }

    private Async<Void> refreshManagedSettingsStatus(ManagedSettingsTarget target, ControllerUiAccess access) {
        return access.ready("server-execution").thenCompose(ignored -> {
            ControllerBinding binding = access.binding();
            requireManagedSettingsTarget(target, binding);
            Instance instance = target.instance();
            return JvmAsyncBridge.fromFuture(instance.currentBackend().getExecution().getStatus()).thenAccept(status -> {
                requireManagedSettingsTarget(target, binding);
                InstanceOperation active = instance.getOperation();
                if (active == null || !active.isActive()) instance.setState(status.state());
            });
        });
    }

    private Async<Void> persistInstanceEdit(Instance original, Instance template, String newName, boolean repairStartScript, boolean reinstallSoftware,
                                            Notification notification, ServerSettingsDataController settingsController, Set<String> retained) {
        return JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().applyInstanceEdit(original, template, newName,
                        repairStartScript, reinstallSoftware, notification, retained))
                .thenCompose(ignored -> settingsController.save(original));
    }

    private static ControllerUiAccess jvmSettingsAccess(Instance instance) {
        ServerBackend backend = instance.currentBackend();
        ControllerUiAccess access = backend == null ? null : backend.getFeature(ControllerUiAccess.class).orElse(null);
        return access != null && access.owner("settings") != ControllerOwner.CLIENT ? access : null;
    }

    private static boolean sameExceptProcessorCount(Instance original, Instance template, String newName, Set<String> retained) {
        if (original.hasUnsavedConfiguration() || !Objects.equals(original.getName(), newName == null ? null : newName.trim())
                || !original.getServerProperties().equals(template.getServerProperties())) return false;
        Set<String> keys = new HashSet<>(original.getSettings().stringPropertyNames());
        keys.addAll(template.getSettings().stringPropertyNames());
        keys.removeAll(retained);
        keys.remove("jvmArgs");
        return keys.stream().allMatch(key -> Objects.equals(original.getSettings().getProperty(key), template.getSettings().getProperty(key)))
                && sameJvmArgumentsExceptProcessorCount(original, template);
    }

    private static boolean sameJvmArgumentsExceptProcessorCount(Instance original, Instance template) {
        return JvmProcessorCount.withValue(original.getJvmArgs(), 0).equals(JvmProcessorCount.withValue(template.getJvmArgs(), 0));
    }

    private static Async<Void> saveJvmProcessorCount(JvmSettingsEdit edit, Snapshot snapshot, int count) {
        Values before = snapshot.values();
        Map<String, String> settings = new LinkedHashMap<>(before.settings());
        settings.put("jvmArgs", JvmProcessorCount.withValue(settings.get("jvmArgs"), count));
        Values after = new Values(before.name(), before.version(), before.software(), before.build(), before.loader(), before.loaderVersion(), settings);
        return edit.settings().commit(snapshot.binding(), new Change(snapshot.revision(), before, after, false, false),
                edit.access().operations(), edit.access()::refresh, ignored -> {}).thenApply(ignored -> null);
    }

    private Async<Void> advanceJvmSettingsEdit(Instance draft, JvmSettingsEdit edit, int count) {
        Async<Void> result = Async.pending();
        application().execute(() -> {
            if (jvmSettingsEdits.get(draft) != edit) { result.complete(null); return; }
            edit.settings().invalidate();
            Async<Snapshot> baseline = edit.access().ready("settings").thenCompose(ignored -> edit.settings().snapshot());
            jvmSettingsEdits.put(draft, new JvmSettingsEdit(edit.access(), edit.settings(), baseline, new AtomicInteger(count)));
            baseline.whenComplete((snapshot, failure) -> {
                if (failure == null) result.complete(null);
                else result.fail(failure);
            });
        });
        return result;
    }

    public Async<Void> refreshRemoteInstance(RemoteHost remoteHost) {
        return remoteHost == null ? Async.completed(null)
                : JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().fetchRemoteInstances(remoteHost));
    }

    public RemoteHost resolveRemoteHost(Instance instance, RemoteHost context) {
        return context == null ? findHost(instance) : context;
    }

    @Override
    public Async<ServerModels.CheckoutResponse> createHostedCheckout(String serverName, String planName,
                                                                       Map<String, String> environment,
                                                                       Map<String, String> fileConfigs,
                                                                       String subdomain,
                                                                       ServerModels.CustomPlanRequest customPlan) {
        return JvmAsyncBridge.fromFuture(ReStudio.getInstance().getApi().createCheckoutSessionDetails(serverName, planName, null, environment,
                fileConfigs, null, subdomain, null, customPlan));
    }

    public Async<Void> writeInstanceFile(Instance instance, String path, String content) {
        if (instance == null || instance.getPath() == null || path == null || path.isBlank()) {
            return Async.failed(new IllegalArgumentException("Instance File Is Unavailable"));
        }
        return JvmAsyncBridge.fromFuture(RebaseApiFactory.get(instance).writeFile(Path.of(instance.getPath(), path), content));
    }

    public Async<ServerScreenHost.ImportResult> importDroppedFiles(Instance target, List<?> files) {
        List<Path> paths = files == null ? List.of() : files.stream()
                .filter(Path.class::isInstance)
                .map(Path.class::cast)
                .toList();
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
            InstanceDropImporter.Result result = InstanceDropImporter.importFiles(target, paths);
            return new ServerScreenHost.ImportResult(result.imported(), result.failed(), result.resourcesChanged(), result.worldsChanged());
        }, Executors.IO));
    }

    public Instance twinLocal(Instance remote) {
        if (remote == null) {
            return null;
        }
        try {
            var twin = Rebase.get().getTwinManager().getTwinForSource(remote);
            return twin == null ? null : Rebase.get().getTwinManager().getTwinInstance(twin);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    public Instance developmentSource(Instance candidate) {
        if (candidate == null) {
            return null;
        }
        try {
            var twin = Rebase.get().getTwinManager().getTwins().stream()
                    .filter(item -> Objects.equals(item.twinInstanceId, candidate.getInstanceId()))
                    .findFirst()
                    .orElse(null);
            if (twin == null || twin.sourceInstanceId == null || twin.sourceInstanceId.isBlank()) {
                return candidate;
            }
            Instance source = Rebase.get().getInstanceManager().getInstanceById(twin.sourceInstanceId);
            return source == null ? candidate : source;
        } catch (RuntimeException exception) {
            return candidate;
        }
    }

    public Async<Void> renameInstance(Instance instance, String name) {
        if (instance == null) {
            return Async.failed(new IllegalArgumentException("Instance Is Unavailable"));
        }
        String previousName = instance.getName();
        return JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().renameInstance(instance, name))
                .thenCompose(ignored -> {
                    if (!(instance.getBackend() instanceof ReStudioBackend backend)) return Async.completed(null);
                    return JvmAsyncBridge.fromFuture(ReStudio.getInstance().getApi().renameServer(backend.getServerId(), name));
                })
                .exceptionallyCompose(failure -> JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().renameInstance(instance, previousName))
                        .handle((ignored, rollbackFailure) -> {
                            if (rollbackFailure != null) failure.addSuppressed(rollbackFailure);
                            throw failure instanceof RuntimeException runtime ? runtime : new IllegalStateException(failure);
                        }));
    }

    public Async<Void> renameRemoteServer(Instance instance, String name) {
        return Async.completed(null);
    }

    @Override
    public void closeServerScreen(Screen current, Object parent) {
        client.getHost().openParentScreen(current, parent);
    }

    @Override
    public boolean mergeServerScreen(Screen current, ServerModels.ClientServerView server, boolean openDevelopment) {
        if (CollaborationComposition.isGuest(server)) {
            if (collaboration() != null) collaboration().open(current, server, client);
            return true;
        }
        Instance instance = resolve(server);
        if (instance == null) {
            ReLog.logger(LogTypes.INSTANCE_LIFECYCLE).component(DesktopServerHost.class).operation("Open Server")
                    .with("server", restudioIdentifier(server)).with("host", desktopHostId(server)).warn("Server could not be resolved");
            return false;
        }
        String identifier = restudioIdentifier(server);
        if (!identifier.isBlank() && restudioBridgeViews.containsKey(identifier)) {
            recordRecentRestudioServer(identifier, identifier, server.name);
        }
        if (ServerDetailsScreen.reuse(current, client, instance, openDevelopment)) return true;
        long opening = Profiler.start();
        try { application().setScreen(new ServerDetailsScreen(current, client, instance, openDevelopment)); }
        finally { Profiler.end("remotely.details.open", opening); }
        return true;
    }

    @Override
    public ServerModels.ClientServerView localServer(String instanceId) {
        Instance instance = Rebase.get().getInstanceManager().getInstanceById(instanceId);
        if (instance == null || instance.isHidden() || !instance.isServer()) return null;
        BackendConfig config = instance.getBackendConfig();
        return config == null || config.type == null || config.type.isBlank() || "LOCAL".equalsIgnoreCase(config.type) ? desktopServerView(instance) : null;
    }

    @Override
    public void localTabSelected() {
        if (Rebase.get() instanceof RemotelyManager manager) manager.readyLocalProfile();
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> localServers() {
        try {
            List<Instance> instances = Rebase.get().getInstanceManager().getLocalInstances();
            return Async.completed(instances == null ? List.of() : instances.stream()
                    .filter(Objects::nonNull)
                    .filter(instance -> !instance.isHidden())
                    .map(this::desktopServerView)
                    .toList());
        } catch (RuntimeException exception) {
            return Async.completed(List.of());
        }
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> restudioServers() {
        return restudioServers(false);
    }

    @Override
    public RestudioInventory restudioInventory() {
        return restudioInventory(false);
    }

    @Override
    public RestudioInventory restudioInventory(boolean allUsers) {
        RestudioSnapshot snapshot = currentRestudioSnapshot(allUsers);
        return snapshot == null ? null : snapshot.inventory();
    }

    public List<Instance> restudioInstances() {
        RestudioSnapshot snapshot = currentRestudioSnapshot(false);
        return snapshot == null ? List.of() : snapshot.instances();
    }

    private RestudioSnapshot currentRestudioSnapshot(boolean allUsers) {
        ReStudio studio = ReStudio.getInstance();
        RestudioSnapshot snapshot = restudioScopes.get(allUsers ? 1 : 0).snapshot;
        return !closed && studio != null && studio.isAuthenticated() && snapshot != null && snapshot.current(studio, studio.authority())
                ? snapshot : null;
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> restudioServers(boolean allUsers) {
        RestudioScope scope = restudioScopes.get(allUsers ? 1 : 0);
        RestudioLoad load;
        long requestGeneration;
        synchronized (this) {
            if (closed) return Async.completed(List.of());
            watchRestudioInventory();
            ReStudio studio = ReStudio.getInstance();
            ReStudio.Authority authority = studio == null ? null : studio.authority();
            if (studio == null || !studio.isAuthenticated() || authority == null) return Async.completed(List.of());
            synchronized (restudioLoadLock) {
                if (installed && (studio != restudioInventoryOwner || !restudioAccountKey(studio, authority).equals(restudioAuthorityKey))) {
                    return Async.failed(new Async.Cancellation());
                }
                load = new RestudioLoad(studio, authority, studio.getApi().getBaseUrl(), Async.pending());
                if (!load.current()) return Async.failed(new Async.Cancellation());
                if (scope.load != null && scope.load.current()) return scope.load.subscribe();
                scope.load = load;
                requestGeneration = ++scope.generation;
            }
        }
        loadRestudioServers(scope, load, requestGeneration);
        return load.subscribe();
    }

    private void loadRestudioServers(RestudioScope scope, RestudioLoad load, long requestGeneration) {
        try {
            load.studio().getApi().getServers(scope.allUsers).whenCompleteAsync((servers, failure) ->
                    completeRestudioLoad(scope, load, requestGeneration, servers, failure), Executors.IO);
        } catch (RuntimeException exception) {
            Executors.IO.execute(() -> completeRestudioLoad(scope, load, requestGeneration, null, exception));
        }
    }

    private void completeRestudioLoad(RestudioScope scope, RestudioLoad load, long requestGeneration,
                                     List<ServerModels.ClientServerView> servers, Throwable failure) {
        Map<String, ServerModels.ClientServerView> views = new LinkedHashMap<>();
        if (failure == null && servers != null) {
            for (ServerModels.ClientServerView server : servers) {
                String identifier = restudioIdentifier(server);
                if (identifier.isBlank()) continue;
                server.backendType = "RESTUDIO";
                views.put(identifier, server);
            }
        }
        List<RestudioObservation> observations = new ArrayList<>();
        RestudioSnapshot published = null;
        boolean notify = false;
        long retryGeneration = 0;
        boolean retry = false;
        synchronized (restudioLoadLock) {
            if (scope.load != load || closed || !load.current()) {
                if (scope.load == load) scope.load = null;
                failure = new Async.Cancellation();
            } else if (requestGeneration != scope.generation) {
                retry = true;
                retryGeneration = scope.generation;
            } else {
                try {
                    Throwable reason = failure;
                    while (reason instanceof CompletionException && reason.getCause() != null) reason = reason.getCause();
                    boolean denied = reason instanceof SecurityException || reason instanceof ReStudioApiException response
                            && (response.getStatus() == 401 || response.getStatus() == 403);
                    if (failure == null || denied) {
                        RestudioInventory inventory = new RestudioInventory(requestGeneration, scope.allUsers,
                                failure == null ? List.copyOf(views.values()) : List.of());
                        List<Instance> instances = reconcileRestudioBridge(scope, load, inventory, observations);
                        published = new RestudioSnapshot(load.studio(), load.authority(), load.endpoint(), inventory, instances);
                        scope.snapshot = published;
                    }
                    if (failure == null) scope.admitted = true;
                } catch (RuntimeException exception) {
                    failure = exception;
                    published = null;
                }
                notify = scope.notify;
                scope.notify = false;
                scope.load = null;
            }
        }
        if (retry) {
            loadRestudioServers(scope, load, retryGeneration);
            return;
        }
        if (failure == null) load.result().complete(List.copyOf(views.values()));
        else load.result().fail(failure);
        if (published == null) return;
        RestudioSnapshot snapshot = published;
        if (notify) {
            application().execute(() -> {
                if (closed || !load.current()) return;
                for (Runnable listener : List.copyOf(instanceListeners)) listener.run();
            });
        }
        for (RestudioObservation observation : observations) {
            try {
                load.studio().getApi().getServerResources(observation.identifier()).thenAcceptAsync(stats -> {
                    synchronized (restudioLoadLock) {
                        if (stats == null || closed || !load.current() || scope.generation != requestGeneration || scope.snapshot != snapshot
                                || restudioBridgeInstances.get(observation.identifier()) != observation.instance()
                                || restudioBridgeViews.get(observation.identifier()) != observation.server()
                                || !Objects.equals(observation.operation(), observation.instance().getOperation())) return;
                        applyRestudioObservedState(observation.instance(), stats.currentState,
                                observation.server().isSuspended || stats.isSuspended, observation.server().isInstalling);
                    }
                }, Executors.IO).exceptionally(ignored -> null);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private List<Instance> reconcileRestudioBridge(RestudioScope changed, RestudioLoad load, RestudioInventory inventory,
                                                   List<RestudioObservation> observations) {
        Map<String, ServerModels.ClientServerView> nextViews = new LinkedHashMap<>();
        for (RestudioScope scope : restudioScopes) {
            RestudioSnapshot current = scope.snapshot;
            if (scope == changed || current == null || !current.current(load.studio(), load.authority())) continue;
            for (ServerModels.ClientServerView server : current.inventory().servers()) {
                String identifier = restudioIdentifier(server);
                nextViews.put(identifier, restudioBridgeViews.getOrDefault(identifier, server));
            }
        }
        for (ServerModels.ClientServerView server : inventory.servers()) nextViews.put(restudioIdentifier(server), server);
        for (var iterator = nextViews.entrySet().iterator(); iterator.hasNext();) {
            Map.Entry<String, ServerModels.ClientServerView> entry = iterator.next();
            String identifier = entry.getKey();
            ServerModels.ClientServerView server = entry.getValue();
            Instance resident = restudioBridgeInstances.get(identifier);
            BackendConfig residentConfig = resident == null ? null : resident.getBackendConfig();
            if (restudioBridgeViews.get(identifier) == server && residentConfig != null && residentConfig.credentials != null
                    && sameRestudioTerminalSource(server, restudioTerminalSource(residentConfig.credentials))) continue;
            Map<String, String> credentials = new LinkedHashMap<>();
            credentials.put("identifier", identifier);
            credentials.put("uuid", Objects.toString(server.uuid, ""));
            credentials.put("host", server.sftpIp == null ? "" : server.sftpIp);
            credentials.put("port", String.valueOf(server.sftpPort));
            credentials.put("user", server.sftpUser == null ? "" : server.sftpUser);
            credentials.put("password", "");
            credentials.put("installing", String.valueOf(server.isInstalling));
            credentials.put("suspended", String.valueOf(server.isSuspended));
            Map<String, String> environment = server.environment == null ? Map.of() : server.environment;
            String software = server.software;
            if (software == null || software.isBlank()) software = environment.get("SOFTWARE");
            if (software == null || software.isBlank()) software = server.loader;
            if (software == null || software.isBlank()) software = "VANILLA";
            String version = server.version;
            String minecraft = environment.get("MINECRAFT_VERSION");
            if (minecraft != null && !minecraft.isBlank() && !minecraft.equalsIgnoreCase("latest")) version = minecraft;
            if (version == null || version.isBlank()) version = environment.getOrDefault("VERSION", "unknown");
            if (version == null || version.isBlank()) version = "unknown";
            String name = server.name == null || server.name.isBlank() ? identifier : server.name;
            Instance instance = restudioBridgeInstances.get(identifier);
            if (instance == null) {
                instance = new Instance(name, "unknown", "");
            }
            updateRestudioCredentials(instance, credentials, load);
            if (!instance.observeHostedMetadata(instance.getBackendConfig(), instance.catalogBinding(),
                    new Instance.HostedMetadata(identifier, name, version, software, environment.get("BUILD")))) {
                ServerModels.ClientServerView previous = restudioBridgeViews.get(identifier);
                if (previous == null) iterator.remove();
                else entry.setValue(previous);
                continue;
            }
            applyRestudioObservedState(instance, "", server.isSuspended, server.isInstalling);
            restudioBridgeInstances.put(identifier, instance);
            observations.add(new RestudioObservation(identifier, instance, server, instance.getOperation()));
        }
        if (closed || !load.current()) throw new Async.Cancellation();
        for (Map.Entry<String, Instance> entry : List.copyOf(restudioBridgeInstances.entrySet())) {
            if (nextViews.containsKey(entry.getKey())) continue;
            restudioBridgeInstances.remove(entry.getKey(), entry.getValue());
            retireRestudioInstance(entry.getValue());
            load.studio().retireLiveSession(entry.getKey(), load.authority(), load.endpoint());
        }
        restudioBridgeViews.clear();
        restudioBridgeViews.putAll(nextViews);
        List<Instance> instances = new ArrayList<>();
        for (ServerModels.ClientServerView server : inventory.servers()) {
            String identifier = restudioIdentifier(server);
            Instance instance = restudioBridgeInstances.get(identifier);
            if (instance != null && nextViews.get(identifier) == server) instances.add(instance);
        }
        return List.copyOf(instances);
    }

    @Override
    public List<RemotelyRecentItem> recentRestudioItems() {
        RemotelyConfigStore config = recentConfig();
        return config == null ? List.of() : config.getRecentRestudioItems();
    }

    @Override
    public void recordRecentRestudioItem(RemotelyRecentItem item) {
        RemotelyConfigStore config = recentConfig();
        if (config != null) {
            config.recordRecentRestudioItem(item);
        }
    }

    @Override
    public void removeRecentRestudioItem(RemotelyRecentItem item) {
        RemotelyConfigStore config = recentConfig();
        if (config == null || item == null) {
            return;
        }
        config.setRecentRestudioItems(config.getRecentRestudioItems().stream()
                .filter(existing -> !existing.key().equals(item.key()))
                .toList());
    }

    @Override
    public boolean openRecentRestudioItem(Screen current, RemotelyRecentItem item) {
        if (item == null || item.serverId().isBlank()) {
            return false;
        }
        ServerModels.ClientServerView server = restudioBridgeViews.get(item.serverId());
        if (server == null && !item.path().isBlank()) {
            server = restudioBridgeViews.get(item.path());
        }
        if (server == null) {
            restudioServers().whenComplete((servers, failure) -> application().execute(() -> {
                if (failure != null || servers == null) {
                    recentUnavailable(item);
                    return;
                }
                ServerModels.ClientServerView resolved = servers.stream()
                        .filter(Objects::nonNull)
                        .filter(candidate -> item.serverId().equals(restudioIdentifier(candidate)))
                        .findFirst()
                        .orElse(null);
                if (resolved != null) {
                    openRecentRestudioItem(current, item);
                } else {
                    recentUnavailable(item);
                }
            }));
            return true;
        }
        if (item.kind() == RemotelyRecentItem.Kind.SERVER) {
            recordRecentRestudioItem(item);
            boolean opened = mergeServerScreen(current, server, false);
            if (!opened) removeRecentRestudioItem(item);
            return opened;
        }
        int separator = item.path().indexOf(':');
        if (separator <= 0 || separator >= item.path().length() - 1) {
            removeRecentRestudioItem(item);
            return false;
        }
        Instance instance = resolve(server);
        if (instance == null || client.getFlowManager() == null) {
            removeRecentRestudioItem(item);
            return false;
        }
        recordRecentRestudioItem(item);
        client.openReSyncStudio(current, instance, server);
        String type = item.path().substring(0, separator).toLowerCase(Locale.ROOT);
        String id = item.path().substring(separator + 1);
        client.getFlowManager().openStudioDocument(restudioIdentifier(server), item.path(), screen -> screen.openWorkspaceResource(type, id));
        return true;
    }

    private void recentUnavailable(RemotelyRecentItem item) {
        removeRecentRestudioItem(item);
        application().notify("Recent Item Unavailable", "The Saved ReStudio Item Was Removed", ReSyncNotificationLevel.ERROR);
    }

    @Override
    public void addInstanceChangeListener(Runnable listener) {
        if (!closed && listener != null && instanceListeners.add(listener)) {
            Rebase.get().getInstanceManager().addChangeListener(listener);
        }
    }

    @Override
    public void removeInstanceChangeListener(Runnable listener) {
        if (listener != null && instanceListeners.remove(listener)) {
            Rebase.get().getInstanceManager().removeChangeListener(listener);
        }
    }

    @Override
    public void addNetworkChangeListener(Runnable listener) {
        if (listener == null) return;
        if (client.getApiClient() instanceof ReStudioServerApi api && hostedNetworkListeners.get(listener) != api) {
            ReStudioServerApi previous = hostedNetworkListeners.put(listener, api);
            if (previous != null) previous.removeNetworkChangeListener(listener);
            api.addNetworkChangeListener(listener);
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (manager == null || networkListenerOwners.get(listener) == manager) {
            return;
        }
        DesktopNetworkManager previous = networkListenerOwners.put(listener, manager);
        Consumer<List<NetworkDefinition>> old = networkListeners.remove(listener);
        if (previous != null && old != null) previous.removeListener(old);
        Consumer<List<NetworkDefinition>> callback = ignored -> listener.run();
        networkListeners.put(listener, callback);
        manager.addListener(callback);
    }

    @Override
    public void removeNetworkChangeListener(Runnable listener) {
        ReStudioServerApi api = hostedNetworkListeners.remove(listener);
        if (api != null) api.removeNetworkChangeListener(listener);
        DesktopNetworkManager manager = networkListenerOwners.remove(listener);
        Consumer<List<NetworkDefinition>> callback = networkListeners.remove(listener);
        if (manager != null && callback != null) {
            manager.removeListener(callback);
        }
    }

    @Override
    public void addRuntimeChangeListener(Runnable listener) {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (manager == null || listener == null) {
            return;
        }
        Consumer<NetworkRuntimeSnapshot> callback = ignored -> listener.run();
        runtimeListeners.put(listener, callback);
        manager.addRuntimeListener(callback);
    }

    @Override
    public void removeRuntimeChangeListener(Runnable listener) {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        Consumer<NetworkRuntimeSnapshot> callback = runtimeListeners.remove(listener);
        if (manager != null && callback != null) {
            manager.removeRuntimeListener(callback);
        }
    }

    @Override
    public void addAuthStateListener(Runnable listener) {
        if (listener == null || authStateListeners.containsKey(listener)) {
            return;
        }
        AuthStateListener callback = new AuthStateListener() {
            @Override
            public void onLogin(String email) {
                watchRestudioInventory();
                listener.run();
            }

            @Override
            public void onLogout() {
                watchRestudioInventory();
                listener.run();
            }

            @Override
            public void onSessionExpired() {
                watchRestudioInventory();
                listener.run();
            }

            @Override
            public void onSessionStateChanged(SessionState state) {
                watchRestudioInventory();
                listener.run();
            }
        };
        authStateListeners.put(listener, callback);
        ReStudio studio = ReStudio.getInstance();
        if (studio != null) {
            authStateOwners.put(listener, studio);
            studio.addListener(callback);
        }
    }

    @Override
    public void removeAuthStateListener(Runnable listener) {
        AuthStateListener callback = authStateListeners.remove(listener);
        ReStudio studio = authStateOwners.remove(listener);
        if (callback != null && studio != null) {
            studio.removeListener(callback);
        }
    }

    @Override
    public Async<List<ServerScreenHost.HostView>> remoteHosts() {
        try {
            InstanceManager instances = Rebase.get().getInstanceManager();
            return Async.completed(instances.getRemoteHosts().stream().filter(Objects::nonNull).map(DesktopServerHost::toHostView).toList());
        } catch (RuntimeException exception) {
            return Async.completed(List.of());
        }
    }

    @Override
    public Async<List<ServerModels.ClientServerView>> hostServers(ServerScreenHost.HostView view) {
        RemoteHost remoteHost = findHost(view);
        if (remoteHost == null) {
            return Async.completed(List.of());
        }
        try {
            InstanceManager instances = Rebase.get().getInstanceManager();
            List<Instance> inventory = "SSH".equalsIgnoreCase(remoteHost.getType())
                    ? unambiguousSshServers(instances.getRemoteInstancesById(remoteHost), conflicts -> showSshIdentityConflicts(remoteHost, conflicts))
                    : instances.getRemoteInstances(remoteHost);
            return Async.completed(inventory.stream().filter(Objects::nonNull)
                    .filter(instance -> !instance.isHidden())
                    .map(this::desktopServerView).toList());
        } catch (RuntimeException exception) {
            return Async.completed(List.of());
        }
    }

    static List<Instance> unambiguousSshServers(Map<String, List<Instance>> inventory, Consumer<List<Instance>> onConflict) {
        List<Instance> excluded = new ArrayList<>();
        List<Instance> admitted = new ArrayList<>();
        inventory.forEach((id, matches) -> {
            if (id != null && !id.isBlank() && matches.size() == 1) admitted.add(matches.getFirst());
            else excluded.addAll(matches);
        });
        onConflict.accept(excluded);
        return admitted;
    }

    private void showSshIdentityConflicts(RemoteHost host, List<Instance> conflicts) {
        List<Notification.Item> folders = conflicts.stream().map(instance -> {
            String id = Objects.toString(instance.getInstanceId(), "");
            String problem = id.isBlank() ? "Missing Server ID" : "Shared Server ID · " + id;
            return new Notification.Item(instance.getName(), problem, Objects.toString(instance.getPath(), ""), 0, Notification.Type.WARN, null);
        }).toList();
        application().execute(() -> {
            if (closed) return;
            SshControllerStatus status = folders.isEmpty() ? sshControllers.get(host.hostId) : sshControllerStatus(host);
            if (status != null && status.host == host && status.current()) status.showIdentityConflicts(folders);
        });
    }

    private static String localNetworkIssue(DesktopNetworkManager manager) {
        if (manager == null) return "Network Manager Is Unavailable";
        String error = manager.getLoadError();
        return error.isBlank() ? "" : "Retry Loading Local Networks Before Making Changes. " + error;
    }

    private static NetworkView localNetworkView(NetworkDefinition network) {
        return new NetworkView(network.networkId(), network.name(), network.desiredState().name(), "Managed Network",
                network.members().stream().map(NetworkMember::instanceId).toList(), true, network.proxyInstanceId());
    }

    private static NetworkView hostedNetworkView(NetworkView network) {
        return new NetworkView(HOSTED_NETWORK_PREFIX + network.id(), network.name(), network.status(),
                network.description(), network.members(), network.managed(), network.proxyId());
    }

    @Override
    public Async<NetworkView> networkForServer(Object target) {
        if (guest(target) != null) return Async.completed(null);
        Instance instance = instance(target);
        ServerModels.ClientServerView server = target instanceof ServerModels.ClientServerView view ? view : null;
        String hostedId = isReStudioTarget(server) ? restudioIdentifier(server) : restudioIdentifier(instance);
        if (!hostedId.isBlank()) {
            if (!authenticated() || !(client.getApiClient() instanceof ReStudioServerApi api)) return Async.completed(null);
            return api.hostedNetworkViews().thenApply(views -> views.stream()
                    .filter(view -> !view.id().isBlank() && view.members().contains(hostedId))
                    .findFirst().map(DesktopServerHost::hostedNetworkView).orElse(null));
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (manager == null) return Async.completed(null);
        String id = instance == null ? detailsTarget(target).id() : instance.getInstanceId();
        return Async.completed(manager.getNetworkForInstance(id).map(DesktopServerHost::localNetworkView).orElse(null));
    }

    @Override
    public List<NetworkView> localNetworks() {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (manager == null) return List.of();
        synchronized (networkRefreshLock) {
            List<NetworkDefinition> catalog = manager.getNetworks();
            if (catalog != localCatalog) {
                localViews = catalog.stream().map(DesktopServerHost::localNetworkView).toList();
                localCatalog = catalog;
            }
            String error = manager.getLoadError();
            if (!error.equals(localNetworkError)) {
                localNetworkError = error;
                application().execute(() -> showNetworkLoadError(manager));
            }
            return localViews;
        }
    }

    private void showNetworkLoadError(DesktopNetworkManager manager) {
        if (closed || manager != DesktopNetworkAccess.manager(client)) return;
        if (localNetworkWarning != null) localNetworkWarning.dismiss();
        String error = manager.getLoadError();
        localNetworkWarning = error.isBlank() ? null : new Notification.Builder().message("Local Network Load Failed")
                .description(error).type(Notification.Type.WARN).autoSlideOut(false)
                .action("Retry", () -> retryNetworks(manager)).build();
    }

    private void retryNetworks(DesktopNetworkManager manager) {
        if (closed || retryingNetworks || manager != DesktopNetworkAccess.manager(client)) return;
        retryingNetworks = true;
        Async.supply(() -> manager.retryLoad(List.copyOf(Rebase.get().getInstanceManager().getAllInstances())))
                .thenCompose(retry -> retry).whenComplete((ignored, failure) -> application().execute(() -> {
                    retryingNetworks = false;
                    if (closed || manager != DesktopNetworkAccess.manager(client)) return;
                    showNetworkLoadError(manager);
                    if (failure != null && manager.getLoadError().isBlank()) {
                        Notification.error("Network Recovery Failed", NotificationDetails.describe(failure), failure);
                    }
                }));
    }

    @Override
    public Async<List<NetworkView>> networks() {
        return accountNetworks().thenApply(hosted -> {
            List<NetworkView> local = localNetworks();
            if (hosted.isEmpty()) return local;
            if (local.isEmpty()) return hosted;
            List<NetworkView> merged = new ArrayList<>(local);
            merged.addAll(hosted);
            return List.copyOf(merged);
        });
    }

    @Override
    public Async<List<NetworkView>> accountNetworks() {
        if (!(client.getApiClient() instanceof ReStudioServerApi api) || !authenticated()) {
            clearHostedRefresh();
            return Async.completed(List.of());
        }
        ReStudio studio = ReStudio.getInstance();
        UUID session = studio.getSessionId();
        String account = hostedAccount();
        BooleanSupplier current = () -> !closed && ReStudio.getInstance() == studio && studio.isAuthenticated()
                && client.getApiClient() == api && Objects.equals(session, studio.getSessionId()) && account.equals(hostedAccount());
        HostedRefresh refresh;
        long request;
        synchronized (networkRefreshLock) {
            if (hostedRefresh == null || hostedRefresh.api != api || !Objects.equals(hostedRefresh.session, session) || !hostedRefresh.account.equals(account)) {
                clearHostedRefresh();
                hostedRefresh = new HostedRefresh(api, session, account);
            }
            refresh = hostedRefresh;
            request = ++refresh.requested;
        }
        return api.hostedNetworkViews().handle((hosted, failure) -> {
            if (!current.getAsBoolean()) throw new IllegalStateException("Hosted Network Account Changed");
            List<ServerScreenHost.NetworkView> views;
            synchronized (networkRefreshLock) {
                if (hostedRefresh != refresh || !current.getAsBoolean()) throw new IllegalStateException("Hosted Network Account Changed");
                if (request >= refresh.completed) {
                    refresh.completed = request;
                    if (failure == null) refresh.views = hosted.stream().filter(network -> network != null && !network.id().isBlank())
                            .map(DesktopServerHost::hostedNetworkView).toList();
                }
                views = refresh.views;
            }
            application().execute(() -> {
                synchronized (networkRefreshLock) {
                    if (hostedRefresh != refresh || request != refresh.completed || !current.getAsBoolean()) return;
                    if (failure == null) {
                        if (refresh.warning != null) refresh.warning.dismiss();
                        refresh.warning = null;
                    } else if (refresh.warning == null) {
                        String detail = refresh.views.isEmpty() ? "Local Networks Remain Available. Try Refreshing Again"
                                : "Showing Last Known Networks. Try Refreshing Again";
                        refresh.warning = new Notification.Builder().message("Hosted Networks Unavailable").description(detail)
                                .type(Notification.Type.WARN).cause(failure).autoSlideOut(false).build();
                    }
                }
            });
            return views;
        });
    }

    private void clearHostedRefresh() {
        synchronized (networkRefreshLock) {
            HostedRefresh previous = hostedRefresh;
            hostedRefresh = null;
            if (previous != null && previous.warning != null) {
                Notification warning = previous.warning;
                application().execute(warning::dismiss);
            }
        }
    }

    @Override
    public boolean networkReSyncEnabled(ServerScreenHost.NetworkView view) {
        if (view == null || view.id().isBlank()) return false;
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        NetworkDefinition network = manager == null ? null : manager.getNetwork(view.id()).orElse(null);
        return network != null && (network.runtime().enabled() || network.members().stream().anyMatch(NetworkMember::resyncEnabled));
    }

    @Override
    public ServerScreenHost.NetworkJobView latestNetworkJob(ServerScreenHost.NetworkView network) {
        if (network == null || network.id().isBlank()) {
            return null;
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        NetworkJob job = manager == null ? null : manager.getJobManager().getJobs(network.id()).stream().findFirst().orElse(null);
        return job == null ? null : new ServerScreenHost.NetworkJobView(job.canResume(), job.canRollback(), job.status().name());
    }

    @Override
    public NetworkOverviewProvider networkOverviewProvider() {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(this.client);
        return manager == null ? NetworkOverviewProvider.unavailableProvider() : new DesktopNetworkOverviewProvider(this.client, manager);
    }

    private NetworkOverviewProvider hostedNetworkOverviewProvider() {
        if (!(client.getApiClient() instanceof ReStudioServerApi api)) return NetworkOverviewProvider.unavailableProvider();
        return new ReStudioNetworkOverviewProvider(api, client, this::openHostedNetworkServer);
    }

    private void openHostedNetworkServer(Screen current, String serverId) {
        ReStudio studio = ReStudio.getInstance();
        UUID sessionId = studio == null ? null : studio.getSessionId();
        String userId = studio == null ? "" : studio.getUserId();
        restudioServers().whenComplete((servers, failure) -> application().execute(() -> {
            if (studio == null || !studio.isAuthenticated() || ReStudio.getInstance() != studio
                    || !Objects.equals(sessionId, studio.getSessionId()) || !Objects.equals(userId, studio.getUserId())) return;
            ServerModels.ClientServerView server = failure == null ? restudioBridgeViews.get(serverId) : null;
            if (server == null || !mergeServerScreen(current, server, false)) {
                application().notify("Server Unavailable", "Hosted Server Details Could Not Be Opened", ReSyncNotificationLevel.ERROR, failure);
            }
        }));
    }

    @Override
    public Async<NetworkAdoptionReport> scanNetwork(ServerModels.ClientServerView server, boolean migrate) {
        Instance proxy = resolve(server);
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (proxy == null) return Async.failed(new IllegalArgumentException("Proxy Server Is Unavailable"));
        if (manager == null) return Async.failed(new IllegalStateException("Network Manager Is Unavailable"));
        List<Instance> instances = List.copyOf(Rebase.get().getInstanceManager().getAllInstances());
        return migrate ? manager.scanLegacyMigration(proxy, instances) : manager.scanForAdoption(proxy, instances);
    }

    @Override
    public void openNetworkImport(Screen parent, ServerModels.ClientServerView server, NetworkAdoptionReport report, boolean migrate) {
        Instance proxy = resolve(server);
        if (proxy == null || report == null || !proxy.getInstanceId().equals(report.proxyInstanceId())) {
            throw new IllegalArgumentException("Proxy Server Is No Longer Available");
        }
        application().setScreen(migrate
                ? new NetworkMigrationScreen(parent, client, proxy, report)
                : new NetworkAdoptionScreen(parent, client, proxy, report));
    }

    @Override
    public Async<Void> networkAction(ServerScreenHost.NetworkView view, String action) {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (view != null && view.id().startsWith(HOSTED_NETWORK_PREFIX)
                && (manager == null || manager.getNetwork(view.id()).isEmpty())) {
            return hostedNetworkAction(view.id().substring(HOSTED_NETWORK_PREFIX.length()), action);
        }
        if (view == null || view.id().isBlank()) return Async.failed(new IllegalArgumentException("Network Is Unavailable"));
        String loadIssue = localNetworkIssue(manager);
        if (!loadIssue.isBlank()) return Async.failed(new IllegalStateException(loadIssue));
        NetworkDefinition network = manager.getNetwork(view.id()).orElse(null);
        if (network == null) {
            return Async.failed(new IllegalArgumentException("Network Is Unavailable"));
        }
        List<Instance> instances = Rebase.get().getInstanceManager().getAllInstances();
        String rawAction = action == null ? "" : action.trim();
        String normalized = rawAction.toLowerCase(Locale.ROOT);
        if (Set.of("sync", "reconcile", "resume", "recover", "rollback", "dissolve").contains(normalized)) {
            String issue = DesktopNetworkOverviewProvider.configurationIssue(network, instances);
            if (!issue.isBlank()) return Async.failed(new IllegalStateException(issue));
        }
        return switch (normalized) {
            case "start" -> lifecycle(manager, network, instances, NetworkLifecycleOperation.START);
            case "stop" -> lifecycle(manager, network, instances, NetworkLifecycleOperation.STOP);
            case "restart" -> lifecycle(manager, network, instances, NetworkLifecycleOperation.RESTART);
            case "rolling-restart" -> lifecycle(manager, network, instances, NetworkLifecycleOperation.ROLLING_RESTART);
            case "sync", "reconcile" -> job(manager, network, instances, NetworkJobType.RECONCILE);
            case "resume", "recover" -> resumeJob(manager, network, instances);
            case "rollback" -> rollbackJob(manager, network, instances);
            case "dissolve" -> JvmAsyncBridge.fromFuture(manager.dissolveSafely(network, instances, "Server Manager")).thenApply(DesktopServerHost::requireSuccessfulJob);
            case "preflight" -> JvmAsyncBridge.fromFuture(manager.runPreflight(network, instances)).thenApply(ignored -> null);
            case "rename" -> Async.failed(new UnsupportedOperationException("Network Name Is Required"));
            default -> normalized.startsWith("rename:") ? renameNetwork(manager, network, rawAction.substring("rename:".length()), instances) : Async.failed(new UnsupportedOperationException("Network Action Is Unavailable"));
        };
    }

    private Async<Void> hostedNetworkAction(String networkId, String action) {
        if (!(client.getApiClient() instanceof ReStudioServerApi api)) return Async.failed(new IllegalStateException("Hosted Network API Is Unavailable"));
        return new ReStudioNetworkOverviewProvider(api, client, this::openHostedNetworkServer).action(networkId, action);
    }

    @Override
    public Async<Void> createNetwork(String name, String proxyId, List<String> backendIds, boolean installReSync) {
        List<Instance> instances = Rebase.get().getInstanceManager().getAllInstances();
        Instance proxy = instances.stream().filter(instance -> instance != null && instance.getInstanceId().equals(proxyId)).findFirst().orElse(null);
        List<Instance> backends = backendIds == null ? List.of() : backendIds.stream()
                .map(id -> instances.stream().filter(instance -> instance != null && instance.getInstanceId().equals(id)).findFirst().orElse(null))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (proxy == null) return Async.failed(new IllegalArgumentException("Proxy Server Is Unavailable"));
        return createNetwork(name, proxyId, observedPort(proxy, 25565), defaultNetworkMembers(proxy, backends, installReSync), installReSync);
    }

    private Async<List<FileExplorerProviders.RootGroup>> reactorExplorerRootGroups() {
        watchRestudioInventory();
        ReStudio studio = ReStudio.getInstance();
        if (studio == null || !studio.isAuthenticated()) {
            return Async.completed(List.of());
        }
        RestudioInventory inventory = restudioInventory();
        List<FileExplorerProviders.Root> roots = visibleRestudioServers(inventory == null ? List.of() : inventory.servers(), hiddenRestudioServers()).stream()
                .map(this::reactorExplorerRoot)
                .filter(Objects::nonNull)
                .toList();
        return Async.completed(roots.isEmpty() ? List.of() : List.of(new FileExplorerProviders.RootGroup("Reactor Servers", roots)));
    }

    private FileExplorerProviders.Root reactorExplorerRoot(ServerModels.ClientServerView server) {
        String identifier = restudioIdentifier(server);
        Instance instance = restudioBridgeInstances.get(identifier);
        if (identifier.isBlank() || instance == null) return null;
        RemotePath root = RemotePath.root();
        String name = server.name == null || server.name.isBlank() ? identifier : server.name;
        Identifier icon = reactorExplorerIcon(instance);
        return new FileExplorerProviders.Root(name, root, RemoteFileSystemProvider.unavailable(), instance,
                ignored -> resolveReactorExplorerRoot(identifier), icon);
    }

    private Async<FileExplorerProviders.Root> resolveReactorExplorerRoot(String identifier) {
        Instance instance = restudioBridgeInstances.get(identifier);
        return resolveReactorExplorerFiles(identifier, instance).thenApply(provider -> {
            iconManager.resolveIconPath(instance, true, null);
            String name = instance.getName() == null || instance.getName().isBlank() ? identifier : instance.getName();
            return new FileExplorerProviders.Root(name, RemotePath.root(), provider, instance, null,
                    reactorExplorerIcon(instance));
        });
    }

    private Identifier reactorExplorerIcon(Instance instance) {
        Identifier icon = FileExplorerProviders.serverIcon(instance);
        return icon == null ? iconManager.getQuickIconId(instance) : icon;
    }

    private List<String> hiddenRestudioServers() {
        RemotelyConfigStore config = client.getComposition().configManager();
        return config == null ? List.of() : config.getHiddenRestudioServers();
    }

    static boolean isHiddenRestudioServer(List<String> hidden, ServerModels.ClientServerView server) {
        if (hidden == null || hidden.isEmpty() || server == null) return false;
        String identifier = restudioIdentifier(server);
        if (!identifier.isBlank() && hidden.contains(identifier)) return true;
        return server.name != null && !server.name.isBlank() && hidden.contains(server.name);
    }

    static List<ServerModels.ClientServerView> visibleRestudioServers(List<ServerModels.ClientServerView> loaded, List<String> hidden) {
        if (loaded == null || loaded.isEmpty()) return List.of();
        return loaded.stream()
                .filter(Objects::nonNull)
                .filter(server -> !isHiddenRestudioServer(hidden, server))
                .toList();
    }

    @Override
    public List<NetworkSetup> networkSetups() {
        synchronized (networkSetups) { return List.copyOf(networkSetups.values()); }
    }

    @Override
    public Runnable previewNetworkCreation(NetworkCreationPlan plan) {
        String request = plan.requestId().toString();
        List<NetworkSetup.Member> members = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (NetworkCreationPlan.Server server : plan.servers()) {
            Instance.Binding binding = server.existing() ? Rebase.get().getInstanceManager().registeredBinding(server.existingId()) : null;
            Instance target = binding == null ? instance(server.template()) : binding.owner();
            if (target == null && !server.existing()) throw new IllegalStateException("Selected Server Is Unavailable");
            String id = server.existing() ? server.existingId() : target.getInstanceId();
            if (!ids.add(id)) throw new IllegalArgumentException("A Server Is Selected More Than Once");
            String hostId = server.host() != null ? server.host().id() : server.existing() ? desktopHostId(target) : "";
            String name = target == null ? server.proxy() ? "Proxy" : server.route() : target.getName();
            members.add(new NetworkSetup.Member(id, name, hostId, server.proxy()));
        }
        NetworkSetup setup = new NetworkSetup(UUID.randomUUID(), plan.name(), members);
        synchronized (networkSetups) {
            if (closed) throw new Async.Cancellation();
            if (networkSetups.containsKey(request) || networkSetups.values().stream().flatMap(active -> active.members().stream()).anyMatch(member -> ids.contains(member.id()))) {
                throw new IllegalStateException("A Selected Server Is Already Joining A Network");
            }
            networkSetups.put(request, setup);
        }
        notifyNetworkSetups();
        return () -> {
            synchronized (networkSetups) {
                if (!networkSetups.remove(request, setup)) return;
            }
            notifyNetworkSetups();
        };
    }

    private void notifyNetworkSetups() {
        try {
            application().execute(() -> {
                if (closed) return;
                for (Runnable listener : List.copyOf(networkListeners.keySet())) {
                    try {
                        listener.run();
                    } catch (RuntimeException failure) {
                        ReLog.logger(LogTypes.NETWORK).component(DesktopServerHost.class).warn("Network Preview Refresh Failed", failure);
                    }
                }
            });
        } catch (RuntimeException failure) {
            if (!closed) ReLog.logger(LogTypes.NETWORK).component(DesktopServerHost.class).warn("Network Preview Scheduling Failed", failure);
        }
    }

    @Override
    public Async<Void> validateNetworkCreationPlan(NetworkCreationPlan plan) {
        if (!plan.hosted()) {
            String issue = localNetworkIssue(DesktopNetworkAccess.manager(client));
            if (!issue.isBlank()) return Async.failed(new IllegalStateException(issue));
        }
        try {
            List<Instance> instances = Rebase.get().getInstanceManager().getAllInstances().stream().filter(Objects::nonNull).toList();
            Map<String, Instance> instancesById = instances.stream().collect(Collectors.toMap(Instance::getInstanceId, instance -> instance,
                (first, ignored) -> first, LinkedHashMap::new));
            Set<Path> paths = new LinkedHashSet<>();
            Map<String, Set<String>> remoteFolders = new LinkedHashMap<>();
            for (NetworkCreationPlan.Server server : plan.servers()) {
                if (server.existing()) {
                    Instance existing = instancesById.get(server.existingId());
                    if (existing == null) return Async.failed(new IllegalArgumentException("Selected Server Is Unavailable"));
                    if (server.proxy() && (!isVelocityProxy(existing) || !canManageNetworkMember(existing))) {
                        return Async.failed(new IllegalArgumentException("A Standalone Velocity Proxy With Atomic Configuration Access Is Required"));
                    }
                    if (server.management() == NetworkMemberManagement.EXTERNAL) {
                        BackendConfig backend = existing.getBackendConfig();
                        if (existing.isProxyServer() || backend == null || !PteroBackend.isPanelType(backend.type)) {
                            return Async.failed(new IllegalArgumentException("Only An Existing Panel Backend Can Be Imported As External"));
                        }
                        if (!plan.firewallVerified()) {
                            return Async.failed(new IllegalArgumentException("Verify The Panel Backend Is Reachable Only From The Proxy"));
                        }
                        continue;
                    }
                    if (!server.proxy() && (existing.isProxyServer() || !canManageNetworkMember(existing))) {
                        return Async.failed(new IllegalArgumentException("Backend Requires Standalone Membership And Atomic Configuration Access"));
                    }
                    if (existing.getState() != InstanceState.STOPPED && existing.getState() != InstanceState.CRASHED) {
                        return Async.failed(new IllegalStateException("Stop Every Selected Server Before Creating The Network"));
                    }
                    continue;
                }
                if (server.management() == NetworkMemberManagement.EXTERNAL) {
                    return Async.failed(new IllegalArgumentException("External Members Must Be Existing Panel Servers"));
                }
                Instance template = instance(server.template());
                if (template == null) return Async.failed(new IllegalArgumentException("Server Configuration Is Unavailable"));
                if (server.proxy() && !isVelocityProxy(template)) return Async.failed(new IllegalArgumentException("The Proxy Must Use Velocity"));
                if (!server.proxy() && template.isProxyServer()) return Async.failed(new IllegalArgumentException("Backends Must Use Minecraft Server Software"));
                String name = template.getName();
                if (name == null || name.isBlank()) return Async.failed(new IllegalArgumentException("Every New Server Needs A Name"));
                if (!ControllerProducts.validInstanceLeaf(name)) return Async.failed(new IllegalArgumentException("Server Name Is Not A Valid Folder Name"));
                if (server.host() != null) {
                    RemoteHost target = findHost(server.host());
                    if (server.host().panel() || !"SSH".equalsIgnoreCase(server.host().type()) || target == null) {
                        return Async.failed(new IllegalArgumentException("Choose A Connected SSH Host Or Import An Existing Panel Server"));
                    }
                    if (!remoteFolders.computeIfAbsent(target.hostId, ignored -> new LinkedHashSet<>()).add(name)) {
                        return Async.failed(new IllegalArgumentException("Two New Servers Use The Same Folder On " + server.host().name() + " (" + name + ")"));
                    }
                    continue;
                }
                Path root = networkCreationRoot(server);
                if (!Files.isDirectory(root)) return Async.failed(new IllegalArgumentException("Server Location Is Unavailable: " + root));
                Path target = root.resolve(name).normalize();
                if (!target.startsWith(root) || !Objects.equals(target.getParent(), root)) {
                    return Async.failed(new IllegalArgumentException("Server Name Must Describe One Folder"));
                }
                if (!paths.add(target)) {
                    return Async.failed(new IllegalArgumentException("Two New Servers Use The Same Folder (" + target + ")"));
                }
            }
            return Async.completed(null);
        } catch (RuntimeException error) {
            return Async.failed(error);
        }
    }

    @Override
    public Async<Object> createNetworkServer(NetworkCreationPlan.Server server) {
        return createNetworkServer(server, null);
    }

    @Override
    public Async<Object> createNetworkServer(NetworkCreationPlan.Server server, Consumer<InstallationProgress> progress) {
        if (server == null || server.existing()) return Async.failed(new IllegalArgumentException("New Server Configuration Is Required"));
        Instance template = instance(server.template());
        if (template == null || server.settings() == null) return Async.failed(new IllegalArgumentException("Server Configuration Is Unavailable"));
        ApplicationHost app = application();
        return server.settings().ready().thenCompose(ignored -> {
            Map<String, String> files = ServerCreationFiles.controllerFiles(configurationTarget(template), server.settings(), app.getGameUUID(), app.getGameUserName());
            Async<Object> creation = server.host() == null ? createLocalInstance(template, server.location(), files, progress)
                    : createRemoteInstance(template, server.host(), files, progress);
            return creation.exceptionallyCompose(failure -> rollbackPartialNetworkServer(server, failure)
                    .thenCompose(unused -> Async.failed(failure)));
        });
    }

    @Override
    public Async<Void> finishCreatedNetworkServer(NetworkCreationPlan.Server plan, Object server) {
        return readyCreatedServer(server).thenCompose(ignored -> prepareCreatedNetworkServer(server));
    }

    @Override
    public ResourcePoolClient resourcePools() {
        return client.getApiClient().resourcePools();
    }

    @Override
    public Async<String> createHostedNetwork(NetworkCreationPlan plan) {
        return createHostedNetwork(plan, null);
    }

    @Override
    public Async<String> createHostedNetwork(NetworkCreationPlan plan, Consumer<NetworkOperationStatus> progress) {
        ReStudio studio = ReStudio.getInstance();
        if (studio == null || !studio.isAuthenticated() || studio.getUserId() == null || studio.getSessionId() == null) {
            return Async.failed(new IllegalStateException("Sign In To Create A Reactor Network"));
        }
        try {
            String account = hostedAccount();
            return runHostedNetwork(pendingHostedNetworks.admit(account, plan.hostedCommand()), account, progress);
        } catch (RuntimeException error) {
            return Async.failed(error);
        }
    }

    @Override
    public String hostedNetworkViewId(String networkId) {
        return HOSTED_NETWORK_PREFIX + networkId;
    }

    @Override
    public HostedNetworkPendingStore.Pending pendingHostedNetwork() {
        ServerScreenHost.AccountIdentity identity = accountIdentity();
        return identity.authenticated() && !identity.subjectId().isBlank()
                ? pendingHostedNetworks.current(hostedAccount()) : null;
    }

    @Override
    public HostedNetworkPendingStore hostedNetworkPendingStore() {
        return pendingHostedNetworks;
    }

    @Override
    public String hostedNetworkAccount() {
        return hostedAccount();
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
        pendingHostedNetworks.discard(hostedAccount(), requestId, networkId);
    }

    @Override
    public void acknowledgeHostedNetwork(String requestId, String networkId) {
        pendingHostedNetworks.acknowledgeTerminal(hostedAccount(), requestId, networkId);
    }

    private String hostedAccount() {
        ServerScreenHost.AccountIdentity identity = accountIdentity();
        return identity.authenticated() ? "true:" + ReStudio.getInstance().getEnvironment().name() + ":" + identity.subjectId() : "";
    }

    private Async<String> runHostedNetwork(HostedNetworkPendingStore.Pending pending, String account,
                                          Consumer<NetworkOperationStatus> progress) {
        ReStudio studio = ReStudio.getInstance();
        if (studio == null || !studio.isAuthenticated() || studio.getUserId() == null || studio.getSessionId() == null
                || !account.equals(hostedAccount())) {
            return Async.failed(new IllegalStateException("Sign In To Create A Reactor Network"));
        }
        UUID session = studio.getSessionId();
        String subject = studio.getUserId();
        if (!(client.getApiClient() instanceof ReStudioServerApi api)) return Async.failed(new IllegalStateException("Hosted Network API Is Unavailable"));
        return api.executeHostedNetwork(pendingHostedNetworks, pending, account, client.getComposition().scheduler(),
                () -> ReStudio.getInstance() == studio && studio.isAuthenticated() && client.getApiClient() == api
                        && session.equals(studio.getSessionId()) && subject.equals(studio.getUserId()), progress)
                .thenApply(status -> hostedNetworkViewId(status.networkId()));
    }

    @Override
    public Async<Void> prepareCreatedNetworkServer(Object server) {
        Instance created = instance(server);
        return created == null ? Async.failed(new IllegalArgumentException("Created Server Is Unavailable"))
                : JvmAsyncBridge.fromFuture(NetworkBootstrap.initialize(created));
    }

    @Override
    public Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> members, boolean installReSync) {
        return createNetwork(name, proxyId, entryPort, members, installReSync, false);
    }

    @Override
    public Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> members,
                                     boolean installReSync, boolean firewallVerified) {
        return createNetwork(name, proxyId, entryPort, members, installReSync, firewallVerified, null, null);
    }

    @Override
    public Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> members,
                                     boolean installReSync, boolean firewallVerified, AddressSpec reProxyAddress, String requestId) {
        return createNetwork(name, proxyId, entryPort, members, installReSync, firewallVerified, reProxyAddress, requestId, () -> true);
    }

    @Override
    public Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> members,
                                     boolean installReSync, boolean firewallVerified, AddressSpec reProxyAddress, String requestId,
                                     BooleanSupplier admitted) {
        return createNetwork(name, proxyId, entryPort, members, installReSync, firewallVerified, reProxyAddress, requestId, admitted, null);
    }

    @Override
    public Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> members,
                                     boolean installReSync, boolean firewallVerified, AddressSpec reProxyAddress, String requestId,
                                     BooleanSupplier admitted, Consumer<InstallationProgress> progress) {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        String loadIssue = localNetworkIssue(manager);
        if (!loadIssue.isBlank()) return Async.failed(new IllegalStateException(loadIssue));
        List<Instance> instances = Rebase.get().getInstanceManager().getAllInstances();
        Instance proxy = instances.stream().filter(instance -> instance != null && instance.getInstanceId().equals(proxyId)).findFirst().orElse(null);
        if (proxy == null) return Async.failed(new IllegalArgumentException("Proxy Server Is Unavailable"));
        String addressAccount;
        BooleanSupplier addressAdmission;
        try {
            if (reProxyAddress != null && reProxyTarget(proxy) == null) throw new IllegalArgumentException("ReProxy Addresses Require A Local Proxy");
            addressAccount = reProxyAddress == null ? "" : hostedAccount();
            BooleanSupplier current = reProxyAddress == null ? () -> true : reProxyInstanceAdmission(proxy, reProxyCreationAdmission());
            addressAdmission = () -> admitted.getAsBoolean() && current.getAsBoolean();
        } catch (Throwable failure) {
            return Async.failed(failure);
        }
        List<NetworkCreationMember> backends = members == null ? List.of() : List.copyOf(members);
        Map<String, Instance> instancesById = instances.stream().filter(Objects::nonNull).collect(Collectors.toMap(Instance::getInstanceId, instance -> instance, (first, ignored) -> first, LinkedHashMap::new));
        if (!isVelocityProxy(proxy) || !canManageNetworkMember(proxy)) {
            return Async.failed(new IllegalArgumentException("A Standalone Velocity Proxy With Atomic Configuration Access Is Required"));
        }
        if (backends.isEmpty()) {
            return Async.failed(new IllegalArgumentException("Backend Server Is Required"));
        }
        if (backends.stream().anyMatch(member -> {
            Instance backend = instancesById.get(member.instanceId());
            if (backend == null || backend.getInstanceId().equals(proxy.getInstanceId()) || backend.isProxyServer()) return true;
            if (member.management() == NetworkMemberManagement.EXTERNAL) {
                BackendConfig config = backend.getBackendConfig();
                return config == null || !PteroBackend.isPanelType(config.type) || member.address().isBlank()
                    || member.preferredPort() == 0 || !firewallVerified;
            }
            return !canManageNetworkMember(backend);
        })) {
            return Async.failed(new IllegalArgumentException("Managed Backends Need Atomic Configuration Access. External Panel Backends Need An Address, Port, And Firewall Verification"));
        }
        NetworkSetup setup;
        synchronized (networkSetups) { setup = networkSetups.get(requestId); }
        NetworkCreationRequest request = new NetworkCreationRequest(name, proxy.getInstanceId(), entryPort, backends, firewallVerified,
                List.of(), Map.of(), setup == null ? null : setup.id());
        List<Instance> reSyncTargets = new ArrayList<>();
        boolean hasCompatibleBackend = false;
        for (NetworkCreationMember member : backends) {
            Instance backend = instancesById.get(member.instanceId());
            if (member.management() != NetworkMemberManagement.MANAGED || !networkMemberSupportsReSync(backend)) continue;
            hasCompatibleBackend = true;
            if (member.resyncEnabled()) reSyncTargets.add(backend);
        }
        if (hasCompatibleBackend && (installReSync || !reSyncTargets.isEmpty())) reSyncTargets.addFirst(proxy);
        return manager.prepareCreation(request, instances, List.of())
                .thenCompose(prepared -> manager.runPreparedCreation(prepared, instances, "Server Manager", reProxyAddress,
                                addressAccount, requestId, addressAdmission)
                        .exceptionallyCompose(failure -> reProxyAddress != null && prepared.candidate().equals(manager.getNetwork(prepared.candidate().networkId()).orElse(null))
                                ? Async.failed(new NetworkCreationFailure(prepared.candidate().networkId(), failure)) : Async.failed(failure))
                        .whenComplete((job, failure) -> manager.discardPreparedCreation(prepared)))
                .thenCompose(job -> completeNetworkCreation(manager, instances, job).thenCompose(ignored -> {
                    if (reSyncTargets.isEmpty()) return Async.completed(null);
                    String issue = localNetworkIssue(manager);
                    if (!issue.isBlank()) return Async.failed(new NetworkCreationFailure(job.networkId(), new IllegalStateException(issue)));
                    if (progress != null) progress.accept(new InstallationProgress("Setting Up ReSync", -1));
                    return Async.supply(() -> installReSync(reSyncTargets.stream().distinct().toList()))
                            .thenCompose(installation -> installation)
                            .exceptionallyCompose(failure -> Async.failed(new NetworkCreationFailure(job.networkId(),
                                    "Network Created. ReSync Installation Needs Recovery", failure)));
                }));
    }

    @Override
    public Async<Void> discardCreatedServer(Object server) {
        Instance instance = instance(server);
        if (instance == null) return Async.failed(new IllegalArgumentException("Created Server Is Unavailable"));
        return JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().removeInstanceAsync(instance, true));
    }

    @Override
    public Async<Void> discardCreatedServer(NetworkCreationPlan.Server plan, Object server) {
        if (plan == null || plan.existing()) return discardCreatedServer(server);
        Instance expected = instance(plan.template());
        Instance instance = instance(server);
        if (expected == null || instance == null || !expected.getInstanceId().equals(instance.getInstanceId())) {
            return Async.failed(new IllegalArgumentException("Created Server Identity Is Unavailable"));
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (instance.getNetworkId() != null && !instance.getNetworkId().isBlank()
                || manager != null && manager.getNetworkForInstance(instance.getInstanceId()).isPresent()) {
            return Async.failed(new IllegalStateException("Created Server Still Belongs To A Network. Recover The Network Before Removing It"));
        }
        if (manager != null) manager.requireCreationRemovalSafe(instance.getInstanceId());
        if (plan.host() != null) {
            BackendConfig config = instance.getBackendConfig();
            if (!"SSH".equalsIgnoreCase(plan.host().type()) || config == null || config.credentials == null
                    || plan.host().id().isBlank() || !plan.host().id().equals(config.credentials.get("hostId"))) {
                return Async.failed(new IllegalStateException("Created Remote Server Host Cannot Be Verified"));
            }
            return removeSavedServer(instance, true);
        }
        Path root;
        Path target;
        Path actual;
        try {
            root = networkCreationRoot(plan);
            target = root.resolve(expected.getName()).toAbsolutePath().normalize();
            actual = Path.of(instance.getPath()).toAbsolutePath().normalize();
        } catch (RuntimeException error) {
            return Async.failed(error);
        }
        if (!isLocalInstance(instance) || !Files.isDirectory(root) || !target.startsWith(root) || !Objects.equals(target.getParent(), root) || !target.equals(actual)) {
            return Async.failed(new IllegalStateException("Created Server Folder Cannot Be Verified"));
        }
        return JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().removeInstanceAsync(instance, true));
    }

    @Override
    public Async<Void> discardPartialNetworkServer(NetworkCreationPlan.Server plan) {
        if (plan == null || plan.existing()) return Async.completed(null);
        Instance template = instance(plan.template());
        if (template == null) return Async.failed(new IllegalStateException("Created Server Identity Cannot Be Verified"));
        InstanceManager instances = Rebase.get().getInstanceManager();
        if (plan.host() == null) {
            Instance saved = instances.getInstanceById(template.getInstanceId());
            return saved == null ? Async.completed(null) : discardCreatedServer(plan, saved);
        }
        RemoteHost host = findHost(plan.host());
        if (host == null) return Async.failed(new IllegalStateException("Created Remote Server Host Cannot Be Verified"));
        List<Instance> saved = instances.getRemoteInstancesById(host, template.getInstanceId());
        if (saved.size() > 1) return Async.failed(new IllegalStateException("Created Remote Server Identity Is Ambiguous"));
        return saved.isEmpty() ? Async.completed(null) : discardCreatedServer(plan, saved.getFirst());
    }

    @Override
    public Async<Void> networkServerAction(String networkId, String serverId, String action, boolean installReSync) {
        if (networkId != null && networkId.startsWith(HOSTED_NETWORK_PREFIX) && client.getApiClient() instanceof ReStudioServerApi api) {
            return new ReStudioNetworkOverviewProvider(api, client, this::openHostedNetworkServer)
                    .memberAction(networkId.substring(HOSTED_NETWORK_PREFIX.length()), serverId, action, installReSync);
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        String loadIssue = localNetworkIssue(manager);
        if (!loadIssue.isBlank()) return Async.failed(new IllegalStateException(loadIssue));
        NetworkDefinition network = manager.getNetwork(networkId).orElse(null);
        if (network == null) {
            return Async.failed(new IllegalArgumentException("Network Is Unavailable"));
        }
        List<Instance> instances = Rebase.get().getInstanceManager().getAllInstances();
        Instance target = instances.stream().filter(instance -> instance != null && instance.getInstanceId().equals(serverId)).findFirst().orElse(null);
        if (target == null) {
            return Async.failed(new IllegalArgumentException("Server Is Unavailable"));
        }
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if ("detach".equals(normalized)) {
            return manager.detachSafely(network, target, instances, "Server Manager").thenApply(DesktopServerHost::requireSuccessfulJob);
        }
        if (!normalized.startsWith("attach")) {
            return Async.failed(new UnsupportedOperationException("Network Membership Action Is Unavailable"));
        }
        if (manager.getNetworkForInstance(target.getInstanceId()).isPresent()) {
            return Async.failed(new IllegalStateException("Server Already Belongs To A Network"));
        }
        Instance proxy = instances.stream().filter(instance -> instance != null && instance.getInstanceId().equals(network.proxyInstanceId())).findFirst().orElse(null);
        if (proxy == null) {
            return Async.failed(new IllegalStateException("Network Proxy Is Unavailable"));
        }
        if (!isVelocityProxy(proxy) || !canConfigureNetworkMember(proxy)) {
            return Async.failed(new IllegalStateException("Network Proxy Configuration Is Unavailable"));
        }
        String configurationIssue = DesktopNetworkOverviewProvider.configurationIssue(network, instances);
        if (!configurationIssue.isBlank()) return Async.failed(new IllegalStateException(configurationIssue));
        if (target.getInstanceId().equals(proxy.getInstanceId()) || target.isProxyServer() || !canManageNetworkMember(target)) {
            return Async.failed(new IllegalStateException("Backend Server Must Be Standalone And Allow Configuration Changes"));
        }
        boolean resync = (installReSync || normalized.endsWith("-resync")) && networkMemberSupportsReSync(target);
        String route = uniqueRoute(network, target.getName());
        String address = NetworkHostScope.resolve(proxy).equals(NetworkHostScope.resolve(target)) ? "" : backendAddress(target);
        Async<Void> setup = resync ? installReSync(List.of(proxy, target)) : Async.completed(null);
        return setup.thenCompose(ignored -> {
                    if (closed || manager != DesktopNetworkAccess.manager(client)) throw new Async.Cancellation();
                    String issue = localNetworkIssue(manager);
                    if (!issue.isBlank()) throw new IllegalStateException(issue);
                    return manager.prepareAttach(network, target, route, NetworkMemberRole.GAMEPLAY, "", address, 0, 0, resync, instances, List.of());
                })
                .thenCompose(prepared -> manager.runPreparedAttach(prepared, instances, "Server Manager"))
                .thenApply(DesktopServerHost::requireSuccessfulJob);
    }

    private static Void requireSuccessfulJob(NetworkJob job) {
        if (job == null || job.status() != NetworkJobStatus.SUCCEEDED) {
            throw new IllegalStateException(job == null ? "Network Operation Did Not Finish" : job.message());
        }
        return null;
    }

    private Async<Void> completeNetworkCreation(DesktopNetworkManager manager, List<Instance> instances, NetworkJob job) {
        if (job != null && job.status() == NetworkJobStatus.SUCCEEDED) return Async.completed(null);
        if (job != null && !job.context().getOrDefault("reproxyCreation", "").isBlank()
                && "true".equals(job.context().get("creationConfigurationApplied")) && manager.getNetwork(job.networkId()).isPresent()) {
            return Async.failed(new NetworkCreationFailure(job.networkId(), new IllegalStateException(job.message())));
        }
        Throwable failure = new IllegalStateException(job == null ? "Network Creation Did Not Finish" : job.message());
        if (job == null || !job.canRollback()) return Async.failed(failure);
        Async<NetworkJob> rollback;
        try {
            rollback = Objects.requireNonNull(manager.rollbackJob(job.jobId(), instances), "Network rollback result is required");
        } catch (RuntimeException rollbackFailure) {
            failure.addSuppressed(rollbackFailure);
            return Async.failed(failure);
        }
        return rollback.thenCompose(restored -> {
            if (restored == null || restored.status() != NetworkJobStatus.ROLLED_BACK) {
                return Async.<Void>failed(new IllegalStateException("Network Recovery Is Required. Created Servers Were Kept", failure));
            }
            return Async.<Void>failed(failure);
        }).exceptionallyCompose(rollbackFailure -> {
            if (rollbackFailure == failure) return Async.failed(failure);
            if (rollbackFailure.getCause() == failure) return Async.failed(rollbackFailure);
            failure.addSuppressed(rollbackFailure);
            return Async.failed(new IllegalStateException("Network Recovery Is Required. Created Servers Were Kept", failure));
        });
    }

    private Async<Void> installReSync(List<Instance> targets) {
        ReSyncProvisioningService provisioning = new ReSyncProvisioningService();
        Async<Void> setup = Async.completed(null);
        for (Instance target : targets == null ? List.<Instance>of() : targets) {
            if (target == null) {
                continue;
            }
            setup = setup.thenCompose(ignored -> Async.supplyAsync(() -> {
                if (!networkMemberSupportsReSync(target)) return null;
                ReSyncProvisioningService.OperationResult result = provisioning.ensureNetworkPlugin(target, NetworkReSync.preferred());
                if (!result.success()) throw new IllegalStateException(target.getName() + ": " + result.failureMessage());
                return null;
            }));
        }
        return setup;
    }

    private Path networkCreationRoot(NetworkCreationPlan.Server server) {
        String location = server == null ? "" : server.location();
        return Path.of(location == null || location.isBlank() ? defaultInstanceLocation() : location).toAbsolutePath().normalize();
    }

    private static Async<Void> renameNetwork(DesktopNetworkManager manager, NetworkDefinition network, String requestedName, List<Instance> instances) {
        String name = requestedName == null ? "" : requestedName.trim();
        if (name.isBlank()) {
            return Async.failed(new IllegalArgumentException("Network Name Is Required"));
        }
        manager.save(network.renamed(name));
        manager.reconcileInstanceBindings(instances);
        return Async.completed(null);
    }

    private static List<NetworkCreationMember> defaultNetworkMembers(Instance proxy, List<Instance> backends, boolean resyncEnabled) {
        Map<String, Integer> routes = new LinkedHashMap<>();
        int index = 0;
        List<NetworkCreationMember> members = new ArrayList<>();
        for (Instance backend : backends) {
            String baseRoute = normalizeNetworkRoute(backend.getName());
            int occurrence = routes.merge(baseRoute, 1, Integer::sum);
            String route = occurrence == 1 ? baseRoute : baseRoute + "-" + occurrence;
            String address = NetworkHostScope.resolve(proxy).equals(NetworkHostScope.resolve(backend)) ? "" : backendAddress(backend);
            NetworkMemberRole role = index++ == 0 ? NetworkMemberRole.LOBBY : NetworkMemberRole.GAMEPLAY;
            members.add(new NetworkCreationMember(backend.getInstanceId(), route, role, address, 0, 0,
                    resyncEnabled && backend.getLimboSoftware() == null, NetworkMemberManagement.MANAGED));
        }
        return members;
    }

    private static String uniqueRoute(NetworkDefinition network, String name) {
        String base = normalizeNetworkRoute(name);
        String route = base;
        int suffix = 2;
        while (containsRoute(network, route)) {
            route = base + "-" + suffix++;
        }
        return route;
    }

    private static boolean containsRoute(NetworkDefinition network, String route) {
        return network.members().stream().anyMatch(member -> member.routeName().equalsIgnoreCase(route));
    }

    private static String normalizeNetworkRoute(String value) {
        String route = value == null ? "server" : value.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
        return route.isBlank() ? "server" : route;
    }

    private static String backendAddress(Instance instance) {
        BackendConfig config = instance == null ? null : instance.getBackendConfig();
        return config == null || config.credentials == null ? "" : config.credentials.getOrDefault("host", "");
    }

    private static int observedPort(Instance instance, int fallback) {
        try {
            int port = Integer.parseInt(instance.getServerProperties().getProperty("server-port", String.valueOf(fallback)).trim());
            return port >= 1 && port <= 65535 ? port : fallback;
        } catch (RuntimeException exception) {
            return fallback;
        }
    }

    private static Async<Void> lifecycle(DesktopNetworkManager manager, NetworkDefinition network, List<Instance> instances,
                                         NetworkLifecycleOperation operation) {
        return JvmAsyncBridge.fromFuture(manager.runLifecycle(network, instances, operation, "Server Manager")).thenApply(ignored -> null);
    }

    private static Async<Void> job(DesktopNetworkManager manager, NetworkDefinition network, List<Instance> instances, NetworkJobType type) {
        return JvmAsyncBridge.fromFuture(manager.runJob(network, instances, List.of(), type, "Server Manager")).thenApply(ignored -> null);
    }

    private static Async<Void> resumeJob(DesktopNetworkManager manager, NetworkDefinition network, List<Instance> instances) {
        NetworkJob job = manager.getJobManager().getJobs(network.networkId()).stream().filter(NetworkJob::canResume).findFirst().orElse(null);
        return job == null ? Async.failed(new IllegalStateException("No Recoverable Network Job"))
                : JvmAsyncBridge.fromFuture(manager.resumeJob(job.jobId(), instances, List.of())).thenApply(ignored -> null);
    }

    private static Async<Void> rollbackJob(DesktopNetworkManager manager, NetworkDefinition network, List<Instance> instances) {
        NetworkJob job = manager.getJobManager().getJobs(network.networkId()).stream().filter(NetworkJob::canRollback).findFirst().orElse(null);
        return job == null ? Async.failed(new IllegalStateException("No Rollback Network Job"))
                : JvmAsyncBridge.fromFuture(manager.rollbackJob(job.jobId(), instances)).thenApply(ignored -> null);
    }

    @Override
    public Async<List<ServerScreenHost.PlanView>> reactorPlans() {
        return client.getApiClient().getPlans().thenApply(plans -> plans == null ? List.of() : plans.stream().filter(Objects::nonNull).map(plan ->
                new ServerScreenHost.PlanView(plan.id, plan.name, plan.memoryMb, plan.diskMb, plan.cpuPercent, plan.priceCents)).toList());
    }

    @Override
    public Async<List<ServerScreenHost.GroupView>> groups(String context) {
        RemotelyConfigManager config = config();
        if (config == null) {
            return Async.completed(List.of());
        }
        return Async.completed(config.getInstanceGroups(context).stream().map(group ->
                new ServerScreenHost.GroupView(group.id(), group.name(), group.members())).toList());
    }

    @Override
    public Async<Void> saveServerOrder(String context, List<String> serverIds) {
        RemotelyConfigManager config = config();
        if (config != null) {
            config.setInstanceOrder(context, serverIds == null ? List.of() : serverIds);
        }
        return Async.completed(null);
    }

    @Override
    public Async<Void> saveGroup(String context, ServerScreenHost.GroupView requested) {
        RemotelyConfigManager config = config();
        if (config == null || requested == null) {
            return Async.completed(null);
        }
        List<RemotelyGroup> groups = new ArrayList<>(config.getInstanceGroups(context));
        String id = requested.id().isBlank() ? UUID.randomUUID().toString() : requested.id();
        groups.removeIf(group -> group.id().equals(id));
        if (!requested.members().isEmpty()) {
            groups.add(new RemotelyGroup(id, requested.name(), requested.members()));
        }
        config.setInstanceGroups(context, groups);
        return Async.completed(null);
    }

    @Override
    public Async<Void> saveConfiguredGroups(String context, List<ServerScreenHost.GroupView> requested) {
        RemotelyConfigManager config = config();
        if (config == null) {
            return Async.completed(null);
        }
        List<RemotelyGroup> groups = requested == null ? List.of() : requested.stream()
                .filter(Objects::nonNull)
                .filter(group -> !group.members().isEmpty())
                .map(group -> new RemotelyGroup(group.id().isBlank() ? UUID.randomUUID().toString() : group.id(), group.name(), group.members()))
                .toList();
        config.setInstanceGroups(context, groups);
        return Async.completed(null);
    }

    @Override
    public Async<Void> serverAction(ServerModels.ClientServerView server, String action) {
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if ("hide".equals(normalized)) {
            RemotelyConfigManager config = config();
            String id = restudioIdentifier(server);
            String name = server == null || server.name == null ? "" : server.name;
            if (config != null) {
                if (!id.isBlank()) config.hideRestudioServer(id);
                if (!name.isBlank()) config.hideRestudioServer(name);
            }
            Instance instance = resolve(server);
            if (instance != null) {
                BackendConfig backend = instance.getBackendConfig();
                if (backend != null && "RESTUDIO".equalsIgnoreCase(backend.type) && config != null) {
                    config.hideRestudioServer(instance.getName());
                } else {
                    instance.setHidden(true);
                    instance.save();
                }
            }
            return Async.completed(null);
        }
        if ("delete".equals(normalized) && isReStudioTarget(server)) {
            if (!serverActionAvailability(server, Action.DELETE_SERVER).available()) {
                return Async.failed(new IllegalStateException("Server Deletion Is Unavailable"));
            }
            return client.getApiClient().deleteServer(restudioIdentifier(server), server.name);
        }
        Instance instance = resolve(server);
        if (instance == null) {
            return Async.failed(new IllegalStateException("Server Is Unavailable"));
        }
        if (("duplicate".equals(normalized) && !canMutateStandalone(instance))
                || (("trash".equals(normalized) || "delete".equals(normalized)) && !canDeleteStandalone(instance))) {
            return Async.failed(new UnsupportedOperationException("Server Ownership Does Not Allow This Action"));
        }
        return switch (normalized) {
            case "duplicate" -> duplicateLocalInstance(instance);
            case "trash" -> removeSavedServer(instance, false);
            case "delete" -> removeSavedServer(instance, true);
            case "install-resync" -> ((DesktopServerUiCapabilities) capabilities(server)).provisionReSync(instance).thenApply(ignored -> null);
            default -> Async.failed(new UnsupportedOperationException("Server Action Is Unavailable"));
        };
    }

    @Override
    public Async<Void> customizeIcon(ServerModels.ClientServerView server, ServerScreenHost.HostView host, Identifier icon, Runnable onComplete) {
        if (CollaborationComposition.isGuest(server)) {
            CollaborationGuestTarget target = guest(server);
            if (target == null) return Async.failed(new IllegalStateException("Connect To The Server To Change Its Icon"));
            return Async.supplyAsync(() -> DesktopServerIconProvider.encodeIcon(icon)).thenCompose(target::customizeIcon).thenRun(() -> {
                if (onComplete != null && target.active()) application().execute(onComplete);
            });
        }
        Instance instance = resolve(server);
        if (instance == null || icon == null) {
            return Async.failed(new IllegalArgumentException("Server Icon Is Unavailable"));
        }
        RemoteHost remoteHost = findHost(host);
        return iconManager.customizeIcon(instance, remoteHost, icon, onComplete);
    }

    @Override
    public void openIconCustomizer(Screen current, ServerModels.ClientServerView server, ServerScreenHost.HostView host, Runnable onComplete) {
        if (current == null) {
            unavailable(Action.CUSTOMIZE_ICON);
            return;
        }
        List<Identifier> images = iconManager.loadIconAssetIds();
        if (images.isEmpty()) {
            application().notify("Icon Customizer Unavailable", "Icon Assets Are Unavailable", ReSyncNotificationLevel.WARN);
            return;
        }
        List<Integer> tints = iconManager.loadIconTints();
        boolean shared = CollaborationComposition.isGuest(server);
        IconCustomizerWidget popup = new IconCustomizerWidget("Icon Customizer", images, tints,
                application().getGameAssets(), new JvmMinecraftAssetsSettingsProvider(config()), icon -> {
            Async<Void> change = customizeIcon(server, host, icon, onComplete);
            if (shared) change.whenComplete((ignored, failure) -> {
                if (failure != null) application().execute(() -> application().notify("Server Icon Could Not Save",
                        NotificationDetails.describe(failure), ReSyncNotificationLevel.WARN, failure));
            });
        });
        current.addDrawableChild(popup);
        popup.show();
    }

    @Override
    public Async<Void> hostAction(ServerScreenHost.HostView view, String action) {
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if ("update-controller".equals(normalized)) {
            RemoteHost host = view == null ? null : findHostById(Rebase.get().getInstanceManager(), view.id());
            if (closed || host == null || !"SSH".equalsIgnoreCase(host.getType())) return Async.failed(new IllegalStateException("SSH Host Is Unavailable"));
            application().execute(() -> offerSshUpdate(host));
            return Async.completed(null);
        }
        RemoteHost remoteHost = findHost(view);
        if (remoteHost == null) {
            return Async.failed(new IllegalStateException("Remote Host Is Unavailable"));
        }
        if ("connect-controller".equals(normalized) || "setup-controller".equals(normalized)) {
            if (remoteHost.isPanelHost()) return Async.failed(new IllegalArgumentException("Choose An SSH Host"));
            Async<Void> connection = Async.pending();
            application().execute(() -> {
                if (connection.isCancelled()) return;
                SshControllerStatus status = sshControllerStatus(remoteHost);
                if (status == null) {
                    connection.cancel();
                    return;
                }
                status.connect("setup-controller".equals(normalized)).whenComplete((ignored, failure) -> {
                    if (failure == null) connection.complete(null);
                    else connection.fail(failure);
                });
            });
            return connection;
        }
        if ("delete".equals(normalized)) {
            forgetSshControllerStatus(remoteHost.hostId);
            Rebase.get().getInstanceManager().removeRemoteHost(remoteHost);
            return Async.completed(null);
        }
        if ("refresh".equals(normalized)) {
            return JvmAsyncBridge.fromFuture(Rebase.get().getInstanceManager().fetchRemoteInstances(remoteHost));
        }
        if ("connect".equals(normalized) || "test".equals(normalized)) {
            return testRemoteHost(remoteHost);
        }
        return Async.failed(new UnsupportedOperationException("Host Action Is Unavailable"));
    }

    private void forgetSshControllerStatus(String id) {
        SshControllerStatus old = sshControllers.remove(id);
        if (old != null) old.dismiss();
    }

    private SshControllerStatus sshControllerStatus(RemoteHost host) {
        if (closed || findHostById(Rebase.get().getInstanceManager(), host.hostId) != host || !"SSH".equalsIgnoreCase(host.getType())) return null;
        SshControllerStatus prior = sshControllers.get(host.hostId);
        if (prior != null && prior.host != host) forgetSshControllerStatus(host.hostId);
        return sshControllers.computeIfAbsent(host.hostId, ignored -> new SshControllerStatus(host));
    }

    private void offerSshUpdate(RemoteHost host) {
        SshControllerStatus status = sshControllerStatus(host);
        if (status != null) status.offerUpdate();
    }

    private void checkSshUpdate(RemoteHost host, DesktopSshController controller) {
        if (closed) return;
        ControllerBuilds builds = controller.controllerBuilds();
        if (builds == null) return;
        SshControllerStatus retained = sshControllers.get(host.hostId);
        if (!builds.updateAvailable() && (retained == null || retained.host != host)) return;
        SshUpdateCheck previous = retained == null || retained.host != host ? null : retained.checked;
        if (previous != null && previous.controller() == controller && previous.builds().equals(builds)) return;
        SshUpdateCheck check = new SshUpdateCheck(controller, builds);
        application().execute(() -> {
            if (!check.current()) return;
            SshControllerStatus status = sshControllerStatus(host);
            if (status != null) status.observe(check);
        });
    }

    private record SshUpdateCheck(DesktopSshController controller, ControllerBuilds builds) {
        private boolean current() { return builds.equals(controller.controllerBuilds()); }
        private boolean sameOwner() { return builds.sameOwner(controller.controllerBuilds()); }
    }

    private enum SshNotice { CONNECTING, CONNECTION, OFFER, UPDATE, MANAGED_ON_HOST }

    private final class SshControllerStatus {
        private final RemoteHost host;
        private final ControllerUpdateNotice notice;
        private volatile SshUpdateCheck checked;
        private Async<Void> connection;
        private SshNotice presentation = SshNotice.CONNECTION;
        private ControllerBuilds offered;
        private String detail;
        private volatile Object attempt;
        private List<Notification.Item> identityConflicts = List.of();
        private Notification identityWarning;

        private SshControllerStatus(RemoteHost host) {
            this.host = host;
            this.notice = new ControllerUpdateNotice("SSH", host.name, action -> { if (current()) action.run(); });
        }

        private boolean current() {
            return !closed && sshControllers.get(host.hostId) == this && "SSH".equalsIgnoreCase(host.getType())
                    && findHostById(Rebase.get().getInstanceManager(), host.hostId) == host;
        }

        private void showIdentityConflicts(List<Notification.Item> folders) {
            if (identityConflicts.equals(folders)) return;
            identityConflicts = folders;
            if (folders.isEmpty()) {
                if (identityWarning != null) identityWarning.dismiss();
                identityWarning = null;
            } else if (identityWarning == null || !identityWarning.isVisible()) {
                identityWarning = new Notification.Builder().message("SSH Server Identity Conflict · " + host.name)
                        .description("Check The Listed Folders For Copied Or Missing Server Metadata, Then Refresh The Host")
                        .type(Notification.Type.WARN).items(folders).autoSlideOut(false).build();
            } else {
                identityWarning.update().items(folders);
            }
        }

        private void dismiss() {
            notice.dismiss();
            showIdentityConflicts(List.of());
        }

        private Async<Void> connect(boolean showImmediately) {
            if (showImmediately && canShowConnection() && (presentation != SshNotice.CONNECTING || !notice.visible())) showConnecting();
            if (connection != null) return connection;
            Async<Void> pending = Async.pending();
            connection = pending;
            Consumer<InstallationProgress> report = progress -> application().execute(() -> {
                if (!current() || connection != pending || !canShowConnection()) return;
                if (presentation != SshNotice.CONNECTING || !notice.visible()) showConnecting();
                notice.progress(progress.message(), progress.percent());
            });
            Async.supply(() -> readySshController(host, report, null)).thenCompose(ready -> ready).whenComplete((controller, failure) -> {
                DesktopSshController bound = failure != null && Rebase.get() instanceof RemotelyManager manager ? manager.boundSshController(host.hostId) : controller;
                ControllerBuilds builds = bound == null ? null : bound.controllerBuilds();
                SshUpdateCheck check = builds == null ? null : new SshUpdateCheck(bound, builds);
                application().execute(() -> {
                    connection = null;
                    if (!current()) {
                        pending.cancel();
                    } else if (failure instanceof Async.Cancellation) {
                        if (presentation == SshNotice.CONNECTING) {
                            presentation = SshNotice.CONNECTION;
                            notice.dismiss();
                        }
                        pending.cancel();
                    } else if (failure != null) {
                        if (canShowConnection()) {
                            ProfileRefusal refusal = ProfileRefusal.find(failure);
                            if (refusal != null) {
                                showProfileRefusal(refusal, bound != null && bound.desktopManaged());
                            } else if (failure instanceof DesktopManaged) {
                                showDesktopManagedUpdate();
                            } else if (failure instanceof ProfileRecoveryRequiresUpdate) {
                                presentation = SshNotice.UPDATE;
                                notice.show("SSH Controller Update Required", "Update The SSH Controller To Reconnect To Its Existing Servers. " + SSH_UPDATE_DETAIL,
                                        Notification.Type.WARN, false, "Update", null, () -> start(null));
                            } else if (check != null && check.current() && builds.updateAvailable()) {
                                checked = check;
                                presentation = SshNotice.OFFER;
                                notice.show("SSH Controller Connection Failed", NotificationDetails.describe(failure),
                                        Notification.Type.WARN, false, "Update Controller", failure, () -> start(builds));
                            } else {
                                presentation = SshNotice.CONNECTION;
                                notice.show("SSH Controller Connection Failed", NotificationDetails.describe(failure),
                                        Notification.Type.ERROR, false, null, failure, null);
                            }
                        }
                        pending.fail(failure);
                    } else {
                        if (check != null) observe(check);
                        if (presentation == SshNotice.CONNECTING) {
                            presentation = SshNotice.CONNECTION;
                            if (!controller.ready()) {
                                notice.show("SSH Servers Available", "Finish Workspace Setup In Remotely On " + host.name + ", Then Reconnect Here.",
                                        Notification.Type.WARN, false, "Reconnect", null, () -> connect(true));
                            } else if (notice.visible()) notice.show("SSH Controller Connected", "", Notification.Type.SUCCESS, false);
                        }
                        pending.complete(null);
                    }
                });
            });
            return pending;
        }

        private boolean canShowConnection() {
            return attempt == null && (presentation == SshNotice.CONNECTING || presentation == SshNotice.CONNECTION
                    || presentation == SshNotice.MANAGED_ON_HOST || !notice.visible());
        }

        private void showConnecting() {
            presentation = SshNotice.CONNECTING;
            notice.show("Connecting SSH Controller", "", Notification.Type.INFO, true);
        }

        private void offerUpdate() {
            if (attempt != null) return;
            if (Rebase.get() instanceof RemotelyManager manager) {
                DesktopSshController bound = manager.boundSshController(host.hostId);
                if (bound != null && bound.desktopManaged()) {
                    showDesktopManagedUpdate();
                    return;
                }
            }
            if (notice.visible() && presentation == SshNotice.UPDATE) return;
            presentation = SshNotice.UPDATE;
            notice.show("Update SSH Controller", SSH_UPDATE_DETAIL,
                    Notification.Type.WARN, false, "Update", null, () -> start(null));
        }

        private void showDesktopManagedUpdate() {
            if (notice.visible() && presentation == SshNotice.MANAGED_ON_HOST) return;
            presentation = SshNotice.MANAGED_ON_HOST;
            notice.show("Controller Update Managed On " + host.name, "On " + host.name + ", Open Remotely, Press F5 In That Window, And Choose Update.",
                    Notification.Type.WARN, false);
        }

        private void showProfileRefusal(ProfileRefusal refusal, boolean desktopManaged) {
            presentation = SshNotice.CONNECTION;
            String next = desktopManaged ? "Open Controller Recovery In Remotely On " + host.name + "."
                    : "Open Controller Recovery For " + host.name + " And Review Pending Work In The Original App.";
            String detail = switch (refusal.reason()) {
                case INVALID_ROOT -> "Check That The Saved Workspace Folder On " + host.name + " Is Available.";
                case ROOT_CONFLICT, PROFILE_CONFLICT -> "Review The Conflicting Workspace Folders. " + next;
                case PROFILE_REMOVING -> "Wait For The Host To Finish Removing This Workspace.";
                case PROFILE_FEATURES, PROFILE_HANDOFF -> "Finish Workspace Setup In The Original App. " + next;
                default -> "Review The Affected Server. " + next;
            };
            notice.show("SSH Workspace Needs Attention · " + host.name, detail, Notification.Type.WARN, false, "Reconnect", null, () -> connect(true));
        }

        private void observe(SshUpdateCheck check) {
            checked = check;
            ControllerBuilds builds = check.builds();
            if (attempt != null) return;
            if (!builds.updateAvailable()) {
                offered = null;
                if (notice.visible() && presentation == SshNotice.UPDATE && builds.desktopManaged()) showDesktopManagedUpdate();
                else if (presentation == SshNotice.OFFER) notice.dismiss();
                return;
            }
            if (builds.equals(offered)) return;
            offered = builds;
            if (notice.visible() && presentation == SshNotice.UPDATE) return;
            presentation = SshNotice.OFFER;
            notice.show("SSH Controller Connected · Update Available", SSH_UPDATE_DETAIL,
                    Notification.Type.WARN, false, "Update", null, () -> start(builds));
        }

        private boolean admits(ControllerBuilds expected) {
            SshUpdateCheck check = checked;
            return current() && (expected == null || check != null && expected.equals(check.builds()) && check.sameOwner());
        }

        private void start(ControllerBuilds expected) {
            if (attempt != null || !current()) return;
            presentation = SshNotice.UPDATE;
            if (!admits(expected)) {
                notice.paused("The SSH Controller Connection Changed. Retry To Check The Current Controller.", null, () -> start(null));
                return;
            }
            Object started = new Object();
            attempt = started;
            detail = "Waiting For Current Tasks To Finish Before Installing.";
            notice.updating(detail);
            readySshController(host, progress -> application().execute(() -> {
                if (!current() || attempt != started) return;
                detail = progress.message();
                notice.progress(detail, progress.percent());
            }), () -> attempt == started && admits(expected)).whenComplete((controller, failure) -> application().execute(() -> {
                if (!current() || attempt != started) return;
                attempt = null;
                if (failure == null) {
                    ControllerBuilds builds = controller.controllerBuilds();
                    if (builds != null && !builds.updateAvailable()) {
                        checked = new SshUpdateCheck(controller, builds);
                        offered = null;
                    }
                    notice.updated(detail);
                } else if (failure instanceof Async.Cancellation) {
                    notice.dismiss();
                } else {
                    Throwable cause = failure;
                    while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
                    DesktopSshController bound = Rebase.get() instanceof RemotelyManager manager ? manager.boundSshController(host.hostId) : null;
                    ControllerBuilds builds = bound == null ? null : bound.controllerBuilds();
                    ProfileRefusal refusal = ProfileRefusal.find(cause);
                    if (refusal != null) {
                        showProfileRefusal(refusal, bound != null && bound.desktopManaged());
                    } else if (cause instanceof DesktopManaged) {
                        showDesktopManagedUpdate();
                    } else if (builds != null && !builds.desktopManaged() && !builds.updateAvailable()) {
                        presentation = SshNotice.CONNECTION;
                        notice.show("SSH Controller Needs Reconnection", NotificationDetails.describe(cause),
                                Notification.Type.WARN, false, "Reconnect", failure, () -> connect(true));
                    } else {
                        notice.paused(NotificationDetails.describe(cause), cause instanceof UpdatePaused ? null : failure, () -> start(null));
                    }
                }
            }));
        }
    }

    private void showSshEnrollmentIssues(RemoteHost host, List<DesktopSshController.EnrollmentIssue> issues) {
        if (issues.isEmpty()) return;
        application().execute(() -> {
            if (closed) return;
            List<StorageRefused> repairs = issues.stream().map(DesktopSshController.EnrollmentIssue::cause)
                    .filter(StorageRefused.class::isInstance).map(StorageRefused.class::cast)
                    .filter(refusal -> !refusal.repairFolders().isEmpty()).toList();
            Notification.Builder notice = new Notification.Builder().type(Notification.Type.WARN);
            if (!repairs.isEmpty()) notice.action("Fix Folder Permissions", () -> confirmSshFolderRepair(host, repairs));
            if (issues.size() == 1) {
                var issue = issues.getFirst();
                boolean typedRecovery = ControllerRecovery.find(issue.cause()) != null;
                if (typedRecovery) notice.cause(issue.cause()).autoSlideOut(false);
                boolean recovery = typedRecovery || issue.cause() instanceof DesktopSshController.TransferRecovery;
                String message = recovery ? "SSH Server Needs Recovery" : "SSH Server Needs Attention";
                String detail = sshEnrollmentDetail(issue.cause(), Notification.actionFor(issue.cause()));
                notice.message(issue.server() + " · " + message)
                        .description(detail + "\n" + issue.folder())
                        .collapsedLines(1).build();
                return;
            }
            List<Notification.Item> items = issues.stream().map(issue -> {
                boolean typedRecovery = ControllerRecovery.find(issue.cause()) != null;
                Notification.Action action = typedRecovery ? Notification.actionFor(issue.cause()) : null;
                boolean recovery = typedRecovery || issue.cause() instanceof DesktopSshController.TransferRecovery;
                String detail = sshEnrollmentDetail(issue.cause(), action) + "\n" + issue.folder();
                return new Notification.Item(issue.server(), recovery ? "Needs Recovery" : "Could Not Connect", detail, 0, Notification.Type.WARN, action);
            }).toList();
            String detail = issues.size() + " Servers On " + host.name + " Could Not Connect. Open Details To See Which Ones.";
            if (items.stream().anyMatch(item -> item.action() != null)) notice.deduplicate(false).autoSlideOut(false);
            notice.message("SSH Servers Need Attention").description(detail).items(items).build();
        });
    }

    private static String sshEnrollmentDetail(Throwable failure, Notification.Action action) {
        if (action != null) return "Resolve The Interrupted Operation To Reconnect";
        ProfileRefusal refusal = ProfileRefusal.find(failure);
        if (refusal == null) return NotificationDetails.describe(failure);
        return switch (refusal.reason()) {
            case MEMBER_FOLDER, MEMBER_CONFLICT -> "Open Controller Recovery On The Host To Review This Server Folder";
            case MEMBER_HANDOFF -> "Finish Setting Up This Server In Its Original App, Then Reconnect";
            default -> refusal.getMessage();
        };
    }

    private void confirmSshFolderRepair(RemoteHost host, List<StorageRefused> repairs) {
        Screen screen = ScreenManager.getInstance().getCurrentScreen();
        if (closed || screen == null || !(Rebase.get() instanceof RemotelyManager manager)) return;
        PopupWidget.Builder builder = new PopupWidget.Builder("Fix SSH Folder Permissions").width(465);
        consentText(builder, "Remove Group Write Access From These Folders On " + host.name + ".", 435);
        repairs.stream().flatMap(repair -> repair.repairFolders().stream()).distinct()
                .forEach(folder -> consentText(builder, folder, 435));
        PopupWidget[] popup = new PopupWidget[1];
        builder.addTitleAction("Fix And Retry", () -> {
            popup[0].hide();
            manager.repairSshFolders(host, repairs).whenComplete((ignored, failure) -> application().execute(() -> {
                if (closed) return;
                if (failure != null) application().notify("SSH Folder Repair Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.WARN, failure);
                else new Notification.Builder().message("SSH Folder Permissions Repaired")
                        .description("Retrying Server Connection On " + host.name).type(Notification.Type.SUCCESS).build();
            }));
        }, PopupWidget.TitleActionRole.PRIMARY);
        popup[0] = builder.build();
        screen.addDrawableChild(popup[0]);
        popup[0].show();
    }

    private Async<DesktopSshController> readySshController(RemoteHost host, Consumer<InstallationProgress> progress) {
        return readySshController(host, progress, null).whenComplete((controller, failure) -> {
            if (failure == null) checkSshUpdate(host, controller);
        });
    }

    private Async<DesktopSshController> readySshController(RemoteHost host, Consumer<InstallationProgress> progress, BooleanSupplier updateAdmitted) {
        boolean update = updateAdmitted != null;
        return connectSshHost(host).thenCompose(ignored -> {
            if (closed || !(Rebase.get() instanceof RemotelyManager manager)) {
                return Async.failed(new IllegalStateException("Controller Services Are Unavailable"));
            }
            if (update && !updateAdmitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
            return JvmAsyncBridge.fromFuture(manager.readySshController(host, update,
                    () -> update ? CompletableFuture.completedFuture(updateAdmitted.getAsBoolean()) : confirmControllerUpdate(host),
                    progress == null ? null : (message, percent) -> progress.accept(new InstallationProgress(message, percent)),
                    issues -> showSshEnrollmentIssues(host, issues)));
        });
    }

    private Async<Void> connectSshHost(RemoteHost host) {
        SSHManager ssh = host.getExistingSshManager();
        return ssh != null && ssh.captureConnection().current() ? Async.completed(null) : testRemoteHost(host);
    }

    private CompletableFuture<Instance> installSshPack(RemoteHost host, ContentModels.PackInstall selection, String title, String artwork) {
        return JvmAsyncBridge.toFuture(readySshController(host, null).thenCompose(controller ->
                JvmAsyncBridge.fromFuture(controller.installPack(selection, title, artwork))));
    }

    private Async<Void> restoreControllerConsent(RemoteHost remoteHost, boolean install, ControllerBackupManager.Restore restore, Consumer<ControllerScope> bound) {
        Async<Void> result = Async.pending();
        testRemoteHost(remoteHost).whenComplete((ignored, failure) -> {
            if (failure != null) { result.fail(failure); return; }
            application().execute(() -> {
                try {
                    if (!(Rebase.get() instanceof RemotelyManager manager)) throw new IllegalStateException("Controller Services Are Unavailable");
                    DesktopSshController controller = manager.sshController(remoteHost, ignoredProgress -> { });
                    manager.requireRestore(restore);
                    String home = remoteHost.getExistingSshManager().getHome();
                    RemotePath root = home == null || home.isBlank() ? null : RemotePath.of(home).resolve("remotely/instances");
                    if (restore.profileRoot() != null) root = RemotePath.of(restore.profileRoot());
                    TextInputWidget folder = new TextInputWidget.Builder().size(18, 18).text(root == null ? "" : root.asString()).placeholder("Folder Containing Saved Servers").build();
                    PopupWidget[] popup = new PopupWidget[1];
                    boolean[] submitted = {false};
                    PopupWidget.Builder builder = new PopupWidget.Builder("Choose Server Folder")
                            .width(340).setResizable(false).onClose(() -> { if (!submitted[0]) result.fail(new ControllerBackupManager.SetupCancelled()); })
                            .addRow("Server Folder", folder);
                    builder.addTitleAction("Continue", () -> {
                        RemotePath selected;
                        try {
                            selected = RemotePath.of(folder.getText());
                            if (install) manager.requireRestoreInstall(restore);
                            else manager.requireRestore(restore);
                            manager.restoreFolder(restore, selected);
                        } catch (RuntimeException problem) { result.fail(problem); popup[0].hide(); return; }
                        submitted[0] = true;
                        popup[0].hide();
                        CompletableFuture<Void> setup = install ? controller.prepareRestoreInstall(restore).thenCompose(prepared -> {
                            boolean retire = "LEGACY".equals(prepared.legacy().state());
                            CompletableFuture<Boolean> approval = retire ? confirmControllerUpdate(remoteHost) : CompletableFuture.completedFuture(true);
                            return approval.thenCompose(approved -> {
                                if (!approved) return CompletableFuture.failedFuture(new ControllerBackupManager.SetupCancelled());
                                manager.requireRestoreInstall(restore);
                                return controller.activateRestore(prepared, retire, selected, restore, bound, Instant.now().plusSeconds(300));
                            });
                        }) : controller.connectRestore(selected, restore, bound, false, Instant.now().plusSeconds(300));
                        JvmAsyncBridge.fromFuture(setup).whenComplete((value, problem) -> { if (problem == null) result.complete(null); else result.fail(problem); });
                    }, PopupWidget.TitleActionRole.PRIMARY);
                    popup[0] = builder.build();
                    Screen screen = ScreenManager.getInstance().getCurrentScreen();
                    if (screen == null) throw new IllegalStateException("Open The Server Manager First");
                    screen.addDrawableChild(popup[0]);
                    popup[0].show();
                } catch (RuntimeException problem) { result.fail(problem); }
            });
        });
        return result;
    }

    private CompletableFuture<Boolean> confirmControllerUpdate(RemoteHost host) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        application().execute(() -> {
            Screen current = ScreenManager.getInstance().getCurrentScreen();
            if (closed || current == null) { result.complete(false); return; }
            PopupWidget[] popup = new PopupWidget[1];
            popup[0] = new PopupWidget.Builder("Update Controller").width(340).setResizable(false)
                    .onClose(() -> result.complete(false))
                    .addRow("", new MountableButtonWidget.Builder(host.name)
                            .description("Stop The Existing Controller Before Updating").build())
                    .addTitleAction("Stop And Update", () -> { result.complete(true); popup[0].hide(); }, PopupWidget.TitleActionRole.DESTRUCTIVE)
                    .build();
            current.addDrawableChild(popup[0]);
            popup[0].show();
        });
        return result;
    }

    @Override
    public Async<ServerScreenHost.HostView> testAndSaveRemoteHost(ServerScreenHost.RemoteHostDraft draft) {
        if (draft == null || draft.id() != null && !draft.id().isBlank()) {
            return saveRemoteHost(draft);
        }
        if (draft.name().isBlank() || draft.address().isBlank()) {
            return Async.failed(new IllegalArgumentException("Host Name And Address Are Required"));
        }
        try {
            InstanceManager instances = Rebase.get().getInstanceManager();
            RemoteHost remoteHost = new RemoteHost();
            applyRemoteHostDraft(remoteHost, draft, true);
            return testRemoteHost(remoteHost).thenApply(ignored -> {
                remoteHost.commitTemporaryCredentials();
                instances.addRemoteHost(remoteHost);
                return toHostView(remoteHost);
            });
        } catch (RuntimeException exception) {
            return Async.failed(exception);
        }
    }

    @Override
    public Async<ServerScreenHost.HostView> saveRemoteHost(ServerScreenHost.RemoteHostDraft draft) {
        if (draft == null || draft.name().isBlank() || draft.address().isBlank()) {
            return Async.failed(new IllegalArgumentException("Host Name And Address Are Required"));
        }
        try {
            InstanceManager instances = Rebase.get().getInstanceManager();
            RemoteHost remoteHost = draft.id().isBlank() ? new RemoteHost() : findHostById(instances, draft.id());
            if (remoteHost == null) {
                remoteHost = new RemoteHost();
            }
            forgetSshControllerStatus(remoteHost.hostId);
            applyRemoteHostDraft(remoteHost, draft, false);
            if (draft.id().isBlank()) {
                instances.addRemoteHost(remoteHost);
            } else {
                instances.updateRemoteHost(remoteHost);
            }
            return Async.completed(toHostView(remoteHost));
        } catch (RuntimeException exception) {
            return Async.failed(exception);
        }
    }

    private static void applyRemoteHostDraft(RemoteHost remoteHost, ServerScreenHost.RemoteHostDraft draft, boolean temporaryCredentials) {
        remoteHost.name = draft.name();
        remoteHost.setIp(draft.address());
        remoteHost.setType(draft.type());
        remoteHost.setUser(draft.user());
        remoteHost.setPort(draft.port() <= 0 ? (remoteHost.isPanelHost() ? 443 : 22) : draft.port());
        remoteHost.setAuthMode(draft.authMode());
        remoteHost.setHomePath(remoteHost.isPanelHost() ? null : draft.homePath());
        if (remoteHost.isPanelHost()) {
            if (draft.apiKey().isBlank() && (remoteHost.getApiKey() == null || remoteHost.getApiKey().isBlank())) {
                throw new IllegalArgumentException("API Key Cannot Be Empty");
            }
            if (!draft.apiKey().isBlank()) {
                if (temporaryCredentials) remoteHost.setTemporaryApiKey(draft.apiKey());
                else remoteHost.setApiKey(draft.apiKey());
            }
            if (!draft.password().isBlank()) {
                if (temporaryCredentials) remoteHost.setTemporaryPassword(draft.password());
                else remoteHost.setPassword(draft.password());
            }
            remoteHost.setKeyPath("");
            remoteHost.setInstanceRegistryPath(null);
            return;
        }
        if (!draft.password().isBlank()) {
            if (temporaryCredentials) remoteHost.setTemporaryPassword(draft.password());
            else remoteHost.setPassword(draft.password());
        }
        remoteHost.setKeyPath(draft.keyPath());
        if (!draft.keyPassphrase().isBlank()) {
            if (temporaryCredentials) remoteHost.setTemporaryKeyPassphrase(draft.keyPassphrase());
            else remoteHost.setKeyPassphrase(draft.keyPassphrase());
        }
        remoteHost.setInstanceRegistryPath(draft.registryPath());
    }

    @Override
    public boolean supportsWebHostPairing() { return true; }

    @Override
    public Async<WebHostPairing> prepareWebHostPairing(HostView view) {
        return Async.supplyAsync(() -> {
            ReStudio studio = ReStudio.getInstance();
            ReStudio.ApiSession session = studio == null ? null : studio.apiSession();
            if (session == null || studio.isImpersonating()) throw new SecurityException("Sign In To Your ReStudio Account To Pair This Host");
            ReStudioEnvironment environment = studio.getEnvironment();
            if (environment == ReStudioEnvironment.LOCAL || !environment.apiUrl().equals(session.endpoint())) {
                throw new IllegalStateException("Pairing Requires The Production Or Development ReStudio Environment");
            }

            RemoteHost host = findHost(view);
            if (closed || host == null || !"SSH".equalsIgnoreCase(host.getType()) || !view.address().equals(host.getIp())
                    || !view.user().equals(Objects.toString(host.getUser(), "")) || view.port() != host.getPort()) {
                throw new IllegalStateException("Reopen The Saved SSH Host Settings Before Pairing");
            }
            TerminalHost saved = terminalHost(host);
            SSHManager ssh = host.getExistingSshManager();
            SshControllerConnection peer = ssh == null ? null : ssh.controllerConnection().orElse(null);
            if (peer == null) throw new IllegalStateException("Choose Connect Controller In The Saved SSH Host Settings First");
            BooleanSupplier current = () -> !closed && ReStudio.getInstance() == studio && !studio.isImpersonating()
                    && environment == studio.getEnvironment() && session.equals(studio.apiSession())
                    && findHost(view) == host && saved.current(host) && host.getExistingSshManager() == ssh
                    && ssh.controllerConnection().orElse(null) == peer;

            String username = Objects.toString(studio.getUsername(), "");
            String name = firstNonBlank(studio.getDisplayName(), username, studio.getEmail(), session.userId());
            String account = username.isBlank() || name.equals(username) ? name : name + " (@" + username + ")";
            String service = environment == ReStudioEnvironment.DEVELOPMENT ? "Development" : "Production";
            if (!current.getAsBoolean()) throw new SecurityException("The Saved SSH Host Or Signed In Account Changed");
            return new WebHostPairing(account, service, approveRoot -> pairWebHost(studio, environment, peer, current, approveRoot));
        });
    }

    private Async<Void> pairWebHost(ReStudio studio, ReStudioEnvironment environment, SshControllerConnection peer,
                                    BooleanSupplier current, boolean approveRoot) {
        if (!current.getAsBoolean()) return Async.failed(new SecurityException("The Saved SSH Host Or Signed In Account Changed"));
        return peer.directPairing(environment, () -> {
            if (!current.getAsBoolean()) throw new IOException("The Saved SSH Host Or Signed In Account Changed");
        }).thenCompose(pairing -> pairing.setupProof().thenCompose(proof -> {
            if (!current.getAsBoolean()) throw new SecurityException("The Saved SSH Host Or Signed In Account Changed");
            String device = webPairingId(proof, "deviceId");
            String key = webPairingText(proof, "publicKey");
            if (!key.matches("[A-Za-z0-9_-]{59}")) throw new IllegalStateException("The Controller Setup Proof Is Invalid");
            JsonObject request = new JsonObject();
            request.addProperty("deviceId", device);
            request.addProperty("publicKey", key);
            if (!pairing.address().isEmpty()) request.addProperty("address", pairing.address());
            return studio.getApi().async().communityRequest("POST", "/controller-device/direct/pair", request.toString(), current)
                    .thenCompose(reply -> configureWebHost(reply, device, pairing, current, approveRoot));
        }).exceptionallyCompose(failure -> {
            if (failure instanceof Async.Cancellation) return Async.failed(failure);
            return Async.failed(new IllegalStateException(webPairingFailure(failure, pairing.requiresUpdateForManagedSetup())));
        })).exceptionallyCompose(failure -> {
            if (failure instanceof IllegalStateException || failure instanceof Async.Cancellation) return Async.failed(failure);
            return Async.failed(new IllegalStateException(webPairingFailure(failure, false)));
        });
    }

    private Async<Void> configureWebHost(String reply, String device, SshControllerConnection.DirectPairing pairing,
                                         BooleanSupplier current, boolean approveRoot) {
        if (!current.getAsBoolean()) return Async.failed(new SecurityException("The Saved SSH Host Or Signed In Account Changed"));
        String attempt;
        String ticket;
        long expires;
        try {
            JsonObject issued = JsonParser.parseString(reply).getAsJsonObject();
            attempt = webPairingId(issued, "attemptId");
            ticket = webPairingText(issued, "ticket");
            var expiry = issued.getAsJsonPrimitive("expiresAt");
            if (!ticket.matches("[A-Za-z0-9_-]{43}") || !expiry.isNumber()) throw new IllegalArgumentException();
            expires = Long.parseLong(expiry.getAsString());
        } catch (RuntimeException invalid) {
            return Async.failed(new IllegalStateException("ReStudio Returned An Invalid Pairing Approval"));
        }
        if (expires <= System.currentTimeMillis()) return Async.failed(new IllegalStateException("Pairing Approval Expired. Try Again"));
        return pairing.configure(attempt, ticket, approveRoot, () -> {
            if (!current.getAsBoolean()) throw new IOException("The Saved SSH Host Or Signed In Account Changed");
            if (expires <= System.currentTimeMillis()) throw new IOException("Pairing Approval Expired. Try Again");
        }).thenApply(registration -> {
            if (!current.getAsBoolean()) throw new SecurityException("The Saved SSH Host Or Signed In Account Changed");
            if (!device.equals(webPairingId(registration, "deviceId"))) throw new SecurityException("The Controller Returned A Different Device Identity");
            return null;
        });
    }

    private static String webPairingText(JsonObject object, String field) {
        var value = object.get(field);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }

    private static String webPairingId(JsonObject object, String field) {
        String id = webPairingText(object, field);
        try {
            if (UUID.fromString(id).toString().equals(id)) return id;
        } catch (IllegalArgumentException ignored) { }
        throw new IllegalStateException("The Pairing Device Or Attempt Identity Is Invalid");
    }

    private static String webPairingFailure(Throwable failure, boolean legacy) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String detail = cause instanceof SSHManager.CommandFailed command ? command.detail() : Objects.toString(cause.getMessage(), "");
            if (detail.startsWith("Direct Controller Configuration Or TLS Files Are Missing")) {
                return legacy ? "Update The SSH Controller Before Pairing" : "Managed Certificate Setup Requires An IPv4 Connection Or Configured TLS";
            }
            if (detail.contains("Managed Controller Certificates Are Unavailable")) return "Managed Controller Certificates Are Unavailable In This ReStudio Environment";
            if (detail.startsWith("Controller Owner Changed Before Direct Configuration")) return "The SSH Controller Changed Before Pairing. Reconnect And Try Again";
            if (detail.startsWith("The Resident Controller Bootstrap Changed")) return "Update The SSH Controller Before Pairing";
            if (detail.startsWith("The Saved SSH Host Or Signed In Account Changed") || detail.startsWith("The SSH Controller Changed Before Pairing")
                    || detail.startsWith("The Controller Pairing Capability Could Not Be Confirmed") || detail.startsWith("The Controller Setup Proof Is Invalid")
                    || detail.startsWith("ReStudio Returned An Invalid Pairing Approval") || detail.startsWith("The Controller Returned A Different Device Identity")
                    || detail.startsWith("Controller Certificate Setup Is Already Running Or Requires Recovery") || detail.startsWith("Controller Certificate DNS Challenge Did Not Propagate")
                    || detail.startsWith("Managed Controller Certificate Configuration Requires Recovery") || detail.startsWith("Managed Controller Certificate Endpoint Changed")) return detail;
            if (detail.startsWith("Direct Controller Configuration Is Invalid") || detail.startsWith("Direct Controller TLS")
                    || detail.startsWith("Direct Controller Certificate")) return "The Controller's Trusted TLS Configuration Is Invalid";
            if (detail.startsWith("Direct Controller Environment Changed")) return "The Controller's TLS Endpoint Is Configured For A Different ReStudio Environment";
            if (detail.startsWith("Direct Controller Enrollment Was Rejected")) return "The Controller Rejected Enrollment For This ReStudio Account";
            if (detail.startsWith("Direct Controller Endpoint Could Not Start")) return "The Controller Could Not Start Or Register Its Web Endpoint";
            if (detail.startsWith("Controller Update Required")) return "Update The SSH Controller Before Pairing";
            if (detail.startsWith("Pairing Approval Expired")) return "Pairing Approval Expired. Try Again";
            if (cause == cause.getCause()) break;
        }
        return "The Controller Could Not Confirm Web Pairing. Check Its Connection And Try Again";
    }

    private Async<Void> testRemoteHost(RemoteHost remoteHost) {
        if (remoteHost.isPanelHost()) {
            return client.getPanelServerProvider().listServers(remoteHost).thenApply(ignored -> null);
        }
        return JvmAsyncBridge.fromFuture(CompletableFuture.runAsync(() -> {
            try {
                if (!remoteHost.getSshManager().connect()) {
                    throw new IllegalStateException("Remote Host Connection Failed");
                }
            } catch (IOException exception) {
                throw new CompletionException(exception);
            }
        }));
    }

    @Override
    public void openImportExplorer(Screen current, ServerScreenHost.HostView view, ServerModels.ClientServerView server) {
        RemoteHost remoteHost = findHost(view);
        if (remoteHost == null) {
            if (view == null) openImportPicker(current, null, RemotePath.of(DesktopRemotelyPaths.appDir().toString()), null);
            else application().notify("Server Import Unavailable", "The Selected Host Is Unavailable", ReSyncNotificationLevel.WARN);
            return;
        }
        if (remoteHost.isPanelHost()) {
            Instance selected = resolveRemoteInstance(remoteHost, server);
            if (selected == null) {
                application().notify("Server Import Unavailable", "Select A Server First", ReSyncNotificationLevel.WARN);
                return;
            }
            openRemoteImportExplorer(current, remoteHost, selected);
            return;
        }
        openRemoteImportExplorer(current, remoteHost, null);
    }

    @Override
    public Async<Void> setServerPower(RemotelyServerApi api, ServerModels.ClientServerView server, String signal) {
        if (CollaborationComposition.isGuest(server)) return capabilities(server).setPower(server, signal);
        Instance instance = resolve(server);
        if (instance != null) return DesktopServerUiCapabilities.desktop().setPower(instance, signal);
        if (isSshView(server)) return Async.failed(new IllegalStateException("The Saved SSH Server Is Unavailable"));
        return ServerScreenHost.super.setServerPower(api, server, signal);
    }

    @Override
    public Async<Void> repairServer(ServerModels.ClientServerView server, String repair) {
        Instance instance = resolve(server);
        if (instance == null) {
            return Async.failed(new IllegalStateException("Server Is Unavailable"));
        }
        String normalized = repair == null ? "" : repair.trim().toLowerCase(Locale.ROOT);
        return isSshInstance(instance) ? readySshServer(instance).thenCompose(ignored -> repairServer(instance, normalized)) : repairServer(instance, normalized);
    }

    private Async<Void> repairServer(Instance instance, String normalized) {
        return switch (normalized) {
            case "eula" -> {
                String previous = instance.getServerProperties().getProperty("eula");
                instance.getServerProperties().setProperty("eula", "true");
                yield JvmAsyncBridge.fromFuture(instance.saveServerProperties()).exceptionallyCompose(failure -> {
                    if (previous == null) instance.getServerProperties().remove("eula");
                    else instance.getServerProperties().setProperty("eula", previous);
                    return Async.<Void>failed(failure);
                });
            }
            case "server-jar" -> {
                Notification notification = new Notification.Builder().message("Downloading Server Jar...").type(Notification.Type.INFO).loading(true).build();
                ControllerUiAccess access = jvmSettingsAccess(instance);
                if (access == null) yield JvmAsyncBridge.fromFuture(new InstanceFactory().downloadMissingServerJar(instance, notification));
                yield repairManagedStartup(instance, access, true, notification).whenComplete((ignored, failure) -> application().execute(() -> {
                    if (failure == null) notification.update().message("Server Jar Installed").description(instance.getName())
                            .type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
                    else notification.update().message("Server Jar Installation Failed").description(NotificationDetails.describe(failure))
                            .type(Notification.Type.ERROR).cause(failure).loading(false).autoSlideOut(true).commit();
                }));
            }
            case "start-script" -> {
                ControllerUiAccess access = jvmSettingsAccess(instance);
                yield access == null ? JvmAsyncBridge.fromFuture(InstanceRepairer.createStartScript(instance)) : repairManagedStartup(instance, access, false, null);
            }
            default -> Async.failed(new IllegalArgumentException("Unknown Server Repair: " + normalized));
        };
    }

    private Async<Void> repairManagedStartup(Instance instance, ControllerUiAccess access, boolean reinstall, Notification notification) {
        ControllerSettingsClient settings = managedSettingsClient(access);
        return Async.supplyAsync(() -> managedSettingsTarget(instance, access)).thenCompose(target ->
                access.ready("settings").thenCompose(ignored -> settings.snapshot()).thenCompose(snapshot -> {
                    requireManagedSettingsTarget(target, snapshot.binding());
                    Change change = new Change(snapshot.revision(), snapshot.values(), snapshot.values(), true, reinstall);
                    return commitManagedSettings(access, settings, snapshot.binding(), change, notification).thenCompose(committed ->
                            mirrorManagedSettings(target, access, committed, new Instance(instance, snapshot.values().name()), Set.of(), null));
                }))
                .whenComplete((ignored, failure) -> settings.close());
    }

    @Override
    public Async<ServerHealth> serverHealth(ServerModels.ClientServerView server) {
        CollaborationGuestTarget guest = guest(server);
        if (guest != null) return guest.health();
        Instance instance = resolve(server);
        if (instance == null) {
            return Async.failed(new IllegalStateException("Server Is Unavailable"));
        }
        ControllerUiAccess access = instance.getBackend() == null ? null : instance.getBackend().getFeature(ControllerUiAccess.class).orElse(null);
        Async<Void> ready = access == null ? Async.completed(null) : access.ready("server-execution");
        return ready.thenCompose(ignored -> {
            if (access != null && (instance.getBackend() == null || instance.getBackend().getFeature(ControllerUiAccess.class).orElse(null) != access)) {
                return Async.failed(new SecurityException("Controller Source Changed"));
            }
            return JvmAsyncBridge.fromFuture(InstanceApi.of(instance).health().check());
        });
    }

    @Override
    public TerminalSessionProvider terminalProvider(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) return ServerScreenHost.super.terminalProvider(api, server);
        Instance instance = resolve(server);
        return instance == null ? null : new DesktopTerminalSessionProvider(instance);
    }

    @Override
    public ResourceContainerAdapter createResourceContainer(ReScreen host, Object value, ServerModels.ClientServerView server,
                                                            int x, int y, int width, int height) {
        ContentResourceUi shared = controllerResourceUi(value == null ? server : value);
        if (shared != null) return new CanonicalResourceContainerAdapter(new ResourceContainer(host, shared.provider(), x, y, width, height, InstanceResourceWidget::new, true));
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView target) instance = resolve(target);
        if (instance == null && server != null) instance = resolve(server);
        if (instance == null || !instance.isServer()) return null;
        ResourceContainer container = new ResourceContainer(host, new DesktopResourceContainerProvider(instance, pluginForwarding(instance)), x, y, width, height,
                InstanceResourceWidget::new, true);
        return new CanonicalResourceContainerAdapter(container);
    }

    @Override
    public ResourceForwarding serverResourceForwarding(Object value) {
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        return instance == null ? ResourceForwarding.none() : pluginForwarding(instance);
    }

    @Override
    public Async<List<ResourceContainerItem>> serverResources(Object value) {
        ContentResourceUi shared = controllerResourceUi(value);
        if (shared != null) return shared.provider().load(false);
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        return instance == null ? Async.completed(List.of()) : new DesktopResourceContainerProvider(instance, pluginForwarding(instance)).load(false);
    }

    @Override
    public ResourceMarketplaceProvider resourceSearchMarketplace(Object value) {
        ContentResourceUi shared = controllerResourceUi(value);
        if (shared != null) return shared.marketplace();
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        return value != null && instance == null ? null : JvmResourceMarketplaceAdapter.provider(instance, true);
    }

    @Override
    public ResourceBrowserContext resourceSearchContext(Object value, ResourceMarketplaceProvider marketplace) {
        ContentResourceUi shared = controllerResourceUi(value);
        if (shared != null) return shared;
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        return value != null && instance == null ? null : JvmResourceMarketplaceAdapter.context(instance, marketplace);
    }

    @Override
    public BackupStartSearch.Backend startBackups(ReScreen owner, Object value) {
        CollaborationGuestTarget shared = guest(value);
        if (shared != null) return BackupStartSearch.Backend.local(owner, shared::backupProvider, shared::active);
        Instance resolved = instance(value);
        if (resolved == null && value instanceof ServerModels.ClientServerView server) resolved = resolve(server);
        if (resolved == null) return ServerScreenHost.super.startBackups(owner, value);
        Instance target = resolved;
        return BackupStartSearch.Backend.local(owner, () -> new JvmBackupSettingsProvider(owner, target));
    }

    @Override
    public ResourceContainerProvider resourceSearchProvider(Object value) {
        ContentResourceUi shared = controllerResourceUi(value);
        if (shared != null) return shared.provider();
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        return instance == null ? null : new DesktopResourceContainerProvider(instance, pluginForwarding(instance));
    }

    private ResourceMarketplaceProviderAdapter controllerMarketplace() {
        if (controllerMarketplace == null) controllerMarketplace = new ResourceMarketplaceProviderAdapter(Rebase.get().getResourceProviders().stream()
                .filter(JvmAsyncResourceProviderAdapter.class::isInstance).map(JvmAsyncResourceProviderAdapter.class::cast).map(JvmAsyncResourceProviderAdapter::source).toList());
        return controllerMarketplace;
    }

    private ContentResourceUi controllerResourceUi(Object value) {
        CollaborationGuestTarget shared = guest(value);
        if (shared != null) return shared.controllerAvailable() ? shared.resources(controllerMarketplace()) : null;
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null || !instance.isServer() || instance.getBackend() == null) return null;
        ControllerUiAccess access = instance.getBackend().getFeature(ControllerUiAccess.class).orElse(null);
        if (access == null || access.owner(ContentService.FEATURE) == ControllerOwner.CLIENT) return null;
        ContentResourceUi ui = controllerResources.get(instance);
        ResourceForwarding forwarding = pluginForwarding(instance);
        if (ui != null && ui.forwarding() != forwarding) {
            ui.close();
            ui = null;
        }
        if (ui == null) {
            Instance selected = instance;
            ui = ContentResourceUi.controller(instance, () -> {
                if (closed || selected.getBackend() == null) throw new SecurityException("Controller Source Is Unavailable");
                return selected.getBackend().getFeature(ControllerUiAccess.class)
                        .orElseThrow(() -> new SecurityException("Controller Source Is Unavailable"));
            }, controllerMarketplace(), selected::getVersionId, selected::getServerSoftwareType, forwarding,
                    ScreenManager.getInstance().getHostActionHandler().persistentStore("controller.resources." + instance.getInstanceId()), Rebase.get().getConfigManager(), type -> {
                        ResourceType targetType = type == ResourceType.MOD && selected.shouldInstallModsAsPlugins() ? ResourceType.PLUGIN : type;
                        return new VersionDefaults(selected.getMinecraftVersion(), selected.getProviderLoaderTokens(targetType));
                    });
            controllerResources.put(instance, ui);
        }
        controllerResourceAccess.put(instance, access);
        ui.attach();
        return ui;
    }

    @Override
    public void openServerReProxySettings(Screen current, Object value) {
        ControllerProxySettings managed = controllerProxyUi(value);
        if (managed != null) { managed.open(current); return; }
        ReProxyTarget target = reProxyTarget(value);
        if (target == null) return;
        ReProxyServerSettingsController controller = new ReProxyServerSettingsController(this, value, target);
        SettingsScreen settings = SettingsScreen.createCached(current, target.name(), Map.of("ReProxy", controller::getSettings), () -> {}, controller::cleanup, "ReProxy");
        controller.owner(() -> settings);
        ScreenManager.getInstance().navigate(current, settings);
    }

    @Override
    public ReProxyAddresses reProxyAddresses(Object value) {
        ControllerProxySettings managed = controllerProxyUi(value);
        if (managed != null) return managed.addresses();
        ReProxyTarget target = reProxyTarget(value);
        return target == null ? null : ReProxyServerSettingsController.addresses(this, value, target);
    }

    public ControllerProxySettings managedProxyFor(Connection connection) {
        if (connection == null || connection.binding() == null || !"LOCAL".equals(connection.binding().kind())
                || connection.binding().instanceId() == null) return null;
        return controllerProxyUi(Rebase.get().getInstanceManager().getInstanceById(connection.binding().instanceId()));
    }

    private ControllerProxySettings controllerProxyUi(Object value) {
        CollaborationGuestTarget shared = guest(value);
        if (shared != null) return shared.controllerAvailable() && shared.capabilities().action("proxy.status").available() ? shared.proxySettings() : null;
        Instance instance = instance(value);
        if (instance == null && value instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null || instance.getBackend() == null) return null;
        ControllerUiAccess access = instance.getBackend().getFeature(ControllerUiAccess.class).orElse(null);
        if (access == null) return null;
        try { if (access.owner("proxy") == ControllerOwner.CLIENT) return null; }
        catch (IllegalStateException absent) { return null; }
        String account = hostedAccount();
        if (controllerProxyAccess.get(instance) != access || !Objects.equals(controllerProxyAccounts.get(instance), account)) {
            ControllerProxySettings old = controllerProxies.remove(instance);
            if (old != null) old.close();
            Instance selected = instance;
            BooleanSupplier active = () -> !closed && Objects.equals(account, hostedAccount()) && selected.getBackend() != null
                    && selected.getBackend().getFeature(ControllerUiAccess.class).orElse(null) == access;
            ControllerProxyClient proxy = new ControllerProxyClient(access.transport(), () -> new ControllerProxyClient.Lease(access.binding(), access.revision("proxy")));
            ControllerProxySettings ui = new ControllerProxySettings(selected.getName(), proxy, access.operations(), access::binding, () -> access.ready("proxy"), active,
                    action -> active.getAsBoolean() && access.owner("proxy") == ControllerOwner.SERVICE, ControllerClients.events(access.client()));
            ControllerProxySetup[] setup = new ControllerProxySetup[1];
            ReProxyTarget target = new ReProxyTarget(selected.getInstanceId(), selected.getName(), pluginGamePort(selected),
                    new Binding("", "LOCAL", access.binding().instanceId(), "", "", "", ""));
            Supplier<ControllerProxySetup> owner = () -> {
                if (setup[0] != null) return setup[0];
                CollaborationComposition composition = collaboration();
                if (composition == null || account.isBlank()) throw new IllegalStateException("Sign In To Set Up ReProxy");
                ServerCollaborationClient cloud = new ServerCollaborationClient(new ServerCollaborationClient.Transport() {
                    @Override public Async<String> request(String method, String path, String body) { return ReStudioCommunityProviders.current().collaborationRequest(method, path, body); }
                    @Override public Async<String> requestDrain(String path, String body, String proof) { return ReStudioCommunityProviders.current().collaborationDrainRequest(path, body, proof); }
                });
                setup[0] = new ControllerProxySetup(selected.getName(), access, proxy, controllerApproval(selected, access, composition, cloud), active);
                return setup[0];
            };
            DesktopReProxySettingsCapability capability = new DesktopReProxySettingsCapability(target, active, (connection, startApproved) ->
                    Async.supply(owner).thenCompose(selectedSetup -> selectedSetup.attach(connection, startApproved)).thenCompose(ignored -> ui.refresh()),
                    connection -> (setup[0] == null ? Async.<Void>completed(null) : setup[0].settle()).thenCompose(ignored -> ui.detach(connection.id())));
            ui.editor(new ReProxySettingsController(capability, target), connection ->
                    Async.supply(owner).thenCompose(selectedSetup -> selectedSetup.recoverRoute(connection)).thenCompose(ignored -> ui.refresh()));
            controllerProxyAccounts.put(instance, account);
            controllerProxyAccess.put(instance, access); controllerProxies.put(instance, ui);
        }
        return controllerProxies.get(instance);
    }

    private boolean isAttachedLocalServer(Instance instance) {
        return instance != null && instance.isServer() && isLocalInstance(instance) && !instance.getSettings().getProperty("reproxy.connectionId", "").isBlank();
    }

    public void closePluginForwarding() {
        if (pluginHostedApi != null) pluginHostedApi.removeNetworkChangeListener(pluginHostedChanged);
        pluginHostedApi = null;
        networkPluginForwarding.values().forEach(NetworkPluginForwarding::close);
        networkPluginForwarding.clear();
        pluginPorts.clear();
        pluginChanges = new NetworkPluginForwarding.Coordinator();
        if (pluginNetworks != null) pluginNetworks.removeListener(pluginNetworkListener);
        pluginNetworks = null;
        pluginForwarding.values().forEach(PluginForwarding::close);
        pluginForwarding.clear();
        pluginOwner = null;
    }

    private void clearPluginForwarding() {
        if (closed) return;
        ReStudio studio = ReStudio.getInstance();
        PluginOwner owner = pluginOwner(studio);
        if (owner.equals(pluginOwner)) return;
        closePluginForwarding();
        pluginOwner = owner;
        if (studio.isAuthenticated()) InstanceManager.getInstance().getAllInstances().stream().filter(this::isAttachedLocalServer)
                .forEach(instance -> pluginForwarding(instance).reconcile());
    }

    private ResourceForwarding pluginForwarding(Instance instance) {
        PluginForwarding forwarding = pluginConnection(instance);
        if (forwarding == null) return ResourceForwarding.none();
        if (client.getApiClient() instanceof ReStudioServerApi api && api != pluginHostedApi) {
            if (pluginHostedApi != null) pluginHostedApi.removeNetworkChangeListener(pluginHostedChanged);
            pluginHostedApi = api;
            api.addNetworkChangeListener(pluginHostedChanged);
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        if (manager != pluginNetworks) {
            if (pluginNetworks != null) pluginNetworks.removeListener(pluginNetworkListener);
            pluginNetworks = manager;
            if (manager != null) manager.addListener(pluginNetworkListener);
        }
        NetworkPluginForwarding known = networkPluginForwarding.get(forwarding.access().serverKey());
        if (known != null && known.connection() != forwarding) {
            networkPluginForwarding.remove(forwarding.access().serverKey(), known);
            known.close();
        }
        return networkPluginForwarding.computeIfAbsent(forwarding.access().serverKey(), ignored ->
                new NetworkPluginForwarding(forwarding, () -> pluginNetwork(instance), pluginChanges));
    }

    private PluginForwarding pluginConnection(Instance instance) {
        ReStudio studio = ReStudio.getInstance();
        PluginOwner owner = pluginOwner(studio);
        if (!owner.equals(pluginOwner)) {
            closePluginForwarding();
            pluginOwner = owner;
        }
        String localKey = "local:" + instance.getInstanceId();
        PluginForwarding known = pluginForwarding.get(localKey);
        boolean local = isLocalInstance(instance);
        if (known != null && (!local || !known.authorityStamp().equals(studio.getUserId() + ":" + localKey + ":" + Path.of(instance.getPath()).toAbsolutePath().normalize()))) {
            pluginForwarding.remove(localKey);
            known.close();
        }
        if (local) return pluginForwarding.computeIfAbsent(localKey, ignored -> new PluginForwarding(new JvmPluginAccess(instance, () -> pluginGamePort(instance))));
        if (instance.getBackendConfig() != null && "SSH".equalsIgnoreCase(instance.getBackendConfig().type)) {
            String key = "ssh:" + instance.getInstanceId();
            ControllerUiAccess controller = sshProxyAccess(instance);
            PluginForwarding cached = pluginForwarding.get(key);
            if (cached != null && cached.access() instanceof SshPluginAccess ssh && (!ssh.currentLocation()
                    || (controller != null) != (ssh.ports() == PluginForwarding.Access.Ports.RELAY))) {
                pluginForwarding.remove(key, cached);
                cached.close();
            }
            return pluginForwarding.computeIfAbsent(key, ignored -> new PluginForwarding(new SshPluginAccess(instance, () -> pluginGamePort(instance),
                    controller == null ? null : sshPluginRelay(instance, controller, owner))));
        }
        String identifier = restudioIdentifier(instance);
        return identifier.isBlank() ? null : hostedPluginConnection(identifier, instance.getName(), observedPort(instance, 25565));
    }

    private ControllerUiAccess sshProxyAccess(Instance instance) {
        if (instance.getBackend() == null) return null;
        ControllerUiAccess access = instance.getBackend().getFeature(ControllerUiAccess.class).orElse(null);
        if (access == null) return null;
        try { return access.owner("proxy") == ControllerOwner.SERVICE ? access : null; }
        catch (IllegalStateException unavailable) { return null; }
    }

    private SshPluginAccess.Relay sshPluginRelay(Instance instance, ControllerUiAccess access, PluginOwner owner) {
        return new SshPluginAccess.Relay() {
            @Override public boolean current() {
                return !closed && owner.equals(pluginOwner(ReStudio.getInstance())) && sshProxyAccess(instance) == access;
            }

            @Override public ReProxyTarget target() {
                return new ReProxyTarget(instance.getInstanceId(), instance.getName(), pluginGamePort(instance),
                        new Binding("", "LOCAL", access.binding().instanceId(), "", "", "", ""));
            }

            @Override public Async<Connection> selected() {
                return settings(ControllerProxySettings::selection).thenCompose(state -> {
                    ReProxyTarget target = target();
                    if (state.connectionId().isBlank()) return ReProxyManager.serverSummary().thenApply(summary -> {
                        List<Connection> matches = summary.connections().stream().filter(connection -> target.matches(connection.binding())
                                && "STOPPED".equals(connection.desiredState())).toList();
                        return matches.size() == 1 ? matches.getFirst() : null;
                    });
                    return ReProxyManager.serverRead(api -> api.connection(state.connectionId())).thenApply(connection -> {
                        if (!current() || !target.matches(connection.binding()) || !state.bindingId().equals(connection.binding().id())) {
                            throw new SecurityException("The Selected Server Connection Changed");
                        }
                        return connection;
                    });
                });
            }

            @Override public Async<Void> reconcile(Connection connection) {
                return applyRoute(connection, false);
            }

            @Override public Async<Void> reconcilePending(Operation operation) {
                return applyRoute(operation.connection(), true);
            }

            private Async<Void> applyRoute(Connection connection, boolean pendingOwned) {
                if (!"ENABLED".equals(connection.desiredState())) return Async.completed(null);
                return settings(ui -> ui.selection().thenCompose(state -> {
                    if (!current() || !connection.id().equals(state.connectionId()) || !connection.binding().id().equals(state.bindingId())) {
                        return Async.failed(new SecurityException("The Selected Server Connection Changed"));
                    }
                    return pendingOwned ? ui.reconcile(connection, false) : ui.restoreRoute(connection);
                }));
            }

            private <T> Async<T> settings(Function<ControllerProxySettings, Async<T>> action) {
                Async<T> result = Async.pending();
                application().execute(() -> {
                    try {
                        if (!current()) throw new Async.Cancellation();
                        ControllerProxySettings ui = controllerProxyUi(instance);
                        if (ui == null) throw new IllegalStateException("The Server ReProxy Controller Is Unavailable");
                        action.apply(ui).whenComplete((value, failure) -> {
                            if (!current()) result.fail(new Async.Cancellation());
                            else if (failure == null) result.complete(value);
                            else result.fail(failure);
                        });
                    } catch (RuntimeException failure) { result.fail(failure); }
                });
                return result;
            }
        };
    }

    private PluginForwarding hostedPluginConnection(String identifier, String name, int port) {
        ReStudio studio = ReStudio.getInstance();
        PluginOwner owner = pluginOwner(studio);
        return pluginForwarding.computeIfAbsent("reactor:" + identifier, ignored -> new PluginForwarding(new HostedPluginAccess(identifier, name,
                port, owner.api().async()::communityRequest,
                () -> studio.isAuthenticated() && owner.equals(pluginOwner(ReStudio.getInstance())))));
    }

    private static PluginOwner pluginOwner(ReStudio studio) {
        return new PluginOwner(studio, studio.getApi(), studio.getEnvironment(), studio.getUserId(), studio.getSessionId());
    }

    private int pluginGamePort(Instance instance) {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        String networkId = instance.getNetworkId();
        if (networkId == null || networkId.isBlank()) {
            if (manager != null && manager.getNetworkForInstance(instance.getInstanceId()).isPresent()) {
                throw new IllegalStateException("Network Server Binding Needs Recovery");
            }
            return observedPort(instance, 25565);
        }
        NetworkDefinition network = manager == null ? null : manager.getNetwork(networkId).orElse(null);
        if (network == null || network.revision() != instance.getNetworkRevision()) {
            throw new IllegalStateException("Network Server Binding Needs Recovery");
        }
        PluginPort admitted = pluginPorts.get(instance.getInstanceId());
        if (admitted != null && admitted.network() == network && admitted.nodeId().equals(instance.getNetworkNodeId())) return admitted.port();
        NetworkMember member = network.members().stream().filter(value -> value.instanceId().equals(instance.getInstanceId())
                && value.nodeId().equals(instance.getNetworkNodeId())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Network Server Binding Needs Recovery"));
        int port = member.port();
        pluginPorts.put(instance.getInstanceId(), new PluginPort(network, member.nodeId(), port));
        return port;
    }

    private Async<NetworkPluginForwarding.Network> pluginNetwork(Instance instance) {
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        NetworkDefinition network = manager == null ? null : manager.getNetworkForInstance(instance.getInstanceId()).orElse(null);
        if (network != null) {
            Map<String, Instance> instances = new HashMap<>();
            InstanceManager.getInstance().getAllInstances().forEach(value -> instances.put(value.getInstanceId(), value));
            List<NetworkPluginForwarding.Member> members = network.members().stream().map(member -> {
                Instance target = member.isManaged() ? instances.get(member.instanceId()) : null;
                return new NetworkPluginForwarding.Member(member.instanceId(), member.routeName(), member.hostScope(), member.address(), member.port(), member.isProxy(),
                        target == null ? null : pluginConnection(target));
            }).toList();
            List<NetworkPluginForwarding.Member> hosts = instances.values().stream().filter(Instance::isServer).map(target ->
                    new NetworkPluginForwarding.Member(target.getInstanceId(), target.getName(), NetworkHostScope.resolve(target), "127.0.0.1", pluginGamePort(target), target.isProxyServer(), pluginConnection(target))).toList();
            List<NetworkPluginForwarding.Listener> listeners = new ArrayList<>();
            var summary = ReProxyManager.accountSummary();
            if (summary != null) {
                Map<String, Binding> bindings = new HashMap<>();
                summary.bindings().forEach(binding -> bindings.put(binding.id(), binding));
                for (Connection connection : summary.connections()) for (var endpoint : connection.endpoints()) {
                    if (!"UDP".equals(endpoint.protocol()) || !endpoint.enabled() || endpoint.target() == null) continue;
                    Binding binding = bindings.get(endpoint.target().bindingId());
                    Instance target = binding == null ? null : instances.get(binding.instanceId());
                    if (target != null) listeners.add(new NetworkPluginForwarding.Listener(target.getInstanceId(), NetworkHostScope.resolve(target), endpoint.target().port(), endpoint.id()));
                }
            }
            return Async.completed(new NetworkPluginForwarding.Network(network.networkId(), network.revision(), instance.getInstanceId(), members, false, hosts, listeners));
        }
        String id = restudioIdentifier(instance);
        if (id.isBlank()) return Async.completed(null);
        return hostedNetworkOverviewProvider().loadForServer(id).thenApply(state -> hostedPluginNetwork(state, id)).exceptionallyCompose(failure ->
                "Network Is Unavailable".equals(failure.getMessage()) ? Async.completed(null) : Async.failed(failure));
    }

    private NetworkPluginForwarding.Network hostedPluginNetwork(NetworkOverviewProvider.OverviewState state, String id) {
        NetworkDefinition network = state.network();
        if (network == null) return null;
        Map<String, NetworkOverviewProvider.ServerView> servers = new HashMap<>();
        state.servers().forEach(server -> servers.put(server.id(), server));
        List<NetworkPluginForwarding.Member> members = network.members().stream().map(member -> {
            NetworkOverviewProvider.ServerView server = servers.get(member.instanceId());
            String serverId = server == null ? "" : server.serverId();
            return new NetworkPluginForwarding.Member(serverId.isBlank() ? member.instanceId() : serverId, member.routeName(), member.hostScope(), member.address(), member.port(), member.isProxy(),
                    !member.isManaged() || serverId.isBlank() ? null : hostedPluginConnection(serverId, server.name(), server.port()));
        }).toList();
        return new NetworkPluginForwarding.Network(network.networkId(), network.revision(), id, members, true);
    }

    @Override
    public Async<TerminalObservation.Admission> terminalAdmission(Object target) {
        try {
            CollaborationGuestTarget guest = guest(target);
            if (guest != null) {
                Grant grant = guest.admittedGrant();
                TerminalPartition partition = TerminalPartition.guest(grant);
                var matcher = partition.matcher();
                BooleanSupplier current = () -> !closed && guest(target) == guest && guest.active()
                        && matcher.test(guest.admittedGrant());
                return Async.completed(admitTerminal(List.of("guest", guest.sessionId(), guest.id()), partition, current, changed -> {
                    guest.capabilities().addCapabilityListener(changed);
                    addInstanceChangeListener(changed);
                    return () -> {
                        guest.capabilities().removeCapabilityListener(changed);
                        removeInstanceChangeListener(changed);
                    };
                }));
            }
            if (CollaborationComposition.isGuest(target)) return Async.failed(new SecurityException("The Shared Session Has Ended"));
            if (target instanceof NewTerminalTargetProvider.Shell shell) return Async.completed(admitShell(shell));
            if (target instanceof String localId) {
                if (!(Rebase.get() instanceof RemotelyManager manager)) return Async.failed(new IllegalStateException("The Local Controller Is Unavailable"));
                return JvmAsyncBridge.fromFuture(manager.readyLocalProfile()).thenCompose(ignored -> {
                    try { return Async.completed(admitLocalShell(manager, localId)); }
                    catch (ControllerProjection.Unavailable pending) {
                        return manager.controller().projection().refresh().thenApply(value -> admitLocalShell(manager, localId));
                    }
                });
            }
            Instance selected = instance(target);
            if (selected == null && target instanceof ServerModels.ClientServerView view) selected = resolve(view);
            if (selected == null) return Async.failed(new IllegalStateException("The Registered Server Is Unavailable"));
            Instance instance = selected;
            Instance.Binding chosen = instance.catalogBinding();
            if (chosen == null) return Async.failed(new SecurityException("The Registered Server Has No Committed Identity"));
            if (isLocalInstance(instance)) {
                return localTerminal(instance).thenApply(server -> admitInstance(instance, chosen.metadata(), server.backend(), server.access(), server));
            }
            Async<ServerBackend> selectedBackend = isSshInstance(instance) ? readySshServer(instance) : Async.supplyAsync(instance::getBackend);
            return selectedBackend.thenCompose(backend -> {
                if (backend == null || closed) return Async.failed(new IllegalStateException("The Server Backend Is Unavailable"));
                ControllerUiAccess access = backend.getFeature(ControllerUiAccess.class).orElse(null);
                Async<Void> ready = access == null ? Async.completed(null) : access.ready("server-execution");
                return ready.thenApply(ignored -> admitInstance(instance, chosen.metadata(), backend, access, null));
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<DesktopControllerSession.TerminalServer> localTerminal(Instance instance) {
        if (closed || !registeredTerminal(instance, null) || !(Rebase.get() instanceof RemotelyManager manager)) {
            return Async.failed(new IllegalStateException("The Selected Local Server Changed"));
        }
        return JvmAsyncBridge.fromFuture(manager.readyLocalServer(instance));
    }

    private TerminalObservation.Admission admitLocalShell(RemotelyManager manager, String id) {
        ControllerBinding binding = manager.controller().profile().binding();
        TerminalPartition partition = controllerPartition("local-shell", binding);
        ControllerProjection projection = manager.controller().projection();
        BooleanSupplier current = () -> !closed && Rebase.get() == manager && !manager.controller().profile().removing()
                && binding.sameOwner(manager.controller().profile().binding());
        return admitTerminal(List.of("local-shell", binding.profileId(), id), partition, current, changed -> {
            projection.addChangeListener(changed);
            return () -> projection.removeChangeListener(changed);
        });
    }

    private TerminalObservation.Admission admitShell(NewTerminalTargetProvider.Shell shell) {
        InstanceManager instances = Rebase.get().getInstanceManager();
        RemoteHost host = findHostById(instances, shell.hostId());
        SSHManager ssh = host == null ? null : host.getExistingSshManager();
        if (host == null || ssh == null || !"SSH".equalsIgnoreCase(host.getType())) throw new IllegalStateException("Connect This SSH Host First");
        SSHManager.ConnectionBinding connection = ssh.captureConnection();
        TerminalHost source = terminalHost(host);
        TerminalPartition partition = TerminalPartition.selected("ssh-shell", source.identity());
        BooleanSupplier selected = () -> !closed && findHostById(instances, shell.hostId()) == host && source.current(host);
        BooleanSupplier current = () -> selected.getAsBoolean() && host.getExistingSshManager() == ssh && connection.current();
        return admitTerminal(List.of("ssh-shell", shell.hostId(), shell.id()), partition, selected, current, changed -> {
            AutoCloseable connected = ssh.observeConnections(event -> changed.run());
            addInstanceChangeListener(changed);
            return () -> { try { connected.close(); } finally { removeInstanceChangeListener(changed); } };
        });
    }

    private TerminalObservation.Admission admitInstance(Instance instance, Instance.Metadata chosen, ServerBackend backend,
                                                         ControllerUiAccess access, DesktopControllerSession.TerminalServer local) {
        if (instance.currentBackend() != backend) throw new SecurityException("The Selected Server Backend Changed");
        Instance.Binding committed = instance.catalogBinding();
        if (committed == null) throw new SecurityException("The Registered Server Has No Committed Identity");
        String id = chosen.id();
        String path = chosen.path();
        if (!id.equals(committed.metadata().id()) || !path.equals(committed.metadata().path()) || !Objects.equals(chosen.backend(), committed.metadata().backend())
                || !id.equals(instance.getInstanceId()) || !path.equals(instance.getPath())) throw new SecurityException("The Saved Terminal Target Changed");
        String connection = instance.backendStamp();
        if (local != null && (!connection.equals(local.backendStamp()) || !local.binding().equals(access.binding())
                || !local.featureRevision().equals(access.revision("server-execution")))) {
            throw new SecurityException("The Selected Server Connection Changed");
        }
        RemoteHost host = findHost(instance);
        TerminalHost sourceHost = host == null ? null : terminalHost(host);
        SSHManager ssh = host == null ? null : host.getExistingSshManager();
        SSHManager.ConnectionBinding sshConnection = ssh == null ? null : ssh.captureConnection();
        TerminalFeature terminal = backend.getFeature(TerminalFeature.class).orElse(null);
        if (terminal == null && !isLocalInstance(instance)) throw new UnsupportedOperationException("Terminal Attach Is Unavailable");
        if (isSshInstance(instance) && (access == null || connectedSshBackend(instance) != backend)) {
            throw new IllegalStateException("Connect This Server To Its Controller First");
        }
        String identifier = restudioBridgeInstances.entrySet().stream().filter(entry -> entry.getValue() == instance).map(Map.Entry::getKey).findFirst().orElse("");
        TerminalPartition partition;
        BooleanSupplier selected;
        if (!identifier.isBlank()) {
            ReStudio studio = ReStudio.getInstance();
            ReStudio.Authority authority = studio.authority();
            if (authority == null || !restudioBridgeViews.containsKey(identifier)) throw new SecurityException("The Admitted Server Inventory Changed");
            String endpoint = studio.getApi().getBaseUrl();
            BackendConfig config = instance.getBackendConfig();
            if (config == null || config.credentials == null) throw new SecurityException("The Admitted Server Source Is Unavailable");
            Map<String, String> source = restudioTerminalSource(config.credentials);
            if (source.get("uuid").isBlank()) throw new SecurityException("The Admitted Server Identity Is Unavailable");
            if (!sameRestudioTerminalSource(restudioBridgeViews.get(identifier), source)) throw new SecurityException("The Admitted Server Source Changed");
            partition = TerminalPartition.selected("hosted", List.of(endpoint, authority.userId(), authority.sessionId().toString(), identifier,
                    source.get("uuid"), source.get("host"), source.get("port"), source.get("user")));
            selected = () -> ReStudio.getInstance() == studio && studio.isAuthenticated() && studio.authority() != null
                    && authority.userId().equals(studio.authority().userId()) && authority.sessionId().equals(studio.authority().sessionId())
                    && endpoint.equals(studio.getApi().getBaseUrl()) && restudioBridgeInstances.get(identifier) == instance
                    && currentTerminalSource(instance.getBackendConfig(), "RESTUDIO", source)
                    && sameRestudioTerminalSource(restudioBridgeViews.get(identifier), source);
        } else if (access != null) {
            ControllerBinding binding = local == null ? access.binding() : local.binding();
            partition = controllerPartition("controller", binding);
            selected = () -> registeredTerminal(instance, host) && instance.currentBackend() != null
                    && instance.currentBackend().getFeature(ControllerUiAccess.class).map(value -> binding.sameOwner(value.binding())).orElse(false);
        } else {
            if (isLocalInstance(instance)) throw new IllegalStateException("The Registered Local Controller Is Unavailable");
            List<String> source = new ArrayList<>(sourceHost == null ? List.of() : sourceHost.identity());
            BackendConfig config = instance.getBackendConfig();
            String type = config == null ? "" : Objects.toString(config.type, "");
            source.add(type);
            source.add(id);
            source.add(path);
            Map<String, String> credentials = config == null || config.credentials == null ? Map.of() : config.credentials;
            Map<String, String> saved = new HashMap<>();
            for (String key : List.of("hostId", "host", "apiUrl", "panelUrl", "port", "user", "serverId", "identifier", "registryPath")) {
                String value = Objects.toString(credentials.get(key), "");
                source.add(value);
                saved.put(key, value);
            }
            Map<String, String> savedSource = Map.copyOf(saved);
            partition = TerminalPartition.selected("provider", source);
            selected = () -> registeredTerminal(instance, host) && currentTerminalSource(instance.getBackendConfig(), type, savedSource);
        }
        BooleanSupplier selection = () -> !closed && selected.getAsBoolean()
                && id.equals(instance.getInstanceId()) && path.equals(instance.getPath()) && (sourceHost == null || sourceHost.current(host));
        BooleanSupplier current = () -> selection.getAsBoolean() && instance.currentBackend() == backend && connection.equals(instance.backendStamp())
                && (access == null || backend.getFeature(ControllerUiAccess.class).orElse(null) == access)
                && (local == null || local.featureRevision().equals(access.revision("server-execution")))
                && backend.getFeature(TerminalFeature.class).orElse(null) == terminal
                && (sshConnection == null || host.getExistingSshManager() == ssh && sshConnection.current());
        List<String> key = List.of(partition.composition(), host == null ? "" : Objects.toString(host.hostId, ""), id);
        return admitTerminal(key, partition, selection, current, changed -> {
            Runnable observed = identifier.isBlank() ? changed : () -> application().execute(changed);
            addInstanceChangeListener(observed);
            addAuthStateListener(observed);
            instance.addBackendListener(observed);
            AutoCloseable controller = access == null ? () -> { } : access.observe(observed);
            AutoCloseable connected = ssh == null ? () -> { } : ssh.observeConnections(event -> observed.run());
            return () -> {
                try { controller.close(); }
                finally {
                    try { connected.close(); }
                    finally {
                        instance.removeBackendListener(observed);
                        removeInstanceChangeListener(observed);
                        removeAuthStateListener(observed);
                    }
                }
            };
        });
    }

    private boolean registeredTerminal(Instance instance, RemoteHost host) {
        InstanceManager instances = Rebase.get().getInstanceManager();
        if (host == null) return instances.getInstanceById(instance.getInstanceId()) == instance;
        if (findHostById(instances, host.hostId) != host) return false;
        List<Instance> saved = instances.getRemoteInstancesById(host, instance.getInstanceId());
        return saved.size() == 1 && saved.getFirst() == instance;
    }

    private static boolean currentTerminalSource(BackendConfig config, String type, Map<String, String> saved) {
        if (config == null || !type.equals(Objects.toString(config.type, ""))) return false;
        Map<String, String> credentials = config.credentials == null ? Map.of() : config.credentials;
        for (Map.Entry<String, String> entry : saved.entrySet()) {
            if (!entry.getValue().equals(Objects.toString(credentials.get(entry.getKey()), ""))) return false;
        }
        return true;
    }

    private record TerminalHost(String id, String type, String address, int port, String user, String registry) {
        private List<String> identity() { return List.of(id, type, address, Integer.toString(port), user, registry); }
        private boolean current(RemoteHost host) {
            return id.equals(host.hostId) && type.equals(host.getType()) && address.equals(host.getIp()) && port == host.getPort()
                    && user.equals(host.getUser()) && Objects.equals(registry, Objects.toString(host.getInstanceRegistryPath(), ""));
        }
    }

    private static TerminalHost terminalHost(RemoteHost host) {
        return new TerminalHost(Objects.toString(host.hostId, ""), Objects.toString(host.getType(), ""), Objects.toString(host.getIp(), ""),
                host.getPort(), Objects.toString(host.getUser(), ""), Objects.toString(host.getInstanceRegistryPath(), ""));
    }

    private static TerminalPartition controllerPartition(String composition, ControllerBinding binding) {
        ControllerAssociation association = binding.association();
        return TerminalPartition.selected(composition, List.of(binding.scope().serviceId(), binding.scope().epoch(), binding.scope().workspaceId(),
                binding.scope().requestNamespace(), binding.kind().name(), binding.profileId(), binding.instanceId(), association.state().name(),
                association.source().name(), association.kind().name(), association.resourceId(), association.sourceId(), association.ownerId()));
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
        BooleanSupplier admittedSelection = () -> {
            synchronized (DesktopServerHost.this) {
                TerminalObservation.Admission value = terminalAdmissions.get(key);
                if (value == null || !stamp.equals(value.stamp())) return false;
            }
            return terminalSelected(selection);
        };
        Function<Runnable, AutoCloseable> observe = changed -> invalidation.apply(() -> {
            if (!terminalSelected(selection)) synchronized (DesktopServerHost.this) {
                TerminalObservation.Admission value = terminalAdmissions.get(key);
                if (value != null && stamp.equals(value.stamp())) terminalAdmissions.remove(key);
            }
            changed.run();
        });
        TerminalObservation.Admission admitted = new TerminalObservation.Admission(stamp, admittedSelection,
                () -> admittedSelection.getAsBoolean() && current.getAsBoolean(), observe, "");
        terminalAdmissions.put(List.copyOf(key), admitted);
        return admitted;
    }

    private static boolean terminalSelected(BooleanSupplier selected) {
        try { return selected.getAsBoolean(); }
        catch (RuntimeException unavailable) { return false; }
    }

    @Override
    public AutoCloseable observeTerminalOutput(Object target, TerminalWidget terminal, Consumer<Runnable> publish) {
        Instance instance = instance(target);
        if (instance == null && target instanceof ServerModels.ClientServerView server) instance = resolve(server);
        if (instance == null || isLocalInstance(instance)) return () -> { };
        Instance selected = instance;
        int[] sequence = {0};
        TerminalWidget.OutputListener listener = line -> publish.accept(() -> selected.onLogOutput(++sequence[0], line));
        terminal.addOutputListener(listener);
        return () -> terminal.removeOutputListener(listener);
    }

    @Override
    public StandardOutputStateParser createStandardOutputParser(Object value) {
        return value instanceof Instance instance && isLocalInstance(instance) ? new JvmStandardOutputStateParser(instance) : null;
    }

    @Override
    public TerminalWidget createTerminal(RemotelyServerApi api, ServerModels.ClientServerView server, String id,
        int x, int y, int width, int height, TerminalSessionProvider provider) {
        if (CollaborationComposition.isGuest(server)) {
            return ServerScreenHost.super.createTerminal(api, server, id, x, y, width, height, provider);
        }
        Instance instance = resolve(server);
        TerminalSessionProvider resolved = provider == null && instance != null ? new DesktopTerminalSessionProvider(instance) : provider;
        return ServerTerminal.createRetained(this, api, server, x, y, width, height, resolved);
    }

    @Override
    public ServerTerminalPlatform terminalPlatform(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) return ServerScreenHost.super.terminalPlatform(api, server);
        Instance instance = resolve(server);
        return instance == null ? ServerTerminalPlatform.NONE : new DesktopServerTerminalPlatform(instance);
    }

    @Override
    public TerminalWidget createLocalTerminal(String id, int x, int y, int width, int height) {
        return TerminalWidget.createRetained(x, y, width, height, localTerminalProvider(id));
    }

    @Override
    public NewTerminalTargetProvider newTerminalTargetProvider() {
        return new NewTerminalTargetProvider() {
            @Override
            public Async<Object> newTarget(List<Object> openTargets) {
                return NewTerminalTargetProvider.local().newTarget(openTargets);
            }

            @Override
            public boolean supports(Object target) {
                if (!(target instanceof Shell shell)) return true;
                RemoteHost host = findHostById(Rebase.get().getInstanceManager(), shell.hostId());
                return host != null && "SSH".equalsIgnoreCase(host.getType());
            }
        };
    }

    @Override
    public TerminalSessionProvider localTerminalProvider(String id) {
        TerminalFeature feature = new LocalTerminalFeature(null);
        return size -> feature.openSession(size.columns(), size.rows(), null);
    }

    @Override
    public TerminalSessionProvider shellTerminalProvider(NewTerminalTargetProvider.Shell shell) {
        RemoteHost host = findHostById(Rebase.get().getInstanceManager(), shell.hostId());
        SSHManager ssh = host == null ? null : host.getExistingSshManager();
        if (host == null || ssh == null || !"SSH".equalsIgnoreCase(host.getType())) throw new IllegalStateException("SSH Host Is Unavailable");
        SSHManager.ConnectionBinding connection = ssh.captureConnection();
        TerminalFeature feature = new SshTerminalFeature(ssh);
        return size -> {
            if (!connection.current() || findHostById(Rebase.get().getInstanceManager(), shell.hostId()) != host) throw new SecurityException("The SSH Connection Changed");
            return feature.openSession(size.columns(), size.rows(), null);
        };
    }

    @Override
    public boolean terminalStartsServerProcess(RemotelyServerApi api, ServerModels.ClientServerView server) {
        Instance instance = resolve(server);
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().type == null) {
            return false;
        }
        return !"LOCAL".equalsIgnoreCase(instance.getBackendConfig().type);
    }

    @Override
    public boolean terminalRestartsOnCrash(RemotelyServerApi api, ServerModels.ClientServerView server) {
        Instance instance = resolve(server);
        String type = instance == null || instance.getBackendConfig() == null ? "LOCAL" : instance.getBackendConfig().type;
        return instance != null && (type == null || type.isBlank() || "LOCAL".equalsIgnoreCase(type)) && instance.isLocalRestartOnCrash();
    }

    @Override
    public ServerScreenHost.TerminalDataStream terminalDataStream(RemotelyServerApi api, ServerModels.ClientServerView server) {
        Instance instance = resolve(server);
        if (instance == null || isLocalInstance(instance) || DesktopServerUiCapabilities.desktop().dataStream(instance).isEmpty()) return null;
        PlayerManagerController controller = PlayerManagerController.getOrCreate(instance, capabilities(server));
        return new ServerScreenHost.TerminalDataStream() {
            private PlayerManagerController.DataSubscription subscription;
            private boolean stopped;

            @Override
            public synchronized Async<Void> stream(BiConsumer<Integer, String> onLine) {
                if (stopped) return Async.completed(null);
                if (subscription == null) subscription = controller.observeData(onLine);
                return subscription.lifetime();
            }

            @Override
            public synchronized void stop() {
                stopped = true;
                if (subscription != null) subscription.close();
                subscription = null;
            }

            @Override
            public boolean ownedSubscription() { return true; }
        };
    }

    @Override
    public Async<String> retainedTerminalOutput(RemotelyServerApi api, ServerModels.ClientServerView server) {
        Instance instance = resolve(server);
        if (instance == null || instance.getPath() == null) {
            return Async.completed("");
        }
        String type = instance.getBackendConfig() == null ? "LOCAL" : instance.getBackendConfig().type;
        if (type != null && !type.isBlank() && !"LOCAL".equalsIgnoreCase(type)) {
            return Async.completed("");
        }
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
            try {
                LocalServerControllerModels.EventsResponse response = LocalServerControllerClient.events(instance, 0, 0);
                if (response == null || !response.current(instance)) return "";
                switch (ServerScreenHost.ServerState.parse(response.state)) {
                    case STARTING, RUNNING, STOPPING -> { return ""; }
                    default -> { }
                }
                StringBuilder output = new StringBuilder();
                if (response.events != null) {
                    response.events.forEach(event -> {
                        if (event != null && event.text != null) {
                            output.append(event.text);
                        }
                    });
                }
                if (output.isEmpty() && response.lastError != null && !response.lastError.isBlank()) {
                    output.append(response.lastError).append(System.lineSeparator());
                }
                return output.toString();
            } catch (Exception ignored) {
                return "";
            }
        }));
    }

    @Override
    public void configureTerminalInput(RemotelyServerApi api, ServerModels.ClientServerView server, TerminalWidget terminal) {
        if (!(terminal instanceof ServerTerminal view)) return;
        if (CollaborationComposition.isGuest(server)) {
            CollaborationGuestTarget guest = guest(server);
            if (guest == null || !guest.capabilities().action("terminal.sendCommand").available()) terminal.disableFakeInput();
            else terminal.enableFakeInput("> ", command -> {
                if (!view.current() || guest(server) != guest || !guest.capabilities().action("terminal.sendCommand").available()) return;
                guest.capabilities().sendCommand(guest.view(), command).whenComplete((ignored, failure) -> {
                    if (failure != null) application().execute(() -> {
                        if (view.current()) application().notify("Command Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure);
                    });
                });
            });
            return;
        }
        Instance instance = resolve(server);
        String backendType = terminalBackendType(server, instance);
        if (terminalInputRoute(backendType) == TerminalInputRoute.DIRECT) {
            terminal.disableFakeInput();
            return;
        }
        ServerBackend backend = instance == null ? null : instance.currentBackend();
        ExecutionProvider execution = backend == null ? null : backend.getExecution();
        if (execution == null) {
            terminal.disableFakeInput();
            return;
        }
        String connection = instance.backendStamp();
        terminal.enableFakeInput("> ", command -> {
            if (!view.current() || instance.currentBackend() != backend || !connection.equals(instance.backendStamp())) return;
            execution.sendCommand(command).whenComplete((ignored, failure) -> {
                if (failure == null) return;
                application().execute(() -> {
                    if (view.current()) application().notify("Command Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure);
                });
            });
        });
    }

    static String terminalBackendType(ServerModels.ClientServerView server, Instance instance) {
        if (instance != null && instance.getBackendConfig() != null && instance.getBackendConfig().type != null
                && !instance.getBackendConfig().type.isBlank()) {
            return instance.getBackendConfig().type;
        }
        return server == null || server.backendType == null || server.backendType.isBlank() ? "LOCAL" : server.backendType;
    }

    static TerminalInputRoute terminalInputRoute(String backendType) {
        if (isPanelType(backendType)) return TerminalInputRoute.BACKEND_API;
        return TerminalInputRoute.DIRECT;
    }

    enum TerminalInputRoute {
        DIRECT,
        BACKEND_API
    }

    @Override
    public void recordTerminalNotice(RemotelyServerApi api, ServerModels.ClientServerView server, String line) {
        Instance instance = resolve(server);
        if (instance != null && line != null && !line.isBlank()) {
            instance.getLogger().addLog(line);
        }
    }

    @Override
    public Async<ServerModels.ServerStatus> serverStatus(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) return capabilities(server).status(server);
        Instance instance = resolve(server);
        if (instance == null) {
            if (isSshView(server)) return Async.failed(new IllegalStateException("The Saved SSH Server Is Unavailable"));
            return ServerScreenHost.super.serverStatus(api, server);
        }
        String backendType = instance.getBackendConfig() == null ? "LOCAL" : instance.getBackendConfig().type;
        if (backendType == null || backendType.isBlank() || "LOCAL".equalsIgnoreCase(backendType)) {
            return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
                LocalServerControllerModels.StatusResponse observed = LocalServerControllerClient.status(instance);
                if (observed == null || !observed.ok || !observed.current(instance)) throw new IllegalStateException("Server State Is Unavailable");
                ServerModels.ServerStatus status = new ServerModels.ServerStatus();
                String fallback = instance.getState() == null ? "offline" : instance.getState().name().toLowerCase(Locale.ROOT);
                status.currentState = observed == null ? fallback : !observed.knownSession
                        ? "starting".equalsIgnoreCase(fallback) ? fallback : "offline"
                        : observed.state == null || observed.state.isBlank() ? "offline" : observed.state.toLowerCase(Locale.ROOT);
                return status;
            }));
        }
        if ("RESTUDIO".equalsIgnoreCase(backendType)) {
            String identifier = restudioIdentifier(instance);
            ReStudio studio = ReStudio.getInstance();
            if (identifier.isBlank() || studio == null || !studio.isAuthenticated()) {
                return Async.failed(new IllegalStateException("Sign In To Read The Server State"));
            }
            return JvmAsyncBridge.fromFuture(studio.getApi().getServerStatus(identifier)).thenApply(observed -> {
                if (observed == null) throw new IllegalStateException("Server State Is Unavailable");
                return observed;
            });
        }
        if (instance.getBackend() != null && instance.getBackend().getExecution() != null) {
            return JvmAsyncBridge.fromFuture(instance.getBackend().getExecution().getStatus())
                    .thenApply(observed -> {
                        ServerModels.ServerStatus status = new ServerModels.ServerStatus();
                        if (observed == null || observed.state() == null) throw new IllegalStateException("Server State Is Unavailable");
                        status.currentState = observed.state().name().toLowerCase(Locale.ROOT);
                        status.installing = "installing".equalsIgnoreCase(status.currentState);
                        return status;
                    });
        }
        return Async.completed(statusFromInstance(instance));
    }

    @Override
    public Async<Void> sendServerCommand(RemotelyServerApi api, ServerModels.ClientServerView server, String command) {
        if (CollaborationComposition.isGuest(server)) return capabilities(server).sendCommand(server, command);
        Instance instance = resolve(server);
        if (instance == null || instance.getBackend() == null || instance.getBackend().getExecution() == null) {
            if (isSshView(server)) return Async.failed(new IllegalStateException("The Saved SSH Server Is Unavailable"));
            return ServerScreenHost.super.sendServerCommand(api, server, command);
        }
        return capabilities(server).sendCommand(server, command);
    }

    private static ServerModels.ServerStatus statusFromInstance(Instance instance) {
        ServerModels.ServerStatus status = new ServerModels.ServerStatus();
        status.currentState = instance == null || instance.getState() == null ? "offline" : instance.getState().name().toLowerCase(Locale.ROOT);
        status.installing = "installing".equalsIgnoreCase(status.currentState);
        return status;
    }

    private static void updateRestudioCredentials(Instance instance, Map<String, String> credentials, RestudioLoad load) {
        if (instance == null || credentials == null) return;
        BackendConfig config = instance.getBackendConfig();
        if (config == null || !"RESTUDIO".equalsIgnoreCase(config.type)) {
            instance.setBackendConfig(new BackendConfig("RESTUDIO", new LinkedHashMap<>(credentials)));
            return;
        }
        Map<String, String> updated = new LinkedHashMap<>(config.credentials == null ? Map.of() : config.credentials);
        credentials.forEach((key, value) -> {
            if (!"password".equals(key) || value != null && !value.isBlank() || !updated.containsKey(key)) {
                updated.put(key, value);
            }
        });
        if (!currentTerminalSource(config, "RESTUDIO", restudioTerminalSource(updated))) {
            load.studio().retireLiveSession(updated.get("identifier"), load.authority(), load.endpoint());
            instance.setBackendConfig(new BackendConfig("RESTUDIO", updated));
            return;
        }
        config.credentials = updated;
    }

    private static Map<String, String> restudioTerminalSource(Map<String, String> credentials) {
        return Map.of("identifier", Objects.toString(credentials.get("identifier"), ""), "uuid", Objects.toString(credentials.get("uuid"), ""),
                "host", Objects.toString(credentials.get("host"), ""), "port", Objects.toString(credentials.get("port"), ""),
                "user", Objects.toString(credentials.get("user"), ""));
    }

    private static boolean sameRestudioTerminalSource(ServerModels.ClientServerView server, Map<String, String> source) {
        return server != null && source.get("identifier").equals(restudioIdentifier(server)) && source.get("uuid").equals(Objects.toString(server.uuid, ""))
                && source.get("host").equals(Objects.toString(server.sftpIp, "")) && source.get("port").equals(Integer.toString(server.sftpPort))
                && source.get("user").equals(Objects.toString(server.sftpUser, ""));
    }

    private static void applyRestudioObservedState(Instance instance, String value, boolean suspended, boolean installing) {
        if (instance == null) return;
        if (suspended) {
            instance.setState(InstanceState.STOPPED);
            return;
        }
        if (installing) {
            if (!LifecycleManager.isStopPending(instance)) instance.setState(InstanceState.INSTALLING);
            return;
        }
        String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        InstanceState observed = switch (normalized) {
            case "running" -> InstanceState.RUNNING;
            case "starting" -> InstanceState.STARTING;
            case "stopping" -> InstanceState.STOPPING;
            case "offline", "stopped" -> InstanceState.STOPPED;
            case "crashed" -> InstanceState.CRASHED;
            default -> null;
        };
        if (observed == null) return;
        if (observed == InstanceState.STOPPED && LifecycleManager.isStartPending(instance)) {
            instance.setState(InstanceState.STARTING);
            return;
        }
        if ((observed == InstanceState.RUNNING || observed == InstanceState.STARTING) && LifecycleManager.isStopPending(instance)) {
            instance.setState(InstanceState.STOPPING);
            return;
        }
        instance.setState(observed);
    }

    private static boolean isPanelType(String type) {
        return PteroBackend.isPanelType(type);
    }

    private static boolean isStreamControlLine(String line) {
        if (line == null) {
            return true;
        }
        String value = line.trim();
        return value.startsWith("[FILE_START:") || value.startsWith("[FILE_END:")
                || value.equals("[REMOTELY_PLAYER_BASELINE_START]") || value.equals("[REMOTELY_PLAYER_BASELINE_END]");
    }

    @Override
    public void openGlobalTerminal(Screen current) {
        client.openMultiTerminal(current);
    }

    @Override
    public void openGlobalFileExplorer(Screen current) {
        application().setScreen(new FileExplorerScreen(current, null, DesktopRemotelyPaths.appDir(),
                DesktopRemotelyPaths.appDir(), false) {
            @Override
            public String getDesktopAppId() {
                return "file-explorer";
            }

            @Override
            public String getDesktopAppTitle() {
                return "File Explorer";
            }

            @Override
            public String getDesktopAppIconPath() {
                return "explorer.png";
            }
        });
    }

    @Override
    public void openFileExplorer(Screen current, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) {
            if (collaboration() != null) collaboration().openFiles(current, server, application());
            return;
        }
        Instance instance = resolve(server);
        if (instance == null) {
            application().openRemoteFiles(current, server);
            return;
        }
        client.openInstanceFiles(current, instance);
    }

    public void openFileExplorer(Screen current, Instance instance) {
        if (instance == null) {
            unavailable(Action.FILE_EXPLORER);
            return;
        }
        client.openInstanceFiles(current, instance);
    }

    @Override
    public StorageFiles storageFiles(Object target) {
        if (CollaborationComposition.isGuest(target)) return ServerScreenHost.super.storageFiles(target);
        Instance instance = target instanceof ServerModels.ClientServerView server ? resolve(server) : instance(target);
        if (instance == null) return ServerScreenHost.super.storageFiles(target);
        String path = instance.getPath();
        RemotePath root = RemotePath.of(path == null || path.isBlank() ? "/" : path);
        if (instance.getBackend() instanceof ReStudioBackend backend && (path == null || path.isBlank() || path.equals("/"))) {
            return new StorageFiles(FileExplorerProviders.forInstance(instance), root,
                    directory -> JvmAsyncBridge.fromFuture(ReStudio.getInstance().getApi()
                            .storageDirectory(backend.getServerId(), directory))
                            .thenApply(StorageBreakdownIndex::fromStorageDirectory));
        }
        return new StorageFiles(FileExplorerProviders.forInstance(instance), root);
    }

    @Override
    public String serverTabKey(Object target) {
        if (CollaborationComposition.isGuest(target)) return "";
        Instance instance = instance(target);
        if (instance != null) {
            String hostedId = restudioIdentifier(instance);
            if (!hostedId.isBlank()) return "RESTUDIO:" + hostedId;
            return desktopHostId(instance) + ":" + instance.getInstanceId();
        }
        if (target instanceof ServerModels.ClientServerView server) {
            String id = restudioIdentifier(server);
            if (id.isBlank()) return "";
            return (isReStudioTarget(server) ? "RESTUDIO" : desktopHostId(server)) + ":" + id;
        }
        return ServerScreenHost.super.serverTabKey(target);
    }

    @Override
    public Object fileSourceOwner(Object target) {
        if (CollaborationComposition.isGuest(target)) return guest(target);
        Instance value = instance(target);
        return value == null ? null : value.getBackend();
    }

    @Override
    public Object currentFileSourceOwner(Object target) {
        if (CollaborationComposition.isGuest(target)) return guest(target);
        Instance value = instance(target);
        return value == null ? null : value.currentBackend();
    }

    @Override
    public void addFileSourceChangeListener(Runnable listener) {
        Rebase.get().getInstanceManager().addCatalogListener(listener);
    }

    @Override
    public void removeFileSourceChangeListener(Runnable listener) {
        Rebase.get().getInstanceManager().removeCatalogListener(listener);
    }

    @Override
    public void openServerConfiguration(Screen current, ServerModels.ClientServerView server) {
        CollaborationGuestTarget guest = guest(server);
        if (guest != null) { CollaborationSettings.open(current, client, this, guest); return; }
        openServerConfiguration(current, resolve(server));
    }

    @Override
    public void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String initialTab,
                                        String diskMiB) {
        openServerConfiguration(current, server, initialTab, diskMiB, null);
    }

    @Override
    public void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String initialTab,
                                        String diskMiB, String setting) {
        CollaborationGuestTarget guest = guest(server);
        if (guest != null) { CollaborationSettings.open(current, client, this, guest, initialTab, setting); return; }
        Instance instance = resolve(server);
        openServerConfiguration(current, instance, () -> new ServerConfigurationScreen(current, instance,
                findHost(instance), client, initialTab, diskMiB).focusSetting(setting));
    }

    public void openServerConfiguration(Screen current, Instance instance) {
        if (!isSshInstance(instance) && configurationAccess(instance) == ServerSettingsFeature.Access.NONE) {
            unavailable(Action.SERVER_CONFIGURATION);
            return;
        }
        openServerConfiguration(current, instance, () -> new ServerConfigurationScreen(current, instance, findHost(instance), client));
    }

    private void openServerConfiguration(Screen current, Instance instance, Supplier<Screen> screen) {
        if (instance == null) {
            unavailable(Action.SERVER_CONFIGURATION);
            return;
        }
        if (isSshInstance(instance) && connectedSshBackend(instance) == null) {
            readySshServer(instance).whenComplete((ignored, failure) -> application().execute(() -> {
                if (closed || current != null && application().getCurrentScreen() != current) return;
                if (failure != null) {
                    application().notify("Server Settings Unavailable", NotificationDetails.describe(failure), ReSyncNotificationLevel.WARN, failure);
                } else if (connectedSshBackend(instance) == null || configurationAccess(instance) == ServerSettingsFeature.Access.NONE) {
                    unavailable(Action.SERVER_CONFIGURATION);
                } else application().setScreen(screen.get());
            }));
            return;
        }
        if (isSshInstance(instance) && configurationAccess(instance) == ServerSettingsFeature.Access.NONE) unavailable(Action.SERVER_CONFIGURATION);
        else application().setScreen(screen.get());
    }

    @Override
    public void openDevelopment(Screen current, ServerModels.ClientServerView server) {
        if (serverActionAvailability(server, Action.DEVELOPMENT).available() && mergeServerScreen(current, server, true)) return;
        unavailable(Action.DEVELOPMENT);
    }

    @Override
    public void openReSyncStudio(Screen current, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) {
            client.getFlowManager().openReSyncStudio(server.identifier, server, "");
            return;
        }
        Instance instance = resolve(server);
        if (instance != null || isReStudioTarget(server)) {
            client.openReSyncStudio(current, instance, server);
            return;
        }
        unavailable(Action.RESYNC_STUDIO);
    }

    @Override
    public void openNetworkSettings(Screen current, String networkId, NetworkOverviewScreen.Section section) {
        if (networkId == null || networkId.isBlank()) throw new IllegalArgumentException("Network Is Unavailable");
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        boolean local = manager != null && manager.getNetwork(networkId).isPresent();
        boolean hosted = !local && networkId != null && networkId.startsWith(HOSTED_NETWORK_PREFIX);
        String id = hosted ? networkId.substring(HOSTED_NETWORK_PREFIX.length()) : networkId;
        NetworkOverviewProvider provider = hosted ? hostedNetworkOverviewProvider() : networkOverviewProvider(client);
        application().setScreen(new NetworkOverviewScreen(current, provider, id).openTab(section));
    }

    @Override
    public void openWorld(Screen current, ServerModels.ClientServerView server) {
        if (openCollaborationWorld(current, server)) return;
        if (isReStudioTarget(server) || server != null && "REACTOR".equalsIgnoreCase(server.backendType)) {
            String id = serverId(server);
            Instance bridge = id == null || id.isBlank() ? null : restudioBridgeInstances.get(id);
            if (bridge != null && id.equals(restudioIdentifier(bridge))) {
                WorldHistoryNavigation.openMap(current, bridge, "world", client.getFlowManager(), id);
            } else {
                FlowManagerUiAdapter.forHost(application()).openWorldMap(client.getFlowManager(), application(), id, server, "world", current);
            }
            return;
        }
        Instance instance = resolve(server);
        if (instance == null) {
            unavailable(Action.WORLD);
            return;
        }
        ApplicationHost app = application();
        String id = serverId(server);
        Runnable open = () -> WorldHistoryNavigation.openMap(current, instance, "world", client.getFlowManager(), id);
        if (isSshInstance(instance)) {
            readySshServer(instance).whenComplete((backend, failure) -> app.execute(() -> {
                if (closed || current != null && !ScreenManager.getInstance().isScreenActive(current) || resolve(server) != instance) return;
                if (failure != null) {
                    app.notify("World Map Unavailable", NotificationDetails.describe(failure), ReSyncNotificationLevel.WARN, failure);
                } else if (connectedSshBackend(instance) != backend) {
                    unavailable(Action.WORLD);
                } else open.run();
            }));
            return;
        }
        open.run();
    }

    private NbtEditorSource savedNbtFile(Object target, RemoteFileSystemProvider provider, RemotePath path) {
        if (closed || !ScreenManager.getInstance().runtime().supportsDesktopIntegrations()) return null;
        if (!(provider instanceof JvmFileSystemAdapter)) return null;
        FileSystemProvider opened = JvmRemoteFileSystemProvider.legacy(provider);
        boolean device = provider == FileExplorerProviders.local() && opened instanceof LocalHostFileSystem files && files.deviceAccess();
        Instance selected = instance(target);
        if (opened instanceof ControllerTrashFileSystem controller && !controller.localAccess()) {
            return controllerNbt(selected, controller, provider, path);
        }
        if (!device && !(opened instanceof LocalHostFileSystem || opened instanceof ControllerTrashFileSystem controller && controller.localAccess())) return null;
        try {
            Path file = Path.of(path.value());
            if (!file.isAbsolute()) return null;
            InstanceManager instances = InstanceManager.getInstance();
            InstanceManager.Catalog catalog = instances.catalog();
            Instance.Binding binding = instances.localFileTarget(file);
            if (binding == null || !binding.settled() || !device && selected != null && binding.owner() != selected) return null;
            SavedWorld world = savedWorld(binding);
            if (world == null || !device && world.backend().getFileSystem() != opened || !LocalNbtFileSource.supports(world.folder(), file)) return null;
            return world.backend().savedNbt(world.server(), world.folder(), file, () -> {
                if (closed || device && provider != FileExplorerProviders.local() || !world.readOnlyReason().isEmpty()
                        || !instances.catalogCurrent(catalog) && instances.localFileTarget(file) != binding) {
                    throw new IOException("The Server Or World Changed. Reopen The Editor.");
                }
            }, world::readOnlyReason, world::worldRunning);
        } catch (IOException | IllegalStateException | InvalidPathException unavailable) {
            return null;
        }
    }

    private NbtEditorSource controllerNbt(Instance instance, ControllerTrashFileSystem files, RemoteFileSystemProvider provider, RemotePath path) {
        if (instance == null || !instance.isServer() || instance.isProxyServer() || instance.isTemporary()) return null;
        Instance.Binding binding = instance.catalogBinding();
        if (binding == null || !binding.settled() || binding.backend() == null || binding.backend().getFileSystem() != files) return null;
        try {
            RemotePath root = RemotePath.of(binding.metadata().path());
            String level = MinecraftWorldPaths.levelName(instance.getServerProperties());
            RemotePath world = root.resolve(level);
            Runnable current = () -> {
                if (closed || !binding.settled() || InstanceManager.getInstance().registeredBinding(binding.metadata().id()) != binding
                        || instance.currentBackend() != binding.backend()) throw new IllegalStateException("The Server File Owner Changed. Reopen The Editor.");
            };
            if (!files.supportsControllerNbt() || !world.startsWith(root) || world.equals(root) || !path.startsWith(world)) {
                return RemoteNbtFileSource.open(provider, path, current);
            }
            Path server = Path.of(root.asString());
            Path folder = Path.of(world.asString());
            Path file = Path.of(path.asString());
            if (!LocalNbtFileSource.supports(folder, file)) return RemoteNbtFileSource.open(provider, path, current);
            return files.savedNbt(server, folder, file, () -> {
                current.run();
                if (!level.equals(MinecraftWorldPaths.levelName(instance.getServerProperties()))) {
                    throw new IOException("The Server Or World Changed. Reopen The Editor.");
                }
            }, () -> "", () -> instance.getState() != InstanceState.STOPPED && instance.getState() != InstanceState.CRASHED);
        } catch (IOException | IllegalStateException | InvalidPathException unavailable) {
            return null;
        }
    }

    private static SavedWorld savedWorld(Instance.Binding binding) {
        Instance instance = binding.owner();
        if (!(binding.backend() instanceof LocalBackend backend) || !instance.isServer() || instance.isProxyServer()
                || instance.isTemporary() || !isLocalInstance(instance)) return null;
        Path server = Path.of(binding.metadata().path()).toAbsolutePath().normalize();
        String level = MinecraftWorldPaths.levelName(instance.getServerProperties());
        Path folder = MinecraftWorldPaths.worldRoot(server, level).normalize();
        if (!folder.startsWith(server) || folder.equals(server)) return null;
        return new SavedWorld(binding, backend, instance.getBackendConfig(), level, server, folder);
    }

    private record SavedWorld(Instance.Binding binding, LocalBackend backend, BackendConfig config, String level, Path server, Path folder) {
        String readOnlyReason() {
            Instance instance = binding.owner();
            if (!binding.settled() || InstanceManager.getInstance().registeredBinding(binding.metadata().id()) != binding
                    || instance.currentBackend() != backend || config != instance.getBackendConfig()
                    || !level.equals(MinecraftWorldPaths.levelName(instance.getServerProperties()))) {
                return "The Server Or World Changed. Reopen The Editor.";
            }
            return "";
        }

        boolean worldRunning() {
            Instance instance = binding.owner();
            InstanceState state = instance.getState();
            if ((state != InstanceState.STOPPED && state != InstanceState.CRASHED) || LifecycleManager.activeOperationId(instance) != null) {
                return true;
            }
            LocalServerControllerModels.StatusResponse status = LocalServerControllerClient.status(instance);
            return status == null || status.knownSession && (!isStopped(status) || "RUNNING".equalsIgnoreCase(status.desiredState));
        }

        private static boolean isStopped(LocalServerControllerModels.StatusResponse status) {
            return "STOPPED".equalsIgnoreCase(status.state) || "CRASHED".equalsIgnoreCase(status.state);
        }
    }

    @Override
    public void duplicateServer(Screen current, ServerModels.ClientServerView server) {
        Instance instance = resolve(server);
        if (!canMutateStandalone(instance)) {
            unavailable(Action.DUPLICATE_SERVER);
            return;
        }
        duplicateLocalInstance(instance);
    }

    private Async<Void> duplicateLocalInstance(Instance instance) {
        String name = instance.getName() == null || instance.getName().isBlank() ? "Server" : instance.getName();
        Notification progress = new Notification.Builder().message("Duplicating Server").description(name)
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).deduplicate(false).progress(0, 100).build();
        CompletableFuture<Instance> duplication = Rebase.get().getInstanceManager().duplicateInstanceAsync(instance, name + " Copy",
                value -> application().execute(() -> progress.update().progress(value, 100).commit()));
        duplication.whenComplete((duplicate, failure) -> application().execute(() -> {
            if (failure != null) {
                progress.update().message("Duplication Failed").description(NotificationDetails.describe(failure))
                        .type(Notification.Type.ERROR).cause(failure).loading(false).autoSlideOut(true).commit();
                return;
            }
            progress.update().message("Server Duplicated").description(duplicate.getName()).type(Notification.Type.SUCCESS)
                    .loading(false).autoSlideOut(true).progress(100, 100).commit();
        }));
        return JvmAsyncBridge.fromFuture(duplication.thenApply(ignored -> null));
    }

    @Override
    public void deleteServer(Screen current, ServerModels.ClientServerView server) {
        Instance instance = resolve(server);
        if (!serverActionAvailability(server, Action.DELETE_SERVER).available()) {
            unavailable(Action.DELETE_SERVER);
            return;
        }
        Runnable closeDeletedTabs = captureDeletedServerTabs(server);
        Async<Void> deletion = isReStudioTarget(server) ? serverAction(server, "delete")
                : removeSavedServer(instance, false);
        deletion.whenComplete((ignored, failure) -> application().execute(() -> {
            if (failure != null) {
                application().notify("Server Delete Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure);
                return;
            }
            closeDeletedTabs.run();
            application().notify("Delete Server", "Server Deleted", ReSyncNotificationLevel.SUCCESS);
            client.openServerManager(current);
        }));
    }

    private Async<Void> removeSavedServer(Instance instance, boolean permanent) {
        InstanceManager instances = Rebase.get().getInstanceManager();
        if (!isSshInstance(instance)) return JvmAsyncBridge.fromFuture(instances.removeInstanceAsync(instance, permanent));
        BackendConfig config = instance.getBackendConfig();
        RemoteHost host = config.credentials == null ? null : findHostById(instances, config.credentials.get("hostId"));
        if (closed || host == null || !registeredTerminal(instance, host)) return Async.failed(new IllegalStateException("The Saved SSH Host Is Unavailable"));
        return readySshController(host, null).thenCompose(ignored -> JvmAsyncBridge.fromFuture(instances.removeInstanceAsync(instance, permanent)));
    }

    private boolean canMutateStandalone(Instance instance) {
        if (instance == null || instance.getState() == InstanceState.INSTALLING || !isLocalInstance(instance)) {
            return false;
        }
        BackendConfig config = instance.getBackendConfig();
        if (config != null && ("RESTUDIO".equalsIgnoreCase(config.type) || PteroBackend.isPanelType(config.type))) {
            return false;
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        return manager == null ? client.getNetworkManager() == null
                : manager.getLoadError().isBlank() && manager.getNetworkForInstance(instance.getInstanceId()).isEmpty();
    }

    private static boolean canConfigureNetworkMember(Instance instance) {
        if (instance == null || instance.getState() == InstanceState.INSTALLING) return false;
        ServerBackend backend = instance.getBackend();
        return backend != null && backend.getFileSystem() != null && backend.getFileSystem().supportsAtomicWrites();
    }

    private boolean canManageNetworkMember(Instance instance) {
        if (!canConfigureNetworkMember(instance)) return false;
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        return manager != null && manager.getLoadError().isBlank() && manager.getNetworkForInstance(instance.getInstanceId()).isEmpty();
    }

    @Override
    public ActionAvailability networkMemberAvailability(ServerModels.ClientServerView server) {
        String issue = localNetworkIssue(DesktopNetworkAccess.manager(client));
        if (!issue.isBlank()) return ActionAvailability.disabled(issue);
        return canManageNetworkMember(resolve(server)) ? ActionAvailability.enabled()
                : ActionAvailability.disabled("Server Requires Standalone Membership And Atomic Configuration Access");
    }

    @Override
    public boolean networkMemberSupportsReSync(Object server) {
        Instance target = server instanceof ServerModels.ClientServerView view ? resolve(view) : instance(server);
        return target == null || target.getLimboSoftware() == null;
    }

    private boolean canDeleteStandalone(Instance instance) {
        if (instance == null || instance.getState() == InstanceState.INSTALLING) {
            return false;
        }
        BackendConfig config = instance.getBackendConfig();
        String type = config == null ? null : config.type;
        if (type != null && !type.isBlank() && !"LOCAL".equalsIgnoreCase(type) && !"SSH".equalsIgnoreCase(type)) {
            return false;
        }
        DesktopNetworkManager manager = DesktopNetworkAccess.manager(client);
        return manager == null ? client.getNetworkManager() == null
                : manager.getLoadError().isBlank() && manager.getNetworkForInstance(instance.getInstanceId()).isEmpty();
    }

    @Override
    public ActionAvailability serverActionAvailability(ServerModels.ClientServerView server, Action action) {
        if (CollaborationComposition.isGuest(server)) return ServerScreenHost.super.serverActionAvailability(server, action);
        Instance instance = resolve(server);
        return switch (action) {
            case DEVELOPMENT -> supportsDevelopment(instance) && !isPanel(server) && developmentProvider().available()
                    ? ActionAvailability.enabled() : ActionAvailability.disabled("Development Is Unavailable");
            case WORLD -> !isPanel(server) && (instance != null || isReStudioTarget(server) || server != null && "REACTOR".equalsIgnoreCase(server.backendType))
                    ? ActionAvailability.enabled() : ActionAvailability.disabled("World Map Is Unavailable");
            case SERVER_CONFIGURATION -> configurationAccess(instance) == ServerSettingsFeature.Access.NONE
                    ? ActionAvailability.disabled("Server Settings Are Unavailable") : ActionAvailability.enabled();
            case DUPLICATE_SERVER -> canMutateStandalone(instance)
                    ? ActionAvailability.enabled() : ActionAvailability.disabled("Server Duplication Is Unavailable");
            case DELETE_SERVER -> (isReStudioTarget(server)
                    ? authenticated() && !restudioIdentifier(server).isBlank() && server.name != null && !server.name.isBlank()
                            && !identity(server).installing()
                    : canDeleteStandalone(instance))
                    ? ActionAvailability.enabled() : ActionAvailability.disabled("Server Deletion Is Unavailable");
            default -> ServerScreenHost.super.serverActionAvailability(server, action);
        };
    }

    private static boolean isVelocityProxy(Instance instance) {
        return instance != null && instance.isProxyServer() && instance.getLimboSoftware() == null
                && (instance.getModLoader() == ModLoader.VELOCITY
                || instance.getServerSoftwareCompatibility().stream().anyMatch(value -> "velocity".equalsIgnoreCase(value)));
    }

    @Override
    public void openRemoteHost(Screen current) {
        if (current instanceof ServerManagerScreen manager) {
            manager.openRemoteHostEditor();
            return;
        }
        unavailable(Action.REMOTE_HOST);
    }

    @Override
    public ActionAvailability managerAction(Action action, Object target) {
        if (action == Action.RELAUNCHED_SYNC_SERVER) {
            if (!supports(action)) {
                return ActionAvailability.disabled("Relaunched Sync Requires The Desktop App");
            }
            if ("RECOLLAB_MARKER".equals(target)) {
                return ActionAvailability.disabled("Create Servers From Local Or SSH Hosts");
            }
            if ("RESTUDIO_MARKER".equals(target)) {
                return ActionAvailability.disabled("Create A Reactor Server First, Then Link Relaunched Sync In General Settings");
            }
            if (target instanceof HostView host && host.panel()) {
                return ActionAvailability.disabled("Panel Hosts Manage Server Creation Externally");
            }
            return ActionAvailability.enabled();
        }
        return ServerScreenHost.super.managerAction(action, target);
    }

    @Override
    public void createServerFromRelaunched(Screen current, HostView remoteHost, boolean reStudioContext) {
        if (reStudioContext) {
            new Notification("Reactor Server Sync",
                    "Create A Reactor Server First, Then Link Relaunched Sync In General Settings",
                    Notification.Type.INFO);
            return;
        }
        if (remoteHost != null && remoteHost.panel()) {
            new Notification("Action Unavailable",
                    "Panel Hosts Manage Server Creation Externally",
                    Notification.Type.WARN);
            return;
        }
        Screen owner = current != null ? current : ScreenManager.getInstance().getCurrentScreen();
        if (!(owner instanceof ReScreen reScreen)) {
            unavailable(Action.RELAUNCHED_SYNC_SERVER);
            return;
        }
        DesktopServerContentSyncService syncService = DesktopServerContentSyncService.getInstance();
        RelaunchedSyncPopup.show(reScreen, syncService, null, false, "Continue",
                selection -> configureServerFromRelaunched(reScreen, remoteHost, syncService, selection));
    }

    private void configureServerFromRelaunched(ReScreen owner, HostView remoteHost, DesktopServerContentSyncService syncService,
                                                RelaunchedSyncPopup.Selection selection) {
        ServerContentSyncProvider.InstanceOption instance = selection.instance();
        if (instance == null) return;
        DesktopRelaunchedInstanceDiscovery.DiscoveredInstance details = syncService.findRelaunchedInstanceDetails(instance.id()).orElse(null);
        ResourceManager images = ResourceManager.getInstance();
        BufferedImage icon = remoteHost == null && instance.customIcon() ? images.acquireImage(instance.icon()) : null;
        ServerContentSyncProvider.LinkConfig link = selection.link();
        if (remoteHost == null) localTabSelected();

        Consumer<Object> initializer = draft -> applyRelaunchedDraft(draft, instance, details);
        ServerConfigurationScreen screen = new ServerConfigurationScreen(owner, remoteHost, client, null, initializer, null)
                .withPostCreationTask("Syncing From " + link.sourceName(), (created, progress) -> {
                    if (!(created instanceof Instance server)) return Async.completed("");
                    Async<Void> iconSaved = icon != null && icon != images.getMissingTexture() && LifecycleManager.isLocal(server)
                            ? saveRelaunchedIcon(server, remoteHost, icon, progress) : Async.completed(null);
                    return iconSaved.thenCompose(ignored -> syncService.linkAndSyncNewServer(server, link, progress))
                            .thenApply(outcome -> outcome == null ? "" : outcome.message());
                });
        application().setScreen(screen);
    }

    private Async<Void> saveRelaunchedIcon(Instance server, HostView remoteHost, BufferedImage icon, BiConsumer<String, Integer> progress) {
        progress.accept("Setting Server Icon", 2);
        CompletableFuture<Void> saved = CompletableFuture.supplyAsync(() -> {
            ResourceManager images = ResourceManager.getInstance();
            Identifier id = images.registerImage(icon);
            try {
                return JvmAsyncBridge.toFuture(iconProvider.customizeIcon(server, remoteHost, id, null));
            } finally {
                images.releaseImage(id);
            }
        }, Executors.IO).thenCompose(result -> result);
        return JvmAsyncBridge.fromFuture(saved).exceptionally(failure -> null);
    }

    private static void applyRelaunchedDraft(
            Object draft,
            ServerContentSyncProvider.InstanceOption option,
            DesktopRelaunchedInstanceDiscovery.DiscoveredInstance details) {
        if (!(draft instanceof Instance instance)) {
            return;
        }
        String baseName = option.name().isBlank() ? option.id() : option.name();
        instance.setName(baseName + " Server");
        if (!option.minecraftVersion().isBlank()) {
            instance.setVersionId(option.minecraftVersion());
        }
        String rawLoader = details != null && !details.modLoaderRaw().isBlank()
                ? details.modLoaderRaw()
                : option.loader();
        String normalized = rawLoader == null ? "" : rawLoader.trim().toUpperCase(Locale.ROOT);
        switch (normalized) {
            case "FABRIC" -> {
                instance.setServerSoftwareType("FABRIC");
                instance.setModLoader(ModLoader.FABRIC);
            }
            case "NEOFORGE" -> {
                instance.setServerSoftwareType("NEOFORGE");
                instance.setModLoader(ModLoader.NEOFORGE);
            }
            case "FORGE" -> {
                instance.setServerSoftwareType("FORGE");
                instance.setModLoader(ModLoader.FORGE);
            }
            case "QUILT" -> {
                instance.setServerSoftwareType("QUILT");
                instance.setModLoader(ModLoader.QUILT);
            }
            default -> {
                instance.setServerSoftwareType("VANILLA");
                instance.setModLoader(ModLoader.VANILLA);
            }
        }
        String loaderVersion = details == null ? "" : details.modLoaderVersion();
        if (!loaderVersion.isBlank()) {
            instance.setModLoaderVersion(loaderVersion);
        }
    }

    @Override
    public void createServer(Screen current) {
        createServer(current, null);
    }

    @Override
    public void createServer(Screen current, ServerScreenHost.HostView remoteHost) {
        createServer(current, remoteHost, null, null);
    }

    @Override
    public void createServer(Screen current, ServerScreenHost.HostView remoteHost, Object preset, Consumer<Object> creationCallback) {
        if (remoteHost == null) localTabSelected();
        Object resolvedPreset = preset instanceof String value ? creationPreset(value) : preset;
        application().setScreen(new ServerConfigurationScreen(current, remoteHost, client, resolvedPreset, creationCallback));
    }

    @Override
    public boolean openServerPath(Screen current, String path) {
        if (path == null || path.isBlank()) return false;
        try {
            InstanceManager instances = Rebase.get().getInstanceManager();
            List<Instance> all = new ArrayList<>(instances.getLocalInstances());
            for (RemoteHost host : instances.getRemoteHosts()) {
                all.addAll(instances.getRemoteInstances(host));
            }
            Instance selected = all.stream().filter(Objects::nonNull).filter(instance -> Objects.equals(instance.getPath(), path)).findFirst().orElse(null);
            if (selected == null) return false;
            client.openInstanceInTerminal(current, selected);
            return true;
        } catch (RuntimeException exception) {
            return false;
        }
    }

    @Override
    public void importServer(Screen current) {
        createServer(current, null);
    }

    @Override
    public boolean supports(Action action) {
        return application().supportsDesktopIntegrations() || action == Action.GLOBAL_TERMINAL || action == Action.RESOURCES;
    }

    @Override
    public void openInbox(Screen current) {
        application().setScreen(new InboxScreen(current));
    }

    @Override
    public void openReports(Screen current) {
        application().setScreen(new FeedbackBrowserScreen(current, "Remotely"));
    }

    @Override
    public void openResources(Screen current) {
        application().setScreen(new ResourcePoolScreen(current, client));
    }

    @Override
    public void signIn(Screen current, Runnable onSuccess) {
        application().setScreen(new ReStudioLoginScreen(current, () -> {
            application().setScreen(current);
            if (onSuccess != null) onSuccess.run();
        }));
    }

    @Override
    public void signOut(Screen current) {
        if (impersonating()) {
            endImpersonation();
            return;
        }
        client.storageBreakdownIndex().clear();
        if (ReStudio.getInstance() != null) {
            ReStudio.getInstance().logoutFromWorkOs();
        }
    }

    @Override
    public void openSettings(Screen current) {
        openSettings(current, null);
    }

    @Override
    public void openSettings(Screen current, String initialTab) {
        openSettings(current, initialTab, null);
    }

    @Override
    public void openSettings(Screen current, String initialTab, String setting) {
        RemotelyConfigManager settingsConfig = config();
        if (current instanceof ReScreen parentScreen && settingsConfig != null) {
            application().setScreen(DesktopSettingsScreenFactory.createGlobalSettingsScreen(parentScreen, settingsConfig, initialTab).focusSetting(setting));
            return;
        }
        unavailable(Action.HOST_SETTINGS);
    }

    @Override
    public void openModpackBrowser(Screen current) {
        openModpackBrowser(current, (RemoteHost) null, false);
    }

    public void openModpackBrowser(Screen current, RemoteHost remoteHost, boolean reStudioContext) {
        if (reStudioContext) {
            application().setScreen(JvmResourceMarketplaceAdapter.hostedModpackBrowser(current,
                    selection -> application().setScreen(new ResourcePoolScreen(current, client, selection))));
            return;
        }
        ApplicationHost app = application();
        Runnable open = () -> app.setScreen(JvmResourceMarketplaceAdapter.browser(current, null, ResourceType.MODPACK, true, remoteHost, false));
        if (remoteHost == null && Rebase.get() instanceof RemotelyManager manager && !manager.controllerConnected()) {
            ServerManagerScreen serverManager = current instanceof ServerManagerScreen screen ? screen : null;
            Object tab = serverManager == null ? null : serverManager.tabs().getActiveTab();
            app.notify("Opening Modpack Browser", "Connecting To The Local Controller", ReSyncNotificationLevel.INFO);
            manager.readyLocalProfile().whenComplete((ignored, failure) -> app.execute(() -> {
                if (closed || app.getCurrentScreen() != current || serverManager != null && serverManager.tabs().getActiveTab() != tab) return;
                if (failure == null) open.run();
                else app.notify("Modpack Browser Unavailable", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure);
            }));
            return;
        }
        open.run();
    }

    private void importModpack(RemotelyManager manager, RemoteHost remote, DesktopSshController controller, RemotePath selected) {
        Notification upload = new Notification.Builder().message("Preparing Modpack Import").description(selected.fileName())
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).deduplicate(false).build();
        AtomicBoolean preparing = new AtomicBoolean(true);
        BiConsumer<String, Integer> progress = (detail, percent) -> {
            if (preparing.compareAndSet(true, false)) application().execute(upload::dismiss);
        };
        CompletableFuture<Instance> imported = CompletableFuture.completedFuture(null).thenComposeAsync(ignored -> {
            if (closed || impersonating() || Rebase.get() != manager) return CompletableFuture.failedFuture(new Async.Cancellation());
            Path archive = Path.of(selected.asString());
            if (controller != null) {
                if (manager.connectedSshController(remote) != controller) {
                    return CompletableFuture.failedFuture(new IOException("The SSH Controller Connection Changed"));
                }
                return controller.importModpackArchive(archive, progress);
            }
            return manager.readyLocalProfile().thenCompose(ready -> {
                if (closed || impersonating() || Rebase.get() != manager) return CompletableFuture.failedFuture(new Async.Cancellation());
                return manager.contentPacks().importModpackArchive(archive, progress, true);
            });
        }, Executors.IO);
        JvmAsyncBridge.fromFuture(imported).whenComplete((instance, failure) -> application().execute(() -> {
            if (preparing.compareAndSet(true, false)) upload.dismiss();
            if (failure != null && !closed && !ContentProgress.reported(failure)
                    && !(failure instanceof Async.Cancellation || failure instanceof CancellationException)) {
                application().notify("Modpack Import Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure);
            }
        }));
    }

    @Override
    public void openReactorPlan(Screen current, ServerScreenHost.PlanView plan) {
        if (plan == null || plan.name().isBlank()) {
            openReactorPlans(current);
            return;
        }
        application().setScreen(new ServerConfigurationScreen(current, null, null, client, true, plan.name()));
    }

    @Override
    public void openReactorPlans(Screen current) {
        BrowserUtils.openBrowser("https://restudiomc.net/hosting");
    }

    @Override
    public void openPanel(Screen current, ServerScreenHost.HostView view) {
        if (view == null || view.address().isBlank()) {
            unavailable(Action.OPEN_PANEL);
            return;
        }
        BrowserUtils.openBrowser(view.address());
    }

    private void openImportPicker(Screen current, RemoteHost remote, RemotePath start, RemoteFileSystemProvider provider) {
        RemotelyManager manager = Rebase.get() instanceof RemotelyManager active ? active : null;
        DesktopSshController controller = manager == null || remote == null || remote.isPanelHost() ? null : manager.connectedSshController(remote);
        boolean modpacks = !closed && manager != null && !impersonating()
                && (remote == null || controller != null && controller.supportsModpackImport());
        String instructions = "Double Click A Server Jar Or Start Script";
        if (modpacks) instructions += remote == null ? "\nOr Choose A Modrinth .mrpack Or CurseForge .zip"
                : "\nUse + And Choose Local For A Modrinth .mrpack Or CurseForge .zip";
        FileExplorerScreen.ImportModeConfig mode = FileExplorerScreen.serverImportMode(instructions,
                modpacks ? List.of(".mrpack", ".zip") : List.of());
        RemotePath config = RemotePath.of(DesktopRemotelyPaths.appDir().toString());
        application().setScreen(new FileExplorerScreen(current, null, start, config, mode, provider) {
            @Override
            protected boolean acceptsImportFile(RemotePath path, RemoteFileSystemProvider source) {
                return super.acceptsImportFile(path, source) && (!isModpackArchive(path) || path.isAbsolute() && source.archiveOrigin() == null
                        && "LOCAL".equalsIgnoreCase(source.getMetadata("type")));
            }

            @Override
            protected void importSelection(RemotePath path, RemoteFileSystemProvider source) {
                if (isModpackArchive(path)) importModpack(manager, remote, controller, path);
                else super.importSelection(path, source);
            }

            @Override
            public String getDesktopAppId() {
                return "file-explorer";
            }

            @Override
            public String getDesktopAppTitle() {
                return "Import Server";
            }

            @Override
            public String getDesktopAppIconPath() {
                return "explorer.png";
            }
        });
    }

    private static boolean isModpackArchive(RemotePath path) {
        if (path == null) return false;
        String name = path.fileName().toLowerCase(Locale.ROOT);
        return name.endsWith(".mrpack") || name.endsWith(".zip");
    }

    @Override
    public void openServerImport(Screen current, BiConsumer<RemotePath, RemoteFileSystemProvider> selected) {
        RemotePath directory = RemotePath.of(DesktopRemotelyPaths.appDir().toString());
        FileExplorerScreen.ImportModeConfig mode = new FileExplorerScreen.ImportModeConfig(
                "Import Server", "Select The Server Jar Or Linux Startup Script",
                "No Server Jars Or Startup Scripts", "explorer.png", List.of("jar", "sh"), selected);
        application().setScreen(new FileExplorerScreen(current, null, directory, directory, mode));
    }

    @Override
    public Async<ImportSourceState> serverImportSourceState(RemotePath root, RemoteFileSystemProvider provider) {
        String type = provider.getMetadata("type");
        if ("LOCAL".equalsIgnoreCase(type) && root.isAbsolute()) {
            return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> localImportTarget(root), Executors.IO))
                    .thenCompose(binding -> binding == null ? worldImportState(root, provider) : localImportState(binding, root, provider));
        }
        if ("SSH".equalsIgnoreCase(type)) return sshImportState(root, provider);
        if ("RESTUDIO".equalsIgnoreCase(type) && root.equals(RemotePath.root())) {
            String serverId = provider.getMetadata("serverId");
            RemotelyServerApi api = client.getApiClient();
            if (serverId == null || serverId.isBlank() || api == null) return Async.completed(ImportSourceState.UNAVAILABLE);
            return api.getServerStatus(serverId).thenApply(status -> {
                if (status == null || client.getApiClient() != api) return ImportSourceState.UNAVAILABLE;
                return status.installing ? ImportSourceState.ACTIVE : importSourceState(ServerState.parse(status.currentState));
            });
        }
        return Async.completed(ImportSourceState.UNMANAGED);
    }

    private static Instance.Binding localImportTarget(RemotePath root) {
        Path directory = Path.of(root.asString()).toAbsolutePath().normalize();
        try {
            Instance.Binding binding = InstanceManager.getInstance().localFileTarget(directory);
            return binding != null && binding.metadata().server() ? binding : null;
        } catch (IOException failure) {
            throw new CompletionException(failure);
        }
    }

    private Async<ImportSourceState> localImportState(Instance.Binding binding, RemotePath root, RemoteFileSystemProvider provider) {
        Instance instance = binding.owner();
        if (!currentLocalImportTarget(binding)) return Async.completed(ImportSourceState.UNAVAILABLE);
        if (LifecycleManager.activeOperationId(instance) != null) return Async.completed(ImportSourceState.ACTIVE);
        return localStatus(instance).thenCompose(status -> {
            if (!currentLocalImportTarget(binding) || (status != null && !status.current())) return Async.completed(ImportSourceState.UNAVAILABLE);
            if (LifecycleManager.activeOperationId(instance) != null || status != null && (status.hasActiveProcesses()
                    || "RUNNING".equalsIgnoreCase(status.desiredState()))) return Async.completed(ImportSourceState.ACTIVE);
            boolean originalFolder = Path.of(root.asString()).toAbsolutePath().normalize().equals(Path.of(binding.metadata().path()).toAbsolutePath().normalize());
            if (status != null && status.controllerAvailable()) {
                ImportSourceState observed = status.noKnownSession() ? ImportSourceState.STOPPED : importSourceState(ServerState.parse(status.state()));
                if (observed != ImportSourceState.STOPPED || originalFolder) return Async.completed(observed);
                return checkLocalWorldImportState(binding, root, provider, true);
            }
            ImportSourceState cached = importSourceState(parseState(instance.getState()));
            if (cached == ImportSourceState.ACTIVE) return Async.completed(cached);
            return checkLocalWorldImportState(binding, root, provider, false);
        });
    }

    private static Async<ImportSourceState> checkLocalWorldImportState(Instance.Binding binding, RemotePath root, RemoteFileSystemProvider provider,
                                                                       boolean controllerStopped) {
        return worldImportState(root, provider).thenApply(state -> {
            if (!currentLocalImportTarget(binding)) return ImportSourceState.UNAVAILABLE;
            Instance instance = binding.owner();
            if (LifecycleManager.activeOperationId(instance) != null || (!controllerStopped && importSourceState(parseState(instance.getState())) == ImportSourceState.ACTIVE)) {
                return ImportSourceState.ACTIVE;
            }
            return state;
        });
    }

    private static boolean currentLocalImportTarget(Instance.Binding binding) {
        return binding.settled() && InstanceManager.getInstance().registeredBinding(binding.metadata().id()) == binding;
    }

    private static Async<ImportSourceState> worldImportState(RemotePath root, RemoteFileSystemProvider provider) {
        if (!(provider instanceof JvmFileSystemAdapter)) return Async.completed(ImportSourceState.UNMANAGED);
        FileSystemProvider local = JvmRemoteFileSystemProvider.legacy(provider);
        if (!(local instanceof LocalHostFileSystem || local instanceof ControllerTrashFileSystem controller && controller.localAccess())) {
            return Async.completed(ImportSourceState.UNMANAGED);
        }
        RootedFileSystem files = provider.rooted();
        if (files == null) return Async.completed(ImportSourceState.UNMANAGED);
        return files.read(root, root.resolve("server.properties"), 64 * 1024).thenCompose(properties -> {
            if (!properties.exists()) return Async.completed(ImportSourceState.UNMANAGED);
            return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
                Properties configuration = new Properties();
                try { configuration.load(new StringReader(properties.text())); }
                catch (IOException | IllegalArgumentException invalid) { return ImportSourceState.UNMANAGED; }
                Path server = Path.of(root.asString());
                try {
                    Path world = MinecraftWorldPaths.worldRoot(server, configuration);
                    return switch (LocalNbtFileSource.worldSession(server, world)) {
                        case INACTIVE -> ImportSourceState.STOPPED;
                        case ACTIVE -> ImportSourceState.ACTIVE;
                        case UNKNOWN -> ImportSourceState.UNMANAGED;
                    };
                } catch (InvalidPathException invalid) { return ImportSourceState.UNMANAGED; }
            }, Executors.IO));
        }).exceptionally(failure -> ImportSourceState.UNMANAGED);
    }

    private static Async<ImportSourceState> sshImportState(RemotePath root, RemoteFileSystemProvider provider) {
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> sshImportTarget(root, provider), Executors.IO))
                .thenCompose(target -> {
                    if (target == null) return Async.completed(ImportSourceState.UNMANAGED);
                    Instance.Binding binding = target.binding();
                    Instance instance = binding.owner();
                    if (!currentSshImportTarget(target, provider) || binding.backend() == null) return Async.completed(ImportSourceState.UNAVAILABLE);
                    ExecutionProvider execution = binding.backend().getExecution();
                    if (execution == null) return Async.completed(ImportSourceState.UNAVAILABLE);
                    if (LifecycleManager.activeOperationId(instance) != null) return Async.completed(ImportSourceState.ACTIVE);
                    return JvmAsyncBridge.fromFuture(execution.getStatus()).thenApply(status -> {
                        if (status == null || !currentSshImportTarget(target, provider)) return ImportSourceState.UNAVAILABLE;
                        if (LifecycleManager.activeOperationId(instance) != null) return ImportSourceState.ACTIVE;
                        return status.state() == InstanceState.STOPPED && !status.detail().isBlank() && ServerState.parse(status.detail()) == ServerState.UNKNOWN
                                ? ImportSourceState.UNAVAILABLE : importSourceState(parseState(status.state()));
                    });
                });
    }

    private static SshImportTarget sshImportTarget(RemotePath root, RemoteFileSystemProvider provider) {
        InstanceManager instances = InstanceManager.getInstance();
        RemoteHost host = findHostById(instances, provider.getMetadata("hostId"));
        if (host == null || !sameSshImportHost(host, provider)) return null;
        RemotePath directory = provider.canonicalPath(root);
        List<Instance> matches = instances.getRemoteInstances(host).stream().filter(Instance::isServer)
                .filter(instance -> !instance.isTemporary() && instance.getPath() != null && !instance.getPath().isBlank())
                .filter(instance -> directory.equals(provider.canonicalPath(RemotePath.of(instance.getPath())))).toList();
        if (matches.isEmpty()) return null;
        if (matches.size() != 1) throw new IllegalStateException("Select A Source Folder With One Registered Server");
        Instance.Binding binding = matches.getFirst().catalogBinding();
        if (binding == null) throw new IllegalStateException("The Source Server Identity Is Unavailable");
        return new SshImportTarget(host, binding);
    }

    private static boolean currentSshImportTarget(SshImportTarget target, RemoteFileSystemProvider provider) {
        InstanceManager instances = InstanceManager.getInstance();
        RemoteHost host = target.host();
        Instance.Binding binding = target.binding();
        return binding.settled() && findHostById(instances, host.hostId) == host && sameSshImportHost(host, provider)
                && instances.getRemoteInstancesById(host, binding.metadata().id()).contains(binding.owner());
    }

    private static boolean sameSshImportHost(RemoteHost host, RemoteFileSystemProvider provider) {
        return !host.isPanelHost() && Objects.equals(host.hostId, provider.getMetadata("hostId")) && Objects.equals(host.getIp(), provider.getMetadata("host"))
                && Objects.equals(host.getUser(), provider.getMetadata("user"))
                && Integer.toString(host.getPort()).equals(provider.getMetadata("port"));
    }

    private record SshImportTarget(RemoteHost host, Instance.Binding binding) { }

    private static ImportSourceState importSourceState(ServerState state) {
        return switch (state) {
            case STOPPED, CRASHED -> ImportSourceState.STOPPED;
            case UNKNOWN -> ImportSourceState.UNAVAILABLE;
            default -> ImportSourceState.ACTIVE;
        };
    }

    @Override
    public Async<RemoteFileSystemProvider> serverImportFiles(String serverId) {
        if (serverId == null || serverId.isBlank()) {
            return Async.failed(new IllegalArgumentException("Import Server Identity Is Required"));
        }
        RestudioSnapshot resident = currentRestudioSnapshot(false);
        if (resident != null && resident.inventory().servers().stream().anyMatch(server -> serverId.equals(restudioIdentifier(server)))) {
            return resolveReactorExplorerFiles(serverId, restudioBridgeInstances.get(serverId));
        }
        return restudioServers().thenCompose(servers -> {
            if (servers.stream().noneMatch(server -> serverId.equals(restudioIdentifier(server)))) {
                return Async.failed(new IllegalStateException("Import Server Is Unavailable"));
            }
            return resolveReactorExplorerFiles(serverId, restudioBridgeInstances.get(serverId));
        });
    }

    private Async<RemoteFileSystemProvider> resolveReactorExplorerFiles(String identifier, Instance instance) {
        ReStudio studio = ReStudio.getInstance();
        if (studio == null || instance == null) return Async.failed(new IllegalStateException("Reactor Server Is Unavailable"));
        String authority = restudioAccountKey(studio, studio.authority());
        return Async.supplyAsync(() -> {
            if (ReStudio.getInstance() != studio || !studio.isAuthenticated() || authority.isBlank()
                    || !authority.equals(restudioAccountKey(studio, studio.authority())) || restudioBridgeInstances.get(identifier) != instance) {
                throw new IllegalStateException("Reactor Server Is Unavailable");
            }
            RemoteFileSystemProvider provider = FileExplorerProviders.forInstance(instance);
            if (!provider.operationCapability(CapabilityIds.FILES, List.of(), null).available()) {
                throw new IllegalStateException("Reactor Server Files Are Unavailable");
            }
            return provider;
        });
    }

    @Override
    public ImportArchive serverImportArchive(long sourceBytes, Supplier<Async<Void>> beforeUpload, Runnable extracting) {
        return new ReactorImportArchive(this::importArchiveBackend, sourceBytes, beforeUpload, extracting);
    }

    private ReStudioBackend importArchiveBackend(RemoteFileSystemProvider destination) {
        String identifier = destination.getMetadata("serverId");
        Instance instance = identifier == null ? null : restudioBridgeInstances.get(identifier);
        if (instance == null || !(instance.currentBackend() instanceof ReStudioBackend backend)
                || backend.getFileSystem().logical() != destination) return null;
        return backend;
    }

    @Override
    public Supplier<ServerImportSource.Digest> serverImportDigest() {
        return () -> {
            try {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                return new ServerImportSource.Digest() {
                    @Override public void update(byte[] bytes) { digest.update(bytes); }
                    @Override public String finish() { return HexFormat.of().formatHex(digest.digest()); }
                };
            } catch (NoSuchAlgorithmException failure) {
                throw new IllegalStateException("SHA-256 Is Unavailable", failure);
            }
        };
    }

    private void openRemoteImportExplorer(Screen current, RemoteHost host, Instance selected) {
        Map<String, String> credentials = new LinkedHashMap<>();
        credentials.put("hostId", host.hostId);
        credentials.put("host", host.getIp());
        String type = host.getType().toUpperCase(Locale.ROOT);
        RemotePath start = RemotePath.root();
        if (host.isPanelHost()) {
            credentials.put("apiUrl", host.getIp());
            if (selected != null && selected.getBackendConfig() != null && selected.getBackendConfig().credentials != null) {
                credentials.putAll(selected.getBackendConfig().credentials);
            }
            credentials.put("hostId", host.hostId);
            credentials.put("host", host.getIp());
            start = RemotePath.of(selected == null || selected.getPath() == null ? "/" : selected.getPath());
        } else {
            credentials.put("port", String.valueOf(host.getPort()));
            credentials.put("user", host.getUser());
            credentials.put("authMode", host.getAuthMode());
            if (host.getPassword() != null && !host.getPassword().isBlank()) {
                credentials.put("password", host.getPassword());
            }
            if (host.getKeyPath() != null && !host.getKeyPath().isBlank()) {
                credentials.put("keyPath", host.getKeyPath());
            }
            if (host.getInstanceRegistryPath() != null && !host.getInstanceRegistryPath().isBlank()) {
                credentials.put("registryPath", host.getInstanceRegistryPath());
            }
            type = "SSH";
        }
        RemoteFileSystemProvider provider = FileExplorerProviders.resolve(type, credentials, selected == null ? "" : selected.getInstanceId());
        String home = provider.getMetadata("homeDir");
        if (home != null && !home.isBlank() && selected == null) {
            start = RemotePath.of(home);
        }
        openImportPicker(current, host, start, provider);
    }

    private static Instance resolveRemoteInstance(RemoteHost host, ServerModels.ClientServerView server) {
        if (host == null) {
            return null;
        }
        List<Instance> instances = Rebase.get().getInstanceManager().getRemoteInstances(host);
        if (server != null) {
            Instance selected = instances.stream().filter(instance -> Objects.equals(serverId(server), instance.getInstanceId())).findFirst().orElse(null);
            if (selected != null) {
                return selected;
            }
        }
        return instances.isEmpty() ? null : instances.getFirst();
    }

    private static String serverId(ServerModels.ClientServerView server) {
        if (server == null) {
            return "";
        }
        return server.identifier == null || server.identifier.isBlank() ? server.uuid : server.identifier;
    }

    private static Instance instance(Object value) {
        return value instanceof Instance result ? result : null;
    }

    private static ServerScreenHost.ServerState parseState(InstanceState state) {
        return state == null ? ServerScreenHost.ServerState.UNKNOWN : switch (state) {
            case STOPPED -> ServerScreenHost.ServerState.STOPPED;
            case STARTING -> ServerScreenHost.ServerState.STARTING;
            case RUNNING, SAVING, SAVED -> ServerScreenHost.ServerState.RUNNING;
            case STOPPING -> ServerScreenHost.ServerState.STOPPING;
            case CRASHED -> ServerScreenHost.ServerState.CRASHED;
            case INSTALLING -> ServerScreenHost.ServerState.INSTALLING;
        };
    }

    private static boolean isLocalInstance(Instance instance) {
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().type == null) return true;
        String type = instance.getBackendConfig().type;
        return type.isBlank() || "LOCAL".equalsIgnoreCase(type);
    }

    public static boolean isSshInstance(Instance instance) {
        BackendConfig config = instance == null ? null : instance.getBackendConfig();
        return config != null && "SSH".equalsIgnoreCase(config.type);
    }

    private static boolean isSshView(ServerModels.ClientServerView server) {
        return server != null && "SSH".equalsIgnoreCase(server.backendType);
    }

    private static ServerScreenHost.HostView toHostView(RemoteHost host) {
        return new ServerScreenHost.HostView(host.hostId, host.name, host.getType(), host.getIp(), host.getPort(),
                host.isPanelHost() || host.getExistingSshManager() != null && host.getExistingSshManager().isConnected(), host.isPanelHost(),
                host.getUser(), host.getAuthMode(), host.getKeyPath(), host.getInstanceRegistryPath(),
                host.getPassword(), host.getApiKey(), host.getKeyPassphrase(), host.getHomePath());
    }

    private static RemoteHost findHost(ServerScreenHost.HostView view) {
        if (view == null || view.id().isBlank()) return null;
        try {
            return findHostById(Rebase.get().getInstanceManager(), view.id());
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private static RemotelyConfigManager config() {
        try {
            return Rebase.get().getConfigManager() instanceof RemotelyConfigManager config ? config : null;
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private RemotelyConfigStore recentConfig() {
        RemotelyConfigStore configured = client.getComposition().configManager();
        return configured == null ? config() : configured;
    }

    private static RemoteHost findHostById(InstanceManager instances, String id) {
        if (instances == null || id == null || id.isBlank()) {
            return null;
        }
        return instances.getRemoteHosts().stream().filter(Objects::nonNull).filter(host -> Objects.equals(id, host.hostId)).findFirst().orElse(null);
    }

    private static RemoteHost findHost(Instance instance) {
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().credentials == null) {
            return null;
        }
        Map<String, String> credentials = instance.getBackendConfig().credentials;
        try {
            InstanceManager instances = Rebase.get().getInstanceManager();
            String hostId = credentials.getOrDefault("hostId", "");
            if (!hostId.isBlank()) {
                RemoteHost byId = findHostById(instances, hostId);
                if (byId != null) return byId;
            }
            String address = credentials.getOrDefault("host", "");
            return instances.getRemoteHosts().stream().filter(Objects::nonNull)
                    .filter(host -> Objects.equals(address, host.getIp())).findFirst().orElse(null);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    private Instance resolve(ServerModels.ClientServerView server) {
        if (server == null || CollaborationComposition.isGuest(server)) {
            return null;
        }
        String identifier = restudioIdentifier(server);
        String hostId = desktopHostId(server);
        if (hostId.isBlank()) {
            if (isSshView(server)) return null;
            Instance transientInstance = restudioBridgeInstances.get(identifier);
            if (transientInstance != null) return transientInstance;
        }
        try {
            InstanceManager instances = Rebase.get().getInstanceManager();
            if (!hostId.isBlank()) {
                RemoteHost host = findHostById(instances, hostId);
                if (host == null) return null;
                List<Instance> matches = instances.getRemoteInstancesById(host, identifier);
                if ("SSH".equalsIgnoreCase(host.getType())) return unambiguousSshServer(server, matches);
                return matches.stream()
                        .filter(candidate -> matchesDesktopIdentity(server, candidate))
                        .findFirst().orElse(null);
            }
            if (!identifier.isBlank()) {
                Instance value = instances.getInstanceById(identifier);
                if (value != null) {
                    return value;
                }
            }
        } catch (RuntimeException failure) {
            ReLog.logger(LogTypes.INSTANCE_LIFECYCLE).component(DesktopServerHost.class).operation("Resolve Server")
                    .with("server", identifier).error("Server could not be resolved", failure);
        }
        return null;
    }

    static Instance unambiguousSshServer(ServerModels.ClientServerView server, List<Instance> matches) {
        if (restudioIdentifier(server).isBlank() || matches.size() != 1) return null;
        Instance match = matches.getFirst();
        return matchesDesktopIdentity(server, match) ? match : null;
    }

    private ServerModels.ClientServerView desktopServerView(Instance instance) {
        return toServerView(instance);
    }

    static boolean matchesDesktopIdentity(ServerModels.ClientServerView server, Instance instance) {
        if (server == null || instance == null || !Objects.equals(restudioIdentifier(server), instance.getInstanceId())) return false;
        String hostId = desktopHostId(server);
        if (!hostId.isBlank() && !Objects.equals(hostId, desktopHostId(instance))) return false;
        String path = server.environment == null ? null : server.environment.get(DESKTOP_SSH_PATH);
        return path == null || Objects.equals(path, instance.getPath());
    }

    static String desktopHostId(ServerModels.ClientServerView server) {
        if (server == null || server.environment == null) return "";
        return Objects.toString(server.environment.get(DESKTOP_HOST_ID), "");
    }

    static String desktopHostId(Instance instance) {
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().credentials == null) return "";
        String hostId = Objects.toString(instance.getBackendConfig().credentials.get("hostId"), "");
        if (!hostId.isBlank()) return hostId;
        RemoteHost host = findHost(instance);
        return host == null ? "" : Objects.toString(host.hostId, "");
    }

    private static String restudioIdentifier(ServerModels.ClientServerView server) {
        if (server == null) return "";
        if (server.identifier != null && !server.identifier.isBlank()) return server.identifier;
        if (server.uuid != null && !server.uuid.isBlank()) return server.uuid;
        return "";
    }

    private static boolean isReStudioTarget(ServerModels.ClientServerView server) {
        return server != null && "RESTUDIO".equalsIgnoreCase(server.backendType);
    }

    private static String restudioIdentifier(Instance instance) {
        if (instance == null || instance.getBackendConfig() == null || instance.getBackendConfig().credentials == null
                || !"RESTUDIO".equalsIgnoreCase(instance.getBackendConfig().type)) return "";
        String identifier = instance.getBackendConfig().credentials.get("identifier");
        return identifier == null ? "" : identifier;
    }

    private synchronized void watchRestudioInventory() {
        if (closed || !installed) return;
        ReStudio studio = ReStudio.getInstance();
        ReStudio.Authority authority = studio.authority();
        String key = restudioAccountKey(studio, authority);
        if (studio != restudioInventoryOwner || !key.equals(restudioAuthorityKey)) {
            closeRestudioInventory();
            restudioInventoryOwner = studio;
            restudioAuthorityKey = key;
            clearRestudioBridge();
        }
        if (authority == null) return;
        LiveSession session = studio.reactorSessions().account();
        if (session == restudioInventorySession) return;
        closeRestudioInventory();
        restudioInventorySession = session;
        restudioInventorySubscription = session.subscribe("servers", message -> {
            if ("event".equals(message.op()) || "resync".equals(message.op())) queueRestudioRefresh(session);
        });
        session.start();
    }

    private static String restudioAccountKey(ReStudio studio, ReStudio.Authority authority) {
        return authority == null ? "" : authority.userId() + ":" + authority.sessionId() + ":"
                + studio.getEnvironment().name() + ":" + studio.getApi().getBaseUrl();
    }

    private synchronized void queueRestudioRefresh(LiveSession session) {
        if (closed || session != restudioInventorySession || restudioRefreshTask != null) return;
        String account = restudioAuthorityKey;
        restudioRefreshTask = client.getComposition().scheduler().schedule(() -> application().execute(() -> {
            watchRestudioInventory();
            List<RestudioScope> refresh = new ArrayList<>(2);
            synchronized (DesktopServerHost.this) {
                if (closed || session != restudioInventorySession || !account.equals(restudioAuthorityKey)) return;
                restudioRefreshTask = null;
                synchronized (restudioLoadLock) {
                    for (RestudioScope scope : restudioScopes) {
                        if (!scope.admitted && scope.load == null) continue;
                        scope.generation++;
                        scope.notify = true;
                        if (scope.load == null) refresh.add(scope);
                    }
                }
            }
            for (RestudioScope scope : refresh) restudioServers(scope.allUsers);
        }), Duration.ofMillis(150));
    }

    private synchronized void closeRestudioInventory() {
        if (restudioRefreshTask != null) restudioRefreshTask.cancel();
        restudioRefreshTask = null;
        if (restudioInventorySubscription != null) {
            try {
                restudioInventorySubscription.close();
            } catch (Exception ignored) {
            }
        }
        restudioInventorySubscription = null;
        restudioInventorySession = null;
    }

    private void retireRestudioInstance(Instance instance) {
        Map<Consumer<ServerScreenHost.ServerState>, Consumer<InstanceState>> listeners = stateListeners.remove(instance);
        if (listeners != null) listeners.values().forEach(instance::removeStateListener);
        Executors.IO.execute(() -> {
            try { client.getSessionManager().shutdown(instance); }
            finally { instance.setBackendConfig(null); }
        });
    }

    private void clearRestudioBridge() {
        clearPluginForwarding();
        List<Instance> retired;
        synchronized (restudioLoadLock) {
            for (RestudioScope scope : restudioScopes) {
                scope.load = null;
                scope.generation++;
                scope.snapshot = null;
                scope.admitted = false;
                scope.notify = false;
            }
            retired = List.copyOf(restudioBridgeInstances.values());
            restudioBridgeInstances.clear();
            restudioBridgeViews.clear();
        }
        retired.forEach(this::retireRestudioInstance);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private static ModLoader creationPreset(String value) {
        try {
            return ModLoader.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (RuntimeException exception) {
            return ModLoader.VANILLA;
        }
    }

    private static String instanceOrderKey(Instance instance) {
        BackendConfig config = instance == null ? null : instance.getBackendConfig();
        if (config != null && "RESTUDIO".equalsIgnoreCase(config.type)) {
            String identifier = config.credentials == null ? "" : config.credentials.get("identifier");
            if (identifier != null && !identifier.isBlank()) return "RESTUDIO_" + identifier;
        }
        if (config != null && PteroBackend.isPanelType(config.type)) {
            String hostId = config.credentials == null ? "" : config.credentials.getOrDefault("hostId", "");
            String identifier = config.credentials == null ? "" : config.credentials.getOrDefault("identifier", "");
            if (!identifier.isBlank()) return config.type.toUpperCase(Locale.ROOT) + "_" + hostId + "_" + identifier;
        }
        return instance == null ? "" : instance.getInstanceId();
    }

    private static ServerModels.ClientServerView toServerView(Instance instance) {
        ServerModels.ClientServerView result = new ServerModels.ClientServerView();
        result.identifier = instance.getInstanceId();
        result.uuid = instance.getInstanceId();
        result.name = instance.getName();
        result.description = "Local Server";
        result.loader = instance.getModLoader() == null ? "" : instance.getModLoader().name();
        result.version = instance.getVersionId();
        result.isInstalling = instance.getState() == InstanceState.INSTALLING;
        result.nodeName = instance.getBackendConfig() == null || instance.getBackendConfig().type == null
                ? "Local" : instance.getBackendConfig().type;
        result.backendType = instance.getBackendConfig() == null || instance.getBackendConfig().type == null
                || instance.getBackendConfig().type.isBlank() ? "LOCAL" : instance.getBackendConfig().type;
        result.environment = new LinkedHashMap<>();
        result.environment.put("backend", result.nodeName);
        result.environment.put("state", instance.getState() == null ? "offline" : instance.getState().name().toLowerCase(Locale.ROOT));
        String hostId = desktopHostId(instance);
        if (!hostId.isBlank()) result.environment.put(DESKTOP_HOST_ID, hostId);
        if (isSshInstance(instance) && instance.getPath() != null) result.environment.put(DESKTOP_SSH_PATH, instance.getPath());
        return result;
    }
}
