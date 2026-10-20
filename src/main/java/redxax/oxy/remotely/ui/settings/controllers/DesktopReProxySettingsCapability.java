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
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.FileUtils;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public final class DesktopReProxySettingsCapability implements ReProxySettingsCapability {
    private final ReProxyTarget target;
    private final BooleanSupplier active;
    private final Function<Connection, Async<Void>> attach;
    private final Function<Connection, Async<Void>> detach;

    public DesktopReProxySettingsCapability() {
        this(null, () -> true, ReProxyManager::attachConnection, ignored -> Async.completed(null));
    }

    public DesktopReProxySettingsCapability(ReProxyTarget target, BooleanSupplier active, Function<Connection, Async<Void>> attach,
                                            Function<Connection, Async<Void>> detach) {
        this.target = target;
        this.active = active;
        this.attach = attach;
        this.detach = detach;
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
        return ReStudio.getInstance().getUserId();
    }

    @Override
    public Availability connectionAvailability(Connection connection) {
        if (target != null) return active.getAsBoolean() && target.matches(connection.binding()) ? Availability.supported()
                : Availability.unavailable("Choose This Server's Connection");
        var available = ReProxyManager.availability(connection);
        return new Availability(available.available(), available.reason());
    }

    @Override
    public Async<Void> attachConnection(Connection connection) {
        if (target != null && !connectionAvailability(connection).available()) return Async.failed(new SecurityException(connectionAvailability(connection).reason()));
        return attach.apply(connection);
    }

    @Override
    public Async<Void> reconcileConnection(Connection connection) {
        if (target == null) return ReProxySettingsCapability.super.reconcileConnection(connection);
        return "ENABLED".equals(connection.desiredState()) && connection.endpoints().stream().anyMatch(endpoint -> endpoint.enabled())
                ? attachConnection(connection) : detachConnection(connection);
    }

    @Override
    public Async<Void> detachConnection(Connection connection) {
        if (target != null && !connectionAvailability(connection).available()) return Async.failed(new SecurityException(connectionAvailability(connection).reason()));
        return detach.apply(connection);
    }

    @Override
    public void connectionChanged(Connection connection) {
        if (target == null) ReProxyManager.connectionChanged(connection);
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
    public Async<ServerModels.ReProxySummary> summary() {
        return ReStudio.getInstance().getApi().async().getReProxySummary();
    }

    @Override
    public Async<ServerModels.ReProxyDomain> createDomain(String subdomain) {
        return ReStudio.getInstance().getApi().async().createReProxyDomain(subdomain);
    }

    @Override
    public Async<Void> deleteDomain(String domainId) {
        return ReStudio.getInstance().getApi().async().deleteReProxyDomain(domainId);
    }

    @Override
    public Async<Void> stopTunnel(String tunnelId) {
        return ReStudio.getInstance().getApi().async().stopReProxyTunnel(tunnelId);
    }

    @Override
    public void copyAddress(String address) {
        FileUtils.setClipboard(address);
    }
}
