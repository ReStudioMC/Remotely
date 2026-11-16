package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.servers.ReProxyManager;
import redxax.oxy.remotely.servers.ReProxyTarget;
import redxax.oxy.remotely.servers.reproxy.ReProxyIntegrations;
import redxax.oxy.remotely.servers.reproxy.ReProxyPublicAddress;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.reproxy.ReProxyClient;
import restudio.rebase.reproxy.ReProxyModels.AddressSpec;
import restudio.rebase.reproxy.ReProxyModels.Binding;
import restudio.rebase.reproxy.ReProxyModels.Catalog;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.reproxy.ReProxyModels.ConnectionPatch;
import restudio.rebase.reproxy.ReProxyModels.Endpoint;
import restudio.rebase.reproxy.ReProxyModels.EndpointSpec;
import restudio.rebase.reproxy.ReProxyModels.PublicPort;
import restudio.rebase.reproxy.ReProxyModels.Suffix;
import restudio.rebase.reproxy.ReProxyModels.Summary;
import restudio.rebase.reproxy.ReProxyModels.Target;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceForwarding;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

public final class ReProxyServerSettingsController {
    private static final Identifier LOADING = Identifier.animatedIcon("loadingBlue");
    private static final Identifier CONNECT = Identifier.icon("reverse.png");
    private static final Identifier DISCONNECT = Identifier.icon("closeReverse.png");
    private final ServerScreenHost host;
    private final Object server;
    private final String serverKey;
    private final boolean network;
    private final ServerScreenHost.AccountIdentity account;
    private final String accountNamespace;
    private final String authenticationSession;
    private final ResourceForwarding forwarding;
    private final Actions actions = new Actions();
    private final ReProxyServerView view = new ReProxyServerView(actions);
    private final List<Async<Void>> waiters = new ArrayList<>();
    private final boolean headless;
    private final Setting networkSetting = notice("Managed By Network", "Players Join This Server Through Its Network Proxy Address");
    private final Setting pluginsSetting = new Setting.Builder("Plugins").build();
    private final List<Setting> settings = List.of(networkSetting, view.address, view.ports, pluginsSetting);
    private final List<Setting> loginSettings = List.of(notice("Sign In Required", "Sign In To ReStudio To Give This Server A Public Address"));
    private final List<Setting> changedAccountSettings = List.of(notice("Account Changed", "Reopen Server Settings To Continue"));
    private final Map<String, PopupRow> pluginRows = new LinkedHashMap<>();
    private Summary summary;
    private Catalog catalog;
    private Connection connection;
    private List<ResourceContainerItem> resources = List.of();
    private Async<List<ResourceContainerItem>> inventory;
    private AutoCloseable watch;
    private List<ResourceContainerItem> knownPlugins = List.of();
    private String loadError = "";
    private String moved = "";
    private boolean loaded;
    private boolean loading;
    private boolean busy;
    private boolean closed;
    private boolean creationChecked;
    private long generation;
    private Runnable changed = () -> {};
    private Supplier<Screen> owner = () -> ScreenManager.getInstance().getCurrentScreen();
    private final Runnable membershipListener = this::queueMembership;

    public ReProxyServerSettingsController(ServerScreenHost host, Object server, ReProxyTarget target) {
        this(host, server, target, false);
    }

    public ReProxyServerSettingsController(ServerScreenHost host, Object server, ReProxyTarget target, boolean network) {
        this(host, server, target, network, false);
    }

    private ReProxyServerSettingsController(ServerScreenHost host, Object server, ReProxyTarget target, boolean network, boolean headless) {
        this.headless = headless;
        this.host = host;
        this.server = server;
        this.network = network;
        serverKey = target.key();
        account = host.accountIdentity();
        accountNamespace = host.hostedNetworkAccount();
        authenticationSession = host.authenticationSession();
        forwarding = host.serverResourceForwarding(server);
        pluginsSetting.setVisible(false);
        updateStatus();
        if (!headless) host.addNetworkChangeListener(membershipListener);
    }

    public static ReProxyAddresses addresses(ServerScreenHost host, Object server, ReProxyTarget target) {
        return new ReProxyServerSettingsController(host, server, target, false, true).actions;
    }

    public void owner(Supplier<Screen> owner) {
        this.owner = Objects.requireNonNull(owner, "owner");
    }

    public void onChanged(Runnable changed) {
        this.changed = changed == null ? () -> {} : changed;
    }

    private boolean addressAllowed() {
        ServerScreenHost.NetworkRole role = host.networkRole(server);
        return network ? role == ServerScreenHost.NetworkRole.PROXY : role == ServerScreenHost.NetworkRole.NONE;
    }

    private void queueMembership() {
        host.application().execute(this::membershipChanged);
    }

    private void membershipChanged() {
        if (closed) return;
        if (!addressAllowed()) view.close();
        visibility();
        refresh();
    }

    public List<Setting> getSettings() {
        ServerScreenHost.AccountIdentity currentAccount = host.accountIdentity();
        if (!account.authenticated() || !currentAccount.authenticated() || !account.subjectId().equals(currentAccount.subjectId())
                || !Objects.equals(accountNamespace, host.hostedNetworkAccount())
                || !Objects.equals(authenticationSession, host.authenticationSession())) {
            return currentAccount.authenticated() ? changedAccountSettings : loginSettings;
        }
        if (!closed && watch == null) {
            long epoch = generation;
            watch = ReProxyManager.watchServer(target(), value -> host.application().execute(() -> {
                if (!current(epoch) || !loaded || loading || Objects.equals(connection, value)) return;
                connection = value;
                Summary current = ReProxyManager.accountSummary();
                if (current != null) summary = current;
                updateRows();
            }));
        }
        if (!closed && !creationChecked && addressAllowed()) {
            creationChecked = true;
            if (host.pendingReProxyCreation(server)) resumeCreation();
        }
        if (!closed && !loaded && !loading) reload();
        visibility();
        return settings;
    }

    public void activate() {
        cleanup();
        closed = false;
        loaded = false;
        loading = false;
        busy = false;
        creationChecked = false;
        inventory = null;
        pluginRows.clear();
        host.addNetworkChangeListener(membershipListener);
    }

    public void cleanup() {
        closed = true;
        generation++;
        view.close();
        if (watch != null) {
            try { watch.close(); } catch (Exception ignored) { }
            watch = null;
        }
        host.removeNetworkChangeListener(membershipListener);
    }

    private ReProxyTarget target() {
        ReProxyTarget target = host.reProxyTarget(server);
        ServerScreenHost.AccountIdentity current = host.accountIdentity();
        if (closed || target == null || !host.supportsReProxy(server) || !serverKey.equals(target.key())
                || !account.authenticated() || !current.authenticated() || !account.subjectId().equals(current.subjectId())
                || !Objects.equals(accountNamespace, host.hostedNetworkAccount())
                || !Objects.equals(authenticationSession, host.authenticationSession())) {
            throw new Async.Cancellation();
        }
        return target;
    }

    private boolean current(long epoch) {
        if (generation != epoch) return false;
        try { target(); return true; } catch (Async.Cancellation ignored) { return false; }
    }

    private boolean mine(Binding binding) {
        try { return target().matches(binding); } catch (Async.Cancellation ignored) { return false; }
    }

    private void refreshAll() {
        if (busy || loading || closed) return;
        if (addressAllowed() && host.pendingReProxyCreation(server)) {
            creationChecked = true;
            resumeCreation();
            return;
        }
        inventory = null;
        loaded = false;
        reload();
    }

    private void resumeCreation() {
        if (closed || busy || loading || !addressAllowed()) return;
        long epoch = generation;
        loading = true;
        busy = true;
        updateStatus();
        host.resumeReProxyCreation(server).whenComplete((ignored, error) -> host.application().execute(() -> {
            if (!current(epoch)) return;
            loading = false;
            busy = false;
            loaded = false;
            if (error != null) failure(error);
            reload();
        }));
    }

    private void reload() {
        if (loading) return;
        if (closed) {
            settle(new Async.Cancellation());
            return;
        }
        long epoch = generation;
        try { target(); } catch (Throwable failure) {
            settle(new IllegalStateException("ReProxy Is Unavailable For This Server Right Now. Check That You Are Signed In"));
            return;
        }
        loading = true;
        loadError = "";
        if (inventory == null) inventory = headless ? Async.completed(List.of()) : host.serverResources(server);
        updateStatus();
        ReProxyManager.refreshSummary().thenCompose(value -> ReProxyManager.serverCatalog().exceptionally(problem -> null).thenCompose(domains -> {
            if (!current(epoch)) return Async.failed(new Async.Cancellation());
            Summary snapshot = value;
            return inventory.thenApply(items -> {
                host.application().execute(() -> {
                    if (!current(epoch)) return;
                    try {
                        if (snapshot == null) throw new IllegalStateException("ReStudio Returned No ReProxy Account Data. Try Again");
                        summary = snapshot;
                        if (domains != null) catalog = domains;
                        ReProxyTarget saved = target();
                        moved = movedTo(saved);
                        connection = ReProxyManager.serverConnection(own(saved));
                        resources = items == null ? List.of() : List.copyOf(items);
                        List<ResourceContainerItem> recognized = new ArrayList<>();
                        collect(resources, recognized);
                        knownPlugins = List.copyOf(recognized);
                        forwarding.admit(resources);
                        loaded = true;
                        loading = false;
                        updateRows();
                        settle(null);
                    } catch (Throwable failure) {
                        loading = false;
                        loaded = true;
                        loadError = ReProxyManager.failureMessage(failure);
                        updateStatus();
                        refresh();
                        settle(failure);
                    }
                });
                return null;
            });
        })).whenComplete((ignored, failure) -> host.application().execute(() -> {
            if (!current(epoch)) {
                settle(new Async.Cancellation());
                return;
            }
            loading = false;
            if (failure != null) {
                loaded = true;
                loadError = ReProxyManager.failureMessage(failure);
                updateStatus();
                refresh();
                settle(failure);
            }
        }));
    }

    private void settle(Throwable failure) {
        List<Async<Void>> pending = List.copyOf(waiters);
        waiters.clear();
        for (Async<Void> waiter : pending) {
            if (failure == null) waiter.complete(null);
            else waiter.fail(failure);
        }
    }

    private void visibility() {
        boolean allowed = addressAllowed();
        networkSetting.setVisible(!allowed);
        view.address.setVisible(allowed);
        if (!allowed) view.ports.setVisible(connection != null);
        pluginsSetting.setVisible(!pluginRows.isEmpty());
    }

    private void updateStatus() {
        boolean assigned = connection != null && connection.address() != null;
        String address = assigned ? ReProxyPublicAddress.connection(connection) : "";
        boolean online = assigned && host.isReProxyForwarded(server);
        String notReady = assigned ? ReProxyServerView.readiness(catalog, connection.address().suffixId()) : "";
        String name = assigned ? address : !loadError.isBlank() ? "Could Not Load Address" : loading ? "Loading Address" : "No Address Yet";
        String detail = busy ? "Updating" : loading ? "Checking This Server's Public Address" : !loadError.isBlank() ? loadError
                : !assigned ? moved.isBlank() ? "Pick An Address With Change So Players Can Join" : "Its Address Moved To " + moved + ". Pick It With Change To Switch Back"
                : online ? "Online. Players Can Join With This Address"
                : !notReady.isBlank() ? notReady : "Offline. Start ReProxy So Players Can Join";
        view.status(name, detail, address, online, notReady.isBlank(), !loadError.isBlank(), busy || loading);
    }

    private void updateRows() {
        updateStatus();
        view.ports(connection == null ? List.of() : connection.endpoints());
        Map<String, PopupRow> nextPlugins = new LinkedHashMap<>();
        for (ResourceContainerItem resource : knownPlugins) {
            String key = ResourceContainerItem.key(resource);
            PopupRow existing = pluginRows.get(key);
            if (existing == null) existing = new PopupRow.Builder("", new PluginRow(resource, ReProxyIntegrations.find(resource))).build();
            nextPlugins.put(key, existing);
        }
        pluginRows.clear();
        pluginRows.putAll(nextPlugins);
        pluginsSetting.setRows(List.copyOf(pluginRows.values()));
        visibility();
        refresh();
    }

    private void collect(List<ResourceContainerItem> items, List<ResourceContainerItem> found) {
        for (ResourceContainerItem resource : items) {
            if (ReProxyIntegrations.find(resource) != null) found.add(resource);
            collect(resource.getChildren(), found);
        }
    }

    private boolean pluginsBusy() {
        return knownPlugins.stream().anyMatch(resource -> forwarding.state(resource).busy());
    }

    private boolean pluginPort(Endpoint endpoint) {
        return forwarding.ownsPort(endpoint.id());
    }

    private Async<Void> attach(String addressId, AddressSpec address, boolean start) {
        if (!addressAllowed()) return Async.failed(new IllegalStateException("Manage This Address From The Network"));
        boolean changing = connection != null && connection.address() != null && (address != null || !connection.address().id().equals(addressId));
        if (changing && host.state(server) != ServerScreenHost.ServerState.STOPPED && host.state(server) != ServerScreenHost.ServerState.CRASHED) {
            return Async.failed(new IllegalStateException("Stop The Server Before Changing Its Address"));
        }
        Connection owner = address != null || summary == null ? null : summary.connections().stream()
                .filter(value -> value.address() != null && value.address().id().equals(addressId)).findFirst().orElse(null);
        boolean foreign = owner != null && !mine(owner.binding());
        return run(() -> (foreign ? take(owner) : Async.<Void>completed(null))
                .thenCompose(ignored -> host.loadReProxyTarget(server))
                .thenCompose(value -> {
                    if (!addressAllowed()) return Async.failed(new IllegalStateException("Manage This Address From The Network"));
                    return ReProxyManager.prepareServer(own(value), addressId, address);
                })
                .thenCompose(value -> host.saveReProxyConnection(server, value))
                .thenCompose(ignored -> changing || foreign ? forwarding.reconcile() : Async.completed(null))
                .thenCompose(ignored -> start ? ReProxyManager.startServer(target()) : Async.completed(null)), start ? "ReProxy Started Here" : "Address Saved");
    }

    private Async<Void> take(Connection owner) {
        ReProxyTarget target = target();
        String stopKey = UUID.randomUUID().toString();
        String registerKey = UUID.randomUUID().toString();
        String changeKey = UUID.randomUUID().toString();
        return ReProxyManager.serverRead(api -> api.connection(owner.id()))
                .thenCompose(current -> "ENABLED".equals(current.desiredState())
                        ? ReProxyManager.serverOperation(api -> api.stop(current.id(), current.revision(), stopKey)).thenCompose(ignored -> ReProxyManager.serverRead(api -> api.connection(owner.id())))
                        : Async.completed(current))
                .thenCompose(current -> ReProxyManager.serverRead(ReProxyClient::bindings).thenCompose(bindings -> {
                    Binding known = bindings.stream().filter(target::matches).findFirst().orElse(null);
                    return (known != null ? Async.completed(known) : ReProxyManager.serverRead(api -> api.registerBinding(target.binding(), registerKey)))
                            .thenCompose(binding -> ReProxyManager.serverOperation(api -> api.updateConnection(current.id(),
                                    new ConnectionPatch(null, binding.id(), ReProxyServerView.retarget(current, binding.id(), target.port()), null), current.revision(), changeKey)));
                }))
                .thenCompose(ignored -> ReProxyManager.refreshSummary()).thenApply(ignored -> null);
    }

    private ReProxyTarget own(ReProxyTarget value) {
        if (value == null || value.connectionId().isBlank() || summary == null) return value;
        Connection saved = summary.connections().stream().filter(item -> item.id().equals(value.connectionId())).findFirst().orElse(null);
        if (saved == null || value.matches(saved.binding())) return value;
        return new ReProxyTarget(value.id(), value.name(), value.port(), value.binding(), "", value.bindingId());
    }

    private String movedTo(ReProxyTarget value) {
        if (value == null || value.connectionId().isBlank() || summary == null) return "";
        Connection saved = summary.connections().stream().filter(item -> item.id().equals(value.connectionId())).findFirst().orElse(null);
        return saved == null || value.matches(saved.binding()) ? "" : saved.name();
    }

    private Async<Void> savePort(Endpoint endpoint, String portName, int targetPort, String protocol) {
        if (connection == null) return Async.failed(new IllegalStateException("Choose An Address First"));
        String id = endpoint == null ? UUID.randomUUID().toString() : endpoint.id();
        String connectionId = connection.id();
        String operation = UUID.randomUUID().toString();
        return run(() -> ReProxyManager.serverChange(target(), connectionId, (api, fresh) -> {
            List<EndpointSpec> endpoints = new ArrayList<>();
            for (Endpoint value : fresh.endpoints()) if (!id.equals(value.id())) endpoints.add(spec(value));
            if (endpoint != null && fresh.endpoints().stream().noneMatch(value -> id.equals(value.id()))) return Async.failed(new IllegalStateException("This Port Was Removed. Refresh And Try Again"));
            Endpoint previous = fresh.endpoints().stream().filter(value -> id.equals(value.id())).findFirst().orElse(null);
            if (previous != null && (pluginsBusy() || "JAVA_HOSTNAME".equals(previous.routingMode()) || pluginPort(previous))) return Async.failed(new IllegalStateException("Manage This Port Through Its Plugin"));
            endpoints.add(new EndpointSpec(id, portName, protocol, "DEDICATED",
                    new Target(fresh.binding().id(), targetPort), previous == null ? PublicPort.auto() : previous.publicPortPolicy(), previous == null || previous.enabled()));
            return api.updateConnection(fresh.id(), new ConnectionPatch(null, null, endpoints, null), fresh.revision(), operation);
        }).thenApply(ignored -> null), "Port Saved");
    }

    private Async<Void> removePort(Endpoint endpoint) {
        if (connection == null || pluginsBusy() || pluginPort(endpoint)) return Async.failed(new IllegalStateException("Manage This Port Through Its Plugin"));
        String id = connection.id();
        String operation = UUID.randomUUID().toString();
        return run(() -> ReProxyManager.serverChange(target(), id, (api, fresh) -> {
            Endpoint existing = fresh.endpoints().stream().filter(value -> endpoint.id().equals(value.id())).findFirst().orElse(null);
            if (existing == null) return Async.failed(new IllegalStateException("This Port Was Already Removed"));
            if (pluginsBusy() || "JAVA_HOSTNAME".equals(existing.routingMode()) || pluginPort(existing)) return Async.failed(new IllegalStateException("Disconnect This Plugin From Plugins"));
            List<EndpointSpec> endpoints = fresh.endpoints().stream().filter(value -> !endpoint.id().equals(value.id())).map(this::spec).toList();
            return api.updateConnection(fresh.id(), new ConnectionPatch(null, null, endpoints, null), fresh.revision(), operation);
        }).thenApply(ignored -> null), "Port Removed");
    }

    private EndpointSpec spec(Endpoint value) {
        return new EndpointSpec(value.id(), value.name(), value.protocol(), value.routingMode(), value.target(), value.publicPortPolicy(), value.enabled());
    }

    private Async<Void> run(Supplier<Async<Void>> operation, String success) {
        if (busy) return Async.failed(new IllegalStateException("ReProxy Is Updating. Try Again Shortly"));
        long epoch = generation;
        try { target(); } catch (Throwable failure) { return Async.failed(failure); }
        busy = true;
        updateStatus();
        refresh();
        Async<Void> result = Async.pending();
        ReProxyServerView.call(operation).whenComplete((ignored, failure) -> host.application().execute(() -> {
            if (current(epoch)) {
                busy = false;
                if (failure == null) host.application().notify(success, "", ReSyncNotificationLevel.SUCCESS);
                loaded = false;
                reload();
            }
            if (failure == null) result.complete(null);
            else result.fail(failure);
        }));
        return result;
    }

    private final class Actions implements ReProxyServerView.Actions {
        @Override
        public Async<Void> power(boolean start) {
            if (connection == null) return Async.failed(new IllegalStateException("Choose An Address First"));
            return run(() -> start ? ReProxyManager.startServer(target()) : ReProxyManager.stopServer(target()), start ? "ReProxy Started" : "ReProxy Stopped");
        }

        @Override
        public Async<Void> use(String addressId, boolean start) {
            return attach(addressId, null, start);
        }

        @Override
        public Async<Void> create(AddressSpec address, boolean start) {
            return attach("", address, start);
        }

        @Override
        public Async<Void> refresh() {
            Async<Void> result = Async.pending();
            waiters.add(result);
            if (!loading) {
                loaded = false;
                if (headless) inventory = null;
                ReProxyServerSettingsController.this.reload();
            }
            return result;
        }

        @Override
        public String kind() {
            return "client";
        }

        @Override
        public boolean loaded() {
            return summary != null;
        }

        @Override
        public List<ReProxyAddresses.Choice> choices() {
            return ReProxyServerView.choices(summary, catalog, connection, ReProxyServerSettingsController.this::mine);
        }

        @Override
        public String current() {
            return connection == null || connection.address() == null ? "" : connection.address().id();
        }

        @Override
        public List<Suffix> domains() {
            return ReProxyServerView.domains(catalog);
        }

        @Override
        public void close() {
            if (headless) cleanup();
        }

        @Override
        public Screen screen() {
            return owner.get();
        }

        @Override
        public Async<Void> savePort(Endpoint endpoint, String name, int port, String protocol) {
            return ReProxyServerSettingsController.this.savePort(endpoint, name, port, protocol);
        }

        @Override
        public Async<Void> removePort(Endpoint endpoint) {
            return ReProxyServerSettingsController.this.removePort(endpoint);
        }

        @Override
        public boolean editable(Endpoint endpoint) {
            return !pluginsBusy() && !pluginPort(endpoint);
        }

        @Override
        public void copy(String value) {
            ScreenManager.getInstance().clipboardHandler().setClipboard(value);
            host.application().notify("Address Copied", value, ReSyncNotificationLevel.SUCCESS);
        }

        @Override
        public void reload() {
            refreshAll();
        }

        @Override
        public String message(Throwable failure) {
            return ReProxyManager.failureMessage(failure);
        }

        @Override
        public void report(Throwable failure) {
            failure(failure);
        }

        @Override
        public void changed() {
            ReProxyServerSettingsController.this.refresh();
        }
    }

    private final class PluginRow extends MountableButtonWidget {
        private final ResourceContainerItem resource;
        private final IconButton toggle;
        private ResourceForwarding.State rendered;
        private boolean pending;
        private String waitingHint = "";

        private PluginRow(ResourceContainerItem resource, ReProxyIntegrations.Integration integration) {
            super(integration.name(), "", "Share This Plugin With Players Through ReProxy", new ArrayList<>(), null);
            this.resource = resource;
            toggle = new IconButton.Builder().imagePath("reverse.png").hint("Share Plugin").size(18, 18).onClick(this::toggle).build();
            addMountedWidget(toggle);
        }

        private void toggle() {
            if (closed || pending) return;
            long epoch = generation;
            pending = true;
            rendered = null;
            waitingHint = "";
            try {
                forwarding.toggle(resource).whenComplete((ignored, failure) -> host.application().execute(() -> {
                    if (closed || generation != epoch) return;
                    pending = false;
                    rendered = null;
                    if (!current(epoch)) return;
                    if (failure != null) failure(failure);
                    loaded = false;
                    reload();
                }));
                notifyWait(forwarding.state(resource));
            } catch (RuntimeException failure) {
                pending = false;
                rendered = null;
                if (current(epoch)) failure(failure);
            }
        }

        @Override
        protected void advanceContent(int mouseX, int mouseY) {
            super.advanceContent(mouseX, mouseY);
            ResourceForwarding.State state = forwarding.state(resource);
            if (!state.equals(rendered)) {
                rendered = state;
                toggle.setIcon(state.busy() || pending ? LOADING : state.connected() ? DISCONNECT : CONNECT);
                toggle.setHint(state.hint());
                setDescription(state.connected() && !state.address().isBlank() ? "Shared At " + state.address()
                        : state.hint().isBlank() ? "Share This Plugin With Players Through ReProxy" : state.hint());
            }
            notifyWait(state);
        }

        private void notifyWait(ResourceForwarding.State state) {
            String hint = state.hint();
            if (closed || !pending || !state.busy() || !(hint.startsWith("Stop ") || hint.startsWith("Start ") || hint.startsWith("Choose ") || hint.startsWith("Enable "))
                    || hint.equals(waitingHint)) return;
            waitingHint = hint;
            host.application().notify("Plugin Connection Queued", hint, ReSyncNotificationLevel.INFO);
        }
    }

    private void refresh() {
        changed.run();
        ScreenManager manager = ScreenManager.getInstance();
        if (manager.getCurrentScreen() instanceof SettingsScreen screen) screen.refreshTab("ReProxy");
        if (manager.getDesktopWindowsOverlay() != null) for (var window : manager.getDesktopWindowsOverlay().getWindows()) {
            if (window.getScreen() instanceof SettingsScreen screen) screen.refreshTab("ReProxy");
        }
    }

    private void failure(Throwable failure) {
        if (ReProxyServerView.cancelled(failure)) return;
        host.application().notify("ReProxy Update Failed", ReProxyManager.failureMessage(failure), ReSyncNotificationLevel.ERROR, failure);
    }

    private static Setting notice(String title, String description) {
        Setting.Builder builder = new Setting.Builder("ReProxy");
        builder.addRow("", ReProxyServerView.card(title, description));
        return builder.build();
    }
}
