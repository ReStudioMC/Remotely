package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.servers.ReProxyTarget;
import redxax.oxy.remotely.servers.reproxy.ReProxyPublicAddress;
import restudio.rebase.reproxy.ReProxyClient;
import restudio.rebase.reproxy.ReProxyModels.Address;
import restudio.rebase.reproxy.ReProxyModels.AddressSpec;
import restudio.rebase.reproxy.ReProxyModels.Binding;
import restudio.rebase.reproxy.ReProxyModels.Catalog;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.reproxy.ReProxyModels.ConnectionPatch;
import restudio.rebase.reproxy.ReProxyModels.ConnectionSpec;
import restudio.rebase.reproxy.ReProxyModels.Endpoint;
import restudio.rebase.reproxy.ReProxyModels.EndpointSpec;
import restudio.rebase.reproxy.ReProxyModels.Operation;
import restudio.rebase.reproxy.ReProxyModels.PublicPort;
import restudio.rebase.reproxy.ReProxyModels.Suffix;
import restudio.rebase.reproxy.ReProxyModels.Summary;
import restudio.rebase.reproxy.ReProxyModels.Target;
import restudio.rebase.reproxy.ReProxyModels;
import restudio.rebase.ui.screens.collaboration.ConfirmButton;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DeletionPopup;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.util.Notification;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static redxax.oxy.remotely.ui.settings.controllers.ReProxyServerView.button;
import static redxax.oxy.remotely.ui.settings.controllers.ReProxyServerView.card;
import static redxax.oxy.remotely.ui.settings.controllers.ReProxyServerView.row;

final class ReProxyAccountSettings {
    private static final String JAVA = "Minecraft Java";
    private final ReProxySettingsCapability capability;
    private final ReProxyTarget target;
    private final ServerActions actions;
    private final ReProxyServerView view;
    private final Runnable saved;
    private Supplier<Screen> owner = () -> ScreenManager.getInstance().getCurrentScreen();
    private final Runnable refresh;
    private final Setting status = new Setting.Builder("ReProxy").build();
    private final Setting connections = new Setting.Builder("Servers").build();
    private final Setting addresses = new Setting.Builder("Addresses").build();
    private final List<Setting> settings = List.of(status, connections, addresses);
    private final Map<String, Connection> connectionValues = new LinkedHashMap<>();
    private final Map<String, Address> addressValues = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> serverWidgets = new LinkedHashMap<>();
    private final List<Async<Void>> waiters = new ArrayList<>();
    private final MountableButtonWidget problem = card("Something Went Wrong", "");
    private final MountableButtonWidget progress = card("Saving Changes", "Please Wait");
    private final MountableButtonWidget notice = card("", "");
    private final IconButton shareButton = button("add.png", "Share A Server", this::share);
    private final IconButton refreshButton = button("reload.png", "Refresh", this::tryAgain);
    private final IconButton claimButton = button("add.png", "New Address", this::claimAddress);
    private final PopupRow problemRow = row(problem);
    private final PopupRow progressRow = row(progress);
    private final PopupRow noticeRow = row(notice);
    private final PopupRow serversHeader = row(new MountableButtonWidget.Builder("Shared Servers").iconPath("server.png")
            .description("Servers Players Can Join Through A Public Address").addWidget(shareButton).addWidget(refreshButton).build());
    private final PopupRow addressesHeader = row(new MountableButtonWidget.Builder("Addresses").iconPath("link.png")
            .description("Names Players Type To Join Your Servers").addWidget(claimButton).build());
    private final PopupRow noServersRow = new PopupRow.Builder("", new AnimatedButton.Builder().label("No Shared Servers Yet").active(false).build()).build();
    private final PopupRow noAddressesRow = new PopupRow.Builder("", new AnimatedButton.Builder().label("No Addresses Yet").active(false).build()).build();
    private final AccountActions accountActions = new AccountActions();
    private List<PopupRow> serverRows = List.of();
    private List<PopupRow> addressRows = List.of();
    private Map<String, String> targetNames = Map.of();
    private List<ReProxySettingsCapability.ServerTarget> targets = List.of();
    private ReProxySettingsCapability.ServerTarget pending;
    private PopupRow pendingRow;
    private ReProxyAccountSettings child;
    private String expanded = "";
    private Summary summary;
    private Catalog catalog;
    private String account = "";
    private String stamp = "";
    private String error = "";
    private String working = "Saving Changes";
    private String preferred = "";
    private boolean loading;
    private boolean busy;
    private boolean closed;
    private boolean quiet;
    private boolean startingConnection;
    private boolean link;
    private long generation;
    private long request;
    private ReProxyClient.Poll poll;
    private Supplier<Async<Operation>> retry;
    private Consumer<Operation> settled;
    private Operation receipt;
    private Runnable loadedAction;
    private Async<Void> controlResult;
    private Async<Void> outcome;

    ReProxyAccountSettings(ReProxySettingsCapability capability, Runnable refresh, ReProxyTarget target) {
        this(capability, refresh, target, () -> {});
    }

    private ReProxyAccountSettings(ReProxySettingsCapability capability, Runnable refresh, ReProxyTarget target, Runnable saved) {
        this.capability = capability;
        this.refresh = refresh;
        this.target = target;
        this.saved = saved;
        actions = target == null ? null : new ServerActions();
        view = target == null ? null : new ReProxyServerView(actions);
        problem.addMountedWidget(button("reload.png", "Try Again", this::tryAgain));
        updateStatus();
        render();
    }

    void owner(Supplier<Screen> owner) {
        this.owner = owner;
    }

    ReProxyAddresses addresses() {
        return actions;
    }

    private List<Connection> visibleConnections() {
        return summary == null ? List.of() : summary.connections().stream().filter(connection -> target == null || target.matches(connection.binding())).toList();
    }

    private Connection serverConnection() {
        List<Connection> choices = visibleConnections();
        return choices.stream().filter(connection -> connection.id().equals(preferred)).findFirst()
                .or(() -> choices.stream().filter(connection -> "ENABLED".equals(connection.desiredState())).findFirst())
                .orElse(choices.isEmpty() ? null : choices.getFirst());
    }

    Async<Void> changeServer(String id, boolean enabled) {
        if (closed || busy || controlResult != null) return Async.failed(new IllegalStateException("The Connection Is Updating. Try Again Shortly"));
        Async<Void> result = Async.pending();
        controlResult = result;
        if (retry != null || receipt != null) {
            retryAction();
            return result.thenCompose(ignored -> changeServer(id, enabled));
        }
        if (!enabled) {
            long epoch = generation;
            String identity = account;
            if (!valid(epoch, identity) || !capability.availability().available()) {
                completeControl(new Async.Cancellation());
                return result;
            }
            request++;
            loading = false;
            String key = capability.operationKey();
            mutate(() -> latest(id, current -> {
                if (!valid(epoch, identity)) return Async.failed(new Async.Cancellation());
                if (!id.equals(current.id()) || !capability.connectionAvailability(current).available()) {
                    return Async.failed(new SecurityException("The Saved Connection Belongs To Another Server"));
                }
                return capability.client().stop(id, current.revision(), key);
            }), this::changed);
            return result;
        }
        load(() -> {
            if (!connectionValues.containsKey(id)) {
                completeControl(new IllegalStateException("Refresh And Choose This Server's Connection"));
                return;
            }
            String key = capability.operationKey();
            mutate(() -> latest(id, current -> startConnection(current, key)), this::changed, false, true);
        });
        return result;
    }

    private void completeControl(Throwable failure) {
        Async<Void> result = controlResult;
        controlResult = null;
        if (result == null) return;
        if (failure == null) result.complete(null);
        else result.fail(failure);
    }

    private List<Binding> visibleBindings() {
        return summary == null ? List.of() : summary.bindings().stream().filter(binding -> target == null || target.matches(binding)).toList();
    }

    List<Setting> settings() {
        adoptAccount();
        if (closed) return view == null ? settings : List.of(view.address, view.ports);
        if (!capability.authenticated()) {
            notice.setName("Sign In Required");
            notice.setDescription("Sign In To ReStudio To Share Your Servers");
            status.setRows(List.of(noticeRow));
            return List.of(status);
        }
        if (!capability.availability().available()) {
            notice.setName("ReProxy Unavailable");
            notice.setDescription(capability.availability().reason());
            status.setRows(List.of(noticeRow));
            return List.of(status);
        }
        if (summary == null && !loading && error.isBlank()) load();
        if (view != null) return List.of(view.address, view.ports);
        if (status.getRows().contains(noticeRow)) updateStatus();
        return settings;
    }

    void cleanup() {
        closed = true;
        generation++;
        request++;
        closeEditor();
        collapse();
        loading = false;
        busy = false;
        loadedAction = null;
        cancelObservation();
        completeControl(new Async.Cancellation());
        completeOutcome(new Async.Cancellation());
        settleWaiters(new Async.Cancellation());
    }

    void activate(boolean load) {
        closed = false;
        adoptAccount();
        if (load && capability.authenticated() && capability.availability().available()) load();
    }

    private String currentAccount() {
        return capability.authenticated() ? safe(capability.accountId()) : "";
    }

    private void adoptAccount() {
        String identity = currentAccount();
        if (!identity.equals(account)) {
            invalidate();
            account = identity;
        }
    }

    private void invalidate() {
        generation++;
        request++;
        closeEditor();
        collapse();
        cancelObservation();
        summary = null;
        catalog = null;
        targetNames = Map.of();
        targets = List.of();
        pending = null;
        stamp = "";
        error = "";
        preferred = "";
        loading = false;
        busy = false;
        retry = null;
        receipt = null;
        settled = null;
        loadedAction = null;
        completeControl(new Async.Cancellation());
        completeOutcome(new Async.Cancellation());
        settleWaiters(new Async.Cancellation());
        connectionValues.clear();
        addressValues.clear();
        serverWidgets.clear();
        serverRows = List.of();
        addressRows = List.of();
        updateStatus();
        render();
    }

    private void cancelObservation() {
        if (poll != null) poll.cancel();
        poll = null;
    }

    private void load() {
        load(null);
    }

    private void load(Runnable ready) {
        adoptAccount();
        if (closed || busy || !capability.authenticated() || !capability.availability().available()) return;
        if (ready != null) loadedAction = ready;
        if (loading) return;
        long id = ++request;
        long epoch = generation;
        String identity = account;
        loading = true;
        error = "";
        updateStatus();
        Async<Summary> accountRead;
        Async<Catalog> catalogRead;
        Async<List<ReProxySettingsCapability.ServerTarget>> targetsRead;
        try {
            accountRead = timeout(capability.client().summary());
            catalogRead = timeout(capability.client().catalog());
            targetsRead = timeout(capability.serverTargets());
        } catch (RuntimeException failure) {
            loading = false;
            loadedAction = null;
            error = failure(failure);
            completeControl(failure);
            settleWaiters(failure);
            updateStatus();
            refresh.run();
            return;
        }
        Async.allOf(accountRead.exceptionally(problem -> null), catalogRead.exceptionally(problem -> null), targetsRead.exceptionally(problem -> null))
                .whenComplete((ignored, failure) -> ui(() -> {
                    if (closed || epoch != generation || id != request) return;
                    if (!identity.equals(currentAccount())) {
                        adoptAccount();
                        if (capability.authenticated() && capability.availability().available()) load();
                        refresh.run();
                        return;
                    }
                    loading = false;
                    Throwable loadFailure = accountRead.failure() != null ? accountRead.failure() : catalogRead.failure();
                    if (loadFailure != null && catalogRead.failure() != null && catalogRead.failure() != loadFailure) loadFailure.addSuppressed(catalogRead.failure());
                    try {
                        if (targetsRead.failure() == null && targetsRead.value() != null) {
                            Map<String, String> names = new LinkedHashMap<>();
                            for (ReProxySettingsCapability.ServerTarget value : targetsRead.value()) names.put(bindingKey(value.binding()), value.name());
                            Map<String, String> next = Map.copyOf(names);
                            if (!next.equals(targetNames)) stamp = "";
                            targetNames = next;
                            targets = List.copyOf(targetsRead.value());
                        }
                        if (catalogRead.failure() == null) catalog = catalogRead.value();
                        if (accountRead.failure() == null) admit(accountRead.value());
                        if (accountRead.failure() != null) error = failure(accountRead.failure());
                        if (catalogRead.failure() != null) error = (error.isBlank() ? "" : error + " | ") + failure(catalogRead.failure());
                    } catch (RuntimeException problem) {
                        if (loadFailure != null && loadFailure != problem) problem.addSuppressed(loadFailure);
                        loadFailure = problem;
                        error = failure(problem);
                    }
                    if (loadFailure == null && summary == null) {
                        error = "ReStudio Returned No ReProxy Account Data. Try Again";
                        loadFailure = new IllegalStateException(error);
                    }
                    updateStatus();
                    render();
                    refresh.run();
                    settleWaiters(loadFailure);
                    Runnable action = loadedAction;
                    loadedAction = null;
                    if (loadFailure != null) completeControl(loadFailure);
                    else if (action != null) action.run();
                }));
    }

    private Async<Void> reloaded() {
        closed = false;
        adoptAccount();
        if (!capability.authenticated()) return Async.failed(new IllegalStateException("Sign In To ReStudio To Use ReProxy"));
        if (!capability.availability().available()) return Async.failed(new IllegalStateException(capability.availability().reason()));
        Async<Void> result = Async.pending();
        waiters.add(result);
        if (busy) return result;
        load();
        if (!loading) settleWaiters(new IllegalStateException(error.isBlank() ? "ReProxy Could Not Load Your Addresses. Try Again" : error));
        return result;
    }

    private void settleWaiters(Throwable failure) {
        List<Async<Void>> pendingWaiters = List.copyOf(waiters);
        waiters.clear();
        for (Async<Void> waiter : pendingWaiters) {
            if (failure == null) waiter.complete(null);
            else waiter.fail(failure);
        }
    }

    private void admit(Summary value) {
        if (value == null) return;
        summary = value;
        String identity = account + ":" + value.revision() + ":" + (catalog == null ? "" : catalog.revision());
        if (identity.equals(stamp)) return;
        stamp = identity;
        connectionValues.clear();
        addressValues.clear();
        for (Connection connection : visibleConnections()) connectionValues.put(connection.id(), connection);
        for (Address address : value.addresses()) addressValues.put(address.id(), address);
        if (view != null) return;
        serverWidgets.clear();
        serverRows = connectionValues.values().stream().map(this::serverRow).toList();
        addressRows = value.addresses().stream().map(this::addressRow).toList();
        if (pending != null && serverWidgets.containsKey(bindingKey(pending.binding()))) {
            pending = null;
            pendingRow = null;
        }
    }

    private void render() {
        if (view != null) {
            renderServer();
            return;
        }
        List<PopupRow> nextConnections = new ArrayList<>();
        List<PopupRow> nextAddresses = new ArrayList<>();
        if (summary != null) {
            nextConnections.add(serversHeader);
            if (pendingRow != null) nextConnections.add(pendingRow);
            nextConnections.addAll(serverRows);
            if (pendingRow == null && serverRows.isEmpty()) nextConnections.add(noServersRow);
            nextAddresses.add(addressesHeader);
            nextAddresses.addAll(addressRows);
            if (addressRows.isEmpty()) nextAddresses.add(noAddressesRow);
        }
        if (!connections.getRows().equals(nextConnections)) connections.setRows(nextConnections);
        if (!addresses.getRows().equals(nextAddresses)) addresses.setRows(nextAddresses);
        layoutChild();
    }

    private void renderServer() {
        Connection connection = serverConnection();
        boolean assigned = connection != null && connection.address() != null;
        String address = assigned ? ReProxyPublicAddress.connection(connection) : "";
        boolean online = ReProxyServerView.online(connection);
        String notReady = connectionReadiness(connection);
        String name = assigned ? address : summary == null && !error.isBlank() ? "Could Not Load Address" : summary == null ? "Loading Address" : "No Address Yet";
        String detail = busy ? working : loading ? "Checking This Server's Public Address" : !error.isBlank() ? error
                : connection == null ? "Pick An Address With Change, Or Type A New Name There"
                : !notReady.isBlank() ? notReady
                : online ? "Online. Players Can Join With This Address" : state(connection);
        view.status(name, detail, address, connection != null && controlStops(connection),
                notReady.isBlank(), !error.isBlank(), busy || loading);
        view.ports(connection == null ? List.of() : connection.endpoints());
    }

    private String connectionReadiness(Connection connection) {
        return connection == null || connection.address() == null ? "" : ReProxyServerView.readiness(catalog, connection.address().suffixId());
    }

    private String state(Connection connection) {
        if (!safe(connection.pendingOperationId()).isBlank()) return "Saving Changes";
        boolean enabled = "ENABLED".equals(connection.desiredState());
        String issue = ReProxyServerView.problem(connection.lastError());
        if (!issue.isBlank()) return issue;
        if (!connectionReadiness(connection).isBlank()) return "Domain Not Ready";
        if (!enabled) return "Stopped";
        return ReProxyServerView.online(connection) ? "Online" : readableState(connection.state());
    }

    private PopupRow serverRow(Connection connection) {
        String id = connection.id();
        boolean enabled = controlStops(connection);
        String address = ReProxyPublicAddress.connection(connection);
        String server = bindingText(connection.binding());
        String key = bindingKey(connection.binding());
        MountableButtonWidget widget = new MountableButtonWidget.Builder(safe(connection.name()))
                .description((address.isBlank() ? "No Address" : address) + " · " + state(connection) + " · " + plural(connection.endpoints().size(), "Port"))
                .hiddenText(server.equals(connection.name()) ? "Click For Address And Ports" : server)
                .addWidget(button(enabled ? "stop.png" : "start.png", enabled ? "Stop ReProxy" : "Start ReProxy", () -> toggleConnection(id)))
                .addWidget(new ConfirmButton("delete.png", "Remove From ReProxy", () -> !busy, () -> deleteConnection(id))).build();
        if (connection.binding() != null) widget.setOnClick(() -> expand(key, connection.binding().id(), safe(connection.name()), connection.binding(), javaPort(connection)));
        String raw = safe(connection.lastError());
        if (!raw.isBlank()) widget.setHint(readable(raw));
        if (!serverWidgets.containsKey(key)) serverWidgets.put(key, widget);
        return row(widget);
    }

    private PopupRow addressRow(Address address) {
        String id = address.id();
        boolean active = "ACTIVE".equalsIgnoreCase(address.status());
        List<Connection> users = active ? summary.connections().stream()
                .filter(connection -> connection.address() != null && id.equals(connection.address().id())).toList() : List.of();
        String display = active ? users.stream().map(ReProxyPublicAddress::connection).filter(value -> !value.isBlank()).findFirst()
                .orElseGet(() -> safe(address.publicHost())) : safe(address.publicHost());
        MountableButtonWidget.Builder builder = new MountableButtonWidget.Builder(display).description(addressUse(address, users));
        if (!active) {
            builder.addWidget(button("reload.png", "Restore Address", () -> restoreAddress(id)))
                    .addWidget(button("close.png", "Remove From List", () -> dismissAddress(id)));
        } else {
            builder.addWidget(button("clipboard.png", "Copy Address", () -> copy(display)))
                    .addWidget(new ConfirmButton("delete.png", "Delete Address", () -> !busy, () -> deleteAddress(id)));
        }
        return row(builder.build());
    }

    private void updateStatus() {
        if (view != null) {
            renderServer();
            return;
        }
        boolean idle = !busy && !loading;
        refreshButton.setActive(idle);
        shareButton.setActive(idle && summary != null);
        claimButton.setActive(idle && summary != null && catalog != null);
        problem.setDescription(error);
        progress.setName(loading ? "Loading" : working);
        List<PopupRow> rows = new ArrayList<>();
        if (busy || loading && summary == null) rows.add(progressRow);
        if (!error.isBlank()) rows.add(problemRow);
        status.setRows(rows);
    }

    private void tryAgain() {
        if (retry != null || receipt != null) retryAction();
        else load();
    }

    private void share() {
        Screen screen = owner.get();
        if (screen == null || summary == null || busy) return;
        List<ReProxySettingsCapability.ServerTarget> choices = targets.stream().filter(value -> !serverWidgets.containsKey(bindingKey(value.binding()))).toList();
        if (choices.isEmpty()) {
            notifyFailure(targets.isEmpty() ? "No Servers To Share. Create Or Pair A Server First" : "Every Server Is Already Shared. Click One Below To Manage It");
            return;
        }
        ItemSelectorWidget.Builder builder = new ItemSelectorWidget.Builder(screen).size(Math.min(340, Math.max(220, screen.width - 20)), 240)
                .entryHeight(22).searchPlaceholder("Search Servers").emptyMessage("No Servers");
        for (ReProxySettingsCapability.ServerTarget value : choices) builder.addItem(value.name(), "server.png", "Give It A Public Address", value.name(), () -> {
            collapse();
            pending = value;
            MountableButtonWidget widget = new MountableButtonWidget.Builder(value.name()).description("Not Shared Yet. Pick An Address Below").build();
            widget.setOnClick(() -> {
                collapse();
                render();
                refresh.run();
            });
            pendingRow = row(widget);
            serverWidgets.put(bindingKey(value.binding()), widget);
            Binding binding = summary.bindings().stream().filter(item -> same(item, value.binding())).findFirst().orElse(value.binding());
            expand(bindingKey(value.binding()), value.id(), value.name(), binding, 25565);
        });
        ItemSelectorWidget selector = builder.build();
        screen.addDrawableChild(selector);
        selector.show(Math.max(4, Math.min(shareButton.getX(), screen.width - selector.getWidth() - 4)),
                Math.max(4, Math.min(shareButton.getY() + shareButton.getHeight() + 2, screen.height - selector.getHeight() - 4)));
    }

    private void expand(String key, String id, String name, Binding binding, int port) {
        if (key.equals(expanded)) {
            collapse();
            render();
            refresh.run();
            return;
        }
        if (busy) return;
        closeEditor();
        collapse(key);
        expanded = key;
        child = new ReProxyAccountSettings(capability, this::childChanged, new ReProxyTarget(safe(id).isBlank() ? name : id, name, port, binding), this::load);
        child.link = true;
        child.owner(owner);
        child.activate(true);
        render();
        refresh.run();
    }

    private void childChanged() {
        layoutChild();
        refresh.run();
    }

    private void layoutChild() {
        if (child == null) return;
        MountableButtonWidget widget = serverWidgets.get(expanded);
        if (widget == null) {
            collapse();
            return;
        }
        widget.setEmbeddedBody(child.view.widgets(), true);
    }

    private void collapse() {
        collapse("");
    }

    private void collapse(String keep) {
        if (child != null) child.cleanup();
        child = null;
        MountableButtonWidget widget = serverWidgets.get(expanded);
        if (widget != null) widget.setEmbeddedBody(null, false);
        expanded = "";
        if (pending != null && !bindingKey(pending.binding()).equals(keep)) {
            serverWidgets.remove(bindingKey(pending.binding()));
            pending = null;
            pendingRow = null;
        }
    }

    private int javaPort(Connection connection) {
        if (connection == null) return 25565;
        return connection.endpoints().stream().filter(endpoint -> "JAVA_HOSTNAME".equals(endpoint.routingMode()) && endpoint.target() != null)
                .map(endpoint -> endpoint.target().port()).findFirst().orElse(25565);
    }

    private void claimAddress() {
        if (busy || summary == null) return;
        collapse();
        ReProxyPicker.create(owner.get(), accountActions, "", false, request -> { });
    }

    private void closeEditor() {
        if (view != null) view.close();
    }

    private void toggleConnection(String id) {
        Connection connection = connectionValues.get(id);
        if (connection == null || busy) return;
        boolean stop = controlStops(connection);
        if (!stop) {
            ReProxySettingsCapability.Availability available = capability.connectionAvailability(connection);
            String notReady = connectionReadiness(connection);
            if (!available.available() || !notReady.isBlank()) {
                notifyFailure(!notReady.isBlank() ? notReady : available.reason());
                return;
            }
        }
        String key = capability.operationKey();
        mutate(() -> latest(id, current -> stop ? capability.client().stop(id, current.revision(), key) : startConnection(current, key)),
                this::changed, false, !stop);
    }

    private void deleteConnection(String id) {
        Connection connection = connectionValues.get(id);
        Screen screen = owner.get();
        if (connection == null || busy || screen == null) return;
        List<AnimatedWidget> entries = new ArrayList<>();
        entries.add(DeletionPopup.entry(connection.name(), "server.png"));
        if (connection.address() != null) entries.add(DeletionPopup.entry(connection.address().publicHost(), "reverse.png"));
        DeletionPopup.show(screen, entries,
                DeletionPopup.Action.of("Remove Server", "delete.png", true, popup -> {
                    popup.hide();
                    removeConnection(connection, false);
                }),
                DeletionPopup.Action.of("Remove With Address", "delete.png", true, popup -> {
                    popup.hide();
                    removeConnection(connection, true);
                }));
    }

    private void removeConnection(Connection connection, boolean releaseAddress) {
        String key = capability.operationKey();
        if (bindingKey(connection.binding()).equals(expanded)) collapse();
        mutate(() -> capability.detachConnection(connection).thenCompose(ignored -> latest(connection.id(),
                current -> capability.client().deleteConnection(current.id(), releaseAddress, current.revision(), key))),
                operation -> capability.connectionDeleted(connection.id()));
    }

    private void deleteAddress(String id) {
        if (!addressValues.containsKey(id) || summary == null || busy || closed) return;
        List<Connection> affected = summary.connections().stream().filter(connection -> connection.address() != null && id.equals(connection.address().id())).toList();
        String key = capability.operationKey();
        mutate(() -> Async.allOf(affected.stream().map(capability::detachConnection).toArray(Async<?>[]::new))
                .thenCompose(ignored -> timeout(capability.client().address(id)))
                .thenCompose(current -> capability.client().deleteAddress(id, current.revision(), key)), operation -> affected.forEach(connection -> capability.connectionDeleted(connection.id())));
    }

    private void restoreAddress(String id) {
        Address address = addressValues.get(id);
        if (address == null || busy || "ACTIVE".equalsIgnoreCase(address.status())) return;
        String key = capability.operationKey();
        mutate(() -> timeout(capability.client().address(id)).thenCompose(current -> capability.client().restoreAddress(id, current.revision(), key)), this::changed);
    }

    private void dismissAddress(String id) {
        Address address = addressValues.get(id);
        if (address == null || busy || "ACTIVE".equalsIgnoreCase(address.status())) return;
        String key = capability.operationKey();
        mutate(() -> timeout(capability.client().address(id)).thenCompose(current -> capability.client().dismissAddress(id, current.revision(), key)), this::changed);
    }

    private Async<Void> assign(String addressId, AddressSpec address, boolean start) {
        if (address != null && loading) {
            long epoch = generation;
            String identity = account;
            return reloaded().thenCompose(ignored -> valid(epoch, identity)
                    ? assign(addressId, address, start) : Async.failed(new Async.Cancellation()));
        }
        if (summary == null) return Async.failed(new IllegalStateException("Refresh And Try Again"));
        Connection owner = address != null ? visibleConnections().stream().filter(connection -> connection.address() != null
                && address.label().equals(connection.address().label()) && address.suffixId().equals(connection.address().suffixId())).findFirst().orElse(null)
                : addressId == null ? null : summary.connections().stream()
                .filter(value -> value.address() != null && addressId.equals(value.address().id())).findFirst().orElse(null);
        if (owner != null && target.matches(owner.binding())) {
            preferred = owner.id();
            renderServer();
            refresh.run();
            return start ? startHere(owner) : Async.completed(null);
        }
        if (owner != null) return take(owner, start);
        Connection connection = serverConnection();
        String claimKey = capability.operationKey();
        String key = capability.operationKey();
        String startKey = capability.operationKey();
        if (connection == null) {
            String registration = capability.operationKey();
            return mutate(() -> starting(binding(registration).thenCompose(binding -> capability.client().createConnection(new ConnectionSpec(target.name(), addressId, address, binding.id(),
                    List.of(new EndpointSpec(JAVA, "TCP", "JAVA_HOSTNAME", new Target(binding.id(), target.port()), PublicPort.auto(), true)), "STOPPED"), key)), start, startKey),
                    this::adopted, true, start);
        }
        Supplier<Async<String>> chosen = address == null ? () -> Async.completed(addressId)
                : () -> settled(capability.client().claimAddress(address.label(), address.suffixId(), claimKey)).thenCompose(operation -> operation.address() != null
                ? Async.completed(operation.address().id()) : Async.<String>failed(new IllegalStateException("Could Not Claim This Address")));
        return mutate(() -> starting(chosen.get().thenCompose(id -> latest(connection.id(), current -> capability.client().updateConnection(current.id(),
                new ConnectionPatch(null, null, ReProxyServerView.retarget(current, current.binding().id(), target.port()), null, id), current.revision(), key))), start, startKey),
                this::adopted, true, start);
    }

    private Async<Operation> starting(Async<Operation> request, boolean start, String key) {
        if (!start) return request;
        return settled(request).thenCompose(operation -> latest(operation.resourceId(), current -> startConnection(current, key)));
    }

    private Async<Void> take(Connection owner, boolean start) {
        preferred = owner.id();
        String stopKey = capability.operationKey();
        String registration = capability.operationKey();
        String changeKey = capability.operationKey();
        String startKey = capability.operationKey();
        int port = target.port();
        return mutate(() -> starting(fresh(owner.id())
                .thenCompose(current -> "ENABLED".equals(current.desiredState())
                        ? settled(capability.client().stop(current.id(), current.revision(), stopKey)).thenCompose(ignored -> fresh(owner.id()))
                        : Async.completed(current))
                .thenCompose(current -> binding(registration).thenCompose(binding -> capability.client().updateConnection(current.id(),
                        new ConnectionPatch(null, binding.id(), ReProxyServerView.retarget(current, binding.id(), port), null), current.revision(), changeKey))), start, startKey),
                this::adopted, true, start);
    }

    private Async<Void> startHere(Connection connection) {
        ReProxySettingsCapability.Availability available = capability.connectionAvailability(connection);
        if (!available.available()) return Async.failed(new IllegalStateException(available.reason()));
        String notReady = connectionReadiness(connection);
        if (!notReady.isBlank()) return Async.failed(new IllegalStateException(notReady));
        String key = capability.operationKey();
        return mutate(() -> latest(connection.id(), current -> startConnection(current, key)), this::changed, true, true);
    }

    private boolean controlStops(Connection connection) {
        return "ENABLED".equals(connection.desiredState());
    }

    private Async<Operation> startConnection(Connection connection, String key) {
        String pending = connection.pendingOperationId();
        if (!"ENABLED".equals(connection.desiredState()) || pending == null || pending.isBlank()) {
            return capability.client().start(connection.id(), connection.revision(), key);
        }
        return capability.client().operation(pending).thenCompose(operation -> connection.id().equals(operation.resourceId())
                ? Async.completed(operation) : Async.failed(new SecurityException("The Pending Change Belongs To Another Connection")));
    }

    private Async<Operation> latest(String id, Function<Connection, Async<Operation>> action) {
        return fresh(id).thenCompose(action::apply);
    }

    private Async<Connection> fresh(String id) {
        return timeout(capability.client().connection(id));
    }

    private Async<Binding> binding(String key) {
        Binding known = visibleBindings().stream().findFirst().orElse(null);
        return known != null ? Async.completed(known) : capability.client().registerBinding(target.binding(), key);
    }

    private Async<Operation> settled(Async<Operation> request) {
        return request.thenCompose(operation -> capability.client().settle(operation, Duration.ofSeconds(90), Clock.system(), TaskSchedulers.current()).result())
                .thenCompose(operation -> operation != null && operation.succeeded() ? Async.completed(operation)
                        : Async.<Operation>failed(operation == null || operation.error() == null
                                ? new IllegalStateException("Could Not Complete This Change") : new ReProxyClient.Failure(operation.error())));
    }

    private Async<Void> mutate(Supplier<Async<Operation>> command, Consumer<Operation> onSettled) {
        return mutate(command, onSettled, false);
    }

    private Async<Void> mutate(Supplier<Async<Operation>> command, Consumer<Operation> onSettled, boolean silent) {
        return mutate(command, onSettled, silent, false);
    }

    private Async<Void> mutate(Supplier<Async<Operation>> command, Consumer<Operation> onSettled, boolean silent, boolean start) {
        if (closed || busy) return Async.failed(new IllegalStateException("A Change Is Still Being Saved. Try Again Shortly"));
        retry = command;
        settled = onSettled;
        receipt = null;
        quiet = silent;
        startingConnection = start;
        Async<Void> result = Async.pending();
        outcome = result;
        submit();
        return result;
    }

    private void completeOutcome(Throwable failure) {
        Async<Void> result = outcome;
        outcome = null;
        if (result == null) return;
        if (failure == null) result.complete(null);
        else result.fail(failure);
    }

    private void submit() {
        if (closed || busy || retry == null) return;
        long epoch = generation;
        String identity = account;
        busy = true;
        error = "";
        working = "Saving Changes";
        updateStatus();
        refresh.run();
        Async<Operation> action;
        try {
            action = retry.get();
        } catch (RuntimeException failure) {
            action = Async.failed(failure);
        }
        timeout(action).whenComplete((operation, failure) -> ui(() -> {
            if (!valid(epoch, identity)) {
                abandon(epoch);
                return;
            }
            if (failure != null || operation == null) finish(null, failure, epoch, identity);
            else {
                receipt = operation;
                observe(operation, epoch, identity);
            }
        }));
    }

    private void observe(Operation operation, long epoch, String identity) {
        working = "Saving Changes";
        updateStatus();
        if (!operation.failed() && operation.connection() != null) {
            Async<Void> reconciliation;
            try { reconciliation = capability.reconcileConnection(operation.connection(), startingConnection); }
            catch (RuntimeException failure) { reconciliation = Async.failed(failure); }
            AsyncTools.withTimeout(reconciliation, TaskSchedulers.current(), Duration.ofSeconds(90)).whenComplete((ignored, failure) -> ui(() -> {
                if (!valid(epoch, identity)) {
                    abandon(epoch);
                    return;
                }
                if (failure != null) {
                    failReconciliation(operation, failure, epoch, identity);
                    return;
                }
                settle(operation, epoch, identity);
            }));
            return;
        }
        settle(operation, epoch, identity);
    }

    private void failReconciliation(Operation operation, Throwable failure, long epoch, String identity) {
        Connection attempted = operation.connection();
        if (!startingConnection || !"ENABLED".equals(attempted.desiredState()) || !operation.id().equals(attempted.pendingOperationId())) {
            finish(null, failure, epoch, identity);
            return;
        }
        String key = capability.operationKey();
        timeout(fresh(attempted.id()).thenCompose(current -> {
            if (!valid(epoch, identity) || !operation.id().equals(current.pendingOperationId())) return Async.completed(null);
            return capability.client().stop(current.id(), current.revision(), key);
        })).whenComplete((stopping, rollbackFailure) -> ui(() -> {
            if (rollbackFailure != null && rollbackFailure != failure) failure.addSuppressed(rollbackFailure);
            finish(null, failure, epoch, identity);
        }));
    }

    private void settle(Operation operation, long epoch, String identity) {
        poll = capability.client().settle(operation, Duration.ofSeconds(90), Clock.system(), TaskSchedulers.current());
        poll.result().whenComplete((value, failure) -> ui(() -> finish(value, failure, epoch, identity)));
    }

    private void abandon(long epoch) {
        if (closed || epoch != generation || !busy) return;
        poll = null;
        busy = false;
        retry = null;
        receipt = null;
        settled = null;
        IllegalStateException failure = new IllegalStateException("ReProxy Lost Access To This Server. Try Again");
        completeControl(failure);
        completeOutcome(failure);
        settleWaiters(failure);
        updateStatus();
        refresh.run();
    }

    private void finish(Operation operation, Throwable failure, long epoch, String identity) {
        if (!valid(epoch, identity)) {
            abandon(epoch);
            return;
        }
        poll = null;
        busy = false;
        if (failure != null || operation == null || !operation.succeeded()) {
            String message = failure != null ? failure(failure) : operation == null ? "Operation Response Is Missing"
                    : operation.error() == null ? "Operation Failed" : structured(operation.error());
            if (quiet || startingConnection) {
                retry = null;
                receipt = null;
                settled = null;
            }
            if (!quiet) {
                error = message;
                if (controlResult == null) notifyFailure(message, failure);
            }
            Throwable cause = failure != null ? failure : operation != null && operation.error() != null
                    ? new ReProxyClient.Failure(operation.error()) : new IllegalStateException(message);
            completeControl(cause);
            completeOutcome(cause);
            saved.run();
            load();
        } else {
            receipt = null;
            retry = null;
            error = "";
            if (settled != null) settled.accept(operation);
            settled = null;
            completeControl(null);
            completeOutcome(null);
            saved.run();
            load();
        }
        updateStatus();
        refresh.run();
    }

    private void retryAction() {
        if (busy || closed) return;
        if (receipt == null) submit();
        else {
            busy = true;
            error = "";
            observe(receipt, generation, account);
        }
    }

    private void changed(Operation operation) {
        if (operation.connection() != null) capability.connectionChanged(operation.connection());
    }

    private void adopted(Operation operation) {
        changed(operation);
        if (operation.connection() != null) preferred = operation.connection().id();
        if (!link || operation.connection() == null) return;
        timeout(capability.selectConnection(operation.connection())).whenComplete((ignored, failure) -> ui(() -> {
            if (failure != null && !ReProxyServerView.cancelled(failure)) notifyFailure(failure(failure), failure);
        }));
    }

    private boolean valid(long epoch, String identity) {
        return !closed && epoch == generation && identity.equals(account) && identity.equals(currentAccount()) && capability.authenticated();
    }

    private void copy(String value) {
        if (value.isBlank()) return;
        capability.copyAddress(value);
        new Notification("Address Copied", value, Notification.Type.SUCCESS);
    }

    private String bindingText(Binding binding) {
        if (binding == null) return "Server Unavailable";
        String name = targetNames.get(bindingKey(binding));
        if (name != null && !name.isBlank()) return name;
        String kind = "LOCAL".equals(binding.kind()) ? "Local Server" : "HOSTED".equals(binding.kind()) ? "Hosted Server" : "Paired Server";
        if (summary == null) return kind;
        List<Binding> peers = summary.bindings().stream().filter(value -> safe(value.kind()).equals(safe(binding.kind()))).toList();
        for (int index = 0; index < peers.size(); index++) {
            if (peers.get(index).id().equals(binding.id())) return peers.size() == 1 ? kind : kind + " " + (index + 1);
        }
        return kind;
    }

    private String bindingKey(Binding binding) {
        if (binding == null) return "";
        return binding.kind() + ":" + safe(binding.instanceId()) + ":" + safe(binding.serverId()) + ":" + safe(binding.agentId());
    }

    private boolean same(Binding first, Binding second) {
        if (first == null || second == null || !Objects.equals(first.kind(), second.kind())) return false;
        if ("LOCAL".equals(first.kind())) return Objects.equals(first.instanceId(), second.instanceId());
        return Objects.equals(first.serverId(), second.serverId()) && Objects.equals(first.agentId(), second.agentId());
    }

    private String addressUse(Address address, List<Connection> users) {
        if (!"ACTIVE".equalsIgnoreCase(address.status())) return "Deleted. Restore It While The Name Is Still Free";
        String use = users.isEmpty() && !safe(address.connectionId()).isBlank() ? "Connecting To A Server"
                : users.isEmpty() ? "Not Used Yet"
                : users.stream().anyMatch(ReProxyServerView::online)
                ? "Running On " + String.join(", ", users.stream().filter(ReProxyServerView::online).map(Connection::name).toList())
                : "Used By " + String.join(", ", users.stream().map(Connection::name).toList());
        return ReProxyServerView.readiness(catalog, address.suffixId()).isBlank() ? use : use + " · Domain Not Ready";
    }

    private String readableState(String value) {
        return switch (safe(value).toUpperCase(Locale.ROOT)) {
            case "ACTIVE", "READY", "AVAILABLE" -> "Ready";
            case "ONLINE" -> "Running";
            case "OFFLINE", "DISCONNECTED", "RECONNECTING" -> "Connection Lost";
            case "STOPPED", "DISABLED" -> "Stopped";
            case "PENDING", "PREPARING", "STARTING", "ENABLED" -> "Starting";
            case "REVOKING", "RELEASING", "QUARANTINED", "RETIRED", "RETIRING" -> "Releasing";
            case "FAILED", "ERROR" -> "Needs Attention";
            case "UNAVAILABLE", "DEGRADED" -> "Unavailable";
            default -> readable(value);
        };
    }

    private String readable(String value) {
        String text = safe(value).replaceAll("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "Server");
        text = text.replace('_', ' ').replace("Binding", "Server");
        if (text.equals(text.toUpperCase(Locale.ROOT))) {
            List<String> words = new ArrayList<>();
            for (String word : text.toLowerCase(Locale.ROOT).split(" +")) if (!word.isBlank()) words.add(Character.toUpperCase(word.charAt(0)) + word.substring(1));
            return String.join(" ", words);
        }
        return text;
    }

    private String relativeTime(String value) {
        try {
            long seconds = (Instant.parse(value).toEpochMilli() - System.currentTimeMillis()) / 1000;
            long magnitude = Math.abs(seconds);
            if (magnitude < 5) return "Now";
            String amount = magnitude < 60 ? plural(magnitude, "Second") : magnitude < 3600 ? plural((magnitude + 59) / 60, "Minute")
                    : magnitude < 86400 ? plural((magnitude + 3599) / 3600, "Hour") : plural((magnitude + 86399) / 86400, "Day");
            return seconds > 0 ? "In " + amount : amount + " Ago";
        } catch (RuntimeException failure) {
            return "Soon";
        }
    }

    private String plural(long count, String unit) {
        return count + " " + (count == 1 ? unit : "Address".equals(unit) ? "Addresses" : unit + "s");
    }

    private String failure(Throwable failure) {
        Throwable value = failure;
        while (value != null && value.getCause() != null && !(value instanceof ReProxyClient.Failure)) value = value.getCause();
        if (value instanceof ReProxyClient.Failure problem) return structured(problem.error());
        return value == null || safe(value.getMessage()).isBlank() ? "Could Not Complete This Action. Try Again" : readable(value.getMessage());
    }

    private String structured(ReProxyModels.Error value) {
        if (value.status() == 429) {
            String retry = !safe(value.retryAt()).isBlank() ? relativeTime(value.retryAt()) : "";
            if (retry.isBlank() && safe(value.retryAfter()).matches("[0-9]+")) {
                try {
                    retry = relativeTime(Instant.now().plusSeconds(Long.parseLong(value.retryAfter())).toString());
                } catch (RuntimeException ignored) {
                    retry = "Soon";
                }
            }
            return "Too Many Changes. Try Again " + (retry.isBlank() ? "Shortly" : retry);
        }
        if (value.status() == 412 || value.status() == 428) return "These Settings Changed. Refresh And Try Again";
        return switch (safe(value.code()).toUpperCase(Locale.ROOT)) {
            case "QUOTA_EXCEEDED" -> "Your Saved Items Are Full. Remove An Unused Address, Server Or Port And Try Again";
            case "BINDING_REQUIRED", "TARGET_DENIED", "TARGET_UNAVAILABLE" -> "Reconnect This Server Before Sharing Its Ports";
            case "ADDRESS_BOUND" -> "This Address Is Used By Another Server. Refresh And Pick It Again To Switch It Here";
            case "POOL_UNAVAILABLE", "SERVICE_UNAVAILABLE", "SUFFIX_UNAVAILABLE" -> safe(value.message()).startsWith("Domain Is Not Ready")
                    ? readable(value.message()) : "This Domain Is Temporarily Unavailable. Choose Another Or Try Again Later";
            case "NAME_TAKEN" -> "This Address Is Already Taken. Choose Another Name";
            case "OPERATION_PENDING" -> "A Change Is Still Being Saved. Try Again Shortly";
            default -> readable(safe(value.message()).isBlank() ? "Could Not Complete This Action. Try Again" : value.message());
        };
    }

    private void notifyFailure(String value) {
        notifyFailure(value, null);
    }

    private void notifyFailure(String value, Throwable failure) {
        Notification.error(value.startsWith("Too Many Changes") ? "ReProxy Changes Limited" : "ReProxy Action Failed", value, failure);
    }

    private <T> Async<T> timeout(Async<T> value) {
        return AsyncTools.withTimeout(value, TaskSchedulers.current(), Duration.ofSeconds(20));
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private void ui(Runnable task) {
        ScreenManager.getInstance().execute(task);
    }

    private final class ServerActions implements ReProxyServerView.Actions {
        @Override
        public Async<Void> refresh() {
            return reloaded();
        }

        @Override
        public String kind() {
            return "controller";
        }

        @Override
        public boolean loaded() {
            return summary != null;
        }

        @Override
        public List<ReProxyAddresses.Choice> choices() {
            return ReProxyServerView.choices(summary, catalog, serverConnection(), target::matches);
        }

        @Override
        public String current() {
            Connection connection = serverConnection();
            return connection == null || connection.address() == null ? "" : connection.address().id();
        }

        @Override
        public List<Suffix> domains() {
            return ReProxyServerView.domains(catalog);
        }

        @Override
        public Async<Void> power(boolean start) {
            Connection connection = serverConnection();
            if (connection == null) return Async.failed(new IllegalStateException("Pick An Address First"));
            if (start) return startHere(connection);
            String key = capability.operationKey();
            return mutate(() -> latest(connection.id(), current -> capability.client().stop(current.id(), current.revision(), key)), ReProxyAccountSettings.this::changed, true);
        }

        @Override
        public Async<Void> use(String addressId, boolean start) {
            return assign(addressId, null, start);
        }

        @Override
        public Async<Void> create(AddressSpec address, boolean start) {
            return assign(null, address, start);
        }

        @Override
        public Async<Void> savePort(Endpoint endpoint, String name, int port, String protocol) {
            Connection connection = serverConnection();
            if (connection == null) return Async.failed(new IllegalStateException("Pick An Address First"));
            String key = capability.operationKey();
            return mutate(() -> latest(connection.id(), current -> {
                Endpoint previous = endpoint == null ? null : current.endpoints().stream().filter(value -> value.id().equals(endpoint.id())).findFirst().orElse(null);
                if (endpoint != null && previous == null) return Async.failed(new IllegalStateException("This Port Was Removed. Refresh And Try Again"));
                PublicPort policy = previous == null || previous.publicPortPolicy() == null ? PublicPort.auto() : previous.publicPortPolicy();
                EndpointSpec value = new EndpointSpec(endpoint == null ? "" : endpoint.id(), name, protocol, "DEDICATED",
                        new Target(current.binding().id(), port), policy, previous == null || previous.enabled());
                return endpoint == null ? capability.client().addEndpoint(current.id(), value, current.revision(), key)
                        : capability.client().updateEndpoint(current.id(), endpoint.id(), value, current.revision(), key);
            }), ReProxyAccountSettings.this::changed, true);
        }

        @Override
        public Async<Void> removePort(Endpoint endpoint) {
            Connection connection = serverConnection();
            if (connection == null) return Async.failed(new IllegalStateException("Pick An Address First"));
            String key = capability.operationKey();
            return mutate(() -> latest(connection.id(), current -> capability.client().deleteEndpoint(current.id(), endpoint.id(), current.revision(), key)),
                    ReProxyAccountSettings.this::changed, true);
        }

        @Override
        public boolean editable(Endpoint endpoint) {
            return true;
        }

        @Override
        public void copy(String value) {
            ReProxyAccountSettings.this.copy(value);
        }

        @Override
        public void reload() {
            tryAgain();
        }

        @Override
        public String message(Throwable failure) {
            return failure(failure);
        }

        @Override
        public void report(Throwable failure) {
            notifyFailure(failure(failure), failure);
        }

        @Override
        public Screen screen() {
            return owner.get();
        }

        @Override
        public void changed() {
            refresh.run();
        }
    }

    private final class AccountActions implements ReProxyAddresses {
        @Override
        public Async<Void> refresh() {
            return reloaded();
        }

        @Override
        public List<ReProxyAddresses.Choice> choices() {
            return List.of();
        }

        @Override
        public String current() {
            return "";
        }

        @Override
        public List<Suffix> domains() {
            return ReProxyServerView.domains(catalog);
        }

        @Override
        public Async<Void> use(String addressId, boolean start) {
            return Async.failed(new IllegalStateException("Pick A Server First"));
        }

        @Override
        public Async<Void> create(AddressSpec address, boolean start) {
            String key = capability.operationKey();
            return mutate(() -> capability.client().claimAddress(address.label(), address.suffixId(), key), ReProxyAccountSettings.this::changed, true);
        }

        @Override
        public String message(Throwable failure) {
            return failure(failure);
        }

        @Override
        public String kind() {
            return "account";
        }

        @Override
        public boolean loaded() {
            return summary != null;
        }
    }
}
