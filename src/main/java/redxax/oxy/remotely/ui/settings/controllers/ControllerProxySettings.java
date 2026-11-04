package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.util.AsyncTools;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.reproxy.ControllerProxy;
import restudio.rebase.reproxy.ControllerProxyClient;
import restudio.rescreen.platform.Async;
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
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class ControllerProxySettings implements AutoCloseable {
    private final String name;
    private final ControllerProxyClient client;
    private final ControllerOperations operations;
    private final Supplier<ControllerBinding> binding;
    private final Supplier<Async<Void>> ready;
    private final BooleanSupplier active;
    private final Predicate<String> allowed;
    private ReProxySettingsController editor;
    private boolean editorOpen;
    private final Setting setting = new Setting.Builder("ReProxy").build();
    private final SquareButtonWidget start = new SquareButtonWidget.Builder().imagePath("start.png").hint("Start ReProxy").size(18, 18).onClick(() -> change(true)).build();
    private final SquareButtonWidget stop = new SquareButtonWidget.Builder().imagePath("closeReverse.png").hint("Stop ReProxy").size(18, 18).onClick(() -> change(false)).build();
    private final AnimatedButton recover = new AnimatedButton.Builder().label("Try Again").onClick(this::recover).build();
    private final MountableButtonWidget status = new MountableButtonWidget.Builder("Connection").description("Loading").addButton(start).addButton(stop).build();
    private ControllerProxy.State state;
    private ControllerRequest pending;
    private ControllerBinding original;
    private TaskScheduler.ScheduledTask poll;
    private boolean opened;
    private boolean closed;
    private Async<Void> reading;
    private boolean busy;

    public ControllerProxySettings(String name, ControllerProxyClient client, ControllerOperations operations, Supplier<ControllerBinding> binding,
                                   Supplier<Async<Void>> ready, BooleanSupplier active, Predicate<String> allowed) {
        this.name = Objects.requireNonNull(name); this.client = Objects.requireNonNull(client); this.operations = Objects.requireNonNull(operations);
        this.binding = Objects.requireNonNull(binding); this.ready = Objects.requireNonNull(ready); this.active = Objects.requireNonNull(active); this.allowed = Objects.requireNonNull(allowed);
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
    public void editor(ReProxySettingsController editor) { this.editor = Objects.requireNonNull(editor); }
    public void owner(Supplier<Screen> owner) { if (editor != null) editor.owner(owner); }
    public void open(Screen parent) {
        if (closed) return;
        SettingsScreen screen = SettingsScreen.createCached(parent, name, Map.of("ReProxy", this::settings), () -> { }, this::pause, "ReProxy");
        owner(() -> screen);
        ScreenManager.getInstance().navigate(parent, screen);
    }
    public boolean forwarded() { return active.getAsBoolean() && state != null && state.ready(); }
    public Async<Void> refresh() {
        if (closed || !active.getAsBoolean() || !allowed.test("proxy.status")) return Async.failed(new SecurityException("ReProxy Is Unavailable"));
        if (reading != null) return reading;
        Async<Void> result = Async.pending();
        reading = result;
        Async<ControllerProxy.State> request;
        try { request = AsyncTools.withTimeout(ready.get().thenCompose(ignored -> client.status(UUID.randomUUID().toString())), TaskSchedulers.current(), Duration.ofSeconds(20)); }
        catch (RuntimeException failure) { request = Async.failed(failure); }
        request.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            reading = null;
            if (closed || !active.getAsBoolean()) { result.fail(new Async.Cancellation()); return; }
            if (failure != null) status.setDescription(failure.getMessage());
            else if (!Objects.equals(state, value)) {
                state = value;
                status.setName(state.connectionId().isBlank() ? "No Server Address" : name);
                status.setDescription(value.detail().isBlank() ? phase(value.phase()) : value.detail());
                rows();
            }
            if (opened && !closed && active.getAsBoolean()) {
                if (poll != null) poll.cancel();
                poll = TaskSchedulers.current().schedule(this::refresh, Duration.ofSeconds(5));
            }
            if (failure == null) result.complete(null);
            else result.fail(failure);
        }));
        return result;
    }
    public Async<Void> change(boolean enabled) {
        if (editor == null) return nativeChange(enabled);
        if (closed || !active.getAsBoolean() || !allowed.test(enabled ? "proxy.start" : "proxy.stop")) return Async.failed(new SecurityException("This ReProxy Action Is Unavailable"));
        return refresh().thenCompose(ignored -> {
            if (state.connectionId().isBlank()) {
                if (enabled) ScreenManager.getInstance().execute(() -> {
                    open(ScreenManager.getInstance().getCurrentScreen());
                    editor.startServer();
                });
                return Async.completed(null);
            }
            if (!editorOpen) { editorOpen = true; editor.activate(); }
            return editor.changeServer(state.connectionId(), enabled);
        });
    }
    private Async<Void> nativeChange(boolean enabled) {
        String action = enabled ? "proxy.start" : "proxy.stop";
        if (closed || busy || !active.getAsBoolean() || !allowed.test(action)) return Async.failed(new SecurityException("This ReProxy Action Is Unavailable"));
        if (pending != null) return recover().thenCompose(ignored -> nativeChange(enabled));
        if (state == null) return refresh().thenCompose(ignored -> nativeChange(enabled));
        busy = true; rows();
        return ready.get().thenCompose(ignored -> {
            original = binding.get(); pending = new ControllerRequest(original.scope().requestNamespace(), UUID.randomUUID().toString());
            return enabled ? client.start(pending.id()) : client.stop(pending.id());
        }).thenCompose(operation -> operations.await(original.scope(), operation, pending, ignored -> { })).thenAccept(this::settled).whenComplete((ignored, failure) -> { busy = false; done(failure); });
    }
    public Async<Void> detach(String connectionId) {
        return refresh().thenCompose(ignored -> {
            if (state == null || !connectionId.equals(state.connectionId()) || !state.enabled()) return Async.completed(null);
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
            refresh();
        });
    }
    private void rows() {
        start.setActive(!busy && pending == null && allowed.test("proxy.start"));
        stop.setActive(!busy && pending == null && state != null && !state.connectionId().isBlank() && allowed.test("proxy.stop"));
        recover.setActive(!busy && pending != null);
        start.setVisible(state == null || !state.enabled());
        stop.setVisible(state != null && state.enabled());
        List<PopupRow> rows = new ArrayList<>();
        rows.add(new PopupRow.Builder("", status).id("connection").build());
        if (pending != null) rows.add(new PopupRow.Builder("", recover).id("retry").build());
        if (state != null) state.endpoints().forEach(endpoint -> rows.add(new PopupRow.Builder("", new MountableButtonWidget.Builder(endpoint.name()).description(endpoint.displayAddress()).build()).id(endpoint.id()).build()));
        setting.setRows(rows);
    }
    private String phase(ControllerProxy.Phase value) {
        String text = value.name().toLowerCase(Locale.ROOT);
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
    public void pause() { opened = false; if (poll != null) { poll.cancel(); poll = null; } if (editorOpen) { editorOpen = false; editor.cleanup(); } }
    @Override public void close() { pause(); closed = true; }
}
