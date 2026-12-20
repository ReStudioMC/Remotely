package redxax.oxy.remotely.ui.server;

import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.content.app.PackInstalls;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.ui.controller.ControllerRecoveryReview.RecoveryServer;
import restudio.rebase.rewind.RewindFeatures;
import restudio.rebase.platform.ExternalOpenResult;
import restudio.rebase.collaboration.ServerCollaborationModels;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.DirectControllerLink;
import restudio.rebase.developer.search.BackupStartSearch;

import redxax.oxy.remotely.servers.ReProxyTarget;
import redxax.oxy.remotely.ui.settings.controllers.ReProxyAddresses;
import restudio.rebase.reproxy.ReProxyModels.AddressSpec;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.reproxy.ReProxyModels.Suffix;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.ui.screens.resources.ResourceForwarding;

import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.ui.settings.controllers.ControllerProxySettings;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import redxax.oxy.remotely.network.NetworkAdoptionReport;
import redxax.oxy.remotely.network.NetworkCreationMember;
import redxax.oxy.remotely.network.HostedNetworkPendingStore;
import redxax.oxy.remotely.network.protocol.NetworkOperationStatus;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.config.RemotelyRecentItem;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.session.TerminalSession;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewLease;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentTarget;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rebase.api.unified.internal.StandardOutputStateParser;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.storage.StorageBreakdownIndex;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.restudio.api.ReStudioAdminClient;
import restudio.rebase.resource.ResourcePoolModels;
import restudio.rebase.resource.ResourcePoolClient;
import restudio.rebase.resource.ServerImportSource;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.ui.session.FileTree;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.List;
import java.util.Locale;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public interface ServerScreenHost {
    default boolean reviewLocalControllerRecovery() { return false; }

    default List<RecoveryServer> desktopRecovery(HostView host, ControllerProjection projection, ControllerWorkspace[] workspaces) {
        return List.of();
    }

    default Async<ControllerProjection> recoveryProjection(HostView host) {
        return Async.failed(new UnsupportedOperationException("Open The Remotely App Or Mod To Review Local Or SSH Controller Recovery"));
    }

    default CollaborationComposition collaboration() { return null; }

    default CollaborationGuestTarget collaborationGuest(Object target) {
        CollaborationComposition composition = collaboration();
        return composition == null ? null : composition.guest(target);
    }

    default ServerCollaborationSettingsProvider collaborationSettings(Object target) {
        return ServerCollaborationSettingsProvider.unavailable();
    }

    record StorageFiles(RemoteFileSystemProvider provider, RemotePath root,
                        Function<String, Async<StorageBreakdownIndex.IndexedDirectory>> indexed) {
        public StorageFiles(RemoteFileSystemProvider provider, RemotePath root) {
            this(provider, root, null);
        }

        public StorageFiles {
            provider = Objects.requireNonNull(provider, "provider");
            root = Objects.requireNonNull(root, "root");
        }
    }

    default StorageFiles storageFiles(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return new StorageFiles(guest.files(), guest.files().initialPath());
        return new StorageFiles(RemoteFileSystemProvider.unavailable(), RemotePath.root());
    }

    default String serverTabKey(Object target) {
        return CollaborationComposition.isGuest(target) ? "" : detailsTarget(target).id();
    }

    default Runnable captureDeletedServerTabs(ServerModels.ClientServerView server) {
        String key = serverTabKey(server);
        StorageFiles files = storageFiles(server);
        FileTree tree = FileTree.capture(files.provider(), files.root());
        AccountIdentity account = accountIdentity();
        return () -> {
            AccountIdentity current = accountIdentity();
            if (account.authenticated() != current.authenticated() || !Objects.equals(account.subjectId(), current.subjectId())) return;
            for (Screen screen : ScreenManager.getInstance().getOpenScreens()) {
                if (screen instanceof ServerDetailsScreen details) details.closeDeletedServerTabs(this, key);
                if (tree != null) tree.closeTabs(screen);
            }
        };
    }

    default RewindFeature rewindFeature(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        return guest == null ? RewindFeatures.forTarget(target, identity(target).id()) : guest.rewindFeature();
    }

    default Object collaborationRouteTarget(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        return guest == null ? target : guest.view();
    }

    default Object fileSourceOwner(Object target) { return application(); }

    default Object currentFileSourceOwner(Object target) { return fileSourceOwner(target); }

    default void addFileSourceChangeListener(Runnable listener) {
    }

    default void removeFileSourceChangeListener(Runnable listener) {
    }

    default BackupStartSearch.Backend startBackups(ReScreen owner, Object target) {
        return BackupStartSearch.Backend.unavailable("Backups Are Unavailable For This Server");
    }

    default HttpTransport weatherTransport() { return null; }
    enum ServerManagerMode {
        FULL,
        REACTOR_ONLY
    }

    default ServerManagerMode serverManagerMode() {
        return ServerManagerMode.FULL;
    }

    enum ServerState {
        UNKNOWN,
        STOPPED,
        STARTING,
        RUNNING,
        STOPPING,
        CRASHED,
        INSTALLING;

        public static ServerState parse(String value) {
            if (value == null || value.isBlank()) return UNKNOWN;
            return switch (value.trim().toUpperCase(Locale.ROOT)) {
                case "OFFLINE", "STOPPED" -> STOPPED;
                case "STARTING", "STARTED" -> STARTING;
                case "RUNNING", "ONLINE", "SAVING", "SAVED" -> RUNNING;
                case "STOPPING" -> STOPPING;
                case "CRASHED", "FAILED" -> CRASHED;
                case "INSTALLING", "INSTALL" -> INSTALLING;
                default -> UNKNOWN;
            };
        }
    }

    enum ServerIconAccent {
        DEFAULT,
        NICE,
        CALM,
        DANGER
    }

    record ServerMetrics(long uptimeMs, double cpuPercent, long memoryBytes, long memoryLimitBytes, int players,
                         int maxPlayers) {
    }

    default Async<String> connectionInfo(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        return guest == null ? Async.completed("") : guest.connectionInfo();
    }

    default String reProxyAddress(Object target) {
        return "";
    }

    default ResourceForwarding serverResourceForwarding(Object target) {
        return ResourceForwarding.none();
    }

    default Async<List<ResourceContainerItem>> serverResources(Object target) {
        ContentResourceUi ui = sshResources(serverView(target));
        if (ui != null) return ui.provider().load(false);
        return Async.completed(List.of());
    }

    default ContentResourceUi sshResources(ServerModels.ClientServerView server) { return null; }

    default AsyncServerScheduleFeature sshSchedules(ServerModels.ClientServerView server) { return null; }

    default BackupSettingsProvider sshBackups(ServerModels.ClientServerView server, RemoteServerConfigurationTarget draft) {
        return BackupSettingsProvider.unavailable(false, true, "Controller Backups Are Unavailable");
    }

    default ResourceContainerProvider resourceSearchProvider(Object target) { return null; }

    default ResourceMarketplaceProvider resourceSearchMarketplace(Object target) { return null; }

    default ResourceBrowserContext resourceSearchContext(Object target, ResourceMarketplaceProvider marketplace) { return null; }

    default Async<Void> reconcileServerResources(Object target) {
        return serverResourceForwarding(target).reconcile();
    }

    default void openServerReProxySettings(Screen current, Object target) {
    }

    default ReProxyAddresses reProxyAddresses(Object target) {
        return null;
    }

    default boolean localPortOpen(Object target) {
        return false;
    }

    record LocalStatus(boolean controllerAvailable, boolean knownSession, boolean ready, String state, String desiredState,
                       Integer exitCode, String lastError, long pid, long wrapperPid, long serverPid, List<Long> pids, long startTimeMs, long stopTimeMs,
                       Object observationOwner, String epoch, long generation, long revision,
                       BooleanSupplier observationCurrent, Consumer<Runnable> observationApply) {
        public LocalStatus(boolean controllerAvailable, boolean knownSession, boolean ready, String state, String desiredState,
                           Integer exitCode, String lastError, long pid, long wrapperPid, long serverPid, List<Long> pids, long startTimeMs) {
            this(controllerAvailable, knownSession, ready, state, desiredState, exitCode, lastError, pid, wrapperPid, serverPid, pids, startTimeMs,
                    0, null, "", 0, 0, () -> true, Runnable::run);
        }

        public boolean current() {
            return observationCurrent.getAsBoolean();
        }

        public void apply(Runnable action) {
            observationApply.accept(action);
        }

        public LocalStatus(boolean knownSession, boolean ready, String state, String desiredState, Integer exitCode,
                           String lastError, boolean hasActiveProcesses) {
            this(true, knownSession, ready, state, desiredState, exitCode, lastError, 0, 0, 0,
                    hasActiveProcesses ? List.of(1L) : List.of(), 0);
        }

        public LocalStatus(boolean knownSession, boolean ready, String state, String desiredState, Integer exitCode,
                           String lastError) {
            this(true, knownSession, ready, state, desiredState, exitCode, lastError, 0, 0, 0, List.of(), 0);
        }

        public LocalStatus {
            state = state == null ? "" : state;
            desiredState = desiredState == null ? "" : desiredState;
            lastError = lastError == null ? "" : lastError;
            pids = pids == null ? List.of() : List.copyOf(pids);
            epoch = epoch == null ? "" : epoch;
            Objects.requireNonNull(observationCurrent);
            Objects.requireNonNull(observationApply);
        }

        public boolean hasActiveProcesses() {
            return pid > 0 || wrapperPid > 0 || serverPid > 0 || pids.stream().anyMatch(value -> value != null && value > 0);
        }

        public boolean noKnownSession() {
            return controllerAvailable && !knownSession;
        }

        public boolean stoppedWithoutProcesses() {
            String normalized = state.trim().toUpperCase(Locale.ROOT);
            return !hasActiveProcesses() && ("STOPPED".equals(normalized) || "CRASHED".equals(normalized));
        }
    }

    default boolean isStaleLocalStatus(Object target, LocalStatus status) {
        return status != null && !status.current();
    }

    default void applyLocalStatus(Object target, LocalStatus status, TerminalSession session) {
        if (target != null && status != null && !status.state().isBlank()) {
            status.apply(() -> setState(target, ServerState.parse(status.state())));
        }
    }

    record ServerIdentity(String id, String name, String backendType, String path, boolean server, boolean local,
                          boolean installing) {
        public ServerIdentity {
            id = id == null ? "" : id;
            name = name == null || name.isBlank() ? id : name;
            backendType = backendType == null ? "" : backendType;
            path = path == null ? "" : path;
        }
    }

    record AccountIdentity(boolean authenticated, String subjectId, String displayName, String avatarAsset) {
        public AccountIdentity {
            subjectId = subjectId == null ? "" : subjectId;
            displayName = displayName == null || displayName.isBlank() ? authenticated ? "Account" : "Sign In" : displayName;
            avatarAsset = avatarAsset == null || avatarAsset.isBlank() ? "steve.png" : avatarAsset;
        }
    }

    record EnvironmentNotice(String label, String description, String icon) {
        public EnvironmentNotice {
            label = label == null ? "" : label;
            description = description == null ? "" : description;
            icon = icon == null || icon.isBlank() ? "info.png" : icon;
        }

        public boolean visible() {
            return !label.isBlank();
        }
    }

    default EnvironmentNotice environmentNotice() {
        return new EnvironmentNotice("", "", "");
    }

    record ImportResult(int imported, int failed, boolean resourcesChanged, boolean worldsChanged) {
    }

    interface TerminalDataStream {
        Async<Void> stream(BiConsumer<Integer, String> onLine);

        void stop();

        default boolean ownedSubscription() { return false; }
    }

    record HostView(String id, String name, String type, String address, int port, boolean connected, boolean panel,
                    String user, String authMode, String keyPath, String registryPath,
                    String password, String apiKey, String keyPassphrase, String homePath) {
        public HostView(String id, String name, String type, String address, int port, boolean connected, boolean panel) {
            this(id, name, type, address, port, connected, panel, "", "PASSWORD", "", "", "", "", "");
        }

        public HostView(String id, String name, String type, String address, int port, boolean connected, boolean panel,
                        String user, String authMode, String keyPath, String registryPath) {
            this(id, name, type, address, port, connected, panel, user, authMode, keyPath, registryPath, "", "", "");
        }

        public HostView(String id, String name, String type, String address, int port, boolean connected, boolean panel,
                        String user, String authMode, String keyPath, String registryPath,
                        String password, String apiKey, String keyPassphrase) {
            this(id, name, type, address, port, connected, panel, user, authMode, keyPath, registryPath, password, apiKey, keyPassphrase, "");
        }

        public HostView {
            id = id == null ? "" : id;
            name = name == null || name.isBlank() ? id : name;
            type = type == null || type.isBlank() ? "SSH" : type;
            address = address == null ? "" : address;
            user = user == null ? "" : user;
            authMode = authMode == null || authMode.isBlank() ? "PASSWORD" : authMode;
            keyPath = keyPath == null ? "" : keyPath;
            registryPath = registryPath == null ? "" : registryPath;
            password = password == null ? "" : password;
            apiKey = apiKey == null ? "" : apiKey;
            keyPassphrase = keyPassphrase == null ? "" : keyPassphrase;
            homePath = homePath == null ? "" : homePath;
        }

        public HostView withConnected(boolean value) {
            return new HostView(id, name, type, address, port, value, panel, user, authMode, keyPath, registryPath,
                    password, apiKey, keyPassphrase, homePath);
        }
    }

    final class SshHostKeyChanged extends IllegalStateException {
        public SshHostKeyChanged() { super("The Saved SSH Host Fingerprint Does Not Match"); }
    }

    final class SshHostRouteUnavailable extends IllegalStateException {
        public SshHostRouteUnavailable(String message) { super(message); }
    }

    record RemoteHostDraft(String id, String name, String user, String address, int port, String type, String authMode,
                           String password, String apiKey, String keyPath, String keyPassphrase, String registryPath, String homePath) {
        public RemoteHostDraft(String id, String name, String user, String address, int port, String type, String authMode,
                               String password, String apiKey, String keyPath, String keyPassphrase, String registryPath) {
            this(id, name, user, address, port, type, authMode, password, apiKey, keyPath, keyPassphrase, registryPath, "");
        }

        public RemoteHostDraft {
            id = id == null ? "" : id;
            name = name == null ? "" : name.trim();
            user = user == null ? "" : user.trim();
            address = address == null ? "" : address.trim();
            type = type == null || type.isBlank() ? "SSH" : type.trim().toUpperCase(Locale.ROOT);
            authMode = authMode == null || authMode.isBlank() ? "PASSWORD" : authMode.trim().toUpperCase(Locale.ROOT);
            password = password == null ? "" : password;
            apiKey = apiKey == null ? "" : apiKey;
            keyPath = keyPath == null ? "" : keyPath.trim();
            keyPassphrase = keyPassphrase == null ? "" : keyPassphrase;
            registryPath = registryPath == null ? "" : registryPath.trim();
            homePath = homePath == null ? "" : homePath.trim();
        }
    }

    record NetworkView(String id, String name, String status, String description, List<String> members, boolean managed,
                       String proxyId) {
        public NetworkView(String id, String name, String status, String description, List<String> members, boolean managed) {
            this(id, name, status, description, members, managed, "");
        }

        public NetworkView {
            id = id == null ? "" : id;
            name = name == null || name.isBlank() ? id : name;
            status = status == null || status.isBlank() ? "Unknown" : status;
            description = description == null ? "" : description;
            members = members == null ? List.of() : List.copyOf(members);
            proxyId = proxyId == null ? "" : proxyId;
        }
    }

    record NetworkSetup(UUID id, String name, List<Member> members) {
        public record Member(String id, String name, String hostId, boolean proxy) {}
        public NetworkSetup { members = List.copyOf(members); }
    }

    default List<NetworkSetup> networkSetups() { return List.of(); }

    default Runnable previewNetworkCreation(NetworkCreationPlan plan) { return () -> {}; }

    record NetworkJobView(boolean canResume, boolean canRollback, String status) {
        public NetworkJobView {
            status = status == null ? "" : status;
        }

        public boolean interruptedOrFailed() {
            return "INTERRUPTED".equalsIgnoreCase(status) || "FAILED".equalsIgnoreCase(status);
        }
    }

    record GroupView(String id, String name, List<String> members) {
        public GroupView {
            id = id == null ? "" : id;
            name = name == null || name.isBlank() ? id : name;
            members = members == null ? List.of() : List.copyOf(members);
        }
    }

    record PlanView(String id, String name, int memoryMb, int diskMb, int cpuPercent, long priceCents) {
        public PlanView {
            id = id == null ? "" : id;
            name = name == null || name.isBlank() ? "Reactor Plan" : name;
        }
    }

    record ConfigurationValues(String name, String version, String loader, String software, String build,
                               boolean linkedModpack,
                               Map<String, String> properties) {
        public ConfigurationValues {
            name = name == null ? "" : name;
            version = version == null ? "" : version;
            loader = loader == null ? "" : loader;
            software = software == null ? "" : software;
            build = build == null ? "" : build;
            properties = properties == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
        }
    }

    record ConfigurationState(Object original, Object draft, HostView remoteHost, boolean editMode,
                               boolean restudioBackend, boolean restudioCreation, String serverIdentifier,
                               String preselectedPlanName, boolean resourcePoolCreation,
                               ResourcePoolModels.DraftOptions poolOptions,
                               ResourcePoolController.PoolView poolView, int poolShares, PoolCreationPreview poolPreview) {
        public ConfigurationState(Object original, Object draft, HostView remoteHost, boolean editMode,
                                  boolean restudioBackend, boolean restudioCreation, String serverIdentifier,
                                  String preselectedPlanName, boolean resourcePoolCreation,
                                  ResourcePoolModels.DraftOptions poolOptions, ResourcePoolController.PoolView poolView, int poolShares) {
            this(original, draft, remoteHost, editMode, restudioBackend, restudioCreation, serverIdentifier,
                    preselectedPlanName, resourcePoolCreation, poolOptions, poolView, poolShares, null);
        }

        public ConfigurationState(Object original, Object draft, HostView remoteHost, boolean editMode,
                                  boolean restudioBackend, boolean restudioCreation, String serverIdentifier,
                                  String preselectedPlanName, boolean resourcePoolCreation,
                                  ResourcePoolModels.DraftOptions poolOptions, ResourcePoolController.PoolView poolView) {
            this(original, draft, remoteHost, editMode, restudioBackend, restudioCreation, serverIdentifier,
                    preselectedPlanName, resourcePoolCreation, poolOptions, poolView, 1);
        }

        public ConfigurationState(Object original, Object draft, HostView remoteHost, boolean editMode,
                                  boolean restudioBackend, boolean restudioCreation, String serverIdentifier,
                                  String preselectedPlanName, boolean resourcePoolCreation,
                                  ResourcePoolModels.DraftOptions poolOptions) {
            this(original, draft, remoteHost, editMode, restudioBackend, restudioCreation, serverIdentifier,
                    preselectedPlanName, resourcePoolCreation, poolOptions, null);
        }

        public ConfigurationState(Object original, Object draft, HostView remoteHost, boolean editMode,
                                  boolean restudioBackend, boolean restudioCreation, String serverIdentifier,
                                  String preselectedPlanName, boolean resourcePoolCreation) {
            this(original, draft, remoteHost, editMode, restudioBackend, restudioCreation, serverIdentifier,
                    preselectedPlanName, resourcePoolCreation, new ResourcePoolModels.DraftOptions(List.of()), null);
        }

        public ConfigurationState(Object original, Object draft, HostView remoteHost, boolean editMode,
                                  boolean restudioBackend, boolean restudioCreation, String serverIdentifier,
                                  String preselectedPlanName) {
            this(original, draft, remoteHost, editMode, restudioBackend, restudioCreation, serverIdentifier,
                    preselectedPlanName, false, new ResourcePoolModels.DraftOptions(List.of()), null);
        }

        public ConfigurationState {
            serverIdentifier = serverIdentifier == null ? "" : serverIdentifier;
            preselectedPlanName = preselectedPlanName == null ? "" : preselectedPlanName;
            poolOptions = poolOptions == null ? new ResourcePoolModels.DraftOptions(List.of()) : poolOptions;
            poolShares = Math.max(1, poolShares);
        }
    }

    record PoolResources(String gameId, String profileId, String installerRamMiB, String installerCpuPercent,
                         String runtimeRamMiB, String runtimeCpuPercent, String diskMiB, String backupMiB) {
        public PoolResources {
            gameId = gameId == null ? "" : gameId.trim();
            profileId = profileId == null ? "" : profileId.trim();
            installerRamMiB = installerRamMiB == null ? "" : installerRamMiB.trim();
            installerCpuPercent = installerCpuPercent == null ? "" : installerCpuPercent.trim();
            runtimeRamMiB = runtimeRamMiB == null ? "" : runtimeRamMiB.trim();
            runtimeCpuPercent = runtimeCpuPercent == null ? "" : runtimeCpuPercent.trim();
            diskMiB = diskMiB == null ? "" : diskMiB.trim();
            backupMiB = backupMiB == null ? "" : backupMiB.trim();
        }
    }

    record ConfigurationUi(Map<String, Supplier<List<Setting>>> settings,
                           Runnable cleanup, String title, Supplier<String> planName,
                           Supplier<String> subdomain, Supplier<ServerModels.CustomPlanRequest> customPlan,
                           Supplier<String> localLocation, Supplier<PoolResources> poolResources, Runnable startupLoaded,
                           Supplier<AddressSpec> reProxyAddress) {
        public ConfigurationUi(Map<String, Supplier<List<Setting>>> settings,
                               Runnable cleanup, String title, Supplier<String> planName,
                               Supplier<String> subdomain, Supplier<ServerModels.CustomPlanRequest> customPlan,
                               Supplier<String> localLocation, Supplier<PoolResources> poolResources, Runnable startupLoaded) {
            this(settings, cleanup, title, planName, subdomain, customPlan, localLocation, poolResources, startupLoaded, null);
        }

        public ConfigurationUi(Map<String, Supplier<List<Setting>>> settings,
                               Runnable cleanup, String title, Supplier<String> planName,
                               Supplier<String> subdomain, Supplier<ServerModels.CustomPlanRequest> customPlan,
                               Supplier<String> localLocation, Supplier<PoolResources> poolResources) {
            this(settings, cleanup, title, planName, subdomain, customPlan, localLocation, poolResources, null);
        }

        public ConfigurationUi(Map<String, Supplier<List<Setting>>> settings,
                               Runnable cleanup, String title, Supplier<String> planName,
                               Supplier<String> subdomain, Supplier<ServerModels.CustomPlanRequest> customPlan,
                               Supplier<String> localLocation) {
            this(settings, cleanup, title, planName, subdomain, customPlan, localLocation,
                    () -> new PoolResources("", "", "", "", "", "", "", ""));
        }

        public ConfigurationUi {
            settings = settings == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(settings));
            cleanup = cleanup == null ? () -> {} : cleanup;
            title = title == null || title.isBlank() ? "Server Configuration" : title;
            planName = planName == null ? () -> "" : planName;
            subdomain = subdomain == null ? () -> "" : subdomain;
            customPlan = customPlan == null ? () -> null : customPlan;
            localLocation = localLocation == null ? () -> "" : localLocation;
            poolResources = poolResources == null
                    ? () -> new PoolResources("", "", "", "", "", "", "", "") : poolResources;
            startupLoaded = startupLoaded == null ? () -> {} : startupLoaded;
            reProxyAddress = reProxyAddress == null ? () -> null : reProxyAddress;
        }
    }

    enum Action {
        GLOBAL_TERMINAL,
        FILE_EXPLORER,
        SERVER_CONFIGURATION,
        DEVELOPMENT,
        RESYNC_STUDIO,
        NETWORK_SETTINGS,
        NETWORK_CREATE,
        NETWORK_IMPORT,
        NETWORK_RECOVER,
        NETWORK_LIFECYCLE,
        NETWORK_MEMBERSHIP,
        NETWORK_MIGRATION,
        CREATE_SERVER,
        IMPORT_SERVER,
        MODPACK_SERVER,
        RELAUNCHED_SYNC_SERVER,
        REACTOR_PLANS,
        RESYNC_PROVISION,
        RESYNC_UPDATE,
        REMOTE_HOST,
        HOST_TEST,
        HOST_DELETE,
        HOST_SETTINGS,
        OPEN_PANEL,
        CUSTOMIZE_ICON,
        INBOX,
        REPORTS,
        RESOURCES,
        SIGN_IN,
        SIGN_OUT,
        WORLD,
        DUPLICATE_SERVER,
        DELETE_SERVER
    }

    record ActionAvailability(boolean available, String reason) {
        public ActionAvailability {
            reason = reason == null ? "" : reason;
        }

        public static ActionAvailability enabled() {
            return new ActionAvailability(true, "");
        }

        public static ActionAvailability disabled(String reason) {
            return new ActionAvailability(false, reason);
        }
    }

    ApplicationHost application();

    default ServerConfigurationTarget configurationTarget(Object value) {
        return ServerConfigurationTarget.unavailable(value);
    }

    default Collection<String> settingsSoftwareTokens(Object target) {
        ServerConfigurationTarget value = configurationTarget(target);
        return value instanceof ServerSettingsDocumentTarget document ? document.softwareTokens() : List.of();
    }

    default ServerConfigurationTarget copyConfigurationTarget(Object value, String name) {
        return configurationTarget(value);
    }

    default ServerConfigurationTarget createConfigurationTarget() {
        return ServerConfigurationTarget.unavailable(null);
    }

    default HostView hostView(Object value) {
        return value instanceof HostView host ? host : null;
    }

    default void configureTargetDefaults(ServerConfigurationTarget target) {
    }

    default void applyTargetPreset(ServerConfigurationTarget target, Object preset) {
        if (target != null && preset != null) {
            target.modLoader(preset);
        }
    }

    default void configureRemoteTarget(ServerConfigurationTarget target, HostView host, ServerConfigurationTarget source) {
    }

    default Async<ExternalOpenResult> openExternal(String url) {
        return ExternalOpenResult.open(() -> ScreenManager.getInstance().hostActions().openBrowserAsync(url));
    }

    default ConfigurationState createConfigurationState(Object original, Object remoteHost, Object preset,
                                                         boolean restudioCreation, String preselectedPlanName) {
        return new ConfigurationState(original, original, remoteHost instanceof HostView host ? host : null,
                original != null, false, restudioCreation, "", preselectedPlanName);
    }

    default ConfigurationValues configurationValues(Object value) {
        return new ConfigurationValues("", "", "", "", "", false, Map.of());
    }

    default ConfigurationUi createConfigurationUi(Screen owner, ConfigurationState state,
                                                   ServerSettingsDataController settingsController,
                                                   Map<String, String> remoteVariables,
                                                   List<String> extraFiles,
                                                   Runnable reloadDataDrivenSettings,
                                                   BooleanSupplier allowServerSoftwareChange) {
        return new ConfigurationUi(Map.of(), () -> {}, state != null && state.editMode()
                ? "Edit Server" : state != null && state.restudioCreation() ? "Order New Server" : "Create New Server",
                () -> "", () -> "", () -> null, this::defaultInstanceLocation);
    }

    default void setConfigurationName(Object value, String name) {
    }

    default void setConfigurationState(Object value, String state) {
    }

    default void copyConfigurationState(Object source, Object destination) {
    }

    default void removeConfigurationProperty(Object value, String key) {
    }

    default void setConfigurationProperty(Object value, String key, String propertyValue) {
    }

    default String configurationProperty(Object value, String key, String fallback) {
        ConfigurationValues values = configurationValues(value);
        return values.properties().getOrDefault(key, fallback);
    }

    default void recordConfigurationLog(Object value, String message) {
    }

    default ServerUiCapabilityProvider capabilities(ServerModels.ClientServerView server) {
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) return guest.capabilities();
        return ServerUiCapabilityProvider.unavailable();
    }

    default ServerUiCapabilityProvider.Availability lifecycleAvailability(Object target) {
        ServerModels.ClientServerView server = serverView(target);
        return server == null ? ServerUiCapabilityProvider.Availability.missing("Server Is Unavailable")
                : capabilities(server).availability(server, "server.lifecycle");
    }

    default String collaborationResourceId(Object target) { return ""; }

    default String collaborationServiceId(Object target) { return ""; }

    default CollaborationService collaborationService(Object target) { return null; }

    default Object collaborationTarget(ServerCollaborationModels.Server server) { return null; }

    default boolean collaborationTargetCurrent(ServerCollaborationModels.Server server, Object target) { return target != null; }

    default boolean collaborationHostedLocally(ServerCollaborationModels.Server server) { return false; }

    default void prepareCollaboration(Object target) { }

    default ServerModels.ClientServerView serverView(Object target) {
        if (target instanceof CollaborationGuestTarget guest) return guest.view();
        return target instanceof ServerModels.ClientServerView server ? server : null;
    }

    default ServerIconAccent serverIconAccent(ServerModels.ClientServerView server, boolean isCreate) {
        if (server == null || isCreate) return ServerIconAccent.DEFAULT;
        if (server.isSuspended) return ServerIconAccent.DANGER;
        if (server.isInstalling) return ServerIconAccent.CALM;
        return switch (state(server)) {
            case RUNNING, STARTING, STOPPING -> ServerIconAccent.NICE;
            case CRASHED -> ServerIconAccent.DANGER;
            default -> ServerIconAccent.DEFAULT;
        };
    }

    default ServerIconProvider iconProvider() {
        return ServerIconProvider.logical();
    }

    default Object iconTarget(ServerModels.ClientServerView server) {
        return server;
    }

    default boolean backgroundRegenAvailable(Object target) { return false; }

    default Async<Void> approveBackgroundRegen(Object target) {
        return Async.failed(new UnsupportedOperationException("Background Regen Is Unavailable"));
    }

    default ServerDetailsTarget detailsTarget(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest;
        if (target instanceof ServerDetailsTarget value) return value;
        if (target instanceof ServerModels.ClientServerView server) return new ClientServerDetailsTarget(server);
        return ServerDetailsTarget.unavailable(target);
    }

    default String serverOrderKey(ServerModels.ClientServerView server) {
        return serverId(server);
    }

    default ServerIdentity identity(Object target) {
        ServerDetailsTarget value = detailsTarget(target);
        return new ServerIdentity(value.id(), value.name(), value.backendType(), value.path(), value.server(), value.local(),
                value.state() == ServerState.INSTALLING);
    }

    default ServerState state(Object target) {
        return detailsTarget(target).state();
    }

    default void setState(Object target, ServerState state) {
        if (CollaborationComposition.isGuest(target)) {
            CollaborationGuestTarget guest = collaborationGuest(target);
            if (guest != null) guest.setState(state);
            return;
        }
        detailsTarget(target).setState(state);
    }

    default void setViewContext(String contextId) {
        ScreenManager.getInstance().setViewContext(contextId);
    }

    default void addStateListener(Object target, Consumer<ServerState> listener) {
    }

    default void removeStateListener(Object target, Consumer<ServerState> listener) {
    }

    default AutoCloseable observeState(Object target, Consumer<ServerState> listener) {
        addStateListener(target, listener);
        return () -> removeStateListener(target, listener);
    }

    default void onServerTabSelected(Object target) {
    }

    default boolean isServer(Object target) {
        return identity(target).server();
    }

    default boolean isLocal(Object target) {
        return identity(target).local();
    }

    default boolean isPanel(Object target) {
        return "PTERO".equalsIgnoreCase(identity(target).backendType()) || "CALAGOPUS".equalsIgnoreCase(identity(target).backendType()) || "CRAFTY".equalsIgnoreCase(identity(target).backendType());
    }

    default ServerSettingsFeature providerSettings(Object target) {
        return null;
    }

    default ServerSettingsFeature.Access configurationAccess(Object target) {
        return ServerSettingsFeature.Access.NONE;
    }

    default boolean isQuickServer(Object target) {
        return detailsTarget(target).quickServer();
    }

    default boolean isReProxyForwarded(Object target) {
        ControllerProxySettings proxy = guestReProxy(target);
        return proxy != null && proxy.forwarded();
    }

    default ControllerProxySettings.Status reProxyStatus(Object target) {
        ControllerProxySettings proxy = guestReProxy(target);
        if (proxy != null) return proxy.status();
        boolean forwarded = isReProxyForwarded(target);
        return new ControllerProxySettings.Status(forwarded, forwarded, reProxyAddress(target));
    }

    default AutoCloseable observeReProxy(Object target, Runnable changed) {
        ControllerProxySettings proxy = guestReProxy(target);
        return proxy == null ? () -> { } : proxy.observe(changed);
    }

    default boolean managedReProxy(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        return guest != null && guest.controllerAvailable() && guest.capabilities().action("proxy.status").available();
    }

    private ControllerProxySettings guestReProxy(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        return guest != null && guest.controllerAvailable() && guest.capabilities().action("proxy.status").available() ? guest.proxySettings() : null;
    }

    default ReProxyTarget reProxyTarget(Object target) {
        return null;
    }

    enum NetworkRole { NONE, MEMBER, PROXY }

    default NetworkRole networkRole(Object target) {
        return NetworkRole.NONE;
    }

    default ServerModels.ClientServerView reProxyNetworkServer(String proxyId) {
        return null;
    }

    default Async<ReProxyTarget> loadReProxyTarget(Object target) {
        return Async.completed(reProxyTarget(target));
    }

    default Async<Void> saveReProxyConnection(Object target, Connection connection) {
        return Async.completed(null);
    }

    default boolean supportsReProxy(Object target) {
        return managedReProxy(target) || reProxyTarget(target) != null;
    }

    default String authenticationSession() {
        return "";
    }

    default ActionAvailability reProxyCreationAvailability(HostView host) {
        return ActionAvailability.disabled("Local Server Addresses Are Unavailable On This Host");
    }

    default Async<List<Suffix>> reProxyCreationSuffixes() {
        return Async.failed(new UnsupportedOperationException(reProxyCreationAvailability(null).reason()));
    }

    default Async<Void> prepareReProxyCreation(Object target, AddressSpec address, String requestId) {
        return address == null ? Async.completed(null)
                : Async.failed(new UnsupportedOperationException(reProxyCreationAvailability(null).reason()));
    }

    default boolean pendingReProxyCreation(Object target) {
        return false;
    }

    default Async<Void> resumeReProxyCreation(Object target) {
        return Async.completed(null);
    }

    default void refreshReProxy(Object target, Runnable onComplete) {
        ControllerProxySettings proxy = guestReProxy(target);
        if (proxy != null) proxy.refresh().whenComplete((ignored, failure) -> application().execute(() -> { if (onComplete != null) onComplete.run(); }));
        else if (onComplete != null) onComplete.run();
    }

    default void startReProxy(Object target, Runnable onComplete) {
        changeGuestReProxy(target, true, onComplete);
    }

    default void stopReProxy(Object target, Runnable onComplete) {
        changeGuestReProxy(target, false, onComplete);
    }

    private void changeGuestReProxy(Object target, boolean enabled, Runnable onComplete) {
        ControllerProxySettings proxy = guestReProxy(target);
        if (proxy == null) {
            try { unavailable(Action.NETWORK_LIFECYCLE); }
            finally { if (onComplete != null) onComplete.run(); }
            return;
        }
        proxy.change(enabled).whenComplete((ignored, failure) -> application().execute(() -> { if (onComplete != null) onComplete.run(); }));
    }

    default Async<Void> startServer(RemotelyServerApi api, Object target) {
        ServerModels.ClientServerView server = serverView(target);
        return server == null ? Async.failed(new UnsupportedOperationException("Server Start Is Unavailable"))
                : setServerPower(api, server, "start");
    }

    default Async<Void> stopServer(RemotelyServerApi api, Object target) {
        ServerModels.ClientServerView server = serverView(target);
        return server == null ? Async.failed(new UnsupportedOperationException("Server Stop Is Unavailable"))
                : setServerPower(api, server, "stop");
    }

    default Async<Void> killServer(RemotelyServerApi api, Object target) {
        ServerModels.ClientServerView server = serverView(target);
        return server == null ? Async.failed(new UnsupportedOperationException("Server Kill Is Unavailable"))
                : setServerPower(api, server, "kill");
    }

    default ServerUiCapabilityProvider.Availability killAvailability(Object target) {
        return ServerUiCapabilityProvider.Availability.supported();
    }

    default Async<ServerMetrics> metrics(RemotelyServerApi api, Object target) {
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) return Async.failed(new UnsupportedOperationException("Server Statistics Are Unavailable"));
        return capabilities(server).stats(server).thenApply(stats -> {
            if (stats == null || stats.resources == null) return new ServerMetrics(0, 0, 0, 0, 0, 0);
            long limitMegabytes = stats.resources.limits == null || stats.resources.limits.memory == null
                    ? 0 : stats.resources.limits.memory.longValue();
            long limit = limitMegabytes <= 0 ? 0 : limitMegabytes * 1024L * 1024L;
            return new ServerMetrics(stats.resources.uptime, stats.resources.cpuAbsolute, stats.resources.memoryBytes,
                    limit, 0, 0);
        });
    }

    default Async<Void> reloadSettings(Object target, boolean remote) {
        return Async.completed(null);
    }

    default Async<TerminalObservation.Admission> terminalAdmission(Object target) {
        return Async.completed(TerminalObservation.Admission.unavailable("Admitted Terminal Target Is Unavailable"));
    }

    default AutoCloseable observeTerminalOutput(Object target, TerminalWidget terminal, Consumer<Runnable> publish) {
        return () -> { };
    }

    default void attachOutputParser(Object target, BiConsumer<Integer, String> parser) {
        detailsTarget(target).addLogListener(parser);
    }

    default void detachOutputParser(Object target, BiConsumer<Integer, String> parser) {
        detailsTarget(target).removeLogListener(parser);
    }

    default TerminalDataStream dataStream(Object target, BiConsumer<Integer, String> onLine) {
        return null;
    }

    default StandardOutputStateParser standardParser(Object target) {
        return createStandardOutputParser(target);
    }

    default boolean supportsDevelopment(Object target) {
        return developmentProvider().available();
    }

    default Object createDevelopmentTarget(Object target) {
        return twinLocal(target);
    }

    default ServerDevelopmentProvider developmentProvider() {
        return ServerDevelopmentProvider.unavailableProvider();
    }

    default String developmentConfigPath() {
        return "data";
    }

    default void closeServerScreen(Screen current, Object parent) {
        application().openParentScreen(current, parent);
    }

    default String screenId() {
        return "server-details";
    }

    default String screenTitle() {
        return "Terminal";
    }

    default String screenIcon() {
        return "terminal.png";
    }

    default boolean mergeServerScreen(Screen current, ServerModels.ClientServerView server, boolean openDevelopment) {
        return false;
    }

    default ServerModels.ClientServerView localServer(String instanceId) { return null; }

    default void localTabSelected() { }

    default Async<List<ServerModels.ClientServerView>> localServers() {
        return Async.completed(List.of());
    }

    default Async<List<ServerModels.ClientServerView>> restudioServers() {
        return Async.completed(List.of());
    }

    record RestudioInventory(long revision, boolean allUsers, List<ServerModels.ClientServerView> servers) {
        public RestudioInventory {
            servers = List.copyOf(servers);
        }
    }

    default RestudioInventory restudioInventory() {
        return null;
    }

    default RestudioInventory restudioInventory(boolean allUsers) {
        RestudioInventory inventory = restudioInventory();
        return inventory != null && inventory.allUsers() == allUsers ? inventory : null;
    }

    default List<RemotelyRecentItem> recentRestudioItems() {
        return List.of();
    }

    default void recordRecentRestudioItem(RemotelyRecentItem item) {
    }

    default void removeRecentRestudioItem(RemotelyRecentItem item) {
    }

    default void recordRecentRestudioServer(String serverId, String path, String name) {
        recordRecentRestudioItem(new RemotelyRecentItem(RemotelyRecentItem.Kind.SERVER, serverId, path, name));
    }

    default void recordRecentRestudioItem(String serverId, String path, String name) {
        recordRecentRestudioItem(new RemotelyRecentItem(RemotelyRecentItem.Kind.ITEM, serverId, path, name));
    }

    default boolean openRecentRestudioItem(Screen current, RemotelyRecentItem item) {
        return false;
    }

    default boolean openRecentRestudioPath(Screen current, String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        for (RemotelyRecentItem item : recentRestudioItems()) {
            if (item != null && path.equals(item.path()) && openRecentRestudioItem(current, item)) {
                return true;
            }
        }
        return false;
    }

    final class InstanceRefresh {
        private final ServerScreenHost host;
        private boolean prepared;
        private long lastReloadTime;

        public InstanceRefresh(ServerScreenHost host) {
            this.host = Objects.requireNonNull(host, "host");
        }

        public void prepare() {
            if (prepared) {
                refresh();
                return;
            }
            host.prepareInstances();
            reloaded();
        }

        public boolean refresh() {
            if (!prepared) {
                prepare();
                return true;
            }
            if (System.currentTimeMillis() - lastReloadTime <= 5000) return false;
            reload();
            return true;
        }

        public void reload() {
            host.reloadInstances();
            reloaded();
        }

        public void reloaded() {
            prepared = true;
            lastReloadTime = System.currentTimeMillis();
        }
    }

    default InstanceRefresh instanceRefresh() {
        return new InstanceRefresh(this);
    }

    default void prepareInstances() {
        reloadInstances();
    }

    default void reloadInstances() {
    }

    default AccountIdentity accountIdentity() {
        return new AccountIdentity(authenticated(), "", "", "steve.png");
    }

    default ReStudioAdminClient adminClient() {
        return null;
    }

    default boolean impersonating() {
        return false;
    }

    default Async<Void> applyImpersonation(ReStudioAdminClient.Impersonation session) {
        return Async.failed(new UnsupportedOperationException("Account Switching Is Unavailable"));
    }

    default Async<Void> endImpersonation() {
        return Async.failed(new UnsupportedOperationException("Account Switching Is Unavailable"));
    }

    default Async<List<ServerModels.ClientServerView>> restudioServers(boolean allUsers) {
        return allUsers ? Async.failed(new UnsupportedOperationException("Administrator Server Inventory Is Unavailable")) : restudioServers();
    }

    default Async<Identifier> accountAvatar() {
        return Async.completed(null);
    }

    default boolean authenticated() {
        return false;
    }

    default Async<List<HostView>> remoteHosts() {
        return Async.completed(List.of());
    }

    default DirectControllerLink.Diagnostics directHostDiagnostics(HostView host) {
        return null;
    }

    default boolean sshControllerConnected(HostView host) { return directHostDiagnostics(host) != null; }

    default Async<List<ServerModels.ClientServerView>> hostServers(HostView host) {
        return Async.completed(List.of());
    }

    default List<ServerModels.ClientServerView> connectedSshTerminalServers() {
        return List.of();
    }

    default List<NetworkView> localNetworks() {
        return List.of();
    }

    default Async<List<NetworkView>> accountNetworks() {
        return networks();
    }

    default Async<List<NetworkView>> networks() {
        return Async.completed(List.of());
    }

    default Async<NetworkView> networkForServer(Object target) {
        String id = detailsTarget(target).id();
        if (id.isBlank() || collaborationGuest(target) != null) return Async.completed(null);
        return networks().thenApply(views -> views.stream().filter(view -> view.members().contains(id)).findFirst().orElse(null));
    }

    default ActionAvailability networkMemberAvailability(ServerModels.ClientServerView server) {
        return ActionAvailability.disabled("Network Configuration Is Unavailable For This Server");
    }

    default boolean networkMemberSupportsReSync(Object server) {
        return true;
    }

    default NetworkJobView latestNetworkJob(NetworkView network) {
        return null;
    }

    default NetworkOverviewProvider networkOverviewProvider(RemotelyClient client) {
        return networkOverviewProvider();
    }

    default NetworkOverviewProvider networkOverviewProvider() {
        return NetworkOverviewProvider.from(this);
    }

    default Async<List<GroupView>> groups(String context) {
        return Async.completed(List.of());
    }

    default Async<List<PlanView>> reactorPlans() {
        return Async.completed(List.of());
    }

    default Async<Void> serverAction(ServerModels.ClientServerView server, String action) {
        return Async.failed(new UnsupportedOperationException("Server Action Is Unavailable"));
    }

    default Async<Void> hostAction(HostView host, String action) {
        return Async.failed(new UnsupportedOperationException("Host Action Is Unavailable"));
    }

    default Async<HostView> saveRemoteHost(RemoteHostDraft draft) {
        return Async.failed(new UnsupportedOperationException("Remote Host Configuration Is Unavailable"));
    }

    default Async<HostView> testAndSaveRemoteHost(RemoteHostDraft draft) {
        return saveRemoteHost(draft).thenCompose(host -> hostAction(host, "test").thenApply(ignored -> host));
    }

    record WebHostPairing(String account, String environment, Function<Boolean, Async<Void>> approve) { }

    default boolean supportsWebHostPairing() { return false; }

    default Async<WebHostPairing> prepareWebHostPairing(HostView host) {
        return Async.failed(new UnsupportedOperationException("Open The Saved SSH Host In Desktop Remotely To Pair It"));
    }

    default boolean browserSshHostSetup() { return false; }

    default boolean controllerSshHostSetup() { return browserSshHostSetup(); }

    default ActionAvailability sshControllerUpdateAvailability(HostView host) {
        return controllerSshHostSetup() ? ActionAvailability.disabled("Update This Controller From A Device With Saved SSH Credentials") : ActionAvailability.enabled();
    }

    default boolean sshControllerUpdateAvailable(HostView host) { return false; }

    default Async<Void> updateSshController(HostView host, Consumer<String> progress) {
        return hostAction(host, "update-controller");
    }

    default Supplier<Async<Void>> sshServerStorageApproval(HostView host) { return null; }

    default String sshConnectionRoute(HostView host) { return directHostDiagnostics(host) == null ? "Disconnected" : "Direct WebSocket"; }

    default String sshHostRemovalPrompt(HostView host) { return "Remove " + host.name() + " From Remotely Web?"; }

    default String sshHostRemovalDetail() { return "Revoke Web Access To This Controller"; }

    default Async<byte[]> selectSshHostKey() {
        return Async.failed(new UnsupportedOperationException("SSH Key Upload Is Unavailable"));
    }

    default Async<HostView> setupSshHost(RemoteHostDraft draft, byte[] key, boolean approveDefaultRoot,
                                         BiConsumer<String, Runnable> confirm, Consumer<String> status) {
        return testAndSaveRemoteHost(draft);
    }

    default void forgetSshHostFingerprint(String address, int port) { }

    default Async<NetworkAdoptionReport> scanNetwork(ServerModels.ClientServerView proxy, boolean migrate) {
        return Async.failed(new UnsupportedOperationException("Network Import Requires A Connected Desktop Host"));
    }

    default void openNetworkImport(Screen parent, ServerModels.ClientServerView proxy, NetworkAdoptionReport report, boolean migrate) {
        throw new UnsupportedOperationException("Network Import Requires A Connected Desktop Host");
    }

    default Async<Void> networkAction(NetworkView network, String action) {
        return Async.failed(new UnsupportedOperationException("Network Action Is Unavailable"));
    }

    default Async<Void> createNetwork(String name, String proxyId, List<String> backendIds, boolean installReSync) {
        return Async.failed(new UnsupportedOperationException("Network Creation Is Unavailable"));
    }

    default Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> backends, boolean installReSync) {
        return createNetwork(name, proxyId, backends.stream().map(NetworkCreationMember::instanceId).toList(), installReSync);
    }

    default Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> backends,
                                     boolean installReSync, boolean firewallVerified) {
        return createNetwork(name, proxyId, entryPort, backends, installReSync);
    }

    default Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> backends,
                                     boolean installReSync, boolean firewallVerified, AddressSpec reProxyAddress, String requestId) {
        if (reProxyAddress != null) {
            return Async.failed(new UnsupportedOperationException(reProxyCreationAvailability(null).reason()));
        }
        return createNetwork(name, proxyId, entryPort, backends, installReSync, firewallVerified);
    }

    default Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> backends,
                                     boolean installReSync, boolean firewallVerified, AddressSpec reProxyAddress, String requestId,
                                     BooleanSupplier admitted) {
        if (!admitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
        return createNetwork(name, proxyId, entryPort, backends, installReSync, firewallVerified, reProxyAddress, requestId);
    }

    default Async<Void> createNetwork(String name, String proxyId, int entryPort, List<NetworkCreationMember> backends,
                                     boolean installReSync, boolean firewallVerified, AddressSpec reProxyAddress, String requestId,
                                     BooleanSupplier admitted, Consumer<InstallationProgress> progress) {
        return createNetwork(name, proxyId, entryPort, backends, installReSync, firewallVerified, reProxyAddress, requestId, admitted);
    }

    default BooleanSupplier networkCreationAdmission(NetworkCreationPlan plan) {
        return () -> true;
    }

    final class NetworkCreationFailure extends IllegalStateException {
        private final String networkId;

        public NetworkCreationFailure(String networkId, Throwable cause) {
            this(networkId, "Network Created. Its Address Needs Recovery. Open The Network To Continue", cause);
        }

        public NetworkCreationFailure(String networkId, String message, Throwable cause) {
            super(message, cause);
            this.networkId = Objects.requireNonNull(networkId, "Network Identity Is Required");
        }

        public String networkId() {
            return networkId;
        }

        public static NetworkCreationFailure find(Throwable error) {
            for (Throwable current = error; current != null; current = current.getCause()) {
                if (current instanceof NetworkCreationFailure failure) return failure;
            }
            return null;
        }
    }

    default ResourcePoolClient resourcePools() {
        return new ResourcePoolClient((method, path, body) -> Async.failed(new UnsupportedOperationException("Resource Pools Are Unavailable")));
    }

    default Async<String> createHostedNetwork(NetworkCreationPlan plan) {
        return Async.failed(new UnsupportedOperationException("Hosted Networks Are Unavailable"));
    }

    default Async<String> createHostedNetwork(NetworkCreationPlan plan, Consumer<NetworkOperationStatus> progress) {
        return createHostedNetwork(plan);
    }

    default String hostedNetworkViewId(String networkId) {
        return networkId;
    }

    default HostedNetworkPendingStore.Pending pendingHostedNetwork() {
        return null;
    }

    default HostedNetworkPendingStore hostedNetworkPendingStore() {
        return null;
    }

    default String hostedNetworkAccount() {
        return "";
    }

    default Async<String> resumeHostedNetwork() {
        return Async.failed(new UnsupportedOperationException("Hosted Network Resume Is Unavailable"));
    }

    default Async<String> resumeHostedNetwork(Consumer<NetworkOperationStatus> progress) {
        return resumeHostedNetwork();
    }

    default void discardHostedNetwork(String requestId, String networkId) {
        throw new UnsupportedOperationException("Saved Network Discard Is Unavailable");
    }

    default void acknowledgeHostedNetwork(String requestId, String networkId) {
        throw new UnsupportedOperationException("Hosted Network Recovery Is Unavailable");
    }

    default Async<String> createNetwork(NetworkCreationPlan plan, Consumer<NetworkOperationStatus> progress) {
        Objects.requireNonNull(plan, "Network Creation Plan Is Required");
        return plan.hosted() ? createHostedNetwork(plan, progress) : createNetwork(plan);
    }

    default Async<String> createNetwork(NetworkCreationPlan plan, Consumer<NetworkOperationStatus> hostedProgress,
                                        Consumer<InstallationProgress> standaloneProgress) {
        Objects.requireNonNull(plan, "Network Creation Plan Is Required");
        return plan.hosted() ? createNetwork(plan, hostedProgress) : createStandaloneNetwork(plan, standaloneProgress);
    }

    default Async<String> createNetwork(NetworkCreationPlan plan) {
        Objects.requireNonNull(plan, "Network creation plan is required");
        return plan.hosted() ? createHostedNetwork(plan) : createStandaloneNetwork(plan, null);
    }

    private Async<String> createStandaloneNetwork(NetworkCreationPlan plan, Consumer<InstallationProgress> progress) {
        reportNetworkProgress(progress, "Checking Network", -1);
        if (plan.reProxyAddress() != null && !reProxyCreationAvailability(
                plan.servers().stream().filter(NetworkCreationPlan.Server::proxy).findFirst().map(NetworkCreationPlan.Server::host).orElse(null)).available()) {
            return Async.failed(new UnsupportedOperationException("Choose A Local Proxy To Create A ReProxy Address"));
        }
        List<NetworkCreationPlan.Server> proxies = plan.servers().stream().filter(NetworkCreationPlan.Server::proxy).toList();
        List<NetworkCreationPlan.Server> backends = plan.servers().stream().filter(server -> !server.proxy()).toList();
        if (plan.name().isBlank()) return Async.failed(new IllegalArgumentException("Network Name Is Required"));
        if (plan.entryPort() < 1 || plan.entryPort() > 65535) return Async.failed(new IllegalArgumentException("Player Port Must Be Between 1 And 65535"));
        if (proxies.size() != 1) return Async.failed(new IllegalArgumentException("One Proxy Is Required"));
        if (backends.isEmpty()) return Async.failed(new IllegalArgumentException("At Least One Backend Is Required"));
        Set<String> existingIds = new LinkedHashSet<>();
        Set<String> routes = new LinkedHashSet<>();
        for (NetworkCreationPlan.Server server : plan.servers()) {
            if (server.existing() && !existingIds.add(server.existingId())) {
                return Async.failed(new IllegalArgumentException("A Server Is Selected More Than Once"));
            }
            if (!server.existing() && (server.template() == null || server.settings() == null)) {
                return Async.failed(new IllegalArgumentException("Every New Server Needs A Complete Configuration"));
            }
            if (!server.proxy()) {
                String route = server.route().toLowerCase(Locale.ROOT);
                if (route.isBlank()) return Async.failed(new IllegalArgumentException("Every Backend Needs A Route Name"));
                if (!routes.add(route)) return Async.failed(new IllegalArgumentException("Backend Route Names Must Be Unique"));
            }
        }
        Async<String> result = Async.pending();
        try {
            BooleanSupplier owner = Objects.requireNonNull(networkCreationAdmission(plan), "Network Creation Ownership Is Required");
            BooleanSupplier admitted = () -> !result.isCancelled() && owner.getAsBoolean();
            if (!admitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
            validateNetworkCreationPlan(plan).thenCompose(ignored -> {
                if (!admitted.getAsBoolean()) return Async.<String>failed(new Async.Cancellation());
                Runnable release = previewNetworkCreation(plan);
                try {
                    return createNetworkMembers(plan, proxies.getFirst(), backends, admitted, progress).whenComplete((id, failure) -> release.run());
                } catch (RuntimeException error) {
                    release.run();
                    throw error;
                }
            }).whenComplete((id, failure) -> {
                if (failure == null) result.complete(id);
                else result.fail(failure);
            });
        } catch (RuntimeException error) {
            result.fail(error);
        }
        return result;
    }

    private Async<String> createNetworkMembers(NetworkCreationPlan plan, NetworkCreationPlan.Server proxy,
                                               List<NetworkCreationPlan.Server> backends, BooleanSupplier admitted, Consumer<InstallationProgress> progress) {
        Map<NetworkCreationPlan.Server, Object> resolved = new LinkedHashMap<>();
        Async<Void> creation = Async.completed(null);
        for (NetworkCreationPlan.Server server : plan.servers()) {
            if (server.existing()) continue;
            creation = creation.thenCompose(ignored -> {
                if (!admitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
                String name = progress == null ? null : configurationTarget(server.template()).name();
                String member = name == null || name.isBlank() ? server.proxy() ? "Proxy" : "Backend" : name;
                reportNetworkProgress(progress, "Creating " + member, -1);
                Consumer<InstallationProgress> installing = progress == null ? null : step ->
                        reportNetworkProgress(progress, member + " • " + step.message(), step.percent());
                return createNetworkServer(server, installing).thenCompose(value -> {
                    if (value == null) return Async.failed(new IllegalStateException("Created Server Is Unavailable"));
                    resolved.put(server, value);
                    try {
                        if (!admitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
                        reportNetworkProgress(progress, "Preparing " + member, -1);
                        return Objects.requireNonNull(finishCreatedNetworkServer(server, value), "Server configuration save result is required");
                    } catch (RuntimeException error) {
                        return Async.failed(error);
                    }
                });
            });
        }
        Async<String> transaction = creation.thenCompose(ignored -> {
            if (!admitted.getAsBoolean()) return Async.failed(new Async.Cancellation());
            reportNetworkProgress(progress, "Configuring Network", -1);
            String proxyId = networkServerId(proxy, resolved);
            List<NetworkCreationMember> members = backends.stream().map(server -> new NetworkCreationMember(
                networkServerId(server, resolved), server.route(), server.role(), server.address(), server.preferredPort(), server.capacity(),
                server.reSync(), server.management())).toList();
            Consumer<InstallationProgress> publishing = progress == null ? null : step ->
                    reportNetworkProgress(progress, step.message(), step.percent());
            return createNetwork(plan.name(), proxyId, plan.entryPort(), members, proxy.reSync(), plan.firewallVerified(),
                    plan.reProxyAddress(), plan.requestId().toString(), admitted, publishing)
                .thenApply(completed -> proxyId);
        });
        return transaction.exceptionallyCompose(failure -> {
            if (NetworkCreationFailure.find(failure) != null) return Async.failed(failure);
            if (!resolved.isEmpty()) reportNetworkProgress(progress, "Restoring Network", -1);
            return rollbackNetworkServers(resolved, failure).thenCompose(ignored -> Async.failed(failure));
        });
    }

    private static void reportNetworkProgress(Consumer<InstallationProgress> progress, String message, int percent) {
        if (progress == null) return;
        try { progress.accept(new InstallationProgress(message, percent)); }
        catch (RuntimeException ignored) { }
    }

    default Async<Void> validateNetworkCreationPlan(NetworkCreationPlan plan) {
        return Async.completed(null);
    }

    default Async<Object> createNetworkServer(NetworkCreationPlan.Server server) {
        Async<Object> creation;
        try {
            creation = server.host() == null
                ? createLocalInstance(server.template(), server.location())
                : createRemoteInstance(server.template(), server.host());
            creation = Objects.requireNonNull(creation, "Server creation result is required");
        } catch (RuntimeException error) {
            creation = Async.failed(error);
        }
        return creation.thenApply(value -> Objects.requireNonNull(value, "Created server is required"))
            .thenCompose(value -> prepareCreatedNetworkServer(value).thenApply(ignored -> value))
            .exceptionallyCompose(failure -> rollbackPartialNetworkServer(server, failure)
            .thenCompose(ignored -> Async.failed(failure)));
    }

    default Async<Object> createNetworkServer(NetworkCreationPlan.Server server, Consumer<InstallationProgress> progress) {
        return createNetworkServer(server);
    }

    default Async<Void> prepareCreatedNetworkServer(Object server) {
        return Async.completed(null);
    }

    default Async<Void> finishCreatedNetworkServer(NetworkCreationPlan.Server plan, Object server) {
        return saveInstanceConfiguration(server, plan.settings());
    }

    private String networkServerId(NetworkCreationPlan.Server server, Map<NetworkCreationPlan.Server, Object> resolved) {
        if (server.existing()) return server.existingId();
        ServerModels.ClientServerView view = serverView(resolved.get(server));
        String identifier = view == null ? "" : view.identifier;
        if (identifier == null || identifier.isBlank()) identifier = view == null ? "" : view.uuid;
        if (identifier == null || identifier.isBlank()) throw new IllegalStateException("Created Server Identity Is Unavailable");
        return identifier;
    }

    private Async<Void> rollbackNetworkServers(Map<NetworkCreationPlan.Server, Object> created, Throwable failure) {
        Async<Void> rollback = Async.completed(null);
        List<Map.Entry<NetworkCreationPlan.Server, Object>> entries = new ArrayList<>(created.entrySet());
        for (int index = entries.size() - 1; index >= 0; index--) {
            Map.Entry<NetworkCreationPlan.Server, Object> entry = entries.get(index);
            rollback = rollback.thenCompose(ignored -> rollbackNetworkServer(entry.getKey(), entry.getValue(), failure));
        }
        return rollback;
    }

    default Async<Void> rollbackPartialNetworkServer(NetworkCreationPlan.Server plan, Throwable failure) {
        Async<Void> removal;
        try {
            removal = Objects.requireNonNull(discardPartialNetworkServer(plan), "Partial server rollback result is required");
        } catch (RuntimeException rollbackFailure) {
            if (rollbackFailure != failure) failure.addSuppressed(rollbackFailure);
            return Async.completed(null);
        }
        return removal.handle((value, rollbackFailure) -> {
            if (rollbackFailure != null && rollbackFailure != failure) failure.addSuppressed(rollbackFailure);
            return null;
        });
    }

    private Async<Void> rollbackNetworkServer(NetworkCreationPlan.Server plan, Object server, Throwable failure) {
        Async<Void> removal;
        try {
            removal = Objects.requireNonNull(discardCreatedServer(plan, server), "Created server rollback result is required");
        } catch (RuntimeException rollbackFailure) {
            if (rollbackFailure != failure) failure.addSuppressed(rollbackFailure);
            return Async.completed(null);
        }
        return removal.handle((value, rollbackFailure) -> {
            if (rollbackFailure != null && rollbackFailure != failure) failure.addSuppressed(rollbackFailure);
            return null;
        });
    }

    default Async<Void> discardCreatedServer(Object server) {
        return Async.failed(new UnsupportedOperationException("Created Server Rollback Is Unavailable"));
    }

    default Async<Void> discardCreatedServer(NetworkCreationPlan.Server plan, Object server) {
        return discardCreatedServer(server);
    }

    default Async<Void> discardPartialNetworkServer(NetworkCreationPlan.Server plan) {
        return Async.completed(null);
    }

    default Async<Void> networkServerAction(String networkId, String serverId, String action, boolean installReSync) {
        return Async.failed(new UnsupportedOperationException("Network Membership Is Unavailable"));
    }

    default boolean networkReSyncEnabled(NetworkView network) {
        return false;
    }

    default Async<Void> saveServerOrder(String context, List<String> serverIds) {
        return Async.completed(null);
    }

    default Async<Void> saveGroup(String context, GroupView group) {
        return Async.completed(null);
    }

    default Async<Void> saveConfiguredGroups(String context, List<GroupView> groups) {
        Async<Void> result = Async.completed(null);
        for (GroupView group : groups == null ? List.<GroupView>of() : groups) {
            result = result.thenCompose(ignored -> saveGroup(context, group));
        }
        return result;
    }

    default Async<Void> customizeIcon(ServerModels.ClientServerView server, HostView host, Identifier icon, Runnable onComplete) {
        return Async.failed(new UnsupportedOperationException("Icon Customization Is Unavailable"));
    }

    default void openIconCustomizer(Screen current, ServerModels.ClientServerView server, HostView host, Runnable onComplete) {
        unavailable(Action.CUSTOMIZE_ICON);
    }

    default void addInstanceChangeListener(Runnable listener) {
    }

    default void removeInstanceChangeListener(Runnable listener) {
    }

    default void addNetworkChangeListener(Runnable listener) {
    }

    default void removeNetworkChangeListener(Runnable listener) {
    }

    default void addRuntimeChangeListener(Runnable listener) {
    }

    default void removeRuntimeChangeListener(Runnable listener) {
    }

    default void addAuthStateListener(Runnable listener) {
    }

    default void removeAuthStateListener(Runnable listener) {
    }

    default void openPanel(Screen current, HostView host) {
        unavailable(Action.OPEN_PANEL);
    }

    default void openImportExplorer(Screen current, HostView host, ServerModels.ClientServerView server) {
        importServer(current);
    }

    default void openServerImport(Screen current, BiConsumer<RemotePath, RemoteFileSystemProvider> selected) {
        unavailable(Action.IMPORT_SERVER);
    }

    enum ImportSourceState { STOPPED, ACTIVE, UNAVAILABLE, UNMANAGED }

    default Async<ImportSourceState> serverImportSourceState(RemotePath root, RemoteFileSystemProvider provider) {
        return Async.completed(ImportSourceState.UNMANAGED);
    }

    default Async<RemoteFileSystemProvider> serverImportFiles(String serverId) {
        return Async.failed(new UnsupportedOperationException("Server Import Files Are Unavailable"));
    }

    interface ImportArchive extends ServerImportSource.Archive {
        void bind(RemoteFileSystemProvider destination);
    }

    default ImportArchive serverImportArchive(long sourceBytes, Supplier<Async<Void>> beforeUpload, Runnable extracting) {
        return null;
    }

    default Supplier<ServerImportSource.Digest> serverImportDigest() { return null; }

    default void openInbox(Screen current) {
        unavailable(Action.INBOX);
    }

    default void openReports(Screen current) {
        unavailable(Action.REPORTS);
    }

    default void openResources(Screen current) {
        unavailable(Action.RESOURCES);
    }

    default void signIn(Screen current) {
        signIn(current, null);
    }

    default void signIn(Screen current, Runnable onSuccess) {
        unavailable(Action.SIGN_IN);
    }

    default void signOut(Screen current) {
        unavailable(Action.SIGN_OUT);
    }

    default void openSettings(Screen current) {
        unavailable(Action.HOST_SETTINGS);
    }

    default void openSettings(Screen current, String initialTab) {
        openSettings(current);
    }

    default void openSettings(Screen current, String initialTab, String setting) {
        openSettings(current, initialTab);
    }

    default List<String> extraGlobalSettingTabs() { return List.of(); }

    default void openModpackBrowser(Screen current) {
        unavailable(Action.MODPACK_SERVER);
    }

    default void openModpackBrowser(Screen current, HostView remoteHost, boolean reStudioContext) {
        openModpackBrowser(current);
    }

    default PackInstalls.Source<?> packInstallSource(HostView remoteHost) { return null; }

    default void createServerFromRelaunched(Screen current, HostView remoteHost, boolean reStudioContext) {
        unavailable(Action.RELAUNCHED_SYNC_SERVER);
    }

    default void openReactorPlans(Screen current) {
        unavailable(Action.REACTOR_PLANS);
    }

    default void openReactorPlan(Screen current, PlanView plan) {
        openReactorPlans(current);
    }

    default Async<Void> setServerPower(RemotelyServerApi api, ServerModels.ClientServerView server, String signal) {
        if (CollaborationComposition.isGuest(server)) return capabilities(server).setPower(server, signal);
        return api.setServerPower(serverId(server), signal);
    }

    default Async<Void> repairServer(ServerModels.ClientServerView server, String repair) {
        if ("eula".equalsIgnoreCase(repair == null ? "" : repair.trim())) {
            return Async.completed(null);
        }
        return Async.failed(new UnsupportedOperationException("Server Repair Is Unavailable"));
    }

    default ServerUiCapabilityProvider.Availability healthRepairAvailability(ServerModels.ClientServerView server, String repair) {
        return ServerUiCapabilityProvider.Availability.supported();
    }

    default Async<ServerHealth> serverHealth(ServerModels.ClientServerView server) {
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) return guest.health();
        String id = serverId(server);
        if (id.isBlank()) return Async.failed(new UnsupportedOperationException("Server Health Is Unavailable"));
        return Async.completed(new ServerHealth(id, ServerHealth.UNKNOWN_GAME,
                ServerHealth.LaunchAvailability.ADAPTER_UNAVAILABLE, List.of(), false));
    }

    default Async<LocalStatus> localStatus(Object target) {
        return Async.completed(null);
    }

    default List<Async<LocalStatus>> localStatuses(List<?> targets) {
        return targets.stream().map(this::localStatus).toList();
    }

    default TerminalSessionProvider terminalProvider(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) return size -> {
            CollaborationGuestTarget guest = collaborationGuest(server);
            if (guest == null) throw new UnsupportedOperationException("The Shared Session Has Ended");
            return guest.terminal().open(size);
        };
        return null;
    }

    default ServerTerminalPlatform terminalPlatform(RemotelyServerApi api, ServerModels.ClientServerView server) {
        return CollaborationComposition.isGuest(server) ? ServerTerminalPlatform.collaboration(this, server) : ServerTerminalPlatform.NONE;
    }

    default NewTerminalTargetProvider newTerminalTargetProvider() {
        return NewTerminalTargetProvider.local();
    }

    default ResourceContainerAdapter createResourceContainer(ReScreen host, Object instance, ServerModels.ClientServerView server,
                                                              int x, int y, int width, int height) {
        return null;
    }

    default StandardOutputStateParser createStandardOutputParser(Object instance) {
        return null;
    }

    default TerminalWidget createTerminal(RemotelyServerApi api, ServerModels.ClientServerView server, String id,
                                          int x, int y, int width, int height, TerminalSessionProvider provider) {
        TerminalSessionProvider resolved = provider == null ? terminalProvider(api, server) : provider;
        return ServerTerminal.createRetained(this, api, server, x, y, width, height, resolved);
    }


    default TerminalWidget createLocalTerminal(String id, int x, int y, int width, int height) {
        return TerminalWidget.createRetained(x, y, width, height, localTerminalProvider(id));
    }

    default TerminalSessionProvider localTerminalProvider(String id) { return TerminalWidget.localSession(); }

    default TerminalSessionProvider shellTerminalProvider(NewTerminalTargetProvider.Shell shell) {
        throw new UnsupportedOperationException("SSH Host Terminals Require A Connected Desktop Host");
    }

    default TerminalWidget createLocalTerminal(String id, int x, int y, int width, int height, ViewLease lease) {
        return TerminalWidget.createRetained(x, y, width, height, ServerTerminalPlatform.guard(localTerminalProvider(id), lease));
    }

    default TerminalWidget createShellTerminal(NewTerminalTargetProvider.Shell shell, int x, int y, int width, int height) {
        return TerminalWidget.createRetained(x, y, width, height, shellTerminalProvider(shell));
    }

    default TerminalWidget createShellTerminal(NewTerminalTargetProvider.Shell shell, int x, int y, int width, int height, ViewLease lease) {
        return TerminalWidget.createRetained(x, y, width, height, ServerTerminalPlatform.guard(shellTerminalProvider(shell), lease));
    }

    default void prepareTerminalStart(TerminalWidget terminal) {
    }

    default boolean terminalStartsServerProcess(RemotelyServerApi api, ServerModels.ClientServerView server) {
        return false;
    }

    default boolean terminalRestartsOnCrash(RemotelyServerApi api, ServerModels.ClientServerView server) {
        return false;
    }

    default TerminalDataStream terminalDataStream(RemotelyServerApi api, ServerModels.ClientServerView server) {
        return null;
    }

    default Async<String> retainedTerminalOutput(RemotelyServerApi api, ServerModels.ClientServerView server) {
        return Async.completed("");
    }

    default void configureTerminal(RemotelyServerApi api, ServerModels.ClientServerView server, TerminalWidget terminal) {
    }

    default void configureTerminalInput(RemotelyServerApi api, ServerModels.ClientServerView server, TerminalWidget terminal) {
        if (terminal != null) terminal.disableFakeInput();
    }

    default void recordTerminalNotice(RemotelyServerApi api, ServerModels.ClientServerView server, String line) {
    }

    default Async<ServerModels.ServerStatus> serverStatus(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) return capabilities(server).status(server);
        return api.getServerStatus(serverId(server));
    }

    default String requestStart(Object instance) {
        return "";
    }

    default String requestStop(Object instance) {
        return "";
    }

    default String activeOperationId(Object instance) {
        return "";
    }

    default void completeOperation(Object instance, String operationId, Object state) {
    }

    default void restoreRunning(Object instance, String operationId, String reason) {
    }

    default void failOperation(Object instance, String operationId, Object state, String reason) {
    }

    default void completeServerOperation(Object instance, String operationId, ServerState state) {
        completeOperation(instance, operationId, detailsTarget(instance).nativeState(state));
    }

    default void failServerOperation(Object instance, String operationId, ServerState state, String reason) {
        failOperation(instance, operationId, detailsTarget(instance).nativeState(state), reason);
    }

    default void beginStart(Object instance) {
    }

    default void markReady(Object instance, String operationId) {
        setState(instance, ServerState.RUNNING);
    }

    default boolean isStopPending(Object instance) {
        return false;
    }

    default Async<Void> loadInstanceProperties(Object instance, boolean remote) {
        return Async.completed(null);
    }

    default Async<Void> loadInstanceProperties(Object source, Object draft, boolean remote) {
        return loadInstanceProperties(draft, remote);
    }

    default <T> Async<T> configurationLoad(String operation, Async<T> load, Supplier<T> fallback) {
        return load;
    }

    default Async<Void> reloadInstanceSettings(Object instance, boolean remote) {
        return Async.completed(null);
    }

    default Async<Void> reloadInstanceSettings(Object source, Object draft, boolean remote) {
        return reloadInstanceSettings(draft, remote);
    }

    default boolean usesInstanceMetadataReloads() {
        return true;
    }

    default boolean refreshGeneralAfterProperties() {
        return true;
    }

    default Async<List<String>> listInstanceFiles(Object instance) {
        return Async.completed(List.of());
    }

    default Async<Void> loadInstanceModpack(Object instance) {
        return Async.completed(null);
    }

    default Async<Void> loadInstanceModpack(Object source, Object draft) {
        return loadInstanceModpack(draft);
    }

    default String defaultInstanceLocation() {
        return "";
    }

    default Async<Object> createLocalInstance(Object template, String location) {
        return Async.failed(new UnsupportedOperationException("Local Server Creation Is Unavailable"));
    }

    default Async<Object> createLocalInstance(Object template, String location, Map<String, String> files, Consumer<InstallationProgress> progress) {
        return Async.failed(new UnsupportedOperationException("Local Server Creation Is Unavailable"));
    }

    default Async<Object> createRemoteInstance(Object template, HostView remoteHost) {
        return Async.failed(new UnsupportedOperationException("Remote Server Creation Is Unavailable"));
    }

    default Async<Object> createRemoteInstance(Object template, HostView remoteHost, Map<String, String> files, Consumer<InstallationProgress> progress) {
        return createRemoteInstance(template, remoteHost);
    }

    record InstallationProgress(String message, int percent) {}

    default Async<Void> readyCreatedServer(Object instance) {
        return Async.completed(null);
    }

    default Async<Void> saveInstanceConfiguration(Object instance, ServerSettingsDataController settingsController) {
        return Async.failed(new UnsupportedOperationException("Server Configuration Save Is Unavailable"));
    }

    default ServerSettingsDataController createServerSettingsController(Object instance, ServerSettingsSnapshot snapshot) {
        return ServerSettingsDataController.unavailable();
    }

    default ServerSettingsDataController createServerSettingsController(Object source, Object draft, ServerSettingsSnapshot snapshot) {
        return createServerSettingsController(draft, snapshot);
    }

    default ServerSettingsDataController createNewServerSettingsController(Object instance, ServerSettingsSnapshot snapshot) {
        return createServerSettingsController(instance, snapshot);
    }

    default ServerSettingsDataController createNewServerSettingsController(Object instance, ServerSettingsSnapshot snapshot,
                                                                           ServerSettingsDocumentStore documents) {
        return ServerSettingsDataController.unavailable();
    }

    default Async<Void> applyInstanceEdit(Object original, Object template, String newName,
                                           boolean repairStartScript, boolean reinstallSoftware,
                                           Notification notification, ServerSettingsDataController settingsController) {
        return Async.failed(new UnsupportedOperationException("Server Configuration Edit Is Unavailable"));
    }

    default Async<Void> refreshRemoteInstance(HostView remoteHost) {
        return Async.completed(null);
    }

    default HostView resolveRemoteHost(Object instance, HostView context) {
        return context;
    }

    default Async<ServerModels.CheckoutResponse> createHostedCheckout(String serverName, String planName,
                                                                        Map<String, String> environment,
                                                                        Map<String, String> fileConfigs,
                                                                        String subdomain,
                                                                        ServerModels.CustomPlanRequest customPlan) {
        return Async.failed(new UnsupportedOperationException("Hosted Server Creation Is Unavailable"));
    }

    default Async<Void> writeInstanceFile(Object instance, String path, String content) {
        return Async.failed(new UnsupportedOperationException("Instance File Write Is Unavailable"));
    }

    default Async<ImportResult> importDroppedFiles(Object target, List<?> files) {
        return Async.failed(new UnsupportedOperationException("File Import Is Unavailable"));
    }

    default Object twinLocal(Object remote) {
        return null;
    }

    default Object developmentSource(Object candidate) {
        return candidate;
    }

    default Async<Void> renameInstance(Object instance, String name) {
        CollaborationGuestTarget guest = collaborationGuest(instance);
        if (guest != null) return guest.rename(name);
        return Async.failed(new UnsupportedOperationException("Instance Rename Is Unavailable"));
    }

    default Async<Void> renameRemoteServer(Object instance, String name) {
        return Async.completed(null);
    }

    default Async<Void> sendServerCommand(RemotelyServerApi api, ServerModels.ClientServerView server, String command) {
        if (CollaborationComposition.isGuest(server)) return capabilities(server).sendCommand(server, command);
        return api.sendServerCommand(serverId(server), command);
    }

    default boolean supports(Action action) {
        return action == null || application().supportsDesktopIntegrations();
    }

    default ActionAvailability managerAction(Action action, Object target) {
        if (supports(action)) {
            return ActionAvailability.enabled();
        }
        if (action == Action.RELAUNCHED_SYNC_SERVER) {
            return ActionAvailability.disabled("Sync From Relaunched Requires The Desktop App");
        }
        String label = action == null ? "Action" : action.name().replace('_', ' ');
        return ActionAvailability.disabled(label + " Is Unavailable");
    }

    default ActionAvailability serverActionAvailability(ServerModels.ClientServerView server, Action action) {
        if (!CollaborationComposition.isGuest(server)) return managerAction(action, server);
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest == null || !guest.active()) return ActionAvailability.disabled("Shared Server Is Unavailable");
        if (action == Action.WORLD) return guest.mapAccess();
        String capability = switch (action) {
            case FILE_EXPLORER -> "files.list";
            case SERVER_CONFIGURATION -> "settings.read";
            case RESYNC_STUDIO -> "resync.open";
            default -> "";
        };
        if (capability.isEmpty() || !supports(action)) return ActionAvailability.disabled("This Action Is Unavailable In Collaboration");
        var available = guest.capabilities().availability(guest.view(), capability);
        return available.available() ? ActionAvailability.enabled() : ActionAvailability.disabled(available.reason());
    }

    default void openGlobalTerminal(Screen current) {
        unavailable(Action.GLOBAL_TERMINAL);
    }

    default void openGlobalFileExplorer(Screen current) {
        unavailable(Action.FILE_EXPLORER);
    }

    default void openFileExplorer(Screen current, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) {
            if (collaboration() != null) collaboration().openFiles(current, server, application());
            else unavailable(Action.FILE_EXPLORER);
            return;
        }
        application().openRemoteFiles(current, server);
    }

    default void openFileExplorer(Screen current, Object instance) {
        if (CollaborationComposition.isGuest(instance)) {
            if (collaboration() != null) collaboration().openFiles(current, instance, application());
            else unavailable(Action.FILE_EXPLORER);
            return;
        }
        application().openRemoteFiles(current, instance);
    }

    default void openServerConfiguration(Screen current, ServerModels.ClientServerView server) {
        unavailable(Action.SERVER_CONFIGURATION);
    }

    default void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String initialTab,
                                         String diskMiB) {
        openServerConfiguration(current, server);
    }

    default void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String initialTab,
                                         String diskMiB, String setting) {
        openServerConfiguration(current, server, initialTab, diskMiB);
    }

    default void openServerConfiguration(Screen current, Object instance) {
        unavailable(Action.SERVER_CONFIGURATION);
    }

    default void openDevelopment(Screen current, ServerModels.ClientServerView server) {
        unavailable(Action.DEVELOPMENT);
    }

    default void openReSyncStudio(Screen current, ServerModels.ClientServerView server) {
        unavailable(Action.RESYNC_STUDIO);
    }

    default ServerLiveSettingsProvider controllerLiveSettings(ServerModels.ClientServerView server) { return null; }

    default void openNetworkSettings(Screen current, String networkId) {
        openNetworkSettings(current, networkId, NetworkOverviewScreen.Section.OVERVIEW);
    }

    default void openNetworkSettings(Screen current, String networkId, NetworkOverviewScreen.Section section) {
        unavailable(Action.NETWORK_SETTINGS);
    }

    default void createServer(Screen current) {
        unavailable(Action.CREATE_SERVER);
    }

    default void createServer(Screen current, HostView remoteHost) {
        createServer(current);
    }

    default void createServer(Screen current, HostView remoteHost, Object preset, Consumer<Object> creationCallback) {
        createServer(current, remoteHost);
    }

    default void importServer(Screen current) {
        unavailable(Action.IMPORT_SERVER);
    }

    default void openRemoteHost(Screen current) {
        unavailable(Action.REMOTE_HOST);
    }

    default boolean openServerPath(Screen current, String path) {
        return false;
    }

    default void openWorld(Screen current, ServerModels.ClientServerView server) {
        if (!openCollaborationWorld(current, server)) unavailable(Action.WORLD);
    }

    default boolean openCollaborationWorld(Screen current, ServerModels.ClientServerView server) {
        if (!CollaborationComposition.isGuest(server)) return false;
        CollaborationComposition composition = collaboration();
        if (composition == null) return false;
        composition.openWorldMap(current, server);
        return true;
    }

    default void duplicateServer(Screen current, ServerModels.ClientServerView server) {
        unavailable(Action.DUPLICATE_SERVER);
    }

    default void deleteServer(Screen current, ServerModels.ClientServerView server) {
        unavailable(Action.DELETE_SERVER);
    }

    default void unavailable(Action action) {
        application().notify("Server Action Unavailable", "Choose A Supported Action Or Try Again After Connecting", ReSyncNotificationLevel.WARN);
    }

    static ServerScreenHost of(ApplicationHost application) {
        return new ServerScreenHost() {
            @Override
            public ApplicationHost application() {
                return application;
            }
        };
    }

    private static String serverId(ServerModels.ClientServerView server) {
        if (server == null) {
            return "";
        }
        if (server.identifier != null && !server.identifier.isBlank()) {
            return server.identifier;
        }
        return server.uuid == null ? "" : server.uuid;
    }
}
