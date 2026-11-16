package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.servers.ReProxyManager;
import redxax.oxy.remotely.servers.JvmReProxyConnectorCapability;
import redxax.oxy.remotely.servers.ReProxyTarget;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.reproxy.ReProxyClient;
import restudio.rebase.reproxy.ReProxyModels.Binding;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.restudio.ReStudio;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.FileUtils;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public final class DesktopReProxySettingsCapability implements ReProxySettingsCapability {
    private final ReProxyTarget target;
    private final BooleanSupplier active;
    private final BiFunction<Connection, Boolean, Async<Void>> attach;
    private final Function<Connection, Async<Void>> detach;
    private final Function<Connection, ControllerProxySettings> managed;

    public DesktopReProxySettingsCapability(Function<Connection, ControllerProxySettings> managed) {
        this(null, () -> true, (connection, approved) -> ReProxyManager.attachConnection(connection), ignored -> Async.completed(null), managed);
    }

    public DesktopReProxySettingsCapability(ReProxyTarget target, BooleanSupplier active, BiFunction<Connection, Boolean, Async<Void>> attach,
                                            Function<Connection, Async<Void>> detach) {
        this(target, active, attach, detach, ignored -> null);
    }

    private DesktopReProxySettingsCapability(ReProxyTarget target, BooleanSupplier active, BiFunction<Connection, Boolean, Async<Void>> attach,
                                             Function<Connection, Async<Void>> detach, Function<Connection, ControllerProxySettings> managed) {
        this.target = target;
        this.active = active;
        this.attach = attach;
        this.detach = detach;
        this.managed = managed;
    }

    @Override
    public Async<List<ServerTarget>> serverTargets() {
        if (target != null) return active.getAsBoolean() ? Async.completed(List.of(new ServerTarget(target.id(), target.name(), target.binding())))
                : Async.failed(new SecurityException("The Controller Changed"));
        return Async.supply(() -> InstanceManager.getInstance().getLocalInstances().stream().filter(Instance::isServer)
                .map(instance -> new ServerTarget(instance.getInstanceId(), instance.getName(),
                        new Binding("", "LOCAL", instance.getInstanceId(), "", "", "", ""))).toList());
    }

    @Override
    public Async<Void> selectConnection(Connection connection) {
        if (connection == null || connection.binding() == null) return Async.failed(new IllegalArgumentException("Choose A Saved Connection"));
        if (target != null) return attachConnection(connection);
        if (managed.apply(connection) != null) return Async.completed(null);
        if (!"LOCAL".equals(connection.binding().kind())) {
            ReProxyManager.selectServerConnection(connection.binding().serverId(), connection.id());
            return Async.completed(null);
        }
        Instance instance = InstanceManager.getInstance().getLocalInstances().stream()
                .filter(value -> connection.binding().instanceId().equals(value.getInstanceId())).findFirst().orElse(null);
        if (instance == null) return Async.failed(new IllegalStateException("The Saved Server Is Unavailable"));
        return ReProxyManager.setConnection(JvmReProxyConnectorCapability.server(instance), connection);
    }

    @Override
    public ReProxyClient client() {
        return ReStudio.getInstance().getApi().reProxy();
    }

    @Override
    public String accountId() {
        ReStudio studio = ReStudio.getInstance();
        return studio.getEnvironment().name() + ":" + studio.getUserId();
    }

    @Override
    public Availability connectionAvailability(Connection connection) {
        if (target != null) return active.getAsBoolean() && target.matches(connection.binding()) ? Availability.supported()
                : Availability.unavailable("Choose This Server's Connection");
        if (managed.apply(connection) != null) return Availability.supported();
        var available = ReProxyManager.availability(connection);
        return new Availability(available.available(), available.reason());
    }

    @Override
    public Async<Void> attachConnection(Connection connection) {
        if (target != null && !connectionAvailability(connection).available()) return Async.failed(new SecurityException(connectionAvailability(connection).reason()));
        return attach.apply(connection, false);
    }

    @Override
    public Async<Void> reconcileConnection(Connection connection) {
        return reconcileConnection(connection, false);
    }

    @Override
    public Async<Void> reconcileConnection(Connection connection, boolean startApproved) {
        if (target == null) {
            ControllerProxySettings controller = managed.apply(connection);
            return controller != null ? controller.reconcile(connection, startApproved) : ReProxySettingsCapability.super.reconcileConnection(connection);
        }
        if (!connectionAvailability(connection).available()) return Async.failed(new SecurityException(connectionAvailability(connection).reason()));
        return "ENABLED".equals(connection.desiredState()) && connection.endpoints().stream().anyMatch(endpoint -> endpoint.enabled())
                ? attach.apply(connection, startApproved) : detachConnection(connection);
    }

    @Override
    public Async<Void> detachConnection(Connection connection) {
        ControllerProxySettings controller = managed.apply(connection);
        if (controller != null) return controller.detach(connection.id());
        if (target != null && !connectionAvailability(connection).available()) return Async.failed(new SecurityException(connectionAvailability(connection).reason()));
        return detach.apply(connection);
    }

    @Override
    public void connectionChanged(Connection connection) {
        if (target == null && managed.apply(connection) == null) ReProxyManager.connectionChanged(connection);
    }

    @Override
    public void connectionDeleted(String connectionId) {
        if (target == null) ReProxyManager.connectionDeleted(connectionId);
    }

    @Override
    public boolean authenticated() {
        return active.getAsBoolean() && ReStudio.getInstance().isAuthenticated();
    }

    @Override
    public Availability availability() {
        return Availability.supported();
    }

    @Override
    public void copyAddress(String address) {
        FileUtils.setClipboard(address);
    }
}
