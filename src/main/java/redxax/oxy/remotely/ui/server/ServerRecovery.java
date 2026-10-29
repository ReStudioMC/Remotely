package redxax.oxy.remotely.ui.server;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCancel;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerInvocationResult;
import restudio.rebase.controller.ControllerInvoke;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerWireCodecs;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class ServerRecovery implements AutoCloseable {
    private static final ControllerCodecs CODECS = codecs();

    private static ControllerCodecs codecs() {
        ControllerCodecs.Builder builder = new ControllerCodecs.Builder();
        ControllerWireCodecs.register(builder);
        return builder.build();
    }
    private static final int LIMIT = 1024;
    private final ReScreen screen;
    private final ServerDetailsTarget target;
    private final BooleanSupplier current;
    private final ControllerUiAccess access;
    private final ControllerBinding binding;
    private final PopupWidget popup;
    private final MountableButtonWidget status;
    private final AnimatedButton refresh;
    private final SquareButtonWidget more;
    private final PopupWidget.PopupRow statusRow;
    private final PopupWidget.PopupRow controlsRow;
    private final Map<Identity, Row> rows = new LinkedHashMap<>();
    private final Set<Async<?>> pending = new LinkedHashSet<>();
    private AutoCloseable observation;
    private PopupWidget confirmation;
    private String next = "";
    private String failure = "";
    private boolean loading;
    private boolean awaitingCatalogue;
    private boolean busy;
    private boolean refreshAgain;
    private boolean closed;

    public ServerRecovery(ReScreen screen, ServerDetailsTarget target, BooleanSupplier current) {
        this.screen = Objects.requireNonNull(screen);
        this.target = Objects.requireNonNull(target);
        this.current = Objects.requireNonNull(current);
        access = Objects.requireNonNull(target.recoveryAccess(), "Controller Recovery Is Unavailable");
        binding = Objects.requireNonNull(access.binding(), "Controller Binding Is Unavailable");
        status = new MountableButtonWidget.Builder("Unfinished Requests").description("Loading Requests").build();
        more = new SquareButtonWidget.Builder().imagePath("next.png").hint("Load More Requests").size(18, 18).onClick(() -> load(next)).build();
        statusRow = new PopupWidget.PopupRow.Builder("", status).build();
        controlsRow = new PopupWidget.PopupRow.Builder("", more).contentWidth().build();
        popup = new PopupWidget.Builder("Unfinished Requests · " + target.name()).width(380).setResizable(true).setAntiOutOfBound(true)
                .addRow(statusRow).addTitleAction("Refresh", this::reload, "Refresh Requests", PopupWidget.TitleActionRole.SECONDARY).onClose(this::close).build();
        refresh = popup.getTitleActions().getFirst();
        screen.addDrawableChild(popup);
        popup.show();
        try {
            observation = access.observe(() -> publish(() -> {
                if (!active()) close();
                else refresh();
            }));
        } catch (RuntimeException problem) { failure = message(problem); }
        refresh();
    }

    private boolean active() {
        try { return !closed && current.getAsBoolean() && target.recoveryAccess() == access && binding.equals(access.binding()); }
        catch (RuntimeException unavailable) { return false; }
    }

    private void reload() {
        if (!active() || loading || busy) return;
        loading = true;
        failure = "";
        update();
        try {
            track(access.refresh(), ignored -> {
                ControllerCatalogue catalogue = access.catalogue();
                if (catalogue != null) access.reloadCatalogue(catalogue.stamp());
                loading = false;
                refreshAgain = false;
                refresh();
            }, this::loadFailed);
        } catch (RuntimeException problem) { loadFailed(problem); }
    }

    public void refresh() {
        if (!active()) { close(); return; }
        if (loading || busy) { refreshAgain = true; return; }
        load("");
    }

    private void load(String after) {
        if (!active() || loading || busy || !after.isBlank() && rows.size() >= LIMIT) return;
        loading = true;
        failure = "";
        update();
        try {
            ControllerCatalogue value = access.catalogue();
            awaitingCatalogue = value == null;
            if (awaitingCatalogue) {
                loading = false;
                update();
                return;
            }
            if (!binding.equals(value.binding())) throw new IllegalStateException("Controller Access Changed. Reopen Recovery");
            ControllerCatalogue.Entry entry = value.operations().stream().filter(operation -> operation.feature().equals("controller") && operation.path().equals("jobs/activity")
                    && operation.ready() == ControllerReady.READY).findFirst().orElse(null);
            if (entry == null) throw new IllegalStateException("Unfinished Requests Are Unavailable On This Controller");
            JsonObject input = new JsonObject();
            input.addProperty("after", after);
            ControllerInvoke invoke = new ControllerInvoke(value.stamp(), entry.descriptor().capability().id(), input);
            track(access.client().invoke(new ControllerCall<>(request(), binding, entry.revision(), invoke)), result -> accept(after, result), this::loadFailed);
        } catch (RuntimeException problem) { loadFailed(problem); }
    }

    private void accept(String after, ControllerInvocationResult result) {
        JsonObject value = result.value().getAsJsonObject();
        JsonArray operations = value.getAsJsonArray("operations");
        String cursor = value.get("next").getAsString();
        if (operations == null || operations.size() > 32 || !cursor.isBlank() && (operations.isEmpty() || cursor.equals(after))) {
            throw new IllegalStateException("Unfinished Request Page Is Invalid");
        }
        Map<Identity, Row> retained = after.isBlank() ? new LinkedHashMap<>() : new LinkedHashMap<>(rows);
        for (JsonElement item : operations) {
            ControllerOperation receipt = CODECS.require(ControllerOperation.class).decode(item);
            if (!sameWorkspace(receipt) || receipt.terminal()) throw new IllegalStateException("Unfinished Request Target Changed");
            Identity identity = identity(receipt);
            Row row = rows.get(identity);
            if (row == null) row = new Row(identity, receipt);
            row.receipt = receipt;
            retained.put(identity, row);
        }
        if (retained.size() > LIMIT) throw new IllegalStateException("Too Many Unfinished Requests. Close A Request And Refresh");
        rows.clear();
        rows.putAll(retained);
        next = cursor;
        loading = false;
        update();
        if (refreshAgain) { refreshAgain = false; refresh(); }
    }

    private void loadFailed(Throwable problem) {
        loading = false;
        refreshAgain = false;
        failure = message(problem);
        update();
    }

    private boolean sameWorkspace(ControllerOperation receipt) {
        return receipt != null && receipt.scope() != null && Objects.equals(receipt.scope().serviceId(), binding.scope().serviceId())
                && Objects.equals(receipt.scope().workspaceId(), binding.scope().workspaceId());
    }

    private void review(Row row) {
        if (!active() || busy || loading || !target.recoveryEffects().available() || row.receipt.state() != ControllerOperation.State.RECOVERY) return;
        ControllerOperation expected = row.receipt;
        busy = true;
        update();
        read(row.identity, expected, receipt -> {
            busy = false;
            update();
            dismissConfirmation();
            PopupWidget.Builder dialog = new PopupWidget.Builder("Close Interrupted Request").width(520).setResizable(true).setAntiOutOfBound(true);
            dialog.addRow("", new MountableButtonWidget.Builder(title(receipt))
                    .description(receipt.detail()).build());
            dialog.addRow("", new MountableButtonWidget.Builder("Original Request")
                    .description(row.identity.namespace() + " / " + row.identity.request()).build());
            dialog.addRow("", new MountableButtonWidget.Builder("Inspect The Affected Files And Server First")
                    .description("The Original Outcome Is Unknown. Closing Preserves Existing Files And Records This Request As Abandoned. It Does Not Undo Or Finish The Change").build());
            dialog.addTitleAction("Close Interrupted Request", () -> resolve(row.identity, receipt), PopupWidget.TitleActionRole.DESTRUCTIVE);
            confirmation = dialog.build();
            screen.addDrawableChild(confirmation);
            confirmation.show();
        });
    }

    private void read(Identity identity, ControllerOperation expected, Consumer<ControllerOperation> accept) {
        try {
            track(access.client().operation(binding.scope(), identity.feature(), identity.original()), receipt -> {
                if (!sameWorkspace(receipt) || !expected.equals(receipt) || !identity.equals(identity(receipt))) throw new IllegalStateException("The Request Changed. Refresh And Review It Again");
                accept.accept(receipt);
            }, this::actionFailed);
        } catch (RuntimeException problem) { actionFailed(problem); }
    }

    private void resolve(Identity identity, ControllerOperation expected) {
        if (!active() || busy || loading) return;
        dismissConfirmation();
        busy = true;
        update();
        read(identity, expected, receipt -> {
            ControllerCatalogue catalogue = access.catalogue();
            ControllerCancel input = new ControllerCancel(identity.original(), identity.feature(), receipt.revision());
            ControllerCall<ControllerCancel> call = new ControllerCall<>(request(), binding, binding.scope().revision(), input);
            track(access.transport().post("/controller/jobs/resolve", call, ControllerOperation.class), result -> {
                if (!sameWorkspace(result) || !identity.equals(identity(result)) || result.state() != ControllerOperation.State.ABANDONED) {
                    throw new IllegalStateException("The Original Request Was Not Closed. Refresh Its Status");
                }
                busy = false;
                rows.remove(identity);
                if (catalogue != null) access.reloadCatalogue(catalogue.stamp());
                failure = "";
                refreshAgain = false;
                refresh();
            }, this::actionFailed);
        });
    }

    private void cancel(Row row) {
        if (!active() || busy || loading || !target.recoveryEffects().available() || !cancellable(row.receipt)) return;
        busy = true;
        update();
        read(row.identity, row.receipt, receipt -> {
            ControllerCancel input = new ControllerCancel(row.identity.original(), row.identity.feature(), receipt.revision());
            ControllerCall<ControllerCancel> call = new ControllerCall<>(request(), binding, binding.scope().revision(), input);
            track(access.client().cancel(call), result -> {
                if (!sameWorkspace(result) || !row.identity.equals(identity(result))) throw new IllegalStateException("The Original Request Changed. Refresh Its Status");
                busy = false;
                row.receipt = result;
                refreshAgain = false;
                refresh();
            }, this::actionFailed);
        });
    }

    private static boolean cancellable(ControllerOperation receipt) {
        return receipt.state() == ControllerOperation.State.ACCEPTED || receipt.state() == ControllerOperation.State.RUNNING || receipt.state() == ControllerOperation.State.WAITING;
    }

    private void actionFailed(Throwable problem) {
        busy = false;
        refreshAgain = false;
        failure = message(problem);
        update();
    }

    private void update() {
        if (!active()) return;
        String detail = !failure.isBlank() ? failure : awaitingCatalogue ? "Loading Controller Operations" : loading ? "Loading Requests"
                : rows.isEmpty() ? "No Unfinished Requests On This Server"
                : rows.size() + (next.isBlank() ? " Unfinished Requests Remain" : " Unfinished Requests Shown. More Available");
        status.setDescription(detail);
        refresh.setActive(!loading && !busy);
        more.setVisible(!next.isBlank());
        more.setActive(!loading && !busy && rows.size() < LIMIT);
        more.setHint(rows.size() >= LIMIT ? "Close A Request And Refresh To Load More" : "Load More Unfinished Requests");
        List<PopupWidget.PopupRow> visible = new ArrayList<>();
        visible.add(statusRow);
        for (Row row : rows.values()) {
            row.card.setName(title(row.receipt));
            row.card.setDescription(human(row.receipt.state().name().toLowerCase(Locale.ROOT)) + " · " + row.receipt.detail());
            row.card.setHint(row.receipt.detail() + "\nOriginal Request: " + row.identity.namespace() + " / " + row.identity.request());
            row.close.setVisible(row.receipt.state() == ControllerOperation.State.RECOVERY);
            ServerUiCapabilityProvider.Availability effects = target.recoveryEffects();
            row.close.setActive(!busy && !loading && effects.available());
            row.close.setHint(effects.available() ? "Review And Close Interrupted Request" : effects.reason());
            row.cancel.setVisible(cancellable(row.receipt));
            row.cancel.setActive(!busy && !loading && effects.available());
            row.cancel.setHint(effects.available() ? "Cancel Request" : effects.reason());
            visible.add(row.content);
        }
        if (!next.isBlank()) visible.add(controlsRow);
        popup.setRows(visible);
        popup.fitContentHeight(280);
    }

    private <T> void track(Async<T> work, Consumer<T> success, Consumer<Throwable> failed) {
        pending.add(work);
        work.whenComplete((value, problem) -> publish(() -> {
            pending.remove(work);
            if (!active()) { close(); return; }
            try {
                if (problem == null) success.accept(value);
                else failed.accept(problem);
            } catch (RuntimeException invalid) { failed.accept(invalid); }
        }));
    }

    private ControllerRequest request() { return new ControllerRequest(binding.scope().requestNamespace(), UUID.randomUUID().toString()); }
    private static Identity identity(ControllerOperation receipt) { return new Identity(receipt.feature(), receipt.scope().requestNamespace(), receipt.id()); }
    private static String title(ControllerOperation receipt) { return human(receipt.feature()) + " · " + human(receipt.kind()); }
    private static String human(String value) {
        StringBuilder result = new StringBuilder();
        for (String word : value.split("[./-]+")) {
            if (word.isBlank()) continue;
            if (!result.isEmpty()) result.append(' ');
            result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return result.toString();
    }
    private static String message(Throwable problem) {
        while (problem.getCause() != null && problem.getCause() != problem) problem = problem.getCause();
        return problem.getMessage() == null || problem.getMessage().isBlank() ? "Request Could Not Complete" : problem.getMessage();
    }
    private static void publish(Runnable action) { ScreenManager.getInstance().execute(action); }

    private void dismissConfirmation() {
        if (confirmation == null) return;
        confirmation.hideImmediately();
        screen.remove(confirmation);
        confirmation = null;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        for (Async<?> work : List.copyOf(pending)) work.cancel();
        pending.clear();
        if (observation != null) {
            try { observation.close(); }
            catch (Exception ignored) { }
            observation = null;
        }
        dismissConfirmation();
        popup.hideImmediately();
        screen.remove(popup);
        rows.clear();
    }

    private record Identity(String feature, String namespace, String request) {
        private ControllerRequest original() { return new ControllerRequest(namespace, request); }
    }

    private final class Row {
        private final Identity identity;
        private ControllerOperation receipt;
        private final MountableButtonWidget card;
        private final SquareButtonWidget close;
        private final SquareButtonWidget cancel;
        private final PopupWidget.PopupRow content;

        private Row(Identity identity, ControllerOperation receipt) {
            this.identity = identity;
            this.receipt = receipt;
            close = new SquareButtonWidget.Builder().imagePath("close.png").hint("Review And Close Interrupted Request").size(18, 18).onClick(() -> review(this)).build();
            cancel = new SquareButtonWidget.Builder().imagePath("stop.png").hint("Cancel Request").size(18, 18).onClick(() -> cancel(this)).build();
            card = new MountableButtonWidget.Builder(title(receipt)).description(receipt.detail()).addButton(cancel).addButton(close).build();
            content = new PopupWidget.PopupRow.Builder("", card).build();
        }
    }
}
