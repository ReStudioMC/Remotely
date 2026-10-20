package redxax.oxy.remotely.host;

import redxax.oxy.remotely.servers.ReProxyManager;
import restudio.rebase.backend.feature.ControllerUiAccess;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.reproxy.ControllerProxy;
import restudio.rebase.reproxy.ControllerProxyClient;
import restudio.rebase.reproxy.ReProxyModels.Binding;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rescreen.platform.Async;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

final class ControllerProxySetup {
    private final String name;
    private final ControllerUiAccess access;
    private final ControllerProxyClient proxy;
    private final ControllerApproval approval;
    private final BooleanSupplier active;
    private final Binding desired;
    private ControllerBinding nativeBinding;
    private ControllerRequest nativeRequest;
    private String pendingStamp;
    private String attachedStamp;
    private Async<Void> attaching;
    private String attachingStamp;

    ControllerProxySetup(String name, ControllerUiAccess access, ControllerProxyClient proxy, ControllerApproval approval, BooleanSupplier active) {
        this.name = name;
        this.access = access;
        this.proxy = proxy;
        this.approval = approval;
        this.active = active;
        desired = new Binding("", "LOCAL", access.binding().instanceId(), "", "", "", "");
    }

    synchronized Async<Void> attach(Connection selected) {
        if (!active.getAsBoolean()) return Async.failed(new SecurityException("The Controller Changed"));
        String stamp = selected.id() + ":" + selected.revision();
        if (attaching != null) return stamp.equals(attachingStamp) ? attaching : Async.failed(new IllegalStateException("Another Connection Is Updating. Try Again Shortly"));
        Async<Void> result = Async.pending();
        attaching = result;
        attachingStamp = stamp;
        recover().thenCompose(ignored -> access.ready("proxy")).thenCompose(ignored -> proxy.status(UUID.randomUUID().toString())).thenCompose(state -> {
            if (!active.getAsBoolean()) return Async.failed(new SecurityException("The Controller Changed"));
            if (stamp.equals(attachedStamp) && selected.id().equals(state.connectionId()) && state.enabled()
                    && state.phase() != ControllerProxy.Phase.REVOKED && state.phase() != ControllerProxy.Phase.RECOVERY
                    && state.phase() != ControllerProxy.Phase.UNAVAILABLE) return Async.completed(null);
            return configure(selected, stamp);
        }).whenComplete((ignored, failure) -> {
            synchronized (this) { attaching = null; attachingStamp = null; }
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return result;
    }

    synchronized Async<Void> settle() {
        return attaching == null ? recover() : attaching;
    }

    private Async<Void> recover() {
        if (!active.getAsBoolean()) return Async.failed(new SecurityException("The Controller Changed"));
        if (nativeRequest != null) {
            var observation = access.operations().observe(nativeBinding.scope(), "proxy", nativeRequest, ignored -> { });
            return observation.terminal().thenAccept(this::settledNative).whenComplete((ignored, failure) -> observation.close());
        }
        return Async.completed(null);
    }

    private Async<Void> configure(Connection selected, String stamp) {
        return ReProxyManager.serverRead(api -> api.connection(selected.id())).thenCompose(connection -> {
            if (!active.getAsBoolean() || !selected.revision().equals(connection.revision()) || connection.binding() == null
                    || !"LOCAL".equals(connection.binding().kind()) || !desired.instanceId().equals(connection.binding().instanceId())
                    || !"READY".equals(connection.binding().readiness()) || !"ENABLED".equals(connection.desiredState())) {
                return Async.failed(new SecurityException("The Selected Connection Changed. Refresh Before Connecting"));
            }
            return JvmAsyncBridge.fromFuture(approval.proxy(name, connection)).thenCompose(grant ->
                    ReProxyManager.serverRead(api -> api.ticket(connection.id())).thenCompose(ticket -> {
                        if (!active.getAsBoolean() || !connection.id().equals(ticket.connectionId()) || ticket.node() == null || !"wss".equals(ticket.node().tunnelScheme())) {
                            return Async.failed(new SecurityException("The Approved ReProxy Relay Changed"));
                        }
                        String relay;
                        try { relay = new URI("wss", null, ticket.node().tunnelHost(), ticket.node().tunnelPort(), null, null, null).toString(); }
                        catch (URISyntaxException failure) { return Async.failed(failure); }
                        List<ControllerProxy.SocketGrant> sockets = connection.endpoints().stream().filter(endpoint -> endpoint.enabled()).map(endpoint ->
                                new ControllerProxy.SocketGrant(endpoint.id(), endpoint.protocol(), endpoint.target().port(), relay)).toList();
                        ControllerProxy.Configuration configuration = new ControllerProxy.Configuration(connection.id(), connection.binding().id(), desired.instanceId(), grant, sockets, true);
                        if (!active.getAsBoolean()) return Async.failed(new SecurityException("The Controller Changed"));
                        ControllerBinding original = access.binding();
                        ControllerRequest request = new ControllerRequest(original.scope().requestNamespace(), UUID.randomUUID().toString());
                        nativeBinding = original;
                        nativeRequest = request;
                        pendingStamp = stamp;
                        return proxy.configure(request.id(), configuration).thenCompose(operation -> access.operations().await(original.scope(), operation, request, ignored -> { }))
                                .thenAccept(this::settledNative);
                    }));
        });
    }

    private void settledNative(ControllerOperation receipt) {
        if (receipt.state() == ControllerOperation.State.RECOVERY || receipt.state() == ControllerOperation.State.EXPIRED) {
            throw new IllegalStateException("The Connection Needs Recovery. Try Again To Check Its Progress");
        }
        nativeRequest = null;
        nativeBinding = null;
        if (receipt.state() != ControllerOperation.State.SUCCEEDED) throw new IllegalStateException(receipt.detail());
        attachedStamp = pendingStamp;
        pendingStamp = null;
    }
}
