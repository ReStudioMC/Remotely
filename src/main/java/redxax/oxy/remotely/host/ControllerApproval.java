package redxax.oxy.remotely.host;

import restudio.rebase.collaboration.ServerCollaborationClient;
import restudio.rebase.collaboration.ServerCollaborationModels.Registration;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerProjection;
import restudio.rebase.controller.jvm.ControllerDeviceAccess;
import restudio.rebase.controller.jvm.ControllerDeviceClient;
import restudio.rebase.controller.jvm.ControllerDeviceFeature;
import restudio.rebase.controller.jvm.ControllerOwnerPairing;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.restudio.api.AsyncReStudioApiClient;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.reproxy.ControllerProxy;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.util.ssh.SshControllerConnection;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class ControllerApproval {
    record Consent(String title, String description, String server, String access, Instant expires, String accountService) {}
    private final ControllerProjection projection;
    private final String workspace;
    private final SshControllerConnection peer;
    private final ServerCollaborationClient cloud;
    private final ControllerOwnerPairing pairing;
    private final Supplier<String> owner;
    private final Function<Consent, CompletableFuture<Boolean>> consent;
    private final ControllerDeviceClient device;
    private final BooleanSupplier active;
    private final Map<ControllerBinding, CompletableFuture<Server>> admitted = new HashMap<>();

    ControllerApproval(ControllerProjection projection, String workspace, SshControllerConnection peer, ServerCollaborationClient cloud,
                       AsyncReStudioApiClient api, Supplier<String> owner, Function<Consent, CompletableFuture<Boolean>> consent, BooleanSupplier active, ReStudioEnvironment environment) {
        this.projection = Objects.requireNonNull(projection);
        this.workspace = Objects.requireNonNull(workspace);
        this.peer = peer;
        this.cloud = Objects.requireNonNull(cloud);
        this.owner = Objects.requireNonNull(owner);
        this.consent = Objects.requireNonNull(consent);
        this.active = Objects.requireNonNull(active);
        pairing = new ControllerOwnerPairing(api, () -> this.active.getAsBoolean() ? this.owner.get() : "");
        device = new ControllerDeviceClient(projection.transport(), this::binding, () -> projection.feature(workspace, "device").revision(), environment);
    }

    private ControllerBinding binding() { return projection.workspace(workspace).binding(); }

    CompletableFuture<Server> restore() {
        if (!active.getAsBoolean()) return CompletableFuture.failedFuture(new IllegalStateException("The Original Server Approval View Closed"));
        ControllerBinding expected = binding();
        ControllerAssociation original = expected.association();
        String account = owner.get();
        if (account == null || account.isBlank() || original.state() != ControllerAssociation.State.LINKED) return CompletableFuture.completedFuture(null);
        if (original.kind() != ControllerAssociation.ResourceKind.SERVER || !original.ownerId().equals(account)) {
            return CompletableFuture.failedFuture(new SecurityException("The Registered Server Owner Changed"));
        }
        return device.status().thenCompose(status -> {
            require(expected, account);
            if (status.kind() == ControllerDeviceAccess.StatusKind.UNPAIRED) return CompletableFuture.completedFuture(null);
            if (status.kind() == ControllerDeviceAccess.StatusKind.RECOVERY) return CompletableFuture.failedFuture(new IllegalStateException(status.detail()));
            return device.open().thenCompose(snapshot -> {
                require(expected, account);
                requireOwner(snapshot, account);
                return existing(expected, original, snapshot);
            }).thenCompose(valid -> {
                require(expected, account);
                if (!valid) return CompletableFuture.completedFuture(null);
                return JvmAsyncBridge.toFuture(cloud.server(original.resourceId())).thenApply(server -> {
                    require(expected, account);
                    if (!account.equals(server.ownerId()) || !original.resourceId().equals(server.id())
                            || !original.sourceId().equals(server.sourceId()) || !original.source().name().equals(server.kind())) {
                        throw new SecurityException("The Registered Server Association Changed");
                    }
                    return server;
                });
            });
        });
    }

    synchronized CompletableFuture<Server> host(String name) {
        if (!active.getAsBoolean()) return CompletableFuture.failedFuture(new IllegalStateException("The Original Server Approval View Closed"));
        ControllerBinding expected = binding();
        CompletableFuture<Server> current = admitted.get(expected);
        if (current != null && !current.isCompletedExceptionally()) return current.copy();
        String account = owner.get();
        if (account == null || account.isBlank()) return CompletableFuture.failedFuture(new IllegalStateException("Sign In To Share This Server"));
        ControllerAssociation original = expected.association();
        if (original.kind() != ControllerAssociation.ResourceKind.SERVER || original.state() == ControllerAssociation.State.LINKED && !original.ownerId().equals(account)) {
            return CompletableFuture.failedFuture(new SecurityException("The Registered Server Owner Changed"));
        }
        CompletableFuture<Server> registration = JvmAsyncBridge.toFuture(original.state() == ControllerAssociation.State.LINKED
                ? cloud.server(original.resourceId()) : cloud.register(new Registration(original.sourceId(), original.source().name(), name)));
        CompletableFuture<Server> result = registration.thenCompose(server -> {
            require(expected, account);
            if (!account.equals(server.ownerId()) || !original.sourceId().equals(server.sourceId()) || !original.source().name().equals(server.kind())
                    || original.state() == ControllerAssociation.State.LINKED && !original.resourceId().equals(server.id())) throw new SecurityException("The Registered Server Association Changed");
            ControllerAssociation registered = new ControllerAssociation(ControllerAssociation.State.LINKED, original.source(), original.kind(), server.id(), original.sourceId(), account);
            return device.status().thenCompose(status -> {
                require(expected, account);
                if (status.kind() == ControllerDeviceAccess.StatusKind.UNPAIRED) return pair(expected, registered, name).thenCompose(grant -> link(expected, registered, grant)).thenApply(ignored -> server);
                CompletableFuture<ControllerDeviceFeature.Snapshot> opened = status.kind() == ControllerDeviceAccess.StatusKind.RECOVERY
                        ? recover(expected, account, name) : device.open();
                return opened.thenCompose(snapshot -> {
                    require(expected, account);
                    requireOwner(snapshot, account);
                    if (status.kind() == ControllerDeviceAccess.StatusKind.RECOVERY) {
                        List<ControllerDeviceFeature.Grant> grants = snapshot.grants().stream()
                                .filter(grant -> grant.resourceId().equals(registered.resourceId()) && "HOST_COLLABORATION".equals(grant.scope())).toList();
                        if (grants.size() > 1) return CompletableFuture.failedFuture(new SecurityException("The Recovered Hosting Grant Is Ambiguous"));
                        if (grants.size() == 1) return link(expected, registered, new ControllerOwnerPairing.Granted(snapshot.device(), grants.getFirst()));
                    }
                    return existing(expected, registered, snapshot).thenCompose(valid -> valid ? CompletableFuture.completedFuture(null) : grant(expected, registered, name));
                }).thenApply(ignored -> server);
            });
        });
        admitted.put(expected, result);
        result.whenComplete((server, failure) -> {
            if (failure != null) return;
            synchronized (ControllerApproval.this) {
                ControllerBinding committed;
                try { committed = binding(); }
                catch (RuntimeException closed) { return; }
                if (active.getAsBoolean() && account.equals(owner.get()) && committed.association().state() == ControllerAssociation.State.LINKED
                        && committed.association().resourceId().equals(server.id())) admitted.put(committed, CompletableFuture.completedFuture(server));
            }
        });
        return result.copy();
    }

    CompletableFuture<ControllerProxy.Grant> proxy(String name, Connection selected) {
        return host(name).thenCompose(server -> {
            ControllerBinding expected = binding();
            ControllerAssociation registered = expected.association();
            if (selected == null || selected.binding() == null || !"LOCAL".equals(selected.binding().kind())
                    || !expected.instanceId().equals(selected.binding().instanceId()) || !"READY".equals(selected.binding().readiness())) {
                return CompletableFuture.failedFuture(new SecurityException("Choose This Server's ReProxy Connection"));
            }
            ControllerDeviceFeature.ScopeApproval scope = new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), "REPROXY_CONNECT", selected.id(), selected.binding().id());
            return pairing.grant(device, registered, scope, expires(), plan -> consent.apply(proposal("Approve ReProxy",
                    "Allow This Controller To Connect This Server Through ReProxy.", name, "ReProxy Through " + selected.name(), plan.expiresAt())))
                    .thenApply(granted -> {
                        require(expected, registered.ownerId());
                        return new ControllerProxy.Grant(granted.grant().id(), granted.grant().revision(), granted.device().deviceId().toString(),
                                granted.device().revision(), registered.resourceId());
                    });
        });
    }

    private CompletableFuture<Boolean> existing(ControllerBinding expected, ControllerAssociation registered, ControllerDeviceFeature.Snapshot snapshot) {
        if (expected.association().state() != ControllerAssociation.State.LINKED) return CompletableFuture.completedFuture(false);
        return JvmAsyncBridge.toFuture(projection.client().local(expected.scope(), projection.clientId())).thenCompose(local -> {
            Map<String, String> properties = local.profile().properties();
            String id = properties.get("collaboration.grant.id");
            String revision = properties.get("collaboration.grant.revision");
            if (id == null || revision == null) return CompletableFuture.completedFuture(false);
            ControllerDeviceFeature.Grant exact = snapshot.grants().stream().filter(grant -> grant.id().equals(id) && grant.revision().equals(revision)
                    && grant.resourceId().equals(registered.resourceId()) && grant.scope().equals("HOST_COLLABORATION")).findFirst()
                    .orElseThrow(() -> new SecurityException("The Original Hosting Grant Needs Recovery"));
            if (!snapshot.device().ownerId().toString().equals(properties.get("collaboration.grant.owner"))
                    || !snapshot.device().deviceId().toString().equals(properties.get("collaboration.grant.device"))
                    || !registered.resourceId().equals(properties.get("collaboration.grant.resource"))) throw new SecurityException("The Original Hosting Device Changed");
            return device.hosting(UUID.fromString(exact.id()), exact.revision()).thenApply(host -> {
                if (!host.deviceId().equals(snapshot.device().deviceId()) || !host.ownerId().equals(snapshot.device().ownerId())
                        || !host.grantId().toString().equals(id) || !host.grantRevision().equals(revision) || !host.resourceId().equals(registered.resourceId())) throw new SecurityException("The Original Hosting Grant Changed");
                return true;
            });
        });
    }

    private CompletableFuture<Void> grant(ControllerBinding expected, ControllerAssociation registered, String name) {
        require(expected, registered.ownerId());
        ControllerDeviceFeature.ScopeApproval scope = new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), "HOST_COLLABORATION", null, null);
        return pairing.grant(device, registered, scope, expires(), plan -> consent.apply(proposal("Approve Server Sharing",
                "Allow This Controller To Host Collaboration For This Server.", name, "Host Collaboration", plan.expiresAt())))
                .thenCompose(granted -> link(expected, registered, granted));
    }

    private CompletableFuture<ControllerDeviceFeature.Snapshot> recover(ControllerBinding expected, String account, String name) {
        return device.pairingStatus().thenCompose(pending -> {
            require(expected, account);
            ControllerDeviceFeature.Approval prior = pending.approval();
            if (prior == null || pending.acknowledged()) return device.open();
            if (!account.equals(prior.ownerId())) return CompletableFuture.failedFuture(new SecurityException("The Unfinished Controller Approval Belongs To Another Account"));
            return JvmAsyncBridge.toFuture(cloud.server(prior.resourceId())).thenCompose(server -> {
                require(expected, account);
                if (!account.equals(server.ownerId()) || !prior.resourceId().equals(server.id())
                        || !expected.association().source().name().equals(server.kind())) throw new SecurityException("The Original Controller Enrollment Changed");
                ControllerAssociation original = new ControllerAssociation(ControllerAssociation.State.LINKED, expected.association().source(),
                        ControllerAssociation.ResourceKind.SERVER, server.id(), server.sourceId(), account);
                List<ControllerDeviceFeature.ScopeApproval> scopes = prior.scopes().stream().map(scope ->
                        new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), scope.scope(), scope.connectionId(), scope.bindingId())).toList();
                return pairDevice(expected, original, scopes, plan -> consent.apply(proposal("Recover Controller Approval",
                        "Recover The Unfinished Approval For This Server Before Preparing Sharing For " + name + ". The Original Controller And Approved Access Must Match.",
                        server.name(), access(scopes), plan.expiresAt())));
            });
        });
    }

    private void requireOwner(ControllerDeviceFeature.Snapshot snapshot, String account) {
        if (snapshot == null || !snapshot.device().ownerId().toString().equals(account)) throw new SecurityException("The Controller Belongs To Another Account");
    }

    private CompletableFuture<ControllerOwnerPairing.Granted> pair(ControllerBinding expected, ControllerAssociation registered, String name) {
        ControllerDeviceFeature.ScopeApproval scope = new ControllerDeviceFeature.ScopeApproval(UUID.randomUUID().toString(), "HOST_COLLABORATION", null, null);
        Function<ControllerOwnerPairing.Plan, CompletableFuture<Boolean>> approve = plan -> consent.apply(proposal("Approve Server Sharing",
                (plan.replacementPeerId() == null ? "Allow Background Sharing With Your ReStudio Account." : "Replace The Unfinished Approval And Allow Background Sharing With Your ReStudio Account."),
                name, "Host Collaboration", plan.expiresAt()));
        return pairDevice(expected, registered, List.of(scope), approve).thenApply(snapshot -> {
            require(expected, registered.ownerId());
            ControllerDeviceFeature.Grant grant = snapshot.grants().stream().filter(value -> value.id().equals(scope.grantId()) && value.scope().equals(scope.scope())
                    && value.resourceId().equals(registered.resourceId())).findFirst().orElseThrow(() -> new SecurityException("The Approved Hosting Grant Is Missing"));
            return new ControllerOwnerPairing.Granted(snapshot.device(), grant);
        });
    }

    private CompletableFuture<ControllerDeviceFeature.Snapshot> pairDevice(ControllerBinding expected, ControllerAssociation registered,
            List<ControllerDeviceFeature.ScopeApproval> scopes, Function<ControllerOwnerPairing.Plan, CompletableFuture<Boolean>> approve) {
        require(expected, registered.ownerId());
        return peer == null ? pairing.pairLocal(projection, device, this::binding, registered, scopes, expires(), approve)
                : pairing.pair(peer, device, this::binding, () -> projection.feature(workspace, "device").revision(), registered, scopes, expires(), approve);
    }

    private CompletableFuture<Void> link(ControllerBinding expected, ControllerAssociation registered, ControllerOwnerPairing.Granted grant) {
        require(expected, registered.ownerId());
        return pairing.link(projection, device, expected, registered, UUID.fromString(grant.grant().id()), grant.grant().revision(), grant.device().deviceId()).thenApply(ignored -> null);
    }

    private void require(ControllerBinding expected, String account) {
        if (!active.getAsBoolean() || !expected.equals(binding()) || !Objects.equals(account, owner.get()) || peer != null && !peer.current()) throw new SecurityException("The Controller Or Signed In Owner Changed");
    }

    private Consent proposal(String title, String description, String server, String access, String expires) {
        return new Consent(title, description, server, access, Instant.parse(expires),
                device.environment() == ReStudioEnvironment.DEVELOPMENT ? "ReStudio Dev" : "ReStudio");
    }

    ReStudioEnvironment environment() { return device.environment(); }

    private static String access(List<ControllerDeviceFeature.ScopeApproval> scopes) {
        return String.join(", ", scopes.stream().map(scope -> scope.scope().equals("HOST_COLLABORATION") ? "Host Collaboration" : "Connect Through ReProxy").toList());
    }

    private static Instant expires() { return Instant.now().plusSeconds(7776000).truncatedTo(ChronoUnit.MILLIS); }
}
