package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.servers.reproxy.ReProxyPublicAddress;
import restudio.rebase.reproxy.ReProxyModels.Address;
import restudio.rebase.reproxy.ReProxyModels.Binding;
import restudio.rebase.reproxy.ReProxyModels.Catalog;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.reproxy.ReProxyModels.Endpoint;
import restudio.rebase.reproxy.ReProxyModels.EndpointSpec;
import restudio.rebase.reproxy.ReProxyModels.PublicPort;
import restudio.rebase.reproxy.ReProxyModels.Suffix;
import restudio.rebase.reproxy.ReProxyModels.Summary;
import restudio.rebase.reproxy.ReProxyModels.Target;
import restudio.rebase.ui.screens.collaboration.ConfirmButton;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class ReProxyServerView {
    interface Actions extends ReProxyAddresses {
        Async<Void> power(boolean start);

        Async<Void> savePort(Endpoint endpoint, String name, int port, String protocol);

        Async<Void> removePort(Endpoint endpoint);

        boolean editable(Endpoint endpoint);

        void copy(String value);

        void reload();

        void report(Throwable failure);

        Screen screen();

        void changed();
    }

    final Setting address = new Setting.Builder("Public Address").build();
    final Setting ports = new Setting.Builder("Extra Ports").build();
    private final Actions actions;
    private final MountableButtonWidget status = new MountableButtonWidget.Builder("Loading Address").iconPath("reverse.png")
            .description("Checking This Server's Public Address").build();
    private final MountableButtonWidget portsHeader = new MountableButtonWidget.Builder("Extra Ports").iconPath("network.png")
            .description("Share More Services Under This Address, Like Voice Chat Or A Web Map").build();
    private final IconButton change;
    private final IconButton copy;
    private final IconButton reload;
    private final IconButton start;
    private final IconButton stop;
    private final IconButton addPort;
    private final PopupRow portsHeaderRow = row(portsHeader);
    private final PopupRow emptyPortsRow = new PopupRow.Builder("", new AnimatedButton.Builder().label("No Extra Ports Yet").active(false).build()).build();
    private final Map<String, PopupRow> portRows = new LinkedHashMap<>();
    private List<Endpoint> endpoints = List.of();
    private List<Endpoint> pending;
    private String host = "";
    private String notice = "";
    private String detail = "";
    private String name = "";
    private boolean canStop;
    private boolean ready = true;
    private boolean failed;
    private boolean busy;
    private boolean working;
    private MountableButtonWidget editing;
    private long form;

    ReProxyServerView(Actions actions) {
        this.actions = actions;
        change = button("edit.png", "Change Address", this::select);
        copy = button("clipboard.png", "Copy Address", () -> {
            if (!host.isBlank()) actions.copy(host);
        });
        reload = button("reload.png", "Try Again", actions::reload);
        start = button("start.png", "Start ReProxy", () -> power(true));
        stop = button("stop.png", "Stop ReProxy", () -> power(false));
        addPort = button("add.png", "Add Port", () -> togglePort(portsHeader, null));
        status.addMountedWidget(reload);
        status.addMountedWidget(change);
        status.addMountedWidget(copy);
        status.addMountedWidget(start);
        status.addMountedWidget(stop);
        portsHeader.addMountedWidget(addPort);
        address.setRows(List.of(row(status)));
        ports.setRows(List.of(portsHeaderRow));
        ports.setVisible(false);
        controls();
    }

    void status(String name, String detail, String host, boolean canStop, boolean ready, boolean failed, boolean busy) {
        this.name = name;
        this.detail = detail;
        this.host = host == null ? "" : host;
        this.canStop = canStop;
        this.ready = ready;
        this.failed = failed;
        this.busy = busy;
        controls();
    }

    void ports(List<Endpoint> list) {
        List<Endpoint> next = list.stream().filter(endpoint -> !"JAVA_HOSTNAME".equals(endpoint.routingMode())).toList();
        if (working) {
            pending = next;
            return;
        }
        pending = null;
        if (!next.equals(endpoints)) {
            endpoints = next;
            if (editing != null && editing != portsHeader) closeEditor();
            portRows.clear();
            for (Endpoint endpoint : next) portRows.put(endpoint.id(), row(new PortRow(endpoint, ReProxyPublicAddress.endpoint(endpoint))));
        }
        List<PopupRow> rows = new ArrayList<>();
        rows.add(portsHeaderRow);
        if (portRows.isEmpty()) rows.add(emptyPortsRow);
        rows.addAll(portRows.values());
        if (!ports.getRows().equals(rows)) ports.setRows(rows);
    }

    List<AnimatedWidget> widgets() {
        List<AnimatedWidget> result = new ArrayList<>();
        result.add(status);
        if (host.isBlank()) return result;
        result.add(portsHeader);
        for (PopupRow row : portRows.values()) result.add((AnimatedWidget) row.getWidgets().getFirst());
        return result;
    }

    void close() {
        closeEditor();
    }

    private void controls() {
        boolean assigned = !host.isBlank();
        status.setName(name);
        status.setDescription(notice.isBlank() ? detail : notice);
        copy.setVisible(assigned);
        start.setVisible(assigned && !canStop);
        stop.setVisible(assigned && canStop);
        reload.setVisible(failed);
        start.setActive(!busy && !working && ready);
        start.setHint(ready ? "Start ReProxy" : "This Address Cannot Start Until Its Domain Is Ready");
        stop.setActive(!busy && !working);
        change.setActive(!busy && !working);
        reload.setActive(!busy);
        addPort.setActive(!busy && !working);
        ports.setVisible(assigned);
        if (!working && pending != null) ports(pending);
    }

    private void power(boolean value) {
        if (busy || working || host.isBlank()) return;
        notice = "";
        follow(actions.power(value), true);
    }

    private void select() {
        if (busy || working) return;
        closeEditor();
        ReProxyPicker.show(actions.screen(), change, actions, actions.refresh(), false, request -> {
            notice = "Saving Changes";
            follow(request, false);
        });
    }

    private void follow(Async<Void> request, boolean report) {
        working = true;
        controls();
        actions.changed();
        call(() -> request).whenComplete((ignored, problem) -> ui(() -> {
            working = false;
            notice = "";
            if (problem != null && !cancelled(problem)) {
                if (report) actions.report(problem);
                else notice = actions.message(problem);
            }
            controls();
            actions.changed();
        }));
    }

    private void togglePort(MountableButtonWidget row, Endpoint endpoint) {
        if (editing == row) {
            closeEditor();
            actions.changed();
            return;
        }
        if (busy || working || endpoint != null && !actions.editable(endpoint)) return;
        closeEditor();
        TextInputWidget name = input("Voice Chat", endpoint == null ? "" : endpoint.name(), 32);
        TextInputWidget port = input("24454", endpoint == null ? "" : Integer.toString(endpoint.target().port()), 5);
        ToggleWidget udp = new ToggleWidget.Builder().toggled(endpoint != null && "UDP".equals(endpoint.protocol())).size(36, 18).build();
        MountableButtonWidget error = error("Could Not Save Port");
        IconButton save = button("save.png", endpoint == null ? "Add This Port" : "Save Port", null);
        save.setOnClick(() -> {
            int number = number(port.getText());
            String portName = name.getText().trim();
            if (number < 1 || number > 65535 || portName.isBlank()) {
                fail(error, "Choose A Name And A Port From 1 To 65535");
                return;
            }
            String protocol = udp.getValue() ? "UDP" : "TCP";
            submit(save, error, () -> actions.savePort(endpoint, portName, number, protocol));
        });
        MountableButtonWidget action = card(endpoint == null ? "Share This Port" : "Save Changes", "Players Reach It On Its Own Public Port");
        action.addMountedWidget(save);
        editing = row;
        row.setEmbeddedBody(List.of(field("Name", "A Label To Recognize This Port", name), field("Local Port", "The Port The Service Listens On", port),
                field("Use UDP", "Voice Chat Uses UDP. Most Other Services Use TCP", udp), action, error), true);
        actions.changed();
    }

    private void submit(IconButton button, MountableButtonWidget error, Supplier<Async<Void>> action) {
        if (busy || working) return;
        long id = form;
        working = true;
        controls();
        submit(button, error, "Saving", action, actions::message, () -> {
            working = false;
            if (id == form) closeEditor();
            controls();
            actions.changed();
        }, () -> {
            working = false;
            controls();
            relayout();
        });
    }

    private void fail(MountableButtonWidget error, String message) {
        error.setDescription(message);
        error.setVisible(true);
        relayout();
    }

    private void relayout() {
        if (editing == null || !editing.isEmbeddedBodyVisible()) return;
        editing.setEmbeddedBody(null, true);
        actions.changed();
    }

    private void closeEditor() {
        form++;
        MountableButtonWidget previous = editing;
        editing = null;
        if (previous != null) previous.setEmbeddedBody(null, false);
    }

    private final class PortRow extends MountableButtonWidget {
        private final Endpoint endpoint;
        private final IconButton edit;
        private final ConfirmButton remove;

        private PortRow(Endpoint endpoint, String address) {
            super(endpoint.name(), "", (address.isBlank() ? "Waiting For A Public Port" : address) + " · " + endpoint.protocol() + " To Local Port " + endpoint.target().port(), new ArrayList<>(), null);
            entrySurface = true;
            this.endpoint = endpoint;
            IconButton copyPort = button("clipboard.png", "Copy Address", () -> actions.copy(address));
            copyPort.setVisible(!address.isBlank());
            edit = button("edit.png", "Edit Port", () -> togglePort(this, endpoint));
            remove = new ConfirmButton("delete.png", "Remove Port", () -> !busy && !working, () -> follow(actions.removePort(endpoint), true));
            addMountedWidget(copyPort);
            addMountedWidget(edit);
            addMountedWidget(remove);
        }

        @Override
        protected void advanceContent(int mouseX, int mouseY) {
            super.advanceContent(mouseX, mouseY);
            boolean editable = actions.editable(endpoint);
            edit.setVisible(editable);
            remove.setVisible(editable);
            edit.setActive(!busy && !working);
            remove.setActive(!busy && !working);
        }
    }

    static List<ReProxyAddresses.Choice> choices(Summary summary, Catalog catalog, Connection current, Predicate<Binding> mine) {
        if (summary == null) return List.of();
        List<ReProxyAddresses.Choice> result = new ArrayList<>();
        summary.addresses().stream().filter(value -> !"DELETED".equalsIgnoreCase(value.status()))
                .sorted(Comparator.comparing(value -> value.publicHost() == null ? "" : value.publicHost(), String.CASE_INSENSITIVE_ORDER))
                .forEach(value -> result.add(choice(summary, catalog, value, current, mine)));
        return result;
    }

    private static ReProxyAddresses.Choice choice(Summary summary, Catalog catalog, Address address, Connection current, Predicate<Binding> mine) {
        String suffix = readiness(catalog, address.suffixId()).isBlank() ? "" : " · Domain Not Ready";
        if (current != null && current.address() != null && current.address().id().equals(address.id())) {
            return new ReProxyAddresses.Choice(address.id(), address.publicHost(), "Used By This Server" + suffix, false, false);
        }
        if (!"ACTIVE".equalsIgnoreCase(address.status()) && !"AVAILABLE".equalsIgnoreCase(address.status())) {
            return new ReProxyAddresses.Choice(address.id(), address.publicHost(), "Not Active Right Now", true, false);
        }
        Connection owner = summary.connections().stream().filter(value -> value.address() != null && value.address().id().equals(address.id())).findFirst().orElse(null);
        if (owner != null && !mine.test(owner.binding())) {
            if (owner.pendingOperationId() != null && !owner.pendingOperationId().isBlank()) {
                return new ReProxyAddresses.Choice(address.id(), address.publicHost(), owner.name() + " Is Still Saving A Change", true, false);
            }
            boolean live = online(owner);
            return new ReProxyAddresses.Choice(address.id(), address.publicHost(), (live ? "Running On " + owner.name() + ". Pick To Stop It There And Use It Here"
                    : "Used By " + owner.name() + ". Pick To Switch It Here") + suffix, false, live);
        }
        if (owner == null && address.connectionId() != null && !address.connectionId().isBlank()) {
            return new ReProxyAddresses.Choice(address.id(), address.publicHost(), "Being Connected To Another Server", true, false);
        }
        return new ReProxyAddresses.Choice(address.id(), address.publicHost(), (owner == null ? "Not Used Yet" : "Another Setup Of This Server") + suffix, false, false);
    }

    static boolean online(Connection connection) {
        return connection != null && "ENABLED".equals(connection.desiredState()) && "ONLINE".equals(connection.state());
    }

    static List<Suffix> domains(Catalog catalog) {
        if (catalog == null) return List.of();
        List<Suffix> usable = catalog.suffixes().stream().filter(ReProxyServerView::ready)
                .filter(suffix -> suffix.transports().contains("TCP") && suffix.routingModes().contains("JAVA_HOSTNAME")).toList();
        List<Suffix> preferred = new ArrayList<>(usable.stream().filter(suffix -> "reproxy.link".equalsIgnoreCase(suffix.suffix())).toList());
        usable.stream().filter(suffix -> !preferred.contains(suffix)).forEach(preferred::add);
        return List.copyOf(preferred);
    }

    static String readiness(Catalog catalog, String suffixId) {
        if (catalog == null || suffixId == null) return "";
        Suffix suffix = catalog.suffixes().stream().filter(value -> suffixId.equals(value.id())).findFirst().orElse(null);
        if (suffix == null || ready(suffix)) return "";
        return suffix.reasons().isEmpty() ? "Domain Not Ready" : "Domain Not Ready: " + String.join(", ", suffix.reasons());
    }

    static boolean ready(Suffix suffix) {
        return "ACTIVE".equalsIgnoreCase(suffix.state()) && "READY".equalsIgnoreCase(suffix.readiness());
    }

    static String notReady(List<Suffix> domains) {
        List<String> reasons = domains.stream().flatMap(suffix -> suffix.reasons().stream()).distinct().toList();
        return reasons.isEmpty() ? "No Domains Are Available Right Now. Try Again Later" : String.join(", ", reasons);
    }

    static List<EndpointSpec> retarget(Connection connection, String bindingId, int port) {
        return connection.endpoints().stream().map(endpoint -> new EndpointSpec(endpoint.id(), endpoint.name(), endpoint.protocol(), endpoint.routingMode(),
                new Target(bindingId, "JAVA_HOSTNAME".equals(endpoint.routingMode()) ? port : endpoint.target().port()),
                endpoint.publicPortPolicy() == null ? PublicPort.auto() : endpoint.publicPortPolicy(), endpoint.enabled())).toList();
    }

    static String problem(String raw) {
        String value = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (value.isBlank()) return "";
        if (value.contains("websocket") || value.contains("disconnect") || value.contains("connector") || value.contains("eof") || value.contains("closed")) return "Connection Lost";
        if (value.contains("timeout") || value.contains("timed out")) return "Timed Out";
        if (value.contains("refused") || value.contains("unreachable")) return "Server Unreachable";
        return "Needs Attention";
    }

    static MountableButtonWidget card(String title, String description) {
        MountableButtonWidget widget = new MountableButtonWidget.Builder(title).description(description).build();
        widget.setEnableHoverColors(false);
        widget.setCursorHoverReactive(false);
        return widget;
    }

    static MountableButtonWidget field(String title, String description, AnimatedWidget control) {
        MountableButtonWidget widget = card(title, description);
        widget.addMountedWidget(control);
        return widget;
    }

    static MountableButtonWidget error(String title) {
        MountableButtonWidget widget = card(title, "");
        widget.setVisible(false);
        return widget;
    }

    static IconButton button(String image, String hint, Runnable action) {
        return new IconButton.Builder().imagePath(image).hint(hint).size(18, 18).accentType(null).onClick(action).build();
    }

    static TextInputWidget input(String placeholder, String text, int limit) {
        return new TextInputWidget.Builder().placeholder(placeholder).text(text == null ? "" : text).maxLength(limit).size(200, 18).build();
    }

    static PopupRow row(MountableButtonWidget widget) {
        return new PopupRow.Builder("", widget).build();
    }

    static void submit(IconButton button, MountableButtonWidget error, String progress, Supplier<Async<Void>> action,
                       Function<Throwable, String> message, Runnable done, Runnable failed) {
        if (!button.isActive()) return;
        String hint = button.getHint();
        button.setActive(false);
        button.setHint(progress);
        error.setVisible(false);
        call(action).whenComplete((ignored, failure) -> ui(() -> {
            button.setActive(true);
            button.setHint(hint);
            if (failure == null) {
                done.run();
                return;
            }
            if (!cancelled(failure)) {
                error.setDescription(message.apply(failure));
                error.setVisible(true);
            }
            failed.run();
        }));
    }

    static boolean cancelled(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) if (cause instanceof Async.Cancellation) return true;
        return false;
    }

    static <T> Async<T> call(Supplier<Async<T>> action) {
        try {
            Async<T> value = action.get();
            return value == null ? Async.failed(new IllegalStateException("ReProxy Is Unavailable")) : value;
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    private static int number(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException failure) {
            return 0;
        }
    }

    private static void ui(Runnable task) {
        ScreenManager.getInstance().execute(task);
    }
}
