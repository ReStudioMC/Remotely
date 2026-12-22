package redxax.oxy.remotely.ui.server;

import com.google.gson.JsonObject;

import redxax.oxy.remotely.util.BrowserSafeState;

import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.settings.controllers.ReSyncSettingsController;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.discord.DiscordRpcBridge;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistry;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDocumentStore;
import redxax.oxy.remotely.ui.settings.controllers.ServerSubdomainSettingsController;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.resource.ResourcePoolModels;
import restudio.rebase.resource.ResourcePoolClient;
import restudio.rebase.resource.ServerImportModels;
import restudio.rebase.resource.ServerImportSource.SourceSelection;
import restudio.rebase.platform.ExternalOpenResult;
import restudio.rebase.ui.widgets.ExternalLinkActions;
import restudio.rebase.storage.StorageBreakdownController;
import restudio.rebase.resource.marketplace.HostedModpackSelection;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenRoute;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.screens.DesktopWindowsOverlay;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ScreenWindowWidget;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;
import restudio.rescreen.util.Sound;

import java.io.IOException;
import java.math.BigInteger;
import java.time.Duration;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.*;
import restudio.rescreen.platform.Async;
import redxax.oxy.remotely.ui.settings.controllers.ProviderSettingsController;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.rewind.RewindFeatures;
import redxax.oxy.remotely.util.AsyncTools;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static restudio.rescreen.util.SoundUtils.playSound;

@SuppressWarnings("unchecked")
public class ServerConfigurationScreen extends ReScreen {
    static final String STORAGE_TAB = "Storage Breakdown";

    private ServerScreenHost suppliedHost;

    ServerScreenHost screenHost() {
        if (suppliedHost != null) return suppliedHost;
        return remotelyClient == null ? ServerScreenHost.of(null) : remotelyClient.getHost().serverScreenHost(remotelyClient);
    }

    private RemotelyServerApi serverApi() {
        return remotelyClient == null ? null : remotelyClient.getApiClient();
    }

    private final Screen parent;
    private final boolean isEditMode;
    private final ServerConfigurationTarget originalInstance;
    private final Object routeTarget;
    private final ServerConfigurationTarget tempInstance;
    private final ServerScreenHost.HostView remoteHostContext;
    private final RemotelyClient remotelyClient;
    private final boolean isReStudioCreation;
    private final String preselectedPlanName;
    @FunctionalInterface
    public interface PostCreationTask {
        Async<String> run(Object createdInstance, BiConsumer<String, Integer> progress);
    }

    private final Consumer<Object> creationInitializer;
    private final Consumer<Object> creationCallback;
    private PostCreationTask postCreationTask;
    private String postCreationLabel = "Finalizing Server";
    private final ResourcePoolController.Creation poolCreation;
    private final HostedModpackSelection modpackSelection;
    private SourceSelection serverImport;
    private ServerSettingsDocumentStore importDocuments;
    private String initialTab;
    private String initialSetting;
    private String storageDiskMiB;
    private StorageBreakdownController storageBreakdownController;
    private List<Setting> rewindSettings;
    private ResourcePoolModels.DraftOptions poolOptions = new ResourcePoolModels.DraftOptions(List.of());
    private PoolOwner poolOwner;
    private Setting poolConfigurationSetting;
    private MountableButtonWidget poolConfigurationStatus;
    private IconButton poolConfigurationRetry;
    private boolean poolOptionsReady;
    private boolean poolSettingsReady;
    private boolean poolCreationReady;
    private Async<Void> poolCapacityWait;
    private List<ResourcePoolModels.Allocation> deferredRamDonors;
    private boolean poolOptionsLoading;
    private boolean poolSettingsLoading;
    private String poolOptionsFailure = "";
    private String poolSettingsFailure = "";
    private long poolSettingsRevision;

    private final Map<String, String> remoteVariables = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, String> originalRemoteVariables = Collections.synchronizedMap(new LinkedHashMap<>());
    private final List<String> extraFiles = new ArrayList<>();
    private final Set<String> pendingPublishedTabs = new LinkedHashSet<>();
    private String remoteStartupRevision = "";
    private final boolean isReStudioBackend;
    private String serverIdentifier;
    private ServerSettingsDataController settingsController;
    private SettingsScreen settingsScreen;
    private Map<String, Supplier<List<Setting>>> fixedSettingsSuppliers = Map.of();
    private ServerScreenHost.ConfigurationUi configurationUi;
    private ProviderSettingsController providerSettings;
    private Consumer<ServerSettingsSnapshot> settingsRegistryListener;
    private final BrowserSafeState.LongValue settingsReloadRevision = new BrowserSafeState.LongValue();
    private final BrowserSafeState.LongValue configurationLoadRevision = new BrowserSafeState.LongValue();
    private ServerSettingsDataController pendingSettingsController;
    private SettingsStamp settingsStamp;
    private SettingsStamp requestedSettingsStamp;
    private SettingsStamp pendingSettingsStamp;
    private Set<String> pendingSettingsTabs = Set.of();
    private Runnable settingsCleanup = () -> {};
    private boolean settingsHandoff;
    private BooleanSupplier routeCurrent = () -> true;
    private Async<Void> routeOpened;
    private boolean settingsControllerRetained;
    private boolean settingsControllerClosePending;
    private volatile boolean screenClosed;
    private volatile boolean creationInFlight;
    private boolean editInFlight;
    private boolean softwareSelectionEdited;
    private PopupWidget updatePopup;
    private PopupWidget checkoutPopup;
    private boolean checkoutDismissed;
    private Object createdInstance;

    private static final Set<String> REINSTALL_TRIGGERING_VARS = Set.of(
        "VERSION", "SOFTWARE", "BUILD"
    );

    public <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient) {
        this(parent, instance, remoteHostContext, remotelyClient, false);
    }

    public <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient,
                                         String initialTab, String storageDiskMiB) {
        this(parent, instance, remoteHostContext, remotelyClient);
        this.initialTab = initialTab;
        this.storageDiskMiB = storageDiskMiB;
    }

    public <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient, boolean isReStudioCreation) {
        this(parent, instance, remoteHostContext, remotelyClient, isReStudioCreation, null);
    }

    public <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient, boolean isReStudioCreation, String preselectedPlanName) {
        this(parent, instance, remoteHostContext, remotelyClient, isReStudioCreation, preselectedPlanName, null, null, null);
    }

    public ServerConfigurationScreen(Screen parent, RemotelyClient remotelyClient, boolean isReStudioCreation, Object preset) {
        this(parent, null, null, remotelyClient, isReStudioCreation, null, preset, null, null);
    }

    public <T> ServerConfigurationScreen(Screen parent, Object remoteHostContext, RemotelyClient remotelyClient, Object preset, Consumer<T> creationCallback) {
        this(parent, null, remoteHostContext, remotelyClient, false, null, preset, null, creationCallback);
    }

    public <T> ServerConfigurationScreen(Screen parent, Object remoteHostContext, RemotelyClient remotelyClient, Object preset, Consumer<T> creationInitializer, Consumer<T> creationCallback) {
        this(parent, null, remoteHostContext, remotelyClient, false, null, preset, creationInitializer, creationCallback);
    }

    private <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient, boolean isReStudioCreation, String preselectedPlanName, Object preset, Consumer<T> creationInitializer, Consumer<T> creationCallback) {
        this(parent, instance, remoteHostContext, remotelyClient, isReStudioCreation, preselectedPlanName, preset,
                creationInitializer, creationCallback, null);
    }

    public ServerConfigurationScreen(Screen parent, RemotelyClient remotelyClient, ResourcePoolController.Creation poolCreation) {
        this(parent, remotelyClient, poolCreation, (HostedModpackSelection) null);
    }

    public ServerConfigurationScreen(Screen parent, RemotelyClient remotelyClient, ResourcePoolController.Creation poolCreation,
                                     HostedModpackSelection modpackSelection) {
        this(parent, null, null, remotelyClient, true, null, null, null, null,
                Objects.requireNonNull(poolCreation, "poolCreation"), modpackSelection);
    }

    public ServerConfigurationScreen(Screen parent, RemotelyClient client, ResourcePoolController.Creation creation,
                                     HostedModpackSelection modpack, SourceSelection source) {
        this(parent, client, creation, modpack);
        serverImport = source;
        if (source != null) {
            importDocuments = ServerSettingsDocumentStore.forImport(source);
            tempInstance.name(source.source().name());
            source.properties().forEach(tempInstance::property);
            tempInstance.removeProperty("server-port");
        }
    }

    public ServerConfigurationScreen withPostCreationTask(String label, PostCreationTask task) {
        this.postCreationTask = task;
        this.postCreationLabel = label == null || label.isBlank() ? "Finalizing Server" : label;
        return this;
    }

    ServerImportModels.Runtime importRuntime() {
        return serverImport == null ? null : serverImport.source().runtime();
    }

    private <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient,
                                          boolean isReStudioCreation, String preselectedPlanName, Object preset,
                                          Consumer<T> creationInitializer, Consumer<T> creationCallback,
                                          ResourcePoolController.Creation poolCreation) {
        this(parent, instance, remoteHostContext, remotelyClient, isReStudioCreation, preselectedPlanName, preset,
                creationInitializer, creationCallback, poolCreation, null);
    }

    private <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient,
                                          boolean isReStudioCreation, String preselectedPlanName, Object preset,
                                          Consumer<T> creationInitializer, Consumer<T> creationCallback,
                                          ResourcePoolController.Creation poolCreation, HostedModpackSelection modpackSelection) {
        this(parent, instance, remoteHostContext, remotelyClient, isReStudioCreation, preselectedPlanName, preset,
                creationInitializer, creationCallback, poolCreation, modpackSelection, null);
    }

    public ServerConfigurationScreen(Screen parent, Object instance, RemotelyClient client, ServerScreenHost host) {
        this(parent, instance, null, client, false, null, null, null, null, null, null, host);
    }

    public static ServerConfigurationScreen shared(Screen parent, Object instance, RemotelyClient client, ServerScreenHost host, String tab) {
        ServerConfigurationScreen screen = new ServerConfigurationScreen(parent, instance, client, host);
        screen.initialTab = tab;
        return screen;
    }

    public Async<Void> routeAdmission(BooleanSupplier current) {
        routeCurrent = Objects.requireNonNull(current);
        routeOpened = Async.pending();
        return routeOpened;
    }

    private boolean routeCurrent() {
        if (routeOpened == null) return true;
        if (routeOpened.isCancelled() || routeOpened.isDone() && routeOpened.failure() != null) return false;
        return routeOpened.isDone() || routeCurrent.getAsBoolean();
    }

    private void finishRoute() {
        if (routeOpened == null || routeOpened.isDone() || settingsScreen == null) return;
        if (!routeCurrent()) routeOpened.cancel();
        else if (settingsScreen.navigateRoute(initialTab == null ? "" : initialTab)) routeOpened.complete(null);
    }

    private <T> ServerConfigurationScreen(Screen parent, T instance, Object remoteHostContext, RemotelyClient remotelyClient,
                                          boolean isReStudioCreation, String preselectedPlanName, Object preset,
                                          Consumer<T> creationInitializer, Consumer<T> creationCallback,
                                          ResourcePoolController.Creation poolCreation, HostedModpackSelection modpackSelection,
                                          ServerScreenHost suppliedHost) {
        super();
        this.suppliedHost = suppliedHost;
        this.parent = parent;
        this.isEditMode = instance != null;
        this.remotelyClient = remotelyClient;
        ServerScreenHost host = screenHost();
        this.originalInstance = instance == null ? null : host.configurationTarget(instance);
        this.routeTarget = instance == null ? null : host.collaborationRouteTarget(instance);
        this.remoteHostContext = host.hostView(remoteHostContext);
        this.isReStudioCreation = isReStudioCreation;
        this.preselectedPlanName = preselectedPlanName;
        this.creationInitializer = creationInitializer == null ? null : value -> creationInitializer.accept((T) value);
        this.creationCallback = creationCallback == null ? null : value -> creationCallback.accept((T) value);
        this.poolCreation = poolCreation;
        this.modpackSelection = modpackSelection;

        if (isEditMode) {
            this.tempInstance = host.copyConfigurationTarget(instance, originalInstance.name());
            boolean isRemote = tempInstance.remote();
            this.isReStudioBackend = tempInstance.restudio();
            this.serverIdentifier = isReStudioBackend ? tempInstance.backendCredentials().get("identifier") : null;

            if (isRemote || this.remoteHostContext != null) {
                if (this.remoteHostContext != null) {
                    host.configureRemoteTarget(tempInstance, this.remoteHostContext, originalInstance);
                }
            }
        } else {
            this.tempInstance = host.createConfigurationTarget();
            host.configureTargetDefaults(this.tempInstance);
            host.applyTargetPreset(this.tempInstance, preset);
            if (modpackSelection != null) this.tempInstance.name(modpackSelection.name());
            this.isReStudioBackend = false;
            if (this.remoteHostContext != null) {
                host.configureRemoteTarget(this.tempInstance, this.remoteHostContext, null);
            }
        }
    }

    public String getDesktopAppId() {
        return "server-configuration";
    }

    public String getDesktopAppTitle() {
        return "Server Configuration";
    }

    public String getDesktopAppIconPath() {
        return "change.png";
    }

    String poolServerName(String serverId) {
        return parent instanceof ResourcePoolScreen resources ? resources.poolServerName(serverId) : serverId;
    }

    ResourcePoolScreen poolResources() {
        return parent instanceof ResourcePoolScreen resources ? resources : null;
    }

    ReScreen poolCreationSettings() {
        return settingsScreen;
    }

    List<ResourcePoolModels.Allocation> poolRamReleaseDonors() {
        ResourcePoolScreen resources = poolResources();
        if (!creationInFlight || resources == null || poolCreation == null) return List.of();
        return deferredRamDonors == null ? resources.ramReleaseDonors(poolCreation.poolId()) : deferredRamDonors;
    }

    boolean poolCreationInFlight() {
        return creationInFlight;
    }

    boolean canSubmitPoolCreation() {
        return poolCreation != null && settingsScreen != null && configurationUi != null && !creationInFlight
                && currentPoolCreation(poolOwner) && poolOptionsReady && poolSettingsReady;
    }

    void submitPoolCreation() {
        if (canSubmitPoolCreation()) settingsScreen.saveSettings();
    }

    record Category(String group, String tab, String terms) {
    }

    static final List<Category> SERVER_CATEGORIES = List.of(
            new Category("Server", "Resources", "pool capacity"),
            new Category("Server", "Panel", "startup resources memory cpu disk name environment limits"),
            new Category("Server", "General", "name version software loader location modpack updates resources memory cpu disk relaunched sync content"),
            new Category("Server", "Features", "keep running auto restart restart delay restart attempts auto start reproxy player data interval"),
            new Category("Server", "Software Settings", "startup environment update install executable"),
            new Category("Server", "Java", "jvm java runtime memory ram xmx xms arguments garbage collector executable"),
            new Category("Gameplay", "Live Settings", "game rules gamerules difficulty weather time whitelist players resync"),
            new Category("Gameplay", "Player Actions", "player commands actions moderation kick ban whitelist operator"),
            new Category("Connectivity", "Network", "ports addresses domain subdomain allocations"),
            new Category("Connectivity", "ReProxy", "domain ports addresses tunnel forwarding"),
            new Category("Connectivity", "ReCollab", "sharing team users access permissions collaboration subusers"),
            new Category("Connectivity", "Discord", "discord presence privacy rpc"),
            new Category("Automation", "Schedules", "schedule timer cron backup restart tasks"),
            new Category("Automation", "Backups", "backup restore retention compression archive"),
            new Category("Automation", "Rewind", "rewind history restore snapshot rollback"),
            new Category("Storage", "Storage Breakdown", "storage disk usage space folder size"),
            new Category("Storage", "Extra Files", "configuration config files yaml json properties settings"));

    private static final Map<String, String> SERVER_GROUPS = createServerGroups();

    private static Map<String, String> createServerGroups() {
        Map<String, String> groups = new LinkedHashMap<>();
        for (Category category : SERVER_CATEGORIES) {
            groups.put(category.tab(), category.group());
        }
        return Map.copyOf(groups);
    }

    static String serverGroup(String tab) {
        return SERVER_GROUPS.getOrDefault(tab, "More");
    }

    @Override
    public void init() {
        super.init();
        header().navigation("goback.png", this::close, "Back").build();
        if (isEditMode) {
            DiscordRpcBridge.setServerSettingsActive(originalInstance.id());
        } else {
            DiscordRpcBridge.setServerCreationActive();
        }

        if (!isEditMode && creationInitializer != null) {
            creationInitializer.accept(tempInstance.raw());
        }
        if (poolCreation == null) {
            settingsStamp = currentSettingsStamp();
            ServerSettingsDataController controller = createSettingsController(settingsStamp.snapshot());
            setupSettingsUI(extraFiles, controller);
            if (routeOpened != null && routeOpened.isDone() && routeOpened.failure() != null) return;
            startInitialConfigLoad();
            return;
        }
        ServerScreenHost host = screenHost();
        if (!(parent instanceof ResourcePoolScreen resources) || resources.poolView(poolCreation.poolId()) == null) {
            new Notification("Configuration Unavailable", "Resource Pool Capacity Is Unavailable", Notification.Type.ERROR);
            return;
        }
        settingsStamp = currentSettingsStamp();
        ServerSettingsDataController controller = newPoolSettings(settingsStamp.snapshot());
        startInitialConfigLoad();
        poolOwner = new PoolOwner(host, serverApi(), host.resourcePools(), host.hostedNetworkAccount(),
                host.authenticationSession(), configurationLoadRevision.get());
        poolConfigurationStatus = new MountableButtonWidget.Builder("Server Setup").description("Loading Server Images And Software Settings").build();
        poolConfigurationRetry = new IconButton.Builder().label("Retry Setup").imagePath("reload.png").size(130, 20)
                .onClick(this::retryPoolConfiguration).build();
        Setting.Builder loading = new Setting.Builder("Server Setup");
        loading.addRow("", poolConfigurationStatus);
        loading.addRow(new PopupWidget.PopupRow.Builder("", poolConfigurationRetry).id("retry").build());
        poolConfigurationSetting = loading.build();
        setupSettingsUI(extraFiles, controller);
        loadPoolOptions();
        if (!settingsStamp.equals(currentSettingsStamp())) {
            SettingsStamp selected = currentSettingsStamp();
            requestedSettingsStamp = selected;
            loadPoolSettings(newPoolSettings(selected.snapshot()), true);
        } else loadPoolSettings(controller, false);
    }

    ResourcePoolModels.DraftOptions poolOptions() {
        return poolOptions;
    }

    private ServerSettingsDataController newPoolSettings(ServerSettingsSnapshot snapshot) {
        return importDocuments == null ? screenHost().createNewServerSettingsController(tempInstance.raw(), snapshot)
                : screenHost().createNewServerSettingsController(tempInstance.raw(), snapshot, importDocuments);
    }

    List<Setting> poolLoadingSettings() {
        return poolConfigurationSetting == null ? List.of() : List.of(poolConfigurationSetting);
    }

    private void loadPoolOptions() {
        if (poolOptionsLoading || !currentPoolCreation(poolOwner) || !(parent instanceof ResourcePoolScreen resources)) return;
        PoolOwner captured = poolOwner;
        poolOptionsLoading = true;
        poolOptionsFailure = "";
        updatePoolConfiguration();
        resources.controller().draftOptions(captured.host()).whenComplete((available, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!currentPoolCreation(captured)) return;
            poolOptionsLoading = false;
            if (failure != null || available == null || available.games().stream()
                    .noneMatch(game -> "minecraft:java".equals(game.id()) && !game.profiles().isEmpty())) {
                poolOptionsFailure = failure == null ? "No Minecraft Server Images Are Available" : configurationFailureMessage(failure);
            } else {
                poolOptions = available;
                poolOptionsReady = true;
                configurationUi.startupLoaded().run();
            }
            updatePoolConfiguration();
        }));
    }

    private void loadPoolSettings(ServerSettingsDataController controller, boolean replace) {
        if (poolSettingsLoading || !currentPoolCreation(poolOwner)) {
            if (replace) controller.close();
            return;
        }
        poolSettingsLoading = true;
        PoolOwner captured = poolOwner;
        SettingsStamp stamp = currentSettingsStamp();
        poolSettingsReady = false;
        poolSettingsFailure = "";
        long request = ++poolSettingsRevision;
        updatePoolConfiguration();
        Async<Void> load;
        try {
            load = AsyncTools.withTimeout(controller.load(), remotelyClient.getComposition().scheduler(), Duration.ofSeconds(30));
        } catch (RuntimeException failure) {
            load = Async.failed(failure);
        }
        load.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!currentPoolCreation(captured) || request != poolSettingsRevision) {
                if (replace) controller.close();
                return;
            }
            poolSettingsLoading = false;
            if (failure != null) {
                poolSettingsFailure = "Software Settings Could Not Load: " + configurationFailureMessage(failure);
                if (replace) controller.close();
            } else if (!stamp.equals(currentSettingsStamp())) {
                if (replace) controller.close();
                requestedSettingsStamp = currentSettingsStamp();
                loadPoolSettings(newPoolSettings(requestedSettingsStamp.snapshot()), true);
                return;
            } else {
                if (replace) applyDataDrivenReload(settingsReloadRevision.incrementAndGet(), controller, stamp);
                poolSettingsReady = settingsController == controller;
                if (!poolSettingsReady) poolSettingsFailure = pendingSettingsController == controller
                        ? "Finish The Current Edit To Continue Setup" : "Software Settings Changed During Setup. Retry Setup";
                refreshConfigurationCategories(controller.tabNames());
            }
            updatePoolConfiguration();
        }));
    }

    private void retryPoolConfiguration() {
        if (!currentPoolCreation(poolOwner) || poolOptionsLoading || poolSettingsLoading) return;
        if (!poolOptionsReady) loadPoolOptions();
        if (!poolSettingsReady && allowServerSoftwareChange(null)) {
            if (pendingSettingsController != null) {
                ServerSettingsDataController pending = pendingSettingsController;
                applyPendingDataDrivenReload();
                poolSettingsReady = settingsController == pending;
                if (poolSettingsReady) poolSettingsFailure = "";
            } else loadPoolSettings(newPoolSettings(ServerSettingsRegistry.getInstance().snapshot(tempInstance.raw())), true);
        }
        updatePoolConfiguration();
    }

    private void updatePoolConfiguration() {
        if (poolConfigurationSetting == null) return;
        boolean current = currentPoolCreation(poolOwner);
        boolean ready = current && poolOptionsReady && poolSettingsReady;
        ResourcePoolScreen resources = poolResources();
        String failure = !current ? "Account Changed. Reopen Server Creation" : !poolOptionsFailure.isBlank() ? poolOptionsFailure : poolSettingsFailure;
        poolConfigurationStatus.setDescription(!failure.isBlank() ? failure : poolOptionsLoading && poolSettingsLoading
                ? "Loading Server Images And Software Settings" : poolOptionsLoading ? "Loading Server Images" : "Loading Software Settings");
        poolConfigurationSetting.setVisible(!ready);
        poolConfigurationSetting.setRowVisibility("retry", current && !failure.isBlank());
        poolConfigurationRetry.setActive(current && !poolOptionsLoading && !poolSettingsLoading);
        if (settingsScreen != null) {
            var save = settingsScreen.header().getButtonByImagePath("checkmark.png");
            if (save != null) {
                boolean staged = resources != null && resources.hasChanges(poolCreation.poolId());
                save.setActive(canSubmitPoolCreation());
                save.setHint(staged ? "Apply Changes And Create Server" : "Create Server");
            }
        }
        if (poolCreationReady != ready) {
            poolCreationReady = ready;
            if (resources != null) resources.updateChangeActions();
        }
    }

    private static String configurationFailureMessage(Throwable failure) {
        String description = NotificationDetails.preferredDescription(failure);
        if (description != null) return description;
        String message = null;
        Throwable current = failure;
        while (current != null) {
            String currentMessage = current.getMessage();
            if (currentMessage != null && !currentMessage.isBlank()) {
                message = currentMessage;
            }
            current = current.getCause();
        }
        return message == null ? "Configuration Is Unavailable" : message;
    }

    private void startInitialConfigLoad() {
        long revision = configurationLoadRevision.incrementAndGet();
        ServerScreenHost host = screenHost();
        boolean remote = tempInstance.remote();
        if (isReStudioCreation) {
            remoteVariables.put("SOFTWARE", "PAPER");
            remoteVariables.put("VERSION", "latest");
            remoteVariables.put("BUILD", "latest");
            if (modpackSelection != null) {
                remoteVariables.put("SOFTWARE", modpackSelection.software());
                remoteVariables.put("VERSION", modpackSelection.minecraftVersion());
            }
            if (serverImport != null) {
                remoteVariables.put("SOFTWARE", serverImport.software().toUpperCase(Locale.ROOT));
                remoteVariables.put("VERSION", serverImport.version());
                ServerImportModels.Runtime runtime = importRuntime();
                if (runtime != null) {
                    remoteVariables.put("BUILD", runtime.build());
                    remoteVariables.put("SERVER_JARFILE", ServerImportModels.INSTALLED_ENTRYPOINT);
                }
            }
        }
        if (!isEditMode) return;

        Object source = originalInstance.raw();
        Object draft = tempInstance.raw();
        Set<String> propertyCategories = new LinkedHashSet<>(fixedSettingsSuppliers.keySet());
        if (!host.refreshGeneralAfterProperties()) propertyCategories.remove("General");
        observeConfigurationLoad(revision, "Server Properties",
                host.configurationLoad("Server Properties", host.loadInstanceProperties(source, draft, remote), () -> null),
                propertyCategories);

        if (providerSettings != null) {
            providerSettings.load();
            settingsController.load().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                if (!acceptConfigurationLoad(revision, "Server Settings", failure)) return;
                refreshConfigurationCategories(settingsController.tabNames());
            }));
            return;
        }

        if (host.usesInstanceMetadataReloads()) {
            if (!isReStudioBackend) {
                host.configurationLoad("Server Settings", host.reloadInstanceSettings(source, draft, remote), () -> null)
                        .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                            if (!acceptConfigurationLoad(revision, "Server Settings", failure)) return;
                            configurationUi.startupLoaded().run();
                            refreshConfigurationCategories(fixedSettingsSuppliers.keySet());
                        }));
            }
            observeConfigurationLoad(revision, "Modpack Settings",
                    host.configurationLoad("Modpack Settings", host.loadInstanceModpack(source, draft), () -> null),
                    Set.of("General"));
        }
        host.configurationLoad("Server Files", host.listInstanceFiles(source), List::of)
                .whenComplete((files, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (!acceptConfigurationLoad(revision, "Server Files", failure)) return;
                    extraFiles.clear();
                    if (files != null) extraFiles.addAll(files);
                    refreshConfigurationCategories(Set.of("Extra Files"));
                }));

        if (isReStudioBackend) {
            RemotelyServerApi api = serverApi();
            Async<Void> startup = api == null ? Async.completed(null) : api.getServerStartupConfig(serverIdentifier).thenAccept(data -> {
                if (data == null || data.revision().isBlank()) throw new IllegalStateException("Startup Settings Revision Is Unavailable");
                remoteStartupRevision = data.revision();
                originalRemoteVariables.putAll(data.values());
                data.values().forEach(remoteVariables::putIfAbsent);
            });
            host.configurationLoad("Startup Configuration", startup, () -> null)
                    .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                        if (!acceptConfigurationLoad(revision, "Startup Configuration", failure)) return;
                        configurationUi.startupLoaded().run();
                        refreshConfigurationCategories(Set.of("Software Settings", "Java"));
                    }));
        }

        settingsController.load().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!acceptConfigurationLoad(revision, "Server Settings", failure)) return;
            refreshConfigurationCategories(Set.of("Extra Files"));
        }));
    }

    private void observeConfigurationLoad(long revision, String operation, Async<?> load, Collection<String> categories) {
        load.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!acceptConfigurationLoad(revision, operation, failure)) return;
            refreshConfigurationCategories(categories);
        }));
    }

    private boolean acceptConfigurationLoad(long revision, String operation, Throwable failure) {
        if (!routeCurrent()) { if (routeOpened != null) routeOpened.cancel(); return false; }
        if (screenClosed || revision != configurationLoadRevision.get()) return false;
        if (failure == null) return true;
        ReLog.logger(LogTypes.CONFIGURATION).source(LogSource.instance(tempInstance.id(), tempInstance.name()))
                .component(ServerConfigurationScreen.class).operation("Load " + operation)
                .error("Could not load " + operation.toLowerCase(Locale.ROOT), failure);
        new Notification.Builder().message("Server Configuration Partially Unavailable").description(operation + " Could Not Be Loaded. Available Settings Remain Open.").type(Notification.Type.WARN).cause(failure).build();
        return false;
    }

    private void refreshConfigurationCategories(Collection<String> categories) {
        if (settingsScreen == null) return;
        for (String category : categories) {
            if (category == null) continue;
            Supplier<List<Setting>> fixed = fixedSettingsSuppliers.get(category);
            boolean dataDriven = settingsController != null && settingsController.plannedTabNames().contains(category);
            if (fixed != null || dataDriven) {
                boolean accepted = settingsScreen.registerCategory(category, dataDriven
                        ? combinedSupplier(fixed, () -> settingsController.settings(category)) : fixed);
                if (!accepted) pendingPublishedTabs.add(category);
            }
        }
        finishRoute();
    }

    public Screen settingsOwner() { return settingsScreen == null ? this : settingsScreen; }

    ServerSettingsDataController settingsData() { return settingsController; }

    public ServerConfigurationScreen focusSetting(String setting) {
        initialSetting = setting;
        if (settingsScreen != null) settingsScreen.focusSetting(setting);
        return this;
    }

    private void setupSettingsUI(List<String> extraFiles, ServerSettingsDataController settingsController) {
        if (!routeCurrent()) { if (routeOpened != null) routeOpened.cancel(); settingsController.close(); return; }
        this.settingsController = settingsController;
        ServerScreenHost.ConfigurationState state = new ServerScreenHost.ConfigurationState(
                originalInstance == null ? null : originalInstance.raw(), tempInstance.raw(), remoteHostContext,
                isEditMode, isReStudioBackend, isReStudioCreation, serverIdentifier, preselectedPlanName,
                poolCreation != null, poolOptions, parent instanceof ResourcePoolScreen resources && poolCreation != null
                ? resources.poolView(poolCreation.poolId()) : null);
        ServerSettingsFeature provider = isEditMode ? screenHost().providerSettings(originalInstance.raw()) : null;
        if (isEditMode && screenHost().configurationAccess(originalInstance.raw()) == ServerSettingsFeature.Access.PROVIDER) {
            if (provider == null) throw new IllegalStateException("Server Settings Provider Is Unavailable");
            providerSettings = new ProviderSettingsController(provider,
                    () -> { if (!screenClosed && settingsScreen != null) settingsScreen.refreshTab(provider.settingsTab()); });
            configurationUi = new ServerScreenHost.ConfigurationUi(Map.of(provider.settingsTab(), providerSettings::settings), providerSettings::close,
                    "Server Configuration", () -> "", () -> "", () -> null, () -> "");
        } else {
            configurationUi = screenHost().createConfigurationUi(this, state, settingsController, remoteVariables, extraFiles,
                    this::reloadDataDrivenSettings, () -> allowServerSoftwareChange(null));
        }
        Map<String, Supplier<List<Setting>>> settingsByTab = new LinkedHashMap<>(configurationUi.settings());
        if (isEditMode) settingsByTab.put(STORAGE_TAB, this::storageSettings);
        if (isEditMode) {
            var guest = screenHost().collaborationGuest(originalInstance.raw());
            if (screenHost().rewindFeature(originalInstance.raw()).capability().available() || guest != null && guest.pluginController()) {
                settingsByTab.put("Rewind", this::rewindSettings);
            }
        }
        List<Runnable> cleanupActions = new ArrayList<>();
        cleanupActions.add(() -> {
            screenClosed = true;
            if (poolCapacityWait != null) poolCapacityWait.cancel();
        });
        cleanupActions.add(() -> { if (storageBreakdownController != null) storageBreakdownController.close(); });
        if (isEditMode && isReStudioBackend && serverIdentifier != null && !serverIdentifier.isBlank()) {
            ServerSubdomainSettingsController subdomain = new ServerSubdomainSettingsController(remotelyClient, serverIdentifier, false);
            subdomain.owner(this::settingsOwner);
            subdomain.onChanged(() -> { if (settingsScreen != null && !screenClosed) settingsScreen.refreshTab("Network"); });
            Supplier<List<Setting>> network = settingsByTab.getOrDefault("Network", List::of);
            settingsByTab.put("Network", () -> {
                List<Setting> settings = new ArrayList<>(network.get());
                settings.addAll(subdomain.settings());
                return settings;
            });
            cleanupActions.add(subdomain::close);
        }

        fixedSettingsSuppliers = new LinkedHashMap<>(settingsByTab);
        mergeDataDrivenTabs(settingsByTab);

        settingsRegistryListener = ignored -> ScreenManager.getInstance().execute(this::reloadDataDrivenSettings);
        ServerSettingsRegistry.getInstance().addListener(settingsRegistryListener);
        cleanupActions.add(() -> {
            configurationLoadRevision.incrementAndGet();
            settingsReloadRevision.incrementAndGet();
            ServerSettingsRegistry.getInstance().removeListener(settingsRegistryListener);
            if (configurationUi != null) {
                configurationUi.cleanup().run();
            }
            closeSettingsControllers();
        });

        BrowserSafeState.BooleanValue cleanupRun = new BrowserSafeState.BooleanValue();
        Runnable combinedCleanup = () -> {
            if (cleanupRun.compareAndSet(false, true)) {
                cleanupActions.forEach(Runnable::run);
            }
        };
        settingsCleanup = combinedCleanup;

        var server = isEditMode && originalInstance != null ? screenHost().serverView(originalInstance.raw()) : null;
        var flows = remotelyClient == null ? null : remotelyClient.getFlowManager();
        String reSyncId = server == null ? "" : screenHost().capabilities(server).reSyncServerId(server);
        var reSync = flows == null || reSyncId == null || reSyncId.isBlank() ? null
                : new ReSyncSettingsController(() -> flows.existingFlowClient(reSyncId), null);
        if (reSync != null) cleanupActions.add(reSync::close);
        settingsScreen = new SettingsScreen(parent, configurationUi.title(), settingsByTab, this::saveConfiguration,
                combinedCleanup, initialTab) {
            { enableLegacyPaintCaching(); }

            @Override
            public boolean navigateRoute(String state) {
                if (screenClosed || isEditMode && screenHost().configurationAccess(routeTarget) == ServerSettingsFeature.Access.NONE) return false;
                return super.navigateRoute(state);
            }

            @Override
            public void init() {
                if (reSync != null) reSync.attach(this);
                super.init();
                updatePoolConfiguration();
                finishRoute();
            }

            @Override
            public void tick() {
                super.tick();
                if (reSync != null) reSync.update();
                if (poolCreation != null && !poolSettingsLoading && pendingSettingsController != null
                        && pendingSettingsTabs.stream().noneMatch(this::hasActiveEdit)) applyPendingDataDrivenReload();
                updatePoolConfiguration();
            }

            @Override
            public void removed() {
                settingsCleanup.run();
                super.removed();
            }
        }.groupCategories(ServerConfigurationScreen::serverGroup);
        if (isEditMode && remotelyClient != null && remotelyClient.collaboration() != null) {
            settingsScreen.screenRoute(new ScreenRoute(routeTarget, "settings", initialTab == null ? "" : initialTab));
        }
        settingsScreen.focusSetting(initialSetting);
        if (poolCreation != null || parent instanceof ResourcePoolScreen) {
            settingsScreen.enableNavigation(parent);
        }
        ServerSettingsDataController publishedController = settingsController;
        Runnable publicationCleanup = publishedController.onTabsPublished(tabs -> ScreenManager.getInstance().execute(() -> {
            if (screenClosed || this.settingsController != publishedController) return;
            for (String tab : tabs) {
                if (settingsScreen.hasActiveEdit(tab)) {
                    pendingPublishedTabs.add(tab);
                } else {
                    refreshConfigurationCategories(Set.of(tab));
                }
            }
        }));
        cleanupActions.add(publicationCleanup);
        if (poolCreation != null || parent instanceof ResourcePoolScreen) {
            settingsHandoff = true;
            ScreenManager.getInstance().replaceScreen(this, settingsScreen);
            return;
        }
        if (Config.desktopMode) {
            DesktopWindowsOverlay overlay = ScreenManager.getInstance().getDesktopWindowsOverlay();
            if (overlay != null) {
                for (ScreenWindowWidget window : overlay.getWindows()) {
                    if (window.getScreen() == this) {
                        settingsHandoff = true;
                        window.replaceScreen(settingsScreen);
                        overlay.bringToFront(window);
                        return;
                    }
                }
            }
        }
        settingsHandoff = true;
        ScreenManager.getInstance().replaceScreen(this, settingsScreen);
    }

    private List<Setting> rewindSettings() {
        if (screenClosed) return List.of();
        if (rewindSettings == null) {
            boolean available = screenHost().rewindFeature(originalInstance.raw()).capability().available();
            MountableButtonWidget open = new MountableButtonWidget.Builder("Open Rewind")
                    .iconPath("Rewind.png")
                    .description(available ? "Saved File History And Restore" : "Rewind Requires A Controller That Can Save History And Recover Restores")
                    .onClick(this::openRewind).build();
            open.setActive(available);
            rewindSettings = List.of(new Setting.Builder("Rewind").addRow("", open).build());
        }
        return rewindSettings;
    }

    private void openRewind() {
        if (screenClosed) return;
        var feature = screenHost().rewindFeature(originalInstance.raw());
        if (!feature.capability().available()) return;
        Screen owner = settingsOwner();
        if (!owner.isNavigationEnabled()) owner.enableNavigation(parent);
        ServerRewindScreen rewind = new ServerRewindScreen(owner, remotelyClient, originalInstance.id(), feature);
        rewind.screenRoute(new ScreenRoute(screenHost().collaborationRouteTarget(originalInstance.raw()), "rewind", ""));
        ScreenManager.getInstance().navigate(owner, rewind);
    }

    private List<Setting> storageSettings() {
        if (storageBreakdownController == null) {
            ServerScreenHost.StorageFiles files = screenHost().storageFiles(originalInstance.raw());
            RemoteFileSystemProvider provider = files.provider();
            RemotePath root = files.root();
            String unavailable = null;
            String sourceId = null;
            var capability = provider.operationCapability(CapabilityIds.FILES, List.of(root), null);
            if (!capability.available()) {
                unavailable = capability.detail() == null || capability.detail().isBlank()
                        ? "Server Files Are Unavailable" : capability.detail();
            } else {
                try {
                    FileSpace space = provider.fileSpace();
                    root = provider.canonicalPath(root);
                    if (space == null || root == null) unavailable = "This File Source Has No Stable Identity";
                    else sourceId = space + "|" + root.asString();
                } catch (RuntimeException failure) {
                    unavailable = "This File Source Has No Stable Identity";
                }
            }
            BigInteger capacity = null;
            if (storageDiskMiB != null && !storageDiskMiB.isBlank()) {
                try {
                    capacity = new BigInteger(storageDiskMiB).max(BigInteger.ZERO).multiply(BigInteger.valueOf(1024L * 1024));
                } catch (NumberFormatException ignored) {
                    capacity = null;
                }
            }
            storageBreakdownController = new StorageBreakdownController(remotelyClient.storageBreakdownIndex(),
                    screenHost().accountIdentity().authenticated() ? screenHost().hostedNetworkAccount() : "", sourceId, provider, root, capacity, unavailable,
                    () -> screenHost().accountIdentity().authenticated() ? screenHost().hostedNetworkAccount() : "",
                    (parts, size) -> {
                        ResourceAllocationBarWidget bar = new ResourceAllocationBarWidget("Disk",
                                parts.stream().map(part -> new ResourceAllocationBarWidget.StoragePart(part.name(), part.bytes())).toList(), size);
                        bar.entranceAnimationEnabled = false;
                        return bar;
                    }, files.indexed(), remotelyClient.getComposition().scheduler());
        }
        return storageBreakdownController.settings();
    }

    private void mergeDataDrivenTabs(Map<String, Supplier<List<Setting>>> settingsByTab) {
        for (String tab : settingsController.plannedTabNames()) {
            Supplier<List<Setting>> fixed = settingsByTab.get(tab);
            settingsByTab.put(tab, combinedSupplier(fixed, () -> settingsController.settings(tab)));
        }
        LinkedHashMap<String, Supplier<List<Setting>>> ordered = new LinkedHashMap<>();
        for (Category category : SERVER_CATEGORIES) {
            Supplier<List<Setting>> supplier = settingsByTab.remove(category.tab());
            if (supplier != null) {
                ordered.put(category.tab(), supplier);
            }
        }
        ordered.putAll(settingsByTab);
        settingsByTab.clear();
        settingsByTab.putAll(ordered);
    }

    private Supplier<List<Setting>> combinedSupplier(Supplier<List<Setting>> first, Supplier<List<Setting>> second) {
        if (first == null) {
            return second;
        }
        return () -> {
            List<Setting> settings = new ArrayList<>(first.get());
            settings.addAll(second.get());
            return settings;
        };
    }

    private void reloadDataDrivenSettings() {
        if (screenClosed) {
            return;
        }
        SettingsStamp stamp = currentSettingsStamp();
        if (stamp.equals(settingsStamp)) {
            if (requestedSettingsStamp != null && !stamp.equals(requestedSettingsStamp)) {
                settingsReloadRevision.incrementAndGet();
                requestedSettingsStamp = null;
                if (pendingSettingsController != null) pendingSettingsController.close();
                pendingSettingsController = null;
                pendingSettingsStamp = null;
                pendingSettingsTabs = Set.of();
            }
            return;
        }
        if (stamp.equals(requestedSettingsStamp)) return;
        if (poolCreation != null) {
            if (!currentPoolCreation(poolOwner) || poolSettingsLoading) return;
            requestedSettingsStamp = stamp;
            loadPoolSettings(newPoolSettings(stamp.snapshot()), true);
            return;
        }
        long revision = settingsReloadRevision.incrementAndGet();
        requestedSettingsStamp = stamp;
        ServerSettingsDataController next = createSettingsController(stamp.snapshot());
        next.load().thenRun(() -> ScreenManager.getInstance().execute(() -> applyDataDrivenReload(revision, next, stamp))).exceptionally(error -> {
            next.close();
            ScreenManager.getInstance().execute(() -> {
                if (revision == settingsReloadRevision.get()) requestedSettingsStamp = null;
            });
            ReLog.logger(LogTypes.CONFIGURATION).source(LogSource.instance(tempInstance.id(), tempInstance.name())).component(ServerConfigurationScreen.class).operation("Reload Server Settings").error("Could not reload server settings metadata", error);
            return null;
        });
    }

    private ServerSettingsDataController createSettingsController(ServerSettingsSnapshot snapshot) {
        ServerScreenHost host = screenHost();
        return isEditMode ? host.createServerSettingsController(originalInstance.raw(), tempInstance.raw(), snapshot)
                : host.createServerSettingsController(tempInstance.raw(), snapshot);
    }

    private boolean allowServerSoftwareChange(String ignored) {
        if (poolCreation != null && poolSettingsLoading) return false;
        ServerSettingsDataController controller = settingsController;
        if (screenClosed || settingsScreen == null || controller == null
                || controller.tabNames().stream().noneMatch(settingsScreen::hasPendingChanges)) {
            return true;
        }
        new Notification("Unsaved Server Settings", "Save Or Discard Configuration Changes Before Switching Software.", Notification.Type.WARN);
        return false;
    }

    private SettingsStamp currentSettingsStamp() {
        Collection<String> tokens = screenHost().settingsSoftwareTokens(tempInstance.raw());
        List<String> software = tokens == null ? List.of() : tokens.stream().filter(Objects::nonNull)
                .map(value -> value.trim().toLowerCase(Locale.ROOT)).filter(value -> !value.isBlank()).distinct().sorted().toList();
        ServerSettingsSnapshot snapshot = ServerSettingsRegistry.getInstance().snapshot(tempInstance.raw());
        ServerSettingsSnapshot selected = new ServerSettingsSnapshot(snapshot.packs().stream().filter(pack -> pack.appliesTo(software)).toList());
        return new SettingsStamp(selected, software, tempInstance.version(), tempInstance.backendType(), Map.copyOf(tempInstance.backendCredentials()));
    }

    private record SettingsStamp(ServerSettingsSnapshot snapshot, List<String> software, String version, String backend, Map<String, String> credentials) {}

    private void applyDataDrivenReload(long revision, ServerSettingsDataController next, SettingsStamp stamp) {
        if (screenClosed || revision != settingsReloadRevision.get() || settingsScreen == null || settingsController == null
                || stamp == null || !stamp.equals(currentSettingsStamp())) {
            next.close();
            if (revision == settingsReloadRevision.get()) requestedSettingsStamp = null;
            return;
        }
        Set<String> affectedTabs = new LinkedHashSet<>(settingsController.plannedTabNames());
        affectedTabs.addAll(next.plannedTabNames());
        affectedTabs.add("Extra Files");
        if (affectedTabs.stream().anyMatch(settingsScreen::hasActiveEdit)) {
            if (pendingSettingsController != null) {
                pendingSettingsController.close();
            }
            pendingSettingsController = next;
            pendingSettingsStamp = stamp;
            pendingSettingsTabs = Set.copyOf(affectedTabs);
            return;
        }

        ServerSettingsDataController previous = settingsController;
        if (pendingSettingsController != null && pendingSettingsController != next) pendingSettingsController.close();
        pendingSettingsController = null;
        pendingSettingsTabs = Set.of();
        settingsController = next;
        settingsStamp = stamp;
        requestedSettingsStamp = null;
        pendingSettingsStamp = null;
        for (String tab : affectedTabs) {
            Supplier<List<Setting>> fixed = fixedSettingsSuppliers.get(tab);
            boolean dataDriven = next.plannedTabNames().contains(tab);
            if (fixed == null && !dataDriven) {
                settingsScreen.removeCategory(tab);
            } else {
                Supplier<List<Setting>> supplier = dataDriven ? combinedSupplier(fixed, () -> settingsController.settings(tab)) : fixed;
                settingsScreen.registerCategory(tab, supplier);
            }
        }
        previous.close();
        finishRoute();
    }

    private void applyPendingDataDrivenReload() {
        if (!pendingPublishedTabs.isEmpty()) {
            Set<String> tabs = Set.copyOf(pendingPublishedTabs);
            pendingPublishedTabs.clear();
            refreshConfigurationCategories(tabs);
        }
        ServerSettingsDataController pending = pendingSettingsController;
        if (pending == null) {
            return;
        }
        pendingSettingsController = null;
        SettingsStamp stamp = pendingSettingsStamp;
        pendingSettingsStamp = null;
        pendingSettingsTabs = Set.of();
        applyDataDrivenReload(settingsReloadRevision.get(), pending, stamp);
        if (poolCreation != null) {
            poolSettingsReady = settingsController == pending;
            if (poolSettingsReady) poolSettingsFailure = "";
            else if (pendingSettingsController == null && currentPoolCreation(poolOwner)) {
                requestedSettingsStamp = currentSettingsStamp();
                loadPoolSettings(newPoolSettings(requestedSettingsStamp.snapshot()), true);
            }
        }
    }

    private void saveConfiguration() {
        if (!isEditMode && !tempInstance.properties().containsKey("white-list")) tempInstance.property("white-list", "false");
        if (poolCreation != null) {
            createPoolServer();
        } else if (isReStudioCreation) {
            createReStudioServer();
        } else if (isEditMode) {
            editServer();
        } else {
            if (creationInFlight) {
                return;
            }
            creationInFlight = true;
            createNewServer();
        }
        DiscordRpcBridge.refreshTrackedInstances();
        DiscordRpcBridge.reloadSettings();
    }

    private ServerModels.CheckoutContext checkoutContext() {
        return new ServerModels.CheckoutContext(screenHost().hostedNetworkAccount(), screenHost().accountIdentity().subjectId(),
                screenHost().authenticationSession());
    }

    private void createReStudioServer() {
        if (configurationUi == null || creationInFlight) return;
        String planName = configurationUi.planName().get();
        if (planName == null) {
            new Notification("Server Plan Required", "Select A Plan Before Creating The Server", Notification.Type.ERROR);
            return;
        }

        Map<String, String> fileConfigs;
        try {
            fileConfigs = initialFiles();
        } catch (IOException e) {
            Notification.error("Server Configuration Failed", e);
            return;
        }

        String subdomain = configurationUi.subdomain().get();

        creationInFlight = true;
        ServerModels.CheckoutContext account = checkoutContext();
        checkoutDismissed = true;
        if (checkoutPopup != null) checkoutPopup.hide();
        screenHost().createHostedCheckout(tempInstance.name(), planName, remoteVariables, fileConfigs, subdomain,
                configurationUi.customPlan().get()).whenComplete((checkout, failure) ->
                ScreenManager.getInstance().execute(() -> finishCheckout(account, checkout, failure)));
    }

    private void finishCheckout(ServerModels.CheckoutContext account, ServerModels.CheckoutResponse checkout, Throwable failure) {
        creationInFlight = false;
        if (screenClosed || !account.equals(checkoutContext()) || checkout != null && !checkout.current()) return;
        ServerModels.CheckoutChange change = ServerModels.CheckoutChange.find(failure);
        if (change != null) {
            Screen owner = settingsOwner();
            PopupWidget.Builder builder = new PopupWidget.Builder("Change Saved Purchase").width(400).setResizable(false);
            builder.addMarkdown("", "Abandon The Saved Unpaid Purchase And Continue With Your Changed Details. A Purchase Already Submitted For Payment Will Be Kept.");
            builder.addTitleAction("Abandon And Change", () -> {
                if (screenClosed || creationInFlight || !account.equals(checkoutContext())) return;
                checkoutPopup.hide();
                creationInFlight = true;
                change.confirm().whenComplete((value, error) -> ScreenManager.getInstance().execute(() -> finishCheckout(account, value, error)));
            }, PopupWidget.TitleActionRole.PRIMARY);
            builder.addTitleAction("Keep Saved Purchase", () -> checkoutPopup.hide(), PopupWidget.TitleActionRole.SECONDARY);
            checkoutPopup = builder.build();
            owner.addDrawableChild(checkoutPopup);
            checkoutPopup.centerOnOwner();
            checkoutPopup.show();
            return;
        }
        if (failure != null || checkout == null) {
            Notification.error("Checkout Needs Attention", failure == null ? "Checkout Link Unavailable" : ResourcePoolController.message(failure), failure);
            return;
        }
        if (checkout.url == null || checkout.url.isBlank()) {
            new Notification("Checkout Status", checkout.message(), Notification.Type.INFO);
            return;
        }
        checkoutDismissed = false;
        Screen owner = settingsOwner();
        PopupWidget[] surface = new PopupWidget[1];
        PopupWidget.Builder builder = new PopupWidget.Builder("Secure Checkout").size(Math.min(440, Math.max(1, owner.width - 24)),
                Math.min(240, Math.max(1, owner.height - 40))).setMinSize(1, 1).setResizable(false)
                .onClose(() -> checkoutDismissed = true);
        if (checkout.restored()) {
            JsonObject prepared = checkout.prepared();
            String savedName = prepared == null || !prepared.has("serverName") ? "Your Server" : prepared.get("serverName").getAsString();
            String savedPlan = prepared == null || !prepared.has("plan") ? "Your Plan" : prepared.get("plan").getAsString();
            builder.addMarkdown("", "Saved Checkout For " + savedName + " With " + savedPlan + ". Review This Original Purchase Before Continuing.");
        }
        builder.addMarkdown("", "Complete Payment In Your Browser, Then Return To Check Server Activation And Review Status. If The Link Is Unavailable, Close This Window And Continue Again To Refresh Checkout.");
        Runnable open = ExternalLinkActions.add(builder, checkout.url,
                () -> !screenClosed && !checkoutDismissed && checkout.current() && account.equals(checkoutContext())
                        && surface[0] != null && surface[0] == checkoutPopup && surface[0].isVisible(), screenHost()::openExternal, "Open Secure Checkout", result -> {
                    if (result != ExternalOpenResult.OPENED) return;
                    settingsCleanup.run();
                    close();
                });
        checkoutPopup = builder.build();
        surface[0] = checkoutPopup;
        owner.addDrawableChild(checkoutPopup);
        checkoutPopup.centerOnOwner();
        checkoutPopup.show();
        if (!checkout.restored()) open.run();
    }

    private void createPoolServer() {
        if (!canSubmitPoolCreation()) {
            updatePoolConfiguration();
            return;
        }
        PoolOwner captured = poolOwner;
        ResourcePoolScreen resources = poolResources();
        UUID poolId = poolCreation.poolId();
        PoolAllocationEditor editor = resources == null ? null : resources.poolEditor(poolId);
        if (editor == null) {
            new Notification("Resource Pool Unavailable", "Refresh Pool Capacity And Try Again", Notification.Type.WARN);
            return;
        }
        List<PoolAllocationEditor.Change> changes = editor.changes();
        if (editor.hasPending() || resources.applyingChanges() || !changes.isEmpty() && !resources.canApplyChanges(poolId)) {
            new Notification("Server Changes Pending", "Check The Existing Server Changes Before Creating This Server", Notification.Type.WARN);
            return;
        }
        ServerScreenHost.PoolResources limits = configurationUi.poolResources().get();
        try {
            if (!fitsPoolCreation(limits, editor.view(), changes.isEmpty() ? null : editor)) {
                new Notification("Not Enough Pool Capacity", "Choose RAM, CPU And Disk That Fit After The Server Changes", Notification.Type.WARN);
                return;
            }
        } catch (IllegalArgumentException failure) {
            new Notification("Check Server Resources", failure.getMessage(), Notification.Type.WARN);
            return;
        }
        Map<String, String> files;
        try {
            files = initialFiles();
        } catch (IOException failure) {
            if (serverImport != null) remotelyClient.serverImports().submissionFailed(serverImport, failure);
            else Notification.error("Server Creation Failed", configurationFailureMessage(failure), failure);
            return;
        }
        ResourcePoolController controller = resources.controller();
        String name = tempInstance.name();
        String subdomain = configurationUi.subdomain().get();
        Map<String, String> settings = new LinkedHashMap<>(remoteVariables);
        setPoolCreationInFlight(resources, true);
        if (serverImport != null) {
            submitPoolImport(resources, captured, changes, serverImport, name, limits, settings, files, subdomain);
            return;
        }
        Notification notice = new Notification.Builder().message("Creating Server").description(tempInstance.name())
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).build();
        Async<ResourcePoolModels.Draft> request;
        try {
            ResourcePoolModels.DraftModpack modpack = modpackSelection == null ? null : new ResourcePoolModels.DraftModpack(
                    modpackSelection.name(), modpackSelection.provider(), modpackSelection.projectId(), modpackSelection.versionId(),
                    modpackSelection.versionNumber(), modpackSelection.downloadUrl(), modpackSelection.minecraftVersion(), modpackSelection.software());
            request = controller.createDraft(poolCreation, name, limits, settings, files, modpack, subdomain);
        } catch (RuntimeException failure) {
            setPoolCreationInFlight(resources, false);
            notice.update().message("Server Draft Invalid").description(ResourcePoolController.message(failure)).cause(failure)
                    .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
            return;
        }
        request.whenComplete((draft, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!currentPoolCreation(captured)) {
                setPoolCreationInFlight(resources, false);
                notice.update().message("Server Creation Paused").description("Open Server Drafts From The Original Account To Review This Request")
                        .type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (failure != null) {
                setPoolCreationInFlight(resources, false);
                notice.update().message("Server Creation Needs Attention").description(ResourcePoolController.message(failure)).cause(failure)
                        .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (draft.state() != ResourcePoolModels.DraftState.DRAFT) {
                activatePoolDraft(resources, captured, draft, limits, notice);
                return;
            }
            confirmPoolCapacity(resources, captured, changes, limits, notice).whenComplete((ignored, changeFailure) -> ScreenManager.getInstance().execute(() -> {
                if (!currentPoolCreation(captured)) {
                    setPoolCreationInFlight(resources, false);
                    notice.update().message("Server Draft Saved").description("Open Server Drafts From The Original Account To Continue")
                            .action(null).type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                    return;
                }
                if (changeFailure != null) {
                    setPoolCreationInFlight(resources, false);
                    notice.update().message("Server Draft Saved").description(ResourcePoolController.message(changeFailure)
                                    + ". Open Server Drafts To Continue Once Capacity Is Free.")
                            .action(null).cause(changeFailure).type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                    return;
                }
                activatePoolDraft(resources, captured, draft, limits, notice);
            }));
        }));
    }

    private void setPoolCreationInFlight(ResourcePoolScreen resources, boolean inFlight) {
        creationInFlight = inFlight;
        resources.updateChangeActions();
        if (!screenClosed) updatePoolConfiguration();
    }

    private Async<Void> confirmPoolCapacity(ResourcePoolScreen resources, PoolOwner captured, List<PoolAllocationEditor.Change> changes,
                                           ServerScreenHost.PoolResources limits, Notification notice) {
        UUID poolId = poolCreation.poolId();
        if (!currentPoolCreation(captured)) return Async.failed(new IllegalStateException("Server Creation Is No Longer Open"));
        PoolAllocationEditor editor = resources.poolEditor(poolId);
        if (editor == null) return Async.failed(new IllegalStateException("Resource Pool Is Unavailable"));
        if (!editor.changes().equals(changes)) return Async.failed(new IllegalStateException("Existing Server Previews Changed Before Applying"));
        Async<Void> applied;
        if (changes.isEmpty()) applied = Async.completed(null);
        else applied = resources.applyChanges(poolId, notice, settingsScreen);
        return applied.thenCompose(ignored -> awaitPoolCapacity(resources, captured, changes, limits, notice));
    }

    private Async<Void> awaitPoolCapacity(ResourcePoolScreen resources, PoolOwner captured, List<PoolAllocationEditor.Change> changes,
                                           ServerScreenHost.PoolResources limits, Notification notice) {
        UUID poolId = poolCreation.poolId();
        if (!currentPoolCreation(captured)) return Async.failed(new IllegalStateException("Server Creation Is No Longer Open"));
        ResourcePoolController.PoolView pool = resources.poolView(poolId);
        if (fitsPoolCreation(limits, pool, null)) return Async.completed(null);
        if (pool == null || changes.isEmpty()) return Async.failed(new IllegalStateException("The Allocation Still Needs More Confirmed Pool Capacity"));

        Map<String, PoolAllocationEditor.Change> submitted = new HashMap<>();
        for (PoolAllocationEditor.Change change : changes) submitted.put(change.serverId(), change);
        Map<UUID, PoolAllocationEditor.Change> pending = new HashMap<>();
        for (ResourcePoolModels.Allocation allocation : pool.allocations()) {
            PoolAllocationEditor.Change change = submitted.get(allocation.serverId());
            if (change != null && pendingAssignment(pool, allocation, change) != null) {
                pending.put(allocation.currentRequestId(), change);
            }
        }
        PoolCapacity required = requiredPoolCapacity(limits);
        if (!pendingPoolCapacity(pool, pending).covers(required)) {
            return Async.failed(new IllegalStateException("The Allocation Still Needs More Confirmed Pool Capacity"));
        }

        Async<Void> waiting = Async.pending();
        TaskScheduler.ScheduledTask timeout;
        try {
            timeout = remotelyClient.getComposition().scheduler().schedule(() -> ScreenManager.getInstance().execute(() ->
                    waiting.fail(new IllegalStateException("The Existing Servers Have Not Released The Required Capacity"))), Duration.ofMinutes(5));
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
        poolCapacityWait = waiting;
        Runnable unwatch = resources.watchPool(poolId, view -> {
            if (!currentPoolCreation(captured) || view == null) {
                waiting.fail(new IllegalStateException("Resource Pool Is No Longer Available"));
            } else if (availablePoolCapacity(view).covers(required)) {
                waiting.complete(null);
            } else if (!pendingPoolCapacity(view, pending).covers(required)) {
                waiting.fail(new IllegalStateException("The Existing Server Changes Did Not Release The Required Capacity"));
            } else {
                List<ResourcePoolModels.Allocation> donors = ramReleaseDonors(view, pending, required.ram());
                if (donors.equals(deferredRamDonors)) return;
                deferredRamDonors = donors;
                resources.updateChangeActions();
                if (notice == null) return;
                if (donors.isEmpty()) {
                    notice.update().action(null).message("Waiting For Pool Capacity")
                            .description("Server Creation Continues Automatically When Enough Capacity Is Free")
                            .type(Notification.Type.INFO).loading(false).commit();
                } else {
                    resources.showRamRelease(notice, donors, "Server Creation Continues Automatically When RAM Is Free", settingsScreen);
                }
            }
        });
        waiting.whenComplete((ignored, failure) -> {
            timeout.cancel();
            unwatch.run();
            if (poolCapacityWait == waiting) {
                poolCapacityWait = null;
                deferredRamDonors = null;
            }
        });
        return waiting;
    }

    private static List<ResourcePoolModels.Allocation> ramReleaseDonors(ResourcePoolController.PoolView pool,
            Map<UUID, PoolAllocationEditor.Change> pending, BigInteger requiredRam) {
        if (new BigInteger(pool.pool().balance().available().ramMiB()).compareTo(requiredRam) >= 0) return List.of();
        return pool.allocations().stream().filter(allocation -> {
            PoolAllocationEditor.Change change = pending.get(allocation.currentRequestId());
            return change != null && pendingAssignment(pool, allocation, change) != null
                    && new BigInteger(allocation.effective().ramMiB()).compareTo(change.ram()) > 0;
        }).toList();
    }

    private static ResourcePoolModels.Operation pendingAssignment(ResourcePoolController.PoolView pool, ResourcePoolModels.Allocation allocation,
                                                                  PoolAllocationEditor.Change change) {
        UUID request = allocation.currentRequestId();
        if (request == null || allocation.state() != ResourcePoolModels.AllocationState.PENDING
                || allocation.serverState() != ResourcePoolModels.ServerState.ACTIVE
                || !allocation.serverId().equals(change.serverId()) || allocation.revision().equals(change.revision())) return null;
        ResourcePoolModels.Progress progress = pool.progress().get(request);
        if (progress == null) return null;
        ResourcePoolModels.Operation operation = progress.operation();
        return operation.requestId().equals(request) && operation.action() == ResourcePoolModels.Action.ASSIGN
                && operation.serverId().equals(allocation.serverId()) && operation.allocationRevision().equals(allocation.revision())
                && operation.nodeId().equals(allocation.nodeId()) && operation.desired().equals(allocation.desired())
                && (operation.state() == ResourcePoolModels.OperationState.PENDING || operation.state() == ResourcePoolModels.OperationState.SETTLED)
                && new BigInteger(operation.desired().ramMiB()).equals(change.ram())
                && new BigInteger(operation.desired().cpuQuotaPercent()).equals(change.cpu())
                && new BigInteger(operation.retained().diskMiB()).equals(change.disk()) ? operation : null;
    }

    private static PoolCapacity pendingPoolCapacity(ResourcePoolController.PoolView pool, Map<UUID, PoolAllocationEditor.Change> pending) {
        PoolCapacity available = availablePoolCapacity(pool);
        ResourcePoolModels.Resources deficit = pool.pool().balance().deficit();
        BigInteger ram = available.ram().subtract(new BigInteger(deficit.ramMiB()));
        BigInteger cpu = available.cpu().subtract(new BigInteger(deficit.cpuQuotaPercent()));
        BigInteger disk = available.disk().subtract(new BigInteger(deficit.diskMiB()));
        for (ResourcePoolModels.Allocation allocation : pool.allocations()) {
            PoolAllocationEditor.Change change = pending.get(allocation.currentRequestId());
            if (change == null || pendingAssignment(pool, allocation, change) == null) continue;
            ram = ram.add(new BigInteger(allocation.reserved().ramMiB()).subtract(change.ram()).max(BigInteger.ZERO));
            cpu = cpu.add(new BigInteger(allocation.reserved().cpuQuotaPercent()).subtract(change.cpu()).max(BigInteger.ZERO));
            disk = disk.add(new BigInteger(allocation.retained().diskMiB()).subtract(change.disk()).max(BigInteger.ZERO));
        }
        return new PoolCapacity(ram, cpu, disk);
    }

    private static boolean fitsPoolCreation(ServerScreenHost.PoolResources limits, ResourcePoolController.PoolView pool,
                                             PoolAllocationEditor projection) {
        if (pool == null) return false;
        PoolCapacity available = projection == null ? availablePoolCapacity(pool) : new PoolCapacity(
                projection.availableAfterChanges(PoolAllocationEditor.Resource.RAM),
                projection.availableAfterChanges(PoolAllocationEditor.Resource.CPU),
                projection.availableAfterChanges(PoolAllocationEditor.Resource.DISK));
        return available.covers(requiredPoolCapacity(limits));
    }

    private static PoolCapacity availablePoolCapacity(ResourcePoolController.PoolView pool) {
        ResourcePoolModels.Resources available = pool.pool().balance().available();
        return new PoolCapacity(new BigInteger(available.ramMiB()), new BigInteger(available.cpuQuotaPercent()), new BigInteger(available.diskMiB()));
    }

    private static PoolCapacity requiredPoolCapacity(ServerScreenHost.PoolResources limits) {
        BigInteger ram = positivePoolAmount(limits.installerRamMiB()).max(positivePoolAmount(limits.runtimeRamMiB()));
        BigInteger cpu = positivePoolAmount(limits.installerCpuPercent()).max(positivePoolAmount(limits.runtimeCpuPercent()));
        BigInteger disk = positivePoolAmount(limits.diskMiB()).add(new BigInteger(limits.backupMiB()));
        return new PoolCapacity(ram, cpu, disk);
    }

    private record PoolCapacity(BigInteger ram, BigInteger cpu, BigInteger disk) {
        private boolean covers(PoolCapacity required) {
            return ram.compareTo(required.ram) >= 0 && cpu.compareTo(required.cpu) >= 0 && disk.compareTo(required.disk) >= 0;
        }
    }

    private static BigInteger positivePoolAmount(String amount) {
        if (!amount.matches("[1-9][0-9]*")) throw new IllegalArgumentException("Set Positive RAM, CPU And Disk Amounts Before Creating The Server");
        return new BigInteger(amount);
    }

    private void submitPoolImport(ResourcePoolScreen resources, PoolOwner captured, List<PoolAllocationEditor.Change> changes, SourceSelection source,
                                  String name, ServerScreenHost.PoolResources limits, Map<String, String> settings, Map<String, String> files, String subdomain) {
        confirmPoolCapacity(resources, captured, changes, limits, null).whenComplete((ignored, changeFailure) -> ScreenManager.getInstance().execute(() -> {
            if (!currentPoolCreation(captured)) {
                setPoolCreationInFlight(resources, false);
                return;
            }
            if (changeFailure != null) {
                setPoolCreationInFlight(resources, false);
                remotelyClient.serverImports().submissionFailed(source, changeFailure);
                return;
            }
            Async<Void> admission;
            try {
                if (!fitsPoolCreation(limits, resources.poolView(poolCreation.poolId()), null)) {
                    throw new IllegalStateException("The Allocation Still Needs More Confirmed Pool Capacity");
                }
                admission = remotelyClient.serverImports().submit(poolCreation, source, name, limits, settings, files, subdomain);
            } catch (RuntimeException failure) {
                setPoolCreationInFlight(resources, false);
                remotelyClient.serverImports().submissionFailed(source, failure);
                return;
            }
            admission.whenComplete((submitted, failure) -> ScreenManager.getInstance().execute(() -> {
                setPoolCreationInFlight(resources, false);
                if (!currentPoolCreation(captured)) return;
                if (failure != null && !remotelyClient.serverImports().submitted(poolCreation)) {
                    remotelyClient.serverImports().submissionFailed(source, failure);
                    return;
                }
                settingsCleanup.run();
                close();
            }));
        }));
    }

    private void activatePoolDraft(ResourcePoolScreen resources, PoolOwner captured, ResourcePoolModels.Draft draft,
                                   ServerScreenHost.PoolResources limits, Notification notice) {
        notice.update().action(null).message("Allocating Server").description(draft.metadata().name()).type(Notification.Type.INFO).loading(true).commit();
        Async<ResourcePoolModels.Draft> activation;
        try {
            if (draft.state() == ResourcePoolModels.DraftState.DRAFT && !fitsPoolCreation(limits, resources.poolView(draft.poolId()), null)) {
                throw new IllegalStateException("The Allocation Still Needs More Confirmed Pool Capacity");
            }
            activation = resources.controller().activate(draft, limits);
        } catch (RuntimeException failure) {
            activation = Async.failed(failure);
        }
        activation.whenComplete((activated, failure) -> ScreenManager.getInstance().execute(() -> {
            setPoolCreationInFlight(resources, false);
            if (!currentPoolCreation(captured)) {
                notice.update().message("Server Creation Submitted").description("Open Server Drafts From The Original Account To Review The Outcome")
                        .type(Notification.Type.INFO).loading(false).autoSlideOut(true).commit();
                return;
            }
            if (failure != null) {
                String failureMessage = ResourcePoolController.message(failure);
                String description = failureMessage.contains("Server Address Is Unavailable")
                        ? "No Free Server Address Is Available. Your Draft Is Saved. Contact Support To Add An Address."
                        : failureMessage + ". Open Server Drafts To Retry Activation.";
                notice.update().message("Server Draft Needs Attention").description(description).cause(failure)
                        .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            boolean active = activated.state() == ResourcePoolModels.DraftState.ACTIVE;
            boolean review = activated.state() == ResourcePoolModels.DraftState.UNKNOWN;
            notice.update().message(active ? "Server Created" : review ? "Activation Needs Review" : "Activation Submitted")
                    .description(review ? activated.reason() == null ? "Setup Did Not Complete" : activated.reason()
                            : activated.metadata().name())
                    .type(active ? Notification.Type.SUCCESS : review ? Notification.Type.WARN : Notification.Type.INFO)
                    .loading(false).autoSlideOut(true).commit();
            settingsCleanup.run();
            close();
        }));
    }

    private boolean currentPoolCreation(PoolOwner owner) {
        return owner != null && !screenClosed && owner.generation() == configurationLoadRevision.get()
                && owner.host() == screenHost() && owner.api() == serverApi() && owner.pools() == owner.host().resourcePools()
                && owner.host().accountIdentity().authenticated() && Objects.equals(owner.account(), owner.host().hostedNetworkAccount())
                && Objects.equals(owner.session(), owner.host().authenticationSession());
    }

    private record PoolOwner(ServerScreenHost host, RemotelyServerApi api, ResourcePoolClient pools, String account, String session, long generation) {}

    private Map<String, String> initialFiles() throws IOException {
        return ServerCreationFiles.initialFiles(tempInstance, settingsController,
                RemotelyClient.INSTANCE.getHost().getGameUUID(), RemotelyClient.INSTANCE.getHost().getGameUserName());
    }

    private void createNewServer() {
        ServerScreenHost host = screenHost();
        boolean remote = remoteHostContext != null;
        String location = remote || configurationUi == null ? host.defaultInstanceLocation() : configurationUi.localLocation().get();
        retainSettingsController();
        settingsCleanup.run();
        closeCreationWindowForDesktop();
        if (!Config.desktopMode) close();
        String serverName = tempInstance.name();
        boolean ssh = remote && "SSH".equalsIgnoreCase(remoteHostContext.type());
        String progressName = ssh ? "" : serverName;
        String creationTitle = remote ? "Creating Remote Server" : "Creating Server";
        Notification.Builder notice = new Notification.Builder().message(ssh ? serverName + " · " + creationTitle : creationTitle)
                .description(creationProgressText(progressName, remote ? "Preparing SSH Controller" : "Preparing Installation"))
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).deduplicate(false);
        if (ssh) notice.collapsedLines(1);
        Notification notification = notice.build();
        BrowserSafeState.BooleanValue installing = new BrowserSafeState.BooleanValue(true);
        Consumer<ServerScreenHost.InstallationProgress> progress = installationProgress(notification, progressName, installing);
        Async<Object> creation;
        try {
            creation = settingsController.ready().thenCompose(ignored -> {
                Map<String, String> files = ServerCreationFiles.controllerFiles(tempInstance, settingsController,
                        host.application().getGameUUID(), host.application().getGameUserName());
                return remote ? host.createRemoteInstance(tempInstance.raw(), remoteHostContext, files, progress)
                        : host.createLocalInstance(tempInstance.raw(), location, files, progress);
            });
        } catch (RuntimeException error) {
            creation = Async.failed(error);
        }
        creation.thenCompose(newInstance -> {
            installing.set(false);
            createdInstance = newInstance;
            String readyStep = postCreationTask != null ? "Preparing Server" : "Opening Server Terminal";
            ScreenManager.getInstance().execute(() -> updateCreationProgress(notification, progressName, readyStep, -1));
            return Async.completed(newInstance).thenCompose(host::readyCreatedServer)
                    .handle((ignored, terminalFailure) -> new CreationResult(newInstance, terminalFailure, "", null))
                    .thenCompose(ready -> {
                        if (ready.terminalFailure() != null || postCreationTask == null) {
                            return Async.completed(ready);
                        }
                        ScreenManager.getInstance().execute(() -> updateCreationProgress(notification, progressName, postCreationLabel, 0));
                        BiConsumer<String, Integer> postProgress = (step, percent) -> ScreenManager.getInstance().execute(() -> {
                            String text = step == null || step.isBlank() ? postCreationLabel : step;
                            int clamped = percent == null ? -1 : Math.max(-1, Math.min(100, percent));
                            updateCreationProgress(notification, progressName, text, clamped);
                        });
                        Async<String> task;
                        try {
                            task = postCreationTask.run(newInstance, postProgress);
                        } catch (RuntimeException error) {
                            task = Async.failed(error);
                        }
                        if (task == null) {
                            return Async.completed(ready);
                        }
                        return task.handle((summary, syncFailure) ->
                                new CreationResult(newInstance, null, summary == null ? "" : summary, syncFailure));
                    });
        }).whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
            try {
                installing.set(false);
                creationInFlight = false;
                if (failure instanceof Async.Cancellation && createdInstance == null) {
                    notification.dismiss();
                    return;
                }
                if (failure != null) {
                    String message = configurationFailureMessage(failure);
                    tempInstance.log("Creation Failed: " + message);
                    if (createdInstance == null) {
                        host.failOperation(tempInstance.raw(), host.activeOperationId(tempInstance.raw()), "CRASHED", message);
                        notification.update().message(ssh ? serverName + " · Server Creation Failed" : "Server Creation Failed").description(message).cause(failure)
                                .type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                    } else {
                        notification.update().message(ssh ? serverName + " · Server Setup Needs Attention" : "Server Setup Needs Attention")
                                .description(message + ". Open The Saved Server's Settings To Continue.").cause(failure)
                                .type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                    }
                    return;
                }
                Object newInstance = result.instance();
                if (result.terminalFailure() == null) {
                    String targetName = host.configurationTarget(newInstance).name();
                    if (result.postFailure() == null) {
                        String description = result.postSummary().isBlank()
                                ? targetName
                                : targetName + "\n" + result.postSummary();
                        notification.update().message(remote ? "Remote Server Created" : "Server Created")
                                .description(description).type(Notification.Type.SUCCESS)
                                .loading(false).autoSlideOut(true).commit();
                    } else {
                        String title = remote ? "Remote Server Created · Sync Needs Attention" : "Server Created · Sync Needs Attention";
                        notification.update().message(ssh ? serverName + " · " + title : title)
                                .description(creationProgressText(progressName, configurationFailureMessage(result.postFailure())))
                                .cause(result.postFailure())
                                .type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                    }
                    remotelyClient.openInstanceInTerminal(parent, newInstance);
                } else {
                    String title = remote ? "Remote Server Created. Controller Unavailable" : "Server Created. Terminal Unavailable";
                    notification.update().message(ssh ? serverName + " · " + title : title)
                            .description(creationProgressText(progressName, configurationFailureMessage(result.terminalFailure()))).cause(result.terminalFailure())
                            .type(Notification.Type.WARN).loading(false).autoSlideOut(true).commit();
                }
                if (creationCallback != null) creationCallback.accept(newInstance);
            } finally {
                releaseSettingsController();
            }
        }));
    }

    private record CreationResult(Object instance, Throwable terminalFailure, String postSummary, Throwable postFailure) {}

    private Consumer<ServerScreenHost.InstallationProgress> installationProgress(Notification notification, String serverName,
                                                                                BrowserSafeState.BooleanValue installing) {
        BrowserSafeState.ReferenceValue<ServerScreenHost.InstallationProgress> pending = new BrowserSafeState.ReferenceValue<>();
        return progress -> {
            if (!installing.get() || pending.getAndSet(progress) != null) return;
            ScreenManager.getInstance().execute(() -> {
                ServerScreenHost.InstallationProgress latest = pending.getAndSet(null);
                if (installing.get() && latest != null) updateCreationProgress(notification, serverName, latest.message(), latest.percent());
            });
        };
    }

    private static void updateCreationProgress(Notification notification, String serverName, String step, int percent) {
        notification.update().description(creationProgressText(serverName, step)).progress(percent, 100).commit();
    }

    private static String creationProgressText(String serverName, String step) {
        return serverName.isEmpty() ? step : serverName + "\n" + step;
    }

    private void closeCreationWindowForDesktop() {
        if (!Config.desktopMode) {
            return;
        }
        DesktopWindowsOverlay overlay = ScreenManager.getInstance().getDesktopWindowsOverlay();
        if (overlay == null) {
            return;
        }
        ScreenWindowWidget window = overlay.getActiveWindow();
        if (window != null && window.getScreen() instanceof SettingsScreen) {
            overlay.requestCloseWindowForScreen(window.getScreen());
        }
    }

    private void retainSettingsController() {
        settingsControllerRetained = true;
    }

    private void releaseSettingsController() {
        settingsControllerRetained = false;
        if (settingsControllerClosePending) closeSettingsControllers();
    }

    private void closeSettingsControllers() {
        if (settingsControllerRetained) {
            settingsControllerClosePending = true;
            return;
        }
        settingsControllerClosePending = false;
        if (pendingSettingsController != null) {
            pendingSettingsController.close();
            pendingSettingsController = null;
            pendingSettingsTabs = Set.of();
        }
        if (settingsController != null) {
            settingsController.close();
            settingsController = null;
        }
    }

    void markSoftwareSelectionEdited() {
        softwareSelectionEdited = true;
    }

    private void editServer() {
        editServer(false);
    }

    private void editServer(boolean stopConfirmed) {
        if (editInFlight) return;
        if (providerSettings != null) {
            editInFlight = true;
            providerSettings.save().thenCompose(ignored -> settingsController.changedFileContents().isEmpty()
                    ? Async.<Void>completed(null) : settingsController.save(originalInstance.raw()))
                    .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                        editInFlight = false;
                        if (screenClosed) return;
                        if (failure != null) Notification.error("Server Settings Save Failed", configurationFailureMessage(failure), failure);
                        else {
                            new Notification("Server Settings Saved", Notification.Type.SUCCESS);
                            ServerScreenHost.HostView host = resolveRemoteHostForOriginalInstance();
                            if (host != null) screenHost().refreshRemoteInstance(host);
                        }
                    }));
            return;
        }
        String newName = tempInstance.name();
        Object oldLoader = originalInstance.modLoader();
        String oldVersion = originalInstance.version();
        String oldServerSoftware = originalInstance.software();
        String oldServerBuild = originalInstance.build();
        boolean versionChanged = (isReStudioBackend || softwareSelectionEdited)
                && (!Objects.equals(oldLoader, tempInstance.modLoader()) || !Objects.equals(oldVersion, tempInstance.version())
                    || !Objects.equals(oldServerSoftware, tempInstance.software()) || !Objects.equals(oldServerBuild, tempInstance.build())
                    || !Objects.equals(originalInstance.modLoaderVersion(), tempInstance.modLoaderVersion()));
        boolean reinstall = versionChanged && !isReStudioBackend;
        if (reinstall && !stopConfirmed && screenHost().state(originalInstance.raw()) == ServerScreenHost.ServerState.RUNNING) {
            showUpdatePopup();
            return;
        }
        Set<String> allowedReStudioStartupChanges = isReStudioBackend
                ? resolveAllowedReStudioStartupChanges(tempInstance, oldLoader, oldVersion, oldServerSoftware, oldServerBuild)
                : Set.of();
        Notification updateNotification = reinstall
                ? new Notification.Builder().message("Installing Server").description("Preparing Update").type(Notification.Type.INFO)
                        .loading(true).autoSlideOut(false).progress(0, 100).build()
                : null;

        editInFlight = true;
        screenHost().applyInstanceEdit(originalInstance.raw(), tempInstance.raw(), newName, !isReStudioBackend,
                reinstall, updateNotification, settingsController)
                .thenCompose(ignored -> isReStudioBackend ? saveRemoteVariables(allowedReStudioStartupChanges) : Async.completed(null))
                .thenRun(() -> ScreenManager.getInstance().execute(() -> {
                    editInFlight = false;
                    softwareSelectionEdited = false;
                    if (configurationUi != null && configurationUi.startupLoaded() != null) configurationUi.startupLoaded().run();
                    if (settingsScreen != null) settingsScreen.refreshTab("Java");
                    if (versionChanged) {
                        if (!isReStudioBackend) {
                            ServerScreenHost.HostView host = resolveRemoteHostForOriginalInstance();
                            Async<Void> refreshFuture = host != null ? screenHost().refreshRemoteInstance(host) : Async.completed(null);
                            refreshFuture.whenComplete((refresh, refreshError) -> ScreenManager.getInstance().execute(() -> {
                                updateNotification.update().message("Server Updated Successfully!").description("Version changes applied.").type(Notification.Type.SUCCESS).loading(false).image(null);
                                updateNotification.loading = false;
                                updateNotification.autoSlideOut = true;
                                if (refreshError != null) {
                                    Throwable cause = refreshError.getCause() != null ? refreshError.getCause() : refreshError;
                                    new Notification.Builder().message("Server Details Refresh Failed").description(NotificationDetails.describe(cause)).type(Notification.Type.WARN).cause(cause).build();
                                }
                            }));
                        } else {
                            new Notification("Server Configuration Saved", "Settings updated on panel.", Notification.Type.SUCCESS);
                        }
                    } else {
                        new Notification(originalInstance.name() + " Edited Successfully!", Notification.Type.SUCCESS);
                    }
                    applyPendingDataDrivenReload();
                }))
                .exceptionally(ex -> {
                    ScreenManager.getInstance().execute(() -> {
                        editInFlight = false;
                        String detail = configurationFailureMessage(ex);
                        if (updateNotification != null) {
                            updateNotification.update().message("Server Update Failed").description(detail).cause(ex).type(Notification.Type.ERROR).loading(false).image(null);
                            updateNotification.loading = false;
                            updateNotification.autoSlideOut = true;
                            return;
                        }
                        Notification.error("Server Settings Update Failed", detail, ex);
                    });
                    return null;
                });
    }

    private void showUpdatePopup() {
        if (updatePopup != null) {
            updatePopup.show();
            return;
        }
        PopupWidget.Builder builder = new PopupWidget.Builder("Stop And Update").width(370).setResizable(false).setAntiOutOfBound(true);
        builder.addRow(new PopupWidget.PopupRow.Builder("The Server Is Running")
                .description("We Will Save The World, Stop The Server, And Apply Your Version Changes. Your Server Will Stay Off When The Update Finishes.").build());
        builder.addTitleAction("Stop And Update", () -> {
            updatePopup.setVisible(false);
            editServer(true);
        }, PopupWidget.TitleActionRole.PRIMARY);
        builder.addTitleAction("Cancel", () -> updatePopup.setVisible(false), PopupWidget.TitleActionRole.SECONDARY);
        updatePopup = builder.build();
        settingsScreen.addDrawableChild(updatePopup);
        updatePopup.show();
    }

    private ServerScreenHost.HostView resolveRemoteHostForOriginalInstance() {
        if (remoteHostContext != null) {
            return remoteHostContext;
        }
        return screenHost().resolveRemoteHost(originalInstance.raw(), remoteHostContext);
    }

    private Set<String> resolveAllowedReStudioStartupChanges(ServerConfigurationTarget proposed, Object oldLoader, String oldVersion,
                                                               String oldServerSoftware, String oldServerBuild) {
        Set<String> allowed = new HashSet<>();
        if (oldVersion == null ? proposed.version() != null : !oldVersion.equals(proposed.version())) {
            allowed.add("VERSION");
        }
        if (!Objects.equals(oldLoader, proposed.modLoader()) || !Objects.equals(normalized(oldServerSoftware), normalized(proposed.software()))) {
            allowed.add("SOFTWARE");
        }
        if (!Objects.equals(normalized(oldServerBuild), normalized(proposed.build()))) {
            allowed.add("BUILD");
        }
        REINSTALL_TRIGGERING_VARS.stream()
                .filter(key -> !Objects.equals(remoteVariables.get(key), originalRemoteVariables.get(key)))
                .forEach(allowed::add);
        return allowed;
    }

    private String normalized(String value) {
        return value == null || value.isBlank() || "latest".equalsIgnoreCase(value) ? null : value.trim();
    }

    private Async<Void> saveRemoteVariables(Set<String> allowedReinstallVariables) {
        if (!isReStudioBackend || remoteVariables.isEmpty()) return Async.completed(null);

        Set<String> reinstallTriggeringChanges = new HashSet<>();
        Map<String, String> changes = new LinkedHashMap<>();

        List<Map.Entry<String, String>> variables = remoteVariables.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        for (Map.Entry<String, String> entry : variables) {
            String key = entry.getKey();
            String newValue = entry.getValue();
            String oldValue = originalRemoteVariables.get(key);

            if (!Objects.equals(newValue, oldValue)) {
                if (REINSTALL_TRIGGERING_VARS.contains(key) && (allowedReinstallVariables == null || !allowedReinstallVariables.contains(key))) {
                    continue;
                }
                changes.put(key, newValue);

                if (REINSTALL_TRIGGERING_VARS.contains(key)) {
                    reinstallTriggeringChanges.add(key);
                }
            }
        }

        if (changes.isEmpty()) return Async.completed(null);
        RemotelyServerApi api = serverApi();
        if (api == null) return Async.failed(new IllegalStateException("Startup Settings Are Unavailable"));

        if (!reinstallTriggeringChanges.isEmpty()) {
            new Notification.Builder()
                .message("Server Reinstall Required")
                .description("Changes to " + String.join(", ", reinstallTriggeringChanges) + " will trigger a server reinstall.")
                .type(Notification.Type.WARN)
                .autoSlideOut(true)
                .build();
        }

        if (remoteStartupRevision.isBlank()) return Async.failed(new IllegalStateException("Startup Settings Revision Is Unavailable"));
        Map<String, String> batch = new LinkedHashMap<>();
        remoteVariables.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> batch.put(entry.getKey(), entry.getValue()));
        return api.updateServerStartupVariables(serverIdentifier, remoteStartupRevision, batch)
                .thenCompose(ignored -> api.getServerStartupConfig(serverIdentifier))
                .thenAccept(updated -> {
                    if (updated == null || updated.revision().isBlank()) throw new IllegalStateException("Startup Settings Revision Is Unavailable");
                    remoteStartupRevision = updated.revision();
                    remoteVariables.clear();
                    remoteVariables.putAll(updated.values());
                    originalRemoteVariables.clear();
                    originalRemoteVariables.putAll(updated.values());
                });
    }

    @Override
    public void onDisplayed() {
        playSound(Sound.SCREEN);
    }
    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (event.key() == ReKey.ESCAPE) {
            close();
            return true;
        }
        return super.keyPressed(event);
    }


    public void close() {
        screenClosed = true;
        if (poolCapacityWait != null) poolCapacityWait.cancel();
        if (poolCreation != null || parent instanceof ResourcePoolScreen) {
            ScreenManager.getInstance().goBack(settingsScreen == null ? this : settingsScreen, parent);
        } else {
            screenHost().application().openParentScreen(this, parent);
        }
    }

    @Override
    public void removed() {
        if (!settingsHandoff) {
            if (routeOpened != null) routeOpened.cancel();
            screenClosed = true;
            settingsCleanup.run();
        }
        super.removed();
    }

}
