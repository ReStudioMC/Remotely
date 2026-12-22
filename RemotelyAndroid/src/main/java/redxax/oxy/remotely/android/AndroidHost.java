package redxax.oxy.remotely.android;

import redxax.oxy.remotely.RemotelyClient;
import restudio.rescreen.util.NotificationDetails;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.host.ReStudioNetworkOverviewProvider;
import redxax.oxy.remotely.network.HostedNetworkPendingStore;
import redxax.oxy.remotely.network.protocol.NetworkOperationStatus;
import redxax.oxy.remotely.ui.server.NetworkCreationPlan;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.collaboration.CollaborationReSyncTransport;
import redxax.oxy.remotely.collaboration.CollaborationSettings;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.config.RemotelyRecentItem;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.FlowManagerUiAdapter;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.hosted.ApiFiles;
import redxax.oxy.remotely.hosted.HostedResources;
import redxax.oxy.remotely.hosted.ReactorTerminal;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.TerminalPartition;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import redxax.oxy.remotely.ssh.SshHostCreation;
import redxax.oxy.remotely.ssh.SshHostConsole;
import redxax.oxy.remotely.ssh.SshHostWorldMap;
import redxax.oxy.remotely.ui.settings.data.ServerSettingsDataController;
import redxax.oxy.remotely.ui.server.ServerConfigurationScreen;
import redxax.oxy.remotely.ui.server.ServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerCreationFlow;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.settings.controllers.BackupSettingsProvider;
import redxax.oxy.remotely.ui.server.ResourceContainerAdapter;
import redxax.oxy.remotely.ui.server.CanonicalResourceContainerAdapter;
import redxax.oxy.remotely.ui.settings.controllers.ServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import redxax.oxy.remotely.ui.settings.controllers.UnavailableServerLiveSettingsProvider;
import redxax.oxy.remotely.ui.widgets.InstanceResourceWidget;
import redxax.oxy.remotely.ui.server.NetworkOverviewProvider;
import redxax.oxy.remotely.ui.server.NetworkOverviewScreen;
import redxax.oxy.remotely.ui.server.NewTerminalTargetProvider;
import redxax.oxy.remotely.ui.server.ResourcePoolScreen;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerManagerScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerTerminal;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.collaboration.CollaborationAccess.Grant;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.content.ContentModels;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.resource.ResourcePoolClient;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.ui.screens.resources.ResourceContainer;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rebase.restudio.AuthStateListener;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.SessionState;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.restudio.live.LiveSession;
import restudio.rebase.restudio.live.ReactorSessions;
import restudio.rebase.ui.screens.auth.ReStudioLoginScreen;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.screens.feedback.FeedbackBrowserScreen;
import restudio.rebase.ui.screens.notification.InboxScreen;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.game.MinecraftGameAssets;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.android.AndroidReScreenView;
import restudio.rescreen.platform.android.AndroidImages;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.platform.websocket.WebSocketTransport;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

public final class AndroidHost implements ApplicationHost, ServerScreenHost, AutoCloseable {
    private final AndroidReScreenView view;
    private final HttpTransport http;
    private final AndroidSshHosts sshHosts;
    private final WebSocketTransport sockets;
    private final Supplier<Async<byte[]>> sshKeyPicker;
    private final TaskScheduler scheduler;
    private final RemotelyConfigStore config;
    private final Function<String, Async<String>> catalog;
    private final AndroidHostedResources resources;
    private final ReStudio studio;
    private final Set<Runnable> authListeners = new LinkedHashSet<>();
    private final Set<Runnable> instanceListeners = new LinkedHashSet<>();
    private final Set<Runnable> networkListeners = new LinkedHashSet<>();
    private final Set<Runnable> runtimeListeners = new LinkedHashSet<>();
    private final Map<Boolean, Inventory> inventories = new HashMap<>();
    private final Map<Boolean, Read> reads = new HashMap<>();
    private final Map<String, ApiFiles> files = new HashMap<>();
    private final RemoteFileSystemProvider unavailableFiles = RemoteFileSystemProvider.unavailable();
    private final Set<ReactorTerminal> terminals = new LinkedHashSet<>();
    private final Map<List<String>, TerminalObservation.Admission> terminalAdmissions = new HashMap<>();
    private long terminalAssociation;
    private final Map<String, TerminalOwner> terminalSources = new HashMap<>();
    private record TerminalSource(String identifier, String uuid, String backend) {
        private static TerminalSource selected(ServerModels.ClientServerView server) {
            String backend = server.environment == null ? null : server.environment.get("backend");
            if (backend == null || backend.isBlank()) backend = server.backendType;
            if (backend == null || backend.isBlank()) backend = "RESTUDIO";
            return new TerminalSource(Objects.toString(server.identifier, ""), Objects.toString(server.uuid, ""), backend.toUpperCase(Locale.ROOT));
        }
    }
    private record TerminalOwner(TerminalSource source, long association) { }
    private final NewTerminalTargetProvider terminalTargets = new NewTerminalTargetProvider() {
        @Override public boolean supports(Object target) {
            if (target instanceof Shell shell) return sshHosts.savedHost(shell.hostId());
            return target instanceof ServerModels.ClientServerView || target instanceof CollaborationGuestTarget;
        }
        @Override public Async<Object> newTarget(List<Object> openTargets) {
            return restudioServers().thenApply(servers -> servers.stream().filter(server -> openTargets.stream()
                    .noneMatch(open -> identity(open).id().equals(identity(server).id()))).findFirst().map(server -> (Object) server).orElse(null));
        }
        @Override public Async<Object> resolve(Object target) {
            if (!supports(target)) return Async.completed(null);
            if (target instanceof Shell) return Async.completed(target);
            if (CollaborationComposition.isGuest(target)) return Async.completed(collaborationGuest(target));
            if (target instanceof ServerModels.ClientServerView server && AndroidSshHosts.server(server)) {
                return Async.completed(sshHosts.workspace(server) == null ? null : server);
            }
            String id = identity(target).id();
            return restudioServers().thenApply(servers -> servers.stream().filter(server -> identity(server).id().equals(id))
                    .findFirst().map(server -> (Object) server).orElse(null));
        }
    };
    private final AuthStateListener authListener = new AuthStateListener() {
        @Override public void onLogin(String email) { changedAuthority(); }
        @Override public void onLogout() { changedAuthority(); }
        @Override public void onSessionExpired() { changedAuthority(); }
        @Override public void onSessionStateChanged(SessionState state) { changedAuthority(); }
    };
    private RemotelyClient client;
    private volatile AndroidSessionNotice notice;
    private Supplier<String> noticeAccount = () -> "";
    private AndroidServerSettings serverSettings;
    private final HostedNetworkPendingStore pendingNetworks;
    private final Runnable networkChanged = () -> execute(() -> List.copyOf(networkListeners).forEach(Runnable::run));
    private volatile long generation;
    private long revision;
    private final Set<Boolean> inventoryFailures = new LinkedHashSet<>();
    private volatile boolean networksFailed;
    private String liveRevision = "";
    private LiveSession live;
    private AutoCloseable liveEvents;
    private TaskScheduler.ScheduledTask fallback;
    private volatile boolean closed;
    private boolean disposed;
    private Stamp observedAuthority;
    private ItemSelectorWidget fileSelector;
    private final FlowManagerUiAdapter flowUi = FlowManagerUiAdapter.generic(this::worldMap);

    private record Stamp(String subject, UUID session, String endpoint) { }
    private record Inventory(Stamp stamp, long generation, RestudioInventory value) { }
    private record Read(Stamp stamp, long generation, Async<List<ServerModels.ClientServerView>> result) { }

    public AndroidHost(AndroidReScreenView view, HttpTransport http, WebSocketTransport sockets,
                       TaskScheduler scheduler, RemotelyConfigStore config, Function<String, Async<String>> catalog, AndroidHostedResources resources, AndroidSshHosts sshHosts,
                       Supplier<Async<byte[]>> sshKeyPicker) {
        this.view = Objects.requireNonNull(view);
        this.http = Objects.requireNonNull(http);
        this.sshHosts = Objects.requireNonNull(sshHosts);
        this.sshKeyPicker = Objects.requireNonNull(sshKeyPicker);
        this.sockets = Objects.requireNonNull(sockets);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.config = Objects.requireNonNull(config);
        pendingNetworks = new HostedNetworkPendingStore(config);
        this.catalog = Objects.requireNonNull(catalog);
        this.resources = Objects.requireNonNull(resources);
        studio = ReStudio.getInstance();
        observedAuthority = stamp();
        studio.addListener(authListener);
        fallback = scheduler.scheduleAtFixedRate(() -> {
            if (!Presentation.active()) return;
            execute(() -> {
                if (!authenticated() || instanceListeners.isEmpty() && networkListeners.isEmpty() && runtimeListeners.isEmpty()) return;
                if (!inventoryFailures.isEmpty() || networksFailed || live == null || !live.connected()) invalidateInventory();
            });
        }, Duration.ofSeconds(30), Duration.ofSeconds(30));
    }

    public void attach(RemotelyClient client) {
        if (this.client == client) return;
        if (this.client != null && this.client != client) throw new IllegalStateException("Android Host Already Has A Client");
        this.client = Objects.requireNonNull(client);
        serverSettings = new AndroidServerSettings(client, this, config, api(), studio.getApi().async(), () -> {
            Stamp captured = stamp();
            return () -> current(captured);
        }, catalog);
        resources.addNetworkChangeListener(networkChanged);
        studio.configureLiveSessions(scheduler);
        observeLive();
    }

    private RemotelyServerApi api() {
        if (client == null || closed) throw new IllegalStateException("Remotely Client Is Unavailable");
        return client.getApiClient();
    }

    private Stamp stamp() {
        ReStudio.Authority authority = studio.authority();
        return new Stamp(authority == null ? "" : authority.userId(), authority == null ? null : authority.sessionId(), studio.getApi().getBaseUrl());
    }
    private boolean current(Stamp captured) {
        return !closed && authenticated() && captured != null && captured.session() != null && !captured.subject().isBlank() && captured.equals(stamp());
    }

    private void changedAuthority() {
        AndroidSessionNotice observer = notice;
        if (observer != null) observer.authorityChanged();
        execute(() -> {
            if (closed) return;
            Stamp next = stamp();
            if (next.equals(observedAuthority)) return;
            observedAuthority = next;
            inventories.clear();
            inventoryFailures.clear();
            networksFailed = false;
            invalidateInventory();
            files.clear();
            closeTerminals();
            resources.invalidateResources();
            synchronized (this) { terminalAdmissions.clear(); terminalSources.clear(); }
            if (client != null) client.getComposition().serverUiCapabilityProvider().invalidate();
            observeLive();
            List.copyOf(authListeners).forEach(Runnable::run);
        });
    }

    private void invalidateInventory() {
        generation++;
        List.copyOf(reads.values()).forEach(read -> read.result().fail(new Async.Cancellation()));
        reads.clear();
        List.copyOf(instanceListeners).forEach(Runnable::run);
        List.copyOf(networkListeners).forEach(Runnable::run);
        List.copyOf(runtimeListeners).forEach(Runnable::run);
        if (!authenticated()) return;
        Set<Boolean> demanded = new LinkedHashSet<>(inventories.keySet());
        demanded.addAll(inventoryFailures);
        Stamp captured = stamp();
        for (boolean allUsers : demanded) {
            restudioServers(allUsers).whenComplete((servers, failure) -> {
                if (failure == null) execute(() -> {
                    if (current(captured)) List.copyOf(instanceListeners).forEach(Runnable::run);
                });
            });
        }
    }

    private void observeLive() {
        closeSubscription(liveEvents);
        liveEvents = null;
        live = null;
        liveRevision = "";
        if (!authenticated()) return;
        ReactorSessions sessions = studio.reactorSessions();
        if (sessions == null) return;
        LiveSession selected = sessions.account();
        Stamp captured = stamp();
        live = selected;
        liveEvents = selected.subscribe("servers", message -> execute(() -> {
            if (!current(captured) || live != selected) return;
            if (!"event".equals(message.op()) && !"resync".equals(message.op())) return;
            String next = message.payload().has("revision") ? message.payload().get("revision").getAsString() : "";
            if ("event".equals(message.op()) && !next.isBlank() && next.equals(liveRevision)) return;
            liveRevision = next;
            invalidateInventory();
        }));
        selected.start();
    }

    @Override public String updateChannel() { return AndroidReleases.CHANNEL.id(); }
    @Override public ApplicationHost application() { return this; }
    @Override public ServerScreenHost serverScreenHost(RemotelyClient client) { attach(client); return this; }
    @Override public FlowManagerUiAdapter flowManagerUiAdapter() { return flowUi; }
    @Override public ServerManagerMode serverManagerMode() { return ServerManagerMode.REACTOR_ONLY; }
    @Override public CollaborationComposition collaboration() { return client == null ? null : client.collaboration(); }

    @Override public ServerCollaborationSettingsProvider collaborationSettings(Object target) {
        var composition = collaboration();
        if (closed || composition == null) return ServerCollaborationSettingsProvider.unavailable();
        var workspace = target instanceof Server registered ? sshHosts.collaborationWorkspace(registered)
                : target instanceof ServerModels.ClientServerView server ? sshHosts.workspace(server) : null;
        if (workspace == null) return ServerCollaborationSettingsProvider.unavailable("Connect To This SSH Server To Manage Sharing");
        return workspace.collaborationSettings(composition);
    }

    @Override public Object collaborationTarget(Server registered) {
        var composition = collaboration();
        if (closed || composition == null || registered == null || !registered.ownerId().equals(composition.accountSubject().get())) return null;
        var workspace = sshHosts.collaborationWorkspace(registered);
        return workspace == null ? null : workspace.serverView();
    }

    void notice(AndroidSessionNotice observer) { notice = observer; }
    void noticeAccount(Supplier<String> account) { noticeAccount = Objects.requireNonNull(account); }
    Object noticeAuthority() { return stamp(); }
    boolean noticeCurrent(Object authority) { return authority instanceof Stamp captured && current(captured); }
    boolean noticeCollaborationCurrent(String authority) { return authenticated() && !authority.isBlank() && authority.equals(noticeAccount.get()); }
    String noticeSubject() { return stamp().subject(); }

    @Override
    public void setServerActivity(Object target, String selectedView) {
        AndroidSessionNotice observer = notice;
        if (observer != null) observer.activity(target);
    }

    @Override
    public void setStudioActivity(Object target, String title, String subtitle) {
        setServerActivity(target, subtitle);
    }

    @Override
    public void updateServerActivityMetrics(Object target, int players, int maxPlayers, int cpuPercent, int memoryUsedMb, int memoryMaxMb) {
        updateServerActivityMetrics(target, players, maxPlayers, 0, cpuPercent, memoryUsedMb, memoryMaxMb);
    }

    @Override
    public void updateServerActivityMetrics(Object target, int players, int maxPlayers, long uptimeMs, int cpuPercent, int memoryUsedMb, int memoryMaxMb) {
        AndroidSessionNotice observer = notice;
        if (observer != null) observer.metrics(target, new ServerMetrics(uptimeMs, cpuPercent, memoryUsedMb * 1024L * 1024L,
                memoryMaxMb * 1024L * 1024L, players, maxPlayers));
    }
    @Override public boolean supportsDesktopIntegrations() { return false; }
    @Override public boolean shouldCloseRootScreen() { return false; }
    @Override public boolean authenticated() { return !closed && studio.isAuthenticated() && studio.authority() != null; }
    @Override public void setScreen(Screen screen) {
        if (screen != null) screen.enableNavigation();
        Screen current = getCurrentScreen();
        if (current != null && current.isNavigationEnabled()) view.manager().navigate(current, screen);
        else view.manager().setScreen(screen);
    }
    @Override public Screen getCurrentScreen() { return view.manager().getCurrentScreen(); }
    @Override public void ensureTextRenderer() { TextRenderer.setTextRendererAdapter(view.textRenderer()); RemotelyClient.tr = view.textRenderer(); }
    @Override public MinecraftGameAssets getGameAssets() { return view.gameAssets(); }
    @Override public Object getFontIdentifier(String namespace, String path) { return Identifier.of(namespace, path); }
    @Override public String getGameVersion() { return null; }
    @Override public String getGameUserName() { return null; }
    @Override public String getGameUUID() { return null; }
    @Override public void setClipboard(String text) { view.clipboardHandler().setClipboard(text); }
    @Override public HttpTransport weatherTransport() { return http; }

    @Override
    public void execute(Runnable task) {
        if (closed || task == null) return;
        view.execute(() -> { if (!closed) task.run(); });
    }

    @Override
    public void notify(String title, String message, ReSyncNotificationLevel level) {
        notify(title, message, level, null);
    }

    @Override
    public void notify(String title, String message, ReSyncNotificationLevel level, Throwable failure) {
        execute(() -> new Notification.Builder().message(title).description(message).type(switch (level) {
            case WARN -> Notification.Type.WARN;
            case ERROR -> Notification.Type.ERROR;
            case SUCCESS -> Notification.Type.SUCCESS;
            default -> Notification.Type.INFO;
        }).cause(failure).build());
    }

    @Override
    public void openParentScreen(Screen current, Object parent) {
        if (parent instanceof Screen screen) view.manager().goBack(current, screen);
        else if (client != null) client.openServerManager(null);
    }

    @Override public void signIn(Screen current) { setScreen(new ReStudioLoginScreen(current, () -> setScreen(current))); }
    @Override public void signOut(Screen current) { studio.logout(); }
    @Override public void openInbox(Screen current) { setScreen(new InboxScreen(current)); }
    @Override public void openReports(Screen current) { setScreen(new FeedbackBrowserScreen(current, "remotely")); }
    @Override public void openResources(Screen current) { setScreen(new ResourcePoolScreen(current, client)); }
    @Override public void openReactorPlans(Screen current) { view.hostActions().openBrowser("https://restudiomc.net/hosting"); }

    @Override
    public AccountIdentity accountIdentity() {
        return new AccountIdentity(authenticated(), studio.getUserId(), studio.getDisplayName(), "steve.png");
    }

    @Override public Async<Identifier> accountAvatar() { return JvmAsyncBridge.fromFuture(studio.loadAvatarId()); }
    @Override public Identifier registerRemoteImage(String source) { return view.imageAssets().registerRemoteImage(source); }
    AndroidImages noticeImages() { return (AndroidImages) view.imageAssets(); }
    @Override public void releaseRemoteImage(Identifier image) { view.imageAssets().releaseImage(image); }
    @Override public ResourcePoolClient resourcePools() { return api().resourcePools(); }
    @Override public NewTerminalTargetProvider newTerminalTargetProvider() { return terminalTargets; }

    @Override
    public Async<List<PlanView>> reactorPlans() {
        return api().getPlans().thenApply(plans -> plans.stream().map(plan -> new PlanView(plan.id, plan.name,
                plan.memoryMb, plan.diskMb, plan.cpuPercent, plan.priceCents)).toList());
    }

    @Override public Async<List<ServerModels.ClientServerView>> restudioServers() { return restudioServers(false); }

    @Override
    public Async<List<ServerModels.ClientServerView>> restudioServers(boolean allUsers) {
        CompletableFuture<Boolean> ready = studio.whenSessionReady();
        if (!ready.isDone()) return afterRestore(ready, () -> restudioServers(allUsers));
        if (!authenticated()) return Async.completed(List.of());
        Stamp captured = stamp();
        Inventory resident = inventories.get(allUsers);
        if (resident != null && resident.generation() == generation && captured.equals(resident.stamp())) return Async.completed(resident.value().servers());
        Read pending = reads.get(allUsers);
        if (pending != null && pending.generation() == generation && captured.equals(pending.stamp())) return pending.result();
        Async<List<ServerModels.ClientServerView>> result = Async.pending();
        Read read = new Read(captured, generation, result);
        reads.put(allUsers, read);
        JvmAsyncBridge.fromFuture(studio.getApi().getServers(allUsers)).whenComplete((servers, failure) -> execute(() -> {
            if (!current(captured) || read.generation() != generation || reads.get(allUsers) != read) {
                result.fail(new Async.Cancellation());
                return;
            }
            reads.remove(allUsers);
            if (failure != null) { inventoryFailures.add(allUsers); result.fail(failure); return; }
            inventoryFailures.remove(allUsers);
            List<ServerModels.ClientServerView> values = servers == null ? List.of() : List.copyOf(servers);
            inventories.put(allUsers, new Inventory(captured, generation, new RestudioInventory(++revision, allUsers, values)));
            if (!allUsers) retainTerminalSources(values);
            result.complete(values);
        }));
        return result;
    }

    private void retainTerminalSources(List<ServerModels.ClientServerView> servers) {
        resources.retainResources(servers);
        Map<String, TerminalSource> selected = new HashMap<>();
        Set<String> ambiguous = new LinkedHashSet<>();
        for (ServerModels.ClientServerView server : servers) {
            if (server == null) continue;
            String id = identity(server).id();
            if (id.isBlank()) continue;
            TerminalSource source = TerminalSource.selected(server);
            TerminalSource previous = selected.putIfAbsent(id, source);
            if (previous != null && !previous.equals(source)) ambiguous.add(id);
        }
        ambiguous.forEach(selected::remove);
        boolean changed = false;
        synchronized (this) {
            for (Map.Entry<String, TerminalSource> entry : selected.entrySet()) {
                TerminalOwner previous = terminalSources.get(entry.getKey());
                if (previous != null && previous.source().equals(entry.getValue())) continue;
                terminalSources.put(entry.getKey(), new TerminalOwner(entry.getValue(), ++terminalAssociation));
                terminalAdmissions.remove(List.of("reactor", entry.getKey()));
                files.remove(entry.getKey());
                changed = true;
            }
            for (String id : List.copyOf(terminalSources.keySet())) {
                if (selected.containsKey(id)) continue;
                terminalSources.remove(id);
                terminalAdmissions.remove(List.of("reactor", id));
                files.remove(id);
                changed = true;
            }
        }
        if (changed) client.getComposition().serverUiCapabilityProvider().invalidate();
    }

    private synchronized TerminalOwner terminalSource(ServerModels.ClientServerView server) {
        TerminalOwner source = terminalSources.get(identity(server).id());
        return source != null && source.source().equals(TerminalSource.selected(server)) ? source : null;
    }

    private synchronized boolean currentTerminalSource(String id, TerminalOwner expected) {
        return !closed && expected != null && expected.equals(terminalSources.get(id));
    }

    @Override public RestudioInventory restudioInventory() { return restudioInventory(false); }
    @Override public RestudioInventory restudioInventory(boolean allUsers) {
        Inventory value = inventories.get(allUsers);
        return value != null && current(value.stamp()) ? value.value() : null;
    }
    @Override public void reloadInstances() { invalidateInventory(); }
    @Override public Async<NetworkView> networkForServer(Object target) {
        return AndroidSshHosts.server(serverView(target)) ? Async.completed(null) : ServerScreenHost.super.networkForServer(target);
    }

    @Override public Async<List<NetworkView>> networks() {
        CompletableFuture<Boolean> ready = studio.whenSessionReady();
        if (!ready.isDone()) return afterRestore(ready, this::networks);
        if (!authenticated()) return Async.completed(List.of());
        Stamp captured = stamp();
        return api().hostedNetworkViews().whenComplete((networks, failure) -> {
            if (current(captured)) networksFailed = failure != null && !(failure instanceof Async.Cancellation);
        });
    }

    private <T> Async<T> afterRestore(CompletableFuture<Boolean> ready, Supplier<Async<T>> request) {
        UUID session = studio.getSessionId();
        String endpoint = studio.getApi().getBaseUrl();
        Async<T> result = Async.pending();
        ready.whenComplete((restored, failure) -> execute(() -> {
            if (closed || ready != studio.whenSessionReady() || session != null && !session.equals(studio.getSessionId())
                    || !endpoint.equals(studio.getApi().getBaseUrl())) {
                result.fail(new Async.Cancellation());
                return;
            }
            if (failure != null) {
                result.fail(failure);
                return;
            }
            try {
                request.get().whenComplete((value, problem) -> {
                    if (problem != null) result.fail(problem);
                    else result.complete(value);
                });
            } catch (Throwable problem) {
                result.fail(problem);
            }
        }));
        return result;
    }

    @Override public void addAuthStateListener(Runnable listener) { authListeners.add(listener); }
    @Override public void removeAuthStateListener(Runnable listener) { authListeners.remove(listener); }
    @Override public void addInstanceChangeListener(Runnable listener) { instanceListeners.add(listener); }
    @Override public void removeInstanceChangeListener(Runnable listener) { instanceListeners.remove(listener); }
    @Override public void addNetworkChangeListener(Runnable listener) { networkListeners.add(listener); }
    @Override public void removeNetworkChangeListener(Runnable listener) { networkListeners.remove(listener); }
    @Override public void addRuntimeChangeListener(Runnable listener) { runtimeListeners.add(listener); }
    @Override public void removeRuntimeChangeListener(Runnable listener) { runtimeListeners.remove(listener); }
    @Override public List<RemotelyRecentItem> recentRestudioItems() { return config.getRecentRestudioItems(); }
    @Override public void recordRecentRestudioItem(RemotelyRecentItem item) { config.recordRecentRestudioItem(item); }
    @Override public void removeRecentRestudioItem(RemotelyRecentItem item) { config.setRecentRestudioItems(config.getRecentRestudioItems().stream().filter(value -> !value.key().equals(item.key())).toList()); }

    @Override
    public ServerUiCapabilityProvider capabilities(ServerModels.ClientServerView server) {
        if (AndroidSshHosts.server(server)) {
            var workspace = sshHosts.workspace(server);
            return workspace == null ? ServerUiCapabilityProvider.unavailable() : workspace;
        }
        CollaborationGuestTarget guest = collaborationGuest(server);
        return guest != null ? guest.capabilities() : client.getComposition().serverUiCapabilityProvider();
    }

    @Override
    public ResourceContainerProvider resourceSearchProvider(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.controllerAvailable() ? guest.resources(resources.resourceMarketplace()).provider() : null;
        if (CollaborationComposition.isGuest(target)) return null;
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) return null;
        if (AndroidSshHosts.server(server)) {
            ContentResourceUi ui = sshResources(server);
            return ui == null ? null : ui.provider();
        }
        return resources.resourceProvider(server);
    }

    @Override public ResourceMarketplaceProvider resourceSearchMarketplace(Object target) { return resources.resourceMarketplace(); }

    @Override
    public ResourceBrowserContext resourceSearchContext(Object target, ResourceMarketplaceProvider marketplace) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.controllerAvailable() ? guest.resources(resources.resourceMarketplace()) : null;
        if (CollaborationComposition.isGuest(target)) return null;
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) return null;
        return AndroidSshHosts.server(server) ? sshResources(server) : resources.resourceContext(server);
    }

    @Override public ContentResourceUi sshResources(ServerModels.ClientServerView server) {
        var target = sshHosts.workspace(server);
        return target == null ? null : target.resources(resources.resourceMarketplace(), config);
    }

    @Override public AsyncServerScheduleFeature sshSchedules(ServerModels.ClientServerView server) {
        var target = sshHosts.workspace(server);
        return target == null ? null : target.schedules();
    }

    @Override public BackupSettingsProvider sshBackups(ServerModels.ClientServerView server, RemoteServerConfigurationTarget draft) {
        var workspace = sshHosts.workspace(server);
        return workspace == null ? ServerScreenHost.super.sshBackups(server, draft) : workspace.backups(draft);
    }

    @Override
    public ResourceContainerAdapter createResourceContainer(ReScreen owner, Object target, ServerModels.ClientServerView server,
                                                            int x, int y, int width, int height) {
        ResourceContainerProvider provider = resourceSearchProvider(server);
        return provider == null ? null : new CanonicalResourceContainerAdapter(new ResourceContainer(owner, provider, x, y, width, height, InstanceResourceWidget::new, true));
    }

    @Override
    public void openTerminal(Object parent, Object instance, RemotelyClient client) {
        attach(client);
        if (ServerDetailsScreen.reuse(parent, client, instance, false)) return;
        setScreen(new ServerDetailsScreen(parent, client, instance));
    }

    @Override public void openGlobalTerminal(Screen current) { client.openMultiTerminal(current); }

    @Override
    public boolean mergeServerScreen(Screen current, ServerModels.ClientServerView server, boolean development) {
        if (server == null) return false;
        if (ServerDetailsScreen.reuse(current, client, server, development)) return true;
        setScreen(new ServerDetailsScreen(current, client, server, development));
        return true;
    }

    @Override
    public Async<TerminalObservation.Admission> terminalAdmission(Object target) {
        try {
            if (target instanceof NewTerminalTargetProvider.Shell shell) {
                if (closed) return Async.failed(new Async.Cancellation());
                return sshHosts.connect(shell.hostId()).thenApply(connection -> {
                    BooleanSupplier current = () -> !closed && connection.current(shell.hostId());
                    TerminalPartition partition = TerminalPartition.selected("ssh-shell", List.of(shell.hostId(), connection.terminalIdentity()));
                    return admitTerminal(List.of("ssh-shell", shell.hostId(), shell.id()), partition, current, current, null);
                });
            }
            Stamp captured = stamp();
            if (!current(captured)) return Async.failed(new SecurityException("Sign In To Open The Terminal"));
            ServerModels.ClientServerView server = serverView(target);
            if (AndroidSshHosts.server(server)) return sshTerminalAdmission(server, captured);
            CollaborationGuestTarget guest = collaborationGuest(target);
            if (guest != null) {
                try {
                    Grant grant = guest.admittedGrant();
                    TerminalPartition partition = TerminalPartition.guest(grant);
                    var matcher = partition.matcher();
                    BooleanSupplier selected = () -> current(captured) && collaborationGuest(target) == guest && guest.active()
                            && matcher.test(guest.admittedGrant());
                    return Async.completed(admitTerminal(List.of("guest", guest.sessionId(), guest.id()), partition, selected, selected, guest.capabilities()));
                } catch (RuntimeException failure) {
                    if (current(captured) && !guest.active()) return Async.completed(TerminalObservation.Admission.unavailable("Shared Terminal Is Unavailable"));
                    throw failure;
                }
            }
            if (CollaborationComposition.isGuest(target)) return Async.completed(TerminalObservation.Admission.unavailable("Shared Terminal Is Unavailable"));
            if (server == null || identity(server).id().isBlank()) return Async.failed(new IllegalStateException("The Server Target Is Unavailable"));
            return restudioServers().thenCompose(servers -> {
                TerminalOwner source = terminalSource(server);
                if (source == null) return Async.failed(new SecurityException("The Selected Server Changed"));
                long admittedGeneration = generation;
                ServerUiCapabilityProvider provider = capabilities(server);
                String id = identity(server).id();
                ServerUiCapabilityProvider.ObservationKey key = provider.observationKey(server);
                Async<?> ready = provider.admittedObservation(server).isPresent() ? Async.completed(null) : provider.refresh(server);
                return ready.thenApply(ignored -> {
                    if (!current(captured) || admittedGeneration != generation || !currentTerminalSource(id, source)
                            || !key.equals(provider.observationKey(server))) throw new SecurityException("The Selected Server Changed");
                    ServerUiCapabilityProvider.Observation admitted = provider.admittedObservation(server)
                            .orElseThrow(() -> new SecurityException("The Server Capability Inventory Is Unavailable"));
                    if (!id.equals(admitted.target()) || !admitted.inventory().action("console.terminal").supported()) {
                        throw new SecurityException("Terminal Attach Is Unavailable For This Server");
                    }
                    String transport = Objects.toString(admitted.inventory().action("console.terminal").transport(), "");
                    List<String> partitionSource = new ArrayList<>(key.namespace());
                    partitionSource.add(id);
                    partitionSource.add(source.source().uuid());
                    partitionSource.add(source.source().backend());
                    partitionSource.add(Long.toString(source.association()));
                    partitionSource.add(transport);
                    TerminalPartition partition = TerminalPartition.selected("android", partitionSource);
                    BooleanSupplier selected = () -> current(captured) && currentTerminalSource(id, source) && key.equals(provider.observationKey(server));
                    BooleanSupplier available = () -> selected.getAsBoolean() && provider.admittedObservation(server).filter(value -> id.equals(value.target())
                            && value.inventory().action("console.terminal").supported()
                            && transport.equals(Objects.toString(value.inventory().action("console.terminal").transport(), ""))).isPresent();
                    return admitTerminal(List.of("reactor", id), partition, selected, available, provider);
                });
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<TerminalObservation.Admission> sshTerminalAdmission(ServerModels.ClientServerView server, Stamp captured) {
        AndroidSshHosts.Workspace workspace = sshHosts.workspace(server);
        if (workspace == null) return Async.completed(TerminalObservation.Admission.unavailable("The Controller Server Is Unavailable"));
        return workspace.refresh(server).thenApply(inventory -> {
            if (!current(captured) || !workspace.current()) throw new Async.Cancellation();
            if (!inventory.action("console.terminal").supported()) {
                return TerminalObservation.Admission.unavailable("The Controller Does Not Offer A Console Stream");
            }
            TerminalPartition partition = SshHostConsole.partition(captured.session().toString(), server.identifier, workspace.binding());
            BooleanSupplier selected = () -> current(captured) && sshHosts.workspace(server) != null;
            BooleanSupplier available = () -> {
                AndroidSshHosts.Workspace active = sshHosts.workspace(server);
                return current(captured) && active != null && active.availability(server, "console.terminal").available();
            };
            return admitTerminal(List.of("direct-controller", server.identifier), partition, selected, available, workspace);
        });
    }

    private synchronized TerminalObservation.Admission admitTerminal(List<String> key, TerminalPartition partition, BooleanSupplier selection,
                                                                     BooleanSupplier available, ServerUiCapabilityProvider provider) {
        if (!available.getAsBoolean()) throw new SecurityException("The Terminal Target Changed");
        TerminalObservation.Admission previous = terminalAdmissions.get(key);
        boolean same = previous != null && previous.selected() && previous.stamp().securityPartition().equals(partition);
        if (same && previous.available()) return previous;
        TargetStamp stamp = same ? previous.stamp() : new TargetStamp(partition, key.toString(), Long.toString(++terminalAssociation));
        BooleanSupplier selected = () -> {
            synchronized (AndroidHost.this) {
                TerminalObservation.Admission value = terminalAdmissions.get(key);
                return value != null && stamp.equals(value.stamp()) && selection.getAsBoolean();
            }
        };
        Function<Runnable, AutoCloseable> observe = changed -> {
            Runnable observed = () -> execute(changed);
            if (provider != null) provider.addCapabilityListener(observed);
            addAuthStateListener(observed);
            addInstanceChangeListener(observed);
            addRuntimeChangeListener(observed);
            return () -> {
                if (provider != null) provider.removeCapabilityListener(observed);
                removeAuthStateListener(observed);
                removeInstanceChangeListener(observed);
                removeRuntimeChangeListener(observed);
            };
        };
        TerminalObservation.Admission admitted = new TerminalObservation.Admission(stamp, selected,
                () -> selected.getAsBoolean() && available.getAsBoolean(), observe, "");
        terminalAdmissions.put(List.copyOf(key), admitted);
        return admitted;
    }

    @Override
    public String collaborationServiceId(Object target) {
        if (closed || !authenticated() || CollaborationComposition.isGuest(target)) return "";
        ServerModels.ClientServerView server = serverView(target);
        if (server == null || !"RESTUDIO".equals(TerminalSource.selected(server).backend())) return "";
        return Objects.toString(server.uuid, "");
    }

    @Override
    public CollaborationService collaborationService(Object target) {
        String id = collaborationServiceId(target);
        if (id.isBlank()) return null;
        ReactorSessions sessions = studio.reactorSessions();
        if (sessions == null) return null;
        try { return sessions.collaboration(identity(target).id(), id); }
        catch (IllegalStateException unavailable) { return null; }
    }

    @Override
    public TerminalSessionProvider terminalProvider(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (CollaborationComposition.isGuest(server)) return ServerScreenHost.super.terminalProvider(api, server);
        Stamp captured = stamp();
        if (AndroidSshHosts.server(server)) return size -> {
            AndroidSshHosts.Workspace workspace = sshHosts.workspace(server);
            if (workspace == null || !current(captured)) throw new IllegalStateException("The Selected SSH Server Changed");
            return workspace.terminal(() -> current(captured)).open(size);
        };
        String serverId = identity(server).id();
        TerminalOwner source = terminalSource(server);
        return size -> {
            if (!current(captured) || !currentTerminalSource(serverId, source)) throw new IllegalStateException("The Selected Server Changed");
            ReactorSessions sessions = studio.reactorSessions();
            if (sessions == null) throw new IllegalStateException("Reactor Connection Is Unavailable");
            ReactorTerminal terminal = new ReactorTerminal(sessions.server(serverId), () -> current(captured) && currentTerminalSource(serverId, source), serverId,
                    value -> { synchronized (terminals) { terminals.remove(value); } });
            synchronized (terminals) { terminals.add(terminal); }
            return terminal.open(size);
        };
    }

    @Override
    public TerminalSessionProvider shellTerminalProvider(NewTerminalTargetProvider.Shell shell) {
        AndroidSshHosts.Connected connection = sshHosts.shellConnection(shell.hostId());
        if (connection == null) throw new IllegalStateException("The SSH Host Is Disconnected");
        return size -> connection.openShell(shell.hostId(), size);
    }

    @Override
    public void configureTerminalInput(RemotelyServerApi api, ServerModels.ClientServerView server, TerminalWidget terminal) {
        if (!(terminal instanceof ServerTerminal serverTerminal)) return;
        Stamp captured = stamp();
        boolean ssh = AndroidSshHosts.server(server);
        if (ssh && !capabilities(server).availability(server, "console.command").available()) {
            terminal.disableFakeInput();
            return;
        }
        terminal.enableFakeInput("> ", command -> {
            if (!current(captured) || !serverTerminal.current()) return;
            if (ssh && !capabilities(server).availability(server, "console.command").available()) return;
            sendServerCommand(api, server, command).whenComplete((ignored, failure) -> {
                if (failure != null && current(captured)) notify("Command Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure);
            });
        });
    }

    @Override
    public StorageFiles storageFiles(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return new StorageFiles(guest.files(), guest.files().initialPath());
        ServerModels.ClientServerView server = serverView(target);
        return server == null ? ServerScreenHost.super.storageFiles(target) : new StorageFiles(files(server), RemotePath.root());
    }

    @Override
    public Object fileSourceOwner(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest;
        ServerModels.ClientServerView server = serverView(target);
        Stamp captured = stamp();
        return server != null && current(captured) && captured.equals(observedAuthority) ? terminalSource(server) : null;
    }

    private RemoteFileSystemProvider files(ServerModels.ClientServerView server) {
        if (AndroidSshHosts.server(server)) {
            var workspace = sshHosts.workspace(server);
            return workspace == null ? unavailableFiles : workspace.files();
        }
        String id = identity(server).id();
        Stamp captured = stamp();
        TerminalOwner source = terminalSource(server);
        if (!current(captured) || !captured.equals(observedAuthority) || source == null) return unavailableFiles;
        return files.computeIfAbsent(id, ignored -> new ApiFiles(api(), studio.getApi().async(), capabilities(server), server,
                () -> current(captured) && currentTerminalSource(id, source) && source.source().equals(TerminalSource.selected(server)), view.hostActions()));
    }

    @Override
    public void openRemoteFiles(Object parent, Object target) {
        Screen screen = parent instanceof Screen value ? value : getCurrentScreen();
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) { collaboration().openFiles(screen, guest.view(), this); return; }
        ServerModels.ClientServerView server = serverView(target);
        if (server == null) { unavailable(Action.FILE_EXPLORER); return; }
        Stamp captured = stamp();
        capabilities(server).refresh(server).whenComplete((inventory, failure) -> execute(() -> {
            if (!current(captured)) return;
            if (failure != null) { notify("Files Unavailable", NotificationDetails.describe(failure), ReSyncNotificationLevel.WARN, failure); return; }
            ServerUiCapabilityProvider.Availability available = capabilities(server).availability(server, "files.list");
            if (!available.available()) { notify("Files Unavailable", available.reason(), ReSyncNotificationLevel.WARN, failure); return; }
            setScreen(new FileExplorerScreen(screen, server, RemotePath.root(), RemotePath.root(), false, files(server)));
        }));
    }

    @Override
    public void openGlobalFileExplorer(Screen current) {
        if (!(current instanceof ReScreen screen)) { unavailable(Action.FILE_EXPLORER); return; }
        Stamp captured = stamp();
        restudioServers().whenComplete((servers, failure) -> execute(() -> {
            if (!current(captured)) return;
            if (failure != null) { notify("Files Unavailable", NotificationDetails.describe(failure), ReSyncNotificationLevel.WARN, failure); return; }
            if (fileSelector != null) fileSelector.hide();
            ItemSelectorWidget[] selected = new ItemSelectorWidget[1];
            ItemSelectorWidget.Builder selector = new ItemSelectorWidget.Builder(screen)
                    .size(Math.max(100, Math.min(280, view.manager().getScaledWidth() - 20)), 220)
                    .searchPlaceholder("Search Servers").emptyMessage("No Servers")
                    .onClose(() -> {
                        ItemSelectorWidget widget = selected[0];
                        screen.remove(widget);
                        if (fileSelector == widget) fileSelector = null;
                    }).beginBatch();
            for (ServerModels.ClientServerView server : servers) selector.addItem(server.name, "server.png", "Open Server Files",
                    server.name + " " + identity(server).id(), () -> openRemoteFiles(current, server));
            selector.endBatch();
            ItemSelectorWidget widget = selector.build();
            selected[0] = widget;
            fileSelector = widget;
            screen.addDrawableChild(widget);
            widget.show(10, 40);
        }));
    }

    @Override public void openFileExplorer(Object parent, Object path, RemotelyClient client) { openRemoteFiles(parent, path); }
    @Override public void openInstanceFiles(Object parent, Object instance, RemotelyClient client) { openRemoteFiles(parent, instance); }
    @Override public void openServerTwin(Object parent, Object instance, RemotelyClient client) { openTerminal(parent, instance, client); }

    @Override
    public void openReSyncStudio(Object parent, Object instance, Object serverView, RemotelyClient client) {
        FlowManager flows = client.getFlowManager();
        ServerModels.ClientServerView server = serverView instanceof ServerModels.ClientServerView value ? value : serverView(instance);
        if (flows == null || server == null) { unavailable(Action.RESYNC_STUDIO); return; }
        if (AndroidSshHosts.server(server)) {
            var workspace = sshHosts.workspace(server);
            if (workspace == null) { unavailable(Action.RESYNC_STUDIO); return; }
            BooleanSupplier active = () -> !(parent instanceof Screen owner) || ScreenManager.getInstance().isScreenActive(owner);
            workspace.reSync(flows, sockets).studio(active).whenComplete((ignored, failure) -> execute(() -> {
                if (active.getAsBoolean() && failure != null && !(failure instanceof Async.Cancellation)) {
                    notify("ReSync Connection Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure);
                }
            }));
            return;
        }
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) {
            CollaborationReSyncTransport.open(guest, flows, scheduler)
                    .exceptionally(failure -> { notify("ReSync Connection Failed", NotificationDetails.describe(failure), ReSyncNotificationLevel.ERROR, failure); return null; });
            return;
        }
        flows.openReSyncStudio(identity(server).id(), server, server.loader == null ? "" : server.loader, server.name);
    }

    @Override public void openReSyncStudio(Screen current, ServerModels.ClientServerView server) { openReSyncStudio(current, server, server, client); }

    @Override public ServerLiveSettingsProvider controllerLiveSettings(ServerModels.ClientServerView server) {
        var workspace = sshHosts.workspace(server);
        FlowManager flows = client == null ? null : client.getFlowManager();
        return workspace != null && flows != null ? workspace.reSync(flows, sockets).settings()
                : new UnavailableServerLiveSettingsProvider("Connect To The SSH Host To Use ReSync");
    }

    @Override public void openSettings(Screen current) { openSettings(current, null, null); }
    @Override public void openSettings(Screen current, String tab) { openSettings(current, tab, null); }
    @Override
    public void openSettings(Screen current, String tab, String setting) {
        if (!(current instanceof ReScreen parent) || !(config instanceof AndroidConfig settings)) throw new IllegalStateException("Settings Are Unavailable");
        setScreen(AndroidSettings.create(parent, settings, view, tab).focusSetting(setting));
    }

    @Override public void openServerConfiguration(Screen current, Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) { CollaborationSettings.open(current, client, this, guest); return; }
        openServerConfiguration(current, serverView(target), null, null, null);
    }
    @Override public void openServerConfiguration(Screen current, ServerModels.ClientServerView server) { openServerConfiguration(current, (Object) server); }
    @Override public void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String tab, String disk) {
        openServerConfiguration(current, server, tab, disk, null);
    }
    @Override
    public void openServerConfiguration(Screen current, ServerModels.ClientServerView server, String tab, String disk, String setting) {
        CollaborationGuestTarget guest = collaborationGuest(server);
        if (guest != null) { CollaborationSettings.open(current, client, this, guest, tab, setting); return; }
        if (server == null || CollaborationComposition.isGuest(server)) { unavailable(Action.SERVER_CONFIGURATION); return; }
        Stamp captured = stamp();
        ServerUiCapabilityProvider provider = capabilities(server);
        provider.refresh(server).whenComplete((inventory, failure) -> execute(() -> {
            if (!current(captured)) return;
            ServerUiCapabilityProvider.Availability access = provider.availability(server, "settings.read");
            if (failure != null || !access.available()) {
                notify("Server Settings Unavailable", failure == null ? access.reason() : NotificationDetails.describe(failure), ReSyncNotificationLevel.WARN, failure);
                return;
            }
            if (AndroidSshHosts.server(server)) {
                var workspace = sshHosts.workspace(server);
                if (workspace == null) return;
                var files = workspace.files();
                CollaborationSettings.openController(current, client, this, server, files, files.documents(),
                        workspace::settingsRequest, () -> current(captured) && workspace.selected(), tab, setting);
                return;
            }
            setScreen(new ServerConfigurationScreen(current, server, null, client, tab, disk).focusSetting(setting));
        }));
    }

    @Override public ServerSettingsFeature.Access configurationAccess(Object target) {
        CollaborationGuestTarget guest = collaborationGuest(target);
        if (guest != null) return guest.configurationAccess();
        ServerModels.ClientServerView server = target instanceof RemoteServerConfigurationTarget remote ? remote.view() : serverView(target);
        return server != null && capabilities(server).availability(server, "settings.read").available() ? ServerSettingsFeature.Access.FILES : ServerSettingsFeature.Access.NONE;
    }
    @Override public ServerConfigurationTarget configurationTarget(Object target) {
        return serverSettings.target(target);
    }
    @Override public ServerConfigurationTarget createConfigurationTarget() { return serverSettings.create(); }
    @Override public void configureTargetDefaults(ServerConfigurationTarget target) { target.property("server-port", "25565"); }
    @Override public void configureRemoteTarget(ServerConfigurationTarget target, HostView host, ServerConfigurationTarget source) {
        if (sshHost(host)) target.backend(AndroidSshHosts.SERVER_TYPE, Map.of());
    }
    @Override public ServerConfigurationTarget copyConfigurationTarget(Object target, String name) { return serverSettings.copy(target, name); }
    @Override public ConfigurationState createConfigurationState(Object original, Object remote, Object preset, boolean creation, String plan) {
        return serverSettings.state(original, remote, preset, creation, plan);
    }
    @Override public ConfigurationValues configurationValues(Object target) { return serverSettings.values(target); }
    @Override public ConfigurationUi createConfigurationUi(Screen owner, ConfigurationState state, ServerSettingsDataController data,
            Map<String, String> variables, List<String> extraFiles, Runnable reload, BooleanSupplier allow) {
        return serverSettings.ui(owner, state, data, variables, extraFiles, reload, allow);
    }
    @Override public void setConfigurationName(Object target, String name) { configurationTarget(target).name(name); }
    @Override public void setConfigurationState(Object target, String state) { configurationTarget(target).state(state); }
    @Override public void setConfigurationProperty(Object target, String key, String value) { configurationTarget(target).property(key, value); }
    @Override public void removeConfigurationProperty(Object target, String key) { configurationTarget(target).removeProperty(key); }
    @Override public void recordConfigurationLog(Object target, String message) { configurationTarget(target).log(message); }
    @Override public Async<Void> loadInstanceProperties(Object target, boolean remote) { return serverSettings.loadProperties(target); }
    @Override public boolean usesInstanceMetadataReloads() { return false; }
    @Override public boolean refreshGeneralAfterProperties() { return false; }
    @Override public Async<List<String>> listInstanceFiles(Object target) { return serverSettings.files(target); }
    @Override public ServerSettingsDataController createServerSettingsController(Object target, ServerSettingsSnapshot snapshot) { return serverSettings.controller(target, snapshot, false); }
    @Override public ServerSettingsDataController createNewServerSettingsController(Object target, ServerSettingsSnapshot snapshot) { return serverSettings.controller(target, snapshot, true); }
    @Override public Async<Void> saveInstanceConfiguration(Object target, ServerSettingsDataController data) { return serverSettings.save(target, null, false, data); }
    @Override public Async<Void> applyInstanceEdit(Object original, Object draft, String name, boolean repair, boolean reinstall,
            Notification notification, ServerSettingsDataController data) { return serverSettings.save(draft, name, reinstall, data); }
    @Override public Async<Void> writeInstanceFile(Object target, String path, String content) { return serverSettings.write(target, path, content); }

    @Override
    public void createServer(Screen current, HostView remoteHost) {
        ActionAvailability access = managerAction(Action.CREATE_SERVER, remoteHost);
        if (!access.available()) {
            notify("Server Creation Unavailable", access.reason(), ReSyncNotificationLevel.WARN);
            return;
        }
        setScreen(new ServerConfigurationScreen(current, null, remoteHost, client));
    }

    @Override
    public Async<Object> createRemoteInstance(Object value, HostView host, Map<String, String> files, Consumer<InstallationProgress> progress) {
        Stamp captured = stamp();
        ActionAvailability access = managerAction(Action.CREATE_SERVER, host);
        if (!access.available()) return Async.failed(new SecurityException(access.reason()));
        if (!(value instanceof RemoteServerConfigurationTarget target) || !AndroidSshHosts.SERVER_TYPE.equals(target.backendType())) {
            return Async.failed(new IllegalStateException("The Selected Controller Is Unavailable"));
        }
        if (!serverSettings.currentDraft(target)) return Async.failed(new Async.Cancellation());
        return sshHosts.create(host.id(), SshHostCreation.CREATE, "server-create", ServerCreationFlow.serverInput(target, files),
                ContentModels.ServerCreation.class, progress == null ? null : receipt -> {
                    if (current(captured)) progress.accept(new InstallationProgress(receipt.detail(), receipt.progress()));
                }).thenApply(created -> {
                    if (!current(captured)) throw new Async.Cancellation();
                    execute(() -> {
                        if (current(captured)) notifyHostInventoryChanged();
                    });
                    return created;
                });
    }

    @Override
    public void openModpackBrowser(Screen current, HostView remoteHost, boolean reStudioContext) {
        Object target = remoteHost != null ? remoteHost : reStudioContext ? "RESTUDIO_MARKER" : null;
        ActionAvailability access = managerAction(Action.MODPACK_SERVER, target);
        if (!access.available()) {
            notify("Modpack Browser Unavailable", access.reason(), ReSyncNotificationLevel.WARN);
            return;
        }
        Stamp captured = stamp();
        ServerCreationFlow.openModpacks(current, remoteHost, client, resources.resourceMarketplace(), resources, config, this::setScreen,
                remoteHost == null ? null : selection -> execute(() -> installSshModpack(current, remoteHost, captured, selection)));
    }

    private void installSshModpack(Screen parent, HostView host, Stamp captured, HostedResources.ModpackSelection selection) {
        if (!current(captured)) return;
        ActionAvailability access = managerAction(Action.MODPACK_SERVER, host);
        if (!access.available()) {
            notify("Modpack Installation Unavailable", access.reason(), ReSyncNotificationLevel.WARN);
            return;
        }
        var input = ServerCreationFlow.packInput(selection);
        setScreen(parent);
        ServerCreationFlow.runDirectSetup(parent, client, "Installing Modpack", selection.name(), () -> current(captured), this::notifyHostInventoryChanged,
                progress -> sshHosts.create(host.id(), SshHostCreation.INSTALL_PACK, "install-pack", input, ContentModels.PackInstall.class, progress));
    }

    private void notifyHostInventoryChanged() { List.copyOf(runtimeListeners).forEach(Runnable::run); }

    @Override public Async<ServerHealth> serverHealth(ServerModels.ClientServerView server) {
        if (!AndroidSshHosts.server(server)) return ServerScreenHost.super.serverHealth(server);
        var workspace = sshHosts.workspace(server);
        return workspace == null ? Async.failed(new Async.Cancellation()) : workspace.health();
    }

    @Override public ServerUiCapabilityProvider.Availability healthRepairAvailability(ServerModels.ClientServerView server, String repair) {
        if (!AndroidSshHosts.server(server)) return ServerScreenHost.super.healthRepairAvailability(server, repair);
        var workspace = sshHosts.workspace(server);
        return authenticated() && workspace != null && workspace.supportsRepair(repair) ? ServerUiCapabilityProvider.Availability.supported()
                : ServerUiCapabilityProvider.Availability.missing("The SSH Controller Does Not Offer This Repair");
    }

    @Override public Async<Void> repairServer(ServerModels.ClientServerView server, String repair) {
        if (!AndroidSshHosts.server(server)) return ServerScreenHost.super.repairServer(server, repair);
        var workspace = sshHosts.workspace(server);
        Stamp captured = stamp();
        return workspace == null || !current(captured) ? Async.failed(new Async.Cancellation()) : workspace.repair(repair, () -> current(captured));
    }

    @Override public Async<ServerModels.ServerStatus> serverStatus(RemotelyServerApi api, ServerModels.ClientServerView server) {
        if (!AndroidSshHosts.server(server)) return ServerScreenHost.super.serverStatus(api, server);
        var workspace = sshHosts.workspace(server);
        return workspace == null ? Async.failed(new Async.Cancellation()) : workspace.status(server);
    }

    @Override public Async<ServerMetrics> metrics(RemotelyServerApi api, Object target) {
        var server = serverView(target);
        if (!AndroidSshHosts.server(server)) return ServerScreenHost.super.metrics(api, target);
        var workspace = sshHosts.workspace(server);
        return workspace == null ? Async.failed(new Async.Cancellation()) : workspace.metrics();
    }

    @Override public Async<Void> setServerPower(RemotelyServerApi api, ServerModels.ClientServerView server, String signal) {
        if (AndroidSshHosts.server(server) || CollaborationComposition.isGuest(server)) return capabilities(server).setPower(server, signal);
        return serverOperation(server, "kill".equalsIgnoreCase(signal) ? "server.kill" : "server.lifecycle", () -> api.setServerPower(identity(server).id(), signal));
    }
    @Override public Async<Void> sendServerCommand(RemotelyServerApi api, ServerModels.ClientServerView server, String command) {
        if (AndroidSshHosts.server(server) || CollaborationComposition.isGuest(server)) return capabilities(server).sendCommand(server, command);
        return serverOperation(server, "console.command", () -> api.sendServerCommand(identity(server).id(), command));
    }

    @Override public Async<Void> serverAction(ServerModels.ClientServerView server, String action) {
        if (AndroidSshHosts.server(server)) return Async.failed(new UnsupportedOperationException("This SSH Server Operation Is Unavailable On Android"));
        if (server == null || identity(server).id().isBlank()) return Async.failed(new IllegalArgumentException("Server Identifier Is Unavailable"));
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        String id = identity(server).id();
        Stamp captured = stamp();
        if ("hide".equals(normalized)) {
            config.hideRestudioServer(id);
            if (server.name != null && !server.name.isBlank()) config.hideRestudioServer(server.name);
            return Async.completed(null);
        }
        Async<Void> result = switch (normalized) {
            case "duplicate" -> serverOperation(server, "server.duplicate", () -> api().duplicateServer(id,
                    server.name == null || server.name.isBlank() ? "Server Copy" : server.name + " Copy", UUID.randomUUID().toString()).thenApply(ignored -> null));
            case "delete" -> serverOperation(server, "server.delete", () -> api().deleteServer(id, server.name));
            case "install-resync", "provision-resync" -> serverOperation(server, "resync.provision", () -> api().provisionReSync(id).thenApply(ignored -> null));
            case "update-resync" -> serverOperation(server, "resync.update", () -> api().updateReSync(id).thenApply(ignored -> null));
            default -> Async.failed(new UnsupportedOperationException("Server Action Is Unavailable"));
        };
        return result.thenApply(ignored -> {
            execute(() -> {
                if (!current(captured)) return;
                if (normalized.contains("resync")) client.getComposition().serverUiCapabilityProvider().invalidate();
                invalidateInventory();
            });
            return null;
        });
    }

    private <T> Async<T> serverOperation(ServerModels.ClientServerView server, String action, Supplier<Async<T>> operation) {
        try {
            Stamp captured = stamp();
            if (!current(captured)) return Async.failed(new SecurityException("Sign In To Manage The Server"));
            return restudioServers().thenCompose(servers -> {
                TerminalOwner source = terminalSource(server);
                if (!current(captured) || source == null) return Async.failed(new SecurityException("The Selected Server Changed"));
                String id = identity(server).id();
                long admittedGeneration = generation;
                ServerUiCapabilityProvider provider = capabilities(server);
                ServerUiCapabilityProvider.ObservationKey key = provider.observationKey(server);
                ServerUiCapabilityProvider.Availability access = provider.availability(server, action);
                Async<?> ready = access.retryable() ? provider.refresh(server) : Async.completed(null);
                return ready.thenCompose(ignored -> {
                    if (!current(captured) || admittedGeneration != generation || !currentTerminalSource(id, source) || !key.equals(provider.observationKey(server))) {
                        return Async.<T>failed(new SecurityException("The Selected Server Changed"));
                    }
                    ServerUiCapabilityProvider.Availability available = provider.availability(server, action);
                    if (!available.available()) return Async.<T>failed(new UnsupportedOperationException(available.reason()));
                    return operation.get();
                }).thenApply(value -> {
                    if (!current(captured) || (!"server.delete".equals(action)
                            && (!currentTerminalSource(id, source) || !key.equals(provider.observationKey(server))))) {
                        throw new SecurityException("The Selected Server Changed");
                    }
                    return value;
                });
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    @Override public ActionAvailability serverActionAvailability(ServerModels.ClientServerView server, Action action) {
        if (CollaborationComposition.isGuest(server)) return ServerScreenHost.super.serverActionAvailability(server, action);
        if (action == Action.WORLD && !AndroidSshHosts.server(server)) return ActionAvailability.disabled("World Map Is Unavailable");
        boolean ssh = AndroidSshHosts.server(server);
        if (!ssh && (!authenticated() || server == null || identity(server).id().isBlank())) return ActionAvailability.disabled("Sign In To Manage The Server");
        String capability = switch (action) {
            case DUPLICATE_SERVER -> "server.duplicate";
            case DELETE_SERVER -> "server.delete";
            case FILE_EXPLORER -> "files.list";
            case SERVER_CONFIGURATION -> "settings.read";
            case WORLD -> ssh ? SshHostWorldMap.READ : null;
            case RESYNC_STUDIO -> ssh ? "files.list" : null;
            case RESYNC_PROVISION -> "resync.provision";
            case RESYNC_UPDATE -> "resync.update";
            default -> null;
        };
        if (capability == null) return ServerScreenHost.super.serverActionAvailability(server, action);
        ServerUiCapabilityProvider.Availability access = capabilities(server).availability(server, capability);
        return access.available() || ssh && access.retryable() ? ActionAvailability.enabled() : ActionAvailability.disabled(access.reason());
    }

    private SshHostWorldMap worldMap(Object target) {
        var server = serverView(target);
        var workspace = AndroidSshHosts.server(server) ? sshHosts.workspace(server) : null;
        return workspace == null ? null : workspace.worldMap();
    }

    @Override public void openWorld(Screen parent, ServerModels.ClientServerView server) {
        if (openCollaborationWorld(parent, server)) return;
        FlowManager flows = client == null ? null : client.getFlowManager();
        if (flows == null || !AndroidSshHosts.server(server)) {
            unavailable(Action.WORLD);
            return;
        }
        var workspace = sshHosts.workspace(server);
        if (workspace == null) {
            unavailable(Action.WORLD);
            return;
        }
        workspace.refresh(server).whenComplete((unused, failure) -> execute(() -> {
            if (closed || parent != null && !ScreenManager.getInstance().isScreenActive(parent) || sshHosts.workspace(server) != workspace) return;
            if (failure instanceof Async.Cancellation) return;
            var available = workspace.availability(server, SshHostWorldMap.READ);
            if (failure != null || !available.available()) {
                String detail = failure == null ? available.reason() : NotificationDetails.describe(failure);
                notify("World Map Unavailable", detail, ReSyncNotificationLevel.WARN, failure);
                return;
            }
            flowUi.openWorldMap(flows, this, server.identifier, server, "world", parent);
        }));
    }

    @Override public String authenticationSession() { return authenticated() ? stamp().toString() : ""; }
    private ReStudioNetworkOverviewProvider hostedNetworkProvider() {
        return new ReStudioNetworkOverviewProvider(resources, client, this::openNetworkServer);
    }
    @Override public NetworkOverviewProvider networkOverviewProvider() { return hostedNetworkProvider(); }
    @Override public HostedNetworkPendingStore hostedNetworkPendingStore() { return pendingNetworks; }
    @Override public String hostedNetworkAccount() {
        return authenticated() ? "true:" + studio.getEnvironment().name() + ":" + studio.getUserId() : "";
    }
    @Override public HostedNetworkPendingStore.Pending pendingHostedNetwork() {
        String account = hostedNetworkAccount();
        return account.isBlank() ? null : pendingNetworks.current(account);
    }
    @Override public Async<String> createHostedNetwork(NetworkCreationPlan plan) { return createHostedNetwork(plan, null); }
    @Override public Async<String> createHostedNetwork(NetworkCreationPlan plan, Consumer<NetworkOperationStatus> progress) {
        try {
            String account = hostedNetworkAccount();
            if (account.isBlank()) return Async.failed(new SecurityException("Sign In To Create A Reactor Network"));
            return runNetwork(pendingNetworks.admit(account, plan.hostedCommand()), account, progress);
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }
    @Override public Async<String> resumeHostedNetwork() { return resumeHostedNetwork(null); }
    @Override public Async<String> resumeHostedNetwork(Consumer<NetworkOperationStatus> progress) {
        try {
            String account = hostedNetworkAccount();
            HostedNetworkPendingStore.Pending pending = pendingHostedNetwork();
            return pending == null ? Async.failed(new IllegalStateException("No Pending Network Request")) : runNetwork(pending, account, progress);
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }
    @Override public void discardHostedNetwork(String requestId, String networkId) { pendingNetworks.discard(hostedNetworkAccount(), requestId, networkId); }
    @Override public void acknowledgeHostedNetwork(String requestId, String networkId) { pendingNetworks.acknowledgeTerminal(hostedNetworkAccount(), requestId, networkId); }

    private Async<String> runNetwork(HostedNetworkPendingStore.Pending pending, String account, Consumer<NetworkOperationStatus> progress) {
        Stamp captured = stamp();
        return resources.executeHostedNetwork(pendingNetworks, pending, account, scheduler,
                () -> current(captured) && account.equals(hostedNetworkAccount()), progress).thenApply(status -> hostedNetworkViewId(status.networkId()));
    }

    private void openNetworkServer(Screen current, String id) {
        Stamp captured = stamp();
        restudioServers().whenComplete((servers, failure) -> execute(() -> {
            if (!current(captured)) return;
            ServerModels.ClientServerView server = failure == null ? servers.stream().filter(value -> id.equals(identity(value).id())).findFirst().orElse(null) : null;
            if (server == null || !mergeServerScreen(current, server, false)) notify("Server Unavailable", "Hosted Server Details Could Not Be Opened", ReSyncNotificationLevel.ERROR, failure);
        }));
    }

    @Override public Async<Void> networkAction(NetworkView network, String action) {
        if (!authenticated() || network == null || network.id().isBlank()) return Async.failed(new IllegalStateException("Network Is Unavailable"));
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        if (List.of("open", "settings", "manage").contains(normalized)) {
            openNetworkSettings(getCurrentScreen(), network.id());
            return Async.completed(null);
        }
        return hostedNetworkProvider().action(network.id(), action);
    }

    @Override public Async<Void> networkServerAction(String networkId, String serverId, String action, boolean installReSync) {
        if (!authenticated()) return Async.failed(new SecurityException("Sign In To Manage A Reactor Network"));
        return hostedNetworkProvider().memberAction(networkId, serverId, action, installReSync);
    }

    @Override
    public void openNetworkSettings(Screen current, String networkId, NetworkOverviewScreen.Section section) {
        setScreen(new NetworkOverviewScreen(current, NetworkOverviewProvider.forClient(client), networkId).openTab(section));
    }

    @Override public void openRemoteHost(Screen current) {
        if (current instanceof ServerManagerScreen manager) manager.openRemoteHostEditor();
        else ServerScreenHost.super.openRemoteHost(current);
    }

    @Override public boolean controllerSshHostSetup() { return true; }

    @Override public Async<List<HostView>> remoteHosts() { return sshHosts.hosts(); }

    @Override public Async<List<ServerModels.ClientServerView>> hostServers(HostView host) { return sshHosts.servers(host.id()); }

    @Override public List<ServerModels.ClientServerView> connectedSshTerminalServers() { return sshHosts.terminalServers(); }

    @Override public Async<byte[]> selectSshHostKey() { return sshKeyPicker.get(); }

    @Override public Async<HostView> setupSshHost(RemoteHostDraft draft, byte[] key, boolean approveDefaultRoot,
                                                  BiConsumer<String, Runnable> confirm, Consumer<String> status) {
        return sshHosts.setup(draft, key, approveDefaultRoot, confirm, status);
    }

    @Override public void forgetSshHostFingerprint(String address, int port) { sshHosts.forget(address, port); }

    @Override public Async<Void> hostAction(HostView host, String action) {
        return switch (action) {
            case "delete" -> sshHosts.remove(host.id());
            case "test", "connect" -> sshHosts.connect(host.id()).thenApply(ignored -> null);
            default -> ServerScreenHost.super.hostAction(host, action);
        };
    }

    @Override public ActionAvailability sshControllerUpdateAvailability(HostView host) {
        return sshHost(host) ? ActionAvailability.enabled() : ActionAvailability.disabled("Choose A Saved SSH Host");
    }

    @Override public boolean sshControllerUpdateAvailable(HostView host) {
        return sshHosts.controllerUpdateAvailable(host.id());
    }

    @Override public Async<Void> updateSshController(HostView host, Consumer<String> progress) {
        return sshHosts.updateController(host.id(), progress);
    }

    @Override public String sshConnectionRoute(HostView host) { return sshHosts.connected(host.id()) ? "SSH Tunnel" : "Disconnected"; }

    @Override public boolean sshControllerConnected(HostView host) { return sshHosts.connected(host.id()); }

    @Override public Supplier<Async<Void>> sshServerStorageApproval(HostView host) {
        if (!authenticated() || !sshHost(host) || !sshHosts.connected(host.id()) || sshHosts.allowsHostAction(host.id(), SshHostCreation.CREATE)) return null;
        Stamp captured = stamp();
        return () -> current(captured) ? sshHosts.approveServerStorage(host.id()) : Async.failed(new Async.Cancellation());
    }
    @Override public String sshHostRemovalPrompt(HostView host) { return "Remove " + host.name() + " From This Device?"; }
    @Override public String sshHostRemovalDetail() { return "Remove The Saved SSH Connection And Credentials"; }

    @Override
    public boolean supports(Action action) {
        if (action == null) return true;
        return switch (action) {
            case CREATE_SERVER, MODPACK_SERVER, REMOTE_HOST, NETWORK_CREATE, NETWORK_RECOVER, NETWORK_LIFECYCLE, NETWORK_MEMBERSHIP, DUPLICATE_SERVER, DELETE_SERVER, GLOBAL_TERMINAL, FILE_EXPLORER, REACTOR_PLANS, INBOX, REPORTS, RESOURCES, SIGN_IN, SIGN_OUT, NETWORK_SETTINGS, HOST_SETTINGS, SERVER_CONFIGURATION -> true;
            case RESYNC_STUDIO, RESYNC_PROVISION, RESYNC_UPDATE, WORLD -> client != null && client.getFlowManager() != null;
            default -> false;
        };
    }

    @Override
    public ActionAvailability managerAction(Action action, Object target) {
        if (action == Action.CREATE_SERVER || action == Action.MODPACK_SERVER) {
            if (client == null) return ActionAvailability.disabled("Server Setup Is Unavailable");
            if (target instanceof HostView host && sshHost(host)) {
                if (!authenticated()) return ServerCreationFlow.reactorAction(action, target, false);
                if (!sshHosts.connected(host.id())) return ActionAvailability.disabled("Connect To The SSH Host");
                String operation = action == Action.CREATE_SERVER ? SshHostCreation.CREATE : SshHostCreation.INSTALL_PACK;
                return sshHosts.allowsHostAction(host.id(), operation) ? ActionAvailability.enabled()
                        : ActionAvailability.disabled("The Controller Does Not Offer This Action In Approved Storage");
            }
            return ServerCreationFlow.reactorAction(action, target, authenticated());
        }
        if (!supports(action)) return ActionAvailability.disabled("This Action Is Unavailable On Android");
        if (action != Action.SIGN_IN && action != Action.REACTOR_PLANS && action != Action.HOST_SETTINGS && action != Action.REMOTE_HOST && !authenticated()) return ActionAvailability.disabled("Sign In To ReStudio");
        return ActionAvailability.enabled();
    }

    private static boolean sshHost(HostView host) { return host != null && "SSH".equalsIgnoreCase(host.type()) && !host.panel(); }

    private void closeTerminals() {
        List<ReactorTerminal> values;
        synchronized (terminals) { values = new ArrayList<>(terminals); terminals.clear(); }
        values.forEach(ReactorTerminal::close);
    }

    @Override public void shutdownLocalTerminals() { closeTerminals(); }
    @Override public void detachClient(RemotelyClient client) {
        if (this.client != client) return;
        AndroidSessionNotice observer = notice;
        notice = null;
        if (observer != null) observer.close();
        closeTerminals();
    }

    @Override
    public void close() {
        if (disposed) return;
        closed = true;
        sshHosts.close();
        AndroidSessionNotice observer = notice;
        notice = null;
        if (observer != null) observer.close();
        if (fileSelector != null) {
            fileSelector.hide();
            fileSelector = null;
        }
        studio.removeListener(authListener);
        resources.removeNetworkChangeListener(networkChanged);
        if (fallback != null) fallback.cancel();
        closeSubscription(liveEvents);
        liveEvents = null;
        live = null;
        closeTerminals();
        resources.close();
        synchronized (this) { terminalAdmissions.clear(); terminalSources.clear(); }
        reads.values().forEach(read -> read.result().fail(new Async.Cancellation()));
        reads.clear();
        inventories.clear();
        files.clear();
        authListeners.clear();
        instanceListeners.clear();
        networkListeners.clear();
        runtimeListeners.clear();
        disposed = true;
    }

    private static void closeSubscription(AutoCloseable subscription) {
        if (subscription == null) return;
        try { subscription.close(); }
        catch (RuntimeException failure) { throw failure; }
        catch (Exception failure) { throw new IllegalStateException("Could Not Close The Server Subscription", failure); }
    }
}
