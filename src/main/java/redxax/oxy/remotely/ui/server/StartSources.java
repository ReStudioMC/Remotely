package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistry;
import redxax.oxy.remotely.settings.server.ServerSettingsSnapshot;
import restudio.rebase.backend.DeveloperCapabilityProvider;
import restudio.rebase.backend.DeveloperCapabilityProviders;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.FileIndex;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.developer.search.BackupStartSearch;
import restudio.rebase.developer.search.LogStartSearch;
import restudio.rebase.developer.search.WorkspaceFileCatalog;
import restudio.rebase.developer.search.WorkspaceFileIndex;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceStartSearch;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.restudio.live.LiveFileIndex;
import restudio.rebase.restudio.live.ReactorSessions;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.widgets.LifecycleButtonWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.desktop.StartCatalog;
import restudio.rescreen.ui.desktop.StartEntry;
import restudio.rescreen.ui.desktop.StartMenuWidget;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public final class StartSources implements AutoCloseable {
    public record Inventory(String authority, Object api, String context, ServerScreenHost.HostView remote, List<ServerModels.ClientServerView> servers) {
        public Inventory {
            authority = Objects.requireNonNull(authority);
            context = Objects.requireNonNull(context);
            servers = List.copyOf(servers);
        }
    }

    private final RemotelyClient remotelyClient;
    private final StartCatalog catalog;
    private ServerScreenHost host;
    private ServerIconManager icons;
    private boolean started;
    private boolean searched;
    private ServerManagerScreen manager;
    private volatile ReScreen context;
    private Inventory inventory;
    private Async<Inventory> inventoryRequest;
    private long inventoryGeneration;
    private long inventoryRevision;
    private volatile long lifetimeGeneration;
    private long presentationGeneration;
    private boolean inventoryDirty = true;
    private boolean refreshQueued;
    private boolean reloadQueued;
    private boolean refreshing;
    private StartMenuWidget.Search pendingQuery;
    private volatile boolean closed;
    private List<StartEntry> published = List.of();
    private List<StartMenuWidget.Scope> scopes = List.of();
    private List<String> providers = List.of();
    private final Map<StartEntry.Category, Runnable> refreshers = new LinkedHashMap<>();
    private Runnable resourceRefresh;
    private String status = "";
    private boolean loading;
    private final Runnable inventoryChanged = () -> changed(true);
    private final Runnable authorityChanged = () -> changed(true);
    private final Runnable fileSourcesChanged = this::changed;
    private final Consumer<ServerSettingsSnapshot> settingsChanged = ignored -> changed(false);
    private WorkspaceFileCatalog startFileIndex;
    private ResourceStartSearch startResourceSearch;
    private LogStartSearch startLogSearch;
    private BackupStartSearch startBackupSearch;
    private ServerStartActions startServerActions;
    private final Map<String, StartBackupBinding> startBackups = new LinkedHashMap<>();
    private List<StartEntry> startLogEntries = List.of();
    private List<StartEntry> startBackupEntries = List.of();
    private List<StartEntry> startActionEntries = List.of();
    private String startLogStatus = "";
    private String startBackupStatus = "";
    private boolean startResourceLoading;
    private boolean startLogLoading;
    private boolean startBackupLoading;
    private long startSpecialRevision;
    private long startPublishedSpecial = -1;
    private long startBoundLogs = -1;
    private long startBoundBackups = -1;
    private long startBoundActions = -1;
    private final Map<String, StartMarketBinding> startMarkets = new LinkedHashMap<>();
    private ResourceStartSearch.Target startGlobalMarket;
    private List<StartEntry> startResourceEntries = List.of();
    private String startResourceStatus = "";
    private StartMenuWidget.Search startSearch = new StartMenuWidget.Search("", "", null, "", false);
    private long startBoundResources = -1;
    private long startResourceRevision;
    private long startPublishedResources = -1;
    private final Map<String, StartFileRows> startFileRows = new LinkedHashMap<>();
    private long fileBuildGeneration;
    private Map<String, ServerModels.ClientServerView> startServers = Map.of();
    private List<StartEntry> startCatalog = List.of();
    private CatalogStamp startStamp;
    private boolean catalogBuilding;
    private boolean filesBinding;
    private boolean refreshFiles;
    private long catalogGeneration;
    private final Map<String, ServerRows> serverRows = new LinkedHashMap<>();
    private boolean startCatalogDirty = true;
    private String startAuthority = "";
    private String startScope = "";
    private final Map<String, StartFileBinding> startBindings = new LinkedHashMap<>();
    private long startCatalogRevision;
    private long startBoundCatalog = -1;
    private final Set<String> startBoundScopes = new LinkedHashSet<>();
    private long startPublishedCatalog = -1;
    private long startPublishedIndex = -1;
    private long startNavigationGeneration;
    private Object startApi;
    private record StartFileBinding(String backend, String path, Map<String, String> credentials, Object owner, ServerScreenHost.StorageFiles files,
                                    DeveloperCapabilityProvider.FileWatch watcher, FileIndex index, LiveFileIndex ownedIndex,
                                    String authority, Object api, long generation, String serverId, ReactorSessions sessions) {
        private StartFileBinding {
            credentials = Map.copyOf(credentials);
        }
    }

    private record StartBackupBinding(StartFileBinding stamp, BackupStartSearch.Backend backend) {}
    private record StartMarketStamp(StartFileBinding source, String version, String loader) {}
    private record StartMarketBinding(StartMarketStamp stamp, ResourceStartSearch.Target target) {}
    private record StartFileRows(StartFileBinding source, String authority, RemotePath root, String revision, String name, String serverId,
                                 Identifier icon, long resultRevision, Map<WorkspaceFileIndex.Entry, StartEntry> rows, List<StartEntry> entries) {}
    private record FileInput(String scope, StartFileBinding source, String authority, RemotePath root, String name, String serverId,
                             Identifier icon, WorkspaceFileIndex.Snapshot files, StartFileRows previous) {}
    private record FileBuild(List<StartEntry> entries, Map<String, StartFileRows> rows) {}
    private record Reference(Object value) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Reference reference && value == reference.value;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(value);
        }
    }

    private record ServerStamp(String key, ServerScreenHost.ServerIdentity identity, String serverId, Identifier icon,
                               Reference target, Reference owner, Map<String, String> credentials, String version, String loader,
                               ServerSettingsFeature.Access access, boolean configuration, boolean proxy, boolean pluginController, boolean rewind, List<String> tokens) {}
    private record CatalogStamp(String context, ServerSettingsSnapshot settings, List<ServerScreenHost.Action> actions, List<String> tabs, List<ServerStamp> servers) {}
    private record ServerRows(ServerStamp stamp, ServerSettingsSnapshot settings, List<StartEntry> entries) {}
    private record BuildServer(ServerStamp stamp, StartEntry.Selection selection) {}
    private record CatalogBuild(List<StartEntry> entries, Map<String, ServerRows> rows) {}
    private record CatalogUpdate(Map<String, ServerModels.ClientServerView> servers, CatalogStamp stamp, CatalogBuild build) {}


    public StartSources(RemotelyClient client, StartCatalog catalog) {
        remotelyClient = Objects.requireNonNull(client);
        this.catalog = Objects.requireNonNull(catalog);
        catalog.onSearch(this::query);
    }

    private void start() {
        if (started || closed) return;
        host = remotelyClient.getHost().serverScreenHost(remotelyClient);
        icons = new ServerIconManager(host.iconProvider());
        started = true;
        host.addAuthStateListener(authorityChanged);
        host.addInstanceChangeListener(inventoryChanged);
        host.addNetworkChangeListener(inventoryChanged);
        host.addRuntimeChangeListener(inventoryChanged);
        host.addFileSourceChangeListener(fileSourcesChanged);
        ServerSettingsRegistry.getInstance().addListener(settingsChanged);
    }

    public String authority() {
        if (closed) return "";
        start();
        ServerScreenHost.AccountIdentity account = host.accountIdentity();
        String user = account == null || !account.authenticated() ? "" : !account.subjectId().isBlank() ? "subject:" + account.subjectId() : "name:" + account.displayName();
        ReactorSessions sessions = remotelyClient.getApiClient() == null ? null : remotelyClient.getApiClient().reactorSessions();
        return user + ":" + host.authenticationSession() + ":" + (sessions == null ? "" : sessions.authority());
    }

    public void attach(ServerManagerScreen view) {
        if (closed) return;
        if (manager != view) {
            manager = Objects.requireNonNull(view);
            startPublishedCatalog = -1;
            startCatalogDirty = true;
        }
        context(view);
        refresh();
        project();
    }

    public void detach(ServerManagerScreen view) {
        if (manager != view) return;
        manager = null;
        if (context == view) context(null);
        catalog.publishIncremental(published, task -> ScreenManager.getInstance().execute(task), null);
    }

    public void context(ReScreen view) {
        if (closed || context == view) return;
        start();
        context = view;
        presentationGeneration++;
        if (view != null && startResourceSearch != null) startResourceSearch.presentationChanged();
        startNavigationGeneration++;
        startBoundBackups = -1;
        startBackups.clear();
        if (inventory != null && currentStartSearch()) bindStartSearches();
    }

    public void changed() {
        changed(false);
    }

    private void changed(boolean reload) {
        synchronized (this) {
            if (closed) return;
            reloadQueued |= reload;
            if (refreshQueued) return;
            refreshQueued = true;
        }
        ScreenManager.getInstance().execute(() -> {
            boolean reread;
            synchronized (this) {
                refreshQueued = false;
                reread = reloadQueued;
                reloadQueued = false;
            }
            if (closed) return;
            inventoryDirty |= reread;
            if (reread) inventoryRevision++;
            startCatalogDirty = true;
            refresh();
        });
    }

    public void refresh() {
        if (closed || refreshing || !searched) return;
        refreshing = true;
        try {
            refreshState();
            StartMenuWidget.Search next = pendingQuery;
            pendingQuery = null;
            if (next != null && currentStartSearch()) searchStart(next);
        } finally {
            refreshing = false;
        }
        if (pendingQuery != null) ScreenManager.getInstance().execute(this::refresh);
    }

    private void refreshState() {
        start();
        refreshAuthority();
        String authority = startAuthority;
        Object api = startApi;
        if (!startCatalogDirty && !inventoryDirty && inventory != null) return;
        Inventory contribution = manager == null ? null : manager.startInventory();
        if (contribution != null) {
            boolean ready = contribution.authority().equals(authority) && contribution.api() == api;
            boolean changedContext = inventory == null || !inventory.context().equals(contribution.context()) || !Objects.equals(inventory.remote(), contribution.remote());
            if (changedContext || ready && !inventory.servers().equals(contribution.servers())) {
                retireInventory();
                inventory = ready ? contribution : new Inventory(authority, api, contribution.context(), contribution.remote(), List.of());
                inventoryDirty = !ready;
                startCatalogDirty = true;
            }
        }
        if (inventoryDirty || inventory == null) loadInventory();
        if (inventory != null) rebuild();
    }

    private void refreshAuthority() {
        String authority = authority();
        Object api = remotelyClient.getApiClient();
        if (!startAuthority.equals(authority) || startApi != api) {
            resetStartSearch();
            startAuthority = authority;
            startApi = api;
            inventory = null;
            inventoryDirty = true;
        }
    }

    void requestLifecycle(ServerModels.ClientServerView server, LifecycleButtonWidget.Operation operation, ReScreen popupHost, BooleanSupplier current) {
        if (closed || server == null) return;
        start();
        refreshAuthority();
        serverActions().requestLifecycle(Objects.requireNonNullElse(host.iconTarget(server), server), operation, popupHost, current);
    }

    boolean lifecyclePending(ServerModels.ClientServerView server) {
        return !closed && startServerActions != null && server != null
                && startServerActions.lifecyclePending(Objects.requireNonNullElse(host.iconTarget(server), server));
    }

    private void loadInventory() {
        if (inventoryRequest != null || closed) return;
        Inventory previous = inventory;
        String location = previous == null ? host.serverManagerMode() == ServerScreenHost.ServerManagerMode.REACTOR_ONLY ? "restudio" : "local" : previous.context();
        ServerScreenHost.HostView remote = previous == null ? null : previous.remote();
        String authority = startAuthority;
        Object api = startApi;
        long generation = ++inventoryGeneration;
        long revision = inventoryRevision;
        Async<Inventory> request;
        try {
            if (remote != null) {
                request = host.remoteHosts().thenCompose(hosts -> {
                    if (closed || generation != inventoryGeneration || !authority.equals(authority()) || api != remotelyClient.getApiClient()) return Async.failed(new Async.Cancellation());
                    ServerScreenHost.HostView current = hosts == null ? null : hosts.stream().filter(value -> value.id().equals(remote.id())).findFirst().orElse(null);
                    if (current == null) return Async.failed(new MissingLocation());
                    return host.hostServers(current).thenApply(servers -> new Inventory(authority, api, location, current, servers == null ? List.of() : servers));
                });
            } else {
                request = (location.equals("restudio") ? host.restudioServers() : host.localServers())
                        .thenApply(values -> new Inventory(authority, api, location, null, values == null ? List.of() : values));
            }
            Objects.requireNonNull(request);
        } catch (RuntimeException failure) {
            inventoryDirty = false;
            setStartStatus("Server Search Could Not Refresh");
            return;
        }
        inventoryRequest = request;
        request.whenComplete((loaded, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || inventoryRequest != request || generation != inventoryGeneration || !authority.equals(authority()) || api != remotelyClient.getApiClient()) return;
            inventoryRequest = null;
            inventoryDirty = inventoryRevision != revision;
            if (failure != null) {
                if (missingLocation(failure)) {
                    inventory = new Inventory(authority, api, location, remote, List.of());
                    startCatalogDirty = true;
                    rebuild();
                }
                setStartStatus("Server Search Could Not Refresh");
                return;
            }
            inventory = loaded;
            startCatalogDirty = true;
            rebuild();
            if (inventoryDirty) refresh();
        }));
    }

    private static final class MissingLocation extends IllegalStateException {
        private MissingLocation() {
            super("The Selected Host Was Removed");
        }
    }

    private boolean missingLocation(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof MissingLocation) return true;
            current = current.getCause();
        }
        return false;
    }

    private void retireInventory() {
        inventoryGeneration++;
        Async<Inventory> request = inventoryRequest;
        inventoryRequest = null;
        if (request != null) request.cancel();
    }

    public void query(StartMenuWidget.Search request) {
        if (closed) return;
        boolean first = !searched && request.active();
        pendingQuery = Objects.requireNonNull(request);
        searched |= request.active();
        if (first) project();
        ScreenManager.getInstance().execute(this::refresh);
    }

    private ReScreen presentation() {
        ReScreen current = context;
        return current != null && ScreenManager.getInstance().isScreenActive(current) ? current : null;
    }

    private boolean currentParent(ReScreen parent) {
        return parent != null && parent == presentation();
    }

    private ReScreen actionParent() {
        ReScreen current = presentation();
        if (current == null) new Notification("Action Unavailable", "Open A Supported Screen First", Notification.Type.WARN);
        return current;
    }

    private BackupStartSearch.Backend backupBackend(ServerModels.ClientServerView server) {
        ReScreen parent = presentation();
        return parent == null ? BackupStartSearch.Backend.unavailable("Open A Supported Screen To Browse Backups")
                : host.startBackups(parent, host.iconTarget(server));
    }

    private void openStartServer(String key) {
        ReScreen parent = actionParent();
        ServerModels.ClientServerView server = startServers.get(key);
        if (parent == null || server == null || !currentStartSearch()) return;
        if (CollaborationComposition.isGuest(server)) {
            if (remotelyClient.collaboration() != null) remotelyClient.collaboration().open(parent, server, remotelyClient);
        } else {
            if (inventory.context().equals("restudio")) host.recordRecentRestudioServer(host.detailsTarget(server).id(), host.detailsTarget(server).id(), serverName(server));
            host.mergeServerScreen(parent, server, false);
        }
    }

    private StartEntry.Selection startServerSelection(ServerModels.ClientServerView server, String scope) {
        String id = host.detailsTarget(server).id();
        if (id.isBlank()) return null;
        ServerScreenHost.ServerIdentity identity = host.identity(server);
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("serverId", id);
        facts.put("source", scope);
        facts.put("backend", identity.backendType());
        if (identity.path() != null && !identity.path().isBlank()) {
            RemotePath root = RemotePath.of(identity.path());
            facts.put("root", root.value());
            if (declaredRoot(identity.backendType(), root)) facts.put("rootId", "server");
        }
        return new StartEntry.Selection("server", id, facts);
    }

    private static boolean declaredRoot(String backend, RemotePath root) {
        return ("LOCAL".equalsIgnoreCase(backend) || "SSH".equalsIgnoreCase(backend)) && root.isAbsolute() && !root.isRoot();
    }

    private static StartEntry.Selection fileSelection(String serverId, String backend, RemotePath root, String scope, WorkspaceFileIndex.Entry entry) {
        if (serverId.isBlank()) return null;
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("serverId", serverId);
        facts.put("path", entry.path().value());
        facts.put("root", root.value());
        facts.put("relativePath", entry.relativePath());
        facts.put("backend", backend);
        facts.put("source", scope);
        if (declaredRoot(backend, root)) facts.put("rootId", "server");
        return new StartEntry.Selection(entry.directory() ? "folder" : "file", entry.path().value(), facts);
    }

    private Identifier startServerIcon(ServerModels.ClientServerView server) {
        Identifier icon = icons.getQuickIconId(host.iconTarget(server));
        return icon == null || icon.equals(Identifier.icon("server.png")) ? Identifier.icon("reverse.png") : icon;
    }

    private String serverName(ServerModels.ClientServerView server) {
        return host.identity(server).name();
    }

    private String rootMessage(Throwable failure) {
        Throwable current = failure;
        while (current.getCause() != null) current = current.getCause();
        return current.getMessage() == null || current.getMessage().isBlank() ? "Request Failed" : current.getMessage();
    }

    private void setStartEntries(List<StartEntry> entries) {
        published = List.copyOf(entries);
        if (manager != null) manager.startEntries(published);
        else catalog.publishIncremental(published, task -> ScreenManager.getInstance().execute(task), null);
    }

    private void setStartScopes(List<StartMenuWidget.Scope> values, String selected, Consumer<String> listener) {
        scopes = List.copyOf(values);
        if (manager != null) manager.startScopes(scopes, selected, listener);
    }

    private void setStartStatus(String value) {
        status = value;
        if (manager != null) manager.startStatus(value);
    }

    private void setStartSearching(boolean value) {
        loading = value;
        if (manager != null) manager.startLoading(value);
    }

    private void setStartResourceProviders(List<String> values) {
        providers = List.copyOf(values);
        if (manager != null) manager.startProviders(providers);
    }

    private void setStartSearchRefresh(StartEntry.Category category, Runnable action) {
        if (action == null) refreshers.remove(category);
        else refreshers.put(category, action);
        if (manager != null) manager.startRefresh(category, action);
    }

    private void setStartResourceRefresh(Runnable action) {
        resourceRefresh = action;
        if (manager != null) manager.startResourceRefresh(action);
    }

    private void project() {
        if (manager == null) return;
        manager.startEntries(published);
        manager.startScopes(scopes, startScope, this::selectStartScope);
        manager.startStatus(status);
        manager.startLoading(loading);
        manager.startProviders(providers);
        manager.startResourceRefresh(resourceRefresh);
        refreshers.forEach(manager::startRefresh);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (started) {
            host.removeAuthStateListener(authorityChanged);
            host.removeInstanceChangeListener(inventoryChanged);
            host.removeNetworkChangeListener(inventoryChanged);
            host.removeRuntimeChangeListener(inventoryChanged);
            host.removeFileSourceChangeListener(fileSourcesChanged);
            ServerSettingsRegistry.getInstance().removeListener(settingsChanged);
        }
        manager = null;
        context = null;
        inventory = null;
        resetStartSearch();
        catalog.onSearch(null);
        catalog.publish(List.of());
    }
    private void rebuild() {
        if (!startCatalogDirty || catalogBuilding) return;
        startCatalogDirty = false;
        catalogBuilding = true;
        Inventory selected = inventory;
        long generation = ++catalogGeneration;
        long lifetime = lifetimeGeneration;
        CatalogStamp previous = startStamp;
        Map<String, ServerRows> retained = Map.copyOf(serverRows);
        if (selected.servers().isEmpty()) {
            try {
                applyCatalogUpdate(selected, generation, buildCatalogUpdate(selected, previous, retained, lifetime), null);
            } catch (RuntimeException failure) {
                applyCatalogUpdate(selected, generation, null, failure);
            }
            return;
        }
        Async.supplyAsync(() -> buildCatalogUpdate(selected, previous, retained, lifetime))
                .whenComplete((update, failure) -> ScreenManager.getInstance().execute(() -> applyCatalogUpdate(selected, generation, update, failure)));
    }

    private CatalogUpdate buildCatalogUpdate(Inventory selected, CatalogStamp previous, Map<String, ServerRows> retained, long lifetime) {
        Map<String, ServerModels.ClientServerView> servers = new LinkedHashMap<>();
        for (ServerModels.ClientServerView server : selected.servers()) servers.putIfAbsent(selected.context() + ":" + host.serverOrderKey(server), server);
        CatalogStamp stamp = catalogStamp(selected.context(), servers);
        if (stamp.equals(previous)) return new CatalogUpdate(Collections.unmodifiableMap(servers), stamp, null);
        List<BuildServer> inputs = stamp.servers().stream()
                .map(server -> new BuildServer(server, startServerSelection(servers.get(server.key()), server.key()))).toList();
        return new CatalogUpdate(Collections.unmodifiableMap(servers), stamp, buildCatalog(stamp, inputs, retained, lifetime));
    }

    private void applyCatalogUpdate(Inventory selected, long generation, CatalogUpdate update, Throwable failure) {
        if (closed || generation != catalogGeneration) return;
        catalogBuilding = false;
        if (!currentStartSearch()) return;
        if (selected != inventory) {
            startCatalogDirty = true;
            refresh();
            return;
        }
        if (failure != null) {
            setStartStatus("Server Search Could Not Refresh");
            return;
        }
        if (!update.stamp().settings().equals(ServerSettingsRegistry.getInstance().snapshot())) {
            startCatalogDirty = true;
            refresh();
            return;
        }
        startServers = update.servers();
        CatalogBuild result = update.build();
        if (result != null) {
            serverRows.clear();
            serverRows.putAll(result.rows());
            startCatalog = result.entries();
            startStamp = update.stamp();
            startCatalogRevision++;
            if (!startServers.containsKey(startScope)) startScope = "";
            setStartScopes(startStamp.servers().stream().map(server -> new StartMenuWidget.Scope(server.key(), server.identity().name(), server.icon())).toList(),
                    startScope, this::selectStartScope);
        }
        bindStartFiles();
        bindStartResources();
        bindStartSearches();
        searchStartFiles(startSearch);
        updateStartLoading();
        publishStartEntries(startFileIndex == null ? null : startFileIndex.snapshot());
        if (startCatalogDirty) refresh();
    }

    private CatalogStamp catalogStamp(String context, Map<String, ServerModels.ClientServerView> servers) {
        List<ServerStamp> stamps = new ArrayList<>(servers.size());
        for (Map.Entry<String, ServerModels.ClientServerView> entry : servers.entrySet()) {
            ServerModels.ClientServerView server = entry.getValue();
            Object target = host.iconTarget(server);
            var guest = host.collaborationGuest(target);
            ServerSettingsFeature.Access access = host.configurationAccess(target);
            stamps.add(new ServerStamp(entry.getKey(), host.identity(server), host.detailsTarget(server).id(), startServerIcon(server),
                    new Reference(target), new Reference(host.currentFileSourceOwner(target)), Map.copyOf(host.configurationTarget(target).backendCredentials()),
                    server.version, server.loader, access,
                    host.serverActionAvailability(server, ServerScreenHost.Action.SERVER_CONFIGURATION).available(), host.supportsReProxy(target),
                    guest != null && guest.pluginController(), guest != null && guest.pluginController() || host.rewindFeature(target).capability().available(),
                    List.copyOf(host.settingsSoftwareTokens(target))));
        }
        List<ServerScreenHost.Action> actions = List.of(ServerScreenHost.Action.HOST_SETTINGS, ServerScreenHost.Action.FILE_EXPLORER,
                ServerScreenHost.Action.GLOBAL_TERMINAL, ServerScreenHost.Action.CREATE_SERVER, ServerScreenHost.Action.REMOTE_HOST).stream().filter(host::supports).toList();
        return new CatalogStamp(context, ServerSettingsRegistry.getInstance().snapshot(), actions, List.copyOf(host.extraGlobalSettingTabs()), List.copyOf(stamps));
    }

    private CatalogBuild buildCatalog(CatalogStamp stamp, List<BuildServer> servers, Map<String, ServerRows> retained, long lifetime) {
        List<StartEntry> entries = new ArrayList<>(ServerStartEntries.global(stamp.actions().contains(ServerScreenHost.Action.HOST_SETTINGS),
                remotelyClient.getComposition().assistantVisible(), stamp.tabs(),
                (tab, label) -> openStartSettings(tab, label, lifetime)));
        Map<String, ServerRows> rowsByKey = new LinkedHashMap<>();
        for (BuildServer input : servers) {
            ServerStamp server = input.stamp();
            String key = server.key();
            String name = server.identity().name();
            entries.add(new StartEntry("server:" + key, name, "Open Server", StartEntry.Category.SERVERS,
                    server.icon(), () -> openStartServer(key), List.of(name, "terminal", "console")).withScope(key, name)
                    .withSelection(input.selection()));
            entries.add(new StartEntry("server:" + key + ":terminal", "Terminal", name + " Console", StartEntry.Category.ACTIONS,
                    Identifier.icon("terminal.png"), () -> openStartServer(key), List.of("console", "commands")).withScope(key, name).withBadge(server.icon()));
            ServerRows rows = retained.get(key);
            if (rows == null || !rows.stamp().equals(server) || !rows.settings().equals(stamp.settings())) {
                List<StartEntry> settings = ServerStartEntries.server("server:" + key, name, server.identity().backendType(), server.access(),
                        server.configuration(), server.proxy(), server.pluginController(), server.rewind(), server.tokens(), stamp.settings(),
                        (tab, label) -> openStartServerSettings(key, tab, label, lifetime)).stream()
                        .map(entry -> entry.withScope(key, name).withBadge(server.icon())).toList();
                rows = new ServerRows(server, stamp.settings(), settings);
            }
            rowsByKey.put(key, rows);
            entries.addAll(rows.entries());
            entries.add(new StartEntry("server:" + key + ":files", name + " Files", "Open File Explorer", StartEntry.Category.ACTIONS,
                    Identifier.icon("explorer.png"), () -> {
                        ServerModels.ClientServerView current = startServers.get(key);
                        ReScreen parent = actionParent();
                        if (current != null && parent != null) host.openFileExplorer(parent, current);
                    }, List.of(name, "files", "folder", "explorer")).withScope(key, name).withBadge(server.icon()));
        }
        entries.add(new StartEntry("action:refresh-files", "Refresh Files", "Refresh File Search", StartEntry.Category.ACTIONS,
                Identifier.icon("reload.png"), this::refreshStartFiles, List.of("search", "index", "reload")));
        return new CatalogBuild(List.copyOf(entries), Map.copyOf(rowsByKey));
    }

    private void openStartSettings(String tab, String label, long generation) {
        ReScreen parent = actionParent();
        if (parent == null || generation != lifetimeGeneration || !currentStartSearch()) return;
        if (!host.supports(ServerScreenHost.Action.HOST_SETTINGS)) {
            new Notification("Action Unavailable", "The Selected Item Changed", Notification.Type.WARN);
            return;
        }
        if (tab == null) host.openSettings(parent);
        else host.openSettings(parent, tab, label);
    }

    private void openStartServerSettings(String key, String tab, String label, long generation) {
        ReScreen parent = actionParent();
        ServerModels.ClientServerView server = startServers.get(key);
        if (parent == null || server == null || generation != lifetimeGeneration || !currentStartSearch()) return;
        ServerRows rows = serverRows.get(key);
        Object target = host.iconTarget(server);
        if (rows == null || !rows.settings().equals(ServerSettingsRegistry.getInstance().snapshot())
                || !rows.stamp().identity().equals(host.identity(server)) || rows.stamp().target().value() != target
                || rows.stamp().access() != host.configurationAccess(target)
                || rows.stamp().proxy() != host.supportsReProxy(target)
                || !rows.stamp().tokens().equals(List.copyOf(host.settingsSoftwareTokens(target)))
                || !host.serverActionAvailability(server, ServerScreenHost.Action.SERVER_CONFIGURATION).available()) {
            new Notification("Action Unavailable", "The Selected Item Changed", Notification.Type.WARN);
            return;
        }
        if (tab == null) host.openServerConfiguration(parent, server);
        else host.openServerConfiguration(parent, server, tab, null, label);
    }

    private void selectStartScope(String scope) {
        if (scope.equals(startScope) || !scope.isBlank() && !startServers.containsKey(scope)) return;
        startScope = scope;
        if (startFileIndex != null && !scope.isBlank()) startFileIndex.prioritize(scope);
        if (startFileIndex != null) updateStartStatus(startFileIndex.snapshot());
    }

    private void refreshStartFiles() {
        if (startFileIndex != null) startFileIndex.refresh();
        else {
            refreshFiles = true;
            bindStartFiles();
        }
    }

    private boolean wantsFileSources(StartMenuWidget.Search query) {
        if (!query.active()) return false;
        if (query.category() == null) return !query.query().isBlank();
        return switch (query.category()) {
            case FILES -> !query.query().isBlank();
            case RESOURCES, UPDATES, LOGS, BACKUPS -> true;
            default -> false;
        };
    }

    private List<String> fileBindTargets() {
        if (!refreshFiles && !startSearch.scopeIds().isEmpty()
                && (startSearch.category() == null || startSearch.category() == StartEntry.Category.FILES)) {
            List<String> scoped = startSearch.scopeIds().stream().filter(startServers::containsKey).distinct().toList();
            if (!scoped.isEmpty()) return scoped;
        }
        return List.copyOf(startServers.keySet());
    }

    private void bindStartFiles() {
        if (!currentStartSearch() || filesBinding || startServers.isEmpty() || !refreshFiles && !wantsFileSources(startSearch)) return;
        if (startBoundCatalog != startCatalogRevision) startBoundScopes.clear();
        List<String> targets = fileBindTargets();
        List<String> missing = targets.stream().filter(key -> !startBoundScopes.contains(key)).toList();
        if (missing.isEmpty()) return;
        filesBinding = true;
        long revision = startCatalogRevision;
        long lifetime = lifetimeGeneration;
        String authority = startAuthority;
        Object api = startApi;
        Map<String, ServerModels.ClientServerView> servers = startServers;
        Map<String, StartFileBinding> previous = Map.copyOf(startBindings);
        ReactorSessions sessions = remotelyClient.getApiClient() == null ? null : remotelyClient.getApiClient().reactorSessions();
        Async.supplyAsync(() -> {
            Map<String, StartFileBinding> prepared = new LinkedHashMap<>();
            for (String key : missing) {
                if (closed || lifetime != lifetimeGeneration) break;
                ServerModels.ClientServerView server = servers.get(key);
                if (server == null) continue;
                StartFileBinding binding = previous.get(key);
                try {
                    if (!retainsStartSource(server, binding, authority, api, lifetime)) {
                        binding = prepareFileSource(server, authority, api, lifetime, sessions);
                    }
                    if (binding != null) prepared.put(key, binding);
                } catch (RuntimeException ignored) {
                }
            }
            return prepared;
        }).whenComplete((prepared, failure) -> ScreenManager.getInstance().execute(() -> {
            if (lifetime == lifetimeGeneration) filesBinding = false;
            if (closed || lifetime != lifetimeGeneration || revision != startCatalogRevision || !currentStartSearch()) {
                if (prepared != null) prepared.forEach((key, value) -> { if (previous.get(key) != value) closeStartIndex(value); });
                if (!closed && lifetime == lifetimeGeneration) bindStartFiles();
                return;
            }
            if (failure != null) {
                setStartStatus("File Search Could Not Refresh");
                return;
            }
            if (startBoundCatalog != revision) {
                startBoundCatalog = revision;
                startBoundScopes.clear();
            }
            startBoundScopes.addAll(missing);
            startBindings.entrySet().removeIf(entry -> {
                ServerModels.ClientServerView server = startServers.get(entry.getKey());
                if (server != null && currentStartSource(server, entry.getValue())) return false;
                closeStartIndex(entry.getValue());
                return true;
            });
            for (String key : missing) {
                StartFileBinding updated = prepared.get(key);
                StartFileBinding existing = startBindings.get(key);
                if (updated == null) {
                    if (existing != null) {
                        startBindings.remove(key);
                        closeStartIndex(existing);
                    }
                } else if (existing != updated) {
                    if (existing != null) closeStartIndex(existing);
                    startBindings.put(key, updated);
                }
            }
            applyFileScopes();
            startBoundResources = -1;
            startBoundLogs = -1;
            startBoundBackups = -1;
            bindStartResources();
            bindStartSearches();
            updateStartLoading();
            bindStartFiles();
        }));
    }

    private StartFileBinding prepareFileSource(ServerModels.ClientServerView server, String authority, Object api, long generation, ReactorSessions sessions) {
        Object source = host.iconTarget(server);
        if (source == null) return null;
        ServerScreenHost.ServerIdentity identity = host.identity(server);
        ServerScreenHost.StorageFiles files = host.storageFiles(source);
        Object owner = host.currentFileSourceOwner(source);
        if (owner == null) return null;
        FileIndex index = files.provider().fileIndex();
        LiveFileIndex owned = null;
        Map<String, String> credentials = host.configurationTarget(source).backendCredentials();
        boolean reactor = "RESTUDIO".equalsIgnoreCase(identity.backendType());
        String serverId = reactor ? credentials.getOrDefault("identifier", "") : host.detailsTarget(server).id();
        if (reactor && serverId.isBlank()) serverId = Objects.requireNonNullElse(server.identifier, "");
        if (reactor && sessions != null && index == null && !serverId.isBlank()) {
            String target = serverId;
            owned = new LiveFileIndex(() -> {
                if (closed || generation != lifetimeGeneration || !authority.equals(currentStartAuthority())
                        || api != remotelyClient.getApiClient() || sessions != remotelyClient.getApiClient().reactorSessions()
                        || host.currentFileSourceOwner(source) != owner) throw new IllegalStateException("File Source Changed");
                return sessions.server(target);
            });
            index = owned;
        }
        return new StartFileBinding(identity.backendType(), identity.path(), credentials, owner, files,
                DeveloperCapabilityProviders.resolve(source, files.provider()).fileWatch(), index, owned, authority, api, generation, serverId, sessions);
    }

    private void applyFileScopes() {
        if (startFileIndex == null) {
            WorkspaceFileCatalog index = new WorkspaceFileCatalog(FileExplorerProviders.scheduler(), action -> ScreenManager.getInstance().execute(action), false);
            startFileIndex = index;
            setStartSearchRefresh(StartEntry.Category.FILES, index::refresh);
            index.onChanged(snapshot -> {
                if (startFileIndex == index && !closed) {
                    publishStartEntries(snapshot);
                    updateStartLoading();
                }
            });
        }
        startFileIndex.setScopes(startBindings.entrySet().stream().map(entry -> {
            StartFileBinding binding = entry.getValue();
            return new WorkspaceFileCatalog.Scope(entry.getKey(), binding.files().provider(), binding.files().root(), binding.watcher(), binding.index());
        }).toList());
        searchStartFiles(startSearch);
        startFileIndex.start();
        if (refreshFiles) {
            refreshFiles = false;
            startFileIndex.refresh();
        }
    }

    private void bindStartResources() {
        if (!resourceStartSearch()) return;
        if (startResourceSearch != null && startBoundResources == startCatalogRevision) return;
        startBoundResources = startCatalogRevision;
        if (startResourceSearch == null) {
            ResourceStartSearch search = new ResourceStartSearch(this::presentation, remotelyClient.getComposition().scheduler(), action -> ScreenManager.getInstance().execute(action));
            startResourceSearch = search;
            setStartResourceRefresh(search::refresh);
            setStartSearchRefresh(StartEntry.Category.UPDATES, search::refresh);
            search.onLoading(value -> {
                if (startResourceSearch == search && !closed && startAuthority.equals(currentStartAuthority())
                        && startApi == remotelyClient.getApiClient()) {
                    startResourceLoading = value;
                    updateStartLoading();
                }
            });
            search.onEntries(entries -> {
                if (startResourceSearch != search || closed || !startAuthority.equals(currentStartAuthority())
                        || startApi != remotelyClient.getApiClient()) return;
                if (startResourceEntries.equals(entries)) return;
                startResourceEntries = List.copyOf(entries);
                startResourceRevision++;
                publishStartEntries(startFileIndex == null ? null : startFileIndex.snapshot());
            });
            search.onStatus(status -> {
                if (startResourceSearch != search || closed || !startAuthority.equals(currentStartAuthority())
                        || startApi != remotelyClient.getApiClient()) return;
                startResourceStatus = status;
                if (resourceStartSearch()) setStartStatus(status);
            });
            search.onProviders(this::setStartResourceProviders);
        }
        if (startGlobalMarket == null) {
            ResourceMarketplaceProvider marketplace = host.resourceSearchMarketplace(null);
            ResourceBrowserContext context = marketplace == null ? null : host.resourceSearchContext(null, marketplace);
            if (context != null) startGlobalMarket = new ResourceStartSearch.Target("", "Online Resources", Identifier.icon("resources.png"),
                    startAuthority, marketplace, context);
        }
        startMarkets.entrySet().removeIf(entry -> {
            ServerModels.ClientServerView server = startServers.get(entry.getKey());
            StartMarketStamp stamp = entry.getValue().stamp();
            if (currentStartSource(server, stamp.source()) && startBindings.get(entry.getKey()) == stamp.source()
                    && Objects.equals(server.version, stamp.version()) && Objects.equals(server.loader, stamp.loader())) return false;
            entry.getValue().target().context().invalidate();
            return true;
        });
        List<ResourceStartSearch.Target> targets = new ArrayList<>();
        for (Map.Entry<String, ServerModels.ClientServerView> entry : startServers.entrySet()) {
            String id = entry.getKey();
            ServerModels.ClientServerView server = entry.getValue();
            StartFileBinding source = startBindings.get(id);
            if (!currentStartSource(server, source)) continue;
            StartMarketBinding binding = startMarkets.get(id);
            String name = serverName(server);
            Identifier icon = startServerIcon(server);
            if (binding == null) {
                Object target = host.iconTarget(server);
                ResourceMarketplaceProvider marketplace = host.resourceSearchMarketplace(target);
                ResourceBrowserContext context = marketplace == null ? null : host.resourceSearchContext(target, marketplace);
                if (context == null) continue;
                StartMarketStamp stamp = new StartMarketStamp(source, server.version, server.loader);
                binding = new StartMarketBinding(stamp, new ResourceStartSearch.Target(id, name, icon, stamp, marketplace, context, host.detailsTarget(server).id()));
                startMarkets.put(id, binding);
            } else if (!binding.target().label().equals(name) || !Objects.equals(binding.target().icon(), icon)
                    || !binding.target().serverId().equals(host.detailsTarget(server).id())) {
                ResourceStartSearch.Target current = binding.target();
                binding = new StartMarketBinding(binding.stamp(), new ResourceStartSearch.Target(id, name, icon, binding.stamp(), current.marketplace(), current.context(), host.detailsTarget(server).id()));
                startMarkets.put(id, binding);
            }
            targets.add(binding.target());
        }
        startResourceSearch.setTargets(startGlobalMarket, targets);
    }

    private void bindStartSearches() {
        if (!startSearch.active()) return;
        StartEntry.Category category = startSearch.category();
        if (category == StartEntry.Category.LOGS) bindStartLogs();
        if (category == StartEntry.Category.BACKUPS) bindStartBackups();
        if ((category == null || category == StartEntry.Category.ACTIONS) && !startSearch.query().isBlank()
                && startBoundActions != startCatalogRevision && startStamp != null) {
            startBoundActions = startCatalogRevision;
            serverActions().setSources(startStamp.servers().stream().map(server -> new ServerStartActions.Source(server.key(),
                    server.identity().name(), server.icon(), server, Objects.requireNonNullElse(server.target().value(), startServers.get(server.key())))).toList());
        }
    }

    private void bindStartLogs() {
        if (startBoundLogs == startCatalogRevision) return;
        startBoundLogs = startCatalogRevision;
        if (startLogSearch == null) {
            LogStartSearch search = new LogStartSearch(FileExplorerProviders.scheduler(), action -> ScreenManager.getInstance().execute(action));
            startLogSearch = search;
            setStartSearchRefresh(StartEntry.Category.LOGS, search::refresh);
            search.onEntries(entries -> {
                if (startLogSearch != search || !currentStartSearch() || startLogEntries.equals(entries)) return;
                startLogEntries = List.copyOf(entries);
                startSpecialRevision++;
                publishStartEntries(startFileIndex == null ? null : startFileIndex.snapshot());
            });
            search.onStatus(status -> {
                if (startLogSearch != search || !currentStartSearch()) return;
                startLogStatus = status;
                if (startSearch.active() && startSearch.category() == StartEntry.Category.LOGS) setStartStatus(status);
            });
            search.onLoading(value -> {
                if (startLogSearch != search || !currentStartSearch()) return;
                startLogLoading = value;
                updateStartLoading();
            });
        }
        List<LogStartSearch.Source> sources = new ArrayList<>();
        startBindings.forEach((id, source) -> {
            ServerModels.ClientServerView server = startServers.get(id);
            if (!currentStartSource(server, source)) return;
            ServerScreenHost.StorageFiles files = source.files();
            sources.add(new LogStartSearch.Source(id, serverName(server), startServerIcon(server), source, files.provider(), files.root(),
                    (path, line) -> openStartLog(id, source, path, line), source.watcher()));
        });
        startLogSearch.setSources(sources);
        startLogSearch.search(startSearch);
    }

    private void bindStartBackups() {
        if (startBoundBackups == startCatalogRevision) return;
        startBoundBackups = startCatalogRevision;
        if (startBackupSearch == null) {
            BackupStartSearch search = new BackupStartSearch(remotelyClient.getComposition().scheduler(), action -> ScreenManager.getInstance().execute(action));
            startBackupSearch = search;
            setStartSearchRefresh(StartEntry.Category.BACKUPS, search::refresh);
            search.onEntries(entries -> {
                if (startBackupSearch != search || !currentStartSearch() || startBackupEntries.equals(entries)) return;
                startBackupEntries = List.copyOf(entries);
                startSpecialRevision++;
                publishStartEntries(startFileIndex == null ? null : startFileIndex.snapshot());
            });
            search.onStatus(status -> {
                if (startBackupSearch != search || !currentStartSearch()) return;
                startBackupStatus = status;
                if (startSearch.active() && startSearch.category() == StartEntry.Category.BACKUPS) setStartStatus(status);
            });
            search.onLoading(value -> {
                if (startBackupSearch != search || !currentStartSearch()) return;
                startBackupLoading = value;
                updateStartLoading();
            });
        }
        startBackups.entrySet().removeIf(entry -> startBindings.get(entry.getKey()) != entry.getValue().stamp());
        List<BackupStartSearch.Source> sources = new ArrayList<>();
        startBindings.forEach((id, source) -> {
            ServerModels.ClientServerView server = startServers.get(id);
            if (!currentStartSource(server, source)) return;
            StartBackupBinding backup = startBackups.computeIfAbsent(id, key -> new StartBackupBinding(source, backupBackend(server)));
            sources.add(new BackupStartSearch.Source(id, serverName(server), startServerIcon(server), source, backup.backend(), presentationGeneration));
        });
        startBackupSearch.setSources(sources);
        startBackupSearch.search(startSearch);
    }

    private ServerStartActions serverActions() {
        if (startServerActions == null) {
            ServerStartActions search = new ServerStartActions(this::presentation, remotelyClient, action -> ScreenManager.getInstance().execute(action));
            startServerActions = search;
            search.onEntries(entries -> {
                if (startServerActions != search || !currentStartSearch() || startActionEntries.equals(entries)) return;
                startActionEntries = List.copyOf(entries);
                startSpecialRevision++;
                publishStartEntries(startFileIndex == null ? null : startFileIndex.snapshot());
            });
        }
        return startServerActions;
    }

    private void openStartLog(String scope, StartFileBinding binding, RemotePath path, int line) {
        ReScreen parent = actionParent();
        if (parent == null) return;
        ServerModels.ClientServerView server = startServers.get(scope);
        if (!currentStartSearch() || server == null || startBindings.get(scope) != binding || !currentStartSource(server, binding)) return;
        ServerScreenHost.StorageFiles files = binding.files();
        String authority = startAuthority;
        long generation = ++startNavigationGeneration;
        FileExplorerProviders.canOpenEditor(files.provider(), path).whenComplete((accepted, failure) -> ScreenManager.getInstance().execute(() -> {
            ServerModels.ClientServerView current = startServers.get(scope);
            if (!currentStartSearch() || !currentParent(parent) || generation != startNavigationGeneration || startBindings.get(scope) != binding
                    || !authority.equals(startAuthority) || !currentStartSource(current, binding)) return;
            if (failure != null) {
                String detail = failure instanceof RemoteFileSystemProvider.MissingFile ? failure.getMessage() : rootMessage(failure);
                Notification.error("Log Open Failed", detail, failure);
                return;
            }
            Object context = host.iconTarget(current);
            FileExplorerProviders.EditorOpen opened = Boolean.TRUE.equals(accepted)
                    ? FileExplorerProviders.openEditor(parent, context, files.provider(), files.root(), path, files.root(), line)
                    : FileExplorerProviders.EditorOpen.REJECTED;
            if (opened.opened()) return;
            if (opened.failed()) {
                Notification.error("Log Open Failed", rootMessage(opened.failure()), opened.failure());
                return;
            }
            host.application().setScreen(new FileExplorerScreen(parent, context, path.parent(), files.root(), false, files.provider()));
        }));
    }

    private boolean currentStartSearch() {
        return !closed && startAuthority.equals(currentStartAuthority()) && startApi == remotelyClient.getApiClient();
    }

    private boolean resourceStartSearch() {
        return startSearch.active() && (startSearch.category() == StartEntry.Category.RESOURCES || startSearch.category() == StartEntry.Category.UPDATES);
    }

    private void updateStartLoading() {
        boolean loading = resourceStartSearch() && startResourceLoading
                || startSearch.active() && startSearch.category() == StartEntry.Category.LOGS && startLogLoading
                || startSearch.active() && startSearch.category() == StartEntry.Category.BACKUPS && startBackupLoading
                || startSearch.active() && (startSearch.category() == null || startSearch.category() == StartEntry.Category.FILES)
                && !startSearch.query().isBlank() && (filesBinding || catalogBuilding || inventoryRequest != null
                || startFileIndex != null && startFileIndex.searching());
        setStartSearching(loading);
    }

    private void searchStartFiles(StartMenuWidget.Search query) {
        if (startFileIndex == null) return;
        boolean files = query.active() && (query.category() == null || query.category() == StartEntry.Category.FILES)
                && inventory != null && startStamp != null && inventory.context().equals(startStamp.context());
        String text = files ? query.query() : "";
        if (query.fileScopeIds() == null) startFileIndex.searchSettled(text, query.scopeIds());
        else startFileIndex.search(text, query.fileScopeIds());
    }

    private void searchStart(StartMenuWidget.Search query) {
        startSearch = query;
        bindStartFiles();
        bindStartResources();
        bindStartSearches();
        searchStartFiles(query);
        if (startResourceSearch != null) startResourceSearch.search(query);
        if (startLogSearch != null) startLogSearch.search(query);
        if (startBackupSearch != null) startBackupSearch.search(query);
        if (startServerActions != null) startServerActions.search(query);
        updateStartLoading();
        if (startFileIndex != null) updateStartStatus(startFileIndex.snapshot());
    }

    private void publishStartEntries(WorkspaceFileCatalog.Snapshot snapshot) {
        if (!startAuthority.equals(currentStartAuthority()) || startApi != remotelyClient.getApiClient()) return;
        long revision = snapshot == null ? -1 : snapshot.revision();
        if (startPublishedCatalog == startCatalogRevision && startPublishedIndex == revision
                && startPublishedResources == startResourceRevision && startPublishedSpecial == startSpecialRevision) return;
        startPublishedCatalog = startCatalogRevision;
        startPublishedIndex = revision;
        startPublishedResources = startResourceRevision;
        startPublishedSpecial = startSpecialRevision;
        long generation = ++fileBuildGeneration;
        long lifetime = lifetimeGeneration;
        String authority = startAuthority;
        Object api = startApi;
        List<FileInput> inputs = new ArrayList<>();
        if (snapshot != null) {
            for (WorkspaceFileCatalog.Result result : snapshot.scopes()) {
                String scope = result.scope().id();
                ServerModels.ClientServerView server = startServers.get(scope);
                StartFileBinding binding = startBindings.get(scope);
                if (server == null || !currentStartSource(server, binding) || result.scope().provider() != binding.files().provider()
                        || !result.scope().root().equals(binding.files().root())) continue;
                inputs.add(new FileInput(scope, binding, authority, result.scope().root(), serverName(server), host.detailsTarget(server).id(),
                        startServerIcon(server), result.files(), startFileRows.get(scope)));
            }
        }
        List<FileInput> files = List.copyOf(inputs);
        List<StartEntry> catalogEntries = startCatalog;
        List<StartEntry> resourceEntries = startResourceEntries;
        List<StartEntry> logEntries = startLogEntries;
        List<StartEntry> backupEntries = startBackupEntries;
        List<StartEntry> actionEntries = startActionEntries;
        Async.supplyAsync(() -> buildFileEntries(files, catalogEntries, resourceEntries, logEntries, backupEntries, actionEntries))
                .whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (closed || generation != fileBuildGeneration || lifetime != lifetimeGeneration || !authority.equals(currentStartAuthority())
                            || api != remotelyClient.getApiClient()) return;
                    if (failure != null) {
                        startPublishedIndex = -1;
                        setStartStatus("File Search Could Not Refresh");
                        return;
                    }
                    for (FileInput input : files) {
                        if (startBindings.get(input.scope()) != input.source() || !currentStartSource(startServers.get(input.scope()), input.source())) {
                            startPublishedCatalog = -1;
                            startCatalogDirty = true;
                            return;
                        }
                    }
                    if (snapshot != null) {
                        startFileRows.clear();
                        startFileRows.putAll(result.rows());
                        updateStartStatus(snapshot);
                    }
                    setStartEntries(result.entries());
                }));
    }

    private FileBuild buildFileEntries(List<FileInput> inputs, List<StartEntry> catalogEntries, List<StartEntry> resourceEntries,
                                       List<StartEntry> logEntries, List<StartEntry> backupEntries, List<StartEntry> actionEntries) {
        List<StartEntry> entries = new ArrayList<>(catalogEntries);
        Map<String, StartFileRows> nextRows = new LinkedHashMap<>();
        for (FileInput input : inputs) {
            String scope = input.scope();
            WorkspaceFileIndex.Snapshot files = input.files();
            StartFileRows rows = input.previous();
            boolean presentation = rows != null && rows.source() == input.source() && rows.authority().equals(input.authority())
                    && rows.root().equals(input.root()) && rows.name().equals(input.name()) && rows.serverId().equals(input.serverId())
                    && Objects.equals(rows.icon(), input.icon());
            if (!presentation || !rows.revision().equals(files.sourceRevision()) || rows.resultRevision() != files.revision()) {
                Map<WorkspaceFileIndex.Entry, StartEntry> retained = new LinkedHashMap<>();
                List<StartEntry> values = new ArrayList<>();
                for (WorkspaceFileIndex.Entry entry : files.entries()) {
                    StartEntry row = presentation ? rows.rows().get(entry) : null;
                    if (row == null) row = new StartEntry("file:" + scope + ":" + entry.path(), entry.name(), input.name() + " / " + entry.relativePath(),
                            StartEntry.Category.FILES, Identifier.icon(entry.directory() ? "folder.png" : "file.png"),
                            () -> openStartFile(scope, entry), List.of(entry.relativePath())).withScope(scope, input.name()).withBadge(input.icon())
                            .withSelection(fileSelection(input.serverId(), input.source().backend(), input.root(), scope, entry));
                    retained.put(entry, row);
                    values.add(row);
                }
                if (presentation && retained.isEmpty() && (files.state() == WorkspaceFileIndex.State.IDLE || files.state() == WorkspaceFileIndex.State.INDEXING)) {
                    retained.putAll(rows.rows());
                }
                rows = new StartFileRows(input.source(), input.authority(), input.root(), files.sourceRevision(), input.name(), input.serverId(), input.icon(),
                        files.revision(), Map.copyOf(retained), List.copyOf(values));
            }
            nextRows.put(scope, rows);
            entries.addAll(rows.entries());
        }
        entries.addAll(resourceEntries);
        entries.addAll(logEntries);
        entries.addAll(backupEntries);
        entries.addAll(actionEntries);
        return new FileBuild(List.copyOf(entries), Map.copyOf(nextRows));
    }

    private void updateStartStatus(WorkspaceFileCatalog.Snapshot snapshot) {
        if (resourceStartSearch()) {
            setStartStatus(startResourceStatus);
            return;
        }
        if (startSearch.active() && startSearch.category() == StartEntry.Category.LOGS) {
            setStartStatus(startLogStatus);
            return;
        }
        if (startSearch.active() && startSearch.category() == StartEntry.Category.BACKUPS) {
            setStartStatus(startBackupStatus);
            return;
        }
        if (startSearch.active() && startSearch.category() == StartEntry.Category.CALCULATOR) {
            setStartStatus("");
            return;
        }
        if (startSearch.scopeIds().size() == 1) {
            WorkspaceFileCatalog.Result selected = snapshot.scopes().stream().filter(result -> result.scope().id().equals(startSearch.scopeId())).findFirst().orElse(null);
            if (selected != null && !selected.files().detail().isBlank()) {
                setStartStatus(startFileStatus(selected.files().detail(), snapshot.detail()));
                return;
            }
        }
        List<WorkspaceFileCatalog.Result> selected = startSearch.scopeIds().isEmpty() ? snapshot.scopes()
                : snapshot.scopes().stream().filter(result -> startSearch.scopeIds().contains(result.scope().id())).toList();
        if (!startSearch.query().isBlank() && selected.isEmpty() && !filesBinding && !catalogBuilding && inventoryRequest == null) {
            setStartStatus("File Search Is Unavailable For The Selected Servers");
            return;
        }
        int count = selected.stream().mapToInt(result -> result.files().entries().size()).sum();
        String detail = selected.stream().map(result -> result.files().detail()).filter(value -> !value.isBlank()).distinct().collect(Collectors.joining(". "));
        setStartStatus(startFileStatus(detail.isBlank() ? count + " Files And Folders Across " + selected.size() + " Servers" : detail, snapshot.detail()));
    }

    private static String startFileStatus(String detail, String catalogDetail) {
        if (catalogDetail.isBlank() || detail.equals(catalogDetail)) return detail;
        return detail.isBlank() ? catalogDetail : detail + ". " + catalogDetail;
    }

    private void openStartFile(String scope, WorkspaceFileIndex.Entry entry) {
        ReScreen parent = actionParent();
        if (parent == null) return;
        ServerModels.ClientServerView server = startServers.get(scope);
        StartFileBinding binding = startBindings.get(scope);
        if (server == null || !currentStartSource(server, binding)
                || !startAuthority.equals(currentStartAuthority()) || startApi != remotelyClient.getApiClient()) return;
        ServerScreenHost.StorageFiles files = binding.files();
        String authority = startAuthority;
        long generation = ++startNavigationGeneration;
        if (entry.directory()) {
            host.application().setScreen(new FileExplorerScreen(parent, host.iconTarget(server), entry.path(), files.root(), false, files.provider()));
            return;
        }
        FileExplorerProviders.canOpenEditor(files.provider(), entry.path()).whenComplete((accepted, failure) -> ScreenManager.getInstance().execute(() -> {
            ServerModels.ClientServerView current = startServers.get(scope);
            if (closed || !currentParent(parent) || generation != startNavigationGeneration || startBindings.get(scope) != binding
                    || !authority.equals(currentStartAuthority()) || remotelyClient.getApiClient() != startApi || current == null
                    || !currentStartSource(current, binding)) return;
            if (failure != null) {
                Notification.error("File Open Failed", rootMessage(failure), failure);
                return;
            }
            Object context = host.iconTarget(server);
            FileExplorerProviders.EditorOpen opened = Boolean.TRUE.equals(accepted)
                    ? FileExplorerProviders.openEditor(parent, context, files.provider(), files.root(), entry.path(), files.root())
                    : FileExplorerProviders.EditorOpen.REJECTED;
            if (opened.opened()) return;
            if (opened.failed()) {
                Notification.error("File Open Failed", rootMessage(opened.failure()), opened.failure());
                return;
            }
            host.application().setScreen(new FileExplorerScreen(parent, context, entry.path().parent(), files.root(), false, files.provider()));
        }));
    }

    private void resetStartSearch() {
        fileBuildGeneration++;
        catalogGeneration++;
        catalogBuilding = false;
        filesBinding = false;
        refreshFiles = false;
        serverRows.clear();
        lifetimeGeneration++;
        retireInventory();
        dropStartFiles();
        startCatalog = List.of();
        startStamp = null;
        startServers = Map.of();
        startCatalogDirty = true;
        startAuthority = "";
        startScope = "";
        startApi = null;
        startCatalogRevision++;
        startPublishedCatalog = -1;
        startPublishedIndex = -1;
        setStartEntries(List.of());
        setStartScopes(List.of(), "", null);
        setStartStatus("");
    }

    private String currentStartAuthority() {
        return authority();
    }

    private boolean currentStartSource(ServerModels.ClientServerView server, StartFileBinding binding) {
        return retainsStartSource(server, binding, startAuthority, startApi, lifetimeGeneration);
    }

    private boolean retainsStartSource(ServerModels.ClientServerView server, StartFileBinding binding, String authority, Object api, long generation) {
        if (server == null || binding == null || binding.owner() == null) return false;
        ServerScreenHost.ServerIdentity identity = host.identity(server);
        Object source = host.iconTarget(server);
        if (source == null) return false;
        Map<String, String> credentials = host.configurationTarget(source).backendCredentials();
        if ("RESTUDIO".equalsIgnoreCase(identity.backendType())) {
            String serverId = credentials.getOrDefault("identifier", "");
            if (serverId.isBlank()) serverId = Objects.requireNonNullElse(server.identifier, "");
            if (!binding.serverId().equals(serverId)) return false;
            ReactorSessions sessions = remotelyClient.getApiClient() == null ? null : remotelyClient.getApiClient().reactorSessions();
            if (binding.sessions() != sessions) return false;
        }
        return binding.backend().equals(identity.backendType()) && binding.path().equals(identity.path())
                && binding.authority().equals(authority) && binding.api() == api && binding.generation() == generation
                && binding.credentials().equals(credentials)
                && binding.owner() == host.currentFileSourceOwner(source);
    }

    private static void closeStartIndex(StartFileBinding binding) {
        if (binding != null && binding.ownedIndex() != null) binding.ownedIndex().close();
    }

    private void dropStartFiles() {
        startNavigationGeneration++;
        if (startResourceSearch != null) startResourceSearch.close();
        if (startLogSearch != null) startLogSearch.close();
        if (startBackupSearch != null) startBackupSearch.close();
        if (startServerActions != null) startServerActions.close();
        startLogSearch = null;
        startBackupSearch = null;
        startServerActions = null;
        startBackups.clear();
        startLogEntries = List.of();
        startBackupEntries = List.of();
        startActionEntries = List.of();
        startLogStatus = "";
        startBackupStatus = "";
        startResourceLoading = false;
        startLogLoading = false;
        startBackupLoading = false;
        startBoundLogs = -1;
        startBoundBackups = -1;
        startBoundActions = -1;
        startPublishedSpecial = -1;
        startSpecialRevision++;
        startResourceSearch = null;
        startMarkets.values().forEach(binding -> binding.target().context().invalidate());
        startMarkets.clear();
        if (startGlobalMarket != null) startGlobalMarket.context().invalidate();
        startGlobalMarket = null;
        startResourceEntries = List.of();
        startResourceStatus = "";
        startSearch = new StartMenuWidget.Search("", "", null, "", false);
        setStartResourceRefresh(null);
        setStartSearchRefresh(StartEntry.Category.UPDATES, null);
        setStartSearchRefresh(StartEntry.Category.LOGS, null);
        setStartSearchRefresh(StartEntry.Category.BACKUPS, null);
        setStartSearchRefresh(StartEntry.Category.FILES, null);
        setStartSearching(false);
        setStartResourceProviders(List.of());
        startResourceRevision++;
        startFileRows.clear();
        startBoundResources = -1;
        startPublishedResources = -1;
        if (startFileIndex != null) startFileIndex.close();
        startFileIndex = null;
        startBindings.values().forEach(StartSources::closeStartIndex);
        startBindings.clear();
        startBoundCatalog = -1;
        startBoundScopes.clear();
        startPublishedIndex = -1;
    }

}
