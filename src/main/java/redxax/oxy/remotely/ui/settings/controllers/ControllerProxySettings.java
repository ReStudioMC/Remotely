package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.servers.reproxy.ReProxyPublicAddress;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.util.AsyncTools;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerClients;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.reproxy.ControllerProxy;
import restudio.rebase.reproxy.ControllerProxyClient;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.settings.SettingsScreen;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class ControllerProxySettings implements AutoCloseable {
    public record Status(boolean enabled, boolean ready, String address) { }
    private record Snapshot(ControllerBinding binding, ControllerProxy.State state, Status status) {
        Snapshot(ControllerBinding binding, ControllerProxy.State state) {
            this(binding, state, new Status(state.enabled(), state.ready(), state.ready() ? ReProxyPublicAddress.primary(state.endpoints()) : ""));
        }
    }

    private static final Status OFFLINE = new Status(false, false, "");
    private final String name;
    private final ControllerProxyClient client;
    private final ControllerOperations operations;
    private final Supplier<ControllerBinding> binding;
    private final Supplier<Async<Void>> ready;
    private final BooleanSupplier active;
    private final Predicate<String> allowed;
    private final ControllerClients.Events events;
    private final List<Runnable> listeners = new ArrayList<>();
    private ReProxySettingsController editor;
    private Function<Connection, Async<Void>> restoreRoute;
    private boolean editorOpen;
    private final Setting setting = new Setting.Builder("ReProxy").build();
    private final SquareButtonWidget start = new SquareButtonWidget.Builder().imagePath("start.png").hint("Start ReProxy").size(18, 18).onClick(() -> change(true)).build();
    private final SquareButtonWidget stop = new SquareButtonWidget.Builder().imagePath("closeReverse.png").hint("Stop ReProxy").size(18, 18).onClick(() -> change(false)).build();
    private final AnimatedButton recover = new AnimatedButton.Builder().label("Try Again").onClick(this::recover).build();
    private final MountableButtonWidget status = new MountableButtonWidget.Builder("Connection").description("Loading").addButton(start).addButton(stop).build();
    private volatile Snapshot snapshot;
    private ControllerRequest pending;
    private ControllerBinding original;
    private TaskScheduler.ScheduledTask poll;
    private boolean opened;
    private volatile boolean closed;
    private Async<Void> reading;
    private boolean refreshQueued;
    private ControllerClients.Observation observation;
    private ControllerBinding observationBinding;
    private long observationGeneration;
    private boolean busy;

    public ControllerProxySettings(String name, ControllerProxyClient client, ControllerOperations operations, Supplier<ControllerBinding> binding,
                                   Supplier<Async<Void>> ready, BooleanSupplier active, Predicate<String> allowed, ControllerClients.Events events) {
        this.name = Objects.requireNonNull(name); this.client = Objects.requireNonNull(client); this.operations = Objects.requireNonNull(operations);
        this.binding = Objects.requireNonNull(binding); this.ready = Objects.requireNonNull(ready); this.active = Objects.requireNonNull(active); this.allowed = Objects.requireNonNull(allowed);
        this.events = events;
        rows();
    }
    public List<Setting> settings() {
        if (closed) return List.of(setting);
        if (!opened && !closed) { opened = true; refresh(); }
        if (editor != null) {
            if (!editorOpen) { editorOpen = true; editor.activate(); }
            return editor.getSettings();
        }
        return List.of(setting);
    }
    public void editor(ReProxySettingsController editor, Function<Connection, Async<Void>> restoreRoute) {
        this.editor = Objects.requireNonNull(editor);
        this.restoreRoute = Objects.requireNonNull(restoreRoute);
    }
    public Async<Void> reconcile(Connection connection, boolean startApproved) {
        return editor == null ? Async.failed(new IllegalStateException("ReProxy Is Unavailable")) : editor.reconcile(connection, startApproved);
    }
    public Async<Void> restoreRoute(Connection connection) {
        return restoreRoute == null ? Async.failed(new IllegalStateException("ReProxy Is Unavailable")) : restoreRoute.apply(connection);
    }
    public Async<ControllerProxy.State> selection() {
        return refresh().thenApply(ignored -> {
            Snapshot current = currentSnapshot();
            if (current == null) throw new Async.Cancellation();
            return current.state();
        });
    }
    public ReProxyAddresses addresses() { return editor == null ? null : editor.addresses(); }
    public void owner(Supplier<Screen> owner) { if (editor != null) editor.owner(owner); }
    public void open(Screen parent) {
        if (closed) return;
        SettingsScreen screen = SettingsScreen.createCached(parent, name, Map.of("ReProxy", this::settings), () -> { }, this::pause, "ReProxy");
        owner(() -> screen);
        ScreenManager.getInstance().navigate(parent, screen);
    }
    public Status status() {
        Snapshot current = currentSnapshot();
        return current == null ? OFFLINE : current.status();
    }
    public boolean forwarded() { return status().ready(); }
    public String forwardedAddress() { return status().address(); }

    private boolean available() {
        try { return !closed && active.getAsBoolean() && allowed.test("proxy.status"); }
        catch (RuntimeException unavailable) { return false; }
    }

    private ControllerBinding currentBinding() {
        try { return available() ? binding.get() : null; }
        catch (RuntimeException unavailable) { return null; }
    }

    private Snapshot currentSnapshot() {
        Snapshot current = snapshot;
        return current != null && current.binding().equals(currentBinding()) ? current : null;
    }

    public AutoCloseable observe(Runnable listener) {
        if (closed) return () -> { };
        listeners.add(listener);
        observeChanges();
        return () -> {
            listeners.remove(listener);
            if (listeners.isEmpty()) closeObservation();
        };
    }

    private void observeChanges() {
        if (events == null || listeners.isEmpty()) return;
        ControllerBinding selected = currentBinding();
        if (Objects.equals(selected, observationBinding)) return;
        closeObservation();
        if (selected == null) return;
        long generation = observationGeneration;
        try {
            observation = events.observe(selected.scope(), Set.of("proxy"), changes -> {
                if (changes.reset() || changes.events().stream().anyMatch(event -> "".equals(event.operationId()))) refreshObserved(selected, generation);
            }, failure ->
                    ScreenManager.getInstance().execute(() -> { if (generation == observationGeneration) closeObservation(); }));
            observationBinding = selected;
            observation.ready().whenComplete((ignored, failure) -> { if (failure == null) refreshObserved(selected, generation); });
        } catch (RuntimeException unavailable) {
            closeObservation();
        }
    }

    private void refreshObserved(ControllerBinding selected, long generation) {
        ScreenManager.getInstance().execute(() -> {
            if (generation == observationGeneration && selected.equals(observationBinding) && selected.equals(currentBinding())) refreshAfterChange();
        });
    }

    private void closeObservation() {
        observationGeneration++;
        if (observation == null) return;
        observation.close();
        observation = null;
        observationBinding = null;
    }

    private void refreshAfterChange() {
        if (reading == null) refreshCurrent();
        else refreshQueued = true;
    }

    public Async<Void> refresh() {
        Async<Void> result = Async.pending();
        ScreenManager.getInstance().execute(() -> refreshCurrent().whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        }));
        return result;
    }

    private Async<Void> refreshCurrent() {
        if (!available()) return Async.failed(new SecurityException("ReProxy Is Unavailable"));
        observeChanges();
        if (reading != null) return reading;
        Async<Void> result = Async.pending();
        reading = result;
        Async<Snapshot> request;
        try {
            request = AsyncTools.withTimeout(ready.get().thenCompose(ignored -> {
                ControllerBinding selected = binding.get();
                return client.status(UUID.randomUUID().toString()).thenApply(value -> new Snapshot(selected, value));
            }), TaskSchedulers.current(), Duration.ofSeconds(20));
        }
        catch (RuntimeException failure) { request = Async.failed(failure); }
        request.whenComplete((value, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            reading = null;
            boolean changed = refreshQueued;
            refreshQueued = false;
            ControllerBinding selected = currentBinding();
            if (!available() || value != null && !value.binding().equals(selected)) {
                result.fail(new Async.Cancellation());
                if (changed) refreshCurrent();
                return;
            }
            if (failure != null) status.setDescription(failure.getMessage());
            else if (!Objects.equals(snapshot, value)) {
                Snapshot previous = snapshot;
                snapshot = value;
                ControllerProxy.State state = value.state();
                status.setName(state.connectionId().isBlank() ? "No Server Address" : name);
                status.setDescription(state.detail().isBlank() ? phase(state.phase()) : state.detail());
                rows();
                if (previous == null || !previous.binding().equals(selected) || !previous.status().equals(value.status())) {
                    for (Runnable listener : List.copyOf(listeners)) {
                        try { listener.run(); } catch (RuntimeException ignored) { }
                    }
                }
            }
            observeChanges();
            if (opened && !closed && active.getAsBoolean()) {
                if (poll != null) poll.cancel();
                poll = TaskSchedulers.current().schedule(this::refresh, Presentation.active() ? Duration.ofSeconds(5) : Duration.ofSeconds(30));
            }
            if (failure == null) result.complete(null);
            else result.fail(failure);
            if (changed) refreshCurrent();
        }));
        return result;
    }
    public Async<Void> change(boolean enabled) {
        if (editor == null) return nativeChange(enabled);
        if (closed || !active.getAsBoolean() || !allowed.test(enabled ? "proxy.start" : "proxy.stop")) return Async.failed(new SecurityException("This ReProxy Action Is Unavailable"));
        Snapshot current = currentSnapshot();
        if (!enabled && current != null && current.status().enabled() && !current.state().connectionId().isBlank()) {
            return changeServer(current, false);
        }
        return refresh().thenCompose(ignored -> {
            Snapshot refreshed = currentSnapshot();
            return refreshed == null ? Async.failed(new Async.Cancellation()) : changeServer(refreshed, enabled);
        });
    }

    private Async<Void> changeServer(Snapshot current, boolean enabled) {
        String connection = current.state().connectionId();
        if (connection.isBlank()) return enabled ? editor.startHere() : Async.completed(null);
        if (!editorOpen) { editorOpen = true; editor.activate(enabled); }
        return editor.changeServer(connection, enabled);
    }

    private Async<Void> nativeChange(boolean enabled) {
        String action = enabled ? "proxy.start" : "proxy.stop";
        if (closed || busy || !active.getAsBoolean() || !allowed.test(action)) return Async.failed(new SecurityException("This ReProxy Action Is Unavailable"));
        if (pending != null) return recover().thenCompose(ignored -> nativeChange(enabled));
        if (currentSnapshot() == null) return refresh().thenCompose(ignored -> nativeChange(enabled));
        busy = true; rows();
        return ready.get().thenCompose(ignored -> {
            original = binding.get(); pending = new ControllerRequest(original.scope().requestNamespace(), UUID.randomUUID().toString());
            return enabled ? client.start(pending.id()) : client.stop(pending.id());
        }).thenCompose(operation -> operations.await(original.scope(), operation, pending, ignored -> { })).thenAccept(this::settled).whenComplete((ignored, failure) -> { busy = false; done(failure); });
    }
    public Async<Void> detach(String connectionId) {
        return refresh().thenCompose(ignored -> {
            Snapshot current = currentSnapshot();
            if (current == null || !connectionId.equals(current.state().connectionId()) || !current.status().enabled()) return Async.completed(null);
            return nativeChange(false);
        });
    }
    private Async<Void> recover() {
        if (closed || busy || pending == null || original == null) return Async.failed(new IllegalStateException("The Connection Is Updating"));
        busy = true; rows();
        var observation = operations.observe(original.scope(), "proxy", pending, ignored -> { });
        return observation.terminal().thenAccept(this::settled).whenComplete((ignored, failure) -> { observation.close(); busy = false; done(failure); });
    }
    private void settled(ControllerOperation receipt) {
        if (receipt.state() == ControllerOperation.State.RECOVERY || receipt.state() == ControllerOperation.State.EXPIRED) throw new IllegalStateException("The Connection Needs Recovery. Try Again To Check Its Progress");
        pending = null; original = null;
        if (receipt.state() != ControllerOperation.State.SUCCEEDED) throw new IllegalStateException(receipt.detail());
    }
    private void done(Throwable failure) {
        ScreenManager.getInstance().execute(() -> {
            busy = false;
            if (closed) return;
            rows();
            if (failure != null) new Notification.Builder().message("ReProxy Action Failed").description(NotificationDetails.describe(failure)).cause(failure).type(Notification.Type.ERROR).build();
            refreshAfterChange();
        });
    }
    private void rows() {
        Snapshot current = currentSnapshot();
        ControllerProxy.State state = current == null ? null : current.state();
        start.setActive(!busy && pending == null && allowed.test("proxy.start"));
        stop.setActive(!busy && pending == null && state != null && !state.connectionId().isBlank() && allowed.test("proxy.stop"));
        recover.setActive(!busy && pending != null);
        start.setVisible(state == null || !state.enabled());
        stop.setVisible(state != null && state.enabled());
        List<PopupRow> rows = new ArrayList<>();
        rows.add(new PopupRow.Builder("", status).id("connection").build());
        if (pending != null) rows.add(new PopupRow.Builder("", recover).id("retry").build());
        if (state != null) state.endpoints().forEach(endpoint -> rows.add(new PopupRow.Builder("", new MountableButtonWidget.Builder(endpoint.name()).description(ReProxyPublicAddress.endpoint(endpoint)).build()).id(endpoint.id()).build()));
        setting.setRows(rows);
    }
    private String phase(ControllerProxy.Phase value) {
        String text = value.name().toLowerCase(Locale.ROOT);
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
    public void pause() { opened = false; if (poll != null) { poll.cancel(); poll = null; } if (editorOpen) { editorOpen = false; editor.cleanup(); } }
    @Override public void close() {
        closed = true;
        ScreenManager.getInstance().execute(() -> {
            closeObservation();
            listeners.clear();
            pause();
        });
    }
}
